"""Timezone and second-boundary helpers shared by the BLE drivers and CLI."""

from __future__ import annotations

import math
from collections.abc import Awaitable, Callable
from datetime import UTC, datetime, timedelta, timezone, tzinfo
from typing import Any

ZoneInfo: Any = None


def resolve_timezone(time_zone: str | None = None) -> tzinfo:
    """Resolve a fixed UTC offset or IANA timezone; None, blank, or 'system' use local time."""
    if time_zone is None or not time_zone.strip() or time_zone.strip().lower() == "system":
        return datetime.now().astimezone().tzinfo or UTC
    value = time_zone.strip()
    try:
        from ble_watch_timesync.analyzer import parse_tz_offset

        return timezone(timedelta(minutes=parse_tz_offset(value)))
    except ValueError as offset_error:
        from zoneinfo import ZoneInfo as _ZoneInfo
        from zoneinfo import ZoneInfoNotFoundError

        zone_cls = _ZoneInfo if ZoneInfo is None else ZoneInfo
        try:
            return zone_cls(value)
        except ZoneInfoNotFoundError as zone_error:
            message = f"Unknown timezone {value!r}; use an IANA name or UTC offset."
            if zone_error.args:
                message += " On Windows, install timezone data (tzdata) to use IANA zones."
            raise ValueError(message) from offset_error


def offset_seconds(value: datetime | tzinfo) -> int:
    """Return a timezone's UTC offset in whole seconds."""
    offset = value.utcoffset() if isinstance(value, datetime) else datetime.now(value).utcoffset()
    if offset is None:
        raise ValueError("Timezone must provide a UTC offset.")
    return int(offset.total_seconds())


def parse_at(value: str, time_zone: tzinfo) -> datetime:
    """Parse an ISO-8601 instant; interpret a timezone-naive value in time_zone."""
    try:
        result = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError as exc:
        raise ValueError(f"Invalid ISO-8601 datetime {value!r}.") from exc
    if result.tzinfo is None:
        return result.replace(tzinfo=time_zone)
    return result.astimezone(time_zone)


def apply_time_policy(
    value: datetime,
    time_zone: tzinfo,
    adjustment_seconds: int = 0,
) -> datetime:
    """Convert to the chosen timezone, then apply the watch-specific time adjustment."""
    if value.tzinfo is None:
        value = value.replace(tzinfo=time_zone)
    else:
        value = value.astimezone(time_zone)
    try:
        adjusted = value.astimezone(UTC) + timedelta(seconds=adjustment_seconds)
        return adjusted.astimezone(time_zone)
    except OverflowError as exc:
        raise ValueError(f"Offset seconds out of range: {adjustment_seconds}") from exc


def plan_second_boundary(value: datetime) -> float:
    """Return seconds until the next integer-second boundary."""
    if value.tzinfo is None:
        raise ValueError("value must be timezone-aware")
    if value.microsecond == 0:
        return 0.0
    return (1_000_000 - value.microsecond) / 1_000_000.0


async def align_to_second_boundary(
    value: datetime,
    sleeper: Callable[[float], Awaitable[None]] | None = None,
    now_provider: Callable[[], datetime] | None = None,
) -> datetime:
    """Wait for the next second and return ceil(value) (or newer second if delayed)."""
    delay = plan_second_boundary(value)
    if delay == 0.0:
        return value
    if sleeper is None:
        import asyncio

        sleeper = asyncio.sleep
    target_utc = value.astimezone(UTC).replace(microsecond=0) + timedelta(seconds=1)
    target = target_utc.astimezone(value.tzinfo)
    await sleeper(delay)
    if now_provider is not None:
        after = now_provider()
        if after.tzinfo is None:
            raise ValueError("now_provider must return a timezone-aware datetime")
        after_utc = after.astimezone(UTC).replace(microsecond=0)
        if after_utc > target_utc:
            return after_utc.astimezone(after.tzinfo)
    return target


def format_drift(seconds: float) -> str:
    """Format signed drift, where positive means the watch is fast."""
    if not math.isfinite(seconds):
        raise ValueError("Drift must be finite")
    if abs(seconds) < 0.05:
        return "0.0s"
    direction = "fast" if seconds > 0 else "slow"
    return f"{seconds:+.1f}s {direction}"
