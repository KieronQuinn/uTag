package com.kieronquinn.app.utag.repositories

import com.kieronquinn.app.utag.components.bluetooth.RemoteTagConnection
import com.kieronquinn.app.utag.model.RangingType
import com.kieronquinn.app.utag.repositories.RangingRepository.RangingAvailability
import com.kieronquinn.app.utag.repositories.RangingRepository.RangingEvent
import com.kieronquinn.app.utag.repositories.RangingRepository.RangingStartConfig
import com.kieronquinn.app.utag.repositories.RangingRepository.RangingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 *  No-op handling for UWB, for when unsupported by a device.
 */
class NoOpRangingRepository: RangingRepository {

    override val permissions = emptySet<String>()

    override suspend fun getRangingState(type: RangingType): RangingState {
        return RangingState.Unavailable
    }

    override suspend fun getRangingAvailability(): RangingAvailability {
        return RangingAvailability.Unavailable
    }

    override fun startRanging(
        scope: CoroutineScope,
        tagConnection: RemoteTagConnection,
        config: RangingStartConfig,
        onEnd: () -> Unit
    ): Flow<RangingEvent?> {
        return flowOf(RangingEvent.Failed(null))
    }

}