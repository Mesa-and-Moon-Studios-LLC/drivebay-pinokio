package com.lordstryfe.drivebay.nearby

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Bluetooth LE transport for nearby Drivebay devices (3.40.6):
 * - Advertises the Drivebay GATT service plus a 16-byte machineId prefix in the scan response.
 * - Deterministic central dialer: only the phone with the smaller machineId dials as central;
 *   the larger machineId only accepts as GATT server, preventing dual-link churn.
 * - Never dials a peer that already has a live session.
 * - Serializes every GATT write / notification per connection via a queue + completion semaphore.
 */
@SuppressLint("MissingPermission")
object NearbyBle {
    private var app: Context? = null
    private var server: BluetoothGattServer? = null
    private var advertising = false
    private var scanning = false
    private val centrals = ConcurrentHashMap<String, BluetoothGatt>()
    private val serverPeers = ConcurrentHashMap<String, BluetoothDevice>()
    private val mtu = ConcurrentHashMap<String, Int>()
    private val subscribed = ConcurrentHashMap.newKeySet<String>()
    private val queues = ConcurrentHashMap<String, LinkedBlockingQueue<ByteArray>>()
    private val seen = ConcurrentHashMap.newKeySet<String>()
    /** Address -> peer machineId learned from hello, so scanCallback recognizes peers even without scanResponse (3.40.6). */
    private val addrToPeer = ConcurrentHashMap<String, String>()
    /** Per-address dial cooldown timestamp (ms) after dup-drop or disconnect (3.40.6). */
    private val dialCooldownUntil = ConcurrentHashMap<String, Long>()
    /** Central links whose onLinkOpen has run; early TX notifications wait here instead of being dropped (3.40.4). */
    private val opened = ConcurrentHashMap.newKeySet<String>()
    private val earlyFrames = ConcurrentHashMap<String, MutableList<ByteArray>>()
    /** One outstanding write/notification per link; released by the completion callback. */
    private val credits = ConcurrentHashMap<String, Semaphore>()
    private fun credit(key: String) = credits.getOrPut(key) { Semaphore(1) }
    private fun acquire(key: String): Boolean = runCatching { credit(key).tryAcquire(3, TimeUnit.SECONDS) }.getOrDefault(false)
    private fun release(key: String) { credits[key]?.let { if (it.availablePermits() == 0) it.release() } }
    private fun stopWriter(key: String) {
        queues.remove(key)
        val old = credits.remove(key)
        if (old != null && old.availablePermits() == 0) old.release()
    }

    @Volatile var status: String = ""
    @Volatile var onStatus: ((String) -> Unit)? = null

    private fun note(s: String) { status = s; onStatus?.invoke(s) }

    fun requiredPermissions(): List<String> {
        val out = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            out += Manifest.permission.BLUETOOTH_SCAN
            out += Manifest.permission.BLUETOOTH_ADVERTISE
            out += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            out += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33) out += Manifest.permission.NEARBY_WIFI_DEVICES
        if (Build.VERSION.SDK_INT >= 33) out += Manifest.permission.POST_NOTIFICATIONS
        return out
    }

    fun missingPermissions(c: Context) = requiredPermissions().filter {
        ContextCompat.checkSelfPermission(c, it) != PackageManager.PERMISSION_GRANTED
    }

    private fun manager() = app?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    fun start(context: Context): Boolean {
        app = context.applicationContext
        NearbyEngine.attach(context)
        val c = app!!
        if (missingPermissions(c).isNotEmpty()) { note("Nearby needs Bluetooth permission."); return false }
        val adapter = manager()?.adapter ?: run { note("This phone has no Bluetooth."); return false }
        if (!adapter.isEnabled) { note("Turn on Bluetooth to find nearby devices."); return false }
        openServer()
        advertise()
        scan()
        NearbyEngine.setBleActive(true)
        note("Looking for nearby Drivebay devices\u2026")
        return true
    }

    fun stop() {
        NearbyEngine.setBleActive(false)
        val adapter = manager()?.adapter
        runCatching { if (scanning) adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        runCatching { if (advertising) adapter?.bluetoothLeAdvertiser?.stopAdvertising(advCallback) }
        scanning = false; advertising = false
        centrals.values.forEach { runCatching { it.disconnect(); it.close() } }
        centrals.clear()
        runCatching { server?.close() }
        server = null
        val keys = queues.keys.toList()
        keys.forEach { stopWriter(it) }
        serverPeers.clear(); subscribed.clear(); seen.clear(); mtu.clear()
        opened.clear(); earlyFrames.clear(); addrToPeer.clear(); dialCooldownUntil.clear()
        NearbyEngine.clearAllSessions()
    }

    /** Remember which peer machineId lives at [linkKey]'s BLE address (3.40.6). */
    fun notePeerAddress(linkKey: String, peerId: String) {
        val addr = linkKey.substringAfter(':', "")
        if (addr.isNotBlank() && peerId.isNotBlank()) addrToPeer[addr] = peerId
    }

    /** Cool down re-dialing [linkKey]'s address after a duplicate-link drop (3.40.6). */
    fun noteDupDrop(linkKey: String) {
        val addr = linkKey.substringAfter(':', "")
        if (addr.isNotBlank()) dialCooldownUntil[addr] = System.currentTimeMillis() + NearbyTrust.DIAL_COOLDOWN_MS
    }

    /** True only when [linkKey] is still tracked AND Android's BluetoothManager reports it connected (3.40.5). */
    fun isConnected(linkKey: String): Boolean {
        val addr = linkKey.substringAfter(':', "")
        if (addr.isBlank()) return false
        val bm = manager()
        return if (linkKey.startsWith("c:")) {
            if (!centrals.containsKey(addr)) return false
            if (bm == null) return true
            runCatching { bm.getConnectedDevices(BluetoothProfile.GATT).any { it.address == addr } }.getOrDefault(true)
        } else if (linkKey.startsWith("p:")) {
            if (!serverPeers.containsKey(addr) || !subscribed.contains(addr)) return false
            if (bm == null) return true
            runCatching { bm.getConnectedDevices(BluetoothProfile.GATT_SERVER).any { it.address == addr } }.getOrDefault(true)
        } else {
            true
        }
    }

    private fun openServer() {
        if (server != null) return
        val s = manager()?.openGattServer(app, serverCallback) ?: return
        val service = BluetoothGattService(NearbyIds.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(BluetoothGattCharacteristic(NearbyIds.RX,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE))
        val tx = BluetoothGattCharacteristic(NearbyIds.TX,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
        tx.addDescriptor(BluetoothGattDescriptor(NearbyIds.CCCD,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        service.addCharacteristic(tx)
        s.addService(service)
        server = s
    }

    private fun advertise() {
        val adv = manager()?.adapter?.bluetoothLeAdvertiser ?: return
        if (advertising) return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true).setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).build()
        val data = AdvertiseData.Builder().setIncludeDeviceName(false).addServiceUuid(ParcelUuid(NearbyIds.SERVICE)).build()
        val idBytes = NearbyTrust.idPrefixForAdvertise(NearbyEngine.selfId())
        val scanResponse = if (idBytes.isNotEmpty()) {
            AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addManufacturerData(NearbyTrust.ADV_MANUFACTURER_ID, idBytes)
                .build()
        } else {
            null
        }
        if (scanResponse != null) adv.startAdvertising(settings, data, scanResponse, advCallback)
        else adv.startAdvertising(settings, data, advCallback)
        advertising = true
    }

    private fun scan() {
        val scanner = manager()?.adapter?.bluetoothLeScanner ?: return
        if (scanning) return
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(NearbyIds.SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, scanCallback)
        scanning = true
    }

    private val advCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) { advertising = false; note("Could not advertise over Bluetooth (code $errorCode).") }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val d = result.device ?: return
            val addr = d.address ?: return
            if (serverPeers.containsKey(addr) || centrals.containsKey(addr)) return
            val advPrefix = NearbyTrust.parseAdvertisedIdPrefix(
                result.scanRecord?.getManufacturerSpecificData(NearbyTrust.ADV_MANUFACTURER_ID)
            )
            val peerPrefix = advPrefix.ifBlank { addrToPeer[addr].orEmpty() }
            val hasLive = peerPrefix.isNotBlank() && NearbyEngine.hasLiveSessionForPrefix(peerPrefix)
            if (!NearbyTrust.shouldDialAsCentral(NearbyEngine.selfId(), peerPrefix, hasLive)) return
            val cooldown = dialCooldownUntil[addr] ?: 0L
            if (System.currentTimeMillis() < cooldown) return
            if (!seen.add(addr)) return
            runCatching { d.connectGatt(app, false, centralCallback, BluetoothDevice.TRANSPORT_LE) }
                .onFailure { seen.remove(addr) }
        }
        override fun onScanFailed(errorCode: Int) { scanning = false; note("Bluetooth scan failed (code $errorCode).") }
    }

    private fun centralKey(d: BluetoothDevice) = "c:" + d.address
    private fun serverKey(d: BluetoothDevice) = "p:" + d.address

    private fun frameSize(key: String) = ((mtu[key] ?: 23) - 3).coerceAtLeast(20)

    private fun queueFor(key: String) = queues.getOrPut(key) { LinkedBlockingQueue() }

    private fun startWriter(key: String, write: (ByteArray) -> Boolean) {
        val q = LinkedBlockingQueue<ByteArray>()
        queues[key] = q
        credits[key] = Semaphore(1)
        Thread({
            while (queues[key] === q) {
                val frame = q.poll(1, TimeUnit.SECONDS) ?: continue
                var tries = 0
                var timeouts = 0
                var sent = false
                while (queues[key] === q && tries < 50 && timeouts < 5) {
                    if (!acquire(key)) {
                        if (queues[key] !== q) break
                        timeouts++
                        NearbyLog.add("ble-write-timeout $key try=$timeouts")
                        continue
                    }
                    if (queues[key] !== q) {
                        release(key)
                        break
                    }
                    if (write(frame)) {
                        sent = true
                        break
                    }
                    release(key)
                    tries++
                    Thread.sleep(20)
                }
                if (!sent && queues[key] === q) {
                    NearbyLog.add("ble-write-fail $key tries=$tries timeouts=$timeouts")
                }
            }
        }, "drivebay-nearby-ble-write").apply { isDaemon = true }.start()
    }

    private fun centralLink(g: BluetoothGatt) = object : NearbyEngine.Link {
        override val key = centralKey(g.device)
        override val maxFrame get() = frameSize(key)
        override fun send(kind: Int, bytes: ByteArray) { queueFor(key).offer(bytes) }
        override fun close() {
            stopWriter(key)
            runCatching { g.disconnect() }
        }
    }

    private fun serverLink(d: BluetoothDevice) = object : NearbyEngine.Link {
        override val key = serverKey(d)
        override val maxFrame get() = frameSize(key)
        override fun send(kind: Int, bytes: ByteArray) { queueFor(key).offer(bytes) }
        override fun close() {
            subscribed.remove(d.address)
            stopWriter(key)
            // Do not cancel the shared BLE ACL if our winning central link is talking to the same device.
            if (!centrals.containsKey(d.address)) runCatching { server?.cancelConnection(d) }
        }
    }

    private val centralCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            val key = centralKey(g.device)
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                centrals[g.device.address] = g
                NearbyLog.add("ble-central-conn $key")
                if (!g.requestMtu(517)) g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                centrals.remove(g.device.address)
                mtu.remove(key)
                stopWriter(key)
                seen.remove(g.device.address)
                opened.remove(key)
                earlyFrames.remove(key)
                NearbyLog.add("ble-central-disc $key status=$status")
                NearbyEngine.onLinkClosed(key)
                runCatching { g.close() }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, m: Int, status: Int) {
            val key = centralKey(g.device)
            if (status == BluetoothGatt.GATT_SUCCESS) {
                mtu[key] = m
                NearbyLog.add("ble-mtu $key mtu=$m")
            }
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val tx = g.getService(NearbyIds.SERVICE)?.getCharacteristic(NearbyIds.TX) ?: run { g.disconnect(); return }
            g.setCharacteristicNotification(tx, true)
            val cccd = tx.getDescriptor(NearbyIds.CCCD) ?: run { g.disconnect(); return }
            val key = centralKey(g.device)
            startWriter(key) { frame -> writeCentral(g, frame) }
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            val key = centralKey(g.device)
            if (status != BluetoothGatt.GATT_SUCCESS) NearbyLog.add("ble-write-err $key status=$status")
            release(key)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == NearbyIds.CCCD) {
                val key = centralKey(g.device)
                NearbyEngine.onLinkOpen(centralLink(g))
                opened.add(key)
                val buffered = earlyFrames.remove(key)
                if (buffered != null) {
                    synchronized(buffered) { buffered.forEach { NearbyEngine.onLinkBytes(key, it) } }
                }
            }
        }

        private fun onTxFrame(g: BluetoothGatt, value: ByteArray) {
            val key = centralKey(g.device)
            if (opened.contains(key)) {
                NearbyEngine.onLinkBytes(key, value)
            } else {
                val list = earlyFrames.getOrPut(key) { mutableListOf() }
                synchronized(list) {
                    if (opened.contains(key)) NearbyEngine.onLinkBytes(key, value)
                    else list.add(value.copyOf())
                }
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            if (ch.uuid == NearbyIds.TX) onTxFrame(g, value)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                val v = ch.value ?: return
                if (ch.uuid == NearbyIds.TX) onTxFrame(g, v)
            }
        }
    }

    private fun writeCentral(g: BluetoothGatt, frame: ByteArray): Boolean {
        val rx = g.getService(NearbyIds.SERVICE)?.getCharacteristic(NearbyIds.RX) ?: return false
        return if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(rx, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            rx.value = frame
            rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            g.writeCharacteristic(rx)
        }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            val key = serverKey(device)
            if (status != BluetoothGatt.GATT_SUCCESS) NearbyLog.add("ble-notify-err $key status=$status")
            release(key)
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            val key = serverKey(device)
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                serverPeers[device.address] = device
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                serverPeers.remove(device.address)
                subscribed.remove(device.address)
                mtu.remove(key)
                stopWriter(key)
                NearbyLog.add("ble-server-disc $key status=$status")
                NearbyEngine.onLinkClosed(key)
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, m: Int) {
            val key = serverKey(device)
            mtu[key] = m
            NearbyLog.add("ble-mtu $key mtu=$m")
        }

        override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
                                              preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            if (descriptor.uuid == NearbyIds.CCCD) {
                if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                if (subscribed.add(device.address)) {
                    val key = serverKey(device)
                    NearbyLog.add("ble-server-sub $key")
                    startWriter(key) { frame -> notifyServer(device, frame) }
                    NearbyEngine.onLinkOpen(serverLink(device))
                }
            } else if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }

        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int, ch: BluetoothGattCharacteristic,
                                                  preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (ch.uuid == NearbyIds.RX && value != null) NearbyEngine.onLinkBytes(serverKey(device), value)
        }
    }

    private fun notifyServer(d: BluetoothDevice, frame: ByteArray): Boolean {
        val s = server ?: return false
        val tx = s.getService(NearbyIds.SERVICE)?.getCharacteristic(NearbyIds.TX) ?: return false
        return if (Build.VERSION.SDK_INT >= 33) {
            s.notifyCharacteristicChanged(d, tx, false, frame) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            tx.value = frame
            @Suppress("DEPRECATION")
            s.notifyCharacteristicChanged(d, tx, false)
        }
    }
}
