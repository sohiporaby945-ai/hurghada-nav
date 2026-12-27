package com.hurghadanav.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationIntentParserTest {

    @Test
    fun parseText_extractsGeoUriOffline() {
        val parsed = LocationIntentParser.parseText("geo:27.2579,33.8116?q=27.2579,33.8116")
        assertTrue(parsed is ParsedLocationIntent.Coordinates)
        val c = parsed as ParsedLocationIntent.Coordinates
        assertEquals(27.2579, c.latLon.lat, 0.0001)
        assertEquals(33.8116, c.latLon.lon, 0.0001)
    }

    @Test
    fun parseText_extractsGoogleMapsPinAndLabel() {
        val url = "سينزو مول\nhttps://www.google.com/maps/place/Senzo+Mall/@27.0990,33.8210,17z/data=!3d27.0985!4d33.8215"
        val parsed = LocationIntentParser.parseText(url)
        assertTrue(parsed is ParsedLocationIntent.Coordinates)
        val c = parsed as ParsedLocationIntent.Coordinates
        assertEquals(27.0985, c.latLon.lat, 0.0001)
        assertEquals(33.8215, c.latLon.lon, 0.0001)
        assertEquals("سينزو مول", c.label)
    }

    @Test
    fun extractEgyptCoords_rejectsCoordinatesOutsideEgypt() {
        assertNull(LocationIntentParser.extractEgyptCoords("48.8566, 2.3522"))
        assertNull(LocationIntentParser.extractEgyptCoords("40.7128, -74.0060"))
    }

    @Test
    fun parseText_routesPlainTextToOfflineSearchWithoutBlockingNetwork() {
        val parsed = LocationIntentParser.parseText("شارع شيراتون، الغردقة")
        assertTrue(parsed is ParsedLocationIntent.SearchText)
        assertEquals("شارع شيراتون", (parsed as ParsedLocationIntent.SearchText).query)
    }

    @Test
    fun shortenAddressLabel_stripsPostalSuffixes() {
        assertEquals(
            "Hilton Hurghada Plaza",
            LocationIntentParser.shortenAddressLabel("Hilton Hurghada Plaza, Hurghada 2, Red Sea Governorate 1972404")
        )
    }
}
