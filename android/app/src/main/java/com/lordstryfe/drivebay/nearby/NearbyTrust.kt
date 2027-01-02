package com.lordstryfe.drivebay.nearby

import org.json.JSONObject

/**
 * Pure rules for Nearby (Bluetooth) mutual authentication, liveness, duplicate-link
 * resolution, deterministic central-dialer role, and the Nearby row label (3.40.3 - 3.40.6).
 * Kept free of Android types so JVM unit tests can cover them directly.
 */
object NearbyTrust {
    const val NOT_TRUSTED = "not-trusted"
    const val UNKNOWN_KEY = "unknown-key"
    const val KEY_MISMATCH = "key-mismatch"
    const val BAD_SIGNATURE = "bad-signature"

    /** How often a Nearby screen pings live sessions and retries unauthenticated auth (3.40.5). */
    const val HEARTBEAT_MS = 3000L

    /** Keep for existing tests/callers. */
    const val RETRY_MS = 5000L

    /** A session with no received frames for this long is considered stale/dead (3.40.5). */
    const val STALE_MS = 7000L

    /** Max UTF-8 bytes of selfId placed in BLE ScanResponse manufacturer data (3.40.6). */
    const val ADV_ID_PREFIX_BYTES = 16

    /** BLE manufacturer ID ("MM" for Mesa & Moon) carrying our machineId prefix in scan response. */
    const val ADV_MANUFACTURER_ID = 0x4D4D

    /** Cooldown (ms) before re-dialing an address that was dup-dropped or disconnected (3.40.6). */
    const val DIAL_COOLDOWN_MS = 8000L

    enum class DupDecision(val replaceExisting: Boolean, val reason: String) {
        REPLACE_STALE(true, "stale-existing"),
        KEEP_AUTH(false, "existing-authenticated"),
        REPLACE_CANONICAL(true, "canonical"),
        DROP_NON_CANONICAL(false, "non-canonical"),
    }

    /**
     * Why this phone refuses a peer's auth, or null when it accepts.
     * Accepting still needs a known device key for the peer, the same key in the hello,
     * a valid signature over this link's transcript, and real local trust of the peer.
     */
    fun authRejectReason(knownKey: String?, helloKey: String, signatureOk: Boolean, trustsPeer: Boolean): String? {
        if (knownKey.isNullOrBlank()) return UNKNOWN_KEY
        if (helloKey.isNotBlank() && helloKey != knownKey) return KEY_MISMATCH
        if (!signatureOk) return BAD_SIGNATURE
        if (!trustsPeer) return NOT_TRUSTED
        return null
    }

    /** Inbound PhoneShareStore scopes that count as full device trust. */
    fun isTrustedInboundScope(scope: String?): Boolean = scope == "full" || scope == "admin"

    /**
     * Deterministic tie-breaker when both phones scan and advertise and open two BLE links
     * at the same time (3.40.4). The phone with the smaller machineId is the canonical central;
     * the phone with the larger machineId is the canonical peripheral.
     */
    fun isCanonicalLink(selfId: String, peerId: String, isCentral: Boolean): Boolean =
        (selfId < peerId) == isCentral

    /** Encode up to [ADV_ID_PREFIX_BYTES] bytes of [selfId] for BLE scan-response manufacturer data. */
    fun idPrefixForAdvertise(selfId: String): ByteArray {
        val raw = selfId.toByteArray(Charsets.UTF_8)
        return if (raw.size <= ADV_ID_PREFIX_BYTES) raw else raw.copyOf(ADV_ID_PREFIX_BYTES)
    }

    /** Decode the machineId prefix advertised in BLE scan-response manufacturer data. */
    fun parseAdvertisedIdPrefix(bytes: ByteArray?): String {
        if (bytes == null || bytes.isEmpty()) return ""
        return String(bytes, Charsets.UTF_8).trim()
    }

    /** True when [machineId] matches an advertised [peerIdPrefix] (or full id). */
    fun matchesPeerPrefix(machineId: String, peerIdPrefix: String): Boolean {
        if (machineId.isBlank() || peerIdPrefix.isBlank()) return false
        return machineId == peerIdPrefix || machineId.startsWith(peerIdPrefix) || peerIdPrefix.startsWith(machineId)
    }

    /**
     * Deterministic central-dialer rule (3.40.6):
     * 1. Never dial a peer that already has a live session (stops redial churn while authenticated).
     * 2. When we know both IDs (or advertised prefix), ONLY the phone with the smaller machineId
     *    dials as central; the phone with the larger machineId only advertises and accepts.
     * 3. When the peer did not advertise an ID prefix (e.g. older build / iOS), allow dialing.
     */
    fun shouldDialAsCentral(
        selfId: String,
        peerIdPrefix: String,
        hasLiveSessionForPeer: Boolean,
    ): Boolean {
        if (hasLiveSessionForPeer) return false
        if (selfId.isBlank() || peerIdPrefix.isBlank()) return true
        val cmpLen = minOf(selfId.length, peerIdPrefix.length)
        val selfSlice = selfId.substring(0, cmpLen)
        val peerSlice = peerIdPrefix.substring(0, cmpLen)
        val cmp = selfSlice.compareTo(peerSlice)
        if (cmp != 0) return cmp < 0
        if (selfId.length != peerIdPrefix.length) return selfId < peerIdPrefix
        return false // identical ID -> don't dial self
    }

    /**
     * True when a newly arriving duplicate link should replace the existing link for the same peer.
     * Both phones converge on the single canonical link regardless of arrival order.
     */
    fun preferNewLink(selfId: String, peerId: String, existingIsCentral: Boolean, newIsCentral: Boolean): Boolean {
        val newCanonical = isCanonicalLink(selfId, peerId, newIsCentral)
        val existingCanonical = isCanonicalLink(selfId, peerId, existingIsCentral)
        return newCanonical && !existingCanonical
    }

    /**
     * Full duplicate-link decision (3.40.5 / 3.40.6):
     * 1. A dead/stale existing session NEVER wins -> REPLACE_STALE.
     * 2. A live authenticated session ALWAYS wins -> KEEP_AUTH (canonical never replaces it).
     * 3. Between two live unauthenticated sessions, apply the deterministic canonical tie-breaker.
     */
    fun dupDecision(
        selfId: String,
        peerId: String,
        existingIsCentral: Boolean,
        existingLive: Boolean,
        existingAuthenticated: Boolean,
        newIsCentral: Boolean,
    ): DupDecision {
        if (!existingLive) return DupDecision.REPLACE_STALE
        if (existingAuthenticated) return DupDecision.KEEP_AUTH
        return if (preferNewLink(selfId, peerId, existingIsCentral, newIsCentral)) {
            DupDecision.REPLACE_CANONICAL
        } else {
            DupDecision.DROP_NON_CANONICAL
        }
    }

    /** Look up [machineId]'s registered public key in a saved mesa-devices-cache JSON string. */
    fun extractPublicKeyFromDevicesCache(
        cacheJson: String,
        machineId: String,
        decryptRow: ((JSONObject) -> JSONObject?)? = null,
    ): String? {
        if (cacheJson.isBlank() || machineId.isBlank()) return null
        val machines = runCatching { JSONObject(cacheJson).optJSONArray("machines") }.getOrNull() ?: return null
        for (i in 0 until machines.length()) {
            val raw = machines.optJSONObject(i) ?: continue
            val row = if (raw.optString("publicKey").isBlank() &&
                raw.optInt("envelopeVersion") == 2 &&
                raw.optString("ciphertext").isNotBlank() &&
                decryptRow != null
            ) {
                runCatching { decryptRow(raw) }.getOrNull() ?: raw
            } else {
                raw
            }
            if (row.optString("machineId") == machineId) {
                return row.optString("publicKey").takeIf { it.isNotBlank() }
            }
        }
        return null
    }

    /** A stored credential whose change can change who this phone trusts. */
    fun isTrustKey(key: String?): Boolean {
        if (key == null) return true // cleared prefs
        return key.startsWith("link-") || key.startsWith("nearby-pub-") || key.startsWith("reciprocal-") || key == "mesa-devices-cache"
    }

    /** Send (or re-send) our auth on a live session that is not authenticated yet. */
    fun shouldSendAuth(hasSessionKey: Boolean, authenticated: Boolean): Boolean = hasSessionKey && !authenticated

    /** Text after the peer name on the Nearby list, or the whole line when it starts with the name. */
    fun stateLabel(name: String, authenticated: Boolean, joined: Boolean, peerRefused: Boolean): String = when {
        authenticated -> "Trusted"
        joined && peerRefused -> name + " doesn't trust this phone yet. Tap Join to ask again."
        joined -> "Joined, waiting for it to recognize this phone"
        else -> "Not joined"
    }

    /** Full row title shown on the Nearby screen. */
    fun rowText(name: String, kind: String, authenticated: Boolean, joined: Boolean, peerRefused: Boolean): String {
        val state = stateLabel(name, authenticated, joined, peerRefused)
        return if (!authenticated && joined && peerRefused) state else name + " (" + kind + ") - " + state
    }

    /** Short explanation for a refusal, or null when nothing useful can be said. */
    fun refusalText(name: String, reason: String): String? = when (reason) {
        NOT_TRUSTED -> name + " doesn't trust this phone yet. Tap Join to ask again."
        UNKNOWN_KEY -> name + " doesn't know this phone's device key yet. Tap Join to pair again."
        KEY_MISMATCH -> name + "'s device key did not match the one saved for it."
        BAD_SIGNATURE -> name + " could not verify this phone's signature."
        else -> null
    }

    /** Short diagnostic line shown under an unauthenticated Nearby row (3.40.4). */
    fun detailLine(
        peerName: String,
        peerReject: String,
        localReject: String,
        knownKeyPresent: Boolean,
        trustsPeer: Boolean,
        hasPrivateKey: Boolean,
    ): String {
        if (peerReject.isNotBlank()) return "Refused: " + reasonWords(peerReject)
        if (!hasPrivateKey) return "Waiting: this phone has no device key"
        if (localReject.isNotBlank()) return when (localReject) {
            UNKNOWN_KEY -> "Waiting: no key saved for $peerName"
            NOT_TRUSTED -> "Waiting: this phone does not trust $peerName yet"
            KEY_MISMATCH -> "Waiting: key mismatch for $peerName"
            BAD_SIGNATURE -> "Waiting: bad signature from $peerName"
            else -> "Waiting: $localReject"
        }
        if (!knownKeyPresent) return "Waiting: no key saved for $peerName"
        if (!trustsPeer) return "Waiting: this phone does not trust $peerName yet"
        return "Waiting: confirming identity with $peerName"
    }

    private fun reasonWords(reason: String): String = when (reason) {
        NOT_TRUSTED -> "not trusted"
        UNKNOWN_KEY -> "unknown key"
        KEY_MISMATCH -> "key mismatch"
        BAD_SIGNATURE -> "bad signature"
        else -> reason
    }

    /**
     * Every Nearby file transfer (LAN, BLE, NearbyFast) MUST go through offer -> Accept first (3.40.7).
     * Never silently push files without the receiver confirming.
     */
    fun requiresOfferBeforeTransfer(sizeBytes: Long, transport: String): Boolean = true

    /**
     * Receiver confirmation check (3.40.7): a transfer is only complete when the receiver
     * returns file-done with the exact expected byte size and SHA-256 hash.
     */
    fun isVerifiedFileDone(
        doneSize: Long?,
        doneSha256: String?,
        expectedSize: Long,
        expectedSha256: String,
    ): Boolean {
        if (doneSize == null || doneSha256.isNullOrBlank()) return false
        if (expectedSize < 0 || expectedSha256.isBlank()) return false
        return doneSize == expectedSize && doneSha256.equals(expectedSha256, ignoreCase = true)
    }
}
