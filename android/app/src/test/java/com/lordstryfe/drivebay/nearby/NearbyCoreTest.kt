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

    @Test fun staleKeptSessionWithRotatingMacIsReplacedAndBothAuthenticate() {
        // Exact failure from the 3.40.4 real-phone logs:
        // S25 (phone-19 < phone-d0) holds a stale canonical central session c:44:FB:8E:74:3A:F3,
        // while S23 (phone-d0) reconnects with rotating BLE MACs.
        val s25Key = newKey()
        val s23Key = newKey()
        val s25Store = FakeStore("phone-19", "SM-S938U1", s25Key).apply {
            joined += "phone-d0"
            inboundScopes["phone-d0"] = "full"
            devicesCacheJson = cacheJson("phone-d0" to s23Key.pub)
        }
        val s23Store = FakeStore("phone-d0", "SM-S918U1", s23Key).apply {
            joined += "phone-19"
            inboundScopes["phone-19"] = "full"
            devicesCacheJson = cacheJson("phone-19" to s25Key.pub)
        }
        var clock = 1_000_000L
        val connectedLinks = mutableSetOf("c:44:FB:8E:74:3A:F3", "p:old-s25", "c:5A:AB:F0:5C:AD:55", "p:7B:41:93:D6:98:24")
        val s25Logs = mutableListOf<String>()
        val s25 = NearbyCore(s25Store, log = { s25Logs += it }, now = { clock }, isLinkConnected = { it in connectedLinks })
        val s23 = NearbyCore(s23Store, log = {}, now = { clock }, isLinkConnected = { it in connectedLinks })

        // 1. Old session opens and exchanges hello, then goes silently dead (no frames for 8 s).
        val staleWire = Wire(s25, s23, "c:44:FB:8E:74:3A:F3", "p:old-s25")
        staleWire.openBoth()
        // Deliver S23's hello to S25 so S25 registers peer phone-d0 on c:44:FB:8E:74:3A:F3, then drop the wire silently!
        while (staleWire.bToA.isNotEmpty()) s25.onLinkBytes(staleWire.aLink.key, staleWire.bToA.removeFirst())
        // S23's old session closed long ago
        s23.onLinkClosed("p:old-s25")

        // Advance time past STALE_MS (7000ms) with no traffic on c:44:FB:8E:74:3A:F3.
        clock += NearbyTrust.STALE_MS + 1000L

        // 2. S23 reconnects with a brand-new rotated MAC (new link: S25 is c:5A:AB..., S23 is p:7B:41...).
        val freshWire = Wire(s25, s23, "c:5A:AB:F0:5C:AD:55", "p:7B:41:93:D6:98:24")
        freshWire.openBoth()
        drainAll(freshWire)

        assertTrue("stale session must be closed", staleWire.closed)
        assertFalse("fresh session must stay open", freshWire.closed)
        assertTrue("log should note stale-existing replacement", s25Logs.any { it.contains("dup-replace reason=stale-existing") })
        assertEquals(1, s25.peers().size)
        assertEquals(1, s23.peers().size)
        assertTrue("S25 must reach authenticated", s25.peers()[0].authenticated)
        assertTrue("S23 must reach authenticated", s23.peers()[0].authenticated)
    }

    @Test fun heartbeatKeepsLiveSessionAliveAndEvictsSilentOrDisconnectedSession() {
        val s25Key = newKey()
        val s23Key = newKey()
        val s25Store = FakeStore("phone-19", "SM-S938U1", s25Key).apply {
            joined += "phone-d0"
            devicesCacheJson = cacheJson("phone-d0" to s23Key.pub)
        }
        val s23Store = FakeStore("phone-d0", "SM-S918U1", s23Key).apply {
            joined += "phone-19"
            devicesCacheJson = cacheJson("phone-19" to s25Key.pub)
        }
        var clock = 2_000_000L
        var s25Conn = true
        val logs = mutableListOf<String>()
        val s25 = NearbyCore(s25Store, log = { logs += it }, now = { clock }, isLinkConnected = { s25Conn })
        val s23 = NearbyCore(s23Store, log = {}, now = { clock })
        val wire = Wire(s25, s23, "c:live", "p:live")
        wire.openBoth()
        drainAll(wire)
        assertTrue(s25.peers()[0].authenticated)

        // Advance 3 s -> heartbeat ping/pong keeps session alive.
        clock += NearbyTrust.HEARTBEAT_MS
        s25.heartbeatAndSweep()
        drainAll(wire)
        assertEquals(1, s25.peers().size)
        assertTrue(logs.any { it.contains("ping-out") })
        assertTrue(logs.any { it.contains("pong-in") })

        // Advance another 8 s with no pong delivered -> sweep evicts stale session.
        clock += NearbyTrust.STALE_MS + 1000L
        s25.heartbeatAndSweep()
        assertTrue(wire.closed)
        assertEquals(0, s25.peers().size)
        assertTrue(logs.any { it.contains("stale-evict") })

        // Also test GATT disconnect flag eviction even before STALE_MS.
        s25Conn = true
        val wire2 = Wire(s25, s23, "c:live2", "p:live2")
        wire2.openBoth()
        drainAll(wire2)
        assertEquals(1, s25.peers().size)
        s25Conn = false
        s25.heartbeatAndSweep()
        assertEquals(0, s25.peers().size)
    }

    @Test fun liveAuthenticatedSessionIsKeptOverNewDuplicateLink() {
        val s25Key = newKey()
        val s23Key = newKey()
        val s25Store = FakeStore("phone-19", "SM-S938U1", s25Key).apply {
            joined += "phone-d0"
            devicesCacheJson = cacheJson("phone-d0" to s23Key.pub)
        }
        val s23Store = FakeStore("phone-d0", "SM-S918U1", s23Key).apply {
            joined += "phone-19"
            devicesCacheJson = cacheJson("phone-19" to s25Key.pub)
        }
        val clock = 3_000_000L
        val logs = mutableListOf<String>()
        val s25 = NearbyCore(s25Store, log = { logs += it }, now = { clock })
        val s23 = NearbyCore(s23Store, log = { logs += it }, now = { clock })

        // Non-canonical link becomes authenticated first.
        val first = Wire(s25, s23, "p:first", "c:first")
        first.openBoth()
        drainAll(first)
        assertTrue(s25.peers()[0].authenticated)

        // A second link arrives while the first is live and authenticated -> keep the authenticated one!
        val second = Wire(s25, s23, "c:second", "p:second")
        second.openBoth()
        drainAll(second)
        assertFalse(first.closed)
        assertTrue(second.closed)
        assertTrue(logs.any { it.contains("dup-drop reason=existing-authenticated") })
    }

    @Test fun rotatingMacsConvergeOnSingleSharedLinkAndNoRedialWhileAuthenticated() {
        val s25Key = newKey()
        val s23Key = newKey()
        val s25Store = FakeStore("phone-19-s25-full-id", "SM-S938U1", s25Key).apply {
            joined += "phone-d0-s23-full-id"
            inboundScopes["phone-d0-s23-full-id"] = "full"
            devicesCacheJson = cacheJson("phone-d0-s23-full-id" to s23Key.pub)
        }
        val s23Store = FakeStore("phone-d0-s23-full-id", "SM-S918U1", s23Key).apply {
            joined += "phone-19-s25-full-id"
            inboundScopes["phone-19-s25-full-id"] = "full"
            devicesCacheJson = cacheJson("phone-19-s25-full-id" to s25Key.pub)
        }
        var clock = 4_000_000L
        val s25Logs = mutableListOf<String>()
        val s23Logs = mutableListOf<String>()
        val s25 = NearbyCore(s25Store, log = { s25Logs += it }, now = { clock })
        val s23 = NearbyCore(s23Store, log = { s23Logs += it }, now = { clock })

        val s23AdvPrefix = NearbyTrust.parseAdvertisedIdPrefix(NearbyTrust.idPrefixForAdvertise(s23Store.id))
        val s25AdvPrefix = NearbyTrust.parseAdvertisedIdPrefix(NearbyTrust.idPrefixForAdvertise(s25Store.id))

        // Before connecting: only smaller ID (S25) dials; larger ID (S23) does not dial.
        assertTrue(NearbyTrust.shouldDialAsCentral(s25Store.id, s23AdvPrefix, s25.hasLiveSessionForPrefix(s23AdvPrefix)))
        assertFalse(NearbyTrust.shouldDialAsCentral(s23Store.id, s25AdvPrefix, s23.hasLiveSessionForPrefix(s25AdvPrefix)))

        // Single canonical link opens: S25 is central, S23 is peripheral.
        val shared = Wire(s25, s23, "c:7F:6F:63:43:80:51", "p:7D:38:3B:60:78:9C")
        shared.openBoth()
        drainAll(shared)

        // Both sides must be mutually authenticated on this single link.
        assertEquals(1, s25.sessions.size)
        assertEquals(1, s23.sessions.size)
        val s25Sess = s25.sessionForPeer(s23Store.id)!!
        val s23Sess = s23.sessionForPeer(s25Store.id)!!
        assertTrue("S25 must be mutual=true", s25Sess.mutual)
        assertTrue("S23 must be mutual=true", s23Sess.mutual)
        assertTrue(s25Logs.any { it.contains("mutual-state") && it.contains("mutual=true") })
        assertTrue(s23Logs.any { it.contains("mutual-state") && it.contains("mutual=true") })

        // While live & authenticated, neither side dials even if MAC rotates.
        assertTrue(s25.hasLiveSessionForPrefix(s23AdvPrefix))
        assertTrue(s23.hasLiveSessionForPrefix(s25AdvPrefix))
        assertFalse(NearbyTrust.shouldDialAsCentral(s25Store.id, s23AdvPrefix, s25.hasLiveSessionForPrefix(s23AdvPrefix)))
        assertFalse(NearbyTrust.shouldDialAsCentral(s23Store.id, s25AdvPrefix, s23.hasLiveSessionForPrefix(s25AdvPrefix)))

        // Even if a stray rotated-MAC duplicate arrives, BOTH sides drop the duplicate and keep the shared link.
        val stray = Wire(s25, s23, "p:46:A0:38:1C:08:AF", "c:48:A1:B9:C8:A2:A5")
        stray.openBoth()
        drainAll(stray)
        assertFalse("shared link must remain open", shared.closed)
        assertTrue("stray rotated-MAC link must be closed", stray.closed)
        assertEquals(s25Sess.link.key, s25.sessionForPeer(s23Store.id)?.link?.key)
        assertEquals(s23Sess.link.key, s23.sessionForPeer(s25Store.id)?.link?.key)

        // Once the shared link dies, S25 is allowed to dial again (S23 still waits).
        s25.onLinkClosed(shared.aLink.key)
        assertFalse(s25.hasLiveSessionForPrefix(s23AdvPrefix))
        assertTrue(NearbyTrust.shouldDialAsCentral(s25Store.id, s23AdvPrefix, s25.hasLiveSessionForPrefix(s23AdvPrefix)))
    }

    @Test fun offerAndChunksDeliveredAndAcknowledgedBothWaysOverSingleSession() {
        val s25Key = newKey()
        val s23Key = newKey()
        val s25Store = FakeStore("phone-19", "SM-S938U1", s25Key).apply {
            joined += "phone-d0"
            inboundScopes["phone-d0"] = "full"
            devicesCacheJson = cacheJson("phone-d0" to s23Key.pub)
        }
        val s23Store = FakeStore("phone-d0", "SM-S918U1", s23Key).apply {
            joined += "phone-19"
            inboundScopes["phone-19"] = "full"
            devicesCacheJson = cacheJson("phone-19" to s25Key.pub)
        }

        val receivedOffers = mutableListOf<Pair<String, JSONObject>>()
        val receivedAnswers = mutableListOf<Pair<String, Boolean>>()
        val receivedDone = mutableListOf<Pair<String, Int>>()
        val receivedChunks = mutableMapOf<String, MutableMap<Int, ByteArray>>()

        lateinit var s25: NearbyCore
        lateinit var s23: NearbyCore

        fun makeAppHandler(tag: String, selfCore: () -> NearbyCore): (NearbyCore.Session, String, JSONObject) -> Unit = { s, t, o ->
            when (t) {
                "file-offer" -> {
                    receivedOffers += tag to o
                    // Receiver accepts the offer back on the same session
                    selfCore().sendSealed(s, JSONObject().put("t", "file-answer").put("xfer", o.optInt("xfer")).put("accept", true))
                }
                "file-answer" -> {
                    receivedAnswers += tag to o.optBoolean("accept")
                    s.answers[o.optInt("xfer")] = o.optBoolean("accept")
                }
                "file-done" -> {
                    receivedDone += tag to o.optInt("xfer")
                }
            }
        }

        fun makeChunkHandler(tag: String, selfCore: () -> NearbyCore): (NearbyCore.Session, ByteArray) -> Unit = { s, bytes ->
            val (xfer, idx, sealed) = NearbyChunks.unpack(bytes)!!
            val plain = NearbyCrypto.open(s.key!!, sealed, NearbyChunks.aad(xfer, idx))!!
            receivedChunks.getOrPut(tag) { mutableMapOf() }[idx] = plain
            selfCore().sendSealed(s, JSONObject().put("t", "file-done").put("xfer", xfer))
        }

        s25 = NearbyCore(s25Store, log = {}, onAppMessage = makeAppHandler("s25") { s25 }, onChunk = makeChunkHandler("s25") { s25 })
        s23 = NearbyCore(s23Store, log = {}, onAppMessage = makeAppHandler("s23") { s23 }, onChunk = makeChunkHandler("s23") { s23 })

        val wire = Wire(s25, s23, "c:s23", "p:s25")
        wire.openBoth()
        drainAll(wire)

        val s25Sess = s25.sessionForPeer("phone-d0")!!
        val s23Sess = s23.sessionForPeer("phone-19")!!
        assertTrue(s25Sess.mutual)
        assertTrue(s23Sess.mutual)

        // Direction 1: S25 -> S23
        val payload1 = "hello from s25 to s23".toByteArray()
        val sha1 = NearbyCrypto.hex(NearbyCrypto.sha256(payload1))
        s25.sendSealed(s25Sess, JSONObject().put("t", "file-offer").put("xfer", 1).put("name", "a.txt")
            .put("size", payload1.size).put("sha256", sha1).put("count", 1).put("via", "ble"))
        drainAll(wire)
        assertEquals(true, s25Sess.answers[1])
        assertTrue(receivedOffers.any { it.first == "s23" && it.second.optString("name") == "a.txt" })
        val sealed1 = NearbyCrypto.seal(s25Sess.key!!, payload1, NearbyChunks.aad(1, 0))
        s25.sendRaw(s25Sess, NearbyFraming.KIND_CHUNK, NearbyChunks.pack(1, 0, sealed1))
        drainAll(wire)
        assertEquals("hello from s25 to s23", String(receivedChunks["s23"]!![0]!!))
        assertTrue(receivedDone.any { it.first == "s25" && it.second == 1 })

        // Direction 2: S23 -> S25
        val payload2 = "reply from s23 to s25".toByteArray()
        val sha2 = NearbyCrypto.hex(NearbyCrypto.sha256(payload2))
        s23.sendSealed(s23Sess, JSONObject().put("t", "file-offer").put("xfer", 2).put("name", "b.txt")
            .put("size", payload2.size).put("sha256", sha2).put("count", 1).put("via", "ble"))
        drainAll(wire)
        assertEquals(true, s23Sess.answers[2])
        assertTrue(receivedOffers.any { it.first == "s25" && it.second.optString("name") == "b.txt" })
        val sealed2 = NearbyCrypto.seal(s23Sess.key!!, payload2, NearbyChunks.aad(2, 0))
        s23.sendRaw(s23Sess, NearbyFraming.KIND_CHUNK, NearbyChunks.pack(2, 0, sealed2))
        drainAll(wire)
        assertEquals("reply from s23 to s25", String(receivedChunks["s25"]!![0]!!))
        assertTrue(receivedDone.any { it.first == "s23" && it.second == 2 })
    }

    @Test fun lanSendWithoutVerifiedFileDoneCountsAsFailureAndOver512KbRequiresOfferAccept() {
        val s25Key = newKey()
        val s23Key = newKey()
        val s25Store = FakeStore("phone-19", "SM-S938U1", s25Key).apply {
            joined += "phone-d0"
            inboundScopes["phone-d0"] = "full"
            devicesCacheJson = cacheJson("phone-d0" to s23Key.pub)
        }
        val s23Store = FakeStore("phone-d0", "SM-S918U1", s23Key).apply {
            joined += "phone-19"
            inboundScopes["phone-19"] = "full"
            devicesCacheJson = cacheJson("phone-19" to s25Key.pub)
        }

        val largeSize = 841_399L // > 512 KB (same size as real screenshot from 3.40.6 test)
        val expectedSha = NearbyCrypto.hex(NearbyCrypto.sha256("screenshot-841kb".toByteArray()))
        var receiverSawOffer = false
        var senderSawLanAccept = false

        lateinit var s25: NearbyCore
        lateinit var s23: NearbyCore

        s25 = NearbyCore(s25Store, log = {}, onAppMessage = { s, t, o ->
            if (t == "file-offer") {
                receiverSawOffer = true
                assertEquals(largeSize, o.optLong("size"))
                // Receiver accepts and advertises its ephemeral LAN socket info.
                s25.sendSealed(s, JSONObject()
                    .put("t", "file-answer")
                    .put("xfer", o.optInt("xfer"))
                    .put("accept", true)
                    .put("lanPort", 45123)
                    .put("lanHosts", JSONArray().put("192.168.1.50")))
            }
        })
        s23 = NearbyCore(s23Store, log = {}, onAppMessage = { s, t, o ->
            when (t) {
                "file-answer" -> {
                    val hosts = mutableListOf<String>()
                    val arr = o.optJSONArray("lanHosts")
                    if (arr != null) for (i in 0 until arr.length()) hosts += arr.optString(i)
                    s.offerAnswers[o.optInt("xfer")] = NearbyCore.OfferAnswer(o.optBoolean("accept"), hosts, o.optInt("lanPort"))
                    senderSawLanAccept = o.optBoolean("accept") && o.optInt("lanPort") == 45123
                }
                "file-done" -> {
                    s23.recordFileDone(s, o.optInt("xfer"), o.optLong("size", -1L), o.optString("sha256", ""))
                }
            }
        })

        val wire = Wire(s25, s23, "c:s23", "p:s25")
        wire.openBoth()
        drainAll(wire)

        val s23Sess = s23.sessionForPeer("phone-19")!!
        val s25Sess = s25.sessionForPeer("phone-d0")!!
        assertTrue(s23Sess.mutual)
        assertTrue(s25Sess.mutual)

        // 1. Over-512KB send goes through offer -> accept (including LAN details in answer).
        assertTrue(NearbyTrust.requiresOfferBeforeTransfer(largeSize, "lan"))
        s23.sendSealed(s23Sess, JSONObject().put("t", "file-offer").put("xfer", 7)
            .put("name", "Screenshot_841KB.jpg").put("size", largeSize).put("sha256", expectedSha)
            .put("count", NearbyChunks.count(largeSize)).put("via", "lan-or-ble"))
        drainAll(wire)
        assertTrue("receiver must see offer for >512 KB file", receiverSawOffer)
        assertTrue("sender must receive accept with LAN port", senderSawLanAccept)

        // 2. Before receiver sends file-done, LAN transfer MUST count as failed / unconfirmed.
        assertFalse("LAN send without receiver file-done must fail",
            s23.verifyTransferConfirmation(s23Sess, 7, largeSize, expectedSha))

        // 3. A file-done with wrong size or wrong hash MUST also fail.
        s25.sendSealed(s25Sess, JSONObject().put("t", "file-done").put("xfer", 7).put("size", 100L).put("sha256", expectedSha))
        drainAll(wire)
        assertFalse("LAN send with wrong size in file-done must fail",
            s23.verifyTransferConfirmation(s23Sess, 7, largeSize, expectedSha))

        // 4. Only a file-done with exact matching size AND sha256 confirms success.
        s25.sendSealed(s25Sess, JSONObject().put("t", "file-done").put("xfer", 7).put("size", largeSize).put("sha256", expectedSha))
        drainAll(wire)
        assertTrue("LAN send with verified file-done(size, sha256) must succeed",
            s23.verifyTransferConfirmation(s23Sess, 7, largeSize, expectedSha))
    }
}
