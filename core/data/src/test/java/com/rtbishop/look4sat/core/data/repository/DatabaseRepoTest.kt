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

import com.rtbishop.look4sat.core.domain.model.DataSourcesSettings
import com.rtbishop.look4sat.core.domain.model.DatabaseState
import com.rtbishop.look4sat.core.domain.model.GridQso
import com.rtbishop.look4sat.core.domain.model.OtherSettings
import com.rtbishop.look4sat.core.domain.model.PassesSettings
import com.rtbishop.look4sat.core.domain.model.RCSettings
import com.rtbishop.look4sat.core.domain.model.RadioControlSettings
import com.rtbishop.look4sat.core.domain.model.SatItem
import com.rtbishop.look4sat.core.domain.model.SatRadio
import com.rtbishop.look4sat.core.domain.predict.GeoPos
import com.rtbishop.look4sat.core.domain.predict.OrbitalData
import com.rtbishop.look4sat.core.domain.predict.OrbitalObject
import com.rtbishop.look4sat.core.domain.repository.ISettingsRepo
import com.rtbishop.look4sat.core.domain.source.ILocalSource
import com.rtbishop.look4sat.core.domain.source.IRemoteSource
import com.rtbishop.look4sat.core.domain.source.NetworkResult
import com.rtbishop.look4sat.core.domain.source.Sources
import com.rtbishop.look4sat.core.domain.utility.DataParser
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class DatabaseRepoTest {

    private val dispatcher = StandardTestDispatcher()
    private val dataParser = DataParser(dispatcher)

    // fixtures carry a current epoch: stale entries are pruned on every remote update
    private val todayEpoch = LocalDate.now().let { "%02d%03d".format(it.year % 100, it.dayOfYear) }
    private val fresherEpoch = "$todayEpoch.71955234".toDouble()

    @Test
    fun `ISS SupGP is cached as segments and never merged as one future TLE`() = runTest(dispatcher) {
        val url = Sources.ISS_SUPGP_URL
        val localSource = FakeLocalSource()
        val remoteSource = FakeRemoteSource().apply {
            networkStreams[url] = { issSupGpStream() }
        }
        val settings = FakeSettingsRepo(DataSourcesSettings(listOf(url), emptyList()))
        val repository = DatabaseRepo(dispatcher, dataParser, localSource, remoteSource, settings)

        repository.updateFromRemote()

        val cached = settings.getIssSupGpSegments()
        assertEquals(5, cached.size)
        assertEquals(listOf(25544), settings.satelliteTypeIdsByType["ISS SupGP"])
        assertEquals(1, localSource.insertedEntries.size)
        assertTrue(localSource.insertedEntries.single().epochDaynum <=
            OrbitalData.timeToDaynum(System.currentTimeMillis()))
        // A new update with a malformed body must not discard offline predictions.
        remoteSource.networkStreams[url] = { "broken payload".byteInputStream() }
        repository.updateFromRemote()
        assertEquals(cached, settings.getIssSupGpSegments())
        assertEquals(422, settings.dataSourcesStatus.value[url])
    }

    private fun issSupGpStream(): InputStream {
        val now = LocalDateTime.now(ZoneOffset.UTC).minusHours(12)
        val start = now.withHour(now.hour / 6 * 6).withMinute(0).withSecond(0).withNano(0)
        val tle1 = "1 25544C 98067A   26320.50000000  .00077894  00000+0  13883-2 0    11"
        val tle2 = "2 25544  51.6326 266.3575 0007583  31.4086 350.5637 15.49405157    15"
        return (0..4).joinToString("\n") { index ->
            val epochTime = start.plusHours(index * 6L)
            val fractionalDay = (epochTime.hour / 6) * 25_000_000
            val epoch = "%02d%03d.%08d".format(
                Locale.US, epochTime.year % 100, epochTime.dayOfYear, fractionalDay
            )
            "ISS [Segment %02d]".format(Locale.US, index + 1) +
                "\n" + tle1.replaceRange(18, 32, epoch) + "\n" + tle2
        }.byteInputStream()
    }

    @Test
    fun `independent 24h SupGP check downloads no GP and preserves 48h timestamp`() = runTest(dispatcher) {
        val ordinaryUrl = Sources.satelliteDataUrls.getValue("All")
        val supGpUrl = Sources.ISS_SUPGP_URL
        val local = FakeLocalSource()
        val remote = FakeRemoteSource().apply {
            networkStreams[supGpUrl] = { issSupGpStream() }
            networkStreams[ordinaryUrl] = { validCsvStream() }
        }
        val settings = FakeSettingsRepo(
            DataSourcesSettings(listOf(ordinaryUrl, supGpUrl), emptyList())
        )
        val savedUpdateTime = 1_000_000L
        settings.updateDatabaseState(DatabaseState(0, 0, savedUpdateTime))
        val repository = DatabaseRepo(dispatcher, dataParser, local, remote, settings)

        repository.updateIssSupGp()

        assertEquals(listOf(supGpUrl), remote.requestedUrls)
        assertEquals(savedUpdateTime, settings.databaseState.value.updateTimestamp)
        assertTrue(settings.getIssSupGpLastCheckMillis() > savedUpdateTime)
        assertEquals(5, settings.getIssSupGpSegments().size)
        assertEquals(listOf(25544), settings.satelliteTypeIdsByType["ISS SupGP"])
    }

    @Test
    fun `daily SupGP check never downloads a disabled source`() = runTest(dispatcher) {
        val remote = FakeRemoteSource().apply {
            networkStreams[Sources.ISS_SUPGP_URL] = { issSupGpStream() }
        }
        val settings = FakeSettingsRepo(
            DataSourcesSettings(
                listOf(Sources.ISS_SUPGP_URL), emptyList(),
                satelliteEnabled = listOf(false)
            )
        )
        DatabaseRepo(dispatcher, dataParser, FakeLocalSource(), remote, settings).updateIssSupGp()
        assertTrue(remote.requestedUrls.isEmpty())
        assertEquals(0L, settings.getIssSupGpLastCheckMillis())
    }

    @Test
    fun `manual satellite import parses csv stream from content uri`() = runTest(dispatcher) {
        val uri = "content://look4sat/import/satellites"
        val localSource = FakeLocalSource()
        val remoteSource = FakeRemoteSource().apply {
            fileStreams[uri] = { validCsvStream() }
        }
        val settingsRepo = FakeSettingsRepo()
        val repository = DatabaseRepo(dispatcher, dataParser, localSource, remoteSource, settingsRepo)

        repository.updateTLEFromFile(uri)

        assertEquals(1, localSource.insertedEntries.size)
        assertEquals(25544, localSource.insertedEntries.first().catnum)
        assertEquals(listOf(25544), settingsRepo.satelliteTypeIdsByType["Other"])
        assertTrue(settingsRepo.databaseState.value.numberOfSatellites > 0)
    }

    @Test
    fun `empty manual imports preserve the previous update time and custom satellite filter`() = runTest(dispatcher) {
        val invalid = "content://look4sat/import/invalid"
        val remote = FakeRemoteSource().apply { fileStreams[invalid] = { "not orbital data".byteInputStream() } }
        val settings = FakeSettingsRepo()
        settings.updateDatabaseState(DatabaseState(0, 0, 1000L))
        settings.setSatelliteTypeIds("Other", listOf(44909))
        val repo = DatabaseRepo(dispatcher, dataParser, FakeLocalSource(), remote, settings)

        assertEquals(0, repo.updateTLEFromFile(invalid))
        assertEquals(0, repo.updateTransceiversFromFile(invalid))
        assertEquals(0, repo.updateTLEFromFile("content://look4sat/import/missing"))
        assertEquals(1000L, settings.databaseState.value.updateTimestamp)
        assertEquals(listOf(44909), settings.satelliteTypeIdsByType["Other"])
    }

    @Test
    fun `manual satellite import keeps tle support`() = runTest(dispatcher) {
        val uri = "content://look4sat/import/legacy"
        val localSource = FakeLocalSource()
        val remoteSource = FakeRemoteSource().apply {
            fileStreams[uri] = { validTleStream() }
        }
        val settingsRepo = FakeSettingsRepo()
        val repository = DatabaseRepo(dispatcher, dataParser, localSource, remoteSource, settingsRepo)

        repository.updateTLEFromFile(uri)

        assertEquals(1, localSource.insertedEntries.size)
        assertEquals(25544, localSource.insertedEntries.first().catnum)
    }

    @Test
    fun `custom data source imports omm csv from web`() = runTest(dispatcher) {
        val customCsvUrl = "https://example.com/custom-omm.csv"
        val localSource = FakeLocalSource()
        val remoteSource = FakeRemoteSource().apply {
            networkStreams[customCsvUrl] = { validCsvStream() }
        }
        val settingsRepo = FakeSettingsRepo(
            dataSources = DataSourcesSettings(
                satelliteUrls = listOf(customCsvUrl),
                transceiversUrls = emptyList()
            )
        )
        val repository = DatabaseRepo(dispatcher, dataParser, localSource, remoteSource, settingsRepo)

        repository.updateFromRemote()

        assertTrue(localSource.insertedEntries.any { it.catnum == 25544 })
        assertEquals(listOf(25544), settingsRepo.satelliteTypeIdsByType["Other"])
    }

    @Test
    fun `remote update imports SatNOGS OMM JSON and merges Alpha-5 IDs`() = runTest(dispatcher) {
        val satnogsUrl = Sources.satelliteDataUrls.getValue("SatNOGS")
        val localSource = FakeLocalSource()
        val remoteSource = FakeRemoteSource().apply {
            networkStreams[satnogsUrl] = {
                val epoch = LocalDate.now(ZoneOffset.UTC).toString()
                val row = """{"OBJECT_NAME":"SO-131","NORAD_CAT_ID":101101,"EPOCH":"${epoch}T12:00:00Z","MEAN_MOTION":15.0,"ECCENTRICITY":0.001,"INCLINATION":51.0,"RA_OF_ASC_NODE":100.0,"ARG_OF_PERICENTER":200.0,"MEAN_ANOMALY":300.0,"BSTAR":0.0001,"MEAN_MOTION_DOT":0.00001}"""
                "[$row,${row.replace("SO-131", "SO-132").replace("101101", "101102")}]".byteInputStream()
            }
            networkStreams["https://example.com/legacy.txt"] = {
                val tle1 = "1 25544C 98067A   26320.50000000  .00077894  00000+0  13883-2 0    11"
                val tle2 = "2 25544  51.6326 266.3575 0007583  31.4086 350.5637 15.49405157    15"
                listOf("A1101", "A1102").joinToString("\n") { id ->
                    "Legacy $id\n" + tle1.replaceRange(2, 7, id)
                        .replaceRange(18, 32, "$todayEpoch.10000000") + "\n" +
                        tle2.replaceRange(2, 7, id)
                }.byteInputStream()
            }
        }
        val settingsRepo = FakeSettingsRepo(
            dataSources = DataSourcesSettings(
                satelliteUrls = listOf(satnogsUrl, "https://example.com/legacy.txt"),
                transceiversUrls = emptyList()
            )
        )
        val repository = DatabaseRepo(dispatcher, dataParser, localSource, remoteSource, settingsRepo)

        repository.updateFromRemote()

        assertEquals(listOf(101101, 101102), localSource.insertedEntries.map { it.catnum }.sorted())
        assertEquals(listOf("SO-131", "SO-132"), localSource.insertedEntries.sortedBy { it.catnum }.map { it.name })
        assertTrue(localSource.insertedEntries.all { it.meanmo == 15.0 })
        assertEquals(listOf(101101, 101102), settingsRepo.satelliteTypeIdsByType["SatNOGS"])
        assertTrue(localSource.insertedEntries.single { it.catnum == 101101 }.catnum in Sources.amSatFmCatnums)
        assertTrue(localSource.insertedEntries.single { it.catnum == 101102 }.catnum in Sources.amSatLinearCatnums)
    }

    @Test
    fun `remote update persists All source type ids`() = runTest(dispatcher) {
        // Regression: "All" (CelesTrak active) is a real TLE source type whose
        // ids must be persisted on sync — the old `if (type == "All") return`
        // silently dropped them, making the "All" filter resolve to nothing.
        val allUrl = Sources.satelliteDataUrls.getValue("All")
        val localSource = FakeLocalSource()
        val remoteSource = FakeRemoteSource().apply {
            networkStreams[allUrl] = { validCsvStream() }
        }
        val settingsRepo = FakeSettingsRepo(
            dataSources = DataSourcesSettings(
                satelliteUrls = listOf(allUrl),
                transceiversUrls = emptyList()
            )
        )
        val repository = DatabaseRepo(dispatcher, dataParser, localSource, remoteSource, settingsRepo)

        repository.updateFromRemote()

        assertEquals(listOf(25544), settingsRepo.satelliteTypeIdsByType["All"])
    }

    @Test
    fun `failed and empty remote source preserve the last good type cache`() = runTest(dispatcher) {
        val amsatUrl = Sources.satelliteDataUrls.getValue("Amsat")
        val settingsRepo = FakeSettingsRepo(
            dataSources = DataSourcesSettings(
                satelliteUrls = listOf(amsatUrl),
                transceiversUrls = emptyList()
            )
        )
        settingsRepo.setSatelliteTypeIds("Amsat", listOf(25544, 40931))
        val remoteSource = FakeRemoteSource()
        val repository = DatabaseRepo(dispatcher, dataParser, FakeLocalSource(), remoteSource, settingsRepo)

        // Missing source -> 404; do not wipe the previous classification.
        repository.updateFromRemote()
        assertEquals(listOf(25544, 40931), settingsRepo.satelliteTypeIdsByType["Amsat"])

        // HTTP 200 with no parseable entries must also preserve the cache.
        remoteSource.networkStreams[amsatUrl] = { "".byteInputStream() }
        repository.updateFromRemote()
        assertEquals(listOf(25544, 40931), settingsRepo.satelliteTypeIdsByType["Amsat"])

        // A valid refresh replaces the old cache.
        remoteSource.networkStreams[amsatUrl] = { validTleStream() }
        repository.updateFromRemote()
        assertEquals(listOf(25544), settingsRepo.satelliteTypeIdsByType["Amsat"])
    }

    @Test
    fun `remote update takes the freshest elements and the preferred name`() = runTest(dispatcher) {
        val primaryUrl = "https://example.com/primary.txt"
        val secondaryUrl = "https://example.com/secondary.txt"
        val localSource = FakeLocalSource()
        val remoteSource = FakeRemoteSource().apply {
            networkStreams[primaryUrl] = { validTleStream() }
            networkStreams[secondaryUrl] = { fresherTleStream() }
        }
        val settingsRepo = FakeSettingsRepo(
            dataSources = DataSourcesSettings(
                satelliteUrls = listOf(primaryUrl, secondaryUrl),
                transceiversUrls = emptyList()
            )
        )
        val repository = DatabaseRepo(dispatcher, dataParser, localSource, remoteSource, settingsRepo)

        repository.updateFromRemote()

        val entry = localSource.insertedEntries.single { it.catnum == 25544 }
        assertEquals("ISS (ZARYA)", entry.name)
        assertEquals(fresherEpoch, entry.epoch, 1e-8)
    }

    @Test
    fun `manual satellite import does not overwrite fresher data`() = runTest(dispatcher) {
        val freshUri = "content://look4sat/import/fresh"
        val staleUri = "content://look4sat/import/stale"
        val localSource = FakeLocalSource()
        val remoteSource = FakeRemoteSource().apply {
            fileStreams[freshUri] = { fresherTleStream() }
            fileStreams[staleUri] = { validTleStream() }
        }
        val settingsRepo = FakeSettingsRepo()
        val repository = DatabaseRepo(dispatcher, dataParser, localSource, remoteSource, settingsRepo)

        assertEquals(1, repository.updateTLEFromFile(freshUri))
        assertEquals(1, repository.updateTLEFromFile(staleUri))
        assertEquals(fresherEpoch, localSource.insertedEntries.single().epoch, 1e-8)
    }

    @Test
    fun `remote update renames satellites even when their elements are not newer`() = runTest(dispatcher) {
        val preferredUrl = "https://example.com/preferred.txt"
        val freshUrl = "https://example.com/fresh.txt"
        val localSource = FakeLocalSource()
        val remoteSource = FakeRemoteSource().apply {
            networkStreams[freshUrl] = { fresherTleStream() }
        }
        val settingsRepo = FakeSettingsRepo(
            dataSources = DataSourcesSettings(
                satelliteUrls = listOf(freshUrl),
                transceiversUrls = emptyList()
            )
        )
        val repository = DatabaseRepo(dispatcher, dataParser, localSource, remoteSource, settingsRepo)
        repository.updateFromRemote()
        assertEquals("ISS", localSource.insertedEntries.single().name)

        // the user moves a source with older elements, but a better name, to the top of the list
        remoteSource.networkStreams[preferredUrl] = { validTleStream() }
        settingsRepo.dataSourcesSettings.value = DataSourcesSettings(
            satelliteUrls = listOf(preferredUrl, freshUrl),
            transceiversUrls = emptyList()
        )
        repository.updateFromRemote()

        val entry = localSource.insertedEntries.single()
        assertEquals("ISS (ZARYA)", entry.name)
        assertEquals(fresherEpoch, entry.epoch, 1e-8)
    }

    @Test
    fun `failed remote update records the attempt without claiming success`() = runTest(dispatcher) {
        val failingUrl = "https://example.com/offline.txt"
        val localSource = FakeLocalSource()
        val remoteSource = FakeRemoteSource()
        val settingsRepo = FakeSettingsRepo(
            dataSources = DataSourcesSettings(
                satelliteUrls = listOf(failingUrl),
                transceiversUrls = emptyList()
            )
        )
        settingsRepo.databaseState.value = DatabaseState(0, 0, 1_000L)
        val repository = DatabaseRepo(dispatcher, dataParser, localSource, remoteSource, settingsRepo)
        repository.updateFromRemote()

        // the update timestamp stays put so the data is not presented as fresh, while the recorded
        // attempt keeps the next app launch from hammering a source that is already failing
        assertEquals(1_000L, settingsRepo.databaseState.value.updateTimestamp)
    }

    @Test
    fun `remote update prunes satellites no source refreshed for a month`() = runTest(dispatcher) {
        val url = "https://example.com/fresh.txt"
        val localSource = FakeLocalSource()
        val remoteSource = FakeRemoteSource().apply {
            networkStreams[url] = { fresherTleStream() }
        }
        val settingsRepo = FakeSettingsRepo(
            dataSources = DataSourcesSettings(
                satelliteUrls = listOf(url),
                transceiversUrls = emptyList()
            )
        )
        val repository = DatabaseRepo(dispatcher, dataParser, localSource, remoteSource, settingsRepo)
        // a satellite that disappeared from every catalog: elements stored a month and a half ago
        val staleDate = LocalDate.now().minusDays(45)
        val staleEpoch = "%02d%03d".format(staleDate.year % 100, staleDate.dayOfYear).toDouble() + 0.5
        localSource.insertEntries(
            listOf(OrbitalData("OLD SAT", staleEpoch, 15.5, 0.001, 51.6, 309.4, 203.6, 299.8, 99999, 0.0003, 0.0000128))
        )

        repository.updateFromRemote()

        assertEquals(listOf(25544), localSource.insertedEntries.map { it.catnum })
    }

    @Test
    fun `one failed radio feed preserves previously cached radios until all feeds recover`() = runTest(dispatcher) {
        val feedA = "https://example.com/radio-a.json"
        val feedB = "https://example.com/radio-b.json"
        val source = FakeLocalSource()
        val network = FakeRemoteSource().apply {
            networkStreams[feedA] = { radioJson("newA") }
        }
        val settings = FakeSettingsRepo(DataSourcesSettings(
            satelliteUrls = emptyList(), transceiversUrls = listOf(feedA, feedB)
        ))
        source.insertRadios(listOf(radio("cachedB")))
        val repository = DatabaseRepo(dispatcher, dataParser, source, network, settings)
        repository.updateFromRemote()
        assertEquals(0, source.managedRadioDeletes)
        assertTrue(source.radioIds.containsAll(listOf("cachedB", "newA")))

        network.networkStreams[feedB] = { radioJson("newB") }
        repository.updateFromRemote()
        assertEquals(1, source.managedRadioDeletes)
        assertTrue(source.radioIds.containsAll(listOf("newA", "newB")))
        assertTrue("stale records are dropped only after full success", "cachedB" !in source.radioIds)
    }

    @Test
    fun `healthy primary feeds do not request automatic backups`() = runTest(dispatcher) {
        val sat = "https://example.com/sat.csv"
        val tx = "https://example.com/radio.json"
        val remote = FakeRemoteSource().apply {
            networkStreams[sat] = { validCsvStream() }
            networkStreams[tx] = { radioJson("primary") }
        }
        val settings = FakeSettingsRepo(DataSourcesSettings(listOf(sat), listOf(tx)))
        DatabaseRepo(dispatcher, dataParser, FakeLocalSource(), remote, settings).updateFromRemote()
        assertEquals(setOf(sat, tx), remote.requestedUrls.toSet())
    }

    @Test
    fun `backup lines stop after first valid response and filter inactive radios`() = runTest(dispatcher) {
        val sat = "https://example.com/sat.csv"
        val tx = "https://example.com/radio.json"
        val sats = Sources.authskinSatelliteDataUrls.values.toList()
        val radios = Sources.authskinTransceiversDataUrls.values.toList()
        val remote = FakeRemoteSource().apply {
            networkStreams[sat] = { "invalid".byteInputStream() }
            networkStreams[sats[1]] = { validCsvStream() }
            networkStreams[radios[0]] = { radioJson("active", "active") }
        }
        val local = FakeLocalSource()
        val settings = FakeSettingsRepo(DataSourcesSettings(listOf(sat), listOf(tx)))
        DatabaseRepo(dispatcher, dataParser, local, remote, settings).updateFromRemote()
        assertEquals(sats.take(2), remote.requestedUrls.filter { it in sats })
        assertEquals(radios.take(1), remote.requestedUrls.filter { it in radios })
        assertEquals(422, settings.dataSourcesStatus.value[sat])
        assertEquals(200, settings.dataSourcesStatus.value[sats[1]])
        assertTrue(local.insertedEntries.any { it.catnum == 25544 })
        assertTrue("active" in local.radioIds)
        assertEquals(0, local.managedRadioDeletes)
        val inactive = dataParser.parseJSONStream(radioJson("inactive", "inactive"), activeOnly = true)
        assertTrue(inactive.isEmpty())
    }

    @Test
    fun `backup switches are independent`() = runTest(dispatcher) {
        val sat = "https://example.com/sat.csv"
        val tx = "https://example.com/radio.json"
        val remote = FakeRemoteSource()
        val settings = FakeSettingsRepo(DataSourcesSettings(
            listOf(sat), listOf(tx), satelliteBackupEnabled = false
        ))
        DatabaseRepo(dispatcher, dataParser, FakeLocalSource(), remote, settings).updateFromRemote()
        assertTrue(remote.requestedUrls.none { it in Sources.authskinSatelliteDataUrls.values })
        assertEquals(Sources.authskinTransceiversDataUrls.values.toList(),
            remote.requestedUrls.filter { it in Sources.authskinTransceiversDataUrls.values })
    }

    private fun radio(uuid: String): SatRadio = SatRadio(
        uuid, uuid, true, 145800000, null, "FM", null, null, null, false, 25544
    )

    private fun radioJson(uuid: String, status: String = "active"): InputStream = """
        [{"uuid":"$uuid","description":"$uuid","status":"$status","alive":true,"downlink_low":145800000,
          "downlink_high":null,"mode":"FM","uplink_low":null,"uplink_high":null,
          "uplink_mode":null,"invert":false,"norad_cat_id":25544}]
    """.trimIndent().byteInputStream()

    private fun validCsvStream(): InputStream = """
        OBJECT_NAME,OBJECT_ID,EPOCH,MEAN_MOTION,ECCENTRICITY,INCLINATION,RA_OF_ASC_NODE,ARG_OF_PERICENTER,MEAN_ANOMALY,EPHEMERIS_TYPE,CLASSIFICATION_TYPE,NORAD_CAT_ID,ELEMENT_SET_NO,REV_AT_EPOCH,BSTAR,MEAN_MOTION_DOT,MEAN_MOTION_DDOT
        ISS (ZARYA),1998-067A,${LocalDate.now()}T12:28:09.322176,15.48582035,.0004694,51.6447,309.4881,203.6966,299.8876,0,U,25544,999,31220,.31985E-4,.1288E-4,0
    """.trimIndent().byteInputStream()

    private fun validTleStream(): InputStream = """
        ISS (ZARYA)
        1 25544U 98067A   $todayEpoch.51955234  .00001288  00000+0  31985-4 0  9990
        2 25544  51.6447 309.4881 0004694 203.6966 299.8876 15.48582035312205
    """.trimIndent().byteInputStream()

    private fun fresherTleStream(): InputStream = """
        ISS
        1 25544U 98067A   $todayEpoch.71955234  .00001288  00000+0  31985-4 0  9990
        2 25544  51.6447 309.4881 0004694 203.6966 299.8876 15.48582035312205
    """.trimIndent().byteInputStream()

    private fun jamxTleStream(): InputStream = """
        JAMX-0825b
        1 98248U          $todayEpoch.16675926  .00015724  00000-0  97477-3 0 00013
        2 98248 097.5373 310.9694 0011309 278.1232 340.7230 15.09766181000012
    """.trimIndent().byteInputStream()
}

private class FakeRemoteSource : IRemoteSource {
    val fileStreams: MutableMap<String, () -> InputStream> = mutableMapOf()
    val networkStreams: MutableMap<String, () -> InputStream> = mutableMapOf()
    val requestedUrls = mutableListOf<String>()

    override suspend fun getFileStream(uri: String): InputStream? = fileStreams[uri]?.invoke()

    override suspend fun getNetworkStream(url: String): NetworkResult {
        requestedUrls += url
        return networkStreams[url]?.let { NetworkResult(200, it()) } ?: NetworkResult(404, null)
    }

    override suspend fun getAmSatCatalog(): String? = null

    override suspend fun getAmSatReports(hours: Int, limit: Int): String? = null

    override suspend fun submitAmSatReport(payloadJson: String): Pair<Int, String>? = null
}

private class FakeLocalSource : ILocalSource {
    val insertedEntries = mutableListOf<OrbitalData>()
    private val insertedRadios = mutableListOf<SatRadio>()
    var managedRadioDeletes = 0
    val radioIds: Set<String> get() = insertedRadios.mapTo(mutableSetOf()) { it.uuid }

    override suspend fun getEntriesTotal(): Int = insertedEntries.size

    override suspend fun getEntriesList(): List<SatItem> =
        insertedEntries.map { SatItem(it.catnum, it.name) }

    override suspend fun getEntriesWithIds(ids: List<Int>): List<OrbitalObject> = emptyList()

    override suspend fun getEntriesEpochs(): Map<Int, Double> =
        insertedEntries.associate { entry -> entry.catnum to entry.epoch }

    override suspend fun getEntriesNames(): Map<Int, String> =
        insertedEntries.associate { entry -> entry.catnum to entry.name }

    override suspend fun renameEntries(names: Map<Int, String>) = names.forEach { (catnum, name) ->
        val index = insertedEntries.indexOfFirst { entry -> entry.catnum == catnum }
        if (index >= 0) insertedEntries[index] = insertedEntries[index].copy(name = name)
    }

    override suspend fun deleteEntriesWithIds(ids: List<Int>) {
        insertedEntries.removeAll { entry -> entry.catnum in ids }
    }

    override suspend fun insertEntries(entries: List<OrbitalData>) {
        insertedEntries += entries
    }

    override suspend fun deleteEntries() {
        insertedEntries.clear()
    }

    override suspend fun getIdsWithModes(modes: List<String>): List<Int> = emptyList()
    override suspend fun getIdsWithModesAndUplink(modes: List<String>): List<Int> = emptyList()
    override suspend fun getIdsWithModesAndAmateur(modes: List<String>): List<Int> = emptyList()

    override suspend fun getRadiosTotal(): Int = insertedRadios.size

    override suspend fun getRadiosWithId(id: Int): List<SatRadio> = emptyList()

    override suspend fun insertRadios(radios: List<SatRadio>, isCustom: Boolean) {
        insertedRadios += radios.map { it.copy(isCustom = isCustom) }
    }

    override suspend fun deleteManagedRadios() {
        managedRadioDeletes++
        insertedRadios.removeAll { !it.isCustom }
    }

    override suspend fun deleteRadios() {
        insertedRadios.clear()
    }
}

private class FakeSettingsRepo(dataSources: DataSourcesSettings = defaultDataSourcesSettings()) : ISettingsRepo {

    override val appVersionName: String = "test"

    override val selectedIds: StateFlow<List<Int>> = MutableStateFlow(emptyList())

    override val selectedTypes: StateFlow<List<String>> = MutableStateFlow(emptyList())

    override val passesSettings: StateFlow<PassesSettings> = MutableStateFlow(
        PassesSettings(hoursAhead = 24, minElevation = 0.0, selectedModes = emptyList())
    )

    override val stationPosition: StateFlow<GeoPos> = MutableStateFlow(GeoPos(0.0, 0.0))

    override val databaseState: MutableStateFlow<DatabaseState> = MutableStateFlow(DatabaseState(0, 0, 0L))

    override val rcSettings: StateFlow<RCSettings> = MutableStateFlow(
        RCSettings(false, "", "", "", false, "", "", "", 0L, false, "", "", "", false, "", "")
    )

    override val otherSettings: StateFlow<OtherSettings> = MutableStateFlow(
        OtherSettings(
            false, false, false, false, false, false, false,
            shouldSeeWarning = false, shouldSeeWhatsNew = false
        )
    )

    override val dataSourcesSettings: MutableStateFlow<DataSourcesSettings> = MutableStateFlow(dataSources)

    override val radioControlSettings: StateFlow<RadioControlSettings> = MutableStateFlow(
        RadioControlSettings(false, RadioControlSettings.MODEL_YAESU_FT817, "", "", "", "", 9600)
    )

    val satelliteTypeIdsByType = mutableMapOf<String, List<Int>>()
    private var issSupGp = emptyList<OrbitalData>()
    private var issSupGpLastCheckMillis = 0L
    override fun getIssSupGpSegments(): List<OrbitalData> = issSupGp
    override fun setIssSupGpSegments(segments: List<OrbitalData>) {
        issSupGp = segments
    }
    override fun getIssSupGpLastCheckMillis(): Long = issSupGpLastCheckMillis
    override fun setIssSupGpLastCheckMillis(timestamp: Long) {
        issSupGpLastCheckMillis = timestamp
    }

    override fun setSelectedIds(ids: List<Int>) = Unit

    override fun setSelectedTypes(types: List<String>) = Unit

    override fun setPassesSettings(settings: PassesSettings) = Unit

    override fun setStationPosition(latitude: Double, longitude: Double, altitude: Double): Boolean = true

    override fun setStationPosition(): Boolean = true

    override fun setStationPosition(locator: String): Boolean = true

    override fun getCurrentGrid(): String? = null

    override fun getSatelliteTypesIds(types: List<String>): List<Int> = emptyList()

    override fun setSatelliteTypeIds(type: String, ids: List<Int>) {
        satelliteTypeIdsByType[type] = ids
    }

    override fun updateDatabaseState(state: DatabaseState) {
        databaseState.value = state
    }

    override fun updateRCSettings(settings: RCSettings) = Unit

    override fun updateOtherSettings(transform: (OtherSettings) -> OtherSettings) = Unit

    override fun updateDataSourcesSettings(settings: DataSourcesSettings) {
        dataSourcesSettings.value = settings
    }

    override val dataSourcesStatus: StateFlow<Map<String, Int>> = MutableStateFlow(emptyMap())

    override fun updateDataSourcesStatus(status: Map<String, Int>) {
        (dataSourcesStatus as? MutableStateFlow)?.value = status
    }

    override fun updateRadioControlSettings(settings: RadioControlSettings) = Unit

    override fun getSatelliteOffset(catnum: Int): String = ""
    override fun getSatelliteMode(catnum: Int): String = ""
    override fun setSatelliteMode(catnum: Int, mode: String) {}

    override fun setSatelliteOffset(catnum: Int, offset: String) = Unit

    override fun getAmSatCallsign(): String = ""

    override fun setAmSatCallsign(callsign: String) = Unit





    override val wavelogUploadSettings: StateFlow<com.rtbishop.look4sat.core.domain.model.WavelogUploadSettings> =
        MutableStateFlow(com.rtbishop.look4sat.core.domain.model.WavelogUploadSettings())

    override fun updateWavelogUploadSettings(settings: com.rtbishop.look4sat.core.domain.model.WavelogUploadSettings) = Unit

    override fun getWorkedGrids(): Set<String> = emptySet()

    private val workedGrids = MutableStateFlow(emptySet<String>())

    override fun setWorkedGrids(grids: Set<String>) {
        workedGrids.value = grids
    }

    override val lotwSettings: StateFlow<com.rtbishop.look4sat.core.domain.model.LoTWSettings> =
        MutableStateFlow(com.rtbishop.look4sat.core.domain.model.LoTWSettings())

    override fun updateLoTWSettings(settings: com.rtbishop.look4sat.core.domain.model.LoTWSettings) = Unit
    override fun getLastLotwSyncDate(): String = ""
    override fun setLastLotwSyncDate(date: String) = Unit
    override fun getLastLotwSyncCallsign(): String = ""
    override fun setLastLotwSyncCallsign(callsign: String) = Unit
    override fun getWavelogStations(): List<com.rtbishop.look4sat.core.domain.repository.WavelogStationInfo> = emptyList()
    override fun setWavelogStations(stations: List<com.rtbishop.look4sat.core.domain.repository.WavelogStationInfo>) = Unit
    override fun getWavelogSyncCursors(): Map<String, Long> = emptyMap()
    override fun setWavelogSyncCursors(cursors: Map<String, Long>) = Unit
    override fun getWavelogSyncUrl(): String = ""
    override fun setWavelogSyncUrl(url: String) = Unit
    override fun getLastWavelogSyncEpochMs(): Long = 0L
    override fun setLastWavelogSyncEpochMs(value: Long) = Unit
    override fun getLastWavelogFullSyncEpochMs(): Long = 0L
    override fun setLastWavelogFullSyncEpochMs(value: Long) = Unit
    override fun getLastWavelogConfirmationSyncEpochMs(): Long = 0L
    override fun setLastWavelogConfirmationSyncEpochMs(value: Long) = Unit

    override fun getWorkedGridQsos(): Map<String, List<com.rtbishop.look4sat.core.domain.model.GridQso>> = emptyMap()

    override fun setWorkedGridQsos(qsos: Map<String, List<com.rtbishop.look4sat.core.domain.model.GridQso>>) = Unit

    override fun getRoamedGrids(): Set<String> = emptySet()

    private val roamedGrids = MutableStateFlow(emptySet<String>())

    override fun setRoamedGrids(grids: Set<String>) {
        roamedGrids.value = grids
    }

    override fun getVuccSelectedStationIds(): Set<String> = emptySet()

    override fun setVuccSelectedStationIds(ids: Set<String>) = Unit

    override fun getMarkedGridStations(): Map<String, List<com.rtbishop.look4sat.core.domain.model.MarkedStation>> = emptyMap()

    override fun setMarkedGridStations(stations: Map<String, List<com.rtbishop.look4sat.core.domain.model.MarkedStation>>) = Unit
}

private fun defaultDataSourcesSettings(): DataSourcesSettings {
    return DataSourcesSettings(
        satelliteUrls = emptyList(),
        transceiversUrls = emptyList()
    )
}
