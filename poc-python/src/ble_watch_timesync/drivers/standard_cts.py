"""Bluetooth SIG Current Time Service (CTS, 0x1805) driver."""

from __future__ import annotations

import struct
from collections.abc import Callable
from datetime import datetime
from typing import TYPE_CHECKING

from ble_watch_timesync.driver import WatchDriver, require_aware_datetime

if TYPE_CHECKING:
    from bleak import BleakClient

_ADJUST_REASON_MANUAL = 0x01
_UNKNOWN_OFFSET = 0x80
_UNKNOWN_DST = 0xFF


class StandardCtsDriver(WatchDriver):
    """Driver for devices implementing Standard BLE Current Time Service."""

    id = "cts"
    display_name = "Standard BLE Current Time Service"
    confidence = "public spec"
    SERVICE_UUID = "00001805-0000-1000-8000-00805f9b34fb"
    CHAR_UUID = "00002a2b-0000-1000-8000-00805f9b34fb"
    LOCAL_TIME_INFO_CHAR_UUID = "00002a0f-0000-1000-8000-00805f9b34fb"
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

    @staticmethod
    def decode_time_payload(payload: bytes) -> datetime:
        """Decode a 10-byte CTS Current Time value into its timezone-naive wall time."""
        if len(payload) != 10:
            raise ValueError(f"CTS Current Time payload must be 10 bytes, got {len(payload)}")
        year, month, day, hour, minute, second, _weekday, fraction, _reason = struct.unpack(
            "<HBBBBBBBB", payload
        )
        microsecond = (fraction * 1_000_000) // 256
        return datetime(year, month, day, hour, minute, second, microsecond)

    @classmethod
    def calculate_drift_seconds(cls, payload: bytes, now: datetime) -> float:
        """Return watch wall time minus local wall time; positive means the watch is fast."""
        require_aware_datetime(now)
        watch_time = cls.decode_time_payload(payload)
        local_now = now.replace(tzinfo=None)
        return (watch_time - local_now).total_seconds()

    @staticmethod
    def encode_local_time_info(dt: datetime) -> bytes:
        """Encode CTS Local Time Information without counting daylight saving twice."""
        require_aware_datetime(dt)
        total_offset = dt.utcoffset()
        dst_offset = dt.dst()
        if total_offset is None:
            return bytes((_UNKNOWN_OFFSET, _UNKNOWN_DST))
        dst_seconds = int(dst_offset.total_seconds()) if dst_offset else 0
        standard_seconds = int(total_offset.total_seconds()) - dst_seconds
        if standard_seconds % 900:
            return bytes((_UNKNOWN_OFFSET, _UNKNOWN_DST))
        quarters = standard_seconds // 900
        if not (-48 <= quarters <= 56):
            return bytes((_UNKNOWN_OFFSET, _UNKNOWN_DST))
        dst_values = {0: 0, 1800: 2, 3600: 4, 7200: 8}
        daylight = dst_values.get(dst_seconds, _UNKNOWN_DST)
        return bytes((quarters & 0xFF, daylight))

    async def sync(
        self,
        client: BleakClient,
        dt: datetime,
        *,
        align_second: bool = True,
        now_provider: Callable[[], datetime] | None = None,
        local_info_now_provider: Callable[[], datetime] | None = None,
    ) -> bytes:
        """Read the watch clock when possible, then write current/local time if supported."""
        del align_second
        self.last_drift_seconds = None
        self.last_synced_at = None
        services = getattr(client, "services", None)
        current_char = self._find_characteristic(services, self.CHAR_UUID)
        local_info_char = self._find_characteristic(services, self.LOCAL_TIME_INFO_CHAR_UUID)
        if current_char is not None and "read" in current_char.properties:
            try:
                readback = await client.read_gatt_char(self.CHAR_UUID)
                read_at = now_provider() if now_provider is not None else dt
                self.last_drift_seconds = self.calculate_drift_seconds(bytes(readback), read_at)
            except Exception:
                self.last_drift_seconds = None
        dt = now_provider() if now_provider is not None else dt
        payload = self.encode_time_payload(dt)
        current_properties = current_char.properties if current_char is not None else {"write"}
        can_write_current = (
            "write" in current_properties or "write-without-response" in current_properties
        )
        if not can_write_current:
            raise RuntimeError("CTS Current Time characteristic is not writable.")
        await client.write_gatt_char(
            self.CHAR_UUID,
            payload,
            response="write" in current_properties,
        )
        self.last_synced_at = dt
        if local_info_char is not None and (
            "write" in local_info_char.properties
            or "write-without-response" in local_info_char.properties
        ):
            local_info_dt = local_info_now_provider() if local_info_now_provider is not None else dt
            try:
                await client.write_gatt_char(
                    self.LOCAL_TIME_INFO_CHAR_UUID,
                    self.encode_local_time_info(local_info_dt),
                    response="write" in local_info_char.properties,
                )
            except Exception:
                pass
        return payload

    @classmethod
    def _find_characteristic(cls, services: object, uuid: str) -> object | None:
        if services is None:
            return None
        fallback: object | None = None
        for service in services:
            service_uuid = getattr(service, "uuid", None)
            if service_uuid is not None and str(service_uuid).lower() != cls.SERVICE_UUID:
                continue
            for characteristic in service.characteristics:
                if characteristic.uuid.lower() == uuid:
                    if service_uuid is not None:
                        return characteristic
                    if fallback is None:
                        fallback = characteristic
        return fallback

    last_drift_seconds: float | None = None
    last_synced_at: datetime | None = None
