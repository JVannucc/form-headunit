package com.formendurance.headunit.device

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import com.formendurance.headunit.sync.OtaUpdater
import com.formendurance.headunit.sync.WifiController
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Updates the unit from GitHub releases while it is charging. See docs/AUTO-UPDATE.md for every
 * way this can go wrong and which line below answers it.
 *
 * Android runs [AutoUpdateJobService] only while the unit is charging, so the whole thing costs
 * nothing on the bike. The actual install is [OtaUpdater]'s silent Device Owner install, which
 * already refuses another app, a wrong key, a lower version and a bad checksum.
 */
object AutoUpdater {
    private const val RELEASE_URL = "https://api.github.com/repos/JVannucc/form-headunit/releases/latest"
    private const val APK_ASSET = "form-headunit.apk"
    private const val SHA_ASSET = "form-headunit.apk.sha256"

    private const val JOB_ID = 7301
    private const val PREFS = "form_auto_update"

    /** How often Android may start the job while charging. Each start still obeys [Outcome.retryAfterMs]. */
    private const val JOB_PERIOD_MS = 3L * 60L * 60L * 1000L
    private const val WIFI_WAIT_MS = 45_000L
    private const val INSTALL_WAIT_MS = 8L * 60L * 1000L
    private const val MAX_ATTEMPTS_PER_TAG = 3
    private const val MAX_JSON_BYTES = 512 * 1024
    private const val MAX_SHA_BYTES = 4 * 1024
    private const val SPARE_STORAGE_BYTES = 20L * 1024L * 1024L

    /** Anything before 2024-01-01 UTC means the clock has not been set yet (see [ClockDiscipline]). */
    private const val EARLIEST_PLAUSIBLE_UTC_MS = 1_704_067_200_000L

    /** Same names RideJournal uses. A journal file that exists means a ride is not finished with. */
    private const val JOURNAL_DIR = "active_ride_journal"
    private const val JOURNAL_RECORDS = "records.jsonl"
    private const val STALE_JOURNAL_BYTES = 2_000L
    private const val STALE_JOURNAL_AGE_MS = 12L * 60L * 60L * 1000L

    private const val K_OUTCOME = "outcome"
    private const val K_DETAIL = "detail"
    private const val K_AT_WALL = "at_wall_ms"
    private const val K_AT_ELAPSED = "at_elapsed_ms"
    private const val K_BOOT = "boot_count"
    private const val K_ATTEMPT_TAG = "attempt_tag"
    private const val K_ATTEMPT_COUNT = "attempt_count"

    private const val HOUR_MS = 60L * 60L * 1000L

    /**
     * How the last check ended. The single value the rest of the app reads. [retryAfterMs] is how
     * long to leave GitHub alone afterwards: a check that did not get as far as a real answer
     * (no Wi-Fi, no clock, an error) may be tried again sooner than one that did.
     */
    enum class Outcome(val retryAfterMs: Long) {
        UP_TO_DATE(12 * HOUR_MS),
        UPDATING(12 * HOUR_MS),
        /** A newer build exists but the unit was in use, so it was not downloaded or installed. */
        WAITING(3 * HOUR_MS),
        RATE_LIMITED(12 * HOUR_MS),
        /** The same tag failed [MAX_ATTEMPTS_PER_TAG] times; waits for a newer tag. */
        GAVE_UP(12 * HOUR_MS),
        NO_WIFI(3 * HOUR_MS),
        CLOCK_NOT_SET(3 * HOUR_MS),
        FAILED(3 * HOUR_MS)
    }

    /** [ageMs] is null when the time of the check cannot be trusted (the clock moved backwards). */
    data class UpdateStatus(val outcome: Outcome, val detail: String, val ageMs: Long?)

    /** Whether it is safe to restart the app. One value, decided in [installGate]. */
    sealed class InstallGate {
        object Open : InstallGate()
        data class Closed(val reason: String) : InstallGate()
    }

    /**
     * Set by the activity. Called from a background thread when the screen is on: return true only
     * if the app is on Overview and nothing is recording. Null (app not showing) or false means
     * "do not restart it now". When the screen is off this is not asked.
     */
    @Volatile var installAllowedWhenScreenOn: (() -> Boolean)? = null

    /** One check at a time. */
    private val running = AtomicBoolean(false)

    // ── Scheduling ────────────────────────────────────────────────────────────

    /**
     * Makes sure Android has the charging job. Safe to call on every app start: an existing job is
     * left alone so its timing is not reset. Android drops jobs when the app is updated, which is
     * why it is called at start rather than once.
     */
    fun ensureScheduled(context: Context) {
        runCatching {
            val app = context.applicationContext
            val scheduler = app.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            // No network requirement on purpose: Wi-Fi is off on this unit, and a job that waits for
            // an unmetered network would never start. The job turns Wi-Fi on itself.
            val info = JobInfo.Builder(JOB_ID, ComponentName(app, AutoUpdateJobService::class.java))
                .setRequiresCharging(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                .setPersisted(true)
                .setPeriodic(JOB_PERIOD_MS, JOB_PERIOD_MS)
                .build()
            scheduler.schedule(info)
        }
    }

    // ── What the app shows ────────────────────────────────────────────────────

    /** The last recorded check, or null if there has never been one. */
    fun status(context: Context): UpdateStatus? {
        val app = context.applicationContext
        val prefs = prefs(app)
        val outcome = prefs.getString(K_OUTCOME, null)
            ?.let { name -> runCatching { Outcome.valueOf(name) }.getOrNull() } ?: return null
        return UpdateStatus(outcome, prefs.getString(K_DETAIL, "").orEmpty(), ageMs(app, prefs))
    }

    /** For example "Checked for updates 2 h ago · up to date". */
    fun statusLine(context: Context): String {
        val app = context.applicationContext
        val s = status(app) ?: return "Never checked for updates"
        val head = s.ageMs?.let { "Checked for updates ${agoText(it)}" } ?: "Checked for updates"
        val tail = when (s.outcome) {
            Outcome.UP_TO_DATE -> "up to date"
            Outcome.UPDATING -> {
                val installed = installedVersion(app)
                val target = parseVersion(s.detail)
                // The app that wrote "installing" is gone once the install worked: the new one reads it.
                if (installed != null && target != null && compareVersions(installed, target) >= 0) {
                    "updated to ${s.detail}"
                } else {
                    "installing ${s.detail}"
                }
            }
            Outcome.WAITING -> "update ${s.detail} waiting"
            Outcome.RATE_LIMITED -> "GitHub busy"
            Outcome.GAVE_UP -> "update ${s.detail} failed"
            Outcome.NO_WIFI -> "no Wi-Fi"
            Outcome.CLOCK_NOT_SET -> "clock not set"
            Outcome.FAILED -> "failed"
        }
        return "$head · $tail"
    }

    private fun agoText(ageMs: Long): String {
        val minutes = ageMs / 60_000L
        return when {
            minutes < 1 -> "just now"
            minutes < 60 -> "$minutes min ago"
            minutes < 48 * 60 -> "${minutes / 60} h ago"
            else -> "${minutes / (24 * 60)} days ago"
        }
    }

    // ── Guards ────────────────────────────────────────────────────────────────

    /**
     * Closed while a ride is recording, paused, on its summary, or waiting to be recovered:
     * RideRecorderService creates the journal when a ride begins and removes it only after the
     * ride is saved or discarded. Read-only.
     */
    fun rideGate(context: Context): InstallGate {
        val file = File(File(context.applicationContext.filesDir, JOURNAL_DIR), JOURNAL_RECORDS)
        if (!file.exists()) return InstallGate.Open
        // A ride that began but never recorded leaves a tiny file that nothing cleans up until the
        // next ride. That must not block updates for ever.
        val stale = file.length() < STALE_JOURNAL_BYTES &&
            System.currentTimeMillis() - file.lastModified() > STALE_JOURNAL_AGE_MS
        return if (stale) InstallGate.Open else InstallGate.Closed("ride journal present")
    }

    /** [rideGate], and the unit must not be in someone's hands on a screen other than Overview. */
    fun installGate(context: Context): InstallGate {
        val app = context.applicationContext
        val ride = rideGate(app)
        if (ride is InstallGate.Closed) return ride
        val power = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (power != null && !power.isInteractive) return InstallGate.Open
        val allowed = installAllowedWhenScreenOn?.let { ask -> runCatching { ask() }.getOrDefault(false) } ?: false
        return if (allowed) InstallGate.Open else InstallGate.Closed("screen in use")
    }

    // ── The check ─────────────────────────────────────────────────────────────

    /** What one check decided. [installStarted] means Wi-Fi's auto-off now belongs to the install. */
    private class Verdict(val outcome: Outcome, val detail: String = "", val installStarted: Boolean = false)

    /**
     * Runs one check on the calling thread (call it from a background thread). [shouldStop] turns
     * true when Android ends the job, for example because the charger was unplugged.
     */
    fun runCheck(context: Context, shouldStop: () -> Boolean) {
        val app = context.applicationContext
        if (!running.compareAndSet(false, true)) return
        try {
            checkOnce(app, shouldStop)
        } finally {
            running.set(false)
        }
    }

    private fun checkOnce(app: Context, shouldStop: () -> Boolean) {
        if (!isDue(app)) return
        // No radio and no record while a ride exists or another update is running.
        if (rideGate(app) is InstallGate.Closed) return
        if (OtaUpdater.isBusy()) return
        if (System.currentTimeMillis() < EARLIEST_PLAUSIBLE_UTC_MS) {
            record(app, Outcome.CLOCK_NOT_SET, "")
            return
        }

        val wokeWifi = !WifiController.hasInternet(app) && !WifiController.isWifiEnabled(app)
        var installStarted = false
        try {
            if (!WifiController.hasInternet(app)) {
                if (wokeWifi) {
                    // Set before switching on so a crash from here on still ends with Wi-Fi off.
                    WifiController.setAutoOffPending(app, true)
                    WifiController.setWifiEnabled(app, true)
                }
                if (!waitForInternet(app, shouldStop)) {
                    if (!shouldStop()) record(app, Outcome.NO_WIFI, "")
                    return
                }
            }
            if (shouldStop()) return
            val verdict = fetchAndInstall(app, wokeWifi, shouldStop) ?: return
            installStarted = verdict.installStarted
            record(app, verdict.outcome, verdict.detail)
        } finally {
            if (wokeWifi && !installStarted && !OtaUpdater.isBusy()) WifiController.consumeAutoOffAfterOta(app)
        }
    }

    private fun waitForInternet(app: Context, shouldStop: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + WIFI_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (shouldStop()) return false
            if (WifiController.waitForInternet(app, 2_000L)) return true
        }
        return WifiController.hasInternet(app)
    }

    /** Null means: change nothing and record nothing (stopped, or an update is running elsewhere). */
    private fun fetchAndInstall(app: Context, wokeWifi: Boolean, shouldStop: () -> Boolean): Verdict? {
        val json = try {
            JSONObject(httpGetText(RELEASE_URL, "application/vnd.github+json", MAX_JSON_BYTES))
        } catch (e: HttpFailure) {
            return if (e.code == 403 || e.code == 429) Verdict(Outcome.RATE_LIMITED, "HTTP ${e.code}")
            else Verdict(Outcome.FAILED, "HTTP ${e.code}")
        } catch (e: Exception) {
            return Verdict(Outcome.FAILED, e.message ?: "network")
        }

        val tag = json.optString("tag_name")
        val latest = parseVersion(tag) ?: return Verdict(Outcome.FAILED, "unreadable version $tag")
        if (json.optBoolean("draft") || json.optBoolean("prerelease")) return Verdict(Outcome.FAILED, "not a full release")
        val installed = installedVersion(app) ?: return Verdict(Outcome.FAILED, "own version unreadable")
        // Strictly newer only: the same or an older tag never touches the unit.
        if (compareVersions(latest, installed) <= 0) return Verdict(Outcome.UP_TO_DATE, tag)

        var apkUrl = ""
        var shaUrl = ""
        var apkBytes = 0L
        val assets = json.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val url = asset.optString("browser_download_url")
                when (asset.optString("name")) {
                    APK_ASSET -> { apkUrl = url; apkBytes = asset.optLong("size", 0L) }
                    SHA_ASSET -> shaUrl = url
                }
            }
        }
        if (!apkUrl.startsWith("https://")) return Verdict(Outcome.FAILED, "no apk in $tag")
        if (!shaUrl.startsWith("https://")) return Verdict(Outcome.FAILED, "no checksum in $tag")
        if (apkBytes <= 0L || apkBytes > OtaUpdater.MAX_APK_BYTES) return Verdict(Outcome.FAILED, "bad apk size")

        val prefs = prefs(app)
        val sameTag = prefs.getString(K_ATTEMPT_TAG, null) == tag
        val tried = if (sameTag) prefs.getInt(K_ATTEMPT_COUNT, 0) else 0
        if (tried >= MAX_ATTEMPTS_PER_TAG) return Verdict(Outcome.GAVE_UP, tag)

        val freeBytes = runCatching { StatFs(app.cacheDir.path).availableBytes }.getOrDefault(0L)
        if (freeBytes < apkBytes * 2 + SPARE_STORAGE_BYTES) return Verdict(Outcome.FAILED, "storage low")

        val shaText = runCatching { httpGetText(shaUrl, "text/plain", MAX_SHA_BYTES) }.getOrNull()
        val sha = shaText?.let { parseSha256(it) } ?: return Verdict(Outcome.FAILED, "checksum unreadable")

        if (shouldStop()) return null
        val gate = installGate(app)
        if (gate is InstallGate.Closed) return Verdict(Outcome.WAITING, tag)

        // Counted before the download, so a crash during it still counts as a try.
        prefs.edit().putString(K_ATTEMPT_TAG, tag).putInt(K_ATTEMPT_COUNT, tried + 1).commit()
        // The new build reads this back to say "updated to ...", so it is written before the
        // process is replaced.
        record(app, Outcome.UPDATING, tag)

        val finished = CountDownLatch(1)
        val committed = AtomicBoolean(false)
        val deferred = AtomicBoolean(false)
        val ranElsewhere = AtomicBoolean(false)
        val lastStatus = AtomicReference("")
        OtaUpdater.downloadAndInstallFromUrl(
            context = app,
            urlString = apkUrl,
            expectedSha256 = sha,
            onStatus = { s ->
                lastStatus.set(s)
                // OtaUpdater refuses a second update without calling onFinished.
                if (s == "Update already running") {
                    ranElsewhere.set(true)
                    finished.countDown()
                }
            },
            onFinished = { ok ->
                committed.set(ok)
                // A failed update leaves Wi-Fi on; on success the restart does the switching off.
                if (!ok && wokeWifi) WifiController.consumeAutoOffAfterOta(app)
                finished.countDown()
            },
            // The rider may have started a ride while the file was downloading.
            beforeInstall = {
                val open = installGate(app) is InstallGate.Open
                if (!open) deferred.set(true)
                open
            }
        )
        val done = finished.await(INSTALL_WAIT_MS, TimeUnit.MILLISECONDS)
        return when {
            ranElsewhere.get() -> {
                prefs.edit().putInt(K_ATTEMPT_COUNT, tried).commit()
                null
            }
            // Still running or committed: the install now owns Wi-Fi's auto-off.
            !done || committed.get() -> Verdict(Outcome.UPDATING, tag, installStarted = true)
            deferred.get() -> {
                prefs.edit().putInt(K_ATTEMPT_COUNT, tried).commit()
                Verdict(Outcome.WAITING, tag)
            }
            else -> Verdict(Outcome.FAILED, lastStatus.get().removePrefix("OTA ").ifBlank { "install failed" })
        }
    }

    // ── Timing and saved result ───────────────────────────────────────────────

    private fun prefs(app: Context) = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun bootCount(app: Context): Int =
        runCatching { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)

    /**
     * Time since the last recorded check. Inside one boot the monotonic clock is used, so a clock
     * that gets corrected cannot make a check look old or young; across a reboot the wall clock
     * is all there is. Null if there is no record or the wall clock went backwards.
     */
    private fun ageMs(app: Context, prefs: android.content.SharedPreferences): Long? {
        val wallAt = prefs.getLong(K_AT_WALL, 0L)
        if (wallAt == 0L) return null
        val boot = bootCount(app)
        val age = if (boot != -1 && boot == prefs.getInt(K_BOOT, -2)) {
            SystemClock.elapsedRealtime() - prefs.getLong(K_AT_ELAPSED, 0L)
        } else {
            System.currentTimeMillis() - wallAt
        }
        return age.takeIf { it >= 0L }
    }

    /** Due when never checked, when the age is unknowable, or when the last result's wait is over. */
    private fun isDue(app: Context): Boolean {
        val s = status(app) ?: return true
        val age = s.ageMs ?: return true
        return age >= s.outcome.retryAfterMs
    }

    /** The only place a result is saved. Committed (not applied): the process may be replaced next. */
    private fun record(app: Context, outcome: Outcome, detail: String) {
        prefs(app).edit()
            .putString(K_OUTCOME, outcome.name)
            .putString(K_DETAIL, detail)
            .putLong(K_AT_WALL, System.currentTimeMillis())
            .putLong(K_AT_ELAPSED, SystemClock.elapsedRealtime())
            .putInt(K_BOOT, bootCount(app))
            .commit()
    }

    // ── Versions ──────────────────────────────────────────────────────────────

    private val VERSION_FORMAT = Regex("""\d{1,6}(\.\d{1,6}){1,3}""")

    /** "v1.0.13" or "1.0.13" as numbers; null for anything else (suffixes, words), which is refused. */
    private fun parseVersion(raw: String): List<Int>? {
        val text = raw.trim().removePrefix("v").removePrefix("V")
        if (!VERSION_FORMAT.matches(text)) return null
        return text.split('.').map { it.toInt() }
    }

    /** Numeric, part by part, so 1.0.13 is below 1.0.20 and 1.0 equals 1.0.0. */
    private fun compareVersions(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    private fun installedVersion(app: Context): List<Int>? = runCatching {
        parseVersion(app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty())
    }.getOrNull()

    /** The first word of a sha256sum line, if it is 64 hex characters. */
    private fun parseSha256(text: String): String? {
        val word = text.trim().split(Regex("\\s+")).firstOrNull().orEmpty()
        return word.takeIf { it.length == 64 && it.all { c -> c.isDigit() || c.lowercaseChar() in 'a'..'f' } }?.lowercase()
    }

    // ── Network ───────────────────────────────────────────────────────────────

    private class HttpFailure(val code: Int) : IOException("HTTP $code")

    private fun httpGetText(url: String, accept: String, maxBytes: Int): String {
        require(url.startsWith("https://")) { "https only" }
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Accept", accept)
        // GitHub refuses requests without a User-Agent.
        conn.setRequestProperty("User-Agent", "FormHeadUnit-AutoUpdate")
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw HttpFailure(code)
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(4096)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) throw IOException("response too large")
                    out.write(buf, 0, n)
                }
            }
            return out.toString("UTF-8")
        } finally {
            conn.disconnect()
        }
    }
}
