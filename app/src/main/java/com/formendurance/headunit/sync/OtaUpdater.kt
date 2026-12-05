package com.formendurance.headunit.sync

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File
import java.security.MessageDigest

/**
 * Silent Over-The-Air (OTA) Firmware Updater for Form Head Unit.
 *
 * When form-headunit is registered as Device Owner (via setup-pixel.sh), Android's
 * PackageInstaller commits APK updates SILENTLY with zero user prompts, and
 * BootAndUpdateReceiver automatically relaunches the bike computer immediately after.
 */
object OtaUpdater {

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Verifies SHA-256 (if provided) and installs the new APK via Android PackageInstaller.
     * Returns null on success (install committed), or an error string on failure.
     */
    fun installApkSilently(context: Context, apkFile: File, expectedSha256: String? = null): String? {
        if (!apkFile.exists() || apkFile.length() < 10_000L) return "invalid_apk"
        if (!expectedSha256.isNullOrBlank()) {
            val actual = sha256Hex(apkFile)
            if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
                apkFile.delete()
                return "sha256_mismatch"
            }
        }

        return runCatching {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                session.openWrite("form-headunit-ota.apk", 0, apkFile.length()).use { out ->
                    apkFile.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val callbackIntent = Intent(context, BootAndUpdateReceiver::class.java).apply {
                    action = BootAndUpdateReceiver.ACTION_OTA_RESULT
                }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val pending = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags)
                session.commit(pending.intentSender)
            }
            null
        }.getOrElse { it.message ?: "install_failed" }
    }

    /**
     * Downloads an APK over Wi-Fi/HTTPS in ~2 seconds and installs it silently via Device Owner.
     */
    fun downloadAndInstallFromUrl(
        context: Context,
        urlString: String,
        expectedSha256: String? = null,
        onStatus: (String) -> Unit,
        onFinished: ((Boolean) -> Unit)? = null
    ) {
        Thread {
            runCatching {
                onStatus("OTA Downloading…")
                val conn = (java.net.URL(urlString).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                }
                if (conn.responseCode !in 200..299) {
                    onStatus("OTA HTTP ${conn.responseCode}")
                    onFinished?.invoke(false)
                    return@Thread
                }
                val total = conn.contentLengthLong.coerceAtLeast(1L)
                val dest = File(context.cacheDir, "ota_wifi_update.apk")
                conn.inputStream.use { input ->
                    dest.outputStream().use { out ->
                        val buf = ByteArray(16_384)
                        var read = 0L
                        var lastPct = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            read += n
                            val pct = ((read * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct && pct % 10 == 0) {
                                lastPct = pct
                                onStatus("OTA $pct%")
                            }
                        }
                    }
                }
                onStatus("Installing OTA…")
                val err = installApkSilently(context, dest, expectedSha256)
                onStatus(if (err == null) "OTA Restarting…" else "OTA Err: $err")
                onFinished?.invoke(err == null)
            }.onFailure {
                onStatus("OTA Failed: ${it.message ?: "net"}")
                onFinished?.invoke(false)
            }
        }.start()
    }
}
