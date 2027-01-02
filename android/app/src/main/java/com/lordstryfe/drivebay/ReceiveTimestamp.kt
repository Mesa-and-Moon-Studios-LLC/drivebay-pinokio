package com.lordstryfe.drivebay

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure helpers for stamping Nearby-received files with the time they arrived (3.40.8).
 * No Android dependencies so they can be unit tested on the JVM.
 */
object ReceiveTimestamp {
    enum class Kind { IMAGE, VIDEO, OTHER }

    private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "heic", "heif")
    private val VIDEO_EXT = setOf("mp4", "m4v", "mov", "3gp", "3g2", "mkv", "webm", "avi")

    /** Extensions whose EXIF block androidx ExifInterface can rewrite. */
    private val EXIF_WRITABLE_EXT = setOf("jpg", "jpeg", "png", "webp", "heic", "heif")

    fun extension(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return ""
        return name.substring(dot + 1).lowercase(Locale.ROOT)
    }

    fun kind(name: String, mime: String?): Kind {
        val m = mime?.lowercase(Locale.ROOT).orEmpty()
        val ext = extension(name)
        if (m.startsWith("image/") || ext in IMAGE_EXT) return Kind.IMAGE
        if (m.startsWith("video/") || ext in VIDEO_EXT) return Kind.VIDEO
        return Kind.OTHER
    }

    /** True for JPEG, PNG, WebP and HEIC/HEIF images. */
    fun isExifWritable(name: String, mime: String?): Boolean {
        if (kind(name, mime) != Kind.IMAGE) return false
        val ext = extension(name)
        if (ext.isNotEmpty()) return ext in EXIF_WRITABLE_EXT
        val m = mime?.lowercase(Locale.ROOT).orEmpty()
        return m == "image/jpeg" || m == "image/png" || m == "image/webp" || m == "image/heic" || m == "image/heif"
    }

    /** EXIF date string "yyyy:MM:dd HH:mm:ss" in the given zone. */
    fun exifDateTime(timeMs: Long, zone: TimeZone = TimeZone.getDefault()): String =
        SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).apply { timeZone = zone }.format(Date(timeMs))

    /** EXIF offset string like "-08:00" or "+05:30" for the given zone at that moment (DST aware). */
    fun exifOffset(timeMs: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val off = zone.getOffset(timeMs)
        val sign = if (off < 0) "-" else "+"
        val abs = Math.abs(off)
        val hours = abs / 3_600_000
        val minutes = (abs % 3_600_000) / 60_000
        return String.format(Locale.US, "%s%02d:%02d", sign, hours, minutes)
    }

    fun seconds(timeMs: Long): Long = timeMs / 1000L

    /** Human-readable local time for the Nearby log. */
    fun logTime(timeMs: Long, zone: TimeZone = TimeZone.getDefault()): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = zone }.format(Date(timeMs))
}
