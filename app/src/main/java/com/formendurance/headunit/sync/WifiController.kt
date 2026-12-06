@file:Suppress("DEPRECATION")

package com.formendurance.headunit.sync

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.SupplicantState
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.formendurance.headunit.device.FormDeviceStyle

data class WifiStatus(
    val enabled: Boolean,
    val connected: Boolean,
    val hasInternet: Boolean,
    val ssid: String?
)

/** What this unit can do to join a network: open and WPA/WPA2 personal only. */
enum class WifiSecurity { OPEN, PSK, UNSUPPORTED }

/** One visible network, one entry per name. [level] is 0 (weakest) to 4 (strongest). */
data class WifiNetwork(
    val ssid: String,
    val level: Int,
    val security: WifiSecurity,
    val connected: Boolean
)

sealed class ScanOutcome {
    /** [fresh] is false when Android throttled the scan and these are the previous results. */
    data class Networks(val list: List<WifiNetwork>, val fresh: Boolean) : ScanOutcome()
    object WifiOff : ScanOutcome()
    /** No permission, or Android refused to give scan results. */
    object Blocked : ScanOutcome()
}

enum class ConnectFailure { WRONG_PASSWORD, TIMED_OUT, WIFI_OFF, REJECTED }

sealed class ConnectOutcome {
    object Connected : ConnectOutcome()
    data class Failed(val reason: ConnectFailure) : ConnectOutcome()
    /** This app is not Device Owner, so Android will not let it manage networks. */
    object Unsupported : ConnectOutcome()
}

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

    // ── Network picker support (scan, connect, forget) ────────────────────────
    // All callbacks arrive on the main thread. Call from the main thread.

    private const val SCAN_TIMEOUT_MS = 10_000L
    private const val CONNECT_TIMEOUT_MS = 20_000L
    private const val CONNECT_POLL_MS = 500L

    private var activeConnect: ConnectRun? = null

    private fun cleanSsid(raw: String?): String? {
        val s = raw?.trim()?.removePrefix("\"")?.removeSuffix("\"")
        return s?.takeIf {
            it.isNotBlank() &&
                !it.equals("<unknown ssid>", ignoreCase = true) &&
                !it.equals("0x", ignoreCase = true)
        }
    }

    /** The network this unit is joined to right now (even without internet), or null. */
    fun currentSsid(context: Context): String? = runCatching {
        val wm = wifiManager(context) ?: return null
        if (!wm.isWifiEnabled) return null
        @Suppress("DEPRECATION")
        val info = wm.connectionInfo ?: return null
        if (info.supplicantState != SupplicantState.COMPLETED) return null
        cleanSsid(info.ssid)
    }.getOrNull()

    /** Marks the joined network and sorts: joined first, then strongest first. */
    fun arrange(list: List<WifiNetwork>, currentSsid: String?): List<WifiNetwork> =
        list.map { it.copy(connected = currentSsid != null && it.ssid == currentSsid) }
            .sortedWith(compareByDescending<WifiNetwork> { it.connected }.thenByDescending { it.level })

    private fun securityOf(capabilities: String): WifiSecurity {
        val c = capabilities.uppercase()
        return when {
            c.contains("EAP") || c.contains("WEP") || c.contains("OWE") -> WifiSecurity.UNSUPPORTED
            // WPA3-only needs protected management frames, which the old config API cannot ask for.
            c.contains("SAE") && !c.contains("PSK") -> WifiSecurity.UNSUPPORTED
            c.contains("PSK") -> WifiSecurity.PSK
            c.contains("WPA") || c.contains("RSN") -> WifiSecurity.UNSUPPORTED
            else -> WifiSecurity.OPEN
        }
    }

    /** Visible networks from Android's last scan; null if Android refuses to hand them over. */
    private fun readNetworks(wm: WifiManager, app: Context): List<WifiNetwork>? {
        val results: List<ScanResult> = try {
            wm.scanResults ?: emptyList()
        } catch (e: SecurityException) {
            return null
        } catch (e: Exception) {
            return emptyList()
        }
        val current = currentSsid(app)
        @Suppress("DEPRECATION")
        val named = results.mapNotNull { r ->
            val name = r.SSID?.takeIf { it.isNotBlank() && !it.equals("<unknown ssid>", ignoreCase = true) }
                ?: return@mapNotNull null
            val level = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) wm.calculateSignalLevel(r.level)
                else WifiManager.calculateSignalLevel(r.level, 5)
            }.getOrDefault(0).coerceIn(0, 4)
            WifiNetwork(name, level, securityOf(r.capabilities ?: ""), name == current)
        }
        val strongest = named.groupBy { it.ssid }.map { (_, same) -> same.maxByOrNull { it.level }!! }
        return arrange(strongest, current)
    }

    /**
     * Starts a scan and reports the visible networks once. Returns a function that cancels it
     * (safe to call after the result has arrived).
     */
    fun scan(context: Context, onResult: (ScanOutcome) -> Unit): () -> Unit {
        val run = ScanRun(context.applicationContext, onResult)
        run.start()
        return run::cancel
    }

    private class ScanRun(
        private val app: Context,
        private val onResult: (ScanOutcome) -> Unit
    ) {
        private val handler = Handler(Looper.getMainLooper())
        private var finished = false
        private var registered = false
        private val wm = wifiManager(app)

        private val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                finish(intent?.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, true) ?: true)
            }
        }
        private val timeout = Runnable { finish(fresh = false) }

        fun start() {
            val manager = wm
            if (manager == null) { deliver(ScanOutcome.Blocked); return }
            if (!runCatching { manager.isWifiEnabled }.getOrDefault(false)) {
                deliver(ScanOutcome.WifiOff); return
            }
            registered = runCatching {
                app.registerReceiver(receiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION))
            }.isSuccess
            val started = try {
                manager.startScan()
            } catch (e: SecurityException) {
                deliver(ScanOutcome.Blocked); return
            } catch (e: Exception) {
                false
            }
            // Android throttles scans: when it refuses, the last results are the best there is.
            if (!started) finish(fresh = false) else handler.postDelayed(timeout, SCAN_TIMEOUT_MS)
        }

        private fun finish(fresh: Boolean) {
            val manager = wm
            val list = if (manager == null) null else readNetworks(manager, app)
            deliver(if (list == null) ScanOutcome.Blocked else ScanOutcome.Networks(list, fresh))
        }

        private fun deliver(outcome: ScanOutcome) {
            if (finished) return
            cancel()
            onResult(outcome)
        }

        fun cancel() {
            finished = true
            handler.removeCallbacks(timeout)
            if (registered) {
                registered = false
                runCatching { app.unregisterReceiver(receiver) }
            }
        }
    }

    private fun quoted(s: String) = "\"" + s + "\""

    private fun removeSaved(wm: WifiManager, ssid: String): Boolean {
        var removed = false
        @Suppress("DEPRECATION")
        val saved = runCatching { wm.configuredNetworks }.getOrNull().orEmpty()
        for (cfg in saved) {
            if (cfg.SSID == quoted(ssid)) {
                // Returns false for a network another app owns; nothing to do about that.
                if (runCatching { wm.removeNetwork(cfg.networkId) }.getOrDefault(false)) removed = true
            }
        }
        return removed
    }

    @Suppress("DEPRECATION")
    private fun buildConfig(ssid: String, password: String?): WifiConfiguration =
        WifiConfiguration().apply {
            SSID = quoted(ssid)
            if (password == null) {
                allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
            } else {
                allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
                // A 64-character hex string is the raw key and goes in unquoted; anything else is a passphrase.
                preSharedKey = if (password.length == 64 && password.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                    password
                } else {
                    quoted(password)
                }
            }
        }

    /**
     * Joins [ssid] ([password] null for an open network) and reports once. Only a Device Owner
     * app may do this on Android 10+; anything else gets [ConnectOutcome.Unsupported].
     * Returns a function that abandons the attempt.
     */
    fun connect(context: Context, ssid: String, password: String?, onResult: (ConnectOutcome) -> Unit): () -> Unit {
        val app = context.applicationContext
        activeConnect?.cancel()
        activeConnect = null
        val wm = wifiManager(app)
        if (wm == null || !isWifiEnabled(app)) {
            onResult(ConnectOutcome.Failed(ConnectFailure.WIFI_OFF)); return {}
        }
        val netId = runCatching {
            removeSaved(wm, ssid)
            @Suppress("DEPRECATION")
            wm.addNetwork(buildConfig(ssid, password))
        }.getOrDefault(-1)
        if (netId == -1) {
            onResult(
                if (FormDeviceStyle.isDedicatedUnit(app)) ConnectOutcome.Failed(ConnectFailure.REJECTED)
                else ConnectOutcome.Unsupported
            )
            return {}
        }
        @Suppress("DEPRECATION")
        val enabled = runCatching { wm.enableNetwork(netId, true) }.getOrDefault(false)
        if (!enabled) {
            runCatching { wm.removeNetwork(netId) }
            onResult(ConnectOutcome.Failed(ConnectFailure.REJECTED)); return {}
        }
        @Suppress("DEPRECATION")
        runCatching { wm.saveConfiguration() }
        runCatching { wm.reconnect() }
        val run = ConnectRun(app, wm, ssid, netId, onResult)
        activeConnect = run
        run.start()
        return run::cancel
    }

    private class ConnectRun(
        private val app: Context,
        private val wm: WifiManager,
        private val ssid: String,
        private val netId: Int,
        private val onResult: (ConnectOutcome) -> Unit
    ) {
        private val handler = Handler(Looper.getMainLooper())
        private val deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS
        private var finished = false
        private var registered = false
        /** A handshake that then drops is how a wrong password looks on phones that report no error. */
        private var sawHandshake = false

        private val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent == null) return
                @Suppress("DEPRECATION")
                val state = intent.getParcelableExtra<SupplicantState>(WifiManager.EXTRA_NEW_STATE)
                if (state == SupplicantState.FOUR_WAY_HANDSHAKE || state == SupplicantState.GROUP_HANDSHAKE) {
                    sawHandshake = true
                }
                if (intent.getIntExtra(WifiManager.EXTRA_SUPPLICANT_ERROR, -1) == WifiManager.ERROR_AUTHENTICATING) {
                    fail(ConnectFailure.WRONG_PASSWORD)
                    return
                }
                tick()
            }
        }

        private val poll = object : Runnable {
            override fun run() { tick() }
        }

        fun start() {
            registered = runCatching {
                @Suppress("DEPRECATION")
                app.registerReceiver(receiver, IntentFilter(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION))
            }.isSuccess
            handler.postDelayed(poll, CONNECT_POLL_MS)
        }

        /** Joined means: the supplicant finished, on the network we just added. */
        private fun tick() {
            if (finished) return
            val joined = runCatching {
                @Suppress("DEPRECATION")
                val info = wm.connectionInfo
                info != null && info.networkId == netId && info.supplicantState == SupplicantState.COMPLETED &&
                    cleanSsid(info.ssid) == ssid
            }.getOrDefault(false)
            when {
                joined -> end(ConnectOutcome.Connected)
                !runCatching { wm.isWifiEnabled }.getOrDefault(false) -> fail(ConnectFailure.WIFI_OFF)
                System.currentTimeMillis() >= deadline ->
                    fail(if (sawHandshake) ConnectFailure.WRONG_PASSWORD else ConnectFailure.TIMED_OUT)
                else -> {
                    handler.removeCallbacks(poll)
                    handler.postDelayed(poll, CONNECT_POLL_MS)
                }
            }
        }

        /** A failed attempt must not leave a saved config that Android keeps retrying. */
        private fun fail(reason: ConnectFailure) {
            if (finished) return
            runCatching { wm.removeNetwork(netId) }
            end(ConnectOutcome.Failed(reason))
        }

        private fun end(outcome: ConnectOutcome) {
            if (finished) return
            cancel()
            onResult(outcome)
        }

        fun cancel() {
            finished = true
            handler.removeCallbacks(poll)
            if (registered) {
                registered = false
                runCatching { app.unregisterReceiver(receiver) }
            }
            if (activeConnect === this) activeConnect = null
        }
    }

    /** Removes this network's saved settings and drops the link if it is the joined one. */
    fun forget(context: Context, ssid: String): Boolean = runCatching {
        val wm = wifiManager(context) ?: return false
        val wasJoined = currentSsid(context) == ssid
        val removed = removeSaved(wm, ssid)
        if (wasJoined) {
            @Suppress("DEPRECATION")
            runCatching { wm.disconnect() }
        }
        removed || wasJoined
    }.getOrDefault(false)
}
