package com.lordstryfe.drivebay.nearby

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.lordstryfe.drivebay.CredentialVault
import com.lordstryfe.drivebay.MediaStoreSaver
import com.lordstryfe.drivebay.MesaJoin
import com.lordstryfe.drivebay.MesaJoinUi
import com.lordstryfe.drivebay.MesaSponsor
import com.lordstryfe.drivebay.MesaVault
import com.lordstryfe.drivebay.PhoneShareService
import com.lordstryfe.drivebay.PhoneShareStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Nearby sessions over Bluetooth LE: hello, session key, join (same proof and signature as the
 * network join, stored by [MesaSponsor] so the usual Approve/Deny notification shows), identity
 * proof for devices that already trust each other, and unified offer-gated encrypted file sending
 * across LAN, Bluetooth LE, and Nearby Connections (3.40.7).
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

    @Volatile var listener: Listener? = null
    @Volatile private var app: Context? = null
    /** Single-thread executor strictly for non-blocking protocol frame handling (never block on sendFile!). */
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "drivebay-nearby").apply { isDaemon = true } }
    /** Dedicated executor for file transfers so waiting on file-answer/file-done never starves pings or answers (3.40.6). */
    private val transferWorker = Executors.newCachedThreadPool { r -> Thread(r, "drivebay-nearby-xfer").apply { isDaemon = true } }
    private var nextXfer = 1
    private val trustListeners = ArrayList<android.content.SharedPreferences.OnSharedPreferenceChangeListener>()
    private var retryThread: Thread? = null
    @Volatile private var screenOpen = false
    @Volatile private var bleActive = false

    private val store = object : NearbyStore {
        override fun selfId(): String = this@NearbyEngine.selfId()
        override fun selfName(): String = Build.MODEL ?: "Phone"
        override fun selfPublicKey(): String = app?.let { prefs(it).getString("publicKey", "") }.orEmpty()
        override fun privateKey(): String = app?.let { CredentialVault(it).load("mesa-machine-private") }.orEmpty()
        override fun localIpv4(): List<String> = this@NearbyEngine.localIpv4()
        override fun shareOn(): Boolean = app?.let { PhoneShareStore(it).enabled() } ?: false
        override fun isJoined(peerId: String): Boolean = this@NearbyEngine.isJoined(peerId)
        override fun trustedInbound(peerId: String): Boolean = this@NearbyEngine.trustedInbound(peerId)
        override fun knownPublicKey(peerId: String): String? = this@NearbyEngine.knownPublicKey(peerId)
        override fun existingReciprocalToken(peerId: String): String =
            app?.let { CredentialVault(it).load("reciprocal-$peerId") }.orEmpty()
        override fun saveReciprocalOutbound(peerId: String, peerName: String, token: String) {
            val c = app ?: return
            CredentialVault(c).save("reciprocal-$peerId", token)
            PhoneShareStore(c).upsertTrustedPair(peerName, token, peerId)
        }
        override fun saveReciprocalInbound(peerId: String, token: String, peerPublicKey: String) {
            val c = app ?: return
            val vault = CredentialVault(c)
            vault.save("link-$peerId", token)
            vault.save("link-scope-$peerId", "full")
            if (peerPublicKey.isNotBlank()) vault.save("nearby-pub-$peerId", peerPublicKey)
        }
    }

    private val core = NearbyCore(
        store = store,
        log = { NearbyLog.add(it) },
        onChanged = { changed() },
        onSay = { say(it) },
        onChunk = { s, bytes -> onChunk(s, bytes) },
        onAppMessage = { s, t, o -> onAppMessage(s, t, o) },
        isLinkConnected = { key -> NearbyBle.isConnected(key) },
        onPeerIdentified = { linkKey, peerId -> NearbyBle.notePeerAddress(linkKey, peerId) },
        onDupDrop = { linkKey, _ -> NearbyBle.noteDupDrop(linkKey) },
    )

    fun attach(context: Context) {
        app = context.applicationContext
        MesaSponsor.attach(context)
        watchTrust(context.applicationContext)
    }

    private fun prefs(c: Context) = c.getSharedPreferences("drivebay_mesa", Context.MODE_PRIVATE)
    fun selfId(): String = app?.let { prefs(it).getString("machineId", "") }.orEmpty()
    private fun selfName(): String = Build.MODEL ?: "Phone"
    private fun privateKey(): String = app?.let { CredentialVault(it).load("mesa-machine-private") }.orEmpty()
    private fun selfPublicKey(): String = app?.let { prefs(it).getString("publicKey", "") }.orEmpty()
    private fun dek(): ByteArray? = app?.let { CredentialVault(it).load("mesa-dek") }?.let { t ->
        runCatching { MesaVault.fromB64(t) }.getOrNull()?.takeIf { it.size == 32 }
    }

    fun peers(): List<Peer> = core.peers()

    fun hasLiveSessionForPrefix(prefix: String): Boolean = core.hasLiveSessionForPrefix(prefix)

    private fun changed() { listener?.let { l -> runCatching { l.onPeersChanged() } } }
    private fun say(text: String) { listener?.let { l -> runCatching { l.onMessage(text) } } }

    // ---- links ----

    fun onLinkOpen(link: Link) {
        core.onLinkOpen(link)
    }

    fun onLinkClosed(key: String) {
        core.onLinkClosed(key)
    }

    fun clearAllSessions() {
        core.clearAll()
    }

    fun onLinkBytes(key: String, frame: ByteArray) {
        val ready = core.acceptFrame(key, frame) ?: return
        worker.execute {
            runCatching { core.handleMessage(ready.first, ready.second, ready.third) }
                .onFailure {
                    NearbyLog.add("msg error ${ready.first.link.key}: ${it.message}")
                    say("Nearby: " + (it.message ?: "error"))
                }
        }
    }

    private fun onAppMessage(s: NearbyCore.Session, t: String, o: JSONObject) {
        when (t) {
            "join" -> onJoin(s, o)
            "join-result" -> onJoinResult(s, o)
            "poll" -> onPoll(s, o)
            "poll-result" -> onPollResult(s, o)
            "file-offer" -> onOffer(s, o)
            "file-answer" -> {
                val xfer = o.optInt("xfer")
                val accept = o.optBoolean("accept")
                val lanPort = o.optInt("lanPort", 0)
                val hostsArr = o.optJSONArray("lanHosts")
                val lanHosts = mutableListOf<String>()
                if (hostsArr != null) {
                    for (i in 0 until hostsArr.length()) {
                        val h = hostsArr.optString(i).trim()
                        if (h.isNotBlank()) lanHosts += h
                    }
                }
                NearbyLog.add("offer-answer-in ${s.link.key} peer=${s.peerHello?.machineId?.take(8).orEmpty()} xfer=$xfer accept=$accept lanPort=$lanPort hosts=${lanHosts.size}")
                s.offerAnswers[xfer] = NearbyCore.OfferAnswer(accept, lanHosts, lanPort)
                s.answers[xfer] = accept
            }
            "file-done" -> {
                val xfer = o.optInt("xfer")
                val size = o.optLong("size", -1L)
                val sha = o.optString("sha256", "")
                NearbyLog.add("file-done-in ${s.link.key} xfer=$xfer size=$size sha=${sha.take(12)}")
                core.recordFileDone(s, xfer, size, sha)
            }
            "lan" -> onLanOffer(s, o)
        }
    }

    private fun isJoined(id: String): Boolean {
        val c = app ?: return false
        return CredentialVault(c).load("link-$id").orEmpty().isNotBlank()
    }

    private fun trustedInbound(id: String): Boolean {
        val c = app ?: return false
        return PhoneShareStore(c).snapshot().any { it.machineId == id && NearbyTrust.isTrustedInboundScope(it.scope) }
    }

    /** Device key registered for [id]: saved at an earlier nearby pairing, or in the account machine list. */
    private fun knownPublicKey(id: String): String? {
        val c = app ?: return null
        CredentialVault(c).load("nearby-pub-$id")?.takeIf { it.isNotBlank() }?.let { return it }
        val text = CredentialVault(c).load("mesa-devices-cache").orEmpty().ifBlank { return null }
        return NearbyTrust.extractPublicKeyFromDevicesCache(text, id) { row ->
            dek()?.let { MesaVault.decryptDirectory(it, row) }
        }
    }

    // ---- trust changes & heartbeat (3.40.3 - 3.40.7) ----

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

    fun trustChanged() = worker.execute {
        runCatching { core.trustChanged() }
            .onFailure { NearbyLog.add("trustChanged error: ${it.message}") }
    }

    fun setScreenOpen(open: Boolean) {
        screenOpen = open
        if (open) ensureHeartbeatLoop()
    }

    fun setBleActive(active: Boolean) {
        bleActive = active
        if (active) ensureHeartbeatLoop()
    }

    private fun ensureHeartbeatLoop() {
        synchronized(this) {
            if (retryThread?.isAlive == true) return
            retryThread = thread(name = "drivebay-nearby-reauth", isDaemon = true) {
                while (screenOpen || bleActive) {
                    Thread.sleep(NearbyTrust.HEARTBEAT_MS)
                    if (!screenOpen && !bleActive) break
                    worker.execute {
                        runCatching { core.heartbeatAndSweep() }
                            .onFailure { NearbyLog.add("heartbeat error: ${it.message}") }
                    }
                }
            }
        }
    }

    // ---- join ----

    private fun session(linkKey: String) = core.session(linkKey)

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
        core.sendSealed(s, req)
        NearbyLog.add("join-out ${s.link.key} -> ${peer.machineId.take(8)}")
        say("Asked " + peer.name + " to join. Approve it on that device.")
    }

    private fun onJoin(s: NearbyCore.Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        val t = s.transcript ?: return
        val fromId = o.optString("machineId")
        val secret = o.optString("secret")
        fun refuse(msg: String) = core.sendSealed(s, JSONObject().put("t", "join-result").put("status", 403).put("error", msg))
        if (fromId != peer.machineId) { refuse("The join request does not match this link."); return }
        if (peer.publicKey.isBlank() || !NearbyCrypto.verify(peer.publicKey, NearbyCrypto.channelMessage(t, selfId(), fromId, secret), o.optString("channel"))) {
            refuse("The nearby link check failed."); return
        }
        val known = knownPublicKey(fromId)
        if (!known.isNullOrBlank() && known != peer.publicKey) { refuse("That machine's device key did not match the account."); return }
        val pairs = app?.let { PhoneShareStore(it) }
        val resp = MesaSponsor.handleJoinRequest(o, pairs)
        val body = runCatching { JSONObject(String(resp.body, Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
        NearbyLog.add("join-in ${s.link.key} from=${fromId.take(8)} status=${resp.status} granted=${body.optBoolean("granted")}")
        core.sendSealed(s, JSONObject().put("t", "join-result").put("status", resp.status)
            .put("id", body.optString("id")).put("granted", body.optBoolean("granted")).put("error", body.optString("error")))
    }

    private fun onJoinResult(s: NearbyCore.Session, o: JSONObject) {
        if (o.optInt("status") != 200) { say(o.optString("error").ifBlank { "That device did not take the join request." }); return }
        s.pollId = o.optString("id")
        if (s.pollId.isBlank()) return
        s.polling = true
        thread(name = "drivebay-nearby-poll", isDaemon = true) {
            val deadline = System.currentTimeMillis() + 10 * 60 * 1000
            while (s.polling && System.currentTimeMillis() < deadline && core.sessions[s.link.key] === s) {
                Thread.sleep(2500)
                core.sendSealed(s, JSONObject().put("t", "poll").put("id", s.pollId).put("secret", s.pollSecret))
            }
            if (s.polling) { s.polling = false; say("Nobody approved this phone in time. Ask again.") }
        }
    }

    private fun onPoll(s: NearbyCore.Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        val resp = MesaSponsor.handleJoinPoll(o)
        val body = runCatching { JSONObject(String(resp.body, Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
        val out = JSONObject().put("t", "poll-result").put("status", resp.status)
            .put("missing", body.optBoolean("missing")).put("scope", body.optString("scope"))
            .put("denied", body.optBoolean("denied")).put("error", body.optString("error"))
        val token = body.optString("token")
        if (resp.status == 200 && token.isNotBlank()) {
            out.put("token", NearbyB64.enc(NearbyCrypto.seal(s.key!!, token.toByteArray(Charsets.UTF_8))))
            out.put("hostSig", NearbyCrypto.sign(privateKey(), NearbyCrypto.grantMessage(s.transcript!!, selfId(), peer.machineId, o.optString("id"))))
            out.put("hostKey", selfPublicKey())
            CredentialVault(app!!).save("nearby-pub-" + peer.machineId, peer.publicKey)
            s.authenticated = true
            s.peerReject = ""
            s.localReject = ""
            s.detail = ""
            NearbyLog.add("poll-granted ${s.link.key} peer=${peer.machineId.take(8)}")
            changed()
        }
        core.sendSealed(s, out)
        if (resp.status == 200 && token.isNotBlank()) core.sendAuth(s)
    }

    private fun onPollResult(s: NearbyCore.Session, o: JSONObject) {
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
        s.localReject = ""
        s.detail = ""
        NearbyLog.add("poll-joined ${s.link.key} peer=${peer.machineId.take(8)}")
        if (o.optString("scope") == "full" || o.optString("scope").isBlank()) runCatching { core.offerReciprocal(s, peer) }
        core.sendAuth(s)
        changed()
        say("Joined " + peer.name + ". It shows in My devices once it is reachable over Tailscale or Wi-Fi.")
    }

    // ---- files (3.40.7: EVERY transport goes offer -> Accept -> encrypted transfer -> verified file-done) ----

    fun sendFile(linkKey: String, uri: Uri) {
        val peerId = session(linkKey)?.peerHello?.machineId.orEmpty()
        sendFileInternal(linkKey = linkKey, machineId = peerId, peerNameHint = "", uri = uri)
    }

    fun sendFileForMachine(machineId: String, uri: Uri, peerNameHint: String = "") {
        sendFileInternal(linkKey = "", machineId = machineId, peerNameHint = peerNameHint, uri = uri)
    }

    private fun sendFileInternal(linkKey: String, machineId: String, peerNameHint: String, uri: Uri) = transferWorker.execute {
        try {
            val s = (if (machineId.isNotBlank()) core.sessionForPeer(machineId) else null)
                ?: (if (linkKey.isNotBlank()) session(linkKey) else null)
            if (s == null) {
                NearbyLog.add("send-refused peer=${machineId.take(8)} link=$linkKey reason=no-session")
                say("Not connected to ${peerNameHint.ifBlank { "that device" }}. Wait for Trusted and try again.")
                return@execute
            }
            val peer = s.peerHello
            if (peer == null) {
                NearbyLog.add("send-refused ${s.link.key} reason=no-peer-hello")
                say("Still connecting to ${peerNameHint.ifBlank { "that device" }}. Try again in a moment.")
                return@execute
            }
            if (!s.authenticated) {
                NearbyLog.add("send-refused ${s.link.key} peer=${peer.machineId.take(8)} reason=not-authenticated detail=${s.detail}")
                say(s.detail.ifBlank { "Join " + peer.name + " first, or wait until it shows Trusted." })
                return@execute
            }
            val c = app ?: run {
                NearbyLog.add("send-refused ${s.link.key} reason=no-context")
                say("App context unavailable.")
                return@execute
            }
            val (name, _) = describe(c, uri)
            val data = try {
                c.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            } catch (e: Exception) {
                NearbyLog.add("send-fail ${s.link.key} peer=${peer.machineId.take(8)} reason=read-error:${e.javaClass.simpleName}:${e.message}")
                say("Could not read $name: ${e.message ?: e.javaClass.simpleName}")
                return@execute
            }
            if (data == null) {
                NearbyLog.add("send-fail ${s.link.key} peer=${peer.machineId.take(8)} reason=null-stream name=$name")
                say("Could not open $name.")
                return@execute
            }
            val xfer = synchronized(this) { nextXfer++ }
            val sha = NearbyCrypto.hex(MessageDigest.getInstance("SHA-256").digest(data))
            val count = NearbyChunks.count(data.size.toLong())
            val preferredVia = if (data.size > NearbyChunks.BLE_MAX_BYTES && peer.platform == "android") "nearby" else "lan-or-ble"

            // Step 1: ALWAYS send file-offer over the authenticated BLE session and wait for Accept.
            NearbyLog.add("send-start ${s.link.key} peer=${peer.machineId.take(8)} xfer=$xfer transport=$preferredVia name=$name size=${data.size}")
            s.answers.remove(xfer)
            s.offerAnswers.remove(xfer)
            s.doneResults.remove(xfer)
            core.sendSealed(s, JSONObject().put("t", "file-offer").put("xfer", xfer).put("name", name)
                .put("size", data.size).put("sha256", sha).put("count", count).put("via", preferredVia))
            NearbyLog.add("offer-out ${s.link.key} peer=${peer.machineId.take(8)} xfer=$xfer via=$preferredVia size=${data.size} count=$count")

            val answer = awaitOfferAnswer(s, xfer)
            if (answer == null) {
                val why = if (core.sessions[s.link.key] !== s) "link-closed-waiting-answer" else "answer-timeout"
                NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=$why")
                say(if (why == "link-closed-waiting-answer") "Lost Bluetooth link to ${peer.name} while waiting for Accept." else "${peer.name} did not answer.")
                return@execute
            }
            if (!answer.accept) {
                NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=declined")
                say(peer.name + " declined " + name + ".")
                return@execute
            }

            // Step 2: Prepare verified file-done latch before transferring on any transport.
            val doneLatch = CountDownLatch(1)
            s.doneSignals[xfer] = doneLatch
            try {
                // Transport A: Ephemeral encrypted LAN TCP socket opened by receiver on Accept.
                if (answer.lanPort > 0 && answer.lanHosts.isNotEmpty()) {
                    val lanOk = sendOverLan(s, peer, xfer, name, data, sha, answer.lanHosts, answer.lanPort, doneLatch)
                    if (lanOk) return@execute
                }

                // Transport B: BLE chunks for files up to 25 MB (uses the same accepted xfer, no re-prompt).
                if (data.size <= NearbyChunks.BLE_MAX_BYTES) {
                    if (data.size > NearbyChunks.WARN_BYTES) {
                        say(name + " is " + NearbyChunks.sizeText(data.size.toLong()) + ". Sending over Bluetooth…")
                    }
                    sendBleChunks(s, peer, xfer, name, data, sha, doneLatch)
                    return@execute
                }

                // Transport C: Google Nearby Connections for files > 25 MB on Android-to-Android when LAN wasn't reachable.
                if (peer.platform == "android") {
                    val fastSent = NearbyFast.trySend(c, s.link.key, peer, s.key!!, xfer, name, data, sha) { p -> progress(s, p) }
                    val confirmed = fastSent && doneLatch.await(30, TimeUnit.SECONDS) &&
                        core.verifyTransferConfirmation(s, xfer, data.size.toLong(), sha)
                    progress(s, -1)
                    if (confirmed) {
                        NearbyLog.add("send-done ${s.link.key} xfer=$xfer transport=nearby size=${data.size}")
                        say("Sent " + name + " to " + peer.name + ".")
                    } else {
                        val reason = if (!fastSent) "fast-transfer-failed" else "unconfirmed-file-done"
                        NearbyLog.add("send-fail ${s.link.key} xfer=$xfer transport=nearby reason=$reason")
                        say("Could not send $name to ${peer.name} (Wi-Fi and Nearby fast transfer failed).")
                    }
                    return@execute
                }

                progress(s, -1)
                NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=too-large-for-ble size=${data.size}")
                say(name + " is " + NearbyChunks.sizeText(data.size.toLong()) + ". Put both phones on the same Wi-Fi to send files over 25 MB.")
            } finally {
                s.doneSignals.remove(xfer)
            }
        } catch (e: Exception) {
            NearbyLog.add("send-fail peer=${machineId.take(8)} reason=exception:${e.javaClass.simpleName}:${e.message}")
            say("Send failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun awaitOfferAnswer(s: NearbyCore.Session, xfer: Int): NearbyCore.OfferAnswer? {
        val deadline = System.currentTimeMillis() + 120_000
        while (!s.offerAnswers.containsKey(xfer) && !s.answers.containsKey(xfer) &&
            System.currentTimeMillis() < deadline && core.sessions[s.link.key] === s
        ) {
            Thread.sleep(150)
        }
        val full = s.offerAnswers.remove(xfer)
        val bool = s.answers.remove(xfer)
        return full ?: bool?.let { NearbyCore.OfferAnswer(it) }
    }

    /**
     * Send AES-256-GCM encrypted chunks to the receiver's ephemeral LAN TCP socket and require a
     * verified BLE file-done(size, sha256) before returning true (3.40.7).
     */
    private fun sendOverLan(
        s: NearbyCore.Session,
        peer: NearbyHello,
        xfer: Int,
        name: String,
        data: ByteArray,
        sha: String,
        hosts: List<String>,
        port: Int,
        doneLatch: CountDownLatch,
    ): Boolean {
        val key = s.key ?: return false
        val count = NearbyChunks.count(data.size.toLong())
        for (host in hosts) {
            val target = "$host:$port"
            NearbyLog.add("lan-connect xfer=$xfer target=$target")
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, port), 3000)
                socket.soTimeout = 30_000
                NearbyLog.add("lan-connected xfer=$xfer target=$target")
                val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 * 1024))
                val inp = DataInputStream(BufferedInputStream(socket.getInputStream()))
                out.writeInt(xfer)
                out.writeInt(count)
                var totalWritten = 8L
                var lastDecile = 0
                for (i in 0 until count) {
                    val sealed = NearbyCrypto.seal(key, NearbyChunks.chunkAt(data, i), NearbyChunks.aad(xfer, i))
                    out.writeInt(sealed.size)
                    out.write(sealed)
                    totalWritten += 4L + sealed.size
                    val pct = ((i + 1) * 100) / maxOf(1, count)
                    progress(s, pct)
                    if (pct / 10 > lastDecile) {
                        lastDecile = pct / 10
                        NearbyLog.add("send-progress xfer=$xfer transport=lan pct=$pct")
                    }
                }
                out.flush()
                NearbyLog.add("lan-sent xfer=$xfer target=$target bytes=$totalWritten")
                val resp = runCatching { inp.readUTF() }.getOrElse { "eof:${it.javaClass.simpleName}" }
                NearbyLog.add("lan-resp xfer=$xfer target=$target resp=$resp")
                runCatching { socket.close() }
                if (resp != "OK") {
                    NearbyLog.add("lan-fail xfer=$xfer target=$target reason=bad-resp:$resp")
                    progress(s, -1)
                    continue
                }
                val gotDone = doneLatch.await(30, TimeUnit.SECONDS)
                val verified = gotDone && core.verifyTransferConfirmation(s, xfer, data.size.toLong(), sha)
                progress(s, -1)
                if (verified) {
                    NearbyLog.add("send-done ${s.link.key} xfer=$xfer transport=lan size=${data.size}")
                    say("Sent " + name + " to " + peer.name + " over Wi-Fi.")
                    return true
                }
                val done = s.doneResults[xfer]
                val why = if (!gotDone) "no-file-done" else "done-mismatch(got=${done?.size},want=${data.size})"
                NearbyLog.add("lan-fail xfer=$xfer target=$target reason=$why")
            } catch (e: Exception) {
                NearbyLog.add("lan-fail xfer=$xfer target=$target reason=${e.javaClass.simpleName}:${e.message}")
                runCatching { socket.close() }
                progress(s, -1)
            }
        }
        NearbyLog.add("send-fallback ${s.link.key} xfer=$xfer from=lan to=ble")
        return false
    }

    private fun sendBleChunks(
        s: NearbyCore.Session,
        peer: NearbyHello,
        xfer: Int,
        name: String,
        data: ByteArray,
        sha: String,
        doneLatch: CountDownLatch,
    ) {
        val key = s.key ?: run {
            NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=no-session-key")
            say("Session key missing for ${peer.name}.")
            return
        }
        val count = NearbyChunks.count(data.size.toLong())
        var lastDecile = 0
        for (i in 0 until count) {
            if (core.sessions[s.link.key] !== s) {
                progress(s, -1)
                NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=link-closed chunk=$i/$count")
                say("Lost Bluetooth connection to ${peer.name} while sending $name.")
                return
            }
            val sealed = NearbyCrypto.seal(key, NearbyChunks.chunkAt(data, i), NearbyChunks.aad(xfer, i))
            core.sendRaw(s, NearbyFraming.KIND_CHUNK, NearbyChunks.pack(xfer, i, sealed))
            val pct = ((i + 1) * 100) / maxOf(1, count)
            progress(s, pct)
            if (pct / 10 > lastDecile) {
                lastDecile = pct / 10
                NearbyLog.add("send-progress xfer=$xfer transport=ble pct=$pct")
            }
        }
        val confirmed = doneLatch.await(60, TimeUnit.SECONDS)
        val verified = confirmed && core.verifyTransferConfirmation(s, xfer, data.size.toLong(), sha)
        progress(s, -1)
        if (verified && core.sessions[s.link.key] === s) {
            NearbyLog.add("send-done ${s.link.key} xfer=$xfer transport=ble size=${data.size}")
            say("Sent " + name + " to " + peer.name + " over Bluetooth.")
        } else if (core.sessions[s.link.key] !== s) {
            NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=link-closed-before-done")
            say("Bluetooth disconnected before ${peer.name} confirmed saving $name.")
        } else if (!confirmed) {
            NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=done-timeout")
            say("Sent $name to ${peer.name}, but got no save confirmation.")
        } else {
            val done = s.doneResults[xfer]
            NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=done-mismatch(got=${done?.size},want=${data.size})")
            say("${peer.name} reported a size or checksum mismatch for $name.")
        }
    }

    private fun progress(s: NearbyCore.Session, p: Int) { lastProgress[s.link.key] = p; changed() }
    val lastProgress = ConcurrentHashMap<String, Int>()

    private fun onOffer(s: NearbyCore.Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        if (!s.authenticated) {
            NearbyLog.add("offer-in-reject ${s.link.key} peer=${peer.machineId.take(8)} reason=not-authenticated")
            core.sendSealed(s, JSONObject().put("t", "error").put("error", "Join this device before sending files."))
            return
        }
        val inc = NearbyCore.Incoming(o.optInt("xfer"), NearbyChunks.safeName(o.optString("name")), o.optLong("size"), o.optString("sha256"), o.optInt("count"), o.optString("via"))
        if (inc.size < 0 || inc.size > 2L * 1024 * 1024 * 1024) {
            NearbyLog.add("offer-in-reject ${s.link.key} xfer=${inc.xfer} reason=bad-size size=${inc.size}")
            return
        }
        val offerId = s.link.key + "#" + inc.xfer
        s.offers[offerId] = inc
        NearbyLog.add("offer-in ${s.link.key} peer=${peer.machineId.take(8)} xfer=${inc.xfer} via=${inc.via} name=${inc.name} size=${inc.size} count=${inc.count}")
        val l = listener
        if (l != null) l.onIncomingFile(offerId, peer.name, inc.name, inc.size)
        app?.let { NearbyReceiveNotifier.show(it, offerId, peer.name, inc.name, inc.size) }
    }

    fun answerOffer(offerId: String, accept: Boolean) = worker.execute {
        val linkKey = offerId.substringBeforeLast('#')
        val s = core.sessions[linkKey] ?: run {
            NearbyLog.add("offer-answer-fail offer=$offerId reason=no-session")
            return@execute
        }
        val inc = s.offers[offerId] ?: run {
            NearbyLog.add("offer-answer-fail offer=$offerId reason=no-offer")
            return@execute
        }
        app?.let { NearbyReceiveNotifier.cancel(it, offerId) }
        if (!accept) {
            s.offers.remove(offerId)
            NearbyLog.add("offer-answer-out ${s.link.key} xfer=${inc.xfer} accept=false")
            core.sendSealed(s, JSONObject().put("t", "file-answer").put("xfer", inc.xfer).put("accept", false))
            return@execute
        }
        s.incoming[inc.xfer] = inc
        val hosts = localIpv4()
        val lanPort = if (hosts.isNotEmpty()) startLanReceiver(s, inc) else 0
        val answerObj = JSONObject().put("t", "file-answer").put("xfer", inc.xfer).put("accept", true)
        if (lanPort > 0) {
            answerObj.put("lanPort", lanPort).put("lanHosts", JSONArray(hosts))
        }
        NearbyLog.add("offer-answer-out ${s.link.key} xfer=${inc.xfer} accept=true lanPort=$lanPort hosts=${hosts.size}")
        core.sendSealed(s, answerObj)
        if (inc.via == "nearby") NearbyFast.acceptIncoming(s.link.key, inc.xfer)
    }

    /**
     * Open a one-shot ephemeral TCP server for this accepted transfer so the sender can stream
     * encrypted chunks over Wi-Fi if both phones are on the same LAN (3.40.7).
     */
    private fun startLanReceiver(s: NearbyCore.Session, inc: NearbyCore.Incoming): Int {
        val server = runCatching { ServerSocket(0).apply { soTimeout = 60_000 } }.getOrNull() ?: return 0
        val port = server.localPort
        s.lanServers[inc.xfer] = server
        transferWorker.execute {
            try {
                val client = server.accept()
                client.use { sock ->
                    sock.soTimeout = 30_000
                    val key = s.key ?: return@use
                    val inp = DataInputStream(BufferedInputStream(sock.getInputStream(), 64 * 1024))
                    val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
                    val rxXfer = inp.readInt()
                    val rxCount = inp.readInt()
                    if (rxXfer != inc.xfer || rxCount != inc.count) {
                        NearbyLog.add("lan-recv-fail xfer=${inc.xfer} reason=header-mismatch(got=$rxXfer/$rxCount)")
                        runCatching { out.writeUTF("ERR:header"); out.flush() }
                        return@use
                    }
                    val buf = ByteArrayOutputStream(inc.size.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                    var lastDecile = 0
                    for (i in 0 until rxCount) {
                        val n = inp.readInt()
                        if (n <= 0 || n > NearbyChunks.CHUNK + 128) {
                            NearbyLog.add("lan-recv-fail xfer=${inc.xfer} reason=bad-chunk-len:$n")
                            runCatching { out.writeUTF("ERR:len"); out.flush() }
                            return@use
                        }
                        val sealed = ByteArray(n).also { inp.readFully(it) }
                        val plain = NearbyCrypto.open(key, sealed, NearbyChunks.aad(inc.xfer, i)) ?: run {
                            NearbyLog.add("lan-recv-fail xfer=${inc.xfer} reason=decrypt-failed chunk=$i")
                            runCatching { out.writeUTF("ERR:decrypt"); out.flush() }
                            return@use
                        }
                        buf.write(plain)
                        val pct = ((i + 1) * 100) / maxOf(1, rxCount)
                        progress(s, pct)
                        if (pct / 10 > lastDecile) {
                            lastDecile = pct / 10
                            NearbyLog.add("recv-progress xfer=${inc.xfer} transport=lan pct=$pct")
                        }
                    }
                    val assembled = buf.toByteArray()
                    val saved = finishIncoming(s, inc, assembled)
                    runCatching {
                        out.writeUTF(if (saved) "OK" else "ERR:save")
                        out.flush()
                    }
                }
            } catch (_: Exception) {
                // Normal when sender uses BLE fallback or link closes.
            } finally {
                s.lanServers.remove(inc.xfer)
                runCatching { server.close() }
            }
        }
        return port
    }

    private fun onChunk(s: NearbyCore.Session, bytes: ByteArray) {
        if (!s.authenticated) return
        val (xfer, index, sealed) = NearbyChunks.unpack(bytes) ?: return
        val inc = s.incoming[xfer] ?: return
        // Sender chose BLE -> close any unused ephemeral LAN socket for this transfer.
        s.lanServers.remove(xfer)?.let { runCatching { it.close() } }
        if (index < 0 || index >= inc.count) return
        val plain = NearbyCrypto.open(s.key!!, sealed, NearbyChunks.aad(xfer, index)) ?: run {
            NearbyLog.add("recv-fail ${s.link.key} xfer=$xfer reason=decrypt-failed chunk=$index")
            say("A piece of " + inc.name + " did not decrypt.")
            return
        }
        if (inc.parts.put(index, plain) == null) inc.got += plain.size
        val pct = (inc.parts.size * 100) / maxOf(1, inc.count)
        progress(s, pct)
        if (pct / 10 > inc.lastPctDecile) {
            inc.lastPctDecile = pct / 10
            NearbyLog.add("recv-progress xfer=$xfer transport=ble pct=$pct")
        }
        if (inc.parts.size == inc.count) {
            s.incoming.remove(xfer)
            val out = ByteArrayOutputStream()
            for (i in 0 until inc.count) out.write(inc.parts[i])
            finishIncoming(s, inc, out.toByteArray())
        }
    }

    fun finishIncoming(linkKey: String, xfer: Int, data: ByteArray) {
        val s = core.sessions[linkKey] ?: return
        val inc = s.incoming.remove(xfer) ?: s.offers.values.firstOrNull { it.xfer == xfer } ?: return
        finishIncoming(s, inc, data)
    }

    private fun finishIncoming(s: NearbyCore.Session, inc: NearbyCore.Incoming, data: ByteArray): Boolean {
        s.incoming.remove(inc.xfer)
        s.lanServers.remove(inc.xfer)?.let { runCatching { it.close() } }
        progress(s, -1)
        val c = app ?: return false
        val actualSha = NearbyCrypto.hex(MessageDigest.getInstance("SHA-256").digest(data))
        if (data.size.toLong() != inc.size || actualSha != inc.sha) {
            NearbyLog.add("recv-fail ${s.link.key} xfer=${inc.xfer} reason=sha-or-size-mismatch got=${data.size} want=${inc.size}")
            say(inc.name + " arrived damaged. Ask for it again.")
            return false
        }
        val tmp = File.createTempFile("nearby", ".bin", c.cacheDir)
        val saved: MediaStoreSaver.SavedFile
        try {
            tmp.writeBytes(data)
            // Saved without scanning; the scan happens after the receive-time stamp below (3.40.8).
            saved = MediaStoreSaver.saveWithPath(c, tmp, inc.name, null, scan = false)
            NearbyLog.add("recv-done ${s.link.key} xfer=${inc.xfer} size=${data.size} path=${saved.displayPath}")
            say("Saved " + inc.name + " from " + (s.peerHello?.name ?: "a nearby device") + " to " + saved.displayPath + ".")
        } catch (e: Exception) {
            NearbyLog.add("recv-fail ${s.link.key} xfer=${inc.xfer} reason=save-error:${e.message}")
            say("Could not save " + inc.name + ": " + (e.message ?: "storage error"))
            return false
        } finally { tmp.delete() }
        core.sendSealed(s, JSONObject().put("t", "file-done").put("xfer", inc.xfer).put("size", data.size).put("sha256", actualSha))
        // 3.40.8: stamp the receive time only after verification and after file-done went out.
        val receivedAt = System.currentTimeMillis()
        val stamp = runCatching { MediaStoreSaver.stampReceived(c, saved, receivedAt) }
            .getOrElse { e ->
                // Fail soft: keep the file, make sure it is still indexed, and log why.
                saved.filePath?.let { p -> runCatching { android.media.MediaScannerConnection.scanFile(c, arrayOf(p), saved.mime?.let { m -> arrayOf(m) }, null) } }
                "name=${saved.displayPath.substringAfterLast('/')} failed:${e.javaClass.simpleName}:${e.message}"
            }
        NearbyLog.add("recv-timestamp ${s.link.key} xfer=${inc.xfer} $stamp")
        return true
    }

    fun linkForMachine(machineId: String): String? = core.sessionForPeer(machineId)?.link?.key

    fun sessionKeyFor(linkKey: String): ByteArray? = core.sessions[linkKey]?.key
    fun isAuthenticated(linkKey: String) = core.sessions[linkKey]?.authenticated == true

    // ---- LAN helpers ----

    private fun onLanOffer(s: NearbyCore.Session, o: JSONObject) { /* reserved */ }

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
