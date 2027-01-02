package com.lordstryfe.drivebay.nearby

import android.content.Context
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android to Android fast path: Google Nearby Connections (peer-to-peer Wi-Fi / Bluetooth).
 * The endpoint name carries the sender's machine id and a tag from the BLE session key, and the
 * file itself is sent as sealed chunks, so only the device from the authenticated BLE handshake
 * can read it or be accepted.
 */
object NearbyFast {
    private const val SERVICE = "com.mesaandmoon.drivebay.nearby"
    private val incomingAccept = ConcurrentHashMap<String, CountDownLatch>()
    private val incomingStreams = ConcurrentHashMap<String, Payload>()

    private fun tag(key: ByteArray) = NearbyCrypto.hex(NearbyCrypto.sha256(key + "drivebay-nearby-nc".toByteArray())).take(16)

    /** Returns true when the file was delivered. False means fall back to Bluetooth. */
    fun trySend(c: Context, linkKey: String, peer: NearbyHello, key: ByteArray, xfer: Int, name: String, data: ByteArray, sha: String, progress: (Int) -> Unit): Boolean {
        val client: ConnectionsClient = runCatching { Nearby.getConnectionsClient(c) }.getOrNull() ?: return false
        val connected = CountDownLatch(1)
        val done = CountDownLatch(1)
        val writeDone = CountDownLatch(1)
        var endpoint: String? = null
        val writeOk = AtomicBoolean(false)
        val wantName = peer.machineId
        val lifecycle = object : ConnectionLifecycleCallback() {
            override fun onConnectionInitiated(ep: String, info: ConnectionInfo) { client.acceptConnection(ep, payloadCallback(linkKey, key, null, null)) }
            override fun onConnectionResult(ep: String, result: ConnectionResolution) {
                if (result.status.isSuccess) { endpoint = ep; connected.countDown() } else connected.countDown()
            }
            override fun onDisconnected(ep: String) { done.countDown() }
        }
        val discovery = object : EndpointDiscoveryCallback() {
            override fun onEndpointFound(ep: String, info: DiscoveredEndpointInfo) {
                if (info.endpointName == wantName) client.requestConnection(NearbyEngine.selfId() + "|" + tag(key), ep, lifecycle)
            }
            override fun onEndpointLost(ep: String) {}
        }
        return try {
            NearbyLog.add("fast-send-start xfer=$xfer peer=${peer.machineId.take(8)} size=${data.size}")
            client.startDiscovery(SERVICE, discovery, DiscoveryOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build())
            if (!connected.await(20, TimeUnit.SECONDS)) {
                NearbyLog.add("fast-conn-timeout xfer=$xfer")
                return false
            }
            val ep = endpoint ?: run {
                NearbyLog.add("fast-conn-fail xfer=$xfer")
                return false
            }
            NearbyLog.add("fast-conn-ok xfer=$xfer ep=$ep")
            val pipeIn = PipedInputStream(256 * 1024)
            val pipeOut = PipedOutputStream(pipeIn)
            client.sendPayload(ep, Payload.fromStream(pipeIn))
            Thread({
                var lastDecile = 0
                try {
                    val out = DataOutputStream(pipeOut)
                    val header = JSONObject().put("xfer", xfer).put("name", name).put("size", data.size).put("sha256", sha)
                        .put("count", NearbyChunks.count(data.size.toLong()))
                    val hb = header.toString().toByteArray(Charsets.UTF_8)
                    out.writeInt(hb.size); out.write(hb)
                    val count = NearbyChunks.count(data.size.toLong())
                    for (i in 0 until count) {
                        val sealed = NearbyCrypto.seal(key, NearbyChunks.chunkAt(data, i), NearbyChunks.aad(xfer, i))
                        out.writeInt(sealed.size); out.write(sealed)
                        val pct = ((i + 1) * 100) / maxOf(1, count)
                        progress(pct)
                        if (pct / 10 > lastDecile) {
                            lastDecile = pct / 10
                            NearbyLog.add("send-progress xfer=$xfer pct=$pct")
                        }
                    }
                    out.flush()
                    writeOk.set(true)
                } catch (e: Exception) {
                    NearbyLog.add("fast-write-fail xfer=$xfer err=${e.message}")
                } finally {
                    runCatching { pipeOut.close() }
                    writeDone.countDown()
                }
            }, "drivebay-nearby-nc-send").apply { isDaemon = true }.start()
            val finishedWrite = writeDone.await(10, TimeUnit.MINUTES)
            val ok = finishedWrite && writeOk.get() && done.await(2, TimeUnit.MINUTES)
            NearbyLog.add("fast-send-end xfer=$xfer ok=$ok writeOk=${writeOk.get()}")
            ok
        } catch (e: Exception) {
            NearbyLog.add("fast-send-err xfer=$xfer err=${e.message}")
            false
        } finally {
            runCatching { client.stopDiscovery() }
            endpoint?.let { runCatching { client.disconnectFromEndpoint(it) } }
        }
    }

    /** Receiver side: advertise while Nearby is open so an Android sender can find this phone. */
    fun listen(c: Context) {
        val client = runCatching { Nearby.getConnectionsClient(c) }.getOrNull() ?: return
        val lifecycle = object : ConnectionLifecycleCallback() {
            override fun onConnectionInitiated(ep: String, info: ConnectionInfo) {
                val senderId = info.endpointName.substringBefore('|')
                val senderTag = info.endpointName.substringAfter('|', "")
                val link = NearbyEngine.linkForMachine(senderId)
                val key = link?.let { NearbyEngine.sessionKeyFor(it) }
                if (link == null || key == null || !NearbyEngine.isAuthenticated(link) || senderTag != tag(key)) {
                    client.rejectConnection(ep); return
                }
                client.acceptConnection(ep, payloadCallback(link, key, ep, client))
            }
            override fun onConnectionResult(ep: String, result: ConnectionResolution) {}
            override fun onDisconnected(ep: String) {}
        }
        runCatching {
            client.startAdvertising(NearbyEngine.selfId(), SERVICE, lifecycle, AdvertisingOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build())
        }
    }

    fun stopListen(c: Context) {
        runCatching { Nearby.getConnectionsClient(c).stopAdvertising() }
    }

    fun acceptIncoming(linkKey: String, xfer: Int) {
        incomingAccept.getOrPut(linkKey + "#" + xfer) { CountDownLatch(1) }.countDown()
    }

    private fun payloadCallback(linkKey: String, key: ByteArray, ep: String?, client: ConnectionsClient?) = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (payload.type == Payload.Type.STREAM) incomingStreams[linkKey] = payload
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            if (update.status != PayloadTransferUpdate.Status.SUCCESS) return
            val payload = incomingStreams.remove(linkKey) ?: return
            Thread({
                runCatching { receive(linkKey, key, payload) }
                    .onFailure { NearbyLog.add("fast-recv-err err=${it.message}") }
                // Closing the connection tells the sender the file arrived.
                if (ep != null) runCatching { client?.disconnectFromEndpoint(ep) }
            }, "drivebay-nearby-nc-recv").apply { isDaemon = true }.start()
        }
    }

    private fun receive(linkKey: String, key: ByteArray, payload: Payload) {
        val input = DataInputStream(payload.asStream()?.asInputStream() ?: return)
        val hl = input.readInt()
        if (hl <= 0 || hl > 64 * 1024) return
        val hb = ByteArray(hl).also { input.readFully(it) }
        val h = JSONObject(String(hb, Charsets.UTF_8))
        val xfer = h.optInt("xfer")
        val count = h.optInt("count")
        NearbyLog.add("fast-recv-start xfer=$xfer count=$count")
        // Wait until the user accepts the offer that came over BLE.
        val latch = incomingAccept.getOrPut(linkKey + "#" + xfer) { CountDownLatch(1) }
        if (!latch.await(2, TimeUnit.MINUTES)) return
        incomingAccept.remove(linkKey + "#" + xfer)
        val out = ByteArrayOutputStream()
        var lastDecile = 0
        for (i in 0 until count) {
            val n = input.readInt()
            if (n <= 0 || n > NearbyChunks.CHUNK + 64) return
            val sealed = ByteArray(n).also { input.readFully(it) }
            val plain = NearbyCrypto.open(key, sealed, NearbyChunks.aad(xfer, i)) ?: return
            out.write(plain)
            val pct = ((i + 1) * 100) / maxOf(1, count)
            if (pct / 10 > lastDecile) {
                lastDecile = pct / 10
                NearbyLog.add("recv-progress xfer=$xfer pct=$pct")
            }
        }
        NearbyEngine.finishIncoming(linkKey, xfer, out.toByteArray())
    }
}
