package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.BATTERY_LEVEL_CHAR_UUID
import io.github.lilbordyyy.watchtimesync.ble.BATTERY_SERVICE_UUID
import io.github.lilbordyyy.watchtimesync.ble.CTS_SERVICE_UUID
import io.github.lilbordyyy.watchtimesync.ble.GattCharacteristicInfo
import io.github.lilbordyyy.watchtimesync.ble.GattInspectionReport
import io.github.lilbordyyy.watchtimesync.ble.GattServiceInfo
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import io.github.lilbordyyy.watchtimesync.driver.KospetT2Driver
import io.github.lilbordyyy.watchtimesync.driver.SmFitDom3Driver
import io.github.lilbordyyy.watchtimesync.driver.StandardCtsDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

class InspectionDriverMatchTest {
    private val fakeAddress = "AA:BB:CC:DD:EE:FF"

    @Test
    fun matchesWritableCtsCharacteristicWithWriteOrWriteNoResp() {
        val writeReport = GattInspectionReport(
            deviceName = "Generic Watch",
            deviceAddress = fakeAddress,
            batteryPercent = 90,
            services = listOf(
                GattServiceInfo(
                    uuid = CTS_SERVICE_UUID,
                    characteristics = listOf(
                        GattCharacteristicInfo(
                            uuid = StandardCtsDriver.CHAR_UUID,
                            properties = listOf("read", "write"),
                            descriptors = emptyList(),
                        ),
                    ),
                ),
            ),
        )
        assertEquals("cts", DriverRegistry.matchFromInspection(writeReport)?.id)

        val writeNoRespReport = GattInspectionReport(
            deviceName = "(unnamed)",
            deviceAddress = fakeAddress,
            batteryPercent = null,
            services = listOf(
                GattServiceInfo(
                    uuid = CTS_SERVICE_UUID,
                    characteristics = listOf(
                        GattCharacteristicInfo(
                            uuid = StandardCtsDriver.CHAR_UUID,
                            properties = listOf("read", "write-no-resp"),
                            descriptors = emptyList(),
                        ),
                    ),
                ),
            ),
        )
        assertEquals("cts", DriverRegistry.matchFromInspection(writeNoRespReport)?.id)
    }

    @Test
    fun rejectsReadOnlyCtsAndUnrelatedCtsCharacteristics() {
        val readOnlyCts = GattInspectionReport(
            deviceName = "Read-Only CTS Watch",
            deviceAddress = fakeAddress,
            batteryPercent = null,
            services = listOf(
                GattServiceInfo(
                    uuid = CTS_SERVICE_UUID,
                    characteristics = listOf(
                        GattCharacteristicInfo(
                            uuid = StandardCtsDriver.CHAR_UUID,
                            properties = listOf("read", "notify"),
                            descriptors = emptyList(),
                        ),
                    ),
                ),
            ),
        )
        assertNull(DriverRegistry.matchFromInspection(readOnlyCts))

        val missingCurrentTimeChar = GattInspectionReport(
            deviceName = "Partial CTS Watch",
            deviceAddress = fakeAddress,
            batteryPercent = null,
            services = listOf(
                GattServiceInfo(
                    uuid = CTS_SERVICE_UUID,
                    characteristics = listOf(
                        GattCharacteristicInfo(
                            uuid = UUID.fromString("00002a0f-0000-1000-8000-00805f9b34fb"),
                            properties = listOf("read", "write"),
                            descriptors = emptyList(),
                        ),
                    ),
                ),
            ),
        )
        assertNull(DriverRegistry.matchFromInspection(missingCurrentTimeChar))
    }

    @Test
    fun matchesVendorDriversFromResolvedGattDeviceNames() {
        val tankReport = GattInspectionReport(
            deviceName = "TANK T2",
            deviceAddress = fakeAddress,
            batteryPercent = 75,
            services = emptyList(),
        )
        assertEquals("kospet_tank_t2", DriverRegistry.matchFromInspection(tankReport)?.id)

        val dom3Report = GattInspectionReport(
            deviceName = "Swiss DOM 3",
            deviceAddress = fakeAddress,
            batteryPercent = 80,
            services = listOf(
                GattServiceInfo(
                    uuid = SmFitDom3Driver.NUS_SERVICE_UUID,
                    characteristics = listOf(
                        GattCharacteristicInfo(
                            uuid = SmFitDom3Driver.NUS_WRITE_CHAR_UUID,
                            properties = listOf("write"),
                            descriptors = emptyList(),
                        ),
                    ),
                ),
            ),
        )
        assertEquals("sm_fit_dom3", DriverRegistry.matchFromInspection(dom3Report)?.id)
    }

    @Test
    fun rejectsGenericNordicUartAndVendorUuidsWithoutMatchingName() {
        val genericUartReport = GattInspectionReport(
            deviceName = "Generic BLE UART Sensor",
            deviceAddress = fakeAddress,
            batteryPercent = 100,
            services = listOf(
                GattServiceInfo(
                    uuid = SmFitDom3Driver.NUS_SERVICE_UUID,
                    characteristics = listOf(
                        GattCharacteristicInfo(
                            uuid = SmFitDom3Driver.NUS_WRITE_CHAR_UUID,
                            properties = listOf("write", "write-no-resp"),
                            descriptors = emptyList(),
                        ),
                    ),
                ),
                GattServiceInfo(
                    uuid = BATTERY_SERVICE_UUID,
                    characteristics = listOf(
                        GattCharacteristicInfo(
                            uuid = BATTERY_LEVEL_CHAR_UUID,
                            properties = listOf("read"),
                            descriptors = emptyList(),
                        ),
                    ),
                ),
            ),
        )
        assertNull(DriverRegistry.matchFromInspection(genericUartReport))

        val unnamedKospetUuidReport = GattInspectionReport(
            deviceName = "(unnamed)",
            deviceAddress = fakeAddress,
            batteryPercent = null,
            services = listOf(
                GattServiceInfo(
                    uuid = KospetT2Driver.ADVERTISED_SERVICE_UUID,
                    characteristics = emptyList(),
                ),
                GattServiceInfo(
                    uuid = KospetT2Driver.TIME_SERVICE_UUID,
                    characteristics = listOf(
                        GattCharacteristicInfo(
                            uuid = KospetT2Driver.TIME_WRITE_CHAR_UUID,
                            properties = listOf("write"),
                            descriptors = emptyList(),
                        ),
                    ),
                ),
            ),
        )
        assertNull(DriverRegistry.matchFromInspection(unnamedKospetUuidReport))
    }

    @Test
    fun resolveSavedWatchUpdatesMissingDriverAndPlaceholderNameWithoutOverwritingExisting() {
        val unnamedUnmatched = SavedWatch(
            address = fakeAddress,
            name = "(unnamed)",
            driverId = null,
            lastSyncedIso = null,
        )
        val tankReport = GattInspectionReport(
            deviceName = "TANK T2",
            deviceAddress = fakeAddress,
            batteryPercent = 85,
            services = emptyList(),
        )
        val resolvedTank = DriverRegistry.resolveSavedWatchFromInspection(unnamedUnmatched, tankReport)
        assertEquals(
            SavedWatch(
                address = fakeAddress,
                name = "TANK T2",
                driverId = "kospet_tank_t2",
                lastSyncedIso = null,
            ),
            resolvedTank,
        )

        val namedUnmatched = SavedWatch(
            address = fakeAddress,
            name = "My CTS Watch",
            driverId = null,
        )
        val writableCtsReport = GattInspectionReport(
            deviceName = "Other Name",
            deviceAddress = fakeAddress,
            batteryPercent = null,
            services = listOf(
                GattServiceInfo(
                    uuid = CTS_SERVICE_UUID,
                    characteristics = listOf(
                        GattCharacteristicInfo(
                            uuid = StandardCtsDriver.CHAR_UUID,
                            properties = listOf("read", "write"),
                            descriptors = emptyList(),
                        ),
                    ),
                ),
            ),
        )
        val resolvedCts = DriverRegistry.resolveSavedWatchFromInspection(namedUnmatched, writableCtsReport)
        assertEquals(
            SavedWatch(
                address = fakeAddress,
                name = "My CTS Watch",
                driverId = "cts",
            ),
            resolvedCts,
        )

        // Already-matched watch with real name should not be overwritten or persisted again.
        val alreadyMatched = SavedWatch(
            address = fakeAddress,
            name = "My Tank",
            driverId = "kospet_tank_t2",
        )
        assertNull(DriverRegistry.resolveSavedWatchFromInspection(alreadyMatched, writableCtsReport))

        // Read-only CTS on unnamed watch with resolved name updates only the name, keeping driverId null.
        val readOnlyNamedReport = GattInspectionReport(
            deviceName = "Sensor Band",
            deviceAddress = fakeAddress,
            batteryPercent = null,
            services = listOf(
                GattServiceInfo(
                    uuid = CTS_SERVICE_UUID,
                    characteristics = listOf(
                        GattCharacteristicInfo(
                            uuid = StandardCtsDriver.CHAR_UUID,
                            properties = listOf("read"),
                            descriptors = emptyList(),
                        ),
                    ),
                ),
            ),
        )
        val updatedNameOnly = DriverRegistry.resolveSavedWatchFromInspection(
            unnamedUnmatched,
            readOnlyNamedReport,
        )
        assertEquals(
            SavedWatch(
                address = fakeAddress,
                name = "Sensor Band",
                driverId = null,
            ),
            updatedNameOnly,
        )
    }
}
