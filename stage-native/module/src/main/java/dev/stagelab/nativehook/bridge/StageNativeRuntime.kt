package dev.stagelab.nativehook.bridge

import android.app.ActivityManager
import android.app.AndroidAppHelper
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.SurfaceControl
import de.robv.android.xposed.XposedHelpers
import dev.stagelab.nativecore.DockIntegrationController
import dev.stagelab.nativecore.RecentStageController
import dev.stagelab.nativecore.StageRegistry
import dev.stagelab.nativecore.StageSession
import dev.stagelab.nativecore.StageTask
import dev.stagelab.nativecore.StageTransitionController
import dev.stagelab.nativecore.WindowBounds
import dev.stagelab.nativehook.compat.HyperOsCompat
import dev.stagelab.nativehook.ui.StageLayoutMetrics
import dev.stagelab.nativehook.ui.StageModeNotificationHelper
import dev.stagelab.nativehook.ui.dock.StageDockOverlayController
import dev.stagelab.nativehook.ui.strip.RecentStripOverlayController
import dev.stagelab.nativehook.xposed.HookGuard
import dev.stagelab.nativehook.xposed.HyperOsLauncherStartHook
import dev.stagelab.nativehook.xposed.SystemServerFlexibleHook
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-SystemUI runtime coordinator connecting ColorOS native task events to the
 * frozen Stage state machine (`StageTransitionController`) and `ColorOsNativeWindowBridge`.
 */
object StageNativeRuntime {

    const val ACTION_STAGE_CMD = "io.github.luckylca.stagelab.ACTION_STAGE_CMD"

    val registry = StageRegistry()
    val bridge = ColorOsNativeWindowBridge()
    val transitionController = StageTransitionController(registry, bridge)
    val recentController = RecentStageController(transitionController)
    val dockController = DockIntegrationController(transitionController, bridge)

    val stripOverlay: RecentStripOverlayController = RecentStripOverlayController(
        onStageClicked = { stageId ->
            dockOverlay.dismissAppSearchIfShowing()
            val session = recentController.onStageThumbnailClicked(stageId)
            // Update strip click bindings IMMEDIATELY (using cached snapshots) so rapid consecutive
            // taps on Slot 1 switch back and forth instantaneously with zero dead-time!
            updateStripUiImmediate(session)
        },
        onStageDraggedToCenter = { stageId ->
            dockOverlay.dismissAppSearchIfShowing()
            val session = recentController.onStageTaskDraggedToCenter(stageId)
            maybeScheduleTwoWindowSideBySide(session)
            updateStripUi(session)
        },
        onLeftEdgeSwipeReveal = {
            recentController.onLeftEdgeSwipeReveal()
            updateStripUi(registry.snapshot())
        },
    )

    val dockOverlay: StageDockOverlayController = StageDockOverlayController(
        onDockAppClicked = { pkg ->
            val existing = registry.findStageByPackage(pkg)
            if (existing == null) {
                pendingLaunches[pkg] = false to System.currentTimeMillis()
            } else {
                pendingLaunches.remove(pkg)
            }
            val session = dockController.onDockAppClicked(pkg)
            updateStripUiImmediate(session)
        },
        onDockAppDraggedToCenter = { pkg ->
            mergePackageFromDockOrCommand(pkg)
        },
        onDockAppDroppedOnStage = { pkg, targetStageId ->
            // Switch to the target workspace first and wait deterministically for BRIDGE.SWITCH_SHOW
            // to reveal/restore its existing tasks before launching or merging the dropped app.
            cancelPendingTileLayouts()
            val switched = recentController.onStageThumbnailClicked(targetStageId)
            updateStripUiImmediate(switched)
            pendingLaunches[pkg] = true to System.currentTimeMillis()
            bridge.runAfterSwitchShow {
                if (stageManagerEnabled && !isDeviceLocked && registry.getActiveStage()?.stageId == targetStageId) {
                    mergePackageFromDockOrCommand(pkg)
                } else {
                    pendingLaunches.remove(pkg)
                }
            }
        },
        findRecentStageAtPoint = { rawX, rawY -> stripOverlay.findStageIdAtScreenPoint(rawX, rawY) },
        onHoverRecentStage = { stageId -> stripOverlay.highlightHoverStage(stageId) },
        onRecentStageClickedFromSearch = { stageId ->
            cancelPendingTileLayouts()
            val session = recentController.onStageThumbnailClicked(stageId)
            updateStripUiImmediate(session)
        },
        onBottomSwipeReveal = {
            dockController.onBottomSwipeReveal()
            updateStripUi(registry.snapshot())
        },
    )

    private var pendingTileRunnable: Runnable? = null
    private var pendingTileVerifyRunnable: Runnable? = null
    private val stagesNeedingTileConverge = ConcurrentHashMap.newKeySet<String>()

    init {
        bridge.shouldShowIncomingTask = { taskId ->
            registry.getActiveStage()?.containsTask(taskId) == true
        }
        bridge.incomingLiveTileBoundsProvider = { taskId, initialIncomingRegularIds ->
            resolveLiveTileOverrideDuringSwitchShow(taskId, initialIncomingRegularIds)
        }
        bridge.onSwitchShowCompleted = { initialIncomingRegularIds ->
            reconcileActiveStageAfterSwitchShow(initialIncomingRegularIds)
        }
    }

    private fun mergePackageFromDockOrCommand(pkg: String): StageSession {
        cancelPendingTileLayouts()
        val beforeActiveId = registry.getActiveStage()?.stageId
        val beforeTaskIds = registry.getActiveStage()?.taskIds?.toSet().orEmpty()
        pendingLaunches[pkg] = true to System.currentTimeMillis()
        val session = dockController.onDockAppDraggedToCenter(pkg)
        val afterActive = session.activeStage
        val mergedSynchronously = afterActive != null && (
            afterActive.stageId != beforeActiveId ||
                afterActive.taskIds.any { it !in beforeTaskIds }
            )
        if (mergedSynchronously) {
            // Existing task already present in Active Stage -> no new onTaskAppeared will arrive.
            pendingLaunches.remove(pkg)
            maybeScheduleTwoWindowSideBySide(session)
        } else if (afterActive?.tasks?.any { it.packageName == pkg } == true) {
            pendingLaunches.remove(pkg)
        }
        updateStripUiImmediate(session)
        return session
    }

    private fun resolveLiveTileOverrideDuringSwitchShow(
        taskId: Int,
        initialIncomingRegularIds: List<Int>,
    ): WindowBounds? {
        val active = registry.getActiveStage() ?: return null
        val regularTasks = active.tasks.filterNot { it.isMiniFloating }
        if (regularTasks.size !in 2..3) return null
        val currentRegularIds = regularTasks.map { it.taskId }
        // Recompute multi-column bounds during SWITCH_SHOW if active regular membership changed
        // mid-transition OR if an earlier auto-tile was parked before converging, preserving manual sizes otherwise.
        if (currentRegularIds == initialIncomingRegularIds && !stagesNeedingTileConverge.contains(active.stageId)) {
            return null
        }
        val idx = regularTasks.indexOfFirst { it.taskId == taskId }
        if (idx < 0) return null
        return bridge.computeMultiColumnBounds(
            count = regularTasks.size,
            stripVisible = !recentController.isHiddenByUserSetting,
        ).getOrNull(idx)
    }

    private fun reconcileActiveStageAfterSwitchShow(initialIncomingRegularIds: List<Int>) {
        val session = registry.snapshot()
        val active = session.activeStage ?: return
        val regularIds = active.tasks.filterNot { it.isMiniFloating }.map { it.taskId }
        val needsTile = regularIds.size >= 2 &&
            (regularIds != initialIncomingRegularIds || stagesNeedingTileConverge.contains(active.stageId))
        if (needsTile) {
            maybeScheduleTwoWindowSideBySide(session, initialDelayMs = 60L)
        }
    }

    private val receiverRegistered = AtomicBoolean(false)

    @Volatile
    private var isDeviceLocked = false

    @Volatile
    private var stageManagerEnabled = true

    fun isStageManagerEnabled(): Boolean = stageManagerEnabled

    @Volatile
    private var lastSyncedSysEnabled: Boolean? = null

    private var lastSyncedHyperOsBounds: WindowBounds? = null

    private fun syncHyperOsLauncher() {
        if (!HyperOsCompat.isAvailable || !receiverRegistered.get()) return
        val context = AndroidAppHelper.currentApplication()?.applicationContext ?: return
        val bounds = if (stageManagerEnabled && !isDeviceLocked) {
            bridge.computePrimaryStageBounds(stripVisible = !recentController.isHiddenByUserSetting)
        } else WindowBounds.EMPTY
        if (lastSyncedHyperOsBounds == bounds) return
        runCatching {
            context.sendBroadcast(Intent(HyperOsLauncherStartHook.ACTION_SYNC).apply {
                setPackage("android")
                if (!bounds.isEmpty) putExtra("bounds", Rect(bounds.left, bounds.top, bounds.right, bounds.bottom))
            })
            lastSyncedHyperOsBounds = bounds
        }.onFailure { HookGuard.warn("HyperOS launcher bounds sync failed", it) }
    }

    private fun syncSystemServerStageMode(context: Context?, enabled: Boolean) {
        if (context == null || lastSyncedSysEnabled == enabled) return
        lastSyncedSysEnabled = enabled
        runCatching {
            context.sendBroadcast(
                Intent(dev.stagelab.nativehook.xposed.SystemServerFlexibleHook.ACTION_STAGE_MODE_SYNC).apply {
                    putExtra("enabled", enabled)
                },
            )
            HookGuard.info("SYS_STAGE_MODE_SYNC sent enabled=$enabled")
        }
    }

    /** Experimental real-time live SurfaceControl mirroring in the left Recent Strip (default ON). */
    @Volatile
    var livePreviewEnabled = true

    private val taskLeashes = ConcurrentHashMap<Int, SurfaceControl>()

    fun registerTaskLeash(taskId: Int, leash: SurfaceControl) {
        if (taskId > 0 && leash.isValid) {
            taskLeashes[taskId] = leash
        }
    }

    fun getTaskLeash(taskId: Int): SurfaceControl? =
        taskLeashes[taskId]?.takeIf { it.isValid }

    data class SavedGeometry(
        val bounds: WindowBounds,
        val scale: Float = 1.0f,
        val userCustomized: Boolean = false,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val taskGeometryMemory = ConcurrentHashMap<Pair<Boolean, Int>, SavedGeometry>()
    private val pkgGeometryMemory = ConcurrentHashMap<Pair<Boolean, String>, SavedGeometry>()
    private val stageOrientedLandscape = ConcurrentHashMap<String, Boolean>()
    private val stageDisplaySizes = ConcurrentHashMap<String, Pair<Int, Int>>()
    private val taskAppearedAtMs = ConcurrentHashMap<Int, Long>()
    private val lastPromotedAtMs = ConcurrentHashMap<Int, Long>()
    private val recentlyClosedTaskUntilMs = ConcurrentHashMap<Int, Long>()
    @Volatile
    private var lastHomeGestureAtMs: Long = 0L
    @Volatile
    private var programmaticTransitionUntilMs: Long = 0L
    @Volatile
    private var magicAnimationBusyUntilMs: Long = 0L
    @Volatile
    private var lastKnownDisplayKey: String = ""
    private val displayListenerRegistered = AtomicBoolean(false)

    private val relayoutActivePass1 = Runnable {
        val ctx = runCatching { AndroidAppHelper.currentApplication()?.applicationContext }.getOrNull() ?: return@Runnable
        if (!isDeviceLocked && stageManagerEnabled) {
            relayoutActiveStageForOrientation(ctx, passName = "pass1", onlyFixUnconverged = false)
        }
    }
    private val relayoutActivePass2 = Runnable {
        val ctx = runCatching { AndroidAppHelper.currentApplication()?.applicationContext }.getOrNull() ?: return@Runnable
        if (!isDeviceLocked && stageManagerEnabled) {
            relayoutActiveStageForOrientation(ctx, passName = "pass2", onlyFixUnconverged = true)
        }
    }
    private val relayoutActivePass3 = Runnable {
        val ctx = runCatching { AndroidAppHelper.currentApplication()?.applicationContext }.getOrNull() ?: return@Runnable
        if (!isDeviceLocked && stageManagerEnabled) {
            relayoutActiveStageForOrientation(ctx, passName = "pass3", onlyFixUnconverged = true)
        }
    }

    private fun resolveDisplaySnap(context: Context? = null): StageLayoutMetrics.DisplaySnapshot? {
        val ctx = context ?: runCatching { AndroidAppHelper.currentApplication()?.applicationContext }.getOrNull()
        return ctx?.let { StageLayoutMetrics.resolveDisplaySnapshot(it) }
    }

    fun isCurrentLandscape(): Boolean {
        val snap = resolveDisplaySnap()
        val sw = snap?.widthPx ?: 2520
        val sh = snap?.heightPx ?: 1680
        return sw >= sh
    }

    private fun computeLayoutTargetsForTasks(
        tasks: List<StageTask>,
        snap: StageLayoutMetrics.DisplaySnapshot,
        stripVisible: Boolean,
    ): Map<Int, WindowBounds> {
        val screenW = snap.widthPx
        val screenH = snap.heightPx
        val density = snap.density
        val metrics = StageLayoutMetrics.compute(
            screenW = screenW,
            screenH = screenH,
            density = density,
            stripVisible = stripVisible,
            safeLeftPx = snap.safeLeftPx,
            safeTopPx = snap.safeTopPx,
            safeRightPx = snap.safeRightPx,
            safeBottomPx = snap.safeBottomPx,
        )
        val regular = tasks.filterNot { it.isMiniFloating }
        val result = HashMap<Int, WindowBounds>(tasks.size)

        if (regular.size == 1) {
            result[regular[0].taskId] = metrics.mainStageBounds
        } else if (regular.size in 2..3) {
            val tiled = StageLayoutMetrics.computeTiledBounds(metrics, regular.size)
            regular.forEachIndexed { idx, t ->
                tiled.getOrNull(idx)?.let { result[t.taskId] = it }
            }
        } else if (regular.size >= 4) {
            val baseCols = StageLayoutMetrics.computeTiledBounds(metrics, 2)
            regular.forEachIndexed { idx, t ->
                val base = baseCols[idx % baseCols.size]
                val step = (idx / baseCols.size) * (28f * density).toInt()
                val l = (base.left + step).coerceAtMost(base.right - (220f * density).toInt())
                val tp = (base.top + step).coerceAtMost(base.bottom - (220f * density).toInt())
                result[t.taskId] = WindowBounds(l, tp, base.right, base.bottom)
            }
        }

        // Clamp mini floating windows inside the new rotated viewport so they never fall off-screen.
        val miniTasks = tasks.filter { it.isMiniFloating }
        for (mt in miniTasks) {
            val b = mt.bounds
            if (!b.isEmpty) {
                val mw = b.width.coerceIn((180f * density).toInt(), (screenW * 0.65f).toInt())
                val mh = b.height.coerceIn((180f * density).toInt(), (screenH * 0.65f).toInt())
                val nl = b.left.coerceIn(metrics.safeLeftPx, (screenW - mw - metrics.safeRightPx).coerceAtLeast(0))
                val nt = b.top.coerceIn(
                    maxOf((28f * density).toInt(), metrics.safeTopPx),
                    (screenH - mh - (96f * density).toInt() - metrics.extraNavBottomPx).coerceAtLeast(0),
                )
                result[mt.taskId] = WindowBounds(nl, nt, nl + mw, nt + mh)
            }
        }
        return result
    }

    fun computeIncomingStageOrientationOverrides(incomingTasks: List<StageTask>): Map<Int, WindowBounds> {
        if (incomingTasks.isEmpty()) return emptyMap()
        val first = incomingTasks.firstOrNull() ?: return emptyMap()
        val stageId = registry.findStageIdForTask(first.taskId) ?: return emptyMap()
        val curLand = isCurrentLandscape()
        val recordedLand = stageOrientedLandscape[stageId]
        val snap = resolveDisplaySnap() ?: return emptyMap()
        val sizeChanged = HyperOsCompat.isAvailable && stageDisplaySizes[stageId]?.let {
            it != (snap.widthPx to snap.heightPx)
        } == true
        if (!sizeChanged && (recordedLand == null || recordedLand == curLand)) return emptyMap()
        return computeLayoutTargetsForTasks(
            tasks = incomingTasks,
            snap = snap,
            stripVisible = !recentController.isHiddenByUserSetting,
        )
    }

    fun markIncomingStageOriented(incomingTasks: List<StageTask>) {
        val first = incomingTasks.firstOrNull() ?: return
        val stageId = registry.findStageIdForTask(first.taskId) ?: return
        rememberStageDisplay(stageId)
    }

    private fun rememberStageDisplay(stageId: String, snap: StageLayoutMetrics.DisplaySnapshot? = resolveDisplaySnap()) {
        if (snap == null) return
        stageOrientedLandscape[stageId] = snap.widthPx >= snap.heightPx
        if (HyperOsCompat.isAvailable) stageDisplaySizes[stageId] = snap.widthPx to snap.heightPx
    }

    private fun relayoutActiveStageForOrientation(
        context: Context,
        passName: String,
        onlyFixUnconverged: Boolean = false,
    ) {
        val session = registry.snapshot()
        val active = session.activeStage ?: return
        val snap = StageLayoutMetrics.resolveDisplaySnapshot(context)
        val curLand = snap.widthPx >= snap.heightPx
        rememberStageDisplay(active.stageId, snap)

        val visibleTasks = active.tasks.filterNot { isTaskTuckedFloatHandle(it.taskId) }
        if (visibleTasks.isEmpty()) return
        val targets = computeLayoutTargetsForTasks(
            tasks = visibleTasks,
            snap = snap,
            stripVisible = !recentController.isHiddenByUserSetting,
        )
        val liveMap = if (onlyFixUnconverged) {
            bridge.queryLiveRunningTasks().associateBy { it.taskId }
        } else {
            emptyMap()
        }
        markProgrammaticTransition(1_000L)
        var adjusted = 0
        for (t in visibleTasks) {
            val targetB = targets[t.taskId] ?: continue
            if (onlyFixUnconverged) {
                val info = liveMap[t.taskId]
                if (info != null && isTaskFrameConverged(info, targetB, isMini = t.isMiniFloating)) {
                    continue
                }
            }
            if (!t.isMiniFloating) {
                taskGeometryMemory[curLand to t.taskId] = SavedGeometry(targetB, 1.0f, userCustomized = false)
                bridge.adjustFlexibleTaskFrame(t.taskId, targetB, 1.0f)
                adjusted++
            } else if (targetB != t.bounds) {
                bridge.adjustFlexibleTaskFrame(t.taskId, targetB, 1.0f)
                adjusted++
            }
        }
        if (!onlyFixUnconverged || adjusted > 0) {
            HookGuard.info(
                "ROTATION.RELAYOUT($passName) stage=${active.stageId} size=${snap.widthPx}x${snap.heightPx} " +
                    "land=$curLand adjusted=$adjusted tasks=${visibleTasks.map { it.taskId }}",
            )
        }
    }

    private fun handleDisplayGeometryChanged(context: Context) {
        val snap = StageLayoutMetrics.resolveDisplaySnapshot(context)
        val key = "${snap.widthPx}x${snap.heightPx}"
        val sizeChanged = key != lastKnownDisplayKey
        lastKnownDisplayKey = key

        stripOverlay.onDisplayConfigChanged(context)
        dockOverlay.onDisplayConfigChanged(context)
        updateStripUi(registry.snapshot())

        if (sizeChanged && stageManagerEnabled && !isDeviceLocked) {
            mainHandler.removeCallbacks(relayoutActivePass1)
            mainHandler.removeCallbacks(relayoutActivePass2)
            mainHandler.removeCallbacks(relayoutActivePass3)
            mainHandler.postDelayed(relayoutActivePass1, 260L)
            mainHandler.postDelayed(relayoutActivePass2, 780L)
            mainHandler.postDelayed(relayoutActivePass3, 1_250L)
        }
    }

    fun isMagicAnimationBusy(): Boolean = SystemClock.uptimeMillis() < magicAnimationBusyUntilMs

    private val refreshAfterMagicAnimation = Runnable {
        if (!stageManagerEnabled || isDeviceLocked || !HookGuard.isActive()) return@Runnable
        val ctx = runCatching { AndroidAppHelper.currentApplication()?.applicationContext }.getOrNull() ?: return@Runnable
        val session = registry.snapshot()
        stripOverlay.update(
            context = ctx,
            session = session,
            hidden = recentController.isHiddenByUserSetting,
            tempRevealed = recentController.isTemporarilyRevealed,
        )
        stripOverlay.refreshSnapshotsForTasks(ctx, session.visibleRecentStages.flatMap { it.tasks })
        dockOverlay.update(
            context = ctx,
            session = session,
            enabled = stageManagerEnabled,
            hidden = dockController.isDockHiddenBySetting,
            tempRevealed = dockController.isDockTemporarilyRevealed,
        )
    }

    fun markMagicAnimationBusy() {
        magicAnimationBusyUntilMs = SystemClock.uptimeMillis() + 500L
        mainHandler.removeCallbacks(refreshAfterMagicAnimation)
        mainHandler.postAtTime(refreshAfterMagicAnimation, magicAnimationBusyUntilMs)
    }

    fun markProgrammaticTransition(durationMs: Long = 1_200L) {
        val until = System.currentTimeMillis() + durationMs
        if (until > programmaticTransitionUntilMs) {
            programmaticTransitionUntilMs = until
        }
    }

    /**
     * Tracks pending programmatic launches: packageName -> Pair(mergeIntoActive, timestampMs).
     * Expires after 8 seconds so unrelated manual launches are never misclassified.
     */
    private val pendingLaunches = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private val pendingMiniLaunches = ConcurrentHashMap<String, Long>()
    private val tuckedFloatHandleTaskIds = java.util.Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())

    fun isTaskTuckedFloatHandle(taskId: Int): Boolean = tuckedFloatHandleTaskIds.contains(taskId)

    fun isTuckedFloatHandleTaskInfo(taskInfo: ActivityManager.RunningTaskInfo): Boolean {
        if (HyperOsCompat.isAvailable) return HyperOsCompat.isPinned(taskInfo)
        val extra = extractOplusExtraBundle(taskInfo)
        if (extra != null) {
            if (extra.getInt("flexible_state", 1) == 4) return true
            if (extra.getInt("state", 1) == 4) return true
            if (extra.getBoolean("is_float_handle", false)) return true
        }
        return false
    }

    fun getMemorizedGeometry(taskId: Int, packageName: String): SavedGeometry? {
        val land = isCurrentLandscape()
        return taskGeometryMemory[land to taskId] ?: pkgGeometryMemory[land to packageName]
    }

    fun attachOrganizerIfNeeded(organizer: Any) {
        val alreadySame = bridge.getShellTaskOrganizer() === organizer
        bridge.attachShellTaskOrganizer(organizer)
        ensureCommandReceiverRegistered()
        if (alreadySame) return
        dev.stagelab.nativehook.compat.OplusCompatAdapter.record(
            "ui.shellTaskOrganizer",
            dev.stagelab.nativehook.compat.OplusCompatAdapter.Status.HIT,
            organizer.javaClass.simpleName,
        )
        val fwmOk = dev.stagelab.nativehook.compat.OplusCompatAdapter.hasColorOsFlexibleWindow()
        dev.stagelab.nativehook.compat.OplusCompatAdapter.record(
            "ui.flexibleWindowManager",
            if (fwmOk) dev.stagelab.nativehook.compat.OplusCompatAdapter.Status.HIT
            else dev.stagelab.nativehook.compat.OplusCompatAdapter.Status.MISSING,
            if (fwmOk) "FlexibleWindowManager" else "unavailable",
        )
        dev.stagelab.nativehook.compat.OplusCompatAdapter.record(
            "ui.windowMode",
            if (fwmOk) dev.stagelab.nativehook.compat.OplusCompatAdapter.Status.HIT
            else dev.stagelab.nativehook.compat.OplusCompatAdapter.Status.FALLBACK,
            when {
                fwmOk -> "ColorOS Flexible (100)"
                HyperOsCompat.isAvailable -> "HyperOS Freeform (5)"
                else -> "AOSP Freeform (5)"
            },
        )
        dev.stagelab.nativehook.compat.OplusCompatAdapter.persistProbesToFile(
            dev.stagelab.nativehook.compat.OplusCompatAdapter.UI_DIAG_PATH,
        )
    }

    private fun ensureCommandReceiverRegistered() {
        val ctx = runCatching { AndroidAppHelper.currentApplication()?.applicationContext }.getOrNull()
        if (ctx != null && displayListenerRegistered.compareAndSet(false, true)) {
            runCatching {
                val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                dm?.registerDisplayListener(
                    object : DisplayManager.DisplayListener {
                        override fun onDisplayAdded(displayId: Int) = Unit
                        override fun onDisplayRemoved(displayId: Int) = Unit
                        override fun onDisplayChanged(displayId: Int) {
                            if (displayId != Display.DEFAULT_DISPLAY || isDeviceLocked) return
                            val snap = StageLayoutMetrics.resolveDisplaySnapshot(ctx)
                            val key = "${snap.widthPx}x${snap.heightPx}"
                            if (key != lastKnownDisplayKey) {
                                HookGuard.info("LIFECYCLE DisplayListener size changed $lastKnownDisplayKey -> $key")
                                handleDisplayGeometryChanged(ctx)
                            }
                        }
                    },
                    mainHandler,
                )
            }.onFailure {
                displayListenerRegistered.set(false)
            }
        }
        if (!receiverRegistered.compareAndSet(false, true)) return
        if (ctx == null) {
            receiverRegistered.set(false)
            return
        }
        val m = ctx.resources.displayMetrics
        if (lastKnownDisplayKey.isEmpty()) {
            lastKnownDisplayKey = "${m.widthPixels}x${m.heightPixels}"
        }
        try {
            val filter = IntentFilter().apply {
                addAction(ACTION_STAGE_CMD)
                addAction(dev.stagelab.nativehook.xposed.SystemServerFlexibleHook.ACTION_SIDEBAR_MINI_HINT)
                addAction(dev.stagelab.nativehook.xposed.SystemServerFlexibleHook.ACTION_TUCKED_TASKS_SYNC)
            }
            ctx.registerReceiver(commandReceiver, filter, Context.RECEIVER_EXPORTED)
            if (HyperOsCompat.isAvailable) {
                ctx.registerReceiver(
                    object : BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) {
                            lastSyncedHyperOsBounds = null
                            syncHyperOsLauncher()
                        }
                    },
                    IntentFilter(HyperOsLauncherStartHook.ACTION_REQUEST_SYNC),
                    "android.permission.STATUS_BAR_SERVICE",
                    null,
                    Context.RECEIVER_EXPORTED,
                )
            }
            ctx.registerReceiver(
                gestureCloseReceiver,
                IntentFilter(SystemServerFlexibleHook.ACTION_GESTURE_WINDOW_CLOSED),
                "android.permission.MANAGE_ACTIVITY_TASKS",
                null,
                Context.RECEIVER_EXPORTED,
            )

            // N7 System lifecycle awareness: hide strip on lockscreen, restore on unlock, adapt on rotation.
            val sysFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_CONFIGURATION_CHANGED)
            }
            ctx.registerReceiver(systemLifecycleReceiver, sysFilter, Context.RECEIVER_EXPORTED)
            HookGuard.info("Registered N6/N7 command & system lifecycle receivers")
        } catch (t: Throwable) {
            receiverRegistered.set(false)
            HookGuard.warn("Failed to register receivers", t)
        }
    }

    private val systemLifecycleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            HookGuard.safeRun("SystemLifecycleReceiver.onReceive") {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        isDeviceLocked = true
                        syncHyperOsLauncher()
                        stripOverlay.detach()
                        dockOverlay.detach()
                        bridge.setSystemNavigationLocked(false)
                        HookGuard.info("LIFECYCLE screen off -> Recent Strip & Dock hidden")
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        isDeviceLocked = false
                        // Reset sync cache on unlock and schedule a 2.5s confirmation sync so
                        // ColorOS boot-time broadcast throttling can never drop the exit notification!
                        lastSyncedAppEnabled = null
                        lastSyncedSysEnabled = null
                        updateStripUi(registry.snapshot())
                        mainHandler.postDelayed({
                            if (!isDeviceLocked && stageManagerEnabled) {
                                val c = runCatching { AndroidAppHelper.currentApplication()?.applicationContext }.getOrNull()
                                if (c != null) {
                                    lastSyncedAppEnabled = null
                                    syncAppState(c, true)
                                }
                            }
                        }, 2_500L)
                        HookGuard.info("LIFECYCLE unlocked -> Recent Strip & standalone notification restored")
                    }
                    Intent.ACTION_CONFIGURATION_CHANGED -> {
                        if (!isDeviceLocked) {
                            val c = context ?: AndroidAppHelper.currentApplication()?.applicationContext
                            if (c != null) {
                                handleDisplayGeometryChanged(c)
                            }
                            HookGuard.info("LIFECYCLE config/rotation changed -> Stage, Recent Strip, Dock & AppSearch re-laid out")
                        }
                    }
                }
            }
        }
    }

    private val gestureCloseReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!stageManagerEnabled || intent?.action != SystemServerFlexibleHook.ACTION_GESTURE_WINDOW_CLOSED) return
            HookGuard.safeRun("GestureCloseReceiver.onReceive") {
                val taskId = intent.getIntExtra("taskId", -1)
                val pkg = intent.getStringExtra("pkg").orEmpty()
                if (taskId > 0 && isManagedUserApp(pkg)) {
                    onNativeWindowClose(taskId, reason = "gesture_close", pkgHint = pkg, notifySystemServer = false)
                }
            }
        }
    }

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == dev.stagelab.nativehook.xposed.SystemServerFlexibleHook.ACTION_SIDEBAR_MINI_HINT) {
                val miniPkg = intent.getStringExtra("pkg").orEmpty()
                if (miniPkg.isNotBlank()) {
                    pendingMiniLaunches[miniPkg] = System.currentTimeMillis()
                    HookGuard.info("SIDEBAR_MINI_HINT received pkg=$miniPkg")
                }
                return
            }
            if (action == dev.stagelab.nativehook.xposed.SystemServerFlexibleHook.ACTION_TUCKED_TASKS_SYNC) {
                val ids = intent.getIntArrayExtra("tuckedTaskIds") ?: IntArray(0)
                tuckedFloatHandleTaskIds.clear()
                for (id in ids) {
                    if (id > 0) tuckedFloatHandleTaskIds.add(id)
                }
                HookGuard.info("TUCKED_TASKS_SYNC updated ids=${ids.toList()}")
                return
            }
            if (action != ACTION_STAGE_CMD) return
            HookGuard.safeRun("CommandReceiver.onReceive") {
                handleCommand(intent)
            }
        }
    }

    private fun handleCommand(intent: Intent) {
        val cmd = intent.getStringExtra("cmd").orEmpty()
        val pkg = intent.getStringExtra("pkg").orEmpty()
        val stageId = intent.getStringExtra("stageId").orEmpty()
        val taskId = intent.getIntExtra("taskId", -1)

        HookGuard.info("CMD received: cmd=$cmd pkg=$pkg stageId=$stageId taskId=$taskId")
        val session: StageSession = when (cmd) {
            "dump" -> registry.snapshot()
            "launch" -> {
                dockOverlay.dismissAppSearchIfShowing()
                if (pkg.isNotBlank()) {
                    pendingLaunches[pkg] = false to System.currentTimeMillis()
                    dockController.onDockAppClicked(pkg)
                } else {
                    registry.snapshot()
                }
            }
            "merge" -> {
                dockOverlay.dismissAppSearchIfShowing()
                when {
                    taskId > 0 -> {
                        val s = transitionController.mergeExistingTaskIntoActiveStage(taskId)
                        maybeScheduleTwoWindowSideBySide(s)
                        s
                    }
                    pkg.isNotBlank() -> mergePackageFromDockOrCommand(pkg)
                    else -> registry.snapshot()
                }
            }
            "merge_hint" -> {
                if (pkg.isNotBlank()) {
                    pendingLaunches[pkg] = true to System.currentTimeMillis()
                }
                registry.snapshot()
            }
            "switch" -> {
                dockOverlay.dismissAppSearchIfShowing()
                if (stageId.isNotBlank()) {
                    recentController.onStageThumbnailClicked(stageId)
                } else {
                    registry.snapshot()
                }
            }
            "switch_next" -> {
                dockOverlay.dismissAppSearchIfShowing()
                recentController.onFourFingerSwipeNext()
            }
            "minimize" -> {
                if (taskId > 0) dockController.onWindowMenuMinimize(taskId) else registry.snapshot()
            }
            "close" -> {
                if (taskId > 0) {
                    cancelPendingTileLayouts()
                    forgetClosedTaskMemory(taskId, pkgHint = pkg.takeIf { it.isNotBlank() }, reason = "cmd_close")
                    dockController.onWindowMenuClose(taskId)
                } else {
                    registry.snapshot()
                }
            }
            "enable_module" -> {
                stageManagerEnabled = true
                lastSyncedAppEnabled = null
                lastSyncedSysEnabled = null
                syncFromLiveOrganizer()
            }
            "sync_live" -> syncFromLiveOrganizer()
            "strip_hide" -> {
                val hidden = intent.getBooleanExtra("hidden", false)
                recentController.setHiddenByUserSetting(hidden)
                registry.snapshot()
            }
            "dock_hide" -> {
                val hidden = intent.getBooleanExtra("hidden", false)
                dockController.setDockHiddenBySetting(hidden)
                registry.snapshot()
            }
            "live_preview" -> {
                val enabled = intent.getBooleanExtra("enabled", true)
                livePreviewEnabled = enabled
                if (!enabled) {
                    bridge.flushOffscreenParkedTasksToHidden(registry.snapshot().allRecentStages.flatMap { it.tasks })
                }
                HookGuard.info("LIVE_PREVIEW toggled enabled=$enabled")
                registry.snapshot()
            }
            "diag" -> {
                val ctx = runCatching { AndroidAppHelper.currentApplication()?.applicationContext }.getOrNull()
                if (ctx != null) {
                    val lines = ArrayList(
                        dev.stagelab.nativehook.compat.OplusCompatAdapter.getAllProbes().values.map {
                            "${it.key}|${it.status.name}|${it.detail}"
                        },
                    )
                    runCatching {
                        ctx.sendBroadcast(
                            Intent("io.github.luckylca.stagelab.ACTION_UI_DIAG_RESPONSE").apply {
                                setPackage("io.github.luckylca.stagelab")
                                putStringArrayListExtra("probes", lines)
                            },
                        )
                    }
                }
                registry.snapshot()
            }
            "disable_module" -> {
                stageManagerEnabled = false
                bridge.restoreAllOffscreenLeashes()
                registry.clear()
                pendingLaunches.clear()
                stripOverlay.detach()
                dockOverlay.detach()
                bridge.setSystemNavigationLocked(false)
                bridge.notifyLauncherBackdrop(false)
                runCatching {
                    AndroidAppHelper.currentApplication()?.applicationContext?.let {
                        syncAppState(it, false)
                    }
                }
                registry.snapshot()
            }
            "reset" -> {
                registry.clear()
                pendingLaunches.clear()
                stripOverlay.detach()
                bridge.notifyLauncherBackdrop(false)
                registry.snapshot()
            }
            else -> {
                HookGuard.warn("Unknown CMD: $cmd")
                registry.snapshot()
            }
        }
        logSession("CMD_RESULT($cmd)", session)
        updateStripUi(session)
    }

    fun onNativeTaskAppeared(taskInfo: ActivityManager.RunningTaskInfo) {
        if (!stageManagerEnabled) return
        val pkg = resolvePkg(taskInfo)
        if (!isManagedUserApp(pkg)) return

        taskAppearedAtMs[taskInfo.taskId] = System.currentTimeMillis()
        recentlyClosedTaskUntilMs.remove(taskInfo.taskId)
        val hasExplicitPending = pendingLaunches.containsKey(pkg)
        val mergeFlag = consumePendingMergeFlag(pkg)
        val isMiniLaunch = consumePendingMiniFlag(pkg) ||
            (!hasExplicitPending && registry.getActiveStage() != null && isMiniTaskInfo(taskInfo))
        val stageTask = toStageTask(taskInfo, pkg).copy(isMiniFloating = isMiniLaunch)
        val effectiveMerge = mergeFlag || (isMiniLaunch && registry.getActiveStage() != null)

        // Safety net: if a task parked off-screen for live preview regains focus natively,
        // immediately restore its SurfaceControl leash to its real on-screen origin!
        if (stageTask.isVisible && isTaskFocused(taskInfo)) {
            bridge.restoreOffscreenLeashIfParked(taskInfo.taskId)
        }
        val session = transitionController.onNativeTaskAppeared(stageTask, mergeIntoActive = effectiveMerge)
        if (isTaskFocused(taskInfo)) {
            transitionController.onNativeTaskFocused(taskInfo.taskId)
        }
        session.activeStageId?.let { rememberStageDisplay(it) }

        // Only auto-tile regular merged windows; Smart Sidebar / mini floating windows keep their
        // own floating position & scale on top of the workspace without disturbing tiled windows.
        if (mergeFlag && !isMiniLaunch) {
            maybeScheduleTwoWindowSideBySide(session)
        }

        // If an app was launched fullscreen from outside (e.g. notification shade / deep link) while
        // Stage Manager is enabled, seamlessly promote it into a widescreen Flexible Stage window.
        if (stageManagerEnabled && isFullscreenTask(stageTask) && isTaskFocused(taskInfo)) {
            promoteIfNotDebounced(taskInfo.taskId, pkg)
        }

        logSession("ON_APPEARED(t=${taskInfo.taskId},merge=$effectiveMerge,mini=$isMiniLaunch)", session)
        updateStripUi(session)
    }

    fun dispatchHyperOsTask(taskInfo: ActivityManager.RunningTaskInfo, vanished: Boolean = false) {
        // Shell callbacks and stage commands must mutate the registry on the same thread.
        val switchPendingAtDispatch = bridge.isSwitchShowPending()
        mainHandler.post {
            HookGuard.safeRun("HyperOS task callback") {
                syncHyperOsLauncher()
                if (vanished) {
                    onNativeTaskVanished(taskInfo)
                    return@safeRun
                }
                if (!stageManagerEnabled || isDeviceLocked ||
                    XposedHelpers.getIntField(taskInfo, "displayId") != Display.DEFAULT_DISPLAY
                ) return@safeRun
                val pkg = resolvePkg(taskInfo)
                if (pkg == HyperOsCompat.LAUNCHER_PACKAGE && isTaskFocused(taskInfo)) {
                    bridge.notifyLauncherBackdrop(true)
                }
                if (!isManagedUserApp(pkg)) return@safeRun
                val taskId = taskInfo.taskId
                val mode = extractWindowingMode(taskInfo)
                val supportedMode = mode == StageTask.WINDOWING_MODE_FREEFORM ||
                    mode == StageTask.WINDOWING_MODE_FULLSCREEN
                val closing = System.currentTimeMillis() < (recentlyClosedTaskUntilMs[taskId] ?: 0L) &&
                    !pendingLaunches.containsKey(pkg)
                val canTakeFocus = supportedMode && !closing && isTaskVisible(taskInfo) &&
                    isTaskFocused(taskInfo) && !HyperOsCompat.isPinned(taskInfo)
                when (transitionController.resolveTaskHandoff(
                    taskId, canTakeFocus, switchPendingAtDispatch || bridge.isSwitchShowPending(),
                )) {
                    StageTransitionController.TaskHandoff.IGNORE -> Unit
                    StageTransitionController.TaskHandoff.UPDATE -> onNativeTaskInfoChanged(taskInfo)
                    StageTransitionController.TaskHandoff.ADOPT -> {
                        dockOverlay.dismissAppSearchIfShowing()
                        onNativeTaskAppeared(taskInfo)
                    }
                    StageTransitionController.TaskHandoff.ACTIVATE_OWNER -> {
                        val owner = registry.findStageForTask(taskId) ?: return@safeRun
                        // Use the saved frame when a native launch brings a parked task forward.
                        transitionController.switchToStage(owner.stageId)
                        updateStripUiImmediate(registry.snapshot())
                    }
                }
            }
        }
    }

    fun onNativeTaskInfoChanged(taskInfo: ActivityManager.RunningTaskInfo) {
        if (!stageManagerEnabled) return
        val pkg = resolvePkg(taskInfo)

        // In desktop-replacement mode (stageManagerEnabled == true), Launcher is our blurred Stage canvas
        // and Home/Recents gestures are locked natively — do not auto-retreat active Stage on Launcher focus.
        if (isLauncherPkg(pkg)) {
            if (!stageManagerEnabled && isTaskFocused(taskInfo) && isTaskVisible(taskInfo)) {
                handleHomeGestureRetreat()
            }
            return
        }

        if (!isManagedUserApp(pkg)) return

        val stageTask = toStageTask(taskInfo, pkg)
        val hasExplicitPending = pendingLaunches.containsKey(pkg)
        if (hasExplicitPending) {
            recentlyClosedTaskUntilMs.remove(taskInfo.taskId)
        }
        val isClosingTeardown = !hasExplicitPending &&
            System.currentTimeMillis() < (recentlyClosedTaskUntilMs[taskInfo.taskId] ?: 0L)
        if (isTuckedFloatHandleTaskInfo(taskInfo)) {
            tuckedFloatHandleTaskIds.add(taskInfo.taskId)
        } else if (stageTask.isVisible && isTaskFocused(taskInfo) && !isClosingTeardown) {
            val raw = extractBounds(taskInfo)
            val snap = resolveDisplaySnap()
            val sw = snap?.widthPx ?: 2520
            val sh = snap?.heightPx ?: 1680
            val offEdge = !raw.isEmpty && ((raw.left >= (sw * 0.72f).toInt() && raw.right > sw + 80) ||
                (raw.right <= (sw * 0.28f).toInt() && raw.left < -80))
            if (!offEdge) {
                tuckedFloatHandleTaskIds.remove(taskInfo.taskId)
                val sc = extractFlexibleScale(taskInfo)
                if (!stageTask.bounds.isEmpty && (!HyperOsCompat.isAvailable || !isFullscreenTask(stageTask))) {
                    val land = isCurrentLandscape()
                    val fitsViewport = stageTask.bounds.right <= sw + 80 &&
                        stageTask.bounds.bottom <= sh + 80
                    if (fitsViewport) {
                        taskGeometryMemory[land to taskInfo.taskId] = SavedGeometry(stageTask.bounds, sc, userCustomized = true)
                    }
                }
            }
        }

        // Safety net: if a task parked off-screen for live preview regains focus natively,
        // immediately restore its SurfaceControl leash to its real on-screen origin!
        if (stageTask.isVisible && isTaskFocused(taskInfo) && !isClosingTeardown) {
            bridge.restoreOffscreenLeashIfParked(taskInfo.taskId)
        }

        // External notification fullscreen launch: park previous active Stage and promote to Stage Manager.
        // (Active Stage drag-to-fullscreen is already intercepted cleanly inside system_server via
        //  canFullscreenTask/stopScaleAndToFullScreen so it never collides with a running transition.)
        if (!HyperOsCompat.isAvailable && stageManagerEnabled && stageTask.isVisible && isTaskFocused(taskInfo) &&
            !isClosingTeardown && isFullscreenTask(stageTask)
        ) {
            val currentActive = registry.getActiveStage()
            val isAlreadyInActiveStage = currentActive != null && currentActive.containsTask(taskInfo.taskId)
            if (!isAlreadyInActiveStage) {
                if (currentActive != null) {
                    val prevTasks = currentActive.tasks
                    registry.deactivateStageToRecentTop(currentActive.stageId)
                    bridge.parkNativeTasks(prevTasks)
                }
                promoteIfNotDebounced(taskInfo.taskId, pkg, maximizeToPrimaryStage = false)
            }
        }

        // Safety net: if a visible focused Flexible Task is not owned by ANY Stage (e.g. a tucked
        // FloatHandle mini-window popped back open without onTaskAppeared, OR a closed Recents task reopened),
        // re-adopt it cleanly while respecting explicit pending launch/merge intent and close cooldown!
        if (stageTask.isVisible && isTaskFocused(taskInfo) && !isClosingTeardown &&
            registry.findStageIdForTask(taskInfo.taskId) == null &&
            !isTaskTuckedFloatHandle(taskInfo.taskId)
        ) {
            val hasActive = registry.getActiveStage() != null
            val explicitMerge = if (hasExplicitPending) consumePendingMergeFlag(pkg) else hasActive
            val adopted = transitionController.onNativeTaskAppeared(
                stageTask.copy(isMiniFloating = !hasExplicitPending && hasActive),
                mergeIntoActive = explicitMerge,
            )
            if (explicitMerge && !hasExplicitPending) {
                // Keep tucked un-docking untouched
            } else if (explicitMerge) {
                maybeScheduleTwoWindowSideBySide(adopted)
            }
            logSession("ON_CHANGED_READOPT(t=${taskInfo.taskId},pkg=$pkg,merge=$explicitMerge)", adopted)
            updateStripUi(adopted)
            return
        }

        var session = transitionController.onNativeTaskInfoChanged(stageTask)
        if (isTaskFocused(taskInfo)) {
            session = transitionController.onNativeTaskFocused(taskInfo.taskId)
        }
        logSession("ON_CHANGED(t=${taskInfo.taskId})", session)
        updateStripUi(session)
    }

    private fun handleHomeGestureRetreat() {
        val now = System.currentTimeMillis()
        if (now < programmaticTransitionUntilMs) return
        if (now - lastHomeGestureAtMs < 600L) return
        val active = registry.getActiveStage() ?: return
        if (active.tasks.isEmpty()) return
        lastHomeGestureAtMs = now

        val tasksToPark = active.tasks
        registry.deactivateStageToRecentTop(active.stageId)
        bridge.parkNativeTasks(tasksToPark)
        val session = registry.snapshot()
        logSession("HOME_GESTURE_RETREAT parked=${tasksToPark.map { it.taskId }}", session)
        updateStripUi(session)
    }

    private fun promoteIfNotDebounced(
        taskId: Int,
        pkg: String,
        maximizeToPrimaryStage: Boolean = false,
    ) {
        val now = System.currentTimeMillis()
        val last = lastPromotedAtMs[taskId] ?: 0L
        if (now - last < 1_500L) return
        lastPromotedAtMs[taskId] = now
        markProgrammaticTransition(1_200L)
        bridge.promoteFullscreenTaskToStage(taskId, pkg, maximizeToPrimaryStage = maximizeToPrimaryStage)
    }

    fun forgetClosedTaskMemory(
        taskId: Int,
        pkgHint: String? = null,
        reason: String,
        notifySystemServer: Boolean = true,
    ) {
        val pkg = pkgHint?.takeIf { it.isNotBlank() }
            ?: registry.findStageForTask(taskId)?.findTask(taskId)?.packageName
            ?: bridge.queryLiveRunningTasks().firstOrNull { it.taskId == taskId }?.let { resolvePkg(it) }
            ?: ""
        if (taskId > 0) {
            taskGeometryMemory.remove(true to taskId)
            taskGeometryMemory.remove(false to taskId)
            taskAppearedAtMs.remove(taskId)
            lastPromotedAtMs.remove(taskId)
            tuckedFloatHandleTaskIds.remove(taskId)
            recentlyClosedTaskUntilMs[taskId] = System.currentTimeMillis() + 2_500L
        }
        if (pkg.isNotBlank()) {
            pkgGeometryMemory.remove(true to pkg)
            pkgGeometryMemory.remove(false to pkg)
            pendingLaunches.remove(pkg)
            pendingMiniLaunches.remove(pkg)
            if (notifySystemServer) {
                runCatching {
                    val ctx = AndroidAppHelper.currentApplication()?.applicationContext
                    ctx?.sendBroadcast(
                        Intent(SystemServerFlexibleHook.ACTION_FORGET_APP_MEMORY).apply {
                            putExtra("pkg", pkg)
                            putExtra("taskId", taskId)
                            putExtra("reason", reason)
                        },
                    )
                }
            }
        }
        HookGuard.info("FORGET_CLOSED_MEMORY task=$taskId pkg=$pkg reason=$reason")
    }

    fun onNativeTaskVanished(taskInfo: ActivityManager.RunningTaskInfo) {
        val pkg = resolvePkg(taskInfo)
        taskLeashes.remove(taskInfo.taskId)
        if (!stageManagerEnabled) return
        if (!isManagedUserApp(pkg)) return
        // Tucked edge FloatHandle tasks remain alive inside their owning Stage; never orphan them on vanish!
        val stillAliveTucked = (isTaskTuckedFloatHandle(taskInfo.taskId) || isTuckedFloatHandleTaskInfo(taskInfo)) &&
            isTaskRunning(taskInfo) &&
            bridge.queryLiveRunningTasks().any { it.taskId == taskInfo.taskId }
        if (stillAliveTucked) {
            HookGuard.info("ON_VANISHED ignored for tucked FloatHandle task=${taskInfo.taskId} pkg=$pkg")
            return
        }
        forgetClosedTaskMemory(taskInfo.taskId, pkgHint = pkg, reason = "task_vanished")
        val session = transitionController.onNativeTaskVanished(taskInfo.taskId)
        logSession("ON_VANISHED(t=${taskInfo.taskId})", session)
        updateStripUi(session)
    }

    fun onNativeMenuMinimize(taskId: Int) {
        val session = dockController.onWindowMenuMinimize(taskId)
        logSession("ON_NATIVE_MENU_MINIMIZE(t=$taskId)", session)
        updateStripUi(session)
    }

    fun onNativeMenuClose(taskId: Int) {
        onNativeWindowClose(taskId, reason = "menu_close")
    }

    private fun onNativeWindowClose(
        taskId: Int,
        reason: String,
        pkgHint: String? = null,
        notifySystemServer: Boolean = true,
    ) {
        forgetClosedTaskMemory(taskId, pkgHint, reason, notifySystemServer)
        val session = transitionController.onNativeTaskVanished(taskId)
        logSession("ON_NATIVE_WINDOW_CLOSE(t=$taskId,reason=$reason)", session)
        updateStripUi(session)
    }

    /**
     * Handles ColorOS `···` menu "分屏" directly inside SystemUI before Launcher SplitRecents wakes up:
     * snaps the task smoothly to the left half of the Main Stage (or tiles both windows if 2 are active).
     */
    fun onNativeMenuSplitLeft(taskId: Int) {
        val cols = bridge.computeMultiColumnBounds(
            count = 2,
            stripVisible = !recentController.isHiddenByUserSetting,
        )
        val active = registry.getActiveStage()
        mainHandler.post {
            if (active != null && active.tasks.size == 2 && active.containsTask(taskId)) {
                val other = active.tasks.firstOrNull { it.taskId != taskId }
                bridge.adjustFlexibleTaskFrame(taskId, cols[0], 1.0f)
                if (other != null) {
                    bridge.adjustFlexibleTaskFrame(other.taskId, cols[1], 1.0f)
                }
            } else {
                bridge.adjustFlexibleTaskFrame(taskId, cols[0], 1.0f)
            }
            HookGuard.info("ON_NATIVE_MENU_SPLIT_LEFT task=$taskId left=${cols[0]}")
        }
    }

    @Volatile
    private var lastNotifiedActiveStageId: String? = null

    private fun notifySystemServerActiveStage(context: Context, stageId: String?) {
        val normalized = stageId ?: "stage-desktop"
        if (lastNotifiedActiveStageId == normalized) return
        lastNotifiedActiveStageId = normalized
        runCatching {
            val intent = Intent(dev.stagelab.nativehook.xposed.SystemServerFlexibleHook.ACTION_ACTIVE_STAGE_CHANGED).apply {
                putExtra("stageId", normalized)
            }
            context.sendBroadcast(intent)
        }
    }

    private fun updateStripUiImmediate(session: StageSession) {
        if (isDeviceLocked || !stageManagerEnabled) return
        val ctx = runCatching { AndroidAppHelper.currentApplication()?.applicationContext }.getOrNull() ?: return
        notifySystemServerActiveStage(ctx, session.activeStageId)
        stripOverlay.update(
            context = ctx,
            session = session,
            hidden = recentController.isHiddenByUserSetting,
            tempRevealed = recentController.isTemporarilyRevealed,
        )
    }

    private fun updateStripUi(session: StageSession) {
        syncHyperOsLauncher()
        val ctx = runCatching { AndroidAppHelper.currentApplication()?.applicationContext }.getOrNull()
        if (isDeviceLocked || !stageManagerEnabled) {
            stripOverlay.detach()
            dockOverlay.detach()
            bridge.setSystemNavigationLocked(false)
            bridge.notifyLauncherBackdrop(false)
            if (!stageManagerEnabled && ctx != null) {
                syncSystemServerStageMode(ctx, false)
                syncAppState(ctx, false)
            }
            return
        }

        // Desktop-replacement mode: keep blurred wallpaper backdrop always on, lock Home/Recents gestures,
        // and sync standalone notification + MainActivity state in dev.stagelab.nativehook.
        bridge.notifyLauncherBackdrop(true)
        bridge.setSystemNavigationLocked(true)

        if (ctx == null) return
        syncSystemServerStageMode(ctx, true)
        syncAppState(ctx, true)
        notifySystemServerActiveStage(ctx, session.activeStageId)
        // Defer background UI refreshes while the switch is animating.
        if (isMagicAnimationBusy()) return
        stripOverlay.update(
            context = ctx,
            session = session,
            hidden = recentController.isHiddenByUserSetting,
            tempRevealed = recentController.isTemporarilyRevealed,
        )
        dockOverlay.update(
            context = ctx,
            session = session,
            enabled = stageManagerEnabled,
            hidden = dockController.isDockHiddenBySetting,
            tempRevealed = dockController.isDockTemporarilyRevealed,
        )
    }

    @Volatile
    private var lastSyncedAppEnabled: Boolean? = null

    /**
     * Broadcasts authoritative enabled state to `io.github.luckylca.stagelab` so the app itself posts/cancels
     * its standalone notification (never mixed into SystemUI notifications) and keeps MainActivity switch in sync.
     */
    private fun syncAppState(context: Context, enabled: Boolean) {
        if (lastSyncedAppEnabled == enabled) return
        lastSyncedAppEnabled = enabled
        runCatching {
            val intent = Intent(StageModeNotificationHelper.ACTION_SYNC_STATE).apply {
                component = ComponentName(
                    "io.github.luckylca.stagelab",
                    "dev.stagelab.nativehook.ui.StageModeStateReceiver",
                )
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
                putExtra(StageModeNotificationHelper.KEY_ENABLED, enabled)
            }
            context.sendBroadcast(intent)
            HookGuard.info("APP_STATE_SYNC sent enabled=$enabled")
        }.onFailure {
            HookGuard.warn("APP_STATE_SYNC failed (enabled=$enabled)", it)
        }
    }

    private fun cancelPendingTileLayouts() {
        pendingTileRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingTileRunnable = null
        pendingTileVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingTileVerifyRunnable = null
    }

    private fun isTaskFrameConverged(
        info: ActivityManager.RunningTaskInfo,
        target: WindowBounds,
        isMini: Boolean = false,
    ): Boolean {
        val live = extractBounds(info)
        val scale = extractFlexibleScale(info)
        val boundsOk = kotlin.math.abs(live.left - target.left) <= 16 &&
            kotlin.math.abs(live.top - target.top) <= 16 &&
            kotlin.math.abs(live.right - target.right) <= 16 &&
            kotlin.math.abs(live.bottom - target.bottom) <= 16
        return boundsOk && (isMini || scale >= 0.98f)
    }

    private fun scheduleTileVerifyPass(
        targetStageId: String,
        expectedTaskIds: List<Int>,
        targetsProvider: () -> Map<Int, WindowBounds>,
        markConvergedWhenDone: Boolean,
        delayMs: Long,
        attempt: Int,
    ) {
        val verifyTask = Runnable {
            pendingTileVerifyRunnable = null
            if (!stageManagerEnabled || isDeviceLocked) return@Runnable
            val latestActive = registry.getActiveStage() ?: return@Runnable
            val latestRegularIds = latestActive.tasks.filterNot { it.isMiniFloating }.map { it.taskId }
            if (latestActive.stageId != targetStageId || latestRegularIds != expectedTaskIds) return@Runnable

            val liveMap = bridge.queryLiveRunningTasks().associateBy { it.taskId }
            val targets = targetsProvider()
            var unconverged = 0
            var anyFailed = false
            markProgrammaticTransition(700L)
            for ((tid, targetB) in targets) {
                val liveInfo = liveMap[tid]
                if (liveInfo == null || !isTaskFrameConverged(liveInfo, targetB)) {
                    unconverged++
                    if (!bridge.adjustFlexibleTaskFrame(tid, targetB, 1.0f)) {
                        anyFailed = true
                    }
                }
            }
            if (unconverged > 0) {
                HookGuard.info(
                    "STAGE.TILE_VERIFY_REPAIR attempt=$attempt count=${expectedTaskIds.size} " +
                        "unconverged=$unconverged anyFailed=$anyFailed tasks=$expectedTaskIds",
                )
            }
            if (unconverged == 0 && !anyFailed) {
                if (markConvergedWhenDone) {
                    stagesNeedingTileConverge.remove(targetStageId)
                }
            } else if (attempt < MAX_TILE_VERIFY_ATTEMPTS) {
                scheduleTileVerifyPass(
                    targetStageId = targetStageId,
                    expectedTaskIds = expectedTaskIds,
                    targetsProvider = targetsProvider,
                    markConvergedWhenDone = markConvergedWhenDone,
                    delayMs = TILE_VERIFY_RETRY_MS,
                    attempt = attempt + 1,
                )
            }
        }
        pendingTileVerifyRunnable = verifyTask
        mainHandler.postDelayed(verifyTask, delayMs)
    }

    private fun computeMultiColumnTargetMap(expectedTaskIds: List<Int>): Map<Int, WindowBounds> {
        val columns = bridge.computeMultiColumnBounds(
            count = expectedTaskIds.size,
            stripVisible = !recentController.isHiddenByUserSetting,
        )
        return buildMap {
            expectedTaskIds.forEachIndexed { idx, tid ->
                columns.getOrNull(idx)?.let { put(tid, it) }
            }
        }
    }

    private fun computeCascadeBounds(count: Int): WindowBounds? {
        val cols = bridge.computeMultiColumnBounds(
            count = 2,
            stripVisible = !recentController.isHiddenByUserSetting,
        )
        val base = cols.getOrNull((count - 1) % cols.size) ?: return null
        val cascadeStep = ((count - 3) % 5) * 44
        return WindowBounds(
            left = (base.left + cascadeStep).coerceAtMost(base.right - 420),
            top = (base.top + cascadeStep).coerceAtMost(base.bottom - 420),
            right = base.right,
            bottom = base.bottom,
        )
    }

    private fun maybeScheduleTwoWindowSideBySide(
        session: StageSession,
        initialDelayMs: Long = 220L,
    ) {
        cancelPendingTileLayouts()
        val active = session.activeStage ?: return
        val regularTasks = active.tasks.filterNot { it.isMiniFloating }
        val count = regularTasks.size
        val targetStageId = active.stageId
        rememberStageDisplay(targetStageId)
        if (count < 2) {
            stagesNeedingTileConverge.remove(targetStageId)
            return
        }
        val expectedTaskIds = regularTasks.map { it.taskId }

        if (count in 2..3) {
            stagesNeedingTileConverge.add(targetStageId)
            val tileTask = Runnable {
                pendingTileRunnable = null
                if (!stageManagerEnabled || isDeviceLocked) return@Runnable
                val curActive = registry.getActiveStage() ?: return@Runnable
                val curRegularIds = curActive.tasks.filterNot { it.isMiniFloating }.map { it.taskId }
                if (curActive.stageId != targetStageId || curRegularIds != expectedTaskIds) return@Runnable

                val curLand = isCurrentLandscape()
                rememberStageDisplay(targetStageId)
                val targetMap = computeMultiColumnTargetMap(expectedTaskIds)
                markProgrammaticTransition(900L)
                var anyFailed = false
                for ((tid, bounds) in targetMap) {
                    taskGeometryMemory[curLand to tid] = SavedGeometry(bounds, 1.0f, userCustomized = false)
                    if (!bridge.adjustFlexibleTaskFrame(tid, bounds, 1.0f)) {
                        anyFailed = true
                    }
                }
                HookGuard.info(
                    "STAGE.TILE_LAYOUT count=$count tasks=$expectedTaskIds bounds=${targetMap.values} anyFailed=$anyFailed",
                )

                val firstVerifyDelayMs = if (anyFailed || bridge.isSwitchShowPending()) {
                    TILE_VERIFY_RETRY_MS
                } else {
                    TILE_VERIFY_SETTLED_MS
                }
                scheduleTileVerifyPass(
                    targetStageId = targetStageId,
                    expectedTaskIds = expectedTaskIds,
                    targetsProvider = { computeMultiColumnTargetMap(expectedTaskIds) },
                    markConvergedWhenDone = true,
                    delayMs = firstVerifyDelayMs,
                    attempt = 1,
                )
            }
            pendingTileRunnable = tileTask
            mainHandler.postDelayed(tileTask, initialDelayMs)
        } else {
            // 4+ unlimited windows: keep existing windows intact and place the newly merged window
            // neatly cascaded inside Main Stage so users can arrange unlimited windows freely.
            stagesNeedingTileConverge.remove(targetStageId)
            val newest = regularTasks.lastOrNull() ?: return
            val cascadeTask = Runnable {
                pendingTileRunnable = null
                if (!stageManagerEnabled || isDeviceLocked) return@Runnable
                val curActive = registry.getActiveStage() ?: return@Runnable
                val curRegularIds = curActive.tasks.filterNot { it.isMiniFloating }.map { it.taskId }
                if (curActive.stageId != targetStageId || curRegularIds != expectedTaskIds) return@Runnable
                val cascaded = computeCascadeBounds(count) ?: return@Runnable
                val ok = bridge.adjustFlexibleTaskFrame(newest.taskId, cascaded, 1.0f)
                HookGuard.info("STAGE.CASCADE_LAYOUT count=$count newest=${newest.taskId} bounds=$cascaded ok=$ok")
                scheduleTileVerifyPass(
                    targetStageId = targetStageId,
                    expectedTaskIds = expectedTaskIds,
                    targetsProvider = {
                        computeCascadeBounds(count)?.let { mapOf(newest.taskId to it) } ?: emptyMap()
                    },
                    markConvergedWhenDone = false,
                    delayMs = if (ok) TILE_VERIFY_SETTLED_MS else TILE_VERIFY_RETRY_MS,
                    attempt = 1,
                )
            }
            pendingTileRunnable = cascadeTask
            mainHandler.postDelayed(cascadeTask, initialDelayMs)
        }
    }

    private fun isFullScreenBounds(b: WindowBounds): Boolean {
        val snap = resolveDisplaySnap()
        val sw = snap?.widthPx ?: 2520
        val sh = snap?.heightPx ?: 1680
        return b.left == 0 && b.top == 0 && b.right == sw && b.bottom == sh
    }

    private fun isFullscreenTask(task: StageTask): Boolean = if (HyperOsCompat.isAvailable) {
        task.windowingMode == StageTask.WINDOWING_MODE_FULLSCREEN
    } else {
        isFullScreenBounds(task.bounds)
    }

    fun extractFlexibleScale(taskInfo: ActivityManager.RunningTaskInfo): Float {
        if (HyperOsCompat.isAvailable) return HyperOsCompat.taskScale(taskInfo) ?: 1f
        return runCatching {
            val extra = extractOplusExtraBundle(taskInfo)
            val bundleScale = dev.stagelab.nativehook.compat.OplusCompatAdapter.extractBundleFloat(
                extra,
                0.20f,
                1.05f,
                "androidx.activity.LaunchScale",
                "oplus_flexible_scale",
                "flexible_scale",
            )
            if (bundleScale != null) return bundleScale
            val fwmCls = Class.forName("com.oplus.flexiblewindow.FlexibleWindowManager")
            val config = XposedHelpers.getObjectField(taskInfo, "configuration") as? Configuration ?: return 1.0f
            val cfgExtra = XposedHelpers.callStaticMethod(fwmCls, "getExtraConfiguration", config) ?: return 1.0f
            runCatching { XposedHelpers.getFloatField(cfgExtra, "mScale") }.getOrNull()
                ?.takeIf { it in 0.20f..1.05f } ?: 1.0f
        }.getOrDefault(1.0f)
    }

    private fun isMiniTaskInfo(taskInfo: ActivityManager.RunningTaskInfo): Boolean {
        val extra = extractOplusExtraBundle(taskInfo) ?: return false
        return extra.getBoolean("is_mini_state", false) ||
            extra.getInt("flexible_state", 1) == 2
    }

    private fun consumePendingMiniFlag(pkg: String): Boolean {
        val ts = pendingMiniLaunches.remove(pkg) ?: return false
        return System.currentTimeMillis() - ts <= 8_000L
    }

    /**
     * Extracts ColorOS 17's exact on-screen visual rect (`androidx.flexible.VisualBounds`)
     * from `TaskInfo.mOplusExtraBundle`, which already reflects real-time user drag, resize, and scale.
     */
    fun extractVisualBounds(taskInfo: ActivityManager.RunningTaskInfo): Rect {
        val extra = extractOplusExtraBundle(taskInfo)
        if (extra != null) {
            val vis = dev.stagelab.nativehook.compat.OplusCompatAdapter.extractBundleRect(
                extra,
                "androidx.flexible.VisualBounds",
                "oplus_flexible_visual_bounds",
            )
            if (vis != null && vis.width() > 120 && vis.height() > 120) {
                return vis
            }
            val real = dev.stagelab.nativehook.compat.OplusCompatAdapter.extractBundleRect(
                extra,
                "androidx.flexible.RealBounds",
                "oplus_flexible_real_bounds",
            )
            if (real != null && real.width() > 120 && real.height() > 120) {
                val scale = dev.stagelab.nativehook.compat.OplusCompatAdapter.extractBundleFloat(
                    extra,
                    0.20f,
                    1.05f,
                    "androidx.activity.LaunchScale",
                    "oplus_flexible_scale",
                ) ?: 1.0f
                val w = (real.width() * scale).toInt().coerceAtLeast(180)
                val h = (real.height() * scale).toInt().coerceAtLeast(180)
                return Rect(real.left, real.top, real.left + w, real.top + h)
            }
        }
        val raw = extractBounds(taskInfo)
        if (raw.isEmpty) return raw
        val scale = extractFlexibleScale(taskInfo)
        if (scale >= 0.99f) return raw
        return Rect(raw.left, raw.top, raw.left + (raw.width() * scale).toInt(), raw.top + (raw.height() * scale).toInt())
    }

    private fun extractOplusExtraBundle(taskInfo: ActivityManager.RunningTaskInfo): Bundle? {
        return runCatching {
            XposedHelpers.getObjectField(taskInfo, "mOplusExtraBundle") as? Bundle
        }.getOrNull() ?: runCatching {
            XposedHelpers.callMethod(taskInfo, "getOplusExtraBundle") as? Bundle
        }.getOrNull() ?: runCatching {
            val ext = XposedHelpers.getObjectField(taskInfo, "mTaskInfoExt")
            XposedHelpers.callMethod(ext, "getOplusExtraBundle") as? Bundle
        }.getOrNull()
    }

    private fun computeVisibleBounds(raw: WindowBounds, scale: Float): WindowBounds {
        if (scale >= 0.99f) return raw
        val w = (raw.width * scale).toInt().coerceAtLeast(300)
        val h = (raw.height * scale).toInt().coerceAtLeast(300)
        return WindowBounds(raw.left, raw.top, raw.left + w, raw.top + h)
    }

    fun syncFromLiveOrganizer(): StageSession {
        val live = bridge.queryLiveRunningTasks()
            .mapNotNull { info ->
                val pkg = resolvePkg(info)
                if (!isManagedUserApp(pkg)) null else toStageTask(info, pkg)
            }
        val activePkgs = ArrayList(live.map { it.packageName }.distinct())
        runCatching {
            val ctx = AndroidAppHelper.currentApplication()?.applicationContext
            ctx?.sendBroadcast(
                Intent(dev.stagelab.nativehook.xposed.SystemServerFlexibleHook.ACTION_PRUNE_APP_MEMORY).apply {
                    putStringArrayListExtra("activePkgs", activePkgs)
                },
            )
        }
        return transitionController.restoreFromSystemTasks(live)
    }

    private fun consumePendingMergeFlag(pkg: String): Boolean {
        val entry = pendingLaunches.remove(pkg) ?: return false
        val (merge, ts) = entry
        return if (System.currentTimeMillis() - ts <= 8_000L) merge else false
    }

    private fun toStageTask(taskInfo: ActivityManager.RunningTaskInfo, pkg: String): StageTask {
        val bounds = extractBounds(taskInfo)
        val sw = resolveDisplaySnap()?.widthPx ?: 2520
        // Ignore off-screen parked bounds (e.g. Rect(-2520, 0 - 0, 1680)) so original on-screen bounds are preserved.
        val validBounds = if (bounds.right > 0 && bounds.left < sw - 60 && bounds.width() > 0 && bounds.height() > 0) {
            WindowBounds(bounds.left, bounds.top, bounds.right, bounds.bottom)
        } else {
            WindowBounds.EMPTY
        }
        return StageTask(
            taskId = taskInfo.taskId,
            packageName = pkg,
            componentName = taskInfo.topActivity?.flattenToShortString().orEmpty(),
            bounds = validBounds,
            windowingMode = extractWindowingMode(taskInfo),
            isRunning = isTaskRunning(taskInfo),
            isVisible = isTaskVisible(taskInfo),
            isMiniFloating = isMiniTaskInfo(taskInfo),
        )
    }

    fun logSession(prefix: String, session: StageSession) {
        val activeDesc = session.activeStage?.let { st ->
            "${st.stageId}:[${st.tasks.joinToString(",") { "${it.taskId}:${it.packageName}" }}]"
        } ?: "null"
        val recentDesc = session.visibleRecentStages.joinToString("; ") { st ->
            "${st.stageId}:[${st.tasks.joinToString(",") { "${it.taskId}:${it.packageName}" }}]"
        }
        HookGuard.info("$prefix active=$activeDesc | recent=[$recentDesc] (totalRecent=${session.allRecentStages.size})")
    }

    fun resolvePkg(taskInfo: ActivityManager.RunningTaskInfo): String {
        // Prefer baseIntent / baseActivity (the real launcher package, e.g. com.android.settings)
        // over topActivity (which can be an internal sub-package like com.oplus.wirelesssettings),
        // so Dock taps always match the owning Stage cleanly!
        val raw = taskInfo.baseIntent.component?.packageName
            ?: taskInfo.baseActivity?.packageName
            ?: taskInfo.topActivity?.packageName
            ?: ""
        return when (raw) {
            "com.oplus.wirelesssettings",
            "com.oplus.settings",
            "com.coloros.settings",
            -> "com.android.settings"
            else -> raw
        }
    }

    private fun isLauncherPkg(pkg: String): Boolean =
        pkg == "com.android.launcher" ||
            pkg == "com.android.launcher3" ||
            pkg == "com.oppo.launcher" ||
            pkg == "com.oneplus.launcher" ||
            pkg == "com.oplus.launcher" ||
            pkg == HyperOsCompat.LAUNCHER_PACKAGE

    fun isManagedUserApp(pkg: String): Boolean {
        if (pkg.isBlank()) return false
        return !isLauncherPkg(pkg) &&
            pkg != "com.android.systemui" &&
            pkg != "io.github.luckylca.stagelab" &&
            pkg != "com.android.permissioncontroller" &&
            pkg != "com.google.android.permissioncontroller" &&
            pkg != "com.android.packageinstaller" &&
            pkg != "com.oplus.securitypermission" &&
            pkg != "com.oplus.exsystemservice" &&
            pkg != "com.coloros.recents" &&
            pkg != "com.oplus.appdetail"
    }

    fun extractBounds(taskInfo: ActivityManager.RunningTaskInfo): Rect {
        return runCatching {
            val config = XposedHelpers.getObjectField(taskInfo, "configuration") as? Configuration ?: return Rect()
            val winConfig = XposedHelpers.getObjectField(config, "windowConfiguration") ?: return Rect()
            XposedHelpers.callMethod(winConfig, "getBounds") as? Rect ?: Rect()
        }.getOrDefault(Rect())
    }

    fun extractWindowingMode(taskInfo: ActivityManager.RunningTaskInfo): Int {
        return runCatching {
            val config = XposedHelpers.getObjectField(taskInfo, "configuration") as? Configuration ?: return 0
            val winConfig = XposedHelpers.getObjectField(config, "windowConfiguration") ?: return 0
            XposedHelpers.callMethod(winConfig, "getWindowingMode") as? Int ?: 0
        }.getOrDefault(0)
    }

    fun isTaskVisible(taskInfo: ActivityManager.RunningTaskInfo): Boolean {
        return runCatching {
            XposedHelpers.callMethod(taskInfo, "isVisible") as? Boolean
        }.getOrNull() ?: runCatching {
            XposedHelpers.getBooleanField(taskInfo, "isVisible")
        }.getOrDefault(false)
    }

    fun isTaskRunning(taskInfo: ActivityManager.RunningTaskInfo): Boolean {
        return runCatching {
            XposedHelpers.getBooleanField(taskInfo, "isRunning")
        }.getOrDefault(true)
    }

    fun isTaskFocused(taskInfo: ActivityManager.RunningTaskInfo): Boolean =
        runCatching { XposedHelpers.getBooleanField(taskInfo, "isFocused") }.getOrDefault(false)

    private const val TILE_VERIFY_SETTLED_MS = 300L
    private const val TILE_VERIFY_RETRY_MS = 200L
    private const val MAX_TILE_VERIFY_ATTEMPTS = 6
}
