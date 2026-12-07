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
package com.rtbishop.look4sat.core.data.repository

import com.rtbishop.look4sat.core.domain.model.AmSatReportSubmission
import com.rtbishop.look4sat.core.domain.model.AmSatReportSubmitResult
import com.rtbishop.look4sat.core.domain.model.SatDay
import com.rtbishop.look4sat.core.domain.model.SatReport
import com.rtbishop.look4sat.core.domain.model.SatSlot
import com.rtbishop.look4sat.core.domain.model.SatStatus
import com.rtbishop.look4sat.core.domain.model.SatStatusPage
import com.rtbishop.look4sat.core.domain.repository.IAmSatRepository
import com.rtbishop.look4sat.core.domain.source.IRemoteSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** One report from the AMSAT API (data layer model). */
private data class ApiReport(
    val id: String,
    val name: String,
    val callsign: String,
    val report: String,
    val gridSquare: String,
    val reportedTimeUtcSec: Long
)

/** One slot's verdict: ARGB colour, the count the page prints, and whether the slot
 *  has no strict majority (= the page's "Conflicting reports" state). */
private data class SlotStatus(val color: Long, val count: Int, val conflicted: Boolean)

/** AMSAT status repository using RemoteSource (Clean Architecture: data layer handles HTTP). */
class AmSatRepository(
    private val remoteSource: IRemoteSource,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) : IAmSatRepository {

    private val statusCacheMutex = Mutex()

    @Volatile
    private var statusCache: SatStatusPage? = null

    @Volatile
    private var statusFetchInFlight: Deferred<SatStatusPage?>? = null

    @Volatile
    private var cacheGeneration = 0

    private val isoUtcFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    override fun getCachedStatus(): SatStatusPage? = statusCache

    override suspend fun fetchStatus(forceRefresh: Boolean): SatStatusPage? {
        if (!forceRefresh) statusCache?.let { return it }

        var cachedPage: SatStatusPage? = null
        val inFlightFetch = statusCacheMutex.withLock {
            if (!forceRefresh) {
                val cached = statusCache
                if (cached != null) {
                    cachedPage = cached
                    return@withLock null
                }
            }

            statusFetchInFlight ?: scope.async(Dispatchers.IO) {
                fetchStatusFromRemote(cacheGeneration)
            }.also { statusFetchInFlight = it }
        }

        cachedPage?.let { return it }
        val fetch = inFlightFetch ?: return null
        return try {
            fetch.await()
        } finally {
            statusCacheMutex.withLock {
                if (statusFetchInFlight === fetch && fetch.isCompleted) statusFetchInFlight = null
            }
        }
    }

    private suspend fun fetchStatusFromRemote(generation: Int): SatStatusPage? {
        val nowSec = System.currentTimeMillis() / 1000
        val catalogJson = remoteSource.getAmSatCatalog() ?: return null
        // 72h = 3 days; API hard cap is limit=500 regardless of what we send.
        // 500 records across ~100 catalog satellites ≈ ~1-5 reports/satellite/day — enough for 3 days.
        // Upgrade path: paginate or request AMSAT to raise the cap if catalog grows beyond ~200 sats.
        val reportsJson = remoteSource.getAmSatReports(hours = 72, limit = 500) ?: return null

        val names = parseCatalog(catalogJson)
        val reports = parseReports(reportsJson)

        if (names.isEmpty() && reports.isEmpty()) return null

        val statuses = buildStatuses(names, reports, nowSec)
        val reportMap = reports.associate { it.id to toSatReport(it) }
        return SatStatusPage(System.currentTimeMillis(), statuses, reportMap).also { page ->
            if (generation == cacheGeneration) statusCache = page
        }
    }

    override suspend fun prefetchStatus() {
        fetchStatus(forceRefresh = false)
    }

    override fun clearStatusCache() {
        cacheGeneration += 1
        statusCache = null
        statusFetchInFlight = null
    }

    override suspend fun submitReport(submission: AmSatReportSubmission): AmSatReportSubmitResult = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("name", submission.name)
            put("report", submission.report)
            put("callsign", submission.callsign)
            put("observation_time", isoUtcFormat.format(Date(submission.reportedAtUtcMillis)))
            if (submission.gridSquare.isNotBlank()) put("grid_square", submission.gridSquare)
        }
        val response = remoteSource.submitAmSatReport(payload.toString())
            ?: return@withContext AmSatReportSubmitResult(success = false, message = "Network request failed")
        val (code, body) = response
        val errorMessage = parseSubmitError(body)
        return@withContext if (code in 200..299 && errorMessage.isBlank()) {
            AmSatReportSubmitResult(success = true, reportId = parseSubmitReportId(body))
        } else {
            AmSatReportSubmitResult(
                success = false,
                message = errorMessage.ifBlank { "HTTP $code" }
            )
        }
    }

    private fun parseSubmitError(json: String): String {
        return try {
            JSONObject(json).optJSONObject("error")?.optString("message").orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun parseSubmitReportId(json: String): String? {
        return try {
            val obj = JSONObject(json)
            obj.optJSONObject("data")?.optString("id")?.takeIf { it.isNotBlank() }
                ?: obj.optString("id").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    /** Parse catalog JSON to list of satellite names */
    private fun parseCatalog(json: String): List<String> {
        return try {
            val arr = JSONObject(json).getJSONArray("data")
            (0 until arr.length()).map { arr.getJSONObject(it).getString("name") }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Parse reports JSON to list of ApiReport domain objects */
    private fun parseReports(json: String): List<ApiReport> {
        return try {
            val arr = JSONObject(json).getJSONArray("data")
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val iso = o.optString("observation_time").ifBlank { o.optString("reported_time", "") }
                if (iso.isEmpty()) null else ApiReport(
                    id = o.optString("id", ""),
                    name = o.optString("name", ""),
                    callsign = o.optString("callsign", ""),
                    report = o.optString("report", ""),
                    gridSquare = o.optString("grid_square", ""),
                    reportedTimeUtcSec = parseIsoUtcSec(iso)
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Parse ISO 8601 UTC timestamp to epoch seconds (e.g., "2026-08-05T07:30:00Z") */
    private fun parseIsoUtcSec(iso: String): Long {
        return try {
            (isoUtcFormat.parse(iso)?.time ?: 0L) / 1000
        } catch (_: Exception) {
            0L
        }
    }

    /** Build one SatStatus (3 days x 12 slots) per catalog satellite, slotting reports by age.
     *  Each slot's colour/count follows the AMSAT status page rule — see [slotStatusOf]. */
    private fun buildStatuses(names: List<String>, reports: List<ApiReport>, nowSec: Long): List<SatStatus> {
        val byName = reports.groupBy { it.name }
        val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        val labels = (0 until 3).map { d ->
            utc.timeInMillis = (nowSec - d * 86400L) * 1000
            formatDayLabel(utc)
        }
        return names.map { name ->
            val slots = (0 until 36).map { slotIdx ->
                val slotStart = nowSec - (slotIdx + 1) * 7200L
                val slotEnd = nowSec - slotIdx * 7200L
                val inSlot = byName[name].orEmpty().filter { it.reportedTimeUtcSec in slotStart until slotEnd }
                if (inSlot.isEmpty()) {
                    SatSlot(statusColor = NO_REPORT_GRAY, count = 0)
                } else {
                    val status = slotStatusOf(inSlot)
                    SatSlot(
                        statusColor = status.color,
                        count = status.count,
                        reportIds = inSlot.map { it.id },
                        isConflicted = status.conflicted
                    )
                }
            }
            val days = (0 until 3).map { d ->
                // 当天最近连续相同状态报告数:从最新一条往回数,遇状态不同即停。
                // 空时段(无报告)不打断;按状态文本严格比较,不跨天。
                val dayStart = nowSec - (d + 1) * 86400L
                val dayEnd = nowSec - d * 86400L
                val dayReports = byName[name].orEmpty()
                    .filter { it.reportedTimeUtcSec in dayStart until dayEnd }
                    .sortedByDescending { it.reportedTimeUtcSec }
                val streakCount = if (dayReports.isEmpty()) 0 else {
                    val newestStatus = dayReports.first().report
                    dayReports.takeWhile { it.report == newestStatus }.size
                }
                SatDay(
                    dateLabel = labels[d],
                    slots = slots.subList(d * 12, (d + 1) * 12),
                    streakCount = streakCount
                )
            }
            SatStatus(name = name, days = days)
        }
    }

    private fun formatDayLabel(calendar: Calendar): String {
        return if (Locale.getDefault().language == Locale.CHINESE.language) {
            "${calendar.get(Calendar.MONTH) + 1}月${calendar.get(Calendar.DAY_OF_MONTH)}日"
        } else {
            val monthAbbr = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
            "${monthAbbr[calendar.get(Calendar.MONTH)]} ${calendar.get(Calendar.DAY_OF_MONTH)}"
        }
    }

    private fun toSatReport(r: ApiReport): SatReport {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.timeInMillis = r.reportedTimeUtcSec * 1000
        val hh = cal.get(Calendar.HOUR_OF_DAY).toString().padStart(2, '0')
        val mm = cal.get(Calendar.MINUTE).toString().padStart(2, '0')
        val y = cal.get(Calendar.YEAR)
        val mo = (cal.get(Calendar.MONTH) + 1).toString().padStart(2, '0')
        val d = cal.get(Calendar.DAY_OF_MONTH).toString().padStart(2, '0')
        return SatReport(
            id = r.id,
            statusText = r.report,
            call = r.callsign,
            grid = r.gridSquare,
            dateUtc = "$y-$mo-$d",
            timeUtc = "$hh:$mm UTC"
        )
    }

    /**
     * The AMSAT status page's per-block rule, mirrored from the official page source
     * (gitlab.amsat.org/open-source/satellite-status, index.php):
     *  - any Crew Active report wins: purple, count = crew + heard;
     *  - otherwise one status must be a STRICT majority to take its colour, and the
     *    count shown is the majority group's count (not the block total);
     *  - any tie of the remaining statuses is the "Conflicting reports" state;
     *  - a block whose reports all carry an unknown status stays blank.
     */
    private fun slotStatusOf(inSlot: List<ApiReport>): SlotStatus {
        val heard = inSlot.count { it.report.equals("Heard", ignoreCase = true) }
        val notHeard = inSlot.count { it.report.equals("Not Heard", ignoreCase = true) }
        val telemetry = inSlot.count { it.report.equals("Telemetry Only", ignoreCase = true) }
        val crew = inSlot.count { it.report.equals("Crew Active", ignoreCase = true) }
        return when {
            crew > 0 -> SlotStatus(CREW_PURPLE, crew + heard, conflicted = false)
            heard > notHeard && heard > telemetry -> SlotStatus(ACTIVE_BLUE, heard, conflicted = false)
            notHeard > heard && notHeard > telemetry -> SlotStatus(NOT_HEARD_PINK, notHeard, conflicted = false)
            telemetry > notHeard && telemetry > heard -> SlotStatus(TLM_ORANGE, telemetry, conflicted = false)
            telemetry + notHeard + heard >= 1 -> SlotStatus(CONFLICT_DEEP_ORANGE, inSlot.size, conflicted = true)
            else -> SlotStatus(NO_REPORT_GRAY, inSlot.size, conflicted = false)
        }
    }

    companion object {
        // AMSAT official status colors (from amsat.org/status)
        private const val ACTIVE_BLUE = 0xFF648FFF
        private const val TLM_ORANGE = 0xFFFFB000
        private const val NOT_HEARD_PINK = 0xFFDC267F
        private const val CONFLICT_DEEP_ORANGE = 0xFFFE6100
        private const val CREW_PURPLE = 0xFF785EF0
        private const val NO_REPORT_GRAY = 0xFFC0C0C0
    }
}
