package com.rtbishop.look4sat.feature.radar

import com.rtbishop.look4sat.core.domain.predict.HorizonWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadarCountdownTest {
    @Test
    fun upcomingChangesToInProgressAtAos() {
        val aos = 120_000L
        val los = 660_000L
        assertEquals(RadarPassPhase.UPCOMING, radarCountdown(false, aos, los, 119_000L).phase)
        assertEquals("00:00:01", radarCountdown(false, aos, los, 119_000L).time)
        assertEquals(RadarPassPhase.IN_PROGRESS, radarCountdown(false, aos, los, aos).phase)
        assertEquals("00:09:00", radarCountdown(false, aos, los, aos).time)
    }

    @Test
    fun completedPassIsNeverReportedAsStillInProgress() {
        val aos = 120_000L
        val los = 660_000L
        assertEquals(RadarPassPhase.IN_PROGRESS, radarCountdown(false, aos, los, los - 1L).phase)
        val atLos = radarCountdown(false, aos, los, los)
        assertEquals(RadarPassPhase.ENDED, atLos.phase)
        assertEquals("00:00:00", atLos.time)
        assertTrue(atLos.isEnded)
        assertFalse(atLos.isAos)
        assertEquals(RadarPassPhase.ENDED, radarCountdown(false, aos, los, los + 60_000L).phase)
    }

    @Test
    fun matchedRadarTimerFollowsLocalVisibilityRatherThanMutualOverlap() {
        // The match begins after our AOS and ends before our LOS. Radar track
        // and timer must still agree that our pass is in progress at 500 s.
        val mutualStart = 240_000L
        val mutualEnd = 480_000L
        val local = HorizonWindow(120_000L, 660_000L, true, true)
        val window = matchedRadarHorizon(local, mutualStart, mutualEnd)
        val timer = radarCountdown(false, window.start, window.end, 500_000L, window.hasRise, window.hasSet)
        assertEquals(RadarPassPhase.IN_PROGRESS, timer.phase)
        assertEquals("00:02:40", timer.time)
    }

    @Test
    fun partialWindowsDoNotClaimAnUnconfirmedBoundary() {
        val aos = 120_000L
        val los = 660_000L
        val beforeSearchStart = radarCountdown(false, aos, los, aos - 1, hasAos = false, hasLos = true)
        assertEquals(RadarPassPhase.IN_PROGRESS, beforeSearchStart.phase)
        assertFalse(beforeSearchStart.isAos)
        val afterSearchEnd = radarCountdown(false, aos, los, los + 1, hasAos = true, hasLos = false)
        assertFalse(afterSearchEnd.isEnded)
        assertEquals("—", afterSearchEnd.time)
    }

    @Test
    fun deepSpaceDoesNotClaimAosOrEnded() {
        val timer = radarCountdown(true, 0L, 100L, 10_000L)
        assertEquals(RadarPassPhase.DEEP_SPACE, timer.phase)
        assertFalse(timer.isAos)
        assertFalse(timer.isEnded)
        assertEquals("—", timer.time)
    }
}
