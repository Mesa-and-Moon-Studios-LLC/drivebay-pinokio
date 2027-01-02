package com.lordstryfe.drivebay

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Invited users on the owner's DriveBay network.
 * Approvals still happen on a trusted admin device talking to the host.
 * Invites, grants, and removal go through the cloud API.
 */
object MesaMembers {
    data class Result(val ok: Boolean, val body: JSONObject? = null, val error: String? = null)

    fun defaultGrants(): JSONArray = JSONArray()
        .put(JSONObject().put("machineId", "*").put("path", "shared").put("kind", "shared").put("access", "ro").put("remoteAccess", false))
        .put(JSONObject().put("machineId", "*").put("path", "private").put("kind", "private").put("access", "rw").put("remoteAccess", false))

    fun isUserRequest(request: JSONObject): Boolean =
        request.optString("role") == "user"

    fun joinRequestCaption(request: JSONObject): String {
        val name = request.optString("name").ifBlank { "A device" }
        val host = request.optString("hostName").ifBlank { "a trusted computer" }
        val email = request.optString("email")
        return if (isUserRequest(request)) {
            val who = if (email.isBlank()) name else "$name ($email)"
            "$who wants to join $host as a user."
        } else {
            "$name wants to join $host."
        }
    }

    fun joinRequestDetail(request: JSONObject): String? = when {
        isUserRequest(request) && request.optBoolean("join") ->
            "The user join password and invited account checked out. They will only see the Shared folder, their private folder, and anything you grant."
        request.optBoolean("join") -> "Its join password and device key checked out."
        else -> null
    }

    fun withSharedAccess(grants: JSONArray, write: Boolean): JSONArray {
        val next = JSONArray()
        var hadShared = false
        for (i in 0 until grants.length()) {
            val row = grants.getJSONObject(i)
            val shared = row.optString("kind") == "shared" || row.optString("path") == "shared"
            if (shared && row.optString("access") == "none") {
                hadShared = true // switched off on one machine: leave it off
                next.put(JSONObject(row.toString()))
            } else if (shared) {
                hadShared = true
                next.put(JSONObject(row.toString()).put("access", if (write) "rw" else "ro"))
            } else {
                next.put(JSONObject(row.toString()))
            }
        }
        if (!hadShared) {
            next.put(JSONObject().put("machineId", "*").put("path", "shared").put("kind", "shared").put("access", if (write) "rw" else "ro").put("remoteAccess", false))
        }
        return next
    }

    fun withRemoteAccess(grants: JSONArray, allowed: Boolean): JSONArray {
        val next = JSONArray()
        val source = if (grants.length() == 0) defaultGrants() else grants
        for (i in 0 until source.length()) {
            next.put(JSONObject(source.getJSONObject(i).toString()).put("remoteAccess", allowed))
        }
        return next
    }

    fun addReadOnlyGrant(grants: JSONArray, path: String): JSONArray {
        val next = JSONArray()
        val source = if (grants.length() == 0) defaultGrants() else grants
        for (i in 0 until source.length()) next.put(JSONObject(source.getJSONObject(i).toString()))
        next.put(JSONObject().put("machineId", "*").put("path", path).put("kind", "custom").put("access", "ro").put("remoteAccess", false))
        return next
    }

    fun fetch(cloudApi: String, token: String): Result = request("GET", "$cloudApi/members.php", token, null)

    fun accept(cloudApi: String, token: String, ownerUid: String): Result =
        request("POST", "$cloudApi/members.php", token, JSONObject().put("action", "accept").put("ownerUid", ownerUid))

    fun registerDevice(
        cloudApi: String,
        token: String,
        ownerUid: String,
        memberKey: String,
        machineId: String,
        displayName: String,
        publicKey: String,
        type: String = "phone",
    ): Result = request(
        "POST",
        "$cloudApi/members.php",
        token,
        JSONObject()
            .put("action", "register-device")
            .put("ownerUid", ownerUid)
            .put("memberKey", memberKey)
            .put("machineId", machineId)
            .put("displayName", displayName)
            .put("publicKey", publicKey)
            .put("type", type),
    )

    fun unlockUserJoin(wraps: JSONArray, password: String): ByteArray? {
        for (i in 0 until wraps.length()) {
            val wrap = wraps.optJSONObject(i) ?: continue
            val copy = JSONObject(wrap.toString())
            if (!copy.has("wrappedDek") && copy.has("wrappedKey")) copy.put("wrappedDek", copy.getString("wrappedKey"))
            val opened = runCatching { MesaVault.unwrapWithPassphrase(copy, password) }.getOrNull()
            if (opened != null && opened.size == 32) return opened
        }
        return null
    }

    fun grantLabels(grants: JSONArray): String {
        val parts = mutableListOf<String>()
        val source = if (grants.length() == 0) defaultGrants() else grants
        for (i in 0 until source.length()) {
            val row = source.getJSONObject(i)
            val kind = row.optString("kind").ifBlank {
                when (row.optString("path")) {
                    "shared" -> "shared"
                    "private" -> "private"
                    else -> "custom"
                }
            }
            val name = when (kind) {
                "shared" -> "Shared"
                "private" -> "My folder"
                else -> row.optString("name").ifBlank { row.optString("path") }.ifBlank { "Folder" }
            }
            if (row.optString("access") == "none") continue
            val access = if (row.optString("access") == "rw") "read and write" else "read only"
            val label = "$name ($access)"
            if (label !in parts) parts.add(label)
        }
        return parts.joinToString(", ")
    }

    fun hasInvites(people: JSONObject?): Boolean {
        val memberships = people?.optJSONArray("memberships") ?: return false
        return memberships.length() > 0
    }

    /** Whether Shared or the private folder is on for this person on one machine (a machine row beats the all-machines row). */
    fun folderOn(grants: JSONArray, machineId: String, kind: String): Boolean {
        var own: JSONObject? = null
        var all: JSONObject? = null
        for (i in 0 until grants.length()) {
            val row = grants.optJSONObject(i) ?: continue
            if (row.optString("kind") != kind && row.optString("path") != kind) continue
            val id = row.optString("machineId").ifBlank { "*" }
            if (id == machineId) own = row else if (id == "*") all = row
        }
        val row = own ?: all
        return row != null && row.optString("access") != "none"
    }

    /** Switch Shared or the private folder on or off for one machine. Off hides it there; nothing is deleted. */
    fun withMachineFolder(grants: JSONArray, machineId: String, kind: String, on: Boolean): JSONArray {
        val source = if (grants.length() == 0) defaultGrants() else grants
        val next = JSONArray()
        var allOn = false
        var remote = false
        for (i in 0 until source.length()) {
            val row = source.getJSONObject(i)
            if (row.optBoolean("remoteAccess")) remote = true
            val isKind = row.optString("kind") == kind || row.optString("path") == kind
            val id = row.optString("machineId").ifBlank { "*" }
            if (isKind && id == machineId) continue
            if (isKind && id == "*" && row.optString("access") != "none") allOn = true
            next.put(JSONObject(row.toString()))
        }
        if (on && allOn) return next
        next.put(
            JSONObject().put("machineId", machineId).put("path", kind).put("kind", kind)
                .put("access", if (!on) "none" else if (kind == "shared") "ro" else "rw").put("remoteAccess", remote),
        )
        return next
    }

    fun mainDeviceId(people: JSONObject?): String = people?.optJSONObject("mainDevice")?.optString("machineId").orEmpty()

    fun setMainDevice(cloudApi: String, token: String, machineId: String): Result =
        request("POST", "$cloudApi/members.php", token, JSONObject().put("action", "set-main-device").put("machineId", machineId))

    /** Machine ids this person's approved devices are trusted on without a second approval: assigned ones and the main device. */
    fun trustedMachineIds(member: JSONObject?): Set<String> {
        val rows = member?.optJSONArray("machines") ?: return emptySet()
        val out = LinkedHashSet<String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val source = row.optString("source")
            if ((source == "assigned" || source == "main") && row.optString("machineId").isNotBlank()) out.add(row.optString("machineId"))
        }
        return out
    }

    fun mainMachineIds(member: JSONObject?): Set<String> {
        val rows = member?.optJSONArray("machines") ?: return emptySet()
        val out = LinkedHashSet<String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optString("source") == "main" && row.optString("machineId").isNotBlank()) out.add(row.optString("machineId"))
        }
        return out
    }

    /** Machine ids the owner assigned this person to (not the machine that approved them). */
    fun assignedMachineIds(member: JSONObject?): Set<String> {
        val rows = member?.optJSONArray("machines") ?: return emptySet()
        val out = LinkedHashSet<String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optString("source") == "assigned" && row.optString("machineId").isNotBlank()) out.add(row.optString("machineId"))
        }
        return out
    }

    fun approvedMachineIds(member: JSONObject?): Set<String> {
        val rows = member?.optJSONArray("machines") ?: return emptySet()
        val out = LinkedHashSet<String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optString("source") == "approved" && row.optString("machineId").isNotBlank()) out.add(row.optString("machineId"))
        }
        return out
    }

    /** This phone's own device status for the person, from the cloud's device list. */
    fun deviceStatusFor(member: JSONObject?, machineId: String): String {
        val devices = member?.optJSONArray("devices") ?: return ""
        for (i in 0 until devices.length()) {
            val row = devices.optJSONObject(i) ?: continue
            if (row.optString("machineId") == machineId) return row.optString("status")
        }
        return ""
    }

    /** Machines the owner can assign: computers only, not the one that already approved this person. */
    fun assignableMachines(machines: JSONArray, member: JSONObject?): List<JSONObject> {
        val approved = approvedMachineIds(member) + mainMachineIds(member)
        val out = mutableListOf<JSONObject>()
        for (i in 0 until machines.length()) {
            val row = machines.optJSONObject(i) ?: continue
            if (row.optString("networkRole") == "user") continue
            if (row.optString("type") == "phone") continue
            val id = row.optString("machineId")
            if (id.isBlank() || id in approved) continue
            out.add(row)
        }
        return out
    }

    /** The ids to send after the owner ticks [checked] in the dialog over [options]. */
    fun chosenMachineIds(options: List<JSONObject>, checked: BooleanArray): JSONArray {
        val out = JSONArray()
        for ((i, row) in options.withIndex()) if (i < checked.size && checked[i]) out.put(row.optString("machineId"))
        return out
    }

    fun assignMachines(cloudApi: String, token: String, memberKey: String, machineIds: JSONArray): Result =
        request("POST", "$cloudApi/members.php", token, JSONObject().put("action", "set-member-machines").put("memberKey", memberKey).put("machineIds", machineIds))

    fun openInvitedMachines(people: JSONObject?, selfId: String = "", loadUjk: (String) -> ByteArray?): JSONArray {
        val out = JSONArray()
        val memberships = people?.optJSONArray("memberships") ?: return out
        for (i in 0 until memberships.length()) {
            val row = memberships.optJSONObject(i) ?: continue
            val ownerUid = row.optString("ownerUid")
            val member = row.optJSONObject("member") ?: JSONObject()
            if (member.optString("status") != "active") continue
            val ujk = loadUjk(ownerUid) ?: continue
            val directory = row.optJSONArray("directory") ?: JSONArray()
            if (directory.length() == 0) continue
            val opened = MesaVault.openMachines(ujk, directory)
            val labels = grantLabels(member.optJSONArray("grants") ?: defaultGrants())
            val assigned = trustedMachineIds(member)
            val deviceStatus = deviceStatusFor(member, selfId)
            for (j in 0 until opened.length()) {
                val machine = opened.getJSONObject(j)
                if (machine.optBoolean("hidden")) continue
                machine.put("networkRole", "user")
                machine.put("ownerUid", ownerUid)
                machine.put("memberKey", member.optString("memberKey"))
                machine.put("grantLabels", labels)
                machine.put("assignedToMe", machine.optString("machineId") in assigned)
                machine.put("myDeviceStatus", deviceStatus)
                out.put(machine)
            }
        }
        return out
    }

    fun mergeMachines(owner: JSONArray, invited: JSONArray): JSONArray {
        val seen = HashSet<String>()
        val out = JSONArray()
        for (source in arrayOf(owner, invited)) {
            for (i in 0 until source.length()) {
                val row = source.optJSONObject(i) ?: continue
                val id = row.optString("machineId")
                if (id.isBlank() || !seen.add(id)) continue
                out.put(row)
            }
        }
        return out
    }

    fun invite(cloudApi: String, token: String, email: String, provider: String = ""): Result =
        request("POST", "$cloudApi/members.php", token, JSONObject().put("action", "invite").put("email", email).put("provider", provider))

    fun setGrants(cloudApi: String, token: String, memberKey: String, grants: JSONArray): Result =
        request("POST", "$cloudApi/members.php", token, JSONObject().put("action", "set-grants").put("memberKey", memberKey).put("grants", grants))

    fun remove(cloudApi: String, token: String, memberKey: String, keepFolder: Boolean): Result =
        request("POST", "$cloudApi/members.php", token, JSONObject().put("action", "remove").put("memberKey", memberKey).put("keepFolder", keepFolder))

    private fun request(method: String, url: String, token: String, body: JSONObject?): Result {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        return try {
            if (body != null) connection.outputStream.use { it.write(body.toString().toByteArray()) }
            val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.readText().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull()
            if (connection.responseCode in 200..299) Result(true, json)
            else Result(false, json, json?.optString("error").takeUnless { it.isNullOrBlank() } ?: "The Mesa and Moon cloud did not accept that request.")
        } catch (err: Exception) {
            Result(false, error = "Could not reach the Mesa and Moon cloud.")
        } finally {
            connection.disconnect()
        }
    }
}
