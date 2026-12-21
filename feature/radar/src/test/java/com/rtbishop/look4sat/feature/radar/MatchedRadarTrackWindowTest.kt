package com.rtbishop.look4sat.feature.radar

import com.rtbishop.look4sat.core.domain.predict.GeoPos
import com.rtbishop.look4sat.core.domain.predict.HorizonWindow
import com.rtbishop.look4sat.core.domain.repository.MutualPassData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchedRadarTrackWindowTest {
    @Test
    fun keepsBothRealEndpointsOfALongStationPass() {
        val hour = 3_600_000L
        val local = HorizonWindow(8 * hour, 12 * hour, true, true)
        val remote = HorizonWindow(10 * hour, 10 * hour + hour / 3, true, true)
        assertEquals(local, matchedRadarHorizon(local, remote.start, remote.end))
        assertEquals(remote, matchedRadarHorizon(remote, remote.start, remote.end))
    }

    @Test
    fun commonBoundsNeverBecomeStationEventsWhenMetadataIsMissing() {
        val commonStart = 240_000L
        val commonEnd = 480_000L
        val limited = HorizonWindow(260_000L, 480_000L, true, true)
        val unknown = HorizonWindow(commonStart, commonEnd, false, false)
        assertEquals(unknown, matchedRadarHorizon(null, commonStart, commonEnd))
        assertEquals(unknown, matchedRadarHorizon(limited, commonStart, commonEnd))
    }

    @Test
    fun oppositeStationDotDisappearsAtItsOwnLosNotAtMutualEnd() {
        val remote = HorizonWindow(120_000L, 660_000L, true, true)
        val window = matchedRadarHorizon(remote, 240_000L, 480_000L)
        val remoteWindow = window.start to window.end
        assertTrue(isWithinMatchedRadarWindow(480_000L, remoteWindow))
        assertTrue(isWithinMatchedRadarWindow(600_000L, remoteWindow))
        assertTrue(!isWithinMatchedRadarWindow(660_000L, remoteWindow))
        assertTrue(!isWithinMatchedRadarWindow(720_000L, remoteWindow))
    }

    @Test
    fun matchedRadarUsesTheStationAThatWasSearched() {
        val actualStation = GeoPos(22.2, 113.5)
        val plannedStation = matchedRadarObserverPosition(
            MutualPassData(stationALatitude = 35.0, stationALongitude = 139.0), actualStation
        )
        assertEquals(35.0, plannedStation.latitude, 0.0)
        assertEquals(139.0, plannedStation.longitude, 0.0)

        val invalid = matchedRadarObserverPosition(
            MutualPassData(stationALatitude = 95.0, stationALongitude = 139.0), actualStation
        )
        assertEquals(actualStation, invalid)
        assertEquals(actualStation, matchedRadarObserverPosition(MutualPassData(), actualStation))
    }

    @Test
    fun oppositeMarkerNeverUsesUnknownOrStaleWindow() {
        assertTrue(!isWithinMatchedRadarWindow(480_000L, null))
        assertTrue(!isWithinMatchedRadarWindow(119_000L, 120_000L to 660_000L))
    }
}
