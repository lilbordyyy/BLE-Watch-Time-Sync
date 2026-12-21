"""Clean-room Swiss Military DOM 3 (SM Fit Pro / SMA BLE v3) time-sync driver."""

from __future__ import annotations

import struct
from collections.abc import Sequence
from datetime import datetime

from bleak import BleakClient

from ble_watch_timesync.driver import WatchDriver, require_aware_datetime

_MAGIC = 0xAB
_HEADER_VERSION = 0x01
_CMD_SET = 0x02
_KEY_TIME = 0x01
_KEY_TIME_ZONE = 0x02
_FLAG_UPDATE = 0x00

_CMD_SESSION = 0x03
_KEY_IDENTITY = 0x01
_KEY_SESSION = 0x02
_FLAG_CREATE = 0x20


def crc16_arc(data: bytes) -> int:
    """Compute CRC-16/ARC (IBM): reflected poly 0xA001, init 0x0000, no final XOR."""
    crc = 0x0000
    for byte in data:
        crc ^= byte
        for _ in range(8):
            if crc & 0x0001:
                crc = (crc >> 1) ^ 0xA001
            else:
                crc >>= 1
    return crc & 0xFFFF


def _build_frame(cmd: int, key: int, flag: int, data: bytes) -> bytes:
    body = bytes([cmd, key, flag]) + data
    crc = crc16_arc(body)
    header = struct.pack(">BBHH", _MAGIC, _HEADER_VERSION, len(body), crc)
    return header + body


class SmFitDom3Driver(WatchDriver):
    """Driver for Swiss Military DOM 3 (SMA BLE v3; confidence: verified 2026-12-21)."""

    id = "sm_fit_dom3"
    display_name = "Swiss Military DOM 3 (SM Fit Pro)"
    confidence = "verified"
    NUS_SERVICE_UUID = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
    NUS_WRITE_CHAR_UUID = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
    NUS_NOTIFY_CHAR_UUID = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"
    service_uuids = ()

    def matches_device(self, name: str | None, service_uuids: Sequence[str]) -> bool:
        """Match ONLY on device name to avoid false matches on generic Nordic UART."""
        del service_uuids
        upper_name = (name or "").upper()
        return any(token in upper_name for token in ("DOM 3", "DOM3", "SMDOM3"))

    def encode_identity(self, random_id: int) -> bytes:
        """Encode the 13-byte SMA BLE v3 IDENTITY (first-bind) frame."""
        return _build_frame(
            _CMD_SESSION, _KEY_IDENTITY, _FLAG_CREATE, struct.pack(">I", random_id & 0xFFFFFFFF)
        )

    def encode_session(self, session_id: int) -> bytes:
        """Encode the 13-byte SMA BLE v3 SESSION (login) frame."""
        return _build_frame(
            _CMD_SESSION, _KEY_SESSION, _FLAG_CREATE, struct.pack(">I", session_id & 0xFFFFFFFF)
        )

    def encode_timezone_payload(self, dt: datetime) -> bytes:
        """Encode the 10-byte SMA BLE v3 TIME_ZONE frame (offset in 15-min units)."""
        require_aware_datetime(dt)
        offset = dt.utcoffset()
        total_seconds = int(offset.total_seconds()) if offset is not None else 0
        quarter_hours = max(-128, min(127, total_seconds // 900))
        return _build_frame(_CMD_SET, _KEY_TIME_ZONE, _FLAG_UPDATE, struct.pack("b", quarter_hours))

    def encode_time_payload(self, dt: datetime) -> bytes:
        """Encode the 15-byte SMA BLE v3 TIME frame."""
        require_aware_datetime(dt)
        if not (2000 <= dt.year <= 2255):
            raise ValueError(f"Year must be in 2000..2255, got {dt.year}")
        data = struct.pack(
            "BBBBBB",
            dt.year - 2000,
            dt.month,
            dt.day,
            dt.hour,
            dt.minute,
            dt.second,
        )
        return _build_frame(_CMD_SET, _KEY_TIME, _FLAG_UPDATE, data)

    def build_sync_packets(self, dt: datetime) -> list[bytes]:
        """Return the ordered two-packet sequence: [TIME_ZONE, TIME]."""
        return [self.encode_timezone_payload(dt), self.encode_time_payload(dt)]

    async def sync(self, client: BleakClient, dt: datetime) -> bytes:
        """Enable notifications on NUS TX, then write TIME_ZONE and TIME with response."""
        tz_frame, time_frame = self.build_sync_packets(dt)

        def _ignore_notify(_handle: object, _data: bytearray) -> None:
            return None

        await client.start_notify(self.NUS_NOTIFY_CHAR_UUID, _ignore_notify)
        try:
            await client.write_gatt_char(self.NUS_WRITE_CHAR_UUID, tz_frame, response=True)
            await client.write_gatt_char(self.NUS_WRITE_CHAR_UUID, time_frame, response=True)
        finally:
            try:
                await client.stop_notify(self.NUS_NOTIFY_CHAR_UUID)
            except Exception:
                pass
        return time_frame
