package io.github.lilbordyyy.watchtimesync

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceManager.Callback
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch

@RequiresApi(Build.VERSION_CODES.S)
object CompanionDeviceHelper {
    fun isSupported(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun associate(
        activity: Activity,
        watch: SavedWatch,
        onChooserIntent: (IntentSender) -> Unit,
        onAssociationFailure: (String) -> Unit,
        onAssociationCreated: (AssociationInfo) -> Unit = {},
    ) {
        val manager = activity.getSystemService(CompanionDeviceManager::class.java)
        if (manager == null) {
            onAssociationFailure("Companion Device Manager is unavailable on this device")
            return
        }
        val normalizedAddress = watch.address.uppercase()
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(ScanFilter.Builder().setDeviceAddress(normalizedAddress).build())
            .build()
        val request = AssociationRequest.Builder()
            .addDeviceFilter(filter)
            .setSingleDevice(true)
            .build()
        val callback = object : Callback() {
            @Deprecated("Used on API < 33")
            override fun onDeviceFound(chooserLauncher: IntentSender) {
                onChooserIntent(chooserLauncher)
            }

            @RequiresApi(Build.VERSION_CODES.TIRAMISU)
            override fun onAssociationPending(intentSender: IntentSender) {
                onChooserIntent(intentSender)
            }

            @RequiresApi(Build.VERSION_CODES.TIRAMISU)
            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                onAssociationCreated(associationInfo)
            }

            override fun onFailure(error: CharSequence?) {
                onAssociationFailure(error?.toString() ?: "Could not associate this watch")
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.associate(request, activity.mainExecutor, callback)
        } else {
            manager.associate(request, callback, null)
        }
    }

    @SuppressLint("MissingPermission")
    fun startObserving(context: Context, address: String) {
        val manager = context.getSystemService(CompanionDeviceManager::class.java)
            ?: throw IllegalStateException("Companion Device Manager is unavailable on this device")
        manager.startObservingDevicePresence(address.uppercase())
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun stopObserving(context: Context, address: String) {
        val manager = context.getSystemService(CompanionDeviceManager::class.java) ?: return
        val normalized = address.uppercase()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val matches = manager.myAssociations
                .filter { association -> association.matchesAddress(normalized) }
            if (matches.isNotEmpty()) {
                try {
                    manager.stopObservingDevicePresence(normalized)
                } finally {
                    matches.forEach { association -> manager.disassociate(association.id) }
                }
            }
        } else {
            val isAssociated = manager.associations.any { it.equals(normalized, ignoreCase = true) }
            if (isAssociated) {
                try {
                    manager.stopObservingDevicePresence(normalized)
                } finally {
                    manager.disassociate(normalized)
                }
            }
        }
    }

    private fun AssociationInfo.matchesAddress(address: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        return deviceMacAddress?.toString()?.equals(address, ignoreCase = true) == true
    }
}
