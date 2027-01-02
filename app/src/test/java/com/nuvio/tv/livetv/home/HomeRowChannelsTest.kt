@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.nuvio.tv.livetv.home

import com.nuvio.tv.livetv.model.*
import com.nuvio.tv.livetv.parental.ParentalControls
import com.nuvio.tv.livetv.ui.buildUi
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class HomeRowChannelsTest {
    private fun channel(key: String, group: String = "g", number: Int = 1) =
        LiveChannel(key, "p", "Playlist", key, null, null, null, group, group, number, "https://example.test/$key")

    @Test fun largeCarouselCanPageUnlessMembershipOrOrderingRequiresAllPairs() {
        val channels = List(35_000) { channel(it.toString()) }
        org.junit.Assert.assertEquals(200, homeGuideKeys(channels, false, "number").size)
        org.junit.Assert.assertEquals(35_000, homeGuideKeys(channels, true, "number").size)
        org.junit.Assert.assertEquals(35_000, homeGuideKeys(channels, false, "ending").size)
    }

    private class Counted(private val data: List<LiveChannel>) : AbstractList<LiveChannel>() {
        val reads = AtomicInteger()
        val thread = AtomicReference<Thread>()
        override val size get() = data.size
        override fun get(index: Int): LiveChannel {
            reads.incrementAndGet()
            thread.set(Thread.currentThread())
            return data[index]
        }
    }

    private class Fixture(test: TestScope, initial: List<LiveChannel> = listOf(
        LiveChannel("b", "p", "Playlist", "Beta", null, null, null, "g", "Group", 2, "https://example.test/b"),
        LiveChannel("a", "p", "Playlist", "Alpha", null, null, null, "g", "Group", 1, "https://example.test/a"),
        LiveChannel("c", "p", "Playlist", "Charlie", null, null, null, "other", "Other", 3, "https://example.test/c")
    )) {
        val counted = Counted(initial)
        val channels = MutableStateFlow<List<LiveChannel>>(counted)
        val user = MutableStateFlow(LiveUserState(favorites = listOf("b", "a"), recent = listOf("a", "b")))
        val settings = MutableStateFlow(LiveTvSettings(homeRowHidePlaceholders = false))
        var subscriptions = 0
        val row = homeRowChannelSelections(
            channels.onStart { subscriptions++ }.onCompletion { subscriptions-- },
            user, settings, test.backgroundScope, StandardTestDispatcher(test.testScheduler)
        )
        val seen = ArrayList<Pair<List<LiveChannel>, LiveTvSettings>>()
        val collector = test.backgroundScope.launch { row.collect { seen += it } }
        fun expected(): List<LiveChannel> = if (!settings.value.homeRowEnabled) emptyList() else
            buildUi(channels.value, user.value, settings.value, homeRowGroup(settings.value), "", true, exactGroup = true).channels
        fun current() = row.replayCache.single()
    }

    @Test
    fun `cards and prefetch share one selection and a late collector reuses it`() = runTest {
        val f = Fixture(this)
        runCurrent()
        val reads = f.counted.reads.get()
        assertTrue(reads > 0)
        var second: Pair<List<LiveChannel>, LiveTvSettings>? = null
        backgroundScope.launch { f.row.collect { second = it } }
        runCurrent()
        assertEquals(1, f.subscriptions)
        assertEquals(reads, f.counted.reads.get())
        assertSame(f.current(), second)
        f.user.value = f.user.value.copy(favorites = listOf("a"))
        runCurrent()
        assertEquals(listOf("a"), second!!.first.map { it.key })
        assertSame(f.current(), second)
    }

    @Test
    fun `unrelated playback reminder and on-demand saves do not scan the playlist`() = runTest {
        val f = Fixture(this)
        runCurrent(); f.counted.reads.set(0)
        val original = f.current()
        repeat(20) { i ->
            f.user.value = f.user.value.copy(
                lastChannelKey = "last-$i", previousChannelKey = "prev-$i", lastGroupId = "last-group-$i",
                channelQuality = mapOf("a" to "$i"), channelAudio = mapOf("a" to "$i"),
                reminders = listOf(Reminder("a", "A", "Reminder $i", i.toLong())),
                vodHiddenCategories = setOf("movie:$i"), vodGroupNames = mapOf("x" to "$i")
            )
            runCurrent()
        }
        assertEquals(0, f.counted.reads.get())
        assertEquals(1, f.seen.size)
        assertSame(original, f.current())
    }

    @Test
    fun `unrelated and independently observed presentation settings skip selection`() = runTest {
        val f = Fixture(this)
        runCurrent(); f.counted.reads.set(0)
        repeat(20) { i ->
            f.settings.value = f.settings.value.copy(
                infoBannerSeconds = i, homeRowTitle = "Title $i", homeRowCompact = i % 2 == 0,
                homeRowShowNext = i % 2 == 0, homeRowOpensGuide = i % 2 == 0,
                homeRowAboveContinueWatching = i % 2 == 0, homeRowHiddenProfiles = setOf(i),
                use24HourClock = i % 2 == 0
            )
            runCurrent()
        }
        assertEquals(0, f.counted.reads.get())
        assertEquals(1, f.seen.size)
    }

    @Test
    fun `every saved selection input still reaches buildUi`() = runTest {
        val changes: List<(LiveUserState) -> LiveUserState> = listOf(
            { it.copy(hiddenChannels = setOf("a")) }, { it.copy(hiddenGroups = setOf("g")) },
            { it.copy(favorites = listOf("c")) }, { it.copy(recent = listOf("c")) },
            { it.copy(lockedGroups = setOf("g")) },
            { it.copy(customGroups = listOf(CustomGroup("custom:test", "Custom", listOf("c")))) },
            { it.copy(channelOrder = mapOf("g" to listOf("a", "b"))) },
            { it.copy(channelCopies = mapOf("g" to listOf("c"))) },
            { it.copy(groupOrder = listOf("other", "g")) }
        )
        for (change in changes) {
            val f = Fixture(this)
            runCurrent(); f.counted.reads.set(0)
            f.user.value = change(f.user.value); runCurrent()
            assertTrue("A relevant user change must rebuild", f.counted.reads.get() > 0)
            assertEquals(f.expected(), f.current().first)
            f.collector.cancel()
        }
    }

    @Test
    fun `all selection and program-preparation settings remain current`() = runTest {
        val changes: List<(LiveTvSettings) -> LiveTvSettings> = listOf(
            { it.copy(homeRowEnabled = false) }, { it.copy(homeRowSource = "recent") },
            { it.copy(channelSort = ChannelSort.NAME) }, { it.copy(sequentialNumbers = true) },
            { it.copy(showFavoritesGroup = false) }, { it.copy(showRecentGroup = false) },
            { it.copy(showAllChannelsGroup = false) }, { it.copy(groupSort = "name") },
            { it.copy(groupPlaylistHeadings = false) }, { it.copy(parentalPin = "1234") },
            { it.copy(lockAdultContent = false) }, { it.copy(epgOffsetMinutes = 60) },
            { it.copy(homeRowHidePlaceholders = true) }, { it.copy(homeRowSort = "ending") },
            { it.copy(homeRowLimit = 1) }
        )
        for (change in changes) {
            val f = Fixture(this)
            runCurrent()
            f.settings.value = change(f.settings.value); runCurrent()
            assertEquals(f.settings.value, f.current().second)
            assertEquals(f.expected(), f.current().first)
            f.collector.cancel()
        }
    }

    @Test
    fun `favorites recent playlist custom and missing groups keep the same ordering`() = runTest {
        val f = Fixture(this)
        f.user.value = f.user.value.copy(
            customGroups = listOf(CustomGroup("custom:test", "Custom", listOf("c", "a"))),
            channelCopies = mapOf("g" to listOf("c")), channelOrder = mapOf("g" to listOf("c", "a"))
        )
        runCurrent()
        for (source in listOf("", "favorites", "recent", "g", "other", "custom:test", "missing", ChannelGroup.ALL)) {
            for (sort in ChannelSort.entries) {
                f.settings.value = f.settings.value.copy(homeRowSource = source, channelSort = sort)
                runCurrent()
                assertEquals(f.expected(), f.current().first)
            }
        }
        f.settings.value = f.settings.value.copy(homeRowSource = "missing")
        runCurrent()
        assertTrue(f.current().first.isEmpty())
    }

    @Test
    fun `a custom group keeps copied channels with guide data under the original key`() = runTest {
        val f = Fixture(this)
        val groupId = "custom:test"
        val spot = ChannelPlacement.keyFor("a", groupId)
        f.user.value = f.user.value.copy(
            customGroups = listOf(CustomGroup(groupId, "My channels", listOf(spot))),
            channelNames = mapOf(spot to "My Alpha")
        )
        f.settings.value = f.settings.value.copy(homeRowSource = groupId, homeRowHidePlaceholders = true)
        runCurrent()

        val (selected, settings) = f.current()
        val current = EpgProgram(0, 60_000, "Current show")
        val next = EpgProgram(60_000, 120_000, "Next show")
        val card = homeRowEntries(
            selected, mapOf("a" to listOf(current, next)), 90_000, 1,
            settings.homeRowHidePlaceholders, settings.homeRowSort, ChannelPlacement::baseKeyOf
        ).single()
        assertEquals(spot, card.channel.key)
        assertEquals("My Alpha", card.channel.name)
        assertEquals(current.copy(startMs = 60_000, stopMs = 120_000), card.now)
        assertEquals(next.copy(startMs = 120_000, stopMs = 180_000), card.next)
    }

    @Test
    fun `a copy with its own guide uses that guide when filtering Home cards`() {
        val spot = ChannelPlacement.keyFor("a", "custom:test")
        val copy = channel(spot)
        val original = EpgProgram(0, 60_000, "Original guide")
        val assigned = EpgProgram(0, 60_000, "Assigned guide")
        val programs = mapOf("a" to listOf(original), spot to listOf(assigned))

        val entries = homeRowEntries(listOf(copy), programs, 30_000, 0, true, "yours") { it }
        assertEquals(assigned, entries.single().now)
        val withoutAssignedGuide = homeRowEntries(listOf(copy), programs - spot, 30_000, 0, true, "yours") { it }
        assertTrue(withoutAssignedGuide.isEmpty())
    }

    @Test
    fun `hidden channels hidden playlist groups and parental locks keep their rules`() = runTest {
        val f = Fixture(this)
        f.user.value = f.user.value.copy(
            hiddenGroups = setOf("g"), hiddenChannels = setOf("a"),
            customGroups = listOf(CustomGroup("custom:test", "Custom", listOf("b", "a", "c"))),
            lockedGroups = setOf("other")
        )
        f.settings.value = f.settings.value.copy(homeRowSource = "custom:test", parentalPin = "1234")
        runCurrent()
        assertEquals(listOf("b"), f.current().first.map { it.key })
        assertEquals(f.expected(), f.current().first)
        f.settings.value = f.settings.value.copy(parentalPin = "")
        runCurrent()
        assertEquals(listOf("b", "c"), f.current().first.map { it.key })
    }

    @Test
    fun `parental unlock invalidates the shared selection without another saved change`() = runTest {
        val f = Fixture(this, listOf(channel("locked", "home-row-unlock-test")))
        f.user.value = LiveUserState(favorites = listOf("locked"), lockedGroups = setOf("home-row-unlock-test"))
        f.settings.value = f.settings.value.copy(parentalPin = "1234")
        runCurrent()
        assertTrue(f.current().first.isEmpty())
        assertTrue(ParentalControls.unlock("home-row-unlock-test", "1234", f.settings.value))
        runCurrent()
        assertEquals(listOf("locked"), f.current().first.map { it.key })
    }

    @Test
    fun `disabled empty and replacement-profile lists do not return old channels`() = runTest {
        val f = Fixture(this)
        runCurrent()
        f.settings.value = f.settings.value.copy(homeRowEnabled = false)
        runCurrent(); assertTrue(f.current().first.isEmpty())
        f.channels.value = listOf(channel("profile-two"))
        f.user.value = LiveUserState(favorites = listOf("profile-two"))
        f.settings.value = f.settings.value.copy(homeRowEnabled = true)
        runCurrent()
        assertEquals(listOf("profile-two"), f.current().first.map { it.key })
        f.channels.value = emptyList()
        runCurrent(); assertTrue(f.current().first.isEmpty())
    }

    @Test
    fun `renames numbers logos replacements and sequential numbering stay current`() = runTest {
        val f = Fixture(this)
        runCurrent()
        val replacement = channel("a", number = 42).copy(name = "Renamed", logo = "https://example.test/logo")
        f.channels.value = listOf(replacement); runCurrent()
        assertSame(replacement, f.current().first.single())
        f.settings.value = f.settings.value.copy(sequentialNumbers = true); runCurrent()
        assertEquals(1, f.current().first.single().number)
        assertEquals(f.expected(), f.current().first)
    }

    @Test
    fun `randomized updates match the unfiltered selection`() = runTest {
        val f = Fixture(this)
        val random = Random(81)
        runCurrent()
        repeat(100) {
            f.user.value = f.user.value.copy(
                favorites = listOf("a", "b", "c").shuffled(random).take(random.nextInt(4)),
                hiddenChannels = if (random.nextBoolean()) setOf("a") else emptySet(),
                lastChannelKey = "metadata-$it"
            )
            f.settings.value = f.settings.value.copy(
                homeRowSource = listOf("favorites", "recent", "g", "missing")[random.nextInt(4)],
                channelSort = ChannelSort.entries[random.nextInt(3)], sequentialNumbers = random.nextBoolean()
            )
            runCurrent()
            assertEquals(f.expected(), f.current().first)
        }
    }

    @Test
    fun `upstream stays shared during the grace period and stops without consumers`() = runTest {
        val f = Fixture(this)
        runCurrent(); assertEquals(1, f.subscriptions)
        f.collector.cancel(); runCurrent()
        advanceTimeBy(4_999); runCurrent(); assertEquals(1, f.subscriptions)
        advanceTimeBy(1); runCurrent(); assertEquals(0, f.subscriptions)
        val reads = f.counted.reads.get()
        f.user.value = f.user.value.copy(favorites = listOf("c")); runCurrent()
        assertEquals(reads, f.counted.reads.get())
        backgroundScope.launch { f.row.collect {} }; runCurrent()
        assertEquals(1, f.subscriptions)
        assertEquals(listOf("c"), f.current().first.map { it.key })
    }

    @Test
    fun `owner cancellation stops selection`() = runTest {
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val channels = MutableStateFlow<List<LiveChannel>>(listOf(channel("a")))
        val user = MutableStateFlow(LiveUserState(favorites = listOf("a")))
        val row = homeRowChannelSelections(channels, user, MutableStateFlow(LiveTvSettings()), owner, StandardTestDispatcher(testScheduler))
        backgroundScope.launch { row.collect {} }; runCurrent()
        val before = row.replayCache.single()
        owner.cancel(); runCurrent()
        user.value = user.value.copy(favorites = emptyList()); runCurrent()
        assertSame(before, row.replayCache.single())
    }

    @Test
    fun `default selection runs off the caller thread`() = runBlocking {
        val owner = CoroutineScope(SupervisorJob())
        val channels = Counted(listOf(channel("a")))
        val caller = Thread.currentThread()
        try {
            val row = homeRowChannelSelections(
                MutableStateFlow(channels), MutableStateFlow(LiveUserState(favorites = listOf("a"))),
                MutableStateFlow(LiveTvSettings()), owner
            )
            withTimeout(5_000) { row.first() }
            assertNotSame(caller, channels.thread.get())
        } finally { owner.cancel() }
    }

    @Test
    fun `large direct favorites and recent rows only read the lineup once`() {
        val channels = List(60_000) { i -> channel("feed-$i", "group-${i % 120}", i) }
        val user = LiveUserState(
            favorites = (0 until 50).map { "feed-${it * 101}" }.reversed(),
            recent = (0 until 30).map { "feed-${it * 157}" },
            hiddenChannels = setOf("feed-0"), hiddenGroups = setOf("group-101")
        )
        for (source in listOf("favorites", "recent")) {
            for (sort in ChannelSort.entries) {
                val settings = LiveTvSettings(homeRowSource = source, channelSort = sort, sequentialNumbers = true)
                val old = Counted(channels)
                val expected = buildUi(old, user, settings, homeRowGroup(settings), "", true, exactGroup = true).channels
                val fast = Counted(channels)
                assertEquals(expected, selectHomeRowChannels(fast, user, settings))
                assertEquals(60_000, fast.reads.get())
                assertTrue(old.reads.get() > fast.reads.get())
            }
        }
    }

    @Test
    fun `empty favorites and recent do not inspect the lineup`() {
        val channels = object : AbstractList<LiveChannel>() {
            override val size = 60_000
            override fun get(index: Int): LiveChannel = error("Read empty Home row input")
        }
        for (source in listOf("favorites", "recent")) {
            assertTrue(selectHomeRowChannels(channels, LiveUserState(), LiveTvSettings(homeRowSource = source)).isEmpty())
        }
    }

    @Test
    fun `direct favorite priority preserves duplicate-key fallback and hidden sources`() {
        val channels = listOf(
            channel("a", "visible"), channel("a", "hidden"), channel("b", "hidden"),
            channel("c").copy(sourceId = "hidden-source"), channel("d"), channel("e")
        )
        val user = LiveUserState(favorites = listOf("c", "b", "a", "a"), recent = listOf("b", "a", "c"),
            hiddenGroups = setOf("hidden"), hiddenPlaylists = setOf("hidden-source"))
        for (source in listOf("favorites", "recent")) {
            val settings = LiveTvSettings(homeRowSource = source, channelSort = ChannelSort.NAME)
            val expected = buildUi(channels, user, settings, homeRowGroup(settings), "", true, exactGroup = true).channels
            assertEquals(expected, selectHomeRowChannels(channels, user, settings))
        }
    }

    @Test
    fun `large name-sorted home row microbenchmark preserves exact channels`() {
        val channels = List(60_000) { i ->
            channel("feed-$i", "group-${i % 120}", i).copy(name = "Channel ${(i * 7919) % 60000}")
        }
        val user = LiveUserState(favorites = (0 until 37).map { "feed-${it * 997}" })
        val settings = LiveTvSettings(homeRowSource = "favorites", channelSort = ChannelSort.NAME)
        fun baseline() = buildUi(channels, user, settings, homeRowGroup(settings), "", true, exactGroup = true).channels
        fun candidate() = selectHomeRowChannels(channels, user, settings)
        val expected = baseline()
        assertEquals(37, expected.size)
        repeat(3) { assertEquals(expected, baseline()); assertEquals(expected, candidate()) }
        val raw = ArrayList<Long>()
        val fast = ArrayList<Long>()
        repeat(5) {
            var start = System.nanoTime()
            val old = baseline()
            raw += System.nanoTime() - start
            start = System.nanoTime()
            val next = candidate()
            fast += System.nanoTime() - start
            assertEquals(expected, old)
            assertEquals(expected, next)
            next.forEachIndexed { i, c -> assertSame(expected[i], c) }
        }
        println("HOME_ROW_MICROBENCH raw_ns=${raw.sorted()[2]} fast_ns=${fast.sorted()[2]} count=${channels.size} favorites=${expected.size}")
    }


    @Test
    fun `favorite placement and parental lock keep the full catalogue rules`() {
        val channels = listOf(channel("a", "locked"), channel("b"), channel("c"))
        val spot = ChannelPlacement.keyFor("a", "custom:copy")
        val user = LiveUserState(favorites = listOf(spot, "b"),
            customGroups = listOf(CustomGroup("custom:copy", "Copy", listOf(spot))),
            lockedGroups = setOf("locked"), channelNames = mapOf(spot to "My copy"))
        for (pin in listOf("", "1234")) {
            val settings = LiveTvSettings(homeRowSource = "favorites", parentalPin = pin)
            val expected = buildUi(channels, user, settings, homeRowGroup(settings), "", true, exactGroup = true).channels
            assertEquals(expected, selectHomeRowChannels(channels, user, settings))
        }
    }
}
