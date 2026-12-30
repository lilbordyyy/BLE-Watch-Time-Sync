"""Offline unit tests for StandardCtsDriver and CLI dry-run mode."""

from __future__ import annotations

import re
from datetime import UTC, datetime, timedelta, timezone, tzinfo

import pytest

from ble_watch_timesync.cli import main
from ble_watch_timesync.drivers.standard_cts import StandardCtsDriver


def test_encode_standard_timestamp() -> None:
    driver = StandardCtsDriver()
    # Wednesday 2026-05-13 14:30:45.500000+06:00
    tz_plus_6 = timezone(timedelta(hours=6))
    dt = datetime(2026, 5, 13, 14, 30, 45, 500_000, tzinfo=tz_plus_6)
    payload = driver.encode_time_payload(dt)
    # 2026 = 0x07EA -> LE: ea 07
    # month=5, day=13, hour=14, min=30, sec=45, dow=3 (Wed), frac=128 (0x80), reason=1
    assert payload.hex() == "ea07050d0e1e2d038001"
    assert len(payload) == 10


def test_encode_leap_day() -> None:
    driver = StandardCtsDriver()
    # Thursday 2024-02-29 12:00:00+00:00
    dt = datetime(2024, 2, 29, 12, 0, 0, 0, tzinfo=UTC)
    payload = driver.encode_time_payload(dt)
    # 2024 = 0x07E8 -> LE: e8 07, month=2, day=29 (1d), hour=12 (0c), min=0, sec=0, dow=4
    assert payload.hex() == "e807021d0c0000040001"


def test_encode_midnight() -> None:
    driver = StandardCtsDriver()
    # Monday 2026-01-05 00:00:00+00:00
    dt = datetime(2026, 1, 5, 0, 0, 0, 0, tzinfo=UTC)
    payload = driver.encode_time_payload(dt)
    assert payload.hex() == "ea070105000000010001"


def test_encode_end_of_day() -> None:
    driver = StandardCtsDriver()
    # Saturday 2026-12-26 23:59:59.999999+00:00
    dt = datetime(2026, 12, 26, 23, 59, 59, 999_999, tzinfo=UTC)
    payload = driver.encode_time_payload(dt)
    # month=12 (0c), day=26 (1a), hour=23 (17), min=59 (3b), sec=59 (3b), dow=6, frac=255 (ff)
    assert payload.hex() == "ea070c1a173b3b06ff01"


def test_encode_sunday_isoweekday() -> None:
    driver = StandardCtsDriver()
    # Sunday 2026-12-27 08:15:00+00:00
    dt = datetime(2026, 12, 27, 8, 15, 0, 0, tzinfo=UTC)
    assert dt.isoweekday() == 7
    payload = driver.encode_time_payload(dt)
    assert payload.hex() == "ea070c1b080f00070001"


def test_encode_rejects_naive_datetime() -> None:
    driver = StandardCtsDriver()
    naive = datetime(2026, 5, 13, 14, 30, 45)
    with pytest.raises(ValueError, match="timezone-aware"):
        driver.encode_time_payload(naive)


def test_matches_device_case_insensitive() -> None:
    driver = StandardCtsDriver()
    assert driver.matches_device("Watch", ["00001805-0000-1000-8000-00805F9B34FB"])
    assert driver.matches_device(None, ["00001805-0000-1000-8000-00805f9b34fb"])
    assert not driver.matches_device("Watch", ["00005536-0000-1000-8000-00805f9b34fb"])
    assert not driver.matches_device(None, [])


def test_cli_dry_run_outputs_hex_payload(capsys: pytest.CaptureFixture[str]) -> None:
    exit_code = main(
        ["sync", "--driver", "cts", "--address", "00:00:00:00:00:00", "--dry-run"]
    )
    assert exit_code == 0
    captured = capsys.readouterr()
    assert "driver: cts" in captured.out
    match = re.search(r"^payload: ([0-9a-f]+)$", captured.out, flags=re.MULTILINE)
    assert match is not None
    assert len(match.group(1)) == 20


def test_cli_sync_accepts_timezone_offset_and_fixed_timestamp(
    capsys: pytest.CaptureFixture[str],
) -> None:
    exit_code = main(
        [
            "sync",
            "--driver",
            "cts",
            "--address",
            "00:00:00:00:00:00",
            "--dry-run",
            "--tz=+06:00",
            "--offset-seconds",
            "90",
            "--at",
            "2026-05-13T08:30:45Z",
        ]
    )
    assert exit_code == 0
    captured = capsys.readouterr()
    assert "timestamp: 2026-05-13T14:32:15+06:00" in captured.out


async def test_pending_driver_guard_blocks_live_sync(
    monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    import sys

    from ble_watch_timesync import cli
    from ble_watch_timesync.driver import WatchDriver

    class _PendingDriver(WatchDriver):
        id = "pending_dummy"
        display_name = "Pending Dummy Watch"

        def encode_time_payload(self, dt: datetime) -> bytes:
            raise AssertionError("Should not encode")

        async def sync(self, client, dt: datetime) -> bytes:
            raise AssertionError("Should not sync")

    dummy = _PendingDriver()
    assert dummy.confidence == "pending"
    assert dummy.can_write_safely() is False

    monkeypatch.setattr(cli, "get_driver", lambda _driver_id: dummy)
    monkeypatch.delitem(sys.modules, "bleak", raising=False)
    rc = await cli._cmd_sync("pending_dummy", "00:00:00:00:00:00", 5.0, dry_run=False)
    assert rc == 1
    assert "bleak" not in sys.modules
    assert "Refusing live write" in capsys.readouterr().err


@pytest.mark.parametrize("bad_value", ["0", "-1", str(0x100000000)])
def test_cli_session_id_rejects_out_of_range(bad_value: str) -> None:
    with pytest.raises(SystemExit):
        main(
            [
                "sync",
                "--driver",
                "sm_fit_dom3",
                "--address",
                "00:00:00:00:00:00",
                "--session-id",
                bad_value,
                "--dry-run",
            ]
        )


async def test_standard_cts_sync_writes_with_response() -> None:
    driver = StandardCtsDriver()
    dt = datetime(2026, 5, 13, 14, 30, 45, 500_000, tzinfo=timezone(timedelta(hours=6)))
    writes: list[tuple[str, bytes, bool]] = []

    class _FakeClient:
        async def write_gatt_char(self, uuid: str, data: bytes, response: bool = False) -> None:
            writes.append((uuid, bytes(data), response))

    payload = await driver.sync(_FakeClient(), dt)
    assert payload.hex() == "ea07050d0e1e2d038001"
    assert writes == [(driver.CHAR_UUID, payload, True)]


def test_cts_decode_drift_and_local_time_info() -> None:
    driver = StandardCtsDriver()
    now = datetime(2026, 5, 13, 14, 30, 45, 500_000, tzinfo=timezone(timedelta(hours=6)))
    payload = driver.encode_time_payload(now + timedelta(seconds=4))
    assert driver.decode_time_payload(payload) == datetime(2026, 5, 13, 14, 30, 49, 500_000)
    assert driver.calculate_drift_seconds(payload, now) == pytest.approx(4.0, abs=0.01)

    invalid_offset_dt = datetime(2026, 5, 13, 14, 30, 45, tzinfo=timezone(timedelta(minutes=10)))
    assert StandardCtsDriver.encode_local_time_info(invalid_offset_dt) == bytes([0x80, 0xFF])



def test_cts_local_time_info_does_not_double_count_dst() -> None:
    class _DstZone(tzinfo):
        def utcoffset(self, _dt: datetime | None) -> timedelta:
            return timedelta(hours=6, minutes=30)

        def dst(self, _dt: datetime | None) -> timedelta:
            return timedelta(hours=1)

        def tzname(self, _dt: datetime | None) -> str:
            return "test"

    dt = datetime(2026, 7, 15, 12, 0, tzinfo=_DstZone())
    assert StandardCtsDriver.encode_local_time_info(dt) == bytes([0x16, 0x04])


async def test_cts_sync_reads_drift_and_writes_optional_local_time_info() -> None:
    driver = StandardCtsDriver()
    dt = datetime(2026, 5, 13, 14, 30, 45, tzinfo=UTC)

    class _Characteristic:
        def __init__(self, uuid: str, properties: list[str]) -> None:
            self.uuid = uuid
            self.properties = properties

    class _Service:
        def __init__(self) -> None:
            self.characteristics = [
                _Characteristic(driver.CHAR_UUID, ["read", "write"]),
                _Characteristic(driver.LOCAL_TIME_INFO_CHAR_UUID, ["write"]),
            ]

    class _Client:
        services = [_Service()]

        def __init__(self) -> None:
            self.writes: list[tuple[str, bytes, bool]] = []
            self.reads: list[str] = []

        async def read_gatt_char(self, uuid: str) -> bytes:
            self.reads.append(uuid)
            return driver.encode_time_payload(dt - timedelta(seconds=3))

        async def write_gatt_char(self, uuid: str, data: bytes, response: bool = False) -> None:
            self.writes.append((uuid, bytes(data), response))

    client = _Client()
    await driver.sync(client, dt)
    assert client.reads == [driver.CHAR_UUID]
    assert driver.last_drift_seconds == pytest.approx(-3.0)
    assert [write[0] for write in client.writes] == [
        driver.CHAR_UUID,
        driver.LOCAL_TIME_INFO_CHAR_UUID,
    ]


async def test_drift_command_reads_current_time_without_writing(
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    import sys
    from types import SimpleNamespace

    driver = StandardCtsDriver()
    expected = datetime.now(UTC)

    class _Characteristic:
        uuid = driver.CHAR_UUID
        properties = ["read"]

    class _Service:
        characteristics = [_Characteristic()]

    class _Client:
        services = [_Service()]

        def __init__(self, _address: str, timeout: float) -> None:
            assert timeout == 5.0
            self.writes = 0

        async def __aenter__(self) -> _Client:
            return self

        async def __aexit__(self, *_args: object) -> None:
            return None

        async def read_gatt_char(self, _uuid: str) -> bytes:
            return driver.encode_time_payload(expected + timedelta(seconds=4))

    monkeypatch.setitem(
        sys.modules,
        "bleak",
        SimpleNamespace(BleakClient=_Client, BleakError=type("BleakError", (Exception,), {})),
    )
    from ble_watch_timesync.cli import _cmd_drift

    assert (
        await _cmd_drift(
            "AA:BB",
            5.0,
            time_zone="UTC",
            at=expected.isoformat(),
        )
        == 0
    )
    out = capsys.readouterr().out
    assert "watch time:" in out
    assert "reference time:" in out
    assert "+4.0s fast" in out


async def test_cts_sync_tolerates_local_time_info_failure_and_resets_state() -> None:
    driver = StandardCtsDriver()
    dt = datetime(2026, 5, 13, 14, 30, 45, tzinfo=UTC)

    class _Characteristic:
        def __init__(self, uuid: str, properties: list[str]) -> None:
            self.uuid = uuid
            self.properties = properties

    class _Service:
        def __init__(self, uuid: str, chars: list[_Characteristic]) -> None:
            self.uuid = uuid
            self.characteristics = chars

    class _Client:
        services = [
            _Service(
                "00001800-0000-1000-8000-00805f9b34fb",
                [_Characteristic(driver.CHAR_UUID, ["read"])],
            ),
            _Service(
                driver.SERVICE_UUID,
                [
                    _Characteristic(driver.CHAR_UUID, ["write"]),
                    _Characteristic(driver.LOCAL_TIME_INFO_CHAR_UUID, ["write"]),
                ],
            ),
        ]

        def __init__(self) -> None:
            self.writes: list[tuple[str, bytes, bool]] = []

        async def write_gatt_char(self, uuid: str, data: bytes, response: bool = False) -> None:
            self.writes.append((uuid, bytes(data), response))
            if uuid == driver.LOCAL_TIME_INFO_CHAR_UUID:
                raise RuntimeError("0x2A0F write rejected by watch")

    client = _Client()
    payload = await driver.sync(client, dt)
    assert payload == driver.encode_time_payload(dt)
    assert driver.last_synced_at == dt
    assert [write[0] for write in client.writes] == [
        driver.CHAR_UUID,
        driver.LOCAL_TIME_INFO_CHAR_UUID,
    ]

    # A subsequent failed sync must clear stale last_synced_at.
    class _ReadOnlyClient:
        services = [
            _Service(driver.SERVICE_UUID, [_Characteristic(driver.CHAR_UUID, ["read"])]),
        ]

        async def read_gatt_char(self, _uuid: str) -> bytes:
            return driver.encode_time_payload(dt)

    with pytest.raises(RuntimeError, match="not writable"):
        await driver.sync(_ReadOnlyClient(), dt)
    assert driver.last_synced_at is None


async def test_cts_sync_uses_unshifted_instant_for_local_time_info() -> None:
    driver = StandardCtsDriver()

    class _SpringZone(tzinfo):
        def utcoffset(self, dt: datetime | None) -> timedelta:
            return timedelta(hours=-5) + self.dst(dt)

        def dst(self, dt: datetime | None) -> timedelta:
            if dt is not None and dt.hour >= 3:
                return timedelta(hours=1)
            return timedelta(0)

        def tzname(self, _dt: datetime | None) -> str:
            return "EST"

    zone = _SpringZone()
    actual_std = datetime(2026, 3, 8, 1, 30, 0, tzinfo=zone)
    shifted_dst = datetime(2026, 3, 8, 3, 30, 0, tzinfo=zone)

    class _Characteristic:
        def __init__(self, uuid: str, properties: list[str]) -> None:
            self.uuid = uuid
            self.properties = properties

    class _Service:
        uuid = driver.SERVICE_UUID
        characteristics = [
            _Characteristic(driver.CHAR_UUID, ["write"]),
            _Characteristic(driver.LOCAL_TIME_INFO_CHAR_UUID, ["write"]),
        ]

    class _Client:
        services = [_Service()]

        def __init__(self) -> None:
            self.writes: dict[str, bytes] = {}

        async def write_gatt_char(self, uuid: str, data: bytes, response: bool = False) -> None:
            self.writes[uuid] = bytes(data)

    client = _Client()
    await driver.sync(
        client,
        shifted_dst,
        local_info_now_provider=lambda: actual_std,
    )
    assert client.writes[driver.CHAR_UUID] == driver.encode_time_payload(shifted_dst)
    # 0x2A0F must reflect Standard Time (DST=0x00) at actual_std, not DST (+1h) at shifted_dst.
    assert client.writes[driver.LOCAL_TIME_INFO_CHAR_UUID] == bytes([0xEC, 0x00])


def test_cli_sync_dry_run_rejects_extreme_offset_cleanly(
    capsys: pytest.CaptureFixture[str],
) -> None:
    rc = main(
        [
            "sync",
            "--driver",
            "cts",
            "--address",
            "00:00:00:00:00:00",
            "--offset-seconds",
            "9999999999999",
            "--dry-run",
        ]
    )
    assert rc == 1
    assert "Offset seconds out of range" in capsys.readouterr().err
