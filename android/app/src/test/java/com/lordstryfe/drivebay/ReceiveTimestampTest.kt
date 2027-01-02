package com.lordstryfe.drivebay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class ReceiveTimestampTest {
    private val la = TimeZone.getTimeZone("America/Los_Angeles")
    // 2026-12-27 06:56:00 PST = 2026-12-27 14:56:00 UTC
    private val winter = 1798383360000L
    // 2026-07-04 12:00:00 PDT = 2026-07-04 19:00:00 UTC
    private val summer = 1783191600000L

    @Test fun exifDateTimeUsesLocalZone() {
        assertEquals("2026:12:27 06:56:00", ReceiveTimestamp.exifDateTime(winter, la))
        assertEquals("2026:12:27 14:56:00", ReceiveTimestamp.exifDateTime(winter, TimeZone.getTimeZone("UTC")))
    }

    @Test fun offsetIsStandardInWinterAndDaylightInSummer() {
        assertEquals("-08:00", ReceiveTimestamp.exifOffset(winter, la))
        assertEquals("-07:00", ReceiveTimestamp.exifOffset(summer, la))
        assertEquals("+00:00", ReceiveTimestamp.exifOffset(winter, TimeZone.getTimeZone("UTC")))
        assertEquals("+05:30", ReceiveTimestamp.exifOffset(winter, TimeZone.getTimeZone("Asia/Kolkata")))
    }

    @Test fun secondsAreMillisecondsDividedByThousand() {
        assertEquals(1798383360L, ReceiveTimestamp.seconds(winter))
        assertEquals(1798383360L, ReceiveTimestamp.seconds(winter + 999))
    }

    @Test fun kindFromExtensionAndMime() {
        assertEquals(ReceiveTimestamp.Kind.IMAGE, ReceiveTimestamp.kind("IMG_0001.JPG", null))
        assertEquals(ReceiveTimestamp.Kind.IMAGE, ReceiveTimestamp.kind("photo.heic", null))
        assertEquals(ReceiveTimestamp.Kind.VIDEO, ReceiveTimestamp.kind("clip.mp4", null))
        assertEquals(ReceiveTimestamp.Kind.VIDEO, ReceiveTimestamp.kind("clip.MOV", null))
        assertEquals(ReceiveTimestamp.Kind.OTHER, ReceiveTimestamp.kind("notes.pdf", null))
        assertEquals(ReceiveTimestamp.Kind.OTHER, ReceiveTimestamp.kind("noext", null))
        assertEquals(ReceiveTimestamp.Kind.IMAGE, ReceiveTimestamp.kind("blob", "image/png"))
        assertEquals(ReceiveTimestamp.Kind.VIDEO, ReceiveTimestamp.kind("blob.bin", "video/mp4"))
    }

    @Test fun exifWritableOnlyForSupportedImages() {
        for (n in listOf("a.jpg", "a.jpeg", "a.JPEG", "a.png", "a.webp", "a.heic", "a.heif")) {
            assertTrue(n, ReceiveTimestamp.isExifWritable(n, null))
        }
        for (n in listOf("a.mp4", "a.gif", "a.pdf", "a.txt", "a")) {
            assertFalse(n, ReceiveTimestamp.isExifWritable(n, null))
        }
        assertTrue(ReceiveTimestamp.isExifWritable("noext", "image/jpeg"))
        assertFalse(ReceiveTimestamp.isExifWritable("clip.mp4", "video/mp4"))
    }

    @Test fun extensionParsing() {
        assertEquals("jpg", ReceiveTimestamp.extension("a.b.JPG"))
        assertEquals("", ReceiveTimestamp.extension(".hidden"))
        assertEquals("", ReceiveTimestamp.extension("trailing."))
        assertEquals("", ReceiveTimestamp.extension("none"))
    }

    @Test fun logTimeIsReadable() {
        assertEquals("2026-12-27 06:56:00", ReceiveTimestamp.logTime(winter, la))
    }
}
