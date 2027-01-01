from __future__ import annotations

import asyncio
from datetime import UTC, datetime, timedelta, timezone, tzinfo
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


class _UsEastern2026(tzinfo):
    """Minimal tzinfo implementing 2026 US Eastern DST transitions without tzdata."""

    _SPRING_UTC = datetime(2026, 3, 8, 7, 0, 0)  # 02:00 EST -> 03:00 EDT
    _FALL_UTC = datetime(2026, 11, 1, 6, 0, 0)  # 02:00 EDT -> 01:00 EST

    def utcoffset(self, dt: datetime | None) -> timedelta:
        return timedelta(hours=-5) + self.dst(dt)

    def dst(self, dt: datetime | None) -> timedelta:
        if dt is None:
            return timedelta(0)
        naive = dt.replace(tzinfo=None)
        if datetime(2026, 3, 8, 2, 0, 0) <= naive < datetime(2026, 11, 1, 1, 0, 0):
            return timedelta(hours=1)
        if datetime(2026, 11, 1, 1, 0, 0) <= naive < datetime(2026, 11, 1, 2, 0, 0):
            return timedelta(hours=1) if dt.fold == 0 else timedelta(0)
        return timedelta(0)

    def tzname(self, dt: datetime | None) -> str:
        return "EDT" if self.dst(dt) else "EST"

    def fromutc(self, dt: datetime) -> datetime:
        utc_naive = dt.replace(tzinfo=None)
        if self._SPRING_UTC <= utc_naive < self._FALL_UTC:
            return (utc_naive + timedelta(hours=-4)).replace(tzinfo=self, fold=0)
        local_naive = utc_naive + timedelta(hours=-5)
        fold = (
            1
            if datetime(2026, 11, 1, 1, 0, 0) <= local_naive < datetime(2026, 11, 1, 2, 0, 0)
            else 0
        )
        return local_naive.replace(tzinfo=self, fold=fold)


def test_align_to_second_boundary_handles_dst_spring_forward_and_fall_back() -> None:
    eastern = _UsEastern2026()

    async def noop_sleep(_delay: float) -> None:
        return None

    # Spring-forward: 01:59:59.500 EST (06:59:59.500Z) -> 03:00:00 EDT (07:00:00Z)
    before_spring = datetime(2026, 3, 8, 1, 59, 59, 500_000, tzinfo=eastern)
    after_spring = asyncio.run(align_to_second_boundary(before_spring, sleeper=noop_sleep))
    assert after_spring.astimezone(UTC) == datetime(2026, 3, 8, 7, 0, 0, tzinfo=UTC)
    assert (after_spring.hour, after_spring.minute, after_spring.second) == (3, 0, 0)

    # Fall-back: 01:59:59.500 EDT fold=0 (05:59:59.500Z) -> 01:00:00 EST fold=1 (06:00:00Z)
    before_fall = datetime(2026, 11, 1, 1, 59, 59, 500_000, tzinfo=eastern, fold=0)
    exact_after_fall = datetime(2026, 11, 1, 1, 0, 0, 10_000, tzinfo=eastern, fold=1)
    after_fall = asyncio.run(
        align_to_second_boundary(
            before_fall,
            sleeper=noop_sleep,
            now_provider=lambda: exact_after_fall,
        )
    )
    assert after_fall.astimezone(UTC) == datetime(2026, 11, 1, 6, 0, 0, tzinfo=UTC)
    assert (after_fall.hour, after_fall.minute, after_fall.second, after_fall.fold) == (1, 0, 0, 1)


def test_apply_time_policy_rejects_overflow_offset() -> None:
    base = datetime(2026, 5, 13, 14, 30, 45, tzinfo=UTC)
    with pytest.raises(ValueError, match="Offset seconds out of range"):
        apply_time_policy(base, UTC, 10**12)


def test_align_to_second_boundary_dst_fallback_early_and_delayed_wakeup() -> None:
    eastern = _UsEastern2026()

    async def noop_sleep(_delay: float) -> None:
        return None

    # Early wakeup 1 ms before DST fall-back must still advance to 01:00:00 EST (fold=1).
    before_fall = datetime(2026, 11, 1, 1, 59, 59, 500_000, tzinfo=eastern, fold=0)
    early_wakeup = datetime(2026, 11, 1, 1, 59, 59, 999_000, tzinfo=eastern, fold=0)
    early_aligned = asyncio.run(
        align_to_second_boundary(
            before_fall,
            sleeper=noop_sleep,
            now_provider=lambda: early_wakeup,
        )
    )
    assert early_aligned.astimezone(UTC) == datetime(2026, 11, 1, 6, 0, 0, tzinfo=UTC)
    assert (early_aligned.hour, early_aligned.minute, early_aligned.second, early_aligned.fold) == (
        1,
        0,
        0,
        1,
    )

    # Delayed wakeup crossing fall-back must use the later EST instant, not stale EDT target.
    before_end = datetime(2026, 11, 1, 1, 59, 58, 500_000, tzinfo=eastern, fold=0)
    delayed_wakeup = datetime(2026, 11, 1, 1, 0, 1, 200_000, tzinfo=eastern, fold=1)
    delayed_aligned = asyncio.run(
        align_to_second_boundary(
            before_end,
            sleeper=noop_sleep,
            now_provider=lambda: delayed_wakeup,
        )
    )
    assert delayed_aligned.astimezone(UTC) == datetime(2026, 11, 1, 6, 0, 1, tzinfo=UTC)
    assert (
        delayed_aligned.hour,
        delayed_aligned.minute,
        delayed_aligned.second,
        delayed_aligned.fold,
    ) == (1, 0, 1, 1)

    with pytest.raises(ValueError, match="timezone-aware"):
        asyncio.run(
            align_to_second_boundary(
                before_fall,
                sleeper=noop_sleep,
                now_provider=lambda: datetime(2026, 11, 1, 1, 0, 1),
            )
        )


def test_resolve_timezone_blank_and_format_drift_rejects_non_finite() -> None:
    system_offset = offset_seconds(resolve_timezone("system"))
    assert offset_seconds(resolve_timezone("")) == system_offset
    assert offset_seconds(resolve_timezone("   ")) == system_offset

    for bad in (float("nan"), float("inf"), float("-inf")):
        with pytest.raises(ValueError, match="finite"):
            format_drift(bad)
