package com.formendurance.headunit.sync

import android.content.Context
import com.formendurance.headunit.model.AthleteProfile
import com.formendurance.headunit.model.SyncedWorkout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * A saved BLE sensor synced two-way with form-mobile (DevicesScreen).
 * Supports unlimited devices per role: "heartRate", "power", "speedCadence", "radar", "dji".
 */
data class SavedBleDevice(
    val id: String,              // MAC address on Android, or UUID when synced from iOS
    val name: String,
    val role: String,            // heartRate | power | speedCadence | radar | dji
    val macAddress: String? = null, // Resolved Android BLE MAC (for direct reconnect)
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("role", role)
        if (macAddress != null) put("macAddress", macAddress)
        put("updatedAtMs", updatedAtMs)
    }

    companion object {
        private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

        fun isMac(value: String?): Boolean = value != null && MAC_REGEX.matches(value)

        fun fromJson(o: JSONObject): SavedBleDevice? {
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
            val name = o.optString("name").takeIf { it.isNotBlank() } ?: id
            val role = o.optString("role").takeIf { it.isNotBlank() } ?: return null
            val mac = o.optString("macAddress").takeIf { isMac(it) } ?: id.takeIf { isMac(it) }
            val updated = o.optLong("updatedAtMs", 0L)
            return SavedBleDevice(id = id, name = name, role = role, macAddress = mac, updatedAtMs = updated)
        }
    }
}

/**
 * Ultra-fast local storage for synced workouts, athlete profile, multi-device BLE roster,
 * and pending .fit rides awaiting BLE transfer to form-mobile.
 */
class LocalStore(context: Context) {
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
        profileFile.writeText(profile.toJson().toString())
    }

    fun loadProfile(): AthleteProfile {
        if (!profileFile.exists()) return AthleteProfile()
        return runCatching { AthleteProfile.fromJson(JSONObject(profileFile.readText())) }
            .getOrDefault(AthleteProfile())
    }

    fun saveWorkouts(workouts: List<SyncedWorkout>) {
        val arr = JSONArray().apply { workouts.forEach { put(it.toJson()) } }
        workoutsFile.writeText(arr.toString())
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
        coursesFile.writeText(arr.toString())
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

    var hasLocalProfileEdits: Boolean
        get() = prefs.getBoolean("local_profile_edits", false)
        set(value) = prefs.edit().putBoolean("local_profile_edits", value).apply()

    fun saveComputerProfiles(
        profiles: List<com.formendurance.headunit.model.SyncedComputerProfile>,
        fromLocalEdit: Boolean = false
    ) {
        val arr = JSONArray().apply { profiles.forEach { put(it.toJson()) } }
        profilesFile.writeText(arr.toString())
        if (fromLocalEdit) hasLocalProfileEdits = true
    }

    /**
     * Two-way merge of incoming phone computer profiles with local head-unit profiles.
     * If the rider edited screens on the head unit since last sync, local edits win for matching IDs
     * and any new phone profiles are appended.
     */
    fun mergeComputerProfiles(
        incoming: List<com.formendurance.headunit.model.SyncedComputerProfile>
    ): List<com.formendurance.headunit.model.SyncedComputerProfile> {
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
    fun addRideHistoryEntry(entry: JSONObject) {
        val current = loadRideHistory().toMutableList()
        current.add(0, entry)
        val trimmed = current.take(30)
        val arr = JSONArray().apply { trimmed.forEach { put(it) } }
        historyFile.writeText(arr.toString())
    }

    fun loadRideHistory(): List<JSONObject> {
        if (!historyFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(historyFile.readText())
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        }.getOrDefault(emptyList())
    }

    fun deleteRideHistory(id: String) {
        val remaining = loadRideHistory().filterNot { it.optString("id") == id }
        val arr = JSONArray().apply { remaining.forEach { put(it) } }
        historyFile.writeText(arr.toString())
        deletePendingFit(id)
        deleteActivityDetail(id)
    }

    /** Updates an existing ride entry (plus cached detail & pending sidecar metadata) in place. */
    fun updateRideHistoryEntry(id: String, mutator: (JSONObject) -> Unit) {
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
        historyFile.writeText(arr.toString())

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
    fun backfillRideHistoryAscents(ascentById: Map<String, Int>) {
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
            historyFile.writeText(arr.toString())
        }
    }

    /** Merges synced Form Endurance cloud activities with any locally recorded pending rides. */
    fun mergeCloudRideHistory(cloudEntries: List<JSONObject>) {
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
        val sorted = byId.values
            .sortedByDescending { it.optLong("startedAtMs", 0L) }
            .take(60)
        val arr = JSONArray().apply { sorted.forEach { put(it) } }
        historyFile.writeText(arr.toString())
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
        val arr = JSONArray().apply { devices.forEach { put(it.toJson()) } }
        devicesFile.writeText(arr.toString())
    }

    fun addOrUpdateDevice(device: SavedBleDevice) {
        val current = loadSavedDevices().toMutableList()
        val idx = current.indexOfFirst {
            it.role == device.role && (it.id.equals(device.id, true) ||
                (device.macAddress != null && it.macAddress.equals(device.macAddress, true)) ||
                it.name.equals(device.name, true))
        }
        if (idx >= 0) {
            val existing = current[idx]
            current[idx] = existing.copy(
                name = device.name,
                macAddress = device.macAddress ?: existing.macAddress,
                updatedAtMs = maxOf(existing.updatedAtMs, device.updatedAtMs)
            )
        } else {
            current += device
        }
        saveSavedDevices(current)
    }

    /** Merges incoming devices from form-mobile with the head unit's local roster (two-way union). */
    fun mergeDevices(incoming: List<SavedBleDevice>): List<SavedBleDevice> {
        for (dev in incoming) addOrUpdateDevice(dev)
        return loadSavedDevices()
    }

    fun devicesForRole(role: String): List<SavedBleDevice> =
        loadSavedDevices().filter { it.role == role }

    fun removeDevice(idOrMac: String) {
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
        f.writeBytes(fitBytes)
        return f
    }

    fun savePendingRideMeta(rideId: String, meta: JSONObject) {
        val f = File(ridesDir, "${safeFileKey(rideId)}.meta.json")
        f.writeText(meta.toString())
    }

    fun loadPendingRideMeta(rideId: String): JSONObject? {
        val f = File(ridesDir, "${safeFileKey(rideId)}.meta.json")
        if (!f.exists()) return null
        return runCatching { JSONObject(f.readText()) }.getOrNull()
    }

    fun listPendingFits(): List<File> =
        ridesDir.listFiles { f -> f.extension == "fit" }?.sortedBy { it.name } ?: emptyList()

    fun deletePendingFit(rideId: String): Boolean {
        File(ridesDir, "${safeFileKey(rideId)}.meta.json").delete()
        return File(ridesDir, "$rideId.fit").delete()
    }

    fun saveActivityDetail(id: String, detail: JSONObject) {
        if (id.isBlank()) return
        val f = File(detailsDir, "${safeFileKey(id)}.json")
        f.writeText(detail.toString())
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

    var dimOnSteady: Boolean
        get() = prefs.getBoolean("dim_on_steady", false)
        set(value) = prefs.edit().putBoolean("dim_on_steady", value).apply()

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
