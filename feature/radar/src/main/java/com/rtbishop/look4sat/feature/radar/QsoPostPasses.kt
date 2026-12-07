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
import kotlin.math.abs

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
