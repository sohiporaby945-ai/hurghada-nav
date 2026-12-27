package com.hurghadanav.app.data

import com.hurghadanav.app.util.GeoMath
import org.json.JSONArray
import org.json.JSONObject

data class BackupImportResult(
    val bumpsAdded: Int,
    val placesAdded: Int,
    val avoidedAdded: Int,
    val skippedInvalid: Int = 0
)

object BackupManager {

    private fun isValidCoord(lat: Double, lon: Double): Boolean {
        return lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0
    }

    fun exportToJson(db: AppDatabase): String {
        val root = JSONObject()
        root.put("version", 2)
        root.put("exportedAt", System.currentTimeMillis())

        val bumpsArr = JSONArray()
        for (b in db.getAllBumps()) {
            if (!isValidCoord(b.lat, b.lon)) continue
            bumpsArr.put(JSONObject().apply {
                put("lat", b.lat)
                put("lon", b.lon)
                put("bearing", if (b.bearing.isFinite()) b.bearing.toDouble() else -1.0)
                put("note", b.note)
                put("confirmed", b.confirmed)
                put("createdAt", b.createdAt)
            })
        }
        root.put("bumps", bumpsArr)

        val placesArr = JSONArray()
        for (p in db.getAllSavedPlaces()) {
            if (!isValidCoord(p.lat, p.lon)) continue
            placesArr.put(JSONObject().apply {
                put("name", p.name)
                put("lat", p.lat)
                put("lon", p.lon)
                put("note", p.note)
                put("createdAt", p.createdAt)
            })
        }
        root.put("savedPlaces", placesArr)

        val avoidedArr = JSONArray()
        for (a in db.getAllAvoidedWays()) {
            avoidedArr.put(JSONObject().apply {
                put("wayId", a.wayId)
                put("reason", a.reason)
                put("expiresAt", a.expiresAt)
            })
        }
        root.put("avoidedWays", avoidedArr)

        return root.toString(2)
    }

    fun importFromJson(db: AppDatabase, jsonStr: String): BackupImportResult {
        val root = JSONObject(jsonStr)
        val now = System.currentTimeMillis()
        var skippedInvalid = 0

        val knownBumps = db.getAllBumps().toMutableList()
        var addedBumps = 0
        val bumpsArr = root.optJSONArray("bumps")
        if (bumpsArr != null) {
            for (i in 0 until bumpsArr.length()) {
                val o = bumpsArr.optJSONObject(i)
                if (o == null) { skippedInvalid++; continue }
                val lat = o.optDouble("lat", Double.NaN)
                val lon = o.optDouble("lon", Double.NaN)
                if (!isValidCoord(lat, lon)) {
                    skippedInvalid++
                    continue
                }
                val isDup = knownBumps.any { GeoMath.fastDistanceMeters(it.lat, it.lon, lat, lon) < 10f }
                if (!isDup) {
                    val bump = SpeedBump(
                        lat = lat,
                        lon = lon,
                        bearing = o.optDouble("bearing", -1.0).let { if (it.isFinite()) it.toFloat() else -1f },
                        note = o.optString("note", "مطب").ifBlank { "مطب" },
                        confirmed = o.optBoolean("confirmed", true),
                        createdAt = o.optLong("createdAt", now)
                    )
                    val id = db.insertBump(bump)
                    knownBumps.add(bump.copy(id = id))
                    addedBumps++
                }
            }
        }

        val knownPlaces = db.getAllSavedPlaces().toMutableList()
        var addedPlaces = 0
        val placesArr = root.optJSONArray("savedPlaces")
        if (placesArr != null) {
            for (i in 0 until placesArr.length()) {
                val o = placesArr.optJSONObject(i)
                if (o == null) { skippedInvalid++; continue }
                val name = o.optString("name", "").trim()
                val lat = o.optDouble("lat", Double.NaN)
                val lon = o.optDouble("lon", Double.NaN)
                if (name.isEmpty() || !isValidCoord(lat, lon)) {
                    skippedInvalid++
                    continue
                }
                val isDup = knownPlaces.any {
                    it.name == name && GeoMath.fastDistanceMeters(it.lat, it.lon, lat, lon) < 20f
                }
                if (!isDup) {
                    val place = SavedPlace(
                        name = name,
                        lat = lat,
                        lon = lon,
                        note = o.optString("note", ""),
                        createdAt = o.optLong("createdAt", now)
                    )
                    val id = db.insertSavedPlace(place)
                    knownPlaces.add(place.copy(id = id))
                    addedPlaces++
                }
            }
        }

        val existingAvoided = db.getActiveAvoidedWayIds()
        var addedAvoided = 0
        val avoidedArr = root.optJSONArray("avoidedWays")
        if (avoidedArr != null) {
            for (i in 0 until avoidedArr.length()) {
                val o = avoidedArr.optJSONObject(i)
                if (o == null) { skippedInvalid++; continue }
                val wayId = o.optLong("wayId", -1L)
                if (wayId <= 0L) {
                    skippedInvalid++
                    continue
                }
                val expiresAt = o.optLong("expiresAt", now + 7L * 24L * 3600L * 1000L)
                if (expiresAt <= now) continue
                db.addAvoidedWayWithExpiry(wayId, o.optString("reason", "تجنب").ifBlank { "تجنب" }, expiresAt)
                if (!existingAvoided.contains(wayId)) {
                    addedAvoided++
                }
            }
        }

        return BackupImportResult(addedBumps, addedPlaces, addedAvoided, skippedInvalid)
    }
}
