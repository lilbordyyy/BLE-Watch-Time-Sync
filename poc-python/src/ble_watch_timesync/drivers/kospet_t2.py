"""Clean-room Kospet Tank T2 BLE time-sync driver (8-byte 0xA3 command)."""

from __future__ import annotations

import struct
from collections.abc import Awaitable, Callable, Sequence
from datetime import datetime
from typing import TYPE_CHECKING

from ble_watch_timesync.driver import WatchDriver, require_aware_datetime

if TYPE_CHECKING:
    from bleak import BleakClient

_CMD_SET_TIME = 0xA3


class KospetT2Driver(WatchDriver):
    """Driver for Kospet Tank T2 (confidence: verified on physical hardware 2026-12-21)."""

    id = "kospet_tank_t2"
    display_name = "Kospet Tank T2"
    confidence = "verified"
    align_to_second_boundary = True
    ADVERTISED_SERVICE_UUID = "00005536-0000-1000-8000-00805f9b34fb"
    TIME_SERVICE_UUID = "000055ff-0000-1000-8000-00805f9b34fb"
    TIME_WRITE_CHAR_UUID = "000033f1-0000-1000-8000-00805f9b34fb"
    TIME_NOTIFY_CHAR_UUID = "000033f2-0000-1000-8000-00805f9b34fb"
    service_uuids = (ADVERTISED_SERVICE_UUID,)
    last_synced_at: datetime | None = None

    def matches_device(self, name: str | None, service_uuids: Sequence[str]) -> bool:
        upper_name = (name or "").upper()
        if "TANK T2" in upper_name or "TANK_T2" in upper_name:
            return True
        advertised = {uuid.lower() for uuid in service_uuids}
        return self.ADVERTISED_SERVICE_UUID in advertised or bool(advertised & {"5536", "0x5536"})

    def encode_time_payload(self, dt: datetime) -> bytes:
        """Encode a timezone-aware datetime into the 8-byte 0xA3 Tank T2 command."""
        require_aware_datetime(dt)
        return struct.pack(
            ">BHBBBBB",
            _CMD_SET_TIME,
            dt.year,
            dt.month,
            dt.day,
            dt.hour,
            dt.minute,
            dt.second,
        )

    async def sync(
        self,
        client: BleakClient,
        dt: datetime,
        *,
        align_second: bool = True,
        now_provider: Callable[[], datetime] | None = None,
        sleeper: Callable[[float], Awaitable[None]] | None = None,
    ) -> bytes:
        """Enable notifications on 0x33F2, then write the 8-byte command to 0x33F1."""
        import asyncio

        from ble_watch_timesync.time_policy import align_to_second_boundary

        effective_sleeper = asyncio.sleep if sleeper is None else sleeper
        self.last_synced_at = None

        def _ignore_notify(_handle: object, _data: bytearray) -> None:
            return None

        await client.start_notify(self.TIME_NOTIFY_CHAR_UUID, _ignore_notify)
        try:
            dt = now_provider() if now_provider is not None else dt
            if align_second and self.align_to_second_boundary:
                dt = await align_to_second_boundary(
                    dt,
                    sleeper=effective_sleeper,
                    now_provider=now_provider,
                )
            payload = self.encode_time_payload(dt)
            await client.write_gatt_char(self.TIME_WRITE_CHAR_UUID, payload, response=True)
            self.last_synced_at = dt
        finally:
            try:
                await client.stop_notify(self.TIME_NOTIFY_CHAR_UUID)
            except Exception:
                pass
        return payload
