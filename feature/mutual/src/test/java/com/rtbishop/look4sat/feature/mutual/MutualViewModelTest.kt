/*
 * Look4Sat-BA7OPF. Amateur radio satellite tracker and pass predictor.
 * Copyright (C) 2026 BA7OPF.
 * Based on Look4Sat by Arty Bishop and contributors.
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
import com.rtbishop.look4sat.core.domain.predict.OrbitalObject
import com.rtbishop.look4sat.core.domain.predict.OrbitalPass
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MutualViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    /**
     * ViewModel wired to fakes and a test dispatcher that shares the runTest
     * scheduler, so [advanceUntilIdle] deterministically drains both the
     * viewModelScope (Main) queue and the compute dispatcher.
     */
    private fun TestScope.createVm(
        satellites: List<OrbitalObject> = emptyList(),
        passes: List<OrbitalPass> = emptyList(),
        position: GeoPos = TestOrbits.GUANGZHOU,
        nowMillis: () -> Long = { TestOrbits.FIXTURE_BASE }
    ): MutualViewModel = MutualViewModel(
        satelliteRepo = FakeSatelliteRepo(satellites, passes),
        settingsRepo = FakeSettingsRepo(position),
        computeDispatcher = StandardTestDispatcher(mainDispatcherRule.dispatcher.scheduler),
        // Pin the clock to the fixture base so results never depend on wall time.
        nowMillis = nowMillis
    )

    private fun TestScope.queryAndSettle(vm: MutualViewModel) {
        vm.queryMutualPasses()
        advanceUntilIdle()
    }

    @Test
    fun `old search result keeps both observers and horizons after editing inputs`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm(satellites = listOf(TestOrbits.ISS))
        vm.onStationBGrid("OL73")
        queryAndSettle(vm)
        val result = vm.uiState.value.mutualPasses.first()
        val original = result.toRadarData("A", "B")
        vm.onStationAGrid("FN31")
        vm.onStationBGrid("IO91")
        val afterEdit = vm.uiState.value.mutualPasses.first().toRadarData("A", "B")

        assertEquals(original, afterEdit)
        assertEquals("OL73", afterEdit.stationBGrid)
        assertEquals(23.13, afterEdit.stationALatitude!!, 1e-9)
        assertEquals(114.0 + 1, afterEdit.stationBLongitude!!, 1e-9)
        val local = afterEdit.stationAWindow!!
        val remote = afterEdit.stationBWindow!!
        assertTrue(local.start <= result.startTime && local.end >= result.endTime)
        assertTrue(remote.start <= result.startTime && remote.end >= result.endTime)
    }

    // ---------------------------------------------------------------- init

    @Test
    fun `init prefills station A with the current position`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm(position = TestOrbits.GUANGZHOU)
        val state = vm.uiState.value

        assertEquals("23.1300", state.stationALat)
        assertEquals("113.2600", state.stationALon)
        assertEquals(6, state.stationAGrid.length)
        assertTrue(state.stationAGrid.startsWith("OL63"))
        assertTrue(state.stationAGrid.uppercase() == state.stationAGrid)
        assertEquals(0.0, state.stationAMinElev, 0.0)
    }

    // ------------------------------------------------------- station input

    @Test
    fun `entering latitude recomputes the maidenhead grid`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm(position = TestOrbits.SHENZHEN) // station A pre-filled with SZ
        vm.onStationALat("23.5")

        // 23.5N 114.06E -> field OL, square 73 (Shenzhen), subsquare AM
        assertEquals("OL73AM", vm.uiState.value.stationAGrid)
        // raw input string is stored verbatim, not reformatted
        assertEquals("23.5", vm.uiState.value.stationALat)
    }

    @Test
    fun `entering longitude recomputes the maidenhead grid`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm(position = TestOrbits.GUANGZHOU)
        vm.onStationALon("113.5")

        // 23.13N 113.5E -> Guangzhou field OL63, subsquare SD
        assertEquals("OL63SD", vm.uiState.value.stationAGrid)
        // raw input string is stored verbatim, not reformatted
        assertEquals("113.5", vm.uiState.value.stationALon)
    }

    @Test
    fun `entering a lowercase grid normalises to uppercase and updates lat lon`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm(position = TestOrbits.NEW_YORK)
        vm.onStationAGrid("ol63")

        val state = vm.uiState.value
        // The grid is normalised to upper case on input (Bug fix: raw input
        // used to be stored verbatim, e.g. "ol63" stayed lowercase).
        assertEquals("OL63", state.stationAGrid)
        // 4-char grid resolves to the square centre
        assertEquals(23.5, state.stationALat.toDouble(), 1e-9)
        assertEquals(113.0, state.stationALon.toDouble(), 1e-9)
    }

    @Test
    fun `partial grid edits retain coordinate text but invalidate the search`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm(position = TestOrbits.GUANGZHOU)
        vm.onStationAGrid("ZZ99") // Invalid Maidenhead field letters.

        assertEquals("ZZ99", vm.uiState.value.stationAGrid)
        assertEquals("23.1300", vm.uiState.value.stationALat)
        assertEquals("113.2600", vm.uiState.value.stationALon)
        assertTrue(vm.uiState.value.stationAGridInvalid)
        vm.onStationAGrid("OL63")
        assertFalse(vm.uiState.value.stationAGridInvalid)
    }

    @Test
    fun `invalid grid can be replaced by manually entered precise coordinates`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm(position = TestOrbits.GUANGZHOU)
        vm.onStationAGrid("OL63P")
        assertTrue(vm.uiState.value.stationAGridInvalid)
        vm.onStationALat("22.54321")
        vm.onStationALon("113.12345")
        assertFalse(vm.uiState.value.stationAGridInvalid)
        assertEquals("22.54321", vm.uiState.value.stationALat)
        assertEquals("113.12345", vm.uiState.value.stationALon)
    }

    @Test
    fun `use current position restores station A from settings`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm(position = TestOrbits.GUANGZHOU)
        vm.onStationALat("10.0")
        vm.onStationALon("20.0")
        assertNotEquals("23.1300", vm.uiState.value.stationALat)

        vm.onUseCurrentPosition()

        val state = vm.uiState.value
        assertEquals("23.1300", state.stationALat)
        assertEquals("113.2600", state.stationALon)
        assertTrue(state.stationAGrid.startsWith("OL63"))
    }

    @Test
    fun `editing longitude also clears an invalid partial grid state`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm(position = TestOrbits.GUANGZHOU)
        vm.onStationBGrid("OL63P")
        assertTrue(vm.uiState.value.stationBGridInvalid)
        vm.onStationBLat("22.5")
        vm.onStationBGrid("OL63P")
        assertTrue(vm.uiState.value.stationBGridInvalid)
        vm.onStationBLon("114.01")
        assertFalse(vm.uiState.value.stationBGridInvalid)
        assertEquals("114.01", vm.uiState.value.stationBLon)
    }

    @Test
    fun `station B independent from station A`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm()
        vm.onStationBLat("22.54")
        vm.onStationBLon("114.06")

        // 22.54N 114.06E is Shenzhen: OL72 field (lon square 7, lat square 2)
        assertEquals("OL72", vm.uiState.value.stationBGrid.take(4))
        assertTrue(vm.uiState.value.stationBGrid.length == 6)
    }

    @Test
    fun `short Zhuhai Sapporo geometric overlap survives coarse station searches`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        fun utc(value: String) = java.time.Instant.parse(value).toEpochMilli()
        val start = utc("2024-03-11T13:20:00Z")
        val vm = createVm(satellites = listOf(TestOrbits.ISS), position = GeoPos(22.27, 113.57), nowMillis = { start })
        vm.onStationBLat("43.06")
        vm.onStationBLon("141.35")
        vm.onStationAMinElev(0.0)
        vm.onStationBMinElev(0.0)
        vm.onHoursAhead(1)
        queryAndSettle(vm)
        val pass = vm.uiState.value.mutualPasses.single()
        assertTrue(pass.startTime in utc("2024-03-11T13:23:02Z")..utc("2024-03-11T13:23:04Z"))
        assertTrue(pass.endTime in utc("2024-03-11T13:23:17Z")..utc("2024-03-11T13:23:19Z"))
    }

    @Test
    fun `Zhuhai Tokyo qualify by individual peaks within the geometric window`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        fun utc(value: String) = java.time.Instant.parse(value).toEpochMilli()
        val start = utc("2024-03-09T11:35:00Z")
        val vm = createVm(satellites = listOf(TestOrbits.ISS), position = GeoPos(22.27, 113.57), nowMillis = { start })
        vm.onStationBLat("35.68")
        vm.onStationBLon("139.69")
        vm.onStationAMinElev(10.0)
        vm.onStationBMinElev(10.0)
        vm.onHoursAhead(1)
        queryAndSettle(vm)
        val pass = vm.uiState.value.mutualPasses.single()
        assertTrue(pass.maxElevationA > 10.0 && pass.maxElevationB > 10.0)
        assertTrue(pass.elevationSamples.all { (_, both) -> minOf(both.first, both.second) < 10.0 })
        assertTrue(pass.startTime in utc("2024-03-09T11:43:44Z")..utc("2024-03-09T11:43:46Z"))
    }

    // ------------------------------------------------------ query: errors

    @Test
    fun `query with invalid coordinates sets an error and does not search`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm(satellites = listOf(TestOrbits.ISS), passes = TestOrbits.findPassWindows())
        vm.onStationAGrid("ZZ99")
        vm.onStationBGrid("ZZ99")

        queryAndSettle(vm)

        val state = vm.uiState.value
        assertTrue(state.errorMessage != null)
        assertFalse(state.hasSearched)
        assertFalse(state.isCalculating)
        assertTrue(state.mutualPasses.isEmpty())
    }

    @Test
    fun `query with no satellites sets an error`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm(satellites = emptyList())
        vm.onStationBGrid("OL62")

        queryAndSettle(vm)

        assertEquals(
            "No satellite data. Select satellites from the list first.",
            vm.uiState.value.errorMessage
        )
    }

    @Test
    fun `query with thresholds above the maximum reports no mutual passes`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm(satellites = listOf(TestOrbits.ISS), passes = emptyList())
        vm.onStationBGrid("OL62")
        vm.onStationAMinElev(89.0)
        vm.onStationBMinElev(89.0)
        vm.onHoursAhead(2)

        queryAndSettle(vm)

        val state = vm.uiState.value
        assertFalse(state.isCalculating)
        assertEquals("No mutual passes found (1 satellite).", state.errorMessage)
    }

    // --------------------------------------------------- query: happy path

    @Test
    fun `query finds mutual passes with independent pass search`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val windows = TestOrbits.findPassWindows(hoursAhead = 12)
        assertTrue("test fixture must produce ISS passes over Guangzhou", windows.isNotEmpty())

        val vm = createVm(
            satellites = listOf(TestOrbits.ISS),
            passes = windows
        )
        vm.onStationBGrid("OL62")
        vm.onHoursAhead(12)

        queryAndSettle(vm)

        val state = vm.uiState.value
        assertNull(state.errorMessage)
        assertTrue(state.hasSearched)
        assertFalse(state.isCalculating)
        assertTrue("expected at least one mutual pass", state.mutualPasses.isNotEmpty())
        assertTrue(state.mutualPasses.all { it.catNum == 25544 })
        assertTrue(state.mutualPasses.all { it.name == "ISS (ZARYA)" })
        // AOS/LOS within the searched horizon
        val now = TestOrbits.FIXTURE_BASE
        assertTrue(state.mutualPasses.all { it.startTime >= now - 120_000L })
        assertTrue(state.mutualPasses.all { it.endTime <= now + 12 * 3600_000L + 120_000L })
    }

    @Test
    fun `query results are sorted by start time even when input is shuffled`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        // A 24h horizon reliably yields several windows per satellite (ISS +
        // staggered variant), guaranteeing >= 2 distinct passes.
        val windows = TestOrbits.findPassWindows(hoursAhead = 24) +
            TestOrbits.findPassWindows(sat = TestOrbits.ISS_VARIANT, hoursAhead = 24)
        assertTrue("fixture must produce at least two windows", windows.size >= 2)

        val shuffled = windows.shuffled(Random(42))
        val vm = createVm(
            satellites = listOf(TestOrbits.ISS, TestOrbits.ISS_VARIANT),
            passes = shuffled
        )
        vm.onStationBGrid("OL62")
        vm.onHoursAhead(24)

        queryAndSettle(vm)

        val starts = vm.uiState.value.mutualPasses.map { it.startTime }
        assertEquals(starts.sorted(), starts)
        // Refined AOS must not drift far from the coarse window
        val byAos = windows.associateBy { it.aosTime }
        vm.uiState.value.mutualPasses.forEach { mp ->
            assertTrue("refined AOS ${mp.startTime} near a coarse AOS", byAos.keys.any { kotlin.math.abs(it - mp.startTime) < 5 * 60_000L })
        }
    }

    @Test
    fun `matching results ignore the main pass page elevation filter`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val allPasses = TestOrbits.findPassWindows(hoursAhead = 24)
        assertTrue("fixture must produce several pass windows", allPasses.size >= 2)

        // Simulate the main Passes page excluding low-peak-elevation windows.
        val threshold = allPasses.map { it.maxElevation }.sorted()[allPasses.size / 2]
        val filteredMainPasses = allPasses.filter { it.maxElevation > threshold }
        assertTrue("elevation filter must retain some passes", filteredMainPasses.isNotEmpty())
        assertTrue("elevation filter must remove some passes", filteredMainPasses.size < allPasses.size)

        val allPassesVm = createVm(satellites = listOf(TestOrbits.ISS), passes = allPasses)
        allPassesVm.onStationBGrid("OL62")
        allPassesVm.onHoursAhead(24)
        queryAndSettle(allPassesVm)

        val filteredPassesVm = createVm(satellites = listOf(TestOrbits.ISS), passes = filteredMainPasses)
        filteredPassesVm.onStationBGrid("OL62")
        filteredPassesVm.onHoursAhead(24)
        queryAndSettle(filteredPassesVm)

        val allResults = allPassesVm.uiState.value.mutualPasses.map { it.startTime to it.endTime }
        val filteredResults = filteredPassesVm.uiState.value.mutualPasses.map { it.startTime to it.endTime }

        assertTrue("fixture must produce multiple mutual passes", allResults.size >= 2)
        assertEquals(allResults, filteredResults)
    }

    @Test
    fun `query includes a mutual pass already in progress`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val stationB = GeoPos(23.0, 113.0) // center of grid OL62
        val passWindows = TestOrbits.findPassWindows(hoursAhead = 24)
        val activeTime = passWindows.asSequence()
            .flatMap { pass ->
                generateSequence(pass.aosTime + 60_000L) { it + 30_000L }
                    .takeWhile { it < pass.losTime }
            }
            .first { time ->
                TestOrbits.ISS.getElevation(TestOrbits.GUANGZHOU, time) > 0.0 &&
                    TestOrbits.ISS.getElevation(stationB, time) > 0.0
            }

        val vm = createVm(
            satellites = listOf(TestOrbits.ISS),
            passes = emptyList(),
            nowMillis = { activeTime }
        )
        vm.onStationBGrid("OL62")
        vm.onHoursAhead(12)
        queryAndSettle(vm)

        assertTrue(
            "an active mutual pass should remain in the results",
            vm.uiState.value.mutualPasses.any { it.startTime < activeTime && it.endTime > activeTime }
        )
    }

    // ---------------------------------------------- independent search

    @Test
    fun `query finds mutual passes when main pass list is empty`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        // Two satellites (ISS + staggered variant) raise the odds of a window
        // within the searched horizon while keeping the search realistic.
        val vm = createVm(
            satellites = listOf(TestOrbits.ISS, TestOrbits.ISS_VARIANT),
            passes = emptyList()
        )
        vm.onStationBGrid("OL62")
        vm.onHoursAhead(12)

        queryAndSettle(vm)

        val state = vm.uiState.value
        assertFalse(state.isCalculating)
        assertTrue(state.hasSearched)
        // GZ + SZ are ~100km apart: a 12h ISS window must yield at least one mutual pass
        assertNull(state.errorMessage)
        assertTrue("independent search should find mutual passes", state.mutualPasses.isNotEmpty())
    }

    @Test
    fun `query over antipodal stations finds no mutual passes`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm(satellites = listOf(TestOrbits.ISS), passes = emptyList())
        vm.onStationBLat("40.71")
        vm.onStationBLon("-74.01")
        vm.onHoursAhead(2)

        queryAndSettle(vm)

        val state = vm.uiState.value
        assertFalse(state.isCalculating)
        assertTrue(state.mutualPasses.isEmpty())
        assertTrue(state.errorMessage != null)
    }

    // -------------------------------------------------------------- misc

    @Test
    fun `clearError resets the error message`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm()
        vm.onStationAGrid("ZZ99")
        vm.onStationBGrid("ZZ99")
        queryAndSettle(vm)
        assertTrue(vm.uiState.value.errorMessage != null)

        vm.clearError()

        assertNull(vm.uiState.value.errorMessage)
    }

    @Test
    fun `requery keeps scroll position and stale results while running`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val windows = TestOrbits.findPassWindows()
        assertTrue("fixture must produce ISS windows", windows.isNotEmpty())
        val vm = createVm(
            satellites = listOf(TestOrbits.ISS),
            passes = windows
        )
        vm.onStationBGrid("OL62")
        queryAndSettle(vm)
        assertTrue("fixture must yield passes", vm.uiState.value.mutualPasses.isNotEmpty())

        // The user scrolled into the results; the snapshotFlow write-back has
        // stored this position in the VM.
        vm.listScrollIndex = 4
        vm.listScrollOffset = 137

        // Re-run the query from the match page ("query" button).
        vm.queryMutualPasses()

        // While the query runs, the old results stay on screen (the list keeps
        // its height, so the scroll position is not clamped away)...
        assertTrue("stale results kept while calculating", vm.uiState.value.mutualPasses.isNotEmpty())
        // ...and the scroll position must not be reset to the top.
        assertEquals(4, vm.listScrollIndex)
        assertEquals(137, vm.listScrollOffset)

        advanceUntilIdle()
        assertFalse(vm.uiState.value.isCalculating)
        assertTrue("fresh results replace the stale ones", vm.uiState.value.mutualPasses.isNotEmpty())
        // Position intact after the query settled.
        assertEquals(4, vm.listScrollIndex)
        assertEquals(137, vm.listScrollOffset)
    }

    // --------------------------------------------- transponder filters (AMSAT)

    @Test
    fun `both filters off sets an error and does not search`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val windows = TestOrbits.findPassWindows()
        val vm = createVm(satellites = listOf(TestOrbits.ISS), passes = windows)
        vm.onStationBGrid("OL62")
        vm.onFilterFM(false)
        vm.onFilterLinear(false)

        queryAndSettle(vm)

        assertEquals(
            "Select at least one transponder type (FM / Linear) to run the match.",
            vm.uiState.value.errorMessage
        )
        assertFalse(vm.uiState.value.hasSearched)
    }

    @Test
    fun `hardcoded AMSAT filter restricts results to listed catnums`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val windows = TestOrbits.findPassWindows(hoursAhead = 24) +
            TestOrbits.findPassWindows(sat = TestOrbits.ISS_VARIANT, hoursAhead = 24)
        assertTrue("fixture must produce windows", windows.isNotEmpty())
        // ISS (25544) is on the hardcoded FM list (Sources.amSatFmCatnums);
        // ISS_VARIANT (25545) is not.
        val vm = createVm(
            satellites = listOf(TestOrbits.ISS, TestOrbits.ISS_VARIANT),
            passes = windows
        )
        vm.onStationBGrid("OL62")
        vm.onHoursAhead(24)

        queryAndSettle(vm)

        val state = vm.uiState.value
        assertNull(state.errorMessage)
        assertTrue(state.mutualPasses.isNotEmpty())
        assertTrue("only hardcoded FM-listed satellites should appear", state.mutualPasses.all { it.catNum == 25544 })
    }

    @Test
    fun `turning FM off excludes FM-listed satellites under Linear filter`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val windows = TestOrbits.findPassWindows(hoursAhead = 24) +
            TestOrbits.findPassWindows(sat = TestOrbits.ISS_VARIANT, hoursAhead = 24)
        // ISS (25544) is on the hardcoded FM list but NOT on the hardcoded
        // Linear list; with FM off and Linear on, no satellite passes.
        val vm = createVm(
            satellites = listOf(TestOrbits.ISS, TestOrbits.ISS_VARIANT),
            passes = windows
        )
        vm.onStationBGrid("OL62")
        vm.onHoursAhead(24)
        vm.onFilterFM(false)

        queryAndSettle(vm)

        val state = vm.uiState.value
        // 空结果会设置 "No mutual passes found" 提示, 这是正常行为而非筛选错误.
        assertTrue(state.mutualPasses.isEmpty())
    }
    @Test
    fun `swiping right focuses one satellite and swiping left clears the focus`() = runTest(mainDispatcherRule.dispatcher.scheduler) {
        val vm = createVm(satellites = listOf(TestOrbits.ISS))

        vm.onSelectPass(3)
        vm.onFocusCatNum(TestOrbits.ISS.data.catnum)

        assertEquals(TestOrbits.ISS.data.catnum, vm.uiState.value.focusedCatNum)
        assertEquals("changing satellite focus collapses expanded pass", -1, vm.uiState.value.selectedPassIndex)

        vm.onSelectPass(0)
        vm.onClearFocus()

        assertNull(vm.uiState.value.focusedCatNum)
        assertEquals("clearing satellite focus collapses expanded pass", -1, vm.uiState.value.selectedPassIndex)
    }

}