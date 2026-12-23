package app.mfilm.android

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.ExifInterface
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.floor

/**
 * The camera's memory card: a folder of the app's (Android/data/<app>/files/card),
 * laid out as a Canon card with M-Film on it:
 *   DCIM/100CANON/IMG_nnnn.CR2, ROLL_nnn.TXT   what was shot
 *   DCIM/<day> <film>/IMG_nnnn.JPG               the developed prints (copied to the gallery too)
 *   ML/DARKROOM/LOOKnn.LUT                       every film's colour table
 *   ML/PENDING/IMG_nnnn.JPG                      frames shot whose CR2 isn't written yet
 */
class Card(private val context: Context) {
    val root: File = File(context.getExternalFilesDir(null) ?: context.filesDir, "card")
    val data: File = context.filesDir
    private val dcim = File(root, "DCIM/100CANON")
    private val pending = File(root, "ML/PENDING")
    private val exportedList = File(root, "ML/EXPORTED.TXT")
    private val memosFile = File(root, "ML/MEMOS.TXT")
    private val gpsFile = File(root, "ML/GPS.TXT")
    private val formatsFile = File(root, "ML/FORMATS.TXT")
    val widgetCanisterFile = File(root, "ML/WIDGET_CANISTER.PNG")

    fun rollLogFile(rollNo: Int): File = File(dcim, "ROLL_%03d.TXT".format(rollNo))

    private val writer = Executors.newSingleThreadExecutor()
    private val exporter = Executors.newSingleThreadExecutor()
    private val queued = AtomicInteger(0)

    /** the fonts, films and colour tables from the APK, once per version */
    fun install() {
        dcim.mkdirs()
        pending.mkdirs()
        val darkroom = File(root, "ML/DARKROOM").apply { mkdirs() }
        val version = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        val stamp = File(data, "installed.txt")
        if (stamp.exists() && stamp.readText().trim() == version.toString() &&
            File(data, "FOSFONT.BIN").exists() && (darkroom.list()?.size ?: 0) > 0) return
        val assets = context.assets
        for (name in listOf("FOSFONT.BIN", "FOSFILMS.BIN")) copyAsset(name, File(data, name))
        for (name in assets.list("tables") ?: emptyArray()) copyAsset("tables/$name", File(darkroom, name))
        for (name in listOf("LICENSE.txt", "THIRD_PARTY.txt")) copyAsset(name, File(root, "ML/$name"))
        stamp.writeText(version.toString())
    }

    private fun copyAsset(name: String, to: File) {
        to.parentFile?.mkdirs()
        context.assets.open(name).use { input -> FileOutputStream(to).use { input.copyTo(it) } }
    }

    // ---------------------------------------------------------------- the shutter

    /** a frame just taken (already cropped to 3:2): kept, and its CR2 written in the background */
    fun shot(number: Int, photo: Bitmap) {
        val file = File(pending, "IMG_%04d.JPG".format(number))
        FileOutputStream(file).use { photo.compress(Bitmap.CompressFormat.JPEG, 96, it) }
        photo.recycle()
        enqueue(file)
    }

    /** where the sensor's RAW of frame `number` is written while it is being written; counted as pending until rawDone */
    fun rawPart(number: Int): File {
        Native.setPending(queued.incrementAndGet())
        return File(dcim, "IMG_%04d.DNG.part".format(number))
    }

    /** the RAW written (ok) or not: IMG_nnnn.DNG on the card, or nothing. Whether it is there */
    fun rawDone(part: File, ok: Boolean): Boolean {
        val dng = File(part.path.removeSuffix(".part"))
        val there = ok && part.length() > 0 && part.renameTo(dng)
        if (!there) part.delete()
        Native.setPending(queued.decrementAndGet())
        return there
    }

    /** frames left from before (the app closed while writing them) */
    fun resumePending() {
        pending.listFiles { f -> f.name.endsWith(".JPG") }?.sortedBy { it.name }?.forEach { enqueue(it) }
    }

    private fun enqueue(file: File) {
        Native.setPending(queued.incrementAndGet())
        writer.execute {
            try {
                writeCr2(file)
            } catch (t: Throwable) {
                Log.e(TAG, "CR2 for ${file.name}", t)
            } finally {
                Native.setPending(queued.decrementAndGet())
            }
        }
    }

    private fun writeCr2(file: File) {
        val number = Regex("IMG_(\\d{4})").find(file.name)?.groupValues?.get(1)?.toInt() ?: return
        val bmp = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: run { file.delete(); return }
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val cr2 = File(dcim, "IMG_%04d.CR2".format(number))
        val r = Native.makeCr2(cr2.path, px, bmp.width, bmp.height, number)
        bmp.recycle()
        if (r == 0) file.delete() else Log.e(TAG, "mkcr2 failed ($r) for ${file.name}")
    }

    // ---------------------------------------------------------------- storage, memos, GPS & gallery import

    fun rawStorageBytes(): Long {
        val rawFiles = dcim.listFiles { f ->
            val u = f.name.uppercase()
            u.endsWith(".DNG") || u.endsWith(".CR2")
        } ?: emptyArray()
        val pendFiles = pending.listFiles() ?: emptyArray()
        return rawFiles.sumOf { it.length() } + pendFiles.sumOf { it.length() }
    }

    fun cleanRawsForRoll(rollNo: Int): Int {
        val logFile = File(dcim, "ROLL_%03d.TXT".format(rollNo))
        if (!logFile.exists()) return 0
        var deleted = 0
        val re = Regex("(IMG_\\d{4}\\.(?:CR2|DNG))", RegexOption.IGNORE_CASE)
        for (line in logFile.readLines()) {
            val m = re.find(line) ?: continue
            val f = File(dcim, m.groupValues[1])
            if (f.exists() && f.delete()) deleted++
        }
        return deleted
    }

    fun cleanAllDevelopedRaws(): Int {
        var total = 0
        for (r in parseLabRolls(Native.labRolls())) {
            if (r.isDeveloped && !r.inCamera) total += cleanRawsForRoll(r.number)
        }
        return total
    }

    fun loadMemos(): Map<Int, String> {
        if (!memosFile.exists()) return emptyMap()
        val map = mutableMapOf<Int, String>()
        for (line in memosFile.readLines()) {
            val idx = line.indexOf('=')
            if (idx > 0) {
                val no = line.substring(0, idx).trim().toIntOrNull() ?: continue
                val text = line.substring(idx + 1).trim()
                if (text.isNotEmpty()) map[no] = text
            }
        }
        return map
    }

    fun setMemo(rollNo: Int, memo: String) {
        val map = loadMemos().toMutableMap()
        val clean = memo.replace('\n', ' ').replace('\r', ' ').trim().take(48)
        if (clean.isEmpty()) map.remove(rollNo) else map[rollNo] = clean
        memosFile.parentFile?.mkdirs()
        memosFile.writeText(map.entries.sortedBy { it.key }.joinToString("\n") { "${it.key}=${it.value}" })
    }

    fun recordFormat(fileNumber: Int, fmt: Int) {
        if (fmt == 0) return
        try {
            formatsFile.parentFile?.mkdirs()
            formatsFile.appendText("IMG_%04d=%d\n".format(Locale.US, fileNumber, fmt))
        } catch (t: Throwable) { Log.w(TAG, "record format", t) }
    }

    private fun lookupFormat(stem: String): Int {
        if (!formatsFile.exists()) return 0
        val prefix = "$stem="
        val line = formatsFile.readLines().lastOrNull { it.startsWith(prefix) } ?: return 0
        return line.removePrefix(prefix).trim().toIntOrNull() ?: 0
    }

    /** Applies aspect crop (6x6 / XPan), light leak, dust/scratches, and optional 35mm film rebate to freshly developed prints. */
    fun postProcessRollPrints(
        rollNo: Int,
        targetFrame: Int,
        lightLeakMode: Int,
        dustMode: Int,
        rebateBorder: Boolean,
    ) = synchronized(exportLock) {
        val roll = parseLabRolls(Native.labRolls()).find { it.number == rollNo }
        val filmName = roll?.filmName ?: "M-FILM"
        val prints = parseRollPrints(Native.labRollPrints(rollNo)).filter {
            it.jpegPath.isNotBlank() && (targetFrame <= 0 || it.no == targetFrame)
        }
        for (item in prints) {
            val f = File(item.jpegPath)
            if (!f.exists()) continue
            // a roll developed in several goes: only the prints that haven't had this yet
            if (isFinished(f)) continue
            val fmt = lookupFormat(f.nameWithoutExtension)
            if (fmt == 0 && lightLeakMode == 0 && dustMode == 0 && !rebateBorder) {
                markFinished(f)
                continue
            }
            try {
                val src = BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }) ?: continue
                var cur = if (fmt != 0) cropToAspect(src, fmt).also { if (it !== src) src.recycle() } else src
                if (lightLeakMode > 0 || dustMode > 0) {
                    if (!cur.isMutable) {
                        val mut = cur.copy(Bitmap.Config.ARGB_8888, true)
                        cur.recycle()
                        cur = mut
                    }
                    applyAnalogEffects(cur, rollNo * 1000 + item.no * 37, lightLeakMode, dustMode)
                }
                if (rebateBorder) {
                    val framed = renderFilmRebate(cur, filmName, item.no)
                    cur.recycle()
                    cur = framed
                }
                // written beside the print and renamed over it, so an interrupted write can't break it
                val tmp = File(f.parentFile, f.name + ".tmp")
                FileOutputStream(tmp).use { cur.compress(Bitmap.CompressFormat.JPEG, 93, it) }
                cur.recycle()
                markFinished(tmp)
                if (!tmp.renameTo(f)) Log.w(TAG, "postProcess ${f.name}: rename failed")
            } catch (t: Throwable) {
                Log.w(TAG, "postProcess ${f.name}: ${t.message}")
            }
        }
    }

    /** crop and effects are done: the mark from postProcessRollPrints, or the caption the gallery
     * export writes (prints from before the mark). Developing a frame again writes a new file. */
    private fun isFinished(f: File): Boolean = try {
        val exif = ExifInterface(f.absolutePath)
        exif.getAttribute(ExifInterface.TAG_SOFTWARE) == FINISHED_MARK ||
            exif.getAttribute(ExifInterface.TAG_USER_COMMENT)?.startsWith("M-Film ·") == true
    } catch (t: Throwable) {
        Log.w(TAG, "exif ${f.name}: ${t.message}")
        false
    }

    private fun markFinished(f: File) {
        try {
            val exif = ExifInterface(f.absolutePath)
            exif.setAttribute(ExifInterface.TAG_SOFTWARE, FINISHED_MARK)
            exif.saveAttributes()
        } catch (t: Throwable) {
            Log.w(TAG, "exif ${f.name}: ${t.message}")
        }
    }

    fun recordGps(fileNumber: Int, lat: Double, lon: Double) {
        try {
            gpsFile.parentFile?.mkdirs()
            gpsFile.appendText("IMG_%04d=%.6f,%.6f\n".format(Locale.US, fileNumber, lat, lon))
        } catch (t: Throwable) { Log.w(TAG, "record GPS", t) }
    }

    private fun lookupGps(stem: String): Pair<Double, Double>? {
        if (!gpsFile.exists()) return null
        val prefix = "$stem="
        val line = gpsFile.readLines().lastOrNull { it.startsWith(prefix) } ?: return null
        val parts = line.removePrefix(prefix).split(',')
        if (parts.size < 2) return null
        val lat = parts[0].toDoubleOrNull() ?: return null
        val lon = parts[1].toDoubleOrNull() ?: return null
        return lat to lon
    }

    fun importImagesAsCr2(uris: List<Uri>, firstFile: Int): Int {
        var okCount = 0
        uris.forEachIndexed { idx, uri ->
            val fileNo = firstFile + idx
            val bmp = decodeImported32(uri) ?: return@forEachIndexed
            val px = IntArray(bmp.width * bmp.height)
            bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            val cr2 = File(dcim, "IMG_%04d.CR2".format(fileNo))
            val r = Native.makeCr2(cr2.path, px, bmp.width, bmp.height, fileNo)
            bmp.recycle()
            if (r == 0) okCount++
        }
        return okCount
    }

    private fun decodeImported32(uri: Uri): Bitmap? {
        return try {
            val cr = context.contentResolver
            val rot = cr.openInputStream(uri)?.use { stream ->
                when (ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > 2800 || bounds.outHeight / sample > 2800) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
            val upright = if (rot != 0f) {
                Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rot) }, true)
                    .also { if (it !== raw) raw.recycle() }
            } else raw
            val landscape = upright.width >= upright.height
            var w = upright.width
            var h = if (landscape) w * 2 / 3 else w * 3 / 2
            if (h > upright.height) {
                h = upright.height
                w = if (landscape) h * 3 / 2 else h * 2 / 3
            }
            val maxLong = 2592f
            val scale = minOf(1f, maxLong / maxOf(w, h))
            val m = Matrix().apply { postScale(scale, scale) }
            val out = Bitmap.createBitmap(upright, (upright.width - w) / 2, (upright.height - h) / 2, w, h, m, true)
            if (out !== upright) upright.recycle()
            out
        } catch (t: Throwable) {
            Log.e(TAG, "import decode", t)
            null
        }
    }

    /**
     * Decodes a gallery photo oriented upright with ZERO cropping and ZERO aspect change.
     * When maxLongEdge == 0, keeps exact original pixel dimensions.
     * Returns (bitmap, origWidth to origHeight).
     */
    fun decodeOriginal(uri: Uri, maxLongEdge: Int = 0): Pair<Bitmap, Pair<Int, Int>>? {
        return try {
            val cr = context.contentResolver
            val rot = cr.openInputStream(uri)?.use { stream ->
                when (ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val origW = if (rot == 90f || rot == 270f) bounds.outHeight else bounds.outWidth
            val origH = if (rot == 90f || rot == 270f) bounds.outWidth else bounds.outHeight
            var sample = 1
            if (maxLongEdge > 0) {
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxLongEdge) sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = true
            }
            val raw = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
            var upright = if (rot != 0f) {
                val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rot) }, true)
                if (rotated !== raw) raw.recycle()
                if (!rotated.isMutable) rotated.copy(Bitmap.Config.ARGB_8888, true).also { rotated.recycle() } else rotated
            } else {
                if (!raw.isMutable) raw.copy(Bitmap.Config.ARGB_8888, true).also { raw.recycle() } else raw
            }
            if (maxLongEdge > 0 && maxOf(upright.width, upright.height) > maxLongEdge) {
                val scale = maxLongEdge.toFloat() / maxOf(upright.width, upright.height)
                val nw = (upright.width * scale).toInt().coerceAtLeast(2)
                val nh = (upright.height * scale).toInt().coerceAtLeast(2)
                val scaled = Bitmap.createScaledBitmap(upright, nw, nh, true)
                if (scaled !== upright) upright.recycle()
                upright = if (!scaled.isMutable) scaled.copy(Bitmap.Config.ARGB_8888, true).also { scaled.recycle() } else scaled
            }
            upright to (origW to origH)
        } catch (t: Throwable) {
            Log.e(TAG, "decodeOriginal", t)
            null
        }
    }

    /**
     * Batch-grades and exports all imported photos with the exact same film tone,
     * preserving each photo's exact original pixel dimensions (no crop / no resize).
     */
    fun exportImportedBatch(
        uris: List<Uri>,
        filmIdx: Int,
        filmName: String,
        pushEv: Float,
        grainPct: Int,
        halPct: Int,
        lightLeakMode: Int,
        dustMode: Int,
        rebateBorder: Boolean,
        onProgress: (Int, Int) -> Unit,
    ): List<Int> {
        val failed = mutableListOf<Int>()      // 1-based positions in uris
        val safeFilm = filmName.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifBlank { "Film" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val folderName = "Imported $safeFilm"
        val exifTags = listOf(
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_ISO_SPEED_RATINGS,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_GPS_LATITUDE,
            ExifInterface.TAG_GPS_LATITUDE_REF,
            ExifInterface.TAG_GPS_LONGITUDE,
            ExifInterface.TAG_GPS_LONGITUDE_REF,
        )
        uris.forEachIndexed { idx, uri ->
            var saved = false
            var since = Perf.now()
            var size = ""
            // each step of saving one photo, for Settings > TIMINGS
            fun lap(step: String) {
                Perf.record("save $step $size", since)
                since = Perf.now()
            }
            try {
                val origExif = mutableMapOf<String, String>()
                try {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        val ex = ExifInterface(stream)
                        for (tag in exifTags) {
                            ex.getAttribute(tag)?.let { origExif[tag] = it }
                        }
                    }
                } catch (t: Throwable) { Log.w(TAG, "import #$idx: reading EXIF", t) }

                val decoded = decodeOriginal(uri, maxLongEdge = 0) ?: throw Exception("can't open the photo (or out of memory)")
                var bmp = decoded.first
                size = "${bmp.width}x${bmp.height}"
                lap("decode")
                val seed = 7919 * (idx + 1) + filmIdx * 97
                // never save an ungraded photo under the film's name
                check(Native.gradeBitmap(bmp, filmIdx, pushEv, grainPct, halPct, seed)) { "grading failed" }
                lap("grade")
                if (lightLeakMode > 0 || dustMode > 0) {
                    applyAnalogEffects(bmp, seed, lightLeakMode, dustMode)
                }
                if (rebateBorder) {
                    val framed = renderFilmRebate(bmp, filmName, idx + 1)
                    bmp.recycle()
                    bmp = framed
                }

                val tmp = File(context.cacheDir, "import_${stamp}_${idx + 1}.jpg")
                FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, 94, it) }
                bmp.recycle()
                lap("effects+encode")

                try {
                    val outExif = ExifInterface(tmp.absolutePath)
                    for ((k, v) in origExif) outExif.setAttribute(k, v)
                    outExif.setAttribute(ExifInterface.TAG_MAKE, "M-Film")
                    outExif.setAttribute(ExifInterface.TAG_MODEL, filmName)
                    outExif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "M-Film · $filmName")
                    outExif.setAttribute(ExifInterface.TAG_USER_COMMENT, "Film: $filmName")
                    if (ExifInterface.TAG_DATETIME_ORIGINAL !in origExif) {
                        val nowStr = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
                        outExif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, nowStr)
                        outExif.setAttribute(ExifInterface.TAG_DATETIME, nowStr)
                    }
                    outExif.saveAttributes()
                } catch (t: Throwable) { Log.w(TAG, "import #$idx: writing EXIF", t) }

                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "MFilm_${safeFilm.replace(' ', '_')}_${stamp}_%02d.jpg".format(idx + 1))
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/M-Film/$folderName")
                    put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val outUri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (outUri != null) {
                    try {
                        resolver.openOutputStream(outUri)?.use { out -> tmp.inputStream().use { it.copyTo(out) } }
                            ?: throw Exception("no stream")
                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        resolver.update(outUri, values, null, null)
                        saved = true
                        lap("gallery")
                    } catch (t: Throwable) {
                        resolver.delete(outUri, null, null)
                        Log.e(TAG, "exportImportedBatch write", t)
                    }
                }
                tmp.delete()
            } catch (t: Throwable) {
                Log.e(TAG, "exportImportedBatch #$idx", t)
            }
            if (!saved) failed += idx + 1
            onProgress(idx + 1, uris.size)
        }
        return failed
    }

    fun saveWidgetCanister(filmIdx: Int, exposures: Int) {
        try {
            if (filmIdx < 0) return
            val bmp = Bitmap.createBitmap(260, 220, Bitmap.Config.ARGB_8888)
            Native.drawCanister(filmIdx, exposures.coerceAtLeast(12), 0, bmp)
            widgetCanisterFile.parentFile?.mkdirs()
            FileOutputStream(widgetCanisterFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 95, it) }
            bmp.recycle()
        } catch (t: Throwable) { Log.w(TAG, "widget canister", t) }
    }

    // ---------------------------------------------------------------- the gallery

    /** every print the darkroom made, into Pictures/M-Film/<roll folder>, once each */
    fun exportPrints(done: (Int) -> Unit = {}) {
        exporter.execute { done(exportPrintsSync()) }
    }

    fun exportPrintsSync(): Int = synchronized(exportLock) {
        var n = 0
        try {
            val seen = if (exportedList.exists()) exportedList.readLines().toMutableSet() else mutableSetOf()
            val folders = File(root, "DCIM").listFiles { f -> f.isDirectory && f.name != "100CANON" } ?: emptyArray()
            for (folder in folders.sortedBy { it.name }) {
                val prints = folder.listFiles { f -> f.name.uppercase().endsWith(".JPG") } ?: continue
                for (p in prints.sortedBy { it.name }) {
                    val key = "${folder.name}/${p.name}:${p.length()}:${p.lastModified()}"
                    val legacyKey = "${folder.name}/${p.name}:${p.length()}"
                    if (key in seen || legacyKey in seen) continue
                    if (toGallery(folder.name, p)) {
                        // the export writes EXIF into the print: remember it as it is now
                        val done = "${folder.name}/${p.name}:${p.length()}:${p.lastModified()}"
                        seen += done
                        exportedList.appendText(done + "\n")
                        n++
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "export", t)
        }
        n
    }

    private fun toDms(coord: Double): String {
        val a = abs(coord)
        val deg = floor(a).toInt()
        val minF = (a - deg) * 60.0
        val min = floor(minF).toInt()
        val sec = ((minF - min) * 60.0 * 1000.0).toInt()
        return "$deg/1,$min/1,$sec/1000"
    }

    private fun writeExif(folder: File, jpeg: File) {
        try {
            val exif = ExifInterface(jpeg.absolutePath)
            var filmName = folder.name.substringAfter(' ', folder.name)
            var rollNo = -1
            val tagFile = folder.listFiles { f -> f.name.startsWith("ROLL") && f.name.endsWith(".TXT") }?.firstOrNull()
            if (tagFile != null) {
                for (line in tagFile.readLines()) {
                    if (line.startsWith("roll = ")) rollNo = line.removePrefix("roll = ").trim().toIntOrNull() ?: -1
                    if (line.startsWith("film = ")) filmName = line.removePrefix("film = ").trim()
                }
            }
            var dateStr: String? = null
            var fstopStr: String? = null
            val stem = jpeg.nameWithoutExtension
            if (rollNo > 0) {
                val logFile = File(dcim, "ROLL_%03d.TXT".format(rollNo))
                if (logFile.exists()) {
                    val match = logFile.readLines().firstOrNull { it.contains(stem) }
                    if (match != null) {
                        Regex("(\\d{4}-\\d{2}-\\d{2})\\s+(\\d{2}:\\d{2}:\\d{2})").find(match)?.let {
                            dateStr = "${it.groupValues[1].replace('-', ':')} ${it.groupValues[2]}"
                        }
                        Regex("f/([0-9.]+)").find(match)?.let { fstopStr = it.groupValues[1] }
                    }
                }
            }
            if (dateStr == null) {
                dateStr = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(jpeg.lastModified()))
            }
            val memo = if (rollNo > 0) loadMemos()[rollNo] else null
            val desc = if (memo != null) "M-Film · $filmName · $memo" else "M-Film · $filmName"
            exif.setAttribute(ExifInterface.TAG_MAKE, "M-Film")
            exif.setAttribute(ExifInterface.TAG_MODEL, filmName)
            exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, desc)
            exif.setAttribute(ExifInterface.TAG_USER_COMMENT, desc)
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dateStr)
            exif.setAttribute(ExifInterface.TAG_DATETIME, dateStr)
            if (fstopStr != null) exif.setAttribute(ExifInterface.TAG_F_NUMBER, fstopStr)
            lookupGps(stem)?.let { (lat, lon) ->
                exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, toDms(lat))
                exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, if (lat >= 0) "N" else "S")
                exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, toDms(lon))
                exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, if (lon >= 0) "E" else "W")
            }
            exif.saveAttributes()
        } catch (t: Throwable) {
            Log.w(TAG, "exif ${jpeg.name}: ${t.message}")
        }
    }

    private fun toGallery(folder: String, file: File): Boolean {
        file.parentFile?.let { writeExif(it, file) }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "${folder.replace(' ', '_')}_${file.name}")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/M-Film/$folder")
            put(MediaStore.Images.Media.DATE_TAKEN, file.lastModified())
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        return try {
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } ?: throw Exception("no stream")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            Log.e(TAG, "gallery ${file.name}", t)
            false
        }
    }

    companion object {
        const val TAG = "mfilm"
        private val exportLock = Any()
        private const val FINISHED_MARK = "M-Film finished"

        fun cropToAspect(src: Bitmap, fmt: Int): Bitmap {
            val w = src.width
            val h = src.height
            return when (fmt) {
                1 -> { // 6x6 square (1:1)
                    val s = minOf(w, h)
                    Bitmap.createBitmap(src, (w - s) / 2, (h - s) / 2, s, s)
                }
                2 -> { // Hasselblad XPan (65:24 panoramic)
                    if (w >= h) {
                        val nh = (w * 24 / 65).coerceIn(1, h)
                        Bitmap.createBitmap(src, 0, (h - nh) / 2, w, nh)
                    } else {
                        val nw = (h * 24 / 65).coerceIn(1, w)
                        Bitmap.createBitmap(src, (w - nw) / 2, 0, nw, h)
                    }
                }
                else -> src
            }
        }

        fun applyAnalogEffects(bmp: Bitmap, seed: Int, lightLeakMode: Int, dustMode: Int) {
            val rng = Random(seed.toLong())
            val w = bmp.width.toFloat()
            val h = bmp.height.toFloat()
            val c = Canvas(bmp)

            if (lightLeakMode > 0) {
                val chance = if (lightLeakMode >= 2) 0.90f else 0.55f
                if (rng.nextFloat() < chance) {
                    val strength = if (lightLeakMode >= 2) 0.78f else 0.45f
                    val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                    }
                    val edge = rng.nextInt(4)
                    val orange = (Math.round(255 * strength) shl 24) or 0xFF5518
                    val amber = (Math.round(180 * strength) shl 24) or 0xFF9A28
                    val red = (Math.round(140 * strength) shl 24) or 0xD91E2A
                    val clear = 0x00000000
                    val span = (0.18f + rng.nextFloat() * 0.24f)
                    p.shader = when (edge) {
                        0 -> LinearGradient(0f, 0f, w * span, h * 0.15f, intArrayOf(orange, amber, clear), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
                        1 -> LinearGradient(w, 0f, w * (1f - span), h * 0.15f, intArrayOf(red, orange, clear), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
                        2 -> RadialGradient(w * (0.15f + rng.nextFloat() * 0.7f), h, h * (0.35f + rng.nextFloat() * 0.25f), intArrayOf(orange, red, clear), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
                        else -> RadialGradient(w * (if (rng.nextBoolean()) 0.05f else 0.95f), h * 0.1f, w * 0.4f, intArrayOf(amber, orange, clear), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
                    }
                    c.drawRect(0f, 0f, w, h, p)
                }
            }

            if (dustMode > 0) {
                val specks = if (dustMode >= 2) 55 else 20
                val dustPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                }
                val scale = (w / 1440f).coerceAtLeast(0.5f)
                for (i in 0 until specks) {
                    val alpha = (if (dustMode >= 2) 95 else 55) + rng.nextInt(80)
                    dustPaint.color = (alpha shl 24) or 0xEFE6D8
                    val x = rng.nextFloat() * w
                    val y = rng.nextFloat() * h
                    val r = (0.7f + rng.nextFloat() * 1.4f) * scale
                    c.drawCircle(x, y, r, dustPaint)
                }
                val hairCount = if (dustMode >= 2) 6 else 2
                val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 0.9f * scale
                }
                for (i in 0 until hairCount) {
                    val alpha = (if (dustMode >= 2) 90 else 50) + rng.nextInt(50)
                    linePaint.color = (alpha shl 24) or 0xF5EFE6
                    val x = rng.nextFloat() * w
                    val y = rng.nextFloat() * h
                    val len = (6f + rng.nextFloat() * 14f) * scale
                    val dx = (rng.nextFloat() - 0.5f) * len
                    val dy = (rng.nextFloat() - 0.5f) * len
                    c.drawLine(x, y, x + dx, y + dy, linePaint)
                }
                if (dustMode >= 2) {
                    // subtle vertical emulsion scanner scratch
                    val sx = w * (0.1f + rng.nextFloat() * 0.8f)
                    linePaint.color = 0x38F2E8D5
                    linePaint.strokeWidth = 1.0f * scale
                    c.drawLine(sx, 0f, sx, h, linePaint)
                }
            }
        }

        fun renderFilmRebate(src: Bitmap, filmName: String, frameNo: Int): Bitmap {
            val w = src.width
            val h = src.height
            val sidePad = (w * 0.03f).toInt().coerceAtLeast(16)
            val barH = (maxOf(w, h) * 0.115f).toInt().coerceAtLeast(56)
            val outW = w + sidePad * 2
            val outH = h + barH * 2
            val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            c.drawColor(0xFF0A0908.toInt())

            // subtle warm film-base image frame
            c.drawBitmap(src, sidePad.toFloat(), barH.toFloat(), null)

            // 35mm sprocket holes along top and bottom borders
            val holePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1F1D1B.toInt() }
            val holeStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF332E29.toInt()
                style = Paint.Style.STROKE
                strokeWidth = (barH * 0.025f).coerceAtLeast(1f)
            }
            val holeW = barH * 0.42f
            val holeH = barH * 0.44f
            val pitch = holeW * 2.15f
            val topHoleY = barH * 0.14f
            val botHoleY = outH - barH * 0.14f - holeH
            val rCorner = holeW * 0.22f
            var x = sidePad.toFloat()
            while (x + holeW <= outW - sidePad) {
                val rTop = RectF(x, topHoleY, x + holeW, topHoleY + holeH)
                val rBot = RectF(x, botHoleY, x + holeW, botHoleY + holeH)
                c.drawRoundRect(rTop, rCorner, rCorner, holePaint)
                c.drawRoundRect(rTop, rCorner, rCorner, holeStroke)
                c.drawRoundRect(rBot, rCorner, rCorner, holePaint)
                c.drawRoundRect(rBot, rCorner, rCorner, holeStroke)
                x += pitch
            }

            // authentic amber-orange 35mm edge codes
            val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFE8962C.toInt()
                textSize = barH * 0.24f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                letterSpacing = 0.12f
            }
            val topText = "M-FILM  ${filmName.uppercase()}"
            val botText = "▸ ${frameNo}A        ${frameNo}A"
            c.drawText(topText, sidePad.toFloat(), barH * 0.87f, edgePaint)
            c.drawText("${frameNo}", outW - sidePad - edgePaint.measureText("$frameNo"), barH * 0.87f, edgePaint)
            c.drawText(botText, sidePad.toFloat(), outH - barH * 0.68f, edgePaint)
            val rightMark = "SAFETY FILM 5063"
            c.drawText(rightMark, outW - sidePad - edgePaint.measureText(rightMark), outH - barH * 0.68f, edgePaint)
            return out
        }
    }
}
