package com.lordstryfe.drivebay.nearby

import android.content.Context
import com.lordstryfe.drivebay.MesaJoinUi
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.lordstryfe.drivebay.CredentialVault
import com.lordstryfe.drivebay.MediaStoreSaver
import com.lordstryfe.drivebay.MesaJoin
import com.lordstryfe.drivebay.MesaSponsor
import com.lordstryfe.drivebay.MesaVault
import com.lordstryfe.drivebay.PhoneShareAuth
import com.lordstryfe.drivebay.PhoneShareService
import com.lordstryfe.drivebay.PhoneShareStore
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Nearby sessions over Bluetooth LE: hello, session key, join (same proof and signature as the
 * network join, stored by [MesaSponsor] so the usual Approve/Deny notification shows), identity
 * proof for devices that already trust each other, and encrypted file sending.
 */
object NearbyEngine {
    interface Link {
        val key: String
        val maxFrame: Int
        fun send(kind: Int, bytes: ByteArray)
        fun close()
    }

    data class Peer(
        val linkKey: String,
        val machineId: String,
        val name: String,
        val platform: String,
        var joined: Boolean,
        var authenticated: Boolean,
        /** The peer refused our auth (3.40.3), so it does not trust this phone back yet. */
        var peerRefused: Boolean = false,
        var status: String = "",
        var progress: Int = -1,
    )

    interface Listener {
        fun onPeersChanged()
        fun onIncomingFile(offerId: String, fromName: String, fileName: String, size: Long)
        fun onMessage(text: String)
    }

    private class Session(val link: Link) {
        val reasm = NearbyFraming.Reassembler()
        val eph = NearbyCrypto.newEph()
        var selfHello: NearbyHello? = null
        var peerHello: NearbyHello? = null
        var transcript: ByteArray? = null
        var key: ByteArray? = null
        var authenticated = false
        var joined = false
        /** Last reason the peer gave for refusing our auth, or "" (3.40.3). */
        var peerReject = ""
        var msgId = 1
        var pollId = ""
        var pollSecret = ""
        var polling = false
        val incoming = HashMap<Int, Incoming>()
        val offers = HashMap<String, Incoming>()
        val answers = ConcurrentHashMap<Int, Boolean>()
        val lock = Any()
    }

    private class Incoming(val xfer: Int, val name: String, val size: Long, val sha: String, val count: Int, val via: String) {
        val parts = HashMap<Int, ByteArray>()
        var got = 0L
    }

    @Volatile var listener: Listener? = null
    @Volatile private var app: Context? = null
    private val sessions = ConcurrentHashMap<String, Session>()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "drivebay-nearby").apply { isDaemon = true } }
    private var nextXfer = 1

    fun attach(context: Context) { app = context.applicationContext; MesaSponsor.attach(context); watchTrust(context.applicationContext) }

    private fun prefs(c: Context) = c.getSharedPreferences("drivebay_mesa", Context.MODE_PRIVATE)
    fun selfId(): String = app?.let { prefs(it).getString("machineId", "") }.orEmpty()
    private fun selfName(): String = Build.MODEL ?: "Phone"
    private fun privateKey(): String = app?.let { CredentialVault(it).load("mesa-machine-private") }.orEmpty()
    private fun selfPublicKey(): String = app?.let { prefs(it).getString("publicKey", "") }.orEmpty()
    private fun dek(): ByteArray? = app?.let { CredentialVault(it).load("mesa-dek") }?.let { t ->
        runCatching { MesaVault.fromB64(t) }.getOrNull()?.takeIf { it.size == 32 }
    }

    fun peers(): List<Peer> = sessions.values.mapNotNull { s ->
        val h = s.peerHello ?: return@mapNotNull null
        Peer(s.link.key, h.machineId, h.name, h.platform, s.joined, s.authenticated, s.peerReject.isNotBlank())
    }.sortedBy { it.name }

    private fun changed() { listener?.let { l -> runCatching { l.onPeersChanged() } } }
    private fun say(text: String) { listener?.let { l -> runCatching { l.onMessage(text) } } }

    // ---- links ----

    fun onLinkOpen(link: Link) {
        val s = Session(link)
        sessions[link.key] = s
        val hello = NearbyHello(
            machineId = selfId(), name = selfName(), platform = "android", publicKey = selfPublicKey(),
            eph = NearbyB64.enc(s.eph.publicKey), nonce = NearbyB64.enc(NearbyCrypto.randomBytes(16)),
            lan = localIpv4(), port = 8780, shareOn = app?.let { PhoneShareStore(it).enabled() } ?: false,
        )
        s.selfHello = hello
        sendRaw(s, NearbyFraming.KIND_JSON, hello.toJson().toString().toByteArray(Charsets.UTF_8))
    }

    fun onLinkClosed(key: String) {
        sessions.remove(key)?.let { it.polling = false }
        changed()
    }

    fun onLinkBytes(key: String, frame: ByteArray) {
        val s = sessions[key] ?: return
        val done = synchronized(s.lock) { s.reasm.accept(frame) } ?: return
        worker.execute { runCatching { onMessage(s, done.first, done.second) }.onFailure { say("Nearby: " + (it.message ?: "error")) } }
    }

    private fun sendRaw(s: Session, kind: Int, bytes: ByteArray) {
        val id = synchronized(s.lock) { (s.msgId++ and 0xFFFF) }
        for (f in NearbyFraming.fragment(id, kind, bytes, s.link.maxFrame)) s.link.send(kind, f)
    }

    private fun sendSealed(s: Session, o: JSONObject) {
        val key = s.key ?: return
        sendRaw(s, NearbyFraming.KIND_JSON, NearbyCrypto.seal(key, o.toString().toByteArray(Charsets.UTF_8)))
    }

    private fun onMessage(s: Session, kind: Int, bytes: ByteArray) {
        if (kind == NearbyFraming.KIND_CHUNK) { onChunk(s, bytes); return }
        if (s.key == null) {
            val hello = runCatching { NearbyHello.fromJson(JSONObject(String(bytes, Charsets.UTF_8))) }.getOrNull() ?: return
            onHello(s, hello)
            return
        }
        val plain = NearbyCrypto.open(s.key!!, bytes) ?: return
        val o = runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull() ?: return
        when (o.optString("t")) {
            "auth" -> onAuth(s, o)
            "auth-ok" -> onAuthOk(s, o)
            "auth-reject" -> onAuthReject(s, o)
            "reciprocal" -> onReciprocal(s, o)
            "join" -> onJoin(s, o)
            "join-result" -> onJoinResult(s, o)
            "poll" -> onPoll(s, o)
            "poll-result" -> onPollResult(s, o)
            "file-offer" -> onOffer(s, o)
            "file-answer" -> { s.answers[o.optInt("xfer")] = o.optBoolean("accept") }
            "file-done" -> say("Sent.")
            "lan" -> onLanOffer(s, o)
            "error" -> say(o.optString("error").ifBlank { "The other device refused." })
        }
    }

    private fun onHello(s: Session, peer: NearbyHello) {
        val me = s.selfHello ?: return
        if (peer.machineId == me.machineId) { s.link.close(); return }
        val peerEph = NearbyB64.dec(peer.eph) ?: return
        val t = NearbyCrypto.transcript(me, peer)
        val shared = runCatching { NearbyCrypto.agree(s.eph.privateKey, peerEph) }.getOrNull() ?: return
        // Both phones scan and advertise, so the same pair can end up with two links. Keep the first.
        val dup = sessions.values.any { it !== s && it.peerHello?.machineId == peer.machineId }
        if (dup) { s.link.close(); return }
        s.peerHello = peer
        s.transcript = t
        s.key = NearbyCrypto.sessionKey(shared, t)
        s.joined = isJoined(peer.machineId)
        // Already trust each other? Prove identity with the device key.
        if (s.joined || knownPublicKey(peer.machineId) != null || trustedInbound(peer.machineId)) sendAuth(s)
        changed()
    }

    private fun isJoined(id: String): Boolean {
        val c = app ?: return false
        return CredentialVault(c).load("link-" + id).orEmpty().isNotBlank()
    }

    private fun trustedInbound(id: String): Boolean {
        val c = app ?: return false
        return PhoneShareStore(c).snapshot().any { it.machineId == id && it.scope == "full" }
    }

    /** Device key registered for [id]: saved at an earlier nearby pairing, or in the account machine list. */
    private fun knownPublicKey(id: String): String? {
        val c = app ?: return null
        CredentialVault(c).load("nearby-pub-" + id)?.takeIf { it.isNotBlank() }?.let { return it }
        val text = CredentialVault(c).load("mesa-devices-cache").orEmpty().ifBlank { return null }
        val machines = runCatching { JSONObject(text).optJSONArray("machines") }.getOrNull() ?: return null
        for (i in 0 until machines.length()) {
            val row = machines.optJSONObject(i) ?: continue
            if (row.optString("machineId") == id) return row.optString("publicKey").takeIf { it.isNotBlank() }
        }
        return null
    }

    /** Prove this phone's identity to the peer with the device key. Safe to repeat. */
    private fun sendAuth(s: Session) {
        val peer = s.peerHello ?: return
        val t = s.transcript ?: return
        if (s.key == null) return
        val priv = privateKey().ifBlank { return }
        sendSealed(s, JSONObject().put("t", "auth").put("sig",
            NearbyCrypto.sign(priv, NearbyCrypto.authMessage(t, selfId(), peer.machineId))))
    }

    /** Checks a peer signature over this link. Returns the refusal reason, or null when it is good. */
    private fun checkPeerAuth(s: Session, sig: String): String? {
        val peer = s.peerHello ?: return NearbyTrust.UNKNOWN_KEY
        val t = s.transcript ?: return NearbyTrust.UNKNOWN_KEY
        val known = knownPublicKey(peer.machineId)
        val sigOk = !known.isNullOrBlank() &&
            NearbyCrypto.verify(known, NearbyCrypto.authMessage(t, peer.machineId, selfId()), sig)
        val trusts = isJoined(peer.machineId) || trustedInbound(peer.machineId)
        return NearbyTrust.authRejectReason(known, peer.publicKey, sigOk, trusts)
    }

    private fun onAuth(s: Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        val t = s.transcript ?: return
        val reason = checkPeerAuth(s, o.optString("sig"))
        if (reason != null) {
            // Tell the peer why, so it does not sit on "waiting" forever (3.40.3).
            sendSealed(s, JSONObject().put("t", "auth-reject").put("reason", reason))
            return
        }
        s.authenticated = true
        s.peerReject = ""
        // Answer with our own proof so the peer's session becomes authenticated too.
        val priv = privateKey()
        if (priv.isNotBlank()) {
            sendSealed(s, JSONObject().put("t", "auth-ok").put("sig",
                NearbyCrypto.sign(priv, NearbyCrypto.authMessage(t, selfId(), peer.machineId))))
        }
        changed()
    }

    /** The peer accepted our auth and proved itself back. Same checks as an incoming auth. */
    private fun onAuthOk(s: Session, o: JSONObject) {
        val reason = checkPeerAuth(s, o.optString("sig"))
        if (reason != null) {
            s.peerReject = reason
            changed()
            return
        }
        s.authenticated = true
        s.peerReject = ""
        changed()
    }

    private fun onAuthReject(s: Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        if (s.authenticated) return
        s.peerReject = o.optString("reason").ifBlank { NearbyTrust.NOT_TRUSTED }
        s.joined = isJoined(peer.machineId)
        changed()
    }

    // ---- trust changes (3.40.3) ----

    private val trustListeners = ArrayList<android.content.SharedPreferences.OnSharedPreferenceChangeListener>()
    private var retryThread: Thread? = null
    @Volatile private var screenOpen = false

    /** Watch saved trust (link credentials, nearby keys, trusted pairs) and re-check live sessions when it changes. */
    private fun watchTrust(c: Context) {
        if (trustListeners.isNotEmpty()) return
        val vault = c.getSharedPreferences("drivebay_vault", Context.MODE_PRIVATE)
        val share = c.getSharedPreferences("drivebay_phone_share", Context.MODE_PRIVATE)
        val l1 = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (NearbyTrust.isTrustKey(key)) trustChanged()
        }
        val l2 = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "pairs") trustChanged()
        }
        vault.registerOnSharedPreferenceChangeListener(l1)
        share.registerOnSharedPreferenceChangeListener(l2)
        trustListeners += l1
        trustListeners += l2
    }

    /** Local trust changed: refresh each live session and re-send auth where it is not authenticated. */
    fun trustChanged() = worker.execute {
        for (s in sessions.values) {
            val peer = s.peerHello ?: continue
            if (s.key == null) continue
            s.joined = isJoined(peer.machineId)
            if (s.authenticated && !(s.joined || trustedInbound(peer.machineId))) s.authenticated = false
            if (NearbyTrust.shouldSendAuth(true, s.authenticated)) sendAuth(s)
        }
        changed()
    }

    /** The Nearby screen is open: retry auth every few seconds on sessions that are not authenticated. */
    fun setScreenOpen(open: Boolean) {
        screenOpen = open
        if (!open) return
        synchronized(this) {
            if (retryThread?.isAlive == true) return
            retryThread = thread(name = "drivebay-nearby-reauth", isDaemon = true) {
                while (screenOpen) {
                    Thread.sleep(NearbyTrust.RETRY_MS)
                    if (!screenOpen) break
                    worker.execute {
                        for (s in sessions.values) {
                            val peer = s.peerHello ?: continue
                            if (s.key == null) continue
                            s.joined = isJoined(peer.machineId)
                            if (s.authenticated && !(s.joined || trustedInbound(peer.machineId))) {
                                s.authenticated = false
                                changed()
                            }
                            if (NearbyTrust.shouldSendAuth(true, s.authenticated) &&
                                (s.joined || trustedInbound(peer.machineId) || knownPublicKey(peer.machineId) != null)
                            ) sendAuth(s)
                        }
                    }
                }
            }
        }
    }

    /**
     * Reciprocal grant over the Nearby link, like the network reciprocal offer: the joiner, now holding a
     * full grant from the host, gives the host a token for the joiner and trusts the host inbound.
     */
    private fun offerReciprocal(s: Session, peer: NearbyHello) {
        val c = app ?: return
        val priv = privateKey().ifBlank { return }
        val vault = CredentialVault(c)
        val existing = vault.load("reciprocal-" + peer.machineId).orEmpty()
        val token = if (PhoneShareAuth.looksLikeToken(existing)) existing else PhoneShareAuth.generateToken()
        vault.save("reciprocal-" + peer.machineId, token)
        PhoneShareStore(c).upsertTrustedPair(peer.name, token, peer.machineId)
        val issuedAt = java.time.Instant.now().toString()
        sendSealed(s, JSONObject().put("t", "reciprocal")
            .put("accessToken", token).put("issuedAt", issuedAt).put("hostKey", selfPublicKey())
            .put("signature", MesaJoin.reciprocalSignature(priv, peer.machineId, selfId(), token, issuedAt)))
    }

    private fun onReciprocal(s: Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        val c = app ?: return
        // Only a machine this phone already trusts (gave a full grant to) can offer a reciprocal grant.
        if (!trustedInbound(peer.machineId)) return
        val token = o.optString("accessToken")
        if (!PhoneShareAuth.looksLikeToken(token)) return
        // Only a key we already know counts (saved when the grant was issued), like auth.
        val key = knownPublicKey(peer.machineId)?.takeIf { it.isNotBlank() } ?: return
        if (peer.publicKey.isNotBlank() && peer.publicKey != key) return
        val offered = o.optString("hostKey")
        if (offered.isNotBlank() && offered != key) return
        if (!NearbyCrypto.verify(key, MesaJoin.reciprocalMessage(selfId(), peer.machineId, token, o.optString("issuedAt")), o.optString("signature"))) return
        val vault = CredentialVault(c)
        vault.save("link-" + peer.machineId, token)
        vault.save("link-scope-" + peer.machineId, "full")
        if (peer.publicKey.isNotBlank()) vault.save("nearby-pub-" + peer.machineId, peer.publicKey)
        s.joined = true
        sendAuth(s)
        changed()
    }

    // ---- join ----

    private fun session(linkKey: String) = sessions[linkKey]

    /** Ask to join the nearby device on [linkKey]. Same proof and signature as the network join. */
    fun join(linkKey: String) = worker.execute {
        val s = session(linkKey) ?: return@execute
        val peer = s.peerHello ?: return@execute
        val dek = dek() ?: run { say("Unlock your machine list with your join password first (My devices)."); return@execute }
        val priv = privateKey().ifBlank { say("This phone has no device key yet. Sign in again."); return@execute }
        val me = selfId()
        val secret = MesaJoin.newSecret()
        val t = s.transcript!!
        val req = JSONObject()
            .put("t", "join").put("machineId", me).put("displayName", selfName()).put("secret", secret)
            .put("proof", MesaJoin.proof(dek, peer.machineId, me, secret))
            .put("signature", MesaJoin.signature(priv, peer.machineId, me, secret))
            .put("channel", NearbyCrypto.sign(priv, NearbyCrypto.channelMessage(t, peer.machineId, me, secret)))
        s.pollSecret = secret
        sendSealed(s, req)
        say("Asked " + peer.name + " to join. Approve it on that device.")
    }

    private fun onJoin(s: Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        val t = s.transcript ?: return
        val fromId = o.optString("machineId")
        val secret = o.optString("secret")
        fun refuse(msg: String) = sendSealed(s, JSONObject().put("t", "join-result").put("status", 403).put("error", msg))
        if (fromId != peer.machineId) { refuse("The join request does not match this link."); return }
        // The channel signature ties the request to this Bluetooth link and to the key in the hello.
        if (peer.publicKey.isBlank() || !NearbyCrypto.verify(peer.publicKey, NearbyCrypto.channelMessage(t, selfId(), fromId, secret), o.optString("channel"))) {
            refuse("The nearby link check failed."); return
        }
        val known = knownPublicKey(fromId)
        if (!known.isNullOrBlank() && known != peer.publicKey) { refuse("That machine's device key did not match the account."); return }
        val pairs = app?.let { PhoneShareStore(it) }
        val resp = MesaSponsor.handleJoinRequest(o, pairs)
        val body = runCatching { JSONObject(String(resp.body, Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
        sendSealed(s, JSONObject().put("t", "join-result").put("status", resp.status)
            .put("id", body.optString("id")).put("granted", body.optBoolean("granted")).put("error", body.optString("error")))
    }

    private fun onJoinResult(s: Session, o: JSONObject) {
        if (o.optInt("status") != 200) { say(o.optString("error").ifBlank { "That device did not take the join request." }); return }
        s.pollId = o.optString("id")
        if (s.pollId.isBlank()) return
        s.polling = true
        thread(name = "drivebay-nearby-poll", isDaemon = true) {
            val deadline = System.currentTimeMillis() + 10 * 60 * 1000
            while (s.polling && System.currentTimeMillis() < deadline && sessions[s.link.key] === s) {
                Thread.sleep(2500)
                sendSealed(s, JSONObject().put("t", "poll").put("id", s.pollId).put("secret", s.pollSecret))
            }
            if (s.polling) { s.polling = false; say("Nobody approved this phone in time. Ask again.") }
        }
    }

    private fun onPoll(s: Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        val resp = MesaSponsor.handleJoinPoll(o)
        val body = runCatching { JSONObject(String(resp.body, Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
        val out = JSONObject().put("t", "poll-result").put("status", resp.status)
            .put("missing", body.optBoolean("missing")).put("scope", body.optString("scope"))
            .put("denied", body.optBoolean("denied")).put("error", body.optString("error"))
        val token = body.optString("token")
        if (resp.status == 200 && token.isNotBlank()) {
            // The token only travels sealed with the session key.
            out.put("token", NearbyB64.enc(NearbyCrypto.seal(s.key!!, token.toByteArray(Charsets.UTF_8))))
            out.put("hostSig", NearbyCrypto.sign(privateKey(), NearbyCrypto.grantMessage(s.transcript!!, selfId(), peer.machineId, o.optString("id"))))
            out.put("hostKey", selfPublicKey())
            CredentialVault(app!!).save("nearby-pub-" + peer.machineId, peer.publicKey)
            s.authenticated = true
            s.peerReject = ""
            changed()
        }
        sendSealed(s, out)
        if (resp.status == 200 && token.isNotBlank()) sendAuth(s)
    }

    private fun onPollResult(s: Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        val stopped = MesaJoinUi.pollStopMessage(o.optInt("status"), o.toString(), peer.name)
        if (stopped != null) { s.polling = false; say(stopped); return }
        if (o.optInt("status") != 200) return
        val sealed = NearbyB64.dec(o.optString("token")) ?: return
        val token = NearbyCrypto.open(s.key!!, sealed)?.toString(Charsets.UTF_8) ?: return
        val hostKey = o.optString("hostKey").ifBlank { peer.publicKey }
        if (peer.publicKey.isNotBlank() && hostKey != peer.publicKey) { s.polling = false; say("The approving device key did not match."); return }
        if (!NearbyCrypto.verify(hostKey, NearbyCrypto.grantMessage(s.transcript!!, peer.machineId, selfId(), s.pollId), o.optString("hostSig"))) {
            s.polling = false; say("The approval signature did not check out."); return
        }
        s.polling = false
        val c = app ?: return
        val vault = CredentialVault(c)
        vault.save("link-" + peer.machineId, token)
        vault.save("link-scope-" + peer.machineId, if (o.optString("scope") == "full") "full" else "shares")
        vault.save("nearby-pub-" + peer.machineId, hostKey)
        s.joined = true
        s.authenticated = true
        s.peerReject = ""
        if (o.optString("scope") == "full" || o.optString("scope").isBlank()) runCatching { offerReciprocal(s, peer) }
        sendAuth(s)
        changed()
        say("Joined " + peer.name + ". It shows in My devices once it is reachable over Tailscale or Wi-Fi.")
    }

    // ---- files ----

    fun sendFile(linkKey: String, uri: Uri) = worker.execute {
        val s = session(linkKey) ?: return@execute
        val peer = s.peerHello ?: return@execute
        if (!s.authenticated) { say("Join " + peer.name + " first, or wait until it recognizes this phone."); return@execute }
        val c = app ?: return@execute
        val (name, _) = describe(c, uri)
        val data = c.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: run { say("Could not read that file."); return@execute }
        val xfer = synchronized(this) { nextXfer++ }
        val sha = NearbyCrypto.hex(MessageDigest.getInstance("SHA-256").digest(data))

        // iPhone to Android style on Android too: if the other phone serves WebDAV on the same Wi-Fi, use it.
        val token = CredentialVault(c).load("link-" + peer.machineId).orEmpty()
        if (peer.shareOn && token.isNotBlank()) {
            val host = peer.lan.firstOrNull { reachable(it, peer.port) }
            if (host != null && putDav(host, peer.port, token, name, data)) { say("Sent " + name + " to " + peer.name + " over Wi-Fi."); return@execute }
        }
        if (peer.platform == "android" && fastSend(c, s, peer, xfer, name, data, sha)) {
            progress(s, -1); say("Sent " + name + " to " + peer.name + "."); return@execute
        }
        if (data.size > NearbyChunks.BLE_MAX_BYTES) {
            say(name + " is " + NearbyChunks.sizeText(data.size.toLong()) + ". Bluetooth alone can send up to 25 MB. Put both phones on the same Wi-Fi or hotspot.")
            return@execute
        }
        if (data.size > NearbyChunks.WARN_BYTES) say(name + " is " + NearbyChunks.sizeText(data.size.toLong()) + ". Sending over Bluetooth is slow.")
        val count = NearbyChunks.count(data.size.toLong())
        s.answers.remove(xfer)
        sendSealed(s, JSONObject().put("t", "file-offer").put("xfer", xfer).put("name", name)
            .put("size", data.size).put("sha256", sha).put("count", count).put("via", "ble"))
        val deadline = System.currentTimeMillis() + 120_000
        while (!s.answers.containsKey(xfer) && System.currentTimeMillis() < deadline && sessions[linkKey] === s) Thread.sleep(300)
        val accepted = s.answers.remove(xfer)
        if (accepted != true) { say(if (accepted == false) peer.name + " declined " + name + "." else peer.name + " did not answer."); return@execute }
        for (i in 0 until count) {
            val sealed = NearbyCrypto.seal(s.key!!, NearbyChunks.chunkAt(data, i), NearbyChunks.aad(xfer, i))
            sendRaw(s, NearbyFraming.KIND_CHUNK, NearbyChunks.pack(xfer, i, sealed))
            progress(s, ((i + 1) * 100) / maxOf(1, count))
        }
        progress(s, -1)
        say("Sent " + name + " to " + peer.name + " over Bluetooth.")
    }

    private fun progress(s: Session, p: Int) { s.peerHello?.let { }; lastProgress[s.link.key] = p; changed() }
    val lastProgress = ConcurrentHashMap<String, Int>()

    private fun onOffer(s: Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        if (!s.authenticated) { sendSealed(s, JSONObject().put("t", "error").put("error", "Join this device before sending files.")); return }
        val inc = Incoming(o.optInt("xfer"), NearbyChunks.safeName(o.optString("name")), o.optLong("size"), o.optString("sha256"), o.optInt("count"), o.optString("via"))
        if (inc.size < 0 || inc.size > 2L * 1024 * 1024 * 1024) return
        val offerId = s.link.key + "#" + inc.xfer
        s.offers[offerId] = inc
        val l = listener
        if (l != null) l.onIncomingFile(offerId, peer.name, inc.name, inc.size)
        app?.let { NearbyReceiveNotifier.show(it, offerId, peer.name, inc.name, inc.size) }
    }

    fun answerOffer(offerId: String, accept: Boolean) = worker.execute {
        val linkKey = offerId.substringBeforeLast('#')
        val s = sessions[linkKey] ?: return@execute
        val inc = s.offers[offerId] ?: return@execute
        app?.let { NearbyReceiveNotifier.cancel(it, offerId) }
        if (!accept) { s.offers.remove(offerId); sendSealed(s, JSONObject().put("t", "file-answer").put("xfer", inc.xfer).put("accept", false)); return@execute }
        s.incoming[inc.xfer] = inc
        sendSealed(s, JSONObject().put("t", "file-answer").put("xfer", inc.xfer).put("accept", true))
        if (inc.via == "nearby") NearbyFast.acceptIncoming(s.link.key, inc.xfer)
    }

    private fun onChunk(s: Session, bytes: ByteArray) {
        if (!s.authenticated) return
        val (xfer, index, sealed) = NearbyChunks.unpack(bytes) ?: return
        val inc = s.incoming[xfer] ?: return
        if (index < 0 || index >= inc.count) return
        val plain = NearbyCrypto.open(s.key!!, sealed, NearbyChunks.aad(xfer, index)) ?: run { say("A piece of " + inc.name + " did not decrypt."); return }
        if (inc.parts.put(index, plain) == null) inc.got += plain.size
        progress(s, ((inc.parts.size) * 100) / maxOf(1, inc.count))
        if (inc.parts.size == inc.count) {
            s.incoming.remove(xfer)
            val out = ByteArrayOutputStream()
            for (i in 0 until inc.count) out.write(inc.parts[i])
            finishIncoming(s, inc, out.toByteArray())
        }
    }

    fun finishIncoming(linkKey: String, xfer: Int, data: ByteArray) {
        val s = sessions[linkKey] ?: return
        val inc = s.incoming.remove(xfer) ?: s.offers.values.firstOrNull { it.xfer == xfer } ?: return
        finishIncoming(s, inc, data)
    }

    private fun finishIncoming(s: Session, inc: Incoming, data: ByteArray) {
        progress(s, -1)
        val c = app ?: return
        if (data.size.toLong() != inc.size || NearbyCrypto.hex(MessageDigest.getInstance("SHA-256").digest(data)) != inc.sha) {
            say(inc.name + " arrived damaged. Ask for it again."); return
        }
        val tmp = File.createTempFile("nearby", ".bin", c.cacheDir)
        try {
            tmp.writeBytes(data)
            MediaStoreSaver.save(c, tmp, inc.name, null)
            say("Saved " + inc.name + " from " + (s.peerHello?.name ?: "a nearby device") + " to Downloads/Drivebay.")
        } catch (e: Exception) {
            say("Could not save " + inc.name + ".")
        } finally { tmp.delete() }
        sendSealed(s, JSONObject().put("t", "file-done").put("xfer", inc.xfer))
    }

    /** Offer over BLE (so the receiver is asked), then stream sealed chunks over Nearby Connections. */
    private fun fastSend(c: Context, s: Session, peer: NearbyHello, xfer: Int, name: String, data: ByteArray, sha: String): Boolean {
        val count = NearbyChunks.count(data.size.toLong())
        s.answers.remove(xfer)
        sendSealed(s, JSONObject().put("t", "file-offer").put("xfer", xfer).put("name", name)
            .put("size", data.size).put("sha256", sha).put("count", count).put("via", "nearby"))
        val deadline = System.currentTimeMillis() + 120_000
        while (!s.answers.containsKey(xfer) && System.currentTimeMillis() < deadline && sessions[s.link.key] === s) Thread.sleep(300)
        val accepted = s.answers.remove(xfer)
        if (accepted == false) { say(peer.name + " declined " + name + "."); return true }
        if (accepted != true) return false
        return NearbyFast.trySend(c, s.link.key, peer, s.key!!, xfer, name, data, sha) { p -> progress(s, p) }
    }

    fun linkForMachine(machineId: String): String? = sessions.values.firstOrNull { it.peerHello?.machineId == machineId }?.link?.key

    fun sessionKeyFor(linkKey: String): ByteArray? = sessions[linkKey]?.key
    fun isAuthenticated(linkKey: String) = sessions[linkKey]?.authenticated == true

    // ---- LAN WebDAV ----

    private fun onLanOffer(s: Session, o: JSONObject) { /* reserved: receiver pulls; not used */ }

    private fun reachable(host: String, port: Int): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress(host, port), 1500) }; true
    }.getOrDefault(false)

    private fun putDav(host: String, port: Int, token: String, name: String, data: ByteArray): Boolean = runCatching {
        val h = if (host.contains(":")) "[$host]" else host
        val path = "/" + java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        val conn = URL("http://$h:$port$path").openConnection() as HttpURLConnection
        conn.requestMethod = "PUT"
        conn.doOutput = true
        conn.connectTimeout = 4000
        conn.readTimeout = 60_000
        conn.setRequestProperty("Authorization", "Basic " + Base64.getEncoder().encodeToString(("drivebay:$token").toByteArray()))
        conn.setFixedLengthStreamingMode(data.size)
        conn.outputStream.use { it.write(data) }
        val code = conn.responseCode
        conn.disconnect()
        code in 200..299
    }.getOrDefault(false)

    fun localIpv4(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { n ->
            n.inetAddresses.toList().mapNotNull { a -> a.hostAddress?.substringBefore('%') }
        }.filter { !it.contains(":") && !it.startsWith("100.") }
    }.getOrDefault(emptyList())

    private fun describe(c: Context, uri: Uri): Pair<String, Long> {
        var name = "file"
        var size = -1L
        runCatching {
            c.contentResolver.query(uri, null, null, null, null)?.use { cur ->
                if (cur.moveToFirst()) {
                    val n = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val z = cur.getColumnIndex(OpenableColumns.SIZE)
                    if (n >= 0) name = cur.getString(n) ?: name
                    if (z >= 0 && !cur.isNull(z)) size = cur.getLong(z)
                }
            }
        }
        return NearbyChunks.safeName(name) to size
    }

    @Suppress("unused") private val keep = PhoneShareService::class
}
