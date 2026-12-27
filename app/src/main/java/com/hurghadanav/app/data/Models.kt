package com.hurghadanav.app.data

data class LatLon(val lat: Double, val lon: Double)

data class SpeedBump(
    val id: Long = 0L,
    val lat: Double,
    val lon: Double,
    val bearing: Float = -1f,
    val note: String = "مطب",
    val confirmed: Boolean = true,
    val createdAt: Long = System.currentTimeMillis()
)

data class SavedPlace(
    val id: Long = 0L,
    val name: String,
    val lat: Double,
    val lon: Double,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

data class AvoidedWay(
    val wayId: Long,
    val reason: String,
    val expiresAt: Long
)

data class PoiItem(
    val lat: Double,
    val lon: Double,
    val nameAr: String,
    val nameEn: String,
    val category: String,
    val priority: Int = 2,
    val aliases: String = "",
    val isCustomSaved: Boolean = false
)

data class DistrictLabel(
    val lat: Double,
    val lon: Double,
    val name: String
)

enum class TurnType {
    STRAIGHT,
    SLIGHT_RIGHT,
    RIGHT,
    SLIGHT_LEFT,
    LEFT,
    UTURN,
    ROUNDABOUT_STRAIGHT,
    ROUNDABOUT_RIGHT,
    ROUNDABOUT_LEFT,
    ROUNDABOUT_UTURN,
    ARRIVED
}

data class RouteManeuver(
    val nodeIdx: Int,
    val lat: Double,
    val lon: Double,
    val turnType: TurnType,
    val streetName: String,
    val distanceFromStartM: Float,
    val exitNumber: Int = 0
)

data class NavRoute(
    val nodeIndices: IntArray,
    val points: List<LatLon>,
    val totalDistanceM: Float,
    val estimatedMinutes: Int,
    val maneuvers: List<RouteManeuver>,
    val destinationName: String,
    val segmentWayIds: LongArray = LongArray(0)
)

data class LiveLocationState(
    val lat: Double = 27.2579,
    val lon: Double = 33.8116,
    val bearing: Float = 0f,
    val speedKmh: Float = 0f,
    val accuracyM: Float = 999f,
    val hasGpsFix: Boolean = false,
    val isCoarseNetworkFix: Boolean = false,
    val isAdaptiveLowPower: Boolean = false,
    val timestampMs: Long = 0L
)
