package com.nuvio.tv.livetv.data

import com.nuvio.tv.livetv.model.ChannelSort
import com.nuvio.tv.livetv.model.LiveChannel
import java.util.RandomAccess

/**
 * Experiment: immutable List compatibility for callers that still require a channel list.
 * Retain primitive offsets rather than full record objects. New UI paths use explicit metadata
 * lookups and prepare their first window off-thread. A synchronous miss is still a compatibility
 * fallback, not a claim that every legacy consumption of this List is cheap.
 *
 * Only key/name/number/group-preserving overlays may use [mapLogos]; changing any other
 * property affecting membership or sort must take the existing materialized projection.
 */
internal class IndexedCatalogueRows private constructor(
    val catalogue: IndexedSavedCatalogue,
    private val offsets: LongArray,
    private val group: String?,
    private val sort: ChannelSort,
    private val isSearch: Boolean,
    private val transform: (LiveChannel) -> LiveChannel,
) : AbstractList<LiveChannel>(), RandomAccess {
    override val size: Int get() = offsets.size
    private data class Window(val start:Int,val rows:List<LiveChannel>)
    @Volatile private var window: Window? = null

    override fun get(index: Int): LiveChannel {
        if(index !in indices) throw IndexOutOfBoundsException("$index of $size")
        window?.let { if(index-it.start in it.rows.indices) return it.rows[index-it.start] }
        return synchronized(this) {
            window?.let { if(index-it.start in it.rows.indices) return@synchronized it.rows[index-it.start] }
            val start=(index/WINDOW)*WINDOW
            val next=Window(start,catalogue.decodeWindow(offsets,start,minOf(start+WINDOW,size)).map(transform))
            window=next
            next.rows[index-start]
        }
    }

    // StateFlow and Compose compare immutable views frequently. Comparing identical
    // metadata and projection instances must not decode every channel on the UI thread.
    // Different projections and ordinary Lists retain full structural equality semantics.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other is IndexedCatalogueRows && catalogue === other.catalogue) {
            if (size != other.size) return false
            if (transform === other.transform && offsets.contentEquals(other.offsets)) return true
            // The projection cannot alter keys. For a unique catalogue, differing positions
            // imply differing record keys even if logo overlays happen to match.
            if (catalogue.hasUniqueKeys() && !offsets.contentEquals(other.offsets)) return false
        }
        return super.equals(other)
    }

    override fun hashCode(): Int = super.hashCode()

    fun namedCandidates(matches: (String) -> Boolean): List<LiveChannel> =
        if (isFullCatalogue) catalogue.namedCandidates(sort, matches).map(transform)
        else filter { matches(it.name) }

    fun forEachName(visit: (String, String, String) -> Unit) {
        if (isFullCatalogue) catalogue.forEachName(sort, visit)
        else forEach { visit(it.key, it.name, it.group) }
    }

    /** The entire displayed view still has its exact size; only nearby rows are decoded. */
    fun prime(index:Int=0) { if(index in indices) get(index) }

    val isFullCatalogue: Boolean get() = group==null && !isSearch && size==catalogue.size

    fun indexOfKey(key:String?,last:Boolean=false):Int {
        if(key==null) return -1
        val at=catalogue.offsetForKey(key,last) ?: return -1
        // An ambiguous duplicate can have another occurrence in this selected subset. The
        // indexed Guide path rejects duplicates; the compatibility adapter only handles full raw lists.
        val i=if(last) offsets.lastIndexOf(at) else offsets.indexOf(at)
        return if(i>=0 || catalogue.hasUniqueKeys()) i else if(last) indexOfLast { it.key==key } else indexOfFirst { it.key==key }
    }

    fun lookup(key:String,last:Boolean=false):LiveChannel? = getOrNull(indexOfKey(key,last))

    fun groupRows(id:String?,order:ChannelSort):IndexedCatalogueRows {
        check(isFullCatalogue)
        if(id==null && sort==order) return this
        return IndexedCatalogueRows(catalogue,catalogue.offsets(id,order),id,order,false,transform)
    }

    fun searchRows(query:String,order:ChannelSort,showKeys:Set<String>):IndexedCatalogueRows {
        check(isFullCatalogue)
        return IndexedCatalogueRows(catalogue,catalogue.searchOffsets(query,order,showKeys),null,order,true,transform)
    }

    fun metadataKeys():List<String> = if(isFullCatalogue) catalogue.orderedKeys(sort) else map { it.key }

    fun mapLogos(next:(LiveChannel)->LiveChannel):IndexedCatalogueRows =
        IndexedCatalogueRows(catalogue,offsets,group,sort,isSearch) { next(transform(it)) }

    companion object {
        private const val WINDOW=32
        fun raw(catalogue:IndexedSavedCatalogue):IndexedCatalogueRows = IndexedCatalogueRows(
            catalogue,catalogue.offsets(null,ChannelSort.PLAYLIST),null,ChannelSort.PLAYLIST,false,{it})
    }
}

/** Remote navigation often knows the key already. Avoid decoding the whole directory to find it. */
internal fun List<LiveChannel>.channelIndex(key:String?):Int =
    if(this is IndexedCatalogueRows) indexOfKey(key) else indexOfFirst { it.key==key }

internal fun List<LiveChannel>.channelByKey(key:String,last:Boolean=false):LiveChannel? =
    if(this is IndexedCatalogueRows) lookup(key,last)
    else if(last) lastOrNull { it.key==key } else firstOrNull { it.key==key }

internal fun List<LiveChannel>.channelKeys():List<String> = if(this is IndexedCatalogueRows) metadataKeys() else map { it.key }
