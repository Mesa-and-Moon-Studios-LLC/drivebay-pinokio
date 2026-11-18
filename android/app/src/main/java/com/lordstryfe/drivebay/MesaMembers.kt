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
            if (shared) {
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
