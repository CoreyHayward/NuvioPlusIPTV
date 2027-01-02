package com.nuvio.tv.livetv.data

/**
 * Polling complements Android's trim callbacks, which aren't guaranteed before
 * a foreground process is killed. Separate the Java heap limit from whole-box
 * pressure: plenty of Java heap does not mean the native player, GPU and OS
 * have enough RAM. Two consecutive readings and cooldowns avoid thrashing.
 */
internal class MemoryPressurePolicy(private val lowTier: Boolean) {
    enum class Action { APP_LIMIT, SYSTEM_LOW }
    private var highHeap = 0
    private var lowSystem = 0
    private var lastHeap: Long? = null
    private var lastSystem: Long? = null

    fun sample(
        nowMs: Long,
        usedBytes: Long,
        runtimeMaxBytes: Long,
        budgetHeapBytes: Long,
        availableBytes: Long = Long.MAX_VALUE,
        thresholdBytes: Long = 0,
        osLow: Boolean = false
    ): Action? {
        val limit = if (lowTier && budgetHeapBytes > 0)
            minOf(runtimeMaxBytes, budgetHeapBytes) else runtimeMaxBytes
        val pressure = limit > 0 && usedBytes > limit * (if (lowTier) 0.72 else 0.85)
        highHeap = if (pressure) (highHeap + 1).coerceAtMost(2) else 0
        // Reserve 32 MiB above the OS threshold on low-tier hardware; a
        // single allocation spike is not enough to evict the cache.
        val systemPressure = lowTier && (osLow ||
            (thresholdBytes > 0 && availableBytes >= 0 && availableBytes <= thresholdBytes + 32L * 1024 * 1024))
        lowSystem = if (systemPressure) (lowSystem + 1).coerceAtMost(2) else 0
        if (lowSystem >= 2 && elapsed(nowMs, lastSystem, 45_000L)) {
            lastSystem = nowMs
            // Both evict the same caches; don't immediately repeat for the heap.
            lastHeap = nowMs
            highHeap = 0
            lowSystem = 0
            return Action.SYSTEM_LOW
        }
        if (highHeap >= 2 && elapsed(nowMs, lastHeap, 120_000L)) {
            lastHeap = nowMs
            highHeap = 0
            return Action.APP_LIMIT
        }
        return null
    }

    private fun elapsed(now: Long, last: Long?, interval: Long) =
        last == null || now - last >= interval
}
