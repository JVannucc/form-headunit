package com.formendurance.headunit.map

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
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

    /**
     * Replaced as a whole, never edited in place: the map view reads it on the UI thread while
     * a finished download swaps it on the download thread. Editing one shared list crashed the
     * app with a ConcurrentModificationException when a download ended with the map on screen.
     */
    @Volatile private var openDbs: List<SQLiteDatabase> = emptyList()

    // The map view draws up to a 7x7 window. A cache smaller than one screenful (it was 24 for
    // a 25-tile screen) missed on every tile of every frame: 25 database reads and decodes per redraw.
    private val tileCache = LruCache<String, Bitmap>(96)
    /** Tiles no installed pack has, so they are not looked up again on every frame. */
    private val missingTiles = LruCache<String, Boolean>(512)
    private val tileDecodeOptions = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.RGB_565 // opaque street tiles: half the memory of ARGB
    }

    /**
     * Tile loading for the map view, kept apart from [executor] so a multi-minute pack download
     * never holds up the tiles on screen. The one thread exits after a few idle seconds, so
     * there is nothing to shut down and a request made after [closeAll] is simply served (or
     * dropped) rather than rejected.
     */
    private val tileExecutor = ThreadPoolExecutor(
        1, 1, 5L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()
    ).apply { allowCoreThreadTimeOut(true) }
    private val mainHandler = Handler(Looper.getMainLooper())
    /** Tiles being loaded right now, with everyone waiting to hear about each. Guarded by itself. */
    private val inFlight = HashMap<String, MutableSet<() -> Unit>>()
    /**
     * Bumped whenever the set of open packs changes. A background load that started under an
     * older value is dropped, so it cannot put a tile from a deleted pack, or a "missing"
     * answer read while the packs were being reopened, into the caches.
     */
    @Volatile private var packGeneration = 0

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

    @Synchronized
    fun refreshOpenPacks() {
        closeAll()
        openDbs = listInstalledPacks().mapNotNull { pack ->
            runCatching {
                SQLiteDatabase.openDatabase(pack.file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            }.getOrNull()
        }
        packGeneration++
    }

    fun deletePack(id: String): Boolean {
        if (!PACK_ID.matches(id)) return false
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
        // The id and URL arrive from the phone over Bluetooth. The id becomes a file name, so it
        // may only be plain characters (no "../"), and the download must be HTTPS.
        if (!PACK_ID.matches(id)) {
            onDone(false, "Bad map name")
            return
        }
        if (!urlString.startsWith("https://")) {
            onDone(false, "Map link must be https")
            return
        }
        executor.execute {
            val tmp = File(mapsDir, "$id.mbtiles.part")
            val dest = File(mapsDir, "$id.mbtiles")
            runCatching {
                val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 30_000
                }
                // Never fill the disk: ride recording needs room to write.
                if (conn.contentLengthLong > mapsDir.usableSpace - MIN_FREE_BYTES) {
                    conn.disconnect()
                    throw java.io.IOException("Not enough storage")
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
                            if (readTotal % (8L * 1024 * 1024) < n && mapsDir.usableSpace < MIN_FREE_BYTES) {
                                throw java.io.IOException("Not enough storage")
                            }
                            val pct = ((readTotal * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct && pct % 5 == 0) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
                conn.disconnect()
                if (!tmp.renameTo(dest)) throw java.io.IOException("Could not install map")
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
     * Blocks on the database: not for the UI thread, which uses [peekTile] and [requestTile].
     */
    fun getTile(z: Int, x: Int, y: Int): Bitmap? {
        val dbs = openDbs
        if (dbs.isEmpty()) return null
        val key = tileKey(z, x, y)
        tileCache.get(key)?.let { return it }
        if (missingTiles.get(key) != null) return null

        val bmp = queryTile(dbs, z, x, y)
        if (bmp != null) {
            tileCache.put(key, bmp)
            return bmp
        }
        missingTiles.put(key, true)
        return null
    }

    /** The tile if it is already in memory. Never touches the database, so it is safe to call from onDraw. */
    fun peekTile(z: Int, x: Int, y: Int): Bitmap? = tileCache.get(tileKey(z, x, y))

    /** True once a lookup has shown that no installed pack has this tile. */
    fun isTileKnownMissing(z: Int, x: Int, y: Int): Boolean = missingTiles.get(tileKey(z, x, y)) != null

    /**
     * Loads a tile on the background thread into the same caches [getTile] uses. [onLoaded] runs
     * on the main thread only when the tile actually arrived; a tile no pack has, or a load that
     * was overtaken by a pack change, calls nothing. Asking again for a tile already being
     * loaded adds the callback to that load instead of starting another.
     */
    fun requestTile(z: Int, x: Int, y: Int, onLoaded: () -> Unit) {
        if (openDbs.isEmpty()) return
        val key = tileKey(z, x, y)
        if (tileCache.get(key) != null || missingTiles.get(key) != null) return
        synchronized(inFlight) {
            val waiting = inFlight[key]
            if (waiting != null) {
                waiting.add(onLoaded)
                return
            }
            inFlight[key] = mutableSetOf(onLoaded)
        }
        try {
            tileExecutor.execute { loadTileInBackground(key, z, x, y) }
        } catch (e: RejectedExecutionException) {
            synchronized(inFlight) { inFlight.remove(key) }
        }
    }

    private fun loadTileInBackground(key: String, z: Int, x: Int, y: Int) {
        val generation = packGeneration
        val bmp = queryTile(openDbs, z, x, y)
        val waiting = synchronized(inFlight) { inFlight.remove(key) }.orEmpty()
        // closeAll() and the cache writes share this lock, so a pack change cannot slip in
        // between the check and the write.
        val current = synchronized(this) {
            if (generation != packGeneration) {
                false
            } else {
                if (bmp != null) tileCache.put(key, bmp) else missingTiles.put(key, true)
                true
            }
        }
        if (current && bmp != null && waiting.isNotEmpty()) {
            mainHandler.post { waiting.forEach { it() } }
        }
    }

    /**
     * First pack that has the tile, decoded; null when none does. A pack closed underneath the
     * query throws, which counts as "not in that pack": callers on the background thread drop
     * the answer when the packs changed meanwhile.
     */
    private fun queryTile(dbs: List<SQLiteDatabase>, z: Int, x: Int, y: Int): Bitmap? {
        if (dbs.isEmpty()) return null
        val tmsY = ((1 shl z) - 1) - y
        for (db in dbs) {
            val bmp = runCatching {
                db.rawQuery(
                    "SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=? LIMIT 1",
                    arrayOf(z.toString(), x.toString(), tmsY.toString())
                ).use { c ->
                    if (c.moveToFirst()) {
                        val bytes = c.getBlob(0)
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, tileDecodeOptions)
                    } else null
                }
            }.getOrNull()
            if (bmp != null) return bmp
        }
        return null
    }

    private fun tileKey(z: Int, x: Int, y: Int) = "$z/$x/$y"

    @Synchronized
    fun closeAll() {
        val old = openDbs
        openDbs = emptyList()
        packGeneration++
        old.forEach { runCatching { it.close() } }
        tileCache.evictAll()
        missingTiles.evictAll()
    }

    companion object {
        private val PACK_ID = Regex("[A-Za-z0-9_-]{1,40}")
        private const val MIN_FREE_BYTES = 300L * 1024L * 1024L

        fun lonToTileX(lon: Double, z: Int): Double = ((lon + 180.0) / 360.0) * (1 shl z)
        fun latToTileY(lat: Double, z: Int): Double {
            val rad = Math.toRadians(lat.coerceIn(-85.0511, 85.0511))
            return (1.0 - ln(tan(rad) + 1.0 / kotlin.math.cos(rad)) / Math.PI) / 2.0 * (1 shl z)
        }
        fun tileIndex(v: Double): Int = floor(v).toInt()
    }
}
