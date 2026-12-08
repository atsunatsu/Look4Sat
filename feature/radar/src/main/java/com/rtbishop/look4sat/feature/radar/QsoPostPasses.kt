/*
 * Look4Sat. Amateur radio satellite tracker and pass predictor.
 * Copyright (C) 2019-2026 Arty Bishop and contributors.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.rtbishop.look4sat.feature.radar

import com.rtbishop.look4sat.core.domain.logbook.QsoRecord
import com.rtbishop.look4sat.core.domain.logbook.satelliteIdentity
import com.rtbishop.look4sat.core.domain.predict.GeoPos
import com.rtbishop.look4sat.core.domain.predict.OrbitalObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * QSOs grouped into one satellite pass for the social-post generator.
 *
 * [passAosUtcMillis] is populated for records logged by the app after pass tracking was
 * connected to the logbook. Older/imported records have no AOS and are grouped by time gap.
 */
internal data class QsoPostPass(
    val id: String,
    val satelliteName: String,
    val passAosUtcMillis: Long?,
    val records: List<QsoRecord>,
    val estimated: Boolean
) {
    val firstQsoUtcMillis: Long get() = records.minOf { it.startUtcMillis }
    val displayUtcMillis: Long get() = passAosUtcMillis ?: firstQsoUtcMillis
}

internal data class QsoPostSatellite(
    val id: String,
    val satelliteName: String,
    val passes: List<QsoPostPass>
)

internal const val QSO_POST_LOOKBACK_MILLIS = 12L * 60L * 60L * 1000L

/**
 * Keep complete passes that contain at least one QSO in the rolling 12-hour window
 * ending at [nowUtcMillis]. Once a pass qualifies, all of its QSOs are retained,
 * including contacts earlier than the window start.
 */
internal fun filterQsoPostSatellitesByRecentActivity(
    satellites: List<QsoPostSatellite>,
    nowUtcMillis: Long,
    lookbackMillis: Long = QSO_POST_LOOKBACK_MILLIS
): List<QsoPostSatellite> {
    val windowStart = nowUtcMillis - lookbackMillis
    return satellites.mapNotNull { satellite ->
        val recentPasses = satellite.passes.filter { pass ->
            pass.records.any { it.startUtcMillis in windowStart..nowUtcMillis }
        }
        satellite.copy(passes = recentPasses).takeIf { it.passes.isNotEmpty() }
    }
}


internal fun formatQsoPostUtcTimestamp(utcMillis: Long): String =
    SimpleDateFormat("yyyyMMdd | HH:mm'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(utcMillis))

/**
 * Reconstruct a pass's peak elevation from its satellite orbit and the station position.
 * Known AOS values bound ordinary LEO passes; legacy records use a window around each QSO.
 */
internal fun calculateQsoPostPassMaxElevationDegrees(
    pass: QsoPostPass,
    satellite: OrbitalObject,
    observer: GeoPos
): Double? {
    val qsoTimes = pass.records.map { it.startUtcMillis }.distinct().sorted()
    if (qsoTimes.isEmpty()) return null

    val searchRadiusMillis = 20L * 60L * 1000L
    val knownAos = pass.passAosUtcMillis
    val firstQso = qsoTimes.first()
    val lastQso = qsoTimes.last()
    val windows = if (
        knownAos != null &&
        knownAos <= firstQso &&
        lastQso - knownAos <= 30L * 60L * 1000L
    ) {
        listOf(knownAos..(lastQso + searchRadiusMillis))
    } else {
        val merged = mutableListOf<LongRange>()
        qsoTimes.forEach { qsoTime ->
            val window = (qsoTime - searchRadiusMillis).coerceAtLeast(0L)..(qsoTime + searchRadiusMillis)
            val previous = merged.lastOrNull()
            if (previous != null && window.first <= previous.last) {
                merged[merged.lastIndex] = previous.first..maxOf(previous.last, window.last)
            } else {
                merged += window
            }
        }
        merged
    }

    var maximumElevation = 0.0
    windows.forEach { window ->
        var time = window.first
        while (time <= window.last) {
            val elevationDegrees = satellite.getElevation(observer, time) * 180.0 / PI
            if (elevationDegrees > maximumElevation) maximumElevation = elevationDegrees
            time += 10_000L
        }
    }
    return maximumElevation.takeIf { it > 0.0 }?.let { (it * 10.0).roundToInt() / 10.0 }
}

private const val LEGACY_PASS_GAP_MILLIS = 30L * 60L * 1000L
private const val PASS_AOS_EARLY_TOLERANCE_MILLIS = 2L * 60L * 1000L
private const val PASS_LOG_WINDOW_MILLIS = 20L * 60L * 1000L

/**
 * Group records by their recorded AOS when available. For older ADIF/Wavelog records without
 * AOS metadata, infer sessions from a 30-minute inactivity gap and mark those groups estimated.
 * Legacy records close to a known AOS are folded into that known pass instead of duplicated.
 */
internal fun groupQsoRecordsByPass(records: List<QsoRecord>): List<QsoPostPass> {
    if (records.isEmpty()) return emptyList()

    val ordered = records.sortedBy { it.startUtcMillis }
    val satelliteName = ordered.first().satelliteName
    val knownGroups = linkedMapOf<Long, MutableList<QsoRecord>>()
    ordered.forEach { record ->
        record.passAosUtcMillis?.takeIf { it > 0L }?.let { aos ->
            knownGroups.getOrPut(aos) { mutableListOf() }.add(record)
        }
    }

    val legacyRecords = ordered.filter { record ->
        record.passAosUtcMillis?.let { it <= 0L } ?: true
    }
    val unassignedLegacy = mutableListOf<QsoRecord>()
    legacyRecords.forEach { record ->
        val matchingAos = knownGroups.keys
            .filter { aos ->
                record.startUtcMillis >= aos - PASS_AOS_EARLY_TOLERANCE_MILLIS &&
                    record.startUtcMillis <= aos + PASS_LOG_WINDOW_MILLIS
            }
            .minByOrNull { aos -> abs(record.startUtcMillis - aos) }
        if (matchingAos == null) {
            unassignedLegacy += record
        } else {
            knownGroups.getValue(matchingAos).add(record)
        }
    }

    val legacyGroups = mutableListOf<MutableList<QsoRecord>>()
    unassignedLegacy.forEach { record ->
        val current = legacyGroups.lastOrNull()
        if (current != null &&
            record.startUtcMillis - current.last().startUtcMillis <= LEGACY_PASS_GAP_MILLIS
        ) {
            current += record
        } else {
            legacyGroups += mutableListOf(record)
        }
    }

    val result = buildList {
        knownGroups.forEach { (aos, qsos) ->
            add(
                QsoPostPass(
                    id = "aos:$aos",
                    satelliteName = satelliteName,
                    passAosUtcMillis = aos,
                    records = qsos.sortedBy { it.startUtcMillis },
                    estimated = false
                )
            )
        }
        legacyGroups.forEach { qsos ->
            val sorted = qsos.sortedBy { it.startUtcMillis }
            add(
                QsoPostPass(
                    id = "estimated:${sorted.first().startUtcMillis}",
                    satelliteName = satelliteName,
                    passAosUtcMillis = null,
                    records = sorted,
                    estimated = true
                )
            )
        }
    }
    return result.sortedByDescending { it.firstQsoUtcMillis }
}

/** Group pass lists by satellite so a single post can combine several satellites safely. */
internal fun groupQsoRecordsBySatellite(records: List<QsoRecord>): List<QsoPostSatellite> {
    return records
        .groupBy { satelliteIdentity(it.satelliteName) }
        .mapNotNull { (identity, satelliteRecords) ->
            if (identity.isBlank() || satelliteRecords.isEmpty()) return@mapNotNull null
            val satelliteName = satelliteRecords.first().satelliteName
            val passes = groupQsoRecordsByPass(satelliteRecords).map { pass ->
                pass.copy(id = "$identity:${pass.id}")
            }
            QsoPostSatellite(
                id = identity,
                satelliteName = satelliteName,
                passes = passes
            )
        }
        .sortedByDescending { satellite -> satellite.passes.maxOfOrNull { it.firstQsoUtcMillis } ?: 0L }
}
