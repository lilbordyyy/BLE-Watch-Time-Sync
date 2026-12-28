package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.BleManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleScanLocationGuardTest {
    @Test
    fun requiresLocationForScanMatchesApiLevel() {
        assertTrue(BleManager.requiresLocationForScan(29))
        assertTrue(BleManager.requiresLocationForScan(30))
        assertFalse(BleManager.requiresLocationForScan(31))
        assertFalse(BleManager.requiresLocationForScan(35))
    }
}
