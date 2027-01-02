package com.lordstryfe.drivebay

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

/** The explorer's DavXSource against a real PhoneDavServer on loopback: streaming, Range, COPY, quota. */
class ExplorerOverHttpTest {
    private lateinit var root: File
    private lateinit var server: PhoneDavServer
    private lateinit var remote: DavXSource
    private val token = PhoneShareAuth.generateToken()

    @Before fun setUp() {
        root = Files.createTempDirectory("drivebay-http").toFile()
        File(root, "Download").mkdirs()
        val hash = PhoneShareAuth.hash(token)
        server = PhoneDavServer(FilePhoneStore(root) { true }, hash, 0, listOf("127.0.0.1"), PhoneShareLifecycle.peerId(hash))
        server.start()
        remote = DavXSource("m1", "Phone host", DavSession("http://127.0.0.1:${server.port()}", token), true)
    }

    @After fun tearDown() {
        server.stop()
        root.deleteRecursively()
    }

    @Test fun largeUploadStreamsAndRangeReadsMatch() {
        val data = ByteArray(5 * 1024 * 1024 + 123) { ((it * 31) % 256).toByte() }
        val seen = ArrayList<Long>()
        val up = remote.write("/Download/big.bin", ByteArrayInputStream(data), data.size.toLong(), { d, _ -> seen.add(d) }, { false })
        assertTrue(up.message, up.ok)
        assertArrayEquals(data, File(root, "Download/big.bin").readBytes())
        assertFalse(File(root, "Download").list()!!.any { it.endsWith(".drivebay-part") })

        val (whole, _) = remote.open("/Download/big.bin")
        assertEquals(data.size.toLong(), whole!!.length)
        assertArrayEquals(data, whole.use { it.input.readBytes() })

        val (tail, _) = remote.open("/Download/big.bin", 5_000_000)
        val bytes = tail!!.use { it.input.readBytes() }
        assertEquals(data.size - 5_000_000, bytes.size)
        assertArrayEquals(data.copyOfRange(5_000_000, data.size), bytes)
    }

    @Test fun listingCarriesDriveSizeAndOperationsWork() {
        val listing = remote.list("/") as XListing.Ok
        assertTrue(listing.self!!.totalBytes > 0)
        val vol = remote.volumes().single()
        assertTrue(vol.total > 0 && vol.free <= vol.total)

        assertTrue(remote.mkdir("/Download/Sub/").ok)
        val d = "abc".toByteArray()
        assertTrue(remote.write("/Download/Sub/a.txt", ByteArrayInputStream(d), 3, { _, _ -> }, { false }).ok)
        assertTrue(remote.copy("/Download/Sub/", "/Download/Sub2/", true).ok)
        assertEquals("abc", File(root, "Download/Sub2/a.txt").readText())
        assertTrue(remote.rename("/Download/Sub2/a.txt", "/Download/Sub2/b.txt", false).ok)
        assertFalse(File(root, "Download/Sub2/a.txt").exists())
        assertTrue(remote.delete("/Download/Sub2/", true).ok)
        assertFalse(File(root, "Download/Sub2").exists())
        val missing = remote.list("/nowhere/") as XListing.Fail
        assertEquals(404, missing.status)
    }

    @Test fun pasteFromTheMachineToThisPhoneAndBack() {
        val phoneRoot = Files.createTempDirectory("drivebay-http-local").toFile()
        try {
            val local = LocalXSource(FilePhoneStore(phoneRoot) { true }, { true })
            val bytes = ByteArray(1_500_000) { (it % 200).toByte() }
            File(root, "Download/photo.jpg").writeBytes(bytes)
            val byId = mapOf(local.id to local, remote.id to remote)
            val item = ExplorerClipboard.Item("m1", "Phone host", "/Download/photo.jpg", "photo.jpg", false)
            val down = ExplorerTransfer.run(listOf(item), { byId[it] }, local, "/", false, emptySet(), {}, { false })
            assertTrue(down.message, down.ok)
            assertArrayEquals(bytes, File(phoneRoot, "photo.jpg").readBytes())
            val back = ExplorerTransfer.run(
                listOf(ExplorerClipboard.Item(local.id, "This phone", "/photo.jpg", "photo.jpg", false)),
                { byId[it] }, remote, "/Download/", true, setOf("photo.jpg"), {}, { false },
            )
            assertTrue(back.message, back.ok)
            assertArrayEquals(bytes, File(root, "Download/photo (1).jpg").readBytes())
            assertFalse(File(phoneRoot, "photo.jpg").exists())
        } finally {
            phoneRoot.deleteRecursively()
        }
    }

    @Test fun moveFolderOnThePhoneHostUsesMoveAndAcrossMachinesVerifiesFirst() {
        val phoneRoot = Files.createTempDirectory("drivebay-http-mv").toFile()
        try {
            File(root, "Download/Album/Disc1").mkdirs()
            File(root, "Download/Album/Disc1/t1.bin").writeBytes(ByteArray(200_000) { (it % 97).toByte() })
            File(root, "Download/Album/cover.jpg").writeBytes(ByteArray(1234) { 7 })
            File(root, "Archive").mkdirs()
            val local = LocalXSource(FilePhoneStore(phoneRoot) { true }, { true })
            val byId = mapOf(local.id to local, remote.id to remote)
            val album = ExplorerClipboard.Item("m1", "Phone host", "/Download/Album/", "Album", true)
            // Same machine: the host's own MOVE.
            val same = ExplorerTransfer.run(listOf(album), { byId[it] }, remote, "/Archive/", true, emptySet(), {}, { false })
            assertTrue(same.message, same.ok)
            assertTrue(File(root, "Archive/Album/Disc1/t1.bin").exists())
            assertFalse(File(root, "Download/Album").exists())
            // Phone host to this phone: copy, verify sizes over PROPFIND, then remove the original.
            val moved = ExplorerClipboard.Item("m1", "Phone host", "/Archive/Album/", "Album", true)
            val across = ExplorerTransfer.run(listOf(moved), { byId[it] }, local, "/", true, emptySet(), {}, { false })
            assertTrue(across.message, across.ok)
            assertEquals(200_000L, File(phoneRoot, "Album/Disc1/t1.bin").length())
            assertEquals(1234L, File(phoneRoot, "Album/cover.jpg").length())
            assertFalse(File(root, "Archive/Album").exists())
            assertFalse(ExplorerTransfer.keepClipboard(across))
        } finally {
            phoneRoot.deleteRecursively()
        }
    }
}
