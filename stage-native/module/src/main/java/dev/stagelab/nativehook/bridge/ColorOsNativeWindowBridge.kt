package dev.stagelab.nativehook.bridge

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.AndroidAppHelper
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.SurfaceControl
import de.robv.android.xposed.XposedHelpers
import dev.stagelab.nativecore.NativeWindowBridge
import dev.stagelab.nativecore.StageTask
import dev.stagelab.nativecore.WindowBounds
import dev.stagelab.nativehook.compat.HyperOsCompat
import dev.stagelab.nativehook.compat.OplusCompatAdapter
import dev.stagelab.nativehook.ui.StageLayoutMetrics
import dev.stagelab.nativehook.ui.strip.StageMagicTransitionOverlay
import dev.stagelab.nativehook.xposed.HookGuard
import dev.stagelab.nativehook.xposed.LauncherBackdropHook
import dev.stagelab.nativehook.xposed.SystemServerFlexibleHook
import java.util.concurrent.ConcurrentHashMap

/**
 * N4 NativeWindowBridge backed by ColorOS 17's real `ShellTaskOrganizer`,
 * `WindowContainerTransaction`, and Flexible Window (`windowingMode = 100`).
 *
 * Strictly delegates all window rendering, rounded corners, shadows, drag/resize,
 * IME, Back, and task lifecycle to Android / ColorOS native mechanisms.
 */
class ColorOsNativeWindowBridge : NativeWindowBridge {

    @Volatile
    private var shellTaskOrganizer: Any? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val navLockToken = Binder()
    private val offscreenParkedOrigins = ConcurrentHashMap<Int, Pair<Float, Float>>()
    @Volatile
    private var lastNavLocked: Boolean? = null

    fun attachShellTaskOrganizer(organizer: Any) {
        if (shellTaskOrganizer !== organizer) {
            shellTaskOrganizer = organizer
            HookGuard.info("ColorOsNativeWindowBridge attached to ${organizer.javaClass.name}")
        }
    }

    fun getShellTaskOrganizer(): Any? = shellTaskOrganizer

    private fun appContext(): Context? = runCatching {
        AndroidAppHelper.currentApplication()?.applicationContext
    }.getOrNull()

    override fun launchNativeWindow(packageName: String, preferredBounds: WindowBounds?): Int? {
        val ctx = appContext()
        if (ctx == null) {
            HookGuard.warn("launchNativeWindow($packageName): no SystemUI context available")
            return null
        }
        val intent = ctx.packageManager.getLaunchIntentForPackage(packageName)
        if (intent == null) {
            HookGuard.warn("launchNativeWindow($packageName): no launch intent found")
            return null
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        val options = ActivityOptions.makeBasic()
        val launchMode = resolveLaunchWindowingMode()
        runCatching {
            XposedHelpers.callMethod(
                options,
                "setLaunchWindowingMode",
                launchMode,
            )
        }.onFailure {
            HookGuard.warn("setLaunchWindowingMode($launchMode) reflection failed", it)
        }

        // Resolve memorized bounds/scale or official single-window primary stage bounds (full stage minus left strip & Dock).
        val memorized = StageNativeRuntime.getMemorizedGeometry(-1, packageName)
        val targetBounds = preferredBounds?.takeIf { !it.isEmpty }
            ?: memorized?.bounds?.takeIf { !it.isEmpty }
            ?: computePrimaryStageBounds(stripVisible = !StageNativeRuntime.recentController.isHiddenByUserSetting)
        val targetScale = memorized?.scale ?: 1.0f

        applyLaunchBounds(options, targetBounds, targetScale)

        StageNativeRuntime.markProgrammaticTransition(1_400L)
        mainHandler.post {
            runCatching {
                ctx.startActivity(intent, options.toBundle())
                HookGuard.info(
                    "BRIDGE.LAUNCH pkg=$packageName mode=$launchMode " +
                        "bounds=$targetBounds scale=$targetScale"
                )
            }.onFailure {
                HookGuard.warn("BRIDGE.LAUNCH failed for $packageName", it)
            }
        }
        // Task ID arrives asynchronously via ShellTaskOrganizer.onTaskAppeared.
        return null
    }

    @Volatile
    private var switchShowPending: Boolean = false
    private var switchShowGeneration: Long = 0L
    private var switchShowFailsafe: Runnable? = null
    private val postSwitchShowActions = mutableListOf<() -> Unit>()

    @Volatile
    var shouldShowIncomingTask: ((taskId: Int) -> Boolean)? = null

    @Volatile
    var incomingLiveTileBoundsProvider: ((taskId: Int, initialIncomingRegularIds: List<Int>) -> WindowBounds?)? = null

    @Volatile
    var onSwitchShowCompleted: ((initialIncomingRegularIds: List<Int>) -> Unit)? = null

    fun isSwitchShowPending(): Boolean = switchShowPending

    fun runAfterSwitchShow(action: () -> Unit) {
        val runOnMain = Runnable {
            if (switchShowPending) {
                postSwitchShowActions.add(action)
            } else {
                action()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runOnMain.run()
        } else {
            mainHandler.post(runOnMain)
        }
    }

    private fun beginSwitchShowCycle(initialIncomingRegularIds: List<Int>): Long {
        switchShowFailsafe?.let { mainHandler.removeCallbacks(it) }
        postSwitchShowActions.clear()
        val gen = ++switchShowGeneration
        switchShowPending = true
        val failsafe = Runnable {
            if (gen == switchShowGeneration && switchShowPending) {
                HookGuard.warn("BRIDGE.SWITCH_SHOW failsafe timeout fired gen=$gen")
                finishSwitchShowCycle(gen, initialIncomingRegularIds)
            }
        }
        switchShowFailsafe = failsafe
        mainHandler.postDelayed(failsafe, 950L)
        return gen
    }

    private fun finishSwitchShowCycle(generation: Long, initialIncomingRegularIds: List<Int>) {
        if (generation != switchShowGeneration) return
        switchShowPending = false
        switchShowFailsafe?.let { mainHandler.removeCallbacks(it) }
        switchShowFailsafe = null
        val queued = if (postSwitchShowActions.isEmpty()) {
            emptyList()
        } else {
            ArrayList(postSwitchShowActions).also { postSwitchShowActions.clear() }
        }
        for (action in queued) {
            HookGuard.safeRun("Bridge.postSwitchShowAction") { action() }
        }
        onSwitchShowCompleted?.let { cb ->
            HookGuard.safeRun("Bridge.onSwitchShowCompleted") { cb(initialIncomingRegularIds) }
        }
    }

    override fun switchNativeStage(
        tasksToShow: List<StageTask>,
        tasksToPark: List<StageTask>,
    ) {
        val organizer = shellTaskOrganizer ?: run {
            HookGuard.warn("switchNativeStage: ShellTaskOrganizer not attached yet")
            return
        }
        StageNativeRuntime.markProgrammaticTransition(1_200L)
        var activeSwitchGen = switchShowGeneration
        runCatching {
            val orderedShow = tasksToShow.sortedWith(compareBy<StageTask> { it.zOrder }.thenBy { it.joinedAtMs })
            val visibleIncoming = orderedShow.filterNot { isTaskTuckedAsFloatHandle(organizer, it.taskId) }
            val initialIncomingRegularIds = visibleIncoming.filterNot { it.isMiniFloating }.map { it.taskId }
            activeSwitchGen = beginSwitchShowCycle(initialIncomingRegularIds)
            // NEVER skip parking a task that is actually visible on screen (even if it recently exited
            // FloatHandle mini-window mode), so NO window can ever bleed across two workspaces!
            val visibleOutgoing = tasksToPark.filter { task ->
                isTaskLiveVisible(organizer, task.taskId) || !isTaskTuckedAsFloatHandle(organizer, task.taskId)
            }

            // Always park outgoing tasks cleanly with atomic WCT.setHidden(token, true) + reorder(false).
            // Never use offscreen SurfaceControl leash hacks (-6000, 0), because any rotation or WMS
            // relayout snaps offscreen visible tasks right back onto the screen behind the active stage!
            val executeParkOutgoing = {
                val wctPark = newWindowContainerTransaction()
                var wctOps = 0
                val fallbackPark = mutableListOf<StageTask>()

                for (task in visibleOutgoing) {
                    val token = resolveTaskToken(organizer, task.taskId)
                    if (token != null && wctPark != null) {
                        runCatching { XposedHelpers.callMethod(wctPark, "setHidden", token, true) }
                        XposedHelpers.callMethod(wctPark, "reorder", token, false)
                        wctOps++
                    } else {
                        fallbackPark.add(task)
                    }
                }
                if (wctPark != null && wctOps > 0) {
                    runCatching { applyTransaction(organizer, wctPark) }
                }
                for (t in fallbackPark) parkSingleFlexibleTask(t.taskId)
                HookGuard.info("BRIDGE.SWITCH_PARK park=${visibleOutgoing.map { it.taskId }}")
            }

            val orientationOverrides = StageNativeRuntime.computeIncomingStageOrientationOverrides(visibleIncoming)

            val executeShowIncoming = {
                val showNow = visibleIncoming.filter { shouldShowIncomingTask?.invoke(it.taskId) != false }
                val liveOverrides = showNow.mapNotNull { t ->
                    incomingLiveTileBoundsProvider?.invoke(t.taskId, initialIncomingRegularIds)?.let { b -> t.taskId to b }
                }.toMap()
                val effectiveOverrides = orientationOverrides + liveOverrides

                val wctShow = newWindowContainerTransaction()
                var wctOps = 0
                val fallbackShow = mutableListOf<StageTask>()

                for (task in showNow) {
                    val token = resolveTaskToken(organizer, task.taskId)
                    if (token != null && wctShow != null) {
                        if (HyperOsCompat.isAvailable) {
                            setHyperOsRestoreFrame(wctShow, token, task, effectiveOverrides[task.taskId])
                            wctOps++
                        } else if (isTaskCurrentlyFlexibleBounds(organizer, task.taskId)) {
                            runCatching { XposedHelpers.callMethod(wctShow, "setHidden", token, false) }
                            XposedHelpers.callMethod(wctShow, "reorder", token, true)
                            wctOps++
                        } else {
                            fallbackShow.add(task)
                        }
                    } else {
                        fallbackShow.add(task)
                    }
                }
                if (wctShow != null && wctOps > 0) {
                    runCatching { applyTransaction(organizer, wctShow) }.onFailure {
                        HookGuard.warn("BRIDGE.SWITCH_SHOW transaction failed", it)
                        if (HyperOsCompat.isAvailable) fallbackShow.addAll(showNow - fallbackShow.toSet())
                    }
                }
                for (t in fallbackShow) {
                    restoreSingleFlexibleTask(organizer, t, boundsOverride = effectiveOverrides[t.taskId])
                }
                if (effectiveOverrides.isNotEmpty()) {
                    if (!HyperOsCompat.isAvailable) {
                        for ((tid, targetB) in effectiveOverrides) {
                            adjustFlexibleTaskFrame(tid, targetB, 1.0f)
                        }
                    }
                    if (orientationOverrides.isNotEmpty()) {
                        StageNativeRuntime.markIncomingStageOriented(showNow)
                    }
                }
                HookGuard.info(
                    "BRIDGE.SWITCH_SHOW show=${showNow.map { it.taskId }} " +
                        "skippedTucked=${orderedShow.map { it.taskId } - showNow.map { it.taskId }.toSet()}" +
                        if (effectiveOverrides.isNotEmpty()) " resized=${effectiveOverrides.keys}" else "",
                )
                finishSwitchShowCycle(activeSwitchGen, initialIncomingRegularIds)
            }

            // Two-phase Magic Move: Phase 1 parks outgoing right after frame 0;
            // Phase 2 reveals incoming ONLY when the gliding card lands (zero early static pop-in!).
            val ctx = appContext()
            if (ctx != null && (visibleOutgoing.isNotEmpty() || visibleIncoming.isNotEmpty())) {
                val outPairs = visibleOutgoing.map { t -> t to resolveLiveOrFallbackBounds(organizer, t) }
                val inPairs = visibleIncoming.map { t ->
                    t to (orientationOverrides[t.taskId] ?: resolveLiveOrFallbackBounds(organizer, t))
                }
                val playSwitch = Runnable {
                    StageNativeRuntime.markMagicAnimationBusy()
                    StageMagicTransitionOverlay.playStageSwitch(
                        context = ctx,
                        outgoingTasks = outPairs,
                        incomingTasks = inPairs,
                        incomingThumbnailBounds = StageNativeRuntime.stripOverlay.getVisibleTaskThumbnailBounds(visibleIncoming),
                        onParkOutgoing = executeParkOutgoing,
                        onShowIncoming = executeShowIncoming,
                    )
                }
                if (Looper.myLooper() == mainHandler.looper) {
                    playSwitch.run()
                } else {
                    mainHandler.post(playSwitch)
                }
            } else {
                mainHandler.post {
                    executeParkOutgoing()
                    executeShowIncoming()
                }
            }
        }.onFailure {
            HookGuard.warn("BRIDGE.SWITCH failed", it)
            if (activeSwitchGen == switchShowGeneration) {
                finishSwitchShowCycle(activeSwitchGen, emptyList())
            }
        }
    }

    fun restoreOffscreenLeashIfParked(taskId: Int) {
        val origin = offscreenParkedOrigins.remove(taskId) ?: return
        val leash = StageNativeRuntime.getTaskLeash(taskId) ?: return
        if (!leash.isValid) return
        val scTx = SurfaceControl.Transaction()
        scTx.setPosition(leash, origin.first, origin.second)
        runCatching { scTx.apply() }
        scTx.close()
        HookGuard.info("BRIDGE.RESTORE_OFFSCREEN_LEASH task=$taskId origin=$origin")
    }

    fun restoreAllOffscreenLeashes() {
        if (offscreenParkedOrigins.isEmpty()) return
        val scTx = SurfaceControl.Transaction()
        var ops = 0
        for ((taskId, origin) in offscreenParkedOrigins) {
            val leash = StageNativeRuntime.getTaskLeash(taskId)
            if (leash != null && leash.isValid) {
                scTx.setPosition(leash, origin.first, origin.second)
                ops++
            }
        }
        offscreenParkedOrigins.clear()
        if (ops > 0) runCatching { scTx.apply() }
        scTx.close()
    }

    fun flushOffscreenParkedTasksToHidden(parkedTasks: List<StageTask>) {
        restoreAllOffscreenLeashes()
        val organizer = shellTaskOrganizer ?: return
        val wct = newWindowContainerTransaction() ?: return
        var ops = 0
        for (t in parkedTasks) {
            val token = resolveTaskToken(organizer, t.taskId) ?: continue
            runCatching { XposedHelpers.callMethod(wct, "setHidden", token, true) }
            ops++
        }
        if (ops > 0) {
            mainHandler.post { runCatching { applyTransaction(organizer, wct) } }
        }
    }

    override fun parkNativeTasks(tasks: List<StageTask>) {
        if (tasks.isEmpty()) return
        val organizer = shellTaskOrganizer
        runCatching {
            val wct = if (organizer != null) newWindowContainerTransaction() else null
            var atomicOps = 0
            val fallbackPark = mutableListOf<StageTask>()
            if (organizer != null && wct != null) {
                for (task in tasks) {
                    val token = resolveTaskToken(organizer, task.taskId)
                    if (token != null) {
                        runCatching { XposedHelpers.callMethod(wct, "setHidden", token, true) }
                        XposedHelpers.callMethod(wct, "reorder", token, false)
                        atomicOps++
                    } else {
                        fallbackPark.add(task)
                    }
                }
            } else {
                fallbackPark.addAll(tasks)
            }
            mainHandler.post {
                if (organizer != null && wct != null && atomicOps > 0) {
                    runCatching {
                        applyTransaction(organizer, wct)
                        HookGuard.info("BRIDGE.PARK_ATOMIC ops=$atomicOps tasks=${tasks.map { it.taskId }}")
                    }.onFailure {
                        HookGuard.warn("BRIDGE.PARK_ATOMIC failed, falling back", it)
                        for (t in tasks) parkSingleFlexibleTask(t.taskId)
                    }
                }
                for (t in fallbackPark) parkSingleFlexibleTask(t.taskId)
            }
        }.onFailure {
            HookGuard.warn("BRIDGE.PARK failed", it)
        }
    }

    /**
     * Promote an externally launched fullscreen task (e.g. notification shade) or a user-dragged
     * fullscreen task back into Flexible Stage mode. When `maximizeToPrimaryStage` is true, snaps
     * the window to fill the entire main stage (leaving left Recent Strip & bottom Dock clear).
     */
    fun promoteFullscreenTaskToStage(
        taskId: Int,
        packageName: String,
        maximizeToPrimaryStage: Boolean = false,
    ) {
        val organizer = shellTaskOrganizer ?: return
        val primaryBounds = computePrimaryStageBounds(
            stripVisible = !StageNativeRuntime.recentController.isHiddenByUserSetting,
        )
        val dummyTask = StageTask(
            taskId = taskId,
            packageName = packageName,
            bounds = if (maximizeToPrimaryStage) primaryBounds else WindowBounds.EMPTY,
            windowingMode = resolveLaunchWindowingMode(),
        )
        mainHandler.post {
            restoreSingleFlexibleTask(organizer, dummyTask)
            HookGuard.info("BRIDGE.PROMOTE_TO_STAGE task=$taskId pkg=$packageName maxStage=$maximizeToPrimaryStage")
            if (maximizeToPrimaryStage) {
                mainHandler.postDelayed({
                    adjustFlexibleTaskFrame(taskId, primaryBounds, 1.0f)
                }, 180L)
            }
        }
    }

    override fun bringTaskToActiveStage(task: StageTask) {
        val organizer = shellTaskOrganizer ?: return
        runCatching {
            restoreSingleFlexibleTask(organizer, task)
            HookGuard.info("BRIDGE.BRING_TO_ACTIVE task=${task.taskId}")
        }.onFailure {
            HookGuard.warn("BRIDGE.BRING_TO_ACTIVE failed for task=${task.taskId}", it)
        }
    }

    override fun updateTaskBounds(taskId: Int, bounds: WindowBounds) {
        if (bounds.isEmpty) return
        adjustFlexibleTaskFrame(
            taskId = taskId,
            targetBounds = bounds,
            targetScale = 1.0f,
        )
    }

    private fun resolveLaunchWindowingMode(): Int {
        return if (OplusCompatAdapter.hasColorOsFlexibleWindow()) {
            OplusCompatAdapter.record(
                "ui.windowMode",
                OplusCompatAdapter.Status.HIT,
                "ColorOS Flexible (100)",
            )
            StageTask.WINDOWING_MODE_COLOROS_FLEXIBLE
        } else {
            OplusCompatAdapter.record(
                "ui.windowMode",
                OplusCompatAdapter.Status.FALLBACK,
                if (HyperOsCompat.isAvailable) "HyperOS Freeform (5)" else "AOSP Freeform (5)",
            )
            WINDOWING_MODE_FREEFORM
        }
    }

    /**
     * Compute the official iPadOS-style single-window stage bounds:
     * occupies the entire main stage excluding left Recent Strip, status bar / cutout, and Dock.
     */
    fun computePrimaryStageBounds(stripVisible: Boolean = true): WindowBounds {
        val ctx = appContext()
        return if (ctx != null) {
            StageLayoutMetrics.fromContext(ctx, stripVisible).mainStageBounds
        } else {
            StageLayoutMetrics.compute(2520, 1680, stripVisible = stripVisible).mainStageBounds
        }
    }

    /**
     * Compute orientation-aware non-overlapping tiled bounds for 2 or 3 windows in an Active Stage:
     * side-by-side columns in Landscape, stacked full-width rows in Portrait.
     */
    fun computeMultiColumnBounds(count: Int, stripVisible: Boolean = true): List<WindowBounds> {
        val ctx = appContext()
        val metrics = if (ctx != null) {
            StageLayoutMetrics.fromContext(ctx, stripVisible)
        } else {
            StageLayoutMetrics.compute(2520, 1680, stripVisible = stripVisible)
        }
        return StageLayoutMetrics.computeTiledBounds(metrics, count)
    }

    private fun isTaskLiveVisible(organizer: Any, taskId: Int): Boolean = runCatching {
        val info = XposedHelpers.callMethod(organizer, "getRunningTaskInfo", taskId)
            as? ActivityManager.RunningTaskInfo ?: return false
        StageNativeRuntime.isTaskVisible(info)
    }.getOrDefault(false)

    /**
     * Detects whether [taskId] is currently tucked to the screen edge as a ColorOS `FloatHandle`
     * (`state == 4` or parked past the screen edge), so Stage switching NEVER forcibly un-hides
     * a tucked window halfway off the screen or launches a phantom Magic Move card for it.
     */
    private fun isTaskTuckedAsFloatHandle(organizer: Any, taskId: Int): Boolean {
        if (StageNativeRuntime.isTaskTuckedFloatHandle(taskId)) return true
        val info = runCatching {
            XposedHelpers.callMethod(organizer, "getRunningTaskInfo", taskId) as? ActivityManager.RunningTaskInfo
        }.getOrNull() ?: return false
        if (StageNativeRuntime.isTuckedFloatHandleTaskInfo(info)) return true
        if (HyperOsCompat.isAvailable) return false
        val raw = StageNativeRuntime.extractBounds(info)
        if (raw.isEmpty) return false
        val ctx = appContext()
        val snap = ctx?.let { StageLayoutMetrics.resolveDisplaySnapshot(it) }
        val sw = snap?.widthPx ?: 2520
        val tuckedRight = raw.left >= (sw * 0.72f).toInt() && raw.right > sw + 80
        val tuckedLeft = raw.right <= (sw * 0.28f).toInt() && raw.left < -80
        return tuckedRight || tuckedLeft
    }

    private fun resolveRawLeashOrigin(organizer: Any, task: StageTask): Pair<Float, Float> {
        val raw = runCatching {
            val info = XposedHelpers.callMethod(organizer, "getRunningTaskInfo", task.taskId)
                as? ActivityManager.RunningTaskInfo ?: return@runCatching null
            val b = StageNativeRuntime.extractBounds(info)
            if (!b.isEmpty) b.left.toFloat() to b.top.toFloat() else null
        }.getOrNull()
        if (raw != null) return raw
        val fb = resolveLiveOrFallbackBounds(organizer, task)
        return fb.left.toFloat() to fb.top.toFloat()
    }

    private fun resolveLiveOrFallbackBounds(organizer: Any, task: StageTask): WindowBounds {
        val ctx = appContext()
        val snap = ctx?.let { StageLayoutMetrics.resolveDisplaySnapshot(it) }
        val sw = snap?.widthPx ?: 2520
        val sh = snap?.heightPx ?: 1680
        val live = runCatching {
            val info = XposedHelpers.callMethod(organizer, "getRunningTaskInfo", task.taskId)
                as? ActivityManager.RunningTaskInfo ?: return@runCatching null
            val vis = StageNativeRuntime.extractVisualBounds(info)
            if (!vis.isEmpty && vis.width() > 160 && vis.height() > 160) {
                WindowBounds(
                    left = vis.left.coerceIn(-40, sw - 160),
                    top = vis.top.coerceIn(0, sh - 160),
                    right = vis.right.coerceIn(160, sw + 40),
                    bottom = vis.bottom.coerceIn(160, sh + 40),
                )
            } else {
                null
            }
        }.getOrNull()
        if (live != null) return live

        val rawFallback = task.bounds.takeIf { !it.isEmpty }
        if (rawFallback != null) {
            val scale = StageNativeRuntime.getMemorizedGeometry(task.taskId, task.packageName)?.scale ?: 1.0f
            val w = (rawFallback.width * scale).toInt().coerceAtLeast(180)
            val h = (rawFallback.height * scale).toInt().coerceAtLeast(180)
            return WindowBounds(
                left = rawFallback.left.coerceIn(-40, sw - 160),
                top = rawFallback.top.coerceIn(0, sh - 160),
                right = (rawFallback.left + w).coerceIn(160, sw + 40),
                bottom = (rawFallback.top + h).coerceIn(160, sh + 40),
            )
        }
        return computePrimaryStageBounds(stripVisible = !StageNativeRuntime.recentController.isHiddenByUserSetting)
    }

    /**
     * Injects ColorOS 14–17 Flexible Window launch bounds & scale directly into `ActivityOptions`
     * via `FlexibleWindowManager.setExtraBundle`, cleanly degrading to standard `setLaunchBounds` on non-ColorOS builds.
     */
    private fun applyLaunchBounds(options: ActivityOptions, bounds: WindowBounds, scale: Float) {
        if (bounds.isEmpty) return
        val rect = Rect(bounds.left, bounds.top, bounds.right, bounds.bottom)
        runCatching { options.setLaunchBounds(rect) }
        if (HyperOsCompat.isAvailable) {
            HyperOsCompat.setLaunchScale(options, scale)
            return
        }
        if (!OplusCompatAdapter.hasColorOsFlexibleWindow()) return
        runCatching {
            val fwmCls = Class.forName("com.oplus.flexiblewindow.FlexibleWindowManager")
            val fwm = XposedHelpers.callStaticMethod(fwmCls, "getInstance")
            val extra = Bundle().apply {
                putInt(KEY_LAUNCH_SCENARIO, 1)
                putParcelable(KEY_FLEXIBLE_LAUNCH_BOUNDS, rect)
                putParcelable(KEY_FLEXIBLE_LAUNCH_MAX_BOUNDS, rect)
                putParcelable(KEY_FLEXIBLE_LAUNCH_FILLIN_BOUNDS, rect)
                putParcelable(KEY_EXTRA_FLEXIBLE_WINDOW_RECT, rect)
                putFloat(KEY_LAUNCH_SCALE, scale.coerceIn(0.45f, 1.0f))
                if (scale >= 0.99f) {
                    putBoolean("is_mini_state", false)
                }
            }
            XposedHelpers.callMethod(fwm, "setExtraBundle", options, extra)
        }.onFailure {
            HookGuard.warn("applyColorOsLaunchBounds setExtraBundle failed", it)
        }
    }

    /**
     * Adjust a window's visible bounds & scale using ColorOS `FlexibleWindowManager.adjustFlexibleTask`
     * when available, falling back cleanly to Android `WindowContainerTransaction#setBounds` on
     * unsupported ColorOS 13/14 or AOSP Freeform tablets.
     */
    fun adjustFlexibleTaskFrame(
        taskId: Int,
        targetBounds: WindowBounds,
        targetScale: Float = 1.0f,
        persistMemory: Boolean = false,
    ): Boolean {
        if (targetBounds.isEmpty) return false
        val rect = Rect(targetBounds.left, targetBounds.top, targetBounds.right, targetBounds.bottom)
        var adjustedNative = false
        if (OplusCompatAdapter.hasColorOsFlexibleWindow()) {
            adjustedNative = runCatching {
                val fwmCls = Class.forName("com.oplus.flexiblewindow.FlexibleWindowManager")
                val fwm = XposedHelpers.callStaticMethod(fwmCls, "getInstance")
                val bundle = Bundle().apply {
                    putBoolean(SystemServerFlexibleHook.KEY_FORCE_ADJUST, true)
                    putBoolean(SystemServerFlexibleHook.KEY_SKIP_PERSIST, !persistMemory)
                    putInt(KEY_LAUNCH_FLEXIBLE_TASK_ID, taskId)
                    putParcelable(KEY_FLEXIBLE_LAUNCH_BOUNDS, rect)
                    putFloat(KEY_LAUNCH_SCALE, targetScale.coerceIn(0.45f, 1.0f))
                }
                val result = XposedHelpers.callMethod(fwm, "adjustFlexibleTask", bundle) as? Boolean ?: false
                HookGuard.info("BRIDGE.ADJUST_FLEXIBLE task=$taskId rect=$rect scale=$targetScale ok=$result")
                result
            }.onFailure {
                HookGuard.warn("BRIDGE.ADJUST_FLEXIBLE failed for task=$taskId", it)
            }.getOrDefault(false)
        }
        if (!adjustedNative && !OplusCompatAdapter.hasColorOsFlexibleWindow()) {
            val organizer = shellTaskOrganizer ?: return false
            val token = resolveTaskToken(organizer, taskId) ?: return false
            val wct = newWindowContainerTransaction() ?: return false
            return runCatching {
                XposedHelpers.callMethod(wct, "setWindowingMode", token, WINDOWING_MODE_FREEFORM)
                if (HyperOsCompat.isAvailable) {
                    HyperOsCompat.setTaskFrame(wct, token, rect, targetScale)
                } else {
                    XposedHelpers.callMethod(wct, "setBounds", token, rect)
                }
                applyTransaction(organizer, wct)
                HookGuard.info("BRIDGE.ADJUST_WCT_FREEFORM task=$taskId rect=$rect")
                true
            }.onFailure {
                HookGuard.warn("BRIDGE.ADJUST_WCT_FREEFORM failed for task=$taskId", it)
            }.getOrDefault(false)
        }
        return adjustedNative
    }

    fun notifyLauncherBackdrop(visible: Boolean) {
        val ctx = appContext() ?: return
        runCatching {
            val intent = Intent(LauncherBackdropHook.ACTION_STAGE_BACKDROP).apply {
                putExtra("visible", visible)
            }
            ctx.sendBroadcast(intent)
        }
    }

    /**
     * Locks or unlocks system Home & Recents/Overview navigation gestures natively via
     * `IStatusBarService.disable(DISABLE_HOME | DISABLE_RECENT, token, pkg)`.
     */
    fun setSystemNavigationLocked(locked: Boolean) {
        if (lastNavLocked == locked) return
        runCatching {
            val smCls = Class.forName("android.os.ServiceManager")
            val binder = XposedHelpers.callStaticMethod(smCls, "getService", "statusbar")
                ?: return@runCatching
            val stubCls = Class.forName("com.android.internal.statusbar.IStatusBarService\$Stub")
            val service = XposedHelpers.callStaticMethod(stubCls, "asInterface", binder)
                ?: return@runCatching
            val flags = if (locked) (DISABLE_HOME or DISABLE_RECENT) else 0
            val ctxPkg = appContext()?.packageName ?: "com.android.systemui"
            val lockedViaPrimary = runCatching {
                XposedHelpers.callMethod(service, "disable", flags, navLockToken, ctxPkg)
                true
            }.getOrDefault(false)
            if (lockedViaPrimary) {
                OplusCompatAdapter.record("ui.navLock", OplusCompatAdapter.Status.HIT, "IStatusBarService#disable")
            } else {
                XposedHelpers.callMethod(service, "disableForUser", flags, navLockToken, ctxPkg, 0)
                OplusCompatAdapter.record("ui.navLock", OplusCompatAdapter.Status.FALLBACK, "IStatusBarService#disableForUser")
            }
            lastNavLocked = locked
            HookGuard.info("BRIDGE.NAV_LOCK locked=$locked flags=0x${flags.toString(16)}")
        }.onFailure {
            OplusCompatAdapter.record("ui.navLock", OplusCompatAdapter.Status.MISSING, it.javaClass.simpleName)
            HookGuard.warn("BRIDGE.NAV_LOCK failed (locked=$locked)", it)
        }
    }

    override fun showNativeDesktop() {
        val organizer = shellTaskOrganizer
        if (organizer != null) {
            val reorderedHome = runCatching {
                val homeToken = resolveHomeToken(organizer) ?: return@runCatching false
                val wct = newWindowContainerTransaction() ?: return@runCatching false
                XposedHelpers.callMethod(wct, "reorder", homeToken, true)
                applyTransaction(organizer, wct)
                HookGuard.info("BRIDGE.SHOW_DESKTOP via home task")
                true
            }.getOrDefault(false)
            if (reorderedHome) return
        }

        val ctx = appContext() ?: return
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        mainHandler.post {
            runCatching {
                ctx.startActivity(homeIntent)
                HookGuard.info("BRIDGE.SHOW_DESKTOP via ACTION_MAIN/HOME")
            }.onFailure {
                HookGuard.warn("BRIDGE.SHOW_DESKTOP failed", it)
            }
        }
    }

    override fun closeNativeTask(taskId: Int) {
        StageNativeRuntime.forgetClosedTaskMemory(taskId, reason = "bridge_close")
        runCatching {
            val atmClass = Class.forName("android.app.ActivityTaskManager")
            val service = XposedHelpers.callStaticMethod(atmClass, "getService")
            val removed = XposedHelpers.callMethod(service, "removeTask", taskId) as? Boolean ?: false
            HookGuard.info("BRIDGE.CLOSE_TASK task=$taskId removed=$removed")
        }.onFailure {
            HookGuard.warn("BRIDGE.CLOSE_TASK failed for task=$taskId", it)
        }
    }

    /**
     * Query all currently running user tasks from `ShellTaskOrganizer` for crash/restart recovery.
     */
    fun queryLiveRunningTasks(): List<ActivityManager.RunningTaskInfo> {
        val organizer = shellTaskOrganizer ?: return emptyList()
        return runCatching {
            @Suppress("UNCHECKED_CAST")
            val list = if (HyperOsCompat.isAvailable) {
                XposedHelpers.callMethod(organizer, "getRunningTasks", Display.DEFAULT_DISPLAY)
            } else {
                XposedHelpers.callMethod(organizer, "getRunningTasks")
            } as? List<ActivityManager.RunningTaskInfo>
            list.orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun newWindowContainerTransaction(): Any? = runCatching {
        val wctClass = Class.forName("android.window.WindowContainerTransaction")
        wctClass.getDeclaredConstructor().newInstance()
    }.onFailure {
        HookGuard.warn("Failed to instantiate WindowContainerTransaction", it)
    }.getOrNull()

    private fun parkSingleFlexibleTask(taskId: Int) {
        val organizer = shellTaskOrganizer
        if (organizer != null && !OplusCompatAdapter.hasColorOsFlexibleWindow()) {
            val token = resolveTaskToken(organizer, taskId)
            val wct = newWindowContainerTransaction()
            if (token != null && wct != null) {
                runCatching { XposedHelpers.callMethod(wct, "setHidden", token, true) }
                XposedHelpers.callMethod(wct, "reorder", token, false)
                runCatching { applyTransaction(organizer, wct) }
                return
            }
        }
        runCatching {
            val fwmCls = Class.forName("com.oplus.flexiblewindow.FlexibleWindowManager")
            val fwm = XposedHelpers.callStaticMethod(fwmCls, "getInstance")
            val closeEvent = runCatching {
                XposedHelpers.getStaticIntField(fwmCls, "FLEXIBLE_TASK_CLOSE_EVENT")
            }.getOrDefault(2003)
            // Verified signature on ColorOS 17: notifyFlexibleTaskEvent(int taskId, int event, Bundle extra)
            XposedHelpers.callMethod(fwm, "notifyFlexibleTaskEvent", taskId, closeEvent, null)
            HookGuard.info("BRIDGE.PARK_FLEXIBLE task=$taskId event=$closeEvent")
        }.onFailure {
            HookGuard.warn("BRIDGE.PARK_FLEXIBLE failed for task=$taskId", it)
        }
    }

    private fun restoreSingleFlexibleTask(
        organizer: Any,
        task: StageTask,
        boundsOverride: WindowBounds? = null,
    ) {
        if (HyperOsCompat.isAvailable && isTaskCurrentlyFlexibleBounds(organizer, task.taskId)) {
            val restoredLive = runCatching {
                val token = resolveTaskToken(organizer, task.taskId) ?: return@runCatching false
                val transaction = newWindowContainerTransaction() ?: return@runCatching false
                setHyperOsRestoreFrame(transaction, token, task, boundsOverride)
                applyTransaction(organizer, transaction)
                true
            }.onFailure { HookGuard.warn("BRIDGE HyperOS live restore failed", it) }.getOrDefault(false)
            if (restoredLive) return
        }
        val memorized = StageNativeRuntime.getMemorizedGeometry(task.taskId, task.packageName)
        val targetBounds = boundsOverride?.takeIf { !it.isEmpty }
            ?: memorized?.bounds?.takeIf { !it.isEmpty }
            ?: task.bounds.takeIf { !it.isEmpty }
            ?: computePrimaryStageBounds(stripVisible = !StageNativeRuntime.recentController.isHiddenByUserSetting)
        val targetScale = if (boundsOverride != null) 1.0f else (memorized?.scale ?: 1.0f)

        val restored = runCatching {
            val options = ActivityOptions.makeBasic()
            val launchMode = resolveLaunchWindowingMode()
            runCatching {
                XposedHelpers.callMethod(
                    options,
                    "setLaunchWindowingMode",
                    launchMode,
                )
            }
            applyLaunchBounds(options, targetBounds, targetScale)

            val atmClass = Class.forName("android.app.ActivityTaskManager")
            val service = XposedHelpers.callStaticMethod(atmClass, "getService")
            val rc = XposedHelpers.callMethod(
                service,
                "startActivityFromRecents",
                task.taskId,
                options.toBundle(),
            ) as? Int ?: -1
            HookGuard.info("BRIDGE.RESTORE_RECENTS task=${task.taskId} bounds=$targetBounds scale=$targetScale rc=$rc")
            rc >= 0
        }.onFailure {
            HookGuard.warn("BRIDGE.RESTORE_RECENTS failed for task=${task.taskId}", it)
        }.getOrDefault(false)

        if (!restored) {
            runCatching {
                val token = resolveTaskToken(organizer, task.taskId) ?: return
                val wct = newWindowContainerTransaction() ?: return
                if (HyperOsCompat.isAvailable) {
                    XposedHelpers.callMethod(wct, "setHidden", token, false)
                    XposedHelpers.callMethod(wct, "setWindowingMode", token, WINDOWING_MODE_FREEFORM)
                    val rect = Rect(targetBounds.left, targetBounds.top, targetBounds.right, targetBounds.bottom)
                    HyperOsCompat.setTaskFrame(wct, token, rect, targetScale)
                }
                XposedHelpers.callMethod(wct, "reorder", token, true)
                applyTransaction(organizer, wct)
                HookGuard.info("BRIDGE.RESTORE_FALLBACK_REORDER task=${task.taskId}")
            }
        }
        // NOTE: Do NOT schedule a second delayed adjustFlexibleTaskFrame here — SystemServerFlexibleHook
        // already applies memorized/widescreen bounds on frame 1 inside collectFlexibleTaskInfo, so a second
        // adjust call only causes a visible flicker.
    }

    private fun setHyperOsRestoreFrame(
        transaction: Any,
        token: Any,
        task: StageTask,
        boundsOverride: WindowBounds?,
    ) {
        val saved = StageNativeRuntime.getMemorizedGeometry(task.taskId, task.packageName)
        val bounds = boundsOverride ?: saved?.bounds ?: task.bounds
        if (!task.isMiniFloating && !bounds.isEmpty) {
            val scale = if (boundsOverride != null) 1f else saved?.scale ?: 1f
            XposedHelpers.callMethod(transaction, "setWindowingMode", token, WINDOWING_MODE_FREEFORM)
            HyperOsCompat.setTaskFrame(transaction, token, Rect(bounds.left, bounds.top, bounds.right, bounds.bottom), scale)
        }
        XposedHelpers.callMethod(transaction, "setHidden", token, false)
        XposedHelpers.callMethod(transaction, "reorder", token, true)
    }

    private fun resolveHomeToken(organizer: Any): Any? = runCatching {
        val homeInfo = if (HyperOsCompat.isAvailable) {
            queryLiveRunningTasks().firstOrNull {
                XposedHelpers.callMethod(it, "getActivityType") == ACTIVITY_TYPE_HOME
            }
        } else {
            XposedHelpers.callMethod(organizer, "getHomeOrRecentsTaskInfo") as? ActivityManager.RunningTaskInfo
        } ?: return null
        XposedHelpers.getObjectField(homeInfo, "token")
    }.getOrNull()

    private fun isTaskCurrentlyFlexibleBounds(organizer: Any, taskId: Int): Boolean = runCatching {
        val info = XposedHelpers.callMethod(organizer, "getRunningTaskInfo", taskId)
            as? ActivityManager.RunningTaskInfo ?: return false
        if (HyperOsCompat.isAvailable) return StageNativeRuntime.extractWindowingMode(info) == WINDOWING_MODE_FREEFORM
        val bounds = StageNativeRuntime.extractBounds(info)
        if (bounds.isEmpty) return false
        val ctx = appContext()
        val snap = ctx?.let { StageLayoutMetrics.resolveDisplaySnapshot(it) }
        val sw = snap?.widthPx ?: 2520
        val sh = snap?.heightPx ?: 1680
        // Flexible tasks have non-fullscreen window bounds (not 0,0..sw,sh)
        !(bounds.left == 0 && bounds.top == 0 && bounds.right == sw && bounds.bottom == sh)
    }.getOrDefault(false)

    private fun resolveTaskToken(organizer: Any, taskId: Int): Any? = runCatching {
        val info = XposedHelpers.callMethod(organizer, "getRunningTaskInfo", taskId)
            as? ActivityManager.RunningTaskInfo ?: return null
        XposedHelpers.getObjectField(info, "token")
    }.getOrNull()

    private fun applyTransaction(organizer: Any, wct: Any) {
        XposedHelpers.callMethod(organizer, "applyTransaction", wct)
    }

    companion object {
        private const val CONCURRENT_HANDOFF_MS = 25L
        private const val WINDOWING_MODE_FREEFORM = 5
        private const val ACTIVITY_TYPE_HOME = 2
        private const val DISABLE_HOME = 0x00200000
        private const val DISABLE_RECENT = 0x01000000
        private const val KEY_LAUNCH_SCENARIO = "androidx.activity.LaunchScenario"
        private const val KEY_LAUNCH_FLEXIBLE_TASK_ID = "androidx.activity.LaunchFlexibleTaskId"
        private const val KEY_FLEXIBLE_LAUNCH_BOUNDS = "androidx.flexible.LaunchBounds"
        private const val KEY_FLEXIBLE_LAUNCH_MAX_BOUNDS = "androidx.flexible.LaunchMaxBounds"
        private const val KEY_FLEXIBLE_LAUNCH_FILLIN_BOUNDS = "androidx.flexible.LaunchFillInBounds"
        private const val KEY_EXTRA_FLEXIBLE_WINDOW_RECT = "androidx.flexible.extraWindowRect"
        private const val KEY_LAUNCH_SCALE = "androidx.activity.LaunchScale"
    }
}
