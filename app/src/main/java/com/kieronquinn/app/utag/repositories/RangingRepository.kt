package com.kieronquinn.app.utag.repositories

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import androidx.core.uwb.RangingMeasurement
import com.google.uwb.support.fira.FiraParams.UWB_PREAMBLE_CODE_INDEX_10
import com.google.uwb.support.fira.FiraParams.UWB_PREAMBLE_CODE_INDEX_11
import com.google.uwb.support.fira.FiraParams.UWB_PREAMBLE_CODE_INDEX_12
import com.google.uwb.support.fira.FiraParams.UWB_PREAMBLE_CODE_INDEX_9
import com.kieronquinn.app.utag.components.bluetooth.RemoteTagConnection
import com.kieronquinn.app.utag.model.RangingType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

interface RangingRepository {

    companion object {
        @SuppressLint("NewApi")
        fun getImplementation(context: Context): RangingRepository {
            return when {
                Build.VERSION.SDK_INT >= 36 -> {
                    PlatformCompatRangingRepository(context)
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                    JetpackUwbRangingRepository(context)
                }
                else -> NoOpRangingRepository()
            }
        }

        /**
         *  Generates a random **supported** code index. Other code indexes are not supported.
         */
        @JvmStatic
        fun randomCodeIndex(): Int {
            return setOf(
                UWB_PREAMBLE_CODE_INDEX_9,
                UWB_PREAMBLE_CODE_INDEX_10,
                UWB_PREAMBLE_CODE_INDEX_11,
                UWB_PREAMBLE_CODE_INDEX_12
            ).random()
        }
    }

    val permissions: Set<String>

    /**
     *  Does a basic check of if Ranging hardware is present.
     */
    suspend fun getRangingAvailability(): RangingAvailability

    /**
     *  Returns the [RangingState] of [com.kieronquinn.app.utag.model.RangingType] on the device, including if it's enabled.
     */
    suspend fun getRangingState(type: RangingType): RangingState

    /**
     *  Starts UWB ranging for a given [RemoteTagConnection]
     */
    fun startRanging(
        scope: CoroutineScope,
        tagConnection: RemoteTagConnection,
        config: RangingStartConfig,
        onEnd: () -> Unit = {}
    ): Flow<RangingEvent?>

    sealed class RangingState {

        /**
         *  Ranging is not available on this device. Either the hardware is not present, or the OS
         *  does not support it.
         */
        data object Unavailable : RangingState()

        /**
         *  Ranging is available on this device, but it is disabled. User should be prompted to open
         *  settings to enable it (UWB only, Bluetooth should always be enabled)
         */
        data object Disabled : RangingState()

        /**
         *  Ranging is available and ready to use.
         *
         *  The [type] here is the requested type included for convenience. [jetpack] is whether
         *  the Jetpack APIs are being used, for UWB only.
         */
        data class Available(
            val type: RangingType,
            val jetpack: Boolean
        ) : RangingState() {
            fun toConfig() = RangingStartConfig(type, jetpack)
        }
    }

    /**
     *  Config to use to start ranging
     *  [type] is the type of Ranging to use (UWB/CS), [jetpack] is whether to force Jetpack API use
     *  (36+)
     */
    data class RangingStartConfig(
        val type: RangingType,
        val jetpack: Boolean
    )

    sealed class RangingEvent {
        /**
         *  Ranging failed to start. No further updates will be sent.
         */
        data class Failed(val reason: Int? = null): RangingEvent()

        /**
         *  Ranging has started, reports should follow
         */
        data object Started: RangingEvent()

        /**
         *  Report from `onReportReceived` has been received
         */
        data class Report(
            val azimuth: RangingMeasurement?,
            val altitude: RangingMeasurement?,
            val distance: RangingMeasurement,
            val corrected: Boolean = false
        ): RangingEvent()

        /**
         *  Ranging has ended. No further updates will be sent.
         */
        data object Ended: RangingEvent()
    }

    sealed class RangingAvailability {
        data object Unavailable: RangingAvailability()
        data class Available(val types: Set<RangingType>): RangingAvailability()

        fun supports(type: RangingType) = when (this) {
            is Available -> types.contains(type)
            else -> false
        }
    }

}
