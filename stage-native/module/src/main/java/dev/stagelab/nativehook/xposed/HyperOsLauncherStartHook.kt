package dev.stagelab.nativehook.xposed

import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.UserHandle
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import dev.stagelab.nativecore.StageTask
import dev.stagelab.nativehook.compat.HyperOsCompat

internal object HyperOsLauncherStartHook {
    const val ACTION_SYNC = "io.github.luckylca.stagelab.ACTION_HYPEROS_LAUNCH_BOUNDS"
    const val ACTION_REQUEST_SYNC = "io.github.luckylca.stagelab.ACTION_HYPEROS_REQUEST_LAUNCH_BOUNDS"

    private val excludedPackages = setOf(HyperOsCompat.LAUNCHER_PACKAGE, "io.github.luckylca.stagelab", "com.android.systemui")

    private data class LaunchState(val bounds: Rect, val launcherUid: Int)

    @Volatile
    private var launchState: LaunchState? = null

    fun install(loader: ClassLoader) {
        HookGuard.safeRun("HyperOS LauncherApps hook") {
            val service = XposedHelpers.findClass("com.android.server.pm.LauncherAppsService\$LauncherAppsImpl", loader)
            val caller = XposedHelpers.findClass("android.app.IApplicationThread", loader)
            val params = arrayOf(
                caller, String::class.java, String::class.java, ComponentName::class.java,
                Rect::class.java, Bundle::class.java, UserHandle::class.java,
            )
            val method = XposedHelpers.findMethodExactIfExists(
                service, "startActivityAsUser", IBinder::class.java, *params,
            ) ?: XposedHelpers.findMethodExact(service, "startActivityAsUser", *params)
            val offset = method.parameterCount - params.size
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = launchState ?: return
                    HookGuard.safeRun("HyperOS LauncherApps startActivityAsUser") {
                        if (param.args[offset + 1] != HyperOsCompat.LAUNCHER_PACKAGE ||
                            Binder.getCallingUid() != state.launcherUid ||
                            param.args[offset + 6] != UserHandle.getUserHandleForUid(state.launcherUid)
                        ) return@safeRun
                        val target = param.args[offset + 3] as? ComponentName ?: return@safeRun
                        if (target.packageName in excludedPackages) return@safeRun
                        val original = param.args[offset + 5] as? Bundle
                        val options = if (original == null) ActivityOptions.makeBasic() else
                            XposedHelpers.callStaticMethod(ActivityOptions::class.java, "fromBundle", original)
                                as? ActivityOptions ?: return@safeRun
                        if (XposedHelpers.callMethod(options, "getLaunchWindowingMode") != 0 ||
                            XposedHelpers.callMethod(options, "getLaunchTaskId") != -1 ||
                            (XposedHelpers.callMethod(options, "getLaunchDisplayId") as Int) > 0 ||
                            XposedHelpers.callMethod(options, "getLaunchRootTask") != null ||
                            XposedHelpers.callMethod(options, "getLaunchTaskDisplayArea") != null ||
                            options.launchBounds != null
                        ) return@safeRun
                        XposedHelpers.callMethod(options, "setLaunchWindowingMode", StageTask.WINDOWING_MODE_FREEFORM)
                        options.setLaunchBounds(Rect(state.bounds))
                        HyperOsCompat.setLaunchScale(options, 1f)
                        param.args[offset + 5] = Bundle().apply {
                            if (original != null) putAll(original)
                            putAll(options.toBundle())
                        }
                        HookGuard.info("HYPEROS.HOME_PRELAUNCH component=$target bounds=${state.bounds}")
                    }
                }
            })
            XposedHelpers.findAndHookMethod(
                "com.android.server.wm.ActivityTaskManagerService", loader, "onSystemReady",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HookGuard.safeRun("HyperOS launcher state registration") {
                            val context = XposedHelpers.getObjectField(param.thisObject, "mContext") as Context
                            registerReceiver(context)
                        }
                    }
                },
            )
            HookGuard.info("HYPEROS.HOME_HOOK ${method.toGenericString()}")
        }
    }

    private fun registerReceiver(context: Context) {
        context.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val bounds = intent.getParcelableExtra("bounds", Rect::class.java)
                    launchState = null
                    if (bounds == null || bounds.isEmpty) return
                    val launcherUid = runCatching {
                        context.packageManager.getPackageUid(HyperOsCompat.LAUNCHER_PACKAGE, 0)
                    }.getOrNull() ?: return
                    launchState = LaunchState(bounds, launcherUid)
                }
            },
            IntentFilter(ACTION_SYNC),
            "android.permission.STATUS_BAR_SERVICE",
            null,
            Context.RECEIVER_EXPORTED,
        )
        context.sendBroadcast(Intent(ACTION_REQUEST_SYNC).setPackage("com.android.systemui"))
    }
}
