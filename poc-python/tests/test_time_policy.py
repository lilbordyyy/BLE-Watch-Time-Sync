from __future__ import annotations

import asyncio
from datetime import UTC, datetime, timedelta, timezone
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

import pytest

from ble_watch_timesync import time_policy
from ble_watch_timesync.time_policy import (
    align_to_second_boundary,
    apply_time_policy,
    format_drift,
    offset_seconds,
    parse_at,
    plan_second_boundary,
    resolve_timezone,
)


def test_resolves_fixed_offsets_and_iana_zone() -> None:
    assert offset_seconds(resolve_timezone("+05:30")) == 19_800
    assert offset_seconds(resolve_timezone("UTC-04:00")) == -14_400
    try:
        expected = ZoneInfo("America/New_York")
    except ZoneInfoNotFoundError:
        with pytest.raises(ValueError, match="Windows.*tzdata"):
            resolve_timezone("America/New_York")
    else:
        assert resolve_timezone("America/New_York") == expected


def test_missing_zone_data_has_windows_guidance(monkeypatch: pytest.MonkeyPatch) -> None:
    def missing_zone(_name: str):
        raise ZoneInfoNotFoundError("missing")

    monkeypatch.setattr(time_policy, "ZoneInfo", missing_zone)
    with pytest.raises(ValueError, match="Windows.*tzdata"):
        resolve_timezone("Not/AZone")


def test_parse_at_and_apply_policy() -> None:
    zone = resolve_timezone("+06:00")
    assert parse_at("2026-05-13T08:30:45Z", zone) == datetime(
        2026, 5, 13, 14, 30, 45, tzinfo=timezone(timedelta(hours=6))
    )
    assert parse_at("2026-05-13T14:30:45", zone).tzinfo == zone
    base = datetime(2026, 5, 13, 14, 30, 45, tzinfo=zone)
    assert apply_time_policy(base, zone, -90).minute == 29


def test_plan_and_align_boundary_without_sleeping() -> None:
    start = datetime(2026, 1, 1, 0, 0, 0, 750_000, tzinfo=UTC)
    assert plan_second_boundary(start) == pytest.approx(0.25)
    calls: list[float] = []

    async def fake_sleep(delay: float) -> None:
        calls.append(delay)

    aligned = asyncio.run(align_to_second_boundary(start, sleeper=fake_sleep))
    assert calls == [pytest.approx(0.25)]
    assert aligned == datetime(2026, 1, 1, 0, 0, 1, tzinfo=UTC)
    exact = datetime(2026, 1, 1, 0, 0, 1, tzinfo=UTC)
    assert plan_second_boundary(exact) == 0


@pytest.mark.parametrize(
    ("seconds", "expected"),
    [(4.2, "+4.2s fast"), (-12.8, "-12.8s slow"), (0.01, "0.0s")],
)
def test_format_drift(seconds: float, expected: str) -> None:
    assert format_drift(seconds) == expected


def test_offset_seconds_rejects_timezone_without_offset() -> None:
    with pytest.raises(ValueError, match="UTC offset"):
        offset_seconds(datetime(2026, 1, 1))
