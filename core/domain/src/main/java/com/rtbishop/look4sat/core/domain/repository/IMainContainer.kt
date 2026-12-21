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
package com.rtbishop.look4sat.core.domain.repository
import com.rtbishop.look4sat.core.domain.logbook.IQsoRepository
import com.rtbishop.look4sat.core.domain.model.SatRadio
import com.rtbishop.look4sat.core.domain.predict.HorizonWindow
import com.rtbishop.look4sat.core.domain.usecase.IAddToCalendar
import com.rtbishop.look4sat.core.domain.usecase.IAudioCapture
import com.rtbishop.look4sat.core.domain.usecase.ISaveImage
import com.rtbishop.look4sat.core.domain.usecase.IShowToast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

interface IMainContainer {
    val appScope: CoroutineScope
    val settingsRepo: ISettingsRepo
    val selectionRepo: ISelectionRepo
    val satelliteRepo: ISatelliteRepo
    val databaseRepo: IDatabaseRepo
    val amSatRepo: IAmSatRepository
    val updateRepo: IUpdateRepository
    val wavelogUploadRepository: IWavelogUploadRepository
    val wavelogSyncRepository: IWavelogSyncRepository
    val lotwRepo: com.rtbishop.look4sat.core.domain.repository.ILoTWRepository
    val qsoRepository: IQsoRepository
    val lotwUploadRepository: ILoTWUploadRepository
    val radioTrackingService: IRadioTrackingService
    val controlDiagnostics: com.rtbishop.look4sat.core.domain.control.IControlDiagnostics
    val audioHub: com.rtbishop.look4sat.core.domain.audio.IAudioHub
    val recordingService: com.rtbishop.look4sat.core.domain.audio.IRecordingService
    val locationRepo: ILocationRepo
    val mutualPassData: StateFlow<MutualPassData>
    /** Grid Finder → LoTW station page prefill, consumed once by that page. */
    val pendingLoTWStationGrid: StateFlow<String?>
    fun setMutualPassData(data: MutualPassData)
    fun setPendingLoTWStationGrid(grid: String?)
    fun provideAddToCalendar(): IAddToCalendar
    fun provideShowToast(): IShowToast
    fun provideBluetoothReporter(): IReporter
    fun provideNetworkReporter(): IReporter
    fun provideSensorsRepo(): ISensorsRepo
    fun provideAudioCapture(): IAudioCapture
    fun provideSaveImage(): ISaveImage
}

data class MutualPassData(
    val samples: List<Pair<Long, Pair<Double, Double>>> = emptyList(),
    val trackSamples: List<TrackSampleData> = emptyList(),
    val startTime: Long = 0L,
    val endTime: Long = 0L,
    val maxElev: Double = 10.0,
    val labelA: String = "你",
    val labelB: String = "友台",
    /** Maidenhead locator entered for station B; coordinates are its grid centre. */
    val stationBGrid: String = "",
    val stationBLatitude: Double? = null,
    val stationBLongitude: Double? = null,
    /** Match search's station-A viewpoint, which may differ from the app location. */
    val stationALatitude: Double? = null,
    val stationALongitude: Double? = null,
    val stationAAltitude: Double = 0.0,
    val stationBAltitude: Double = 0.0,
    val stationAWindow: HorizonWindow? = null,
    val stationBWindow: HorizonWindow? = null
)

/** Minimal track sample for cross-module sharing (angles in degrees). */
data class TrackSampleData(
    val time: Long = 0L,
    val azimuthA: Double,
    val elevationA: Double,
    val azimuthB: Double,
    val elevationB: Double
)

interface IContainerProvider {
    fun getMainContainer(): IMainContainer
}
