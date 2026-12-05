/*
 * Look4Sat. Amateur radio satellite tracker and pass predictor.
 * Copyright (C) 2026 Look4Sat contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rtbishop.look4sat.core.data.repository

import android.content.Context
import android.location.LocationManager
import androidx.test.core.app.ApplicationProvider
import com.rtbishop.look4sat.core.domain.source.Sources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AuthskinSourcesSettingsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences("authskin-sources-test", Context.MODE_PRIVATE)
    private val satelliteUrls = Sources.authskinSatelliteDataUrls.values.toList()
    private val radioUrls = Sources.authskinTransceiversDataUrls.values.toList()

    @Before
    fun clearPrefs() {
        prefs.edit().clear().commit()
    }

    private fun repo() = SettingsRepo(
        context.getSystemService(LocationManager::class.java), prefs, "test"
    )

    @Test
    fun `fresh install enables all six sources`() {
        val settings = repo().dataSourcesSettings.value
        assertEquals(3, satelliteUrls.size)
        assertEquals(3, radioUrls.size)
        satelliteUrls.forEach { url ->
            val index = settings.satelliteUrls.indexOf(url)
            assertTrue(index >= 0)
            assertTrue(settings.isSatelliteEnabled(index))
        }
        radioUrls.forEach { url ->
            val index = settings.transceiversUrls.indexOf(url)
            assertTrue(index >= 0)
            assertTrue(settings.isTransceiverEnabled(index))
        }
    }

    @Test
    fun `migration appends missing URLs and preserves existing flags`() {
        val oldSat = "https://example.com/sat.csv"
        val oldRadio = "https://example.com/radio.json"
        val existingSat = satelliteUrls.first()
        val existingRadio = radioUrls.first()
        prefs.edit()
            .putString("satelliteUrls", "$oldSat\n$existingSat")
            .putString("satelliteEnabled", "false,false")
            .putString("transceiversUrls", "$oldRadio\n$existingRadio")
            .putString("transceiversEnabled", "true,false")
            .putBoolean("satnogsTleSourceMigration", true)
            .putBoolean("autoTleSourceMigration", true)
            .putBoolean("issSupGpSourceMigration", true)
            .commit()

        val settings = repo().dataSourcesSettings.value
        assertEquals(listOf(oldSat) + satelliteUrls, settings.satelliteUrls)
        assertEquals(listOf(oldRadio) + radioUrls, settings.transceiversUrls)
        assertEquals(listOf(false, false, true, true), settings.satelliteEnabled)
        assertEquals(listOf(true, false, true, true), settings.transceiversEnabled)
        assertEquals(settings, repo().dataSourcesSettings.value)
    }

    @Test
    fun `removed source is not restored on restart`() {
        val repository = repo()
        val settings = repository.dataSourcesSettings.value
        val url = satelliteUrls.first()
        val index = settings.satelliteUrls.indexOf(url)
        repository.updateDataSourcesSettings(settings.copy(
            satelliteUrls = settings.satelliteUrls.filterIndexed { i, _ -> i != index },
            satelliteEnabled = settings.satelliteUrls.indices
                .filter { it != index }.map { settings.isSatelliteEnabled(it) }
        ))
        assertTrue(url !in repo().dataSourcesSettings.value.satelliteUrls)
    }
}
