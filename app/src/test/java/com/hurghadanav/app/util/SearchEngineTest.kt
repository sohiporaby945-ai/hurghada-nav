package com.hurghadanav.app.util

import com.hurghadanav.app.data.PoiItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchEngineTest {

    private val samplePois = listOf(
        PoiItem(27.2579, 33.8116, "Misr Public Library", "Misr Public Library", "مكتبة", 1),
        PoiItem(27.2200, 33.8300, "Hilton Hurghada Resort", "Hilton Hurghada Resort", "فندق", 1),
        PoiItem(27.2100, 33.8400, "Senzo Mall", "Senzo Mall", "مول", 1),
        PoiItem(27.2500, 33.8200, "الميناء الجديد", "El Mina Port", "ميناء", 1),
        PoiItem(27.2600, 33.8150, "صيدلية العزبي", "El Ezaby Pharmacy", "صيدلية", 2)
    )

    @Test
    fun search_bridgesArabicQueryToEnglishOsmName() {
        val res = SearchEngine.searchSplit(samplePois, emptyList(), "مكتبة مصر العامة", 27.25, 33.81, true)
        assertTrue(res.isNotEmpty())
        assertEquals("Misr Public Library", res.first().nameAr)
    }

    @Test
    fun search_matchesPhoneticTransliteration() {
        val res = SearchEngine.searchSplit(samplePois, emptyList(), "هيلتون", 27.25, 33.81, true)
        assertTrue(res.isNotEmpty())
        assertEquals("Hilton Hurghada Resort", res.first().nameAr)
    }

    @Test
    fun search_toleratesMissingArabicAlPrefix() {
        val res = SearchEngine.searchSplit(samplePois, emptyList(), "مينا", 27.25, 33.81, true)
        assertTrue(res.any { it.nameAr == "الميناء الجديد" })
    }

    @Test
    fun searchSplit_neverReturnsStaleSavedPlaceWhenCountIsUnchanged() {
        val firstSaved = listOf(
            PoiItem(27.255, 33.812, "بيت أحمد", "", "⭐ محفوظ", priority = 0, isCustomSaved = true)
        )
        val r1 = SearchEngine.searchSplit(samplePois, firstSaved, "احمد", 27.25, 33.81, true)
        assertTrue(r1.any { it.nameAr == "بيت أحمد" })

        val replacedSaved = listOf(
            PoiItem(27.256, 33.813, "شركة كريم", "", "⭐ محفوظ", priority = 0, isCustomSaved = true)
        )
        val r2 = SearchEngine.searchSplit(samplePois, replacedSaved, "كريم", 27.25, 33.81, true)
        assertTrue(r2.any { it.nameAr == "شركة كريم" })

        val r3 = SearchEngine.searchSplit(samplePois, replacedSaved, "احمد", 27.25, 33.81, true)
        assertTrue(r3.none { it.nameAr == "بيت أحمد" })
    }
}
