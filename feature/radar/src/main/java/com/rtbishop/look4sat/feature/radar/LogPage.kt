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

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rtbishop.look4sat.core.domain.logbook.QsoRecord
import com.rtbishop.look4sat.core.domain.logbook.displayMode
import com.rtbishop.look4sat.core.domain.logbook.satelliteIdentity
import com.rtbishop.look4sat.core.domain.logbook.unavailableUploadSummary
import com.rtbishop.look4sat.core.presentation.SwipeController
import com.rtbishop.look4sat.core.presentation.SwipeRevealRow
import com.rtbishop.look4sat.core.presentation.rememberSwipeController
import com.rtbishop.look4sat.core.domain.utility.DopplerFrequencyCalculator
import com.rtbishop.look4sat.core.domain.source.Sources
import com.rtbishop.look4sat.core.domain.utility.downlinkHz
import com.rtbishop.look4sat.core.domain.utility.uplinkHz
import com.rtbishop.look4sat.core.domain.utility.voiceRepeater
import com.rtbishop.look4sat.core.presentation.EmptyListCard
import com.rtbishop.look4sat.core.presentation.QsoEditDialog
import com.rtbishop.look4sat.core.presentation.R
import com.rtbishop.look4sat.core.presentation.SheetDialogTitle
import com.rtbishop.look4sat.core.presentation.sheetDialogContainerColor
import com.rtbishop.look4sat.core.presentation.sheetDialogShape
import com.rtbishop.look4sat.core.presentation.gridsLabel
import com.rtbishop.look4sat.core.presentation.LoTWPositionWarningDialog
import com.rtbishop.look4sat.core.presentation.LoTWUploadResultDialog
import com.rtbishop.look4sat.core.presentation.WavelogUploadPreviewDialog
import com.rtbishop.look4sat.core.presentation.WavelogDiagnosticsContent

/** Shared radar log and CW quick-Log pass/frequency selection. */
internal data class LogRecordTarget(
    val catnum: Int,
    val satName: String,
    val txHz: Long?,
    val rxHz: Long?,
    val passWindow: LongRange?
)

internal fun RadarState.logRecordTarget(): LogRecordTarget {
    val selected = transceivers.transmitters.firstOrNull { it.uuid == transceivers.selectedUuid }
    val catnum = currentPass?.catNum ?: selected?.catnum ?: 0
    val repeater = transceivers.transmitters.voiceRepeater()
    val useRepeater = catnum in Sources.amSatFmCatnums
    val selectedTxHz = selected?.uplinkHz()
    val selectedRxHz = selected?.downlinkHz()
    val repeaterTxHz = repeater?.uplinkHz()
    val repeaterRxHz = repeater?.downlinkHz()
    val txHz = if (useRepeater) repeaterTxHz ?: calculatorTxHz ?: selectedTxHz
        else calculatorTxHz ?: repeaterTxHz ?: selectedTxHz
    val rxHz = if (useRepeater) repeaterRxHz ?: calculatorRxHz ?: selectedRxHz
        else calculatorRxHz ?: repeaterRxHz ?: selectedRxHz
    // The log page follows the selected radar's local AOS–LOS window.
    // The opposite station's visibility does not restrict logging here.
    return LogRecordTarget(
        catnum, currentPass?.name?.trim().orEmpty(), txHz, rxHz,
        currentPass?.let { it.aosTime..it.losTime }
    )
}

@Composable
fun LogPage(
    uiState: RadarState,
    logViewModel: LogViewModel,
    onFixGrid: (List<String>) -> Unit = {},
    modifier: Modifier = Modifier,
    overrides: LogRecordOverrides = LogRecordOverrides(),
    showCallsignInput: Boolean = true,
    showRecordButton: Boolean = true
) {
    val logUiState by logViewModel.uiState.collectAsStateWithLifecycle()
    val records by logViewModel.records.collectAsStateWithLifecycle(initialValue = emptyList())
    val swipeController = rememberSwipeController()
    // Record currently open in the edit dialog (null when closed).
    var editTarget by remember { mutableStateOf<QsoRecord?>(null) }
    var showPostPassPicker by remember { mutableStateOf(false) }
    var selectedPostPassIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var postSatellites by remember { mutableStateOf(emptyList<QsoPostSatellite>()) }

    val target = remember(uiState.currentPass, uiState.transceivers.transmitters,
        uiState.transceivers.selectedUuid, uiState.calculatorTxHz, uiState.calculatorRxHz) {
        uiState.logRecordTarget()
    }
    val isLinear = uiState.transceivers.transmitters.any(DopplerFrequencyCalculator::isNamedLinearTransponder)
    val catnum = target.catnum
    val satName = target.satName
    LaunchedEffect(catnum) { if (catnum != 0) logViewModel.selectSatellite(catnum) }
    LaunchedEffect(Unit) { logViewModel.refreshPositionHint() }
    val txHz = target.txHz
    val rxHz = target.rxHz
    val mode = overrides.mode ?: if (isLinear) logUiState.selectedMode.ifBlank { "CW" } else "FM"
    val satIdentity = remember(satName) { satelliteIdentity(satName) }
    val passWindow = target.passWindow
    val satelliteRecords = remember(records, satIdentity) {
        records.filter { satelliteIdentity(it.satelliteName) == satIdentity }
            .sortedBy { it.startUtcMillis }
    }
    val allPostPasses = postSatellites.flatMap { it.passes }
    val recent = records
        .filter { satelliteIdentity(it.satelliteName) == satIdentity }
        // Only contacts inside the current local pass window.
        .filter { passWindow?.contains(it.startUtcMillis) == true }
        .sortedByDescending { it.startUtcMillis }
    val maxElev = uiState.currentPass?.maxElevation ?: 0.0

    LazyColumn(modifier = modifier.fillMaxSize().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (showCallsignInput || showRecordButton) Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (showCallsignInput) OutlinedTextField(
                        value = logUiState.callsignInput,
                        onValueChange = logViewModel::updateCallsign,
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("Callsign", fontSize = 14.sp) },
                        singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            capitalization = KeyboardCapitalization.Characters,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = {
                            logViewModel.record(satName, mode, txHz, rxHz, logUiState.stationGrid, passWindow, overrides)
                        })
                    )
                    else Text(logUiState.callsignInput, modifier = Modifier.weight(1f))
                    if (showRecordButton) Button(
                        onClick = { logViewModel.record(satName, mode, txHz, rxHz, logUiState.stationGrid, passWindow, overrides) },
                        enabled = !logUiState.recordSaving && logUiState.callsignInput.isNotBlank() && satName.isNotBlank()
                    ) { Text("Log") }
                }
                logUiState.stationMismatch?.let { mismatch ->
                    Text(
                        text = "⚠ " + stringResource(
                            R.string.lotw_upload_pos_hint,
                            mismatch.currentGrid,
                            gridsLabel(mismatch.stationGrids)
                        ),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onFixGrid(listOf(mismatch.currentGrid)) }
                    )
                }
                if (logUiState.recordSaveFailed) Text(stringResource(R.string.cw_console_log_failed), color = MaterialTheme.colorScheme.error)
                if (isLinear && overrides.mode == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("CW", "SSB", "FT4").forEach { candidate ->
                            FilterChip(
                                selected = mode == candidate,
                                onClick = { logViewModel.selectMode(catnum, candidate) },
                                label = { Text(candidate, fontSize = 13.sp) }
                            )
                        }
                    }
                } else {
                    Text(mode, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        if (recent.isEmpty()) {
            item {
                EmptyListCard(
                    message = if (satelliteRecords.isEmpty()) {
                        "No QSOs yet — type a callsign and tap Log"
                    } else {
                        stringResource(R.string.radar_log_no_qsos_in_pass)
                    }
                )
            }
        } else {
            items(recent, key = { it.id }) { record ->
                LogRecordRow(
                    record = record,
                    swipeController = swipeController,
                    onDelete = { logViewModel.delete(record.id) },
                    onClick = { editTarget = record }
                )
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = {
                            // Snapshot the rolling 12-hour window when the picker opens.
                            postSatellites = filterQsoPostSatellitesByRecentActivity(
                                groupQsoRecordsBySatellite(records),
                                System.currentTimeMillis()
                            )
                            val currentSatellitePasses = postSatellites
                                .firstOrNull { it.id == satIdentity }
                                ?.passes
                                .orEmpty()
                            val currentPasses = currentSatellitePasses.filter { pass ->
                                passWindow?.let { window ->
                                    pass.records.any { it.startUtcMillis in window }
                                } == true
                            }
                            val defaultPasses = currentPasses.ifEmpty { currentSatellitePasses.take(1) }
                            selectedPostPassIds = defaultPasses
                                .ifEmpty { postSatellites.firstOrNull()?.passes?.take(1).orEmpty() }
                                .map { it.id }
                                .toSet()
                            showPostPassPicker = true
                        },
                        enabled = records.isNotEmpty(),
                        modifier = Modifier.weight(1f)
                    ) { Text(stringResource(R.string.radar_log_generate_post), fontSize = 13.sp) }
                    OutlinedButton(
                        onClick = logViewModel::prepareUpload,
                        enabled = !logUiState.busy,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            stringResource(
                                if (logUiState.wavelogMode) R.string.radar_log_upload_wavelog
                                else R.string.radar_log_upload_lotw
                            ),
                            fontSize = 13.sp
                        )
                    }
                }
                if (logUiState.busy) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.padding(4.dp), strokeWidth = 2.dp)
                        Text("Working…", fontSize = 13.sp)
                    }
                }
            }
        }
    }

    if (showPostPassPicker) {
        QsoPassSelectionDialog(
            groups = postSatellites,
            selectedIds = selectedPostPassIds,
            onToggle = { id ->
                selectedPostPassIds = if (id in selectedPostPassIds) {
                    selectedPostPassIds - id
                } else {
                    selectedPostPassIds + id
                }
            },
            onSelectAll = { selectedPostPassIds = allPostPasses.map { it.id }.toSet() },
            onClear = { selectedPostPassIds = emptySet() },
            onDismiss = { showPostPassPicker = false },
            onGenerate = {
                val selected = allPostPasses.filter { it.id in selectedPostPassIds }
                logViewModel.generatePost(satName, maxElev, selected, passWindow)
                showPostPassPicker = false
            }
        )
    }

    logUiState.postText?.let { text ->
        val clipboard = LocalClipboardManager.current
        val context = LocalContext.current
        PostDialog(
            text = text,
            onDismiss = logViewModel::dismissPost,
            onCopy = {
                clipboard.setText(AnnotatedString(text))
                logViewModel.dismissPost()
            },
            onShare = {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                context.startActivity(Intent.createChooser(send, "Share QSO log"))
                logViewModel.dismissPost()
            }
        )
    }

    logUiState.uploadPositionWarning?.let { warning ->
        LoTWPositionWarningDialog(
            warning = warning,
            onFixStation = {
                logViewModel.abandonForGridFix()
                onFixGrid(listOf(warning.currentGrid))
            },
            onIgnore = logViewModel::ignorePositionWarning
        )
    }

    // The preview only opens once the position check is out of the way.
    if (logUiState.uploadPositionWarning == null) {
        logUiState.preview?.let { preview ->
            UploadPreviewDialog(
                preview = preview,
                busy = logUiState.busy,
                onConfirm = logViewModel::confirmUpload,
                onDismiss = logViewModel::dismissPreview,
                onRewriteCallsign = logViewModel::rewriteCallsignConflicts,
                onSwitchCertificate = logViewModel::switchCertificateForConflicts
            )
        }
    }

    logUiState.wavelogPreview?.let { preview ->
        WavelogUploadPreviewDialog(
            preview = preview,
            busy = logUiState.busy,
            onConfirm = logViewModel::confirmWavelogUpload,
            onDismiss = logViewModel::dismissWavelogPreview
        )
    }

    logUiState.uploadIssueKind?.let { kind ->
        LoTWUploadResultDialog(
            kind = kind,
            summary = logUiState.uploadIssueSummary,
            technicalDetails = logUiState.uploadIssueTechnicalDetails,
            onDismiss = logViewModel::clearMessage,
            onRetry = {
                logViewModel.clearMessage()
                logViewModel.prepareUpload()
            }
        )
    }

    if (logUiState.message.isNotBlank()) {
        AlertDialog(
            onDismissRequest = logViewModel::clearMessage,
            shape = sheetDialogShape(),
            containerColor = sheetDialogContainerColor(),
            title = { SheetDialogTitle(if (logUiState.wavelogMode) "Wavelog Upload" else "LoTW Upload") },
            text = { if (logUiState.wavelogMode) WavelogDiagnosticsContent(logUiState.message) else Text(logUiState.message) },
            confirmButton = {
                TextButton(onClick = logViewModel::clearMessage) { Text("OK") }
            }
        )
    }

    // Out-of-window notice: the current time is outside this station's local AOS–LOS.
    // Store at the local pass midpoint after confirmation; the operator can then edit
    // the exact QSO time.
    logUiState.outOfWindowLog?.let { pending ->
        val midpointText = remember(pending.midpointUtcMillis) {
            java.text.SimpleDateFormat("HH:mm'Z'", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }.format(java.util.Date(pending.midpointUtcMillis))
        }
        AlertDialog(
            onDismissRequest = logViewModel::dismissOutOfWindowLog,
            shape = sheetDialogShape(),
            containerColor = sheetDialogContainerColor(),
            title = { SheetDialogTitle(stringResource(R.string.log_out_window_title)) },
            text = { Text(stringResource(R.string.log_out_window_message, midpointText)) },
            confirmButton = {
                TextButton(onClick = logViewModel::confirmOutOfWindowLog) {
                    Text(stringResource(R.string.log_out_window_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = logViewModel::dismissOutOfWindowLog) {
                    Text(stringResource(R.string.btn_cancel))
                }
            }
        )
    }

    editTarget?.let { target ->
        QsoEditDialog(
            record = target,
            satelliteCandidates = logUiState.satelliteCatalog,
            onDismiss = { editTarget = null },
            onSave = { updated ->
                logViewModel.updateRecord(updated)
                editTarget = null
            }
        )
    }
}

@Composable
private fun LogRecordRow(
    record: QsoRecord,
    swipeController: SwipeController,
    onDelete: () -> Unit,
    onClick: () -> Unit
) {
    val time = remember(record.startUtcMillis) {
        java.text.SimpleDateFormat("HH:mm'Z'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date(record.startUtcMillis))
    }
    // Own station grid: the upload-stamped set, else the grid the QSO was logged under.
    val ownGrids = gridsLabel((listOf(record.myGrid) + record.vuccGrids).distinct())
    // 右划露出删除按钮（短信式）；整行点击不再删除。
    SwipeRevealRow(
        key = record.id.toString(),
        controller = swipeController,
        revealAction = onDelete,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onClick() }
                .padding(horizontal = 4.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text = "$time ", fontSize = 14.sp, maxLines = 1)
                Text(
                    text = record.theirCallsign,
                    fontSize = 14.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1
                )
                Text(text = "  ${record.displayMode}", fontSize = 14.sp, maxLines = 1)
                if (ownGrids.isNotBlank()) {
                    Text(
                        text = "  $ownGrids",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }
            when {
                record.lotwConfirmed -> Text("QSL", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, fontFamily = FontFamily.Monospace)
                record.lotwUploaded -> Text("UP", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, fontFamily = FontFamily.Monospace)
                else -> Text("", fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun QsoPassSelectionDialog(
    groups: List<QsoPostSatellite>,
    selectedIds: Set<String>,
    onToggle: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
    onGenerate: () -> Unit
) {
    val totalPasses = groups.sumOf { it.passes.size }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = sheetDialogShape(),
        containerColor = sheetDialogContainerColor(),
        title = { SheetDialogTitle(stringResource(R.string.radar_log_select_passes_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(R.string.radar_log_select_passes_hint),
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(onClick = onSelectAll) {
                        Text(stringResource(R.string.radar_log_select_all_passes))
                    }
                    TextButton(onClick = onClear) {
                        Text(stringResource(R.string.radar_log_clear_pass_selection))
                    }
                }
                Text(
                    stringResource(R.string.radar_log_pass_selection_count, selectedIds.size, totalPasses),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 340.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (groups.isEmpty()) {
                        item {
                            Text(
                                stringResource(R.string.radar_log_no_recent_qsos),
                                modifier = Modifier.padding(vertical = 16.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 13.sp
                            )
                        }
                    } else groups.forEach { satellite ->
                        item(key = "satellite:${satellite.id}") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp, bottom = 2.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    satellite.satelliteName,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    stringResource(
                                        R.string.radar_log_satellite_pass_summary,
                                        satellite.passes.size,
                                        satellite.passes.sumOf { it.records.size }
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        items(satellite.passes, key = { it.id }) { pass ->
                            val timeText = remember(pass.id, pass.displayUtcMillis) {
                                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm'Z'", java.util.Locale.US).apply {
                                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                                }.format(java.util.Date(pass.displayUtcMillis))
                            }
                            val passLabel = if (pass.estimated) {
                                stringResource(R.string.radar_log_pass_estimated, timeText)
                            } else {
                                stringResource(R.string.radar_log_pass_aos, timeText)
                            }
                            val modes = pass.records.map { it.displayMode }.distinct().joinToString("/")
                            val summary = stringResource(
                                R.string.radar_log_pass_summary,
                                pass.records.size,
                                modes
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onToggle(pass.id) }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = pass.id in selectedIds,
                                    onCheckedChange = { onToggle(pass.id) }
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(passLabel, fontSize = 14.sp)
                                    Text(
                                        summary,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onGenerate, enabled = selectedIds.isNotEmpty()) {
                Text(stringResource(R.string.radar_log_generate_selected))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.btn_cancel))
            }
        }
    )
}

@Composable
private fun PostDialog(
    text: String,
    onDismiss: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = sheetDialogShape(),
        containerColor = sheetDialogContainerColor(),
        title = { SheetDialogTitle("通联记录") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(text, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = onCopy) { Text("Copy") }
                    TextButton(onClick = onShare) { Text("Share") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

@Composable
private fun UploadPreviewDialog(
    preview: com.rtbishop.look4sat.core.domain.repository.LoTWUploadPreview,
    busy: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    onRewriteCallsign: () -> Unit,
    onSwitchCertificate: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = sheetDialogShape(),
        containerColor = sheetDialogContainerColor(),
        title = { SheetDialogTitle("上传到 LoTW") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("${preview.callsign}  DXCC ${preview.dxcc}  Grid ${preview.grid}", fontSize = 13.sp)
                val range = if (preview.firstUtc.isBlank()) {
                    // A blocked batch (shown for its conflict actions) has no date range to show.
                    "${preview.count} QSO(s)"
                } else "${preview.count} QSO(s) · ${
                    java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).apply {
                        timeZone = java.util.TimeZone.getTimeZone("UTC")
                    }.format(java.util.Date(preview.firstUtc.let {
                        runCatching { java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).apply {
                            timeZone = java.util.TimeZone.getTimeZone("UTC")
                        }.parse(it).time }.getOrDefault(System.currentTimeMillis())
                    }))
                } – ${
                    java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).apply {
                        timeZone = java.util.TimeZone.getTimeZone("UTC")
                    }.format(java.util.Date(preview.lastUtc.let {
                        runCatching { java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).apply {
                            timeZone = java.util.TimeZone.getTimeZone("UTC")
                        }.parse(it).time }.getOrDefault(System.currentTimeMillis())
                    }))
                }Z"
                Text(range, fontSize = 13.sp)
                if (preview.skipped > 0 || preview.unknownSkipped > 0 || preview.unavailableSkipped > 0) {
                    val parts = buildList {
                        // skipped counts every record left out of this batch: previously-uploaded
                        // ones, batch duplicates and unknown-outcome ones. Show them separately so
                        // "10 already uploaded" (historical records) is not read as this upload
                        // being rejected as a duplicate.
                        val alreadyUploaded = preview.skipped - preview.duplicateSkipped - preview.unknownSkipped
                        if (alreadyUploaded > 0) add("$alreadyUploaded already uploaded")
                        if (preview.duplicateSkipped > 0) add("${preview.duplicateSkipped} duplicate")
                        if (preview.unknownSkipped > 0) add("${preview.unknownSkipped} unknown result")
                        if (preview.unavailableSkipped > 0) add(
                            unavailableUploadSummary(
                                preview.unavailableSkipped,
                                preview.unavailableReasons,
                                duplicates = preview.duplicateSkipped
                            )
                        )
                    }
                    Text(parts.joinToString(" · "), fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                }
                if (preview.missingCallsign > 0) {
                    // Logged while no certificate was installed; signed with the certificate's
                    // callsign instead of being refused.
                    Text(
                        stringResource(R.string.prefs_logbook_callsign_missing, preview.missingCallsign, preview.callsign),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                if (preview.callsignConflicts.isNotEmpty()) {
                    // These name another callsign than the certificate: rewrite them with this
                    // certificate's callsign, or upload them under the other certificate.
                    Text(
                        stringResource(R.string.prefs_logbook_callsign_different, preview.callsignConflicts.size, preview.callsign),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.error
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onRewriteCallsign, enabled = !busy) {
                            Text(stringResource(R.string.prefs_logbook_callsign_rewrite, preview.callsign), fontSize = 12.sp)
                        }
                        TextButton(onClick = onSwitchCertificate, enabled = !busy) {
                            Text(stringResource(R.string.prefs_logbook_callsign_switch), fontSize = 12.sp)
                        }
                    }
                }
                Text(preview.contacts.joinToString("\n") { it }, fontSize = 12.sp, maxLines = 8)
            }
        },
        confirmButton = {
            // Nothing uploadable (a conflict-only batch): the actions above are the way out.
            TextButton(onClick = onConfirm, enabled = !busy && preview.count > 0) { Text("确认上传") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
