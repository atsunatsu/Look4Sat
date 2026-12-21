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
package com.rtbishop.look4sat.core.data.repository

import com.rtbishop.look4sat.core.domain.model.NominalFrequencies
import com.rtbishop.look4sat.core.domain.model.SatRadio
import com.rtbishop.look4sat.core.domain.predict.GeoPos
import com.rtbishop.look4sat.core.domain.predict.OrbitalObject
import com.rtbishop.look4sat.core.domain.predict.OrbitalPass
import com.rtbishop.look4sat.core.domain.predict.findElevationPeak
import com.rtbishop.look4sat.core.domain.predict.findHorizonWindows
import com.rtbishop.look4sat.core.domain.predict.SegmentedOrbitalObject
import com.rtbishop.look4sat.core.domain.source.Sources
import com.rtbishop.look4sat.core.domain.predict.OrbitalPos
import com.rtbishop.look4sat.core.domain.repository.ISatelliteRepo
import com.rtbishop.look4sat.core.domain.repository.ISettingsRepo
import com.rtbishop.look4sat.core.domain.source.ILocalSource
import com.rtbishop.look4sat.core.domain.utility.catNumForName
import com.rtbishop.look4sat.core.domain.utility.isFmVoiceMode
import com.rtbishop.look4sat.core.domain.logbook.satelliteIdentity
import com.rtbishop.look4sat.core.domain.utility.downlinkHz
import com.rtbishop.look4sat.core.domain.utility.nominalTransceiver
import com.rtbishop.look4sat.core.domain.utility.round
import com.rtbishop.look4sat.core.domain.utility.toDegrees
import com.rtbishop.look4sat.core.domain.utility.uplinkHz
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong

/** Only the most recently requested prediction may publish into the shared pass list. */
internal class PassCalculationGeneration {
    private val next = AtomicLong()
    fun begin(): Long = next.incrementAndGet()
    fun isLatest(generation: Long): Boolean = next.get() == generation
}

class SatelliteRepo(
    private val dispatcher: CoroutineDispatcher,
    private val localStorage: ILocalSource,
    private val settingsRepo: ISettingsRepo
) : ISatelliteRepo {

    private val calculationGeneration = PassCalculationGeneration()
    private val _passes = MutableStateFlow<List<OrbitalPass>>(emptyList())
    override val passes: StateFlow<List<OrbitalPass>> = _passes

    private val _isCalculating = MutableStateFlow(false)
    override val isCalculating: StateFlow<Boolean> = _isCalculating

    private val _satellites = MutableStateFlow<List<OrbitalObject>>(emptyList())
    override val satellites: StateFlow<List<OrbitalObject>> = _satellites

    private val _selectedPass = MutableStateFlow(0 to 0L)
    override val selectedPass: StateFlow<Pair<Int, Long>> = _selectedPass

    override fun selectPass(catNum: Int, aosTime: Long) {
        _selectedPass.value = catNum to aosTime
    }

    override suspend fun getRadiosWithId(id: Int) = localStorage.getRadiosWithId(id)

    override suspend fun getOrbitalObjectByName(name: String): OrbitalObject? {
        val identity = satelliteIdentity(name)
        _satellites.value.firstOrNull { satelliteIdentity(it.data.name) == identity }?.let { return it }

        val catnum = localStorage.getEntriesNames().catNumForName(name) ?: return null
        val orbitalObject = localStorage.getEntriesWithIds(listOf(catnum)).firstOrNull() ?: return null
        if (catnum != Sources.ISS_CATNUM) return orbitalObject

        val sourceSettings = settingsRepo.dataSourcesSettings.value
        val useIssSupGp = sourceSettings.satelliteUrls.indices.any { index ->
            sourceSettings.isSatelliteEnabled(index) &&
                Sources.isIssSupGpUrl(sourceSettings.satelliteUrls[index])
        }
        val segments = if (useIssSupGp) settingsRepo.getIssSupGpSegments() else emptyList()
        return if (segments.size >= 2) SegmentedOrbitalObject(orbitalObject, segments) else orbitalObject
    }

    override suspend fun nominalFrequencies(name: String): NominalFrequencies? {
        val catnum = localStorage.getEntriesNames().catNumForName(name) ?: return null
        val radio = localStorage.getRadiosWithId(catnum).nominalTransceiver() ?: return null
        return NominalFrequencies(radio.uplinkHz(), radio.downlinkHz())
    }

    override suspend fun uniqueFmFrequencies(name: String): NominalFrequencies? {
        val identity = satelliteIdentity(name)
        val isSo131 = name.substringBefore('(').trim().uppercase(java.util.Locale.US) in
            setOf("SO-131", "SO131", "UNNE-1B", "UNNE 1B", "HADES-E2")
        val ids = localStorage.getEntriesNames().filterValues {
            satelliteIdentity(it) == identity
        }.keys.toMutableSet()
        if (isSo131) ids.addAll(listOf(101101, 98205))
        val pairs = ids.flatMap { localStorage.getRadiosWithId(it) }
            .filter { it.isAlive && (it.uplinkMode.isFmVoiceMode() || it.downlinkMode.isFmVoiceMode()) }
            .filter { it.uplinkLow != null && it.downlinkLow != null &&
                (it.uplinkHigh == null || it.uplinkHigh == it.uplinkLow) &&
                (it.downlinkHigh == null || it.downlinkHigh == it.downlinkLow) }
            .map { NominalFrequencies(it.uplinkHz(), it.downlinkHz()) }.distinct()
        if (pairs.isNotEmpty()) return pairs.singleOrNull()
        // Verified fixed SO-131 voice pair, including installations with stale/missing radio data.
        // https://www.amsat.org/live-fm-satellites/
        return if (isSo131) NominalFrequencies(145_925_000L, 436_888_000L) else null
    }

    override suspend fun getSatelliteIdsWithModes(modes: List<String>) = localStorage.getIdsWithModes(modes)

    override suspend fun getSatelliteIdsWithModesAndUplink(modes: List<String>) = localStorage.getIdsWithModesAndUplink(modes)

    override suspend fun getSatelliteIdsWithModesAndAmateur(modes: List<String>) = localStorage.getIdsWithModesAndAmateur(modes)

    override suspend fun initRepository() = withContext(dispatcher) {
        combine(
            settingsRepo.selectedIds,
            settingsRepo.stationPosition,
            // Re-load when ordinary GP changes OR an ISS-only refresh replaces its
            // offline SupGP cache (which must not reset the 48-hour GP timer).
            settingsRepo.databaseState.combine(settingsRepo.issSupGpCacheRevision) { db, revision ->
                db to revision
            },
            // Recalculate passes when the UTC display toggle changes, so an existing
            // AOS time window is reapplied in the newly selected timezone.
            settingsRepo.otherSettings.map { it.stateOfUtc }.distinctUntilChanged(),
            // A source toggle must re-create the ISS orbit, even without a new download.
            settingsRepo.dataSourcesSettings.map { sourceSettings ->
                sourceSettings.satelliteUrls.indices.any { index ->
                    sourceSettings.isSatelliteEnabled(index) &&
                        Sources.isIssSupGpUrl(sourceSettings.satelliteUrls[index])
                }
            }.distinctUntilChanged()
        ) { selectedIds, _, _, _, useIssSupGp -> selectedIds to useIssSupGp }
            .collect { (selectedIds, useIssSupGp) ->
                val supGp = if (useIssSupGp) settingsRepo.getIssSupGpSegments() else emptyList()
                _satellites.update {
                    localStorage.getEntriesWithIds(selectedIds).map { orbit ->
                        if (orbit.data.catnum == Sources.ISS_CATNUM && supGp.size >= 2)
                            SegmentedOrbitalObject(orbit, supGp)
                        else orbit
                    }
                }
                val settings = settingsRepo.passesSettings.value
                val now = System.currentTimeMillis()
                // 历史过境: 回看窗口 hoursBefore 小时, 过境列表从更早时间开始计算.
                calculatePasses(
                    time = now - settings.hoursBefore * 60L * 60L * 1000L,
                    hoursAhead = settings.hoursBefore + settings.hoursAhead,
                    minElevation = settings.minElevation,
                    aosStartMinute = settings.aosStartMinute,
                    aosEndMinute = settings.aosEndMinute,
                    invertAosTimeWindow = settings.invertAosTimeWindow,
                    modes = settings.selectedModes
                )
            }
    }

    override suspend fun getPosition(sat: OrbitalObject, pos: GeoPos, time: Long): OrbitalPos {
        return withContext(dispatcher) { sat.getPosition(pos, time) }
    }

    override suspend fun getTrack(sat: OrbitalObject, pos: GeoPos, start: Long, end: Long): List<OrbitalPos> {
        return withContext(dispatcher) {
            val estimatedSize = ((end - start) / 15000).toInt() + 1
            val positions = ArrayList<OrbitalPos>(estimatedSize)
            var currentTime = start
            while (currentTime < end) {
                positions.add(sat.getPosition(pos, currentTime))
                currentTime += 15000
            }
            positions
        }
    }

    override suspend fun getRadios(
        sat: OrbitalObject,
        pos: GeoPos,
        radios: List<SatRadio>,
        time: Long
    ): List<SatRadio> {
        return withContext(dispatcher) {
            val satPos = sat.getPosition(pos, time)
            radios.map { transmitter ->
                transmitter.copy(
                    downlinkLow = transmitter.downlinkLow?.let { satPos.getDownlinkFreq(it) },
                    downlinkHigh = transmitter.downlinkHigh?.let { satPos.getDownlinkFreq(it) },
                    uplinkLow = transmitter.uplinkLow?.let { satPos.getUplinkFreq(it) },
                    uplinkHigh = transmitter.uplinkHigh?.let { satPos.getUplinkFreq(it) }
                )
            }
        }
    }

    override suspend fun calculatePasses(
        time: Long,
        hoursAhead: Int,
        minElevation: Double,
        aosStartMinute: Int,
        aosEndMinute: Int,
        invertAosTimeWindow: Boolean,
        modes: List<String>
    ) {
        val generation = calculationGeneration.begin()
        _isCalculating.value = true
        try {
        val currentSatellites = _satellites.value
        withContext(dispatcher) {
            val activeModes = modes.map { it.trim() }.filter { it.isNotEmpty() }
            val idsWithModes = if (activeModes.isEmpty()) emptyList() else localStorage.getIdsWithModes(activeModes)
            val stationPos = settingsRepo.stationPosition.value
            // An empty mode selection means "all"; a selected mode with no matching
            // transmitter means no passes, not every satellite in the database.
            val filteredSatellites = if (activeModes.isEmpty()) {
                currentSatellites
            } else {
                val allowedIds = idsWithModes.toHashSet()
                currentSatellites.filter { it.data.catnum in allowedIds }
            }
            // Compute passes for each satellite in parallel
            val passLists = coroutineScope {
                filteredSatellites.map { satellite ->
                    async { satellite.getPasses(stationPos, time, hoursAhead, minElevation) }
                }.awaitAll()
            }
            // Flatten and filter in a single pass
            val timeFuture = time + (hoursAhead * 60L * 60L * 1000L)
            val newPasses = ArrayList<OrbitalPass>()
            for (list in passLists) {
                for (pass in list) {
                    if (
                        pass.losTime > time
                        && pass.aosTime < timeFuture
                        && (!pass.hasAos || isAosInRange(pass.aosTime, aosStartMinute, aosEndMinute, invertAosTimeWindow))
                    ) {
                        newPasses.add(pass)
                    }
                }
            }
            newPasses.sortBy { it.aosTime }
            delay(1000) // Simulate loading time for better UX
            if (calculationGeneration.isLatest(generation)) _passes.value = newPasses
        }
        } finally {
            if (calculationGeneration.isLatest(generation)) _isCalculating.value = false
        }
    }

    private fun isAosInRange(
        aosTime: Long,
        aosStartMinute: Int,
        aosEndMinute: Int,
        invertAosTimeWindow: Boolean
    ): Boolean {
        // Follow the UTC display toggle: with UTC enabled the window is interpreted
        // in UTC, otherwise in the device's local timezone. Otherwise the pass list
        // shows UTC times while the filter silently uses local time — the two
        // disagree by the timezone offset (e.g. 8h for China).
        val tz = if (settingsRepo.otherSettings.value.stateOfUtc) {
            TimeZone.getTimeZone("UTC")
        } else {
            TimeZone.getDefault()
        }
        val offsetMillis = tz.getOffset(aosTime).toLong()
        val localMillis = Math.floorMod(aosTime + offsetMillis, 24L * 60L * 60L * 1000L)
        val aosMinute = (localMillis / 60_000L).toInt()
        val inRange = if (aosStartMinute <= aosEndMinute) {
            aosMinute in aosStartMinute..aosEndMinute
        } else {
            aosMinute >= aosStartMinute || aosMinute <= aosEndMinute
        }
        return if (invertAosTimeWindow) !inRange else inRange
    }

    private fun OrbitalObject.getPasses(
        pos: GeoPos, time: Long, hours: Int, minElevation: Double
    ): List<OrbitalPass> {
        val end = time + hours * 3_600_000L
        return findHorizonWindows(pos, time, end).mapNotNull { window ->
            val peak = findElevationPeak(pos, window)
            val elevation = peak.radians.toDegrees()
            if (!elevation.isFinite() || elevation <= minElevation) return@mapNotNull null
            val atRise = getFullPosition(pos, window.start)
            val atSet = getFullPosition(pos, window.end)
            val atPeak = getFullPosition(pos, peak.time)
            OrbitalPass(
                aosTime = window.start,
                aosAzimuth = atRise.azimuth.toDegrees().round(1),
                losTime = window.end,
                losAzimuth = atSet.azimuth.toDegrees().round(1),
                altitude = atPeak.altitude.toInt(),
                maxElevation = elevation.round(1),
                orbitalObject = this,
                hasDecayed = data.hasDecayed(time),
                hasAos = window.hasRise,
                hasLos = window.hasSet
            )
        }
    }
}
