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

    @Test
    fun grantLabelsListsSharedAndPrivateFolders() {
        val labels = MesaMembers.grantLabels(MesaMembers.defaultGrants())
        assertTrue(labels.contains("Shared (read only)"))
        assertTrue(labels.contains("My folder (read and write)"))
    }

    @Test
    fun userJoinProofIsDistinctFromAdminJoinProof() {
        val key = ByteArray(32) { 7 }
        val admin = MesaJoin.proof(key, "host-1", "peer-1", "secret-1")
        val user = MesaJoin.userJoinProof(key, "host-1", "peer-1", "secret-1")
        assertTrue(admin.isNotBlank())
        assertTrue(user.isNotBlank())
        assertTrue(admin != user)
    }

    @Test
    fun openInvitedMachinesDecryptsDirectoryAndHidesHiddenHosts() {
        val ujk = ByteArray(32) { 9 }
        val visible = org.json.JSONObject()
            .put("machineId", "host-machine-0001")
            .put("lastSeen", "2026-11-18T12:00:00.000Z")
            .put("displayName", "Aaron PC")
            .put("type", "windows")
            .put("port", 8765)
            .put("hidden", false)
        val hidden = org.json.JSONObject()
            .put("machineId", "host-hidden-0002")
            .put("lastSeen", "2026-11-18T12:00:00.000Z")
            .put("displayName", "Hidden")
            .put("type", "windows")
            .put("port", 8765)
            .put("hidden", true)
        val envelopes = org.json.JSONArray()
            .put(MesaVault.encryptDirectory(ujk, visible))
            .put(MesaVault.encryptDirectory(ujk, hidden))
        val people = org.json.JSONObject().put(
            "memberships",
            org.json.JSONArray().put(
                org.json.JSONObject()
                    .put("ownerUid", "owner-1")
                    .put("directory", envelopes)
                    .put(
                        "member",
                        org.json.JSONObject()
                            .put("memberKey", "mbr_alex")
                            .put("status", "active")
                            .put("grants", MesaMembers.defaultGrants()),
                    ),
            ),
        )
        val opened = MesaMembers.openInvitedMachines(people) { if (it == "owner-1") ujk else null }
        assertEquals(1, opened.length())
        assertEquals("Aaron PC", opened.getJSONObject(0).getString("displayName"))
        assertEquals("user", opened.getJSONObject(0).getString("networkRole"))
        assertTrue(opened.getJSONObject(0).getString("grantLabels").contains("Shared"))
    }

    @Test
    fun assignedMachinesAreSeparatedFromTheApprovingMachine() {
        val member = org.json.JSONObject()
            .put("machines", org.json.JSONArray()
                .put(org.json.JSONObject().put("machineId", "pc-aaron-0001").put("source", "approved"))
                .put(org.json.JSONObject().put("machineId", "mac-aaron-0001").put("source", "assigned")))
            .put("devices", org.json.JSONArray().put(org.json.JSONObject().put("machineId", "phone-1234abcd").put("status", "approved")))
        assertEquals(setOf("mac-aaron-0001"), MesaMembers.assignedMachineIds(member))
        assertEquals(setOf("pc-aaron-0001"), MesaMembers.approvedMachineIds(member))
        assertEquals("approved", MesaMembers.deviceStatusFor(member, "phone-1234abcd"))
        assertEquals("", MesaMembers.deviceStatusFor(member, "someone-else"))
        assertEquals(emptySet<String>(), MesaMembers.assignedMachineIds(null))
    }

    @Test
    fun ownerCanAssignComputersButNotTheApprovingMachineOrPhones() {
        val machines = org.json.JSONArray()
            .put(org.json.JSONObject().put("machineId", "pc-aaron-0001").put("displayName", "Aaron's PC").put("type", "pc").put("networkRole", "owner"))
            .put(org.json.JSONObject().put("machineId", "mac-aaron-0001").put("displayName", "Aaron's Mac Mini").put("type", "mac").put("networkRole", "owner"))
            .put(org.json.JSONObject().put("machineId", "phone-aaron-001").put("displayName", "S25").put("type", "phone").put("networkRole", "owner"))
            .put(org.json.JSONObject().put("machineId", "other-network-01").put("displayName", "Theirs").put("type", "pc").put("networkRole", "user"))
        val member = org.json.JSONObject().put("machines", org.json.JSONArray().put(org.json.JSONObject().put("machineId", "pc-aaron-0001").put("source", "approved")))
        val options = MesaMembers.assignableMachines(machines, member)
        assertEquals(listOf("mac-aaron-0001"), options.map { it.getString("machineId") })
        val ids = MesaMembers.chosenMachineIds(options, booleanArrayOf(true))
        assertEquals(1, ids.length())
        assertEquals("mac-aaron-0001", ids.getString(0))
        assertEquals(0, MesaMembers.chosenMachineIds(options, booleanArrayOf(false)).length())
    }

    @Test
    fun invitedMachinesCarryTheAssignmentAndThisPhonesStatus() {
        val ujk = ByteArray(32) { (it + 3).toByte() }
        val host = org.json.JSONObject()
            .put("machineId", "mac-aaron-0001").put("lastSeen", "2026-11-18T12:00:00.000Z")
            .put("displayName", "Aaron's Mac Mini").put("type", "mac").put("port", 8765).put("hidden", false)
        val people = org.json.JSONObject().put(
            "memberships",
            org.json.JSONArray().put(
                org.json.JSONObject()
                    .put("ownerUid", "owner-1")
                    .put("directory", org.json.JSONArray().put(MesaVault.encryptDirectory(ujk, host)))
                    .put("member", org.json.JSONObject()
                        .put("memberKey", "mbr_projects").put("status", "active").put("grants", MesaMembers.defaultGrants())
                        .put("machines", org.json.JSONArray().put(org.json.JSONObject().put("machineId", "mac-aaron-0001").put("source", "assigned")))
                        .put("devices", org.json.JSONArray().put(org.json.JSONObject().put("machineId", "phone-1234abcd").put("status", "approved")))),
            ),
        )
        val opened = MesaMembers.openInvitedMachines(people, "phone-1234abcd") { if (it == "owner-1") ujk else null }
        assertTrue(opened.getJSONObject(0).getBoolean("assignedToMe"))
        assertEquals("approved", opened.getJSONObject(0).getString("myDeviceStatus"))
    }

    @Test
    fun perMachineFolderSwitchesFollowTheMachineRowOverTheDefault() {
        val grants = MesaMembers.defaultGrants()
        assertTrue(MesaMembers.folderOn(grants, "mac-aaron-0001", "shared"))
        assertTrue(MesaMembers.folderOn(grants, "mac-aaron-0001", "private"))
        val off = MesaMembers.withMachineFolder(grants, "mac-aaron-0001", "private", false)
        assertFalse(MesaMembers.folderOn(off, "mac-aaron-0001", "private"))
        assertTrue(MesaMembers.folderOn(off, "pc-aaron-0001", "private"))
        assertTrue(MesaMembers.folderOn(off, "mac-aaron-0001", "shared"))
        val back = MesaMembers.withMachineFolder(off, "mac-aaron-0001", "private", true)
        assertTrue(MesaMembers.folderOn(back, "mac-aaron-0001", "private"))
        assertEquals(2, back.length())
        // Shared read/write toggle never turns a switched-off folder back on.
        val shared = MesaMembers.withSharedAccess(MesaMembers.withMachineFolder(grants, "mac-aaron-0001", "shared", false), true)
        assertFalse(MesaMembers.folderOn(shared, "mac-aaron-0001", "shared"))
        assertFalse(MesaMembers.grantLabels(off).contains("None"))
    }

    @Test
    fun theMainDeviceIsTrustedByDefaultAndNotOfferedForAssignment() {
        val member = org.json.JSONObject().put("machines", org.json.JSONArray()
            .put(org.json.JSONObject().put("machineId", "mac-aaron-0001").put("source", "main"))
            .put(org.json.JSONObject().put("machineId", "linux-aaron-0001").put("source", "assigned")))
        assertEquals(setOf("mac-aaron-0001", "linux-aaron-0001"), MesaMembers.trustedMachineIds(member))
        assertEquals(setOf("linux-aaron-0001"), MesaMembers.assignedMachineIds(member))
        val machines = org.json.JSONArray()
            .put(org.json.JSONObject().put("machineId", "mac-aaron-0001").put("displayName", "Mac").put("type", "mac").put("networkRole", "owner"))
            .put(org.json.JSONObject().put("machineId", "linux-aaron-0001").put("displayName", "Linux").put("type", "linux").put("networkRole", "owner"))
        assertEquals(listOf("linux-aaron-0001"), MesaMembers.assignableMachines(machines, member).map { it.getString("machineId") })
        assertEquals("mac-aaron-0001", MesaMembers.mainDeviceId(org.json.JSONObject().put("mainDevice", org.json.JSONObject().put("machineId", "mac-aaron-0001"))))
    }
}
