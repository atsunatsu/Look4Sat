/*
 * Look4Sat. Amateur radio satellite tracker and pass predictor.
 * Copyright (C) 2026 Look4Sat contributors.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.rtbishop.look4sat.feature.map

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** GridMaster award codes exposed by its public API for the satellite activity map. */
internal enum class GridActivityAward(
    val apiCode: String,
    val cacheFileName: String,
    val minimumGridCount: Int
) {
    SATELLITE("sat", "gridmaster_sat_activity.json", 50),
    LEO("sat/leo", "gridmaster_sat_leo_activity.json", 1),
    MEO("sat/meo", "gridmaster_sat_meo_activity.json", 1),
    GEO("sat/geo", "gridmaster_sat_geo_activity.json", 1),
    NON_GEOSTATIONARY("sat/ngs", "gridmaster_sat_ngs_activity.json", 1);

    companion object {
        fun fromApiCode(code: String?): GridActivityAward =
            values().firstOrNull { it.apiCode == code } ?: SATELLITE
    }
}

/** GridMaster.fr's percentage of submitted SAT logs containing each 4-character grid. */
internal data class GridActivitySnapshot(
    val percentages: Map<String, Int>,
    val downloadedAt: Long,
    val fromCache: Boolean
)

/** One of the latest operators reported by GridMaster for a Maidenhead grid. */
internal data class GridActivityRecentOperator(
    val call: String,
    val date: String?
)

/** One latest operator per activated grid, downloaded in a single request. */
internal data class GridActivityBulkLatestSnapshot(
    val operatorsByGrid: Map<String, GridActivityRecentOperator>,
    val downloadedAt: Long,
    val fromCache: Boolean,
    val contentDownloadedAt: Long = downloadedAt
)

/** Latest GridMaster operators fetched for the currently visible 4-character grids. */
internal data class GridActivityLatestCallSnapshot(
    val callsByGrid: Map<String, String>,
    val operatorsByGrid: Map<String, List<GridActivityRecentOperator>>,
    val checkedGrids: Set<String>,
    val shouldPauseQueue: Boolean = false,
    val checkedAt: Long = 0L
)

/**
 * Public, aggregate GridMaster satellite data; no callsigns or local QSOs are uploaded.
 * Refresh aggregate and per-grid snapshots once per daily 10:00 UTC cycle. Retain the last
 * successfully validated responses so the overlay continues to work offline.
 */
internal object GridActivityStore {
    private const val ENDPOINT = "https://gridmaster.fr/api/grids.json"
    private const val BULK_LATEST_ENDPOINT = "https://gridmaster.fr/api/last.json"

    internal fun endpointFor(award: GridActivityAward): String =
        "$ENDPOINT?award=${award.apiCode}&format=map"
    internal fun endpointForBulkLatest(award: GridActivityAward): String =
        "$BULK_LATEST_ENDPOINT?award=${award.apiCode}"

    internal const val MILLIS_PER_UTC_DAY = 24L * 60 * 60 * 1000
    internal const val REFRESH_OFFSET_MS = 10L * 60 * 60 * 1000
    internal const val REQUEST_REFILL_INTERVAL_MS = 36_000L
    internal const val REQUEST_BUDGET_CAPACITY = 80.0
    private const val REQUEST_BUDGET_FILE = "gridmaster_request_budget.json"
    private const val GRID_DETAIL_MAX_BYTES = 64_000
    private const val MAX_BYTES = 2_000_000
    private val requestBudgetMutex = Mutex()
    private val latestCallLoadMutex = Mutex()
    private val percentagesLoadMutex = Mutex()
    private val bulkLoadMutex = Mutex()
    // Parsed snapshots survive navigation and foreground transitions. Disk remains the
    // durable source on process restart; only validated responses enter these maps.
    private val percentageSnapshots = ConcurrentHashMap<GridActivityAward, GridActivitySnapshot>()
    private val rawBulkSnapshots = ConcurrentHashMap<GridActivityAward, GridActivityBulkLatestSnapshot>()
    private val mergedBulkSnapshots = ConcurrentHashMap<GridActivityAward, GridActivityBulkLatestSnapshot>()
    private val gridPattern = Regex("[A-R]{2}[0-9]{2}")

    fun peekPercentages(award: GridActivityAward): GridActivitySnapshot? = percentageSnapshots[award]
    fun peekBulkLatest(award: GridActivityAward): GridActivityBulkLatestSnapshot? = mergedBulkSnapshots[award] ?: rawBulkSnapshots[award]

    private fun readPercentages(context: Context, award: GridActivityAward): GridActivitySnapshot? {
        percentageSnapshots[award]?.let { return it }
        val file = File(context.applicationContext.filesDir, award.cacheFileName)
        return try {
            if (file.isFile) GridActivitySnapshot(parse(file.readText(), award.minimumGridCount), file.lastModified(), true)
                .also { percentageSnapshots[award] = it }
            else null
        } catch (_: Exception) { null }
    }

    suspend fun loadCachedPercentages(context: Context, award: GridActivityAward): GridActivitySnapshot? =
        peekPercentages(award) ?: withContext(Dispatchers.IO) {
            percentagesLoadMutex.withLock { readPercentages(context, award) }
        }

    private fun bulkFile(context: Context, award: GridActivityAward) = File(
        context.applicationContext.filesDir, "gridmaster_" + award.apiCode.replace('/', '_') + "_last.json"
    )

    private fun readBulk(context: Context, award: GridActivityAward): GridActivityBulkLatestSnapshot? {
        rawBulkSnapshots[award]?.let { return it }
        val file = bulkFile(context, award)
        return try {
            if (file.isFile) GridActivityBulkLatestSnapshot(
                parseBulkLatest(file.readText(), award.minimumGridCount), bulkCheckedAt(file), true, file.lastModified()
            ).also { rawBulkSnapshots[award] = it } else null
        } catch (_: Exception) { null }
    }

    // The bulk payload can be displayed before reconciling the detail journal.
    suspend fun loadCachedRawBulkLatest(context: Context, award: GridActivityAward): GridActivityBulkLatestSnapshot? =
        rawBulkSnapshots[award] ?: withContext(Dispatchers.IO) {
            bulkLoadMutex.withLock { readBulk(context, award) }
        }

    // Cache-only path never initiates an HTTP request, even for yesterday's data.
    suspend fun loadCachedBulkLatest(context: Context, award: GridActivityAward): GridActivityBulkLatestSnapshot? =
        withContext(Dispatchers.IO) {
            mergedBulkSnapshots[award]?.let { return@withContext it }
            val raw = loadCachedRawBulkLatest(context, award)
            mergeBulkLatest(context, award, raw)
        }
    // Kept in memory for the current process; the append-only journal persists each result cheaply.
    private val latestCallCaches = mutableMapOf<String, MutableMap<String, CachedGridActivityCall>>()

    internal data class RequestBudgetState(
        val tokens: Double,
        val updatedAt: Long,
        val blockedUntil: Long = 0L
    )

    private class GridMasterRateLimitException(val retryAfterMillis: Long) :
        IOException("GridMaster rate limit reached")

    suspend fun load(
        context: Context,
        award: GridActivityAward = GridActivityAward.SATELLITE,
        forceRefresh: Boolean = false
    ): GridActivitySnapshot? = percentagesLoadMutex.withLock {
        loadPercentagesRaw(context, award, forceRefresh)?.also { percentageSnapshots[award] = it }
    }

    private suspend fun loadPercentagesRaw(
        context: Context,
        award: GridActivityAward,
        forceRefresh: Boolean
    ): GridActivitySnapshot? = withContext(Dispatchers.IO) {
            // Keep the original Satellite cache filename for seamless v21.1 upgrades;
            // each additional award receives its own independent cache and timestamp.
            val file = File(context.applicationContext.filesDir, award.cacheFileName)
            val cached = readPercentages(context, award)
            val now = System.currentTimeMillis()
            if (!forceRefresh && cached != null && isCacheFreshForRefreshCycle(cached.downloadedAt, now)) {
                return@withContext cached
            }
            try {
                awaitRequestPermit(context)
                currentCoroutineContext().ensureActive()
                val connection = (URL(endpointFor(award)).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 12_000
                    readTimeout = 20_000
                    instanceFollowRedirects = true
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "Look4Sat/1.0 (satellite grid activity)")
                    configureAggregateRequest(this, file, cached != null)
                }
                val responseEtag: String?
                val response = try {
                    if (connection.responseCode == HttpURLConnection.HTTP_NOT_MODIFIED && cached != null) {
                        currentCoroutineContext().ensureActive()
                        file.setLastModified(System.currentTimeMillis())
                        return@withContext cached.copy(downloadedAt = file.lastModified())
                    }
                    checkSuccessfulResponse(connection)
                    responseEtag = connection.getHeaderField("ETag")
                    connection.inputStream.use { stream ->
                        // Reject oversized/untrusted responses before parsing or overwriting cache.
                        val bytes = ByteArray(MAX_BYTES + 1)
                        var count = 0
                        while (count < bytes.size) {
                            val n = stream.read(bytes, count, bytes.size - count)
                            if (n < 0) break
                            count += n
                        }
                        if (count > MAX_BYTES) throw IOException("GridMaster data too large")
                        String(bytes, 0, count, Charsets.UTF_8)
                    }
                } finally {
                    connection.disconnect()
                }
                val parsed = parse(response, award.minimumGridCount)
                currentCoroutineContext().ensureActive()
                // Only a fully validated download replaces the previous good cache.
                etagFile(file).delete()
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(response)
                if (!tmp.renameTo(file)) {
                    file.writeText(response)
                    tmp.delete()
                }
                saveEtag(file, responseEtag)
                GridActivitySnapshot(parsed, file.lastModified(), fromCache = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (limited: GridMasterRateLimitException) {
                pauseAfterRateLimit(context, limited.retryAfterMillis)
                cached
            } catch (_: Exception) {
                cached
            }
        }


    /**
     * Fetch all grids' latest activators in one call and persist per-award cache.
     * The source is updated daily; offline/failed requests retain the last valid snapshot.
     */
    suspend fun loadBulkLatest(
        context: Context,
        award: GridActivityAward = GridActivityAward.SATELLITE,
        forceRefresh: Boolean = false
    ): GridActivityBulkLatestSnapshot? = withContext(Dispatchers.IO) {
        val bulk = bulkLoadMutex.withLock {
            loadBulkLatestRaw(context, award, forceRefresh)?.also { rawBulkSnapshots[award] = it }
        }
        mergeBulkLatest(context, award, bulk)
    }

    private suspend fun mergeBulkLatest(context: Context, award: GridActivityAward, candidate: GridActivityBulkLatestSnapshot?): GridActivityBulkLatestSnapshot? =
        latestCallLoadMutex.withLock {
            val bulk = rawBulkSnapshots[award] ?: candidate
            val details = loadDetailCache(context, award)
            val merged = bulk?.operatorsByGrid.orEmpty().toMutableMap()
            details.forEach { (grid, entry) ->
                val detail = entry.operators.firstOrNull() ?: return@forEach
                val winner = newerOperator(merged[grid], detail, entry.checkedAt >= (bulk?.contentDownloadedAt ?: 0L))
                if (winner != null) merged[grid] = winner
            }
            if (bulk == null && merged.isEmpty()) null
            else GridActivityBulkLatestSnapshot(
                merged.toMap(), bulk?.downloadedAt ?: 0L, bulk?.fromCache ?: true,
                bulk?.contentDownloadedAt ?: 0L
            ).also { mergedBulkSnapshots[award] = it }
        }

    private suspend fun loadBulkLatestRaw(
        context: Context,
        award: GridActivityAward,
        forceRefresh: Boolean
    ): GridActivityBulkLatestSnapshot? = withContext(Dispatchers.IO) {
        val file = bulkFile(context, award)
        val cached = readBulk(context, award)
        val now = System.currentTimeMillis()
        if (!forceRefresh && cached != null && isCacheFreshForRefreshCycle(cached.downloadedAt, now)) {
            return@withContext cached
        }
        try {
            awaitRequestPermit(context)
            currentCoroutineContext().ensureActive()
            val connection =
                (URL(endpointForBulkLatest(award)).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 12_000
                    readTimeout = 20_000
                    instanceFollowRedirects = true
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "Look4Sat/1.0 (satellite grid activity)")
                    configureAggregateRequest(this, file, cached != null)
                }
            val responseEtag: String?
            val response = try {
                if (connection.responseCode == HttpURLConnection.HTTP_NOT_MODIFIED && cached != null) {
                    currentCoroutineContext().ensureActive()
                    val checkedAt = System.currentTimeMillis()
                    bulkCheckedFile(file).writeText(checkedAt.toString())
                    return@withContext cached.copy(downloadedAt = checkedAt)
                }
                checkSuccessfulResponse(connection)
                responseEtag = connection.getHeaderField("ETag")
                connection.inputStream.use { stream ->
                    val bytes = ByteArray(MAX_BYTES + 1)
                    var count = 0
                    while (count < bytes.size) {
                        val n = stream.read(bytes, count, bytes.size - count)
                        if (n < 0) break
                        count += n
                    }
                    if (count > MAX_BYTES) throw IOException("GridMaster latest data too large")
                    String(bytes, 0, count, Charsets.UTF_8)
                }
            } finally {
                connection.disconnect()
            }
            val parsed = parseBulkLatest(response, award.minimumGridCount)
            currentCoroutineContext().ensureActive()
            bulkCheckedFile(file).delete()
            etagFile(file).delete()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(response)
            if (!tmp.renameTo(file)) {
                file.writeText(response)
                tmp.delete()
            }
            saveEtag(file, responseEtag)
            GridActivityBulkLatestSnapshot(parsed, file.lastModified(), fromCache = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (limited: GridMasterRateLimitException) {
            pauseAfterRateLimit(context, limited.retryAfterMillis)
            cached
        } catch (_: Exception) {
            cached
        }
    }

    /** Build the public single-grid endpoint used to retrieve its latest operators. */
    internal fun endpointForGrid(grid: String, award: GridActivityAward): String {
        val normalized = normalizeGrid(grid) ?: throw IllegalArgumentException("Invalid Maidenhead grid")
        return "https://gridmaster.fr/api/grid.json?grid=" + normalized + "&award=" + award.apiCode
    }

    /**
     * Fetch one grid at a time for the selected grid's detail dialog and optional labels on
     * worked grids. The cache is shared by both and refreshed once per 10:00 UTC cycle.
     */
    suspend fun loadLatestCall(
        context: Context,
        grid: String,
        award: GridActivityAward = GridActivityAward.SATELLITE,
        forceRefresh: Boolean = false
    ): GridActivityLatestCallSnapshot = withContext(Dispatchers.IO) {
        val normalized = normalizeGrid(grid)
            ?: return@withContext GridActivityLatestCallSnapshot(emptyMap(), emptyMap(), emptySet())
        latestCallLoadMutex.withLock {
            val cacheFile = File(
                context.applicationContext.filesDir,
                "gridmaster_" + award.cacheFileName.removePrefix("gridmaster_")
                    .removeSuffix("_activity.json") + "_latest_calls.json"
            )
            val journalFile = File(
                context.applicationContext.filesDir,
                "gridmaster_" + award.cacheFileName.removePrefix("gridmaster_")
                    .removeSuffix("_activity.json") + "_latest_calls.jsonl"
            )
            val cache = loadLatestCallCache(award, cacheFile, journalFile)
            var entry = cache[normalized]
            val now = System.currentTimeMillis()
            if (forceRefresh || entry == null || !isCacheFreshForRefreshCycle(entry.checkedAt, now)) {
                try {
                    awaitRequestPermit(context)
                    currentCoroutineContext().ensureActive()
                    entry = CachedGridActivityCall(
                        checkedAt = System.currentTimeMillis(),
                        operators = fetchLatestOperators(normalized, award)
                    )
                    cache[normalized] = entry
                    mergedBulkSnapshots.remove(award)
                    try {
                        appendLatestCallCache(journalFile, normalized, entry)
                    } catch (_: Exception) {
                        // Fall back to the legacy snapshot format if appending the journal fails.
                        try {
                            writeLatestCallCache(cacheFile, cache)
                        } catch (_: Exception) {
                            // Keep the response usable for this session if disk caching fails.
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (limited: GridMasterRateLimitException) {
                    pauseAfterRateLimit(context, limited.retryAfterMillis)
                } catch (_: Exception) {
                    return@withLock snapshotForGrid(normalized, entry, shouldPauseQueue = true)
                }
            }
            snapshotForGrid(normalized, entry)
        }
    }

    private fun snapshotForGrid(
        grid: String,
        entry: CachedGridActivityCall?,
        shouldPauseQueue: Boolean = false
    ): GridActivityLatestCallSnapshot {
        val operators = entry?.operators?.takeIf { it.isNotEmpty() }?.let { mapOf(grid to it) }
            ?: emptyMap()
        val calls = operators[grid]?.firstOrNull()?.call?.let { mapOf(grid to it) } ?: emptyMap()
        return GridActivityLatestCallSnapshot(
            callsByGrid = calls,
            operatorsByGrid = operators,
            checkedGrids = if (entry != null) setOf(grid) else emptySet(),
            shouldPauseQueue = shouldPauseQueue,
            checkedAt = entry?.checkedAt ?: 0L
        )
    }

    /** Daily refresh at 10:00 UTC (18:00 Beijing time), independent of device timezone. */
    internal fun refreshCycle(now: Long): Long = (now - REFRESH_OFFSET_MS) / MILLIS_PER_UTC_DAY

    internal fun nextRefreshAt(now: Long): Long =
        (refreshCycle(now) + 1L) * MILLIS_PER_UTC_DAY + REFRESH_OFFSET_MS

    internal fun isCacheFreshForRefreshCycle(fetchedAt: Long, now: Long): Boolean =
        fetchedAt > 0L && now >= fetchedAt && refreshCycle(fetchedAt) == refreshCycle(now)

    /** Keep newer QSO dates; for equal dates use the more recently checked endpoint. */
    internal fun newerOperator(
        bulk: GridActivityRecentOperator?,
        detail: GridActivityRecentOperator?,
        preferDetailOnTie: Boolean
    ): GridActivityRecentOperator? {
        if (bulk == null) return detail
        if (detail == null) return bulk
        val bulkDate = bulk.date.orEmpty()
        val detailDate = detail.date.orEmpty()
        return when {
            detailDate > bulkDate -> detail
            detailDate < bulkDate -> bulk
            preferDetailOnTie -> detail
            else -> bulk
        }
    }

    // A 304 validates freshness without replacing the payload. Preserve its original
    // fetch time to prevent an unchanged bulk record from displacing a newer detail.
    private fun bulkCheckedFile(file: File) = File(file.parentFile, file.name + ".checked")

    private fun bulkCheckedAt(file: File): Long {
        val checked = try {
            bulkCheckedFile(file).takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull()
        } catch (_: IOException) {
            null
        }
        return maxOf(file.lastModified(), checked ?: 0L)
    }

    private fun etagFile(file: File) = File(file.parentFile, file.name + ".etag")

    private fun configureAggregateRequest(connection: HttpURLConnection, file: File, hasValidCache: Boolean) {
        // Revalidate HTTP caches as well as our own disk cache; the origin may return 304.
        connection.useCaches = false
        connection.setRequestProperty("Cache-Control", "no-cache")
        if (hasValidCache) {
            try {
                etagFile(file).takeIf { it.isFile }?.readText()?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { connection.setRequestProperty("If-None-Match", it) }
            } catch (_: IOException) {
                // No validator is needed for a normal GET.
            }
        }
    }

    private fun saveEtag(file: File, etag: String?) {
        try {
            if (!etag.isNullOrBlank()) etagFile(file).writeText(etag)
        } catch (_: IOException) {
            // A valid payload remains usable without an ETag.
        }
    }

    private fun loadDetailCache(context: Context, award: GridActivityAward): MutableMap<String, CachedGridActivityCall> {
        val prefix = "gridmaster_" + award.cacheFileName.removePrefix("gridmaster_")
            .removeSuffix("_activity.json") + "_latest_calls"
        return loadLatestCallCache(
            award,
            File(context.applicationContext.filesDir, "$prefix.json"),
            File(context.applicationContext.filesDir, "$prefix.jsonl")
        )
    }

    internal fun refillRequestBudget(
        state: RequestBudgetState,
        now: Long
    ): RequestBudgetState {
        if (now <= state.updatedAt) return state
        val replenished = state.tokens.coerceIn(0.0, REQUEST_BUDGET_CAPACITY) +
            (now - state.updatedAt).toDouble() / REQUEST_REFILL_INTERVAL_MS
        return state.copy(
            tokens = replenished.coerceAtMost(REQUEST_BUDGET_CAPACITY),
            updatedAt = now
        )
    }

    internal fun requestBudgetWaitMillis(
        state: RequestBudgetState,
        now: Long
    ): Long {
        val blockedWait = (state.blockedUntil - now).coerceAtLeast(0L)
        val tokenWait = if (state.tokens >= 1.0) {
            0L
        } else {
            kotlin.math.ceil(
                (1.0 - state.tokens.coerceAtLeast(0.0)) * REQUEST_REFILL_INTERVAL_MS
            ).toLong()
        }
        return maxOf(blockedWait, tokenWait)
    }

    /** Retry-After may be a delay in seconds or an HTTP date. */
    internal fun parseRetryAfterDelayMillis(header: String?, now: Long): Long {
        val value = header?.trim().orEmpty()
        if (value.isEmpty()) return REQUEST_REFILL_INTERVAL_MS
        value.toLongOrNull()?.let { seconds ->
            return seconds.coerceIn(1L, Long.MAX_VALUE / 1_000L) * 1_000L
        }
        val retryAt = try {
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
                .apply { isLenient = false }
                .parse(value)?.time
        } catch (_: Exception) {
            null
        }
        return retryAt?.minus(now)?.coerceAtLeast(1_000L) ?: REQUEST_REFILL_INTERVAL_MS
    }

    private fun requestBudgetFile(context: Context) =
        File(context.applicationContext.filesDir, REQUEST_BUDGET_FILE)

    private fun readRequestBudgetState(file: File, now: Long): RequestBudgetState {
        if (!file.isFile) return RequestBudgetState(REQUEST_BUDGET_CAPACITY, now)
        return try {
            val json = JSONObject(file.readText())
            RequestBudgetState(
                tokens = json.optDouble("tokens", 0.0).coerceIn(0.0, REQUEST_BUDGET_CAPACITY),
                updatedAt = json.optLong("updated_at", now).coerceAtMost(now),
                blockedUntil = json.optLong("blocked_until", 0L)
            )
        } catch (_: Exception) {
            // Corrupt state must not reset the local request budget to a full burst.
            RequestBudgetState(0.0, now)
        }
    }

    private fun writeRequestBudgetState(file: File, state: RequestBudgetState) {
        val json = JSONObject()
            .put("tokens", state.tokens)
            .put("updated_at", state.updatedAt)
            .put("blocked_until", state.blockedUntil)
        val temporary = File(file.parentFile, file.name + ".tmp")
        temporary.writeText(json.toString())
        if (!temporary.renameTo(file)) {
            file.writeText(json.toString())
            temporary.delete()
        }
    }

    /**
     * App-wide token bucket for all GridMaster endpoints used by this feature. This installation
     * caps its own burst at 80 to leave headroom within the documented 100-token IP-wide burst.
     * Other devices on the same IP cannot be observed locally, so the server remains authoritative.
     */
    private suspend fun awaitRequestPermit(context: Context) {
        val file = requestBudgetFile(context)
        while (true) {
            val waitMillis = requestBudgetMutex.withLock {
                val now = System.currentTimeMillis()
                val state = refillRequestBudget(readRequestBudgetState(file, now), now)
                val wait = requestBudgetWaitMillis(state, now)
                val updated = if (wait == 0L) state.copy(tokens = state.tokens - 1.0) else state
                writeRequestBudgetState(file, updated)
                wait
            }
            if (waitMillis == 0L) return
            delay(waitMillis)
        }
    }

    private suspend fun pauseAfterRateLimit(context: Context, retryAfterMillis: Long) {
        val file = requestBudgetFile(context)
        requestBudgetMutex.withLock {
            val now = System.currentTimeMillis()
            val state = refillRequestBudget(readRequestBudgetState(file, now), now)
            writeRequestBudgetState(
                file,
                state.copy(
                    tokens = 0.0,
                    updatedAt = now,
                    blockedUntil = maxOf(state.blockedUntil, now + retryAfterMillis)
                )
            )
        }
    }

    private fun checkSuccessfulResponse(connection: HttpURLConnection) {
        val code = connection.responseCode
        if (code == 429) {
            throw GridMasterRateLimitException(
                parseRetryAfterDelayMillis(
                    connection.getHeaderField("Retry-After"),
                    System.currentTimeMillis()
                )
            )
        }
        if (code != HttpURLConnection.HTTP_OK) {
            throw IOException("GridMaster HTTP $code")
        }
    }


    /** The bulk endpoint returns the latest QSO's call/date for every worked grid. */
    internal fun parseBulkLatest(
        json: String,
        minimumEntries: Int = 50
    ): Map<String, GridActivityRecentOperator> {
        val root = JSONObject(json)
        val worked = root.optJSONObject("worked")
            ?: throw IOException("GridMaster bulk response is missing worked{}")
        val result = LinkedHashMap<String, GridActivityRecentOperator>()
        val keys = worked.keys()
        while (keys.hasNext()) {
            val rawGrid = keys.next()
            val grid = normalizeGrid(rawGrid) ?: continue
            val entry = worked.optJSONObject(rawGrid) ?: continue
            val call = entry.optString("call").trim()
            if (call.isEmpty() || call.equals("null", ignoreCase = true)) continue
            val date = entry.optString("date").trim().takeIf {
                it.isNotEmpty() && !it.equals("null", ignoreCase = true)
            }
            result[grid] = GridActivityRecentOperator(call, date)
        }
        val declaredCount = root.optInt("grids", -1)
        if (result.size < minimumEntries || (declaredCount >= 0 && result.size != declaredCount)) {
            throw IOException("GridMaster bulk latest dataset is empty or incomplete")
        }
        return result
    }

    /** Parse up to all six recent operators from GridMaster's newest-first last[] list. */
    internal fun parseRecentOperators(json: String): List<GridActivityRecentOperator> {
        val last = JSONObject(json).optJSONArray("last")
            ?: throw IOException("GridMaster grid response is missing last[]")
        return (0 until last.length()).mapNotNull { index ->
            val entry = last.optJSONObject(index) ?: return@mapNotNull null
            val call = entry.optString("call").trim()
            if (call.isEmpty() || call.equals("null", ignoreCase = true)) {
                null
            } else {
                val date = entry.optString("date").trim().takeIf {
                    it.isNotEmpty() && !it.equals("null", ignoreCase = true)
                }
                GridActivityRecentOperator(call = call, date = date)
            }
        }.take(6)
    }

    /** The map label uses only the first (most recent) entry from last[]. */
    internal fun parseLatestCall(json: String): String? =
        parseRecentOperators(json).firstOrNull()?.call

    private data class CachedGridActivityCall(
        val checkedAt: Long,
        val operators: List<GridActivityRecentOperator>
    )

    private fun normalizeGrid(grid: String): String? {
        val normalized = grid.trim().uppercase(Locale.ROOT)
        return normalized.takeIf { it.matches(gridPattern) }
    }

    private fun loadLatestCallCache(
        award: GridActivityAward,
        legacyFile: File,
        journalFile: File
    ): MutableMap<String, CachedGridActivityCall> {
        val key = award.apiCode
        latestCallCaches[key]?.let { return it }
        val cache = try {
            readLatestCallCache(legacyFile)
        } catch (_: Exception) {
            mutableMapOf()
        }
        if (journalFile.isFile) {
            journalFile.forEachLine { line ->
                try {
                    val record = JSONObject(line)
                    val grid = normalizeGrid(record.optString("grid")) ?: return@forEachLine
                    parseCachedGridActivityCall(record)?.let { candidate ->
                        if (cache[grid]?.checkedAt?.let { it >= candidate.checkedAt } != true) {
                            cache[grid] = candidate
                        }
                    }
                } catch (_: Exception) {
                    // Ignore a truncated or malformed journal line; later entries remain usable.
                }
            }
        }
        latestCallCaches[key] = cache
        return cache
    }

    private fun readLatestCallCache(file: File): MutableMap<String, CachedGridActivityCall> {
        if (!file.isFile) return mutableMapOf()
        val root = JSONObject(file.readText())
        val result = mutableMapOf<String, CachedGridActivityCall>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val rawGrid = keys.next()
            val grid = normalizeGrid(rawGrid) ?: continue
            val entry = root.optJSONObject(rawGrid) ?: continue
            parseCachedGridActivityCall(entry)?.let { result[grid] = it }
        }
        return result
    }

    private fun parseCachedGridActivityCall(entry: JSONObject): CachedGridActivityCall? {
        val checkedAt = entry.optLong("checked_at", 0L)
        if (checkedAt <= 0L) return null
        // Read the old single-call cache format as a one-entry list for seamless upgrades.
        val operators = entry.optJSONArray("last")?.let { last ->
            (0 until last.length()).mapNotNull { index ->
                val item = last.optJSONObject(index) ?: return@mapNotNull null
                val call = item.optString("call").trim()
                if (call.isEmpty() || call.equals("null", ignoreCase = true)) null else {
                    val date = item.optString("date").trim().takeIf {
                        it.isNotEmpty() && !it.equals("null", ignoreCase = true)
                    }
                    GridActivityRecentOperator(call, date)
                }
            }.take(6)
        } ?: (entry.optString("call").trim().takeIf {
            it.isNotEmpty() && !it.equals("null", ignoreCase = true)
        }?.let { listOf(GridActivityRecentOperator(it, null)) } ?: emptyList())
        return CachedGridActivityCall(checkedAt, operators)
    }

    private fun appendLatestCallCache(
        file: File,
        grid: String,
        entry: CachedGridActivityCall
    ) {
        val record = JSONObject()
            .put("grid", grid)
            .put("checked_at", entry.checkedAt)
            .put("last", org.json.JSONArray().apply {
                entry.operators.forEach { operator ->
                    put(
                        JSONObject()
                            .put("call", operator.call)
                            .put("date", operator.date ?: JSONObject.NULL)
                    )
                }
            })
        file.appendText(record.toString() + "\n")
    }

    private fun writeLatestCallCache(
        file: File,
        cache: Map<String, CachedGridActivityCall>
    ) {
        val root = JSONObject()
        cache.forEach { (grid, entry) ->
            root.put(
                grid,
                JSONObject()
                    .put("checked_at", entry.checkedAt)
                    .put("last", org.json.JSONArray().apply {
                        entry.operators.forEach { operator ->
                            put(
                                JSONObject()
                                    .put("call", operator.call)
                                    .put("date", operator.date ?: JSONObject.NULL)
                            )
                        }
                    })
            )
        }
        val temporary = File(file.parentFile, file.name + ".tmp")
        temporary.writeText(root.toString())
        if (!temporary.renameTo(file)) {
            file.writeText(root.toString())
            temporary.delete()
        }
    }

    private fun fetchLatestOperators(
        grid: String,
        award: GridActivityAward
    ): List<GridActivityRecentOperator> {
        val connection = (URL(endpointForGrid(grid, award)).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "Look4Sat/1.0 (satellite grid activity)")
            useCaches = false
        }
        return try {
            checkSuccessfulResponse(connection)
            val response = connection.inputStream.use { stream ->
                val bytes = ByteArray(GRID_DETAIL_MAX_BYTES + 1)
                var count = 0
                while (count < bytes.size) {
                    val read = stream.read(bytes, count, bytes.size - count)
                    if (read < 0) break
                    count += read
                }
                if (count > GRID_DETAIL_MAX_BYTES) throw IOException("GridMaster grid response too large")
                String(bytes, 0, count, Charsets.UTF_8)
            }
            parseRecentOperators(response)
        } finally {
            connection.disconnect()
        }
    }

    /** Parse the Wavelog-compatible format: { "OL62": 12, ... } (values in 0..100). */
    internal fun parse(json: String, minimumEntries: Int = 50): Map<String, Int> {
        val obj = JSONObject(json)
        val result = LinkedHashMap<String, Int>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val raw = keys.next()
            if (raw.length < 4) continue
            val grid = raw.take(4).uppercase(Locale.ROOT)
            if (grid.length != 4 || grid[0] !in 'A'..'R' || grid[1] !in 'A'..'R' ||
                grid[2] !in '0'..'9' || grid[3] !in '0'..'9') continue
            val value = obj.opt(raw)
            if (value !is Number) continue
            val percentage = value.toDouble()
            if (percentage.isFinite() && percentage in 0.0..100.0) {
                result[grid] = percentage.toInt()
            }
        }
        // Prevent empty/error documents from masquerading as a successful refresh.
        if (result.size < minimumEntries) throw IOException("GridMaster dataset is empty or incomplete")
        return result
    }
}
