package com.lordstryfe.drivebay

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

/** Range reads, COPY, quota, streaming PUT, listing parse, sort, and the local source the explorer uses. */
class ExplorerFeaturesTest {
    private lateinit var root: File
    private lateinit var store: FilePhoneStore
    private val token = PhoneShareAuth.generateToken()
    private val hash = PhoneShareAuth.hash(token)
    private val auth = PhoneShareAuth.basicHeader(PhoneShareAuth.USER, token)

    @Before fun setUp() {
        root = Files.createTempDirectory("drivebay-explorer").toFile()
        File(root, "docs").mkdirs()
        File(root, "docs/a.txt").writeText("0123456789")
        store = FilePhoneStore(root) { true }
    }

    @After fun tearDown() {
        root.deleteRecursively()
    }

    private fun dav(method: String, path: String, headers: Map<String, String> = emptyMap(), body: ByteArray = ByteArray(0), stream: ByteArray? = null) =
        DavProtocol.handle(
            DavRequest(
                method, path, headers + ("Authorization" to auth), body, "100.70.170.22",
                bodyStream = stream?.let { ByteArrayInputStream(it) }, bodyLength = stream?.size?.toLong() ?: 0,
            ),
            store, hash,
        )

    private fun DavResponse.bytes(): ByteArray = stream?.use { it.readBytes() } ?: body

    @Test fun rangeGetReturnsPartialContent() {
        val res = dav("GET", "/docs/a.txt", mapOf("Range" to "bytes=2-5"))
        assertEquals(206, res.status)
        assertEquals("2345", String(res.bytes()))
        assertEquals("bytes 2-5/10", res.headers["Content-Range"])
        assertEquals("4", res.headers["Content-Length"])
        assertEquals("bytes", res.headers["Accept-Ranges"])
        assertEquals("789", String(dav("GET", "/docs/a.txt", mapOf("Range" to "bytes=-3")).bytes()))
        assertEquals("89", String(dav("GET", "/docs/a.txt", mapOf("Range" to "bytes=8-")).bytes()))
        assertEquals(416, dav("GET", "/docs/a.txt", mapOf("Range" to "bytes=50-")).status)
        assertEquals(200, dav("GET", "/docs/a.txt").status)
    }

    @Test fun copyKeepsTheOriginalAndHonoursOverwrite() {
        assertEquals(201, dav("COPY", "/docs/a.txt", mapOf("Destination" to "http://x/docs/b.txt")).status)
        assertEquals("0123456789", File(root, "docs/b.txt").readText())
        assertTrue(File(root, "docs/a.txt").exists())
        assertEquals(412, dav("COPY", "/docs/a.txt", mapOf("Destination" to "http://x/docs/b.txt", "Overwrite" to "F")).status)
        File(root, "docs/sub").mkdirs()
        File(root, "docs/sub/c.txt").writeText("c")
        assertEquals(201, dav("COPY", "/docs/sub", mapOf("Destination" to "http://x/docs/sub2")).status)
        assertEquals("c", File(root, "docs/sub2/c.txt").readText())
    }

    @Test fun streamingPutWritesExactlyAndLeavesNoTempFile() {
        val data = ByteArray(300_000) { (it % 251).toByte() }
        assertEquals(201, dav("PUT", "/docs/big.bin", stream = data).status)
        assertArrayEquals(data, File(root, "docs/big.bin").readBytes())
        assertEquals(emptyList<String>(), File(root, "docs").list()!!.filter { it.endsWith(".drivebay-part") })
    }

    @Test fun truncatedStreamingPutIsRefusedAndKeepsTheOldFile() {
        File(root, "docs/keep.txt").writeText("old")
        val short = DavRequest("PUT", "/docs/keep.txt", mapOf("Authorization" to auth), ByteArray(0), "100.70.170.22",
            bodyStream = ByteArrayInputStream(ByteArray(10)), bodyLength = 100)
        val res = DavProtocol.handle(short, store, hash)
        assertEquals(409, res.status)
        assertEquals("old", File(root, "docs/keep.txt").readText())
    }

    @Test fun propfindReportsQuotaOnTheRoot() {
        val xml = String(dav("PROPFIND", "/", mapOf("Depth" to "0")).body)
        assertTrue(xml.contains("quota-available-bytes"))
        assertTrue(xml.contains("quota-used-bytes"))
        val parsed = DavBrowse.parseListing(xml, "/", "")
        assertNotNull(parsed)
        val self = parsed!!.first!!
        assertTrue(self.totalBytes > 0)
        assertTrue(self.freeBytes in 0..self.totalBytes)
    }

    @Test fun parseListingSeparatesSelfFromChildren() {
        val xml = String(dav("PROPFIND", "/docs/", mapOf("Depth" to "1")).body)
        val (self, children) = DavBrowse.parseListing(xml, "/docs/", "")!!
        assertEquals("/docs/", self?.path)
        assertEquals(listOf("a.txt"), children.map { it.name })
        assertEquals(10L, children.first().size)
    }

    @Test fun sortKeepsFoldersFirstAndOrdersNaturally() {
        fun f(name: String, size: Long = 0, at: Long = 0) = DavBrowse.Entry(name, "/$name", false, size, at)
        fun d(name: String) = DavBrowse.Entry(name, "/$name/", true, 0, 0)
        val items = listOf(f("file10.txt", 5, 3), f("file2.txt", 50, 1), d("zeta"), f("File1.txt", 1, 2), d("alpha"))
        assertEquals(listOf("alpha", "zeta", "File1.txt", "file2.txt", "file10.txt"), DavBrowse.sort(items, DavBrowse.SortKey.NAME, false).map { it.name })
        assertEquals(listOf("zeta", "alpha", "file10.txt", "file2.txt", "File1.txt"), DavBrowse.sort(items, DavBrowse.SortKey.NAME, true).map { it.name })
        assertEquals(listOf("File1.txt", "file10.txt", "file2.txt"), DavBrowse.sort(items, DavBrowse.SortKey.SIZE, false).filter { !it.isDir }.map { it.name })
        assertEquals(listOf("file2.txt", "File1.txt", "file10.txt"), DavBrowse.sort(items, DavBrowse.SortKey.MODIFIED, false).filter { !it.isDir }.map { it.name })
        assertTrue(DavBrowse.naturalCompare("a2", "a10") < 0)
        assertTrue(DavBrowse.naturalCompare("A", "a") == 0)
    }

    @Test fun meterLabelAndPercent() {
        assertEquals(75, DavBrowse.usedPercent(1000, 250))
        assertEquals(0, DavBrowse.usedPercent(-1, -1))
        assertTrue(DavBrowse.meterLabel(500L * 1024 * 1024 * 1024, 100L * 1024 * 1024 * 1024).contains("free"))
    }

    // ---- LocalXSource: what "This phone" uses in the explorer ----

    @Test fun localSourceListsWritesCopiesMovesAndDeletes() {
        val src = LocalXSource(store, { true })
        val listing = src.list("/") as XListing.Ok
        assertTrue(listing.entries.any { it.name == "docs" && it.isDir })
        assertTrue(src.mkdir("/docs/new/").ok)
        val data = "hello world".toByteArray()
        assertTrue(src.write("/docs/new/h.txt", ByteArrayInputStream(data), data.size.toLong(), { _, _ -> }, { false }).ok)
        assertTrue(src.copy("/docs/new/h.txt", "/docs/h2.txt", false).ok)
        assertTrue(src.rename("/docs/h2.txt", "/docs/h3.txt", false).ok)
        assertEquals("hello world", File(root, "docs/h3.txt").readText())
        val (read, _) = src.open("/docs/h3.txt", 6)
        assertEquals("world", String(read!!.use { it.input.readBytes() }))
        assertTrue(src.delete("/docs/new/", true).ok)
        assertFalse(File(root, "docs/new").exists())
        assertEquals("/", src.home())
        assertEquals(1, src.volumes().size)
    }

    @Test fun localSourceStopsWhenAccessIsLost() {
        var allowed = true
        val src = LocalXSource(store, { allowed })
        allowed = false
        assertTrue(src.list("/") is XListing.Fail)
        assertFalse(src.mkdir("/x/").ok)
        assertTrue(src.volumes().isEmpty())
    }

    @Test fun cancelledWriteLeavesNothingBehind() {
        val src = LocalXSource(store, { true })
        val data = ByteArray(2_000_000)
        val r = src.write("/docs/cancel.bin", ByteArrayInputStream(data), data.size.toLong(), { _, _ -> }, { true })
        assertTrue(r.cancelled)
        assertFalse(File(root, "docs/cancel.bin").exists())
        assertEquals(emptyList<String>(), File(root, "docs").list()!!.filter { it.endsWith(".drivebay-part") })
    }

    @Test fun transferCopiesAndMovesBetweenSourcesWithUniqueNames() {
        val otherRoot = Files.createTempDirectory("drivebay-explorer-b").toFile()
        try {
            val a = LocalXSource(store, { true })
            val bStore = FilePhoneStore(otherRoot) { true }
            // A second local-style source with a different id stands in for a linked machine.
            val b = object : XSource by LocalXSource(bStore, { true }) {
                override val id = "other"
                override val name = "Other"
            }
            val byId = mapOf(a.id to a, b.id to b)
            File(root, "docs/tree/inner").mkdirs()
            File(root, "docs/tree/inner/x.txt").writeText("xx")
            File(root, "docs/tree/y.txt").writeText("y")
            File(otherRoot, "tree").mkdirs()
            val items = listOf(
                ExplorerClipboard.Item(a.id, a.name, "/docs/tree/", "tree", true),
                ExplorerClipboard.Item(a.id, a.name, "/docs/a.txt", "a.txt", false),
            )
            val seen = ArrayList<ExplorerTransfer.Progress>()
            val copy = ExplorerTransfer.run(items, { byId[it] }, b, "/", false, setOf("tree"), { seen.add(it) }, { false })
            assertTrue(copy.message, copy.ok)
            assertTrue(otherRoot.walkTopDown().map { it.relativeTo(otherRoot).path }.toList().toString(), File(otherRoot, "tree (1)/inner/x.txt").exists())
            assertEquals("0123456789", File(otherRoot, "a.txt").readText())
            assertTrue(File(root, "docs/a.txt").exists())
            assertTrue(seen.isNotEmpty())
            val move = ExplorerTransfer.run(items.drop(1), { byId[it] }, b, "/", true, setOf("tree", "tree (1)", "a.txt"), {}, { false })
            assertTrue(move.ok)
            assertTrue(File(otherRoot, "a (1).txt").exists())
            assertFalse(File(root, "docs/a.txt").exists())
            val into = ExplorerTransfer.run(listOf(items[0]), { byId[it] }, a, "/docs/tree/inner/", false, emptySet(), {}, { false })
            assertFalse(into.ok)
        } finally {
            otherRoot.deleteRecursively()
        }
    }

    private fun twoSources(otherRoot: File): Pair<XSource, XSource> {
        val a = LocalXSource(store, { true })
        val bStore = FilePhoneStore(otherRoot) { true }
        val b = object : XSource by LocalXSource(bStore, { true }) {
            override val id = "other"
            override val name = "Other"
        }
        return a to b
    }

    @Test fun crossMachineMoveVerifiesTheCopyThenRemovesTheOriginal() {
        val otherRoot = Files.createTempDirectory("drivebay-explorer-mv").toFile()
        try {
            val (a, b) = twoSources(otherRoot)
            val byId = mapOf(a.id to a, b.id to b)
            File(root, "docs/tree/inner").mkdirs()
            File(root, "docs/tree/inner/x.txt").writeText("xx")
            File(root, "docs/tree/y.txt").writeText("yyy")
            val items = listOf(
                ExplorerClipboard.Item(a.id, a.name, "/docs/tree/", "tree", true),
                ExplorerClipboard.Item(a.id, a.name, "/docs/a.txt", "a.txt", false),
            )
            val out = ExplorerTransfer.run(items, { byId[it] }, b, "/", true, emptySet(), {}, { false })
            assertTrue(out.message, out.ok)
            assertEquals(2, out.items)
            assertEquals("xx", File(otherRoot, "tree/inner/x.txt").readText())
            assertEquals("yyy", File(otherRoot, "tree/y.txt").readText())
            assertEquals("0123456789", File(otherRoot, "a.txt").readText())
            assertFalse(File(root, "docs/tree").exists())
            assertFalse(File(root, "docs/a.txt").exists())
            assertFalse(ExplorerTransfer.keepClipboard(out))
        } finally {
            otherRoot.deleteRecursively()
        }
    }

    @Test fun crossMachineMoveKeepsTheOriginalWhenTheCopyCannotBeConfirmed() {
        val otherRoot = Files.createTempDirectory("drivebay-explorer-bad").toFile()
        try {
            val (a, goodB) = twoSources(otherRoot)
            // A destination that claims every write worked but stores nothing.
            val lying = object : XSource by goodB {
                override fun write(path: String, input: java.io.InputStream, length: Long, onProgress: (Long, Long) -> Unit, cancelled: () -> Boolean) =
                    DavTransfer.Result(201)
            }
            val byId = mapOf(a.id to a, lying.id to lying)
            val item = ExplorerClipboard.Item(a.id, a.name, "/docs/a.txt", "a.txt", false)
            val out = ExplorerTransfer.run(listOf(item), { byId[it] }, lying, "/", true, emptySet(), {}, { false })
            assertFalse(out.ok)
            assertTrue(out.message, out.message.contains("original was kept"))
            assertEquals("0123456789", File(root, "docs/a.txt").readText())
            // The copy attempt happened, so the paste box goes away instead of repeating it.
            assertFalse(ExplorerTransfer.keepClipboard(out))

            // A copy that is the wrong size is caught too, for a folder.
            File(root, "docs/tree").mkdirs()
            File(root, "docs/tree/y.txt").writeText("yyy")
            File(otherRoot, "tree").mkdirs()
            File(otherRoot, "tree/y.txt").writeText("y")
            assertFalse(ExplorerTransfer.verifyTree(a, "/docs/tree/", true, goodB, "/tree/"))
            File(otherRoot, "tree/y.txt").writeText("yyy")
            assertTrue(ExplorerTransfer.verifyTree(a, "/docs/tree/", true, goodB, "/tree/"))
            File(otherRoot, "tree/y.txt").delete()
            assertFalse(ExplorerTransfer.verifyTree(a, "/docs/tree/", true, goodB, "/tree/"))
        } finally {
            otherRoot.deleteRecursively()
        }
    }

    @Test fun cancelledMoveKeepsTheOriginalAndClearsThePasteBox() {
        val otherRoot = Files.createTempDirectory("drivebay-explorer-cancel").toFile()
        try {
            val (a, b) = twoSources(otherRoot)
            val byId = mapOf(a.id to a, b.id to b)
            val item = ExplorerClipboard.Item(a.id, a.name, "/docs/a.txt", "a.txt", false)
            val out = ExplorerTransfer.run(listOf(item), { byId[it] }, b, "/", true, emptySet(), {}, { true })
            assertTrue(out.cancelled)
            assertTrue(File(root, "docs/a.txt").exists())
            assertFalse(ExplorerTransfer.keepClipboard(out))
        } finally {
            otherRoot.deleteRecursively()
        }
    }

    @Test fun pasteBoxClearsAfterCopyAndOnlyStaysWhenNothingHappened() {
        val otherRoot = Files.createTempDirectory("drivebay-explorer-copy").toFile()
        try {
            val (a, b) = twoSources(otherRoot)
            val byId = mapOf(a.id to a, b.id to b)
            val item = ExplorerClipboard.Item(a.id, a.name, "/docs/a.txt", "a.txt", false)
            val copy = ExplorerTransfer.run(listOf(item), { byId[it] }, b, "/", false, emptySet(), {}, { false })
            assertTrue(copy.ok)
            assertFalse(ExplorerTransfer.keepClipboard(copy))
            val gone = ExplorerTransfer.run(listOf(item), { null }, b, "/", false, emptySet(), {}, { false })
            assertFalse(gone.ok)
            assertTrue(ExplorerTransfer.keepClipboard(gone))
            // Same-machine move through the host's own MOVE.
            File(root, "docs/dest").mkdirs()
            val same = ExplorerTransfer.run(listOf(item), { byId[it] }, a, "/docs/dest/", true, emptySet(), {}, { false })
            assertTrue(same.message, same.ok)
            assertTrue(File(root, "docs/dest/a.txt").exists())
            assertFalse(File(root, "docs/a.txt").exists())
            assertFalse(ExplorerTransfer.keepClipboard(same))
        } finally {
            otherRoot.deleteRecursively()
        }
    }
}
