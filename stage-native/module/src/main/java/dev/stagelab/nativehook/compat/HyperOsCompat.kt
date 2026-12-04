package dev.stagelab.nativehook.compat

import android.app.ActivityManager
import android.app.ActivityOptions
import android.graphics.Rect
import de.robv.android.xposed.XposedHelpers
import dev.stagelab.nativehook.xposed.HookGuard

internal object HyperOsCompat {
    const val LAUNCHER_PACKAGE = "com.miui.home"

    val isAvailable: Boolean by lazy {
        XposedHelpers.findClassIfExists("miui.app.MiuiFreeFormManager", null) != null
    }

    private val freeformChangeClass by lazy {
        XposedHelpers.findClassIfExists("miui.app.MiuiFreeFormManager\$MiuiFreeFormInfoChange", null)
    }

    fun setLaunchScale(options: ActivityOptions, scale: Float) {
        runCatching {
            val injector = XposedHelpers.callMethod(options, "getActivityOptionsInjector")
            XposedHelpers.callMethod(injector, "setFreeformScale", scale)
        }.onFailure { HookGuard.warn("HyperOS launch scale unavailable", it) }
    }

    fun setTaskFrame(transaction: Any, token: Any, bounds: Rect, scale: Float) {
        XposedHelpers.callMethod(transaction, "setBounds", token, bounds)
        runCatching {
            val changeClass = checkNotNull(freeformChangeClass)
            val change = XposedHelpers.newInstance(changeClass)
            XposedHelpers.callMethod(change, "setMiuiFreeformScale", scale)
            XposedHelpers.callMethod(transaction, "setMiuiFreeformInfoChange", token, change)
        }.onFailure { HookGuard.warn("HyperOS transaction scale unavailable", it) }
    }

    private fun stackInfo(taskInfo: ActivityManager.RunningTaskInfo): Any? {
        if (!isAvailable) return null
        return runCatching { XposedHelpers.callMethod(taskInfo, "getMiuiFreeFormStackInfo") }.getOrNull()
    }

    fun taskScale(taskInfo: ActivityManager.RunningTaskInfo): Float? {
        val info = stackInfo(taskInfo) ?: return null
        return runCatching { XposedHelpers.getFloatField(info, "freeFormScale") }
            .getOrNull()?.takeIf { it.isFinite() && it > 0f }
    }

    fun isPinned(taskInfo: ActivityManager.RunningTaskInfo): Boolean {
        val info = stackInfo(taskInfo) ?: return false
        return runCatching { XposedHelpers.getBooleanField(info, "inPinMode") }.getOrDefault(false)
    }
}
