package com.lordstryfe.drivebay

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneJoinUiTest {
    @Test fun hasOpenGrantAcceptsPhoneFullAndReciprocalGrants() {
        val token = "db_" + "12".repeat(32)
        assertTrue(MesaJoinUi.hasOpenGrant(token, "full"))
        assertTrue(MesaJoinUi.hasOpenGrant(token, "user"))
        assertTrue(MesaJoinUi.hasOpenGrant(token, ""))
        assertTrue(MesaJoinUi.hasOpenGrant(token, null))
        assertFalse(MesaJoinUi.hasOpenGrant(token, "shares"))
        assertFalse(MesaJoinUi.hasOpenGrant("", "full"))
        assertFalse(MesaJoinUi.hasOpenGrant(null, "full"))
    }

    @Test fun needsApprovalWaitOnlyWhenNotAlreadyGranted() {
        assertFalse(MesaJoinUi.needsApprovalWait(JSONObject().put("id", "req-1").put("join", true).put("granted", true)))
        assertTrue(MesaJoinUi.needsApprovalWait(JSONObject().put("id", "req-1").put("join", true).put("granted", false)))
        assertTrue(MesaJoinUi.needsApprovalWait(JSONObject().put("id", "req-1").put("join", true)))
        assertTrue(MesaJoinUi.needsApprovalWait(null))
    }

    @Test fun accessPairsPartitionListedAndUnlistedDevices() {
        val p1 = PhonePair("id-1", "SM-S938U1", "h1", null, 0, 0, scope = "full", machineId = "phone-s25")
        val p2 = PhonePair("id-2", "Old Laptop", "h2", null, 0, 0, scope = "shares", machineId = "")
        val p3 = PhonePair("id-3", "Removed Phone", "h3", null, 0, 0, scope = "full", machineId = "phone-old")
        val all = listOf(p1, p2, p3)
        val listed = setOf("phone-s25", "desktop-1")

        assertEquals(listOf(p1), MesaJoinUi.pairsForMachine(all, "phone-s25"))
        assertTrue(MesaJoinUi.pairsForMachine(all, "desktop-1").isEmpty())
        assertTrue(MesaJoinUi.pairsForMachine(all, "").isEmpty())
        assertEquals(listOf(p2, p3), MesaJoinUi.unlistedAccessPairs(all, listed))
    }

    @Test fun forgetSignatureVerifiesValidAndRejectsTampered() {
        val keys = generateEd25519()
        val issuedAt = "2026-12-27T11:40:00Z"
        val sig = MesaJoin.forgetSignature(keys.privateKey, "phone-s25", "phone-s23", issuedAt)
        assertTrue(MesaJoin.verifyForgetSignature(keys.publicKey, "phone-s25", "phone-s23", issuedAt, sig))
        assertFalse(MesaJoin.verifyForgetSignature(keys.publicKey, "phone-s25", "phone-other", issuedAt, sig))
        assertFalse(MesaJoin.verifyForgetSignature(keys.publicKey, "phone-s25", "phone-s23", "2026-12-27T11:41:00Z", sig))
        val otherKeys = generateEd25519()
        assertFalse(MesaJoin.verifyForgetSignature(otherKeys.publicKey, "phone-s25", "phone-s23", issuedAt, sig))
    }

    private fun generateEd25519(): MachineKeys.Pair {
        val gen = org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator()
        gen.init(org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters(java.security.SecureRandom()))
        val kp = gen.generateKeyPair()
        val enc = java.util.Base64.getEncoder()
        return MachineKeys.Pair(
            publicKey = enc.encodeToString(byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00) + (kp.public as org.bouncycastle.crypto.params.Ed25519PublicKeyParameters).encoded),
            privateKey = enc.encodeToString(byteArrayOf(0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20) + (kp.private as org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters).encoded),
        )
    }
}
