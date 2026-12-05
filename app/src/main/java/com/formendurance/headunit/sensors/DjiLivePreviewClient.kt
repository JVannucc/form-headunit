package com.formendurance.headunit.sensors

import android.content.Context
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.PatternMatcher
import android.view.SurfaceHolder

/**
 * Battery-safe Wi-Fi Live Viewfinder client for DJI Osmo Action 4.
 *
 * Uses Android's native WifiNetworkSpecifier + Snapdragon hardware MediaPlayer decoder
 * (zero 30 MB video SDK bloat):
 *  1. Joins the Action 4's local `OsmoAction4-*` Wi-Fi AP on demand
 *  2. Streams the live H.264/RTSP preview (`rtsp://192.168.2.1/live`) to a SurfaceView
 *  3. Automatically tears down the Wi-Fi link & releases the decoder when closed
 *     so Wi-Fi never drains battery during your ride.
 */
class DjiLivePreviewClient(
    private val context: Context,
    private val onStatus: (String) -> Unit
) {
    companion object {
        private const val DEFAULT_PREVIEW_URI = "rtsp://192.168.2.1/live"
        private const val DEFAULT_SSID_PREFIX = "OsmoAction"
        private const val DEFAULT_WIFI_PASS = "12341234"
    }

    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var player: MediaPlayer? = null

    @Volatile var active: Boolean = false
        private set

    fun startPreview(
        surfaceHolder: SurfaceHolder,
        ssidPrefix: String = DEFAULT_SSID_PREFIX,
        passphrase: String = DEFAULT_WIFI_PASS,
        streamUrl: String = DEFAULT_PREVIEW_URI
    ) {
        stopPreview()
        active = true
        onStatus("Connecting to Action 4 Wi-Fi…")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val spec = WifiNetworkSpecifier.Builder()
                .setSsidPattern(PatternMatcher(ssidPrefix, PatternMatcher.PATTERN_PREFIX))
                .setWpa2Passphrase(passphrase)
                .build()
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(spec)
                .build()

            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    cm.bindProcessToNetwork(network)
                    onStatus("Wi-Fi linked · Buffering live view…")
                    startMediaPlayer(surfaceHolder, streamUrl)
                }

                override fun onUnavailable() {
                    onStatus("Action 4 Wi-Fi not found (wake camera first)")
                    active = false
                }

                override fun onLost(network: Network) {
                    onStatus("Preview disconnected")
                    stopMediaPlayer()
                }
            }
            networkCallback = cb
            runCatching { cm.requestNetwork(req, cb) }
                .onFailure { onStatus("Wi-Fi request failed: ${it.message}") }
        } else {
            // API 28 fallback: assumes already connected to Action 4 Wi-Fi
            startMediaPlayer(surfaceHolder, streamUrl)
        }
    }

    fun stopPreview() {
        active = false
        stopMediaPlayer()
        networkCallback?.let { cb ->
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        runCatching { cm.bindProcessToNetwork(null) }
    }

    private fun startMediaPlayer(holder: SurfaceHolder, streamUrl: String) {
        stopMediaPlayer()
        runCatching {
            val mp = MediaPlayer().apply {
                setDisplay(holder)
                setDataSource(context, Uri.parse(streamUrl))
                setOnPreparedListener {
                    onStatus("LIVE VIEWFINDER")
                    start()
                }
                setOnErrorListener { _, what, extra ->
                    onStatus("Stream error ($what/$extra)")
                    true
                }
                prepareAsync()
            }
            player = mp
        }.onFailure { err ->
            onStatus("Preview error: ${err.message}")
        }
    }

    private fun stopMediaPlayer() {
        runCatching {
            player?.stop()
            player?.release()
        }
        player = null
    }
}
