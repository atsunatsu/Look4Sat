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

import java.time.Instant
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.roundToLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbitRegressionTest {
    private val zhuhai = GeoPos(22.27, 113.57)
    private val iss = OrbitalData("ISS", 24069.23963816, 15.49756209, 0.0005741,
        51.6418, 90.7424, 343.9724, 92.8274, 25544, 0.00025016)
    private val vanguard = OrbitalData("Vanguard", 179.78495062, 10.82419157, 0.1859667,
        34.2682, 348.7242, 331.7664, 19.3264, 5, 0.000028098)
    private val molniya = OrbitalData("Molniya", 6176.33215444, 2.00491383, 0.6877146,
        64.1586, 279.0717, 264.7651, 20.2257, 8195, 0.00011873)
    private val gps = OrbitalData("GPS", 6175.57071136, 2.00562768, 0.0048506,
        54.7298, 324.8098, 266.2640, 93.1663, 28129, 0.0001)

    private fun utc(value: String) = Instant.parse(value).toEpochMilli()

    private fun atEpoch(data: OrbitalData, minutes: Int = 0): Long =
        315446400000L + (data.epochDaynum * 86_400_000.0).roundToLong() + minutes * 60_000L

    private fun teme(pos: OrbitalPos): DoubleArray {
        val e2 = FLAT_FACT * (2.0 - FLAT_FACT)
        val sinLat = sin(pos.latitude)
        val n = EARTH_RADIUS / sqrt(1.0 - e2 * sinLat * sinLat)
        val xy = (n + pos.altitude) * cos(pos.latitude)
        return doubleArrayOf(xy * cos(pos.theta), xy * sin(pos.theta),
            ((1.0 - e2) * n + pos.altitude) * sinLat)
    }

    private fun assertPosition(actual: OrbitalPos, expected: DoubleArray, toleranceKm: Double) {
        val xyz = teme(actual)
        val error = sqrt(xyz.indices.sumOf { (xyz[it] - expected[it]) * (xyz[it] - expected[it]) })
        assertTrue("TEME position differs by $error km", error < toleranceKm)
    }

    // Vallado et al., AIAA 2006-6753, SGP4-VER.TLE / tcppver.out verification vectors.
    @Test fun vanguardTemeAndEccentricSpeed() {
        val pos = vanguard.getObject().getPosition(zhuhai, atEpoch(vanguard))
        assertPosition(pos, doubleArrayOf(7022.46529266, -1400.08296755, 0.03995155), 0.015)
        assertEquals(8.07382, pos.getOrbitalVelocity(), 0.00002)
    }

    @Test fun molniyaHalfDayResonanceAfterTwoDays() {
        val pos = molniya.getObject().getPosition(zhuhai, atEpoch(molniya, 2880))
        assertPosition(pos, doubleArrayOf(3417.20931586, -16038.79510665, 1894.74934058), 0.030)
    }

    @Test fun lowInclinationPeriodicTermsMatchVallado() {
        val satellite = OrbitalData("04632", 4031.91070959, 1.20231981, 0.1450506,
            11.4628, 273.1101, 207.6000, 143.9350, 4632, 0.0001)
        val pos = satellite.getObject().getPosition(zhuhai, atEpoch(satellite))
        assertPosition(pos, doubleArrayOf(2334.11450085, -41920.44035349, -0.03867437), 0.050)
    }

    @Test fun circularNearEarthElementsYieldFiniteState() {
        val sat = iss.copy(eccn = 0.0).getObject()
        val pos = sat.getPosition(zhuhai, atEpoch(iss))
        assertTrue(pos.getOrbitalVelocity() in 7.0..8.5)
        assertTrue(pos.distance > 0.0 && pos.elevation.isFinite() && pos.distanceRate.isFinite())
    }

    @Test fun elevationSearchNeverRewritesAlreadyPublishedPosition() {
        val sat = iss.getObject()
        val t = utc("2024-03-11T11:42:40Z")
        val pos = sat.getPosition(zhuhai, t)
        val before = pos.copy()
        sat.getElevation(zhuhai, t + 60_000)
        assertEquals(before, pos)
    }

    @Test fun deepSpaceResultsDoNotDependOnPreviousTimestamp() {
        val data = gps
        val t = atEpoch(data) + 60_000
        val expected = data.getObject().getFullPosition(zhuhai, t)
        val reused = data.getObject()
        reused.getFullPosition(zhuhai, t + 29 * 60_000)
        assertEquals(expected, reused.getFullPosition(zhuhai, t))
    }

    @Test fun findActualGpsPassWhenOrbitIsBelowHorizonAtQueryStart() {
        val start = utc("2006-06-24T13:42:00Z")
        val sat = gps.getObject()
        assertTrue(sat.getElevation(zhuhai, start) < 0)
        val window = sat.findHorizonWindows(zhuhai, start, start + 86_400_000L).single()
        assertTrue(window.hasRise && window.hasSet)
        assertTrue(window.start in utc("2006-06-25T02:36:00Z")..utc("2006-06-25T02:38:00Z"))
        assertTrue(window.end in utc("2006-06-25T10:00:00Z")..utc("2006-06-25T10:02:00Z"))
    }

    @Test fun refinesTheIssPeakRatherThanChoosingAThirtySecondSample() {
        val start = utc("2024-03-11T11:35:00Z")
        val sat = iss.getObject()
        val window = sat.findHorizonWindows(zhuhai, start, start + 900_000L).single()
        val peak = sat.findElevationPeak(zhuhai, window)
        assertEquals(84.8, peak.radians * RAD2DEG, 0.1)
        assertTrue(peak.time in utc("2024-03-11T11:42:39Z")..utc("2024-03-11T11:42:42Z"))
    }

    @Test fun zhuhaiSapporoCommonWindowIsFoundWithoutSamplingTheirIntersection() {
        val sat = iss.getObject()
        val start = utc("2024-03-11T13:20:00Z")
        val end = start + 3_600_000
        val sapporo = GeoPos(43.06, 141.35)
        val window = intersectHorizonWindows(
            sat.findHorizonWindows(zhuhai, start, end),
            sat.findHorizonWindows(sapporo, start, end),
            start, end
        ).single()
        assertTrue(window.start in utc("2024-03-11T13:23:02Z")..utc("2024-03-11T13:23:04Z"))
        assertTrue(window.end in utc("2024-03-11T13:23:17Z")..utc("2024-03-11T13:23:19Z"))
    }

    @Test fun nearEquatorialSynchronousPropagationRemainsAccurate() {
        val geo = OrbitalData("28626", 6176.46683397, 1.00270176, 0.0000335,
            0.0019, 286.9433, 13.7918, 55.6504, 28626, 0.0001)
        val pos = geo.getObject().getFullPosition(zhuhai, atEpoch(geo, 1440))
        assertPosition(pos, doubleArrayOf(42119.96263499, -1925.77567263, -0.19827433), 0.06)
    }

    @Test fun bracketsGrazingWindowBetweenAllNegativeCoarseSamples() {
        val windows = searchHorizonWindows(0, 60_000, 30_000, 60_000) { t ->
            val offsetSeconds = (t - 12_000) / 1000.0
            0.0005 - offsetSeconds * offsetSeconds * 0.0001
        }
        val window = windows.single()
        assertTrue(window.start in 9_700L..9_900L)
        assertTrue(window.end in 14_100L..14_300L)
    }

    @Test fun unbracketedContinuousVisibilityDoesNotClaimRiseOrSet() {
        val window = searchHorizonWindows(60_000, 120_000, 30_000, 120_000) { 0.5 }.single()
        assertTrue(!window.hasRise && !window.hasSet)
    }
}
