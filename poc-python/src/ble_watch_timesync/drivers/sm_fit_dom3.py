"""Clean-room Swiss Military DOM 3 (SM Fit Pro / SMA BLE v3) time-sync driver."""

from __future__ import annotations

import struct
import time
from collections.abc import Awaitable, Callable, Sequence
from dataclasses import dataclass
from datetime import datetime
from typing import TYPE_CHECKING

from ble_watch_timesync.driver import WatchDriver, require_aware_datetime

if TYPE_CHECKING:
    import asyncio

    from bleak import BleakClient

_MAGIC = 0xAB
_HEADER_VERSION = 0x01
_HEADER_FLAG_REPLY = 0x10
_HEADER_FLAG_NACK = 0x20

_CMD_SET = 0x02
_KEY_TIME = 0x01
_KEY_TIME_ZONE = 0x02
_FLAG_UPDATE = 0x00

_CMD_SESSION = 0x03
_KEY_IDENTITY = 0x01
_KEY_SESSION = 0x02
_FLAG_CREATE = 0x20


def _make_crc16_arc_table() -> tuple[int, ...]:
    table = []
    for byte in range(256):
        crc = byte
        for _ in range(8):
            crc = ((crc >> 1) ^ 0xA001) if (crc & 1) else (crc >> 1)
        table.append(crc)
    return tuple(table)


_CRC16_ARC_TABLE: tuple[int, ...] = _make_crc16_arc_table()


def crc16_arc(data: bytes | bytearray | memoryview) -> int:
    """Compute CRC-16/ARC (IBM): reflected poly 0xA001, init 0x0000, no final XOR."""
    table = _CRC16_ARC_TABLE
    crc = 0x0000
    for byte in data:
        crc = (crc >> 8) ^ table[(crc ^ byte) & 0xFF]
    return crc & 0xFFFF


def _build_frame(cmd: int, key: int, flag: int, data: bytes) -> bytes:
    body = bytes([cmd, key, flag]) + data
    crc = crc16_arc(body)
    header = struct.pack(">BBHH", _MAGIC, _HEADER_VERSION, len(body), crc)
    return header + body


@dataclass(frozen=True)
class SmaFrame:
    """Parsed SMA BLE v3 notification frame."""

    header_flags: int
    cmd: int
    key: int
    flag: int
    payload: bytes
    is_nack: bool
    is_reply: bool

    def matches_reply(self, expected_cmd: int, expected_key: int) -> bool:
        """Return True if this frame is a reply matching (expected_cmd, expected_key)."""
        return self.is_reply and (
            (self.cmd == -1 and self.key == -1)
            or (self.cmd == expected_cmd and self.key == expected_key)
        )


def parse_notification_frame(data: bytes) -> SmaFrame | None:
    """Parse a 6-byte header-only ACK/NACK or full SMA BLE v3 notification frame."""
    if len(data) < 6 or data[0] != _MAGIC:
        return None
    header_flags = data[1]
    is_reply = (header_flags & _HEADER_FLAG_REPLY) != 0
    is_nack = (header_flags & _HEADER_FLAG_NACK) != 0
    body_len = struct.unpack_from(">H", data, 2)[0]

    if body_len == 0:
        return SmaFrame(
            header_flags=header_flags,
            cmd=-1,
            key=-1,
            flag=-1,
            payload=b"",
            is_nack=is_nack,
            is_reply=is_reply,
        )

    if body_len < 3 or len(data) < 6 + body_len:
        return None

    cmd, key, flag = data[6], data[7], data[8]
    data_len = max(0, body_len - 3)
    payload = bytes(data[9 : 9 + data_len])
    return SmaFrame(
        header_flags=header_flags,
        cmd=cmd,
        key=key,
        flag=flag,
        payload=payload,
        is_nack=is_nack,
        is_reply=is_reply,
    )


def extract_session_id(reply: SmaFrame | None, fallback_id: int) -> int:
    """Extract 4-byte BE session mId from an IDENTITY reply, falling back to fallback_id."""
    if reply is None or reply.is_nack or len(reply.payload) < 4:
        return fallback_id
    extracted = struct.unpack_from(">I", reply.payload, 0)[0]
    return extracted if extracted != 0 else fallback_id


class SmFitDom3Driver(WatchDriver):
    """Driver for Swiss Military DOM 3 (SMA BLE v3; confidence: verified 2026-12-21)."""

    id = "sm_fit_dom3"
    display_name = "Swiss Military DOM 3 (SM Fit Pro)"
    confidence = "verified"
    align_to_second_boundary = True
    NUS_SERVICE_UUID = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
    NUS_WRITE_CHAR_UUID = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
    NUS_NOTIFY_CHAR_UUID = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"
    service_uuids = ()

    def __init__(self) -> None:
        self.last_session_id: int | None = None
        self.last_synced_at: datetime | None = None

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
        quarter_hours = max(-128, min(127, int(total_seconds / 900)))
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

    async def _write_and_await_reply(
        self,
        client: BleakClient,
        queue: asyncio.Queue[bytes],
        payload: bytes,
        expected_cmd: int,
        expected_key: int,
        timeout: float,
    ) -> SmaFrame | None:
        import asyncio

        while not queue.empty():
            queue.get_nowait()

        await client.write_gatt_char(self.NUS_WRITE_CHAR_UUID, payload, response=True)
        deadline = time.monotonic() + timeout
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return None
            try:
                raw = await asyncio.wait_for(queue.get(), timeout=remaining)
            except TimeoutError:
                return None
            frame = parse_notification_frame(raw)
            if frame is not None and frame.matches_reply(expected_cmd, expected_key):
                return frame

    async def sync(
        self,
        client: BleakClient,
        dt: datetime | None = None,
        *,
        session_id: int | None = None,
        timeout: float = 5.0,
        identity_timeout: float = 20.0,
        align_second: bool = True,
        now_provider: Callable[[], datetime] | None = None,
        sleeper: Callable[[float], Awaitable[None]] | None = None,
    ) -> bytes:
        """Enable notifications, complete SESSION/IDENTITY handshake, then sync TZ + TIME."""
        import asyncio
        import secrets

        from ble_watch_timesync.time_policy import align_to_second_boundary

        effective_sleeper = asyncio.sleep if sleeper is None else sleeper
        self.last_session_id = None
        self.last_synced_at = None
        queue: asyncio.Queue[bytes] = asyncio.Queue()

        def _on_notify(_handle: object, data: bytearray) -> None:
            queue.put_nowait(bytes(data))

        await client.start_notify(self.NUS_NOTIFY_CHAR_UUID, _on_notify)
        try:
            active_session = session_id
            if active_session is not None:
                reply = await self._write_and_await_reply(
                    client,
                    queue,
                    self.encode_session(active_session),
                    _CMD_SESSION,
                    _KEY_SESSION,
                    timeout,
                )
                if reply is None or reply.is_nack:
                    active_session = None

            if active_session is None:
                random_id = secrets.randbelow(0x7FFFFFFE) + 1
                reply = await self._write_and_await_reply(
                    client,
                    queue,
                    self.encode_identity(random_id),
                    _CMD_SESSION,
                    _KEY_IDENTITY,
                    identity_timeout,
                )
                if reply is None:
                    raise RuntimeError(
                        "IDENTITY handshake timed out (confirm on watch if prompted)"
                    )
                if reply.is_nack:
                    raise RuntimeError("IDENTITY handshake rejected (NACK)")
                active_session = extract_session_id(reply, fallback_id=random_id)

            self.last_session_id = active_session
            effective_now_provider = (
                now_provider
                if now_provider is not None
                else ((lambda: datetime.now().astimezone()) if dt is None else None)
            )
            synced_dt = (
                effective_now_provider()
                if effective_now_provider is not None
                else (dt if dt is not None else datetime.now().astimezone())
            )
            tz_frame = self.encode_timezone_payload(synced_dt)

            tz_reply = await self._write_and_await_reply(
                client, queue, tz_frame, _CMD_SET, _KEY_TIME_ZONE, timeout
            )
            if tz_reply is None:
                raise RuntimeError("Watch did not acknowledge TIME_ZONE command")
            if tz_reply.is_nack:
                raise RuntimeError("Watch rejected TIME_ZONE command (NACK)")

            if effective_now_provider is not None:
                synced_dt = effective_now_provider()
            if align_second and self.align_to_second_boundary:
                synced_dt = await align_to_second_boundary(
                    synced_dt,
                    sleeper=effective_sleeper,
                    now_provider=effective_now_provider,
                )
            time_frame = self.encode_time_payload(synced_dt)
            time_reply = await self._write_and_await_reply(
                client, queue, time_frame, _CMD_SET, _KEY_TIME, timeout
            )
            if time_reply is None:
                raise RuntimeError("Watch did not acknowledge TIME command")
            if time_reply.is_nack:
                raise RuntimeError("Watch rejected TIME command (NACK)")

            self.last_synced_at = synced_dt
            return time_frame
        finally:
            try:
                await client.stop_notify(self.NUS_NOTIFY_CHAR_UUID)
            except Exception:
                pass
