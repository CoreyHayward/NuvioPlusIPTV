package com.nuvio.tv.livetv.ui

import com.nuvio.tv.livetv.model.ChannelSort
import com.nuvio.tv.livetv.model.LiveTvSettings
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class GuideListSettingsChangesTest {
    @Test fun `rendering playback and unrelated synced settings do not rebuild the guide lists`() = runBlocking {
        val initial = LiveTvSettings()
        val changes = listOf(
            initial,
            initial.copy(showChannelNames = false),
            initial.copy(guideRows = 7, showProgramTimes = true),
            initial.copy(showChannelLogos = false, modernMotion = "off"),
            initial.copy(use24HourClock = true, showEpisodeNumbers = false),
            initial.copy(showPreview = false, infoBannerSeconds = 10),
            initial.copy(nameRemovals = "HD", cleanChannelNames = true),
            initial.copy(guideFilterLanguage = "en", guideFilterIncludeUnknown = false),
            initial.copy(playlistRefreshHours = 6, epgRefreshHours = 2),
            initial.copy(onDemandEnabled = false, calendarInMenu = true)
        ).asFlow().guideListSettingsChanges().toList()
        assertEquals(1, changes.size)
        assertSame(initial, changes.single())
        // Name and filter changes arrive separately via displayChannels and guideFilteredChannels.
    }

    @Test fun `every setting influencing group visibility ordering PIN or grouping is delivered`() = runBlocking {
        val initial = LiveTvSettings()
        val relevant = listOf(
            initial.copy(channelSort = ChannelSort.NAME),
            initial.copy(showFavoritesGroup = false),
            initial.copy(showRecentGroup = false),
            initial.copy(showAllChannelsGroup = false),
            initial.copy(groupSort = "name"),
            initial.copy(groupPlaylistHeadings = false),
            initial.copy(sequentialNumbers = true),
            initial.copy(parentalPin = "1234"),
            initial.copy(lockAdultContent = false),
            initial.copy(groupDuplicateChannels = true),
            initial.copy(backupGroupBy = "GROUP"),
            initial.copy(backupSourceOrder = "p2\np1"),
            initial.copy(backupQualityOrder = "FHD"),
            initial.copy(backupGroupOrder = "g2\ng1")
        )
        for (changed in relevant) {
            val result = listOf(initial, changed, changed.copy(infoBannerSeconds = 9), initial)
                .asFlow().guideListSettingsChanges().toList()
            assertEquals(listOf(initial, changed, initial), result)
        }
    }
}
