package com.lordstryfe.drivebay

import com.lordstryfe.drivebay.remote.RemoteDesktopStatus
import com.lordstryfe.drivebay.remote.RemoteDesktopUrls
import com.lordstryfe.drivebay.remote.RfbCodec
import com.lordstryfe.drivebay.remote.TouchMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteDesktopTest {
    @Test fun urlsStayOnTheDrivebayPort() {
        val server = "http://100.64.0.2:8765/folder"
        assertEquals("http://100.64.0.2:8765/api/remote-desktop/status", RemoteDesktopUrls.statusUrl(server))
        assertEquals("http://100.64.0.2:8765/api/remote-desktop/session", RemoteDesktopUrls.sessionUrl(server))
        assertEquals(
            "ws://100.64.0.2:8765/api/remote-desktop/ws?token=abc",
            RemoteDesktopUrls.websocketUrl(server, "abc"),
        )
        assertTrue(RemoteDesktopUrls.isRemoteDesktopUrl("http://100.64.0.2:8765/remote"))
        assertFalse(RemoteDesktopUrls.isRemoteDesktopUrl("http://100.64.0.2:8765/"))
    }

    @Test fun statusHidesTheScreenWhenTheAddonIsOff() {
        val off = RemoteDesktopStatus.parse(200, """{"enabled":false,"active":false}""")
        assertFalse(off.enabled)
        val on = RemoteDesktopStatus.parse(200, """{"enabled":true,"active":true}""")
        assertTrue(on.enabled)
        assertTrue(on.active)
        val signedOut = RemoteDesktopStatus.parse(401, """{"error":"Unauthorized"}""")
        assertFalse(signedOut.enabled)
        assertEquals("tok", RemoteDesktopStatus.sessionToken(200, """{"token":"tok"}"""))
    }

    @Test fun tapMapsToTheFittedDesktop() {
        val point = TouchMapper.toFramebuffer(50f, 50f, 100f, 100f, 200, 100, 1f, 0f, 0f)
        assertEquals(100, point?.x)
        assertEquals(50, point?.y)
        assertNull(TouchMapper.toFramebuffer(1f, 1f, 100f, 100f, 200, 100, 1f, 0f, 0f))
        assertEquals(8, TouchMapper.wheelButtons(20f))
        assertEquals(16, TouchMapper.wheelButtons(-20f))
    }

    @Test fun rfbMessagesMatchTheDrivebayServer() {
        val pointer = RfbCodec.pointerEvent(10, 20, 1)
        assertEquals(5, pointer[0].toInt())
        assertEquals(1, pointer[1].toInt())
        val key = RfbCodec.keyEvent(0xff0d, true)
        assertEquals(4, key[0].toInt())
        assertEquals(1, key[1].toInt())
        val pixel = RfbCodec.bgraToArgb(byteArrayOf(1, 2, 3, 255.toByte()), 1, 1)[0]
        assertEquals(0xff030201.toInt(), pixel)
    }
}
