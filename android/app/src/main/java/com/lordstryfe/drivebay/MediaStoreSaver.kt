package com.lordstryfe.drivebay

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileInputStream

object MediaStoreSaver {
    const val FOLDER = "Drivebay"

    data class SavedFile(val uri: Uri, val displayPath: String, val filePath: String? = null, val mime: String? = null)

    fun save(context: Context, temp: File, displayName: String, mime: String?): Uri =
        saveWithPath(context, temp, displayName, mime).uri

    /**
     * Saves [temp] to Downloads/Drivebay. When [scan] is false the MediaScanner pass is skipped so the
     * caller can change the file (e.g. stamp the receive time) before the scan reads it.
     */
    fun saveWithPath(context: Context, temp: File, displayName: String, mime: String?, scan: Boolean = true): SavedFile {
        val safe = DownloadNames.safeFileName(displayName)
        val type = DownloadOpen.mimeType(safe, mime).let { typed ->
            if (typed != DownloadOpen.OCTET) typed else guessMime(safe)
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveMediaStore(context, temp, safe, type, scan)
        } else {
            saveLegacy(context, temp, safe, type, scan)
        }
    }

    private fun saveMediaStore(context: Context, temp: File, name: String, mime: String, scan: Boolean): SavedFile {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relative = Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER + "/"
        val unique = uniqueDisplayName(context, collection, relative, name)
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, unique)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, relative)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: error("Could not create Downloads/Drivebay/$unique")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(temp).use { input -> input.copyTo(out) }
            } ?: error("Could not write Downloads/Drivebay/$unique")
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            // Trigger MediaScanner so images/videos in Downloads/Drivebay also show up in Gallery.
            val realPath = queryDataPath(context, uri)
                ?: File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "$FOLDER/$unique").absolutePath
            if (scan) runCatching { MediaScannerConnection.scanFile(context, arrayOf(realPath), arrayOf(mime), null) }
            return SavedFile(uri, "Downloads/$FOLDER/$unique", realPath, mime)
        } catch (err: Exception) {
            resolver.delete(uri, null, null)
            throw err
        }
    }

    @Suppress("DEPRECATION")
    private fun queryDataPath(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun saveLegacy(context: Context, temp: File, name: String, mime: String, scan: Boolean): SavedFile {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
        if (!dir.exists() && !dir.mkdirs()) error("Could not create Downloads/Drivebay")
        val dest = uniqueFile(dir, name)
        FileInputStream(temp).use { input -> dest.outputStream().use { input.copyTo(it) } }
        if (scan) MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf(mime), null)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", dest)
        return SavedFile(uri, "Downloads/$FOLDER/${dest.name}", dest.absolutePath, mime)
    }

    /**
     * Stamps a Nearby-received file with [receivedAtMs] so it sorts to the top of Gallery and My Files (3.40.8).
     * Call only after the size/SHA-256 check and after file-done was sent. Fails soft: the file is kept and
     * every problem is reported in the returned log line. Ends by asking MediaScanner to (re)index the file.
     */
    fun stampReceived(context: Context, saved: SavedFile, receivedAtMs: Long): String {
        val name = saved.displayPath.substringAfterLast('/')
        val mime = saved.mime
        val kind = ReceiveTimestamp.kind(name, mime)
        val parts = mutableListOf<String>()
        val path = saved.filePath
        val file = path?.let { File(it) }

        // 1. EXIF dates for images ExifInterface can rewrite (before any scan).
        if (kind == ReceiveTimestamp.Kind.IMAGE && ReceiveTimestamp.isExifWritable(name, mime)) {
            parts += "exif=" + writeExifDates(context, saved, file, receivedAtMs)
        } else if (kind == ReceiveTimestamp.Kind.IMAGE) {
            parts += "exif=skipped-format"
        } else if (kind == ReceiveTimestamp.Kind.VIDEO) {
            parts += "exif=n/a-video"
        }

        // 2. File last-modified time (creation time cannot be set on Android).
        parts += "mtime=" + if (file == null) "no-path" else runCatching {
            if (file.setLastModified(receivedAtMs)) "ok" else "refused"
        }.getOrElse { "failed:${it.javaClass.simpleName}" }

        // 3. MediaStore dates.
        parts += "mediastore=" + updateMediaStoreDates(context, saved, kind, receivedAtMs)

        // 4. Scan now that EXIF holds the receive time. The scan callback re-applies the MediaStore
        //    dates in case the scanner derived DATE_TAKEN from the file itself.
        if (path != null) {
            runCatching {
                MediaScannerConnection.scanFile(context, arrayOf(path), mime?.let { arrayOf(it) }) { _, scannedUri ->
                    val again = updateMediaStoreDates(context, saved, kind, receivedAtMs, scannedUri)
                    if (!again.split('/', ',').all { it.endsWith("=ok") }) android.util.Log.i("DrivebayNearby", "recv-timestamp-rescan name=$name mediastore=$again")
                }
            }.onFailure { parts += "scan=failed:${it.javaClass.simpleName}" }
        } else {
            runCatching { MediaScannerConnection.scanFile(context, arrayOf(saved.uri.path ?: ""), null, null) }
        }
        return "name=$name kind=${kind.name.lowercase()} time=${ReceiveTimestamp.logTime(receivedAtMs)} " + parts.joinToString(" ")
    }

    private fun writeExifDates(context: Context, saved: SavedFile, file: File?, timeMs: Long): String {
        val dt = ReceiveTimestamp.exifDateTime(timeMs)
        val off = ReceiveTimestamp.exifOffset(timeMs)
        fun apply(exif: ExifInterface) {
            exif.setAttribute(ExifInterface.TAG_DATETIME, dt)
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dt)
            exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, dt)
            exif.setAttribute(ExifInterface.TAG_OFFSET_TIME, off)
            exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, off)
            exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, off)
            exif.saveAttributes()
        }
        // Prefer the real file path; fall back to a read/write file descriptor on the saved Uri.
        if (file != null && file.canWrite()) {
            val r = runCatching { apply(ExifInterface(file.absolutePath)) }
            if (r.isSuccess) return "ok"
            // Some formats (e.g. HEIC on older library versions) cannot be written; report below.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "failed:${r.exceptionOrNull()?.javaClass?.simpleName}:${r.exceptionOrNull()?.message}"
        }
        val r = runCatching {
            context.contentResolver.openFileDescriptor(saved.uri, "rw")?.use { pfd ->
                apply(ExifInterface(pfd.fileDescriptor))
            } ?: error("no descriptor")
        }
        return if (r.isSuccess) "ok" else "failed:${r.exceptionOrNull()?.javaClass?.simpleName}:${r.exceptionOrNull()?.message?.take(80)}"
    }

    private fun updateMediaStoreDates(context: Context, saved: SavedFile, kind: ReceiveTimestamp.Kind, timeMs: Long, scannedUri: Uri? = null): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "legacy-skipped"
        val secs = ReceiveTimestamp.seconds(timeMs)
        val columns = mutableListOf<Pair<String, Long>>(
            MediaStore.MediaColumns.DATE_MODIFIED to secs,
            MediaStore.MediaColumns.DATE_ADDED to secs,
        )
        if (kind != ReceiveTimestamp.Kind.OTHER) columns += MediaStore.MediaColumns.DATE_TAKEN to timeMs
        val targets = linkedSetOf(saved.uri)
        if (scannedUri != null) targets += scannedUri
        val results = mutableListOf<String>()
        for (u in targets) {
            // One column at a time so a provider that refuses DATE_ADDED still gets the others.
            val colResults = columns.map { (col, v) ->
                val r = runCatching { context.contentResolver.update(u, ContentValues().apply { put(col, v) }, null, null) }
                col.substringAfterLast('_') + "=" + r.fold({ n -> if (n > 0) "ok" else "0rows" }, { "failed:${it.javaClass.simpleName}" })
            }
            results += colResults.joinToString(",")
        }
        return results.joinToString("/")
    }

    private fun uniqueDisplayName(context: Context, collection: Uri, relative: String, name: String): String {
        var candidate = name
        var index = 1
        while (nameTaken(context, collection, relative, candidate) && index < 1000) {
            candidate = numbered(name, index)
            index += 1
        }
        return candidate
    }

    private fun nameTaken(context: Context, collection: Uri, relative: String, name: String): Boolean {
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?"
        context.contentResolver.query(collection, projection, selection, arrayOf(name, relative), null)?.use { cursor ->
            return cursor.moveToFirst()
        }
        return false
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        var index = 1
        while (candidate.exists() && index < 1000) {
            candidate = File(dir, numbered(name, index))
            index += 1
        }
        return candidate
    }

    private fun numbered(name: String, index: Int): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) {
            "${name.substring(0, dot)} ($index)${name.substring(dot)}"
        } else {
            "$name ($index)"
        }
    }

    private fun guessMime(name: String): String {
        val ext = name.substringAfterLast('.', "")
        if (ext.isBlank() || ext == name) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase()) ?: "application/octet-stream"
    }
}
