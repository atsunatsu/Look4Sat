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
        // Normalize to the start of the current minute so that coarse 60-second stepping
        // in getLeoPass always begins from the same phase, producing stable AOS/LOS times
        val normalizedTime = time / 60_000L * 60_000L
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
                    async { satellite.getPasses(stationPos, normalizedTime, hoursAhead) }
                }.awaitAll()
            }
            // Flatten and filter in a single pass
            val timeFuture = normalizedTime + (hoursAhead * 60L * 60L * 1000L)
            val newPasses = ArrayList<OrbitalPass>()
            for (list in passLists) {
                for (pass in list) {
                    if (
                        pass.losTime > time
                        && pass.aosTime < timeFuture
                        && pass.maxElevation > minElevation
                        && (pass.isDeepSpace || isAosInRange(pass.aosTime, aosStartMinute, aosEndMinute, invertAosTimeWindow))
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

    private fun OrbitalObject.getPasses(pos: GeoPos, time: Long, hours: Int): List<OrbitalPass> {
        val passes = mutableListOf<OrbitalPass>()
        val endDate = time + hours * 60L * 60L * 1000L
        val quarterOrbitMin = (this.data.orbitalPeriod / 4.0).toInt()
        val decayed = this.data.hasDecayed(time)
        var startDate = time
        var shouldRewind = true
        var lastAosDate: Long
        var count = 0
        if (this.willBeSeen(pos)) {
            if (this.data.isDeepSpace) {
                passes.add(getGeoPass(this, pos, time, decayed))
            } else {
                do {
                    if (count > 0) shouldRewind = false
                    val pass = getLeoPass(this, pos, startDate, shouldRewind, decayed)
                    lastAosDate = pass.aosTime
                    passes.add(pass)
                    startDate = pass.losTime + (quarterOrbitMin * 3) * 60L * 1000L
                    count++
                } while (lastAosDate < endDate)
            }
        }
        return passes
    }

    private fun getGeoPass(sat: OrbitalObject, pos: GeoPos, time: Long, decayed: Boolean): OrbitalPass {
        val satPos = sat.getPosition(pos, time)
        val aos = time - 24 * 60L * 60L * 1000L
        val los = time + 24 * 60L * 60L * 1000L // val tca = (aos + los) / 2
        val az = satPos.azimuth.toDegrees().round(1)
        val elev = satPos.elevation.toDegrees().round(1)
        val alt = satPos.altitude
        return OrbitalPass(aos, az, los, az, alt.toInt(), elev, sat, hasDecayed = decayed)
    }

    private fun getLeoPass(sat: OrbitalObject, pos: GeoPos, time: Long, rewind: Boolean, decayed: Boolean): OrbitalPass {
        val quarterOrbitMin = (sat.data.orbitalPeriod / 4.0).toInt()
        var calendarTimeMillis = time
        var elevation: Double
        var maxElevation = 0.0
        // rewind 1/4 of an orbit
        if (rewind) calendarTimeMillis -= quarterOrbitMin * 60L * 1000L

        // Use lightweight elevation check for coarse searching
        if (sat.getElevation(pos, calendarTimeMillis) > 0.0) {
            // move forward in 30 second intervals until the sat goes below the horizon
            do {
                calendarTimeMillis += 30 * 1000L
            } while (sat.getElevation(pos, calendarTimeMillis) > 0.0)
            // move forward 3/4 of an orbit
            calendarTimeMillis += quarterOrbitMin * 3 * 60L * 1000L
        }

        // find the next time sat comes above the horizon (coarse: 60s steps)
        do {
            calendarTimeMillis += 60L * 1000L
            elevation = sat.getElevation(pos, calendarTimeMillis)
            if (elevation > maxElevation) maxElevation = elevation
        } while (elevation < 0.0)

        // refine AOS to ~500ms precision
        calendarTimeMillis -= 60L * 1000L
        do {
            calendarTimeMillis += 500L
            elevation = sat.getElevation(pos, calendarTimeMillis)
            if (elevation > maxElevation) maxElevation = elevation
        } while (elevation < 0.0)

        // Get full position for AOS data (azimuth, altitude)
        val aosPos = sat.getFullPosition(pos, calendarTimeMillis)
        val aos = 1000 * ((aosPos.time + 500) / 1000)
        val aosAz = aosPos.azimuth.toDegrees().round(1)

        // find when sat goes below (coarse: 30s steps)
        do {
            calendarTimeMillis += 30L * 1000L
            elevation = sat.getElevation(pos, calendarTimeMillis)
            if (elevation > maxElevation) maxElevation = elevation
        } while (elevation > 0.0)

        // refine LOS to ~500ms precision
        calendarTimeMillis -= 30L * 1000L
        do {
            calendarTimeMillis += 500L
            elevation = sat.getElevation(pos, calendarTimeMillis)
            if (elevation > maxElevation) maxElevation = elevation
        } while (elevation > 0.0)

        // Get full position for LOS data (azimuth, altitude)
        val losPos = sat.getFullPosition(pos, calendarTimeMillis)
        val los = 1000 * ((losPos.time + 500) / 1000)
        val losAz = losPos.azimuth.toDegrees().round(1)

        // Get altitude at approximate TCA (max elevation)
        val tcaTime = (aos + los) / 2
        val tcaPos = sat.getFullPosition(pos, tcaTime)
        val alt = tcaPos.altitude

        val elev = maxElevation.toDegrees().round(1)
        return OrbitalPass(aos, aosAz, los, losAz, alt.toInt(), elev, sat, hasDecayed = decayed)
    }
}
