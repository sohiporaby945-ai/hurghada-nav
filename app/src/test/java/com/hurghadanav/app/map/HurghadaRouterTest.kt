package com.hurghadanav.app.map

import com.hurghadanav.app.data.TurnType
import com.hurghadanav.app.util.GeoMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HurghadaRouterTest {

    private class EdgeDef(val u: Int, val v: Int, val rc: Byte, val wayId: Long, val nameIdx: Int, val oneway: Byte = 0, val rb: Boolean = false)

    private fun buildMap(coords: List<Pair<Double, Double>>, names: Array<String>, edges: List<EdgeDef>): HurghadaMapData {
        val n = coords.size
        val nodeLat = DoubleArray(n) { coords[it].first }
        val nodeLon = DoubleArray(n) { coords[it].second }
        val head = IntArray(n) { -1 }

        val segCount = edges.size
        val totalDir = segCount * 2

        val segN1 = IntArray(segCount)
        val segN2 = IntArray(segCount)
        val segClass = ByteArray(segCount)
        val segOneway = ByteArray(segCount)
        val segIsRb = BooleanArray(segCount)
        val segNameIdx = IntArray(segCount)
        val segWayId = LongArray(segCount)

        val edgeFrom = IntArray(totalDir)
        val edgeTo = IntArray(totalDir)
        val edgeNext = IntArray(totalDir)
        val edgeDistM = FloatArray(totalDir)
        val edgeClass = ByteArray(totalDir)
        val edgeWayId = LongArray(totalDir)
        val edgeNameIdx = IntArray(totalDir)
        val edgeWrongWay = BooleanArray(totalDir)
        val edgeIsRb = BooleanArray(totalDir)

        val segBuckets = HashMap<Long, ArrayList<Int>>()
        val nodeBuckets = HashMap<Long, ArrayList<Int>>()
        for (i in 0 until n) {
            nodeBuckets.getOrPut(HurghadaMapData.cellKey(nodeLat[i], nodeLon[i])) { ArrayList() }.add(i)
        }

        var eIdx = 0
        fun addDir(u: Int, v: Int, dist: Float, rc: Byte, wid: Long, nIdx: Int, wrong: Boolean, rb: Boolean) {
            edgeFrom[eIdx] = u
            edgeTo[eIdx] = v
            edgeDistM[eIdx] = dist
            edgeClass[eIdx] = rc
            edgeWayId[eIdx] = wid
            edgeNameIdx[eIdx] = nIdx
            edgeWrongWay[eIdx] = wrong
            edgeIsRb[eIdx] = rb
            edgeNext[eIdx] = head[u]
            head[u] = eIdx
            eIdx++
        }

        for ((sIdx, ed) in edges.withIndex()) {
            val d = GeoMath.fastDistanceMeters(nodeLat[ed.u], nodeLon[ed.u], nodeLat[ed.v], nodeLon[ed.v]).coerceAtLeast(1f)
            segN1[sIdx] = ed.u
            segN2[sIdx] = ed.v
            segClass[sIdx] = ed.rc
            segOneway[sIdx] = ed.oneway
            segIsRb[sIdx] = ed.rb
            segNameIdx[sIdx] = ed.nameIdx
            segWayId[sIdx] = ed.wayId
            segBuckets.getOrPut(HurghadaMapData.cellKey(nodeLat[ed.u], nodeLon[ed.u])) { ArrayList() }.add(sIdx)
            segBuckets.getOrPut(HurghadaMapData.cellKey(nodeLat[ed.v], nodeLon[ed.v])) { ArrayList() }.add(sIdx)

            when (ed.oneway.toInt()) {
                1 -> {
                    addDir(ed.u, ed.v, d, ed.rc, ed.wayId, ed.nameIdx, false, ed.rb)
                    addDir(ed.v, ed.u, d, ed.rc, ed.wayId, ed.nameIdx, true, ed.rb)
                }
                else -> {
                    addDir(ed.u, ed.v, d, ed.rc, ed.wayId, ed.nameIdx, false, ed.rb)
                    addDir(ed.v, ed.u, d, ed.rc, ed.wayId, ed.nameIdx, false, ed.rb)
                }
            }
        }

        return HurghadaMapData(
            nodeCount = n,
            nodeLat = nodeLat,
            nodeLon = nodeLon,
            names = names,
            pois = emptyList(),
            districts = emptyList(),
            coastLines = emptyList(),
            islands = emptyList(),
            segCount = segCount,
            segN1 = segN1,
            segN2 = segN2,
            segClass = segClass,
            segOneway = segOneway,
            segIsRoundabout = segIsRb,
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
            edgeIsRoundabout = edgeIsRb,
            segGrid = segBuckets.mapValuesTo(HashMap()) { it.value.distinct().toIntArray() },
            nodeGrid = nodeBuckets.mapValuesTo(HashMap()) { it.value.toIntArray() },
            poiGrid = HashMap()
        )
    }

    @Test
    fun computeRoute_avoidsBlockedWayAndPopulatesSegmentWayIds() {
        // Direct primary way (100): 0 -> 1
        // Detour secondary ways (200, 201): 0 -> 2 -> 1
        val coords = listOf(
            27.2500 to 33.8100, // 0
            27.2500 to 33.8120, // 1
            27.2510 to 33.8110  // 2
        )
        val map = buildMap(
            coords,
            arrayOf("", "شارع مباشر", "شارع بديل"),
            listOf(
                EdgeDef(0, 1, 1, 100L, 1),
                EdgeDef(0, 2, 2, 200L, 2),
                EdgeDef(2, 1, 2, 201L, 2)
            )
        )

        val direct = HurghadaRouter.computeRoute(map, 27.2500, 33.8100, 27.2500, 33.8120, "الهدف", emptySet())
        assertNotNull(direct)
        assertTrue(direct!!.segmentWayIds.contains(100L))

        val detour = HurghadaRouter.computeRoute(map, 27.2500, 33.8100, 27.2500, 33.8120, "الهدف", setOf(100L))
        assertNotNull(detour)
        assertTrue(detour!!.segmentWayIds.contains(200L))
        assertTrue(detour.segmentWayIds.none { it == 100L })
    }

    @Test
    fun computeRoute_collapsesRoundaboutIntoSingleManeuver() {
        // Approach: 0 -> 1 (south to north)
        // Roundabout loop: 1 -> 2 (exit east to 5), 2 -> 3 (exit north to 4)
        val coords = listOf(
            27.2500 to 33.8100, // 0 start
            27.2510 to 33.8100, // 1 rb entry
            27.2512 to 33.8103, // 2 rb east exit node
            27.2515 to 33.8100, // 3 rb north exit node
            27.2525 to 33.8100, // 4 north goal
            27.2512 to 33.8112  // 5 east side street
        )
        val map = buildMap(
            coords,
            arrayOf("", "الطريق الرئيسي", "ميدان الدهار"),
            listOf(
                EdgeDef(0, 1, 1, 10L, 1, oneway = 1),
                EdgeDef(1, 2, 1, 20L, 2, oneway = 1, rb = true),
                EdgeDef(2, 3, 1, 20L, 2, oneway = 1, rb = true),
                EdgeDef(3, 4, 1, 30L, 1, oneway = 1),
                EdgeDef(2, 5, 2, 40L, 1, oneway = 1)
            )
        )

        val route = HurghadaRouter.computeRoute(map, 27.2500, 33.8100, 27.2525, 33.8100, "الشمال", emptySet())
        assertNotNull(route)
        val rbManeuvers = route!!.maneuvers.filter {
            it.turnType == TurnType.ROUNDABOUT_STRAIGHT ||
                it.turnType == TurnType.ROUNDABOUT_RIGHT ||
                it.turnType == TurnType.ROUNDABOUT_LEFT ||
                it.turnType == TurnType.ROUNDABOUT_UTURN
        }
        assertEquals(1, rbManeuvers.size)
        assertEquals(2, rbManeuvers.first().exitNumber)
        assertEquals(TurnType.ROUNDABOUT_STRAIGHT, rbManeuvers.first().turnType)
    }

    @Test
    fun computeRoute_respectsOneWayAndAvoidsWrongWayWhenLegalExists() {
        // 0 -> 1 is oneway=1 from 1 -> 0 (wrong way going 0 -> 1), legal detour 0 -> 2 -> 1
        val coords = listOf(
            27.2500 to 33.8100, // 0
            27.2500 to 33.8115, // 1
            27.2508 to 33.8108  // 2
        )
        val map = buildMap(
            coords,
            arrayOf("", "اتجاه واحد", "طريق قانوني"),
            listOf(
                EdgeDef(1, 0, 1, 10L, 1, oneway = 1),
                EdgeDef(0, 2, 2, 20L, 2, oneway = 0),
                EdgeDef(2, 1, 2, 21L, 2, oneway = 0)
            )
        )

        val route = HurghadaRouter.computeRoute(map, 27.2500, 33.8100, 27.2500, 33.8115, "الهدف", emptySet())
        assertNotNull(route)
        assertTrue(route!!.nodeIndices.contains(2))
    }
}
