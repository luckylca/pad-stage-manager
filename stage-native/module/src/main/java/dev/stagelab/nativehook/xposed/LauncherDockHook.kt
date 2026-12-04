package dev.stagelab.nativehook.xposed

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.UserHandle
import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import dev.stagelab.nativehook.bridge.StageNativeRuntime
import dev.stagelab.nativehook.compat.OplusCompatAdapter

/**
 * N6 Native ColorOS Dock / Taskbar integration inside `com.android.launcher`.
 *
 * Reuses OPPO/ColorOS native glass Taskbar & icons completely (zero custom Dock UI):
 * - Tap Dock app icon -> forwards S1 `launch` intent to `StageNativeRuntime` in SystemUI
 *   (activates existing Stage if already open, or creates a new Flexible Window Stage).
 * - Long-press drag from Dock -> signals pending `merge_hint` so when ColorOS drops the window
 *   onto the desktop, it joins the current Active Stage (S3 / S4 overflow) instead of spawning a new Stage.
 */
object LauncherDockHook {

    const val MIUI_LAUNCHER_CLASS = "com.miui.home.launcher.Launcher"
    private const val TASKBAR_ACTIVITY_CONTEXT = "com.android.launcher3.taskbar.TaskbarActivityContext"
    private const val TASKBAR_DRAG_CONTROLLER = "com.android.launcher3.taskbar.TaskbarDragController"
    private const val OPLUS_ITEM_CLICK_HANDLER = "com.android.launcher3.touch.OplusItemClickHandler"

    @Volatile
    private var stageManagerEnabled: Boolean = false

    fun setEnabled(enabled: Boolean) {
        stageManagerEnabled = enabled
    }

    private fun isActive(): Boolean = HookGuard.isActive() && stageManagerEnabled

    fun install(classLoader: ClassLoader) {
        hookTaskbarItemClick(classLoader)
        hookWorkspaceIconClick(classLoader)
        hookTaskbarDragMergeHint(classLoader)
    }

    fun installHyperOs(classLoader: ClassLoader) {
        val launcher = XposedHelpers.findClassIfExists(MIUI_LAUNCHER_CLASS, classLoader) ?: return
        HookGuard.safeRun("HyperOS launcher launch entry") {
            // MIX Fold 4 declares this method on BaseLauncher, inherited by Launcher.
            val method = XposedHelpers.findMethodExactIfExists(
                launcher,
                "startActivity",
                Intent::class.java,
                Any::class.java,
                View::class.java,
                ActivityOptions::class.java,
            ) ?: launcher.superclass?.let { parent ->
                XposedHelpers.findMethodExactIfExists(
                    parent,
                    "startActivity",
                    Intent::class.java,
                    Any::class.java,
                    View::class.java,
                    ActivityOptions::class.java,
                )
            } ?: return@safeRun

            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!isActive()) return
                    HookGuard.safeRun("HyperOS launcher app click") {
                        val intent = param.args[0] as? Intent ?: return@safeRun
                        if (intent.action != Intent.ACTION_MAIN || !intent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
                            return@safeRun
                        }
                        val item = param.args[1] ?: return@safeRun
                        val view = param.args[2] as? View ?: return@safeRun
                        val itemType = runCatching { XposedHelpers.getIntField(item, "itemType") }
                            .getOrElse { XposedHelpers.callMethod(item, "getItemType") as? Int }
                        if (itemType != 0) return@safeRun
                        val user = runCatching { XposedHelpers.callMethod(item, "getUser") as? UserHandle }
                            .getOrNull()
                            ?: runCatching { XposedHelpers.getObjectField(item, "user") as? UserHandle }.getOrNull()
                            ?: return@safeRun
                        if (user != Process.myUserHandle()) return@safeRun
                        val pkg = intent.component?.packageName ?: return@safeRun
                        if (!StageNativeRuntime.isManagedUserApp(pkg)) return@safeRun
                        view.context.sendBroadcast(Intent(StageNativeRuntime.ACTION_STAGE_CMD).apply {
                            setPackage("com.android.systemui")
                            putExtra("cmd", "launch")
                            putExtra("pkg", pkg)
                        })
                        param.result = null
                    }
                }
            })
            HookGuard.info("HyperOS launcher app launches bound to ${method.declaringClass.name}#startActivity")
        }
    }

    private fun hookWorkspaceIconClick(classLoader: ClassLoader) {
        val cls = OplusCompatAdapter.findClassAny(
            "launcher.class.ItemClickHandler",
            classLoader,
            OPLUS_ITEM_CLICK_HANDLER,
            "com.android.launcher3.touch.ItemClickHandler",
            "com.oplus.launcher.touch.OplusItemClickHandler",
        ) ?: return

        OplusCompatAdapter.hookMethodAny(
            probeKey = "launcher.iconClick",
            cls = cls,
            nameCandidates = listOf("onClick", "onIconClick"),
            hook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!isActive()) return
                    try {
                        val view = param.args.firstOrNull() as? View ?: return
                        val tag = view.tag ?: return
                        // Only intercept real app icons (WorkspaceItemInfo / AppInfo), never folders or widgets.
                        val tagClassName = tag.javaClass.name
                        if (tagClassName.contains("Folder", ignoreCase = true) ||
                            tagClassName.contains("Widget", ignoreCase = true)
                        ) {
                            return
                        }
                        val pkg = resolveItemPackage(tag) ?: return
                        if (!StageNativeRuntime.isManagedUserApp(pkg) || pkg == "io.github.luckylca.stagelab") {
                            return
                        }

                        val cmd = Intent(StageNativeRuntime.ACTION_STAGE_CMD).apply {
                            setPackage("com.android.systemui")
                            putExtra("cmd", "launch")
                            putExtra("pkg", pkg)
                        }
                        view.context.sendBroadcast(cmd)
                        HookGuard.info("LAUNCHER.ICON_CLICK routed pkg=$pkg to StageNativeRuntime (S1 widescreen)")
                        param.result = null
                    } catch (t: Throwable) {
                        HookGuard.warn("LauncherDockHook.OplusItemClickHandler isolated failure", t)
                    }
                }
            },
        )
    }

    private fun hookTaskbarItemClick(classLoader: ClassLoader) {
        val cls = OplusCompatAdapter.findClassAny(
            "launcher.class.TaskbarContext",
            classLoader,
            TASKBAR_ACTIVITY_CONTEXT,
            "com.android.launcher3.taskbar.OplusTaskbarActivityContext",
        ) ?: return

        OplusCompatAdapter.hookMethodAny(
            probeKey = "launcher.taskbarClick",
            cls = cls,
            nameCandidates = listOf("startItemInfoActivity", "onTaskbarIconClicked", "launchAppShortcut"),
            hook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!isActive()) return
                    try {
                        val ctx = (param.thisObject as? Context)
                            ?: (param.args.firstOrNull() as? View)?.context
                            ?: runCatching { XposedHelpers.callMethod(param.thisObject, "getContext") as? Context }.getOrNull()
                            ?: return
                        val itemInfo = param.args.firstOrNull { it != null && it !is View } ?: param.args.getOrNull(1) ?: return
                        val pkg = resolveItemPackage(itemInfo) ?: return
                        if (!StageNativeRuntime.isManagedUserApp(pkg) || pkg == "io.github.luckylca.stagelab") {
                            return
                        }

                        // Route Dock click into Stage Manager S1 flow (activate existing Stage or create new Stage).
                        val cmd = Intent(StageNativeRuntime.ACTION_STAGE_CMD).apply {
                            setPackage("com.android.systemui")
                            putExtra("cmd", "launch")
                            putExtra("pkg", pkg)
                        }
                        ctx.sendBroadcast(cmd)
                        HookGuard.info("DOCK.CLICK routed pkg=$pkg to StageNativeRuntime (S1)")
                        // Cancel default fullscreen launch so StageNativeRuntime handles native Flexible launch/switch.
                        param.result = null
                    } catch (t: Throwable) {
                        HookGuard.warn("LauncherDockHook.startItemInfoActivity isolated failure", t)
                    }
                }
            },
        )
    }

    private fun hookTaskbarDragMergeHint(classLoader: ClassLoader) {
        val cls = OplusCompatAdapter.findClassAny(
            "launcher.class.TaskbarDrag",
            classLoader,
            TASKBAR_DRAG_CONTROLLER,
            "com.android.launcher3.taskbar.OplusTaskbarDragController",
        ) ?: return

        OplusCompatAdapter.hookMethodAny(
            probeKey = "launcher.taskbarDrag",
            cls = cls,
            nameCandidates = listOf("startDragOnLongClick", "startInternalDrag"),
            hook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!isActive()) return
                    HookGuard.safeRun("TaskbarDragController.startDragOnLongClick") {
                        val view = param.args.firstOrNull() as? View ?: return@safeRun
                        val tag = view.tag ?: return@safeRun
                        val pkg = resolveItemPackage(tag) ?: return@safeRun
                        if (!StageNativeRuntime.isManagedUserApp(pkg)) return@safeRun

                        val cmd = Intent(StageNativeRuntime.ACTION_STAGE_CMD).apply {
                            setPackage("com.android.systemui")
                            putExtra("cmd", "merge_hint")
                            putExtra("pkg", pkg)
                        }
                        view.context.sendBroadcast(cmd)
                        HookGuard.info("DOCK.DRAG sent S3 merge_hint for pkg=$pkg")
                    }
                }
            },
        )
    }

    private fun resolveItemPackage(itemInfo: Any): String? {
        val targetComp = runCatching {
            XposedHelpers.callMethod(itemInfo, "getTargetComponent") as? ComponentName
        }.getOrNull()
        if (targetComp != null && targetComp.packageName.isNotBlank()) {
            return targetComp.packageName
        }
        val intent = runCatching {
            XposedHelpers.callMethod(itemInfo, "getIntent") as? Intent
        }.getOrNull()
        return intent?.component?.packageName ?: intent?.`package`
    }
}
