package com.formendurance.headunit.sync

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build

data class WifiStatus(
    val enabled: Boolean,
    val connected: Boolean,
    val hasInternet: Boolean,
    val ssid: String?
)

/**
 * Controls and inspects Pixel 3 Wi-Fi state.
 * Because Form Head Unit runs as Device Owner, WifiManager.setWifiEnabled works silently
 * without system popups on Android 12, enabling automatic Wi-Fi wake for 3-second OTA updates
 * and quick battery-saver toggling from Sensors.
 */
object WifiController {
    private const val PREFS_NAME = "form_headunit"
    private const val KEY_AUTO_WIFI_OFF = "ota_auto_wifi_off"

    private fun wifiManager(context: Context): WifiManager? =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    fun isWifiEnabled(context: Context): Boolean =
        runCatching { wifiManager(context)?.isWifiEnabled == true }.getOrDefault(false)

    fun hasInternet(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    fun getStatus(context: Context): WifiStatus {
        val wm = wifiManager(context)
        val enabled = runCatching { wm?.isWifiEnabled == true }.getOrDefault(false)
        val cm = runCatching {
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull()
        val caps = runCatching { cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) } }.getOrNull()
        val isWifiTransport = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val internet = caps != null &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

        val wifiInfo: WifiInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (caps?.transportInfo as? WifiInfo) ?: runCatching {
                @Suppress("DEPRECATION")
                wm?.connectionInfo
            }.getOrNull()
        } else {
            runCatching {
                @Suppress("DEPRECATION")
                wm?.connectionInfo
            }.getOrNull()
        }

        val rawSsid = wifiInfo?.ssid?.trim()?.removePrefix("\"")?.removeSuffix("\"")
        val cleanSsid = rawSsid?.takeIf {
            it.isNotBlank() &&
                !it.equals("<unknown ssid>", ignoreCase = true) &&
                !it.equals("0x", ignoreCase = true)
        }

        val connected = enabled && isWifiTransport && internet
        return WifiStatus(
            enabled = enabled,
            connected = connected,
            hasInternet = internet,
            ssid = if (connected || (enabled && isWifiTransport)) cleanSsid else null
        )
    }

    @Suppress("DEPRECATION")
    fun setWifiEnabled(context: Context, enabled: Boolean): Boolean =
        runCatching { wifiManager(context)?.setWifiEnabled(enabled) == true }.getOrDefault(false)

    fun waitForInternet(context: Context, timeoutMs: Long = 12_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (hasInternet(context)) return true
            runCatching { Thread.sleep(350L) }
        }
        return hasInternet(context)
    }

    fun isAutoOffPending(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_WIFI_OFF, false)

    fun setAutoOffPending(context: Context, pending: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_WIFI_OFF, pending)
            .commit()
    }

    fun consumeAutoOffAfterOta(context: Context) {
        if (!isAutoOffPending(context)) return
        setAutoOffPending(context, false)
        setWifiEnabled(context, false)
    }
}
