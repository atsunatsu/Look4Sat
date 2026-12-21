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
package com.rtbishop.look4sat.feature.settings

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.rtbishop.look4sat.core.domain.repository.IDatabaseRepo
import com.rtbishop.look4sat.core.domain.model.NominalFrequencies
import com.rtbishop.look4sat.core.domain.model.WavelogUploadSettings
import com.rtbishop.look4sat.core.domain.repository.IMainContainer
import com.rtbishop.look4sat.core.domain.repository.ISatelliteRepo
import com.rtbishop.look4sat.core.domain.repository.ISensorsRepo
import com.rtbishop.look4sat.core.domain.repository.ISettingsRepo
import com.rtbishop.look4sat.core.domain.repository.IUpdateRepository
import com.rtbishop.look4sat.core.domain.repository.LoTWUploadIssueKind
import com.rtbishop.look4sat.core.domain.repository.lotwCursorEpochMs
import com.rtbishop.look4sat.core.domain.repository.lotwSyncCursor
import com.rtbishop.look4sat.core.domain.repository.positionWarning
import com.rtbishop.look4sat.core.domain.repository.IWavelogUploadRepository
import com.rtbishop.look4sat.core.domain.repository.IWavelogSyncRepository
import com.rtbishop.look4sat.core.domain.repository.WavelogSyncFetch
import com.rtbishop.look4sat.core.domain.repository.WavelogSyncMode
import com.rtbishop.look4sat.core.domain.repository.applyWavelogSyncResult
import com.rtbishop.look4sat.core.domain.repository.resolveWavelogSyncMode
import com.rtbishop.look4sat.core.domain.repository.shouldPromoteWavelogFullSync
import com.rtbishop.look4sat.core.domain.repository.WavelogStationInfo
import com.rtbishop.look4sat.core.domain.repository.withStationProfile
import com.rtbishop.look4sat.core.domain.repository.hasWavelogConnection
import com.rtbishop.look4sat.core.domain.repository.withVerifiedWavelogConnection
import com.rtbishop.look4sat.core.domain.repository.withUnverifiedWavelogConnection
import com.rtbishop.look4sat.core.domain.repository.normalizeWavelogUrl
import com.rtbishop.look4sat.core.domain.repository.refreshWavelogStationForUpload
import com.rtbishop.look4sat.core.domain.repository.WavelogUploadOutcome
import com.rtbishop.look4sat.core.domain.repository.WavelogUploadPreview
import com.rtbishop.look4sat.core.domain.usecase.IShowToast
import com.rtbishop.look4sat.core.domain.utility.VersionComparator
import com.rtbishop.look4sat.core.domain.logbook.label
import com.rtbishop.look4sat.core.domain.logbook.needsPreviewForConflicts
import com.rtbishop.look4sat.core.domain.logbook.resubmitCandidates
import com.rtbishop.look4sat.core.domain.logbook.unavailableUploadSummary
import com.rtbishop.look4sat.core.domain.logbook.wavelogConfirmedSegment
import com.rtbishop.look4sat.core.domain.logbook.wavelogIdleSegment
import com.rtbishop.look4sat.core.domain.logbook.wavelogTransportFailureSegment
import com.rtbishop.look4sat.core.domain.logbook.wavelogUploadCandidates
import com.rtbishop.look4sat.core.presentation.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

class SettingsViewModel(
    private val databaseRepo: IDatabaseRepo,
    private val settingsRepo: ISettingsRepo,
    private val updateRepo: IUpdateRepository,
    private val wavelogSyncRepository: IWavelogSyncRepository,
    private val wavelogUploadRepository: IWavelogUploadRepository,
    private val qsoRepository: com.rtbishop.look4sat.core.domain.logbook.IQsoRepository,
    private val lotwUploadRepository: com.rtbishop.look4sat.core.domain.repository.ILoTWUploadRepository,
    private val satelliteRepo: ISatelliteRepo,
    private val sensorsRepo: ISensorsRepo,
    private val apkFile: File,
    private val showToast: IShowToast,
    private val radioTrackingService: com.rtbishop.look4sat.core.domain.repository.IRadioTrackingService? = null,
    private val controlDiagnostics: com.rtbishop.look4sat.core.domain.control.IControlDiagnostics = com.rtbishop.look4sat.core.domain.control.NoOpControlDiagnostics,
    private val apkVerificationContext: Context? = null
) : ViewModel() {

    private val defaultPosSettings = PositionSettings(false, settingsRepo.stationPosition.value, 0)
    private val defaultDataSettings = DataSettings(false, 0, 0, 0L)
    /** 指南针校准: 传感器原始方位(未加磁偏角/偏置), 校准对话框实时显示校正后航向. */
    private var rawCompassHeading = sensorsRepo.sensorData.value.first
    private val _uiState = MutableStateFlow(
        SettingsState(
            appVersionName = settingsRepo.appVersionName,
            positionSettings = defaultPosSettings,
            dataSettings = defaultDataSettings,
            otherSettings = settingsRepo.otherSettings.value,
            rcSettings = settingsRepo.rcSettings.value,
            radioControlSettings = settingsRepo.radioControlSettings.value,
            dataSourcesSettings = settingsRepo.dataSourcesSettings.value,
            dataSourcesStatus = settingsRepo.dataSourcesStatus.value,
            wavelogUploadSettings = settingsRepo.wavelogUploadSettings.value,
            wavelogUploadStations = settingsRepo.getWavelogStations(),
            wavelogLastSyncEpochMs = settingsRepo.getLastWavelogSyncEpochMs(),
            workedGridsCount = settingsRepo.getWorkedGrids().size,
            compassAccuracy = sensorsRepo.compassAccuracy.value,
            compassHeadingDegrees = correctedCompassHeading(),
            lotwLastSyncEpochMs = lotwCursorEpochMs(settingsRepo.getLastLotwSyncDate()),
            updateChecker = UpdateCheckerState(selectedSource = settingsRepo.otherSettings.value.updateSource)
        )
    )

    val uiState: StateFlow<SettingsState> = _uiState

    init {
        radioTrackingService?.let { service ->
            viewModelScope.launch { service.state.collect {value -> _uiState.update {it.copy(radioTrackingState=value)}} }
        }
        viewModelScope.launch {controlDiagnostics.events.collect {value->_uiState.update {it.copy(controlDiagnosticCount=value.size)}}}
        viewModelScope.launch {
            settingsRepo.stationPosition.collect { geoPos ->
                _uiState.update {
                    it.copy(
                        positionSettings = it.positionSettings.copy(isUpdating = false, stationPos = geoPos),
                        compassHeadingDegrees = correctedCompassHeading()
                    )
                }
            }
        }
        viewModelScope.launch {
            settingsRepo.databaseState.collect { state ->
                _uiState.update {
                    it.copy(
                        dataSettings = it.dataSettings.copy(
                            entriesTotal = state.numberOfSatellites,
                            radiosTotal = state.numberOfRadios,
                            timestamp = state.updateTimestamp
                        )
                    )
                }
            }
        }
        viewModelScope.launch {
            settingsRepo.rcSettings.collect { settings ->
                _uiState.update { it.copy(rcSettings = settings) }
            }
        }
        viewModelScope.launch {
            settingsRepo.otherSettings.collect { settings ->
                _uiState.update {
                    it.copy(
                        otherSettings = settings,
                        compassHeadingDegrees = correctedCompassHeading(),
                        updateChecker = it.updateChecker.copy(selectedSource = settings.updateSource)
                    )
                }
            }
        }
        viewModelScope.launch {
            sensorsRepo.compassAccuracy.collect { accuracy ->
                _uiState.update { it.copy(compassAccuracy = accuracy) }
            }
        }
        viewModelScope.launch {
            sensorsRepo.sensorData.collect { orientation ->
                rawCompassHeading = orientation.first
                _uiState.update { it.copy(compassHeadingDegrees = correctedCompassHeading()) }
            }
        }
        viewModelScope.launch {
            settingsRepo.dataSourcesSettings.collect { settings ->
                _uiState.update { it.copy(dataSourcesSettings = settings) }
            }
        }
        viewModelScope.launch {
            settingsRepo.dataSourcesStatus.collect { status ->
                _uiState.update { it.copy(dataSourcesStatus = status) }
            }
        }
        viewModelScope.launch {
            settingsRepo.radioControlSettings.collect { settings ->
                _uiState.update { it.copy(radioControlSettings = settings) }
            }
        }
        viewModelScope.launch {
            settingsRepo.wavelogUploadSettings.collect { settings ->
                _uiState.update { it.copy(wavelogUploadSettings = settings) }
            }
        }
        viewModelScope.launch {
            settingsRepo.lotwSettings.collect { settings ->
                _uiState.update { it.copy(lotwSettings = settings) }
            }
        }
        viewModelScope.launch {
            qsoRepository.records.collect { records ->
                _uiState.update { it.copy(logbookRecords = records) }
            }
        }
        // ARRL satellite names for the logbook edit dialog's satellite picker.
        viewModelScope.launch {
            val catalog = runCatching { lotwUploadRepository.satelliteCatalog() }.getOrDefault(emptyList())
            _uiState.update { it.copy(satelliteCatalog = catalog) }
        }
        // Load the LoTW upload certificate + station once at startup so the
        // settings card reflects the real state on first frame (previously it
        // stayed "not imported" until the config dialog was opened).
        loadLoTWUploadStatus()
    }


    fun onAction(action: SettingsAction) {
        when (action) {
            SettingsAction.ExportControlDiagnostics -> {
                _uiState.update { it.copy(controlDiagnosticsExportText = controlDiagnostics.exportText()) }
            }
            SettingsAction.ClearControlDiagnostics -> controlDiagnostics.clear()
            SettingsAction.ConsumeControlDiagnosticsExport -> _uiState.update {it.copy(controlDiagnosticsExportText=null)}
            // Position
            SettingsAction.SetGpsPosition -> setGpsPosition()
            is SettingsAction.SetGeoPosition -> setGeoPosition(action.latitude, action.longitude)
            is SettingsAction.SetQthPosition -> setQthPosition(action.locator)
            SettingsAction.DismissPosMessages -> dismissPosMessage()
            // Data
            SettingsAction.UpdateFromWeb -> runDataUpdate { databaseRepo.updateFromRemote() }
            is SettingsAction.UpdateTLEFromFile -> runManualImport(action.invalidFileMessage) {
                databaseRepo.updateTLEFromFile(action.uri)
            }
            is SettingsAction.UpdateTransceiversFromFile -> runManualImport(action.invalidFileMessage) {
                databaseRepo.updateTransceiversFromFile(action.uri)
            }
            SettingsAction.ClearAllData -> viewModelScope.launch { databaseRepo.clearAllData() }
            // Toggles
            is SettingsAction.ToggleUtc -> settingsRepo.updateOtherSettings { it.copy(stateOfUtc = action.value) }
            is SettingsAction.ToggleUpdate -> settingsRepo.updateOtherSettings { it.copy(stateOfAutoUpdate = action.value) }
            is SettingsAction.ToggleAutoLotwSync -> settingsRepo.updateOtherSettings { it.copy(stateOfAutoLotwSync = action.value) }
            is SettingsAction.ToggleSweep -> settingsRepo.updateOtherSettings { it.copy(stateOfSweep = action.value) }
            is SettingsAction.ToggleSensor -> settingsRepo.updateOtherSettings { it.copy(stateOfSensors = action.value) }
            SettingsAction.StartCompassCalibration -> sensorsRepo.enableSensor()
            SettingsAction.StopCompassCalibration -> sensorsRepo.disableSensor()
            is SettingsAction.SetCompassOffset -> settingsRepo.updateOtherSettings {
                it.copy(compassOffsetDegrees = action.degrees.coerceIn(-180f, 180f))
            }
            is SettingsAction.ToggleLightTheme -> settingsRepo.updateOtherSettings {
                // The red night filter is a dark-screen aid; turning the light theme on
                // switches it off so the UI isn't red-on-white. Turning the light theme
                // off leaves the filter as the user set it (off).
                it.copy(
                    stateOfLightTheme = action.value,
                    stateOfNightMode = if (action.value) false else it.stateOfNightMode
                )
            }
            is SettingsAction.ToggleNightMode -> settingsRepo.updateOtherSettings { it.copy(stateOfNightMode = action.value) }
            is SettingsAction.UpdateMapSettings -> settingsRepo.updateOtherSettings {
                it.copy(mapSource = action.mapSource, tiandituKey = action.tiandituKey)
            }
            // Remote control & data sources
            is SettingsAction.UpdateRC -> settingsRepo.updateRCSettings(action.settings)
            is SettingsAction.UpdateRadioControl -> viewModelScope.launch {
                if(radioTrackingService==null)settingsRepo.updateRadioControlSettings(action.settings)
                else if(!radioTrackingService.applyRadioControlSettings(action.settings))showToast("Radio is busy")
            }
            is SettingsAction.UpdateDataSources -> settingsRepo.updateDataSourcesSettings(action.settings)
            // Wavelog configuration (single block; LoTW and Wavelog are mutually exclusive)
            is SettingsAction.UpdateWavelogUpload -> applyWavelogUploadSettings(action.settings)
            is SettingsAction.FetchWavelogUploadStations -> fetchWavelogUploadStations(action.url, action.apiKey)
            is SettingsAction.SelectWavelogUploadStation -> applyWavelogUploadStation(action.station)
            is SettingsAction.SyncWavelog -> syncWavelogWithInput(action.mode, action.url, action.apiKey, action.confirmationToken)
            SettingsAction.ConfirmWavelogSwitch -> confirmWavelogSwitch()
            SettingsAction.CancelWavelogSwitch -> cancelWavelogSwitch()
            SettingsAction.ClearWavelogConfig -> clearWavelogConfig()
            is SettingsAction.SetLogbookStationFilter -> _uiState.update { it.copy(logbookStationFilter = action.stationId) }
            // LoTW confirmed grids
            is SettingsAction.UpdateLoTW -> settingsRepo.updateLoTWSettings(action.settings)
            // Logbook
            SettingsAction.RefreshLogbook -> refreshLogbook()
            is SettingsAction.DeleteLogbookRecord -> viewModelScope.launch { qsoRepository.delete(action.id) }
            is SettingsAction.UpdateLogbookRecord -> viewModelScope.launch { qsoRepository.save(action.record) }
            SettingsAction.PrepareLogbookUpload -> prepareLogbookUpload()
            SettingsAction.ConfirmLogbookUpload -> confirmLogbookUpload()
            SettingsAction.DismissLogbookPreview -> dismissLogbookPreview()
            SettingsAction.RewriteLogbookCallsigns -> rewriteLogbookCallsigns()
            SettingsAction.IgnoreLogbookPositionWarning -> ignoreLogbookPositionWarning()
            SettingsAction.AbandonLogbookForGridFix -> abandonLogbookForGridFix()
            is SettingsAction.StartLogbookSelection -> startLogbookSelection(action.id)
            is SettingsAction.ToggleLogbookSelection -> toggleLogbookSelection(action.id)
            SettingsAction.ExitLogbookSelection -> exitLogbookSelection()
            SettingsAction.ResubmitSelectedLogbook -> resubmitSelectedLogbook()
            SettingsAction.ClearLogbookMessage -> clearLogbookMessage()
            // LoTW upload configuration
            SettingsAction.LoadLoTWUploadStatus -> loadLoTWUploadStatus()
            is SettingsAction.ImportLoTWCertificate -> importLoTWCertificate(action.bytes, action.password)
            is SettingsAction.PreviewLoTWCertificate -> previewLoTWCertificate(action.bytes, action.password)
            SettingsAction.RemoveLoTWCertificate -> removeLoTWCertificate()
            is SettingsAction.SaveLoTWStation -> saveLoTWStation(action.station)
            // Update checker
            is SettingsAction.SetUpdateSource -> setUpdateSource(action.source)
            SettingsAction.CheckForUpdate -> checkForUpdate()
            SettingsAction.DownloadUpdate -> downloadUpdate()
            SettingsAction.ConsumeDownloadedApk -> consumeDownloadedApk()
            // System
            is SettingsAction.ShowToast -> showToast(action.message)
        }
    }

    // Wavelog configuration + sync

    /** A switch that needs the LoTW→Wavelog hand-over confirmation before it applies. */
    private var pendingWavelogSwitch: (() -> Unit)? = null

    /** An in-flight probe must never overwrite a newer Save or Clear action. */
    private var wavelogProbeGeneration = 0

    private fun currentLoTWConfigured(): Boolean =
        settingsRepo.lotwSettings.value.isConfigured || _uiState.value.lotwCertificate != null

    /** Saving draft credentials does not verify a new station profile. */
    private fun applyWavelogUploadSettings(settings: WavelogUploadSettings) {
        wavelogProbeGeneration++
        val current = settingsRepo.wavelogUploadSettings.value
        val changed = !current.hasWavelogConnection(settings.url, settings.apiKey)
        val updated = current.withUnverifiedWavelogConnection(settings.url, settings.apiKey)
            .copy(confirmationToken = settings.confirmationToken.trim())
        if (changed) {
            settingsRepo.setWavelogStations(emptyList())
            _uiState.update {
                it.copy(
                    wavelogUploadStations = emptyList(),
                    wavelogUploadRights = "",
                    logbookStationFilter = null,
                    wavelogUploadMessage = null
                )
            }
        }
        settingsRepo.updateWavelogUploadSettings(updated)
    }

    private fun applyWavelogUploadStation(station: WavelogStationInfo) {
        // Reject a station picked from stale UI data or from another server.
        if (!settingsRepo.wavelogUploadSettings.value.isConfigured ||
            settingsRepo.getWavelogStations().none { it.id == station.id }
        ) {
            _uiState.update {
                it.copy(wavelogUploadMessage = "Fetch stations for the current URL/key first")
            }
            return
        }
        val current = settingsRepo.wavelogUploadSettings.value
        val updated = current.withStationProfile(station)
        if (!current.isReady && updated.isReady && currentLoTWConfigured()) {
            pendingWavelogSwitch = { settingsRepo.updateWavelogUploadSettings(updated) }
            _uiState.update { it.copy(wavelogSwitchWarning = true) }
            return
        }
        settingsRepo.updateWavelogUploadSettings(updated)
    }

    private fun confirmWavelogSwitch() {
        val apply = pendingWavelogSwitch
        pendingWavelogSwitch = null
        _uiState.update { it.copy(wavelogSwitchWarning = false) }
        apply?.invoke()
    }

    private fun cancelWavelogSwitch() {
        pendingWavelogSwitch = null
        _uiState.update { it.copy(wavelogSwitchWarning = false) }
    }

    /** Wipe the configuration, including the cached station list. */
    private fun clearWavelogConfig() {
        wavelogProbeGeneration++
        pendingWavelogSwitch = null
        settingsRepo.updateWavelogUploadSettings(WavelogUploadSettings())
        settingsRepo.setWavelogStations(emptyList())
        _uiState.update {
            it.copy(
                wavelogSwitchWarning = false,
                wavelogUploadStations = emptyList(),
                wavelogUploadRights = "",
                wavelogUploadMessage = null,
                logbookStationFilter = null,
                logbookWavelogPreview = null
            )
        }
    }

    /**
     * Verify the credentials first, then save them together with the matching
     * server's station list. If LoTW is active, do not switch modes or sync
     * until the user explicitly confirms the hand-over.
     */
    private fun fetchWavelogUploadStations(
        url: String,
        apiKey: String,
        syncAfter: WavelogSyncMode? = null,
        confirmationToken: String? = null
    ) {
        if (_uiState.value.wavelogUploadProbeBusy || _uiState.value.wavelogSyncing ||
            _uiState.value.wavelogSwitchWarning
        ) return
        val base = normalizeWavelogUrl(url)
        val key = apiKey.trim()
        if (base.isBlank() || key.isBlank()) {
            _uiState.update {
                it.copy(wavelogUploadMessage = "Wavelog URL/key not configured", wavelogUploadMessageIsError = true)
            }
            return
        }
        val generation = ++wavelogProbeGeneration
        _uiState.update {
            it.copy(wavelogUploadProbeBusy = true, wavelogUploadMessage = null)
        }
        viewModelScope.launch {
            val probe = wavelogUploadRepository.probe(base, key)
            if (generation != wavelogProbeGeneration) {
                _uiState.update { it.copy(wavelogUploadProbeBusy = false) }
                return@launch
            }
            if (probe == null) {
                _uiState.update {
                    it.copy(
                        wavelogUploadProbeBusy = false,
                        wavelogUploadMessage = "Wavelog probe failed — check URL/key/network",
                        wavelogUploadMessageIsError = true
                    )
                }
                return@launch
            }

            val current = settingsRepo.wavelogUploadSettings.value
            val verifiedConnection = current.withVerifiedWavelogConnection(base, key, probe.stations)
            val verified = confirmationToken?.let { verifiedConnection.copy(confirmationToken = it) }
                ?: verifiedConnection
            val commitVerifiedConnection: () -> Unit = {
                settingsRepo.updateWavelogUploadSettings(verified)
                settingsRepo.setWavelogStations(probe.stations)
                _uiState.update {
                    it.copy(
                        wavelogUploadProbeBusy = false,
                        wavelogUploadStations = probe.stations,
                        wavelogUploadRights = probe.rights,
                        logbookStationFilter = null,
                        wavelogUploadMessage = "Wavelog connected — URL/key saved",
                        wavelogUploadMessageIsError = false
                    )
                }
                if (syncAfter != null) {
                    if (currentLoTWConfigured() && !verified.isReady) {
                        _uiState.update {
                            it.copy(
                                wavelogUploadMessage = "Select a Wavelog station and confirm switching from LoTW before syncing",
                                wavelogUploadMessageIsError = true
                            )
                        }
                    } else {
                        syncWavelog(syncAfter)
                    }
                }
            }

            if (!current.isReady && verified.isReady && currentLoTWConfigured()) {
                pendingWavelogSwitch = commitVerifiedConnection
                _uiState.update {
                    it.copy(
                        wavelogUploadProbeBusy = false,
                        wavelogSwitchWarning = true,
                        wavelogUploadMessage = "Confirm the switch from LoTW to save the Wavelog connection",
                        wavelogUploadMessageIsError = true
                    )
                }
            } else {
                commitVerifiedConnection()
            }
        }
    }

    /** Use the edited fields, not an earlier saved URL/key or cached station list. */
    private fun syncWavelogWithInput(mode: WavelogSyncMode, url: String, apiKey: String, confirmationToken: String) {
        if (_uiState.value.wavelogUploadProbeBusy || _uiState.value.wavelogSyncing ||
            _uiState.value.wavelogSwitchWarning
        ) return
        val current = settingsRepo.wavelogUploadSettings.value
        if (!current.hasWavelogConnection(url, apiKey) ||
            settingsRepo.getWavelogStations().isEmpty()
        ) {
            fetchWavelogUploadStations(url, apiKey, syncAfter = mode, confirmationToken = confirmationToken.trim())
        } else {
            val updated = current.copy(confirmationToken = confirmationToken.trim())
            if (updated != current) settingsRepo.updateWavelogUploadSettings(updated)
            syncWavelog(mode)
        }
    }

    /**
     * Downloads QSOs from Wavelog and folds them into the logbook + map grid data.
     * Incremental resumes from the per-station cursors; the full mode re-pulls each
     * station from the start (healing anything a cursor missed) — neither ever deletes
     * data the app already has.
     */
    private fun syncWavelog(requested: WavelogSyncMode) {
        if (_uiState.value.wavelogSyncing) return
        val settings = settingsRepo.wavelogUploadSettings.value
        if (!settings.isConfigured) {
            _uiState.update { it.copy(wavelogUploadMessage = "Wavelog URL/key not configured", wavelogUploadMessageIsError = true) }
            return
        }
        if (!settings.isReady && currentLoTWConfigured()) {
            _uiState.update {
                it.copy(
                    wavelogUploadMessage = "Select a Wavelog station and confirm switching from LoTW before syncing",
                    wavelogUploadMessageIsError = true
                )
            }
            return
        }
        val stations = settingsRepo.getWavelogStations()
        if (stations.isEmpty()) {
            _uiState.update { it.copy(wavelogUploadMessage = "Fetch stations first — no station profile known") }
            return
        }
        val mode = resolveWavelogSyncMode(settingsRepo.getWavelogSyncUrl(), settings.url, requested)
        val hasConfirmationToken = settings.confirmationToken.isNotBlank()
        val lastConfirmationSync = settingsRepo.getLastWavelogConfirmationSyncEpochMs()
        // A first full pull is the baseline for confirmation deltas. Legacy servers
        // continue to recover late confirmations through regular full rescans.
        val needsFullSync = if (hasConfirmationToken) lastConfirmationSync == 0L
            else shouldPromoteWavelogFullSync(settingsRepo.getLastWavelogFullSyncEpochMs())
        val promoted = mode == WavelogSyncMode.Incremental && needsFullSync
        val actualMode = if (promoted) WavelogSyncMode.Full else mode
        _uiState.update { it.copy(wavelogSyncing = true, wavelogUploadMessage = null) }
        viewModelScope.launch {
            try {
                val startedAt = System.currentTimeMillis()
                val fetch = wavelogSyncRepository.fetchNewRecords(
                    settings.url,
                    settings.apiKey,
                    stations,
                    settingsRepo.getWavelogSyncCursors(),
                    full = actualMode == WavelogSyncMode.Full
                )
                if (fetch == null) {
                    _uiState.update {
                        it.copy(wavelogSyncing = false, wavelogUploadMessage = "Wavelog sync failed — check URL/key/network")
                    }
                    return@launch
                }
                val pullConfirmations = hasConfirmationToken && actualMode == WavelogSyncMode.Incremental
                // Keep a one-day overlap for date-only queries and delayed Wavelog imports.
                val confirmations = if (pullConfirmations) wavelogSyncRepository.fetchLoTWConfirmations(
                    settings.url, settings.apiKey, settings.confirmationToken, stations,
                    since = lotwSyncCursor(lastConfirmationSync - 86_400_000L).take(10)
                ) else null
                val confirmationFailed = pullConfirmations && confirmations == null
                val records = confirmations.orEmpty() + fetch.records
                // Full re-scan replaces the previous downloaded rows only if
                // every Wavelog station finished; otherwise preserve old records.
                // The Room transaction writes new rows and deletes old source rows
                // atomically, after the network response is complete.
                val merge = qsoRepository.mergeWavelog(
                    records, settings.url,
                    replaceExisting = actualMode == WavelogSyncMode.Full &&
                        fetch.failedStations.isEmpty()
                )
                // Stations that failed keep their previous cursor; fetched ones advance.
                val cursors = settingsRepo.getWavelogSyncCursors() + fetch.cursors
                applyWavelogSyncResult(
                    settingsRepo,
                    records,
                    cursors,
                    settings.url,
                    actualMode,
                    failedStations = fetch.failedStations.toSet()
                )
                val fullSyncComplete = actualMode == WavelogSyncMode.Full && fetch.failedStations.isEmpty()
                if (hasConfirmationToken && (confirmations != null || fullSyncComplete)) {
                    settingsRepo.setLastWavelogConfirmationSyncEpochMs(startedAt)
                }
                // Take a fresh snapshot after the Room transaction so the settings
                // logbook card/dialog reflects the completed sync immediately.
                val syncedRecords = qsoRepository.records.first()
                _uiState.update {
                    it.copy(
                        wavelogSyncing = false,
                        logbookRecords = syncedRecords,
                        workedGridsCount = settingsRepo.getWorkedGrids().size,
                        wavelogLastSyncEpochMs = settingsRepo.getLastWavelogSyncEpochMs(),
                        wavelogUploadMessage = wavelogSyncSummary(
                            actualMode, fetch, merge, stations.size, promoted, confirmationFailed
                        ),
                        wavelogUploadMessageIsError = fetch.failedStations.isNotEmpty() || confirmationFailed
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update {
                    it.copy(wavelogSyncing = false, wavelogUploadMessage = "Wavelog sync failed — check URL/key/network")
                }
            }
        }
    }

    private fun wavelogSyncSummary(
        mode: WavelogSyncMode,
        fetch: WavelogSyncFetch,
        merge: com.rtbishop.look4sat.core.domain.logbook.AdifImportResult,
        totalStations: Int,
        promoted: Boolean,
        confirmationFailed: Boolean
    ): String {
        val head = when {
            promoted -> "Full Wavelog sync (auto re-scan)"
            mode == WavelogSyncMode.Full -> "Full Wavelog sync"
            else -> "Incremental Wavelog sync"
        }
        val base = "$head — ${merge.imported} new, ${merge.updated} updated, ${merge.skipped} already there"
        val stationsFailure = if (fetch.failedStations.isEmpty()) ""
            else " · ${fetch.failedStations.size}/$totalStations station(s) failed"
        val confirmationFailure = if (confirmationFailed)
            " · LoTW confirmation sync failed — check Wavelog v2, token permissions or network" else ""
        return base + stationsFailure + confirmationFailure
    }

    /**
     * Uploads one prepared Wavelog batch and marks what the server accepted (stamped
     * with the station profile the batch went out through). Returns the operator-facing
     * message for this upload.
     */
    private suspend fun uploadWavelogNow(
        preview: WavelogUploadPreview,
        settings: WavelogUploadSettings
    ): String = try {
        val outcome = wavelogUploadRepository.upload(preview, settings)
        if (outcome is WavelogUploadOutcome.Imported && outcome.markIds.isNotEmpty()) {
            qsoRepository.markWavelogUploaded(outcome.markIds, settings.stationId, settings.stationCallsign)
        }
        wavelogConfirmedSegment(outcome, preview)
    } catch (_: Exception) {
        wavelogTransportFailureSegment()
    }

    // endregion

    // region Logbook + LoTW upload configuration

    /**
     * Nominal (no Doppler) uplink/downlink of the satellite [name] is logged through — the
     * logbook's Create draft fills them into a blank record, so the operator does not have to
     * look the pair up and a record without a frequency (which LoTW rejects) cannot be saved.
     */
    suspend fun nominalFrequencies(name: String): NominalFrequencies? = satelliteRepo.nominalFrequencies(name)

    private fun refreshLogbook() {
        viewModelScope.launch {
            val records = qsoRepository.records.first()
            _uiState.update {
                it.copy(
                    logbookRecords = records,
                    workedGridsCount = settingsRepo.getWorkedGrids().size,
                    lotwLastSyncEpochMs = lotwCursorEpochMs(settingsRepo.getLastLotwSyncDate())
                )
            }
        }
    }

    // Record ids submitted in the most recent logbook prepare → upload cycle, so a
    // successful POST can mark them "uploaded" (distinct from "confirmed").
    private var lastLogbookUploadIds: List<Long> = emptyList()

    private fun prepareLogbookUpload() {
        if (_uiState.value.logbookUploadBusy) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    logbookUploadBusy = true,
                    logbookUploadMessage = "",
                    logbookUploadErrorKind = null,
                    logbookUploadErrorSummary = "",
                    logbookUploadErrorTechnicalDetails = ""
                )
            }
            try {
                val all = qsoRepository.records.first()
                val wavelogSettings = settingsRepo.wavelogUploadSettings.value
                if (wavelogSettings.isReady) {
                    // Wavelog mode: the logbook upload goes to Wavelog only.
                    prepareLogbookWavelogUpload(all, wavelogSettings)
                    return@launch
                }
                // Only local (non-confirmed) records are candidates for upload;
                // LoTW-imported confirmations are the feedback side.
                val pending = all.filter { !it.lotwConfirmed && !it.lotwUploaded && it.status == com.rtbishop.look4sat.core.domain.logbook.QsoStatus.COMPLETE }
                val audit = lotwUploadRepository.audit(pending)
                // A batch held back only by callsign conflicts still gets the preview: that dialog
                // carries the rewrite / use-another-certificate actions. Without this the operator
                // gets a dead-end message and those records can never be uploaded.
                if (audit.pending == 0 && !audit.needsPreviewForConflicts()) {
                    when {
                        audit.unavailable > 0 -> _uiState.update {
                            it.copy(
                                logbookUploadBusy = false,
                                logbookUploadMessage = com.rtbishop.look4sat.core.domain.logbook.unavailableUploadSummary(
                                    audit.unavailable, audit.reasons, audit.details, audit.duplicates, audit.incomplete
                                )
                            )
                        }
                        audit.unknown > 0 -> _uiState.update {
                            it.copy(
                                logbookUploadBusy = false,
                                logbookUploadMessage = "",
                                logbookUploadErrorKind = LoTWUploadIssueKind.PREVIOUS_UNKNOWN,
                                logbookUploadErrorSummary = "${audit.unknown} QSO(s) had an unresolved upload result from an earlier attempt."
                            )
                        }
                        else -> _uiState.update {
                            it.copy(logbookUploadBusy = false, logbookUploadMessage = "No pending QSOs to upload")
                        }
                    }
                    return@launch
                }
                val preview = lotwUploadRepository.prepare(pending, false)
                // Only the records that actually made it into the TQ8 may be
                // marked uploaded later — never the whole candidate list.
                lastLogbookUploadIds = preview.submittedIds
                _uiState.update {
                    it.copy(
                        logbookUploadBusy = false,
                        logbookPreview = preview,
                        logbookPositionWarning = positionWarning(settingsRepo.getCurrentGrid(), preview.grids)
                    )
                }
            } catch (e: com.rtbishop.look4sat.core.domain.repository.LoTWOperationException) {
                // Surface the reason in words plus the offending values: a bare enum name ("Upload
                // unavailable: STATION_GRID_NOT_ADJACENT") sent the operator nowhere.
                val detail = e.detail.trim().takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                _uiState.update {
                    it.copy(
                        logbookUploadBusy = false,
                        logbookUploadMessage = "Upload unavailable: ${e.reason.label()}$detail"
                    )
                }
            } catch (_: Exception) {
                _uiState.update { it.copy(logbookUploadBusy = false, logbookUploadMessage = "Upload failed") }
            }
        }
    }

    /** Wavelog-mode branch of [prepareLogbookUpload]: prepare the batch, then confirm. */
    private suspend fun prepareLogbookWavelogUpload(
        all: List<com.rtbishop.look4sat.core.domain.logbook.QsoRecord>,
        settings: WavelogUploadSettings
    ) {
        val current = refreshWavelogStationForUpload(wavelogUploadRepository, settingsRepo, settings)
        if (current == null) {
            _uiState.update {
                it.copy(logbookUploadBusy = false, logbookUploadMessage = "Cannot verify the selected Wavelog station — check the server and fetch station profiles again")
            }
            return
        }
        _uiState.update { it.copy(wavelogUploadStations = settingsRepo.getWavelogStations()) }
        val preview = runCatching {
            wavelogUploadRepository.prepare(wavelogUploadCandidates(all), current)
        }.getOrNull()
        if (preview == null) {
            _uiState.update {
                it.copy(logbookUploadBusy = false, logbookUploadMessage = "Wavelog upload failed to prepare — check the configuration")
            }
            return
        }
        if (preview.count == 0) {
            _uiState.update {
                it.copy(
                    logbookUploadBusy = false,
                    logbookUploadMessage = wavelogIdleSegment(preview) ?: "No pending QSOs to upload to Wavelog"
                )
            }
            return
        }
        _uiState.update { it.copy(logbookUploadBusy = false, logbookWavelogPreview = preview) }
    }

    private fun confirmLogbookUpload() {
        val wavelogPreview = _uiState.value.logbookWavelogPreview
        if (wavelogPreview != null) {
            viewModelScope.launch {
                _uiState.update { it.copy(logbookUploadBusy = true) }
                val msg = uploadWavelogNow(wavelogPreview, settingsRepo.wavelogUploadSettings.value)
                _uiState.update { it.copy(logbookUploadBusy = false, logbookWavelogPreview = null, logbookUploadMessage = msg) }
            }
            return
        }
        val preview = _uiState.value.logbookPreview ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(logbookUploadBusy = true) }
            val result = lotwUploadRepository.upload(preview.id)
            val accepted = result is com.rtbishop.look4sat.core.domain.repository.LoTWUploadResult.Accepted
            if (accepted && lastLogbookUploadIds.isNotEmpty()) {
                qsoRepository.markUploaded(lastLogbookUploadIds, preview.grids, preview.callsign)
                lastLogbookUploadIds = emptyList()
            }
            val issueKind = when (result) {
                is com.rtbishop.look4sat.core.domain.repository.LoTWUploadResult.Rejected -> LoTWUploadIssueKind.REJECTED
                is com.rtbishop.look4sat.core.domain.repository.LoTWUploadResult.NotSent -> LoTWUploadIssueKind.NOT_SENT
                is com.rtbishop.look4sat.core.domain.repository.LoTWUploadResult.Unknown -> LoTWUploadIssueKind.UNKNOWN
                else -> null
            }
            val issueSummary = when (result) {
                is com.rtbishop.look4sat.core.domain.repository.LoTWUploadResult.Rejected ->
                    result.message.ifBlank { "LoTW rejected the upload." }
                is com.rtbishop.look4sat.core.domain.repository.LoTWUploadResult.NotSent ->
                    "The request failed before any QSO data was sent."
                is com.rtbishop.look4sat.core.domain.repository.LoTWUploadResult.Unknown -> when {
                    result.reason.contains("timeout", ignoreCase = true) ->
                        "The request timed out; LoTW may already have received the QSO data."
                    result.reason.contains("Unable to read LoTW response", ignoreCase = true) ->
                        "LoTW responded, but Look4Sat could not read the complete response."
                    result.httpStatus != null && result.httpStatus !in 200..299 ->
                        "LoTW returned HTTP ${result.httpStatus} without confirming whether the upload was accepted."
                    result.reason.contains("recognized accepted/rejected marker", ignoreCase = true) ->
                        "LoTW responded without an explicit upload acceptance or rejection."
                    else -> "The connection ended after the upload may have started."
                }
                else -> ""
            }
            val issueDetails = when (result) {
                is com.rtbishop.look4sat.core.domain.repository.LoTWUploadResult.Rejected -> buildList {
                    result.httpStatus?.let { add("HTTP status: $it") }
                    result.responseSummary.takeIf(String::isNotBlank)?.let { add("Server response: $it") }
                }.joinToString("\n")
                is com.rtbishop.look4sat.core.domain.repository.LoTWUploadResult.NotSent -> result.reason
                is com.rtbishop.look4sat.core.domain.repository.LoTWUploadResult.Unknown -> buildList {
                    result.httpStatus?.let { add("HTTP status: $it") }
                    result.reason.takeIf(String::isNotBlank)?.let { add("Details: $it") }
                    result.responseSummary.takeIf(String::isNotBlank)?.let { add("Server response: $it") }
                }.joinToString("\n")
                else -> ""
            }
            val msg = when (result) {
                is com.rtbishop.look4sat.core.domain.repository.LoTWUploadResult.Accepted -> "Uploaded ${result.count} QSO(s) — accepted by LoTW"
                is com.rtbishop.look4sat.core.domain.repository.LoTWUploadResult.ExpiredPreview -> "Preview expired — tap upload again"
                else -> ""
            }
            _uiState.update {
                it.copy(
                    logbookUploadBusy = false,
                    logbookPreview = null,
                    logbookUploadMessage = msg,
                    logbookUploadErrorKind = issueKind,
                    logbookUploadErrorSummary = issueSummary,
                    logbookUploadErrorTechnicalDetails = issueDetails,
                    // An accepted resubmit is done — drop the checks; a failed one keeps
                    // them so retrying stays one tap away.
                    logbookSelectionMode = if (accepted) false else it.logbookSelectionMode,
                    logbookSelectedIds = if (accepted) emptySet() else it.logbookSelectedIds
                )
            }
        }
    }

    private fun dismissLogbookPreview() = _uiState.update { it.copy(logbookPreview = null, logbookWavelogPreview = null) }

    /**
     * Operator chose "rewrite" on the callsign conflict: the refused records get this certificate's
     * callsign so the next upload can sign them. The batch is discarded — nothing was uploaded.
     */
    private fun rewriteLogbookCallsigns() {
        val preview = _uiState.value.logbookPreview ?: return
        val ids = preview.callsignConflicts
        if (ids.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(logbookUploadBusy = true) }
            val changed = qsoRepository.rewriteMyCallsign(ids, preview.callsign)
            lotwUploadRepository.discardPreview()
            lastLogbookUploadIds = emptyList()
            _uiState.update {
                it.copy(
                    logbookUploadBusy = false,
                    logbookPreview = null,
                    logbookUploadMessage = "$changed record(s) rewritten to ${preview.callsign} — upload again"
                )
            }
        }
    }

    /** Operator chose "ignore" on the position check: keep the prepared preview. */
    private fun ignoreLogbookPositionWarning() = _uiState.update { it.copy(logbookPositionWarning = null) }

    /** Operator chose to fix the station grid first: drop the prepared preview and leave. */
    private fun abandonLogbookForGridFix() {
        lotwUploadRepository.discardPreview()
        lastLogbookUploadIds = emptyList()
        _uiState.update { it.copy(logbookPositionWarning = null, logbookPreview = null) }
    }

    /** Long-press entry: selection mode with the pressed record checked. */
    private fun startLogbookSelection(id: Long) = _uiState.update {
        it.copy(logbookSelectionMode = true, logbookSelectedIds = setOf(id))
    }

    private fun toggleLogbookSelection(id: Long) = _uiState.update {
        val selection = it.logbookSelectedIds.toMutableSet().apply { if (!add(id)) remove(id) }
        it.copy(logbookSelectedIds = selection)
    }

    private fun exitLogbookSelection() = _uiState.update {
        it.copy(logbookSelectionMode = false, logbookSelectedIds = emptySet())
    }

    /**
     * Re-upload the checked records — already-uploaded and confirmed rows included — so a
     * corrected station location reaches LoTW and the server updates the existing contacts.
     * The rest is the normal prepare → preview → upload cycle, resubmit flag included.
     */
    private fun resubmitSelectedLogbook() {
        if (_uiState.value.logbookUploadBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(logbookUploadBusy = true, logbookUploadMessage = "") }
            try {
                val all = qsoRepository.records.first()
                val wavelogSettings = settingsRepo.wavelogUploadSettings.value
                if (wavelogSettings.isReady) {
                    // Wavelog mode: re-send the checked records through Wavelog (the
                    // server dedupes what is already there).
                    val selected = all.filter {
                        it.id in _uiState.value.logbookSelectedIds &&
                            it.status == com.rtbishop.look4sat.core.domain.logbook.QsoStatus.COMPLETE
                    }
                    if (selected.isEmpty()) {
                        _uiState.update { it.copy(logbookUploadBusy = false, logbookUploadMessage = "No complete QSOs in the selection") }
                        return@launch
                    }
                    val current = refreshWavelogStationForUpload(wavelogUploadRepository, settingsRepo, wavelogSettings)
                    if (current == null) {
                        _uiState.update {
                            it.copy(logbookUploadBusy = false, logbookUploadMessage = "Cannot verify the selected Wavelog station — check the server and fetch station profiles again")
                        }
                        return@launch
                    }
                    _uiState.update { it.copy(wavelogUploadStations = settingsRepo.getWavelogStations()) }
                    val preview = runCatching {
                        wavelogUploadRepository.prepare(selected, current)
                    }.getOrNull()
                    if (preview == null) {
                        _uiState.update {
                            it.copy(logbookUploadBusy = false, logbookUploadMessage = "Wavelog upload failed to prepare — check the configuration")
                        }
                        return@launch
                    }
                    if (preview.count == 0) {
                        _uiState.update {
                            it.copy(
                                logbookUploadBusy = false,
                                logbookUploadMessage = wavelogIdleSegment(preview) ?: "No QSOs to resubmit"
                            )
                        }
                        return@launch
                    }
                    _uiState.update { it.copy(logbookUploadBusy = false, logbookWavelogPreview = preview) }
                    return@launch
                }
                val selected = resubmitCandidates(all, _uiState.value.logbookSelectedIds)
                if (selected.isEmpty()) {
                    _uiState.update { it.copy(logbookUploadBusy = false, logbookUploadMessage = "No complete QSOs in the selection") }
                    return@launch
                }
                val preview = lotwUploadRepository.prepare(selected, true)
                if (preview.count == 0) {
                    // Every checked record proved un-signable — say why instead of opening
                    // a dead preview whose POST could only expire.
                    val message = unavailableUploadSummary(
                        preview.unavailableSkipped, preview.unavailableReasons, duplicates = preview.duplicateSkipped
                    ).ifBlank { "No QSOs to resubmit" }
                    _uiState.update { it.copy(logbookUploadBusy = false, logbookUploadMessage = message) }
                    return@launch
                }
                lastLogbookUploadIds = preview.submittedIds
                _uiState.update {
                    it.copy(
                        logbookUploadBusy = false,
                        logbookPreview = preview,
                        logbookPositionWarning = positionWarning(settingsRepo.getCurrentGrid(), preview.grids)
                    )
                }
            } catch (e: com.rtbishop.look4sat.core.domain.repository.LoTWOperationException) {
                // Surface the reason in words plus the offending values: a bare enum name ("Upload
                // unavailable: STATION_GRID_NOT_ADJACENT") sent the operator nowhere.
                val detail = e.detail.trim().takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                _uiState.update {
                    it.copy(
                        logbookUploadBusy = false,
                        logbookUploadMessage = "Upload unavailable: ${e.reason.label()}$detail"
                    )
                }
            } catch (_: Exception) {
                _uiState.update { it.copy(logbookUploadBusy = false, logbookUploadMessage = "Upload failed") }
            }
        }
    }

    private fun clearLogbookMessage() = _uiState.update {
        it.copy(
            logbookUploadMessage = "",
            logbookUploadErrorKind = null,
            logbookUploadErrorSummary = "",
            logbookUploadErrorTechnicalDetails = ""
        )
    }

    private fun loadLoTWUploadStatus() {
        viewModelScope.launch {
            val cert = lotwUploadRepository.certificate()
            val station = lotwUploadRepository.station()
            // Config parsing failure must never crash the dialog — degrade to no meta.
            val meta = cert?.let { runCatching { lotwUploadRepository.stationMeta(it.dxcc) }.getOrNull() }
            _uiState.update { it.copy(lotwCertificate = cert, lotwStation = station, lotwStationMeta = meta, lotwUploadBusy = false) }
        }
    }

    private fun importLoTWCertificate(bytes: ByteArray, password: CharArray) {
        viewModelScope.launch {
            _uiState.update { it.copy(lotwUploadBusy = true, lotwUploadError = null) }
            try {
                val cert = lotwUploadRepository.importCertificate(bytes, password)
                // Publish the region field for the fresh certificate immediately —
                // previously it only appeared after closing and reopening the dialog.
                val meta = runCatching { lotwUploadRepository.stationMeta(cert.dxcc) }.getOrNull()
                _uiState.update { it.copy(lotwCertificate = cert, lotwStationMeta = meta, lotwUploadBusy = false, lotwUploadError = null) }
            } catch (e: com.rtbishop.look4sat.core.domain.repository.LoTWOperationException) {
                val error = when (e.reason) {
                    com.rtbishop.look4sat.core.domain.repository.LoTWProblem.CERTIFICATE_PASSWORD -> LoTWUploadError.PASSWORD
                    com.rtbishop.look4sat.core.domain.repository.LoTWProblem.CERTIFICATE_EXPIRED -> LoTWUploadError.EXPIRED
                    com.rtbishop.look4sat.core.domain.repository.LoTWProblem.CERTIFICATE_FORMAT -> LoTWUploadError.FORMAT
                    else -> LoTWUploadError.INVALID_FILE
                }
                _uiState.update { it.copy(lotwUploadBusy = false, lotwUploadError = error, lotwUploadErrorDetail = e.detail) }
            } catch (_: Exception) {
                _uiState.update { it.copy(lotwUploadBusy = false, lotwUploadError = LoTWUploadError.UNKNOWN, lotwUploadErrorDetail = "") }
            }
        }
    }

    // Monotonic token so a slow stale preview never overwrites a newer one's meta.
    private var certificatePreviewSeq = 0

    private fun previewLoTWCertificate(bytes: ByteArray, password: CharArray) {
        val seq = ++certificatePreviewSeq
        viewModelScope.launch {
            // Silent by design: a wrong password or a non-p12 file must not disturb
            // the dialog — only a successful parse publishes the region field.
            val meta = runCatching { lotwUploadRepository.previewCertificate(bytes, password) }.fold(
                onSuccess = { cert -> runCatching { lotwUploadRepository.stationMeta(cert.dxcc) }.getOrNull() },
                onFailure = { null }
            )
            if (meta != null && seq == certificatePreviewSeq) {
                _uiState.update { it.copy(lotwStationMeta = meta) }
            }
        }
    }

    private fun removeLoTWCertificate() {
        viewModelScope.launch {
            lotwUploadRepository.removeCertificate()
            _uiState.update { it.copy(lotwCertificate = null, lotwStation = null, lotwStationMeta = null) }
        }
    }

    private fun saveLoTWStation(station: com.rtbishop.look4sat.core.domain.repository.LoTWStation) {
        viewModelScope.launch {
            _uiState.update { it.copy(lotwUploadBusy = true) }
            try {
                val saved = lotwUploadRepository.saveStation(station)
                _uiState.update { it.copy(lotwStation = saved, lotwUploadBusy = false) }
            } catch (e: com.rtbishop.look4sat.core.domain.repository.LoTWOperationException) {
                // A refused station location used to fail silently here (the dialog simply kept
                // its old value), so say which field is the problem instead.
                _uiState.update { it.copy(lotwUploadBusy = false) }
                val detail = e.detail.trim().takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                showToast("Station location not saved: ${e.reason.label()}$detail")
            } catch (_: Exception) {
                _uiState.update { it.copy(lotwUploadBusy = false) }
            }
        }
    }

    // endregion

    // region Update checker

    private fun setUpdateSource(source: com.rtbishop.look4sat.core.domain.model.UpdateSource) {
        val current = _uiState.value.updateChecker
        if (current.isChecking || current.isDownloading || current.selectedSource == source) return
        settingsRepo.updateOtherSettings { it.copy(updateSource = source) }
        // A previously checked release is not necessarily visible through the new source.
        _uiState.update { it.copy(updateChecker = UpdateCheckerState(selectedSource = source)) }
    }

    private fun checkForUpdate() {
        val state = _uiState.value.updateChecker
        if (state.isChecking || state.isDownloading) return
        _uiState.update {
            it.copy(updateChecker = it.updateChecker.copy(
                isChecking = true, activeSource = null, releaseSource = null,
                release = null, hasUpdate = false, errorResId = null
            ))
        }
        viewModelScope.launch {
            var resolvedSource: com.rtbishop.look4sat.core.domain.model.UpdateSource? = null
            val release = updateRepo.getLatestRelease(state.selectedSource) { candidate ->
                resolvedSource = candidate
                _uiState.update { it.copy(updateChecker = it.updateChecker.copy(activeSource = candidate)) }
            }
            val hasUpdate = release != null &&
                VersionComparator.isNewer(release.versionTag, settingsRepo.appVersionName)
            _uiState.update {
                it.copy(
                    updateChecker = it.updateChecker.copy(
                        isChecking = false,
                        release = release,
                        releaseSource = if (release != null) resolvedSource else null,
                        hasUpdate = hasUpdate,
                        errorResId = if (release == null) R.string.update_check_error else null
                    )
                )
            }
        }
    }

    private fun downloadUpdate() {
        val state = _uiState.value.updateChecker
        val release = state.release ?: return
        if (state.isChecking || state.isDownloading || !state.hasUpdate) return
        _uiState.update {
            it.copy(updateChecker = it.updateChecker.copy(
                isDownloading = true, activeSource = null, apkFile = null, errorResId = null
            ))
        }
        viewModelScope.launch {
            val success = updateRepo.downloadApk(
                release = release,
                dest = apkFile,
                source = state.selectedSource,
                preferred = state.releaseSource,
                onSourceChanged = { candidate ->
                    _uiState.update { it.copy(updateChecker = it.updateChecker.copy(activeSource = candidate)) }
                },
                validate = { candidate -> isTrustedUpdateApk(candidate, release.versionTag) }
            )
            _uiState.update {
                it.copy(
                    updateChecker = it.updateChecker.copy(
                        isDownloading = false,
                        apkFile = if (success) apkFile else null,
                        errorResId = if (success) null else R.string.update_check_download_error
                    )
                )
            }
        }
    }

    /**
     * Reject a proxy's substituted APK even when it looks like a valid ZIP.
     * Android's installer checks signatures again, but reject untrusted bytes
     * before giving them to FileProvider in the first place.
     */
    @Suppress("DEPRECATION")
    private fun isTrustedUpdateApk(file: File, expectedTag: String): Boolean {
        val context = apkVerificationContext ?: return false
        return try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
            val pm = context.packageManager
            val installed = pm.getPackageInfo(context.packageName, flags)
            val candidate = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: return false
            if (candidate.packageName != context.packageName ||
                candidate.versionName != expectedTag.removePrefix("v")) return false
            fun signers(info: PackageInfo): Set<String> {
                val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                    info.signingInfo?.apkContentsSigners else info.signatures
                return signatures.orEmpty().map { it.toCharsString() }.toSet()
            }
            val expected = signers(installed)
            expected.isNotEmpty() && expected == signers(candidate)
        } catch (e: Exception) {
            println("Update signature/package check failed: $e")
            false
        }
    }

    private fun consumeDownloadedApk() {
        _uiState.update { it.copy(updateChecker = it.updateChecker.copy(apkFile = null)) }
    }

    // endregion

    // region Position helpers — consolidated from 3 near-identical functions

    private fun setGpsPosition() {
        updatePosition(R.string.prefs_loc_gps_error) { settingsRepo.setStationPosition() }
    }

    private fun setGeoPosition(latitude: Double, longitude: Double) {
        updatePosition(R.string.prefs_loc_input_error) { settingsRepo.setStationPosition(latitude, longitude, 0.0) }
    }

    private fun setQthPosition(locator: String) {
        updatePosition(R.string.prefs_loc_qth_error) { settingsRepo.setStationPosition(locator) }
    }

    /**
     * Common position update logic. Calls [action], emits success or error message.
     */
    private inline fun updatePosition(errorResId: Int, action: () -> Boolean) {
        val success = action()
        val resId = if (success) R.string.prefs_loc_success else errorResId
        val isUpdating = success // GPS update is async; geo/qth are immediate
        _uiState.update {
            it.copy(positionSettings = it.positionSettings.copy(isUpdating = isUpdating, messageResId = resId))
        }
    }

    private fun dismissPosMessage() {
        _uiState.update {
            it.copy(positionSettings = it.positionSettings.copy(isUpdating = false, messageResId = 0))
        }
    }

    /** 校正后航向 = 传感器原始方位 + 磁偏角 + 手动偏置. */
    private fun correctedCompassHeading(): Float {
        val declination = sensorsRepo.getMagDeclination(settingsRepo.stationPosition.value)
        val offset = settingsRepo.otherSettings.value.compassOffsetDegrees
        return ((rawCompassHeading + declination + offset) % 360f + 360f) % 360f
    }

    override fun onCleared() {
        sensorsRepo.disableSensor()
        super.onCleared()
    }

    // endregion

    // region Data update helpers — consolidated from 3 near-identical functions

    /**
     * A refresh with no usable data need not change the database state. End the
     * loading indicator when the operation returns, not when that flow emits.
     */
    private fun runDataUpdate(block: suspend () -> Unit) = viewModelScope.launch {
        if (_uiState.value.dataSettings.isUpdating) return@launch
        _uiState.update { it.copy(dataSettings = it.dataSettings.copy(isUpdating = true)) }
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            println(exception)
        } finally {
            _uiState.update { it.copy(dataSettings = it.dataSettings.copy(isUpdating = false)) }
        }
    }

    private fun runManualImport(importErrorMessage: String, block: suspend () -> Int) = runDataUpdate {
        try {
            if (block() == 0) showToast(importErrorMessage)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            showToast(importErrorMessage)
            println(exception)
        }
    }


    // endregion

    companion object {

        fun factory(container: IMainContainer, context: Context) = viewModelFactory {
            initializer {
                SettingsViewModel(
                    databaseRepo = container.databaseRepo,
                    settingsRepo = container.settingsRepo,
                    updateRepo = container.updateRepo,
                    wavelogSyncRepository = container.wavelogSyncRepository,
                    wavelogUploadRepository = container.wavelogUploadRepository,
                    qsoRepository = container.qsoRepository,
                    lotwUploadRepository = container.lotwUploadRepository,
                    satelliteRepo = container.satelliteRepo,
                    sensorsRepo = container.provideSensorsRepo(),
                    apkFile = File(context.cacheDir, "look4sat-update.apk"),
                    showToast = container.provideShowToast(),
                    radioTrackingService = container.radioTrackingService,
                    controlDiagnostics = container.controlDiagnostics,
                    apkVerificationContext = context.applicationContext
                )
            }
        }
    }
}
