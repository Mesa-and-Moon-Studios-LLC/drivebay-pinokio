package com.lordstryfe.drivebay.nearby

import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * In-memory ring buffer of the last ~100 Nearby debug lines (3.40.4).
 * Never log keys, tokens, or secrets here — only short ids, link keys, and reason codes.
 */
object NearbyLog {
    const val MAX_LINES = 100
    private val fmt = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val buf = ArrayDeque<String>(MAX_LINES)

    @Synchronized
    fun add(line: String) {
        val stamp = runCatching { LocalTime.now().format(fmt) }.getOrDefault("--:--:--")
        if (buf.size >= MAX_LINES) buf.removeFirst()
        buf.addLast("$stamp $line")
    }

    @Synchronized
    fun lines(): List<String> = buf.toList()

    @Synchronized
    fun dump(): String = if (buf.isEmpty()) "(no Nearby log lines yet)" else buf.joinToString("\n")

    @Synchronized
    fun clear() { buf.clear() }
}
