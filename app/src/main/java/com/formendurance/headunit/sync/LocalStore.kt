package com.formendurance.headunit.sync

import android.content.Context
import com.formendurance.headunit.model.AthleteProfile
import com.formendurance.headunit.model.SyncedWorkout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * A saved BLE sensor synced two-way with form-mobile (DevicesScreen).
 * Supports unlimited devices per role: "heartRate", "power", "speedCadence", "radar", "dji".
 */
data class SavedBleDevice(
    val id: String,              // MAC address on Android, or UUID when synced from iOS
    val name: String,
    val role: String,            // heartRate | power | speedCadence | radar | dji
    val macAddress: String? = null, // Resolved Android BLE MAC (for direct reconnect)
    val updatedAtMs: Long = System.currentTimeMillis(),
    /**
     * True when the roster entry came from the phone, false when the sensor was paired on this
     * unit. Only phone-synced entries may be dropped by a phone sync. Old stored JSON has no
     * such key and reads as false, so nothing already on the unit is ever dropped by mistake.
     */
    val syncedFromPhone: Boolean = false
) {
    /** The marker is stored on disk only; the roster sent back to the phone keeps its old shape. */
    fun toJson(forStorage: Boolean = false): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("role", role)
        if (macAddress != null) put("macAddress", macAddress)
        put("updatedAtMs", updatedAtMs)
        if (forStorage) put("syncedFromPhone", syncedFromPhone)
    }

    /**
     * Same physical sensor? Two MACs decide it on their own. Only when one side has no MAC
     * (an iOS UUID entry) do role plus id or name decide, so two sensors that share a name
     * but have different MACs stay separate.
     */
    fun sameSensorAs(other: SavedBleDevice): Boolean {
        if (role != other.role) return false
        val a = macAddress
        val b = other.macAddress
        if (a != null && b != null) return a.equals(b, true)
        return id.equals(other.id, true) || name.equals(other.name, true)
    }

    companion object {
        private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

        fun isMac(value: String?): Boolean = value != null && MAC_REGEX.matches(value)

        fun fromJson(o: JSONObject): SavedBleDevice? {
            // optString turns a JSON null into the text "null", which then name-matched other devices.
            fun text(key: String): String? = if (o.isNull(key)) null else o.optString(key).takeIf { it.isNotBlank() }
            val id = text("id") ?: return null
            val name = text("name") ?: id
            val role = text("role") ?: return null
            val mac = text("macAddress").takeIf { isMac(it) } ?: id.takeIf { isMac(it) }
            val updated = o.optLong("updatedAtMs", 0L)
            return SavedBleDevice(
                id = id, name = name, role = role, macAddress = mac, updatedAtMs = updated,
                syncedFromPhone = o.optBoolean("syncedFromPhone", false)
            )
        }
    }
}

/**
 * Ultra-fast local storage for synced workouts, athlete profile, multi-device BLE roster,
 * and pending .fit rides awaiting BLE transfer to form-mobile.
 */
class LocalStore(context: Context) {
    private companion object {
        /** The service and the activity each hold a LocalStore over the same files. */
        val LOCK = Any()
        const val MAX_HISTORY = 60
        val AUTO_LAP_KM_CHOICES = listOf(0, 1, 5, 10)
    }

    private val dir = context.filesDir
    private val ridesDir = File(dir, "pending_rides").apply { mkdirs() }
    private val detailsDir = File(dir, "activity_details").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("form_headunit", Context.MODE_PRIVATE)
    private val workoutsFile = File(dir, "workouts.json")
    private val profileFile = File(dir, "profile.json")
    private val devicesFile = File(dir, "devices.json")
    private val coursesFile = File(dir, "courses.json")
    private val profilesFile = File(dir, "computer_profiles.json")
    private val historyFile = File(dir, "ride_history.json")

    fun saveProfile(profile: AthleteProfile) {
        writeDurably(profileFile, profile.toJson().toString().toByteArray(Charsets.UTF_8))
    }

    fun loadProfile(): AthleteProfile {
        if (!profileFile.exists()) return AthleteProfile()
        return runCatching { AthleteProfile.fromJson(JSONObject(profileFile.readText())) }
            .getOrDefault(AthleteProfile())
    }

    fun saveWorkouts(workouts: List<SyncedWorkout>) {
        val arr = JSONArray().apply { workouts.forEach { put(it.toJson()) } }
        writeDurably(workoutsFile, arr.toString().toByteArray(Charsets.UTF_8))
    }

    fun loadWorkouts(): List<SyncedWorkout> {
        if (!workoutsFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(workoutsFile.readText())
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { obj -> SyncedWorkout.fromJson(obj) } }
        }.getOrDefault(emptyList())
    }

    fun saveCourses(courses: List<com.formendurance.headunit.model.SyncedCourse>) {
        val arr = JSONArray().apply { courses.forEach { put(it.toJson()) } }
        writeDurably(coursesFile, arr.toString().toByteArray(Charsets.UTF_8))
    }

    fun loadCourses(): List<com.formendurance.headunit.model.SyncedCourse> {
        if (!coursesFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(coursesFile.readText())
            (0 until arr.length()).mapNotNull {
                arr.optJSONObject(it)?.let { o -> com.formendurance.headunit.model.SyncedCourse.fromJson(o) }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * The route chosen for the next ride, by id. An id, not a position in the list: the list
     * is replaced on every phone sync, and a position would then point at a different route.
     */
    var selectedCourseId: String?
        get() = prefs.getString("selected_course_id", null)
        set(value) = prefs.edit().apply {
            if (value == null) remove("selected_course_id") else putString("selected_course_id", value)
        }.apply()

    var hasLocalProfileEdits: Boolean
        get() = prefs.getBoolean("local_profile_edits", false)
        set(value) = prefs.edit().putBoolean("local_profile_edits", value).apply()

    fun saveComputerProfiles(
        profiles: List<com.formendurance.headunit.model.SyncedComputerProfile>,
        fromLocalEdit: Boolean = false
    ) {
        val arr = JSONArray().apply { profiles.forEach { put(it.toJson()) } }
        writeDurably(profilesFile, arr.toString().toByteArray(Charsets.UTF_8))
        if (fromLocalEdit) hasLocalProfileEdits = true
    }

    /**
     * Two-way merge of incoming phone computer profiles with local head-unit profiles.
     * If the rider edited screens on the head unit since last sync, local edits win for matching IDs
     * and any new phone profiles are appended.
     */
    fun mergeComputerProfiles(
        incoming: List<com.formendurance.headunit.model.SyncedComputerProfile>
    ): List<com.formendurance.headunit.model.SyncedComputerProfile> = synchronized(LOCK) {
        val local = loadComputerProfiles()
        if (incoming.isEmpty()) return local
        if (local.isEmpty() || !hasLocalProfileEdits) {
            saveComputerProfiles(incoming, fromLocalEdit = false)
            return incoming
        }
        val byId = LinkedHashMap<String, com.formendurance.headunit.model.SyncedComputerProfile>()
        for (p in local) byId[p.id] = p
        for (p in incoming) {
            if (p.id !in byId) byId[p.id] = p
        }
        val merged = byId.values.toList()
        saveComputerProfiles(merged, fromLocalEdit = false)
        return merged
    }

    fun loadComputerProfiles(): List<com.formendurance.headunit.model.SyncedComputerProfile> {
        if (!profilesFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(profilesFile.readText())
            (0 until arr.length()).mapNotNull {
                arr.optJSONObject(it)?.let { o -> com.formendurance.headunit.model.SyncedComputerProfile.fromJson(o) }
            }
        }.getOrDefault(emptyList())
    }

    /** Appends a compact summary of a completed ride so you can review past sessions on the head unit. */
    fun addRideHistoryEntry(entry: JSONObject): Unit = synchronized(LOCK) {
        val current = loadRideHistory().toMutableList()
        current.add(0, entry)
        val trimmed = dedupeRides(current).take(MAX_HISTORY)
        val arr = JSONArray().apply { trimmed.forEach { put(it) } }
        writeDurably(historyFile, arr.toString().toByteArray(Charsets.UTF_8))
    }

    fun loadRideHistory(): List<JSONObject> {
        if (!historyFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(historyFile.readText())
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        }.getOrDefault(emptyList())
    }

    fun deleteRideHistory(id: String): Unit = synchronized(LOCK) {
        val remaining = loadRideHistory().filterNot { it.optString("id") == id }
        val arr = JSONArray().apply { remaining.forEach { put(it) } }
        writeDurably(historyFile, arr.toString().toByteArray(Charsets.UTF_8))
        deletePendingFit(id)
        deleteActivityDetail(id)
    }

    /** Updates an existing ride entry (plus cached detail & pending sidecar metadata) in place. */
    fun updateRideHistoryEntry(id: String, mutator: (JSONObject) -> Unit): Unit = synchronized(LOCK) {
        val entries = loadRideHistory()
        var updatedEntry: JSONObject? = null
        val next = entries.map { entry ->
            if (entry.optString("id") == id) {
                val copy = JSONObject(entry.toString())
                mutator(copy)
                updatedEntry = copy
                copy
            } else {
                entry
            }
        }
        val arr = JSONArray().apply { next.forEach { put(it) } }
        writeDurably(historyFile, arr.toString().toByteArray(Charsets.UTF_8))

        loadActivityDetail(id)?.let { detail ->
            mutator(detail)
            saveActivityDetail(id, detail)
        }

        if (File(ridesDir, "$id.fit").exists()) {
            val meta = loadPendingRideMeta(id) ?: JSONObject().apply {
                updatedEntry?.optString("name")?.takeIf { it.isNotBlank() }?.let { put("name", it) }
            }
            val debrief = updatedEntry?.optJSONObject("debrief")
            if (debrief != null) {
                for (key in listOf("effort", "outcome", "discomfort", "note")) {
                    if (debrief.has(key) && !debrief.isNull(key)) {
                        meta.put(key, debrief.get(key))
                    } else {
                        meta.remove(key)
                    }
                }
            }
            savePendingRideMeta(id, meta)
        }
    }

    /** Backfills missing ascentM values on synced cloud entries in a single disk write. */
    fun backfillRideHistoryAscents(ascentById: Map<String, Int>): Unit = synchronized(LOCK) {
        if (ascentById.isEmpty()) return
        val entries = loadRideHistory()
        var dirty = false
        for (entry in entries) {
            val id = entry.optString("id")
            val ascent = ascentById[id] ?: continue
            if (ascent > 0 && entry.optInt("ascentM", 0) <= 0) {
                entry.put("ascentM", ascent)
                dirty = true
            }
        }
        if (dirty) {
            val arr = JSONArray().apply { entries.forEach { put(it) } }
            writeDurably(historyFile, arr.toString().toByteArray(Charsets.UTF_8))
        }
    }

    /** Merges synced Form Endurance cloud activities with any locally recorded pending rides. */
    fun mergeCloudRideHistory(cloudEntries: List<JSONObject>): Unit = synchronized(LOCK) {
        if (cloudEntries.isEmpty()) return
        val byId = LinkedHashMap<String, JSONObject>()
        // Keep locally recorded entries first (especially pending uploads)
        for (local in loadRideHistory()) {
            val id = local.optString("id")
            if (id.isNotEmpty()) byId[id] = local
        }
        // Upsert all cloud activities from the user's Form Endurance profile
        for (cloud in cloudEntries) {
            val id = cloud.optString("id")
            if (id.isNotEmpty()) byId[id] = cloud
        }
        val sorted = dedupeRides(byId.values.sortedByDescending { it.optLong("startedAtMs", 0L) })
            .take(MAX_HISTORY)
        val arr = JSONArray().apply { sorted.forEach { put(it) } }
        writeDurably(historyFile, arr.toString().toByteArray(Charsets.UTF_8))
    }

    /**
     * The unit's own recording of a ride and the same ride synced back from the phone have
     * different ids, so they showed up twice. Same ride = start within 2 minutes and distance
     * within 5% (or both under 200 m). Order of the input is kept.
     */
    private fun dedupeRides(entries: List<JSONObject>): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        for (e in entries) {
            val idx = out.indexOfFirst { sameRide(it, e) }
            if (idx >= 0) out[idx] = combineRides(out[idx], e) else out.add(e)
        }
        return out
    }

    private fun sameRide(a: JSONObject, b: JSONObject): Boolean {
        val ta = a.optLong("startedAtMs", 0L)
        val tb = b.optLong("startedAtMs", 0L)
        if (ta <= 0L || tb <= 0L || kotlin.math.abs(ta - tb) > 2 * 60_000L) return false
        val da = a.optDouble("distanceKm", 0.0)
        val db = b.optDouble("distanceKm", 0.0)
        if (da < 0.2 && db < 0.2) return true
        return kotlin.math.abs(da - db) <= 0.05 * maxOf(da, db)
    }

    /**
     * Keeps one entry of two that are the same ride. A ride still waiting to be sent keeps its
     * own id, because the pending file and the detail cache are found by that id. Otherwise
     * the entry with more fields wins. Fields only the other one has (the debrief, notes) are
     * copied over, never overwritten.
     */
    private fun combineRides(a: JSONObject, b: JSONObject): JSONObject {
        val aPending = File(ridesDir, "${a.optString("id")}.fit").exists()
        val bPending = File(ridesDir, "${b.optString("id")}.fit").exists()
        val winner = when {
            aPending != bPending -> if (aPending) a else b
            detailScore(b) > detailScore(a) -> b
            else -> a
        }
        val loser = if (winner === a) b else a
        val merged = JSONObject(winner.toString())
        for (key in loser.keys()) {
            if (key == "id") continue
            if (!merged.has(key) || merged.isNull(key)) merged.put(key, loser.get(key))
        }
        return merged
    }

    private fun detailScore(e: JSONObject): Int {
        var n = 0
        for (key in e.keys()) if (!e.isNull(key)) n++
        return n
    }

    // ── Multi-device BLE roster (unlimited power meters, HR straps, radars, DJI cameras) ──

    fun loadSavedDevices(): List<SavedBleDevice> {
        if (!devicesFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(devicesFile.readText())
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { o -> SavedBleDevice.fromJson(o) } }
        }.getOrDefault(emptyList())
    }

    fun saveSavedDevices(devices: List<SavedBleDevice>) {
        val arr = JSONArray().apply { devices.forEach { put(it.toJson(forStorage = true)) } }
        writeDurably(devicesFile, arr.toString().toByteArray(Charsets.UTF_8))
    }

    fun addOrUpdateDevice(device: SavedBleDevice): Unit = synchronized(LOCK) {
        val current = loadSavedDevices().toMutableList()
        val idx = current.indexOfFirst { it.sameSensorAs(device) }
        if (idx >= 0) {
            val existing = current[idx]
            current[idx] = existing.copy(
                name = device.name,
                macAddress = device.macAddress ?: existing.macAddress,
                updatedAtMs = maxOf(existing.updatedAtMs, device.updatedAtMs),
                // Pairing it on the unit makes it the unit's own; a phone sync never takes that back.
                syncedFromPhone = existing.syncedFromPhone && device.syncedFromPhone
            )
        } else {
            current += device
        }
        saveSavedDevices(current)
    }

    /**
     * Merges the phone's sensor roster into the unit's: sensors the phone lists are added or
     * updated, and phone-synced sensors the phone no longer lists are dropped. Sensors paired
     * on the unit itself are never dropped. An empty roster removes nothing, because it is
     * indistinguishable from a roster that failed to parse.
     */
    fun mergeDevices(incoming: List<SavedBleDevice>): List<SavedBleDevice> = synchronized(LOCK) {
        val current = loadSavedDevices().toMutableList()
        for (raw in incoming) {
            val dev = raw.copy(syncedFromPhone = true)
            val idx = current.indexOfFirst { it.sameSensorAs(dev) }
            if (idx >= 0) {
                val existing = current[idx]
                current[idx] = existing.copy(
                    name = dev.name,
                    macAddress = dev.macAddress ?: existing.macAddress,
                    updatedAtMs = maxOf(existing.updatedAtMs, dev.updatedAtMs)
                )
            } else {
                current += dev
            }
        }
        val dropped = if (incoming.isEmpty()) emptyList() else current.filter { saved ->
            saved.syncedFromPhone && incoming.none { it.sameSensorAs(saved) }
        }
        val kept = current.filterNot { it in dropped }
        saveSavedDevices(kept)
        for (gone in dropped) {
            for (k in listOf("hr", "pwr", "csc", "radar", "dji")) {
                val paired = getPairedAddress(k) ?: continue
                if (paired.equals(gone.id, true) || paired.equals(gone.macAddress, true)) setPairedAddress(k, null)
            }
        }
        return kept
    }

    fun devicesForRole(role: String): List<SavedBleDevice> =
        loadSavedDevices().filter { it.role == role }

    fun removeDevice(idOrMac: String): Unit = synchronized(LOCK) {
        val remaining = loadSavedDevices().filterNot {
            it.id.equals(idOrMac, true) || it.macAddress.equals(idOrMac, true)
        }
        saveSavedDevices(remaining)
        for (k in listOf("hr", "pwr", "csc", "radar", "dji")) {
            if (getPairedAddress(k)?.equals(idOrMac, true) == true) setPairedAddress(k, null)
        }
    }

    fun savePendingFit(rideId: String, fitBytes: ByteArray): File {
        val f = File(ridesDir, "$rideId.fit")
        writeDurably(f, fitBytes)
        return f
    }

    fun savePendingRideMeta(rideId: String, meta: JSONObject) {
        val f = File(ridesDir, "${safeFileKey(rideId)}.meta.json")
        writeDurably(f, meta.toString().toByteArray(Charsets.UTF_8))
    }

    fun loadPendingRideMeta(rideId: String): JSONObject? {
        val f = File(ridesDir, "${safeFileKey(rideId)}.meta.json")
        if (!f.exists()) return null
        return runCatching { JSONObject(f.readText()) }.getOrNull()
    }

    fun listPendingFits(): List<File> =
        ridesDir.listFiles { f -> f.extension == "fit" }?.sortedBy { it.name } ?: emptyList()

    fun deletePendingFit(rideId: String): Boolean {
        // The id arrives from the phone over BLE, so it is never used to build a path:
        // only a file that is already listed as a pending ride can be deleted.
        val fit = listPendingFits().firstOrNull { it.nameWithoutExtension == rideId } ?: return false
        File(ridesDir, "${safeFileKey(rideId)}.meta.json").delete()
        return fit.delete()
    }

    fun saveActivityDetail(id: String, detail: JSONObject) {
        if (id.isBlank()) return
        val f = File(detailsDir, "${safeFileKey(id)}.json")
        writeDurably(f, detail.toString().toByteArray(Charsets.UTF_8))
    }

    fun loadActivityDetail(id: String): JSONObject? {
        if (id.isBlank()) return null
        val f = File(detailsDir, "${safeFileKey(id)}.json")
        if (!f.exists()) return null
        return runCatching { JSONObject(f.readText()) }.getOrNull()
    }

    fun deleteActivityDetail(id: String) {
        if (id.isBlank()) return
        File(detailsDir, "${safeFileKey(id)}.json").delete()
    }

    /**
     * Writes a whole file so that a reader, another thread, or a power cut can only ever see
     * the old contents or the new contents: temp file, flush to flash, then rename over.
     * Writing in place left a truncated file if the battery died mid-save, and a half-written
     * one for whichever thread happened to read at that moment.
     */
    private fun writeDurably(target: File, bytes: ByteArray) = synchronized(LOCK) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("Could not replace ${target.name}")
        }
        // Make the rename itself survive a power cut. Best effort: not every filesystem allows it.
        runCatching {
            FileChannel.open(target.parentFile!!.toPath(), StandardOpenOption.READ).use { it.force(true) }
        }
        Unit
    }

    private fun safeFileKey(id: String): String =
        id.replace(Regex("[^a-zA-Z0-9_-]"), "_")

    fun getPairedAddress(key: String): String? = prefs.getString("ble_$key", null)
    fun setPairedAddress(key: String, address: String?) {
        prefs.edit().apply {
            if (address == null) remove("ble_$key") else putString("ble_$key", address)
        }.apply()
    }

    var selectedRideType: String
        get() = com.formendurance.headunit.model.RideSubtype.fromKey(prefs.getString("selected_ride_type", "road")).key
        set(value) = prefs.edit().putString("selected_ride_type", com.formendurance.headunit.model.RideSubtype.fromKey(value).key).apply()

    /** Dim, then release, the ride screen while the rider is stopped. On unless the rider turns it off. */
    var dimOnSteady: Boolean
        get() = prefs.getBoolean("dim_on_steady", true)
        set(value) = prefs.edit().putBoolean("dim_on_steady", value).apply()

    /**
     * Auto-lap distance for rides without a workout, in km; 0 is off. Only [AUTO_LAP_KM_CHOICES]
     * are ever returned or stored: any other value (an old build, a damaged file) reads as off,
     * so it can never cut a lap every 0 km.
     */
    var autoLapKm: Int
        get() = prefs.getInt("auto_lap_km", 0).takeIf { it in AUTO_LAP_KM_CHOICES } ?: 0
        set(value) = prefs.edit().putInt("auto_lap_km", value.takeIf { it in AUTO_LAP_KM_CHOICES } ?: 0).apply()

    /** The auto-lap distances the rider can pick, in km, in the order to show them. */
    val autoLapKmChoices: List<Int> get() = AUTO_LAP_KM_CHOICES

    fun saveTrainerLink(origin: String, code: String, secret: String) {
        prefs.edit()
            .putString("trainer_origin", origin)
            .putString("trainer_code", code)
            .putString("trainer_secret", secret)
            .apply()
    }

    fun loadTrainerLink(): Triple<String, String, String>? {
        val o = prefs.getString("trainer_origin", null) ?: return null
        val c = prefs.getString("trainer_code", null) ?: return null
        val s = prefs.getString("trainer_secret", null) ?: return null
        return Triple(o, c, s)
    }
}
