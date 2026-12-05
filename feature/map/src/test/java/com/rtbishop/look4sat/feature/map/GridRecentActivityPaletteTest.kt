package com.rtbishop.look4sat.feature.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GridRecentActivityPaletteTest {

    private val today = requireNotNull(parseGridMasterUtcDate("2026-11-16"))

    @Test
    fun mapsEveryExactDayBoundaryToTheRequestedBand() {
        assertEquals(0, recentActivityTimeBand("2026-11-16", today))
        assertEquals(0, recentActivityTimeBand("2026-11-09", today))
        assertEquals(1, recentActivityTimeBand("2026-11-08", today))
        assertEquals(1, recentActivityTimeBand("2026-10-17", today))
        assertEquals(2, recentActivityTimeBand("2026-10-16", today))
        assertEquals(2, recentActivityTimeBand("2026-08-18", today))
        assertEquals(3, recentActivityTimeBand("2026-08-17", today))
        assertEquals(3, recentActivityTimeBand("2026-05-20", today))
        assertEquals(4, recentActivityTimeBand("2026-05-19", today))
        assertEquals(4, recentActivityTimeBand("2025-11-16", today))
        assertEquals(5, recentActivityTimeBand("2025-11-15", today))
    }

    @Test
    fun mapsThreeAndTenYearBoundariesUsingCalendarYears() {
        assertEquals(5, recentActivityTimeBand("2023-11-16", today))
        assertEquals(6, recentActivityTimeBand("2023-11-15", today))
        assertEquals(6, recentActivityTimeBand("2016-11-16", today))
        assertEquals(7, recentActivityTimeBand("2016-11-15", today))
    }

    @Test
    fun ignoresMissingMalformedAndFutureDates() {
        assertNull(recentActivityTimeBand(null, today))
        assertNull(recentActivityTimeBand("", today))
        assertNull(recentActivityTimeBand("2026-13-40", today))
        assertNull(recentActivityTimeBand("2026-11-17", today))
    }

    @Test
    fun parsesLeapDaysAndRejectsImpossibleDates() {
        assertEquals(5, recentActivityTimeBand("2024-11-16", today))
        assertNull(parseGridMasterUtcDate("2025-02-29"))
        assertNull(parseGridMasterUtcDate("2026-04-31"))
    }

    @Test
    fun bulkBandsPreserveSharedDatesInvalidDatesAndUtcDayTransitions() {
        val operators = mapOf(
            "JO31" to GridActivityRecentOperator("A", "2026-11-09"),
            "OL62" to GridActivityRecentOperator("B", "2026-11-09"),
            "OL61" to GridActivityRecentOperator("C", null),
            "OL60" to GridActivityRecentOperator("D", "bad"),
            "JO32" to GridActivityRecentOperator("E", "2026-11-17")
        )
        assertEquals(mapOf("JO31" to 0, "OL62" to 0), recentActivityBandsFor(operators, today))
        assertEquals(mapOf("JO31" to 1, "OL62" to 1, "JO32" to 0), recentActivityBandsFor(operators, today + 1))
    }

    @Test
    fun paletteMatchesTheEightRequestedHexColors() {
        assertEquals(0xFFF44336.toInt(), recentActivityTimePaletteColor(0))
        assertEquals(0xFFFF7043.toInt(), recentActivityTimePaletteColor(1))
        assertEquals(0xFFFFB74D.toInt(), recentActivityTimePaletteColor(2))
        assertEquals(0xFFC6DBEF.toInt(), recentActivityTimePaletteColor(3))
        assertEquals(0xFF9ECAE1.toInt(), recentActivityTimePaletteColor(4))
        assertEquals(0xFF6BAED6.toInt(), recentActivityTimePaletteColor(5))
        assertEquals(0xFF3182BD.toInt(), recentActivityTimePaletteColor(6))
        assertEquals(0xFF08519C.toInt(), recentActivityTimePaletteColor(7))
    }

    @Test
    fun mapFillOpacityMatchesExistingGridActivityOverlay() {
        assertEquals(110, GRID_ACTIVITY_FILL_ALPHA)
    }

    @Test
    fun selectedAgeBandIncludesMoreRecentBandsAndExcludesOlderBands() {
        assertEquals(true, isRecentActivityBandVisible(0, 5))
        assertEquals(true, isRecentActivityBandVisible(5, 5))
        assertEquals(false, isRecentActivityBandVisible(6, 5))
        assertEquals(false, isRecentActivityBandVisible(7, 5))
    }

    @Test
    fun tappingCurrentCutoffAgainRestoresAllBands() {
        assertEquals(RECENT_ACTIVITY_LAST_BAND, nextRecentActivityMaxBand(5, 5))
        assertEquals(RECENT_ACTIVITY_LAST_BAND, nextRecentActivityMaxBand(7, 7))
    }

    @Test
    fun selectingAnotherAgeBandMovesTheCutoff() {
        assertEquals(6, nextRecentActivityMaxBand(5, 6))
        assertEquals(3, nextRecentActivityMaxBand(7, 3))
    }
}
