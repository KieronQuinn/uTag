package com.kieronquinn.app.utag.repositories

import android.content.Context
import androidx.annotation.RequiresApi
import com.kieronquinn.app.utag.components.bluetooth.RemoteTagConnection
import com.kieronquinn.app.utag.model.RangingType
import com.kieronquinn.app.utag.repositories.RangingRepository.RangingAvailability
import com.kieronquinn.app.utag.repositories.RangingRepository.RangingStartConfig
import com.kieronquinn.app.utag.repositories.RangingRepository.RangingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 *  Wraps [PlatformRangingRepository] and [JetpackUwbRangingRepository], directing UWB calls to
 *  Jetpack where available for the angle support, otherwise directs to platform
 */
@RequiresApi(36)
class PlatformCompatRangingRepository(context: Context): RangingRepository {

    private val jetpack = JetpackUwbRangingRepository(context)
    private val platform = PlatformRangingRepository(context)

    override val permissions: Set<String>
        get() = jetpack.permissions + platform.permissions

    /**
     *  If UWB is available in the platform, we will always be able to send it to there rather than
     *  Jetpack, so we can safely not check Jetpack here
     */
    override suspend fun getRangingAvailability(): RangingAvailability {
        return platform.getRangingAvailability()
    }

    override suspend fun getRangingState(type: RangingType): RangingState {
        return when (type) {
            RangingType.UWB -> {
                // Try Jetpack first
                val jetpack = jetpack.getRangingState(type)
                if (jetpack !is RangingState.Unavailable) {
                    return jetpack
                }
                // Otherwise use the platform APIs
                platform.getRangingState(type)
            }
            else -> platform.getRangingState(type)
        }
    }

    override fun startRanging(
        scope: CoroutineScope,
        tagConnection: RemoteTagConnection,
        config: RangingStartConfig,
        onEnd: () -> Unit
    ): Flow<RangingRepository.RangingEvent?> {
        return if (config.jetpack) {
            jetpack.startRanging(scope, tagConnection, config, onEnd)
        } else {
            platform.startRanging(scope, tagConnection, config, onEnd)
        }
    }

}