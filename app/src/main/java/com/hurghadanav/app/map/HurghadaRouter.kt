package com.hurghadanav.app.map

import com.hurghadanav.app.data.LatLon
import com.hurghadanav.app.data.NavRoute
import com.hurghadanav.app.data.RouteManeuver
import com.hurghadanav.app.data.TurnType
import com.hurghadanav.app.util.GeoMath
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.roundToInt

object HurghadaRouter {

    private class OpenNode(val idx: Int, val fScore: Float) : Comparable<OpenNode> {
        override fun compareTo(other: OpenNode): Int = fScore.compareTo(other.fScore)
    }

    private data class StartSeed(
        val targetNode: Int,
        val entryEdgeIdx: Int,
        val projPoint: LatLon,
        val seedCost: Float,
        val remDistM: Float
    )

    fun computeRoute(
        map: HurghadaMapData,
        startLat: Double,
        startLon: Double,
        endLat: Double,
        endLon: Double,
        destinationName: String,
        avoidedWayIds: Set<Long>,
        startBearing: Float = -1f,
        hasReliableHeading: Boolean = false
    ): NavRoute? {
        runAStar(
            map, startLat, startLon, endLat, endLon, destinationName,
            avoidedWayIds, startBearing, hasReliableHeading, allowWrongWayFallback = false
        )?.let { return it }

        return runAStar(
            map, startLat, startLon, endLat, endLon, destinationName,
            avoidedWayIds, startBearing, hasReliableHeading, allowWrongWayFallback = true
        )
    }

    /**
     * Finds best forward-aligned directed edges near the rider so divided dual-carriageways
     * NEVER snap to the opposite lane and skip a roundabout!
     */
    private fun findStartSeeds(
        map: HurghadaMapData,
        startLat: Double,
        startLon: Double,
        startBearing: Float,
        hasReliableHeading: Boolean,
        allowWrongWayFallback: Boolean
    ): List<StartSeed> {
        val segs = map.collectNearbySegments(startLat, startLon, 1)
        val candidates = ArrayList<StartSeed>()

        fun evaluateDirected(u: Int, v: Int, segLen: Float, wrongWay: Boolean) {
            if (wrongWay && !allowWrongWayFallback) return
            val proj = GeoMath.projectOntoSegment(
                startLat, startLon,
                map.nodeLat[u], map.nodeLon[u],
                map.nodeLat[v], map.nodeLon[v]
            )
            if (proj.distM > 65f) return

            var edgeIdx = -1
            var e = map.head[u]
            while (e != -1) {
                if (map.edgeTo[e] == v) { edgeIdx = e; break }
                e = map.edgeNext[e]
            }
            if (edgeIdx == -1) return

            val edgeBearing = GeoMath.bearingDegrees(map.nodeLat[u], map.nodeLon[u], map.nodeLat[v], map.nodeLon[v])
            var dirPenalty = 0f
            if (startBearing >= 0f) {
                val diff = abs(GeoMath.angleDelta(startBearing, edgeBearing))
                dirPenalty = when {
                    diff > 110f -> if (hasReliableHeading) 260f else 110f
                    diff > 70f -> if (hasReliableHeading) 65f else 30f
                    diff < 35f -> -8f
                    else -> 0f
                }
            }
            val remToV = ((1.0 - proj.t) * segLen).toFloat().coerceAtLeast(0f)
            val wrongWayPen = if (wrongWay) 400f else 0f
            val alleyPen = if (map.edgeClass[edgeIdx].toInt() >= 5) 35f else 0f
            val cost = (proj.distM * 2.6f + remToV + dirPenalty + wrongWayPen + alleyPen).coerceAtLeast(0f)
            candidates.add(StartSeed(v, edgeIdx, LatLon(proj.projLat, proj.projLon), cost, remToV))
        }

        for (s in segs) {
            val u = map.segN1[s]
            val v = map.segN2[s]
            val segLen = GeoMath.fastDistanceMeters(map.nodeLat[u], map.nodeLon[u], map.nodeLat[v], map.nodeLon[v]).coerceAtLeast(1f)
            val ow = map.segOneway[s].toInt()
            when (ow) {
                1 -> {
                    evaluateDirected(u, v, segLen, wrongWay = false)
                    evaluateDirected(v, u, segLen, wrongWay = true)
                }
                -1 -> {
                    evaluateDirected(v, u, segLen, wrongWay = false)
                    evaluateDirected(u, v, segLen, wrongWay = true)
                }
                else -> {
                    evaluateDirected(u, v, segLen, wrongWay = false)
                    evaluateDirected(v, u, segLen, wrongWay = false)
                }
            }
        }

        candidates.sortBy { it.seedCost }
        if (candidates.isNotEmpty()) {
            val best = candidates.first().seedCost
            return candidates.filter { it.seedCost <= best + 45f }.take(4)
        }

        val fallbackNode = map.findNearestNode(startLat, startLon)
        return if (fallbackNode >= 0) {
            listOf(StartSeed(fallbackNode, -1, LatLon(map.nodeLat[fallbackNode], map.nodeLon[fallbackNode]), 0f, 0f))
        } else {
            emptyList()
        }
    }

    private fun findBestEndNode(map: HurghadaMapData, endLat: Double, endLon: Double): Int {
        val segs = map.collectNearbySegments(endLat, endLon, 1)
        var bestNode = -1
        var bestScore = Float.MAX_VALUE
        for (s in segs) {
            val u = map.segN1[s]
            val v = map.segN2[s]
            val proj = GeoMath.projectOntoSegment(endLat, endLon, map.nodeLat[u], map.nodeLon[u], map.nodeLat[v], map.nodeLon[v])
            val alleyBias = if (map.segClass[s].toInt() >= 5) 18f else 0f
            val score = proj.distM + alleyBias
            if (score < bestScore) {
                bestScore = score
                bestNode = if (proj.t < 0.5) u else v
            }
        }
        return if (bestNode >= 0) bestNode else map.findNearestNode(endLat, endLon)
    }

    private fun runAStar(
        map: HurghadaMapData,
        startLat: Double,
        startLon: Double,
        endLat: Double,
        endLon: Double,
        destinationName: String,
        avoidedWayIds: Set<Long>,
        startBearing: Float,
        hasReliableHeading: Boolean,
        allowWrongWayFallback: Boolean
    ): NavRoute? {
        val seeds = findStartSeeds(map, startLat, startLon, startBearing, hasReliableHeading, allowWrongWayFallback)
        val endNode = findBestEndNode(map, endLat, endLon)
        if (seeds.isEmpty() || endNode < 0) return null

        val n = map.nodeCount
        val gScore = FloatArray(n) { Float.POSITIVE_INFINITY }
        val parentNode = IntArray(n) { -1 }
        val parentEdge = IntArray(n) { -1 }
        val seedForNode = HashMap<Int, StartSeed>()
        val closed = BooleanArray(n)

        val goalLat = map.nodeLat[endNode]
        val goalLon = map.nodeLon[endNode]

        val pq = PriorityQueue<OpenNode>(256)
        for (sd in seeds) {
            if (sd.seedCost < gScore[sd.targetNode]) {
                gScore[sd.targetNode] = sd.seedCost
                seedForNode[sd.targetNode] = sd
                pq.add(OpenNode(sd.targetNode, sd.seedCost + heuristic(map, sd.targetNode, goalLat, goalLon)))
            }
        }

        var found = false
        while (pq.isNotEmpty()) {
            val cur = pq.poll() ?: break
            val u = cur.idx
            if (closed[u]) continue
            if (u == endNode) {
                found = true
                break
            }
            closed[u] = true

            val prevEdge = parentEdge[u]
            val prevNode = parentNode[u]
            val inBearing = if (prevNode != -1) {
                GeoMath.bearingDegrees(map.nodeLat[prevNode], map.nodeLon[prevNode], map.nodeLat[u], map.nodeLon[u])
            } else -1f

            var e = map.head[u]
            while (e != -1) {
                val isWrong = map.edgeWrongWay[e]
                if (!isWrong || allowWrongWayFallback) {
                    val v = map.edgeTo[e]
                    if (!closed[v]) {
                        var mult = edgeMultiplier(map.edgeClass[e], map.edgeWayId[e], avoidedWayIds)
                        if (isWrong) mult *= 14.0f

                        // Smooth turn penalty to discourage zigzagging through residential grids
                        var turnPenalty = 0f
                        if (inBearing >= 0f && !map.edgeIsRoundabout[e] && (prevEdge == -1 || !map.edgeIsRoundabout[prevEdge])) {
                            val outBearing = GeoMath.bearingDegrees(map.nodeLat[u], map.nodeLon[u], map.nodeLat[v], map.nodeLon[v])
                            val delta = abs(GeoMath.angleDelta(inBearing, outBearing))
                            turnPenalty = when {
                                delta >= 135f -> 45f
                                delta >= 60f -> 14f
                                else -> 0f
                            }
                        }

                        val tentativeG = gScore[u] + map.edgeDistM[e] * mult + turnPenalty
                        if (tentativeG < gScore[v]) {
                            gScore[v] = tentativeG
                            parentNode[v] = u
                            parentEdge[v] = e
                            val f = tentativeG + heuristic(map, v, goalLat, goalLon)
                            pq.add(OpenNode(v, f))
                        }
                    }
                }
                e = map.edgeNext[e]
            }
        }

        if (!found) return null

        val revNodes = ArrayList<Int>()
        val revEdges = ArrayList<Int>()
        var cur = endNode
        while (cur != -1) {
            revNodes.add(cur)
            val pe = parentEdge[cur]
            if (pe != -1) revEdges.add(pe)
            cur = parentNode[cur]
        }
        revNodes.reverse()
        revEdges.reverse()

        val winningSeed = seedForNode[revNodes.first()]
        val nodeIndices = revNodes.toIntArray()
        val points = ArrayList<LatLon>(nodeIndices.size + 2)
        val segWayIdsList = ArrayList<Long>(nodeIndices.size + 2)

        var leadInM = 0f
        if (winningSeed != null && winningSeed.remDistM > 2f) {
            points.add(winningSeed.projPoint)
            leadInM = winningSeed.remDistM
            val entryWid = if (winningSeed.entryEdgeIdx >= 0) map.edgeWayId[winningSeed.entryEdgeIdx] else -1L
            segWayIdsList.add(entryWid)
        }
        for (i in nodeIndices.indices) {
            val idx = nodeIndices[i]
            points.add(LatLon(map.nodeLat[idx], map.nodeLon[idx]))
            if (i < revEdges.size) {
                segWayIdsList.add(map.edgeWayId[revEdges[i]])
            }
        }

        val tailDist = GeoMath.fastDistanceMeters(goalLat, goalLon, endLat, endLon)
        val hasTail = tailDist in 3f..120f
        if (hasTail) {
            points.add(LatLon(endLat, endLon))
            segWayIdsList.add(if (revEdges.isNotEmpty()) map.edgeWayId[revEdges.last()] else -1L)
        }

        val cumDist = FloatArray(nodeIndices.size)
        cumDist[0] = leadInM
        var estSeconds = 0f
        if (leadInM > 0f) {
            val leadClass = if (winningSeed != null && winningSeed.entryEdgeIdx >= 0) {
                map.edgeClass[winningSeed.entryEdgeIdx].toInt()
            } else 3
            estSeconds += leadInM / speedMpsForClass(leadClass)
        }
        for (i in 0 until revEdges.size) {
            val edgeIdx = revEdges[i]
            val d = map.edgeDistM[edgeIdx]
            cumDist[i + 1] = cumDist[i] + d
            estSeconds += d / speedMpsForClass(map.edgeClass[edgeIdx].toInt())
        }

        val finalTailM = if (hasTail) tailDist else 0f
        val totalDistM = cumDist.last() + finalTailM
        if (finalTailM > 0f) {
            estSeconds += finalTailM / speedMpsForClass(4)
        }

        val maneuvers = buildManeuvers(
            map = map,
            nodeIndices = nodeIndices,
            edges = revEdges,
            cumDist = cumDist,
            totalDistM = totalDistM,
            winningSeed = winningSeed,
            destinationName = destinationName,
            goalLat = if (hasTail) endLat else goalLat,
            goalLon = if (hasTail) endLon else goalLon
        )
        // Add ~4 seconds per turn/roundabout maneuver for realistic urban ETA
        val turnSeconds = (maneuvers.size - 1).coerceAtLeast(0) * 4f
        val estMin = ((estSeconds + turnSeconds) / 60f).roundToInt().coerceAtLeast(1)

        return NavRoute(
            nodeIndices = nodeIndices,
            points = points,
            totalDistanceM = totalDistM,
            estimatedMinutes = estMin,
            maneuvers = maneuvers,
            destinationName = destinationName,
            segmentWayIds = segWayIdsList.toLongArray()
        )
    }

    private fun speedMpsForClass(roadClass: Int): Float = when (roadClass) {
        1 -> 52f / 3.6f // Primary / Highways
        2 -> 42f / 3.6f // Secondary
        3 -> 32f / 3.6f // Tertiary
        4 -> 22f / 3.6f // Residential
        else -> 14f / 3.6f // Living streets / service alleys
    }

    private fun buildManeuvers(
        map: HurghadaMapData,
        nodeIndices: IntArray,
        edges: List<Int>,
        cumDist: FloatArray,
        totalDistM: Float,
        winningSeed: StartSeed?,
        destinationName: String,
        goalLat: Double,
        goalLon: Double
    ): List<RouteManeuver> {
        val maneuvers = ArrayList<RouteManeuver>()
        val edgeCount = edges.size
        if (edgeCount == 0) {
            maneuvers.add(RouteManeuver(nodeIndices.last(), goalLat, goalLon, TurnType.ARRIVED, destinationName, totalDistM))
            return maneuvers
        }

        fun bearingBack(nodePos: Int): Float {
            var k = nodePos
            var acc = 0f
            while (k > 0 && acc < 22f) {
                acc += map.edgeDistM[edges[k - 1]]
                k--
            }
            if (k == nodePos && winningSeed != null) {
                return GeoMath.bearingDegrees(
                    winningSeed.projPoint.lat, winningSeed.projPoint.lon,
                    map.nodeLat[nodeIndices[nodePos]], map.nodeLon[nodeIndices[nodePos]]
                )
            }
            return GeoMath.bearingDegrees(
                map.nodeLat[nodeIndices[k]], map.nodeLon[nodeIndices[k]],
                map.nodeLat[nodeIndices[nodePos]], map.nodeLon[nodeIndices[nodePos]]
            )
        }

        fun bearingForward(nodePos: Int): Float {
            var k = nodePos
            var acc = 0f
            while (k < edgeCount && acc < 22f) {
                acc += map.edgeDistM[edges[k]]
                k++
            }
            return GeoMath.bearingDegrees(
                map.nodeLat[nodeIndices[nodePos]], map.nodeLon[nodeIndices[nodePos]],
                map.nodeLat[nodeIndices[k]], map.nodeLon[nodeIndices[k]]
            )
        }

        var i = 0
        var lastManeuverDist = -100f

        while (i < edgeCount) {
            // 1. Roundabout detection: collapse entire roundabout loop into ONE clear Arabic instruction
            if (map.edgeIsRoundabout[edges[i]]) {
                val enterNodePos = i
                var rbEnd = i
                var exitsPassed = 0
                while (rbEnd < edgeCount && map.edgeIsRoundabout[edges[rbEnd]]) {
                    val rbNode = nodeIndices[rbEnd + 1]
                    var hasExit = false
                    var e = map.head[rbNode]
                    while (e != -1) {
                        if (!map.edgeWrongWay[e] && !map.edgeIsRoundabout[e]) {
                            hasExit = true
                            break
                        }
                        e = map.edgeNext[e]
                    }
                    if (hasExit) exitsPassed++
                    rbEnd++
                }
                val exitNum = exitsPassed.coerceAtLeast(1)
                val inBearing = bearingBack(enterNodePos)
                val outBearing = if (rbEnd < edgeCount) bearingForward(rbEnd) else bearingBack(rbEnd)
                val netDelta = GeoMath.angleDelta(inBearing, outBearing)

                val rbTurn = when {
                    abs(netDelta) >= 135f -> TurnType.ROUNDABOUT_UTURN
                    netDelta >= 35f -> TurnType.ROUNDABOUT_RIGHT
                    netDelta <= -35f -> TurnType.ROUNDABOUT_LEFT
                    else -> TurnType.ROUNDABOUT_STRAIGHT
                }
                val rbName = map.names.getOrElse(map.edgeNameIdx[edges[enterNodePos]]) { "" }.ifBlank {
                    if (rbEnd < edgeCount) map.names.getOrElse(map.edgeNameIdx[edges[rbEnd]]) { "" } else ""
                }
                val enterNode = nodeIndices[enterNodePos]
                maneuvers.add(
                    RouteManeuver(
                        nodeIdx = enterNode,
                        lat = map.nodeLat[enterNode],
                        lon = map.nodeLon[enterNode],
                        turnType = rbTurn,
                        streetName = rbName,
                        distanceFromStartM = cumDist[enterNodePos],
                        exitNumber = exitNum
                    )
                )
                lastManeuverDist = cumDist[rbEnd]
                i = rbEnd
                continue
            }

            // 2. Normal intersection turn check (avoids false "turn" cues on smooth road curves)
            if (i > 0 && (cumDist[i] - lastManeuverDist) >= 22f) {
                val u = nodeIndices[i]
                var legalOutCount = 0
                var e = map.head[u]
                while (e != -1) {
                    if (!map.edgeWrongWay[e]) legalOutCount++
                    e = map.edgeNext[e]
                }

                val bIn = bearingBack(i)
                val bOut = bearingForward(i)
                val delta = GeoMath.angleDelta(bIn, bOut)
                val absDelta = abs(delta)

                val isIntersection = legalOutCount >= 3 || map.edgeNameIdx[edges[i]] != map.edgeNameIdx[edges[i - 1]]
                val turnType = when {
                    absDelta >= 135f -> TurnType.UTURN
                    isIntersection && delta >= 52f -> TurnType.RIGHT
                    isIntersection && delta <= -52f -> TurnType.LEFT
                    !isIntersection && delta >= 72f -> TurnType.RIGHT
                    !isIntersection && delta <= -72f -> TurnType.LEFT
                    isIntersection && delta >= 30f -> TurnType.SLIGHT_RIGHT
                    isIntersection && delta <= -30f -> TurnType.SLIGHT_LEFT
                    else -> null
                }

                if (turnType != null) {
                    val stName = map.names.getOrElse(map.edgeNameIdx[edges[i]]) { "" }
                    maneuvers.add(
                        RouteManeuver(
                            nodeIdx = u,
                            lat = map.nodeLat[u],
                            lon = map.nodeLon[u],
                            turnType = turnType,
                            streetName = stName,
                            distanceFromStartM = cumDist[i]
                        )
                    )
                    lastManeuverDist = cumDist[i]
                }
            }
            i++
        }

        maneuvers.add(
            RouteManeuver(
                nodeIdx = nodeIndices.last(),
                lat = goalLat,
                lon = goalLon,
                turnType = TurnType.ARRIVED,
                streetName = destinationName,
                distanceFromStartM = totalDistM
            )
        )
        return maneuvers
    }

    private fun heuristic(map: HurghadaMapData, node: Int, goalLat: Double, goalLon: Double): Float {
        return 0.98f * GeoMath.fastDistanceMeters(map.nodeLat[node], map.nodeLon[node], goalLat, goalLon)
    }

    private fun edgeMultiplier(roadClass: Byte, wayId: Long, avoidedWayIds: Set<Long>): Float {
        var m = when (roadClass.toInt()) {
            1 -> 1.00f
            2 -> 1.02f
            3 -> 1.05f
            4 -> 1.15f
            else -> 3.20f
        }
        if (avoidedWayIds.contains(wayId)) {
            m *= 25.0f
        }
        return m
    }
}
