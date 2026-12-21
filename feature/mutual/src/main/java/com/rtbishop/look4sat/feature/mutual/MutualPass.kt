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
package com.rtbishop.look4sat.feature.mutual

import com.rtbishop.look4sat.core.domain.predict.GeoPos
import com.rtbishop.look4sat.core.domain.predict.HorizonIntersection
import com.rtbishop.look4sat.core.domain.repository.MutualPassData
import com.rtbishop.look4sat.core.domain.repository.TrackSampleData

/**
 * A mutual pass where a satellite is visible from two stations simultaneously.
 *
 * @param catNum Satellite catalog number
 * @param name Satellite name
 * @param startTime Common AOS time (millis)
 * @param endTime Common LOS time (millis)
 * @param maxElevationA Peak elevation for station A
 * @param maxElevationB Peak elevation for station B
 * @param elevationSamples List of (time, (elevationA, elevationB)) pairs
 * @param trackSamples List of radar-track samples (azimuth/elevation for both stations, degrees)
 */
data class MutualPass(
    val catNum: Int,
    val name: String,
    val startTime: Long,
    val endTime: Long,
    val maxElevationA: Double,
    val maxElevationB: Double,
    val elevationSamples: List<Pair<Long, Pair<Double, Double>>>,
    val trackSamples: List<TrackSample> = emptyList(),
    val stationA: GeoPos? = null,
    val stationB: GeoPos? = null,
    val stationBGrid: String = "",
    val horizons: HorizonIntersection? = null
)

internal fun MutualPass.toRadarData(labelA: String, labelB: String): MutualPassData = MutualPassData(
    samples = elevationSamples,
    trackSamples = trackSamples.map {
        TrackSampleData(it.time, it.azimuthA, it.elevationA, it.azimuthB, it.elevationB)
    },
    startTime = startTime,
    endTime = endTime,
    maxElev = maxOf(maxElevationA, maxElevationB, 10.0),
    labelA = labelA,
    labelB = labelB,
    stationBGrid = stationBGrid,
    stationBLatitude = stationB?.latitude,
    stationBLongitude = stationB?.longitude,
    stationBAltitude = stationB?.altitude ?: 0.0,
    stationALatitude = stationA?.latitude,
    stationALongitude = stationA?.longitude,
    stationAAltitude = stationA?.altitude ?: 0.0,
    stationAWindow = horizons?.stationA,
    stationBWindow = horizons?.stationB
)

/**
 * One radar-track sample: satellite position as seen from both stations.
 * All angles are in degrees.
 */
data class TrackSample(
    val time: Long,
    val azimuthA: Double,
    val elevationA: Double,
    val azimuthB: Double,
    val elevationB: Double
)

/** Earliest common pass that has not ended yet (currently active or upcoming). */
internal fun nextUpcomingMutualPass(passes: List<MutualPass>, nowMs: Long): MutualPass? =
    passes.asSequence()
        .filter { it.endTime > nowMs }
        .minByOrNull { it.startTime }

/** Select the overlap with the radar's specific satellite pass, never another upcoming pass. */
internal fun mutualPassForRadar(
    passes: List<MutualPass>, catNum: Int, aos: Long, los: Long
): MutualPass? = passes.asSequence()
    .filter { it.catNum == catNum && it.startTime < los && it.endTime > aos }
    .maxByOrNull { minOf(it.endTime, los) - maxOf(it.startTime, aos) }

/**
 * Applies the optional swipe-to-focus filter while preserving each pass's index
 * in the unfiltered result list (used to keep expanded-card selection stable).
 */
internal fun visibleMutualPasses(
    passes: List<MutualPass>,
    focusedCatNum: Int?
): List<Pair<Int, MutualPass>> =
    passes.mapIndexed { index, pass -> index to pass }
        .filter { (_, pass) -> focusedCatNum == null || pass.catNum == focusedCatNum }

/**
 * Refine an AOS (rising edge) or LOS (falling edge) at one-second resolution.
 * Coarse times can lie on either side of the horizon; in particular an AOS
 * estimate can fall *after* the LOS of a short pass. Never mistake the nearer
 * LOS for the requested AOS merely because both are visibility transitions.
 *
 * Search backwards first for AOS, towards the expected LOS for a visible
 * coarse sample, and backwards for an already-below-horizon LOS. Fall back to
 * the other direction when necessary. The returned timestamp is always an
 * above-horizon sample, so the chart cannot extend below 0°.
 *
 * Returns null if there is no crossing of the requested type within 70 seconds
 * in either search direction.
 */
internal fun refineMutualHorizonEdge(
    approxTime: Long,
    stepMs: Long,
    goingUp: Boolean,
    isMutuallyVisible: (Long) -> Boolean
): Long? {
    if (stepMs <= 0L) return null
    val steps = (70_000L / stepMs).toInt()
    if (steps == 0) return null

    fun search(direction: Long): Long? {
        var time = approxTime
        var visible = isMutuallyVisible(time)
        repeat(steps) {
            val next = time + direction
            val nextVisible = isMutuallyVisible(next)
            // Visibility transitions are classified in chronological order,
            // regardless of whether the search itself is running backwards.
            val before = if (direction > 0L) visible else nextVisible
            val after = if (direction > 0L) nextVisible else visible
            if (before != after && after == goingUp) {
                return if (visible) time else next
            }
            time = next
            visible = nextVisible
        }
        return null
    }

    val firstDirection = when {
        goingUp -> -stepMs
        isMutuallyVisible(approxTime) -> stepMs
        else -> -stepMs
    }
    return search(firstDirection) ?: search(-firstDirection)
}

