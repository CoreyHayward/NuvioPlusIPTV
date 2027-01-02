package com.nuvio.tv.livetv.ui

import com.nuvio.tv.livetv.model.LiveChannel
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class CompactChannelNameSortTest {
    private fun row(i:Int, name:String)=LiveChannel("key$i","p","Provider",name,null,null,null,"g","Group",i,"https://example.invalid/$i")
    private fun reference(list:List<LiveChannel>):List<LiveChannel> {
        val keyed=list.mapTo(ArrayList(list.size)) { it to ChannelNameSort.key(it.name) }
        keyed.sortWith { a,b -> ChannelNameSort.compareNatural(a.second,b.second) }
        return keyed.map { it.first }
    }

    @Test fun exactStableNaturalOrder() {
        val random=Random(4222)
        val tags=listOf("UK: ","[HD] ","","★ ","4K ","ᴴᴰ ")
        val names=listOf("BBC","Channel","ESPN","Écran","Ⓒhannel","𝐀𝐌𝐂","Sky","Sky One","SkyOne","İstanbul")
        repeat(350) {
            val rows=List(random.nextInt(0,1000)) { i ->
                row(i,tags.random(random)+names.random(random)+" "+random.nextInt(0,35).toString().padStart(random.nextInt(1,5),'0'))
            }
            for (list in listOf(rows,rows.reversed(),reference(rows),java.util.LinkedList(rows))) {
                assertEquals(reference(list),ChannelNameSort.sort(list))
            }
        }
    }

    @Test fun alreadySortedKeepsRowsAndIdentity() {
        val original=List(60000) { row(it,"Channel $it") }
        assertSame(original,ChannelNameSort.sort(original))
        ChannelNameSort.clearCachedKeys()
        assertSame(original,ChannelNameSort.sort(original))
    }

    @Test fun lookupCacheCanBeDiscardedWithoutChangingOrder() {
        val list=listOf(row(1,"US: ESPN"),row(2,"ᴇsᴘɴ"),row(3,"Channel 10"),row(4,"Channel 2"))
        val before=ChannelNameSort.sort(list)
        ChannelNameSort.clearCachedKeys()
        assertEquals(before,ChannelNameSort.sort(list))
    }

    @Test fun benchmark60000WarmNames() {
        val list=List(60000){ i -> row(i,"UK: Channel ${(i*7919)%60000}") }
        val sorted=reference(list)
        assertEquals(sorted,ChannelNameSort.sort(list))
        // Android's compile stubs exclude JDK management modules even for host tests.
        // Resolve the public JDK interfaces reflectively; fail if counters are unavailable.
        val factory=Class.forName("java.lang.management.ManagementFactory")
        val bean=factory.getMethod("getThreadMXBean").invoke(null)
        val allocatedMemory=Class.forName("com.sun.management.ThreadMXBean")
        assertTrue(allocatedMemory.isInstance(bean))
        assertTrue(allocatedMemory.getMethod("isThreadAllocatedMemorySupported").invoke(bean) as Boolean)
        val enabled=allocatedMemory.getMethod("isThreadAllocatedMemoryEnabled")
        if (!(enabled.invoke(bean) as Boolean)) {
            allocatedMemory.getMethod("setThreadAllocatedMemoryEnabled", Boolean::class.javaPrimitiveType!!).invoke(bean,true)
        }
        assertTrue(enabled.invoke(bean) as Boolean)
        val counter=allocatedMemory.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType!!)
        fun allocated():Long=(counter.invoke(bean,Thread.currentThread().id) as Long).also { assertTrue(it>=0L) }
        fun measure(block:()->List<LiveChannel>):Pair<Long,Long>{
            val a=allocated(); val start=System.nanoTime(); val result=block(); val ns=System.nanoTime()-start
            val bytes=allocated()-a
            assertEquals(sorted,result)
            return ns to bytes
        }
        repeat(5){ measure { reference(list) }; measure { ChannelNameSort.sort(list) } }
        val base=ArrayList<Pair<Long,Long>>(); val candidate=ArrayList<Pair<Long,Long>>()
        repeat(9){ n ->
            if(n%2==0){ base+=measure{reference(list)}; candidate+=measure{ChannelNameSort.sort(list)} }
            else { candidate+=measure{ChannelNameSort.sort(list)};base+=measure{reference(list)} }
        }
        fun median(xs:List<Long>)=xs.sorted()[xs.size/2]
        println("COMPACT_SORT_MICROBENCH baselineNs=${median(base.map{it.first})} candidateNs=${median(candidate.map{it.first})} baselineBytes=${median(base.map{it.second})} candidateBytes=${median(candidate.map{it.second})}")
    }
}
