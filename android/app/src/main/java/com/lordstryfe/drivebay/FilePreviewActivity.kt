package com.lordstryfe.drivebay

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Looks at one file inside the app: images, video, audio, PDF and text.
 * A file on a linked machine streams (video, audio, text) or downloads to cache first (image, PDF).
 * Anything else is opened from the browser with "Open with".
 */
class FilePreviewActivity : AppCompatActivity() {
    private lateinit var body: FrameLayout
    private lateinit var note: TextView
    private var pdf: PdfRenderer? = null
    private var pdfFd: ParcelFileDescriptor? = null
    private val stopped = AtomicBoolean(false)
    private var cachedCopy: File? = null

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        val kind = intent.getStringExtra(EXTRA_KIND).orEmpty()
        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        val auth = intent.getStringExtra(EXTRA_AUTH).orEmpty()
        val path = intent.getStringExtra(EXTRA_FILE).orEmpty()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#161B24"))
        }
        bar.addView(TextView(this).apply {
            text = "\u2190"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            contentDescription = "Back"
            setOnClickListener { finish() }
        })
        bar.addView(TextView(this).apply {
            text = name
            textSize = 16f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)))
        body = FrameLayout(this)
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        note = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        body.addView(note, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)

        when (kind) {
            "video", "audio" -> playMedia(url, auth, path, kind)
            "image" -> withLocalCopy(name, url, auth, path) { file -> showImage(file) }
            "pdf" -> withLocalCopy(name, url, auth, path) { file -> showPdf(file) }
            "text" -> showText(url, auth, path)
            else -> say("There is no preview for this kind of file. Go back and use Open with.")
        }
    }

    private fun say(message: String) {
        note.visibility = android.view.View.VISIBLE
        note.text = message
    }

    private fun ui(block: () -> Unit) = runOnUiThread { if (!isFinishing && !isDestroyed) block() }

    private fun playMedia(url: String, auth: String, path: String, kind: String) {
        note.visibility = android.view.View.GONE
        val video = VideoView(this)
        val controller = MediaController(this)
        controller.setAnchorView(video)
        video.setMediaController(controller)
        video.setOnErrorListener { _, _, _ ->
            say("This phone could not play that $kind.")
            true
        }
        if (path.isNotEmpty()) video.setVideoURI(Uri.fromFile(File(path)))
        else video.setVideoURI(Uri.parse(url), mapOf("Authorization" to "Basic $auth"))
        video.setOnPreparedListener { it.start() }
        body.addView(video, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        if (kind == "audio") {
            body.addView(TextView(this).apply {
                text = "\u266B"
                textSize = 72f
                setTextColor(Color.parseColor("#7DD3FC"))
                gravity = Gravity.CENTER
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
    }

    /** Runs [then] on the main thread with a local file: the phone's own file, or a cached download. */
    private fun withLocalCopy(name: String, url: String, auth: String, path: String, then: (File) -> Unit) {
        if (path.isNotEmpty()) return then(File(path))
        say("Loading\u2026")
        thread(name = "preview-download") {
            val dir = File(cacheDir, "preview").apply { mkdirs() }
            dir.listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 3_600_000) it.delete() }
            val file = File(dir, "p-" + System.nanoTime() + "-" + name.filter { it.isLetterOrDigit() || it == '.' }.takeLast(40))
            val result = DavTransfer.download(
                url,
                auth,
                file,
                { done, total -> ui { note.text = if (total > 0) "Loading\u2026 ${DavBrowse.formatSize(done)} of ${DavBrowse.formatSize(total)}" else "Loading\u2026 ${DavBrowse.formatSize(done)}" } },
                { stopped.get() },
            )
            if (!result.ok) {
                file.delete()
                ui { if (!result.cancelled) say(DavBrowse.errorMessage(result.status, result.message, "open it")) }
                return@thread
            }
            cachedCopy = file
            ui { then(file) }
        }
    }

    private fun showImage(file: File) {
        thread(name = "preview-image") {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            val metrics = resources.displayMetrics
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= metrics.widthPixels && bounds.outHeight / (sample * 2) >= metrics.heightPixels) sample *= 2
            val bitmap = runCatching { BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) }.getOrNull()
            ui {
                if (bitmap == null) return@ui say("This phone could not show that picture.")
                note.visibility = android.view.View.GONE
                body.addView(ImageView(this).apply {
                    setImageBitmap(bitmap)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
        }
    }

    private fun showPdf(file: File) {
        try {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = PdfRenderer(fd)
            pdfFd = fd
            pdf = renderer
            note.visibility = android.view.View.GONE
            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            val scroll = ScrollView(this).apply { addView(column) }
            body.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val width = resources.displayMetrics.widthPixels - dp(16)
            val pages = renderer.pageCount
            thread(name = "preview-pdf") {
                // Pages render one after another so a long document opens at once. Capped at 60 pages.
                for (i in 0 until minOf(pages, 60)) {
                    if (stopped.get()) return@thread
                    val bitmap = runCatching {
                        synchronized(renderer) {
                            if (stopped.get()) return@thread
                            renderer.openPage(i).use { page ->
                                val scale = width.toFloat() / page.width
                                val out = Bitmap.createBitmap(width, (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                                out.eraseColor(Color.WHITE)
                                page.render(out, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                out
                            }
                        }
                    }.getOrNull() ?: continue
                    ui {
                        column.addView(ImageView(this).apply {
                            setImageBitmap(bitmap)
                            adjustViewBounds = true
                        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
                    }
                }
                if (pages > 60) ui { column.addView(TextView(this).apply { text = "Showing the first 60 pages."; setTextColor(Color.GRAY); gravity = Gravity.CENTER }) }
            }
        } catch (_: Exception) {
            say("This phone could not open that PDF.")
        }
    }

    private fun showText(url: String, auth: String, path: String) {
        say("Loading\u2026")
        thread(name = "preview-text") {
            val limit = 256 * 1024
            val bytes: ByteArray? = if (path.isNotEmpty()) {
                runCatching { File(path).inputStream().use { it.readNBytesCompat(limit) } }.getOrNull()
            } else {
                val (reading, result) = DavTransfer.openGet(url, auth, "bytes=0-${limit - 1}")
                if (reading == null) {
                    ui { say(DavBrowse.errorMessage(result.status, result.message, "open it")) }
                    return@thread
                }
                reading.use { runCatching { it.input.readNBytesCompat(limit) }.getOrNull() }
            }
            ui {
                if (bytes == null) return@ui say("Could not read that file.")
                note.visibility = android.view.View.GONE
                val text = TextView(this).apply {
                    this.text = String(bytes, Charsets.UTF_8) + if (bytes.size >= limit) "\n\n\u2026 showing the first 256 KB" else ""
                    setTextColor(Color.parseColor("#E8EEF7"))
                    textSize = 13f
                    typeface = Typeface.MONOSPACE
                    setTextIsSelectable(true)
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                }
                body.addView(ScrollView(this).apply { addView(text) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
        }
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (out.size() < limit) {
            val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    override fun onDestroy() {
        stopped.set(true)
        runCatching { pdf?.close() }
        runCatching { pdfFd?.close() }
        cachedCopy?.delete()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_NAME = "name"
        const val EXTRA_KIND = "kind"
        const val EXTRA_URL = "url"
        const val EXTRA_AUTH = "auth"
        const val EXTRA_FILE = "file"

        private val IMAGE = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic")
        private val VIDEO = setOf("mp4", "m4v", "mov", "webm", "mkv", "3gp")
        private val AUDIO = setOf("mp3", "m4a", "wav", "ogg", "oga", "flac", "aac", "opus")
        private val TEXT = setOf(
            "txt", "md", "json", "log", "csv", "xml", "html", "htm", "js", "ts", "css", "yml", "yaml", "ini", "conf",
            "py", "sh", "bat", "kt", "java", "c", "h", "cpp", "go", "rs", "toml", "srt", "gradle", "properties",
        )

        /** "image", "video", "audio", "pdf" or "text" when this app can show the file, else null. */
        fun kindOf(name: String): String? {
            val ext = name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
            return when {
                ext in IMAGE -> "image"
                ext in VIDEO -> "video"
                ext in AUDIO -> "audio"
                ext == "pdf" -> "pdf"
                ext in TEXT -> "text"
                else -> null
            }
        }
    }
}
