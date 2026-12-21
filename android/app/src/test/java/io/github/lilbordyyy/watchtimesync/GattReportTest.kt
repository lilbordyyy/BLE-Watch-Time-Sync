package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.BATTERY_LEVEL_CHAR_UUID
import io.github.lilbordyyy.watchtimesync.ble.BATTERY_SERVICE_UUID
import io.github.lilbordyyy.watchtimesync.ble.CTS_SERVICE_UUID
import io.github.lilbordyyy.watchtimesync.ble.GattCharacteristicInfo
import io.github.lilbordyyy.watchtimesync.ble.GattInspectionReport
import io.github.lilbordyyy.watchtimesync.ble.GattServiceInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class GattReportTest {
    @Test
    fun reportRedactsAddressAndFlagsStandardServices() {
        val fakeMac = "AA:BB:CC:DD:EE:FF"
        val report = GattInspectionReport(
            deviceName = "Test Watch",
            deviceAddress = fakeMac,
            batteryPercent = 82,
            services = listOf(
                GattServiceInfo(
                    uuid = CTS_SERVICE_UUID,
                    characteristics = listOf(
                        GattCharacteristicInfo(
                            uuid = UUID.fromString("00002a2b-0000-1000-8000-00805f9b34fb"),
                            properties = listOf("read", "write"),
                            descriptors = emptyList(),
                        ),
                    ),
                ),
                GattServiceInfo(
                    uuid = BATTERY_SERVICE_UUID,
                    characteristics = listOf(
                        GattCharacteristicInfo(
                            uuid = BATTERY_LEVEL_CHAR_UUID,
                            properties = listOf("read", "notify"),
                            descriptors = listOf(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")),
                        ),
                    ),
                ),
            ),
        )

        val text = report.toShareableText(includeAddress = false)
        assertFalse(text.contains(fakeMac))
        assertTrue(text.contains("Address: REDACTED"))
        assertTrue(text.contains("CTS (0x1805): YES"))
        assertTrue(text.contains("Battery (0x180F): YES"))
        assertTrue(text.contains("Battery Level: 82%"))
    }
}
