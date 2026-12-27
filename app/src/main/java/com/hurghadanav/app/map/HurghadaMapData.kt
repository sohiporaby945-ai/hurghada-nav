package com.hurghadanav.app.map

import android.content.Context
import com.hurghadanav.app.data.DistrictLabel
import com.hurghadanav.app.data.PoiItem
import com.hurghadanav.app.util.GeoMath
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.FileNotFoundException
import java.io.InputStreamReader
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max

class HurghadaMapData(
    val nodeCount: Int,
    val nodeLat: DoubleArray,
    val nodeLon: DoubleArray,
    val names: Array<String>,
    val pois: List<PoiItem>,
    val districts: List<DistrictLabel>,
    val coastLines: List<DoubleArray>,
    val islands: List<DoubleArray>,
    val segCount: Int,
    val segN1: IntArray,
    val segN2: IntArray,
    val segClass: ByteArray,
    val segOneway: ByteArray,
    val segIsRoundabout: BooleanArray,
    val segNameIdx: IntArray,
    val segWayId: LongArray,
    val head: IntArray,
    val edgeFrom: IntArray,
    val edgeTo: IntArray,
    val edgeNext: IntArray,
    val edgeDistM: FloatArray,
    val edgeClass: ByteArray,
    val edgeWayId: LongArray,
    val edgeNameIdx: IntArray,
    val edgeWrongWay: BooleanArray,
    val edgeIsRoundabout: BooleanArray,
    val segGrid: HashMap<Long, IntArray>,
    val nodeGrid: HashMap<Long, IntArray>,
    val poiGrid: HashMap<Long, IntArray>
) {
    companion object {
        const val GRID_CELL_DEG = 0.0025

        fun cellKey(lat: Double, lon: Double): Long {
            val gx = floor(lon / GRID_CELL_DEG).toInt()
            val gy = floor(lat / GRID_CELL_DEG).toInt()
            return (gx.toLong() shl 32) or (gy.toLong() and 0xFFFFFFFFL)
        }

        private fun openMapAssetText(context: Context): String {
            val candidates = listOf("hurghada_map.bin", "hurghada_map.json.gz", "hurghada_map.json")
            for (name in candidates) {
                try {
                    return context.assets.open(name).use { raw ->
                        val bis = BufferedInputStream(raw)
                        bis.mark(2)
                        val b0 = bis.read()
                        val b1 = bis.read()
                        bis.reset()
                        val stream = if (b0 == 0x1f && b1 == 0x8b) GZIPInputStream(bis) else bis
                        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).readText()
                    }
                } catch (_: FileNotFoundException) { }
            }
            val found = context.assets.list("")?.joinToString(", ") ?: "none"
            throw FileNotFoundException("hurghada_map.bin غير موجود في الـ APK (الموجود: $found)")
        }

        fun loadFromAssets(context: Context): HurghadaMapData {
            val jsonText = openMapAssetText(context)
            val root = JSONObject(jsonText)
            val meta = root.optJSONObject("meta")
            val coordScale = meta?.optDouble("coordScale", 100000.0) ?: 100000.0
            val hasWayFlags = meta?.has("coordScale") == true

            val nodesArr = root.getJSONArray("nodes")
            val nodeCount = nodesArr.length() / 2
            val nodeLat = DoubleArray(nodeCount)
            val nodeLon = DoubleArray(nodeCount)
            val nodeBuckets = HashMap<Long, ArrayList<Int>>(2048)

            for (i in 0 until nodeCount) {
                val lat = nodesArr.getLong(i * 2) / coordScale
                val lon = nodesArr.getLong(i * 2 + 1) / coordScale
                nodeLat[i] = lat
                nodeLon[i] = lon
                val key = cellKey(lat, lon)
                nodeBuckets.getOrPut(key) { ArrayList() }.add(i)
            }

            val namesArr = root.getJSONArray("names")
            val names = Array(namesArr.length()) { namesArr.getString(it) }

            val waysArr = root.getJSONArray("ways")
            val nodeStartIdx = if (hasWayFlags) 5 else 4
            var totalSegs = 0
            for (i in 0 until waysArr.length()) {
                val w = waysArr.getJSONArray(i)
                val segsInWay = w.length() - nodeStartIdx - 1
                if (segsInWay > 0) totalSegs += segsInWay
            }
            val totalDirEdges = totalSegs * 2

            val segN1 = IntArray(totalSegs)
            val segN2 = IntArray(totalSegs)
            val segClass = ByteArray(totalSegs)
            val segOneway = ByteArray(totalSegs)
            val segIsRoundabout = BooleanArray(totalSegs)
            val segNameIdx = IntArray(totalSegs)
            val segWayId = LongArray(totalSegs)
            val segBuckets = HashMap<Long, ArrayList<Int>>(4096)

            val head = IntArray(nodeCount) { -1 }
            val edgeFrom = IntArray(totalDirEdges)
            val edgeTo = IntArray(totalDirEdges)
            val edgeNext = IntArray(totalDirEdges)
            val edgeDistM = FloatArray(totalDirEdges)
            val edgeClass = ByteArray(totalDirEdges)
            val edgeWayId = LongArray(totalDirEdges)
            val edgeNameIdx = IntArray(totalDirEdges)
            val edgeWrongWay = BooleanArray(totalDirEdges)
            val edgeIsRoundabout = BooleanArray(totalDirEdges)

            var sIdx = 0
            var eIdx = 0

            fun addDirEdge(u: Int, v: Int, dist: Float, rc: Byte, wid: Long, nIdx: Int, wrongWay: Boolean, isRb: Boolean) {
                edgeFrom[eIdx] = u
                edgeTo[eIdx] = v
                edgeDistM[eIdx] = dist
                edgeClass[eIdx] = rc
                edgeWayId[eIdx] = wid
                edgeNameIdx[eIdx] = nIdx
                edgeWrongWay[eIdx] = wrongWay
                edgeIsRoundabout[eIdx] = isRb
                edgeNext[eIdx] = head[u]
                head[u] = eIdx
                eIdx++
            }

            fun registerSegAlongCells(lat1: Double, lon1: Double, lat2: Double, lon2: Double, segId: Int) {
                val gx1 = floor(lon1 / GRID_CELL_DEG).toInt()
                val gy1 = floor(lat1 / GRID_CELL_DEG).toInt()
                val gx2 = floor(lon2 / GRID_CELL_DEG).toInt()
                val gy2 = floor(lat2 / GRID_CELL_DEG).toInt()
                val steps = max(abs(gx2 - gx1), abs(gy2 - gy1)).coerceAtLeast(1)
                var prevKey = Long.MIN_VALUE
                for (step in 0..steps) {
                    val t = step.toDouble() / steps.toDouble()
                    val lat = lat1 + (lat2 - lat1) * t
                    val lon = lon1 + (lon2 - lon1) * t
                    val k = cellKey(lat, lon)
                    if (k != prevKey) {
                        segBuckets.getOrPut(k) { ArrayList() }.add(segId)
                        prevKey = k
                    }
                }
            }

            for (i in 0 until waysArr.length()) {
                val w = waysArr.getJSONArray(i)
                if (w.length() < nodeStartIdx + 2) continue
                val wayId = w.getLong(0)
                val rc = w.getInt(1).toByte()
                val oneway = w.getInt(2)
                val nameIdx = w.getInt(3)
                val flags = if (hasWayFlags) w.getInt(4) else 0
                val isRb = (flags and 1) != 0

                for (k in nodeStartIdx until w.length() - 1) {
                    val u = w.getInt(k)
                    val v = w.getInt(k + 1)
                    if (u == v) continue
                    val uLat = nodeLat[u]
                    val uLon = nodeLon[u]
                    val vLat = nodeLat[v]
                    val vLon = nodeLon[v]
                    val dist = GeoMath.fastDistanceMeters(uLat, uLon, vLat, vLon).coerceAtLeast(1f)

                    segN1[sIdx] = u
                    segN2[sIdx] = v
                    segClass[sIdx] = rc
                    segOneway[sIdx] = oneway.toByte()
                    segIsRoundabout[sIdx] = isRb
                    segNameIdx[sIdx] = nameIdx
                    segWayId[sIdx] = wayId

                    registerSegAlongCells(uLat, uLon, vLat, vLon, sIdx)
                    sIdx++

                    when (oneway) {
                        1 -> {
                            addDirEdge(u, v, dist, rc, wayId, nameIdx, false, isRb)
                            addDirEdge(v, u, dist, rc, wayId, nameIdx, true, isRb)
                        }
                        -1 -> {
                            addDirEdge(v, u, dist, rc, wayId, nameIdx, false, isRb)
                            addDirEdge(u, v, dist, rc, wayId, nameIdx, true, isRb)
                        }
                        else -> {
                            addDirEdge(u, v, dist, rc, wayId, nameIdx, false, isRb)
                            addDirEdge(v, u, dist, rc, wayId, nameIdx, false, isRb)
                        }
                    }
                }
            }

            val poisArr = root.getJSONArray("pois")
            val pois = ArrayList<PoiItem>(poisArr.length())
            val poiBuckets = HashMap<Long, ArrayList<Int>>(1024)
            for (i in 0 until poisArr.length()) {
                val p = poisArr.getJSONArray(i)
                val lat = p.getLong(0) / coordScale
                val lon = p.getLong(1) / coordScale
                val prio = if (p.length() >= 6) p.getInt(5) else 2
                val aliases = if (p.length() >= 7) p.getString(6) else ""
                val item = PoiItem(
                    lat = lat,
                    lon = lon,
                    nameAr = p.getString(2),
                    nameEn = p.getString(3),
                    category = p.getString(4),
                    priority = prio,
                    aliases = aliases
                )
                pois.add(item)
                if (prio <= 2 && item.category != "شارع") {
                    poiBuckets.getOrPut(cellKey(lat, lon)) { ArrayList() }.add(i)
                }
            }

            val districts = ArrayList<DistrictLabel>()
            val distArr = root.optJSONArray("districts")
            if (distArr != null) {
                for (i in 0 until distArr.length()) {
                    val d = distArr.getJSONArray(i)
                    districts.add(
                        DistrictLabel(
                            lat = d.getLong(0) / coordScale,
                            lon = d.getLong(1) / coordScale,
                            name = d.getString(2)
                        )
                    )
                }
            }

            fun parsePolyList(key: String): List<DoubleArray> {
                val res = ArrayList<DoubleArray>()
                val arr = root.optJSONArray(key) ?: return res
                for (i in 0 until arr.length()) {
                    val line = arr.getJSONArray(i)
                    val da = DoubleArray(line.length()) { j -> line.getLong(j) / coordScale }
                    if (da.size >= 6) res.add(da)
                }
                return res
            }

            val coastLines = parsePolyList("coast")
            val islands = parsePolyList("islands")

            val segGrid = HashMap<Long, IntArray>(segBuckets.size)
            for ((k, list) in segBuckets) segGrid[k] = list.toIntArray()

            val nodeGrid = HashMap<Long, IntArray>(nodeBuckets.size)
            for ((k, list) in nodeBuckets) nodeGrid[k] = list.toIntArray()

            val poiGrid = HashMap<Long, IntArray>(poiBuckets.size)
            for ((k, list) in poiBuckets) poiGrid[k] = list.toIntArray()

            return HurghadaMapData(
                nodeCount = nodeCount,
                nodeLat = nodeLat,
                nodeLon = nodeLon,
                names = names,
                pois = pois,
                districts = districts,
                coastLines = coastLines,
                islands = islands,
                segCount = sIdx,
                segN1 = segN1,
                segN2 = segN2,
                segClass = segClass,
                segOneway = segOneway,
                segIsRoundabout = segIsRoundabout,
                segNameIdx = segNameIdx,
                segWayId = segWayId,
                head = head,
                edgeFrom = edgeFrom,
                edgeTo = edgeTo,
                edgeNext = edgeNext,
                edgeDistM = edgeDistM,
                edgeClass = edgeClass,
                edgeWayId = edgeWayId,
                edgeNameIdx = edgeNameIdx,
                edgeWrongWay = edgeWrongWay,
                edgeIsRoundabout = edgeIsRoundabout,
                segGrid = segGrid,
                nodeGrid = nodeGrid,
                poiGrid = poiGrid
            )
        }
    }

    /** Collects nearby road segment indices around (lat, lon) within cell radius. */
    fun collectNearbySegments(lat: Double, lon: Double, cellRadius: Int = 1): IntArray {
        val baseGx = floor(lon / GRID_CELL_DEG).toInt()
        val baseGy = floor(lat / GRID_CELL_DEG).toInt()
        val seen = HashSet<Int>(64)
        for (dx in -cellRadius..cellRadius) {
            for (dy in -cellRadius..cellRadius) {
                val key = ((baseGx + dx).toLong() shl 32) or ((baseGy + dy).toLong() and 0xFFFFFFFFL)
                val segs = segGrid[key] ?: continue
                for (s in segs) seen.add(s)
            }
        }
        return seen.toIntArray()
    }

    fun findNearestNode(lat: Double, lon: Double): Int {
        val baseGx = floor(lon / GRID_CELL_DEG).toInt()
        val baseGy = floor(lat / GRID_CELL_DEG).toInt()
        var bestNode = -1
        var bestDist = Float.MAX_VALUE

        for (radius in 0..6) {
            for (dx in -radius..radius) {
                for (dy in -radius..radius) {
                    if (radius > 0 && abs(dx) < radius && abs(dy) < radius) continue
                    val key = ((baseGx + dx).toLong() shl 32) or ((baseGy + dy).toLong() and 0xFFFFFFFFL)
                    val nodes = nodeGrid[key] ?: continue
                    for (idx in nodes) {
                        val d = GeoMath.fastDistanceMeters(lat, lon, nodeLat[idx], nodeLon[idx])
                        if (d < bestDist) {
                            bestDist = d
                            bestNode = idx
                        }
                    }
                }
            }
            if (bestNode != -1) return bestNode
        }
        for (i in 0 until nodeCount) {
            val d = GeoMath.fastDistanceMeters(lat, lon, nodeLat[i], nodeLon[i])
            if (d < bestDist) {
                bestDist = d
                bestNode = i
            }
        }
        return bestNode
    }

    fun findNearestWayId(lat: Double, lon: Double): Long {
        val segs = collectNearbySegments(lat, lon, 1)
        var bestWay = -1L
        var bestDist = Float.MAX_VALUE
        for (s in segs) {
            val u = segN1[s]
            val v = segN2[s]
            val proj = GeoMath.projectOntoSegment(lat, lon, nodeLat[u], nodeLon[u], nodeLat[v], nodeLon[v])
            if (proj.distM < bestDist) {
                bestDist = proj.distM
                bestWay = segWayId[s]
            }
        }
        if (bestWay > 0L) return bestWay
        val node = findNearestNode(lat, lon)
        if (node < 0) return -1L
        val e = head[node]
        return if (e >= 0) edgeWayId[e] else -1L
    }
}
