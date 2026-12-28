"""Bluetooth SIG Current Time Service (CTS, 0x1805) driver."""

from __future__ import annotations

import struct
from datetime import datetime
from typing import TYPE_CHECKING

from ble_watch_timesync.driver import WatchDriver, require_aware_datetime

if TYPE_CHECKING:
    from bleak import BleakClient

_ADJUST_REASON_MANUAL = 0x01


class StandardCtsDriver(WatchDriver):
    """Driver for devices implementing Standard BLE Current Time Service."""

    id = "cts"
    display_name = "Standard BLE Current Time Service"
    confidence = "public spec"
    SERVICE_UUID = "00001805-0000-1000-8000-00805f9b34fb"
    CHAR_UUID = "00002a2b-0000-1000-8000-00805f9b34fb"
    service_uuids = (SERVICE_UUID,)

    def encode_time_payload(self, dt: datetime) -> bytes:
        """Encode a timezone-aware datetime into the 10-byte Bluetooth SIG CTS format."""
        require_aware_datetime(dt)
        fractions_256 = min(255, max(0, (dt.microsecond * 256) // 1_000_000))
        return struct.pack(
            "<HBBBBBBBB",
            dt.year,
            dt.month,
            dt.day,
            dt.hour,
            dt.minute,
            dt.second,
            dt.isoweekday(),
            fractions_256,
            _ADJUST_REASON_MANUAL,
        )

    async def sync(self, client: BleakClient, dt: datetime) -> bytes:
        """Write the encoded CTS payload to characteristic 0x2A2B with response."""
        payload = self.encode_time_payload(dt)
        await client.write_gatt_char(self.CHAR_UUID, payload, response=True)
        return payload
