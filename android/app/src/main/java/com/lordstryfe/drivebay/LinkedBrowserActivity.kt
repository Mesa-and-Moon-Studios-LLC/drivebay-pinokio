package com.lordstryfe.drivebay

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The file explorer: this phone's storage and every machine this phone has a grant for, in one place.
 *
 * - Opens on the machine's home folder with its drive meters under the bar.
 * - One action bar is pinned above everything. It carries select actions, rename, new folder, delete
 *   confirmation, transfer progress, and "N items to paste". It stays put as you change folder or machine.
 * - Copy and move work between any two machines; same-machine jobs use the host's own COPY and MOVE.
 * - Every call runs off the main thread. Writes disappear when a grant is read-only or the host refuses them.
 */
class LinkedBrowserActivity : AppCompatActivity() {
    private enum class Bar { NONE, SELECT, CLIP, RENAME, MKDIR, DELETE, JOB }

    private class Job(val label: String) {
        val cancel = AtomicBoolean(false)
    }

    private class JobEnd(
        val error: String? = null,
        val status: Int? = null,
        val done: String? = null,
        val action: String? = null,
        val reload: Boolean = true,
        val after: (() -> Unit)? = null,
    )

    private val sources = LinkedHashMap<String, XSource>()
    private lateinit var cur: XSource
    private var path = DavBrowse.ROOT
    private var entries: List<DavBrowse.Entry> = emptyList()
    private var shown: List<DavBrowse.Entry> = emptyList()
    private var selfEntry: DavBrowse.Entry? = null
    private val volumesOf = HashMap<String, List<XVolume>>()
    private val homeOf = HashMap<String, String>()
    private val lastPath = HashMap<String, String>()
    private val selected = LinkedHashSet<String>()
    private var barMode = Bar.NONE
    private var renameTarget: DavBrowse.Entry? = null
    private var deleteTargets: List<DavBrowse.Entry> = emptyList()
    private var job: Job? = null
    private var jobText = ""
    private var filter = ""
    private var deep: List<DavBrowse.Entry>? = null
    private var sortKey = DavBrowse.SortKey.NAME
    private var sortDesc = false
    private var showHidden = false
    private var generation = 0
    private var searchGen = 0
    private var loaded = false

    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var titleView: TextView
    private lateinit var uploadBtn: TextView
    private lateinit var folderBtn: TextView
    private lateinit var crumbScroll: HorizontalScrollView
    private lateinit var crumbRow: LinearLayout
    private lateinit var searchRow: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var metersBox: LinearLayout
    private lateinit var footer: TextView
    private lateinit var list: ListView
    private lateinit var statusBox: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var statusBtn: TextView
    private lateinit var loadingBar: ProgressBar
    private lateinit var pull: PullRefresh

    private lateinit var actionBar: LinearLayout
    private lateinit var barClose: TextView
    private lateinit var barMsg: TextView
    private lateinit var barInput: EditText
    private lateinit var barJob: ProgressBar
    private lateinit var btnA: TextView
    private lateinit var btnB: TextView
    private lateinit var btnC: TextView
    private lateinit var btnD: TextView

    private val picker = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (!uris.isNullOrEmpty()) upload(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("explorer", MODE_PRIVATE)
        sortKey = runCatching { DavBrowse.SortKey.valueOf(prefs.getString("sort", "NAME").orEmpty()) }.getOrDefault(DavBrowse.SortKey.NAME)
        sortDesc = prefs.getBoolean("desc", false)
        showHidden = prefs.getBoolean("hidden", false)

        val local = LocalXSource(
            FilePhoneStore(Environment.getExternalStorageDirectory()) { PhoneShareService.allFilesAccess() },
            { PhoneShareService.allFilesAccess() },
        )
        sources[local.id] = local
        val vault = runCatching { CredentialVault(this) }.getOrNull()
        val peers = runCatching { JSONArray(intent?.getStringExtra(EXTRA_PEERS).orEmpty().ifBlank { "[]" }) }.getOrDefault(JSONArray())
        for (i in 0 until peers.length()) {
            val peer = peers.optJSONObject(i) ?: continue
            val id = peer.optString("id")
            val url = peer.optString("url")
            val token = runCatching { vault?.load("link-$id") }.getOrNull().orEmpty()
            if (id.isBlank() || url.isBlank() || token.isBlank()) continue
            sources[id] = DavXSource(id, peer.optString("name").ifBlank { "Machine" }, DavSession(url, token), peer.optBoolean("phone"))
        }
        val wanted = intent?.getStringExtra(EXTRA_MACHINE_ID).orEmpty()
        if (wanted.isNotBlank() && wanted != LocalXSource.THIS_PHONE && sources[wanted] == null) {
            Toast.makeText(this, "This phone is not joined to that machine yet.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        cur = sources[wanted] ?: local
        buildUi()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = back()
        })
        switchTo(cur)
    }

    // ---- helpers ----

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun ui(block: () -> Unit) = runOnUiThread { if (!isFinishing && !isDestroyed) block() }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private fun bg(name: String, onError: (() -> Unit)? = null, block: () -> Unit) {
        thread(name = name) {
            try {
                block()
            } catch (err: Throwable) {
                ui {
                    onError?.invoke()
                    toast("Something went wrong: " + (err.message ?: err.javaClass.simpleName))
                }
            }
        }
    }

    private fun textButton(label: String, click: () -> Unit) = TextView(this).apply {
        text = label
        setTextColor(ACCENT)
        textSize = 14f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(9), dp(12), dp(9), dp(12))
        setOnClickListener { click() }
    }

    private fun iconButton(glyph: String, description: String, click: () -> Unit) = TextView(this).apply {
        text = glyph
        textSize = 20f
        gravity = Gravity.CENTER
        setTextColor(TEXT)
        contentDescription = description
        minWidth = dp(40)
        setPadding(dp(6), dp(10), dp(6), dp(10))
        setOnClickListener { click() }
    }

    // ---- UI ----

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // The pinned action bar. First child, so it is always at the very top.
        actionBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BAR)
            visibility = View.GONE
            setPadding(dp(8), dp(2), dp(4), dp(2))
        }
        val barRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        barClose = TextView(this).apply {
            text = "\u2715"
            textSize = 18f
            setTextColor(TEXT)
            contentDescription = "Clear selection"
            setPadding(dp(8), dp(10), dp(10), dp(10))
            setOnClickListener { clearSelection() }
        }
        barMsg = TextView(this).apply {
            textSize = 14f
            setTextColor(TEXT)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        btnA = textButton("") {}
        btnB = textButton("") {}
        btnC = textButton("") {}
        btnD = textButton("") {}
        barRow.addView(barClose)
        barRow.addView(barMsg, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        barRow.addView(btnA)
        barRow.addView(btnB)
        barRow.addView(btnC)
        barRow.addView(btnD)
        actionBar.addView(barRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        barInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
            setTextColor(TEXT)
            setHintTextColor(MUTED)
            textSize = 15f
            imeOptions = EditorInfo.IME_ACTION_DONE
            visibility = View.GONE
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_DONE || (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                    submitInput()
                    true
                } else {
                    false
                }
            }
        }
        actionBar.addView(barInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        barJob = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 1000
            visibility = View.GONE
        }
        actionBar.addView(barJob, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)).apply { bottomMargin = dp(4) })
        root.addView(actionBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SURFACE)
            setPadding(dp(4), 0, dp(4), 0)
        }
        toolbar.addView(iconButton("\u2190", "Back") { back() })
        titleView = TextView(this).apply {
            textSize = 17f
            setTextColor(TEXT)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4), dp(8), dp(4), dp(8))
            setOnClickListener { chooseMachine() }
        }
        toolbar.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        folderBtn = iconButton("\uD83D\uDCC1\u207A", "New folder") { startMkdir() }
        uploadBtn = iconButton("\u2B06", "Upload") { if (canWrite("upload")) picker.launch("*/*") else toast(noWriteReason()) }
        toolbar.addView(folderBtn)
        toolbar.addView(uploadBtn)
        toolbar.addView(iconButton("\uD83D\uDD0D", "Search") { toggleSearch() })
        toolbar.addView(iconButton("\u22EE", "More") { moreMenu() })
        root.addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)))

        crumbRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
        }
        crumbScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(BG)
            addView(crumbRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)))
        }
        root.addView(crumbScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)))

        searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SURFACE)
            setPadding(dp(12), 0, dp(4), 0)
            visibility = View.GONE
        }
        searchInput = EditText(this).apply {
            hint = "Filter this folder. Search key looks in subfolders."
            setHintTextColor(MUTED)
            setTextColor(TEXT)
            textSize = 14f
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = null
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    filter = s?.toString().orEmpty().trim()
                    if (deep != null) {
                        searchGen++
                        deep = null
                    }
                    applyView()
                }
            })
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    deepSearch(text?.toString().orEmpty().trim())
                    true
                } else {
                    false
                }
            }
        }
        searchRow.addView(searchInput, LinearLayout.LayoutParams(0, dp(44), 1f))
        searchRow.addView(iconButton("\u2715", "Close search") { toggleSearch() })
        root.addView(searchRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        loadingBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.INVISIBLE
        }
        root.addView(loadingBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))

        metersBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(SURFACE)
            setPadding(dp(14), dp(6), dp(14), dp(8))
            visibility = View.GONE
        }
        root.addView(metersBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        list = ListView(this).apply {
            divider = ColorDrawable(DIVIDER)
            dividerHeight = 1
            selector = ColorDrawable(0x22FFFFFF)
            setBackgroundColor(BG)
            adapter = Adapter()
            setOnItemClickListener { _, _, position, _ -> shown.getOrNull(position)?.let(::onTap) }
            setOnItemLongClickListener { _, _, position, _ ->
                shown.getOrNull(position)?.let(::toggleSelect)
                true
            }
        }
        statusText = TextView(this).apply {
            textSize = 15f
            setTextColor(MUTED)
            gravity = Gravity.CENTER
        }
        statusBtn = textButton("") {}
        statusBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(32), dp(32), dp(32), dp(32))
            visibility = View.GONE
            addView(statusText)
            addView(statusBtn)
        }
        pull = PullRefresh(this, { list }) { refresh() }
        pull.addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val frame = FrameLayout(this)
        frame.addView(pull, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.addView(statusBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        footer = TextView(this).apply {
            textSize = 12f
            setTextColor(MUTED)
            setBackgroundColor(SURFACE)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            visibility = View.GONE
        }
        root.addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)
        renderBar()
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = convertView as? LinearLayout ?: LinearLayout(this@LinkedBrowserActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(10))
                minimumHeight = dp(60)
                val icon = TextView(context).apply { textSize = 24f; gravity = Gravity.CENTER; tag = "icon" }
                addView(icon, LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.WRAP_CONTENT))
                val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                texts.addView(TextView(context).apply {
                    tag = "name"; textSize = 16f; setTextColor(TEXT); maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE
                })
                texts.addView(TextView(context).apply {
                    tag = "sub"; textSize = 12f; setTextColor(MUTED); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                })
                addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(10) })
                addView(TextView(context).apply { tag = "chev"; text = "\u203A"; textSize = 22f; setTextColor(MUTED) })
            }
            val entry = shown[position]
            val atDrives = atDriveList()
            val chosen = entry.path in selected
            row.setBackgroundColor(if (chosen) SELECTED else Color.TRANSPARENT)
            val icon = row.findViewWithTag<TextView>("icon")
            icon.text = if (chosen) "\u2611" else if (selected.isNotEmpty()) "\u2610" else DavBrowse.icon(entry, atDrives)
            val cut = ExplorerClipboard.clip?.let { c -> c.move && c.items.any { it.sourceId == cur.id && it.path == entry.path } } == true
            row.alpha = if (cut) 0.5f else 1f
            row.findViewWithTag<TextView>("name").text = entry.name
            val sub = row.findViewWithTag<TextView>("sub")
            val subtitle = when {
                deep != null -> (DavBrowse.parent(entry.path) ?: "/") + (if (entry.isDir) "" else "  \u00B7  " + DavBrowse.formatSize(entry.size))
                atDrives -> "Drive" + volumeFor(entry.path)?.let { " \u00B7 " + DavBrowse.meterLabel(it.total, it.free) }.orEmpty()
                else -> DavBrowse.subtitle(entry)
            }
            sub.text = subtitle
            sub.visibility = if (subtitle.isEmpty()) View.GONE else View.VISIBLE
            row.findViewWithTag<TextView>("chev").visibility = if (entry.isDir && selected.isEmpty()) View.VISIBLE else View.GONE
            return row
        }
    }

    /** Pull down from the top of the list to refresh. */
    private class PullRefresh(
        context: Context,
        private val target: () -> View,
        private val onRefresh: () -> Unit,
    ) : FrameLayout(context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private val threshold = 96 * resources.displayMetrics.density
        private var startY = 0f
        private var pulling = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startY = ev.y; pulling = false }
                MotionEvent.ACTION_MOVE -> {
                    if (!pulling && ev.y - startY > slop && !target().canScrollVertically(-1)) pulling = true
                }
            }
            return pulling
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> if (pulling) target().translationY = ((ev.y - startY) / 2).coerceIn(0f, threshold)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val shouldRefresh = pulling && ev.actionMasked == MotionEvent.ACTION_UP && (ev.y - startY) / 2 >= threshold * 0.6f
                    pulling = false
                    target().animate().translationY(0f).setDuration(150).start()
                    if (shouldRefresh) onRefresh()
                }
            }
            return true
        }
    }

    // ---- State derived from where we are ----

    private fun atDriveList() = !cur.isThisPhone && DavBrowse.isRoot(path)

    private fun volumeFor(p: String): XVolume? {
        val vols = volumesOf[cur.id].orEmpty()
        val norm = DavBrowse.folderPath(p)
        return vols.filter { DavBrowse.folderPath(it.path).let { v -> v == "/" || norm.startsWith(v) } }.maxByOrNull { it.path.length }
    }

    private fun atHome(): Boolean = DavBrowse.folderPath(path) == DavBrowse.folderPath(homeOf[cur.id] ?: DavBrowse.ROOT) || atDriveList()

    private fun blockedSet(): MutableSet<String> = blocked.getOrPut(cur.id) { ConcurrentHashMap.newKeySet() }

    private fun readOnlyHere(): Boolean = selfEntry?.access == "ro" || volumeFor(path)?.readOnly == true

    /** Writes are never offered at the drive list, on a read-only share, or after the host has refused them. */
    private fun canWrite(action: String): Boolean {
        if (atDriveList() || deep != null) return false
        if (readOnlyHere()) return false
        val drive = DavBrowse.driveOf(path).orEmpty()
        val set = blockedSet()
        return "ro:$drive" !in set && action !in set
    }

    private fun noWriteReason(): String = when {
        atDriveList() -> "Open a drive first. Nothing can be put at the drive list."
        deep != null -> "Leave the search results first."
        readOnlyHere() || "ro:${DavBrowse.driveOf(path).orEmpty()}" in blockedSet() -> "This share is read-only."
        else -> "This machine does not let this phone change things here."
    }

    private fun learnRefusal(action: String, message: String) {
        val drive = DavBrowse.driveOf(path).orEmpty()
        if (message.contains("read-only", ignoreCase = true)) blockedSet().add("ro:$drive") else blockedSet().add(action)
        renderAll()
    }

    private fun failed(status: Int?, message: String, action: String? = null) {
        if (action != null && DavBrowse.isRefusal(status)) learnRefusal(action, message)
        toast(message)
    }

    // ---- Machine switching and navigation ----

    private fun chooseMachine() {
        if (sources.size < 2) {
            toast("Join another device from My devices to browse it here.")
            return
        }
        val all = sources.values.toList()
        AlertDialog.Builder(this)
            .setTitle("Browse")
            .setItems(all.map { (if (it.id == cur.id) "\u2713  " else "") + it.name }.toTypedArray()) { _, which -> switchTo(all[which]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun switchTo(target: XSource) {
        if (loaded) lastPath[cur.id] = path
        cur = target
        clearSelection(render = false)
        barMode = Bar.NONE
        filter = ""
        deep = null
        if (::searchInput.isInitialized) searchInput.setText("")
        loaded = true
        entries = emptyList()
        shown = emptyList()
        selfEntry = null
        load(lastPath[target.id], landing = lastPath[target.id] == null)
    }

    private fun back() {
        when {
            searchRow.visibility == View.VISIBLE -> toggleSearch()
            selected.isNotEmpty() -> clearSelection()
            barMode != Bar.NONE && job == null -> cancelBar()
            else -> {
                val up = if (deep != null) null else DavBrowse.parent(path)
                if (deep != null) {
                    deep = null
                    applyView()
                } else if (up == null || atDriveList()) {
                    finish()
                } else {
                    load(up)
                }
            }
        }
    }

    private fun refresh() = load(path)

    private fun load(target: String?, landing: Boolean = false) {
        val src = cur
        val mine = ++generation
        loadingBar.visibility = View.VISIBLE
        statusBox.visibility = View.GONE
        bg("explorer-list", onError = { if (mine == generation) loadingBar.visibility = View.INVISIBLE }) {
            var folder = target ?: DavBrowse.ROOT
            if (landing || target == null) {
                folder = runCatching { src.home() }.getOrDefault(DavBrowse.ROOT)
                homeOf[src.id] = folder
            }
            val result = src.list(folder)
            val wantsVolumes = landing || DavBrowse.isRoot(folder) || DavBrowse.folderPath(folder) == DavBrowse.folderPath(homeOf[src.id] ?: "/") || volumesOf[src.id] == null
            val vols = if (wantsVolumes && result is XListing.Ok) runCatching { src.volumes() }.getOrNull() else null
            ui {
                if (mine != generation || src.id != cur.id) return@ui
                loadingBar.visibility = View.INVISIBLE
                when (result) {
                    is XListing.Ok -> {
                        val folderChanged = DavBrowse.folderPath(folder) != DavBrowse.folderPath(path)
                        if (vols != null) volumesOf[src.id] = vols
                        path = DavBrowse.folderPath(folder)
                        lastPath[src.id] = path
                        entries = result.entries
                        selfEntry = result.self
                        if (folderChanged) {
                            selected.clear()
                            deep = null
                            if (filter.isNotEmpty()) searchInput.setText("")
                        } else {
                            selected.retainAll(entries.map { it.path }.toSet())
                        }
                        applyView()
                        if (folderChanged) list.setSelection(0)
                    }
                    is XListing.Fail -> {
                        entries = emptyList()
                        shown = emptyList()
                        selfEntry = null
                        renderAll()
                        showStatus(result.message, errorAction(result))
                        if (DavBrowse.isRefusal(result.status)) toast(result.message)
                    }
                }
            }
        }
    }

    private fun errorAction(result: XListing.Fail): Pair<String, () -> Unit> =
        if (cur.isThisPhone && result.status == 403) "Allow access" to { requestAllFilesAccess() } else "Try again" to { refresh() }

    private fun requestAllFilesAccess() {
        runCatching {
            if (Build.VERSION.SDK_INT >= 30) {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            }
        }.onFailure { runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } }
    }

    override fun onResume() {
        super.onResume()
        // Back from the All files access screen: try the phone's storage again.
        if (loaded && cur.isThisPhone && statusBox.visibility == View.VISIBLE && PhoneShareService.allFilesAccess()) refresh()
    }

    private fun showStatus(text: String, action: Pair<String, () -> Unit>?) {
        statusBox.visibility = View.VISIBLE
        statusText.text = text
        if (action == null) {
            statusBtn.visibility = View.GONE
        } else {
            statusBtn.visibility = View.VISIBLE
            statusBtn.text = action.first
            statusBtn.setOnClickListener { action.second() }
        }
    }

    // ---- Sorting, filtering, rendering ----

    private fun applyView() {
        val base = deep ?: entries
        var rows = base
        if (!showHidden) rows = rows.filter { !it.name.startsWith(".") }
        if (filter.isNotEmpty() && deep == null) rows = rows.filter { it.name.contains(filter, ignoreCase = true) }
        shown = if (atDriveList() && deep == null) rows else if (deep != null) rows else DavBrowse.sort(rows, sortKey, sortDesc)
        statusBox.visibility = View.GONE
        if (shown.isEmpty()) {
            val text = when {
                deep != null -> "Nothing matching \u201C$filter\u201D in this folder or below."
                filter.isNotEmpty() -> "Nothing here matches \u201C$filter\u201D."
                atDriveList() -> "No drives are shared with this phone."
                entries.isNotEmpty() && !showHidden -> "Only hidden files are here. Turn on Show hidden files in the menu."
                else -> "This folder is empty."
            }
            showStatus(text, null)
        }
        renderAll()
    }

    private fun renderAll() {
        titleView.text = (if (sources.size > 1) cur.name + " \u25BE" else cur.name)
        crumbRow.removeAllViews()
        val crumbs = DavBrowse.breadcrumbs(path, cur.name)
        crumbs.forEachIndexed { index, crumb ->
            val last = index == crumbs.lastIndex
            if (index > 0) crumbRow.addView(TextView(this).apply {
                text = "\u203A"; setTextColor(MUTED); textSize = 16f; setPadding(dp(4), 0, dp(4), 0)
            })
            crumbRow.addView(TextView(this).apply {
                text = crumb.label
                textSize = 14f
                maxLines = 1
                setTextColor(if (last) TEXT else ACCENT)
                if (last) setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(4), dp(8), dp(4), dp(8))
                if (!last) setOnClickListener { load(crumb.path) }
            })
        }
        crumbScroll.post { crumbScroll.fullScroll(View.FOCUS_RIGHT) }
        val writable = canWrite("upload")
        uploadBtn.visibility = if (writable) View.VISIBLE else View.GONE
        folderBtn.visibility = if (canWrite("mkdir")) View.VISIBLE else View.GONE
        renderMeters()
        val vol = if (atHome()) null else volumeFor(path)
        if (vol != null && vol.total > 0) {
            footer.visibility = View.VISIBLE
            footer.text = vol.name + ": " + DavBrowse.meterLabel(vol.total, vol.free) + if (vol.readOnly) " \u00B7 read-only" else ""
        } else {
            footer.visibility = View.GONE
        }
        (list.adapter as BaseAdapter).notifyDataSetChanged()
        renderBar()
    }

    private fun renderMeters() {
        metersBox.removeAllViews()
        val vols = volumesOf[cur.id].orEmpty()
        val atHomeNow = atHome() && deep == null && filter.isEmpty()
        if (!atHomeNow || vols.isEmpty() || atDriveList()) {
            metersBox.visibility = View.GONE
            return
        }
        metersBox.visibility = View.VISIBLE
        for (vol in vols) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(4), 0, dp(4))
                setOnClickListener { if (DavBrowse.folderPath(vol.path) != DavBrowse.folderPath(path)) load(vol.path) }
            }
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            head.addView(TextView(this).apply {
                text = "\uD83D\uDCBD  " + vol.name + if (vol.readOnly) "  \u00B7 read-only" else ""
                textSize = 13f
                setTextColor(TEXT)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            head.addView(TextView(this).apply {
                text = if (vol.total > 0) DavBrowse.meterLabel(vol.total, vol.free) else "size not reported"
                textSize = 12f
                setTextColor(MUTED)
            })
            row.addView(head)
            if (vol.total > 0) {
                val percent = DavBrowse.usedPercent(vol.total, vol.free)
                row.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    progress = percent
                    progressTintList = android.content.res.ColorStateList.valueOf(if (percent >= 90) Color.parseColor("#F87171") else ACCENT)
                    progressBackgroundTintList = android.content.res.ColorStateList.valueOf(DIVIDER)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)).apply { topMargin = dp(4) })
            }
            metersBox.addView(row)
        }
    }

    // ---- The pinned action bar ----

    private fun currentBar(): Bar = when {
        job != null -> Bar.JOB
        barMode != Bar.NONE -> barMode
        selected.isNotEmpty() -> Bar.SELECT
        ExplorerClipboard.clip != null -> Bar.CLIP
        else -> Bar.NONE
    }

    private fun setButtons(vararg labels: Pair<String, (() -> Unit)?>) {
        val views = listOf(btnA, btnB, btnC, btnD)
        views.forEachIndexed { i, view ->
            val item = labels.getOrNull(i)
            if (item == null) {
                view.visibility = View.GONE
            } else {
                view.visibility = View.VISIBLE
                view.text = item.first
                view.setOnClickListener { item.second?.invoke() }
            }
        }
    }

    private fun renderBar() {
        val mode = currentBar()
        actionBar.visibility = if (mode == Bar.NONE) View.GONE else View.VISIBLE
        barClose.visibility = if (mode == Bar.SELECT) View.VISIBLE else View.GONE
        barInput.visibility = if (mode == Bar.RENAME || mode == Bar.MKDIR) View.VISIBLE else View.GONE
        barJob.visibility = if (mode == Bar.JOB) View.VISIBLE else View.GONE
        when (mode) {
            Bar.NONE -> {}
            Bar.SELECT -> {
                barMsg.text = "${selected.size} selected"
                val one = selected.size == 1
                setButtons(
                    "Copy" to { copySelection(false) },
                    "Move" to { if (canWrite("rename")) copySelection(true) else toast(noWriteReason()) },
                    "Delete" to { if (canWrite("delete")) startDelete(selectedEntries()) else toast(noWriteReason()) },
                    "\u22EF" to { selectionMenu(one) },
                )
            }
            Bar.CLIP -> {
                val clip = ExplorerClipboard.clip
                val n = clip?.items?.size ?: 0
                val from = clip?.items?.firstOrNull()?.sourceName.orEmpty()
                val what = if (n == 1) "\u201C${clip?.items?.first()?.name}\u201D" else "$n items"
                barMsg.text = (if (clip?.move == true) "Move " else "Copy ") + what + (if (from.isNotEmpty()) " from $from" else "") + " \u00B7 paste in any folder"
                setButtons(
                    "Paste here" to { paste() },
                    "Cancel" to { ExplorerClipboard.clip = null; renderAll() },
                )
            }
            Bar.RENAME -> {
                barMsg.text = "Rename"
                setButtons("Rename" to { submitInput() }, "Cancel" to { cancelBar() })
            }
            Bar.MKDIR -> {
                barMsg.text = "New folder in " + (DavBrowse.breadcrumbs(path, cur.name).lastOrNull()?.label ?: cur.name)
                setButtons("Create" to { submitInput() }, "Cancel" to { cancelBar() })
            }
            Bar.DELETE -> {
                val first = deleteTargets.firstOrNull()
                barMsg.text = "Delete " + (if (deleteTargets.size == 1) "\u201C${first?.name}\u201D" else "${deleteTargets.size} items") +
                    " from ${cur.name}? This cannot be undone."
                setButtons("Delete" to { confirmDelete() }, "Cancel" to { cancelBar() })
            }
            Bar.JOB -> {
                barMsg.text = jobText
                setButtons("Cancel" to { job?.cancel?.set(true); barMsg.text = "Cancelling\u2026" })
            }
        }
    }

    private fun cancelBar() {
        barMode = Bar.NONE
        renameTarget = null
        deleteTargets = emptyList()
        hideKeyboard()
        renderBar()
    }

    private fun hideKeyboard() {
        runCatching { (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(barInput.windowToken, 0) }
    }

    private fun showInput(initial: String, selectUpTo: Int, hint: String) {
        barInput.hint = hint
        barInput.setText(initial)
        barInput.setSelection(0, selectUpTo.coerceIn(0, initial.length))
        barInput.requestFocus()
        barInput.post { runCatching { (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(barInput, 0) } }
    }

    private fun submitInput() {
        val name = barInput.text?.toString()?.trim().orEmpty()
        when (barMode) {
            Bar.RENAME -> doRename(name)
            Bar.MKDIR -> doMkdir(name)
            else -> {}
        }
    }

    // ---- Selection ----

    private fun selectedEntries(): List<DavBrowse.Entry> = (deep ?: entries).filter { it.path in selected }

    private fun toggleSelect(entry: DavBrowse.Entry) {
        if (atDriveList()) return
        if (!selected.add(entry.path)) selected.remove(entry.path)
        renderAll()
    }

    private fun clearSelection(render: Boolean = true) {
        selected.clear()
        if (render && ::actionBar.isInitialized) renderAll()
    }

    private fun onTap(entry: DavBrowse.Entry) {
        if (selected.isNotEmpty()) return toggleSelect(entry)
        if (entry.isDir) {
            deep = null
            load(entry.path)
        } else {
            openFile(entry)
        }
    }

    private fun selectionMenu(one: Boolean) {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        val chosen = selectedEntries()
        val files = chosen.filter { !it.isDir }
        if (one && canWrite("rename")) items.add("Rename" to { startRename(chosen.first()) })
        if (files.isNotEmpty() && !cur.isThisPhone) items.add("Download" to { saveFiles(files) })
        if (one && files.size == 1) {
            items.add("Open with\u2026" to { openWith(files.first(), share = false) })
            items.add("Share\u2026" to { openWith(files.first(), share = true) })
        }
        items.add("Select all" to { selected.clear(); shown.forEach { selected.add(it.path) }; renderAll() })
        AlertDialog.Builder(this)
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .show()
    }

    private fun moreMenu() {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (sources.size > 1) items.add("Switch machine\u2026" to { chooseMachine() })
        items.add("Sort by\u2026" to { sortMenu() })
        items.add((if (showHidden) "Hide hidden files" else "Show hidden files") to {
            showHidden = !showHidden
            prefs.edit().putBoolean("hidden", showHidden).apply()
            applyView()
        })
        if (!atDriveList()) items.add("Select all" to { selected.clear(); shown.forEach { selected.add(it.path) }; renderAll() })
        items.add("Refresh" to { refresh() })
        if (cur.isThisPhone && !PhoneShareService.allFilesAccess()) items.add("Allow All files access" to { requestAllFilesAccess() })
        AlertDialog.Builder(this)
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .show()
    }

    private fun sortMenu() {
        val keys = listOf(
            DavBrowse.SortKey.NAME to "Name",
            DavBrowse.SortKey.MODIFIED to "Date modified",
            DavBrowse.SortKey.SIZE to "Size",
            DavBrowse.SortKey.TYPE to "Type",
        )
        AlertDialog.Builder(this)
            .setTitle("Sort by")
            .setItems(keys.map { (k, label) -> label + if (k == sortKey) (if (sortDesc) "  \u2193" else "  \u2191") else "" }.toTypedArray()) { _, which ->
                val key = keys[which].first
                if (key == sortKey) sortDesc = !sortDesc else { sortKey = key; sortDesc = key == DavBrowse.SortKey.MODIFIED }
                prefs.edit().putString("sort", sortKey.name).putBoolean("desc", sortDesc).apply()
                applyView()
            }
            .show()
    }

    private fun toggleSearch() {
        if (searchRow.visibility == View.VISIBLE) {
            searchRow.visibility = View.GONE
            searchInput.setText("")
            deep = null
            searchGen++
            hideKeyboard()
            applyView()
        } else {
            searchRow.visibility = View.VISIBLE
            searchInput.requestFocus()
            searchInput.post { runCatching { (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(searchInput, 0) } }
        }
    }

    /** Looks in this folder and below, a few levels deep, for names containing [query]. */
    private fun deepSearch(query: String) {
        if (query.isEmpty() || atDriveList()) return
        val src = cur
        val mine = ++searchGen
        val start = path
        loadingBar.visibility = View.VISIBLE
        bg("explorer-search", onError = { loadingBar.visibility = View.INVISIBLE }) {
            val hits = ArrayList<DavBrowse.Entry>()
            val queue = ArrayDeque<Pair<String, Int>>()
            queue.add(start to 0)
            while (queue.isNotEmpty() && hits.size < 300 && mine == searchGen) {
                val (folder, depth) = queue.removeFirst()
                val listing = src.list(folder) as? XListing.Ok ?: continue
                for (e in listing.entries) {
                    if (e.name.contains(query, ignoreCase = true) && (showHidden || !e.name.startsWith("."))) hits.add(e)
                    if (e.isDir && depth < 5) queue.add(e.path to depth + 1)
                }
            }
            ui {
                if (mine != searchGen || src.id != cur.id) return@ui
                loadingBar.visibility = View.INVISIBLE
                deep = hits
                filter = query
                applyView()
            }
        }
    }

    // ---- Copy, cut, paste ----

    private fun copySelection(move: Boolean) {
        val chosen = selectedEntries()
        if (chosen.isEmpty()) return
        ExplorerClipboard.clip = ExplorerClipboard.Clip(move, chosen.map { ExplorerClipboard.Item(cur.id, cur.name, it.path, it.name, it.isDir) })
        selected.clear()
        renderAll()
    }

    private fun paste() {
        val clip = ExplorerClipboard.clip ?: return
        if (!canWrite("upload")) return toast(noWriteReason())
        val target = cur
        val folder = path
        val taken = entries.map { it.name }.toSet()
        runJob(if (clip.move) "Moving" else "Copying") { j ->
            val outcome = ExplorerTransfer.run(
                clip.items, { sources[it] }, target, folder, clip.move, taken,
                { p -> j.report(p.done, p.total, p.current) }, { j.cancel.get() },
            )
            // The paste box goes away once a paste finishes or is cancelled. Only a failure that did
            // nothing keeps it, so the same items can be pasted into another folder.
            if (!ExplorerTransfer.keepClipboard(outcome)) ExplorerClipboard.clip = null
            when {
                outcome.ok -> JobEnd(done = (if (clip.move) "Moved " else "Copied ") + (if (outcome.items == 1) "1 item." else "${outcome.items} items."))
                outcome.cancelled -> JobEnd()
                else -> JobEnd(error = outcome.message, status = outcome.status, action = "upload")
            }
        }
    }

    // ---- Jobs: one at a time, shown in the pinned bar ----

    private fun Job.report(done: Long, total: Long, current: String) {
        ui {
            if (job !== this) return@ui
            val name = if (current.isNotEmpty()) " $current" else ""
            if (total > 0) {
                barJob.isIndeterminate = false
                barJob.progress = ((done * 1000) / total).toInt().coerceIn(0, 1000)
                jobText = "$label$name \u00B7 ${DavBrowse.formatSize(done)} of ${DavBrowse.formatSize(total)}"
            } else {
                jobText = "$label$name" + if (done > 0) " \u00B7 ${DavBrowse.formatSize(done)}" else ""
            }
            if (currentBar() == Bar.JOB && !job!!.cancel.get()) barMsg.text = jobText
        }
    }

    private fun runJob(label: String, work: (Job) -> JobEnd) {
        if (job != null) return toast("Another transfer is still running.")
        val j = Job(label)
        job = j
        jobText = "$label\u2026"
        barJob.isIndeterminate = true
        barMode = Bar.NONE
        hideKeyboard()
        renderBar()
        val folder = path
        val src = cur
        bg("explorer-job", onError = { job = null; renderAll() }) {
            val end = try {
                work(j)
            } catch (err: Throwable) {
                JobEnd(error = "That did not finish: " + (err.message ?: err.javaClass.simpleName))
            }
            ui {
                job = null
                if (end.error != null) failed(end.status, end.error, end.action) else if (end.done != null) toast(end.done) else if (j.cancel.get()) toast("Cancelled.")
                if (end.reload && src.id == cur.id) {
                    if (folder == path) load(path) else renderAll()
                } else {
                    renderAll()
                }
                end.after?.invoke()
            }
        }
    }

    // ---- New folder, rename, delete ----

    private fun startMkdir() {
        if (!canWrite("mkdir")) return toast(noWriteReason())
        barMode = Bar.MKDIR
        renderBar()
        showInput("", 0, "Folder name")
    }

    private fun doMkdir(name: String) {
        DavBrowse.nameProblem(name)?.let { return toast(it) }
        if (entries.any { it.name.equals(name, ignoreCase = true) }) return toast("\u201C$name\u201D already exists here.")
        val src = cur
        val folder = path
        barMode = Bar.NONE
        hideKeyboard()
        runJob("Creating $name") {
            val op = src.mkdir(DavBrowse.child(folder, name, true))
            if (op.ok) JobEnd() else JobEnd(error = op.message, status = op.status, action = "mkdir")
        }
    }

    private fun startRename(entry: DavBrowse.Entry) {
        if (!canWrite("rename")) return toast(noWriteReason())
        renameTarget = entry
        barMode = Bar.RENAME
        selected.clear()
        renderAll()
        val dot = entry.name.lastIndexOf('.')
        showInput(entry.name, if (!entry.isDir && dot > 0) dot else entry.name.length, "New name")
    }

    private fun doRename(name: String) {
        val entry = renameTarget ?: return
        if (name == entry.name) return cancelBar()
        DavBrowse.nameProblem(name)?.let { return toast(it) }
        if (entries.any { it.name.equals(name, ignoreCase = true) && it.path != entry.path }) return toast("\u201C$name\u201D already exists here.")
        val folder = DavBrowse.parent(entry.path) ?: return cancelBar()
        val src = cur
        barMode = Bar.NONE
        renameTarget = null
        hideKeyboard()
        runJob("Renaming") {
            val op = src.rename(entry.path, DavBrowse.child(folder, name, entry.isDir), entry.isDir)
            if (op.ok) JobEnd() else JobEnd(error = op.message, status = op.status, action = "rename")
        }
    }

    private fun startDelete(targets: List<DavBrowse.Entry>) {
        if (targets.isEmpty()) return
        deleteTargets = targets
        barMode = Bar.DELETE
        selected.clear()
        renderAll()
    }

    private fun confirmDelete() {
        val targets = deleteTargets
        val src = cur
        barMode = Bar.NONE
        deleteTargets = emptyList()
        runJob("Deleting") { j ->
            var removed = 0
            for (t in targets) {
                if (j.cancel.get()) break
                j.report(0, -1, t.name)
                val op = src.delete(t.path, t.isDir)
                if (!op.ok) return@runJob JobEnd(error = (if (removed > 0) "Deleted $removed, then: " else "") + op.message, status = op.status, action = "delete")
                removed++
            }
            JobEnd(done = if (removed == 1) "Deleted 1 item." else "Deleted $removed items.")
        }
    }

    // ---- Open, preview, download, share, upload ----

    private fun openFile(entry: DavBrowse.Entry) {
        val kind = FilePreviewActivity.kindOf(entry.name) ?: return openWith(entry, share = false)
        val local = cur.localFile(entry.path)
        val stream = cur.streamUrl(entry.path)
        val intent = Intent(this, FilePreviewActivity::class.java)
            .putExtra(FilePreviewActivity.EXTRA_NAME, entry.name)
            .putExtra(FilePreviewActivity.EXTRA_KIND, kind)
        if (local != null && cur.isThisPhone) intent.putExtra(FilePreviewActivity.EXTRA_FILE, local.path)
        else if (stream != null) intent.putExtra(FilePreviewActivity.EXTRA_URL, stream.first).putExtra(FilePreviewActivity.EXTRA_AUTH, stream.second.removePrefix("Basic "))
        else return openWith(entry, share = false)
        startActivity(intent)
    }

    /** Copies one file's bytes into [dest], reporting progress. */
    private fun fetch(src: XSource, entry: DavBrowse.Entry, dest: File, j: Job): DavTransfer.Result {
        val (read, opened) = src.open(entry.path)
        if (read == null) return opened
        return try {
            read.use { r ->
                dest.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    val total = if (r.length >= 0) r.length else entry.size
                    while (true) {
                        if (j.cancel.get()) { dest.delete(); return DavTransfer.Result(DavTransfer.CANCELLED) }
                        val n = r.input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        j.report(done, total, entry.name)
                    }
                    if (total >= 0 && done != total) { dest.delete(); return DavTransfer.Result(0, "The download stopped early.") }
                }
            }
            DavTransfer.Result(200)
        } catch (err: Exception) {
            dest.delete()
            DavTransfer.Result(0, err.message.orEmpty())
        }
    }

    private fun openWith(entry: DavBrowse.Entry, share: Boolean) {
        val src = cur
        runJob((if (share) "Preparing " else "Opening ") + entry.name) { j ->
            val open = File(cacheDir, "open").apply { mkdirs() }
            val dest = File(open, DownloadOpen.cacheFileName(entry.name, entry.path + System.nanoTime()))
            val result = fetch(src, entry, dest, j)
            if (result.cancelled) return@runJob JobEnd()
            if (!result.ok) { dest.delete(); return@runJob JobEnd(error = DavBrowse.errorMessage(result.status, result.message, "open it"), status = result.status) }
            val mime = DownloadOpen.mimeFromName(entry.name)
            val uri = FileProvider.getUriForFile(this, DownloadOpen.authority(packageName), dest)
            JobEnd(reload = false, after = {
                startActivity(Intent(this, DownloadOpenActivity::class.java).also { DownloadOpenActivity.fill(it, uri, mime, entry.name, share = share) })
            })
        }
    }

    private fun saveFiles(files: List<DavBrowse.Entry>) {
        val src = cur
        selected.clear()
        runJob("Downloading") { j ->
            var saved = 0
            for (entry in files) {
                if (j.cancel.get()) break
                val dir = File(cacheDir, "browse").apply { mkdirs() }
                val temp = File(dir, "dl-" + System.nanoTime() + ".part")
                val result = fetch(src, entry, temp, j)
                if (result.cancelled) { temp.delete(); break }
                if (!result.ok) { temp.delete(); return@runJob JobEnd(error = DavBrowse.errorMessage(result.status, result.message, "download it"), status = result.status) }
                try {
                    MediaStoreSaver.save(this, temp, entry.name, DownloadOpen.mimeFromName(entry.name))
                } finally {
                    temp.delete()
                }
                saved++
            }
            if (saved > 0) JobEnd(done = if (saved == 1) "Saved to Downloads/Drivebay: ${files.first().name}" else "Saved $saved files to Downloads/Drivebay.", reload = false) else JobEnd(reload = false)
        }
    }

    private fun upload(uris: List<Uri>) {
        if (!canWrite("upload")) return toast(noWriteReason())
        val src = cur
        val folder = path
        val taken = entries.map { it.name }.toMutableSet()
        runJob("Uploading") { j ->
            var sent = 0
            var problem: DavTransfer.Result? = null
            for (uri in uris) {
                if (j.cancel.get()) break
                val (rawName, length) = describe(uri)
                val name = DavBrowse.uniqueName(DownloadNames.safeFileName(rawName), taken)
                taken.add(name)
                j.report(0, length, name)
                var temp: File? = null
                var size = length
                var input = contentResolver.openInputStream(uri)
                if (input != null && size < 0) {
                    // The picker did not say how big it is, and hosts need the length first. Measure it by copying aside.
                    val aside = File(cacheDir, "uploads").apply { mkdirs() }.let { File(it, "u-" + System.nanoTime()) }
                    input.use { i -> aside.outputStream().use { o -> i.copyTo(o) } }
                    temp = aside
                    size = aside.length()
                    input = aside.inputStream()
                }
                val result = try {
                    input?.use { stream ->
                        src.write(DavBrowse.child(folder, name, false), stream, size, { done, total -> j.report(done, total, name) }, { j.cancel.get() })
                    } ?: DavTransfer.Result(0, "This phone could not read that file.")
                } finally {
                    temp?.delete()
                }
                if (!result.ok) {
                    if (!result.cancelled) problem = result
                    break
                }
                sent++
            }
            val bad = problem
            when {
                bad != null -> JobEnd(error = DavBrowse.errorMessage(bad.status, bad.message, "upload it"), status = bad.status, action = "upload")
                sent > 0 -> JobEnd(done = if (sent == 1) "Uploaded 1 file." else "Uploaded $sent files.")
                else -> JobEnd()
            }
        }
    }

    private fun describe(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "upload"
        var size = -1L
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        }
        return name to size
    }

    companion object {
        const val EXTRA_MACHINE_ID = "machineId"
        const val EXTRA_NAME = "name"
        const val EXTRA_URL = "url"
        const val EXTRA_PEERS = "peers"

        private val BG = Color.parseColor("#0F1218")
        private val SURFACE = Color.parseColor("#161B24")
        private val BAR = Color.parseColor("#1F2C44")
        private val SELECTED = Color.parseColor("#223A57")
        private val TEXT = Color.parseColor("#E8EEF7")
        private val MUTED = Color.parseColor("#94A3B8")
        private val ACCENT = Color.parseColor("#7DD3FC")
        private val DIVIDER = Color.parseColor("#1E293B")

        /** What each machine's host has refused so far, kept until the app closes. */
        private val blocked = ConcurrentHashMap<String, MutableSet<String>>()

        /**
         * Opens the explorer. [machine] is the one to show first (null for this phone).
         * [peers] are every machine this phone holds a grant for, so copy and move can reach them all.
         */
        fun launch(context: Context, machine: JSONObject?, peers: List<JSONObject>) {
            val array = JSONArray()
            for (p in peers) {
                val url = MesaCloud.connectionUrl(p)
                if (url.isBlank()) continue
                array.put(
                    JSONObject()
                        .put("id", p.optString("machineId"))
                        .put("name", p.optString("displayName"))
                        .put("url", url)
                        .put("phone", p.optString("type") == "phone"),
                )
            }
            context.startActivity(
                Intent(context, LinkedBrowserActivity::class.java)
                    .putExtra(EXTRA_MACHINE_ID, machine?.optString("machineId").orEmpty())
                    .putExtra(EXTRA_PEERS, array.toString()),
            )
        }
    }
}
