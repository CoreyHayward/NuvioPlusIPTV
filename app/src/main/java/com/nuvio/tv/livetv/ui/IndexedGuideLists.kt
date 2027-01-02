package com.nuvio.tv.livetv.ui

import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.core.util.withAppLocale
import com.nuvio.tv.livetv.data.IndexedCatalogueRows
import com.nuvio.tv.livetv.model.ChannelGroup
import com.nuvio.tv.livetv.model.ChannelPlacement
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.LiveUserState
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.tv.livetv.model.PlaylistGroupOrder

/**
 * First end-to-end indexed Guide experiment. Deliberately conservative eligibility:
 * hidden/locked/custom/duplicate/ordered/sequential/filtered cases continue to use the
 * existing policy, never an approximate subset or unfiltered result. Logo-only mapping
 * preserves the metadata used for counts and sorting. Expand only with parity tests.
 */
internal fun prepareIndexedGuideLists(
    channels: List<LiveChannel>, user: LiveUserState, s: LiveTvSettings,
    stations: GuideStations?, context: Context?, placementSources: List<LiveChannel>,
    placementCoverage: Map<String,Boolean>,
): GuideLists? {
    val raw = channels as? IndexedCatalogueRows ?: return null
    if (!raw.isFullCatalogue || placementSources !== channels || placementCoverage.isNotEmpty() ||
        stations != null || s.groupDuplicateChannels || s.parentalPin.isNotEmpty() ||
        user.hiddenChannels.isNotEmpty() || user.hiddenGroups.isNotEmpty() || user.hiddenPlaylists.isNotEmpty() ||
        user.lockedGroups.isNotEmpty() || user.customGroups.isNotEmpty() || user.channelCopies.isNotEmpty() ||
        user.channelOrder.isNotEmpty() || user.groupOrder.isNotEmpty() || user.favoriteGroups.isNotEmpty() ||
        s.sequentialNumbers || s.groupSort !in setOf("custom","playlist","name") ||
        user.favorites.any(ChannelPlacement::isPlacement) || user.recent.any(ChannelPlacement::isPlacement) ||
        !raw.catalogue.hasUniqueKeys()) return null

    val localized=context?.withAppLocale()
    fun title(res:Int,fallback:String)=localized?.getString(res) ?: fallback
    val favorites=user.favorites.mapNotNull { raw.lookup(it,last=true) }
    val recent=user.recent.mapNotNull { raw.lookup(it,last=true) }
    val all=raw.groupRows(null,s.channelSort).also { it.prime() }
    val groups=mutableListOf<ChannelGroup>()
    groups += ChannelGroup(ChannelGroup.SEARCH,title(R.string.nav_search,"Search"),0,special=true)
    if(s.showFavoritesGroup) groups += ChannelGroup(ChannelGroup.FAVORITES,title(R.string.home_rows_pick_favorites,"Favorites"),favorites.size,special=true)
    if(s.showRecentGroup) groups += ChannelGroup(ChannelGroup.RECENT,title(R.string.home_rows_pick_recent,"Recently watched"),recent.size,special=true)
    if(s.showAllChannelsGroup) groups += ChannelGroup(ChannelGroup.ALL,title(R.string.iptv_settings_all_channels,"All channels"),all.size,special=true)
    val summary=raw.catalogue.groups()
    val playlistIndex=LinkedHashMap<String,Int>()
    summary.forEach { g -> playlistIndex.getOrPut(g.sourceId){playlistIndex.size} }
    val providerRanks=PlaylistGroupOrder.ranks
    val providerOrder=if(providerRanks.isEmpty()) summary else summary.sortedWith(
        compareBy({playlistIndex[it.sourceId] ?: Int.MAX_VALUE},{providerRanks[it.id] ?: Int.MAX_VALUE})
    )
    val regular=providerOrder.map { ChannelGroup(it.id,it.title,it.count,sourceId=it.sourceId) }
    val ordered=if(s.groupSort=="name") regular.sortedWith(compareBy<ChannelGroup>(
        {g -> if(s.groupPlaylistHeadings) g.sourceId?.let { playlistIndex[it] } ?: Int.MAX_VALUE else 0},
        {g -> g.title.lowercase()})) else regular
    groups += ordered
    val default=when {
        s.showAllChannelsGroup -> ChannelGroup.ALL
        ordered.isNotEmpty() -> ordered.first().id
        s.showFavoritesGroup -> ChannelGroup.FAVORITES
        else -> ChannelGroup.ALL
    }
    val orderable=ordered.map { it.id }
    return GuideLists { groupIdRaw, query, hasSrc, exactGroup, showKeys ->
        val groupId=when {
            exactGroup -> groupIdRaw ?: ""
            groupIdRaw==ChannelGroup.SEARCH && query.isBlank() -> default
            else -> groupIdRaw?.takeIf { id -> groups.any { it.id==id } } ?: default
        }
        val rows:List<LiveChannel> = when {
            groupId==ChannelGroup.ALL && s.showAllChannelsGroup -> all
            groupId==ChannelGroup.FAVORITES -> if(groupId in user.ownOrderLists) favorites else sortLiveTvChannels(favorites,s.channelSort)
            groupId==ChannelGroup.RECENT -> recent
            groupId==ChannelGroup.SEARCH -> raw.searchRows(query,s.channelSort,showKeys).also { it.prime() }
            ordered.any { it.id==groupId } -> raw.groupRows(groupId,s.channelSort).also { it.prime() }
            else -> emptyList()
        }
        LiveTvUiState(groups=groups,selectedGroupId=groupId,channels=rows,allVisibleChannels=all,
            hasSources=hasSrc,searchQuery=query,orderableGroupIds=orderable,defaultGroupId=default)
    }
}
