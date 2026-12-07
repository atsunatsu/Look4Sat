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
    fun `fresh install enables both backup groups without adding primary URLs`() {
        val settings = repo().dataSourcesSettings.value
        assertEquals(3, satelliteUrls.size)
        assertEquals(3, radioUrls.size)
        assertTrue(settings.satelliteBackupEnabled)
        assertTrue(settings.transceiverBackupEnabled)
        assertTrue(settings.satelliteUrls.none { it in satelliteUrls })
        assertTrue(settings.transceiversUrls.none { it in radioUrls })
    }

    @Test
    fun `existing manually configured URLs and flags are preserved`() {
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
        assertEquals(listOf(oldSat, existingSat), settings.satelliteUrls)
        assertEquals(listOf(oldRadio, existingRadio), settings.transceiversUrls)
        assertEquals(listOf(false, false), settings.satelliteEnabled)
        assertEquals(listOf(true, false), settings.transceiversEnabled)
        assertEquals(settings, repo().dataSourcesSettings.value)
    }

    @Test
    fun `SatNOGS orbital migration replaces the old URL in place and preserves flags`() {
        val custom = "https://example.com/custom.csv"
        prefs.edit()
            .putString("satelliteUrls", "$custom\n${Sources.SATNOGS_LEGACY_TLE_URL}")
            .putString("satelliteEnabled", "true,false")
            .putBoolean("satnogsTleSourceMigration", true)
            .putBoolean("autoTleSourceMigration", true)
            .putBoolean("issSupGpSourceMigration", true)
            .commit()
        val settings = repo().dataSourcesSettings.value
        assertEquals(listOf(custom, Sources.SATNOGS_ORBITAL_URL), settings.satelliteUrls)
        assertEquals(listOf(true, false), settings.satelliteEnabled)
        assertEquals(settings, repo().dataSourcesSettings.value)
    }

    @Test
    fun `SatNOGS migration retains explicitly configured new endpoint and flag`() {
        val custom = "https://example.com/custom.csv"
        prefs.edit()
            .putString("satelliteUrls", "${Sources.SATNOGS_LEGACY_TLE_URL}\n$custom\n${Sources.SATNOGS_ORBITAL_URL}")
            .putString("satelliteEnabled", "true,true,false")
            .putBoolean("satnogsTleSourceMigration", true)
            .putBoolean("autoTleSourceMigration", true)
            .putBoolean("issSupGpSourceMigration", true)
            .commit()
        val settings = repo().dataSourcesSettings.value
        assertEquals(listOf(custom, Sources.SATNOGS_ORBITAL_URL), settings.satelliteUrls)
        assertEquals(listOf(true, false), settings.satelliteEnabled)
        assertEquals(settings, repo().dataSourcesSettings.value)
    }

    @Test
    fun `backup switches stay disabled after restart`() {
        val repository = repo()
        val settings = repository.dataSourcesSettings.value
        repository.updateDataSourcesSettings(settings.copy(
            satelliteBackupEnabled = false,
            transceiverBackupEnabled = false
        ))
        val restored = repo().dataSourcesSettings.value
        assertEquals(false, restored.satelliteBackupEnabled)
        assertEquals(false, restored.transceiverBackupEnabled)
        assertEquals(settings.satelliteUrls, restored.satelliteUrls)
        assertEquals(settings.transceiversUrls, restored.transceiversUrls)
    }
}
