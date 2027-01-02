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

    @Volatile var listener: Listener? = null
    @Volatile private var app: Context? = null
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "drivebay-nearby").apply { isDaemon = true } }
    private var nextXfer = 1
    private val trustListeners = ArrayList<android.content.SharedPreferences.OnSharedPreferenceChangeListener>()
    private var retryThread: Thread? = null
    @Volatile private var screenOpen = false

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
            "file-answer" -> { s.answers[o.optInt("xfer")] = o.optBoolean("accept") }
            "file-done" -> say("Sent.")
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

    // ---- trust changes (3.40.3 / 3.40.4) ----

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
        if (!open) return
        synchronized(this) {
            if (retryThread?.isAlive == true) return
            retryThread = thread(name = "drivebay-nearby-reauth", isDaemon = true) {
                while (screenOpen) {
                    Thread.sleep(NearbyTrust.HEARTBEAT_MS)
                    if (!screenOpen) break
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
        core.sendSealed(s, JSONObject().put("t", "file-offer").put("xfer", xfer).put("name", name)
            .put("size", data.size).put("sha256", sha).put("count", count).put("via", "ble"))
        val deadline = System.currentTimeMillis() + 120_000
        while (!s.answers.containsKey(xfer) && System.currentTimeMillis() < deadline && core.sessions[linkKey] === s) Thread.sleep(300)
        val accepted = s.answers.remove(xfer)
        if (accepted != true) { say(if (accepted == false) peer.name + " declined " + name + "." else peer.name + " did not answer."); return@execute }
        for (i in 0 until count) {
            val sealed = NearbyCrypto.seal(s.key!!, NearbyChunks.chunkAt(data, i), NearbyChunks.aad(xfer, i))
            core.sendRaw(s, NearbyFraming.KIND_CHUNK, NearbyChunks.pack(xfer, i, sealed))
            progress(s, ((i + 1) * 100) / maxOf(1, count))
        }
        progress(s, -1)
        say("Sent " + name + " to " + peer.name + " over Bluetooth.")
    }

    private fun progress(s: NearbyCore.Session, p: Int) { lastProgress[s.link.key] = p; changed() }
    val lastProgress = ConcurrentHashMap<String, Int>()

    private fun onOffer(s: NearbyCore.Session, o: JSONObject) {
        val peer = s.peerHello ?: return
        if (!s.authenticated) { core.sendSealed(s, JSONObject().put("t", "error").put("error", "Join this device before sending files.")); return }
        val inc = NearbyCore.Incoming(o.optInt("xfer"), NearbyChunks.safeName(o.optString("name")), o.optLong("size"), o.optString("sha256"), o.optInt("count"), o.optString("via"))
        if (inc.size < 0 || inc.size > 2L * 1024 * 1024 * 1024) return
        val offerId = s.link.key + "#" + inc.xfer
        s.offers[offerId] = inc
        val l = listener
        if (l != null) l.onIncomingFile(offerId, peer.name, inc.name, inc.size)
        app?.let { NearbyReceiveNotifier.show(it, offerId, peer.name, inc.name, inc.size) }
    }

    fun answerOffer(offerId: String, accept: Boolean) = worker.execute {
        val linkKey = offerId.substringBeforeLast('#')
        val s = core.sessions[linkKey] ?: return@execute
        val inc = s.offers[offerId] ?: return@execute
        app?.let { NearbyReceiveNotifier.cancel(it, offerId) }
        if (!accept) { s.offers.remove(offerId); core.sendSealed(s, JSONObject().put("t", "file-answer").put("xfer", inc.xfer).put("accept", false)); return@execute }
        s.incoming[inc.xfer] = inc
        core.sendSealed(s, JSONObject().put("t", "file-answer").put("xfer", inc.xfer).put("accept", true))
        if (inc.via == "nearby") NearbyFast.acceptIncoming(s.link.key, inc.xfer)
    }

    private fun onChunk(s: NearbyCore.Session, bytes: ByteArray) {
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
        val s = core.sessions[linkKey] ?: return
        val inc = s.incoming.remove(xfer) ?: s.offers.values.firstOrNull { it.xfer == xfer } ?: return
        finishIncoming(s, inc, data)
    }

    private fun finishIncoming(s: NearbyCore.Session, inc: NearbyCore.Incoming, data: ByteArray) {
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
        core.sendSealed(s, JSONObject().put("t", "file-done").put("xfer", inc.xfer))
    }

    private fun fastSend(c: Context, s: NearbyCore.Session, peer: NearbyHello, xfer: Int, name: String, data: ByteArray, sha: String): Boolean {
        val count = NearbyChunks.count(data.size.toLong())
        s.answers.remove(xfer)
        core.sendSealed(s, JSONObject().put("t", "file-offer").put("xfer", xfer).put("name", name)
            .put("size", data.size).put("sha256", sha).put("count", count).put("via", "nearby"))
        val deadline = System.currentTimeMillis() + 120_000
        while (!s.answers.containsKey(xfer) && System.currentTimeMillis() < deadline && core.sessions[s.link.key] === s) Thread.sleep(300)
        val accepted = s.answers.remove(xfer)
        if (accepted == false) { say(peer.name + " declined " + name + "."); return true }
        if (accepted != true) return false
        return NearbyFast.trySend(c, s.link.key, peer, s.key!!, xfer, name, data, sha) { p -> progress(s, p) }
    }

    fun linkForMachine(machineId: String): String? = core.sessions.values.firstOrNull { it.peerHello?.machineId == machineId }?.link?.key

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
