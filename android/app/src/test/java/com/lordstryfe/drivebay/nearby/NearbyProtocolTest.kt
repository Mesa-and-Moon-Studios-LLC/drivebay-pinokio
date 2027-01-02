package com.lordstryfe.drivebay.nearby

import java.util.Base64
import com.lordstryfe.drivebay.MesaJoin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyProtocolTest {
    data class K(val publicKey: String, val privateKey: String)
    private fun key(): K {
        val g = org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator()
        g.init(org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters(java.security.SecureRandom()))
        val kp = g.generateKeyPair()
        val pub = (kp.public as org.bouncycastle.crypto.params.Ed25519PublicKeyParameters).encoded
        val seed = (kp.private as org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters).encoded
        val spki = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)
        val pkcs8 = byteArrayOf(0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20)
        return K(Base64.getEncoder().encodeToString(spki + pub), Base64.getEncoder().encodeToString(pkcs8 + seed))
    }

    private fun hello(id: String, eph: NearbyEph, name: String = "Phone") = NearbyHello(
        id, name, "android", key().publicKey, NearbyB64.enc(eph.publicKey),
        NearbyB64.enc(NearbyCrypto.randomBytes(16)), listOf("192.168.1.20"), 8780, true,
    )

    @Test fun framingRoundTripAcrossSmallMtu() {
        val payload = ByteArray(5000) { (it * 31).toByte() }
        for (mtu in listOf(20, 23, 185, 517)) {
            val frames = NearbyFraming.fragment(7, NearbyFraming.KIND_JSON, payload, mtu)
            assertTrue(frames.all { it.size <= maxOf(mtu, NearbyFraming.HEADER + 1) })
            val r = NearbyFraming.Reassembler()
            var done: Pair<Int, ByteArray>? = null
            for (f in frames) done = r.accept(f) ?: done
            assertNotNull(done)
            assertEquals(NearbyFraming.KIND_JSON, done!!.first)
            assertArrayEquals(payload, done.second)
        }
    }

    @Test fun framingEmptyAndBadFrames() {
        val frames = NearbyFraming.fragment(1, NearbyFraming.KIND_CHUNK, ByteArray(0), 20)
        assertEquals(1, frames.size)
        val r = NearbyFraming.Reassembler()
        assertArrayEquals(ByteArray(0), r.accept(frames[0])!!.second)
        assertNull(r.accept(byteArrayOf(1, 2, 3)))
        assertNull(r.accept(ByteArray(12)))
    }

    @Test fun interleavedMessagesReassemble() {
        val a = ByteArray(100) { 1 }
        val b = ByteArray(100) { 2 }
        val fa = NearbyFraming.fragment(10, NearbyFraming.KIND_JSON, a, 30)
        val fb = NearbyFraming.fragment(11, NearbyFraming.KIND_CHUNK, b, 30)
        val r = NearbyFraming.Reassembler()
        val out = HashMap<Int, ByteArray>()
        for (i in 0 until maxOf(fa.size, fb.size)) {
            if (i < fa.size) r.accept(fa[i])?.let { out[it.first] = it.second }
            if (i < fb.size) r.accept(fb[i])?.let { out[it.first] = it.second }
        }
        assertArrayEquals(a, out[NearbyFraming.KIND_JSON])
        assertArrayEquals(b, out[NearbyFraming.KIND_CHUNK])
    }

    @Test fun helloJsonRoundTrip() {
        val h = hello("phone-a", NearbyCrypto.newEph())
        val back = NearbyHello.fromJson(h.toJson())!!
        assertEquals(h, back)
        assertArrayEquals(h.canonical(), back.canonical())
        assertNull(NearbyHello.fromJson(org.json.JSONObject().put("t", "hello").put("v", 1)))
    }

    @Test fun bothSidesDeriveSameSessionKey() {
        val ea = NearbyCrypto.newEph()
        val eb = NearbyCrypto.newEph()
        val a = hello("phone-a", ea)
        val b = hello("phone-b", eb).copy(platform = "ios")
        val ta = NearbyCrypto.transcript(a, b)
        val tb = NearbyCrypto.transcript(b, a)
        assertArrayEquals(ta, tb)
        val ka = NearbyCrypto.sessionKey(NearbyCrypto.agree(ea.privateKey, eb.publicKey), ta)
        val kb = NearbyCrypto.sessionKey(NearbyCrypto.agree(eb.privateKey, ea.publicKey), tb)
        assertArrayEquals(ka, kb)
        assertEquals(NearbyCrypto.checkCode(ta), NearbyCrypto.checkCode(tb))
        // A different link (new ephemeral keys) gives a different transcript.
        val other = NearbyCrypto.transcript(a, hello("phone-b", NearbyCrypto.newEph()))
        assertFalse(ta.contentEquals(other))
    }

    @Test fun sealedMessagesAndTamper() {
        val key = NearbyCrypto.randomBytes(32)
        val sealed = NearbyCrypto.seal(key, "secret token".toByteArray())
        assertEquals("secret token", String(NearbyCrypto.open(key, sealed)!!))
        assertNull(NearbyCrypto.open(NearbyCrypto.randomBytes(32), sealed))
        sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 1).toByte()
        assertNull(NearbyCrypto.open(key, sealed))
    }

    @Test fun channelSignatureBindsJoinToLink() {
        val keys = key()
        val t1 = NearbyCrypto.randomBytes(32)
        val t2 = NearbyCrypto.randomBytes(32)
        val secret = MesaJoin.newSecret()
        val sig = NearbyCrypto.sign(keys.privateKey, NearbyCrypto.channelMessage(t1, "host", "phone-x", secret))
        assertTrue(NearbyCrypto.verify(keys.publicKey, NearbyCrypto.channelMessage(t1, "host", "phone-x", secret), sig))
        // Replayed on another Bluetooth link, or for another host, it fails.
        assertFalse(NearbyCrypto.verify(keys.publicKey, NearbyCrypto.channelMessage(t2, "host", "phone-x", secret), sig))
        assertFalse(NearbyCrypto.verify(keys.publicKey, NearbyCrypto.channelMessage(t1, "other", "phone-x", secret), sig))
        assertFalse(NearbyCrypto.verify(key().publicKey, NearbyCrypto.channelMessage(t1, "host", "phone-x", secret), sig))
        // Existing join proof still works unchanged.
        val dek = ByteArray(32) { 7 }
        val proof = MesaJoin.proof(dek, "host", "phone-x", secret)
        assertTrue(MesaJoin.verifyProof(dek, "host", "phone-x", secret, proof))
        assertTrue(MesaJoin.verifySignature(keys.publicKey, "host", "phone-x", secret, MesaJoin.signature(keys.privateKey, "host", "phone-x", secret)))
    }

    @Test fun authAndGrantSignatures() {
        val k = key()
        val t = NearbyCrypto.randomBytes(32)
        val auth = NearbyCrypto.sign(k.privateKey, NearbyCrypto.authMessage(t, "a", "b"))
        assertTrue(NearbyCrypto.verify(k.publicKey, NearbyCrypto.authMessage(t, "a", "b"), auth))
        assertFalse(NearbyCrypto.verify(k.publicKey, NearbyCrypto.authMessage(t, "b", "a"), auth))
        val grant = NearbyCrypto.sign(k.privateKey, NearbyCrypto.grantMessage(t, "h", "p", "req1"))
        assertTrue(NearbyCrypto.verify(k.publicKey, NearbyCrypto.grantMessage(t, "h", "p", "req1"), grant))
        assertFalse(NearbyCrypto.verify(k.publicKey, NearbyCrypto.grantMessage(t, "h", "p", "req2"), grant))
    }

    @Test fun chunking() {
        assertEquals(0, NearbyChunks.count(0))
        assertEquals(1, NearbyChunks.count(1))
        assertEquals(1, NearbyChunks.count(NearbyChunks.CHUNK.toLong()))
        assertEquals(2, NearbyChunks.count(NearbyChunks.CHUNK + 1L))
        val data = ByteArray(NearbyChunks.CHUNK * 3 + 123) { (it % 251).toByte() }
        val count = NearbyChunks.count(data.size.toLong())
        assertEquals(4, count)
        val joined = (0 until count).map { NearbyChunks.chunkAt(data, it) }
        assertEquals(123, joined.last().size)
        assertArrayEquals(data, joined.reduce { x, y -> x + y })
    }

    @Test fun encryptedChunksCarryPosition() {
        val key = NearbyCrypto.randomBytes(32)
        val plain = ByteArray(1000) { it.toByte() }
        val packed = NearbyChunks.pack(42, 3, NearbyCrypto.seal(key, plain, NearbyChunks.aad(42, 3)))
        val (xfer, index, sealed) = NearbyChunks.unpack(packed)!!
        assertEquals(42, xfer)
        assertEquals(3, index)
        assertArrayEquals(plain, NearbyCrypto.open(key, sealed, NearbyChunks.aad(42, 3)))
        // Moving a chunk to another position or transfer fails.
        assertNull(NearbyCrypto.open(key, sealed, NearbyChunks.aad(42, 4)))
        assertNull(NearbyCrypto.open(key, sealed, NearbyChunks.aad(43, 3)))
        // Framed over BLE and back.
        val frames = NearbyFraming.fragment(5, NearbyFraming.KIND_CHUNK, packed, 185)
        val r = NearbyFraming.Reassembler()
        var done: ByteArray? = null
        for (f in frames) r.accept(f)?.let { done = it.second }
        assertArrayEquals(packed, done)
    }

    @Test fun namesAreSafe() {
        assertEquals("b.txt", NearbyChunks.safeName("../../a/b.txt"))
        assertEquals("a_b.txt", NearbyChunks.safeName("a:b.txt"))
        assertFalse(NearbyChunks.safeName("../x").contains("/"))
        assertEquals("nearby-file", NearbyChunks.safeName(".."))
    }
}
