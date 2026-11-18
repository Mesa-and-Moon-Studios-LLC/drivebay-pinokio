package com.lordstryfe.drivebay

import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Orchestrates opening My devices so the screen never waits on the network.
 *
 * 1. The saved list from the last visit is shown at once, if there is one.
 * 2. The cloud is asked for the fresh list at the same time.
 * 3. Every machine is checked in parallel (join requests, reachability), once, as soon as its entry is known.
 *
 * Nothing here touches Android, so the timing is tested in plain JVM tests.
 * [S] is a loaded snapshot of the account's device list and [M] one device.
 */
object DevicesLoader {
    class Handle {
        private val stopped = AtomicBoolean(false)
        val cancelled: Boolean get() = stopped.get()
        fun cancel() = stopped.set(true)
    }

    class Callbacks<S, M>(
        /** The saved snapshot, or null. Must be quick: it runs before anything else. */
        val cached: () -> S?,
        /** Ask the cloud. Slow. Null when it did not answer. */
        val fetch: () -> S?,
        val machinesOf: (S) -> List<M>,
        val idOf: (M) -> String,
        /** After a fresh list arrives: save it and register this phone. Runs off the main thread, in parallel. */
        val afterFetch: (S) -> Unit,
        /** Per device, in parallel: probe reachability and look for join requests. */
        val perMachine: (M) -> Unit,
        /** A list to draw. [fromCache] is true for the saved one. Called from a worker thread. */
        val onList: (S, Boolean) -> Unit,
        val onFetchFailed: (hadCached: Boolean) -> Unit,
        /** Every per-device check for the current list has finished. */
        val onChecksDone: () -> Unit = {},
    )

    fun <S, M> load(pool: ExecutorService, handle: Handle, cb: Callbacks<S, M>) {
        val checked = java.util.Collections.synchronizedSet(HashSet<String>())
        val outstanding = java.util.concurrent.atomic.AtomicInteger(0)
        val hadCache = AtomicBoolean(false)

        fun check(list: List<M>) {
            for (m in list) {
                if (handle.cancelled) return
                if (!checked.add(cb.idOf(m))) continue
                outstanding.incrementAndGet()
                pool.execute {
                    try {
                        if (!handle.cancelled) cb.perMachine(m)
                    } catch (_: Throwable) {
                    } finally {
                        if (outstanding.decrementAndGet() == 0 && !handle.cancelled) cb.onChecksDone()
                    }
                }
            }
        }

        pool.execute {
            val saved = runCatching { cb.cached() }.getOrNull()
            if (saved != null && !handle.cancelled) {
                hadCache.set(true)
                cb.onList(saved, true)
                check(cb.machinesOf(saved))
            }
        }
        pool.execute {
            val fresh = runCatching { cb.fetch() }.getOrNull()
            if (handle.cancelled) return@execute
            if (fresh == null) {
                cb.onFetchFailed(hadCache.get())
                return@execute
            }
            cb.onList(fresh, false)
            pool.execute { runCatching { cb.afterFetch(fresh) } }
            check(cb.machinesOf(fresh))
        }
    }
}
