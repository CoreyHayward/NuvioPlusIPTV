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

/** Only saved override keys need presence checks; do not retain every feed key. */
internal fun existingOverrideKeys(channels: List<LiveChannel>, wanted: Set<String>): Set<String> {
    if (wanted.isEmpty()) return emptySet()
    val remaining = wanted.toHashSet()
    val found = HashSet<String>()
    for (channel in channels) {
        if (remaining.remove(channel.key)) {
            found += channel.key
            if (remaining.isEmpty()) break
        }
    }
    return found
}

/** Transform exactly once per item, retaining the published list if no item changed. */
internal inline fun List<LiveChannel>.mapChannelChanges(transform: (LiveChannel) -> LiveChannel): List<LiveChannel> {
    var result: ArrayList<LiveChannel>? = null
    for ((index, channel) in withIndex()) {
        val updated = transform(channel)
        if (result == null && updated !== channel) {
            val prefix = ArrayList<LiveChannel>(size)
            val preceding = iterator()
            repeat(index) { prefix.add(preceding.next()) }
            result = prefix
        }
        result?.add(updated)
    }
    return result ?: this
}

/** "playlist|tvg-id" from a channel key, or null when the channel has no tvg-id. */
internal fun stableChannelId(key: String): String? {
    val parts = key.split('|', limit = 3)
    if (parts.size < 3 || parts[1].isBlank()) return null
    return parts[0] + "|" + parts[1]
}

internal fun <T> stableChannelIndex(byKey: Map<String, T>): Map<String, T> {
    val out = HashMap<String, T>()
    byKey.forEach { (k, v) -> stableChannelId(k)?.let { out.putIfAbsent(it, v) } }
    return out
}

/** Picked logos take precedence; missing original keys alone can carry over by station id. */
internal fun applyPickedChannelLogos(channels: List<LiveChannel>, picked: Map<String, String>): List<LiveChannel> {
    if (picked.isEmpty()) return channels
    val current = existingOverrideKeys(channels, picked.keys)
    val byId = stableChannelIndex(picked.filterKeys {
        it !in current && !com.nuvio.tv.livetv.model.ChannelPlacement.isPlacement(it)
    })
    return channels.mapChannelChanges { c ->
        // In the usual exact-key case there is no fallback index. Don't split every
        // channel key or allocate a temporary 60k-entry key set just to edit a logo.
        val logo = picked[c.key] ?: if (byId.isEmpty()) null else stableChannelId(c.key)?.let { byId[it] }
        if (logo == null || logo == c.logo) c
        else c.copy(logo = logo, logoBackup = c.logo?.takeIf { it.isNotBlank() } ?: c.logoBackup)
    }
}
