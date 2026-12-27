package com.hurghadanav.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class GeoMathTest {

    @Test
    fun fastDistanceMeters_zeroForSamePoint() {
        val d = GeoMath.fastDistanceMeters(27.2579, 33.8116, 27.2579, 33.8116)
        assertEquals(0f, d, 0.01f)
    }

    @Test
    fun offsetPoint_roundTripsDistanceAndBearing() {
        val startLat = 27.2579
        val startLon = 33.8116
        val shifted = GeoMath.offsetPoint(startLat, startLon, 90f, 100.0)
        val dist = GeoMath.fastDistanceMeters(startLat, startLon, shifted.lat, shifted.lon)
        val bearing = GeoMath.bearingDegrees(startLat, startLon, shifted.lat, shifted.lon)
        assertEquals(100f, dist, 0.5f)
        assertEquals(90f, bearing, 0.5f)
    }

    @Test
    fun angleDelta_wrapsAcrossNorth() {
        assertEquals(20f, GeoMath.angleDelta(350f, 10f), 0.01f)
        assertEquals(-20f, GeoMath.angleDelta(10f, 350f), 0.01f)
        assertEquals(0f, GeoMath.angleDelta(180f, 180f), 0.01f)
    }

    @Test
    fun projectOntoSegment_clampsAndProjectsMidpoint() {
        val proj = GeoMath.projectOntoSegment(
            27.2580, 33.8120,
            27.2579, 33.8110,
            27.2579, 33.8130
        )
        assertEquals(0.5, proj.t, 0.01)
        assertTrue(proj.distM in 9f..13f)

        val before = GeoMath.projectOntoSegment(
            27.2579, 33.8100,
            27.2579, 33.8110,
            27.2579, 33.8130
        )
        assertEquals(0.0, before.t, 0.001)
    }

    @Test
    fun normalizeArabic_foldsVariantsAndDiacritics() {
        assertEquals("اداره المرور في الغردقه", GeoMath.normalizeArabic("إِدَارَةُ المُرُورِ في الغَردَقَة"))
        assertEquals("مكتبه مصر", GeoMath.normalizeArabic("مكتبة، مِصر."))
    }

    @Test
    fun formatDistanceMeters_formatsRangesClearly() {
        assertEquals("15 م", GeoMath.formatDistanceMeters(15f))
        assertEquals("45 م", GeoMath.formatDistanceMeters(44f))
        assertEquals("150 م", GeoMath.formatDistanceMeters(148f))
        assertEquals("1.3 كم", GeoMath.formatDistanceMeters(1260f))
        assertTrue(abs(GeoMath.angleDelta(0f, 360f)) < 0.001f)
    }
}
