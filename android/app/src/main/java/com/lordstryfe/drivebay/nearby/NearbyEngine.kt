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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Nearby sessions over Bluetooth LE: hello, session key, join (same proof and signature as the
 * network join, stored by [MesaSponsor] so the usual Approve/Deny notification shows), identity
 * proof for devices that already trust each other, and encrypted file sending (3.40.6).
 */
object NearbyEngine {
    /** Files up to 512 KB go directly over the already-authenticated BLE link (no discovery delay). */
    private const val BLE_DIRECT_MAX_BYTES = 512 * 1024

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
                NearbyLog.add("offer-answer-in ${s.link.key} peer=${s.peerHello?.machineId?.take(8).orEmpty()} xfer=$xfer accept=$accept")
                s.answers[xfer] = accept
            }
            "file-done" -> {
                val xfer = o.optInt("xfer")
                NearbyLog.add("file-done-in ${s.link.key} xfer=$xfer")
                val latch = s.doneSignals[xfer]
                if (latch != null) latch.countDown() else say("Sent.")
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

    // ---- trust changes & heartbeat (3.40.3 - 3.40.6) ----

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

    // ---- files (3.40.6: dedicated transferWorker, full logging, real errors) ----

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

            // 1. LAN WebDAV fast path if peer is sharing on the same LAN.
            val token = CredentialVault(c).load("link-" + peer.machineId).orEmpty()
            if (peer.shareOn && token.isNotBlank()) {
                val host = peer.lan.firstOrNull { reachable(it, peer.port) }
                if (host != null) {
                    NearbyLog.add("send-start ${s.link.key} peer=${peer.machineId.take(8)} xfer=$xfer transport=lan name=$name size=${data.size}")
                    if (putDav(host, peer.port, token, name, data)) {
                        NearbyLog.add("send-done ${s.link.key} xfer=$xfer transport=lan")
                        say("Sent " + name + " to " + peer.name + " over Wi-Fi.")
                        return@execute
                    }
                    NearbyLog.add("send-fallback ${s.link.key} xfer=$xfer from=lan reason=put-failed")
                }
            }

            // 2. Small files (<= 512 KB) or non-Android peers go directly over the authenticated BLE link.
            val useFastFirst = peer.platform == "android" && data.size > BLE_DIRECT_MAX_BYTES
            if (useFastFirst) {
                NearbyLog.add("send-start ${s.link.key} peer=${peer.machineId.take(8)} xfer=$xfer transport=nearby name=$name size=${data.size}")
                val count = NearbyChunks.count(data.size.toLong())
                s.answers.remove(xfer)
                core.sendSealed(s, JSONObject().put("t", "file-offer").put("xfer", xfer).put("name", name)
                    .put("size", data.size).put("sha256", sha).put("count", count).put("via", "nearby"))
                NearbyLog.add("offer-out ${s.link.key} peer=${peer.machineId.take(8)} xfer=$xfer via=nearby size=${data.size} count=$count")
                val accepted = awaitAnswer(s, xfer)
                if (accepted == false) {
                    NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=declined")
                    say(peer.name + " declined " + name + ".")
                    return@execute
                }
                if (accepted != true) {
                    NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=no-answer")
                    say(peer.name + " did not answer the file offer.")
                    return@execute
                }
                if (NearbyFast.trySend(c, s.link.key, peer, s.key!!, xfer, name, data, sha) { p -> progress(s, p) }) {
                    progress(s, -1)
                    NearbyLog.add("send-done ${s.link.key} xfer=$xfer transport=nearby")
                    say("Sent " + name + " to " + peer.name + ".")
                    return@execute
                }
                NearbyLog.add("send-fallback ${s.link.key} xfer=$xfer from=nearby reason=fast-failed")
                if (data.size > NearbyChunks.BLE_MAX_BYTES) {
                    progress(s, -1)
                    NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=too-large-for-ble")
                    say(name + " is " + NearbyChunks.sizeText(data.size.toLong()) + ". Nearby fast transfer failed and Bluetooth is limited to 25 MB.")
                    return@execute
                }
                // Receiver already accepted xfer -> stream BLE chunks directly on the same xfer without re-prompting.
                sendBleChunks(s, peer, xfer, name, data)
                return@execute
            }

            // 3. Direct BLE transfer over the authenticated session.
            if (data.size > NearbyChunks.BLE_MAX_BYTES) {
                NearbyLog.add("send-refused ${s.link.key} peer=${peer.machineId.take(8)} reason=too-large size=${data.size}")
                say(name + " is " + NearbyChunks.sizeText(data.size.toLong()) + ". Bluetooth alone can send up to 25 MB. Put both phones on the same Wi-Fi or hotspot.")
                return@execute
            }
            if (data.size > NearbyChunks.WARN_BYTES) say(name + " is " + NearbyChunks.sizeText(data.size.toLong()) + ". Sending over Bluetooth is slow.")
            val count = NearbyChunks.count(data.size.toLong())
            NearbyLog.add("send-start ${s.link.key} peer=${peer.machineId.take(8)} xfer=$xfer transport=ble name=$name size=${data.size}")
            s.answers.remove(xfer)
            core.sendSealed(s, JSONObject().put("t", "file-offer").put("xfer", xfer).put("name", name)
                .put("size", data.size).put("sha256", sha).put("count", count).put("via", "ble"))
            NearbyLog.add("offer-out ${s.link.key} peer=${peer.machineId.take(8)} xfer=$xfer via=ble size=${data.size} count=$count")
            val accepted = awaitAnswer(s, xfer)
            if (accepted == false) {
                NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=declined")
                say(peer.name + " declined " + name + ".")
                return@execute
            }
            if (accepted != true) {
                val why = if (core.sessions[s.link.key] !== s) "link-closed-waiting-answer" else "answer-timeout"
                NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=$why")
                say(if (why == "link-closed-waiting-answer") "Lost Bluetooth link to ${peer.name} while waiting for Accept." else "${peer.name} did not answer.")
                return@execute
            }
            sendBleChunks(s, peer, xfer, name, data)
        } catch (e: Exception) {
            NearbyLog.add("send-fail peer=${machineId.take(8)} reason=exception:${e.javaClass.simpleName}:${e.message}")
            say("Send failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun awaitAnswer(s: NearbyCore.Session, xfer: Int): Boolean? {
        val deadline = System.currentTimeMillis() + 120_000
        while (!s.answers.containsKey(xfer) && System.currentTimeMillis() < deadline && core.sessions[s.link.key] === s) {
            Thread.sleep(150)
        }
        return s.answers.remove(xfer)
    }

    private fun sendBleChunks(s: NearbyCore.Session, peer: NearbyHello, xfer: Int, name: String, data: ByteArray) {
        val key = s.key ?: run {
            NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=no-session-key")
            say("Session key missing for ${peer.name}.")
            return
        }
        val count = NearbyChunks.count(data.size.toLong())
        val doneLatch = CountDownLatch(1)
        s.doneSignals[xfer] = doneLatch
        var lastDecile = 0
        try {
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
                    NearbyLog.add("send-progress xfer=$xfer pct=$pct")
                }
            }
            val confirmed = doneLatch.await(60, TimeUnit.SECONDS)
            progress(s, -1)
            if (confirmed && core.sessions[s.link.key] === s) {
                NearbyLog.add("send-done ${s.link.key} xfer=$xfer transport=ble")
                say("Sent " + name + " to " + peer.name + " over Bluetooth.")
            } else if (core.sessions[s.link.key] !== s) {
                NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=link-closed-before-done")
                say("Bluetooth disconnected before ${peer.name} confirmed saving $name.")
            } else {
                NearbyLog.add("send-fail ${s.link.key} xfer=$xfer reason=done-timeout")
                say("Sent $name to ${peer.name}, but got no save confirmation.")
            }
        } finally {
            s.doneSignals.remove(xfer)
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
        NearbyLog.add("offer-in ${s.link.key} peer=${peer.machineId.take(8)} xfer=${inc.xfer} via=${inc.via} size=${inc.size} count=${inc.count}")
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
        NearbyLog.add("offer-answer-out ${s.link.key} xfer=${inc.xfer} accept=$accept")
        if (!accept) {
            s.offers.remove(offerId)
            core.sendSealed(s, JSONObject().put("t", "file-answer").put("xfer", inc.xfer).put("accept", false))
            return@execute
        }
        s.incoming[inc.xfer] = inc
        core.sendSealed(s, JSONObject().put("t", "file-answer").put("xfer", inc.xfer).put("accept", true))
        if (inc.via == "nearby") NearbyFast.acceptIncoming(s.link.key, inc.xfer)
    }

    private fun onChunk(s: NearbyCore.Session, bytes: ByteArray) {
        if (!s.authenticated) return
        val (xfer, index, sealed) = NearbyChunks.unpack(bytes) ?: return
        val inc = s.incoming[xfer] ?: return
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
            NearbyLog.add("recv-progress xfer=$xfer pct=$pct")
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

    private fun finishIncoming(s: NearbyCore.Session, inc: NearbyCore.Incoming, data: ByteArray) {
        progress(s, -1)
        val c = app ?: return
        if (data.size.toLong() != inc.size || NearbyCrypto.hex(MessageDigest.getInstance("SHA-256").digest(data)) != inc.sha) {
            NearbyLog.add("recv-fail ${s.link.key} xfer=${inc.xfer} reason=sha-or-size-mismatch got=${data.size} want=${inc.size}")
            say(inc.name + " arrived damaged. Ask for it again.")
            return
        }
        val tmp = File.createTempFile("nearby", ".bin", c.cacheDir)
        try {
            tmp.writeBytes(data)
            MediaStoreSaver.save(c, tmp, inc.name, null)
            NearbyLog.add("recv-done ${s.link.key} xfer=${inc.xfer} name=${inc.name} size=${data.size}")
            say("Saved " + inc.name + " from " + (s.peerHello?.name ?: "a nearby device") + " to Downloads/Drivebay.")
        } catch (e: Exception) {
            NearbyLog.add("recv-fail ${s.link.key} xfer=${inc.xfer} reason=save-error:${e.message}")
            say("Could not save " + inc.name + ": " + (e.message ?: "storage error"))
            return
        } finally { tmp.delete() }
        core.sendSealed(s, JSONObject().put("t", "file-done").put("xfer", inc.xfer))
    }

    fun linkForMachine(machineId: String): String? = core.sessionForPeer(machineId)?.link?.key

    fun sessionKeyFor(linkKey: String): ByteArray? = core.sessions[linkKey]?.key
    fun isAuthenticated(linkKey: String) = core.sessions[linkKey]?.authenticated == true

    // ---- LAN WebDAV ----

    private fun onLanOffer(s: NearbyCore.Session, o: JSONObject) { /* reserved: receiver pulls; not used */ }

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
