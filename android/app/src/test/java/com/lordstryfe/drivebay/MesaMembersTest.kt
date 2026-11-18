package com.lordstryfe.drivebay

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MesaMembersTest {
    @Test
    fun defaultGrantsAreSharedReadOnlyAndPrivateReadWrite() {
        val grants = MesaMembers.defaultGrants()
        assertEquals("shared", grants.getJSONObject(0).getString("kind"))
        assertEquals("ro", grants.getJSONObject(0).getString("access"))
        assertEquals("private", grants.getJSONObject(1).getString("kind"))
        assertEquals("rw", grants.getJSONObject(1).getString("access"))
        assertFalse(grants.getJSONObject(0).getBoolean("remoteAccess"))
    }

    @Test
    fun userJoinCaptionNeverLooksLikeAnAdminJoin() {
        val req = JSONObject()
            .put("name", "Alex's phone")
            .put("email", "alex@gmail.com")
            .put("role", "user")
            .put("join", true)
            .put("hostName", "Aaron's PC")
        assertTrue(MesaMembers.isUserRequest(req))
        val caption = MesaMembers.joinRequestCaption(req)
        assertTrue(caption.contains("as a user"))
        assertTrue(caption.contains("alex@gmail.com"))
        assertTrue(MesaMembers.joinRequestDetail(req)!!.contains("Shared folder"))
    }

    @Test
    fun sharedWriteToggleOnlyChangesTheSharedGrant() {
        val next = MesaMembers.withSharedAccess(MesaMembers.defaultGrants(), true)
        assertEquals("rw", next.getJSONObject(0).getString("access"))
        assertEquals("rw", next.getJSONObject(1).getString("access"))
    }

    @Test
    fun extraFolderGrantsStartReadOnly() {
        val next = MesaMembers.addReadOnlyGrant(MesaMembers.defaultGrants(), "D:\\\\Photos")
        assertEquals(3, next.length())
        assertEquals("ro", next.getJSONObject(2).getString("access"))
        assertEquals("custom", next.getJSONObject(2).getString("kind"))
    }
}
