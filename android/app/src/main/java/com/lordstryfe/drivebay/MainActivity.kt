package com.lordstryfe.drivebay

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.provider.DocumentsContract
import android.provider.Settings
import android.provider.OpenableColumns
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import androidx.activity.result.contract.ActivityResultContracts
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.lordstryfe.drivebay.remote.DrivebayHttp
import com.lordstryfe.drivebay.remote.RemoteDesktopActivity
import com.lordstryfe.drivebay.remote.RemoteDesktopStatus
import com.lordstryfe.drivebay.remote.RemoteDesktopUrls
import com.lordstryfe.drivebay.update.SideloadUpdatePrompt
import com.lordstryfe.drivebay.update.UpdateCheckResult
import com.lordstryfe.drivebay.update.UpdateInstaller
import com.lordstryfe.drivebay.update.UpdateSource
import com.mesaandmoon.update.AppUpdateGate
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlinx.coroutines.Dispatchers
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var setupPanel: View
    private lateinit var tailscalePanel: LinearLayout
    private lateinit var urlInput: EditText
    private lateinit var connectBtn: MaterialButton
    private lateinit var settingsFab: FloatingActionButton
    private lateinit var desktopFab: FloatingActionButton
    private lateinit var wifiOnlyLarge: CheckBox
    private lateinit var rememberLogin: CheckBox
    private lateinit var serverNameInput: EditText
    private lateinit var serversList: LinearLayout
    private lateinit var serversLabel: TextView
    private lateinit var serversHint: TextView
    private lateinit var downloadsBtn: MaterialButton
    private lateinit var downloadsFab: FloatingActionButton
    private lateinit var updateGate: AppUpdateGate
    private lateinit var sideloadUpdates: SideloadUpdatePrompt

    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val servers by lazy { ServerStore(this) }
    private val downloadsList by lazy { DownloadsList(this) { refreshDownloadsSoon() } }
    private var currentServer: SavedServer? = null
    /** Username/password typed on the Drivebay sign-in page, saved once the page moves past /login. */
    private var pendingLogin: Pair<String, String>? = null
    /** Servers whose saved login was already auto-submitted this session (fill only after that, never loop). */
    private val autoSubmitted = mutableSetOf<String>()
    private var downloadsAttention = 0
    private var settingRemember = false

    private fun setRememberChecked(value: Boolean) {
        settingRemember = true
        rememberLogin.isChecked = value
        settingRemember = false
    }
    private var pendingDownload: PendingDownload? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var uploadParent: String? = null
    private lateinit var shareBanner: TextView
    private lateinit var pairedPcsBtn: MaterialButton
    private lateinit var phoneShareBox: LinearLayout
    private var pairedDialog: AlertDialog? = null
    private val phoneShare by lazy { PhoneShareStore(this) }
    private var updatingShare = false
    /** Set while the All files access screen is open, so onResume can finish turning whole-phone mode on. */
    private var awaitingAllFiles = false
    private var awaitingLinkAllFiles = false

    private val uploadLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val parent = uploadParent
            uploadParent = null
            val uris = chosenUris(result.resultCode, result.data)
            if (parent.isNullOrBlank() || uris.isNullOrEmpty()) {
                Toast.makeText(this, R.string.upload_failed, Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            Toast.makeText(this, R.string.upload_started, Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val page = webView.url.orEmpty()
                val cookie = CookieManager.getInstance().getCookie(page).orEmpty()
                val agent = webView.settings.userAgentString.orEmpty()
                var uploaded = 0
                var failed = 0
                withContext(Dispatchers.IO) {
                    uris.forEach { uri ->
                        val name = displayName(uri)
                        val target = UploadPicker.rawUploadUrl(page, parent, name)
                        val stream = if (target == null) null else contentResolver.openInputStream(uri)
                        val code = if (target == null || stream == null) -1 else stream.use {
                            PhoneUpload.post(target, cookie, it, displaySize(uri), agent)
                        }
                        if (code in 200..299) uploaded += 1 else failed += 1
                    }
                }
                val message = if (failed == 0 && uploaded > 0) getString(R.string.upload_done) else getString(R.string.upload_failed)
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                if (uploaded > 0) {
                    webView.evaluateJavascript("window.__drivebayUploadFinished && window.__drivebayUploadFinished()", null)
                }
            }
        }

    // Registered at construction time (before onCreate) as ActivityResult requires.
    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val cb = fileChooserCallback
            fileChooserCallback = null
            if (cb == null) return@registerForActivityResult
            val data = result.data
            val uris: Array<Uri>? = if (result.resultCode == RESULT_OK && data != null) {
                val clip = data.clipData
                when {
                    clip != null && clip.itemCount > 0 -> Array(clip.itemCount) { clip.getItemAt(it).uri }
                    data.data != null -> arrayOf(data.data!!)
                    else -> null
                }
            } else null
            // WebView cannot read another app's content URI. Copy into our cache and hand it a file URI.
            val local = uris?.mapIndexed { index, uri -> copyForWebView(uri, index) }?.toTypedArray()
            cb.onReceiveValue(local)
        }

    private val finishedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == DrivebayDownloadService.ACTION_JOBS_CHANGED) {
                refreshDownloadsUi()
                return
            }
            if (intent?.action == PhoneShareService.ACTION_STATE) {
                intent.getStringExtra(PhoneShareService.EXTRA_ERROR)?.let { showPhoneShareError(it) }
                renderPhoneShare(intent.getStringExtra(PhoneShareService.EXTRA_HOSTS))
                return
            }
            if (intent?.action != DrivebayDownloadService.ACTION_FINISHED) return
            val name = intent.getStringExtra(DrivebayDownloadService.EXTRA_NAME) ?: return
            val uri = intent.getStringExtra(DrivebayDownloadService.EXTRA_URI)?.let(Uri::parse) ?: return
            val mime = intent.getStringExtra(DrivebayDownloadService.EXTRA_MIME) ?: "application/octet-stream"
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                offerOpenShare(name, uri, mime)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        MesaPanel.consume(this, intent)
        reviewJoinRequests(intent)
    }

    /** Review on a join-request notification opens My devices, where the Join requests are listed. */
    private fun reviewJoinRequests(intent: Intent?) {
        if (intent?.getBooleanExtra(JoinRequestNotifier.EXTRA_REVIEW, false) != true) return
        intent.removeExtra(JoinRequestNotifier.EXTRA_REVIEW)
        window.decorView.post { MesaPanel.openJoinRequests(this) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        // Android 15+ (targetSdk 35+) always draws edge-to-edge. Opt in the supported way with dark
        // bars, and pad the root by the system-bar, cutout, and keyboard insets below.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_main)
        // Play: in-app updates (version.json required gate, plus flexible / priority immediate).
        // Sideload: GitHub release APK. Both check on launch and on resume, once per 12 hours.
        updateGate = AppUpdateGate.attach(this, UPDATE_CONFIG_URL)
        sideloadUpdates = SideloadUpdatePrompt.attach(this)
        findViewById<MaterialButton>(R.id.checkUpdatesBtn).setOnClickListener { checkForUpdates() }
        webView = findViewById(R.id.webView)
        setupPanel = findViewById(R.id.setupPanel)
        tailscalePanel = findViewById(R.id.tailscalePanel)
        urlInput = findViewById(R.id.urlInput)
        connectBtn = findViewById(R.id.connectBtn)
        settingsFab = findViewById(R.id.settingsFab)
        desktopFab = findViewById(R.id.desktopFab)
        wifiOnlyLarge = findViewById(R.id.wifiOnlyLarge)
        rememberLogin = findViewById(R.id.rememberLogin)
        serverNameInput = findViewById(R.id.serverNameInput)
        serversList = findViewById(R.id.serversList)
        serversLabel = findViewById(R.id.serversLabel)
        serversHint = findViewById(R.id.serversHint)
        downloadsBtn = findViewById(R.id.downloadsBtn)
        downloadsFab = findViewById(R.id.downloadsFab)
        shareBanner = findViewById(R.id.shareBanner)
        pairedPcsBtn = findViewById(R.id.pairedPcsBtn)
        pairedPcsBtn.setOnClickListener { showPairedPcs() }
        findViewById<MaterialButton>(R.id.ownerPasswordBtn).setOnClickListener { editOwnerPassword() }
        findViewById<MaterialButton>(R.id.pairedPcsSettingsBtn).setOnClickListener { showPairedPcs() }
        phoneShareBox = findViewById(R.id.phoneShareBox)
        MesaPanel.bind(this)
        findViewById<MaterialButton>(R.id.nearbyBtn)?.setOnClickListener {
            startActivity(Intent(this, com.lordstryfe.drivebay.nearby.NearbyActivity::class.java))
        }
        findViewById<TextView>(R.id.appVersionText)?.text = "Drivebay " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")" 
        MesaPanel.consume(this, intent)
        reviewJoinRequests(intent)
        renderPhoneShare()
        if (CrashLog.hasUnseen(this)) {
            Toast.makeText(this, R.string.error_log_new, Toast.LENGTH_LONG).show()
        }
        migrateSingleServer()
        wifiOnlyLarge.isChecked = prefs.getBoolean(KEY_WIFI_ONLY, false)
        wifiOnlyLarge.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(KEY_WIFI_ONLY, checked).apply()
        }

        webView.setBackgroundColor(0xFF0F1218.toInt())
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true

        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(webView, true)
        webView.addJavascriptInterface(DrivebayJs(), "DrivebayNative")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val target = request?.url ?: return false
                val url = target.toString()
                if (ServerAddress.isAdminSettingsUrl(url)) {
                    showSetup(keepUrl = true)
                    return true
                }
                if (RemoteDesktopUrls.isRemoteDesktopUrl(url)) {
                    openRemoteDesktop()
                    return true
                }
                if (looksLikeDownload(url)) {
                    beginDownload(url, null, null)
                    return true
                }
                view?.loadUrl(url)
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (url != null && ServerAddress.isAdminSettingsUrl(url)) {
                    view?.stopLoading()
                    showSetup(keepUrl = true)
                    return
                }
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.evaluateJavascript(PAGE_HOOK, null)
                onServerUrlChanged(url)
                refreshRemoteDesktopButton()
            }

            // The Drivebay UI is a single-page app: sign-in -> file browser is a pushState, not a page load.
            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                onServerUrlChanged(url)
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            // Without this override, <input type="file"> in the WebView silently does nothing.
            override fun onShowFileChooser(
                view: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                val accept = UploadPicker.mimeTypes(fileChooserParams?.acceptTypes)
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = if (accept.size == 1) accept[0] else "*/*"
                    if (accept.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, accept.toTypedArray())
                    if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }
                return try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, "Choose files to upload"))
                    true
                } catch (e: Exception) {
                    fileChooserCallback = null
                    filePathCallback?.onReceiveValue(null)
                    false
                }
            }
        }
        webView.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            if (url.startsWith("blob:") || url.startsWith("data:")) return@setDownloadListener
            val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
            beginDownload(url, name, null)
        }

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        // File chooser results are copied into the app cache. WebView has to be allowed to read those.
        settings.allowFileAccess = true
        settings.allowContentAccess = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.setSupportZoom(false)
        settings.mediaPlaybackRequiresUserGesture = false
        settings.userAgentString = settings.userAgentString + " DriveBayAndroid/" + BuildConfig.VERSION_NAME

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(sys.left, sys.top, sys.right, maxOf(ime.bottom, sys.bottom))
            WindowInsetsCompat.CONSUMED
        }

        connectBtn.setOnClickListener { saveAndConnect() }
        settingsFab.setOnClickListener { showSetup(keepUrl = true) }
        desktopFab.setOnClickListener { openRemoteDesktop() }
        downloadsBtn.setOnClickListener { downloadsList.show() }
        downloadsFab.setOnClickListener { downloadsList.show() }
        rememberLogin.setOnCheckedChangeListener { _, checked ->
            if (settingRemember) return@setOnCheckedChangeListener
            val server = currentServer?.let { servers.find(it.url) } ?: return@setOnCheckedChangeListener
            val next = server.copy(rememberLogin = checked)
            servers.update(next)
            if (!checked) servers.forgetLogin(next)
            currentServer = servers.find(next.url)
            renderServers()
        }
        findViewById<MaterialButton>(R.id.tailscaleDownloadBtn).setOnClickListener { openTailscaleStore() }
        findViewById<MaterialButton>(R.id.tailscaleSkipBtn).setOnClickListener {
            prefs.edit().putBoolean(KEY_TAILSCALE_SKIP, true).apply()
            continueAfterTailscale()
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        tailscalePanel.visibility == View.VISIBLE -> finish()
                        setupPanel.visibility == View.VISIBLE && !prefs.getString(KEY_URL, null).isNullOrBlank() -> {
                            connectTo(prefs.getString(KEY_URL, null)!!)
                        }
                        webView.visibility == View.VISIBLE -> webView.evaluateJavascript(BACK_JS) { raw ->
                            when (raw) {
                                "1" -> Unit
                                "0" -> finish()
                                else -> if (webView.canGoBack()) webView.goBack() else finish()
                            }
                        }
                        else -> finish()
                    }
                }
            },
        )

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        }

        if (!isTailscaleInstalled() && !prefs.getBoolean(KEY_TAILSCALE_SKIP, false)) {
            showTailscale()
        } else {
            continueAfterTailscale(savedInstanceState)
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            finishedReceiver,
            IntentFilter(DrivebayDownloadService.ACTION_FINISHED).apply {
                addAction(DrivebayDownloadService.ACTION_JOBS_CHANGED)
                addAction(PhoneShareService.ACTION_STATE)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        DrivebayDownloadService.resumeIncomplete(this)
        refreshDownloadsUi()
        if (phoneShare.enabled()) startPhoneShare()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        runCatching { syncWholePhoneAccess() }
        if (::phoneShareBox.isInitialized) renderPhoneShare()
        if (tailscalePanel.visibility == View.VISIBLE && isTailscaleInstalled()) {
            continueAfterTailscale()
        }
        refreshRemoteDesktopButton()
    }

    override fun onPause() {
        webView.onPause()
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onStop() {
        unregisterReceiver(finishedReceiver)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (webView.visibility == View.VISIBLE) webView.saveState(outState)
    }

    override fun onDestroy() {
        pairedDialog?.dismiss()
        pairedDialog = null
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_STORAGE) return
        val pending = pendingDownload
        pendingDownload = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && pending != null) {
            enqueue(pending)
        } else if (pending != null) {
            Toast.makeText(this, "Allow storage access to save into Downloads/Drivebay", Toast.LENGTH_LONG).show()
        }
    }

    private fun isTailscaleInstalled(): Boolean {
        return try {
            packageManager.getPackageInfo(TAILSCALE_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    private fun openTailscaleStore() {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$TAILSCALE_PACKAGE"))
        try {
            startActivity(market)
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$TAILSCALE_PACKAGE")))
        }
    }

    private fun continueAfterTailscale(savedInstanceState: Bundle? = null) {
        val saved = prefs.getString(KEY_URL, null)?.trim().orEmpty()
        if (saved.isEmpty()) {
            showSetup(keepUrl = false)
            return
        }
        urlInput.setText(saved)
        currentServer = servers.find(saved)
        if (savedInstanceState != null && !shouldPromptLegacy(saved)) {
            webView.restoreState(savedInstanceState)
            showBrowser()
            return
        }
        if (shouldPromptLegacy(saved)) {
            showSetup(keepUrl = true)
            promptLegacyPort(saved, fromStartup = true)
            return
        }
        connectTo(saved)
    }

    private fun saveAndConnect() {
        val raw = urlInput.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) {
            Toast.makeText(this, R.string.missing_url, Toast.LENGTH_SHORT).show()
            return
        }
        val normalized = ServerAddress.normalize(raw)
        urlInput.setText(normalized)
        // Typing a different address while a saved server's name is in the box means "new server".
        val typedName = serverNameInput.text?.toString()?.trim().orEmpty()
        val sameServer = currentServer?.let { ServerProfiles.keyOf(it.url) == ServerProfiles.keyOf(normalized) } == true
        pendingName = typedName.takeIf { it.isNotEmpty() && (sameServer || typedName != currentServer?.name) }
        pendingRemember = rememberLogin.isChecked
        if (shouldPromptLegacy(normalized)) {
            promptLegacyPort(normalized, fromStartup = false)
            return
        }
        persistAndConnect(normalized)
    }

    private fun shouldPromptLegacy(url: String): Boolean {
        val port = ServerAddress.portOf(url) ?: return false
        if (!ServerAddress.isLegacyPort(port)) return false
        return prefs.getString(KEY_LEGACY_ACK, null) != url
    }

    private fun promptLegacyPort(url: String, fromStartup: Boolean) {
        val port = ServerAddress.portOf(url) ?: ServerAddress.SUGGESTED_PORT
        AlertDialog.Builder(this)
            .setTitle(R.string.legacy_port_title)
            .setMessage(getString(R.string.legacy_port_message, port))
            .setPositiveButton(R.string.legacy_port_update) { _, _ ->
                persistAndConnect(ServerAddress.withPort(url, ServerAddress.SUGGESTED_PORT))
            }
            .setNegativeButton(getString(R.string.legacy_port_keep, port)) { _, _ ->
                prefs.edit().putString(KEY_LEGACY_ACK, url).apply()
                persistAndConnect(url)
            }
            .setOnCancelListener {
                if (!fromStartup) {
                    /* Stay on the address screen so the port can be edited. */
                }
            }
            .show()
    }

    private var pendingName: String? = null
    private var pendingRemember: Boolean? = null

    private fun persistAndConnect(url: String) {
        val normalized = ServerAddress.normalize(url)
        prefs.edit().putString(KEY_URL, normalized).apply()
        urlInput.setText(normalized)
        var entry = servers.touch(normalized, pendingName)
        pendingRemember?.let { remember ->
            if (entry.rememberLogin != remember) {
                entry = entry.copy(rememberLogin = remember)
                servers.update(entry)
                if (!remember) servers.forgetLogin(entry)
            }
        }
        pendingName = null
        pendingRemember = null
        connectTo(normalized)
    }

    private fun connectTo(url: String) {
        val previous = currentServer
        currentServer = servers.find(url) ?: servers.touch(url, null)
        if (previous != null && previous.id != currentServer?.id) {
            pendingLogin = null
            // A different PC: start from a clean page instead of the old server's history.
            webView.clearHistory()
        }
        showBrowser()
        webView.loadUrl(ServerAddress.homeUrl(url))
    }

    /** 3.33.3 and earlier kept one address. Carry it into the saved server list once. */
    private fun migrateSingleServer() {
        val saved = prefs.getString(KEY_URL, null)?.trim().orEmpty()
        if (saved.isNotEmpty() && servers.find(saved) == null) servers.touch(saved, null)
    }

    private fun switchTo(server: SavedServer) {
        urlInput.setText(server.url)
        serverNameInput.setText(server.name)
        setRememberChecked(server.rememberLogin)
        pendingName = null
        pendingRemember = null
        if (shouldPromptLegacy(server.url)) {
            promptLegacyPort(server.url, fromStartup = false)
            return
        }
        persistAndConnect(server.url)
    }

    private fun renderServers() {
        val list = servers.all()
        val activeKey = prefs.getString(KEY_URL, null)?.let(ServerProfiles::keyOf)
        serversList.removeAllViews()
        serversLabel.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        serversHint.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        val density = resources.displayMetrics.density
        list.forEach { server ->
            val isActive = ServerProfiles.keyOf(server.url) == activeKey
            val tags = buildList {
                if (isActive) add(getString(R.string.server_current))
                if (server.rememberLogin && servers.vault.has(server.id)) add(getString(R.string.server_login_saved_tag))
            }
            val second = server.url + if (tags.isEmpty()) "" else " · " + tags.joinToString(" · ")
            val button = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "${server.name}\n$second"
                isAllCaps = false
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                setTextColor(if (isActive) 0xFF7DD3FC.toInt() else 0xFFE8EEF7.toInt())
                setOnClickListener { switchTo(server) }
                setOnLongClickListener {
                    showServerOptions(server)
                    true
                }
            }
            serversList.addView(
                button,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = (6 * density).toInt()
                },
            )
        }
    }

    private fun showServerOptions(server: SavedServer) {
        val hasLogin = servers.vault.has(server.id)
        val options = buildList {
            add(getString(R.string.server_rename) to { renameServer(server) })
            if (hasLogin) {
                add(
                    getString(R.string.server_forget_login) to {
                        servers.forgetLogin(server)
                        renderServers()
                    },
                )
            }
            add(getString(R.string.server_remove) to { confirmRemoveServer(server) })
        }
        AlertDialog.Builder(this)
            .setTitle(server.name)
            .setItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
            .show()
    }

    private fun renameServer(server: SavedServer) {
        val input = EditText(this).apply {
            setText(server.name)
            setSelection(text.length)
            isSingleLine = true
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.server_rename)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isNotEmpty()) {
                    servers.update(server.copy(name = name.take(40)))
                    if (currentServer?.id == server.id) serverNameInput.setText(name.take(40))
                    renderServers()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmRemoveServer(server: SavedServer) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.server_remove_confirm, server.name))
            .setPositiveButton(R.string.server_remove) { _, _ ->
                servers.delete(server.id)
                if (currentServer?.id == server.id) currentServer = null
                renderServers()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Called for every page load and SPA route change in the WebView. */
    private fun onServerUrlChanged(url: String?) {
        val server = currentServer ?: return
        if (url.isNullOrBlank() || ServerProfiles.keyOf(url) != ServerProfiles.keyOf(server.url)) return
        if (ServerProfiles.isLoginUrl(url)) {
            webView.evaluateJavascript(LOGIN_HOOK, null)
            val fresh = servers.find(server.url) ?: server
            val user = fresh.username
            val password = if (fresh.rememberLogin) servers.vault.load(fresh.id) else null
            if (!user.isNullOrBlank() && !password.isNullOrEmpty()) {
                // Auto sign-in at most once per server per app session; afterwards only pre-fill,
                // so a stale saved password can never loop.
                val submit = fresh.id !in autoSubmitted
                webView.evaluateJavascript(
                    "window.__drivebayFillLogin && window.__drivebayFillLogin(" +
                        ServerProfiles.jsString(user) + "," + ServerProfiles.jsString(password) + "," + submit + ")",
                    null,
                )
            }
            return
        }
        val login = pendingLogin ?: return
        pendingLogin = null
        val fresh = servers.find(server.url) ?: return
        // Signed in. A working login also allows one auto sign-in again later this session.
        autoSubmitted.remove(fresh.id)
        if (!fresh.rememberLogin) return
        val changed = fresh.username != login.first || servers.vault.load(fresh.id) != login.second
        servers.saveLogin(fresh, login.first, login.second)
        currentServer = servers.find(fresh.url)
        if (changed) Toast.makeText(this, getString(R.string.login_saved, fresh.name), Toast.LENGTH_SHORT).show()
    }

    private fun refreshDownloadsSoon() {
        webView.postDelayed({ refreshDownloadsUi() }, 400)
    }

    private fun refreshDownloadsUi() {
        lifecycleScope.launch {
            val jobs = withContext(Dispatchers.IO) { downloadsList.jobs() }
            downloadsAttention = DownloadsOrder.needsAttention(jobs)
            downloadsBtn.text = if (jobs.isEmpty()) getString(R.string.downloads) else getString(R.string.downloads_count, jobs.size)
            downloadsFab.visibility = if (webView.visibility == View.VISIBLE && downloadsAttention > 0) View.VISIBLE else View.GONE
            syncShareChrome()
        }
    }

    /** Banner and Paired PCs stay with the file browser, and only while this phone is shared. */
    private fun syncShareChrome() {
        val show = webView.visibility == View.VISIBLE && phoneShare.enabled()
        val visibility = if (show) View.VISIBLE else View.GONE
        shareBanner.visibility = visibility
        pairedPcsBtn.visibility = visibility
    }

    private fun refreshRemoteDesktopButton() {
        if (!::desktopFab.isInitialized) return
        if (webView.visibility != View.VISIBLE) {
            desktopFab.visibility = View.GONE
            return
        }
        val serverUrl = prefs.getString(KEY_URL, null)
        if (serverUrl.isNullOrBlank()) {
            desktopFab.visibility = View.GONE
            return
        }
        val cookie = CookieManager.getInstance().getCookie(serverUrl).orEmpty()
        if (cookie.isBlank()) {
            desktopFab.visibility = View.GONE
            return
        }
        val userAgent = webView.settings.userAgentString ?: "DriveBayAndroid"
        lifecycleScope.launch {
            val enabled = withContext(Dispatchers.IO) {
                runCatching {
                    val result = DrivebayHttp.request(
                        "GET",
                        RemoteDesktopUrls.statusUrl(serverUrl),
                        cookie,
                        userAgent,
                    )
                    RemoteDesktopStatus.parse(result.status, result.body).enabled
                }.getOrDefault(false)
            }
            desktopFab.visibility = if (enabled && webView.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        }
    }

    private fun openRemoteDesktop() {
        val serverUrl = prefs.getString(KEY_URL, null)
        if (serverUrl.isNullOrBlank()) {
            Toast.makeText(this, R.string.missing_url, Toast.LENGTH_SHORT).show()
            return
        }
        val cookie = CookieManager.getInstance().getCookie(serverUrl).orEmpty()
        if (cookie.isBlank()) {
            Toast.makeText(this, R.string.remote_need_signin, Toast.LENGTH_LONG).show()
            return
        }
        val userAgent = webView.settings.userAgentString ?: "DriveBayAndroid"
        lifecycleScope.launch {
            val status = withContext(Dispatchers.IO) {
                runCatching {
                    val result = DrivebayHttp.request(
                        "GET",
                        RemoteDesktopUrls.statusUrl(serverUrl),
                        cookie,
                        userAgent,
                    )
                    RemoteDesktopStatus.parse(result.status, result.body)
                }.getOrElse { RemoteDesktopStatus(false, false, it.message) }
            }
            if (!status.enabled) {
                desktopFab.visibility = View.GONE
                Toast.makeText(this@MainActivity, status.error ?: getString(R.string.remote_off), Toast.LENGTH_LONG).show()
                return@launch
            }
            startActivity(
                Intent(this@MainActivity, RemoteDesktopActivity::class.java)
                    .putExtra(RemoteDesktopActivity.EXTRA_SERVER, serverUrl)
                    .putExtra(RemoteDesktopActivity.EXTRA_COOKIE, cookie)
                    .putExtra(RemoteDesktopActivity.EXTRA_UA, userAgent),
            )
        }
    }

    private fun showBrowser() {
        tailscalePanel.visibility = View.GONE
        setupPanel.visibility = View.GONE
        webView.visibility = View.VISIBLE
        settingsFab.visibility = View.VISIBLE
        downloadsFab.visibility = if (downloadsAttention > 0) View.VISIBLE else View.GONE
        syncShareChrome()
        refreshRemoteDesktopButton()
    }

    private fun checkForUpdates() {
        Toast.makeText(this, R.string.update_checking, Toast.LENGTH_SHORT).show()
        val started = when (UpdateInstaller.source(this)) {
            UpdateSource.PLAY -> updateGate.checkNow { toastUpdateResult(it) }
            UpdateSource.SIDELOAD -> sideloadUpdates.checkNow { toastUpdateResult(it) }
        }
        if (!started) return
    }

    private fun toastUpdateResult(result: UpdateCheckResult) {
        val message = when (result) {
            UpdateCheckResult.UP_TO_DATE -> R.string.update_up_to_date
            UpdateCheckResult.FAILED -> R.string.update_check_failed
            UpdateCheckResult.UPDATE_AVAILABLE -> return
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun showSetup(keepUrl: Boolean) {
        if (!keepUrl) urlInput.setText("")
        else if (urlInput.text.isNullOrBlank()) {
            urlInput.setText(prefs.getString(KEY_URL, "") ?: "")
        }
        val active = prefs.getString(KEY_URL, null)?.let { servers.find(it) }
        serverNameInput.setText(active?.name.orEmpty())
        setRememberChecked(active?.rememberLogin ?: true)
        renderServers()
        refreshDownloadsUi()
        tailscalePanel.visibility = View.GONE
        webView.visibility = View.GONE
        settingsFab.visibility = View.GONE
        desktopFab.visibility = View.GONE
        downloadsFab.visibility = View.GONE
        setupPanel.visibility = View.VISIBLE
        syncShareChrome()
    }

    private fun showTailscale() {
        webView.visibility = View.GONE
        setupPanel.visibility = View.GONE
        settingsFab.visibility = View.GONE
        desktopFab.visibility = View.GONE
        downloadsFab.visibility = View.GONE
        tailscalePanel.visibility = View.VISIBLE
        syncShareChrome()
    }

    private val folderLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uri = result.data?.data
            if (result.resultCode != RESULT_OK || uri == null) return@registerForActivityResult
            try {
                addSharedFolder(uri)
            } catch (e: Exception) {
                CrashLog.record(this, "Adding a phone-as-drive folder", e)
                showPhoneShareError(getString(R.string.phone_share_err_generic, e.javaClass.simpleName))
                runCatching { renderPhoneShare() }
            }
        }

    private fun addSharedFolder(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: Exception) {
            /* The picker still grants access for this session. */
        }
        val others = phoneShare.folders().filterNot { it.uri == uri.toString() }
        val name = PhoneShareNames.unique(folderName(uri), others.map { it.name })
        phoneShare.setFolders(others + SharedFolder(uri.toString(), name, "ro"))
        renderPhoneShare()
        if (phoneShare.enabled()) startPhoneShare()
    }

    private fun startPhoneShare() {
        val error = PhoneShareService.start(this) ?: return
        showPhoneShareError(getString(R.string.phone_share_err_generic, error.javaClass.simpleName))
    }

    private fun showPhoneShareError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun renderPhoneShare(hostsCsv: String? = null) {
        phoneShareBox.removeAllViews()
        val toggle = CheckBox(this).apply {
            text = getString(R.string.phone_share_toggle)
            setTextColor(0xFFE8EEF7.toInt())
            buttonTintList = android.content.res.ColorStateList.valueOf(0xFF7DD3FC.toInt())
            isChecked = phoneShare.enabled()
            setOnCheckedChangeListener { _, checked ->
                if (updatingShare) return@setOnCheckedChangeListener
                if (!checked) {
                    phoneShare.setEnabled(false)
                    PhoneShareService.stop(this@MainActivity)
                    renderPhoneShare()
                    return@setOnCheckedChangeListener
                }
                updatingShare = true
                isChecked = false
                updatingShare = false
                if (!phoneShare.hasShareSource()) {
                    Toast.makeText(this@MainActivity, R.string.phone_share_need_folder, Toast.LENGTH_LONG).show()
                    return@setOnCheckedChangeListener
                }
                ensureOwner {
                    if (phoneShare.pairs().isEmpty()) {
                        pairPc {

                            phoneShare.setEnabled(true)
                            startPhoneShare()
                        }
                    } else {
                        phoneShare.setEnabled(true)
                        startPhoneShare()
                        renderPhoneShare()
                    }
                }
            }
        }
        phoneShareBox.addView(toggle)
        val pick = MaterialButton(this).apply {
            text = getString(R.string.phone_share_pick)
            isAllCaps = false
            setOnClickListener {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                }
                try {
                    folderLauncher.launch(intent)
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, R.string.phone_share_need_folder, Toast.LENGTH_LONG).show()
                }
            }
        }
        phoneShareBox.addView(pick)
        if (Build.VERSION.SDK_INT >= 30) {
            phoneShareBox.addView(CheckBox(this).apply {
                text = getString(R.string.phone_share_whole)
                setTextColor(0xFFE8EEF7.toInt())
                buttonTintList = android.content.res.ColorStateList.valueOf(0xFF7DD3FC.toInt())
                isChecked = phoneShare.wholePhone() && PhoneShareService.allFilesAccess()
                setOnCheckedChangeListener { _, checked ->
                    if (updatingShare) return@setOnCheckedChangeListener
                    if (checked && !PhoneShareService.allFilesAccess()) {
                        updatingShare = true
                        isChecked = false
                        updatingShare = false
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(R.string.phone_share_whole)
                            .setMessage(R.string.phone_share_whole_explain)
                            .setPositiveButton(R.string.phone_share_whole_open) { _, _ -> openAllFilesSettings() }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                        return@setOnCheckedChangeListener
                    }
                    setWholePhone(checked)
                }
            })
        }
        val errorLog = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.error_log_title)
            isAllCaps = false
            setTextColor(0xFFE8EEF7.toInt())
            setOnClickListener { showErrorLog() }
        }
        phoneShareBox.addView(errorLog)
        if (phoneShare.wholePhone() && PhoneShareService.allFilesAccess()) {
            phoneShareBox.addView(TextView(this).apply {
                text = getString(R.string.phone_share_whole_on)
                setTextColor(0xFFCBD5E1.toInt())
                textSize = 14f
                setPadding(0, 8, 0, 0)
            })
        } else phoneShare.folders().forEach { folder ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            row.addView(TextView(this).apply {
                text = folder.name
                setTextColor(0xFFCBD5E1.toInt())
                textSize = 14f
                setPadding(0, 8, 12, 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = getString(if (folder.access == "rw") R.string.folder_read_write else R.string.folder_read_only)
                isAllCaps = false
                setTextColor(0xFFE8EEF7.toInt())
                setOnClickListener {
                    val next = if (folder.access == "rw") "ro" else "rw"
                    phoneShare.setFolderAccess(folder.name, next)
                    if (phoneShare.enabled()) startPhoneShare()
                    renderPhoneShare()
                }
            })
            phoneShareBox.addView(row)
        }
        if (phoneShare.wholePhone() && PhoneShareService.allFilesAccess()) {
            phoneShareBox.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = getString(if (phoneShare.wholeAccess() == "rw") R.string.folder_read_write else R.string.folder_read_only)
                isAllCaps = false
                setTextColor(0xFFE8EEF7.toInt())
                setOnClickListener {
                    phoneShare.setWholeAccess(if (phoneShare.wholeAccess() == "rw") "ro" else "rw")
                    if (phoneShare.enabled()) startPhoneShare()
                    renderPhoneShare()
                }
            })
        }
        val hosts = when {
            hostsCsv != null -> hostsCsv.split(',').filter { it.isNotBlank() }
            phoneShare.enabled() -> phoneShare.listeningHosts()
            else -> emptyList()
        }
        val status = when {
            !phoneShare.enabled() -> getString(R.string.phone_share_off)
            hosts.isEmpty() -> getString(R.string.phone_share_reconnecting) + "\n" + getString(R.string.phone_share_waiting)
            else -> getString(R.string.phone_share_address, hosts.joinToString("  ") { "http://$it:${PhoneShareService.PORT}/" })
        }
        phoneShareBox.addView(TextView(this).apply {
            text = status
            setTextColor(if (phoneShare.enabled()) 0xFFBBF7D0.toInt() else 0xFF94A3B8.toInt())
            textSize = 13f
            setPadding(0, 12, 0, 0)
        })
        shareBanner.text = PhoneShareLifecycle.bannerText(
            getString(R.string.phone_share_on),
            getString(R.string.phone_share_connected),
            getString(R.string.phone_share_reconnecting),
            hosts,
            PhoneShareService.PORT,
        )
        syncShareChrome()
    }

    /** Named PCs, connected now or last seen. Add, rename, and revoke ask for the owner password. */
    private fun showPairedPcs() {
        if (isFinishing || isDestroyed) return
        pairedDialog?.dismiss()
        val pad = (12 * resources.displayMetrics.density).toInt()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
        }
        val now = System.currentTimeMillis()
        val paired = phoneShare.pairs()
        if (paired.isEmpty()) {
            body.addView(TextView(this).apply {
                text = getString(R.string.phone_share_pairs_empty)
                setTextColor(0xFF94A3B8.toInt())
                textSize = 14f
            })
        }
        paired.forEach { pair -> body.addView(pairRow(pair, now)) }
        if (paired.any { it.codeRecord != null && it.codeFailures >= PhoneShareCode.MAX_FAILURES }) {
            body.addView(TextView(this).apply {
                text = getString(R.string.phone_share_code_locked)
                setTextColor(0xFFFCA5A5.toInt())
                textSize = 13f
                setPadding(0, pad, 0, 0)
            })
        }
        body.addView(MaterialButton(this).apply {
            text = getString(R.string.phone_share_add)
            isAllCaps = false
            setOnClickListener { ensureOwner { pairPc { showPairedPcs() } } }
        })
        val scroll = ScrollView(this).apply { addView(body) }
        pairedDialog = AlertDialog.Builder(this)
            .setTitle(R.string.phone_share_pairs)
            .setView(scroll)
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private fun pairRow(pair: PhonePair, now: Long): LinearLayout {
        val locked = pair.codeRecord != null && pair.codeFailures >= PhoneShareCode.MAX_FAILURES
        val shown = pair.name.ifBlank { getString(R.string.phone_share_default_pc) }
        val status = pairStatus(pair, now)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(TextView(this).apply {
            text = if (locked) {
                getString(R.string.phone_share_pair_row_locked, shown, status)
            } else {
                getString(R.string.phone_share_pair_row, shown, status)
            }
            setTextColor(if (locked) 0xFFFCA5A5.toInt() else 0xFFCBD5E1.toInt())
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.phone_share_rename)
            isAllCaps = false
            setTextColor(0xFFE8EEF7.toInt())
            setOnClickListener { renamePair(pair) { showPairedPcs() } }
        })
        row.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.phone_share_revoke)
            isAllCaps = false
            setTextColor(0xFFFCA5A5.toInt())
            setOnClickListener { confirmRevoke(pair) { showPairedPcs() } }
        })
        return row
    }

    private fun pairStatus(pair: PhonePair, now: Long): String {
        if (PhonePairRules.connectedNow(pair.lastSeenMs, now)) return getString(R.string.phone_share_connected_now)
        val seen = PhonePairRules.lastSeenLabel(pair.lastSeenMs, now)
        if (pair.lastSeenMs <= 0) return seen
        return getString(R.string.phone_share_last_seen, seen)
    }

    fun requestLinkAllFiles() {
        if (PhoneShareService.allFilesAccess()) {
            MesaReciprocal.rememberNeedAllFiles(this, false)
            PhoneShareService.start(this)
            return
        }
        android.app.AlertDialog.Builder(this)
            .setMessage("Allow all-files access so computers you've joined can open this phone's storage.")
            .setPositiveButton(R.string.phone_share_whole_open) { _, _ -> openAllFilesSettings(forLink = true) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openAllFilesSettings(forLink: Boolean = false) {
        if (forLink) awaitingLinkAllFiles = true else awaitingAllFiles = true
        val specific = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
        try {
            startActivity(specific)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (e: Exception) {
                awaitingAllFiles = false
                CrashLog.record(this, "Opening All files access settings", e)
                showPhoneShareError(getString(R.string.phone_share_err_all_files))
            }
        }
    }

    private fun setWholePhone(on: Boolean) {
        phoneShare.setWholePhone(on)
        renderPhoneShare()
        if (phoneShare.enabled()) {
            if (phoneShare.hasShareSource()) {
                // Restart so the server switches between whole phone and picked folders.
                PhoneShareService.stop(this)
                startPhoneShare()
            } else {
                phoneShare.setEnabled(false)
                PhoneShareService.stop(this)
                renderPhoneShare()
            }
        }
    }

    /** Back from Settings: finish turning it on, or turn whole-phone mode off if access was revoked. */
    private fun syncWholePhoneAccess() {
        if (Build.VERSION.SDK_INT < 30) return
        val granted = PhoneShareService.allFilesAccess()
        if (awaitingLinkAllFiles || MesaReciprocal.needsAllFiles(this)) {
            if (awaitingLinkAllFiles) awaitingLinkAllFiles = false
            if (granted) {
                MesaReciprocal.rememberNeedAllFiles(this, false)
                PhoneShareService.start(this)
            }
        }
        if (awaitingAllFiles) {
            awaitingAllFiles = false
            if (granted) setWholePhone(true) else renderPhoneShare()
        } else if (phoneShare.wholePhone() && !granted) {
            setWholePhone(false)
            showPhoneShareError(getString(R.string.phone_share_err_all_files))
        }
    }

    /** Settings: set the owner password, or change it after the current one matches. */
    private fun editOwnerPassword() {
        val record = phoneShare.ownerRecord()
        if (record == null) {
            promptSetOwner {
                Toast.makeText(this, R.string.phone_share_owner_changed, Toast.LENGTH_SHORT).show()
            }
            return
        }
        promptEnterOwner(record, getString(R.string.phone_share_owner_current)) {
            promptSetOwner(R.string.phone_share_owner_change) {
                Toast.makeText(this, R.string.phone_share_owner_changed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Set the owner password the first time, or ask for it. Sharing that is already on does not come through here. */
    private fun ensureOwner(then: () -> Unit) {
        val record = phoneShare.ownerRecord()
        if (record == null) promptSetOwner(then = then) else promptEnterOwner(record, then = then)
    }

    private fun passwordField(): EditText = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val pad = (12 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad, pad, pad)
    }

    private fun promptSetOwner(title: Int = R.string.phone_share_owner_set, then: () -> Unit) {
        val input = passwordField()
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(R.string.phone_share_owner_set_help)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val first = input.text?.toString()?.trim().orEmpty()
                if (!PhoneOwnerPassword.acceptable(first)) {
                    Toast.makeText(this, R.string.phone_share_owner_short, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                promptConfirmOwner(first, then)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun promptConfirmOwner(first: String, then: () -> Unit) {
        val input = passwordField()
        AlertDialog.Builder(this)
            .setTitle(R.string.phone_share_owner_confirm)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val second = input.text?.toString()?.trim().orEmpty()
                if (second != first) {
                    Toast.makeText(this, R.string.phone_share_owner_mismatch, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                phoneShare.setOwnerRecord(PhoneOwnerPassword.hash(first))
                then()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun promptEnterOwner(record: String, message: String? = null, then: () -> Unit) {
        val input = passwordField()
        AlertDialog.Builder(this)
            .setTitle(R.string.phone_share_owner_enter)
            .setMessage(message)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val typed = input.text?.toString()?.trim().orEmpty()
                if (!PhoneOwnerPassword.matches(typed, record)) {
                    Toast.makeText(this, R.string.phone_share_owner_wrong, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                then()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pairPc(after: (() -> Unit)? = null) {
        val input = EditText(this).apply {
            hint = getString(R.string.phone_share_name_hint)
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.phone_share_pair)
            .setMessage(R.string.phone_share_pair_name)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text?.toString().orEmpty()
                val token = PhoneShareAuth.generateToken()
                val code = PhoneShareCode.generate()
                // Only hashes are kept. Each PC is added. A blank name becomes that PC's hostname when it connects.
                phoneShare.addPair(name, PhoneShareAuth.hash(token), PhoneShareCode.hash(code))
                if (phoneShare.enabled()) startPhoneShare()
                AlertDialog.Builder(this)
                    .setTitle(R.string.phone_share_pair)
                    .setMessage(getString(R.string.phone_share_token_once, code, token))
                    .setCancelable(false)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        renderPhoneShare()
                        after?.invoke()
                    }
                    .show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun renamePair(pair: PhonePair, then: (() -> Unit)? = null) {
        ensureOwner {
            val input = EditText(this).apply {
                setText(pair.name)
                hint = getString(R.string.phone_share_name_hint)
                val pad = (12 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
            }
            AlertDialog.Builder(this)
                .setTitle(R.string.phone_share_rename)
                .setView(input)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val typed = input.text?.toString().orEmpty()
                    if (PhonePairRules.storedName(typed).isEmpty()) {
                        Toast.makeText(this, R.string.phone_share_name_blank, Toast.LENGTH_LONG).show()
                        return@setPositiveButton
                    }
                    phoneShare.rename(pair.id, typed)
                    if (phoneShare.enabled()) startPhoneShare()
                    renderPhoneShare()
                    then?.invoke()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun confirmRevoke(pair: PhonePair, then: (() -> Unit)? = null) {
        ensureOwner {
            AlertDialog.Builder(this)
                .setTitle(R.string.phone_share_revoke)
                .setMessage(getString(R.string.phone_share_revoke_confirm, pair.name.ifBlank { getString(R.string.phone_share_default_pc) }))
                .setPositiveButton(R.string.phone_share_revoke) { _, _ ->
                    phoneShare.revoke(pair.id)
                    if (phoneShare.pairs().isEmpty()) {
                        phoneShare.setEnabled(false)
                        PhoneShareService.stop(this)
                    } else if (phoneShare.enabled()) {
                        startPhoneShare()
                    }
                    renderPhoneShare()
                    then?.invoke()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    /**
     * The folder picker returns a tree URI (content://.../tree/primary%3ADCIM). Querying a tree URI
     * directly throws UnsupportedOperationException ("Unsupported Uri"), which crashed 3.34.0 right
     * after a folder was picked. Ask about the tree's root document instead, and never throw.
     */
    private fun folderName(treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        val queried = runCatching {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId ?: return@runCatching null)
            contentResolver.query(docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        if (!queried.isNullOrBlank()) return PhoneShareNames.clean(queried)
        return PhoneShareNames.fromTreeDocumentId(docId ?: treeUri.lastPathSegment)
    }

    private fun showErrorLog() {
        val log = CrashLog.read(this)
        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.error_log_title)
            .setMessage(log ?: getString(R.string.error_log_empty))
            .setNegativeButton(R.string.close, null)
        if (log != null) {
            builder.setPositiveButton(R.string.error_log_share) { _, _ ->
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "Drivebay error log")
                    putExtra(Intent.EXTRA_TEXT, log)
                }
                try {
                    startActivity(Intent.createChooser(send, getString(R.string.error_log_share)))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this, R.string.error_log_empty, Toast.LENGTH_SHORT).show()
                }
            }
            builder.setNeutralButton(R.string.error_log_clear) { _, _ -> CrashLog.clear(this) }
        }
        builder.show()
    }

    private fun chosenUris(resultCode: Int, data: Intent?): List<Uri>? {
        if (resultCode != RESULT_OK || data == null) return null
        val clip = data.clipData
        return when {
            clip != null && clip.itemCount > 0 -> List(clip.itemCount) { clip.getItemAt(it).uri }
            data.data != null -> listOf(data.data!!)
            else -> null
        }
    }

    private fun displayName(uri: Uri): String {
        val queried = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
        return DownloadNames.safeFileName(queried ?: uri.lastPathSegment ?: "upload")
    }

    private fun displaySize(uri: Uri): Long {
        val queried = contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
        }
        return queried ?: -1L
    }

    private fun copyForWebView(uri: Uri, index: Int): Uri {
        return try {
            val dest = UploadPicker.uploadFile(cacheDir, displayName(uri), index)
            contentResolver.openInputStream(uri)?.use { input -> dest.outputStream().use { input.copyTo(it) } }
                ?: return uri
            Uri.fromFile(dest)
        } catch (_: Exception) {
            uri
        }
    }

    private fun looksLikeDownload(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("/api/download")
    }

    private fun beginShare(json: String) {
        val items = PhoneSend.parse(json)
        if (items.isEmpty()) {
            Toast.makeText(this, R.string.share_failed, Toast.LENGTH_LONG).show()
            return
        }
        val allowedHost = prefs.getString(KEY_URL, null)?.let(ServerAddress::hostOf)
        if (allowedHost.isNullOrBlank() || items.any { !allowedHost.equals(ServerAddress.hostOf(it.url), ignoreCase = true) }) {
            Toast.makeText(this, R.string.download_need_http, Toast.LENGTH_LONG).show()
            return
        }
        if (items.sumOf { it.size } > PhoneSend.MAX_TOTAL_BYTES) {
            Toast.makeText(this, R.string.share_too_large, Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, R.string.share_preparing, Toast.LENGTH_SHORT).show()
        CookieManager.getInstance().flush()
        val agent = webView.settings.userAgentString.orEmpty()
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) {
                val dir = File(cacheDir, "share")
                dir.deleteRecursively()
                dir.mkdirs()
                val names = PhoneSend.dedupe(items.map { it.name })
                items.mapIndexedNotNull { index, item ->
                    runCatching {
                        val target = File(dir, names[index])
                        val connection = (java.net.URL(item.url).openConnection() as java.net.HttpURLConnection).apply {
                            val cookie = CookieManager.getInstance().getCookie(item.url).orEmpty()
                            if (cookie.isNotEmpty()) setRequestProperty("Cookie", cookie)
                            if (agent.isNotEmpty()) setRequestProperty("User-Agent", agent)
                            connectTimeout = 15_000
                            readTimeout = 60_000
                        }
                        try {
                            if (connection.responseCode !in 200..299) return@runCatching null
                            connection.inputStream.use { input -> target.outputStream().use { input.copyTo(it) } }
                            target
                        } finally {
                            connection.disconnect()
                        }
                    }.getOrNull()
                }
            }
            if (files.isEmpty()) {
                Toast.makeText(this@MainActivity, R.string.share_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            val authority = "$packageName.fileprovider"
            val uris = files.map { FileProvider.getUriForFile(this@MainActivity, authority, it) }
            val types = files.map { PhoneSend.mimeOf(it.name) }
            val send = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).apply {
                    type = types.first()
                    putExtra(Intent.EXTRA_STREAM, uris.first())
                }
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = PhoneSend.commonMime(types)
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                }
            }
            val clip = android.content.ClipData.newRawUri(files.first().name, uris.first())
            uris.drop(1).forEach { clip.addItem(android.content.ClipData.Item(it)) }
            send.clipData = clip
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                startActivity(Intent.createChooser(send, getString(R.string.share_title)))
            } catch (_: Exception) {
                Toast.makeText(this@MainActivity, R.string.share_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun beginDownload(url: String, suggestedName: String?, knownSize: Long?) {
        val httpUrl = toHttpDownloadUrl(url)
        if (httpUrl.isNullOrBlank()) {
            Toast.makeText(this, R.string.download_need_http, Toast.LENGTH_LONG).show()
            return
        }
        val allowedHost = prefs.getString(KEY_URL, null)?.let(ServerAddress::hostOf)
        val targetHost = ServerAddress.hostOf(httpUrl)
        if (allowedHost.isNullOrBlank() || !allowedHost.equals(targetHost, ignoreCase = true)) {
            Toast.makeText(this, R.string.download_need_http, Toast.LENGTH_LONG).show()
            return
        }
        val name = DownloadNames.fileNameFromDownloadUrl(httpUrl, suggestedName)
        lifecycleScope.launch {
            val size = knownSize?.takeIf { it > 0L } ?: withContext(Dispatchers.IO) {
                runCatching {
                    val cookie = CookieManager.getInstance().getCookie(httpUrl).orEmpty()
                    ChunkDownloader.probe(
                        DownloadJob(
                            id = "probe",
                            url = httpUrl,
                            fileName = name,
                            cookie = cookie,
                            userAgent = webView.settings.userAgentString.orEmpty(),
                            totalBytes = -1L,
                            downloadedBytes = 0L,
                            etag = null,
                            mime = null,
                            wifiOnly = false,
                            state = DownloadJob.STATE_QUEUED,
                            error = null,
                            createdAt = 0L,
                        ),
                    ).total
                }.getOrDefault(-1L)
            }
            if (size >= DownloadPlan.LARGE_FILE_BYTES && !prefs.getBoolean(KEY_WIFI_ASKED, false)) {
                promptLargeFile(httpUrl, name, size)
            } else {
                val wifiOnly = size >= DownloadPlan.LARGE_FILE_BYTES && prefs.getBoolean(KEY_WIFI_ONLY, false)
                stageDownload(httpUrl, name, size, wifiOnly)
            }
        }
    }

    private fun promptLargeFile(url: String, name: String, size: Long) {
        AlertDialog.Builder(this)
            .setTitle(name)
            .setMessage("This file is large. Save it to Downloads/Drivebay on Wi-Fi only, or on any network?")
            .setPositiveButton("Wi-Fi only") { _, _ ->
                prefs.edit().putBoolean(KEY_WIFI_ONLY, true).putBoolean(KEY_WIFI_ASKED, true).apply()
                wifiOnlyLarge.isChecked = true
                stageDownload(url, name, size, wifiOnly = true)
            }
            .setNegativeButton("Any network") { _, _ ->
                prefs.edit().putBoolean(KEY_WIFI_ONLY, false).putBoolean(KEY_WIFI_ASKED, true).apply()
                wifiOnlyLarge.isChecked = false
                stageDownload(url, name, size, wifiOnly = false)
            }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    private fun stageDownload(url: String, name: String, size: Long, wifiOnly: Boolean) {
        CookieManager.getInstance().flush()
        val cookie = CookieManager.getInstance().getCookie(url).orEmpty()
        val pending = PendingDownload(url, name, cookie, webView.settings.userAgentString.orEmpty(), size, wifiOnly)
        if (Build.VERSION.SDK_INT <= 28 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownload = pending
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE)
            return
        }
        enqueue(pending)
    }

    private fun enqueue(pending: PendingDownload) {
        DrivebayDownloadService.enqueue(
            this,
            pending.url,
            pending.name,
            pending.cookie,
            pending.userAgent,
            pending.size,
            pending.wifiOnly,
        )
        Toast.makeText(this, R.string.download_started, Toast.LENGTH_SHORT).show()
    }

    private fun toHttpDownloadUrl(url: String): String? {
        val parsed = Uri.parse(url)
        val scheme = parsed.scheme?.lowercase()
        if (scheme == "http" || scheme == "https") return url
        if (scheme == "blob" || scheme == "data") return null
        val base = webView.url ?: return null
        return try {
            java.net.URL(java.net.URL(base), url).toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun offerOpenShare(name: String, uri: Uri, mime: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.download_saved)
            .setMessage(name)
            .setPositiveButton(R.string.download_open) { _, _ ->
                startActivity(Intent(this, DownloadOpenActivity::class.java).also {
                    DownloadOpenActivity.fill(it, uri, mime, name, share = false)
                })
            }
            .setNegativeButton(R.string.download_share) { _, _ ->
                startActivity(Intent(this, DownloadOpenActivity::class.java).also {
                    DownloadOpenActivity.fill(it, uri, mime, name, share = true)
                })
            }
            .setNeutralButton(R.string.download_done, null)
            .show()
    }

    private inner class DrivebayJs {
        @JavascriptInterface
        fun download(url: String, fileName: String, size: String) {
            val bytes = size.toLongOrNull() ?: size.toDoubleOrNull()?.toLong() ?: -1L
            runOnUiThread { beginDownload(url, fileName, bytes.takeIf { it > 0L }) }
        }

        @JavascriptInterface
        fun openAppSettings() {
            runOnUiThread { showSetup(keepUrl = true) }
        }

        /** The sign-in form was submitted. Saved only after the page leaves /login (i.e. it worked). */
        @JavascriptInterface
        fun loginSubmitted(username: String, password: String) {
            runOnUiThread {
                val server = currentServer ?: return@runOnUiThread
                val page = webView.url ?: return@runOnUiThread
                if (ServerProfiles.keyOf(page) != ServerProfiles.keyOf(server.url)) return@runOnUiThread
                if (!ServerProfiles.isLoginUrl(page)) return@runOnUiThread
                val user = username.trim()
                if (user.isEmpty() || password.isEmpty() || user.length > 200 || password.length > 1000) return@runOnUiThread
                pendingLogin = user to password
            }
        }

        /** The page auto-clicked Unlock with the remembered login. */
        @JavascriptInterface
        fun autoSignInTried() {
            runOnUiThread { currentServer?.let { autoSubmitted.add(it.id) } }
        }

        /** Send to in the file browser menu. Opens the Android share sheet. */
        @JavascriptInterface
        fun shareFiles(json: String) {
            runOnUiThread { beginShare(json) }
        }

        /** The Upload button in the Android app. The WebView file input is not used for this path. */
        @JavascriptInterface
        fun pickUpload(parent: String) {
            runOnUiThread {
                val folder = parent.trim()
                if (folder.isEmpty()) return@runOnUiThread
                uploadParent = folder
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try {
                    uploadLauncher.launch(intent)
                } catch (_: Exception) {
                    uploadParent = null
                    Toast.makeText(this@MainActivity, R.string.upload_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private data class PendingDownload(
        val url: String,
        val name: String,
        val cookie: String,
        val userAgent: String,
        val size: Long,
        val wifiOnly: Boolean,
    )

    companion object {
        const val UPDATE_CONFIG_URL = "https://mesaandmoon.com/apps/drivebay/version.json"
        private const val PREFS = "drivebay"
        private const val KEY_URL = "server_url"
        private const val KEY_TAILSCALE_SKIP = "tailscale_skip"
        private const val KEY_LEGACY_ACK = "legacy_port_ack"
        private const val KEY_WIFI_ONLY = "wifi_only_large"
        private const val KEY_WIFI_ASKED = "wifi_only_asked"
        private const val TAILSCALE_PACKAGE = "com.tailscale.ipn"
        private const val REQ_NOTIFICATIONS = 21
        private const val REQ_STORAGE = 22
        private val PAGE_HOOK = """
            (function(){
              window.__DRIVEBAY_ANDROID = true;
              if (document.body) document.body.classList.add('android-app');
              if (window.__drivebayFetchPatched || typeof window.fetch !== 'function') return;
              window.__drivebayFetchPatched = true;
              var orig = window.fetch;
              window.fetch = function(input, init) {
                try {
                  var url = (typeof input === 'string') ? input : (input && input.url) ? input.url : '';
                  if (url.indexOf('/api/download') !== -1 && window.DrivebayNative && window.DrivebayNative.download) {
                    var abs = new URL(url, location.href).href;
                    var name = '';
                    try { name = (new URL(abs).searchParams.get('path') || '').split(/[\\/]/).pop() || ''; } catch (e) {}
                    window.DrivebayNative.download(abs, name, '0');
                    return Promise.resolve(new Response(new Blob(), { status: 200 }));
                  }
                } catch (e) {}
                return orig.apply(this, arguments);
              };
            })();
        """.trimIndent()
        /** Watches the Drivebay sign-in form, and fills it from a remembered login when asked. */
        private val LOGIN_HOOK = """
            (function(){
              if (window.__drivebayLoginHooked) return;
              window.__drivebayLoginHooked = true;
              document.addEventListener('submit', function(e) {
                try {
                  var u = document.getElementById('username');
                  var p = document.getElementById('password');
                  if (!u || !p || !window.DrivebayNative || !window.DrivebayNative.loginSubmitted) return;
                  if (u.value && p.value) window.DrivebayNative.loginSubmitted(String(u.value), String(p.value));
                } catch (err) {}
              }, true);
              window.__drivebayFillLogin = function(user, pass, submit) {
                var tries = 0;
                var setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
                function put(el, v) {
                  setter.call(el, v);
                  el.dispatchEvent(new Event('input', { bubbles: true }));
                  el.dispatchEvent(new Event('change', { bubbles: true }));
                }
                (function attempt() {
                  var u = document.getElementById('username');
                  var p = document.getElementById('password');
                  // Only the normal sign-in form. The first-run "Set the lock" form has a confirm box.
                  if (!u || !p || document.getElementById('confirm')) {
                    if (++tries < 60) setTimeout(attempt, 150);
                    return;
                  }
                  if (p.value) return;
                  put(u, user);
                  put(p, pass);
                  if (!submit || window.__drivebayAutoTried) return;
                  window.__drivebayAutoTried = true;
                  try { window.DrivebayNative.autoSignInTried(); } catch (err) {}
                  setTimeout(function() {
                    var form = p.form;
                    var btn = form && form.querySelector('button[type=submit]');
                    if (btn && !btn.disabled) btn.click();
                  }, 200);
                })();
              };
            })();
        """.trimIndent()
        private val BACK_JS = """
            (function(){
              try {
                if (typeof window.__drivebayAndroidBack !== 'function') return -1;
                return window.__drivebayAndroidBack() ? 1 : 0;
              } catch (e) { return -1; }
            })()
        """.trimIndent()
    }
}
