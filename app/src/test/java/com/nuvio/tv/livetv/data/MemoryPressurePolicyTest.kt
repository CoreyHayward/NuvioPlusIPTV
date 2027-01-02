package com.nuvio.tv.livetv.data

import org.junit.Assert.*
import org.junit.Test

class MemoryPressurePolicyTest {
    private val mib = 1024L * 1024

    @Test fun lowSystemTriggersDespiteSmallHeap() {
        val p = MemoryPressurePolicy(true)
        fun read(t: Long, available: Long) = p.sample(t,80*mib,384*mib,384*mib,available*mib,64*mib)
        assertNull(read(0, 80))
        assertEquals(MemoryPressurePolicy.Action.SYSTEM_LOW, read(5000, 80))
        assertNull(read(10000, 80)); assertNull(read(15000, 80))
        assertNull(read(45000, 80))
        assertEquals(MemoryPressurePolicy.Action.SYSTEM_LOW, read(50000, 80))
    }

    @Test fun transientSystemDipAndInvalidReadingDoNotTrim() {
        val p = MemoryPressurePolicy(true)
        fun read(t: Long, avail: Long, threshold: Long = 64) = p.sample(t,40*mib,384*mib,384*mib,avail*mib,threshold*mib)
        assertNull(read(0, 80)); assertNull(read(5000, 140))
        assertNull(read(10000, 80)); assertNull(read(15000, -1))
        assertNull(read(20000, 0, 0)); assertNull(read(25000, 100))
    }

    @Test fun cappedBudgetProtectsOneGbBoxBeforeRuntimeMax() {
        val p = MemoryPressurePolicy(true)
        assertNull(p.sample(0,190*mib,512*mib,256*mib))
        assertEquals(MemoryPressurePolicy.Action.APP_LIMIT,p.sample(5000,190*mib,512*mib,256*mib))
        assertNull(p.sample(10000,190*mib,512*mib,256*mib))
        assertNull(p.sample(120000,190*mib,512*mib,256*mib))
        assertEquals(MemoryPressurePolicy.Action.APP_LIMIT,p.sample(125000,190*mib,512*mib,256*mib))
    }

    @Test fun systemPrioritySuppressesDuplicateHeapTrim() {
        val p = MemoryPressurePolicy(true)
        fun read(t: Long, low: Boolean) = p.sample(t,300*mib,384*mib,384*mib,200*mib,64*mib,low)
        assertNull(read(0,true)); assertEquals(MemoryPressurePolicy.Action.SYSTEM_LOW,read(5000,true))
        assertNull(read(10000,false)); assertNull(read(15000,false))
        assertNull(read(120000,false)); assertEquals(MemoryPressurePolicy.Action.APP_LIMIT,read(125000,false))
    }

    @Test fun highTierUsesOriginalHeapThresholdAndIgnoresPollSystemSignal() {
        val p=MemoryPressurePolicy(false)
        fun read(t:Long,used:Long)=p.sample(t,used*mib,1024*mib,512*mib,0,64*mib,true)
        assertNull(read(0,800)); assertNull(read(15000,800))
        assertNull(read(30000,900))
        assertEquals(MemoryPressurePolicy.Action.APP_LIMIT,read(45000,900))
    }
}
