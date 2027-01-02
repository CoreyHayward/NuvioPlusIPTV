package com.nuvio.tv.livetv.mui

import com.nuvio.tv.livetv.model.EpgProgram
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class GuideGapCostTest {
    private val minute = 60_000L
    private fun original(listings: List<EpgProgram>, start: Long, windowStart: Long, end: Long): List<EpgProgram> {
        val shows = guideRowShows(listings, start, end).sortedBy { it.startMs }
        if (shows.isEmpty()) return emptyList()
        val gaps = ArrayList<EpgProgram>()
        var cursor = windowStart
        fun gap(to: Long) {
            if (to - cursor < 10 * minute || to <= start) return
            val after = listings.filter { it.stopMs <= to }.maxOfOrNull { it.stopMs }
            gaps += EpgProgram(cursor, to, "", providerProgramId = "gap:" + (after ?: "first"))
        }
        for (p in shows) {
            gap(p.startMs)
            cursor = maxOf(cursor, p.stopMs)
        }
        gap(end)
        return gaps
    }

    @Test fun randomizedUnsortedOverlappingAndPartialPagesMatchOriginalGapIdentity() {
        val rnd = Random(913)
        repeat(500) {
            val listings = List(rnd.nextInt(0, 170)) { i ->
                val at = rnd.nextLong(-2_000, 6_000) * minute
                EpgProgram(at, at + rnd.nextLong(0, 80) * minute, "Show $i")
            }.let { if (rnd.nextBoolean()) it.sortedBy { p -> p.startMs } else it }
            val from = rnd.nextLong(-1_700, 1_000) * minute
            val start = from + rnd.nextLong(0, 500) * minute
            val end = start + rnd.nextLong(-1, 4_000) * minute
            val expected = original(listings, start, from, end)
            assertEquals(expected, guideGapCells(listings, start, from, end))
            assertEquals(expected, guideGapCells(listings, start, from, end, guideRowShows(listings,start,end)))
        }
    }

    @Test fun sortedGappyRowsAndOverlappingStopsHaveExactPredecessors() {
        val base = List(288) { i -> EpgProgram(i*60*minute, i*60*minute+20*minute, "Show $i") }
        for (row in listOf(base, base.mapIndexed { i,p -> if (i%9==0) p.copy(stopMs=p.stopMs+120*minute) else p }, base.reversed())) {
            assertEquals(original(row, 40*minute,0,288*60*minute),guideGapCells(row,40*minute,0,288*60*minute))
        }
    }

    @Test fun actualProgrammeGapStageMicrobenchmark() {
        val row = List(288) { i -> EpgProgram(i*60*minute, i*60*minute+20*minute, "Show $i") }
        val contiguous = List(288) { i -> EpgProgram(i*60*minute, (i+1)*60*minute, "Show $i") }
        // 48-hour visible page inside a 12-day catch-up listing.
        val pageStart = 144*60*minute
        val end = 192*60*minute
        for ((label, input) in listOf("sparse" to row, "continuous" to contiguous)) {
            val visible = guideRowShows(input, pageStart, end)
            val expected = original(input,pageStart,pageStart,end)
            repeat(3) { assertEquals(expected, guideGapCells(input,pageStart,pageStart,end,visible)) }
            val old = ArrayList<Long>(); val next = ArrayList<Long>()
            repeat(7) {
                var result = emptyList<EpgProgram>()
                var t = System.nanoTime()
                repeat(100) { result = original(input,pageStart,pageStart,end) }
                old += System.nanoTime()-t
                assertEquals(expected,result)
                t = System.nanoTime()
                repeat(100) { result = guideGapCells(input,pageStart,pageStart,end) }
                next += System.nanoTime()-t
                assertEquals(expected,result)
            }
            println("GUIDE_GAP_MICROBENCH label=$label programmes=${input.size} gaps=${expected.size} rows=100 raw_ns=${old.sorted()[3]} fast_ns=${next.sorted()[3]}")
        }
    }
}
