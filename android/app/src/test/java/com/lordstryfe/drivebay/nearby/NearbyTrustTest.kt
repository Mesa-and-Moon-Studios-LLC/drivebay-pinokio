package com.lordstryfe.drivebay.nearby

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyTrustTest {
    @Test fun acceptsOnlyKnownKeyMatchingHelloValidSignatureAndTrust() {
        assertNull(NearbyTrust.authRejectReason("KEY", "KEY", true, true))
        assertNull(NearbyTrust.authRejectReason("KEY", "", true, true))
    }

    @Test fun rejectReasonsSayWhy() {
        assertEquals(NearbyTrust.UNKNOWN_KEY, NearbyTrust.authRejectReason(null, "KEY", true, true))
        assertEquals(NearbyTrust.UNKNOWN_KEY, NearbyTrust.authRejectReason("", "KEY", true, true))
        assertEquals(NearbyTrust.KEY_MISMATCH, NearbyTrust.authRejectReason("KEY", "OTHER", true, true))
        assertEquals(NearbyTrust.BAD_SIGNATURE, NearbyTrust.authRejectReason("KEY", "KEY", false, true))
        assertEquals(NearbyTrust.NOT_TRUSTED, NearbyTrust.authRejectReason("KEY", "KEY", true, false))
    }

    @Test fun trustIsCheckedAfterTheSignatureSoAStrangerLearnsNothingExtra() {
        // A bad signature is reported as such even when the peer is also not trusted.
        assertEquals(NearbyTrust.BAD_SIGNATURE, NearbyTrust.authRejectReason("KEY", "KEY", false, false))
    }

    @Test fun refusalTextExplainsNotTrusted() {
        assertEquals("SM-S918U1 doesn't trust this phone yet. Tap Join to ask again.",
            NearbyTrust.refusalText("SM-S918U1", NearbyTrust.NOT_TRUSTED))
        assertTrue(NearbyTrust.refusalText("SM-S918U1", NearbyTrust.UNKNOWN_KEY)!!.contains("device key"))
        assertNull(NearbyTrust.refusalText("SM-S918U1", "whatever"))
    }

    @Test fun trustChangeKeysTriggerReauth() {
        assertTrue(NearbyTrust.isTrustKey("link-abc"))
        assertTrue(NearbyTrust.isTrustKey("link-scope-abc"))
        assertTrue(NearbyTrust.isTrustKey("nearby-pub-abc"))
        assertTrue(NearbyTrust.isTrustKey("reciprocal-abc"))
        assertTrue(NearbyTrust.isTrustKey(null))
        assertFalse(NearbyTrust.isTrustKey("mesa-dek"))
        assertFalse(NearbyTrust.isTrustKey("phone-host-join-requests"))
    }

    @Test fun reauthOnlyOnLiveSessionsNotYetAuthenticated() {
        assertTrue(NearbyTrust.shouldSendAuth(hasSessionKey = true, authenticated = false))
        assertFalse(NearbyTrust.shouldSendAuth(hasSessionKey = true, authenticated = true))
        assertFalse(NearbyTrust.shouldSendAuth(hasSessionKey = false, authenticated = false))
        assertEquals(5000L, NearbyTrust.RETRY_MS)
    }

    @Test fun stateLabelKeepsTrustedAndNotJoined() {
        assertEquals("Trusted", NearbyTrust.stateLabel("S23", authenticated = true, joined = true, peerRefused = true))
        assertEquals("Not joined", NearbyTrust.stateLabel("S23", authenticated = false, joined = false, peerRefused = false))
        assertEquals("Joined, waiting for it to recognize this phone",
            NearbyTrust.stateLabel("S23", authenticated = false, joined = true, peerRefused = false))
    }

    @Test fun stateLabelAsksToJoinAgainWhenPeerRefused() {
        assertEquals("S23 doesn't trust this phone yet. Tap Join to ask again.",
            NearbyTrust.stateLabel("S23", authenticated = false, joined = true, peerRefused = true))
        assertEquals("S23 doesn't trust this phone yet. Tap Join to ask again.",
            NearbyTrust.rowText("S23", "Android", authenticated = false, joined = true, peerRefused = true))
        assertEquals("S23 (Android) - Trusted",
            NearbyTrust.rowText("S23", "Android", authenticated = true, joined = true, peerRefused = false))
        assertEquals("S23 (Android) - Joined, waiting for it to recognize this phone",
            NearbyTrust.rowText("S23", "Android", authenticated = false, joined = true, peerRefused = false))
    }

    @Test fun deterministicDialerRoleStopsRedialChurn() {
        // Smaller machineId dials as central; larger never dials.
        assertTrue(NearbyTrust.shouldDialAsCentral("phone-19aaaaaa", "phone-d0bbbbbb", hasLiveSessionForPeer = false))
        assertFalse(NearbyTrust.shouldDialAsCentral("phone-d0bbbbbb", "phone-19aaaaaa", hasLiveSessionForPeer = false))

        // Once a live session exists, neither side dials.
        assertFalse(NearbyTrust.shouldDialAsCentral("phone-19aaaaaa", "phone-d0bbbbbb", hasLiveSessionForPeer = true))
        assertFalse(NearbyTrust.shouldDialAsCentral("phone-d0bbbbbb", "phone-19aaaaaa", hasLiveSessionForPeer = true))

        // Self ID never dials itself; blank peer prefix (legacy/iOS) allows dialing when no live session.
        assertFalse(NearbyTrust.shouldDialAsCentral("phone-19aaaaaa", "phone-19aaaaaa", hasLiveSessionForPeer = false))
        assertTrue(NearbyTrust.shouldDialAsCentral("phone-19aaaaaa", "", hasLiveSessionForPeer = false))

        // Advertised 16-byte prefix round-trip and prefix matching.
        val longId = "phone-1987654321abcdef"
        val prefix = NearbyTrust.parseAdvertisedIdPrefix(NearbyTrust.idPrefixForAdvertise(longId))
        assertEquals(16, prefix.length)
        assertTrue(NearbyTrust.matchesPeerPrefix(longId, prefix))
        assertFalse(NearbyTrust.matchesPeerPrefix("phone-d000000000", prefix))
    }

    @Test fun everyTransportRequiresOfferAndVerifiedFileDone() {
        // Every transport and size (including > 512 KB LAN) requires offer/accept first.
        assertTrue(NearbyTrust.requiresOfferBeforeTransfer(841_399L, "lan"))
        assertTrue(NearbyTrust.requiresOfferBeforeTransfer(841_399L, "ble"))
        assertTrue(NearbyTrust.requiresOfferBeforeTransfer(841_399L, "nearby"))

        // Missing, size-mismatched, or hash-mismatched file-done must fail verification.
        val sha = "abc123def456"
        assertFalse(NearbyTrust.isVerifiedFileDone(null, null, 841_399L, sha))
        assertFalse(NearbyTrust.isVerifiedFileDone(841_399L, "", 841_399L, sha))
        assertFalse(NearbyTrust.isVerifiedFileDone(841_398L, sha, 841_399L, sha))
        assertFalse(NearbyTrust.isVerifiedFileDone(841_399L, "wronghash", 841_399L, sha))
        assertTrue(NearbyTrust.isVerifiedFileDone(841_399L, sha, 841_399L, sha))
    }
}
