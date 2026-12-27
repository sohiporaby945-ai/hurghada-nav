package com.hurghadanav.app.util

import com.hurghadanav.app.data.LatLon
import kotlin.math.*

data class SegmentProjection(
    val distM: Float,
    val t: Double,
    val projLat: Double,
    val projLon: Double
)

object GeoMath {
    const val HURGHADA_COS_LAT = 0.8894 // cos(27.2 deg)
    const val METERS_PER_DEG_LAT = 111132.0
    const val METERS_PER_DEG_LON = 111320.0 * HURGHADA_COS_LAT

    fun fastDistanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val dy = (lat2 - lat1) * METERS_PER_DEG_LAT
        val dx = (lon2 - lon1) * METERS_PER_DEG_LON
        return sqrt(dx * dx + dy * dy).toFloat()
    }

    /** Exact perpendicular projection of point P onto segment A->B in local Hurghada meters. */
    fun projectOntoSegment(
        pLat: Double, pLon: Double,
        aLat: Double, aLon: Double,
        bLat: Double, bLon: Double
    ): SegmentProjection {
        val abx = (bLon - aLon) * METERS_PER_DEG_LON
        val aby = (bLat - aLat) * METERS_PER_DEG_LAT
        val apx = (pLon - aLon) * METERS_PER_DEG_LON
        val apy = (pLat - aLat) * METERS_PER_DEG_LAT
        val abLenSq = abx * abx + aby * aby
        val t = if (abLenSq < 1e-6) 0.0 else ((apx * abx + apy * aby) / abLenSq).coerceIn(0.0, 1.0)
        val cx = abx * t
        val cy = aby * t
        val dx = apx - cx
        val dy = apy - cy
        val dist = sqrt(dx * dx + dy * dy).toFloat()
        return SegmentProjection(
            distM = dist,
            t = t,
            projLat = aLat + (bLat - aLat) * t,
            projLon = aLon + (bLon - aLon) * t
        )
    }

    fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val dy = (lat2 - lat1) * METERS_PER_DEG_LAT
        val dx = (lon2 - lon1) * METERS_PER_DEG_LON
        var deg = Math.toDegrees(atan2(dx, dy)).toFloat()
        if (deg < 0f) deg += 360f
        return deg
    }

    fun angleDelta(fromDeg: Float, toDeg: Float): Float {
        var diff = (toDeg - fromDeg) % 360f
        if (diff > 180f) diff -= 360f
        if (diff < -180f) diff += 360f
        return diff
    }

    fun offsetPoint(lat: Double, lon: Double, bearingDeg: Float, distanceM: Double): LatLon {
        val rad = Math.toRadians(bearingDeg.toDouble())
        val dLat = (distanceM * cos(rad)) / METERS_PER_DEG_LAT
        val dLon = (distanceM * sin(rad)) / METERS_PER_DEG_LON
        return LatLon(lat + dLat, lon + dLon)
    }

    fun normalizeArabic(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input.lowercase()) {
            when (ch) {
                'أ', 'إ', 'آ' -> sb.append('ا')
                'ة' -> sb.append('ه')
                'ى', 'ئ' -> sb.append('ي')
                'ؤ' -> sb.append('و')
                'ء', '\u0640',
                '\u064B', '\u064C', '\u064D', '\u064E', '\u064F', '\u0650', '\u0651', '\u0652' -> {}
                '-', '_', '/', ',', '.', '(', ')', '|', '،', '؛' -> sb.append(' ')
                else -> sb.append(ch)
            }
        }
        return sb.toString().replace(Regex("""\s+"""), " ").trim()
    }

    fun formatDistanceMeters(meters: Float): String {
        val m = meters.coerceAtLeast(0f)
        return when {
            m >= 1000f -> String.format(java.util.Locale.US, "%.1f كم", m / 1000f)
            m >= 100f -> "${(((m + 5f) / 10f).toInt()) * 10} م"
            m >= 20f -> "${(((m + 2f) / 5f).toInt()) * 5} م"
            else -> "${m.toInt()} م"
        }
    }
}
