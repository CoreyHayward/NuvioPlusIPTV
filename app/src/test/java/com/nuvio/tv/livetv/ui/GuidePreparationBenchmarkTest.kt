package com.nuvio.tv.livetv.ui

import com.nuvio.tv.livetv.model.ChannelSort
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.tv.livetv.model.LiveUserState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.lang.management.ManagementFactory

/** Host-JVM algorithm comparison, not Android UI/frame timing. */
class GuidePreparationBenchmarkTest {
    private val channels = (0 until 60_000).map { n ->
        val group = "g${n % 120}"
        LiveChannel("c$n", "p", "Fixture", "Channel $n", null, null, null,
            group, group, n + 1, "https://example.invalid/$n")
    }
    private val options = LiveTvSettings(channelSort = ChannelSort.PLAYLIST)
    private val order = (1..30).map { (it * 17) % 120 }
    private val allocation = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
    private fun allocationBytes(): Long =
        allocation?.takeIf { it.isThreadAllocatedMemorySupported && it.isThreadAllocatedMemoryEnabled }
            ?.getThreadAllocatedBytes(Thread.currentThread().id) ?: -1L

    private fun checkedGroup(ui: LiveTvUiState, group: Int) {
        assertEquals(500, ui.channels.size)
        assertEquals("g$group", ui.selectedGroupId)
        // Complete group order and identity, not merely a nonempty response.
        for (i in ui.channels.indices) assertSame(channels[group + i * 120], ui.channels[i])
    }

    private fun iteration(list: List<LiveChannel>, record: Boolean) {
        val alloc0 = allocationBytes()
        val start = System.nanoTime()
        val prepared = prepareGuideLists(list, LiveUserState(), options)
        val preparedAt = System.nanoTime()
        val first = prepared.select("g0", "", true, true, emptySet())
        val firstAt = System.nanoTime()
        val results = arrayOfNulls<LiveTvUiState>(order.size)
        for ((i, group) in order.withIndex()) results[i] = prepared.select("g$group", "", true, true, emptySet())
        val end = System.nanoTime()
        val bytes = allocationBytes()
        checkedGroup(first, 0)
        for ((i, group) in order.withIndex()) checkedGroup(requireNotNull(results[i]), group)
        assertSame(list, first.allVisibleChannels)
        if (record) println("GUIDE_MICROBENCH prepare_ns=${preparedAt-start} first_ns=${firstAt-preparedAt} switches_ns=${end-firstAt} total_ns=${end-start} allocated_bytes=${if (alloc0 >= 0 && bytes >= alloc0) bytes-alloc0 else -1}")
    }

    @Test fun measuredGroupPreparationAndSwitches() {
        // Warm up Kotlin/JVM JIT and class initialisation. A separate test counts full-list reads.
        repeat(8) { iteration(channels, false) }
        repeat(9) { iteration(channels, true) }
    }

    @Test fun deterministicCataloguePassCounts() {
        var reads = 0L
        val counted = object : AbstractList<LiveChannel>() {
            override val size: Int get() = channels.size
            override fun get(index: Int): LiveChannel { reads++; return channels[index] }
        }
        val prepared = prepareGuideLists(counted, LiveUserState(), options)
        val afterPrepare = reads
        checkedGroup(prepared.select("g0", "", true, true, emptySet()), 0)
        val afterFirst = reads
        for (g in order) checkedGroup(prepared.select("g$g", "", true, true, emptySet()), g)
        println("GUIDE_MICROCOUNT prepare_reads=$afterPrepare first_reads=${afterFirst-afterPrepare} switches_reads=${reads-afterFirst}")
    }
}
