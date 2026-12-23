package com.kieronquinn.app.utag.repositories

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.uwb.RangingMeasurement
import androidx.core.uwb.RangingParameters
import androidx.core.uwb.RangingResult
import androidx.core.uwb.SensorFusionParameters
import androidx.core.uwb.UwbComplexChannel
import androidx.core.uwb.UwbControleeSessionScope
import androidx.core.uwb.UwbDevice
import androidx.core.uwb.UwbManager
import androidx.core.uwb.exceptions.UwbHardwareNotAvailableException
import com.google.uwb.support.fira.FiraOpenSessionParams
import com.kieronquinn.app.utag.components.bluetooth.RemoteTagConnection
import com.kieronquinn.app.utag.components.uwb.UwbConfig
import com.kieronquinn.app.utag.model.RangingType
import com.kieronquinn.app.utag.repositories.RangingRepository.Companion.randomCodeIndex
import com.kieronquinn.app.utag.repositories.RangingRepository.RangingAvailability
import com.kieronquinn.app.utag.repositories.RangingRepository.RangingEvent
import com.kieronquinn.app.utag.repositories.RangingRepository.RangingStartConfig
import com.kieronquinn.app.utag.repositories.RangingRepository.RangingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapConcat
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch

/**
 *  UWB handling using AndroidX, which runs via Google Play Services
 */
@RequiresApi(Build.VERSION_CODES.S)
class JetpackUwbRangingRepository(context: Context): RangingRepository {

    private val uwbManager = UwbManager.createInstance(context)
    private val uwbScope = MainScope()

    override val permissions = setOf(Manifest.permission.UWB_RANGING)

    override suspend fun getRangingAvailability(): RangingAvailability {
        return if (uwbManager.isHardwarePresent()) {
            RangingAvailability.Available(setOf(RangingType.UWB))
        } else {
            RangingAvailability.Unavailable
        }
    }

    override suspend fun getRangingState(type: RangingType): RangingState {
        return when {
            type != RangingType.UWB -> RangingState.Unavailable
            !getRangingAvailability().supports(RangingType.UWB) -> {
                RangingState.Unavailable
            }
            !uwbManager.isAvailable() -> RangingState.Disabled
            else -> RangingState.Available(type, true)
        }
    }

    override fun startRanging(
        scope: CoroutineScope,
        tagConnection: RemoteTagConnection,
        config: RangingStartConfig,
        onEnd: () -> Unit
    ): Flow<RangingEvent?> {
        if (config.type != RangingType.UWB) {
            return flowOf(RangingEvent.Failed())
        }
        return flow {
            emit(uwbManager.controleeSessionScope())
        }.flatMapConcat {
            val config = UwbConfig(randomCodeIndex())
            it.range(config, tagConnection, onEnd)
        }
    }

    private fun UwbControleeSessionScope.range(
        config: UwbConfig,
        tagConnection: RemoteTagConnection,
        onEnd: () -> Unit
    ): Flow<RangingEvent> {
        return prepareSession(config.getParams().toRangingParameters()).mapNotNull {
            when(it) {
                is RangingResult.RangingResultInitialized -> {
                    if(tagConnection.startRanging(config, it.device.address)) {
                        RangingEvent.Started
                    }else{
                        onEnd()
                        RangingEvent.Failed(null)
                    }
                }
                is RangingResult.RangingResultPosition -> {
                    RangingEvent.Report(
                        it.position.azimuth?.toAzimuthRadians(),
                        it.position.elevation?.toRadians(),
                        it.position.distance ?: return@mapNotNull null
                    )
                }
                is RangingResult.RangingResultPeerDisconnected -> {
                    onEnd()
                    RangingEvent.Ended
                }
                else -> null
            }
        }.takeWhile {
            it is RangingEvent.Started || it is RangingEvent.Report
        }.onCompletion {
            uwbScope.launch {
                tagConnection.stopRanging()
            }
        }
    }

    private fun FiraOpenSessionParams.toRangingParameters(): SensorFusionParameters {
        return RangingParameters(
            RangingParameters.CONFIG_UNICAST_DS_TWR,
            sessionId,
            0,
            staticStsIV!! + vendorId!!,
            null,
            UwbComplexChannel(channelNumber, preambleCodeIndex),
            listOf(UwbDevice.createForAddress(destAddressList.first().address)),
            RangingParameters.RANGING_UPDATE_RATE_AUTOMATIC,
            isAoaDisabled = false
        ).let {
            SensorFusionParameters(it)
        }
    }

    private suspend fun UwbManager.isHardwarePresent(): Boolean {
        return try {
            isAvailable()
            true
        }catch (e: UwbHardwareNotAvailableException) {
            false
        }
    }

    private fun RangingMeasurement.toRadians(): RangingMeasurement {
        return RangingMeasurement(Math.toRadians(value.toDouble()).toFloat())
    }

    private fun RangingMeasurement.toAzimuthRadians(): RangingMeasurement {
        // Sensor fusion in Android UWB outputs azimuth inverted relative to device coordinate system (positive = left)
        // Negating it converts it back to standard UI orientation (positive = right)
        return RangingMeasurement(-Math.toRadians(value.toDouble()).toFloat())
    }

}