package com.rtbishop.look4sat.feature.radar

import com.rtbishop.look4sat.core.domain.logbook.QsoRecord
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QsoPostPassesTest {
    private fun qso(
        time: Long,
        aos: Long? = null,
        call: String = "BG5JSU",
        satellite: String = "SO-50"
    ) = QsoRecord(
        startUtcMillis = time,
        theirCallsign = call,
        myCallsign = "BA7OPF",
        satelliteName = satellite,
        passAosUtcMillis = aos
    )


    @Test
    fun postTimestampSeparatesDateAndTimeWithSpaces() {
        val timestamp = SimpleDateFormat("yyyyMMdd HH:mm", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.parse("20261207 13:00")!!.time

        assertEquals("20261207 | 13:00Z", formatQsoPostUtcTimestamp(timestamp))
    }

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
    fun recordsFromDifferentSatellitesAreGroupedSeparatelyWithUniquePassIds() {
        val sharedAos = 8_000_000L
        val groups = groupQsoRecordsBySatellite(
            listOf(
                qso(sharedAos + 2_000L, sharedAos, "BG5JSU", "SO-50"),
                qso(sharedAos + 3_000L, sharedAos, "F4HWN", "FO-29"),
                qso(sharedAos + 8_000L, sharedAos, "BH2VSQ", "SO-50")
            )
        )

        assertEquals(2, groups.size)
        assertEquals(setOf("SO-50", "FO-29"), groups.map { it.satelliteName }.toSet())
        assertEquals(2, groups.first { it.satelliteName == "SO-50" }.passes.single().records.size)
        assertEquals(1, groups.first { it.satelliteName == "FO-29" }.passes.single().records.size)
        assertEquals(
            2,
            groups.flatMap { it.passes }.map { it.id }.distinct().size
        )
        assertTrue(groups.all { group -> group.passes.all { it.satelliteName == group.satelliteName } })
    }

    @Test
    fun recentPostFilterIncludesTheTwelveHourBoundaryAndExcludesOldOrFuturePasses() {
        val now = 50_000_000L
        val boundary = now - QSO_POST_LOOKBACK_MILLIS
        val records = listOf(
            qso(boundary - 1L, boundary - 1L, "OLD"),
            qso(boundary, boundary, "BOUNDARY"),
            qso(now, now, "NOW"),
            qso(now + 1L, now + 1L, "FUTURE")
        )

        val filtered = filterQsoPostSatellitesByRecentActivity(
            groupQsoRecordsBySatellite(records),
            now
        )

        val includedTimes = filtered.flatMap { it.passes }.flatMap { it.records }
            .map { it.startUtcMillis }
            .sorted()
        assertEquals(listOf(boundary, now), includedTimes)
    }

    @Test
    fun recentQsoKeepsTheEntirePassIncludingContactsOlderThanTwelveHours() {
        val now = 80_000_000L
        val aos = now - QSO_POST_LOOKBACK_MILLIS - 5L * 60_000L
        val filtered = filterQsoPostSatellitesByRecentActivity(
            groupQsoRecordsBySatellite(
                listOf(
                    qso(aos + 60_000L, aos, "OLD1"),
                    qso(now - 60_000L, aos, "NEW1")
                )
            ),
            now
        )

        val passes = filtered.single().passes
        assertEquals(1, passes.size)
        assertEquals(
            listOf("OLD1", "NEW1"),
            passes.single().records.map { it.theirCallsign }
        )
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
