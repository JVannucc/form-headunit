package com.formendurance.headunit.map

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.asinh
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

data class InstalledMapPack(
    val id: String,
    val name: String,
    val file: File,
    val sizeMb: Double
)

/**
 * Zero-bloat Offline Regional Map Pack Manager (standard MBTiles SQLite format).
 *
 * Why direct SQLite MBTiles instead of a 40 MB map SDK:
 *  - Keeps form-headunit APK tiny (~2 MB) and cold-boot < 300 ms
 *  - Reads dark street tiles from local flash in < 2 ms with a 24-tile RAM LruCache
 *  - Riders can load ANY region pack (QLD, NSW, VIC, Europe, US, etc.) either via:
 *      1. USB-C: `adb push qld-dark.mbtiles /sdcard/Android/data/com.formendurance.headunit/files/maps/`
 *      2. Wi-Fi download triggered from Settings or pushed via form-mobile BLE (`MAP_DOWNLOAD:...`)
 */
class OfflineMapManager(context: Context) {
    private val mapsDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "maps").apply { mkdirs() }
    private val executor = Executors.newSingleThreadExecutor()

    private val openDbs = mutableListOf<SQLiteDatabase>()
    private val tileCache = LruCache<String, Bitmap>(24)

    init {
        refreshOpenPacks()
    }

    fun listInstalledPacks(): List<InstalledMapPack> =
        mapsDir.listFiles { f -> f.extension.equals("mbtiles", true) }
            ?.sortedBy { it.name }
            ?.map { f ->
                InstalledMapPack(
                    id = f.nameWithoutExtension,
                    name = f.nameWithoutExtension.replace('-', ' ').replace('_', ' ').uppercase(),
                    file = f,
                    sizeMb = f.length() / (1024.0 * 1024.0)
                )
            } ?: emptyList()

    fun hasAnyPack(): Boolean = openDbs.isNotEmpty()

    fun refreshOpenPacks() {
        closeAll()
        for (pack in listInstalledPacks()) {
            runCatching {
                openDbs += SQLiteDatabase.openDatabase(pack.file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            }
        }
    }

    fun deletePack(id: String): Boolean {
        val f = File(mapsDir, "$id.mbtiles")
        val ok = f.delete()
        refreshOpenPacks()
        return ok
    }

    /** Downloads a regional .mbtiles pack over Wi-Fi into mapsDir with progress callback. */
    fun downloadPack(
        id: String,
        urlString: String,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        executor.execute {
            val tmp = File(mapsDir, "$id.mbtiles.part")
            val dest = File(mapsDir, "$id.mbtiles")
            runCatching {
                val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 30_000
                }
                val total = conn.contentLengthLong.coerceAtLeast(1L)
                var readTotal = 0L
                var lastPct = -1
                conn.inputStream.use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            readTotal += n
                            val pct = ((readTotal * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct && pct % 5 == 0) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
                conn.disconnect()
                if (dest.exists()) dest.delete()
                tmp.renameTo(dest)
                refreshOpenPacks()
                onDone(true, "Installed $id")
            }.onFailure { err ->
                tmp.delete()
                onDone(false, err.message ?: "Download failed")
            }
        }
    }

    /**
     * Fetches a 256x256 dark street map tile for Slippy Map (z, x, y) from any installed
     * regional .mbtiles pack (with TMS Y-flip). Returns null if no pack covers this tile.
     */
    fun getTile(z: Int, x: Int, y: Int): Bitmap? {
        if (openDbs.isEmpty()) return null
        val key = "$z/$x/$y"
        tileCache.get(key)?.let { return it }

        val tmsY = ((1 shl z) - 1) - y
        for (db in openDbs) {
            runCatching {
                db.rawQuery(
                    "SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=? LIMIT 1",
                    arrayOf(z.toString(), x.toString(), tmsY.toString())
                ).use { c ->
                    if (c.moveToFirst()) {
                        val bytes = c.getBlob(0)
                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (bmp != null) {
                            tileCache.put(key, bmp)
                            return bmp
                        }
                    }
                }
            }
        }
        return null
    }

    fun closeAll() {
        openDbs.forEach { runCatching { it.close() } }
        openDbs.clear()
        tileCache.evictAll()
    }

    companion object {
        fun lonToTileX(lon: Double, z: Int): Double = ((lon + 180.0) / 360.0) * (1 shl z)
        fun latToTileY(lat: Double, z: Int): Double {
            val rad = Math.toRadians(lat.coerceIn(-85.0511, 85.0511))
            return (1.0 - ln(tan(rad) + 1.0 / kotlin.math.cos(rad)) / Math.PI) / 2.0 * (1 shl z)
        }
        fun tileIndex(v: Double): Int = floor(v).toInt()
    }
}
