package com.lordstryfe.drivebay.nearby

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AirDrop-style nearby pairing: the parts that do not touch Bluetooth, so they can be unit tested.
 * The same rules are in Shared/NearbyProtocol.swift on iOS.
 *
 * BLE carries framed messages (see [NearbyFraming]). Each side sends a hello with its machine id,
 * name, device public key, and a fresh X25519 key. Both sides derive one session key from the
 * X25519 secret and a transcript hash of both hellos. Every later message is AES-256-GCM sealed
 * with that key, and the join request or identity proof is an Ed25519 signature over the
 * transcript, so a relay in the middle cannot reuse it on another link.
 */
object NearbyIds {
    val SERVICE: UUID = UUID.fromString("7d8b4a10-d21e-4b0a-9c3e-445249564501")
    /** Central writes framed messages here. */
    val RX: UUID = UUID.fromString("7d8b4a10-d21e-4b0a-9c3e-445249564502")
    /** Peripheral notifies framed messages here. */
    val TX: UUID = UUID.fromString("7d8b4a10-d21e-4b0a-9c3e-445249564503")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    /** MultipeerConnectivity service type (iPhone to iPhone). */
    const val MULTIPEER_SERVICE = "drivebay-near"
}

object NearbyB64 {
    fun enc(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
    fun dec(s: String): ByteArray? = runCatching {
        val c = s.filterNot { it.isWhitespace() }.replace('-', '+').replace('_', '/')
        Base64.getDecoder().decode(c + "=".repeat((4 - c.length % 4) % 4))
    }.getOrNull()
}

/** Splits a message into BLE frames and puts frames back together. */
object NearbyFraming {
    const val HEADER = 10
    const val KIND_JSON = 1
    const val KIND_CHUNK = 2
    const val MAX_MESSAGE = 4 * 1024 * 1024

    fun fragment(msgId: Int, kind: Int, payload: ByteArray, maxFrame: Int): List<ByteArray> {
        val room = (maxFrame - HEADER).coerceAtLeast(1)
        val count = maxOf(1, (payload.size + room - 1) / room)
        require(count <= 0xFFFF) { "Message too large to frame." }
        return (0 until count).map { i ->
            val from = i * room
            val to = minOf(payload.size, from + room)
            val part = payload.copyOfRange(from, to)
            ByteArray(HEADER + part.size).also { f ->
                f[0] = 'D'.code.toByte(); f[1] = 'B'.code.toByte(); f[2] = 1; f[3] = kind.toByte()
                f[4] = (msgId shr 8).toByte(); f[5] = msgId.toByte()
                f[6] = (i shr 8).toByte(); f[7] = i.toByte()
                f[8] = (count shr 8).toByte(); f[9] = count.toByte()
                part.copyInto(f, HEADER)
            }
        }
    }

    class Reassembler {
        private class Pending(val kind: Int, val count: Int, val parts: Array<ByteArray?>) { var got = 0; var size = 0 }
        private val pending = HashMap<Int, Pending>()

        /** Returns (kind, message) when [frame] completes a message, null otherwise. Bad frames are dropped. */
        fun accept(frame: ByteArray): Pair<Int, ByteArray>? {
            if (frame.size < HEADER) return null
            if (frame[0] != 'D'.code.toByte() || frame[1] != 'B'.code.toByte() || frame[2].toInt() != 1) return null
            val kind = frame[3].toInt() and 0xFF
            if (kind != KIND_JSON && kind != KIND_CHUNK) return null
            fun u16(i: Int) = ((frame[i].toInt() and 0xFF) shl 8) or (frame[i + 1].toInt() and 0xFF)
            val id = u16(4); val index = u16(6); val count = u16(8)
            if (count == 0 || index >= count) return null
            val p = pending.getOrPut(id) { Pending(kind, count, arrayOfNulls(count)) }
            if (p.count != count || p.kind != kind) { pending.remove(id); return null }
            if (p.parts[index] == null) {
                p.parts[index] = frame.copyOfRange(HEADER, frame.size)
                p.got++
                p.size += frame.size - HEADER
            }
            if (p.size > MAX_MESSAGE) { pending.remove(id); return null }
            if (p.got < count) return null
            pending.remove(id)
            val out = ByteArray(p.size)
            var off = 0
            for (part in p.parts) { part!!.copyInto(out, off); off += part.size }
            return kind to out
        }
    }
}

data class NearbyHello(
    val machineId: String,
    val name: String,
    val platform: String,
    val publicKey: String,
    val eph: String,
    val nonce: String,
    val lan: List<String>,
    val port: Int,
    val shareOn: Boolean,
) {
    fun canonical(): ByteArray = listOf(
        "drivebay-nearby-hello-v1", machineId, name, platform, publicKey, eph, nonce,
        lan.joinToString(","), port.toString(), if (shareOn) "1" else "0",
    ).joinToString("\u0000").toByteArray(Charsets.UTF_8)

    fun toJson(): org.json.JSONObject = org.json.JSONObject()
        .put("t", "hello").put("v", 1).put("machineId", machineId).put("name", name).put("platform", platform)
        .put("publicKey", publicKey).put("eph", eph).put("nonce", nonce)
        .put("lan", org.json.JSONArray(lan)).put("port", port).put("shareOn", shareOn)

    companion object {
        fun fromJson(o: org.json.JSONObject): NearbyHello? {
            if (o.optString("t") != "hello" || o.optInt("v") != 1) return null
            val id = o.optString("machineId")
            if (id.isBlank() || id.length > 128) return null
            val eph = o.optString("eph")
            if ((NearbyB64.dec(eph)?.size ?: 0) != 32) return null
            val lan = o.optJSONArray("lan")
            return NearbyHello(
                machineId = id,
                name = o.optString("name").take(80).ifBlank { "Drivebay device" },
                platform = o.optString("platform").take(16),
                publicKey = o.optString("publicKey"),
                eph = eph,
                nonce = o.optString("nonce"),
                lan = (0 until (lan?.length() ?: 0)).map { lan!!.optString(it) }.filter { it.isNotBlank() }.take(8),
                port = o.optInt("port", 0),
                shareOn = o.optBoolean("shareOn", false),
            )
        }
    }
}

class NearbyEph(val privateKey: ByteArray, val publicKey: ByteArray)

object NearbyCrypto {
    private val random = SecureRandom()

    fun randomBytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }

    fun newEph(): NearbyEph {
        val g = X25519KeyPairGenerator()
        g.init(X25519KeyGenerationParameters(random))
        val kp = g.generateKeyPair()
        return NearbyEph((kp.private as X25519PrivateKeyParameters).encoded, (kp.public as X25519PublicKeyParameters).encoded)
    }

    fun agree(privateKey: ByteArray, peerPublic: ByteArray): ByteArray {
        require(privateKey.size == 32 && peerPublic.size == 32) { "Bad X25519 key." }
        val out = ByteArray(32)
        X25519Agreement().apply { init(X25519PrivateKeyParameters(privateKey, 0)) }
            .calculateAgreement(X25519PublicKeyParameters(peerPublic, 0), out, 0)
        require(out.any { it.toInt() != 0 }) { "Bad X25519 agreement." }
        return out
    }

    fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** SHA-256 over both hellos, ordered by machine id (then ephemeral key) so both sides agree. */
    fun transcript(a: NearbyHello, b: NearbyHello): ByteArray {
        val order = compareValuesBy(a, b, { it.machineId }, { it.eph })
        val (first, second) = if (order <= 0) a to b else b to a
        return sha256(first.canonical() + byteArrayOf(0) + second.canonical())
    }

    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: String, n: Int): ByteArray {
        val g = HKDFBytesGenerator(SHA256Digest())
        g.init(HKDFParameters(ikm, salt, info.toByteArray(Charsets.UTF_8)))
        return ByteArray(n).also { g.generateBytes(it, 0, n) }
    }

    fun sessionKey(shared: ByteArray, transcript: ByteArray): ByteArray = hkdf(shared, transcript, "drivebay-nearby-session-v1", 32)

    /** Short code both screens can show, derived from the transcript. */
    fun checkCode(transcript: ByteArray): String {
        val n = ((transcript[0].toInt() and 0xFF) shl 16) or ((transcript[1].toInt() and 0xFF) shl 8) or (transcript[2].toInt() and 0xFF)
        return "%06d".format(n % 1_000_000)
    }

    fun seal(key: ByteArray, plain: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        val nonce = randomBytes(12)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        if (aad.isNotEmpty()) c.updateAAD(aad)
        return nonce + c.doFinal(plain)
    }

    /** Null when the data was changed or the key is wrong. */
    fun open(key: ByteArray, sealed: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray? = runCatching {
        if (sealed.size < 12 + 16) return null
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed.copyOfRange(0, 12)))
        if (aad.isNotEmpty()) c.updateAAD(aad)
        c.doFinal(sealed, 12, sealed.size - 12)
    }.getOrNull()

    private fun edSeed(privateKeyB64: String): ByteArray {
        val der = NearbyB64.dec(privateKeyB64) ?: error("Device key is not valid.")
        require(der.size >= 32) { "Device key is too short." }
        return der.copyOfRange(der.size - 32, der.size)
    }

    fun sign(privateKeyB64: String, msg: ByteArray): String {
        val s = Ed25519Signer()
        s.init(true, Ed25519PrivateKeyParameters(edSeed(privateKeyB64), 0))
        s.update(msg, 0, msg.size)
        return NearbyB64.enc(s.generateSignature())
    }

    fun verify(publicKeyB64: String, msg: ByteArray, signatureB64: String): Boolean = runCatching {
        val der = NearbyB64.dec(publicKeyB64) ?: return false
        val sig = NearbyB64.dec(signatureB64) ?: return false
        if (der.size < 32 || sig.size != 64) return false
        val v = Ed25519Signer()
        v.init(false, Ed25519PublicKeyParameters(der.copyOfRange(der.size - 32, der.size), 0))
        v.update(msg, 0, msg.size)
        v.verifySignature(sig)
    }.getOrDefault(false)

    private fun msg(label: String, vararg parts: String) =
        (listOf(label) + parts).joinToString("\u0000").toByteArray(Charsets.UTF_8)

    /** Binds a join request to this BLE link. */
    fun channelMessage(transcript: ByteArray, hostId: String, peerId: String, secret: String) =
        msg("drivebay-nearby-channel-v1", hex(transcript), hostId, peerId, secret)

    /** Proves identity of an already trusted device on this link. */
    fun authMessage(transcript: ByteArray, signerId: String, peerId: String) =
        msg("drivebay-nearby-auth-v1", hex(transcript), signerId, peerId)

    /** The host signs the approval result so the joiner knows which device approved it. */
    fun grantMessage(transcript: ByteArray, hostId: String, peerId: String, requestId: String) =
        msg("drivebay-nearby-grant-v1", hex(transcript), hostId, peerId, requestId)
}

/** File chunking for nearby transfers. */
object NearbyChunks {
    /** Plain bytes per chunk before encryption. Each chunk is then framed for BLE. */
    const val CHUNK = 16 * 1024
    /** Above this, the UI warns that Bluetooth is slow. */
    const val WARN_BYTES = 4L * 1024 * 1024
    /** Largest file sent over Bluetooth alone. */
    const val BLE_MAX_BYTES = 25L * 1024 * 1024

    fun count(size: Long, chunk: Int = CHUNK): Int = if (size <= 0) 0 else ((size + chunk - 1) / chunk).toInt()

    fun chunkAt(data: ByteArray, index: Int, chunk: Int = CHUNK): ByteArray {
        val from = index * chunk
        require(from < data.size || (data.isEmpty() && index == 0)) { "Chunk index out of range." }
        return data.copyOfRange(from, minOf(data.size, from + chunk))
    }

    /** Binary chunk message: xfer (4) | index (4) | sealed bytes. */
    fun pack(xfer: Int, index: Int, sealed: ByteArray): ByteArray {
        val out = ByteArray(8 + sealed.size)
        for (i in 0 until 4) { out[i] = (xfer shr (24 - 8 * i)).toByte(); out[4 + i] = (index shr (24 - 8 * i)).toByte() }
        sealed.copyInto(out, 8)
        return out
    }

    fun unpack(msg: ByteArray): Triple<Int, Int, ByteArray>? {
        if (msg.size < 8 + 12 + 16) return null
        fun i32(o: Int) = ((msg[o].toInt() and 0xFF) shl 24) or ((msg[o + 1].toInt() and 0xFF) shl 16) or ((msg[o + 2].toInt() and 0xFF) shl 8) or (msg[o + 3].toInt() and 0xFF)
        return Triple(i32(0), i32(4), msg.copyOfRange(8, msg.size))
    }

    /** AAD ties each chunk to its transfer and position. */
    fun aad(xfer: Int, index: Int) = "drivebay-nearby-chunk-v1:$xfer:$index".toByteArray(Charsets.UTF_8)

    fun safeName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trim('.')
        return if (base.isEmpty()) "nearby-file" else base.take(120)
    }

    fun sizeText(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}
