"""Offline unit tests for StandardCtsDriver and CLI dry-run mode."""

from __future__ import annotations

import re
from datetime import UTC, datetime, timedelta, timezone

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
