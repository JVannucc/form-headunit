package com.formendurance.headunit.device

import android.Manifest
import android.app.WallpaperManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Build
import com.formendurance.headunit.ui.FormTheme
import com.formendurance.headunit.ui.HeadUnitDeviceAdminReceiver
import java.util.concurrent.Executors

/**
 * Makes the parts of the phone that are NOT this app look and behave like Form, on a dedicated
 * unit (one where this app is Device Owner). On an ordinary phone that merely has the app
 * installed, nothing here runs: it would be wrong to change someone's wallpaper or lock screen.
 *
 * What it covers:
 *  - No stock permission pop-ups: the app's own runtime permissions are granted by policy.
 *  - No stock lock screen or clock: waking the device lands straight in Form.
 *  - Form wallpaper. The app is the launcher so the wallpaper is rarely seen, but Android 12+
 *    builds the colours of its own surfaces (power menu, volume panel, the Wi-Fi panel) from
 *    it, so a Form Steel wallpaper pulls those towards Form's palette.
 *
 * What only the installer scripts can do (adb): system dark theme, always-on display off.
 * What nothing short of a custom ROM can do: the manufacturer's boot animation.
 */
object FormDeviceStyle {
    private const val PREFS = "form_headunit"
    private const val KEY_WALLPAPER_VERSION = "form_wallpaper_version"
    /** Bump when the wallpaper artwork changes, so units already in the field repaint once. */
    private const val WALLPAPER_VERSION = 1

    private val worker = Executors.newSingleThreadExecutor()

    fun isDedicatedUnit(context: Context): Boolean =
        context.getSystemService(DevicePolicyManager::class.java)?.isDeviceOwnerApp(context.packageName) == true

    fun applyIfDedicatedUnit(context: Context) {
        val app = context.applicationContext
        val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return
        if (!dpm.isDeviceOwnerApp(app.packageName)) return
        val admin = ComponentName(app, HeadUnitDeviceAdminReceiver::class.java)

        for (permission in runtimePermissions()) {
            runCatching {
                dpm.setPermissionGrantState(
                    admin, app.packageName, permission,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
            }
        }
        // Has no effect if someone has set a PIN or pattern; the installer clears those.
        runCatching { dpm.setKeyguardDisabled(admin, true) }

        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt(KEY_WALLPAPER_VERSION, 0) != WALLPAPER_VERSION) {
            worker.execute {
                val ok = runCatching { setFormWallpaper(app) }.isSuccess
                if (ok) prefs.edit().putInt(KEY_WALLPAPER_VERSION, WALLPAPER_VERSION).apply()
            }
        }
    }

    private fun runtimePermissions(): List<String> = buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
    }

    private fun setFormWallpaper(context: Context) {
        val metrics = context.resources.displayMetrics
        val w = minOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(480)
        val h = maxOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(800)
        val bitmap = renderWallpaper(w, h)
        try {
            WallpaperManager.getInstance(context).setBitmap(
                bitmap, null, true,
                WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
            )
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Form ground with a soft slate glow and the Form mark in steel. The steel and slate are
     * what Android samples for its system palette, so they are deliberately the only hues.
     */
    fun renderWallpaper(w: Int, h: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(FormTheme.GROUND)

        val cx = w / 2f
        val cy = h * 0.42f
        val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx, cy, w * 0.9f,
                intArrayOf(FormTheme.SLATE, FormTheme.GROUND),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), glow)

        // Form mark: three stepped bars on a 100-unit box (same geometry as FormMarkView).
        val box = w * 0.22f
        val unit = box / 100f
        val left = cx - box / 2f
        val top = cy - box / 2f
        val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FormTheme.DOT_ACCENT }
        for ((y, width) in listOf(14f to 70f, 42f to 52f, 70f to 30f)) {
            canvas.drawRect(
                left + 15f * unit, top + y * unit,
                left + (15f + width) * unit, top + (y + 16f) * unit,
                mark
            )
        }
        return bitmap
    }
}
