package com.kieronquinn.app.utag.repositories

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.ranging.DataNotificationConfig
import android.ranging.RangingCapabilities
import android.ranging.RangingConfig
import android.ranging.RangingData
import android.ranging.RangingDevice
import android.ranging.RangingManager
import android.ranging.RangingPreference
import android.ranging.RangingSession
import android.ranging.SensorFusionParams
import android.ranging.SessionConfig
import android.ranging.ble.cs.BleCsRangingParams
import android.ranging.raw.RawInitiatorRangingConfig
import android.ranging.raw.RawRangingDevice
import android.ranging.raw.RawResponderRangingConfig
import android.ranging.uwb.UwbAddress
import android.ranging.uwb.UwbComplexChannel
import android.ranging.uwb.UwbRangingParams
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.uwb.RangingMeasurement
import com.google.uwb.support.fira.FiraOpenSessionParams
import com.kieronquinn.app.utag.BuildConfig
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
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds
import androidx.core.uwb.UwbAddress as JetpackUwbAddress

/**
 *  Ranging handling using Android 16's platform ranging API, without a Google Play Services backend
 */
@RequiresApi(36)
class PlatformRangingRepository(private val context: Context): RangingRepository {

    private val rangingManager = context.getSystemService(RangingManager::class.java)
    private val packageManager = context.packageManager
    private val rangingScope = MainScope()

    // Ranging for UWB, Bluetooth for Channel Sounding. Both bundled into "Nearby Devices" anyway.
    override val permissions = setOf(
        Manifest.permission.RANGING,
        Manifest.permission.BLUETOOTH_CONNECT
    )

    override suspend fun getRangingAvailability(): RangingAvailability {
        val uwbAvailable = packageManager.hasSystemFeature(PackageManager.FEATURE_UWB)
        val soundingAvailable = packageManager.hasSystemFeature(
            PackageManager.FEATURE_BLUETOOTH_LE_CHANNEL_SOUNDING
        )
        return if (uwbAvailable || soundingAvailable) {
            RangingAvailability.Available(
                setOfNotNull(
                    RangingType.UWB.takeIf { uwbAvailable },
                    RangingType.CHANNEL_SOUNDING.takeIf { soundingAvailable }
                )
            )
        } else RangingAvailability.Unavailable
    }

    override suspend fun getRangingState(type: RangingType): RangingState {
        if (getRangingAvailability() is RangingAvailability.Unavailable) {
            return RangingState.Unavailable
        }
        return when (getRangingAvailability(type)) {
            RangingCapabilities.ENABLED -> RangingState.Available(type, false)
            RangingCapabilities.DISABLED_REGULATORY,
            RangingCapabilities.DISABLED_USER,
            RangingCapabilities.DISABLED_USER_RESTRICTIONS -> RangingState.Disabled
            else -> RangingState.Unavailable
        }
    }

    override fun startRanging(
        scope: CoroutineScope,
        tagConnection: RemoteTagConnection,
        config: RangingStartConfig,
        onEnd: () -> Unit
    ): Flow<RangingEvent?> {
        debugLog("startRanging $config")
        return when (config.type) {
            RangingType.UWB -> startUwbRanging(tagConnection, onEnd)
            RangingType.CHANNEL_SOUNDING -> startChannelSoundingRanging(tagConnection, onEnd)
        }
    }

    private fun startUwbRanging(
        tagConnection: RemoteTagConnection,
        onEnd: () -> Unit
    ): Flow<RangingEvent> {
        val config = UwbConfig(randomCodeIndex())
        val localAddress = UwbAddress.createRandomShortAddress()
        val createRangingPreference = {
            config.getParams().toResponderRangingPreference(localAddress)
        }
        val start: suspend (RangingPreference) -> Boolean = {
            val jetpackAddress = JetpackUwbAddress(localAddress.addressBytes)
            tagConnection.startRanging(config, jetpackAddress).also {
                debugLog("startRanging result: $it")
            }
        }
        val finish = suspend {
            tagConnection.stopRanging().also {
                debugLog("Stop ranging result: $it")
            }
        }
        return startRanging(
            createRangingPreference,
            start,
            finish,
            onEnd
        )
    }

    private fun startChannelSoundingRanging(
        tagConnection: RemoteTagConnection,
        onEnd: () -> Unit
    ) = channelFlow {
        debugLog("startChannelSoundingRanging")
        val address = tagConnection.getDeviceAddress()
        val createRangingPreference = {
            address?.toInitiatorRangingPreference()
        }
        startRanging(createRangingPreference) {
            onEnd()
        }.onEach {
            send(it)
        }.launchIn(this)
    }

    private fun startRanging(
        createRangingPreference: () -> RangingPreference?,
        start: suspend (RangingPreference) -> Boolean = { true },
        finish: suspend () -> Boolean = { true },
        onEnd: () -> Unit
    ) = callbackFlow {
        debugLog("Starting Android platform ranging")
        val finished = AtomicBoolean(false)
        var angleUnit = AngleUnit.RADIANS

        fun finish(event: RangingEvent, notifyEnd: Boolean = true) {
            if(!finished.compareAndSet(false, true)) return
            if(notifyEnd) onEnd()
            trySend(event)
            close()
        }

        val preference = createRangingPreference() ?: run {
            debugLog("Failed to create ranging preference")
            finish(RangingEvent.Failed(null))
            return@callbackFlow
        }

        val callback = object: RangingSession.Callback {
            override fun onOpened() {
                debugLog("Platform ranging session opened; requesting tag ranging start")
                launch {
                    val startResult = runCatching {
                        start(preference)
                    }
                    val didStart = startResult.getOrDefault(false)
                    startResult.exceptionOrNull()?.let {
                        debugLog("Tag ranging start threw an exception", it)
                    }
                    debugLog("Tag ranging start acknowledged=$didStart")
                    if(didStart) {
                        trySend(RangingEvent.Started)
                    }else{
                        finish(RangingEvent.Failed(null))
                    }
                }
            }

            override fun onOpenFailed(reason: Int) {
                debugLog("Platform ranging session failed to open: reason=$reason")
                finish(RangingEvent.Failed(reason))
            }

            override fun onStarted(peer: RangingDevice, technology: Int) {
                debugLog("Platform ranging started: technology=$technology")
            }

            override fun onResults(peer: RangingDevice, data: RangingData) {
                val distance = data.distance ?: return
                if(angleUnit == AngleUnit.RADIANS && data.hasAngleOutsideRadianRange()) {
                    angleUnit = AngleUnit.DEGREES
                    debugLog("Raw angle exceeded +/-PI; switching session to degrees mode")
                }
                if(BuildConfig.DEBUG) {
                    Log.d(
                        TAG,
                        "Raw result: distance=${distance.toDebugString("m")}, " +
                                "azimuth=${data.azimuth.toDebugString(angleUnit.label)}, " +
                                "elevation=${data.elevation.toDebugString(angleUnit.label)}, " +
                                "angleUnit=$angleUnit, " +
                                "technology=${data.rangingTechnology}, " +
                                "timestampMs=${data.timestampMillis}"
                    )
                }
                trySend(
                    RangingEvent.Report(
                        data.azimuth?.toJetpackAzimuthAngle(angleUnit),
                        data.elevation?.toJetpackAngle(angleUnit),
                        RangingMeasurement(distance.measurement.toFloat())
                    )
                )
            }

            override fun onStopped(peer: RangingDevice, technology: Int) {
                debugLog("Platform ranging stopped: technology=$technology")
                finish(RangingEvent.Ended)
            }

            override fun onClosed(reason: Int) {
                debugLog("Platform ranging session closed: reason=$reason")
                if(reason == RangingSession.Callback.REASON_LOCAL_REQUEST) {
                    finished.compareAndSet(false, true)
                    close()
                }else{
                    finish(RangingEvent.Ended)
                }
            }
        }

        val cancellationSignal = try {
            val session = rangingManager.createRangingSession(context.mainExecutor, callback)
                ?: error("Unable to create ranging session")
            session.start(preference)
        }catch (e: Exception) {
            debugLog("Failed to create or start platform ranging session", e)
            finish(RangingEvent.Failed(null))
            null
        }

        awaitClose {
            cancellationSignal?.cancel()
        }
    }.onCompletion {
        rangingScope.launch {
            finish()
        }
    }

    private suspend fun getRangingAvailability(type: RangingType): Int? {
        return withTimeoutOrNull(CAPABILITIES_TIMEOUT_MILLIS.milliseconds) {
            suspendCancellableCoroutine { continuation ->
                val completed = AtomicBoolean(false)
                lateinit var callback: RangingManager.RangingCapabilitiesCallback
                callback = RangingManager.RangingCapabilitiesCallback { capabilities ->
                    if(completed.compareAndSet(false, true)) {
                        runCatching {
                            rangingManager.unregisterCapabilitiesCallback(callback)
                        }
                        continuation.resume(
                            capabilities.technologyAvailability[type.managerType]
                        )
                    }
                }
                continuation.invokeOnCancellation {
                    if(completed.compareAndSet(false, true)) {
                        runCatching {
                            rangingManager.unregisterCapabilitiesCallback(callback)
                        }
                    }
                }
                try {
                    rangingManager.registerCapabilitiesCallback(context.mainExecutor, callback)
                }catch (_: Exception) {
                    if(completed.compareAndSet(false, true)) {
                        continuation.resume(null)
                    }
                }
            }
        }
    }

    @SuppressLint("WrongConstant")
    private fun FiraOpenSessionParams.toResponderRangingPreference(
        localAddress: UwbAddress
    ): RangingPreference {
        val peerAddress = UwbAddress.fromBytes(destAddressList.first().address)
        val rangingParams = UwbRangingParams.Builder(
            sessionId,
            UwbRangingParams.CONFIG_UNICAST_DS_TWR,
            localAddress,
            peerAddress
        ).setComplexChannel(
            UwbComplexChannel.Builder()
                .setChannel(channelNumber)
                .setPreambleIndex(preambleCodeIndex)
                .build()
        ).setRangingUpdateRate(
            RawRangingDevice.UPDATE_RATE_NORMAL
        ).setSessionKeyInfo(
            staticStsIV!! + vendorId!!
        ).setSlotDuration(
            UwbRangingParams.DURATION_2_MS
        ).build()
        val rangingDevice = RawRangingDevice.Builder()
            .setRangingDevice(RangingDevice.Builder().build())
            .setUwbRangingParams(rangingParams)
            .build()
        val rangingConfig = RawResponderRangingConfig.Builder()
            .setRawRangingDevice(rangingDevice)
            .build()
        return getRangingPreference(RangingPreference.DEVICE_ROLE_RESPONDER, rangingConfig)
    }

    private fun String.toInitiatorRangingPreference(): RangingPreference {
        val csRangingParams = BleCsRangingParams.Builder(this).build()
        val rangingDevice = RawRangingDevice.Builder()
            .setRangingDevice(RangingDevice.Builder().build())
            .setCsRangingParams(csRangingParams)
            .build()
        val rangingConfig = RawInitiatorRangingConfig.Builder()
            .addRawRangingDevices(listOf(rangingDevice))
            .build()
        return getRangingPreference(RangingPreference.DEVICE_ROLE_INITIATOR, rangingConfig)
    }

    private fun getRangingPreference(
        role: Int,
        config: RangingConfig
    ): RangingPreference {
        val sessionConfig = SessionConfig.Builder()
            .setAngleOfArrivalNeeded(true)
            .setSensorFusionParams(SensorFusionParams.Builder()
                .setSensorFusionEnabled(true)
                .build())
            .setDataNotificationConfig(
                DataNotificationConfig.Builder()
                    .setNotificationConfigType(
                        DataNotificationConfig.NOTIFICATION_CONFIG_ENABLE
                    )
                    .build()
            ).build()
        return RangingPreference.Builder(role, config).setSessionConfig(sessionConfig).build()
    }

    private fun RangingData.hasAngleOutsideRadianRange(): Boolean {
        return listOfNotNull(azimuth, elevation).any {
            abs(it.measurement) > Math.PI
        }
    }

    private fun android.ranging.RangingMeasurement.toJetpackAngle(
        angleUnit: AngleUnit
    ): RangingMeasurement {
        val radians = when(angleUnit) {
            AngleUnit.RADIANS -> measurement
            AngleUnit.DEGREES -> Math.toRadians(measurement)
        }
        return RangingMeasurement(radians.toFloat())
    }

    private fun android.ranging.RangingMeasurement.toJetpackAzimuthAngle(
        angleUnit: AngleUnit
    ): RangingMeasurement {
        val radians = when(angleUnit) {
            AngleUnit.RADIANS -> measurement
            AngleUnit.DEGREES -> Math.toRadians(measurement)
        }
        // Sensor fusion in Android platform ranging outputs azimuth inverted relative to device coordinate system (positive = left)
        // Negating it converts it back to standard UI orientation (positive = right)
        return RangingMeasurement(-radians.toFloat())
    }

    private fun android.ranging.RangingMeasurement?.toDebugString(unit: String): String {
        return this?.let {
            "${it.measurement}$unit (confidence=${it.confidence})"
        } ?: "null"
    }

    private fun debugLog(message: String, throwable: Throwable? = null) {
        if(!BuildConfig.DEBUG) return
        if(throwable != null) {
            Log.e(TAG, message, throwable)
        }else{
            Log.d(TAG, message)
        }
    }

    private val RangingType.managerType: Int
        get() = when (this) {
            RangingType.UWB -> RangingManager.UWB
            RangingType.CHANNEL_SOUNDING -> RangingManager.BLE_CS
        }

    companion object {
        private const val TAG = "uTagRanging"
        private const val CAPABILITIES_TIMEOUT_MILLIS = 2_000L
    }

    private enum class AngleUnit(val label: String) {
        RADIANS("rad"),
        DEGREES("deg")
    }

}
