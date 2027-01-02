package com.nuvio.tv.livetv.perf

import android.os.Debug
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.tv.livetv.data.IndexedSavedCatalogue
import com.nuvio.tv.livetv.data.IndexedCatalogueRows
import com.nuvio.tv.livetv.data.guideChannelSignature
import com.nuvio.tv.livetv.model.ChannelGroup
import com.nuvio.tv.livetv.model.LiveUserState
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.tv.livetv.ui.prepareGuideLists
import com.nuvio.tv.livetv.ui.prepareIndexedGuideLists
import com.nuvio.tv.livetv.data.SavedRecords
import com.nuvio.tv.livetv.data.SavedChannelIndex
import com.nuvio.tv.livetv.data.CHANNELS_CACHE_VERSION
import com.nuvio.tv.livetv.data.writeSavedChannel
import com.nuvio.tv.livetv.model.CatchupInfo
import com.nuvio.tv.livetv.model.ChannelSort
import com.nuvio.tv.livetv.model.DrmInfo
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.ui.sortLiveTvChannels
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Independent storage benchmark, using exactly the real repository's serialized lineup.
 * Baseline/candidate are fresh processes; no UI or claim of frame timing. No app account.
 * The baseline loads records as the production repository does; the indexed arm builds
 * only an index (one-time setup), then reopens it and resolves bounded pages.
 */
@RunWith(AndroidJUnit4::class)
class DiskCataloguePerformanceTest {
    private val i get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = i.targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val cache get() = File(context.filesDir, "livetv/channels_cache3.bin")
    private val directory get() = File(context.filesDir, "disk-catalogue-experiment")
    private val label get() = requireNotNull(args.getString("guidePerfLabel"))
    private val expected get() = requireNotNull(args.getString("guidePerfChannels")).toInt()
    private val groupSize get() = requireNotNull(args.getString("guidePerfGroupSize")).toInt()
    private fun now() = SystemClock.elapsedRealtimeNanos()
    private fun ms(start: Long) = (now() - start) / 1_000_000.0
    private fun heap() = Runtime.getRuntime().let { (it.totalMemory()-it.freeMemory()) / 1024 }
    private fun memory() = JSONObject().put("heapKiB",heap()).put("pssKiB",Debug.getPss())
    private fun settled(): JSONObject {
        repeat(2) { Runtime.getRuntime().gc(); Thread.sleep(300) }
        return memory()
    }
    private fun report(data: JSONObject) {
        require(label.matches(Regex("[a-z0-9-]{1,32}")))
        File(requireNotNull(context.getExternalFilesDir(null)), "guide-perf-$label.json").writeText(data.toString(2))
    }
    private fun requireFixture() {
        require(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.FINGERPRINT.contains("emulator") ||
            android.os.Build.MODEL.contains("sdk",ignoreCase=true))
        require(cache.isFile && expected >= 600 && groupSize >= 40)
    }
    private class Peaks : AutoCloseable {
        val maxHeap = AtomicLong()
        val maxPss = AtomicLong()
        val t = Thread({
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val heap = Runtime.getRuntime().let { (it.totalMemory()-it.freeMemory()) / 1024 }
                    maxHeap.accumulateAndGet(heap) { a,b -> maxOf(a,b) }
                    maxPss.accumulateAndGet(Debug.getPss()) { a,b -> maxOf(a,b) }
                    Thread.sleep(500)
                }
            } catch (_: InterruptedException) { }
        }, "catalogue-peak-sampler").apply { isDaemon=true; start() }
        fun json() = JSONObject().put("peakSampledHeapKiB",maxHeap.get()).put("peakSampledPssKiB",maxPss.get())
        override fun close() { t.interrupt(); t.join(5000) }
    }

    @Test fun parityAndInvalidation() {
        val dir = File(context.cacheDir,"catalogue-test").apply { deleteRecursively(); mkdirs() }
        val file = File(dir,"lineup.bin")
        val indexes = File(dir,"indexes")
        fun row(n:Int, name:String, group:String = "g") = LiveChannel(
            key="playlist|$n|$name", sourceId="playlist",sourceName="Source",name=name,tvgId="id$n",
            tvgName="Guide $n",logo="https://example.invalid/logo",groupId=group,group="Group $group",
            number=n,url="https://example.invalid/stream/$n",headers=mapOf("User-Agent" to "fixture"),
            catchup=CatchupInfo("shift",null,2,.5),drm=DrmInfo("clearkey","fixture-license",mapOf("X-Test" to "fixture"),"mpd"),
            tvgShiftMinutes=30,autoNumber=true,guideLanguage="en")
        val one=row(2,"UK: Channel 2")
        val duplicate=one.copy(url="https://example.invalid/alternate")
        val rows=listOf(row(10,"HD Channel 10"),one,row(4,"İstanbul", "h"),row(3,"Ⓒhannel 03"),
            duplicate,row(1,"Sky One","h"),row(7,"CHANNÉL 7"),row(8,"iSTANBUL"),row(11,"ſky King"),row(12,"100% [HD]_test"),row(13,"Sky King"),row(14,"ESPN+ 1 - Team Alpha vs Team Beta (2027-01-02T12:00:00Z)"),row(15,"PPV 22 - Team Gamma vs Team Delta"),row(16,"Live | Team Alpha vs Team Beta | Sat 2 Jan 12:30pm GMT | ESPN+ PPV 10"))
        fun save(target:File,list:List<LiveChannel>) {
            val table=list.flatMap { listOf(it.sourceId,it.sourceName,it.groupId,it.group) + it.headers.keys +
                listOfNotNull(it.catchup?.type,it.drm?.scheme) }.distinct().withIndex().associate { it.value to it.index }
            DataOutputStream(target.outputStream().buffered()).use { out ->
                out.writeUTF("$CHANNELS_CACHE_VERSION|fixture"); out.writeInt(0)
                out.writeInt(table.size); table.keys.forEach(out::writeUTF); out.writeInt(list.size)
                val idx=SavedChannelIndex.Builder()
                list.forEach { idx.record(table.getValue(it.groupId),out.size()); writeSavedChannel(out,it,table) }
                idx.write(out)
            }
        }
        save(file,rows)
        assertNull(IndexedSavedCatalogue.open(file,indexes,"stale fingerprint"))
        val cat=checkNotNull(IndexedSavedCatalogue.open(file,indexes,"$CHANNELS_CACHE_VERSION|fixture"))
        cat.use {
            assertEquals(rows.size,it.size)
            assertEquals(rows.groupBy { it.groupId }.map { (id,g) -> IndexedSavedCatalogue.Group(id,g.first().group,g.first().sourceId,g.size) },it.groups())
            assertEquals(one,it.find(one.key))
            assertEquals(duplicate,it.find(one.key,last=true))
            assertEquals(one,it.findNumber(2))
            assertEquals(listOf(duplicate,rows[0],duplicate),it.findKeys(listOf(one.key,rows[0].key,"missing",one.key),last=true))
            for (sort in ChannelSort.entries) {
                for (group in listOf(null,"g","h","missing")) {
                    val wanted=sortLiveTvChannels(rows.filter { group==null || it.groupId==group },sort)
                    for (offset in 0..rows.size+1) {
                        val page=it.page(group,sort,offset,2)
                        assertEquals(wanted.size,page.total); assertEquals(wanted.drop(offset).take(2),page.rows)
                    }
                }
                val shows=setOf(rows[0].key, rows[5].key, rows[6].key)
                for (q in listOf("channel","ISTANBUL","İSTANBUL","sky","king","King","2","02","%","_","[HD]","nothing","")) {
                    val matches=rows.filter { it.name.contains(q,ignoreCase=true)||it.number.toString()==q }
                    val named=matches.mapTo(HashSet()){it.key}
                    val wanted=if(q.isBlank()) emptyList() else sortLiveTvChannels(matches,sort)+
                        sortLiveTvChannels(rows.filter { it.key !in named && it.key in shows },sort)
                    val offsets=it.searchOffsets(q,sort,shows)
                    assertEquals(wanted,it.decodeWindow(offsets,0,offsets.size))
                    for(offset in 0..rows.size+1) {
                        val page=it.search(q,sort,offset,2,shows)
                        assertEquals(wanted.size,page.total); assertEquals(wanted.drop(offset).take(2),page.rows)
                    }
                }
            }
            // A published generation remains immutable even after atomic replacement.
            val next=File(dir,"next.bin")
            save(next,listOf(row(20,"New Channel")))
            check(next.renameTo(file))
            IndexedSavedCatalogue.open(file,indexes)!!.use { fresh ->
                assertNotEquals(it.generation,fresh.generation); assertEquals(1,fresh.size); assertNull(fresh.find(one.key))
                assertEquals(rows,it.page(null,ChannelSort.PLAYLIST,0,20).rows)
            }
        }
        // Actual indexed Guide selection parity on a unique lineup, not just DB query results.
        val unique=rows.distinctBy { it.key }
        save(file,unique)
        checkNotNull(IndexedSavedCatalogue.open(file,indexes)).use { indexed ->
            val raw=IndexedCatalogueRows.raw(indexed)
            assertEquals(guideChannelSignature(unique),indexed.guideSignature)
            assertEquals(unique.groupBy { it.sourceId }.mapValues { (_,v)->guideChannelSignature(v) },indexed.sourceSignatures())
            assertEquals(unique,raw.toList())
            assertEquals(unique.map { it.key },raw.metadataKeys())
            for(sort in ChannelSort.entries) {
                val expected=sortLiveTvChannels(unique,sort)
                val a=raw.groupRows(null,sort); val b=raw.groupRows(null,sort)
                assertEquals(expected,a.toList())
                assertEquals(a,b); assertEquals(expected.hashCode(),a.hashCode())
                assertEquals(expected.filter { it.name.contains("Sky",true) },a.namedCandidates { it.contains("Sky",true) })
                val names=mutableListOf<Triple<String,String,String>>()
                a.forEachName { key,name,group -> names+=Triple(key,name,group) }
                assertEquals(expected.map { Triple(it.key,it.name,it.group) },names)
                assertEquals(com.nuvio.tv.livetv.ui.GuideEventChannels(expected).slots,
                    com.nuvio.tv.livetv.ui.GuideEventChannels(a).slots)
                assertEquals(com.nuvio.tv.livetv.ui.GuideEventChannels(expected).eventNames(),
                    com.nuvio.tv.livetv.ui.GuideEventChannels(a).eventNames())
            }
            val logo=raw.mapLogos { ch -> ch.copy(logo="https://example.invalid/edited") }
            assertNotEquals(raw,logo)
            assertEquals(unique.map { it.copy(logo="https://example.invalid/edited") },logo)
            assertNotEquals(raw,raw.groupRows(null,ChannelSort.NUMBER))
            val hidden = com.nuvio.tv.livetv.data.HiddenEverywhere(listOf(
                com.nuvio.tv.livetv.data.HiddenView(setOf(unique[0].key),setOf("h")),
                com.nuvio.tv.livetv.data.HiddenView(setOf(unique[0].key),emptySet())))
            assertTrue(hidden.mayHideAny)
            assertEquals(unique.filter { hidden.hides(it.key,it.groupId) }.map { it.key }.toSet(),indexed.hiddenKeys(hidden::hides))
            val notHidden = com.nuvio.tv.livetv.data.HiddenEverywhere(listOf(
                com.nuvio.tv.livetv.data.HiddenView(emptySet(),emptySet()),
                com.nuvio.tv.livetv.data.HiddenView(setOf(unique[0].key),setOf("h"))))
            assertFalse(notHidden.mayHideAny)
            assertTrue(indexed.hiddenKeys(notHidden::hides).isEmpty())
            val user=LiveUserState(favorites=listOf(unique[3].key,unique[0].key),recent=listOf(unique[2].key,unique[1].key))
            for(sort in ChannelSort.entries) for(groupSort in listOf("custom","playlist","name")) for(showAll in listOf(true,false)) {
                val settings=LiveTvSettings(channelSort=sort,groupSort=groupSort,showAllChannelsGroup=showAll,groupDuplicateChannels=false)
                val legacy=prepareGuideLists(unique,user,settings)
                val fast=checkNotNull(prepareIndexedGuideLists(raw,user,settings,null,null,raw,emptyMap()))
                for(id in listOf(null,ChannelGroup.ALL,ChannelGroup.FAVORITES,ChannelGroup.RECENT,ChannelGroup.SEARCH,"g","h","missing")) {
                    val query=if(id==ChannelGroup.SEARCH) "channel" else ""
                    val showKeys=setOf(unique[2].key)
                    val a=legacy.select(id,query,true,false,showKeys)
                    val b=fast.select(id,query,true,false,showKeys)
                    assertEquals(a.groups,b.groups)
                    assertEquals(a.selectedGroupId,b.selectedGroupId)
                    assertEquals(a.channels,b.channels.toList())
                    assertEquals(a.allVisibleChannels,b.allVisibleChannels.toList())
                    assertEquals(a.defaultGroupId,b.defaultGroupId)
                    assertEquals(a.orderableGroupIds,b.orderableGroupIds)
                }
            }
            val settings=LiveTvSettings(groupDuplicateChannels=false)
            // Unsupported settings must take the existing access/visibility policy.
            assertNull(prepareIndexedGuideLists(raw,user.copy(hiddenChannels=setOf(unique[0].key)),settings,null,null,raw,emptyMap()))
            assertNull(prepareIndexedGuideLists(raw,user,settings.copy(parentalPin="1234"),null,null,raw,emptyMap()))
            assertNull(prepareIndexedGuideLists(raw,user,settings.copy(sequentialNumbers=true),null,null,raw,emptyMap()))
            assertNull(prepareIndexedGuideLists(raw,user.copy(hiddenPlaylists=setOf("playlist")),settings,null,null,raw,emptyMap()))
            assertNull(prepareIndexedGuideLists(raw,user.copy(groupOrder=listOf("h","g")),settings,null,null,raw,emptyMap()))
            assertNull(prepareIndexedGuideLists(raw,user,settings,null,null,raw,mapOf("spot" to true)))
            for ((fallbackUser,fallbackSettings) in listOf(
                user.copy(hiddenChannels=setOf(unique[0].key)) to settings,
                user.copy(hiddenGroups=setOf("h")) to settings,
                user.copy(lockedGroups=setOf("h")) to settings.copy(parentalPin="1234"),
                user.copy(channelOrder=mapOf("g" to listOf(unique[3].key,unique[0].key))) to settings.copy(channelSort=ChannelSort.PLAYLIST),
                user.copy(groupOrder=listOf("h","g")) to settings
            )) {
                val eager=prepareGuideLists(unique,fallbackUser,fallbackSettings)
                val fallback=prepareGuideLists(raw,fallbackUser,fallbackSettings)
                for(group in listOf(ChannelGroup.ALL,ChannelGroup.FAVORITES,"g","h",ChannelGroup.SEARCH)) {
                    val q=if(group==ChannelGroup.SEARCH) "channel" else ""
                    val a=eager.select(group,q,true,false,emptySet())
                    val b=fallback.select(group,q,true,false,emptySet())
                    assertEquals(a.groups,b.groups)
                    assertEquals(a.channels,b.channels.toList())
                    assertEquals(a.allVisibleChannels,b.allVisibleChannels.toList())
                }
            }
            assertEquals(unique.size,raw.size)
        }
        // Old file without a complete trailer is a cache miss, not an exception.
        file.writeBytes(byteArrayOf(0,1,2)); assertNull(IndexedSavedCatalogue.open(file,indexes))
        dir.deleteRecursively()
    }

    @Test fun buildIndex() {
        requireFixture()
        directory.deleteRecursively()
        val before=settled()
        val start=now()
        Peaks().use { peaks ->
            checkNotNull(IndexedSavedCatalogue.open(cache,directory)).use {
                assertEquals(expected,it.size)
                report(JSONObject().put("buildMs", ms(start)).put("sidecarBytes",it.sidecar.length())
                    .put("cacheBytes",cache.length()).put("generation",it.generation).put("channels",it.size)
                    .put("before",before).put("after",settled()).put("peaks",peaks.json()))
            }
        }
    }

    @Test fun baselineQueries() {
        requireFixture()
        val before=settled()
        Peaks().use { peaks ->
            val start=now()
            val rows=ArrayList<LiveChannel>(expected)
            SavedRecords(cache).use { it.forEach { _,_,c -> rows+=c } }
            val open=ms(start); assertEquals(expected,rows.size)
            val afterOpen=settled()
            val g=rows.first().groupId
            val startGroups=now()
            val groups=rows.groupingBy { it.groupId }.eachCount()
            val groupMs=ms(startGroups)
            val t=now()
            var checksum=0
            // Same requested windows/keys in both arms, no catalogue-wide returned result.
            repeat(30) { n ->
                val group=groups.keys.elementAt(n%groups.size)
                val page=rows.asSequence().filter { it.groupId==group }.drop(n*3%groupSize).take(24).toList()
                assertEquals(24,page.size); checksum+=page.sumOf { it.number }
            }
            val pages=ms(t)
            val select=rows.filterIndexed { idx,_ -> idx%1700==0 }.take(35).map { it.key }
            val lookup=now()
            val favorites=select.mapNotNull { key -> rows.firstOrNull { it.key==key } }
            val lookupMs=ms(lookup); assertEquals(select.size,favorites.size); checksum+=favorites.sumOf { it.number }
            val search=now()
            val matching=sortLiveTvChannels(rows.filter { it.name.contains("Perf Channel 0001",ignoreCase=true) },ChannelSort.NAME)
            val searchMs=ms(search); assertTrue(matching.isNotEmpty()); checksum+=matching.take(24).sumOf { it.number }
            val end=settled()
            // Retain baseline list until after memory sampling.
            report(JSONObject().put("channels",rows.size).put("groups",groups.size).put("firstGroup",g)
                .put("openMs",open).put("groupsMs",groupMs).put("pagesMs",pages).put("lookupMs",lookupMs)
                .put("searchMs",searchMs).put("searchTotal",matching.size).put("checksum",checksum)
                .put("before",before).put("afterOpen",afterOpen).put("after",end).put("peaks",peaks.json()))
        }
    }

    @Test fun indexedQueries() {
        requireFixture()
        // Do not silently include the one-time index creation in a cached-open result.
        val existing=directory.listFiles()?.singleOrNull { it.extension=="sqlite" } ?: error("Build index first")
        val modified=existing.lastModified()
        val before=settled()
        Peaks().use { peaks ->
            val start=now()
            checkNotNull(IndexedSavedCatalogue.open(cache,directory)).use {
                val open=ms(start); assertEquals(expected,it.size)
                assertEquals(existing,it.sidecar); assertEquals(modified,it.sidecar.lastModified())
                val afterOpen=settled()
                val startGroups=now()
                val groups=it.groups(); val groupMs=ms(startGroups)
                val t=now()
                var checksum=0
                repeat(30) { n ->
                    val group=groups[n%groups.size].id
                    val page=it.page(group,ChannelSort.PLAYLIST,n*3%groupSize,24)
                    assertEquals(24,page.rows.size); assertEquals(groupSize,page.total)
                    checksum+=page.rows.sumOf { row -> row.number }
                }
                val pages=ms(t)
                val select=(0 until expected step 1700).take(35).map { ordinal ->
                    it.page(null,ChannelSort.PLAYLIST,ordinal,1).rows.single().key
                }
                val lookup=now()
                val favorites=it.findKeys(select)
                val lookupMs=ms(lookup); assertEquals(select.size,favorites.size); checksum+=favorites.sumOf { row -> row.number }
                val search=now()
                val matching=it.search("Perf Channel 0001",ChannelSort.NAME,0,24)
                val searchMs=ms(search); assertTrue(matching.total>0); checksum+=matching.rows.sumOf { row -> row.number }
                val end=settled()
                assertTrue(it.cachedRecordCount<=IndexedSavedCatalogue.HOT_ROWS)
                report(JSONObject().put("channels",it.size).put("groups",groups.size).put("firstGroup",groups.first().id)
                    .put("openMs",open).put("groupsMs",groupMs).put("pagesMs",pages).put("lookupMs",lookupMs)
                    .put("searchMs",searchMs).put("searchTotal",matching.total).put("checksum",checksum)
                    .put("before",before).put("afterOpen",afterOpen).put("after",end).put("peaks",peaks.json())
                    .put("hotRecords",it.cachedRecordCount).put("sidecarBytes",it.sidecar.length()))
            }
        }
    }
}
