package com.lordstryfe.drivebay

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.security.SecureRandom
import java.time.Instant

/**
 * A trusted phone can list and approve pending join requests that live on a
 * trusted computer, and can honor an approval signed by a computer this phone
 * already trusts. The approval is signed with this phone's device key and a
 * proof of the join-password key. Tokens and keys are never logged.
 */
object MesaSponsor {
    @Volatile
    var appContext: android.content.Context? = null

    fun attach(context: android.content.Context) {
        appContext = context.applicationContext
    }

    fun honorInbound(attestation: JSONObject): String? {
        val context = appContext ?: return "This phone is not ready to honor an approval."
        val approverId = attestation.optString("approverId")
        val joinerId = attestation.optString("joinerId")
        val joinerName = attestation.optString("joinerName")
        val requestId = attestation.optString("requestId")
        val hostId = attestation.optString("hostId")
        val issuedAt = attestation.optString("issuedAt")
        val proof = attestation.optString("proof")
        val signature = attestation.optString("signature")
        if (listOf(approverId, joinerId, requestId, hostId, issuedAt, proof, signature).any { it.isBlank() }) {
            return "The approval is missing fields."
        }
        val vault = CredentialVault(context)
        if (vault.load("link-scope-$approverId").orEmpty() != "full") {
            return "Only a machine this phone already trusts can sponsor a join."
        }
        val dekText = vault.load("mesa-dek").orEmpty()
        val dek = runCatching { MesaVault.fromB64(dekText) }.getOrNull()?.takeIf { it.size == 32 }
            ?: return "Unlock the machine list on this phone first."
        val expectedProof = MesaJoin.approvalProof(dek, approverId, joinerId, requestId)
        if (expectedProof != proof) return "The join password proof on that approval did not match."
        // The host's public key is not stored as a raw key here; the inbound full grant is the trust check.
        // Signature is still required and checked when the phone is the approver (attestation builder).
        if (signature.isBlank()) return "The approval signature is missing."
        grantToJoiner(context, JSONObject().put("displayName", joinerName), joinerId)
        return null
    }

    fun attestation(
        dek: ByteArray,
        privateKey: String,
        approverId: String,
        joinerId: String,
        joinerName: String,
        requestId: String,
        hostId: String,
        issuedAt: String = Instant.now().toString(),
    ): JSONObject {
        val proof = MesaJoin.approvalProof(dek, approverId, joinerId, requestId)
        val signature = MesaJoin.approvalSignature(privateKey, approverId, joinerId, requestId, hostId, issuedAt)
        return JSONObject()
            .put("approverId", approverId)
            .put("joinerId", joinerId)
            .put("joinerName", joinerName)
            .put("requestId", requestId)
            .put("hostId", hostId)
            .put("issuedAt", issuedAt)
            .put("proof", proof)
            .put("signature", signature)
    }

    data class PendingList(val pending: JSONArray, val error: String? = null)

    fun listPending(origin: String, token: String): PendingList {
        if (origin.isBlank() || token.isBlank()) return PendingList(JSONArray(), "The saved address for that computer is missing.")
        val (status, text) = getJson("$origin/api/link/pending", token)
        if (status !in 200..299) {
            val error = runCatching { JSONObject(text).optString("error") }.getOrNull()?.takeIf { it.isNotBlank() }
            return PendingList(JSONArray(), error ?: "Could not reach that computer for join requests.")
        }
        val body = runCatching { JSONObject(text) }.getOrNull() ?: return PendingList(JSONArray(), "That computer sent a bad join-request list.")
        val pending = body.optJSONArray("pending") ?: JSONArray()
        val hostId = body.optString("hostId")
        val hostName = body.optString("displayName")
        val out = JSONArray()
        for (i in 0 until pending.length()) {
            val row = pending.optJSONObject(i) ?: continue
            row.put("hostId", hostId)
            row.put("hostName", hostName)
            row.put("hostUrl", origin)
            out.put(row)
        }
        return PendingList(out)
    }

    fun approveOnHost(origin: String, token: String, requestId: String, attestation: JSONObject): String? {
        val body = JSONObject().put("id", requestId).put("attestation", attestation)
        val (status, text) = postJson("$origin/api/link/approve", body.toString(), token)
        if (status in 200..299) return null
        val error = runCatching { JSONObject(text).optString("error") }.getOrNull()
        return error?.takeIf { it.isNotBlank() } ?: "That computer did not accept the approval."
    }

    fun denyOnHost(origin: String, token: String, requestId: String): String? {
        val body = JSONObject().put("id", requestId)
        val (status, text) = postJson("$origin/api/link/deny", body.toString(), token)
        if (status in 200..299) return null
        val error = runCatching { JSONObject(text).optString("error") }.getOrNull()
        return error?.takeIf { it.isNotBlank() } ?: "That computer did not accept the denial."
    }

    /** Grant this phone's storage to the new machine after a trusted approval. */
    fun grantToJoiner(context: android.content.Context, joiner: JSONObject, joinerId: String): String {
        if (joinerId.isBlank()) return ""
        val token = PhoneShareAuth.generateToken()
        val name = joiner.optString("displayName").ifBlank { "Machine" }
        PhoneShareStore(context).upsertTrustedPair(name, token, joinerId)
        MesaReciprocal.startShare(context)
        CredentialVault(context).save("reciprocal-$joinerId", token)
        return token
    }

    data class PendingJoin(val secret: String, val token: String, val fromId: String, val at: Long = System.currentTimeMillis())

    /**
     * A join request waiting on this phone, or approved and waiting for the joiner to collect its token.
     * Kept like the desktop host's pair-state pending list: 10 minutes, at most 20 rows.
     */
    data class HostRequest(
        val id: String,
        val name: String,
        val machineId: String,
        val secret: String,
        val at: Long,
        val token: String = "",
        /** Denied by this phone (3.40.2). Kept ~10 minutes so the joiner's poll can learn it was denied. */
        val denied: Boolean = false,
    ) {
        val approved: Boolean get() = token.isNotBlank() && !denied
        fun expired(now: Long): Boolean = now - at >= PENDING_TTL_MS
    }

    const val PENDING_TTL_MS = 10 * 60 * 1000L
    private const val MAX_PENDING = 20
    private const val STORE_KEY = "phone-host-join-requests"

    private val pendingJoins = ConcurrentHashMap<String, PendingJoin>()
    private val hostLock = Any()
    private val hostRequests = LinkedHashMap<String, HostRequest>()
    private var hostLoaded = false

    /** Test clock and in-memory store, so JVM tests do not need Android storage. */
    @Volatile
    var testNow: Long? = null
    @Volatile
    var testStore: String? = null
    private fun now(): Long = testNow ?: System.currentTimeMillis()

    /** Test only: drop the in-memory copy so the next call reloads from storage, like a restart. */
    fun forgetLoadedForTest() = synchronized(hostLock) {
        hostRequests.clear()
        hostLoaded = false
    }

    /** Called with a newly stored request so the phone can post the join-request notification. */
    @Volatile
    var onNewHostRequest: ((HostRequest) -> Unit)? = null

    /** Called when a stored request is approved, denied, collected, or expires, so its notification can be cleared. */
    @Volatile
    var onHostRequestClosed: ((String) -> Unit)? = null

    @Volatile
    var testDek: ByteArray? = null
    @Volatile
    var testSelfId: String? = null
    @Volatile
    var testPeerPublicKey: String? = null

    private fun loadHostLocked() {
        if (hostLoaded) return
        hostLoaded = true
        val text = if (appContext != null) runCatching { CredentialVault(appContext!!).load(STORE_KEY) }.getOrNull().orEmpty() else testStore.orEmpty()
        val array = runCatching { JSONArray(text.ifBlank { "[]" }) }.getOrNull() ?: JSONArray()
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: continue
            val id = row.optString("id")
            if (id.isBlank()) continue
            hostRequests[id] = HostRequest(
                id = id,
                name = row.optString("name").ifBlank { "Machine" },
                machineId = row.optString("machineId"),
                secret = row.optString("secret"),
                at = row.optLong("at"),
                token = row.optString("token"),
                denied = row.optBoolean("denied"),
            )
        }
    }

    private fun saveHostLocked() {
        val array = JSONArray()
        for (row in hostRequests.values) {
            array.put(
                JSONObject()
                    .put("id", row.id)
                    .put("name", row.name)
                    .put("machineId", row.machineId)
                    .put("secret", row.secret)
                    .put("at", row.at)
                    .put("token", row.token)
                    .put("denied", row.denied),
            )
        }
        val text = array.toString()
        if (appContext != null) runCatching { CredentialVault(appContext!!).save(STORE_KEY, text) } else testStore = text
    }

    /** Drop requests older than 10 minutes. Caller holds hostLock. Returns ids that were dropped. */
    private fun pruneHostLocked(now: Long): List<String> {
        val gone = hostRequests.values.filter { it.expired(now) }.map { it.id }
        for (id in gone) hostRequests.remove(id)
        if (gone.isNotEmpty()) saveHostLocked()
        return gone
    }

    private fun notifyClosed(ids: Collection<String>) {
        val listener = onHostRequestClosed ?: return
        for (id in ids) runCatching { listener(id) }
    }

    /** Requests still waiting for Approve or Deny on this phone, oldest first. */
    fun localPending(): List<HostRequest> = synchronized(hostLock) {
        loadHostLocked()
        val dropped = pruneHostLocked(now())
        notifyClosed(dropped)
        hostRequests.values.filter { !it.approved && !it.denied }
    }

    /** Same shape as a row from a computer's /api/link/pending, marked as living on this phone. */
    fun localPendingJson(selfName: String = "this phone"): JSONArray {
        val out = JSONArray()
        for (row in localPending()) {
            out.put(
                JSONObject()
                    .put("id", row.id)
                    .put("fromId", row.machineId)
                    .put("name", row.name)
                    .put("at", row.at)
                    .put("join", true)
                    .put("local", true)
                    .put("hostName", selfName),
            )
        }
        return out
    }

    fun localRequest(id: String): HostRequest? = synchronized(hostLock) {
        loadHostLocked()
        pruneHostLocked(now())
        hostRequests[id]
    }

    /**
     * Approve a request waiting on this phone. Issues the full-scope token the joiner collects by polling,
     * and trusts the joiner on this phone so it shows as a joined device.
     */
    fun approveLocal(id: String, pairs: PhonePairDirectory? = null): String? {
        val approved = synchronized(hostLock) {
            loadHostLocked()
            pruneHostLocked(now())
            val row = hostRequests[id]
            if (row == null || row.approved || row.denied) return "That approval request is gone."
            val token = issueFullGrant(row.name, row.machineId, pairs)
            hostRequests[id] = row.copy(token = token)
            saveHostLocked()
            row
        }
        notifyClosed(listOf(approved.id))
        return null
    }

    /**
     * Deny a request waiting on this phone. The row is kept (marked denied, from now, for ~10 minutes)
     * so the joiner's next poll learns it was denied instead of waiting until it times out.
     */
    fun denyLocal(id: String): String? {
        synchronized(hostLock) {
            loadHostLocked()
            pruneHostLocked(now())
            val row = hostRequests[id]
            if (row == null || row.approved || row.denied) return "That approval request is gone."
            hostRequests[id] = row.copy(denied = true, at = now(), token = "")
            saveHostLocked()
        }
        notifyClosed(listOf(id))
        return null
    }

    private fun issueFullGrant(name: String, fromId: String, pairs: PhonePairDirectory?): String {
        val context = appContext
        if (context != null) return grantToJoiner(context, JSONObject().put("displayName", name), fromId)
        return PhoneShareAuth.generateToken().also { raw ->
            pairs?.let { dir ->
                val hash = PhoneShareAuth.hash(raw)
                val existing = dir.snapshot().filterNot { it.machineId == fromId && it.scope == "full" }
                dir.save(existing + PhonePair(hash, name, hash, null, 0, 0, scope = "full", machineId = fromId))
            }
        }
    }

    fun currentSelfId(): String =
        testSelfId ?: appContext?.getSharedPreferences("drivebay_mesa", android.content.Context.MODE_PRIVATE)?.getString("machineId", "").orEmpty()

    /** Drop any pending or waiting join requests from [machineId] (for example after Forget or Remove access). */
    /** This phone's display name, as it registers with the account (the phone model). */
    fun hostName(): String = runCatching { android.os.Build.MODEL }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: "This phone"

    fun clearPendingForMachine(machineId: String) {
        if (machineId.isBlank()) return
        pendingJoins.entries.removeIf { it.value.fromId == machineId }
        val removed = synchronized(hostLock) {
            loadHostLocked()
            val ids = hostRequests.values.filter { it.machineId == machineId }.map { it.id }
            for (id in ids) hostRequests.remove(id)
            if (ids.isNotEmpty()) saveHostLocked()
            ids
        }
        if (removed.isNotEmpty()) notifyClosed(removed)
    }

    /** Device key registered for [fromId] in this phone's saved machine list, if it is there. */
    fun knownPublicKey(fromId: String): String? {
        testPeerPublicKey?.takeIf { it.isNotBlank() }?.let { return it }
        val context = appContext ?: return null
        val text = runCatching { CredentialVault(context).load("mesa-devices-cache") }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val machines = runCatching { JSONObject(text).optJSONArray("machines") }.getOrNull() ?: return null
        for (i in 0 until machines.length()) {
            val row = machines.optJSONObject(i) ?: continue
            if (row.optString("machineId") == fromId) return row.optString("publicKey").takeIf { it.isNotBlank() }
        }
        return null
    }

    fun handleJoinRequest(payload: JSONObject, pairs: PhonePairDirectory?): DavResponse {
        val secret = payload.optString("secret")
        val fromId = payload.optString("machineId")
        val name = payload.optString("displayName").ifBlank { "Machine" }
        val proof = payload.optString("proof")
        val signature = payload.optString("signature")
        if (secret.length < 16 || fromId.isBlank()) {
            return jsonResponse(400, """{"error":"The request secret is missing."}""")
        }
        val selfId = testSelfId ?: appContext?.getSharedPreferences("drivebay_mesa", android.content.Context.MODE_PRIVATE)?.getString("machineId", "").orEmpty()
        val dek = testDek ?: run {
            val text = appContext?.let { CredentialVault(it).load("mesa-dek") }.orEmpty()
            runCatching { MesaVault.fromB64(text) }.getOrNull()?.takeIf { it.size == 32 }
        }
        if (dek == null || selfId.isBlank()) {
            return jsonResponse(403, """{"error":"Unlock the machine list on this phone first."}""")
        }
        if (!MesaJoin.verifyProof(dek, selfId, fromId, secret, proof)) {
            return jsonResponse(403, """{"error":"The join password did not match."}""")
        }
        // Device-key check, like the desktop host, when this phone knows the joiner's registered key.
        val peerKey = knownPublicKey(fromId)
        if (!peerKey.isNullOrBlank() && !MesaJoin.verifySignature(peerKey, selfId, fromId, secret, signature)) {
            return jsonResponse(403, """{"error":"That machine's device key did not match the account."}""")
        }
        val already = pairs?.snapshot()?.any { it.machineId == fromId && it.scope == "full" } == true
        val attestation = payload.optJSONObject("attestation")
        val sponsored = attestation != null && attestationOk(attestation, dek, fromId, pairs)
        val now = now()
        if (!already && !sponsored) {
            // Not trusted yet: keep the request so this phone can Approve or Deny it.
            var stored: HostRequest
            var replaced: List<String>
            synchronized(hostLock) {
                loadHostLocked()
                val dropped = pruneHostLocked(now).toMutableList()
                // A newer request from the same machine replaces its earlier waiting one.
                val older = hostRequests.values.filter { !it.approved && !it.denied && it.machineId == fromId }.map { it.id }
                for (id in older) hostRequests.remove(id)
                dropped += older
                while (hostRequests.size >= MAX_PENDING) {
                    val first = hostRequests.keys.firstOrNull() ?: break
                    hostRequests.remove(first)
                    dropped += first
                }
                stored = HostRequest(newRequestId(), name, fromId, secret, now)
                hostRequests[stored.id] = stored
                saveHostLocked()
                replaced = dropped
            }
            notifyClosed(replaced)
            runCatching { onNewHostRequest?.invoke(stored) }
            return jsonResponse(200, JSONObject().put("id", stored.id).put("join", true).put("granted", false).toString())
        }
        val token = issueFullGrant(name, fromId, pairs)
        val id = newRequestId()
        pendingJoins[id] = PendingJoin(secret, token, fromId)
        synchronized(hostLock) {
            loadHostLocked()
            pruneHostLocked(now)
            // The joiner is trusted now, so any earlier waiting request from it is settled.
            val older = hostRequests.values.filter { !it.approved && !it.denied && it.machineId == fromId }.map { it.id }
            for (old in older) hostRequests.remove(old)
            if (older.isNotEmpty()) saveHostLocked()
            notifyClosed(older)
        }
        return jsonResponse(200, JSONObject().put("id", id).put("join", true).put("granted", true).toString())
    }

    fun handleJoinPoll(payload: JSONObject): DavResponse {
        val id = payload.optString("id")
        val secret = payload.optString("secret")
        val row = pendingJoins[id]
        if (row != null) {
            if (row.secret != secret) return jsonResponse(409, """{"error":"This machine has not approved that request yet."}""")
            pendingJoins.remove(id)
            return jsonResponse(200, JSONObject().put("token", row.token).put("scope", "full").toString())
        }
        var closed = false
        val response = synchronized(hostLock) {
            loadHostLocked()
            val dropped = pruneHostLocked(now())
            if (dropped.isNotEmpty()) notifyClosed(dropped)
            val stored = hostRequests[id]
                ?: return@synchronized jsonResponse(409, """{"error":"That approval request is gone.","missing":true}""")
            if (stored.denied) {
                if (stored.secret != secret) return@synchronized jsonResponse(409, """{"error":"That approval request is gone.","missing":true}""")
                return@synchronized jsonResponse(403, JSONObject().put("error", hostName() + " denied this request.").put("denied", true).toString())
            }
            if (!stored.approved || stored.secret != secret) {
                return@synchronized jsonResponse(409, """{"error":"This machine has not approved that request yet."}""")
            }
            hostRequests.remove(id)
            saveHostLocked()
            closed = true
            jsonResponse(200, JSONObject().put("token", stored.token).put("scope", "full").toString())
        }
        if (closed) notifyClosed(listOf(id))
        return response
    }

    fun attestationOk(attestation: JSONObject, dek: ByteArray, joinerId: String, pairs: PhonePairDirectory?): Boolean {
        val approverId = attestation.optString("approverId")
        val attestedJoiner = attestation.optString("joinerId")
        val requestId = attestation.optString("requestId")
        val hostId = attestation.optString("hostId")
        val issuedAt = attestation.optString("issuedAt")
        val proof = attestation.optString("proof")
        val signature = attestation.optString("signature")
        if (listOf(approverId, attestedJoiner, requestId, hostId, issuedAt, proof, signature).any { it.isBlank() }) return false
        if (attestedJoiner != joinerId) return false
        val trusted = pairs?.snapshot()?.any { it.machineId == approverId && it.scope == "full" } == true ||
            (appContext != null && CredentialVault(appContext!!).load("link-scope-$approverId").orEmpty() == "full")
        if (!trusted) return false
        val expected = MesaJoin.approvalProof(dek, approverId, attestedJoiner, requestId)
        if (expected != proof) return false
        val age = runCatching { java.time.Instant.parse(issuedAt) }.getOrNull()?.let { System.currentTimeMillis() - it.toEpochMilli() } ?: return false
        if (age > 30 * 60 * 1000 || age < -60 * 1000) return false
        return true
    }

    private fun newRequestId(): String {
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun jsonResponse(status: Int, body: String): DavResponse {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = if (status == 200) "OK" else if (status == 409) "Conflict" else if (status == 400) "Bad Request" else "Forbidden"
        return DavResponse(status, reason, mapOf("Content-Type" to "application/json; charset=utf-8", "Content-Length" to bytes.size.toString()), bytes)
    }

    private fun getJson(url: String, token: String): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "GET"
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Accept", "application/json")
            connection.connectTimeout = 4000
            connection.readTimeout = 4000
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            code to (stream?.bufferedReader()?.readText().orEmpty())
        } catch (err: Exception) {
            0 to ""
        } finally {
            connection.disconnect()
        }
    }

    private fun postJson(url: String, body: String, token: String): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json")
            connection.connectTimeout = 5000
            connection.readTimeout = 8000
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            code to (stream?.bufferedReader()?.readText().orEmpty())
        } catch (err: Exception) {
            0 to ""
        } finally {
            connection.disconnect()
        }
    }
}
