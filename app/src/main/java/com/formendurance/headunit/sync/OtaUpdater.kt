package com.formendurance.headunit.sync

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Silent Over-The-Air (OTA) Firmware Updater for Form Head Unit.
 *
 * When form-headunit is registered as Device Owner (via setup-pixel.sh), Android's
 * PackageInstaller commits APK updates SILENTLY with zero user prompts, and
 * BootAndUpdateReceiver automatically relaunches the bike computer immediately after.
 *
 * What stops a bad update: the file must be this app (same package) at a higher version, its
 * SHA-256 must match when the phone supplied one, and Android itself refuses any APK that is
 * not signed with the key the installed app was signed with.
 */
object OtaUpdater {
    /** Largest APK accepted from a URL. Stops a wrong or hostile link filling the disk. */
    const val MAX_APK_BYTES = 96L * 1024L * 1024L

    /** One update at a time: two downloads used to write the same file at once. */
    private val busy = AtomicBoolean(false)

    /** True while a download or install hand-off is running. */
    fun isBusy(): Boolean = busy.get()

    /**
     * Told how an install ended, once Android reports back. `ok` is only ever false here:
     * a successful install replaces the app, so nothing is left running to be told.
     */
    @Volatile var onInstallFailed: ((message: String) -> Unit)? = null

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

    /** Null when [apkFile] is a newer build of this app; otherwise the reason it is refused. */
    private fun refusalReason(context: Context, apkFile: File, expectedSha256: String?): String? {
        if (!apkFile.exists() || apkFile.length() < 10_000L) return "invalid_apk"
        if (!expectedSha256.isNullOrBlank()) {
            val actual = sha256Hex(apkFile)
            if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) return "sha256_mismatch"
        }
        val pm = context.packageManager
        val incoming = pm.getPackageArchiveInfo(apkFile.absolutePath, 0) ?: return "invalid_apk"
        if (incoming.packageName != context.packageName) return "wrong_app"
        val installed = pm.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        val newer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            incoming.longVersionCode > installed.longVersionCode
        } else {
            incoming.versionCode > installed.versionCode
        }
        // Re-installing the same build would restart the app for nothing.
        return if (newer) null else "not_newer"
    }

    /**
     * Checks the APK and hands it to Android's PackageInstaller.
     * Returns null once the install is committed, or an error string. A commit is not yet a
     * finished install: Android reports the outcome to [BootAndUpdateReceiver], which calls
     * [onInstallFailed] if it did not go through.
     */
    fun installApkSilently(context: Context, apkFile: File, expectedSha256: String? = null): String? {
        val refusal = runCatching { refusalReason(context, apkFile, expectedSha256) }
            .getOrElse { it.message ?: "invalid_apk" }
        if (refusal != null) {
            apkFile.delete()
            return refusal
        }

        val installer = context.packageManager.packageInstaller
        var sessionId = -1
        return runCatching {
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(context.packageName)
            sessionId = installer.createSession(params)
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
        }.getOrElse { err ->
            // Do not leave a half-written session behind to take up space.
            if (sessionId >= 0) runCatching { installer.abandonSession(sessionId) }
            err.message ?: "install_failed"
        }
    }

    /**
     * Downloads an APK over HTTPS and installs it silently via Device Owner.
     * [onFinished] gets false if the update did not reach a committed install.
     * [beforeInstall], when given, runs after the download and just before the install is
     * committed; if it returns false the file is dropped and the update counts as not done.
     */
    fun downloadAndInstallFromUrl(
        context: Context,
        urlString: String,
        expectedSha256: String? = null,
        onStatus: (String) -> Unit,
        onFinished: ((Boolean) -> Unit)? = null,
        beforeInstall: (() -> Boolean)? = null
    ) {
        if (!busy.compareAndSet(false, true)) {
            onStatus("Update already running")
            // Deliberately no onFinished: this request changed nothing, and its caller must not
            // switch Wi-Fi off underneath the download that is running.
            return
        }
        Thread {
            val dest = File(context.cacheDir, "ota_wifi_update.apk")
            val ok = runCatching {
                onStatus("OTA Downloading…")
                val conn = (java.net.URL(urlString).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                }
                try {
                    if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode}")
                    val declared = conn.contentLengthLong
                    if (declared > MAX_APK_BYTES) throw IOException("file too large")
                    val total = declared.coerceAtLeast(1L)
                    conn.inputStream.use { input ->
                        dest.outputStream().use { out ->
                            val buf = ByteArray(16_384)
                            var read = 0L
                            var lastPct = -1
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                read += n
                                if (read > MAX_APK_BYTES) throw IOException("file too large")
                                out.write(buf, 0, n)
                                val pct = ((read * 100L) / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct && pct % 10 == 0) {
                                    lastPct = pct
                                    onStatus("OTA $pct%")
                                }
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                if (beforeInstall != null && !beforeInstall()) throw IOException("deferred")
                onStatus("Installing OTA…")
                val err = installApkSilently(context, dest, expectedSha256)
                onStatus(if (err == null) "OTA Restarting…" else "OTA Err: $err")
                err == null
            }.getOrElse {
                onStatus("OTA Failed: ${it.message ?: "net"}")
                false
            }
            if (!ok) dest.delete()
            busy.set(false)
            onFinished?.invoke(ok)
        }.start()
    }
}
