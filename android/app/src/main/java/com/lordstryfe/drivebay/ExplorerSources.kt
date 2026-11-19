package com.lordstryfe.drivebay

import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

/** One drive of a machine, with its size when the machine says. */
data class XVolume(val name: String, val path: String, val total: Long, val free: Long, val readOnly: Boolean)

/** A folder listing: what is in it, and the folder's own drive size and access when known. */
sealed class XListing {
    data class Ok(val entries: List<DavBrowse.Entry>, val self: DavBrowse.Entry? = null) : XListing()
    data class Fail(val status: Int?, val message: String) : XListing()
}

/** A file open for reading. [length] is -1 when unknown. Close it when done. */
class XRead(val input: InputStream, val length: Long, private val onClose: () -> Unit = {}) : java.io.Closeable {
    override fun close() {
        runCatching { input.close() }
        onClose()
    }
}

/**
 * Where files live: a linked machine over WebDAV, or this phone's own storage.
 * The explorer treats both the same, so copy and move work between any two.
 * Every call blocks, so call them off the main thread. None throws.
 */
interface XSource {
    val id: String
    val name: String
    val isThisPhone: Boolean

    fun list(path: String): XListing
    fun volumes(): List<XVolume>
    fun home(): String
    fun mkdir(path: String): DavSession.Op
    fun rename(from: String, to: String, isDir: Boolean): DavSession.Op
    fun delete(path: String, isDir: Boolean): DavSession.Op
    fun copy(from: String, to: String, isDir: Boolean): DavSession.Op

    /** Open a file for reading, or the failure. [start] > 0 asks for a byte range. */
    fun open(path: String, start: Long = 0): Pair<XRead?, DavTransfer.Result>

    /** Write [length] bytes from [input] to [path], replacing it. */
    fun write(
        path: String,
        input: InputStream,
        length: Long,
        onProgress: (done: Long, total: Long) -> Unit,
        cancelled: () -> Boolean,
    ): DavTransfer.Result

    /** An http URL and basic-auth value for streaming a preview, or null for local files. */
    fun streamUrl(path: String): Pair<String, String>? = null

    /** The file itself for this phone's storage, or null. */
    fun localFile(path: String): File? = null
}

/** A linked machine over its WebDAV with the saved grant token. */
class DavXSource(
    override val id: String,
    override val name: String,
    private val session: DavSession,
    private val isPhoneHost: Boolean,
) : XSource {
    override val isThisPhone = false

    @Volatile
    private var rootCache: Pair<Long, DavSession.Listing.Ok>? = null

    /** The drive list is asked for by the landing page three times at once, so keep it a few seconds. */
    private fun root(fresh: Boolean): DavSession.Listing.Ok? {
        val hit = rootCache
        if (!fresh && hit != null && System.currentTimeMillis() - hit.first < 8_000) return hit.second
        val r = session.list(DavBrowse.ROOT) as? DavSession.Listing.Ok ?: return null
        rootCache = System.currentTimeMillis() to r
        return r
    }

    override fun list(path: String): XListing {
        val isRoot = DavBrowse.isRoot(path)
        if (isRoot && !isPhoneHost) root(true)?.let { return XListing.Ok(it.entries, it.self) }
        return when (val r = session.list(path)) {
            is DavSession.Listing.Ok -> {
                if (isRoot) rootCache = System.currentTimeMillis() to r
                XListing.Ok(r.entries, r.self)
            }
            is DavSession.Listing.Fail -> XListing.Fail(r.status, r.message)
        }
    }

    override fun volumes(): List<XVolume> {
        val root = root(false) ?: return emptyList()
        if (isPhoneHost) {
            val self = root.self
            return listOf(XVolume("Phone storage", "/", self?.totalBytes ?: -1, self?.freeBytes ?: -1, self?.access == "ro"))
        }
        return root.entries.filter { it.isDir }.map { XVolume(it.name, it.path, it.totalBytes, it.freeBytes, it.access == "ro") }
    }

    override fun home(): String {
        if (isPhoneHost) return DavBrowse.ROOT
        val root = root(false) ?: return DavBrowse.ROOT
        return root.entries.firstOrNull { it.isDir && it.name.equals("Home", ignoreCase = true) }?.path ?: DavBrowse.ROOT
    }

    override fun mkdir(path: String) = session.makeFolder(path)
    override fun rename(from: String, to: String, isDir: Boolean) = session.move(from, to, isDir)
    override fun delete(path: String, isDir: Boolean) = session.delete(path, isDir)
    override fun copy(from: String, to: String, isDir: Boolean) = session.copy(from, to, isDir)

    override fun open(path: String, start: Long): Pair<XRead?, DavTransfer.Result> {
        val (reading, result) = DavTransfer.openGet(session.url(path), session.auth(), if (start > 0) "bytes=$start-" else null)
        return if (reading == null) null to result else XRead(reading.input, reading.length, { reading.close() }) to result
    }

    override fun write(path: String, input: InputStream, length: Long, onProgress: (Long, Long) -> Unit, cancelled: () -> Boolean) =
        DavTransfer.upload(session.url(path), session.auth(), input, length, onProgress, cancelled)

    override fun streamUrl(path: String) = session.url(path) to session.auth()
}

/** This phone's own storage (all files access), through the same code the phone shares with. */
class LocalXSource(
    private val store: FilePhoneStore,
    private val usableNow: () -> Boolean,
    override val name: String = "This phone",
) : XSource {
    override val id = THIS_PHONE
    override val isThisPhone = true
    private val rootFile = store.resolve("/")

    private fun denied() = DavSession.Op(false, 403, "This app needs All files access to open the phone's storage.")
    private fun fail(action: String) = DavSession.Op(false, 409, "Could not $action here. The name may be taken, or the folder is missing.")
    private fun plain(path: String) = DavBrowse.normalize(path).trimEnd('/').ifEmpty { "/" }

    override fun list(path: String): XListing {
        if (!usableNow()) return XListing.Fail(403, "This app needs All files access to open the phone's storage.")
        val folder = plain(path)
        val nodes = store.list(folder) ?: return XListing.Fail(404, "That folder is gone. Pull down to refresh.")
        val entries = nodes.map { node ->
            val p = if (node.directory) DavBrowse.folderPath(node.path) else node.path
            DavBrowse.Entry(node.name, p, node.directory, if (node.directory) 0 else node.size, node.modifiedMs)
        }
        return XListing.Ok(DavBrowse.sort(entries), null)
    }

    override fun volumes(): List<XVolume> {
        if (!usableNow()) return emptyList()
        val self = store.stat("/")
        return listOf(XVolume("Phone storage", "/", self?.totalBytes ?: -1, self?.freeBytes ?: -1, false))
    }

    override fun home() = "/"

    override fun mkdir(path: String) = if (!usableNow()) denied() else if (store.mkcol(plain(path))) DavSession.Op(true, 201, "") else fail("create the folder")

    override fun rename(from: String, to: String, isDir: Boolean) =
        if (!usableNow()) denied() else if (store.move(plain(from), plain(to))) DavSession.Op(true, 201, "") else fail("rename it")

    override fun delete(path: String, isDir: Boolean) =
        if (!usableNow()) denied() else if (store.delete(plain(path))) DavSession.Op(true, 204, "") else DavSession.Op(false, 403, "Android does not let this app delete that.")

    override fun copy(from: String, to: String, isDir: Boolean) =
        if (!usableNow()) denied() else if (store.copy(plain(from), plain(to), false)) DavSession.Op(true, 201, "") else fail("copy it")

    override fun open(path: String, start: Long): Pair<XRead?, DavTransfer.Result> {
        val node = store.stat(plain(path)) ?: return null to DavTransfer.Result(404, "That file is gone.")
        if (node.directory) return null to DavTransfer.Result(405, "That is a folder.")
        val stream = store.openRead(plain(path), start, node.size - start) ?: return null to DavTransfer.Result(403, "Android would not open that file.")
        return XRead(stream, node.size - start) to DavTransfer.Result(200)
    }

    override fun write(path: String, input: InputStream, length: Long, onProgress: (Long, Long) -> Unit, cancelled: () -> Boolean): DavTransfer.Result {
        if (!usableNow()) return DavTransfer.Result(403, "This app needs All files access to open the phone's storage.")
        val counted = CountingInput(input, length, onProgress, cancelled)
        val ok = store.putStream(plain(path), counted, length)
        if (counted.wasCancelled) return DavTransfer.Result(DavTransfer.CANCELLED)
        return if (ok) DavTransfer.Result(201) else DavTransfer.Result(409, "Could not save that file on the phone.")
    }

    override fun localFile(path: String): File? = store.resolve(plain(path))

    companion object {
        const val THIS_PHONE = "this-phone"
    }
}

/** Reports bytes read, and stops (as end of file) once cancelled, so the writer drops its temp file. */
class CountingInput(
    private val inner: InputStream,
    private val total: Long,
    private val onProgress: (Long, Long) -> Unit,
    private val cancelled: () -> Boolean,
) : InputStream() {
    private var done = 0L
    private var last = 0L
    var wasCancelled = false
        private set

    override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n <= 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(buffer: ByteArray, off: Int, len: Int): Int {
        if (cancelled()) {
            wasCancelled = true
            return -1
        }
        val n = inner.read(buffer, off, len)
        if (n > 0) {
            done += n
            val now = System.currentTimeMillis()
            if (now - last > 120) {
                last = now
                onProgress(done, total)
            }
        }
        return n
    }

    override fun close() = inner.close()
}

/** What is waiting to be pasted. One per app run, so it survives folder and machine changes. */
object ExplorerClipboard {
    data class Item(val sourceId: String, val sourceName: String, val path: String, val name: String, val isDir: Boolean)
    data class Clip(val move: Boolean, val items: List<Item>)

    @Volatile
    var clip: Clip? = null
}

/** Copy and move between sources. Same-source jobs use the host's own COPY and MOVE; others stream. */
object ExplorerTransfer {
    data class Progress(val done: Long, val total: Long, val current: String)
    data class Outcome(val ok: Boolean, val cancelled: Boolean, val message: String, val status: Int?, val items: Int)

    /**
     * Whether the paste box should stay after a paste ends. It goes away when the paste finishes, is cancelled,
     * or got partway. Only a failure that transferred nothing keeps it, so the items can go to another folder.
     */
    fun keepClipboard(outcome: Outcome): Boolean = !outcome.ok && !outcome.cancelled && outcome.items == 0

    fun run(
        items: List<ExplorerClipboard.Item>,
        sourceOf: (String) -> XSource?,
        target: XSource,
        folder: String,
        move: Boolean,
        taken: Set<String>,
        onProgress: (Progress) -> Unit,
        cancelled: () -> Boolean,
    ): Outcome {
        val used = taken.toMutableSet()
        var count = 0
        // Size first, so the bar has a total for streamed copies.
        val total = AtomicLong(0)
        for (item in items) {
            if (item.sourceId == target.id) continue
            val source = sourceOf(item.sourceId) ?: continue
            sizeOf(source, item.path, item.isDir, total, 0, cancelled)
        }
        val done = AtomicLong(0)
        for (item in items) {
            if (cancelled()) return Outcome(false, true, "", null, count)
            val source = sourceOf(item.sourceId) ?: return Outcome(false, false, "That machine is not available any more.", null, count)
            val sameFolder = DavBrowse.parent(item.path)?.let { DavBrowse.folderPath(it) } == DavBrowse.folderPath(folder)
            if (move && item.sourceId == target.id && sameFolder) continue
            if (item.sourceId == target.id && item.isDir &&
                (DavBrowse.folderPath(folder).startsWith(DavBrowse.folderPath(item.path)))
            ) {
                return Outcome(false, false, "A folder cannot be put inside itself.", null, count)
            }
            val name = DavBrowse.uniqueName(item.name, used)
            used.add(name)
            val dest = DavBrowse.child(folder, name, item.isDir)
            onProgress(Progress(done.get(), total.get(), name))
            if (item.sourceId == target.id) {
                val op = if (move) source.rename(item.path, dest, item.isDir) else source.copy(item.path, dest, item.isDir)
                if (!op.ok) return Outcome(false, false, op.message, op.status, count)
            } else {
                val result = copyTree(source, item.path, item.isDir, target, dest, done, total, name, onProgress, cancelled)
                if (result.cancelled) return Outcome(false, true, "", null, count)
                if (!result.ok) return Outcome(false, false, DavBrowse.errorMessage(result.status, result.message, "copy it"), result.status, count)
                if (move) {
                    // The original is only removed once the copy is confirmed on the other machine.
                    if (!verifyTree(source, item.path, item.isDir, target, dest, cancelled)) {
                        if (cancelled()) return Outcome(false, true, "", null, count)
                        return Outcome(false, false, "Copied, but could not confirm the copy is complete, so the original was kept.", null, count + 1)
                    }
                    val removed = source.delete(item.path, item.isDir)
                    if (!removed.ok) return Outcome(false, false, "Copied, but could not remove the original: " + removed.message, removed.status, count)
                }
            }
            count++
        }
        onProgress(Progress(total.get(), total.get(), ""))
        return Outcome(true, false, "", null, count)
    }

    /** True when every file and folder under [fromPath] is present at [toPath] with the same size. */
    internal fun verifyTree(from: XSource, fromPath: String, isDir: Boolean, to: XSource, toPath: String, cancelled: () -> Boolean = { false }, depth: Int = 0): Boolean {
        if (cancelled() || depth > 30) return false
        if (!isDir) {
            val a = entryOf(from, fromPath) ?: return false
            val b = entryOf(to, toPath) ?: return false
            return !b.isDir && !a.isDir && a.size == b.size
        }
        val source = from.list(fromPath) as? XListing.Ok ?: return false
        val copy = to.list(toPath) as? XListing.Ok ?: return false
        val byName = copy.entries.associateBy { it.name }
        for (entry in source.entries) {
            val twin = byName[entry.name] ?: return false
            if (twin.isDir != entry.isDir) return false
            if (entry.isDir) {
                if (!verifyTree(from, entry.path, true, to, twin.path, cancelled, depth + 1)) return false
            } else if (entry.size != twin.size) {
                return false
            }
        }
        return true
    }

    private fun entryOf(source: XSource, path: String): DavBrowse.Entry? {
        val parent = DavBrowse.parent(path) ?: return null
        val name = DavBrowse.nameOf(path)
        return (source.list(parent) as? XListing.Ok)?.entries?.firstOrNull { it.name == name }
    }

    private fun sizeOf(source: XSource, path: String, isDir: Boolean, total: AtomicLong, depth: Int, cancelled: () -> Boolean) {
        if (cancelled() || depth > 30) return
        if (!isDir) return
        val listing = source.list(path) as? XListing.Ok ?: return
        for (entry in listing.entries) {
            if (entry.isDir) sizeOf(source, entry.path, true, total, depth + 1, cancelled) else total.addAndGet(entry.size)
        }
    }

    private fun copyTree(
        from: XSource,
        fromPath: String,
        isDir: Boolean,
        to: XSource,
        toPath: String,
        done: AtomicLong,
        total: AtomicLong,
        label: String,
        onProgress: (Progress) -> Unit,
        cancelled: () -> Boolean,
    ): DavTransfer.Result {
        if (cancelled()) return DavTransfer.Result(DavTransfer.CANCELLED)
        if (isDir) {
            val made = to.mkdir(toPath)
            if (!made.ok && made.status != 405) return DavTransfer.Result(made.status ?: 0, made.message)
            val listing = from.list(fromPath)
            if (listing is XListing.Fail) return DavTransfer.Result(listing.status ?: 0, listing.message)
            for (entry in (listing as XListing.Ok).entries) {
                val r = copyTree(from, entry.path, entry.isDir, to, DavBrowse.child(toPath, entry.name, entry.isDir), done, total, entry.name, onProgress, cancelled)
                if (!r.ok) return r
            }
            return DavTransfer.Result(200)
        }
        val (read, opened) = from.open(fromPath)
        if (read == null) return opened
        val before = done.get()
        read.use {
            val length = if (read.length >= 0) read.length else -1L
            val result = to.write(toPath, read.input, length, { sent, _ -> onProgress(Progress(before + sent, total.get(), label)) }, cancelled)
            if (!result.ok) return result
            done.addAndGet(if (length >= 0) length else 0)
        }
        onProgress(Progress(done.get(), total.get(), label))
        return DavTransfer.Result(200)
    }
}
