/*
 * Look4Sat. Amateur radio satellite tracker and pass predictor.
 * Copyright (C) 2019-2026 Arty Bishop and contributors.
 *
 * Licensed under the GNU General Public License, version 3 or later.
 */
package com.rtbishop.look4sat.feature.map

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal object DxccOutlineGeometry {
    private const val MAINLAND_CHINA = "318"
    private const val HONG_KONG = "321"
    private const val EPSILON = 1e-9

    data class Point(val lon: Double, val lat: Double)
    data class Edge(val from: Point, val to: Point) {
        fun at(t: Double) = Point(
            from.lon + (to.lon - from.lon) * t,
            from.lat + (to.lat - from.lat) * t
        )
    }

    fun build(regions: List<AwardRegion>): Map<String, List<Edge>> {
        val hongKong = regions.firstOrNull { it.code == HONG_KONG }
            ?.rings.orEmpty().map(::ringEdges)
        val hongKongEdges = hongKong.flatten()
        return regions.associate { region ->
            val edges = region.rings.flatMap(::ringEdges)
            val eastCuts = edges.filter { it.onMeridian(180.0) }.map { it.latitudeSpan() }.toSet()
            val westCuts = edges.filter { it.onMeridian(-180.0) }.map { it.latitudeSpan() }.toSet()
            val seams = eastCuts intersect westCuts
            val outline = edges.filterNot { edge ->
                // Only matching artificial cuts on both sides of the same entity are hidden.
                // This does not remove a genuine, unpaired border along the meridian.
                (edge.onMeridian(180.0) || edge.onMeridian(-180.0)) && edge.latitudeSpan() in seams
            }.mapNotNull(::unwrapEdge)
            region.code to if (region.code == MAINLAND_CHINA && hongKongEdges.isNotEmpty()) {
                outline.flatMap { edge ->
                    // The coarser mainland coastline cuts across Hong Kong in the source data.
                    // Clip only its interior portions; Hong Kong draws its own outline separately.
                    clipOutside(edge, hongKong, hongKongEdges)
                }
            } else outline
        }
    }

    private fun ringEdges(ring: List<DoubleArray>): List<Edge> = ring.indices.mapNotNull { index ->
        val a = ring[index]
        val b = ring[(index + 1) % ring.size]
        if (a.contentEquals(b)) null else Edge(Point(a[0], a[1]), Point(b[0], b[1]))
    }

    private fun Edge.onMeridian(lon: Double) = from.lon == lon && to.lon == lon
    private fun Edge.latitudeSpan() = min(from.lat, to.lat) to max(from.lat, to.lat)

    private fun unwrapEdge(edge: Edge): Edge? {
        var lon = edge.to.lon
        while (lon - edge.from.lon > 180.0) lon -= 360.0
        while (edge.from.lon - lon > 180.0) lon += 360.0
        val to = Point(lon, edge.to.lat)
        return if (edge.from == to) null else Edge(edge.from, to)
    }

    private fun clipOutside(edge: Edge, rings: List<List<Edge>>, boundaries: List<Edge>): List<Edge> {
        val cuts = (boundaries.mapNotNull { crossingParameter(edge, it) } + listOf(0.0, 1.0)).sorted()
        return cuts.zipWithNext().mapNotNull { (left, right) ->
            if (right - left <= EPSILON || rings.any { strictlyInside(edge.at((left + right) / 2), it) }) {
                null
            } else {
                Edge(edge.at(left), edge.at(right))
            }
        }
    }

    private fun cross(ax: Double, ay: Double, bx: Double, by: Double) = ax * by - ay * bx

    private fun crossingParameter(edge: Edge, boundary: Edge): Double? {
        val rx = edge.to.lon - edge.from.lon
        val ry = edge.to.lat - edge.from.lat
        val sx = boundary.to.lon - boundary.from.lon
        val sy = boundary.to.lat - boundary.from.lat
        val det = cross(rx, ry, sx, sy)
        if (abs(det) < EPSILON) return null
        val qx = boundary.from.lon - edge.from.lon
        val qy = boundary.from.lat - edge.from.lat
        val t = cross(qx, qy, sx, sy) / det
        val u = cross(qx, qy, rx, ry) / det
        return t.takeIf { it > 0 && it < 1 && u >= -EPSILON && u <= 1 + EPSILON }
    }

    private fun strictlyInside(p: Point, ring: List<Edge>): Boolean {
        var inside = false
        for ((a, b) in ring) {
            val inBounds = p.lon >= min(a.lon, b.lon) - EPSILON && p.lon <= max(a.lon, b.lon) + EPSILON &&
                p.lat >= min(a.lat, b.lat) - EPSILON && p.lat <= max(a.lat, b.lat) + EPSILON
            if (inBounds && abs(cross(b.lon - a.lon, b.lat - a.lat, p.lon - a.lon, p.lat - a.lat)) < EPSILON) {
                return false // Coincident geographic borders are not interior.
            }
            if ((a.lat > p.lat) != (b.lat > p.lat) &&
                p.lon < a.lon + (b.lon - a.lon) * (p.lat - a.lat) / (b.lat - a.lat)) {
                inside = !inside
            }
        }
        return inside
    }
}
