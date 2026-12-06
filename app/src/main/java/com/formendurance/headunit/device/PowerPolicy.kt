package com.formendurance.headunit.device

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import com.formendurance.headunit.ui.HeadUnitDeviceAdminReceiver

/**
 * Keeps a dedicated unit (this app is Device Owner) from wasting battery on things a bike
 * computer never uses: background Wi-Fi/Bluetooth scanning, Battery Saver, raise-to-wake and
 * double-tap-to-wake gestures, haptics, a 90 Hz panel, a long screen timeout.
 *
 * Why the app does this itself as well as the installer: units are updated over the air, and the
 * installer only ever reaches phones that are plugged into a computer. Calling [apply] from the
 * service's onCreate brings every unit to the same state, and puts it back if something (a
 * system update, the rider) changed it.
 *
 * Settings are only written when the permission to write them is held. New installs get
 * WRITE_SECURE_SETTINGS and WRITE_SETTINGS from the installer over adb; a unit installed before
 * that simply skips those steps and still gets the Device Owner ones.
 *
 * Everything here is best effort: each step has its own try/catch, so one setting this phone's
 * Android version refuses cannot stop the rest, and nothing can crash the recorder service.
 */
object PowerPolicy {
    private const val PREFS = "power_policy"
    private const val KEY_APPLIED = "applied"
    private const val ORIGINAL_PREFIX = "orig."
    private const val ABSENT = "\u0000absent"
    private const val IDLE_TIMEOUT_MS = 30_000
    private const val RESTORED_TIMEOUT_MS = 60_000

    private enum class Scope { GLOBAL, SECURE, SYSTEM }

    private class Entry(val scope: Scope, val key: String, val value: String, val restoreIfAbsent: String? = null)

    /** Needs WRITE_SECURE_SETTINGS. */
    private val secureEntries: List<Entry> = listOf(
        Entry(Scope.GLOBAL, "automatic_power_save_mode", "0"),
        Entry(Scope.GLOBAL, "low_power_trigger_level", "0"),
        // Without this, Battery Saver turns GPS off whenever the screen is off, mid-ride.
        Entry(Scope.GLOBAL, "battery_saver_constants", "location_mode=0", restoreIfAbsent = ""),
        Entry(Scope.GLOBAL, "wifi_scan_always_enabled", "0"),
        Entry(Scope.GLOBAL, "ble_scan_always_enabled", "0"),
        Entry(Scope.GLOBAL, "wifi_wakeup_enabled", "0"),
        Entry(Scope.GLOBAL, "network_recommendations_enabled", "0"),
        Entry(Scope.GLOBAL, "mobile_data_always_on", "0"),
        Entry(Scope.GLOBAL, "adaptive_battery_management_enabled", "0"),
        Entry(Scope.SECURE, "doze_enabled", "0"),
        Entry(Scope.SECURE, "doze_pulse_on_pick_up", "0"),
        Entry(Scope.SECURE, "doze_pulse_on_double_tap", "0"),
        Entry(Scope.SECURE, "doze_tap_gesture", "0"),
        Entry(Scope.SECURE, "doze_wake_screen_gesture", "0"),
        Entry(Scope.SECURE, "wake_gesture_enabled", "0"),
        Entry(Scope.SECURE, "screensaver_enabled", "0"),
        Entry(Scope.SECURE, "camera_double_tap_power_gesture_disabled", "1"),
    )

    /** Android 9 sets location mode through this key; from Android 10 it is only a legacy view. */
    private val locationEntry = Entry(Scope.SECURE, "location_mode", "1", restoreIfAbsent = "3")

    /** Needs WRITE_SETTINGS (or WRITE_SECURE_SETTINGS). The refresh-rate keys only exist on 90 Hz panels. */
    private val systemEntries: List<Entry> = listOf(
        Entry(Scope.SYSTEM, "peak_refresh_rate", "60.0"),
        Entry(Scope.SYSTEM, "min_refresh_rate", "60.0"),
        Entry(Scope.SYSTEM, "haptic_feedback_enabled", "0"),
        Entry(Scope.SYSTEM, "sound_effects_enabled", "0"),
    )

    fun apply(context: Context) {
        runCatching {
            val app = context.applicationContext
            val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return
            if (!dpm.isDeviceOwnerApp(app.packageName)) return
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val applied = prefs.getStringSet(KEY_APPLIED, emptySet())!!.toMutableSet()

            if (hasSecureSettings(app)) {
                for (entry in secureEntries) applyEntry(app, prefs, applied, entry)
                if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) applyEntry(app, prefs, applied, locationEntry)
            }
            if (hasSecureSettings(app) || canWriteSystem(app)) {
                for (entry in systemEntries) applyEntry(app, prefs, applied, entry)
            }
            applyScreenTimeout(app, dpm, applied)

            prefs.edit().putStringSet(KEY_APPLIED, applied).apply()
        }
    }

    /**
     * Undoes what [apply] changed, where this app is allowed to. Called by the kiosk release
     * before Device Owner is given up. Keys that did not exist before are left alone (the app
     * has no way to delete a setting); the restore script deletes them over adb.
     */
    fun release(context: Context) {
        runCatching {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val canSecure = hasSecureSettings(app)
            val canSystem = canSecure || canWriteSystem(app)
            for (entry in secureEntries + locationEntry + systemEntries) {
                runCatching {
                    val allowed = if (entry.scope == Scope.SYSTEM) canSystem else canSecure
                    if (!allowed) return@runCatching
                    val original = prefs.getString(ORIGINAL_PREFIX + entry.scope + "." + entry.key, null)
                    val restoreTo = when (original) {
                        null -> return@runCatching // never applied by this app
                        ABSENT -> entry.restoreIfAbsent ?: return@runCatching
                        else -> original
                    }
                    put(app, entry, restoreTo)
                }
            }
            runCatching {
                val dpm = app.getSystemService(DevicePolicyManager::class.java)
                if (dpm != null && dpm.isDeviceOwnerApp(app.packageName) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val admin = ComponentName(app, HeadUnitDeviceAdminReceiver::class.java)
                    dpm.setSystemSetting(admin, Settings.System.SCREEN_OFF_TIMEOUT, RESTORED_TIMEOUT_MS.toString())
                }
            }
            prefs.edit().clear().apply()
        }
    }

    private fun applyEntry(context: Context, prefs: android.content.SharedPreferences, applied: MutableSet<String>, entry: Entry) {
        runCatching {
            val current = read(context, entry)
            if (current == entry.value) {
                applied.add(entry.key)
                return@runCatching
            }
            // Remember what the phone had the first time only, so a restore goes back to that.
            val originalKey = ORIGINAL_PREFIX + entry.scope + "." + entry.key
            if (!prefs.contains(originalKey)) {
                prefs.edit().putString(originalKey, current ?: ABSENT).apply()
            }
            if (put(context, entry, entry.value)) applied.add(entry.key)
        }
    }

    private fun applyScreenTimeout(context: Context, dpm: DevicePolicyManager, applied: MutableSet<String>) {
        // setSystemSetting exists from Android 9 and, as far as I know, only accepts brightness
        // and screen-off timeout; anything else throws, which the catch absorbs.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        runCatching {
            val current = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 0)
            if (current in 1..IDLE_TIMEOUT_MS) return@runCatching
            val admin = ComponentName(context, HeadUnitDeviceAdminReceiver::class.java)
            dpm.setSystemSetting(admin, Settings.System.SCREEN_OFF_TIMEOUT, IDLE_TIMEOUT_MS.toString())
            applied.add(Settings.System.SCREEN_OFF_TIMEOUT)
        }
    }

    private fun read(context: Context, entry: Entry): String? {
        val resolver = context.contentResolver
        return when (entry.scope) {
            Scope.GLOBAL -> Settings.Global.getString(resolver, entry.key)
            Scope.SECURE -> Settings.Secure.getString(resolver, entry.key)
            Scope.SYSTEM -> Settings.System.getString(resolver, entry.key)
        }
    }

    private fun put(context: Context, entry: Entry, value: String): Boolean {
        val resolver = context.contentResolver
        return when (entry.scope) {
            Scope.GLOBAL -> Settings.Global.putString(resolver, entry.key, value)
            Scope.SECURE -> Settings.Secure.putString(resolver, entry.key, value)
            Scope.SYSTEM -> Settings.System.putString(resolver, entry.key, value)
        }
    }

    private fun hasSecureSettings(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    private fun canWriteSystem(context: Context): Boolean = Settings.System.canWrite(context)
}
