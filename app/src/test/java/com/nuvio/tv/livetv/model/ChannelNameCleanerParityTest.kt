package com.nuvio.tv.livetv.model

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class ChannelNameCleanerParityTest {
    private fun check(s: String) = assertEquals(s, ReferenceChannelNameCleaner.clean(s), ChannelNameCleaner.clean(s))

    @Test fun plainAndAmbiguousNames() {
        listOf("", " ", "A", "NL", "  ESPN  ", "US Open", "Italia 1", "France 24",
            "Canal+ Info", "Discovery", "Sky Sports News", "ESPN US", "ESPN US HD",
            "ESPN us HD", "ESPN US HD FHD", "ESPN (NL) FHD", "ESPN | NL FHD",
            "ESPN\nUS\tHD", "ESPN\u000BUS", "ESPN\u00A0US", "ESPN\u2003US",
            "ESPN UK ", "ESPN UK\n", "★ DE ★ Sky", "UK:ESPN", "US-Open",
            "  UK: ESPN  ", "UK: ESPN [DE]", "US HD", "🇬🇧 Sport", "UK: UK: UK: UK: ESPN",
            "ESPN UKᴴᴰ", "ESPN UK ᴴᴰ", "ESPN UK H.265", "ESPN UK 50FPS", "ESPN UK RAW").forEach(::check)
    }

    @Test fun delimitersAndLabels() {
        val labels = listOf("UK", "us", "DE", "in", "IN", "it", "IT", "NO", "no", "GER", "United Kingdom",
            "France", "German", "New Zealand", "Latin America", "UKR", "INT", "USA", "FR", "be", "BE", "CA", "EU")
        val core = "Sports News 1"
        val opens = "[({｛【「《〔<"
        val closes = "])}｝】」》〕>"
        val sep = ":|｜➤►»/·•★☆✦✧✪●◉~*-–—"
        val decor = "★☆✦✧✪●◉◆◇▪■□▶~*•·"
        for (label in labels) {
            for ((l,r) in opens.zip(closes)) {
                check("$l$label$r $core")
                check("$core $l$label$r")
                check("$core $l$label$r FHD")
            }
            for (c in sep) {
                check("$label$c$core")
                check("$label $c $core")
                check("$core $c $label")
                check("$core $c $label UHD")
            }
            for (c in decor) {
                check("$c$label$c $core")
                check("$core $c$label$c")
            }
            for (q in listOf("HD","FHD","UHD","SD","4K","8K","HEVC","H.264","H265","RAW","50FPS","60FPS","FPS","ᴴᴰ","ᶠᴴᴰ","ᵁᴴᴰ","HD FHD")) {
                check("$core $label $q")
                check("$core | $label $q")
                check("$core ($label) $q")
            }
        }
    }

    @Test fun deterministicMixedNames() {
        val r = Random(421)
        val tokens = listOf("UK","US","ESPN","Sky","in","NL","Italy","HD","RAW","H.265","|","｜","★","◆","【","】","[","]","-","→"," ","\t","\n","\u00A0","\u2003","é","ß","İ","𐐀","1","")
        repeat(3500) {
            check(buildString { repeat(r.nextInt(1,12)) { append(tokens.random(r)); if (r.nextBoolean()) append(' ') } })
        }
    }

    @Test fun representativeColdCatalogue() {
        // Exercise the actual fixture-style names, plus a mix of common variations.
        repeat(12000) {
            val name = when (it % 4) {
                0 -> "UK: Perf Channel " + it.toString().padStart(5, '0')
                1 -> "Perf Channel $it"
                2 -> "Perf Channel $it (DE) HD"
                else -> "[FR] Perf Channel $it | UK"
            }
            check(name)
        }
    }
}
