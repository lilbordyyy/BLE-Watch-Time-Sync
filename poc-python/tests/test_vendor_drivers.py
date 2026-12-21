"""Offline unit tests for Kospet Tank T2 and SM Fit Pro DOM 3 drivers."""

from __future__ import annotations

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
