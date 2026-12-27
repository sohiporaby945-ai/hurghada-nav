package com.hurghadanav.app.util

import android.location.Location
import android.location.LocationManager
import com.hurghadanav.app.data.LiveLocationState
import kotlin.math.max

/**
 * Eliminates GPS/Network ping-pong jumps, indoor drift, and ghost speedometer readings (1-7 km/h while stopped).
 * Combines GPS speed accuracy noise floor, physical displacement verification, and EMA smoothing.
 */
class LocationStabilizer {
    private var lastPureGpsFixMs: Long = 0L
    private var lastAcceptedLoc: Location? = null
    private var smoothedSpeedKmh: Float = 0f

    fun filter(loc: Location, current: LiveLocationState): LiveLocationState? {
        val now = System.currentTimeMillis()
        val isPureGps = loc.provider == LocationManager.GPS_PROVIDER ||
            (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
                loc.provider == LocationManager.FUSED_PROVIDER && loc.accuracy <= 25f)

        if (isPureGps) {
            if (current.hasGpsFix && !current.isCoarseNetworkFix && loc.accuracy > 60f) {
                return null
            }
            lastPureGpsFixMs = now
        } else {
            if (lastPureGpsFixMs > 0L) {
                val gpsAgeMs = now - lastPureGpsFixMs
                if (gpsAgeMs < 180_000L) return null
                val distFromPrev = GeoMath.fastDistanceMeters(current.lat, current.lon, loc.latitude, loc.longitude)
                if (distFromPrev < loc.accuracy.coerceAtLeast(120f)) return null
            } else if (current.hasGpsFix && loc.accuracy > current.accuracyM + 20f) {
                val distFromPrev = GeoMath.fastDistanceMeters(current.lat, current.lon, loc.latitude, loc.longitude)
                if (distFromPrev < loc.accuracy) return null
            }
        }

        val prevLoc = lastAcceptedLoc
        val rawSpeedSpike = isPureGps && loc.hasSpeed() && loc.speed * 3.6f > 160f
        if (rawSpeedSpike) {
            // Reject impossible single-frame GPS spike (>160 km/h on Hurghada city roads) without poisoning prevLoc
            return null
        }

        val cleanSpeedKmh = computeCleanSpeedKmh(loc, prevLoc, isPureGps)

        // Stationary anti-drift filter: when speed is 0, hold position steady inside GPS jitter bubble
        if (prevLoc != null && current.hasGpsFix && !current.isCoarseNetworkFix && isPureGps && cleanSpeedKmh == 0f) {
            val movedM = GeoMath.fastDistanceMeters(current.lat, current.lon, loc.latitude, loc.longitude)
            val jitterThresholdM = (loc.accuracy * 0.80f).coerceIn(10f, 32f)
            if (movedM < jitterThresholdM) {
                return current.copy(
                    speedKmh = 0f,
                    accuracyM = minOf(current.accuracyM, loc.accuracy),
                    isCoarseNetworkFix = false,
                    timestampMs = now
                )
            }
        }

        lastAcceptedLoc = loc
        // Match compass handoff threshold (5.5 km/h) so there is zero bearing dead-band
        val bearing = if (isPureGps && loc.hasBearing() && cleanSpeedKmh >= 5.5f) loc.bearing else current.bearing

        return LiveLocationState(
            lat = loc.latitude,
            lon = loc.longitude,
            bearing = bearing,
            speedKmh = cleanSpeedKmh,
            accuracyM = loc.accuracy,
            hasGpsFix = true,
            isCoarseNetworkFix = !isPureGps,
            isAdaptiveLowPower = current.isAdaptiveLowPower,
            timestampMs = now
        )
    }

    private fun computeCleanSpeedKmh(loc: Location, prevLoc: Location?, isPureGps: Boolean): Float {
        if (!isPureGps || !loc.hasSpeed()) {
            smoothedSpeedKmh = 0f
            return 0f
        }

        val rawSpeedMs = loc.speed.coerceAtLeast(0f)
        var rawKmh = rawSpeedMs * 3.6f

        // 1. Reject GPS Doppler noise using Android's reported speed accuracy (API 26+)
        if (loc.hasSpeedAccuracy() && rawKmh < 12f) {
            val errMs = loc.speedAccuracyMetersPerSecond
            if (errMs > 0f && rawSpeedMs <= errMs * 1.2f) {
                rawKmh = 0f
            }
        }

        // 2. Dead-zone below 3.8 km/h (eliminates 1-3 km/h ghost readings while stationary)
        if (rawKmh < 3.8f) {
            rawKmh = 0f
        }

        // 3. Physical displacement verification for low speeds (3.8 - 11.5 km/h):
        //    Prevents 5-7 km/h phantom speed spikes while standing still!
        if (rawKmh in 3.8f..11.5f) {
            if (prevLoc == null) {
                rawKmh = 0f
            } else {
                val dtSec = computeElapsedSeconds(prevLoc, loc)
                if (dtSec in 0.4f..15f) {
                    val movedM = GeoMath.fastDistanceMeters(
                        prevLoc.latitude, prevLoc.longitude,
                        loc.latitude, loc.longitude
                    )
                    val dispKmh = (movedM / dtSec) * 3.6f
                    val minRealMoveM = max(4.5f, loc.accuracy * 0.40f).coerceAtMost(14f)
                    if (movedM < minRealMoveM || dispKmh < 3.0f) {
                        rawKmh = 0f
                    }
                }
            }
        }

        // 4. Smooth EMA when moving, instant snap to 0 when stopped
        smoothedSpeedKmh = when {
            rawKmh == 0f -> 0f
            smoothedSpeedKmh == 0f -> rawKmh
            else -> smoothedSpeedKmh * 0.35f + rawKmh * 0.65f
        }
        return if (smoothedSpeedKmh < 3.5f) 0f else smoothedSpeedKmh
    }

    private fun computeElapsedSeconds(prevLoc: Location, loc: Location): Float {
        val nanoDelta = loc.elapsedRealtimeNanos - prevLoc.elapsedRealtimeNanos
        if (nanoDelta > 0L) {
            return (nanoDelta / 1_000_000_000.0).toFloat()
        }
        return ((loc.time - prevLoc.time) / 1000.0).toFloat()
    }

    fun reset() {
        lastPureGpsFixMs = 0L
        lastAcceptedLoc = null
        smoothedSpeedKmh = 0f
    }
}
