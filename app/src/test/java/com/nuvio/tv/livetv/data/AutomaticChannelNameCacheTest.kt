package com.nuvio.tv.livetv.data

import com.nuvio.tv.livetv.model.ChannelNameCleaner
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AutomaticChannelNameCacheTest {
    @get:Rule val folder = TemporaryFolder()
    private val names = listOf(
        "UK: Sky Sports", "ESPN (US)", "ESPN US HD", "US Open", "Italia 1", "France 24",
        "|NL| ESPN", "★ DE ★ Sky", "【FR】 Canal+", "🇬🇧 BBC", "BE: BBC", "in: news",
        "US", "US: US", "UK: Sky Sports", "France 24", "\u0000\t\nemoji \uD83D\uDE00",
    )
    private fun project(file: File, values: List<String>, version: String = "1", keep: Boolean = true,
                        commit: Boolean = true): Triple<List<String>, Int, Int> =
        AutomaticChannelNameCache(file, version, { keep }).use { cache ->
            val result = values.map { cache.clean(it, ChannelNameCleaner::clean) }
            if (commit) cache.finish()
            Triple(result, cache.hits, cache.misses)
        }

    @Test fun coldAndWarmExactWithNoRewrite() {
        val f = File(folder.root, "names")
        val expected = names.map(ChannelNameCleaner::clean)
        assertEquals(Triple(expected, 0, names.size), project(f, names))
        val original = f.readBytes()
        f.setLastModified(10_000L)
        val modified = f.lastModified()
        assertEquals(Triple(expected, names.size, 0), project(f, names))
        assertArrayEquals(original, f.readBytes())
        assertEquals(modified, f.lastModified())
        assertFalse(File(folder.root, "names.tmp").exists())
    }

    @Test fun changedAndReorderedInputsNeverReuseWrongResult() {
        val f = File(folder.root, "names")
        project(f, names)
        val changed = names.take(4) + listOf("PT: changed", "US Open") + names.drop(6).reversed()
        assertEquals(Triple(changed.map(ChannelNameCleaner::clean), 4, changed.size - 4), project(f, changed))
        assertEquals(Triple(changed.map(ChannelNameCleaner::clean), changed.size, 0), project(f, changed))
        // Simulates adding/removing a user override or manual cleaner term before automatic cleanup.
        val other = changed.drop(1) + "UK: New"
        assertEquals(other.map(ChannelNameCleaner::clean), project(f, other).first)
    }

    @Test fun versionAndCorruptionOnlyCauseMisses() {
        val f = File(folder.root, "names")
        project(f, names)
        val expected = names.map(ChannelNameCleaner::clean)
        assertEquals(Triple(expected, 0, names.size), project(f, names, "2"))
        f.writeBytes(f.readBytes().copyOf(24))
        assertEquals(expected, project(f, names, "2").first)
        assertEquals(Triple(expected, names.size, 0), project(f, names, "2"))
    }

    @Test fun interruptedAndCompactProjectionNeverPublishPartialFile() {
        val f = File(folder.root, "names")
        project(f, names)
        val original = f.readBytes()
        val changed = names.reversed()
        assertEquals(changed.map(ChannelNameCleaner::clean), project(f, changed, commit = false).first)
        assertArrayEquals(original, f.readBytes())
        assertEquals(changed.map(ChannelNameCleaner::clean), project(f, changed, keep = false).first)
        assertArrayEquals(original, f.readBytes())
    }

    @Test fun oversizedInputDoesNotBreakCleaning() {
        val f = File(folder.root, "names")
        val long = "UK: " + "A".repeat(30_000)
        val sample = listOf("UK: hello", long, "US Open")
        // Exercise storage limits without timing a pathological 30k-character regex input.
        val computed = sample.map { it.removePrefix("UK: ") }
        val actual = AutomaticChannelNameCache(f, "1").use { cache ->
            sample.map { cache.clean(it) { n -> n.removePrefix("UK: ") } }.also { cache.finish() }
        }
        assertEquals(computed, actual)
        assertFalse(f.exists())
        assertFalse(File(folder.root, "names.tmp").exists())
    }

    @Test fun cacheStorageFailureFallsBackToCleaner() {
        val parent = folder.newFile("not-a-directory")
        val f = File(parent, "names")
        assertEquals(names.map(ChannelNameCleaner::clean), project(f, names).first)
    }
}
