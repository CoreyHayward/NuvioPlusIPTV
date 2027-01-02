package com.nuvio.tv.livetv.data

import com.nuvio.tv.livetv.model.LiveChannel

/** Order-independent, allocation-free guide inputs; playback URLs and artwork do not match EPG. */
internal fun guideChannelSignature(channels: List<LiveChannel>): String {
    if (channels is IndexedCatalogueRows && channels.isFullCatalogue) return channels.catalogue.guideSignature
    val accumulator=GuideSignatureAccumulator()
    for (c in channels) accumulator.add(c)
    return accumulator.value()
}

/** Written into the generation index during its single sequential pass. */
internal class GuideSignatureAccumulator {
    private var count=0
    private var sum=0L
    private var xor=0L
    fun add(c:LiveChannel) {
        var h = -3750763034362895579L
        h = h.guideField(c.key).guideField(c.sourceId).guideField(c.groupId)
        h = h.guideField(c.name).guideField(c.tvgId).guideField(c.tvgName)
        h = (h xor c.tvgShiftMinutes.toLong()) * 1099511628211L
        sum += h
        xor = xor xor h
        count++
    }
    fun value()="$count:$sum:$xor"
}

private fun Long.guideField(value: String?): Long {
    var hash = (this xor (value?.length?.toLong() ?: -1L)) * 1099511628211L
    value?.forEach { hash = (hash xor it.code.toLong()) * 1099511628211L }
    return hash
}
