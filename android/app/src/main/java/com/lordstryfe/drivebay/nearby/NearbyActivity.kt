package com.lordstryfe.drivebay.nearby

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Nearby: scan, list nearby Drivebay devices, Join / Send file, progress, and receive prompts. */
class NearbyActivity : Activity(), NearbyEngine.Listener {
    private lateinit var status: TextView
    private lateinit var list: LinearLayout
    private var sendTargetMachineId: String? = null
    private var sendTargetName: String = ""
    private val pendingOffers = LinkedHashMap<String, String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NearbyEngine.attach(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
            setBackgroundColor(Color.parseColor("#0F172A"))
        }
        root.addView(TextView(this).apply { text = "Nearby"; textSize = 26f; setTextColor(Color.parseColor("#E8EEF7")) })
        root.addView(TextView(this).apply {
            text = "Find Drivebay phones next to you over Bluetooth, join them, or send a file. No Wi-Fi or internet needed for small files."
            setTextColor(Color.parseColor("#94A3B8"))
        })
        status = TextView(this).apply { setTextColor(Color.parseColor("#E8EEF7")); setPadding(0, 24, 0, 16) }
        root.addView(status)
        val topButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        topButtons.addView(Button(this).apply { text = "Scan"; setOnClickListener { startNearby() } })
        topButtons.addView(Button(this).apply {
            text = "Copy Nearby log"
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Drivebay Nearby log", NearbyLog.dump()))
                Toast.makeText(this@NearbyActivity, "Copied Nearby log.", Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(topButtons)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        startNearby()
    }

    private fun startNearby() {
        val missing = NearbyBle.missingPermissions(this)
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 71)
            return
        }
        NearbyBle.start(this)
        NearbyFast.listen(this)
        status.text = NearbyBle.status
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 71) {
            if (NearbyBle.missingPermissions(this).isEmpty()) startNearby()
            else status.text = "Nearby needs Bluetooth permission to find phones next to you."
        }
    }

    override fun onResume() {
        super.onResume()
        NearbyEngine.listener = this
        NearbyEngine.setScreenOpen(true)
        NearbyEngine.trustChanged()
        NearbyBle.onStatus = { s -> runOnUiThread { status.text = s } }
        render()
        pendingOffers.keys.toList().forEach { showOffer(it) }
    }

    override fun onPause() {
        if (NearbyEngine.listener === this) NearbyEngine.listener = null
        NearbyEngine.setScreenOpen(false)
        super.onPause()
    }

    override fun onDestroy() {
        if (isFinishing) {
            NearbyBle.stop()
            NearbyFast.stopListen(this)
        }
        super.onDestroy()
    }

    private fun render() = runOnUiThread {
        list.removeAllViews()
        val peers = NearbyEngine.peers()
        if (peers.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "No nearby Drivebay devices yet. Open Nearby on the other phone too."
                setTextColor(Color.parseColor("#94A3B8")); setPadding(0, 24, 0, 0)
            })
        }
        for (p in peers) {
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 24, 0, 8) }
            val kind = if (p.platform == "ios") "iPhone" else "Android"
            val line = NearbyTrust.rowText(p.name, kind, p.authenticated, p.joined, p.peerRefused)
            box.addView(TextView(this).apply { text = line; textSize = 17f; setTextColor(Color.parseColor("#E8EEF7")) })
            if (!p.authenticated && p.status.isNotBlank()) {
                box.addView(TextView(this).apply {
                    text = p.status
                    textSize = 12f
                    setTextColor(Color.parseColor("#94A3B8"))
                    setPadding(0, 4, 0, 4)
                })
            }
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            if (!p.authenticated) row.addView(Button(this).apply { text = "Join"; setOnClickListener { NearbyEngine.join(p.linkKey) } })
            row.addView(Button(this).apply {
                text = "Send file"
                isEnabled = p.authenticated
                setOnClickListener {
                    sendTargetMachineId = p.machineId
                    sendTargetName = p.name
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 72)
                }
            })
            box.addView(row)
            val prog = NearbyEngine.lastProgress[p.linkKey] ?: -1
            if (prog >= 0) box.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progress = prog })
            list.addView(box)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri: Uri? = data?.data
        val targetId = sendTargetMachineId
        if (requestCode == 72 && resultCode == RESULT_OK && uri != null && targetId != null) {
            Toast.makeText(this, "Sending\u2026", Toast.LENGTH_SHORT).show()
            NearbyEngine.sendFileForMachine(targetId, uri, sendTargetName)
        }
    }

    private fun showOffer(offerId: String) {
        val text = pendingOffers[offerId] ?: return
        pendingOffers.remove(offerId)
        AlertDialog.Builder(this).setTitle("Nearby file").setMessage(text)
            .setPositiveButton("Accept") { _, _ -> NearbyEngine.answerOffer(offerId, true) }
            .setNegativeButton("Decline") { _, _ -> NearbyEngine.answerOffer(offerId, false) }
            .setCancelable(false).show()
    }

    override fun onPeersChanged() = render()

    override fun onIncomingFile(offerId: String, fromName: String, fileName: String, size: Long) {
        runOnUiThread {
            pendingOffers[offerId] = NearbyReceiveNotifier.message(fromName, fileName, size)
            if (NearbyEngine.listener === this) showOffer(offerId)
        }
    }

    override fun onMessage(text: String) {
        runOnUiThread { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
    }
}
