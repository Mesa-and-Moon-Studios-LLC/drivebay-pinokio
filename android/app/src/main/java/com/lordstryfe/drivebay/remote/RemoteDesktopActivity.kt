package com.lordstryfe.drivebay.remote

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.lordstryfe.drivebay.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RemoteDesktopActivity : AppCompatActivity() {
    private lateinit var statusView: TextView
    private lateinit var desktop: RemoteDesktopView
    private lateinit var keyboard: EditText
    private var session: RfbSession? = null
    private var socket: DrivebayWebSocket? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_remote_desktop)
        statusView = findViewById(R.id.remoteStatus)
        desktop = findViewById(R.id.remoteView)
        keyboard = findViewById(R.id.remoteKeyboard)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.remoteRoot)) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(sys.left, sys.top, sys.right, maxOf(ime.bottom, sys.bottom))
            WindowInsetsCompat.CONSUMED
        }
        findViewById<MaterialButton>(R.id.endSessionBtn).setOnClickListener { endSession() }
        findViewById<MaterialButton>(R.id.keyboardBtn).setOnClickListener { toggleKeyboard() }
        keyboard.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            val keysym = when (keyCode) {
                KeyEvent.KEYCODE_DEL -> 0xff08
                KeyEvent.KEYCODE_ENTER -> 0xff0d
                else -> return@setOnKeyListener false
            }
            session?.key(keysym, true)
            session?.key(keysym, false)
            true
        }
        keyboard.addTextChangedListener(object : android.text.TextWatcher {
            private var before = ""
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                before = s?.toString().orEmpty()
            }
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val now = s?.toString().orEmpty()
                if (now.length > before.length) {
                    now.substring(before.length).forEach { ch ->
                        val keysym = RfbCodec.keysymForChar(ch)
                        session?.key(keysym, true)
                        session?.key(keysym, false)
                    }
                }
            }
        })
        desktop.onPointer = { x, y, buttons -> session?.pointer(x, y, buttons) }
        connect()
    }

    override fun onDestroy() {
        tearDown()
        super.onDestroy()
    }

    private fun connect() {
        val serverUrl = intent.getStringExtra(EXTRA_SERVER).orEmpty()
        val cookie = intent.getStringExtra(EXTRA_COOKIE).orEmpty()
        val userAgent = intent.getStringExtra(EXTRA_UA).orEmpty().ifBlank { "DriveBayAndroid" }
        if (serverUrl.isBlank()) {
            fail("No Drivebay server is selected.")
            return
        }
        if (cookie.isBlank()) {
            fail("Sign in to Drivebay first.")
            return
        }
        lifecycleScope.launch {
            try {
                val status = withContext(Dispatchers.IO) {
                    val result = DrivebayHttp.request("GET", RemoteDesktopUrls.statusUrl(serverUrl), cookie, userAgent)
                    RemoteDesktopStatus.parse(result.status, result.body)
                }
                if (!status.enabled) {
                    fail(status.error ?: getString(R.string.remote_off))
                    return@launch
                }
                val token = withContext(Dispatchers.IO) {
                    val result = DrivebayHttp.request(
                        "POST",
                        RemoteDesktopUrls.sessionUrl(serverUrl),
                        cookie,
                        userAgent,
                        "{}",
                    )
                    RemoteDesktopStatus.sessionToken(result.status, result.body)
                }
                val ws = DrivebayWebSocket(
                    RemoteDesktopUrls.websocketUrl(serverUrl, token),
                    cookie,
                    userAgent,
                    RemoteDesktopUrls.origin(serverUrl),
                )
                withContext(Dispatchers.IO) { ws.connect() }
                socket = ws
                val rfb = RfbSession(
                    ws,
                    onFrame = { bitmap -> runOnUiThread { desktop.showFrame(bitmap) } },
                    onClosed = { reason ->
                        runOnUiThread {
                            statusView.text = reason ?: getString(R.string.remote_ended)
                        }
                    },
                )
                session = rfb
                rfb.start()
                statusView.text = getString(R.string.remote_active)
            } catch (err: Exception) {
                fail(err.message ?: "Could not open remote desktop.")
            }
        }
    }

    private fun toggleKeyboard() {
        val show = keyboard.visibility != View.VISIBLE
        keyboard.visibility = if (show) View.VISIBLE else View.GONE
        val imm = getSystemService(InputMethodManager::class.java)
        if (show) {
            keyboard.requestFocus()
            imm.showSoftInput(keyboard, InputMethodManager.SHOW_IMPLICIT)
        } else {
            imm.hideSoftInputFromWindow(keyboard.windowToken, 0)
        }
    }

    private fun endSession() {
        tearDown()
        finish()
    }

    private fun tearDown() {
        session?.stop()
        session = null
        socket?.close()
        socket = null
    }

    private fun fail(message: String) {
        statusView.text = message
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        const val EXTRA_SERVER = "server"
        const val EXTRA_COOKIE = "cookie"
        const val EXTRA_UA = "ua"
    }
}
