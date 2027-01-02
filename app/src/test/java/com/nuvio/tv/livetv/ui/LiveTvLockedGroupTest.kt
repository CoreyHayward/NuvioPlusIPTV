package com.nuvio.tv.livetv.ui

import com.nuvio.tv.livetv.model.CustomGroup
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.tv.livetv.model.LiveUserState
import com.nuvio.tv.livetv.parental.ParentalControls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTvLockedGroupTest {
    @Test fun `a locked group stays locked when all its channels are hidden`() {
        val channels = listOf("a", "b").map {
            LiveChannel(it, "p", "Playlist", it, null, null, null, "p/kept", "Kept", 1, "https://example.invalid/$it")
        }
        val user = LiveUserState(lockedGroups = setOf("p/kept"), hiddenChannels = channels.map { it.key }.toSet())
        assertEquals(setOf("p/kept"), liveTvChannelVisibility(channels, user, LiveTvSettings(parentalPin = "0000")).lockedIds)
    }

    @Test fun `a group of your own locked for its name keeps a lock when renamed`() {
        val pin = LiveTvSettings(parentalPin = "0000", lockAdultContent = true)
        val user = LiveUserState(customGroups = listOf(CustomGroup("custom:a", "Adults", emptyList()), CustomGroup("custom:b", "News", emptyList())))
        assertTrue(renameNeedsOwnLock("custom:a", "Late Night", pin, user))
        // Still locked for its name, locked by hand already, or never locked.
        assertFalse(renameNeedsOwnLock("custom:a", "Adults 2", pin, user))
        assertFalse(renameNeedsOwnLock("custom:a", "Late Night", pin, user.copy(lockedGroups = setOf("custom:a"))))
        assertFalse(renameNeedsOwnLock("custom:b", "Late Night", pin, user))
        assertFalse(renameNeedsOwnLock("custom:a", "Late Night", pin.copy(lockAdultContent = false), user))
        assertFalse(renameNeedsOwnLock("custom:a", " ", pin, user))
        assertFalse(renameNeedsOwnLock("one::Adults", "Late Night", pin, user))
    }

    @Test fun `a group opened with the PIN still keeps a lock when renamed`() {
        val pin = LiveTvSettings(parentalPin = "0000", lockAdultContent = true)
        val user = LiveUserState(customGroups = listOf(CustomGroup("custom:opened", "Adults", emptyList())))
        try {
            assertTrue(ParentalControls.unlock("custom:opened", "0000", pin))
            assertTrue(renameNeedsOwnLock("custom:opened", "Late Night", pin, user))
        } finally {
            ParentalControls.relockAll()
        }
    }

    @Test fun `unrestricted large catalogue is returned without reading any channel`() {
        val counted = object : AbstractList<LiveChannel>() {
            override val size = 60_000
            override fun get(index: Int): LiveChannel = error("Unexpected scan of an unrestricted catalogue")
        }
        for ((settings, user) in listOf(
            LiveTvSettings() to LiveUserState(),
            LiveTvSettings() to LiveUserState(lockedGroups = setOf("stored-but-pin-disabled")),
            LiveTvSettings(parentalPin = "1234", lockAdultContent = false) to LiveUserState(),
        )) {
            val result = liveTvChannelVisibility(counted, user, settings)
            assertSame(counted, result.notHidden)
            assertSame(counted, result.shown)
            assertSame(counted, result.visible)
            assertTrue(result.lockedIds.isEmpty())
        }
    }

    @Test fun `explicit hides and automatic or manual PIN still filter the catalogue`() {
        val keep = LiveChannel("keep", "p", "Playlist", "News", null, null, null, "news", "News", 1, "https://example.invalid/news")
        val hidden = keep.copy(key = "hidden")
        val hiddenPlaylist = keep.copy(key = "other", sourceId = "other")
        val adult = keep.copy(key = "adult", groupId = "adult", group = "Adults")
        val manual = keep.copy(key = "manual", groupId = "manual", group = "Manual")
        val input = listOf(keep, hidden, hiddenPlaylist, adult, manual)
        val user = LiveUserState(hiddenChannels = setOf(hidden.key), hiddenPlaylists = setOf("other"),
            lockedGroups = setOf("manual"))
        val result = liveTvChannelVisibility(input, user, LiveTvSettings(parentalPin = "1234"))
        assertEquals(listOf(keep, adult, manual), result.notHidden)
        assertEquals(setOf("adult", "manual"), result.lockedIds)
        assertEquals(listOf(keep), result.visible)
        val onlyManual = liveTvChannelVisibility(input, user,
            LiveTvSettings(parentalPin = "1234", lockAdultContent = false))
        assertEquals(setOf("manual"), onlyManual.lockedIds)
        assertEquals(listOf(keep, adult), onlyManual.visible)
    }

}
