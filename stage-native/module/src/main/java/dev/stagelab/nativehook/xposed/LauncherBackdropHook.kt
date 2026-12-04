package dev.stagelab.nativehook.xposed

import android.app.Activity
import android.app.Instrumentation
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import dev.stagelab.nativehook.compat.OplusCompatAdapter
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Official iPadOS Stage Manager blurred-wallpaper stage backdrop inside `com.android.launcher`.
 *
 * Because this view lives inside the Launcher Activity's DecorView:
 * - It sits ABOVE all desktop icons & widgets (hiding home screen clutter when Stage Manager is active).
 * - It sits NATURALLY BELOW all ColorOS native Flexible Windows and the native glass Dock,
 *   so it NEVER intercepts app window touches or interferes with native Z-order.
 */
object LauncherBackdropHook {

    const val ACTION_STAGE_BACKDROP = "io.github.luckylca.stagelab.ACTION_STAGE_BACKDROP"
    private const val LAUNCHER_CLASS = "com.android.launcher.Launcher"
    private const val BACKDROP_TAG = "StageLabBlurBackdrop"

    private var launcherRef: WeakReference<Activity>? = null
    private val receiverRegistered = AtomicBoolean(false)

    @Volatile
    private var backdropActive = false

    fun install(classLoader: ClassLoader, hyperOs: Boolean = false) {
        if (hyperOs) {
            HookGuard.safeRun("HyperOS launcher backdrop lifecycle") {
                XposedHelpers.findAndHookMethod(
                    Instrumentation::class.java,
                    "callActivityOnResume",
                    Activity::class.java,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val activity = param.args[0] as? Activity ?: return
                            if (activity.componentName.className == LauncherDockHook.MIUI_LAUNCHER_CLASS) {
                                bindLauncher(activity)
                            }
                        }
                    },
                )
            }
            return
        }
        val cls = OplusCompatAdapter.findClassAny(
            "launcher.class.Launcher",
            classLoader,
            LAUNCHER_CLASS,
            "com.android.launcher3.Launcher",
            "com.oppo.launcher.Launcher",
            "com.android.launcher.uioverlays.OverlayLauncher",
        ) ?: return

        val resumeHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                HookGuard.safeRun("LauncherBackdropHook.lifecycle") {
                    val activity = param.thisObject as? Activity ?: return@safeRun
                    bindLauncher(activity)
                }
            }
        }
        for (name in listOf("onStart", "onResume")) {
            OplusCompatAdapter.hookMethodAny(
                probeKey = "launcher.backdrop.$name",
                cls = cls,
                nameCandidates = listOf(name),
                hook = resumeHook,
            )
        }
    }

    private fun bindLauncher(activity: Activity) {
        HookGuard.safeRun("Launcher backdrop binding") {
            launcherRef = WeakReference(activity)
            registerReceiverIfNeeded(activity.applicationContext)
            applyBackdropState(activity, backdropActive)
        }
    }

    private fun registerReceiverIfNeeded(appContext: Context) {
        if (!receiverRegistered.compareAndSet(false, true)) return
        try {
            val filter = IntentFilter(ACTION_STAGE_BACKDROP)
            appContext.registerReceiver(backdropReceiver, filter, Context.RECEIVER_EXPORTED)
            HookGuard.info("LauncherBackdropHook: registered backdrop receiver")
        } catch (t: Throwable) {
            receiverRegistered.set(false)
            HookGuard.warn("LauncherBackdropHook: failed to register receiver", t)
        }
    }

    private val backdropReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_STAGE_BACKDROP) return
            HookGuard.safeRun("LauncherBackdropReceiver.onReceive") {
                val visible = intent.getBooleanExtra("visible", false)
                backdropActive = visible
                LauncherDockHook.setEnabled(visible)
                val activity = launcherRef?.get() ?: return@safeRun
                activity.runOnUiThread {
                    applyBackdropState(activity, visible)
                }
            }
        }
    }

    private fun applyBackdropState(activity: Activity, visible: Boolean) {
        val decor = activity.window?.decorView as? ViewGroup ?: return
        var backdrop = decor.findViewWithTag<FrameLayout>(BACKDROP_TAG)

        if (!visible || !HookGuard.isActive()) {
            backdrop?.animate()
                ?.alpha(0f)
                ?.setDuration(180L)
                ?.withEndAction { backdrop.visibility = View.GONE }
                ?.start()
            return
        }

        if (backdrop == null) {
            backdrop = createBackdropView(activity)
            decor.addView(
                backdrop,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }

        // Refresh ColorOS native blurred wallpaper bitmap, or fall back to standard WallpaperManager drawable
        val img = backdrop.getChildAt(0) as? ImageView
        val oplusBmp = fetchColorOsBlurWallpaper()
        if (oplusBmp != null) {
            img?.setImageBitmap(oplusBmp)
        } else {
            val fallbackDrawable = fetchStandardWallpaperDrawable(activity)
            if (fallbackDrawable != null) {
                img?.setImageDrawable(fallbackDrawable)
            }
        }

        backdrop.bringToFront()
        if (backdrop.visibility != View.VISIBLE || backdrop.alpha < 0.99f) {
            backdrop.visibility = View.VISIBLE
            backdrop.animate().alpha(1f).setDuration(220L).start()
        }
    }

    private fun createBackdropView(context: Context): FrameLayout {
        val container = FrameLayout(context).apply {
            tag = BACKDROP_TAG
            alpha = 0f
            // Absorb stray taps on the empty Stage canvas so hidden desktop icons underneath can never be clicked.
            isClickable = true
            isFocusable = false
            setBackgroundColor(Color.argb(190, 22, 20, 32))
        }

        val wallpaperView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRenderEffect(RenderEffect.createBlurEffect(68f, 68f, Shader.TileMode.CLAMP))
            }
        }
        container.addView(
            wallpaperView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // Subtle dark atmospheric veil matching iPadOS Stage Manager stage tone
        val scrim = View(context).apply {
            setBackgroundColor(Color.argb(54, 14, 12, 24))
        }
        container.addView(
            scrim,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        return container
    }

    private fun fetchColorOsBlurWallpaper(): Bitmap? {
        if (!OplusCompatAdapter.hasColorOsFlexibleWindow()) return null
        return runCatching {
            val fwmCls = Class.forName("com.oplus.flexiblewindow.FlexibleWindowManager")
            val fwm = XposedHelpers.callStaticMethod(fwmCls, "getInstance")
            XposedHelpers.callMethod(fwm, "getCurrentBlurWallpaper") as? Bitmap
        }.onFailure {
            HookGuard.warn("LauncherBackdropHook: getCurrentBlurWallpaper failed", it)
        }.getOrNull()
    }

    @Suppress("MissingPermission")
    private fun fetchStandardWallpaperDrawable(context: Context): Drawable? {
        return runCatching {
            val wm = WallpaperManager.getInstance(context)
            wm.peekFastDrawable() ?: wm.drawable
        }.getOrNull()
    }
}
