package com.lordstryfe.drivebay

import java.net.URLDecoder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

data class DavNode(
    val path: String,
    val name: String,
    val directory: Boolean,
    val size: Long,
    val modifiedMs: Long,
    /** Drive size in bytes, or -1 when this node is not a drive root. Reported as RFC 4331 quota. */
    val totalBytes: Long = -1,
    val freeBytes: Long = -1,
)

interface DavStore {
    fun list(path: String): List<DavNode>?
    fun stat(path: String): DavNode?
    fun read(path: String): ByteArray?
    fun put(path: String, bytes: ByteArray): Boolean
    fun delete(path: String): Boolean
    fun mkcol(path: String): Boolean
    fun move(from: String, to: String): Boolean

    /** Streaming read of [length] bytes from [start], or null when this store only supports [read]. */
    fun openRead(path: String, start: Long, length: Long): java.io.InputStream? = null

    /** Streaming write of exactly [length] bytes. False when refused or unsupported. */
    fun putStream(path: String, input: java.io.InputStream, length: Long): Boolean = false

    /** Copies a file or folder. False when refused, missing or unsupported. */
    fun copy(from: String, to: String, overwrite: Boolean): Boolean = false

    /** True when [putStream] is implemented, so a large upload need not be held in memory. */
    val streams: Boolean get() = false
}

data class DavRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: ByteArray = ByteArray(0),
    /** Peer IP of the connection, used to allow the 6-digit code only from Tailscale or LAN. */
    val remoteAddress: String? = null,
    /** An upload body that has not been read yet. Set by the server for a PUT, instead of [body]. */
    val bodyStream: java.io.InputStream? = null,
    val bodyLength: Long = 0,
)

data class DavResponse(
    val status: Int,
    val reason: String,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
    /** A file to stream after the headers. The caller closes it. [body] is empty then. */
    val stream: java.io.InputStream? = null,
)

/**
 * Small WebDAV handler. Windows, macOS, and Linux can mount a server that
 * answers these methods. LOCK is a token Windows asks for before it writes.
 */
/** Basic-auth check used by the WebDAV handler. One token, or one credential per paired PC. */
interface DavAuthorizer {
    fun authorized(header: String?, remote: String?): Boolean

    /** Hostname offered by this PC on the current request. Ignored unless the gate names pairings. */
    fun rememberClientName(name: String?) {}

    /** Peer id of the credential accepted on this thread, or null. */
    fun acceptedPeer(): String? = null

    /** "full" when the accepted credential is a trusted own-machine grant. */
    fun acceptedScope(): String? = null
}

object DavProtocol {
    private val httpDate: DateTimeFormatter =
        DateTimeFormatter.RFC_1123_DATE_TIME.withLocale(Locale.US).withZone(ZoneOffset.UTC)

    fun handle(request: DavRequest, store: DavStore, tokenHash: String, peerId: String? = null): DavResponse =
        handle(request, store, PhoneShareGate(tokenHash), peerId)

    fun handle(
        request: DavRequest,
        store: DavStore,
        gate: DavAuthorizer,
        peerId: String? = null,
        storeFor: ((String?) -> DavStore)? = null,
    ): DavResponse {
        val response = dispatch(request, store, gate, storeFor)
        val client = gate.acceptedPeer()?.takeIf { it.isNotBlank() }
        if (peerId.isNullOrBlank() && client == null) return response
        val extra = buildMap {
            if (!peerId.isNullOrBlank()) put(PhoneShareLifecycle.PEER_HEADER, peerId)
            if (client != null) put(PhoneShareLifecycle.CLIENT_HEADER, client)
        }
        return response.copy(headers = response.headers + extra)
    }

    private fun dispatch(request: DavRequest, store: DavStore, gate: DavAuthorizer, storeFor: ((String?) -> DavStore)? = null): DavResponse {
        val method = request.method.uppercase(Locale.US)
        if (method != "OPTIONS") gate.rememberClientName(header(request, PhoneShareLifecycle.PC_NAME_HEADER))
        if (method != "OPTIONS" && !gate.authorized(header(request, "authorization"), request.remoteAddress)) {
            return text(401, "Unauthorized", mapOf("WWW-Authenticate" to "Basic realm=\"Drivebay\""), "Sign in required")
        }
        val path = normalize(request.path) ?: return text(400, "Bad Request", emptyMap(), "Bad path")
        val active = storeFor?.invoke(gate.acceptedScope()) ?: store
        return when (method) {
            "OPTIONS" -> DavResponse(
                200,
                "OK",
                mapOf(
                    "DAV" to "1, 2",
                    "Allow" to "OPTIONS, PROPFIND, GET, HEAD, PUT, DELETE, MKCOL, MOVE, COPY, LOCK, UNLOCK",
                    "Content-Length" to "0",
                ),
            )
            "PROPFIND" -> propfind(active, path, header(request, "depth"))
            "GET" -> get(active, path, head = false, range = header(request, "range"))
            "HEAD" -> get(active, path, head = true, range = null)
            "PUT" -> put(active, path, request)
            "DELETE" -> if (active.delete(path)) DavResponse(204, "No Content") else text(404, "Not Found", emptyMap(), "Missing")
            "MKCOL" -> if (active.mkcol(path)) DavResponse(201, "Created") else text(409, "Conflict", emptyMap(), "Cannot create")
            "MOVE" -> move(active, path, header(request, "destination"))
            "COPY" -> copy(active, path, header(request, "destination"), header(request, "overwrite"))
            "LOCK" -> lock(path)
            "UNLOCK" -> DavResponse(204, "No Content")
            else -> text(405, "Method Not Allowed", mapOf("Allow" to "OPTIONS, PROPFIND, GET, HEAD, PUT, DELETE, MKCOL, MOVE, COPY, LOCK, UNLOCK"), "")
        }
    }

    fun normalize(raw: String): String? {
        val decoded = try {
            URLDecoder.decode(raw.substringBefore('?'), "UTF-8")
        } catch (_: Exception) {
            return null
        }
        if (decoded.contains('\u0000')) return null
        val parts = decoded.split('/').filter { it.isNotEmpty() }
        if (parts.any { it == ".." || it == "." }) return null
        return "/" + parts.joinToString("/")
    }

    private fun propfind(store: DavStore, path: String, depthHeader: String?): DavResponse {
        val depth = depthHeader?.trim()?.lowercase(Locale.US) ?: "1"
        if (depth == "infinity") return text(403, "Forbidden", emptyMap(), "Depth infinity is not allowed")
        val self = store.stat(path) ?: return text(404, "Not Found", emptyMap(), "Missing")
        val nodes = mutableListOf(self)
        if (depth != "0" && self.directory) {
            nodes += store.list(path).orEmpty()
        }
        val xml = buildString {
            append("""<?xml version="1.0" encoding="utf-8"?>""")
            append("""<d:multistatus xmlns:d="DAV:">""")
            for (node in nodes) {
                val href = if (node.directory && !node.path.endsWith("/")) node.path + "/" else node.path
                append("<d:response><d:href>")
                append(xmlEscape(href))
                append("</d:href><d:propstat><d:prop>")
                append("<d:displayname>")
                append(xmlEscape(node.name))
                append("</d:displayname>")
                if (node.directory) append("<d:resourcetype><d:collection/></d:resourcetype>")
                else append("<d:resourcetype/>")
                append("<d:getcontentlength>")
                append(if (node.directory) 0 else node.size)
                append("</d:getcontentlength>")
                append("<d:getlastmodified>")
                append(xmlEscape(httpDate.format(Instant.ofEpochMilli(node.modifiedMs))))
                append("</d:getlastmodified>")
                if (node.totalBytes >= 0 && node.freeBytes >= 0) {
                    append("<d:quota-available-bytes>").append(node.freeBytes).append("</d:quota-available-bytes>")
                    append("<d:quota-used-bytes>").append((node.totalBytes - node.freeBytes).coerceAtLeast(0)).append("</d:quota-used-bytes>")
                }
                append("</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>")
            }
            append("</d:multistatus>")
        }
        val bytes = xml.toByteArray(Charsets.UTF_8)
        return DavResponse(
            207,
            "Multi-Status",
            mapOf("Content-Type" to "application/xml; charset=utf-8", "Content-Length" to bytes.size.toString()),
            bytes,
        )
    }

    /** "bytes=a-b", "bytes=a-" or "bytes=-n". Null when absent, -1 to -1 when unsatisfiable. */
    internal fun parseRange(header: String?, size: Long): LongRange? {
        val text = header?.trim()?.lowercase(Locale.US) ?: return null
        if (!text.startsWith("bytes=") || text.contains(',')) return null
        val spec = text.removePrefix("bytes=").trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val first = spec.substring(0, dash).trim()
        val last = spec.substring(dash + 1).trim()
        val start: Long
        val end: Long
        if (first.isEmpty()) {
            val n = last.toLongOrNull() ?: return null
            if (n <= 0) return -1L..-1L
            start = (size - n).coerceAtLeast(0)
            end = size - 1
        } else {
            start = first.toLongOrNull() ?: return null
            end = if (last.isEmpty()) size - 1 else (last.toLongOrNull() ?: return null).coerceAtMost(size - 1)
        }
        if (start < 0 || start >= size || end < start) return -1L..-1L
        return start..end
    }

    private fun get(store: DavStore, path: String, head: Boolean, range: String?): DavResponse {
        val node = store.stat(path) ?: return text(404, "Not Found", emptyMap(), "Missing")
        if (node.directory) return text(405, "Method Not Allowed", emptyMap(), "Folder")
        val type = DownloadOpen.mimeFromName(node.name)
        val common = mapOf(
            "Content-Type" to type,
            "Accept-Ranges" to "bytes",
            "Last-Modified" to httpDate.format(Instant.ofEpochMilli(node.modifiedMs)),
        )
        val wanted = parseRange(range, node.size)
        if (wanted != null && wanted.first < 0) {
            return DavResponse(416, "Range Not Satisfiable", common + mapOf("Content-Range" to "bytes */${node.size}", "Content-Length" to "0"))
        }
        val start = wanted?.first ?: 0L
        val length = if (wanted != null) wanted.last - wanted.first + 1 else node.size
        val status = if (wanted != null) 206 else 200
        val reason = if (wanted != null) "Partial Content" else "OK"
        val headers = common + mapOf("Content-Length" to length.toString()) +
            (if (wanted != null) mapOf("Content-Range" to "bytes ${wanted.first}-${wanted.last}/${node.size}") else emptyMap())
        if (head || length == 0L) return DavResponse(status, reason, headers)
        val stream = store.openRead(path, start, length)
        if (stream != null) return DavResponse(status, reason, headers, stream = stream)
        val bytes = store.read(path) ?: return text(404, "Not Found", emptyMap(), "Missing")
        val slice = if (wanted != null) bytes.copyOfRange(start.toInt(), (start + length).toInt()) else bytes
        return DavResponse(status, reason, headers, slice)
    }

    private fun put(store: DavStore, path: String, request: DavRequest): DavResponse {
        val stream = request.bodyStream
        val ok = when {
            stream == null -> store.put(path, request.body)
            store.streams -> store.putStream(path, stream, request.bodyLength)
            // This store cannot stream, so it takes the body whole, within the old 64 MB limit.
            request.bodyLength > 64L * 1024 * 1024 -> return text(413, "Payload Too Large", emptyMap(), "Too large")
            else -> store.put(path, readExactly(stream, request.bodyLength.toInt()))
        }
        return if (ok) text(201, "Created", emptyMap(), "") else text(409, "Conflict", emptyMap(), "Cannot write")
    }

    private fun readExactly(stream: java.io.InputStream, size: Int): ByteArray {
        val buf = ByteArray(size)
        var off = 0
        while (off < size) {
            val n = stream.read(buf, off, size - off)
            if (n < 0) break
            off += n
        }
        return if (off == size) buf else buf.copyOf(off)
    }

    private fun destinationPath(destination: String): String? {
        val path = destination.substringAfter("://").let { rest ->
            val slash = rest.indexOf('/')
            if (slash < 0) "/" else rest.substring(slash)
        }
        return normalize(path)
    }

    private fun copy(store: DavStore, from: String, destination: String?, overwrite: String?): DavResponse {
        if (destination.isNullOrBlank()) return text(400, "Bad Request", emptyMap(), "Missing Destination")
        val target = destinationPath(destination) ?: return text(400, "Bad Request", emptyMap(), "Bad Destination")
        val replace = !overwrite.equals("F", ignoreCase = true)
        if (!replace && store.stat(target) != null) return text(412, "Precondition Failed", emptyMap(), "Already there")
        return if (store.copy(from, target, replace)) DavResponse(201, "Created") else text(409, "Conflict", emptyMap(), "Cannot copy")
    }

    private fun move(store: DavStore, from: String, destination: String?): DavResponse {
        if (destination.isNullOrBlank()) return text(400, "Bad Request", emptyMap(), "Missing Destination")
        val path = destination.substringAfter("://").let { rest ->
            val slash = rest.indexOf('/')
            if (slash < 0) "/" else rest.substring(slash)
        }
        val target = normalize(path) ?: return text(400, "Bad Request", emptyMap(), "Bad Destination")
        return if (store.move(from, target)) DavResponse(201, "Created") else text(404, "Not Found", emptyMap(), "Missing")
    }

    private fun lock(path: String): DavResponse {
        val token = "opaquelocktoken:" + PhoneShareAuth.hash(path).take(32)
        val xml = """<?xml version="1.0" encoding="utf-8"?>
<d:prop xmlns:d="DAV:"><d:lockdiscovery><d:activelock>
<d:locktype><d:write/></d:locktype><d:lockscope><d:exclusive/></d:lockscope>
<d:depth>infinity</d:depth><d:timeout>Second-3600</d:timeout>
<d:locktoken><d:href>$token</d:href></d:locktoken>
</d:activelock></d:lockdiscovery></d:prop>"""
        val bytes = xml.toByteArray(Charsets.UTF_8)
        return DavResponse(
            200,
            "OK",
            mapOf(
                "Content-Type" to "application/xml; charset=utf-8",
                "Lock-Token" to "<$token>",
                "Content-Length" to bytes.size.toString(),
            ),
            bytes,
        )
    }

    private fun header(request: DavRequest, name: String): String? =
        request.headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private fun text(status: Int, reason: String, headers: Map<String, String>, body: String): DavResponse {
        val bytes = body.toByteArray(Charsets.UTF_8)
        return DavResponse(status, reason, headers + mapOf("Content-Length" to bytes.size.toString(), "Content-Type" to "text/plain; charset=utf-8"), bytes)
    }

    fun xmlEscape(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                else -> append(ch)
            }
        }
    }
}

/** In-memory store used by unit tests and as the shape the phone folders follow. */
class MemoryDavStore : DavStore {
    private val dirs = mutableSetOf("/")
    private val files = linkedMapOf<String, ByteArray>()

    override fun list(path: String): List<DavNode>? {
        val dir = if (path.endsWith("/")) path else "$path/"
        if (stat(path)?.directory != true && path != "/") return null
        val prefix = if (path == "/") "/" else dir
        val names = linkedSetOf<String>()
        val nodes = mutableListOf<DavNode>()
        for (file in files.keys) {
            if (!file.startsWith(prefix) || file == path) continue
            val rest = file.removePrefix(prefix)
            val child = rest.substringBefore('/')
            if (child.isEmpty() || !names.add(child)) continue
            val childPath = prefix + child
            if (rest.contains('/')) nodes += DavNode(childPath, child, true, 0, 0)
            else nodes += stat(childPath) ?: continue
        }
        for (folder in dirs) {
            if (folder == "/" || folder == path) continue
            val trimmed = folder.trimEnd('/')
            if (!trimmed.startsWith(prefix)) continue
            val rest = trimmed.removePrefix(prefix)
            if (rest.isEmpty() || rest.contains('/')) continue
            if (!names.add(rest)) continue
            nodes += DavNode(trimmed, rest, true, 0, 0)
        }
        return nodes
    }

    override fun stat(path: String): DavNode? {
        val clean = if (path.isEmpty()) "/" else path
        if (clean == "/" || dirs.contains(clean) || dirs.contains("$clean/")) {
            return DavNode(if (clean == "/") "/" else clean.trimEnd('/'), clean.trim('/').substringAfterLast('/').ifBlank { "Drivebay" }, true, 0, 0)
        }
        val bytes = files[clean] ?: return null
        return DavNode(clean, clean.substringAfterLast('/'), false, bytes.size.toLong(), 0)
    }

    override fun read(path: String): ByteArray? = files[path]

    override fun put(path: String, bytes: ByteArray): Boolean {
        val parent = path.substringBeforeLast('/', "/")
        if (parent != "/" && stat(parent)?.directory != true && !dirs.contains(parent)) return false
        if (parent != "/" && parent.isNotEmpty()) dirs.add(parent)
        files[path] = bytes
        return true
    }

    override fun delete(path: String): Boolean {
        if (path == "/") return false
        val file = files.remove(path) != null
        val folder = dirs.remove(path) || dirs.remove("$path/")
        val nested = files.keys.filter { it.startsWith("$path/") }.toList()
        nested.forEach { files.remove(it) }
        dirs.removeAll { it.startsWith("$path/") }
        return file || folder || nested.isNotEmpty()
    }

    override fun mkcol(path: String): Boolean {
        if (stat(path) != null) return false
        val parent = path.substringBeforeLast('/', "/")
        if (parent.isNotEmpty() && parent != "/" && stat(parent)?.directory != true) return false
        dirs.add(path)
        return true
    }

    override fun move(from: String, to: String): Boolean {
        val bytes = files.remove(from) ?: return false
        files[to] = bytes
        return true
    }
}
