package com.kieronquinn.app.utag.utils.extensions

import android.bluetooth.BluetoothManager
import android.companion.CompanionDeviceManager
import android.content.Context
import android.os.Build

@Suppress("DEPRECATION")
fun Context.isCompanionAssociated(address: String): Boolean {
    val companionManager = getSystemService(CompanionDeviceManager::class.java)
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        companionManager.myAssociations.any {
            it.deviceMacAddress?.toString()?.equals(address, true) == true
        }
    } else {
        companionManager.associations.any { it.equals(address, true) }
    }
}

fun Context.updateBluetoothDeviceName(address: String, name: String) {
    val bluetoothManager = getSystemService(BluetoothManager::class.java)
    val device = bluetoothManager.adapter.getRemoteDevice(address) ?: return
    device.setAlias(name)
}