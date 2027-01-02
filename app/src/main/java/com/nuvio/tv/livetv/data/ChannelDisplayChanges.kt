package com.nuvio.tv.livetv.data

import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.PlaylistSource
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.tv.livetv.model.LiveUserState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Apply only to Live TV presentation and backup indexes. Sports and the EPG need the full list. */
internal fun Flow<List<LiveChannel>>.forLiveTv(playlists: Flow<List<PlaylistSource>>): Flow<List<LiveChannel>> =
    combine(
        this,
        playlists.map { list -> list.filter { it.sportsOnly }.mapTo(mutableSetOf()) { it.id } }
            .distinctUntilChanged()
    ) { channels, sportsOnly ->
        if (sportsOnly.isEmpty()) channels else channels.filterNot { it.sourceId in sportsOnly }
    }

/** Keep in step with the saved overrides read by LiveTvChannelStore's channel transform. */
internal fun Flow<LiveUserState>.displayChannelUserChanges(): Flow<LiveUserState> =
    distinctUntilChanged { a, b ->
        a.channelNames == b.channelNames && a.channelNumbers == b.channelNumbers &&
            a.groupNames == b.groupNames && a.channelLogos == b.channelLogos
    }

/** Other settings are consumed separately by the guide and player. */
internal fun Flow<LiveTvSettings>.displayChannelSettingsChanges(): Flow<LiveTvSettings> =
    distinctUntilChanged { a, b -> a.nameRemovals == b.nameRemovals && a.cleanGroupNames == b.cleanGroupNames &&
            a.cleanChannelNames == b.cleanChannelNames }

/**
 * Keep only the most recent immutable name projection. The combined display flow also
 * wakes up for EPG logos, a playlist's logo preference and a picked logo; none changes
 * names or numbers. Keep those updates atomic with their current naming inputs rather
 * than splitting them into independently emitted profile states.
 *
 * On a compact playback trim the caller clears this cache and declines retention.
 * Expensive transformations never hold the monitor.
 */
internal class ChannelNameProjectionCache {
    private data class Inputs(
        val names: Map<String, String>,
        val numbers: Map<String, Int>,
        val groups: Map<String, String>,
        val terms: String,
        val cleanGroups: Boolean,
        val automatic: Boolean,
    )
    private data class Snapshot(
        val channels: List<LiveChannel>, val inputs: Inputs, val result: List<LiveChannel>,
    )
    private var cached: Snapshot? = null

    fun clear() = synchronized(this) { cached = null }

    fun resolve(
        channels: List<LiveChannel>, user: LiveUserState, settings: LiveTvSettings,
        retain: () -> Boolean, transform: () -> List<LiveChannel>,
    ): List<LiveChannel> {
        val inputs = Inputs(user.channelNames, user.channelNumbers, user.groupNames,
            settings.nameRemovals, settings.cleanGroupNames, settings.cleanChannelNames)
        synchronized(this) {
            if (!retain()) cached = null
            else cached?.let { if (it.channels === channels && it.inputs == inputs) return it.result }
        }
        val result = transform()
        synchronized(this) {
            if (retain()) cached = Snapshot(channels, inputs, result)
            else cached = null
        }
        return result
    }
}
