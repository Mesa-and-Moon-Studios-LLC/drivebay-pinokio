package com.lordstryfe.drivebay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneLinkApiTest {
    private val token = "db_" + "ab".repeat(32)
    private val hash = PhoneShareAuth.hash(token)

    @Test fun forgetWithBearerTokenDropsThePair() {
        val dir = MemoryPairs(mutableListOf(PhonePair(hash, "Mac Mini", hash, null, 0, 0, scope = "full", machineId = "mac-1")))
        var forgotten = ""
        val response = PhoneLinkApi.handle(
            "POST",
            "/api/link/forget",
            mapOf("authorization" to "Bearer $token"),
            ByteArray(0),
            "100.64.0.2",
            dir,
            { forgotten = it },
        )!!
        assertEquals(200, response.status)
        assertTrue(dir.snapshot().isEmpty())
        assertEquals("mac-1", forgotten)
    }

    @Test fun forgetFromThePublicInternetIsRejected() {
        val dir = MemoryPairs(mutableListOf(PhonePair(hash, "Mac Mini", hash, null, 0, 0, scope = "full", machineId = "mac-1")))
        val response = PhoneLinkApi.handle("POST", "/api/link/forget", mapOf("authorization" to "Bearer $token"), ByteArray(0), "8.8.8.8", dir, {})!!
        assertEquals(403, response.status)
        assertEquals(1, dir.snapshot().size)
    }

    @Test fun unknownLinkMethodsAreIgnored() {
        assertNull(PhoneLinkApi.handle("GET", "/api/link/forget", emptyMap(), ByteArray(0), "10.0.0.2", null, {}))
        val reciprocal = PhoneLinkApi.handle("POST", "/api/link/reciprocal", emptyMap(), ByteArray(0), "10.0.0.2", null, {})
        assertEquals(403, reciprocal!!.status)
    }

    @Test fun alreadyTrustedJoinIsAutoGrantedAndPollReturnsAToken() {
        val dek = MesaVault.fromB64("BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc=")
        val selfId = "phone-1978c6ebc8c04036"
        val fromId = "pc-joining-00000004"
        val secret = "dbp_" + "ab".repeat(32)
        MesaSponsor.testDek = dek
        MesaSponsor.testSelfId = selfId
        val dir = MemoryPairs(mutableListOf(PhonePair(token, "PC", hash, null, 0, 0, scope = "full", machineId = fromId)))
        val proof = MesaJoin.proof(dek, selfId, fromId, secret)
        val payload = org.json.JSONObject()
            .put("machineId", fromId)
            .put("displayName", "DESKTOP-7OPHOTR")
            .put("secret", secret)
            .put("proof", proof)
            .put("signature", "c2tpcA==")
        val asked = PhoneLinkApi.handle(
            "POST",
            "/api/link/request",
            mapOf(),
            payload.toString().toByteArray(),
            "192.168.0.10",
            dir,
            {},
        )!!
        assertEquals(200, asked.status)
        val askedBody = org.json.JSONObject(asked.body.toString(Charsets.UTF_8))
        assertEquals(true, askedBody.optBoolean("granted"))
        val polled = PhoneLinkApi.handle(
            "POST",
            "/api/link/poll",
            mapOf(),
            org.json.JSONObject().put("id", askedBody.optString("id")).put("secret", secret).toString().toByteArray(),
            "192.168.0.10",
            dir,
            {},
        )!!
        assertEquals(200, polled.status)
        val pollBody = org.json.JSONObject(polled.body.toString(Charsets.UTF_8))
        assertEquals("full", pollBody.optString("scope"))
        assertTrue(pollBody.optString("token").startsWith("db_"))
        MesaSponsor.testDek = null
        MesaSponsor.testSelfId = null
    }

    @Test fun reciprocalOfferRecordsFullGrantForTrustedPeer() {
        val dir = MemoryPairs(mutableListOf(PhonePair(hash, "SM-S918U1", hash, null, 0, 0, scope = "full", machineId = "phone-s23")))
        val offerToken = "db_" + "cd".repeat(32)
        var savedPeer = ""
        var savedToken = ""
        val payload = org.json.JSONObject()
            .put("offer", org.json.JSONObject().put("peerId", "phone-s23").put("accessToken", offerToken))
            .put("token", token)
        val ok = PhoneLinkApi.handle(
            "POST",
            "/api/link/reciprocal",
            mapOf("authorization" to "Bearer $token"),
            payload.toString().toByteArray(),
            "192.168.0.15",
            dir,
            {},
            onReciprocal = { id, tok -> savedPeer = id; savedToken = tok },
        )!!
        assertEquals(200, ok.status)
        assertEquals("phone-s23", savedPeer)
        assertEquals(offerToken, savedToken)

        val mismatch = org.json.JSONObject()
            .put("offer", org.json.JSONObject().put("peerId", "phone-other").put("accessToken", offerToken))
        val bad = PhoneLinkApi.handle(
            "POST",
            "/api/link/reciprocal",
            mapOf("authorization" to "Bearer $token"),
            mismatch.toString().toByteArray(),
            "192.168.0.15",
            dir,
            {},
        )!!
        assertEquals(403, bad.status)
    }

    @Test fun forgetWithOutboundLinkTokenDropsLinkEvenWithoutInboundPair() {
        val dir = MemoryPairs(mutableListOf())
        val outbound = "db_" + "ef".repeat(32)
        var forgotten = ""
        val payload = org.json.JSONObject().put("fromId", "phone-s25").put("peerId", "phone-s23").put("token", outbound)
        val response = PhoneLinkApi.handle(
            "POST",
            "/api/link/forget",
            mapOf("authorization" to "Bearer $outbound"),
            payload.toString().toByteArray(),
            "192.168.0.20",
            dir,
            { forgotten = it },
            lookupLinkToken = { id -> if (id == "phone-s25") outbound else null },
        )!!
        assertEquals(200, response.status)
        assertEquals("phone-s25", forgotten)
    }

    @Test fun forgetWithDeviceSignatureDropsPairAndTriggersApprovalOnNextJoin() {
        val dek = MesaVault.fromB64("BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc=")
        val selfId = "phone-s23"
        val peerId = "phone-s25"
        val peerKeys = generateEd25519()
        MesaSponsor.testDek = dek
        MesaSponsor.testSelfId = selfId
        MesaSponsor.testPeerPublicKey = null
        MesaSponsor.testStore = "[]"
        MesaSponsor.forgetLoadedForTest()

        val dir = MemoryPairs(mutableListOf(PhonePair(hash, "SM-S938U1", hash, null, 0, 0, scope = "full", machineId = peerId)))
        var forgotten = ""
        val issuedAt = "2026-12-27T11:45:00Z"
        val sig = MesaJoin.forgetSignature(peerKeys.privateKey, peerId, selfId, issuedAt)
        val forgetBody = org.json.JSONObject()
            .put("fromId", peerId)
            .put("peerId", selfId)
            .put("issuedAt", issuedAt)
            .put("signature", sig)
        val forgot = PhoneLinkApi.handle(
            "POST",
            "/api/link/forget",
            emptyMap(),
            forgetBody.toString().toByteArray(),
            "192.168.0.20",
            dir,
            { forgotten = it },
            lookupPublicKey = { id -> if (id == peerId) peerKeys.publicKey else null },
            selfIdProvider = { selfId },
        )!!
        assertEquals(200, forgot.status)
        assertEquals(peerId, forgotten)
        assertTrue(dir.snapshot().isEmpty())

        // After forget, the next join request must require approval (granted: false).
        val secret = "dbp_" + "99".repeat(32)
        val joinReq = org.json.JSONObject()
            .put("machineId", peerId)
            .put("displayName", "SM-S938U1")
            .put("secret", secret)
            .put("proof", MesaJoin.proof(dek, selfId, peerId, secret))
            .put("signature", MesaJoin.signature(peerKeys.privateKey, selfId, peerId, secret))
        val asked = PhoneLinkApi.handle(
            "POST",
            "/api/link/request",
            emptyMap(),
            joinReq.toString().toByteArray(),
            "192.168.0.20",
            dir,
            {},
        )!!
        assertEquals(200, asked.status)
        val askedBody = org.json.JSONObject(asked.body.toString(Charsets.UTF_8))
        assertEquals(false, askedBody.optBoolean("granted"))

        MesaSponsor.clearPendingForMachine(peerId)
        assertTrue(MesaSponsor.localPending().isEmpty())
        MesaSponsor.testDek = null
        MesaSponsor.testSelfId = null
        MesaSponsor.testStore = null
        MesaSponsor.forgetLoadedForTest()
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

    private class MemoryPairs(private var items: MutableList<PhonePair>) : PhonePairDirectory {
        override fun snapshot(): List<PhonePair> = items.toList()
        override fun save(pairs: List<PhonePair>) {
            items = pairs.toMutableList()
        }
    }
}
