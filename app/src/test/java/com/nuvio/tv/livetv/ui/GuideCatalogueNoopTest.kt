package com.nuvio.tv.livetv.ui

import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.ui.LiveTvViewModel.FilteredGuideChannels
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class GuideCatalogueNoopTest {
    private fun channel(n: Int) = LiveChannel("c$n", "p", "Fixture", "Channel $n",
        null, null, null, "g", "Group", n, "https://example.invalid/$n")

    @Test fun `refreshing coverage with filters off does not compare or rebuild any channel`() = runBlocking {
        val large = object : AbstractList<LiveChannel>() {
            override val size = 60_000
            override fun get(index: Int): LiveChannel = error("Unexpected catalogue read")
        }
        val first = FilteredGuideChannels(large)
        val result = (listOf(first) + List(50) { FilteredGuideChannels(large) })
            .asFlow().distinctUntilChanged { a, b -> a.sameInputs(b) }.toList()
        assertEquals(1, result.size)
        assertSame(first, result.single())
    }

    @Test fun `changed channels or placement coverage always invalidate snapshot`() = runBlocking {
        val original = listOf(channel(1), channel(2))
        val different = listOf(channel(1), channel(3))
        val snapshots = listOf(
            FilteredGuideChannels(original),
            FilteredGuideChannels(different),
            FilteredGuideChannels(different, original),
            FilteredGuideChannels(different, original, mapOf("spot" to true)),
            FilteredGuideChannels(different, original, mapOf("spot" to true)),
            FilteredGuideChannels(different, original, mapOf("spot" to false))
        )
        val result = snapshots.asFlow().distinctUntilChanged { a, b -> a.sameInputs(b) }.toList()
        assertEquals(listOf(snapshots[0], snapshots[1], snapshots[2], snapshots[3], snapshots[5]), result)
    }
}
