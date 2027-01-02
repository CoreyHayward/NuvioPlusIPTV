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

    private fun logoFixture(n: Int, key: String = "p|station$n|feed$n") = channel(n).copy(
        key = key, logo = "https://example.test/original$n", logoBackup = "https://example.test/backup$n"
    )

    // The previous production algorithm, kept as an oracle for exact list behavior.
    private fun oldPickedLogos(channels: List<LiveChannel>, picked: Map<String, String>): List<LiveChannel> {
        if (picked.isEmpty()) return channels
        val current = channels.mapTo(HashSet()) { it.key }
        fun stable(key: String): String? {
            val parts = key.split('|', limit = 3)
            if (parts.size < 3 || parts[1].isBlank()) return null
            return parts[0] + "|" + parts[1]
        }
        val byId = HashMap<String, String>()
        picked.filterKeys { it !in current && !com.nuvio.tv.livetv.model.ChannelPlacement.isPlacement(it) }
            .forEach { (k, v) -> stable(k)?.let { byId.putIfAbsent(it, v) } }
        return channels.map { c ->
            val logo = picked[c.key] ?: stable(c.key)?.let { byId[it] }
            if (logo == null || logo == c.logo) c
            else c.copy(logo = logo, logoBackup = c.logo?.takeIf { it.isNotBlank() } ?: c.logoBackup)
        }
    }

    @Test
    fun `sparse key presence stops when all requested entries are found`() {
        val data = List(60_000) { logoFixture(it) }
        var reads = 0
        val counted = object : AbstractList<LiveChannel>() {
            override val size get() = data.size
            override fun get(index: Int): LiveChannel { reads++; return data[index] }
        }
        assertEquals(setOf(data[2].key, data[7].key), existingOverrideKeys(counted, setOf(data[2].key, data[7].key)))
        assertEquals(8, reads)
        reads = 0
        assertEquals(setOf(data[7].key), existingOverrideKeys(counted, setOf(data[7].key, "removed")))
        assertEquals(60_000, reads)
        reads = 0
        assertEquals(emptySet<String>(), existingOverrideKeys(counted, emptySet()))
        assertEquals(0, reads)
    }

    @Test
    fun `exact picks and missing-name carryover match old duplicate and copy rules`() {
        val a = logoFixture(1, "p|shared|a")
        val b = logoFixture(2, "p|shared|b")
        val c = logoFixture(3, "p|other|new").copy(logo = null)
        val d = logoFixture(4, "p||none")
        val spot = com.nuvio.tv.livetv.model.ChannelPlacement.keyFor(a.key, "custom:copy")
        val channels = listOf(a, b, c, d, logoFixture(5, a.key))
        val picks = listOf(
            mapOf(a.key to "new-a"),
            linkedMapOf("p|shared|old" to "carry", "p|shared|older" to "later", b.key to "exact"),
            mapOf("p|other|old" to "carry-other", "p||old" to "no-station", spot to "copy-logo"),
            mapOf(a.key to a.logo!!, spot to "copy-only"), emptyMap()
        )
        for (map in picks) {
            val expected = oldPickedLogos(channels, map)
            val actual = applyPickedChannelLogos(channels, map)
            assertEquals(expected, actual)
            channels.indices.forEach { i ->
                if (expected[i] === channels[i]) assertSame(channels[i], actual[i])
            }
        }
    }

    @Test
    fun `identical transformations retain list and changed transformations preserve order`() {
        val data = List(600) { logoFixture(it) }
        assertSame(data, data.mapChannelChanges { it })
        assertSame(data, applyPickedChannelLogos(data, mapOf(data[44].key to data[44].logo!!)))
        assertSame(data, applyPickedChannelLogos(data, mapOf("removed|unrelated|old" to "irrelevant")))
        for (index in listOf(0, 20, 599)) {
            var calls = 0
            val updated = data.mapChannelChanges { c -> calls++; if (c === data[index]) c.copy(name = "Edited") else c }
            assertEquals(600, calls)
            assertEquals("Edited", updated[index].name)
            data.indices.filter { it != index }.forEach { assertSame(data[it], updated[it]) }
        }
    }

    @Test
    fun `sparse logo microbenchmark preserves the original exact output`() {
        val channels = List(60_000) { logoFixture(it) }
        val indexes = setOf(17, 14_000, 59_999)
        val picked = indexes.associate { channels[it].key to "https://example.test/edited-$it" }
        val expected = oldPickedLogos(channels, picked)
        repeat(4) { assertEquals(expected, oldPickedLogos(channels, picked)); assertEquals(expected, applyPickedChannelLogos(channels, picked)) }
        val old = ArrayList<Long>()
        val fast = ArrayList<Long>()
        val oldAlloc = ArrayList<Long>()
        val fastAlloc = ArrayList<Long>()
        val counter = runCatching {
            val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
            val method = Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
            val read: () -> Long = { method.invoke(bean, Thread.currentThread().id) as Long }
            read().takeIf { it >= 0 }?.let { read }
        }.getOrNull()
        repeat(9) {
            val oldStart = counter?.invoke()
            var start = System.nanoTime()
            val previous = oldPickedLogos(channels, picked)
            old += System.nanoTime() - start
            if (oldStart != null) oldAlloc += counter!!.invoke() - oldStart
            val fastStart = counter?.invoke()
            start = System.nanoTime()
            val current = applyPickedChannelLogos(channels, picked)
            fast += System.nanoTime() - start
            if (fastStart != null) fastAlloc += counter!!.invoke() - fastStart
            assertEquals(expected, previous)
            assertEquals(expected, current)
            for (i in channels.indices) if (i !in indexes) assertSame(channels[i], current[i])
        }
        println("SPARSE_LOGO_MICROBENCH raw_ns=${old.sorted()[4]} fast_ns=${fast.sorted()[4]} count=${channels.size} overrides=${picked.size} raw_alloc=${oldAlloc.sorted().getOrNull(4)} fast_alloc=${fastAlloc.sorted().getOrNull(4)}")
    }
}
