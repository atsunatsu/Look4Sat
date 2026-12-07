package com.rtbishop.look4sat.feature.radar

import com.rtbishop.look4sat.core.domain.logbook.QsoRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QsoPostPassesTest {
    private fun qso(time: Long, aos: Long? = null, call: String = "BG5JSU") = QsoRecord(
        startUtcMillis = time,
        theirCallsign = call,
        myCallsign = "BA7OPF",
        satelliteName = "SO-50",
        passAosUtcMillis = aos
    )

    @Test
    fun recordsWithTheSameAosStayInOnePassAndDifferentAosRemainSeparate() {
        val firstAos = 1_000_000L
        val secondAos = 5_000_000L

        val groups = groupQsoRecordsByPass(
            listOf(
                qso(firstAos + 2_000L, firstAos, "BG5JSU"),
                qso(secondAos + 2_000L, secondAos, "F4HWN"),
                qso(firstAos + 8_000L, firstAos, "BH2VSQ")
            )
        )

        assertEquals(2, groups.size)
        assertEquals(2, groups.first { it.passAosUtcMillis == firstAos }.records.size)
        assertEquals(1, groups.first { it.passAosUtcMillis == secondAos }.records.size)
        assertTrue(groups.all { !it.estimated })
    }

    @Test
    fun legacyRecordsAreGroupedUntilTheThirtyMinuteGap() {
        val groups = groupQsoRecordsByPass(
            listOf(
                qso(1_000_000L),
                qso(1_600_000L),
                qso(3_500_000L),
                qso(4_100_000L)
            )
        )

        assertEquals(2, groups.size)
        assertEquals(2, groups.first { it.records.size == 2 }.records.size)
        assertTrue(groups.all { it.estimated })
    }

    @Test
    fun legacyRecordNearKnownAosIsAttachedToThatPass() {
        val aos = 10_000_000L
        val groups = groupQsoRecordsByPass(
            listOf(
                qso(aos + 5_000L, aos, "BG5JSU"),
                qso(aos + 8 * 60_000L, call = "F4HWN")
            )
        )

        assertEquals(1, groups.size)
        assertEquals(2, groups.single().records.size)
        assertFalse(groups.single().estimated)
    }

    @Test
    fun newestPassAppearsFirst() {
        val groups = groupQsoRecordsByPass(
            listOf(
                qso(1_000_000L, 900_000L),
                qso(5_000_000L, 4_900_000L)
            )
        )

        assertTrue(groups.first().firstQsoUtcMillis > groups.last().firstQsoUtcMillis)
    }
}
