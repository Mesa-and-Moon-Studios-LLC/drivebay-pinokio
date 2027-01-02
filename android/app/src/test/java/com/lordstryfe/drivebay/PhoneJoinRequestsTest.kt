package com.lordstryfe.drivebay

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Phone-to-phone join: the phone host keeps join requests until it approves or denies them (3.39.3). */
class PhoneJoinRequestsTest {
    private val dek = MesaVault.fromB64("BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc=")
    private val s25 = "phone-s25-host-000001"
    private val s23 = "phone-s23-joiner-0002"
    private val secret = "dbp_" + "cd".repeat(32)
    private lateinit var dir: MemoryPairs

    @Before fun setUp() {
        MesaSponsor.testDek = dek
        MesaSponsor.testSelfId = s25
        MesaSponsor.testPeerPublicKey = null
        MesaSponsor.testStore = null
        MesaSponsor.testNow = 1_000_000L
        MesaSponsor.appContext = null
        dir = MemoryPairs(mutableListOf())
    }

    @After fun tearDown() {
        MesaSponsor.testDek = null
        MesaSponsor.testSelfId = null
        MesaSponsor.testPeerPublicKey = null
        MesaSponsor.testStore = null
        MesaSponsor.testNow = null
        MesaSponsor.onNewHostRequest = null
        MesaSponsor.onHostRequestClosed = null
        for (row in MesaSponsor.localPending()) MesaSponsor.denyLocal(row.id)
    }

    private fun request(secret: String = this.secret, proof: String = MesaJoin.proof(dek, s25, s23, secret), extra: JSONObject.() -> Unit = {}) =
        JSONObject()
            .put("machineId", s23)
            .put("displayName", "SM-S918U1")
            .put("secret", secret)
            .put("proof", proof)
            .put("signature", "c2tpcA==")
            .apply(extra)

    private fun call(path: String, body: JSONObject) = PhoneLinkApi.handle("POST", path, mapOf(), body.toString().toByteArray(), "100.101.102.103", dir, {})!!
    private fun body(r: DavResponse) = JSONObject(r.body.toString(Charsets.UTF_8))
    private fun poll(id: String, secret: String = this.secret) = call("/api/link/poll", JSONObject().put("id", id).put("secret", secret))

    @Test fun phoneJoinIsStoredListedAndWaitingUntilApproved() {
        val notified = mutableListOf<String>()
        MesaSponsor.onNewHostRequest = { notified.add(it.name) }
        val asked = call("/api/link/request", request())
        assertEquals(200, asked.status)
        val id = body(asked).optString("id")
        assertTrue(id.isNotBlank())
        assertFalse(body(asked).optBoolean("granted"))
        assertEquals(listOf("SM-S918U1"), notified)

        val listed = MesaSponsor.localPendingJson()
        assertEquals(1, listed.length())
        assertEquals(id, listed.getJSONObject(0).optString("id"))
        assertEquals(s23, listed.getJSONObject(0).optString("fromId"))
        assertTrue(listed.getJSONObject(0).optBoolean("local"))

        // Polling before approval says "not approved yet", not "gone".
        val waiting = poll(id)
        assertEquals(409, waiting.status)
        assertEquals("This machine has not approved that request yet.", body(waiting).optString("error"))
        assertFalse(body(waiting).optBoolean("missing"))

        assertEquals(null, MesaSponsor.approveLocal(id, dir))
        assertEquals(0, MesaSponsor.localPendingJson().length())
        assertTrue(dir.snapshot().any { it.machineId == s23 && it.scope == "full" })

        // A wrong secret cannot collect the token.
        assertEquals(409, poll(id, "dbp_" + "00".repeat(32)).status)
        val collected = poll(id)
        assertEquals(200, collected.status)
        assertEquals("full", body(collected).optString("scope"))
        assertTrue(poll(id).let { it.status == 409 && body(it).optBoolean("missing") })
    }

    @Test fun denyRemovesTheRequestAndPollSaysDenied() {
        val id = body(call("/api/link/request", request())).optString("id")
        assertEquals(null, MesaSponsor.denyLocal(id))
        assertEquals(0, MesaSponsor.localPendingJson().length())
        val gone = poll(id)
        assertEquals(403, gone.status)
        assertTrue(body(gone).optBoolean("denied"))
        assertTrue(body(gone).optString("error").endsWith(" denied this request."))
        // A wrong secret does not learn the denial.
        assertTrue(body(poll(id, "dbp_" + "00".repeat(32))).optBoolean("missing"))
        // Denying twice is refused.
        assertTrue(MesaSponsor.denyLocal(id) != null)
        assertTrue(dir.snapshot().none { it.machineId == s23 })
        assertTrue(MesaSponsor.approveLocal(id, dir) != null)
    }

    @Test fun wrongJoinPasswordIsRefusedAndNotStored() {
        val bad = call("/api/link/request", request(proof = MesaJoin.proof(dek, s25, s23, "dbp_" + "ef".repeat(32))))
        assertEquals(403, bad.status)
        assertEquals(0, MesaSponsor.localPendingJson().length())
    }

    @Test fun wrongDeviceKeyIsRefusedWhenTheKeyIsKnown() {
        val gen = org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator()
        gen.init(org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters(java.security.SecureRandom()))
        val kp = gen.generateKeyPair()
        val enc = java.util.Base64.getEncoder()
        val keys = MachineKeys.Pair(
            publicKey = enc.encodeToString(byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00) + (kp.public as org.bouncycastle.crypto.params.Ed25519PublicKeyParameters).encoded),
            privateKey = enc.encodeToString(byteArrayOf(0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20) + (kp.private as org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters).encoded),
        )
        MesaSponsor.testPeerPublicKey = keys.publicKey
        val bad = call("/api/link/request", request())
        assertEquals(403, bad.status)
        assertEquals(0, MesaSponsor.localPendingJson().length())
        val good = call("/api/link/request", request { put("signature", MesaJoin.signature(keys.privateKey, s25, s23, secret)) })
        assertEquals(200, good.status)
        assertEquals(1, MesaSponsor.localPendingJson().length())
    }

    @Test fun storedRequestsSurviveARestartAndExpireAfterTenMinutes() {
        val id = body(call("/api/link/request", request())).optString("id")
        val saved = MesaSponsor.testStore
        assertTrue(saved!!.contains(id))
        // Simulate the phone share restarting: memory is gone, storage is not.
        MesaSponsor.forgetLoadedForTest()
        assertEquals(id, MesaSponsor.localPendingJson().getJSONObject(0).optString("id"))
        assertEquals(409, poll(id).status)
        assertFalse(body(poll(id)).optBoolean("missing"))
        MesaSponsor.testNow = 1_000_000L + MesaSponsor.PENDING_TTL_MS
        assertEquals(0, MesaSponsor.localPendingJson().length())
        assertTrue(body(poll(id)).optBoolean("missing"))
    }

    @Test fun newerRequestFromTheSamePhoneReplacesTheOlderOne() {
        val first = body(call("/api/link/request", request())).optString("id")
        val secondSecret = "dbp_" + "12".repeat(32)
        val second = body(call("/api/link/request", request(secret = secondSecret))).optString("id")
        assertTrue(first != second)
        val listed = MesaSponsor.localPendingJson()
        assertEquals(1, listed.length())
        assertEquals(second, listed.getJSONObject(0).optString("id"))
        assertTrue(body(poll(first)).optBoolean("missing"))
    }

    @Test fun alreadyTrustedJoinerIsStillGrantedAtOnce() {
        dir.save(listOf(PhonePair("x", "S23", "x", null, 0, 0, scope = "full", machineId = s23)))
        val asked = body(call("/api/link/request", request()))
        assertTrue(asked.optBoolean("granted"))
        assertEquals(200, poll(asked.optString("id")).status)
        assertEquals(0, MesaSponsor.localPendingJson().length())
    }

    @Test fun notificationTextAndButtonOrder() {
        assertEquals("SM-S918U1 is trying to join your network.", JoinRequestNotifier.message("SM-S918U1"))
        assertEquals("A device is trying to join your network.", JoinRequestNotifier.message(""))
        assertEquals(listOf("Deny", "Approve", "Review"), JoinRequestNotifier.ACTION_ORDER)
    }

    @Test fun deniedRequestSurvivesRestartAndExpiresAfterTenMinutes() {
        val id = body(call("/api/link/request", request())).optString("id")
        assertEquals(null, MesaSponsor.denyLocal(id))
        MesaSponsor.forgetLoadedForTest()
        assertEquals(403, poll(id).status)
        assertTrue(body(poll(id)).optBoolean("denied"))
        assertEquals(0, MesaSponsor.localPendingJson().length())
        MesaSponsor.testNow = 1_000_000L + MesaSponsor.PENDING_TTL_MS
        val gone = poll(id)
        assertEquals(409, gone.status)
        assertTrue(body(gone).optBoolean("missing"))
    }

    @Test fun deniedRequestCannotBeApprovedAfterwards() {
        val id = body(call("/api/link/request", request())).optString("id")
        assertEquals(null, MesaSponsor.denyLocal(id))
        assertTrue(MesaSponsor.approveLocal(id, dir) != null)
        assertTrue(dir.snapshot().none { it.machineId == s23 })
        assertEquals(403, poll(id).status)
    }

    @Test fun joinerCanAskAgainAfterADenialAndGetsANewWaitingRequest() {
        val first = body(call("/api/link/request", request())).optString("id")
        assertEquals(null, MesaSponsor.denyLocal(first))
        val secondSecret = "dbp_" + "34".repeat(32)
        val again = body(call("/api/link/request", request(secret = secondSecret)))
        assertFalse(again.optBoolean("granted"))
        val second = again.optString("id")
        assertTrue(first != second)
        assertEquals(1, MesaSponsor.localPendingJson().length())
        assertEquals(second, MesaSponsor.localPendingJson().getJSONObject(0).optString("id"))
        assertEquals(403, poll(first).status)
    }

    @Test fun approveFromNotificationPathSetsTokenThatPollCollects() {
        // The notification Approve action calls MesaSponsor.approveLocal(id), same as My devices.
        // On a phone the attached app context saves the pair; in JVM tests the pair directory is passed in.
        val notified = mutableListOf<String>()
        val closed = mutableListOf<String>()
        MesaSponsor.onNewHostRequest = { notified.add(it.id) }
        MesaSponsor.onHostRequestClosed = { closed.add(it) }
        val id = body(call("/api/link/request", request())).optString("id")
        assertEquals(listOf(id), notified)
        assertEquals(null, MesaSponsor.approveLocal(id, dir))
        assertEquals(listOf(id), closed)
        val stored = MesaSponsor.localRequest(id)
        assertTrue(stored != null && stored.approved && stored.token.isNotBlank())
        assertEquals(0, MesaSponsor.localPendingJson().length())
        val collected = poll(id)
        assertEquals(200, collected.status)
        assertEquals(stored!!.token, body(collected).optString("token"))
        assertEquals("full", body(collected).optString("scope"))
        assertTrue(dir.snapshot().any { it.machineId == s23 && it.scope == "full" })
    }

    @Test fun joinerStopsPollingOnDeniedOrMissing() {
        assertEquals("SM-S918U1 denied this request.", MesaJoinUi.pollStopMessage(403, """{"error":"SM-S918U1 denied this request.","denied":true}""", "SM-S918U1"))
        assertEquals("SM-S918U1 denied this request.", MesaJoinUi.pollStopMessage(403, """{"denied":true}""", "SM-S918U1"))
        assertEquals(MesaJoinUi.EXPIRED_MESSAGE, MesaJoinUi.pollStopMessage(409, """{"error":"That approval request is gone.","missing":true}""", "SM-S918U1"))
        assertEquals(null, MesaJoinUi.pollStopMessage(409, """{"error":"This machine has not approved that request yet."}""", "SM-S918U1"))
        assertEquals(null, MesaJoinUi.pollStopMessage(403, """{"error":"Pairing is only accepted from Tailscale, LAN, or this machine."}""", "SM-S918U1"))
        assertEquals(null, MesaJoinUi.pollStopMessage(200, """{"token":"db_x","scope":"full"}""", "SM-S918U1"))
        assertEquals(null, MesaJoinUi.pollStopMessage(0, "", "SM-S918U1"))
    }

    private class MemoryPairs(private var items: MutableList<PhonePair>) : PhonePairDirectory {
        override fun snapshot(): List<PhonePair> = items.toList()
        override fun save(pairs: List<PhonePair>) {
            items = pairs.toMutableList()
        }
    }
}
