package com.nuvio.tv.livetv.data

import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.ChannelNameEditor
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.tv.livetv.model.LiveUserState
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class ChannelDisplayChangesTest {
    @Test
    fun `playback history audio and list choices do not rebuild channel objects`() = runBlocking {
        val initial = LiveUserState(channelNames = mapOf("channel" to "My name"))
        val states = listOf(
            initial,
            initial.copy(lastChannelKey = "channel", previousChannelKey = "previous"),
            initial.copy(recent = listOf("channel"), favorites = listOf("channel")),
            initial.copy(channelAudio = mapOf("channel" to "en")),
            initial.copy(channelQuality = mapOf("channel" to "HD")),
            initial.copy(lastGroupId = "group", hiddenGroups = setOf("hidden")),
            initial.copy(hiddenChannels = setOf("channel"), lockedGroups = setOf("locked")),
            initial.copy(groupOrder = listOf("group"), channelOrder = mapOf("group" to listOf("channel"))),
            initial.copy(channelCopies = mapOf("group" to listOf("channel"))),
            initial.copy(vodSorts = mapOf("vod" to "name")),
        )
        val output = states.asFlow().displayChannelUserChanges().toList()
        assertEquals(1, output.size)
        assertSame(initial, output.single())
    }

    @Test
    fun `channel name changes are delivered`() = runBlocking {
        val initial = LiveUserState()
        val renamed = initial.copy(channelNames = mapOf("channel" to "Renamed"))
        assertEquals(listOf(initial, renamed), listOf(initial, renamed).asFlow().displayChannelUserChanges().toList())
    }

    @Test
    fun `channel number changes are delivered`() = runBlocking {
        val initial = LiveUserState()
        val renumbered = initial.copy(channelNumbers = mapOf("channel" to 500))
        assertEquals(listOf(initial, renumbered), listOf(initial, renumbered).asFlow().displayChannelUserChanges().toList())
    }

    @Test
    fun `group name changes are delivered`() = runBlocking {
        val initial = LiveUserState()
        val renamed = initial.copy(groupNames = mapOf("group" to "Renamed"))
        assertEquals(listOf(initial, renamed), listOf(initial, renamed).asFlow().displayChannelUserChanges().toList())
    }

    @Test
    fun `picked logo changes are delivered`() = runBlocking {
        val initial = LiveUserState()
        val changed = initial.copy(channelLogos = mapOf("channel" to "https://logo/new.png"))
        assertEquals(listOf(initial, changed), listOf(initial, changed).asFlow().displayChannelUserChanges().toList())
    }

    @Test
    fun `equal maps decoded into new objects do not rebuild channels`() = runBlocking {
        val initial = LiveUserState(
            channelNames = linkedMapOf("channel" to "Name"),
            channelNumbers = linkedMapOf("channel" to 1),
            groupNames = linkedMapOf("group" to "Group"),
            channelLogos = linkedMapOf("channel" to "https://logo/one.png"),
        )
        val decoded = initial.copy(
            lastChannelKey = "channel",
            channelNames = LinkedHashMap(initial.channelNames),
            channelNumbers = LinkedHashMap(initial.channelNumbers),
            groupNames = LinkedHashMap(initial.groupNames),
            channelLogos = LinkedHashMap(initial.channelLogos),
        )
        assertNotSame(initial.channelNames, decoded.channelNames)
        assertNotSame(initial.channelNumbers, decoded.channelNumbers)
        assertNotSame(initial.groupNames, decoded.groupNames)
        assertNotSame(initial.channelLogos, decoded.channelLogos)
        assertEquals(listOf(initial), listOf(initial, decoded).asFlow().displayChannelUserChanges().toList())
    }

    @Test
    fun `clearing overrides on a profile change is delivered`() = runBlocking {
        val initial = LiveUserState(
            channelNames = mapOf("channel" to "Name"),
            channelNumbers = mapOf("channel" to 500),
            groupNames = mapOf("group" to "Group"),
            channelLogos = mapOf("channel" to "https://logo/one.png"),
        )
        val cleared = LiveUserState()
        val output = listOf(initial, cleared, cleared.copy(lastGroupId = "other")).asFlow()
            .displayChannelUserChanges().toList()
        assertEquals(2, output.size)
        assertSame(initial, output[0])
        assertSame(cleared, output[1])
    }

    @Test
    fun `relevant changes after skipped metadata keep the latest channel overrides`() = runBlocking {
        val initial = LiveUserState()
        val renamed = initial.copy(channelNames = mapOf("channel" to "First"), recent = listOf("channel"))
        val renamedAgain = renamed.copy(channelNames = mapOf("channel" to "Second"))
        val output = listOf(initial, initial.copy(lastChannelKey = "channel"), renamed,
            renamed.copy(channelAudio = mapOf("channel" to "en")), renamedAgain).asFlow()
            .displayChannelUserChanges().toList()
        assertEquals(listOf(initial, renamed, renamedAgain), output)
        assertSame(renamed, output[1])
        assertSame(renamedAgain, output[2])
    }

    @Test
    fun `unrelated settings do not rebuild channel objects`() = runBlocking {
        val initial = LiveTvSettings(nameRemovals = "HD")
        val states = listOf(initial, initial.copy(infoBannerSeconds = 10),
            initial.copy(audioPassthrough = true), initial.copy(epgOffsetMinutes = 60),
            initial.copy(showChannelNumbers = false), initial.copy(homeRowEnabled = false),
            initial.copy(showImportProgress = false))
        val output = states.asFlow().displayChannelSettingsChanges().toList()
        assertEquals(1, output.size)
        assertSame(initial, output.single())
    }

    @Test
    fun `changing or clearing name removal terms is delivered`() = runBlocking {
        val initial = LiveTvSettings(nameRemovals = "HD")
        val changed = initial.copy(nameRemovals = "HD, FHD", infoBannerSeconds = 10)
        val cleared = changed.copy(nameRemovals = "")
        val output = listOf(initial, initial.copy(showChannelNames = false), changed,
            changed.copy(audioPassthrough = true), cleared).asFlow().displayChannelSettingsChanges().toList()
        assertEquals(listOf(initial, changed, cleared), output)
        assertSame(changed, output[1])
        assertSame(cleared, output[2])
    }

    @Test
    fun `switching group name cleanup on or off is delivered`() = runBlocking {
        val initial = LiveTvSettings(nameRemovals = "NL")
        val on = initial.copy(cleanGroupNames = true)
        val output = listOf(initial, initial.copy(infoBannerSeconds = 10), on,
            on.copy(audioPassthrough = true), initial).asFlow().displayChannelSettingsChanges().toList()
        assertEquals(listOf(initial, on, initial), output)
    }

    private fun channel(n: Int) = LiveChannel("c$n", "p", "Fixture", "UK: Perf Channel $n HD",
        null, null, null, "g", "Group", n, "https://example.invalid/$n")

    @Test fun `logo-only changes reuse the exact name projection but changed inputs do not`() {
        val cache = ChannelNameProjectionCache()
        val original = listOf(channel(1), channel(2))
        val initial = LiveUserState()
        val settings = LiveTvSettings(cleanChannelNames = true)
        var calls = 0
        fun get(channels: List<LiveChannel>, user: LiveUserState, s: LiveTvSettings) =
            cache.resolve(channels, user, s, { true }) {
                calls++
                channels.map { it.copy(name = user.channelNames[it.key] ?: it.name) }
            }
        val first = get(original, initial, settings)
        assertSame(first, get(original, initial.copy(channelLogos = mapOf("c1" to "logo")), settings))
        assertSame(first, get(original, initial, settings.copy(showChannelLogos = false)))
        assertEquals(1, calls)
        val changed = initial.copy(channelNames = mapOf("c1" to "Renamed"))
        assertEquals("Renamed", get(original, changed, settings)[0].name)
        get(original, changed.copy(channelNumbers = mapOf("c1" to 99)), settings)
        get(original, changed.copy(groupNames = mapOf("g" to "new")), settings)
        get(original, initial, settings) // Clearing profile overrides.
        get(original, initial, settings.copy(nameRemovals = "HD"))
        get(original, initial, settings.copy(cleanGroupNames = false))
        get(original, initial, settings.copy(cleanChannelNames = false))
        get(listOf(channel(1), channel(3)), initial, settings)
        assertEquals(9, calls)
    }

    @Test fun `compact playback clears the name projection and does not retain new results`() {
        val cache = ChannelNameProjectionCache()
        val channels = listOf(channel(1))
        var retained = true
        var calls = 0
        fun get() = cache.resolve(channels, LiveUserState(), LiveTvSettings(), { retained }) {
            calls++
            channels.toList()
        }
        assertSame(get(), get())
        assertEquals(1, calls)
        cache.clear()
        retained = false
        get(); get()
        assertEquals(3, calls)
        retained = true
        assertSame(get(), get())
        assertEquals(4, calls)
        cache.clear()
        get()
        assertEquals(5, calls)
    }

    @Test fun `measure repeated automatic cleanup on a 60k catalogue versus reused names`() {
        val channels = (1..60_000).map(::channel)
        val user = LiveUserState()
        val settings = LiveTvSettings(cleanChannelNames = true)
        fun transform() = channels.map { it.copy(name = ChannelNameEditor.autoClean(it.name)) }
        val expected = transform()
        assertEquals("Perf Channel 1 HD", expected.first().name)
        // Warm up the actual name-cleaning regexes before the three paired observations.
        val initial = transform()
        assertEquals(expected, initial)
        val rawTimes = ArrayList<Long>()
        val cachedTimes = ArrayList<Long>()
        repeat(3) {
            val start = System.nanoTime()
            val raw = transform()
            rawTimes += System.nanoTime() - start
            assertEquals(expected, raw)
            val cache = ChannelNameProjectionCache()
            val cooked = cache.resolve(channels, user, settings, { true }, ::transform)
            val cachedStart = System.nanoTime()
            val reused = cache.resolve(channels, user.copy(channelLogos = mapOf("c1" to "logo")),
                settings, { true }) { error("Logo edit reran name cleanup") }
            cachedTimes += System.nanoTime() - cachedStart
            assertSame(cooked, reused)
            assertEquals(expected, reused)
        }
        println("NAME_PROJECTION_MICROBENCH raw_ns=${rawTimes.sorted()[1]} reuse_ns=${cachedTimes.sorted()[1]} count=60000")
    }
}
