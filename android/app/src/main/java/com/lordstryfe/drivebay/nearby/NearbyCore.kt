package com.lordstryfe.drivebay.nearby

import com.lordstryfe.drivebay.MesaJoin
import com.lordstryfe.drivebay.PhoneShareAuth
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch

/**
 * Storage and identity hooks for [NearbyCore], so Android uses SharedPreferences/CredentialVault/
 * PhoneShareStore while JVM unit tests can run two independent phones in memory (3.40.4 - 3.40.6).
 */
interface NearbyStore {
    fun selfId(): String
    fun selfName(): String
    fun selfPublicKey(): String
    fun privateKey(): String
    fun localIpv4(): List<String> = emptyList()
    fun shareOn(): Boolean = false
    fun isJoined(peerId: String): Boolean
    fun trustedInbound(peerId: String): Boolean
    fun knownPublicKey(peerId: String): String?
    fun existingReciprocalToken(peerId: String): String = ""
    fun saveReciprocalOutbound(peerId: String, peerName: String, token: String) {}
    fun saveReciprocalInbound(peerId: String, token: String, peerPublicKey: String) {}
}

/**
 * Pure-JVM session, handshake, liveness/heartbeat, stale-eviction, duplicate-link resolution,
 * mutual authentication, trust-change re-auth, and reciprocal-grant core for Nearby (3.40.6).
 */
class NearbyCore(
    private val store: NearbyStore,
    private val log: (String) -> Unit = { NearbyLog.add(it) },
    private val onChanged: () -> Unit = {},
    private val onSay: (String) -> Unit = {},
    private val onChunk: (Session, ByteArray) -> Unit = { _, _ -> },
    private val onAppMessage: (Session, String, JSONObject) -> Unit = { _, _, _ -> },
    private val now: () -> Long = { System.currentTimeMillis() },
    private val isLinkConnected: (String) -> Boolean = { true },
    private val onPeerIdentified: (linkKey: String, peerId: String) -> Unit = { _, _ -> },
    private val onDupDrop: (linkKey: String, peerId: String) -> Unit = { _, _ -> },
) {
    data class OfferAnswer(val accept: Boolean, val lanHosts: List<String> = emptyList(), val lanPort: Int = 0)
    data class FileDone(val xfer: Int, val size: Long, val sha256: String)

    class Incoming(val xfer: Int, val name: String, val size: Long, val sha: String, val count: Int, val via: String) {
        val parts = HashMap<Int, ByteArray>()
        var got = 0L
        var lastPctDecile = 0
    }

    class Session(val link: NearbyEngine.Link, createdAtMs: Long) {
        val reasm = NearbyFraming.Reassembler()
        val eph = NearbyCrypto.newEph()
        var selfHello: NearbyHello? = null
        var peerHello: NearbyHello? = null
        var transcript: ByteArray? = null
        var key: ByteArray? = null
        @Volatile var authenticated = false
        /** True once both sides have mutually verified each other's signatures (3.40.6). */
        val mutual: Boolean get() = authenticated
        /** We verified the peer's signature and trust it locally (3.40.4). */
        var peerVerified = false
        /** The peer accepted our auth and answered with auth-ok (3.40.4). */
        var selfAccepted = false
        /** We already sent auth-ok on this session so we don't loop auth-ok forever. */
        var sentAuthOk = false
        var joined = false
        /** Last reason the peer gave for refusing our auth, or "" (3.40.3). */
        var peerReject = ""
        /** Last reason this phone refused the peer's auth, or "" (3.40.4). */
        var localReject = ""
        /** Short diagnostic line shown under the row when not authenticated (3.40.4). */
        var detail = ""
        /** Timestamp (ms) of the last received frame (or open time before first frame) (3.40.5). */
        @Volatile var lastRxMs: Long = createdAtMs
        var msgId = 1
        var pollId = ""
        var pollSecret = ""
        var polling = false
        val incoming = HashMap<Int, Incoming>()
        val offers = HashMap<String, Incoming>()
        val answers = ConcurrentHashMap<Int, Boolean>()
        val offerAnswers = ConcurrentHashMap<Int, OfferAnswer>()
        val doneSignals = ConcurrentHashMap<Int, CountDownLatch>()
        val doneResults = ConcurrentHashMap<Int, FileDone>()
        val lanServers = ConcurrentHashMap<Int, ServerSocket>()
        val lock = Any()
    }

    val sessions = ConcurrentHashMap<String, Session>()

    fun session(linkKey: String): Session? = sessions[linkKey]

    /**
     * Record a receiver's file-done confirmation on [s] and wake any waiting sender (3.40.7).
     */
    fun recordFileDone(s: Session, xfer: Int, size: Long, sha256: String) {
        s.doneResults[xfer] = FileDone(xfer, size, sha256)
        s.doneSignals[xfer]?.countDown()
    }

    /**
     * True ONLY when [s] has received a file-done for [xfer] whose size and sha256 match
     * what the sender transmitted (3.40.7). Missing or mismatched confirmation is a failure.
     */
    fun verifyTransferConfirmation(s: Session, xfer: Int, expectedSize: Long, expectedSha256: String): Boolean {
        val done = s.doneResults[xfer] ?: return false
        return NearbyTrust.isVerifiedFileDone(done.size, done.sha256, expectedSize, expectedSha256)
    }

    /** Return the best live session for [machineId], preferring an authenticated one (3.40.6). */
    fun sessionForPeer(machineId: String): Session? {
        if (machineId.isBlank()) return null
        val matching = sessions.values.filter { it.peerHello?.machineId == machineId }
        return matching.firstOrNull { it.authenticated && isSessionLive(it) }
            ?: matching.firstOrNull { isSessionLive(it) }
            ?: matching.firstOrNull { it.authenticated }
            ?: matching.firstOrNull()
    }

    /** True when we already hold a live session with [peerId] (3.40.6). */
    fun hasLiveSessionForPeer(peerId: String): Boolean {
        if (peerId.isBlank()) return false
        return sessions.values.any { it.peerHello?.machineId == peerId && isSessionLive(it) }
    }

    /** True when we already hold a live session with any peer matching [prefix] (3.40.6). */
    fun hasLiveSessionForPrefix(prefix: String): Boolean {
        if (prefix.isBlank()) return false
        return sessions.values.any { s ->
            val id = s.peerHello?.machineId ?: return@any false
            NearbyTrust.matchesPeerPrefix(id, prefix) && isSessionLive(s)
        }
    }

    fun peers(): List<NearbyEngine.Peer> = sessions.values.mapNotNull { s ->
        val h = s.peerHello ?: return@mapNotNull null
        NearbyEngine.Peer(
            linkKey = s.link.key,
            machineId = h.machineId,
            name = h.name,
            platform = h.platform,
            joined = s.joined,
            authenticated = s.authenticated,
            peerRefused = s.peerReject.isNotBlank(),
            status = if (s.authenticated) "" else s.detail,
        )
    }.sortedBy { it.name }

    private fun isCentralKey(key: String) = key.startsWith("c:")

    private fun shortId(id: String) = if (id.length <= 8) id else id.take(8)

    fun isSessionLive(s: Session): Boolean =
        isLinkConnected(s.link.key) && (now() - s.lastRxMs < NearbyTrust.STALE_MS)

    private fun setAuthenticated(s: Session, value: Boolean) {
        val prev = s.authenticated
        s.authenticated = value
        if (prev != value) {
            log("mutual-state ${s.link.key} peer=${shortId(s.peerHello?.machineId.orEmpty())} mutual=$value")
        }
    }

    fun onLinkOpen(link: NearbyEngine.Link) {
        val s = Session(link, now())
        sessions[link.key] = s
        val hello = NearbyHello(
            machineId = store.selfId(),
            name = store.selfName(),
            platform = "android",
            publicKey = store.selfPublicKey(),
            eph = NearbyB64.enc(s.eph.publicKey),
            nonce = NearbyB64.enc(NearbyCrypto.randomBytes(16)),
            lan = store.localIpv4(),
            port = 8780,
            shareOn = store.shareOn(),
        )
        s.selfHello = hello
        log("open ${link.key} self=${shortId(hello.machineId)} pub=${hello.publicKey.isNotBlank()}")
        sendRaw(s, NearbyFraming.KIND_JSON, hello.toJson().toString().toByteArray(Charsets.UTF_8))
    }

    fun onLinkClosed(key: String) {
        val removed = sessions.remove(key)
        if (removed != null) {
            removed.polling = false
            removed.doneSignals.values.forEach { it.countDown() }
            removed.lanServers.values.forEach { runCatching { it.close() } }
            removed.lanServers.clear()
            log("close $key peer=${shortId(removed.peerHello?.machineId.orEmpty())}")
            onChanged()
        }
    }

    /** Drop every session (called when Nearby BLE stops so no zombie sessions survive across restarts). */
    fun clearAll() {
        val all = sessions.values.toList()
        sessions.clear()
        for (s in all) {
            s.polling = false
            s.doneSignals.values.forEach { it.countDown() }
            s.lanServers.values.forEach { runCatching { it.close() } }
            s.lanServers.clear()
            runCatching { s.link.close() }
        }
        if (all.isNotEmpty()) {
            log("clear-all count=${all.size}")
            onChanged()
        }
    }

    /** Reassemble a frame; returns (session, kind, bytes) when a full message is ready. */
    fun acceptFrame(key: String, frame: ByteArray): Triple<Session, Int, ByteArray>? {
        val s = sessions[key] ?: return null
        s.lastRxMs = now()
        val done = synchronized(s.lock) { s.reasm.accept(frame) } ?: return null
        return Triple(s, done.first, done.second)
    }

    /** Synchronous receive for tests and direct callers. */
    fun onLinkBytes(key: String, frame: ByteArray) {
        val ready = acceptFrame(key, frame) ?: return
        handleMessage(ready.first, ready.second, ready.third)
    }

    fun sendRaw(s: Session, kind: Int, bytes: ByteArray) {
        val id = synchronized(s.lock) { (s.msgId++ and 0xFFFF) }
        for (f in NearbyFraming.fragment(id, kind, bytes, s.link.maxFrame)) s.link.send(kind, f)
    }

    fun sendSealed(s: Session, o: JSONObject) {
        val key = s.key ?: return
        sendRaw(s, NearbyFraming.KIND_JSON, NearbyCrypto.seal(key, o.toString().toByteArray(Charsets.UTF_8)))
    }

    fun handleMessage(s: Session, kind: Int, bytes: ByteArray) {
        if (sessions[s.link.key] !== s) return
        s.lastRxMs = now()
        if (kind == NearbyFraming.KIND_CHUNK) { onChunk(s, bytes); return }
        if (s.key == null) {
            val hello = runCatching { NearbyHello.fromJson(JSONObject(String(bytes, Charsets.UTF_8))) }.getOrNull()
            if (hello == null) {
                log("drop pre-hello non-hello on ${s.link.key} (${bytes.size}B)")
                return
            }
            onHello(s, hello)
            return
        }
        val plain = NearbyCrypto.open(s.key!!, bytes)
        if (plain == null) {
            log("open failed on ${s.link.key} (${bytes.size}B)")
            return
        }
        val o = runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull() ?: return
        val t = o.optString("t")
        when (t) {
            "ping" -> onPing(s, o)
            "pong" -> onPong(s, o)
            "auth" -> onAuth(s, o)
            "auth-ok" -> onAuthOk(s, o)
            "auth-reject" -> onAuthReject(s, o)
            "reciprocal" -> onReciprocal(s, o)
            "error" -> onSay(o.optString("error").ifBlank { "The other device refused." })
            else -> onAppMessage(s, t, o)
        }
    }

    private fun onPing(s: Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        sendSealed(s, JSONObject().put("t", "pong").put("ts", o.optLong("ts")))
        log("pong-out ${s.link.key} -> ${shortId(peer.machineId)}")
    }

    private fun onPong(s: Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        log("pong-in ${s.link.key} peer=${shortId(peer.machineId)}")
    }

    private fun onHello(s: Session, peer: NearbyHello) {
        val me = s.selfHello ?: return
        if (peer.machineId == me.machineId) {
            log("self-link close ${s.link.key}")
            sessions.remove(s.link.key, s)
            s.link.close()
            return
        }
        onPeerIdentified(s.link.key, peer.machineId)
        val peerEph = NearbyB64.dec(peer.eph)
        if (peerEph == null) {
            log("bad peer eph on ${s.link.key}")
            return
        }
        val t = NearbyCrypto.transcript(me, peer)
        val shared = runCatching { NearbyCrypto.agree(s.eph.privateKey, peerEph) }.getOrNull()
        if (shared == null) {
            log("x25519 agree failed on ${s.link.key}")
            return
        }

        // Duplicate-link resolution (3.40.5 / 3.40.6): never let a stale/dead session beat a fresh one,
        // ALWAYS keep a live authenticated session, and use the deterministic canonical tie-breaker
        // between two live unauthenticated sessions.
        val existing = sessions.values.firstOrNull { it !== s && it.peerHello?.machineId == peer.machineId }
        if (existing != null) {
            val live = isSessionLive(existing)
            val age = now() - existing.lastRxMs
            val decision = NearbyTrust.dupDecision(
                selfId = me.machineId,
                peerId = peer.machineId,
                existingIsCentral = isCentralKey(existing.link.key),
                existingLive = live,
                existingAuthenticated = existing.authenticated,
                newIsCentral = isCentralKey(s.link.key),
            )
            if (decision.replaceExisting) {
                log("dup-replace reason=${decision.reason} peer=${shortId(peer.machineId)} drop=${existing.link.key}(age=${age}ms) keep=${s.link.key}")
                sessions.remove(existing.link.key, existing)
                existing.polling = false
                existing.doneSignals.values.forEach { it.countDown() }
                onDupDrop(existing.link.key, peer.machineId)
                existing.link.close()
            } else {
                log("dup-drop reason=${decision.reason} peer=${shortId(peer.machineId)} keep=${existing.link.key}(age=${age}ms) drop=${s.link.key}")
                sessions.remove(s.link.key, s)
                onDupDrop(s.link.key, peer.machineId)
                s.link.close()
                return
            }
        }

        s.peerHello = peer
        s.transcript = t
        s.key = NearbyCrypto.sessionKey(shared, t)
        s.joined = store.isJoined(peer.machineId)
        val known = store.knownPublicKey(peer.machineId) != null
        val inbound = store.trustedInbound(peer.machineId)
        log("hello ${s.link.key} peer=${shortId(peer.machineId)}(${peer.name}) joined=${s.joined} inbound=$inbound knownKey=$known")
        updateDetail(s)
        if (s.joined || known || inbound) sendAuth(s)
        onChanged()
    }

    fun updateDetail(s: Session) {
        val peer = s.peerHello ?: return
        if (s.authenticated) {
            s.detail = ""
            return
        }
        val known = store.knownPublicKey(peer.machineId) != null
        val trusts = store.isJoined(peer.machineId) || store.trustedInbound(peer.machineId)
        val hasPriv = store.privateKey().isNotBlank()
        s.detail = if (!s.joined && !trusts && s.peerReject.isBlank() && s.localReject.isBlank()) {
            ""
        } else {
            NearbyTrust.detailLine(peer.name, s.peerReject, s.localReject, known, trusts, hasPriv)
        }
    }

    /** Prove this phone's identity to the peer with the device key. Safe to repeat. */
    fun sendAuth(s: Session) {
        val peer = s.peerHello ?: return
        val t = s.transcript ?: return
        if (s.key == null) return
        val priv = store.privateKey()
        if (priv.isBlank()) {
            log("send-auth skip ${s.link.key}: no private key")
            updateDetail(s)
            onChanged()
            return
        }
        val sig = runCatching { NearbyCrypto.sign(priv, NearbyCrypto.authMessage(t, store.selfId(), peer.machineId)) }
            .onFailure { log("send-auth sign failed ${s.link.key}: ${it.message}") }
            .getOrNull() ?: return
        log("send-auth ${s.link.key} -> ${shortId(peer.machineId)}")
        sendSealed(s, JSONObject().put("t", "auth").put("sig", sig))
    }

    /** Checks a peer signature over this link. Returns the refusal reason, or null when it is good. */
    private fun checkPeerAuth(s: Session, sig: String): String? {
        val peer = s.peerHello ?: return NearbyTrust.UNKNOWN_KEY
        val t = s.transcript ?: return NearbyTrust.UNKNOWN_KEY
        val known = store.knownPublicKey(peer.machineId)
        val sigOk = !known.isNullOrBlank() &&
            NearbyCrypto.verify(known, NearbyCrypto.authMessage(t, peer.machineId, store.selfId()), sig)
        val trusts = store.isJoined(peer.machineId) || store.trustedInbound(peer.machineId)
        return NearbyTrust.authRejectReason(known, peer.publicKey, sigOk, trusts)
    }

    private fun onAuth(s: Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        val t = s.transcript ?: return
        val reason = checkPeerAuth(s, o.optString("sig"))
        if (reason != null) {
            log("auth-recv-reject ${s.link.key} peer=${shortId(peer.machineId)} reason=$reason")
            s.localReject = reason
            updateDetail(s)
            sendSealed(s, JSONObject().put("t", "auth-reject").put("reason", reason))
            onChanged()
            return
        }
        s.peerVerified = true
        s.localReject = ""
        setAuthenticated(s, s.peerVerified && s.selfAccepted)
        if (s.authenticated) {
            s.peerReject = ""
            s.detail = ""
        } else {
            updateDetail(s)
        }
        log("auth-recv-ok ${s.link.key} peer=${shortId(peer.machineId)} mutual=${s.authenticated}")
        val priv = store.privateKey()
        if (priv.isNotBlank()) {
            s.sentAuthOk = true
            runCatching {
                sendSealed(s, JSONObject().put("t", "auth-ok").put("sig",
                    NearbyCrypto.sign(priv, NearbyCrypto.authMessage(t, store.selfId(), peer.machineId))))
            }.onFailure { log("auth-ok sign failed ${s.link.key}: ${it.message}") }
        }
        onChanged()
    }

    /** The peer accepted our auth and proved itself back. Same checks as an incoming auth. */
    private fun onAuthOk(s: Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        val t = s.transcript ?: return
        val reason = checkPeerAuth(s, o.optString("sig"))
        if (reason != null) {
            log("auth-ok-recv-reject ${s.link.key} peer=${shortId(peer.machineId)} reason=$reason")
            s.localReject = reason
            updateDetail(s)
            sendSealed(s, JSONObject().put("t", "auth-reject").put("reason", reason))
            onChanged()
            return
        }
        s.peerVerified = true
        s.selfAccepted = true
        setAuthenticated(s, true)
        s.peerReject = ""
        s.localReject = ""
        s.detail = ""
        log("auth-ok-recv-ok ${s.link.key} peer=${shortId(peer.machineId)} mutual=${s.authenticated}")
        if (!s.sentAuthOk) {
            val priv = store.privateKey()
            if (priv.isNotBlank()) {
                s.sentAuthOk = true
                runCatching {
                    sendSealed(s, JSONObject().put("t", "auth-ok").put("sig",
                        NearbyCrypto.sign(priv, NearbyCrypto.authMessage(t, store.selfId(), peer.machineId))))
                }.onFailure { log("auth-ok-reply sign failed ${s.link.key}: ${it.message}") }
            }
        }
        onChanged()
    }

    private fun onAuthReject(s: Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        if (s.authenticated) return
        val reason = o.optString("reason").ifBlank { NearbyTrust.NOT_TRUSTED }
        log("auth-reject-in ${s.link.key} peer=${shortId(peer.machineId)} reason=$reason")
        s.peerReject = reason
        s.joined = store.isJoined(peer.machineId)
        updateDetail(s)
        onChanged()
    }

    /** Local trust changed: refresh every live session and re-send auth where not authenticated. */
    fun trustChanged() {
        for (s in sessions.values) {
            val peer = s.peerHello ?: continue
            if (s.key == null) continue
            s.joined = store.isJoined(peer.machineId)
            val trusts = s.joined || store.trustedInbound(peer.machineId)
            if ((s.authenticated || s.peerVerified) && !trusts) {
                setAuthenticated(s, false)
                s.peerVerified = false
                s.selfAccepted = false
                s.sentAuthOk = false
                log("trust-revoked ${s.link.key} peer=${shortId(peer.machineId)}")
            }
            if (trusts) s.localReject = ""
            updateDetail(s)
            if (NearbyTrust.shouldSendAuth(true, s.authenticated) &&
                (trusts || store.knownPublicKey(peer.machineId) != null)
            ) sendAuth(s)
        }
        onChanged()
    }

    /**
     * Periodic sweep + heartbeat + auth retry (called every ~3 s while Nearby is active, 3.40.5 / 3.40.6):
     * 1. Evict any session that has disconnected or gone silent for >= STALE_MS.
     * 2. Send a sealed ping on live sessions so liveness is continuously confirmed.
     * 3. Re-send auth on live unauthenticated sessions.
     */
    fun heartbeatAndSweep() {
        var dirty = false
        val tNow = now()
        for (s in sessions.values.toList()) {
            val conn = isLinkConnected(s.link.key)
            val age = tNow - s.lastRxMs
            if (!conn || age >= NearbyTrust.STALE_MS) {
                log("stale-evict ${s.link.key} peer=${shortId(s.peerHello?.machineId.orEmpty())} age=${age}ms conn=$conn")
                sessions.remove(s.link.key, s)
                s.polling = false
                s.doneSignals.values.forEach { it.countDown() }
                runCatching { s.link.close() }
                dirty = true
                continue
            }
            val peer = s.peerHello ?: continue
            if (s.key == null) continue
            sendSealed(s, JSONObject().put("t", "ping").put("ts", tNow))
            log("ping-out ${s.link.key} -> ${shortId(peer.machineId)}")

            val wasJoined = s.joined
            s.joined = store.isJoined(peer.machineId)
            val trusts = s.joined || store.trustedInbound(peer.machineId)
            if ((s.authenticated || s.peerVerified) && !trusts) {
                setAuthenticated(s, false)
                s.peerVerified = false
                s.selfAccepted = false
                s.sentAuthOk = false
                dirty = true
            }
            val oldDetail = s.detail
            updateDetail(s)
            if (wasJoined != s.joined || oldDetail != s.detail) dirty = true
            if (NearbyTrust.shouldSendAuth(true, s.authenticated) &&
                (trusts || store.knownPublicKey(peer.machineId) != null)
            ) sendAuth(s)
        }
        if (dirty) onChanged()
    }

    /** Backwards-compatible alias for heartbeatAndSweep(). */
    fun retryUnauthenticated() = heartbeatAndSweep()

    /**
     * Reciprocal grant over the Nearby link: the joiner, now holding a full grant from the host,
     * gives the host a token for the joiner and trusts the host inbound.
     */
    fun offerReciprocal(s: Session, peer: NearbyHello) {
        val priv = store.privateKey().ifBlank { return }
        val existing = store.existingReciprocalToken(peer.machineId)
        val token = if (PhoneShareAuth.looksLikeToken(existing)) existing else PhoneShareAuth.generateToken()
        store.saveReciprocalOutbound(peer.machineId, peer.name, token)
        val issuedAt = Instant.now().toString()
        sendSealed(s, JSONObject().put("t", "reciprocal")
            .put("accessToken", token).put("issuedAt", issuedAt).put("hostKey", store.selfPublicKey())
            .put("signature", MesaJoin.reciprocalSignature(priv, peer.machineId, store.selfId(), token, issuedAt)))
        log("reciprocal-out ${s.link.key} -> ${shortId(peer.machineId)}")
    }

    private fun onReciprocal(s: Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        if (!store.trustedInbound(peer.machineId)) {
            log("reciprocal-reject ${s.link.key}: not trustedInbound")
            return
        }
        val token = o.optString("accessToken")
        if (!PhoneShareAuth.looksLikeToken(token)) return
        val key = store.knownPublicKey(peer.machineId)?.takeIf { it.isNotBlank() } ?: run {
            log("reciprocal-reject ${s.link.key}: no known key")
            return
        }
        if (peer.publicKey.isNotBlank() && peer.publicKey != key) return
        val offered = o.optString("hostKey")
        if (offered.isNotBlank() && offered != key) return
        if (!NearbyCrypto.verify(key, MesaJoin.reciprocalMessage(store.selfId(), peer.machineId, token, o.optString("issuedAt")), o.optString("signature"))) {
            log("reciprocal-reject ${s.link.key}: bad sig")
            return
        }
        store.saveReciprocalInbound(peer.machineId, token, peer.publicKey)
        s.joined = true
        s.localReject = ""
        updateDetail(s)
        log("reciprocal-accept ${s.link.key} peer=${shortId(peer.machineId)}")
        sendAuth(s)
        onChanged()
    }
}
