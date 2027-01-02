package com.lordstryfe.drivebay.nearby

import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Base64

class NearbyCoreTest {
    private data class KeyPair(val pub: String, val priv: String)

    private fun newKey(): KeyPair {
        val g = Ed25519KeyPairGenerator()
        g.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val kp = g.generateKeyPair()
        val pub = (kp.public as Ed25519PublicKeyParameters).encoded
        val seed = (kp.private as Ed25519PrivateKeyParameters).encoded
        val spki = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)
        val pkcs8 = byteArrayOf(0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20)
        return KeyPair(
            Base64.getEncoder().encodeToString(spki + pub),
            Base64.getEncoder().encodeToString(pkcs8 + seed),
        )
    }

    private class FakeStore(
        val id: String,
        val name: String,
        val kp: KeyPair,
    ) : NearbyStore {
        val joined = mutableSetOf<String>()
        val inboundScopes = mutableMapOf<String, String>()
        val nearbyPubs = mutableMapOf<String, String>()
        var devicesCacheJson: String = ""

        override fun selfId() = id
        override fun selfName() = name
        override fun selfPublicKey() = kp.pub
        override fun privateKey() = kp.priv
        override fun isJoined(peerId: String) = peerId in joined
        override fun trustedInbound(peerId: String) = NearbyTrust.isTrustedInboundScope(inboundScopes[peerId])
        override fun knownPublicKey(peerId: String): String? =
            nearbyPubs[peerId]?.takeIf { it.isNotBlank() }
                ?: NearbyTrust.extractPublicKeyFromDevicesCache(devicesCacheJson, peerId)
    }

    /** Queued in-memory BLE wire between two [NearbyCore] instances, so tests can control delivery order. */
    private class Wire(
        val aCore: NearbyCore,
        val bCore: NearbyCore,
        aKey: String,
        bKey: String,
        val mtu: Int = 185,
    ) {
        val aToB = ArrayDeque<ByteArray>()
        val bToA = ArrayDeque<ByteArray>()
        var closed = false

        val aLink = object : NearbyEngine.Link {
            override val key = aKey
            override val maxFrame = mtu
            override fun send(kind: Int, bytes: ByteArray) { if (!closed) aToB.addLast(bytes) }
            override fun close() { closed = true }
        }
        val bLink = object : NearbyEngine.Link {
            override val key = bKey
            override val maxFrame = mtu
            override fun send(kind: Int, bytes: ByteArray) { if (!closed) bToA.addLast(bytes) }
            override fun close() { closed = true }
        }

        fun openBoth() {
            aCore.onLinkOpen(aLink)
            bCore.onLinkOpen(bLink)
        }

        fun drainOneRound(): Boolean {
            var moved = false
            while (aToB.isNotEmpty()) {
                val f = aToB.removeFirst()
                if (!closed) bCore.onLinkBytes(bLink.key, f)
                moved = true
            }
            while (bToA.isNotEmpty()) {
                val f = bToA.removeFirst()
                if (!closed) aCore.onLinkBytes(aLink.key, f)
                moved = true
            }
            return moved
        }
    }

    private fun drainAll(vararg wires: Wire) {
        repeat(20) {
            var any = false
            for (w in wires) if (w.drainOneRound()) any = true
            if (!any) return
        }
    }

    private fun cacheJson(vararg entries: Pair<String, String>): String {
        val arr = JSONArray()
        for ((id, pub) in entries) {
            arr.put(JSONObject().put("machineId", id).put("publicKey", pub))
        }
        return JSONObject().put("machines", arr).toString()
    }

    @Test fun dualScanAndAdvertiseConvergesAndAuthenticatesBothPhones() {
        val s25Key = newKey()
        val s23Key = newKey()
        val s25Store = FakeStore("m-a-s25", "SM-S938U1", s25Key).apply {
            joined += "m-b-s23"
            devicesCacheJson = cacheJson("m-b-s23" to s23Key.pub)
        }
        val s23Store = FakeStore("m-b-s23", "SM-S918U1", s23Key).apply {
            joined += "m-a-s25"
            devicesCacheJson = cacheJson("m-a-s25" to s25Key.pub)
        }
        val s25 = NearbyCore(s25Store, log = {})
        val s23 = NearbyCore(s23Store, log = {})

        // Both phones scan and advertise simultaneously -> two BLE links open:
        // Link 1: s25 is central (c:s23), s23 is peripheral (p:s25)  [canonical since m-a-s25 < m-b-s23]
        // Link 2: s25 is peripheral (p:s23), s23 is central (c:s25)  [non-canonical]
        val link1 = Wire(s25, s23, "c:s23", "p:s25")
        val link2 = Wire(s25, s23, "p:s23", "c:s25")
        link1.openBoth()
        link2.openBoth()

        // Adversarial arrival order: s25 receives hello on link1 first (central),
        // while s23 receives hello on link2 first (central) — this is what hung 3.40.3!
        while (link1.bToA.isNotEmpty()) s25.onLinkBytes(link1.aLink.key, link1.bToA.removeFirst())
        while (link2.aToB.isNotEmpty()) s23.onLinkBytes(link2.bLink.key, link2.aToB.removeFirst())

        // Now deliver the remaining hellos + auths on both links.
        drainAll(link1, link2)

        assertFalse("canonical link1 must stay open", link1.closed)
        assertTrue("non-canonical link2 must be closed", link2.closed)

        val s25Peers = s25.peers()
        val s23Peers = s23.peers()
        assertEquals(1, s25Peers.size)
        assertEquals(1, s23Peers.size)
        assertTrue("S25 must be authenticated", s25Peers[0].authenticated)
        assertTrue("S23 must be authenticated", s23Peers[0].authenticated)
        assertEquals("", s25Peers[0].status)
        assertEquals("", s23Peers[0].status)
    }

    @Test fun networkJoinWithInboundAdminOrFullGrantAuthenticatesImmediately() {
        val s25Key = newKey()
        val s23Key = newKey()
        val s25Store = FakeStore("phone-a", "SM-S938U1", s25Key).apply {
            joined += "phone-b"
            devicesCacheJson = cacheJson("phone-b" to s23Key.pub)
        }
        val s23Store = FakeStore("phone-b", "SM-S918U1", s23Key).apply {
            // Only inbound trust (e.g., approved via PC or PhoneShareStore) with admin scope
            inboundScopes["phone-a"] = "admin"
            devicesCacheJson = cacheJson("phone-a" to s25Key.pub)
        }
        val s25 = NearbyCore(s25Store, log = {})
        val s23 = NearbyCore(s23Store, log = {})
        val wire = Wire(s25, s23, "c:b", "p:a")
        wire.openBoth()
        drainAll(wire)

        assertTrue(s25.peers()[0].authenticated)
        assertTrue(s23.peers()[0].authenticated)
    }

    @Test fun oneSidedTrustReportsReasonThenRecoversWhenTrustChanges() {
        val s25Key = newKey()
        val s23Key = newKey()
        val s25Store = FakeStore("phone-a", "SM-S938U1", s25Key).apply {
            joined += "phone-b"
            devicesCacheJson = cacheJson("phone-b" to s23Key.pub)
        }
        val s23Store = FakeStore("phone-b", "SM-S918U1", s23Key).apply {
            // S23 forgot S25, so it knows the account key but does not trust S25 yet.
            devicesCacheJson = cacheJson("phone-a" to s25Key.pub)
        }
        val s25 = NearbyCore(s25Store, log = {})
        val s23 = NearbyCore(s23Store, log = {})
        val wire = Wire(s25, s23, "c:b", "p:a")
        wire.openBoth()
        drainAll(wire)

        val p25 = s25.peers()[0]
        assertFalse(p25.authenticated)
        assertTrue(p25.peerRefused)
        assertEquals("Refused: not trusted", p25.status)
        assertEquals(
            "SM-S918U1 doesn't trust this phone yet. Tap Join to ask again.",
            NearbyTrust.rowText(p25.name, "Android", p25.authenticated, p25.joined, p25.peerRefused),
        )

        // Now S23 trusts S25 again and trustChanged() fires.
        s23Store.inboundScopes["phone-a"] = "full"
        s23.trustChanged()
        drainAll(wire)

        assertTrue(s25.peers()[0].authenticated)
        assertTrue(s23.peers()[0].authenticated)
    }

    @Test fun missingPublicKeyExplainsWhyOnBothPhones() {
        val s25Key = newKey()
        val s23Key = newKey()
        val s25Store = FakeStore("phone-a", "SM-S938U1", s25Key).apply {
            joined += "phone-b"
            devicesCacheJson = cacheJson("phone-b" to s23Key.pub)
        }
        val s23Store = FakeStore("phone-b", "SM-S918U1", s23Key) // empty cache, no key for phone-a
        val s25 = NearbyCore(s25Store, log = {})
        val s23 = NearbyCore(s23Store, log = {})
        val wire = Wire(s25, s23, "c:b", "p:a")
        wire.openBoth()
        drainAll(wire)

        assertFalse(s25.peers()[0].authenticated)
        assertEquals("Refused: unknown key", s25.peers()[0].status)
        assertEquals("Waiting: no key saved for SM-S938U1", s23.peers()[0].status)
    }

    @Test fun encryptedDevicesCacheRowFallsBackToDecrypt() {
        val encRow = JSONObject().put("envelopeVersion", 2).put("ciphertext", "abc")
        val cache = JSONObject().put("machines", JSONArray().put(encRow)).toString()
        val key = NearbyTrust.extractPublicKeyFromDevicesCache(cache, "m-1") {
            JSONObject().put("machineId", "m-1").put("publicKey", "PUBKEY123")
        }
        assertEquals("PUBKEY123", key)
    }

    @Test fun nearbyLogKeepsLastHundredLines() {
        NearbyLog.clear()
        for (i in 1..120) NearbyLog.add("line-$i")
        val lines = NearbyLog.lines()
        assertEquals(NearbyLog.MAX_LINES, lines.size)
        assertTrue(lines.first().endsWith("line-21"))
        assertTrue(lines.last().endsWith("line-120"))
        assertNotNull(NearbyLog.dump())
    }
}
