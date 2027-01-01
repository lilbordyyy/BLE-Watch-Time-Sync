"""Offline unit tests for Kospet Tank T2 and SM Fit Pro DOM 3 drivers."""

from __future__ import annotations

import asyncio
import struct
from datetime import UTC, datetime, timedelta, timezone

import pytest

from ble_watch_timesync.drivers import get_driver, list_drivers
from ble_watch_timesync.drivers.kospet_t2 import KospetT2Driver
from ble_watch_timesync.drivers.sm_fit_dom3 import SmFitDom3Driver, crc16_arc


def test_kospet_tank_t2_encodes_expected_hex() -> None:
    driver = KospetT2Driver()
    tz_plus_6 = timezone(timedelta(hours=6))
    dt = datetime(2026, 12, 21, 21, 30, 45, tzinfo=tz_plus_6)

    payload = driver.encode_time_payload(dt)
    assert len(payload) == 8
    assert payload.hex().upper() == "A307EA0C15151E2D"


def test_kospet_tank_t2_rejects_naive_and_battery_only_match() -> None:
    driver = KospetT2Driver()
    with pytest.raises(ValueError, match="timezone-aware"):
        driver.encode_time_payload(datetime(2026, 12, 21, 21, 30, 45))

    assert not driver.matches_device("Battery Device", ["0000180f-0000-1000-8000-00805f9b34fb"])
    assert driver.matches_device("TANK T2", [])
    assert driver.matches_device(None, ["00005536-0000-1000-8000-00805f9b34fb"])


def test_sm_fit_dom3_crc16_arc_check_vector() -> None:
    assert crc16_arc(b"123456789") == 0xBB3D


def test_sm_fit_dom3_timezone_and_time_frames() -> None:
    driver = SmFitDom3Driver()
    tz_plus_6 = timezone(timedelta(hours=6))
    dt = datetime(2026, 12, 21, 21, 30, 45, tzinfo=tz_plus_6)

    tz_frame, time_frame = driver.build_sync_packets(dt)

    # TIME_ZONE (10 bytes)
    assert len(tz_frame) == 10
    magic, ver, length, crc = struct.unpack_from(">BBHH", tz_frame, 0)
    assert (magic, ver, length) == (0xAB, 0x01, 4)
    assert crc == crc16_arc(tz_frame[6:])
    assert tz_frame[6:] == bytes([0x02, 0x02, 0x00, 0x18])

    # TIME (15 bytes)
    assert len(time_frame) == 15
    magic, ver, length, crc = struct.unpack_from(">BBHH", time_frame, 0)
    assert (magic, ver, length) == (0xAB, 0x01, 9)
    assert crc == crc16_arc(time_frame[6:])
    assert time_frame[6:] == bytes([0x02, 0x01, 0x00, 26, 12, 21, 21, 30, 45])


def test_sm_fit_dom3_offsets_and_year_validation() -> None:
    driver = SmFitDom3Driver()
    plus_6 = datetime(2026, 12, 21, 12, 0, 0, tzinfo=timezone(timedelta(hours=6)))
    utc = datetime(2026, 12, 21, 12, 0, 0, tzinfo=UTC)
    minus_5 = datetime(2026, 12, 21, 12, 0, 0, tzinfo=timezone(timedelta(hours=-5)))

    assert driver.encode_timezone_payload(plus_6)[9] == 0x18
    assert driver.encode_timezone_payload(utc)[9] == 0x00
    assert driver.encode_timezone_payload(minus_5)[9] == 0xEC

    with pytest.raises(ValueError, match="2000..2255"):
        driver.encode_time_payload(datetime(1999, 12, 31, 23, 59, 59, tzinfo=UTC))


def test_sm_fit_dom3_matching_and_registry_aliases() -> None:
    driver = SmFitDom3Driver()
    assert not driver.matches_device("Random UART", ["6e400001-b5a3-f393-e0a9-e50e24dcca9e"])
    assert driver.matches_device("Swiss DOM 3", [])
    assert driver.matches_device("SMDOM3", [])

    ids = [drv.id for drv in list_drivers()]
    assert ids == ["cts", "kospet_tank_t2", "sm_fit_dom3"]
    assert get_driver("fitcloud_dom3").id == "sm_fit_dom3"
    assert get_driver("swiss_military_dom3").id == "sm_fit_dom3"


def test_sm_fit_dom3_identity_and_session_frames() -> None:
    driver = SmFitDom3Driver()
    identity = driver.encode_identity(0x12345678)
    assert len(identity) == 13
    magic, ver, length, crc = struct.unpack_from(">BBHH", identity, 0)
    assert (magic, ver, length) == (0xAB, 0x01, 7)
    assert crc == crc16_arc(identity[6:])
    assert identity[6:] == bytes([0x03, 0x01, 0x20, 0x12, 0x34, 0x56, 0x78])

    session = driver.encode_session(0x01020304)
    assert len(session) == 13
    magic, ver, length, crc = struct.unpack_from(">BBHH", session, 0)
    assert (magic, ver, length) == (0xAB, 0x01, 7)
    assert crc == crc16_arc(session[6:])
    assert session[6:] == bytes([0x03, 0x02, 0x20, 0x01, 0x02, 0x03, 0x04])


def test_kospet_tank_t2_rejects_unrelated_uuid_with_5536() -> None:
    driver = KospetT2Driver()
    assert not driver.matches_device("Random Sensor", ["12345678-5536-4000-8000-000000000000"])
    assert driver.matches_device(None, ["5536"])


def _reply_frame(cmd: int, key: int, flag: int, *, flags: int = 0x11, data: bytes = b"") -> bytes:
    body = bytes([cmd, key, flag]) + data
    crc = crc16_arc(body)
    return struct.pack(">BBHH", 0xAB, flags, len(body), crc) + body


class _FakeBleClient:
    def __init__(self, responses: list[list[bytes]]) -> None:
        self._responses = responses
        self._cb = None
        self.writes: list[tuple[str, bytes, bool]] = []
        self.started = False
        self.stopped = False

    async def start_notify(self, _uuid: str, callback) -> None:
        self.started = True
        self._cb = callback

    async def stop_notify(self, _uuid: str) -> None:
        self.stopped = True

    async def write_gatt_char(self, uuid: str, data: bytes, response: bool = True) -> None:
        self.writes.append((uuid, bytes(data), response))
        if self._responses and self._cb is not None:
            for frame in self._responses.pop(0):
                self._cb(0, bytearray(frame))


async def test_sm_fit_dom3_sync_identity_then_tz_then_time_skips_unsolicited() -> None:
    driver = SmFitDom3Driver()
    dt = datetime(2026, 12, 21, 21, 30, 45, tzinfo=timezone(timedelta(hours=6)))
    unsolicited = bytes([0xAB, 0x01, 0x00, 0x03, 0x00, 0x00, 0x02, 0x01, 0x00])
    header_only_ack = bytes([0xAB, 0x11, 0x00, 0x00, 0x00, 0x00])

    client = _FakeBleClient(
        responses=[
            [unsolicited, _reply_frame(0x03, 0x01, 0x20, data=b"\x01\x02\x03\x04")],
            [header_only_ack],
            [_reply_frame(0x02, 0x01, 0x00)],
        ]
    )
    final_frame = await driver.sync(client, dt, timeout=1.0, identity_timeout=1.0)
    assert client.started and client.stopped
    assert len(client.writes) == 3
    assert client.writes[0][1][6:9] == bytes([0x03, 0x01, 0x20])
    assert client.writes[1][1][6:9] == bytes([0x02, 0x02, 0x00])
    assert client.writes[2][1][6:9] == bytes([0x02, 0x01, 0x00])
    assert final_frame == client.writes[2][1]
    assert driver.last_session_id == 0x01020304


async def test_sm_fit_dom3_sync_handles_delayed_async_notifications() -> None:
    driver = SmFitDom3Driver()
    replies = [
        _reply_frame(0x03, 0x01, 0x20, data=b"\x00\x00\x00\x55"),
        _reply_frame(0x02, 0x02, 0x00),
        _reply_frame(0x02, 0x01, 0x00),
    ]

    class _AsyncBleClient:
        def __init__(self) -> None:
            self._cb = None
            self.writes: list[bytes] = []

        async def start_notify(self, _uuid: str, callback) -> None:
            self._cb = callback

        async def stop_notify(self, _uuid: str) -> None:
            return None

        async def write_gatt_char(self, _uuid: str, data: bytes, response: bool = True) -> None:
            assert response is True
            self.writes.append(bytes(data))
            frame = replies.pop(0)
            loop = asyncio.get_running_loop()
            loop.call_later(0.01, self._cb, 0, bytearray(frame))

    async def noop_sleep(_delay: float) -> None:
        return None

    client = _AsyncBleClient()
    await driver.sync(client, None, timeout=1.0, identity_timeout=1.0, sleeper=noop_sleep)
    assert len(client.writes) == 3
    assert driver.last_session_id == 0x55
    assert driver.last_synced_at is not None


async def test_sm_fit_dom3_sync_session_nack_falls_back_to_identity() -> None:
    driver = SmFitDom3Driver()
    dt = datetime(2026, 12, 21, 21, 30, 45, tzinfo=UTC)
    client = _FakeBleClient(
        responses=[
            [_reply_frame(0x03, 0x02, 0x20, flags=0x31)],  # SESSION NACK
            [_reply_frame(0x03, 0x01, 0x20, data=b"\x00\x00\x00\x42")],  # IDENTITY ACK
            [_reply_frame(0x02, 0x02, 0x00)],  # TZ ACK
            [_reply_frame(0x02, 0x01, 0x00)],  # TIME ACK
        ]
    )
    await driver.sync(client, dt, session_id=0x1111, timeout=1.0, identity_timeout=1.0)
    assert len(client.writes) == 4
    assert client.writes[0][1][6:9] == bytes([0x03, 0x02, 0x20])
    assert client.writes[1][1][6:9] == bytes([0x03, 0x01, 0x20])


async def test_sm_fit_dom3_sync_raises_on_timeout_and_nack() -> None:
    driver = SmFitDom3Driver()
    dt = datetime(2026, 12, 21, 21, 30, 45, tzinfo=UTC)

    timeout_client = _FakeBleClient(responses=[[]])
    with pytest.raises(RuntimeError, match="timed out"):
        await driver.sync(timeout_client, dt, timeout=0.05, identity_timeout=0.05)

    nack_client = _FakeBleClient(
        responses=[
            [_reply_frame(0x03, 0x01, 0x20, data=b"\x00\x00\x00\x01")],
            [_reply_frame(0x02, 0x02, 0x00, flags=0x31)],
        ]
    )
    with pytest.raises(RuntimeError, match="NACK"):
        await driver.sync(nack_client, dt, timeout=0.5, identity_timeout=0.5)


def test_cli_dry_run_vendor_drivers_and_legacy_alias(capsys: pytest.CaptureFixture[str]) -> None:
    from ble_watch_timesync.cli import main

    assert (
        main(["sync", "--driver", "kospet_tank_t2", "--address", "00:00:00:00:00:00", "--dry-run"])
        == 0
    )
    out_k = capsys.readouterr().out
    assert "driver: kospet_tank_t2" in out_k
    assert "payload: a3" in out_k

    assert (
        main(["sync", "--driver", "sm_fit_dom3", "--address", "00:00:00:00:00:00", "--dry-run"])
        == 0
    )
    out_d = capsys.readouterr().out
    assert "packet 1: ab010004" in out_d
    assert "packet 2: ab010009" in out_d

    assert (
        main(
            [
                "sync",
                "--driver",
                "swiss_military_dom3",
                "--address",
                "00:00:00:00:00:00",
                "--dry-run",
            ]
        )
        == 0
    )
    assert "driver: sm_fit_dom3" in capsys.readouterr().out


def test_sm_fit_dom3_parse_notification_frame_rejects_short_body_len() -> None:
    from ble_watch_timesync.drivers.sm_fit_dom3 import parse_notification_frame

    body_len_one = bytes([0xAB, 0x11, 0x00, 0x01, 0x00, 0x00, 0x03, 0x01, 0x20])
    body_len_two = bytes([0xAB, 0x11, 0x00, 0x02, 0x00, 0x00, 0x03, 0x01, 0x20])
    assert parse_notification_frame(body_len_one) is None
    assert parse_notification_frame(body_len_two) is None


def test_sm_fit_dom3_negative_non_15min_offset_truncates_toward_zero() -> None:
    driver = SmFitDom3Driver()
    # -1000 seconds = -1.111... quarter-hours -> truncates toward zero to -1 (0xFF), not -2 (0xFE)
    dt = datetime(2026, 12, 21, 12, 0, 0, tzinfo=timezone(timedelta(seconds=-1000)))
    assert driver.encode_timezone_payload(dt)[9] == 0xFF


async def test_sm_fit_dom3_failed_sync_resets_cached_state() -> None:
    driver = SmFitDom3Driver()
    dt = datetime(2026, 12, 21, 21, 30, 45, tzinfo=UTC)
    driver.last_session_id = 1234
    driver.last_synced_at = dt

    failing_client = _FakeBleClient(responses=[[]])
    with pytest.raises(RuntimeError, match="timed out"):
        await driver.sync(failing_client, dt, timeout=0.05, identity_timeout=0.05)

    assert driver.last_session_id is None
    assert driver.last_synced_at is None


async def test_kospet_tank_t2_sync_and_stop_notify_cleanup_on_error() -> None:
    driver = KospetT2Driver()
    dt = datetime(2026, 12, 21, 21, 30, 45, tzinfo=timezone(timedelta(hours=6)))

    ok_client = _FakeBleClient(responses=[])
    payload = await driver.sync(ok_client, dt)
    assert payload.hex().upper() == "A307EA0C15151E2D"
    assert ok_client.started and ok_client.stopped
    assert ok_client.writes == [(driver.TIME_WRITE_CHAR_UUID, payload, True)]

    class _ErrorBleClient:
        def __init__(self) -> None:
            self.started = False
            self.stopped = False

        async def start_notify(self, _uuid: str, _cb) -> None:
            self.started = True

        async def stop_notify(self, _uuid: str) -> None:
            self.stopped = True

        async def write_gatt_char(self, _uuid: str, _data: bytes, response: bool = True) -> None:
            raise RuntimeError("GATT write failed")

    err_client = _ErrorBleClient()
    with pytest.raises(RuntimeError, match="GATT write failed"):
        await driver.sync(err_client, dt)
    assert err_client.started and err_client.stopped
    assert driver.last_synced_at is None


async def test_sm_fit_dom3_failed_time_write_leaves_last_synced_at_none() -> None:
    driver = SmFitDom3Driver()
    dt = datetime(2026, 12, 21, 21, 30, 45, tzinfo=UTC)
    nack_time_client = _FakeBleClient(
        responses=[
            [_reply_frame(0x03, 0x01, 0x20, data=b"\x00\x00\x00\x01")],
            [_reply_frame(0x02, 0x02, 0x00)],
            [_reply_frame(0x02, 0x01, 0x00, flags=0x31)],
        ]
    )
    with pytest.raises(RuntimeError, match="TIME command \\(NACK\\)"):
        await driver.sync(nack_time_client, dt, timeout=0.5, identity_timeout=0.5)
    assert driver.last_synced_at is None


async def test_integer_second_drivers_align_to_next_second_without_sleeping() -> None:
    start = datetime(2026, 12, 21, 21, 30, 45, 750_000, tzinfo=timezone(timedelta(hours=6)))
    expected_dt = datetime(2026, 12, 21, 21, 30, 46, 0, tzinfo=timezone(timedelta(hours=6)))
    sleeps: list[float] = []

    async def fake_sleep(delay: float) -> None:
        sleeps.append(delay)

    kospet = KospetT2Driver()
    k_client = _FakeBleClient(responses=[])
    k_payload = await kospet.sync(k_client, start, align_second=True, sleeper=fake_sleep)
    assert sleeps == [pytest.approx(0.25)]
    assert kospet.last_synced_at == expected_dt
    assert k_payload == kospet.encode_time_payload(expected_dt)

    sleeps.clear()
    dom3 = SmFitDom3Driver()
    d_client = _FakeBleClient(
        responses=[
            [_reply_frame(0x03, 0x01, 0x20, data=b"\x00\x00\x00\x42")],
            [_reply_frame(0x02, 0x02, 0x00)],
            [_reply_frame(0x02, 0x01, 0x00)],
        ]
    )
    d_payload = await dom3.sync(
        d_client, start, align_second=True, sleeper=fake_sleep, timeout=1.0, identity_timeout=1.0
    )
    assert sleeps == [pytest.approx(0.25)]
    assert dom3.last_synced_at == expected_dt
    assert d_payload == dom3.encode_time_payload(expected_dt)


async def test_sm_fit_dom3_live_sync_resamples_time_after_timezone_ack(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from ble_watch_timesync.drivers import sm_fit_dom3

    tz_plus_6 = timezone(timedelta(hours=6))
    # 1st call before TIME_ZONE write, 2nd call after TIME_ZONE ACK, 3rd call after alignment sleep.
    clock_samples = iter(
        [
            datetime(2026, 12, 21, 21, 30, 40, 100_000, tzinfo=tz_plus_6),
            datetime(2026, 12, 21, 21, 30, 43, 600_000, tzinfo=tz_plus_6),
            datetime(2026, 12, 21, 21, 30, 44, 5_000, tzinfo=tz_plus_6),
        ]
    )

    class _FakeDatetime(datetime):
        @classmethod
        def now(cls, tz=None):
            sample = next(clock_samples)
            return sample if tz is None else sample.astimezone(tz)

    monkeypatch.setattr(sm_fit_dom3, "datetime", _FakeDatetime)

    sleeps: list[float] = []

    async def fake_sleep(delay: float) -> None:
        sleeps.append(delay)

    driver = SmFitDom3Driver()
    client = _FakeBleClient(
        responses=[
            [_reply_frame(0x03, 0x01, 0x20, data=b"\x00\x00\x00\x42")],
            [_reply_frame(0x02, 0x02, 0x00)],
            [_reply_frame(0x02, 0x01, 0x00)],
        ]
    )
    payload = await driver.sync(client, None, sleeper=fake_sleep, timeout=1.0, identity_timeout=1.0)
    expected = datetime(2026, 12, 21, 21, 30, 44, 0, tzinfo=tz_plus_6).astimezone()
    assert sleeps == [pytest.approx(0.4)]
    assert driver.last_synced_at == expected
    assert payload == driver.encode_time_payload(expected)
