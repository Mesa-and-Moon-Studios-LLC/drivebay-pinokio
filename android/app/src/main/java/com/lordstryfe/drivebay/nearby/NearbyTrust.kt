package com.lordstryfe.drivebay.nearby

/**
 * Pure rules for Nearby (Bluetooth) mutual authentication and the Nearby row label (3.40.3).
 * Kept free of Android types so JVM unit tests can cover them.
 */
object NearbyTrust {
    const val NOT_TRUSTED = "not-trusted"
    const val UNKNOWN_KEY = "unknown-key"
    const val KEY_MISMATCH = "key-mismatch"
    const val BAD_SIGNATURE = "bad-signature"

    /** How often a Nearby screen re-sends auth on sessions that are not authenticated yet. */
    const val RETRY_MS = 5000L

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

    /** A stored credential whose change can change who this phone trusts. */
    fun isTrustKey(key: String?): Boolean {
        if (key == null) return true // cleared prefs
        return key.startsWith("link-") || key.startsWith("nearby-pub-") || key.startsWith("reciprocal-")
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
}
