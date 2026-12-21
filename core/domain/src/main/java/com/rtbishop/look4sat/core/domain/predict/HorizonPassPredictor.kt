/*
 * Look4Sat. Amateur radio satellite tracker and pass predictor.
 * Copyright (C) 2019-2026 Arty Bishop and contributors.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.rtbishop.look4sat.core.domain.predict

import kotlin.math.roundToLong

/**
 * Apparent geometric visibility (no refraction or terrain). If a rise or set cannot be
 * bracketed within one additional orbit, its endpoint is a search bound, not an event.
 */
data class HorizonWindow(
    val start: Long,
    val end: Long,
    val hasRise: Boolean,
    val hasSet: Boolean
)

data class ElevationPeak(val time: Long, val radians: Double)

/**
 * Single-station search. Work is bounded by the requested interval plus at most one
 * orbit (capped at two days) in either direction to retain complete ongoing passes.
 */
fun OrbitalObject.findHorizonWindows(pos: GeoPos, start: Long, end: Long): List<HorizonWindow> {
    val period = data.orbitalPeriod
    if (!period.isFinite() || period <= 0.0 || !willBeSeen(pos)) return emptyList()
    val step = if (data.isDeepSpace) 120_000L else 30_000L
    val padding = (period * 60_000.0).roundToLong().coerceIn(step, 172_800_000L)
    return searchHorizonWindows(start, end, step, padding) { getElevation(pos, it) }
}

internal fun searchHorizonWindows(
    start: Long,
    end: Long,
    step: Long,
    padding: Long,
    elevation: (Long) -> Double
): List<HorizonWindow> {
    if (end <= start) return emptyList()
    // Align to the Unix clock, not to the time the refresh button was pressed.
    val alignedStart = start - Math.floorMod(start, step)
    var searchStart = alignedStart - step
    val startLimit = searchStart - padding
    while (searchStart > startLimit && elevation(searchStart) > 0.0) searchStart -= step
    val searchEnd = end + step
    val endLimit = searchEnd + padding
    var left = ElevationPeak(searchStart, elevation(searchStart))
    var middle = ElevationPeak(searchStart + step, elevation(searchStart + step))
    var rise = left.time
    var hasRise = false
    var inside = left.radians > 0.0
    val windows = mutableListOf<HorizonWindow>()

    fun addWindow(set: Long, hasSet: Boolean) {
        if (set > start && rise < end && set > rise) windows.add(HorizonWindow(rise, set, hasRise, hasSet))
    }

    fun consider(a: ElevationPeak, b: ElevationPeak) {
        if (!a.radians.isFinite() || !b.radians.isFinite()) {
            // A failed propagation cannot be treated as a horizon crossing.
            inside = false
            return
        }
        if (a.radians <= 0.0 && b.radians > 0.0) {
            rise = refineHorizonEdge(a.time, b.time, true, elevation)
            hasRise = true
            inside = true
        } else if (a.radians > 0.0 && b.radians <= 0.0 && inside) {
            addWindow(refineHorizonEdge(a.time, b.time, false, elevation), true)
            inside = false
        }
    }

    consider(left, middle)
    while (middle.time < searchEnd || (inside && middle.time < endLimit)) {
        val right = ElevationPeak(middle.time + step, elevation(middle.time + step))
        if (left.radians <= 0 && middle.radians <= 0 && right.radians <= 0 &&
            middle.radians >= left.radians && middle.radians >= right.radians &&
            (middle.radians > left.radians || middle.radians > right.radians)
        ) {
            // A grazing pass may peak above the horizon between two negative samples.
            val peak = refineElevationPeak(left.time, right.time, elevation)
            if (peak.radians > 0.0) {
                rise = refineHorizonEdge(left.time, peak.time, true, elevation)
                hasRise = true
                addWindow(refineHorizonEdge(peak.time, right.time, false, elevation), true)
            }
        }
        consider(middle, right)
        left = middle
        middle = right
    }
    if (inside) addWindow(middle.time, false)
    return windows
}

private fun refineHorizonEdge(
    start: Long,
    end: Long,
    rising: Boolean,
    elevation: (Long) -> Double
): Long {
    var lo = start
    var hi = end
    while (hi - lo > 100L) {
        val mid = lo + (hi - lo) / 2
        val above = elevation(mid) > 0.0
        if (above == rising) hi = mid else lo = mid
    }
    return if (rising) hi else lo
}

/** Elevation maximum, including the ends and all local maxima bracketed by the scan. */
fun OrbitalObject.findElevationPeak(pos: GeoPos, window: HorizonWindow): ElevationPeak {
    val step = if (data.isDeepSpace) 120_000L else 30_000L
    val elevation: (Long) -> Double = { getElevation(pos, it) }
    var left = ElevationPeak(window.start, elevation(window.start))
    var best = left
    val next = minOf(left.time + step, window.end)
    var middle = ElevationPeak(next, elevation(next))
    if (middle.radians > best.radians) best = middle
    while (middle.time < window.end) {
        val t = minOf(middle.time + step, window.end)
        val right = ElevationPeak(t, elevation(t))
        if (middle.radians >= left.radians && middle.radians >= right.radians &&
            (middle.radians > left.radians || middle.radians > right.radians)
        ) {
            val peak = refineElevationPeak(left.time, right.time, elevation)
            if (peak.radians > best.radians) best = peak
        }
        if (right.radians > best.radians) best = right
        left = middle
        middle = right
    }
    // In windows shorter than a sample step there is no discrete interior sample.
    if (window.end - window.start <= step) {
        val peak = refineElevationPeak(window.start, window.end, elevation)
        if (peak.radians > best.radians) best = peak
    }
    return best
}

private fun refineElevationPeak(start: Long, end: Long, elevation: (Long) -> Double): ElevationPeak {
    var lo = start
    var hi = end
    while (hi - lo > 100L) {
        val m1 = lo + (hi - lo) / 3
        val m2 = hi - (hi - lo) / 3
        if (elevation(m1) < elevation(m2)) lo = m1 else hi = m2
    }
    val midpoint = lo + (hi - lo) / 2
    return ElevationPeak(midpoint, elevation(midpoint))
}

data class HorizonIntersection(
    val common: HorizonWindow,
    val stationA: HorizonWindow,
    val stationB: HorizonWindow
)

/** Intersect geometric windows without sampling their (potentially very short) overlap. */
fun intersectHorizonWindows(
    stationA: List<HorizonWindow>,
    stationB: List<HorizonWindow>,
    start: Long,
    end: Long
): List<HorizonWindow> = intersectStationHorizons(stationA, stationB, start, end).map { it.common }

/** Keep each observer's original AOS/LOS instead of inferring it from the shared interval. */
fun intersectStationHorizons(
    stationA: List<HorizonWindow>,
    stationB: List<HorizonWindow>,
    start: Long,
    end: Long
): List<HorizonIntersection> = buildList {
    var i = 0
    var j = 0
    while (i < stationA.size && j < stationB.size) {
        val a = stationA[i]
        val b = stationB[j]
        val lo = maxOf(a.start, b.start)
        val hi = minOf(a.end, b.end)
        if (hi > lo && lo < end && hi > start) {
            val rise = (a.start == lo && a.hasRise) || (b.start == lo && b.hasRise)
            val set = (a.end == hi && a.hasSet) || (b.end == hi && b.hasSet)
            val common = HorizonWindow(if (rise) lo else maxOf(lo, start), if (set) hi else minOf(hi, end), rise, set)
            if (common.end > common.start) add(HorizonIntersection(common, a, b))
        }
        if (a.end <= b.end) i++
        if (b.end <= a.end) j++
    }
}
