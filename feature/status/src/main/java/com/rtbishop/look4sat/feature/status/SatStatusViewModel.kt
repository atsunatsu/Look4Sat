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
package com.rtbishop.look4sat.feature.status

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.rtbishop.look4sat.core.domain.model.AmSatReportSubmission
import com.rtbishop.look4sat.core.domain.model.SatReport
import com.rtbishop.look4sat.core.domain.model.SatStatus
import com.rtbishop.look4sat.core.domain.model.SatStatusPage
import com.rtbishop.look4sat.core.domain.repository.IAmSatRepository
import com.rtbishop.look4sat.core.domain.repository.IMainContainer
import com.rtbishop.look4sat.core.domain.repository.ISettingsRepo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

const val AMSAT_REPORT_HEARD = "Heard"
const val AMSAT_REPORT_TELEMETRY_ONLY = "Telemetry Only"
const val AMSAT_REPORT_NOT_HEARD = "Not Heard"
const val AMSAT_REPORT_CREW_ACTIVE = "Crew Active"

const val UPLOAD_ERROR_CALLSIGN_REQUIRED = "callsign_required"
const val UPLOAD_ERROR_GRID_INVALID = "grid_invalid"
const val UPLOAD_MESSAGE_SUCCESS = "success"

data class AmSatUploadUiState(
    val isExpanded: Boolean = false,
    val selectedReport: String = AMSAT_REPORT_HEARD,
    val callsign: String = "",
    val gridSquare: String = "",
    val observationTimeUtcMillis: Long = System.currentTimeMillis(),
    val isObservationTimeCustom: Boolean = false,
    val isSubmitting: Boolean = false,
    val isConfirmingSubmit: Boolean = false,
    val message: String? = null,
    val error: String? = null
)

data class SatStatusUiState(
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val statuses: List<SatStatus> = emptyList(),
    val reports: Map<String, SatReport> = emptyMap(),
    val fetchedAtUtcMs: Long = 0L,
    val error: String? = null,
    val upload: AmSatUploadUiState = AmSatUploadUiState()
)

class SatStatusViewModel(
    private val amSatRepo: IAmSatRepository,
    private val settingsRepo: ISettingsRepo
) : ViewModel() {

    private val cachedStatusPage = amSatRepo.getCachedStatus()
    private val _uiState = MutableStateFlow(cachedStatusPage?.toUiState() ?: SatStatusUiState(isLoading = true))
    val uiState: StateFlow<SatStatusUiState> = _uiState

    init {
        if (cachedStatusPage == null) fetch()
    }

    fun fetch() {
        amSatRepo.getCachedStatus()?.let { page ->
            applyStatusPage(page)
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            try {
                val page = amSatRepo.fetchStatus()
                if (page != null && page.statuses.isNotEmpty()) {
                    applyStatusPage(page)
                } else {
                    _uiState.update {
                        it.copy(isLoading = false, isRefreshing = false, error = "fetch_failed")
                    }
                }
            } catch (exception: Exception) {
                _uiState.update {
                    it.copy(isLoading = false, isRefreshing = false, error = exception.message ?: "fetch_failed")
                }
            }
        }
    }

    fun refresh() {
        if (_uiState.value.isRefreshing) return
        _uiState.update { it.copy(isRefreshing = true, error = null) }
        viewModelScope.launch {
            try {
                val page = amSatRepo.fetchStatus(forceRefresh = true)
                if (page != null && page.statuses.isNotEmpty()) {
                    applyStatusPage(page)
                } else {
                    _uiState.update { it.copy(isRefreshing = false, error = "fetch_failed") }
                }
            } catch (exception: Exception) {
                _uiState.update { it.copy(isRefreshing = false, error = exception.message ?: "fetch_failed") }
            }
        }
    }

    private fun applyStatusPage(page: SatStatusPage) {
        _uiState.update {
            it.copy(
                isLoading = false,
                isRefreshing = false,
                statuses = page.statuses,
                reports = page.reports,
                fetchedAtUtcMs = page.fetchedAtUtcMs,
                error = null
            )
        }
    }

    fun toggleUploadPanel() {
        val storedCallsign = settingsRepo.getAmSatCallsign()
        val defaultGrid = defaultGridSquare()
        _uiState.update { state ->
            val upload = state.upload
            val expanded = !upload.isExpanded
            state.copy(
                upload = if (expanded) {
                    upload.copy(
                        isExpanded = true,
                        callsign = upload.callsign.ifBlank { storedCallsign },
                        gridSquare = upload.gridSquare.ifBlank { defaultGrid },
                        observationTimeUtcMillis = if (upload.isObservationTimeCustom) {
                            upload.observationTimeUtcMillis
                        } else {
                            System.currentTimeMillis()
                        },
                        message = null,
                        error = null
                    )
                } else {
                    upload.copy(isExpanded = false, isConfirmingSubmit = false, message = null, error = null)
                }
            )
        }
    }

    fun collapseUploadPanel() {
        _uiState.update { it.copy(upload = it.upload.copy(isExpanded = false, isConfirmingSubmit = false, message = null, error = null)) }
    }

    fun setUploadReport(report: String) {
        _uiState.update { it.copy(upload = it.upload.copy(selectedReport = report, isConfirmingSubmit = false, message = null, error = null)) }
    }

    fun setUploadCallsign(callsign: String) {
        val normalized = callsign.trim().uppercase(Locale.US)
        settingsRepo.setAmSatCallsign(normalized)
        _uiState.update { it.copy(upload = it.upload.copy(callsign = normalized, isConfirmingSubmit = false, message = null, error = null)) }
    }

    fun setUploadGrid(grid: String) {
        val normalized = grid.trim().uppercase(Locale.US)
        _uiState.update { it.copy(upload = it.upload.copy(gridSquare = normalized, isConfirmingSubmit = false, message = null, error = null)) }
    }

    fun setUploadObservationTime(utcMillis: Long) {
        _uiState.update {
            it.copy(
                upload = it.upload.copy(
                    observationTimeUtcMillis = utcMillis,
                    isObservationTimeCustom = true,
                    isConfirmingSubmit = false,
                    message = null,
                    error = null
                )
            )
        }
    }

    fun resetUploadObservationTime() {
        _uiState.update {
            it.copy(
                upload = it.upload.copy(
                    observationTimeUtcMillis = System.currentTimeMillis(),
                    isObservationTimeCustom = false,
                    isConfirmingSubmit = false,
                    message = null,
                    error = null
                )
            )
        }
    }

    fun requestSubmitConfirmation() {
        val prepared = validateUpload(_uiState.value.upload) ?: return
        _uiState.update {
            it.copy(
                upload = it.upload.copy(
                    callsign = prepared.callsign,
                    gridSquare = prepared.grid,
                    isConfirmingSubmit = true,
                    message = null,
                    error = null
                )
            )
        }
    }

    fun dismissSubmitConfirmation() {
        _uiState.update { it.copy(upload = it.upload.copy(isConfirmingSubmit = false)) }
    }

    fun confirmSubmitReport(satelliteName: String) {
        val upload = _uiState.value.upload
        if (upload.isSubmitting) return
        val prepared = validateUpload(upload) ?: return

        settingsRepo.setAmSatCallsign(prepared.callsign)
        _uiState.update {
            it.copy(
                upload = it.upload.copy(
                    callsign = prepared.callsign,
                    gridSquare = prepared.grid,
                    isSubmitting = true,
                    isConfirmingSubmit = false,
                    error = null,
                    message = null
                )
            )
        }
        viewModelScope.launch {
            val result = amSatRepo.submitReport(
                AmSatReportSubmission(
                    name = satelliteName,
                    report = prepared.report,
                    callsign = prepared.callsign,
                    gridSquare = prepared.grid,
                    reportedAtUtcMillis = prepared.observationTimeUtcMillis
                )
            )
            if (result.success) {
                _uiState.update {
                    it.copy(
                        upload = it.upload.copy(
                            isSubmitting = false,
                            callsign = prepared.callsign,
                            gridSquare = prepared.grid,
                            message = UPLOAD_MESSAGE_SUCCESS,
                            error = null
                        )
                    )
                }
                refresh()
            } else {
                _uiState.update {
                    it.copy(
                        upload = it.upload.copy(
                            isSubmitting = false,
                            message = null,
                            error = result.message.ifBlank { "Upload failed" }
                        )
                    )
                }
            }
        }
    }

    private fun validateUpload(upload: AmSatUploadUiState): PreparedUpload? {
        val callsign = upload.callsign.trim().uppercase(Locale.US)
        val grid = upload.gridSquare.trim().uppercase(Locale.US)
        return when {
            callsign.isBlank() -> {
                _uiState.update {
                    it.copy(
                        upload = it.upload.copy(
                            isConfirmingSubmit = false,
                            error = UPLOAD_ERROR_CALLSIGN_REQUIRED,
                            message = null
                        )
                    )
                }
                null
            }
            grid.isNotBlank() && !MAIDENHEAD_GRID.matches(grid) -> {
                _uiState.update {
                    it.copy(
                        upload = it.upload.copy(
                            isConfirmingSubmit = false,
                            error = UPLOAD_ERROR_GRID_INVALID,
                            message = null
                        )
                    )
                }
                null
            }
            else -> PreparedUpload(
                report = upload.selectedReport,
                callsign = callsign,
                grid = grid,
                observationTimeUtcMillis = upload.observationTimeUtcMillis
            )
        }
    }

    private fun defaultGridSquare(): String {
        val grid = settingsRepo.stationPosition.value.qthLocator.trim().uppercase(Locale.US)
        return grid.takeUnless { it == "JJ00AA" }.orEmpty()
    }

    companion object {
        fun factory(container: IMainContainer) = viewModelFactory {
            initializer {
                SatStatusViewModel(container.amSatRepo, container.settingsRepo)
            }
        }
    }
}

private fun SatStatusPage.toUiState() = SatStatusUiState(
    statuses = statuses,
    reports = reports,
    fetchedAtUtcMs = fetchedAtUtcMs
)

private data class PreparedUpload(
    val report: String,
    val callsign: String,
    val grid: String,
    val observationTimeUtcMillis: Long
)

private val MAIDENHEAD_GRID = Regex("^[A-R]{2}[0-9]{2}([A-X]{2})?$")
