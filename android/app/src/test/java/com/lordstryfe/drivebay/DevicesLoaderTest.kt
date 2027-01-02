package com.lordstryfe.drivebay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The My devices screen must draw from the saved list at once and never wait on the network.
 * Latencies are simulated and scaled (1 simulated second = 100 ms) so the run stays quick.
 */
class DevicesLoaderTest {
    private data class Dev(val id: String, val online: Boolean)

    private val scale = 0.1
    private fun nap(ms: Long) = Thread.sleep((ms * scale).toLong())

    // One account: cloud answers in 400 ms; this phone's own register post costs 300 ms plus 600 ms telling peers;
    // three devices answer in 150 ms, two are asleep and cost a 4 s connect timeout to reach.
    private val devs = listOf(Dev("a", true), Dev("b", true), Dev("c", true), Dev("d", false), Dev("e", false))
    private fun reach(d: Dev) = nap(if (d.online) 150 else 4000)
    private fun cloudFetch() = nap(400)
    private fun registerPost() { nap(300); nap(600) }

    /** How My devices used to open: register, fetch again, then ask every device one after another, then draw. */
    private fun oldFlowMs(): Long {
        val t0 = System.nanoTime()
        cloudFetch(); registerPost()
        cloudFetch()
        for (d in devs) reach(d)
        return (System.nanoTime() - t0) / 1_000_000
    }

    private fun newFlow(withCache: Boolean): Triple<Long, Long, Int> {
        val pool = Executors.newCachedThreadPool()
        val t0 = System.nanoTime()
        val firstDraw = java.util.concurrent.atomic.AtomicLong(-1)
        val checksDone = CountDownLatch(1)
        val allDone = java.util.concurrent.atomic.AtomicLong(-1)
        val draws = AtomicInteger(0)
        val probed = Collections.synchronizedList(ArrayList<String>())
        DevicesLoader.load(
            pool, DevicesLoader.Handle(),
            DevicesLoader.Callbacks<List<Dev>, Dev>(
                cached = { if (withCache) devs else null },
                fetch = { cloudFetch(); devs },
                machinesOf = { it },
                idOf = { it.id },
                afterFetch = { registerPost() },
                perMachine = { d -> reach(d); probed.add(d.id) },
                onList = { _, _ -> draws.incrementAndGet(); firstDraw.compareAndSet(-1, (System.nanoTime() - t0) / 1_000_000) },
                onFetchFailed = {},
                onChecksDone = { allDone.set((System.nanoTime() - t0) / 1_000_000); checksDone.countDown() },
            ),
        )
        assertTrue(checksDone.await(10, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals(devs.map { it.id }.sorted(), probed.sorted())
        return Triple(firstDraw.get(), allDone.get(), draws.get())
    }

    @Test fun drawsFromTheSavedListAtOnceAndChecksEveryDeviceInParallel() {
        val old = oldFlowMs()
        val (firstCached, doneCached, drawsCached) = newFlow(true)
        val (firstCold, doneCold, _) = newFlow(false)
        println("DEVICES-TIMING simulated(x10 scale) old-first-draw=${old * 10}ms new-first-draw(cached)=${firstCached * 10}ms new-first-draw(cold)=${firstCold * 10}ms new-all-status-in(cached)=${doneCached * 10}ms")
        assertTrue("old=$old cached=$firstCached", firstCached * 20 < old)
        assertTrue("cold=$firstCold old=$old", firstCold * 4 < old)
        assertTrue("checks=$doneCached old=$old", doneCached < old * 0.6)
        assertEquals(2, drawsCached)
    }

    @Test fun aFailedFetchKeepsTheSavedListAndReportsIt() {
        val pool = Executors.newCachedThreadPool()
        val failed = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val latch = CountDownLatch(1)
        val drew = AtomicInteger(0)
        DevicesLoader.load(
            pool, DevicesLoader.Handle(),
            DevicesLoader.Callbacks<List<Dev>, Dev>(
                cached = { devs.take(2) }, fetch = { null }, machinesOf = { it }, idOf = { it.id },
                afterFetch = {}, perMachine = {}, onList = { _, _ -> drew.incrementAndGet() },
                onFetchFailed = { failed.set(it); latch.countDown() },
            ),
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals(true, failed.get())
        assertEquals(1, drew.get())
    }

    @Test fun cancelledLoadsStopDrawingAndChecking() {
        val pool = Executors.newCachedThreadPool()
        val handle = DevicesLoader.Handle()
        val drew = AtomicInteger(0)
        val checked = AtomicInteger(0)
        handle.cancel()
        DevicesLoader.load(
            pool, handle,
            DevicesLoader.Callbacks<List<Dev>, Dev>(
                cached = { devs }, fetch = { devs }, machinesOf = { it }, idOf = { it.id },
                afterFetch = {}, perMachine = { checked.incrementAndGet() }, onList = { _, _ -> drew.incrementAndGet() },
                onFetchFailed = {},
            ),
        )
        Thread.sleep(200)
        pool.shutdown()
        assertEquals(0, drew.get())
        assertEquals(0, checked.get())
        assertFalse(handle.cancelled.not())
    }

    @Test fun eachDeviceIsCheckedOnceEvenWhenTheFreshListRepeatsTheSavedOne() {
        val pool = Executors.newCachedThreadPool()
        val checked = Collections.synchronizedList(ArrayList<String>())
        val done = CountDownLatch(1)
        DevicesLoader.load(
            pool, DevicesLoader.Handle(),
            DevicesLoader.Callbacks<List<Dev>, Dev>(
                cached = { devs }, fetch = { devs + Dev("f", true) }, machinesOf = { it }, idOf = { it.id },
                afterFetch = {}, perMachine = { nap(100); checked.add(it.id) }, onList = { _, _ -> },
                onFetchFailed = {}, onChecksDone = { if (checked.size == 6) done.countDown() },
            ),
        )
        assertTrue(done.await(5, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals(listOf("a", "b", "c", "d", "e", "f"), checked.sorted())
    }
}
