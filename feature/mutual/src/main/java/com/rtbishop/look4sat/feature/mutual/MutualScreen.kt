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
package com.rtbishop.look4sat.feature.mutual

import android.util.Log
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rtbishop.look4sat.core.domain.repository.MutualPassData
import com.rtbishop.look4sat.core.domain.repository.TrackSampleData
import com.rtbishop.look4sat.core.presentation.GridTargetChip
import com.rtbishop.look4sat.core.presentation.R
import com.rtbishop.look4sat.core.presentation.ScreenColumn
import com.rtbishop.look4sat.core.presentation.SwipeableItem
import com.rtbishop.look4sat.core.presentation.TopBar
import com.rtbishop.look4sat.core.presentation.isVerticalLayout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
fun MutualScreen(
    viewModel: MutualViewModel,
    navigateToRadar: (Int, Long, MutualPassData?) -> Unit = { _, _, _ -> },
    onPickGrid: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsState()

    ScreenColumn(
        topBar = { isVertical ->
            TopBar(
                isVerticalLayout = isVertical,
                startAction = {},
                topInfo = {
                    Text(
                        text = stringResource(R.string.mutual_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(start = 12.dp)
                    )
                },
                bottomInfo = {
                    Text(
                        text = mutualStatusText(state),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 12.dp)
                    )
                },
                endAction = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (state.isCalculating) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .height(24.dp)
                                    .width(24.dp),
                                strokeWidth = 2.dp
                            )
                        }
                        // Target-grid chip: station B grid (station A defaults to
                        // the user's own position), bearing/distance from A to B.
                        val gridB = state.stationBGrid.trim().uppercase()
                        // Use exactly the coordinates used for the mutual-pass search.
                        val posA = if (state.stationAGridInvalid) null else matchInputPosition(state.stationALat, state.stationALon)
                        val posB = if (state.stationBGridInvalid) null else matchInputPosition(state.stationBLat, state.stationBLon)
                        if (posA != null && posB != null) {
                            GridTargetChip(
                                grid = gridB,
                                distanceKm = com.rtbishop.look4sat.core.presentation.greatCircleDistanceKm(
                                    posA.latitude, posA.longitude, posB.latitude, posB.longitude
                                ),
                                bearingDeg = com.rtbishop.look4sat.core.presentation.greatCircleBearingDeg(
                                    posA.latitude, posA.longitude, posB.latitude, posB.longitude
                                )
                            )
                        } else {
                            GridTargetChip(grid = null, distanceKm = null, bearingDeg = null)
                        }
                    }
                }
            )
        }
    ) { isVertical ->
        MutualContent(
            viewModel = viewModel,
            state = state,
            isVertical = isVertical,
            onQuery = { viewModel.queryMutualPasses() },
            onSelectPass = viewModel::onSelectPass,
            onFocusCatNum = viewModel::onFocusCatNum,
            onClearFocus = viewModel::onClearFocus,
            onNavigateToRadar = navigateToRadar,
            onStationALat = viewModel::onStationALat,
            onStationALon = viewModel::onStationALon,
            onStationAGrid = viewModel::onStationAGrid,
            onPickGridA = { onPickGrid(true) },
            onStationAMinElev = viewModel::onStationAMinElev,
            onStationBLat = viewModel::onStationBLat,
            onStationBLon = viewModel::onStationBLon,
            onStationBGrid = viewModel::onStationBGrid,
            onPickGridB = { onPickGrid(false) },
            onStationBMinElev = viewModel::onStationBMinElev,
            onUseCurrentPosition = viewModel::onUseCurrentPosition,
            onHoursAhead = viewModel::onHoursAhead,
            onFilterFM = viewModel::onFilterFM,
            onFilterLinear = viewModel::onFilterLinear,
            onClearError = viewModel::clearError
        )
    }
}

@Composable
private fun MutualContent(
    viewModel: MutualViewModel,
    state: MutualUiState,
    isVertical: Boolean,
    onQuery: () -> Unit,
    onSelectPass: (Int) -> Unit,
    onFocusCatNum: (Int) -> Unit,
    onClearFocus: () -> Unit,
    onNavigateToRadar: (Int, Long, MutualPassData?) -> Unit,
    onStationALat: (String) -> Unit,
    onStationALon: (String) -> Unit,
    onStationAGrid: (String) -> Unit,
    onPickGridA: () -> Unit,
    onStationAMinElev: (Double) -> Unit,
    onStationBLat: (String) -> Unit,
    onStationBLon: (String) -> Unit,
    onStationBGrid: (String) -> Unit,
    onPickGridB: () -> Unit,
    onStationBMinElev: (Double) -> Unit,
    onUseCurrentPosition: () -> Unit,
    onHoursAhead: (Int) -> Unit,
    onFilterFM: (Boolean) -> Unit,
    onFilterLinear: (Boolean) -> Unit,
    onClearError: () -> Unit
) {
    val timeFormat = remember(state.isUtc) {
        SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()).apply {
            if (state.isUtc) timeZone = TimeZone.getTimeZone("UTC")
        }
    }

    // List state survives page switches via the Activity-scoped ViewModel: the
    // initial position is restored from the VM, and scrolling writes back to it,
    // so returning to this page keeps exactly where the user left off. A new
    // query (queryGeneration bump) rebuilds the state at the top.
    val listState = remember(viewModel.queryGeneration) {
        LazyListState(
            firstVisibleItemIndex = viewModel.listScrollIndex,
            firstVisibleItemScrollOffset = viewModel.listScrollOffset
        )
    }
    // Save the exact viewport synchronously before the picker is pushed, rather
    // than relying on snapshotFlow's next frame to persist a just-completed scroll.
    val pickGridA: () -> Unit = {
        viewModel.listScrollIndex = listState.firstVisibleItemIndex
        viewModel.listScrollOffset = listState.firstVisibleItemScrollOffset
        onPickGridA()
    }
    val pickGridB: () -> Unit = {
        viewModel.listScrollIndex = listState.firstVisibleItemIndex
        viewModel.listScrollOffset = listState.firstVisibleItemScrollOffset
        onPickGridB()
    }
    val scrollRestoreTarget = remember(state.scrollRestoreGeneration) {
        viewModel.listScrollIndex to viewModel.listScrollOffset
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .distinctUntilChanged()
            .collect { (index, offset) ->
                viewModel.listScrollIndex = index
                viewModel.listScrollOffset = offset
            }
    }

    // Set once the list has actually been laid out. The prefill scroll only
    // fires after this, because on a real device the Mutual entry appears
    // through the NavDisplay transition and LaunchedEffect alone can run
    // before the list is measurable (the scroll then never lands and the
    // page stays at the top). onGloballyPositioned fires on the first real
    // layout, so the subsequent scrollToItem always has a measured list.
    var listReady by remember { mutableStateOf(false) }
    LaunchedEffect(state.scrollRestoreGeneration, listReady) {
        if (state.scrollRestoreGeneration > 0L && listReady) {
            val itemCount = listState.layoutInfo.totalItemsCount
            if (itemCount > 0) {
                val (index, offset) = scrollRestoreTarget
                listState.scrollToItem(
                    index.coerceIn(0, itemCount - 1),
                    offset.coerceAtLeast(0)
                )
            }
        }
    }
    Log.d(TAG, "composed: scrollToTimeRange=${state.scrollToTimeRange} matchIndex=${if (state.errorMessage != null) 2 else 1} listReady=$listReady")

    // Match the Passes page's swipe behavior: focus one satellite or clear
    // the focus to show results for every satellite. Keep original indices so
    // expanding a pass still targets the correct item after filtering.
    val visiblePasses = remember(state.mutualPasses, state.focusedCatNum) {
        visibleMutualPasses(state.mutualPasses, state.focusedCatNum)
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned {
                if (!listReady) {
                    Log.d(TAG, "lazy list laid out, opening prefill scroll gate")
                    listReady = true
                }
            },
        state = listState,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Error message
        val errorMsg = state.errorMessage
        if (errorMsg != null) {
            item {
                ElevatedCard(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.elevatedCardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Text(
                        text = errorMsg,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }

        // Input form
        item(key = "stationInputs") {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (isVertical) {
                    StationInputCard(
                        title = stringResource(R.string.mutual_station_you),
                        titleColor = MaterialTheme.colorScheme.primary,
                        lat = state.stationALat,
                        lon = state.stationALon,
                        grid = state.stationAGrid,
                        minElev = state.stationAMinElev,
                        latPlaceholder = "39.9042",
                        lonPlaceholder = "116.4074",
                        gridPlaceholder = "ON79uj",
                        onLatChange = onStationALat,
                        onLonChange = onStationALon,
                        onGridChange = onStationAGrid,
                        onPickGrid = pickGridA,
                        onMinElevChange = onStationAMinElev,
                        currentPositionAction = onUseCurrentPosition
                    )
                    StationInputCard(
                        title = stringResource(R.string.mutual_station_opposite),
                        titleColor = MaterialTheme.colorScheme.tertiary,
                        lat = state.stationBLat,
                        lon = state.stationBLon,
                        grid = state.stationBGrid,
                        minElev = state.stationBMinElev,
                        latPlaceholder = "34.0522",
                        lonPlaceholder = "-118.2437",
                        gridPlaceholder = "PM01tv",
                        onLatChange = onStationBLat,
                        onLonChange = onStationBLon,
                        onGridChange = onStationBGrid,
                        onPickGrid = pickGridB,
                        onMinElevChange = onStationBMinElev
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        StationInputCard(
                            title = stringResource(R.string.mutual_station_you),
                            titleColor = MaterialTheme.colorScheme.primary,
                            lat = state.stationALat,
                            lon = state.stationALon,
                            grid = state.stationAGrid,
                            minElev = state.stationAMinElev,
                            latPlaceholder = "39.9042",
                            lonPlaceholder = "116.4074",
                            gridPlaceholder = "ON79uj",
                            onLatChange = onStationALat,
                            onLonChange = onStationALon,
                            onGridChange = onStationAGrid,
                        onPickGrid = pickGridA,
                            onMinElevChange = onStationAMinElev,
                            currentPositionAction = onUseCurrentPosition,
                            modifier = Modifier.weight(1f)
                        )
                        StationInputCard(
                            title = stringResource(R.string.mutual_station_opposite),
                            titleColor = MaterialTheme.colorScheme.tertiary,
                            lat = state.stationBLat,
                            lon = state.stationBLon,
                            grid = state.stationBGrid,
                            minElev = state.stationBMinElev,
                            latPlaceholder = "34.0522",
                            lonPlaceholder = "-118.2437",
                            gridPlaceholder = "PM01tv",
                            onLatChange = onStationBLat,
                            onLonChange = onStationBLon,
                            onGridChange = onStationBGrid,
                        onPickGrid = pickGridB,
                            onMinElevChange = onStationBMinElev,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // Time range + query card. Its own LazyColumn item so a prefill from
        // the map (grid-QSO dialog "Match" button) can scroll the page exactly
        // to the time-range selector.
        item(key = "matchSearch") {
            MatchSearchCard(
                hoursAhead = state.hoursAhead,
                isCalculating = state.isCalculating,
                filterFM = state.filterFM,
                filterLinear = state.filterLinear,
                onFilterFM = onFilterFM,
                onFilterLinear = onFilterLinear,
                onHoursAhead = onHoursAhead,
                onQuery = onQuery
            )
        }

        // Results
        itemsIndexed(
            items = visiblePasses,
            key = { _, entry -> "${entry.second.catNum}:${entry.second.startTime}" }
        ) { _, entry ->
            val index = entry.first
            val pass = entry.second
            val mutualData = MutualPassData(
                samples = pass.elevationSamples,
                trackSamples = pass.trackSamples.map {
                    TrackSampleData(
                        time = it.time,
                        azimuthA = it.azimuthA,
                        elevationA = it.elevationA,
                        azimuthB = it.azimuthB,
                        elevationB = it.elevationB
                    )
                },
                startTime = pass.startTime,
                endTime = pass.endTime,
                maxElev = maxOf(pass.maxElevationA, pass.maxElevationB, 10.0),
                labelA = stringResource(R.string.mutual_label_you),
                labelB = stringResource(R.string.mutual_label_opposite),
                stationBGrid = state.stationBGrid.trim().uppercase(),
                stationBLatitude = state.stationBLat.toDoubleOrNull(),
                stationBLongitude = state.stationBLon.toDoubleOrNull(),
                stationALatitude = state.stationALat.toDoubleOrNull(),
                stationALongitude = state.stationALon.toDoubleOrNull()
            )
            SwipeableItem(
                onSwipeRight = { onFocusCatNum(pass.catNum) },
                onSwipeLeft = onClearFocus
            ) {
                MutualPassCard(
                    pass = pass,
                    isExpanded = state.selectedPassIndex == index,
                    minElevationA = state.stationAMinElev,
                    minElevationB = state.stationBMinElev,
                    timeFormat = timeFormat,
                    isUtc = state.isUtc,
                    onClick = { onSelectPass(if (state.selectedPassIndex == index) -1 else index) },
                    onNavigateToRadar = { onNavigateToRadar(pass.catNum, pass.startTime, mutualData) }
                )
            }
        }
    }

    // Prefill from the map's grid-QSO dialog "Match" button: once the page is
    // laid out, jump straight to the time-range card. Index accounts for the
    // optional error card at the top (error = 0, station inputs = 1, time
    // range = 2; else 1). scrollToItem is used instead of initializing the
    // LazyListState at index 1: the constructor parameter is ignored by this
    // Compose version (verified in tests), while scrollToItem lands correctly.
    val matchSearchIndex = if (state.errorMessage != null) 2 else 1
    LaunchedEffect(state.scrollToTimeRange, matchSearchIndex, listReady) {
        Log.d(TAG, "scroll effect: scrollToTimeRange=${state.scrollToTimeRange} matchIndex=$matchSearchIndex listReady=$listReady")
        if (state.scrollToTimeRange && listReady) {
            // Keep trying until the scroll really lands: on a device the first
            // frame only contains the station cards + time-range card, which
            // can be shorter than the viewport (no scroll range), so a single
            // scrollToItem does nothing. When the async query results arrive
            // the list grows past one screen and the scroll becomes possible.
            for (attempt in 0 until 20) {
                Log.d(TAG, "attempting scrollToItem($matchSearchIndex) #$attempt")
                try {
                    listState.scrollToItem(matchSearchIndex)
                } catch (t: Throwable) {
                    Log.e(TAG, "scrollToItem($matchSearchIndex) threw", t)
                    break
                }
                if (listState.firstVisibleItemIndex == matchSearchIndex) {
                    Log.d(TAG, "scroll landed at $matchSearchIndex on attempt #$attempt")
                    break
                }
                delay(100)
            }
            viewModel.consumeScrollToTimeRange()
            Log.d(TAG, "scrollToTimeRange consumed")
        }
    }
}

private const val TAG = "Look4SatMutual"

@Composable
private fun MutualStatusChip(state: MutualUiState) {
    val colorScheme = MaterialTheme.colorScheme
    val containerColor = when {
        state.isCalculating -> colorScheme.primaryContainer
        state.errorMessage != null -> colorScheme.errorContainer
        state.mutualPasses.isNotEmpty() -> colorScheme.primary
        state.hasSearched -> colorScheme.surfaceVariant
        else -> colorScheme.surfaceVariant
    }
    val contentColor = when {
        state.isCalculating -> colorScheme.onPrimaryContainer
        state.errorMessage != null -> colorScheme.onErrorContainer
        state.mutualPasses.isNotEmpty() -> colorScheme.onPrimary
        else -> colorScheme.onSurfaceVariant
    }
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = MaterialTheme.shapes.small
    ) {
        Text(
            text = mutualStatusChipText(state),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun mutualStatusText(state: MutualUiState): String = when {
    state.isCalculating -> stringResource(R.string.mutual_status_calculating)
    state.errorMessage != null -> stringResource(R.string.mutual_status_error)
    state.mutualPasses.isNotEmpty() -> stringResource(R.string.mutual_status_matches, state.mutualPasses.size)
    state.hasSearched -> stringResource(R.string.mutual_status_none)
    else -> stringResource(R.string.mutual_status_idle)
}

@Composable
private fun mutualStatusChipText(state: MutualUiState): String = when {
    state.isCalculating -> stringResource(R.string.mutual_chip_calculating)
    state.errorMessage != null -> stringResource(R.string.mutual_chip_error)
    state.mutualPasses.isNotEmpty() -> stringResource(R.string.mutual_chip_matches, state.mutualPasses.size)
    state.hasSearched -> stringResource(R.string.mutual_chip_none)
    else -> stringResource(R.string.mutual_chip_idle)
}

/** No implicit fallback to grid centre: it would disagree with the pass calculation. */
internal fun matchInputPosition(latText: String, lonText: String): com.rtbishop.look4sat.core.domain.predict.GeoPos? {
    val lat = latText.toDoubleOrNull() ?: return null
    val lon = lonText.toDoubleOrNull() ?: return null
    if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
    return com.rtbishop.look4sat.core.domain.predict.GeoPos(lat, lon)
}

@Composable
private fun StationInputCard(
    title: String,
    titleColor: androidx.compose.ui.graphics.Color,
    lat: String,
    lon: String,
    grid: String,
    minElev: Double,
    latPlaceholder: String,
    lonPlaceholder: String,
    gridPlaceholder: String,
    onLatChange: (String) -> Unit,
    onLonChange: (String) -> Unit,
    onGridChange: (String) -> Unit,
    onPickGrid: () -> Unit,
    onMinElevChange: (Double) -> Unit,
    modifier: Modifier = Modifier,
    currentPositionAction: (() -> Unit)? = null
) {
    ElevatedCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = titleColor
                )
                if (currentPositionAction != null) {
                    OutlinedButton(onClick = currentPositionAction) {
                        Text(stringResource(R.string.mutual_use_current), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = lat,
                    onValueChange = onLatChange,
                    label = { Text(stringResource(R.string.mutual_lat)) },
                    placeholder = { Text(latPlaceholder) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = lon,
                    onValueChange = onLonChange,
                    label = { Text(stringResource(R.string.mutual_lon)) },
                    placeholder = { Text(lonPlaceholder) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }

            OutlinedTextField(
                value = grid,
                onValueChange = onGridChange,
                label = { Text(stringResource(R.string.mutual_grid)) },
                placeholder = { Text(gridPlaceholder) },
                supportingText = { Text(stringResource(R.string.mutual_grid_hint)) },
                trailingIcon = {
                    IconButton(onClick = onPickGrid) {
                        Icon(
                            painter = painterResource(R.drawable.ic_map),
                            contentDescription = stringResource(R.string.mutual_pick_grid_on_map)
                        )
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Text(
                text = stringResource(R.string.mutual_min_elevation, minElev.toInt()),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Slider(
                value = minElev.toFloat(),
                onValueChange = { onMinElevChange(it.toDouble()) },
                valueRange = 0f..90f,
                steps = 17
            )
        }
    }
}

@Composable
private fun MatchSearchCard(
    hoursAhead: Int,
    isCalculating: Boolean,
    filterFM: Boolean,
    filterLinear: Boolean,
    onFilterFM: (Boolean) -> Unit,
    onFilterLinear: (Boolean) -> Unit,
    onHoursAhead: (Int) -> Unit,
    onQuery: () -> Unit,
    modifier: Modifier = Modifier
) {
    ElevatedCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.mutual_time_range),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(1, 3, 7, 10).forEach { days ->
                    val hours = days * 24
                    FilterChip(
                        selected = hoursAhead == hours,
                        onClick = { onHoursAhead(hours) },
                        label = { Text(stringResource(R.string.mutual_time_range_days, days)) }
                    )
                }
            }
            // 转发器类型筛选: 只匹配 AMSAT Live 清单里的 FM 话音 / 线性转发器卫星,
            // 防止选入大量无转发器卫星占用匹配页.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.mutual_filter_transponder),
                    style = MaterialTheme.typography.labelLarge
                )
                FilterChip(
                    selected = filterFM,
                    onClick = { onFilterFM(!filterFM) },
                    label = { Text(stringResource(R.string.mutual_filter_fm)) }
                )
                FilterChip(
                    selected = filterLinear,
                    onClick = { onFilterLinear(!filterLinear) },
                    label = { Text(stringResource(R.string.mutual_filter_linear)) }
                )
            }
            Button(
                onClick = onQuery,
                enabled = !isCalculating,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isCalculating) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .height(18.dp)
                            .width(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (isCalculating) stringResource(R.string.mutual_calculating) else stringResource(R.string.mutual_query))
            }
        }
    }
}

@Composable
private fun MutualPassCard(
    pass: MutualPass,
    isExpanded: Boolean,
    minElevationA: Double,
    minElevationB: Double,
    timeFormat: SimpleDateFormat,
    isUtc: Boolean,
    onClick: () -> Unit,
    onNavigateToRadar: () -> Unit
) {
    // Shared time cursor: both the elevation curve and the radar track view
    // are controlled by this single progress value for bidirectional drag sync.
    var dragProgress by remember(pass) { mutableFloatStateOf(0.5f) }

    // Minimum-elevation sliders decide whether a pass qualifies for the result list,
    // not how much of its curve or radar track is drawn. Keep the full above-horizon
    // mutual-pass samples so both elevation curves remain visible down to 0°.
    val visibleSamples = remember(pass) { pass.elevationSamples }
    val visibleTracks = remember(pass) { pass.trackSamples }
    val visibleStart = visibleSamples.firstOrNull()?.first ?: pass.startTime
    val visibleEnd = visibleSamples.lastOrNull()?.first ?: pass.endTime
    val adjustedMaxElev = maxOf(
        visibleSamples.maxOfOrNull { (_, elev) -> elev.first } ?: 10.0,
        visibleSamples.maxOfOrNull { (_, elev) -> elev.second } ?: 10.0,
        10.0
    )
    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // Header: pass info (name/time + elevations) on the left, and a
            // larger radar shortcut on the right that spans both rows vertically.
            // The pass info column narrows, so the "Opposite" elevation shifts
            // left to make room for the taller button.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = pass.name,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "${timeFormat.format(Date(pass.startTime))} - ${timeFormat.format(Date(pass.endTime))}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.mutual_elevation_you, pass.maxElevationA.toInt()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = stringResource(R.string.mutual_elevation_opposite, pass.maxElevationB.toInt()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                }
                // Radar shortcut, visible even on the collapsed card: a taller
                // button spanning both header rows. The card's own click
                // (expand) is not triggered by the IconButton's tap.
                IconButton(
                    onClick = onNavigateToRadar,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_radar),
                        contentDescription = stringResource(R.string.mutual_open_radar),
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            AnimatedVisibility(
                visible = isExpanded,
                enter = expandVertically(),
                exit = shrinkVertically()
            ) {
                Column {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                    // Dual-station radar track (polar plot)
                    if (visibleTracks.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.mutual_both_tracks),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        MutualRadarView(
                            trackSamples = visibleTracks,
                            minElevationA = minElevationA,
                            minElevationB = minElevationB,
                            progress = dragProgress,
                            labelA = stringResource(R.string.mutual_label_you),
                            labelB = stringResource(R.string.mutual_label_opposite)
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    if (visibleSamples.isNotEmpty()) {
                        ElevationCurveChart(
                            samples = visibleSamples,
                            startTime = visibleStart,
                            endTime = visibleEnd,
                            maxElev = adjustedMaxElev,
                            minElevationA = minElevationA,
                            minElevationB = minElevationB,
                            isUtc = isUtc,
                            progress = dragProgress,
                            onProgressChange = { dragProgress = it }
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onNavigateToRadar,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_radar),
                            contentDescription = null,
                            modifier = Modifier.height(16.dp).width(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.mutual_open_radar))
                    }
                }
            }
        }
    }
}