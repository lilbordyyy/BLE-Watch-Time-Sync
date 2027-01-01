"""Offline BTSnoop time-sync packet analyzer and protocol draft generator."""

from __future__ import annotations

import binascii
import functools
import math
import re
import struct
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Literal

from ble_watch_timesync.drivers.sm_fit_dom3 import crc16_arc
from ble_watch_timesync.snoop import (
    UUID_CCCD,
    WRITE_OPCODES,
    GattHandleInfo,
    GattHandleMap,
    ParsedSnoop,
    parse_btsnoop_file_with_gatt,
)

CTS_SERVICE_UUID = "00001805-0000-1000-8000-00805f9b34fb"
CTS_CHAR_UUID = "00002a2b-0000-1000-8000-00805f9b34fb"
BATTERY_SERVICE_UUID = "0000180f-0000-1000-8000-00805f9b34fb"

MIN_YEAR = 2000
MAX_YEAR = 2100
_UNIX_EPOCH = datetime(1970, 1, 1, tzinfo=UTC)
_MIN_EPOCH = int(datetime(MIN_YEAR, 1, 1, tzinfo=UTC).timestamp())
_MAX_EPOCH = int(datetime(MAX_YEAR, 12, 31, 23, 59, 59, tzinfo=UTC).timestamp())
_MIN_TZ_MINUTES = -12 * 60
_MAX_TZ_MINUTES = 14 * 60

# Standard IANA/UTC offsets from UTC-12:00 through UTC+14:00 (including 30/45-min zones).
STANDARD_TZ_OFFSETS_MINUTES: tuple[int, ...] = tuple(
    sorted(
        {hour * 60 for hour in range(-12, 15)}
        | {
            -570,  # UTC-09:30
            -210,  # UTC-03:30
            210,  # UTC+03:30
            270,  # UTC+04:30
            330,  # UTC+05:30
            345,  # UTC+05:45
            390,  # UTC+06:30
            525,  # UTC+08:45
            570,  # UTC+09:30
            630,  # UTC+10:30
            765,  # UTC+12:45
            825,  # UTC+13:45
        }
    )
)

_BCD_DECODE: tuple[int, ...] = tuple(
    ((b >> 4) * 10 + (b & 0x0F)) if ((b >> 4) <= 9 and (b & 0x0F) <= 9) else -1
    for b in range(256)
)

_ASCII_COMPACT_RE = re.compile(
    rb"(?P<y>20\d{2}|2100)(?P<m>\d{2})(?P<d>\d{2})(?P<H>\d{2})(?P<M>\d{2})(?P<S>\d{2})"
)
_ASCII_ISO_RE = re.compile(
    rb"(?P<y>20\d{2}|2100)-(?P<m>\d{2})-(?P<d>\d{2})"
    rb"[T ](?P<H>\d{2}):(?P<M>\d{2}):(?P<S>\d{2})"
    rb"(?:\.(?P<frac>\d{1,6}))?"
    rb"(?P<tz>Z|z|[+-]\d{2}:?\d{2})?"
)
_TZ_OFFSET_RE = re.compile(r"^(?P<sign>[+-])(?P<h>\d{1,2})(?::?(?P<m>\d{2}))?$")

_ENCODING_BASE_SCORE: dict[str, int] = {
    "ascii_iso8601": 90,
    "ascii_ymdhms": 85,
    "uint16_be_ymdhms": 80,
    "uint16_le_ymdhms": 80,
    "uint8_y2k_ymdhms": 72,
    "bcd_y2k_ymdhms": 72,
    "uint32_le_epoch_utc": 55,
    "uint32_be_epoch_utc": 55,
    "uint32_le_epoch_local": 45,
    "uint32_be_epoch_local": 45,
}


_UINT16_BE = struct.Struct(">H")
_UINT16_LE = struct.Struct("<H")
_UINT32_BE = struct.Struct(">I")
_UINT32_LE = struct.Struct("<I")

_MAX_NEEDLE_MONTHS = 6
_MAX_NEEDLE_HI16 = 4
_ISO_PREFIX_RE_PART = rb"(?:20\d{2}|2100)-"
_ISO_PREFIX_RE = re.compile(_ISO_PREFIX_RE_PART)
_CCCD_ENABLE_PAYLOADS = (b"\x01\x00", b"\x02\x00")


def crc16_ccitt_false(data: bytes | bytearray | memoryview) -> int:
    """Compute CRC-16/CCITT-FALSE: poly 0x1021, init 0xFFFF, no reflect, no final XOR."""
    return binascii.crc_hqx(data, 0xFFFF)


def sum8(data: bytes | bytearray | memoryview) -> int:
    """Compute unsigned 8-bit modular sum (sum(data) & 0xFF)."""
    return sum(data) & 0xFF


def xor8(data: bytes | bytearray | memoryview) -> int:
    """Compute 8-bit XOR checksum across all bytes."""
    acc = 0
    for byte in data:
        acc ^= byte
    return acc


def parse_tz_offset(value: str) -> int:
    """Parse a timezone offset like '+06:00', '-05:00', '+5:30', '+6', 'UTC', or 'Z' to minutes."""
    text = value.strip()
    if not text:
        raise ValueError("Timezone offset cannot be empty.")
    upper = text.upper()
    if upper in {"UTC", "Z", "0", "+0", "-0"}:
        return 0
    if upper.startswith("UTC"):
        text = text[3:].strip()
        if not text:
            return 0

    match = _TZ_OFFSET_RE.match(text)
    if match is None:
        raise ValueError(
            f"Invalid timezone offset {value!r}; "
            "expected e.g. '+06:00', '-05:00', '+05:30', or 'UTC'."
        )
    sign = 1 if match.group("sign") == "+" else -1
    hours = int(match.group("h"))
    minutes = int(match.group("m")) if match.group("m") is not None else 0
    if minutes >= 60:
        raise ValueError(f"Invalid timezone offset minutes in {value!r}.")
    total_minutes = sign * (hours * 60 + minutes)
    if not (_MIN_TZ_MINUTES <= total_minutes <= _MAX_TZ_MINUTES):
        raise ValueError(f"Timezone offset out of range UTC-12:00..UTC+14:00: {value!r}.")
    return total_minutes


def format_tz_offset(minutes: int) -> str:
    """Format an integer minute offset as '+HH:MM' or '-HH:MM'."""
    sign = "+" if minutes >= 0 else "-"
    abs_min = abs(minutes)
    return f"{sign}{abs_min // 60:02d}:{abs_min % 60:02d}"


@dataclass(frozen=True, slots=True)
class ChecksumHint:
    """Detected checksum or CRC match covering a candidate packet's timestamp bytes."""

    algorithm: str
    endianness: Literal["BE", "LE", "N/A"]
    offset: int
    length: int
    data_start: int
    data_end: int
    value: int

    def format_short(self) -> str:
        """Return a concise single-line summary for CLI tables and Markdown drafts."""
        if self.length == 2:
            span = f"{self.offset}..{self.offset + 1}"
            return (
                f"{self.algorithm} ({self.endianness}) @{span} "
                f"over [{self.data_start}..{self.data_end - 1}]"
            )
        return f"{self.algorithm} @{self.offset} over [{self.data_start}..{self.data_end - 1}]"


@dataclass(frozen=True, slots=True)
class TimeCandidate:
    """Ranked candidate time-sync ATT write packet."""

    packet_index: int
    capture_utc: datetime
    opcode: int
    opcode_name: str
    handle: int
    service_uuid: str | None
    characteristic_uuid: str | None
    encoding: str
    byte_offset: int
    byte_length: int
    decoded_timestamp: datetime
    tz_offset_minutes: int
    delta_seconds: float
    payload: bytes
    checksum_hints: tuple[ChecksumHint, ...]
    score: int


@dataclass(frozen=True, slots=True)
class SnoopAnalysis:
    """Complete offline protocol analysis result for a BTSnoop capture."""

    source_name: str
    write_packets_analyzed: int
    tolerance_seconds: float
    tz_offset_minutes: int | None
    gatt_map: GattHandleMap
    candidates: tuple[TimeCandidate, ...]
    cccd_enabled_chars: tuple[tuple[str | None, str, int], ...] = ()


def detect_checksum_hints(
    payload: bytes,
    ts_offset: int,
    ts_length: int,
) -> tuple[ChecksumHint, ...]:
    """Detect CRC-16/ARC, CRC-16/CCITT-FALSE, sum8, or xor8 covering the timestamp bytes."""
    n = len(payload)
    ts_end = ts_offset + ts_length
    if n < 5 or ts_offset < 0 or ts_end > n:
        return ()

    hints: list[ChecksumHint] = []
    seen_keys: set[tuple[str, str, int]] = set()

    crc16_algos: tuple[tuple[str, Any], ...] = (
        ("CRC-16/ARC", crc16_arc),
        ("CRC-16/CCITT-FALSE", crc16_ccitt_false),
    )

    # 1) Trailing 2-byte CRC-16 covering payload[start : n - 2]
    if ts_end <= n - 2:
        field_pos = n - 2
        be_val = _UINT16_BE.unpack_from(payload, field_pos)[0]
        le_val = _UINT16_LE.unpack_from(payload, field_pos)[0]
        for algo_name, algo_fn in crc16_algos:
            matched_be = False
            matched_le = False
            for start in (0, 1, 2):
                if start > ts_offset or field_pos - start < 3:
                    continue
                crc_val = algo_fn(payload[start:field_pos])
                if not matched_be and crc_val == be_val:
                    matched_be = True
                    key = (algo_name, "BE", field_pos)
                    if key not in seen_keys:
                        seen_keys.add(key)
                        hints.append(
                            ChecksumHint(
                                algorithm=algo_name,
                                endianness="BE",
                                offset=field_pos,
                                length=2,
                                data_start=start,
                                data_end=field_pos,
                                value=be_val,
                            )
                        )
                if not matched_le and crc_val == le_val:
                    matched_le = True
                    key = (algo_name, "LE", field_pos)
                    if key not in seen_keys:
                        seen_keys.add(key)
                        hints.append(
                            ChecksumHint(
                                algorithm=algo_name,
                                endianness="LE",
                                offset=field_pos,
                                length=2,
                                data_start=start,
                                data_end=field_pos,
                                value=le_val,
                            )
                        )
                if matched_be and matched_le:
                    break

    # 2) Header-embedded 2-byte CRC-16 covering payload[field_pos + 2 : end] (e.g., SMA BLE v3)
    max_hdr_pos = min(ts_offset - 2, 8)
    for field_pos in range(0, max_hdr_pos + 1):
        data_start = field_pos + 2
        be_val = _UINT16_BE.unpack_from(payload, field_pos)[0]
        le_val = _UINT16_LE.unpack_from(payload, field_pos)[0]
        end_candidates = (n, n - 1) if ts_end <= n - 1 else (n,)
        for algo_name, algo_fn in crc16_algos:
            matched_be = False
            matched_le = False
            for data_end in end_candidates:
                if data_end - data_start < 3:
                    continue
                crc_val = algo_fn(payload[data_start:data_end])
                if not matched_be and crc_val == be_val:
                    matched_be = True
                    key = (algo_name, "BE", field_pos)
                    if key not in seen_keys:
                        seen_keys.add(key)
                        hints.append(
                            ChecksumHint(
                                algorithm=algo_name,
                                endianness="BE",
                                offset=field_pos,
                                length=2,
                                data_start=data_start,
                                data_end=data_end,
                                value=be_val,
                            )
                        )
                if not matched_le and crc_val == le_val:
                    matched_le = True
                    key = (algo_name, "LE", field_pos)
                    if key not in seen_keys:
                        seen_keys.add(key)
                        hints.append(
                            ChecksumHint(
                                algorithm=algo_name,
                                endianness="LE",
                                offset=field_pos,
                                length=2,
                                data_start=data_start,
                                data_end=data_end,
                                value=le_val,
                            )
                        )
                if matched_be and matched_le:
                    break

    # 3) Trailing 1-byte checksums (sum8 / xor8) covering payload[start : n - 1]
    has_trailing_crc16 = any(h.offset == n - 2 and h.length == 2 for h in hints)
    if ts_end <= n - 1 and not has_trailing_crc16:
        field_pos = n - 1
        stored_byte = payload[field_pos]
        for algo_name, algo_fn in (("sum8", sum8), ("xor8", xor8)):
            for start in (0, 1):
                if start > ts_offset or field_pos - start < 4:
                    continue
                if algo_fn(payload[start:field_pos]) == stored_byte:
                    hints.append(
                        ChecksumHint(
                            algorithm=algo_name,
                            endianness="N/A",
                            offset=field_pos,
                            length=1,
                            data_start=start,
                            data_end=field_pos,
                            value=stored_byte,
                        )
                    )
                    break

    return tuple(hints)


def _match_best_offset(
    raw_diff_seconds: float,
    offsets_minutes: Sequence[int],
    tolerance_seconds: float,
) -> tuple[int, float] | None:
    """Return (best_offset_minutes, abs_delta_seconds) within tolerance, or None."""
    if (
        raw_diff_seconds < _MIN_TZ_MINUTES * 60 - tolerance_seconds
        or raw_diff_seconds > _MAX_TZ_MINUTES * 60 + tolerance_seconds
    ):
        return None
    best_offset: int | None = None
    best_delta: float = tolerance_seconds + 1.0
    best_key: tuple[float, int, int] | None = None
    for offset_min in offsets_minutes:
        delta = abs(raw_diff_seconds - offset_min * 60)
        if delta <= tolerance_seconds:
            # Prefer smallest delta, then whole-hour offset, then offset closest to UTC.
            rank_key = (round(delta, 6), 0 if offset_min % 60 == 0 else 1, abs(offset_min))
            if best_key is None or rank_key < best_key:
                best_key = rank_key
                best_offset = offset_min
                best_delta = delta
    if best_offset is None:
        return None
    return best_offset, best_delta


def _try_datetime(
    year: int, month: int, day: int, hour: int, minute: int, second: int
) -> datetime | None:
    if not (
        MIN_YEAR <= year <= MAX_YEAR
        and 1 <= month <= 12
        and 1 <= day <= 31
        and 0 <= hour <= 23
        and 0 <= minute <= 59
        and 0 <= second <= 59
    ):
        return None
    try:
        return datetime(year, month, day, hour, minute, second)
    except ValueError:
        return None


def _score_candidate(
    *,
    encoding: str,
    delta_seconds: float,
    tolerance_seconds: float,
    tz_offset_minutes: int,
    checksum_hints: tuple[ChecksumHint, ...],
    gatt_info: GattHandleInfo | None,
    payload: bytes,
    byte_offset: int,
    decoded_timestamp: datetime,
) -> int:
    score = _ENCODING_BASE_SCORE.get(encoding, 50)
    if delta_seconds <= 2.0:
        score += 20
    elif delta_seconds <= 10.0:
        score += 14
    elif delta_seconds <= 30.0:
        score += 8
    elif tolerance_seconds > 0:
        score += max(0, int(6 * (1.0 - delta_seconds / tolerance_seconds)))

    if any(hint.length == 2 for hint in checksum_hints):
        score += 25
    elif checksum_hints:
        score += 8

    if gatt_info is not None:
        if gatt_info.uuid == CTS_CHAR_UUID:
            score += 30
        elif gatt_info.uuid != UUID_CCCD:
            score += 5

    # Standard BLE CTS layout bonus: 10-byte payload starting with uint16 LE YMDHMS + ISO weekday.
    if (
        encoding == "uint16_le_ymdhms"
        and byte_offset == 0
        and len(payload) == 10
        and payload[7] == decoded_timestamp.isoweekday()
    ):
        score += 10

    if tz_offset_minutes % 60 == 0:
        score += 2

    return score


@dataclass(frozen=True, slots=True)
class _WindowPlan:
    """Cached multi-encoding byte-needle plan for a reachable (year/month, hi16) window."""

    be3_needles: tuple[tuple[bytes, int, int], ...] | None
    le3_needles: tuple[tuple[bytes, int, int], ...] | None
    y2k2_needles: tuple[tuple[bytes, int, int], ...] | None
    bcd2_needles: tuple[tuple[bytes, int, int], ...] | None
    ascii_compact_needles: tuple[bytes, ...] | None
    valid_y_be: frozenset[int]
    valid_y_le: frozenset[int]
    y_be_hi_set: frozenset[int]
    y_le_lo_set: frozenset[int]
    valid_y2k: frozenset[int]
    valid_bcd_y: frozenset[int]
    epoch_hi_needles: tuple[tuple[bytes, bytes], ...] | None
    prefilter_re: re.Pattern[bytes] | None


def _month_bounds(epoch_sec: int) -> tuple[int, int, int, int]:
    """Return (year, month, month_start_epoch, next_month_start_epoch) for epoch_sec."""
    dt = _UNIX_EPOCH + timedelta(seconds=epoch_sec)
    year = dt.year
    month = dt.month
    start_sec = int((datetime(year, month, 1, tzinfo=UTC) - _UNIX_EPOCH).total_seconds())
    next_year, next_month = (year + 1, 1) if month == 12 else (year, month + 1)
    end_sec = int((datetime(next_year, next_month, 1, tzinfo=UTC) - _UNIX_EPOCH).total_seconds())
    return year, month, start_sec, end_sec


@functools.lru_cache(maxsize=64)
def _build_window_plan(
    ym_range: tuple[int, int, int, int] | None,
    hi16_range: tuple[int, int] | None,
) -> _WindowPlan:
    """Compile cached byte needles and a unified C-level prefilter regex for a time window."""
    be3_needles: tuple[tuple[bytes, int, int], ...] | None
    le3_needles: tuple[tuple[bytes, int, int], ...] | None
    y2k2_needles: tuple[tuple[bytes, int, int], ...] | None
    bcd2_needles: tuple[tuple[bytes, int, int], ...] | None
    ascii_compact_needles: tuple[bytes, ...] | None
    valid_y_be: frozenset[int] = frozenset()
    valid_y_le: frozenset[int] = frozenset()
    y_be_hi_set: frozenset[int] = frozenset()
    y_le_lo_set: frozenset[int] = frozenset()
    valid_y2k: frozenset[int] = frozenset()
    valid_bcd_y: frozenset[int] = frozenset()

    use_ym_needles = True
    if ym_range is None:
        be3_needles = ()
        le3_needles = ()
        y2k2_needles = ()
        bcd2_needles = ()
        ascii_compact_needles = ()
    else:
        y0, m0, y1, m1 = ym_range
        month_count = (y1 - y0) * 12 + (m1 - m0) + 1
        if month_count <= _MAX_NEEDLE_MONTHS:
            be3_list: list[tuple[bytes, int, int]] = []
            le3_list: list[tuple[bytes, int, int]] = []
            y2k2_list: list[tuple[bytes, int, int]] = []
            bcd2_list: list[tuple[bytes, int, int]] = []
            asc_list: list[bytes] = []
            yr, mo = y0, m0
            while (yr, mo) <= (y1, m1):
                be3_list.append((bytes((yr >> 8, yr & 0xFF, mo)), yr, mo))
                le3_list.append((bytes((yr & 0xFF, yr >> 8, mo)), yr, mo))
                y2k = yr - 2000
                if 0 <= y2k <= 100:
                    y2k2_list.append((bytes((y2k, mo)), yr, mo))
                    if y2k <= 99:
                        bcd_y = ((y2k // 10) << 4) | (y2k % 10)
                        bcd_m = ((mo // 10) << 4) | (mo % 10)
                        bcd2_list.append((bytes((bcd_y, bcd_m)), yr, mo))
                asc_list.append(f"{yr:04d}{mo:02d}".encode("ascii"))
                if mo == 12:
                    yr += 1
                    mo = 1
                else:
                    mo += 1
            be3_needles = tuple(be3_list)
            le3_needles = tuple(le3_list)
            y2k2_needles = tuple(y2k2_list)
            bcd2_needles = tuple(bcd2_list)
            ascii_compact_needles = tuple(asc_list)
        else:
            use_ym_needles = False
            be3_needles = None
            le3_needles = None
            y2k2_needles = None
            bcd2_needles = None
            ascii_compact_needles = None
            years = range(y0, y1 + 1)
            valid_y_be = frozenset(years)
            valid_y_le = valid_y_be
            y_be_hi_set = frozenset(y >> 8 for y in valid_y_be)
            y_le_lo_set = frozenset(y & 0xFF for y in valid_y_le)
            valid_y2k = frozenset(y - 2000 for y in years if 0 <= y - 2000 <= 100)
            valid_bcd_y = frozenset(
                (((y - 2000) // 10) << 4) | ((y - 2000) % 10)
                for y in years
                if 0 <= y - 2000 <= 99
            )

    use_epoch_needles = True
    if hi16_range is None:
        epoch_hi_needles: tuple[tuple[bytes, bytes], ...] | None = ()
    else:
        hi_min, hi_max = hi16_range
        if hi_max - hi_min <= _MAX_NEEDLE_HI16:
            epoch_hi_needles = tuple(
                (_UINT16_BE.pack(hi16), _UINT16_LE.pack(hi16))
                for hi16 in range(hi_min, hi_max + 1)
            )
        else:
            epoch_hi_needles = None
            use_epoch_needles = False

    prefilter_re: re.Pattern[bytes] | None = None
    if use_ym_needles and use_epoch_needles:
        seen_literals: set[bytes] = set()
        regex_parts: list[bytes] = []
        for ndl_group in (
            be3_needles or (),
            le3_needles or (),
            y2k2_needles or (),
            bcd2_needles or (),
        ):
            for ndl, _yr, _mo in ndl_group:
                if ndl not in seen_literals:
                    seen_literals.add(ndl)
                    regex_parts.append(re.escape(ndl))
        for be_prefix, le_suffix in epoch_hi_needles or ():
            if be_prefix not in seen_literals:
                seen_literals.add(be_prefix)
                regex_parts.append(re.escape(be_prefix))
            if le_suffix not in seen_literals:
                seen_literals.add(le_suffix)
                regex_parts.append(re.escape(le_suffix))
        for asc_ndl in ascii_compact_needles or ():
            if asc_ndl not in seen_literals:
                seen_literals.add(asc_ndl)
                regex_parts.append(re.escape(asc_ndl))
        regex_parts.append(_ISO_PREFIX_RE_PART)
        prefilter_re = re.compile(b"|".join(regex_parts))

    return _WindowPlan(
        be3_needles=be3_needles,
        le3_needles=le3_needles,
        y2k2_needles=y2k2_needles,
        bcd2_needles=bcd2_needles,
        ascii_compact_needles=ascii_compact_needles,
        valid_y_be=valid_y_be,
        valid_y_le=valid_y_le,
        y_be_hi_set=y_be_hi_set,
        y_le_lo_set=y_le_lo_set,
        valid_y2k=valid_y2k,
        valid_bcd_y=valid_bcd_y,
        epoch_hi_needles=epoch_hi_needles,
        prefilter_re=prefilter_re,
    )


def _find_packet_matches(
    *,
    packet_index: int,
    capture_utc: datetime,
    opcode: int,
    opcode_name: str,
    handle: int,
    payload: bytes,
    gatt_info: GattHandleInfo | None,
    wall_offsets: Sequence[int],
    epoch_offsets: Sequence[int],
    tolerance_seconds: float,
    plan: _WindowPlan | None = None,
    pkt_epoch: float | None = None,
    epoch_min: int | None = None,
    epoch_max: int | None = None,
) -> list[TimeCandidate]:
    n = len(payload)
    if n < 4 or not (MIN_YEAR <= capture_utc.year <= MAX_YEAR):
        return []

    if pkt_epoch is None:
        pkt_epoch = capture_utc.timestamp()

    if epoch_min is None or epoch_max is None:
        min_ep_off = min(epoch_offsets)
        max_ep_off = max(epoch_offsets)
        epoch_min = max(_MIN_EPOCH, math.floor(pkt_epoch + min_ep_off * 60 - tolerance_seconds))
        epoch_max = min(_MAX_EPOCH, math.ceil(pkt_epoch + max_ep_off * 60 + tolerance_seconds))

    if plan is None:
        min_wall_off = min(wall_offsets)
        max_wall_off = max(wall_offsets)
        lo_clamped = max(
            _MIN_EPOCH, math.floor(pkt_epoch + min_wall_off * 60 - tolerance_seconds) - 1
        )
        hi_clamped = min(
            _MAX_EPOCH, math.ceil(pkt_epoch + max_wall_off * 60 + tolerance_seconds) + 1
        )
        if lo_clamped <= hi_clamped:
            y0, m0, _, _ = _month_bounds(lo_clamped)
            y1, m1, _, _ = _month_bounds(hi_clamped)
            ym_range: tuple[int, int, int, int] | None = (y0, m0, y1, m1)
        else:
            ym_range = None
        hi16_range = (epoch_min >> 16, epoch_max >> 16) if epoch_min <= epoch_max else None
        plan = _build_window_plan(ym_range, hi16_range)
        if plan.prefilter_re is not None and plan.prefilter_re.search(payload) is None:
            return []

    raw_matches: list[TimeCandidate] = []

    def _add_candidate(
        encoding: str,
        byte_offset: int,
        byte_length: int,
        decoded_ts: datetime,
        tz_min: int,
        delta_sec: float,
    ) -> None:
        hints = detect_checksum_hints(payload, byte_offset, byte_length)
        score = _score_candidate(
            encoding=encoding,
            delta_seconds=delta_sec,
            tolerance_seconds=tolerance_seconds,
            tz_offset_minutes=tz_min,
            checksum_hints=hints,
            gatt_info=gatt_info,
            payload=payload,
            byte_offset=byte_offset,
            decoded_timestamp=decoded_ts,
        )
        raw_matches.append(
            TimeCandidate(
                packet_index=packet_index,
                capture_utc=capture_utc,
                opcode=opcode,
                opcode_name=opcode_name,
                handle=handle,
                service_uuid=gatt_info.service_uuid if gatt_info else None,
                characteristic_uuid=gatt_info.uuid if gatt_info else None,
                encoding=encoding,
                byte_offset=byte_offset,
                byte_length=byte_length,
                decoded_timestamp=decoded_ts,
                tz_offset_minutes=tz_min,
                delta_seconds=round(delta_sec, 3),
                payload=payload,
                checksum_hints=hints,
                score=score,
            )
        )

    # 1) uint16 BE / LE Y M D h m s (7 bytes)
    if n >= 7:
        if plan.be3_needles is not None:
            end_7 = n - 4
            for ndl, yr, mo in plan.be3_needles:
                pos = payload.find(ndl, 0, end_7)
                while pos != -1:
                    d = payload[pos + 3]
                    hh = payload[pos + 4]
                    mi = payload[pos + 5]
                    ss = payload[pos + 6]
                    if 1 <= d <= 31 and hh <= 23 and mi <= 59 and ss <= 59:
                        dt_be = _try_datetime(yr, mo, d, hh, mi, ss)
                        if dt_be is not None:
                            diff = (dt_be.replace(tzinfo=UTC) - capture_utc).total_seconds()
                            matched = _match_best_offset(diff, wall_offsets, tolerance_seconds)
                            if matched is not None:
                                tz_min, delta = matched
                                _add_candidate(
                                    "uint16_be_ymdhms",
                                    pos,
                                    7,
                                    dt_be.replace(tzinfo=timezone(timedelta(minutes=tz_min))),
                                    tz_min,
                                    delta,
                                )
                    pos = payload.find(ndl, pos + 1, end_7)
            for ndl, yr, mo in plan.le3_needles or ():
                pos = payload.find(ndl, 0, end_7)
                while pos != -1:
                    d = payload[pos + 3]
                    hh = payload[pos + 4]
                    mi = payload[pos + 5]
                    ss = payload[pos + 6]
                    if 1 <= d <= 31 and hh <= 23 and mi <= 59 and ss <= 59:
                        dt_le = _try_datetime(yr, mo, d, hh, mi, ss)
                        if dt_le is not None:
                            diff = (dt_le.replace(tzinfo=UTC) - capture_utc).total_seconds()
                            matched = _match_best_offset(diff, wall_offsets, tolerance_seconds)
                            if matched is not None:
                                tz_min, delta = matched
                                _add_candidate(
                                    "uint16_le_ymdhms",
                                    pos,
                                    7,
                                    dt_le.replace(tzinfo=timezone(timedelta(minutes=tz_min))),
                                    tz_min,
                                    delta,
                                )
                    pos = payload.find(ndl, pos + 1, end_7)
        elif plan.valid_y_be:
            y_be_hi_set = plan.y_be_hi_set
            y_le_lo_set = plan.y_le_lo_set
            valid_y_be = plan.valid_y_be
            valid_y_le = plan.valid_y_le
            for i in range(n - 6):
                b0 = payload[i]
                b1 = payload[i + 1]
                is_be_cand = b0 in y_be_hi_set and ((b0 << 8) | b1) in valid_y_be
                is_le_cand = b0 in y_le_lo_set and (b0 | (b1 << 8)) in valid_y_le
                if not (is_be_cand or is_le_cand):
                    continue
                m, d, hh, mi, ss = (
                    payload[i + 2],
                    payload[i + 3],
                    payload[i + 4],
                    payload[i + 5],
                    payload[i + 6],
                )
                if not (1 <= m <= 12 and 1 <= d <= 31 and hh <= 23 and mi <= 59 and ss <= 59):
                    continue
                if is_be_cand:
                    dt_be = _try_datetime((b0 << 8) | b1, m, d, hh, mi, ss)
                    if dt_be is not None:
                        diff = (dt_be.replace(tzinfo=UTC) - capture_utc).total_seconds()
                        matched = _match_best_offset(diff, wall_offsets, tolerance_seconds)
                        if matched is not None:
                            tz_min, delta = matched
                            _add_candidate(
                                "uint16_be_ymdhms",
                                i,
                                7,
                                dt_be.replace(tzinfo=timezone(timedelta(minutes=tz_min))),
                                tz_min,
                                delta,
                            )
                if is_le_cand:
                    dt_le = _try_datetime(b0 | (b1 << 8), m, d, hh, mi, ss)
                    if dt_le is not None:
                        diff = (dt_le.replace(tzinfo=UTC) - capture_utc).total_seconds()
                        matched = _match_best_offset(diff, wall_offsets, tolerance_seconds)
                        if matched is not None:
                            tz_min, delta = matched
                            _add_candidate(
                                "uint16_le_ymdhms",
                                i,
                                7,
                                dt_le.replace(tzinfo=timezone(timedelta(minutes=tz_min))),
                                tz_min,
                                delta,
                            )

    # 2) year-2000 uint8 Y M D h m s (6 bytes) and BCD YY MM DD HH mm ss (6 bytes)
    if n >= 6:
        if plan.y2k2_needles is not None:
            end_6 = n - 4
            for ndl, yr, mo in plan.y2k2_needles:
                pos = payload.find(ndl, 0, end_6)
                while pos != -1:
                    d = payload[pos + 2]
                    hh = payload[pos + 3]
                    mi = payload[pos + 4]
                    ss = payload[pos + 5]
                    if 1 <= d <= 31 and hh <= 23 and mi <= 59 and ss <= 59:
                        dt_y2k = _try_datetime(yr, mo, d, hh, mi, ss)
                        if dt_y2k is not None:
                            diff = (dt_y2k.replace(tzinfo=UTC) - capture_utc).total_seconds()
                            matched = _match_best_offset(diff, wall_offsets, tolerance_seconds)
                            if matched is not None:
                                tz_min, delta = matched
                                _add_candidate(
                                    "uint8_y2k_ymdhms",
                                    pos,
                                    6,
                                    dt_y2k.replace(tzinfo=timezone(timedelta(minutes=tz_min))),
                                    tz_min,
                                    delta,
                                )
                    pos = payload.find(ndl, pos + 1, end_6)
            for ndl, yr, mo in plan.bcd2_needles or ():
                pos = payload.find(ndl, 0, end_6)
                while pos != -1:
                    d = _BCD_DECODE[payload[pos + 2]]
                    hh = _BCD_DECODE[payload[pos + 3]]
                    mi = _BCD_DECODE[payload[pos + 4]]
                    ss = _BCD_DECODE[payload[pos + 5]]
                    if 1 <= d <= 31 and 0 <= hh <= 23 and 0 <= mi <= 59 and 0 <= ss <= 59:
                        dt_bcd = _try_datetime(yr, mo, d, hh, mi, ss)
                        if dt_bcd is not None:
                            diff = (dt_bcd.replace(tzinfo=UTC) - capture_utc).total_seconds()
                            matched = _match_best_offset(diff, wall_offsets, tolerance_seconds)
                            if matched is not None:
                                tz_min, delta = matched
                                _add_candidate(
                                    "bcd_y2k_ymdhms",
                                    pos,
                                    6,
                                    dt_bcd.replace(tzinfo=timezone(timedelta(minutes=tz_min))),
                                    tz_min,
                                    delta,
                                )
                    pos = payload.find(ndl, pos + 1, end_6)
        elif plan.valid_y2k or plan.valid_bcd_y:
            valid_y2k = plan.valid_y2k
            valid_bcd_y = plan.valid_bcd_y
            for i in range(n - 5):
                b0 = payload[i]
                is_y2k = b0 in valid_y2k
                is_bcd = b0 in valid_bcd_y
                if not (is_y2k or is_bcd):
                    continue
                b1, b2, b3, b4, b5 = (
                    payload[i + 1],
                    payload[i + 2],
                    payload[i + 3],
                    payload[i + 4],
                    payload[i + 5],
                )
                if (
                    is_y2k
                    and 1 <= b1 <= 12
                    and 1 <= b2 <= 31
                    and b3 <= 23
                    and b4 <= 59
                    and b5 <= 59
                ):
                    dt_y2k = _try_datetime(2000 + b0, b1, b2, b3, b4, b5)
                    if dt_y2k is not None:
                        diff = (dt_y2k.replace(tzinfo=UTC) - capture_utc).total_seconds()
                        matched = _match_best_offset(diff, wall_offsets, tolerance_seconds)
                        if matched is not None:
                            tz_min, delta = matched
                            _add_candidate(
                                "uint8_y2k_ymdhms",
                                i,
                                6,
                                dt_y2k.replace(tzinfo=timezone(timedelta(minutes=tz_min))),
                                tz_min,
                                delta,
                            )
                if is_bcd:
                    d0 = _BCD_DECODE[b0]
                    d1 = _BCD_DECODE[b1]
                    d2 = _BCD_DECODE[b2]
                    d3 = _BCD_DECODE[b3]
                    d4 = _BCD_DECODE[b4]
                    d5 = _BCD_DECODE[b5]
                    if (
                        d0 >= 0
                        and 1 <= d1 <= 12
                        and 1 <= d2 <= 31
                        and 0 <= d3 <= 23
                        and 0 <= d4 <= 59
                        and 0 <= d5 <= 59
                    ):
                        dt_bcd = _try_datetime(2000 + d0, d1, d2, d3, d4, d5)
                        if dt_bcd is not None:
                            diff = (dt_bcd.replace(tzinfo=UTC) - capture_utc).total_seconds()
                            matched = _match_best_offset(diff, wall_offsets, tolerance_seconds)
                            if matched is not None:
                                tz_min, delta = matched
                                _add_candidate(
                                    "bcd_y2k_ymdhms",
                                    i,
                                    6,
                                    dt_bcd.replace(tzinfo=timezone(timedelta(minutes=tz_min))),
                                    tz_min,
                                    delta,
                                )

    # 3) uint32 LE / BE Unix epoch seconds (UTC and local-shifted)
    if epoch_min <= epoch_max:
        if plan.epoch_hi_needles is not None:
            end_be = n - 2
            for be_prefix, le_suffix in plan.epoch_hi_needles:
                pos = payload.find(be_prefix, 0, end_be)
                while pos != -1:
                    val_be = _UINT32_BE.unpack_from(payload, pos)[0]
                    if epoch_min <= val_be <= epoch_max:
                        matched = _match_best_offset(
                            val_be - pkt_epoch, epoch_offsets, tolerance_seconds
                        )
                        if matched is not None:
                            tz_min, delta = matched
                            enc = "uint32_be_epoch_utc" if tz_min == 0 else "uint32_be_epoch_local"
                            decoded = (_UNIX_EPOCH + timedelta(seconds=val_be)).replace(
                                tzinfo=timezone(timedelta(minutes=tz_min))
                            )
                            _add_candidate(enc, pos, 4, decoded, tz_min, delta)
                    pos = payload.find(be_prefix, pos + 1, end_be)

                pos = payload.find(le_suffix, 2, n)
                while pos != -1:
                    start = pos - 2
                    val_le = _UINT32_LE.unpack_from(payload, start)[0]
                    if epoch_min <= val_le <= epoch_max:
                        matched = _match_best_offset(
                            val_le - pkt_epoch, epoch_offsets, tolerance_seconds
                        )
                        if matched is not None:
                            tz_min, delta = matched
                            enc = "uint32_le_epoch_utc" if tz_min == 0 else "uint32_le_epoch_local"
                            decoded = (_UNIX_EPOCH + timedelta(seconds=val_le)).replace(
                                tzinfo=timezone(timedelta(minutes=tz_min))
                            )
                            _add_candidate(enc, start, 4, decoded, tz_min, delta)
                    pos = payload.find(le_suffix, pos + 1, n)
        else:
            unpack_u32_le = _UINT32_LE.unpack_from
            unpack_u32_be = _UINT32_BE.unpack_from
            for i in range(n - 3):
                val_le = unpack_u32_le(payload, i)[0]
                if epoch_min <= val_le <= epoch_max:
                    matched = _match_best_offset(
                        val_le - pkt_epoch, epoch_offsets, tolerance_seconds
                    )
                    if matched is not None:
                        tz_min, delta = matched
                        enc = "uint32_le_epoch_utc" if tz_min == 0 else "uint32_le_epoch_local"
                        decoded = (_UNIX_EPOCH + timedelta(seconds=val_le)).replace(
                            tzinfo=timezone(timedelta(minutes=tz_min))
                        )
                        _add_candidate(enc, i, 4, decoded, tz_min, delta)

                val_be = unpack_u32_be(payload, i)[0]
                if epoch_min <= val_be <= epoch_max:
                    matched = _match_best_offset(
                        val_be - pkt_epoch, epoch_offsets, tolerance_seconds
                    )
                    if matched is not None:
                        tz_min, delta = matched
                        enc = "uint32_be_epoch_utc" if tz_min == 0 else "uint32_be_epoch_local"
                        decoded = (_UNIX_EPOCH + timedelta(seconds=val_be)).replace(
                            tzinfo=timezone(timedelta(minutes=tz_min))
                        )
                        _add_candidate(enc, i, 4, decoded, tz_min, delta)

    # 4) ASCII ISO-8601
    if n >= 19 and _ISO_PREFIX_RE.search(payload) is not None:
        for match in _ASCII_ISO_RE.finditer(payload):
            dt_iso = _try_datetime(
                int(match.group("y")),
                int(match.group("m")),
                int(match.group("d")),
                int(match.group("H")),
                int(match.group("M")),
                int(match.group("S")),
            )
            if dt_iso is None:
                continue
            tz_raw = match.group("tz")
            if tz_raw is not None:
                try:
                    tz_min = parse_tz_offset(tz_raw.decode("ascii"))
                except ValueError:
                    continue
                decoded_aware = dt_iso.replace(tzinfo=timezone(timedelta(minutes=tz_min)))
                delta = abs((decoded_aware.astimezone(UTC) - capture_utc).total_seconds())
                if delta <= tolerance_seconds:
                    _add_candidate(
                        "ascii_iso8601",
                        match.start(),
                        match.end() - match.start(),
                        decoded_aware,
                        tz_min,
                        delta,
                    )
            else:
                diff = (dt_iso.replace(tzinfo=UTC) - capture_utc).total_seconds()
                matched = _match_best_offset(diff, wall_offsets, tolerance_seconds)
                if matched is not None:
                    tz_min, delta = matched
                    _add_candidate(
                        "ascii_iso8601",
                        match.start(),
                        match.end() - match.start(),
                        dt_iso.replace(tzinfo=timezone(timedelta(minutes=tz_min))),
                        tz_min,
                        delta,
                    )

    # 5) ASCII compact YYYYMMDDHHMMSS (14 bytes)
    if n >= 14:
        has_compact_prefix = (
            any(ndl in payload for ndl in plan.ascii_compact_needles)
            if plan.ascii_compact_needles is not None
            else (b"20" in payload or b"2100" in payload)
        )
        if has_compact_prefix:
            for match in _ASCII_COMPACT_RE.finditer(payload):
                dt_ascii = _try_datetime(
                    int(match.group("y")),
                    int(match.group("m")),
                    int(match.group("d")),
                    int(match.group("H")),
                    int(match.group("M")),
                    int(match.group("S")),
                )
                if dt_ascii is None:
                    continue
                diff = (dt_ascii.replace(tzinfo=UTC) - capture_utc).total_seconds()
                matched = _match_best_offset(diff, wall_offsets, tolerance_seconds)
                if matched is not None:
                    tz_min, delta = matched
                    _add_candidate(
                        "ascii_ymdhms",
                        match.start(),
                        14,
                        dt_ascii.replace(tzinfo=timezone(timedelta(minutes=tz_min))),
                        tz_min,
                        delta,
                    )

    if len(raw_matches) <= 1:
        return raw_matches

    # Deduplicate overlapping byte spans within the same packet, keeping highest-ranked match.
    raw_matches.sort(
        key=lambda c: (-c.score, c.delta_seconds, -c.byte_length, c.byte_offset, c.encoding)
    )
    selected: list[TimeCandidate] = []
    for cand in raw_matches:
        c_start = cand.byte_offset
        c_end = cand.byte_offset + cand.byte_length
        overlaps = any(
            not (c_end <= prev.byte_offset or c_start >= prev.byte_offset + prev.byte_length)
            for prev in selected
        )
        if not overlaps:
            selected.append(cand)
    return selected


def analyze_snoop_packets(
    parsed: ParsedSnoop,
    *,
    source_name: str = "btsnoop_hci.log",
    tz_offset_minutes: int | None = None,
    tolerance_seconds: float = 120.0,
    gatt_map: GattHandleMap | None = None,
) -> SnoopAnalysis:
    """Analyze ATT write packets from a ParsedSnoop to rank candidate time-sync frames."""
    if not math.isfinite(tolerance_seconds) or tolerance_seconds < 0:
        raise ValueError("tolerance_seconds must be a finite number 0 or greater.")

    effective_gatt = gatt_map if gatt_map is not None else parsed.gatt_map
    wall_offsets: tuple[int, ...] = (
        (tz_offset_minutes,) if tz_offset_minutes is not None else STANDARD_TZ_OFFSETS_MINUTES
    )
    if tz_offset_minutes is not None:
        epoch_offsets: tuple[int, ...] = (
            (0,) if tz_offset_minutes == 0 else (0, tz_offset_minutes)
        )
    else:
        epoch_offsets = STANDARD_TZ_OFFSETS_MINUTES

    wall_lo_delta = min(wall_offsets) * 60 - tolerance_seconds
    wall_hi_delta = max(wall_offsets) * 60 + tolerance_seconds
    ep_lo_delta = min(epoch_offsets) * 60 - tolerance_seconds
    ep_hi_delta = max(epoch_offsets) * 60 + tolerance_seconds

    candidates: list[TimeCandidate] = []
    cccd_enabled: list[tuple[str | None, str, int]] = []
    seen_cccd: set[tuple[str | None, str, int]] = set()
    writes_analyzed = 0

    conn_handles = parsed.packet_conn_handles
    conn_handles_len = len(conn_handles)
    write_opcodes = WRITE_OPCODES
    cccd_payloads = _CCCD_ENABLE_PAYLOADS
    floor = math.floor
    ceil = math.ceil

    cached_lo_start = 1
    cached_lo_end = 0
    cached_hi_start = 1
    cached_hi_end = 0
    cached_ym_range: tuple[int, int, int, int] | None = None
    cached_plan_key: tuple[tuple[int, int, int, int] | None, tuple[int, int] | None] | None = None
    cached_plan: _WindowPlan | None = None
    cached_prefilter_search: Any = None
    plan_valid_lo = 1.0
    plan_valid_hi = 0.0

    for idx, pkt in enumerate(parsed.packets):
        if pkt.opcode not in write_opcodes or pkt.direction != "TX":
            continue
        writes_analyzed += 1
        payload = pkt.payload
        payload_len = len(payload)

        if payload_len == 2 and payload in cccd_payloads:
            conn_h = conn_handles[idx] if idx < conn_handles_len else None
            gatt_info = effective_gatt.resolve(pkt.handle, conn_handle=conn_h)
            if (
                gatt_info is not None
                and gatt_info.uuid == UUID_CCCD
                and gatt_info.parent_char_uuid is not None
            ):
                cccd_entry = (gatt_info.service_uuid, gatt_info.parent_char_uuid, pkt.handle)
                if cccd_entry not in seen_cccd:
                    seen_cccd.add(cccd_entry)
                    cccd_enabled.append(cccd_entry)
            continue

        if payload_len < 4:
            continue
        capture_utc = pkt.timestamp
        if not (MIN_YEAR <= capture_utc.year <= MAX_YEAR):
            continue

        pkt_epoch = capture_utc.timestamp()
        if plan_valid_lo <= pkt_epoch < plan_valid_hi:
            if cached_prefilter_search(payload) is None:
                continue
            epoch_min = max(_MIN_EPOCH, floor(pkt_epoch + ep_lo_delta))
            epoch_max = min(_MAX_EPOCH, ceil(pkt_epoch + ep_hi_delta))
        else:
            lo_clamped = max(_MIN_EPOCH, floor(pkt_epoch + wall_lo_delta) - 1)
            hi_clamped = min(_MAX_EPOCH, ceil(pkt_epoch + wall_hi_delta) + 1)
            if lo_clamped <= hi_clamped:
                if not (
                    cached_lo_start <= lo_clamped < cached_lo_end
                    and cached_hi_start <= hi_clamped < cached_hi_end
                ):
                    y0, m0, cached_lo_start, cached_lo_end = _month_bounds(lo_clamped)
                    y1, m1, cached_hi_start, cached_hi_end = _month_bounds(hi_clamped)
                    cached_ym_range = (y0, m0, y1, m1)
                ym_range: tuple[int, int, int, int] | None = cached_ym_range
            else:
                ym_range = None

            epoch_min = max(_MIN_EPOCH, floor(pkt_epoch + ep_lo_delta))
            epoch_max = min(_MAX_EPOCH, ceil(pkt_epoch + ep_hi_delta))
            hi16_range = (epoch_min >> 16, epoch_max >> 16) if epoch_min <= epoch_max else None

            plan_key = (ym_range, hi16_range)
            if plan_key != cached_plan_key or cached_plan is None:
                cached_plan = _build_window_plan(ym_range, hi16_range)
                cached_plan_key = plan_key
                cached_prefilter_search = (
                    cached_plan.prefilter_re.search
                    if cached_plan.prefilter_re is not None
                    else None
                )

            if (
                ym_range is not None
                and hi16_range is not None
                and cached_prefilter_search is not None
            ):
                hi_min, hi_max = hi16_range
                plan_valid_lo = max(
                    cached_lo_start + 2 - wall_lo_delta,
                    cached_hi_start - wall_hi_delta,
                    (hi_min << 16) + 1 - ep_lo_delta,
                    (hi_max << 16) + 1 - ep_hi_delta,
                )
                plan_valid_hi = min(
                    cached_lo_end - 2 - wall_lo_delta,
                    cached_hi_end - 2 - wall_hi_delta,
                    ((hi_min + 1) << 16) - 1 - ep_lo_delta,
                    ((hi_max + 1) << 16) - 1 - ep_hi_delta,
                )
            else:
                plan_valid_lo = 1.0
                plan_valid_hi = 0.0

            if cached_prefilter_search is not None and cached_prefilter_search(payload) is None:
                continue

        conn_h = conn_handles[idx] if idx < conn_handles_len else None
        gatt_info = effective_gatt.resolve(pkt.handle, conn_handle=conn_h)
        matches = _find_packet_matches(
            packet_index=pkt.index,
            capture_utc=capture_utc,
            opcode=pkt.opcode,
            opcode_name=pkt.opcode_name,
            handle=pkt.handle,
            payload=payload,
            gatt_info=gatt_info,
            wall_offsets=wall_offsets,
            epoch_offsets=epoch_offsets,
            tolerance_seconds=tolerance_seconds,
            plan=cached_plan,
            pkt_epoch=pkt_epoch,
            epoch_min=epoch_min,
            epoch_max=epoch_max,
        )
        if matches:
            candidates.extend(matches)

    candidates.sort(
        key=lambda c: (-c.score, c.delta_seconds, c.packet_index, c.byte_offset, c.encoding)
    )

    return SnoopAnalysis(
        source_name=Path(source_name).name,
        write_packets_analyzed=writes_analyzed,
        tolerance_seconds=tolerance_seconds,
        tz_offset_minutes=tz_offset_minutes,
        gatt_map=effective_gatt,
        candidates=tuple(candidates),
        cccd_enabled_chars=tuple(cccd_enabled),
    )


def analyze_btsnoop_file(
    path: Path,
    *,
    gatt_json_path: Path | None = None,
    handle: int | None = None,
    tz_offset_minutes: int | None = None,
    tolerance_seconds: float = 120.0,
) -> SnoopAnalysis:
    """Parse a BTSnoop log or bugreport .zip and analyze ATT write frames for time sync."""
    parsed = parse_btsnoop_file_with_gatt(
        path,
        opcodes=WRITE_OPCODES,
        handle=handle,
        limit=0,
        gatt_json_path=gatt_json_path,
    )
    return analyze_snoop_packets(
        parsed,
        source_name=path.name,
        tz_offset_minutes=tz_offset_minutes,
        tolerance_seconds=tolerance_seconds,
    )


def _gatt_table_rows(gatt_map: GattHandleMap) -> list[dict[str, Any]]:
    """Build grouped service -> characteristic rows for JSON and Markdown exports."""
    chars_by_service: dict[str | None, list[GattHandleInfo]] = {}
    for handle in sorted(gatt_map.handles or {}):
        info = (gatt_map.handles or {})[handle]
        if info.kind == "characteristic":
            chars_by_service.setdefault(info.service_uuid, []).append(info)

    service_rows: list[dict[str, Any]] = []
    seen_services: set[str] = set()
    for svc in gatt_map.services:
        seen_services.add(svc.uuid)
        chars = chars_by_service.get(svc.uuid, [])
        service_rows.append(
            {
                "uuid": svc.uuid,
                "start_handle": (
                    f"0x{svc.start_handle:04x}" if svc.start_handle is not None else None
                ),
                "end_handle": f"0x{svc.end_handle:04x}" if svc.end_handle is not None else None,
                "characteristics": [
                    {
                        "uuid": ch.uuid,
                        "handle": f"0x{ch.handle:04x}",
                        "properties": list(ch.properties),
                        "descriptors": list(ch.descriptors),
                    }
                    for ch in chars
                ],
            }
        )

    for svc_uuid, chars in chars_by_service.items():
        if svc_uuid is not None and svc_uuid in seen_services:
            continue
        service_rows.append(
            {
                "uuid": svc_uuid or "unknown",
                "start_handle": None,
                "end_handle": None,
                "characteristics": [
                    {
                        "uuid": ch.uuid,
                        "handle": f"0x{ch.handle:04x}",
                        "properties": list(ch.properties),
                        "descriptors": list(ch.descriptors),
                    }
                    for ch in chars
                ],
            }
        )
    return service_rows


def analysis_to_json_dict(analysis: SnoopAnalysis, *, limit: int = 0) -> dict[str, Any]:
    """Serialize a SnoopAnalysis into a sanitized JSON-ready dict (Address: REDACTED)."""
    selected = analysis.candidates[:limit] if limit > 0 else analysis.candidates
    return {
        "address": "REDACTED",
        "source_file": analysis.source_name,
        "write_packets_analyzed": analysis.write_packets_analyzed,
        "tolerance_seconds": analysis.tolerance_seconds,
        "tz_offset_filter": (
            format_tz_offset(analysis.tz_offset_minutes)
            if analysis.tz_offset_minutes is not None
            else None
        ),
        "gatt": {
            "services": _gatt_table_rows(analysis.gatt_map),
        },
        "cccd_enabled_characteristics": [
            {
                "service_uuid": svc_uuid,
                "characteristic_uuid": char_uuid,
                "cccd_handle": f"0x{cccd_h:04x}",
            }
            for svc_uuid, char_uuid, cccd_h in analysis.cccd_enabled_chars
        ],
        "candidates": [
            {
                "rank": rank,
                "score": cand.score,
                "packet_index": cand.packet_index,
                "capture_utc": cand.capture_utc.isoformat(),
                "opcode": cand.opcode_name,
                "handle": f"0x{cand.handle:04x}",
                "service_uuid": cand.service_uuid,
                "characteristic_uuid": cand.characteristic_uuid,
                "encoding": cand.encoding,
                "byte_offset": cand.byte_offset,
                "byte_length": cand.byte_length,
                "decoded_timestamp": cand.decoded_timestamp.isoformat(),
                "tz_offset": format_tz_offset(cand.tz_offset_minutes),
                "delta_seconds": cand.delta_seconds,
                "payload_hex": cand.payload.hex(),
                "payload_length": len(cand.payload),
                "checksum_hints": [
                    {
                        "algorithm": hint.algorithm,
                        "endianness": hint.endianness,
                        "offset": hint.offset,
                        "length": hint.length,
                        "data_start": hint.data_start,
                        "data_end": hint.data_end,
                        "value": (
                            f"0x{hint.value:04x}" if hint.length == 2 else f"0x{hint.value:02x}"
                        ),
                    }
                    for hint in cand.checksum_hints
                ],
            }
            for rank, cand in enumerate(selected, start=1)
        ],
    }


def _describe_encoding_fields(
    encoding: str, offset: int, length: int
) -> list[tuple[str, str, str]]:
    """Return (offset_label, field, type_note) rows for a packet byte layout table."""
    if encoding == "uint16_be_ymdhms":
        return [
            (f"`{offset}..{offset + 1}`", "Year", "`uint16` BE"),
            (f"`{offset + 2}`", "Month", "`uint8` (`1..12`)"),
            (f"`{offset + 3}`", "Day", "`uint8` (`1..31`)"),
            (f"`{offset + 4}`", "Hour", "`uint8` (`0..23`)"),
            (f"`{offset + 5}`", "Minute", "`uint8` (`0..59`)"),
            (f"`{offset + 6}`", "Second", "`uint8` (`0..59`)"),
        ]
    if encoding == "uint16_le_ymdhms":
        return [
            (f"`{offset}..{offset + 1}`", "Year", "`uint16` LE"),
            (f"`{offset + 2}`", "Month", "`uint8` (`1..12`)"),
            (f"`{offset + 3}`", "Day", "`uint8` (`1..31`)"),
            (f"`{offset + 4}`", "Hour", "`uint8` (`0..23`)"),
            (f"`{offset + 5}`", "Minute", "`uint8` (`0..59`)"),
            (f"`{offset + 6}`", "Second", "`uint8` (`0..59`)"),
        ]
    if encoding == "uint8_y2k_ymdhms":
        return [
            (f"`{offset}`", "Year", "`uint8` (`year - 2000`)"),
            (f"`{offset + 1}`", "Month", "`uint8` (`1..12`)"),
            (f"`{offset + 2}`", "Day", "`uint8` (`1..31`)"),
            (f"`{offset + 3}`", "Hour", "`uint8` (`0..23`)"),
            (f"`{offset + 4}`", "Minute", "`uint8` (`0..59`)"),
            (f"`{offset + 5}`", "Second", "`uint8` (`0..59`)"),
        ]
    if encoding == "bcd_y2k_ymdhms":
        return [
            (f"`{offset}`", "Year", "BCD `YY` (`year - 2000`)"),
            (f"`{offset + 1}`", "Month", "BCD `MM`"),
            (f"`{offset + 2}`", "Day", "BCD `DD`"),
            (f"`{offset + 3}`", "Hour", "BCD `HH`"),
            (f"`{offset + 4}`", "Minute", "BCD `mm`"),
            (f"`{offset + 5}`", "Second", "BCD `ss`"),
        ]
    if encoding.startswith("uint32_"):
        endian = "LE" if "_le_" in encoding else "BE"
        kind = "UTC" if encoding.endswith("_utc") else "local-shifted"
        return [(f"`{offset}..{offset + 3}`", "Unix Timestamp", f"`uint32` {endian} ({kind})")]
    end = offset + length - 1
    return [(f"`{offset}..{end}`", "Timestamp", f"`{encoding}` ({length} bytes)")]


def render_markdown_draft(analysis: SnoopAnalysis, *, limit: int = 10) -> str:
    """Render a sanitized Markdown protocol draft matching docs/protocols/ and issue template."""
    selected = analysis.candidates[:limit] if limit > 0 else analysis.candidates
    top = selected[0] if selected else None

    service_uuids = {svc.uuid for svc in analysis.gatt_map.services}
    for info in (analysis.gatt_map.handles or {}).values():
        if info.service_uuid:
            service_uuids.add(info.service_uuid)
    has_cts = CTS_SERVICE_UUID in service_uuids
    has_battery = BATTERY_SERVICE_UUID in service_uuids

    notify_char: str | None = None
    if top is not None:
        for svc_uuid, char_uuid, _cccd_h in analysis.cccd_enabled_chars:
            if top.service_uuid is not None and svc_uuid == top.service_uuid:
                notify_char = char_uuid
                break
    if notify_char is None and analysis.cccd_enabled_chars:
        notify_char = analysis.cccd_enabled_chars[0][1]

    lines: list[str] = [
        "# Watch Protocol Draft",
        "",
        "## Status",
        "",
        (
            "`PENDING` (auto-generated offline from BTSnoop capture; "
            "verify on physical hardware before enabling live writes)"
        ),
        "",
        "## Watch Info",
        "",
        "- Watch model: `<fill in>`",
        "- Companion app name: `<fill in>`",
        "- Address: `REDACTED`",
        "",
        "## Candidate Time-Sync Channel",
        "",
    ]

    if top is not None:
        write_mode = "write with response" if top.opcode == 0x12 else "write without response"
        lines.extend(
            [
                f"- **Service UUID:** `{top.service_uuid or 'unknown'}`",
                (
                    f"- **Write Characteristic UUID:** `{top.characteristic_uuid or 'unknown'}` "
                    f"(handle `0x{top.handle:04x}`, {write_mode})"
                ),
                f"- **Notify Characteristic UUID:** `{notify_char or 'unknown'}`",
            ]
        )
    else:
        lines.extend(
            [
                "- **Service UUID:** `unknown`",
                "- **Write Characteristic UUID:** `unknown`",
                f"- **Notify Characteristic UUID:** `{notify_char or 'unknown'}`",
            ]
        )

    lines.extend(
        [
            "",
            "## Redacted GATT Table (Address: REDACTED)",
            "",
            f"- `CTS (0x1805)`: `{'YES' if has_cts else 'NO'}`",
            f"- `Battery (0x180F)`: `{'YES' if has_battery else 'NO'}`",
            "",
        ]
    )

    gatt_rows = _gatt_table_rows(analysis.gatt_map)
    char_row_count = sum(len(svc["characteristics"]) for svc in gatt_rows)
    if char_row_count > 0:
        lines.extend(
            [
                "| Service UUID | Characteristic UUID | Handle | Properties / Descriptors |",
                "| --- | --- | --- | --- |",
            ]
        )
        for svc in gatt_rows:
            for ch in svc["characteristics"]:
                parts = list(ch["properties"])
                for desc_uuid in ch["descriptors"]:
                    if desc_uuid == UUID_CCCD:
                        parts.append("CCCD `0x2902`")
                    else:
                        parts.append(f"`{desc_uuid}`")
                props_text = ", ".join(parts) if parts else "-"
                lines.append(
                    f"| `{svc['uuid']}` | `{ch['uuid']}` | `{ch['handle']}` | {props_text} |"
                )
    else:
        lines.append(
            "No GATT handles were resolved "
            "(provide `--gatt-json` or include ATT discovery in the capture)."
        )

    lines.extend(["", "## Ranked Time-Sync Candidates", ""])
    if selected:
        lines.extend(
            [
                "| Rank | Handle | Characteristic UUID | Opcode | Encoding | Offset | "
                "Decoded Timestamp | Delta (s) | Checksum / CRC Hints | Hex Payload |",
                "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |",
            ]
        )
        for rank, cand in enumerate(selected, start=1):
            span = f"`{cand.byte_offset}..{cand.byte_offset + cand.byte_length - 1}`"
            hints_text = (
                "; ".join(h.format_short() for h in cand.checksum_hints)
                if cand.checksum_hints
                else "None"
            )
            lines.append(
                f"| {rank} | `0x{cand.handle:04x}` | `{cand.characteristic_uuid or '-'}` | "
                f"`{cand.opcode_name}` | `{cand.encoding}` | {span} | "
                f"`{cand.decoded_timestamp.isoformat()}` | `{cand.delta_seconds:.1f}` | "
                f"{hints_text} | `{cand.payload.hex()}` |"
            )
    else:
        lines.append(
            "No candidate time-sync write packets matched within the configured tolerance."
        )

    if top is not None:
        lines.extend(
            [
                "",
                f"## Top Candidate Packet Byte Layout ({len(top.payload)} bytes total)",
                "",
                "| Offset | Field | Type / Notes |",
                "| --- | --- | --- |",
            ]
        )
        if top.byte_offset > 0:
            prefix_hex = top.payload[: top.byte_offset].hex().upper()
            span = (
                f"`0..{top.byte_offset - 1}`" if top.byte_offset > 1 else "`0`"
            )
            lines.append(f"| {span} | Header / Command | Observed bytes: `0x{prefix_hex}` |")
        for off_label, field, note in _describe_encoding_fields(
            top.encoding, top.byte_offset, top.byte_length
        ):
            lines.append(f"| {off_label} | {field} | {note} |")
        ts_end = top.byte_offset + top.byte_length
        if ts_end < len(top.payload):
            suffix_hex = top.payload[ts_end:].hex().upper()
            span = (
                f"`{ts_end}..{len(top.payload) - 1}`"
                if ts_end < len(top.payload) - 1
                else f"`{ts_end}`"
            )
            lines.append(f"| {span} | Trailing Bytes | Observed bytes: `0x{suffix_hex}` |")

        lines.extend(["", "## Checksum / CRC Algorithm", ""])
        if top.checksum_hints:
            for hint in top.checksum_hints:
                lines.append(f"- {hint.format_short()}")
        else:
            lines.append("None detected.")

        lines.extend(
            [
                "",
                "## Reference Test Vector (Sanitized)",
                "",
                f"- Capture UTC: `{top.capture_utc.isoformat()}`",
                f"- Decoded Timestamp: `{top.decoded_timestamp.isoformat()}`",
                f"- Hex Payload: `{top.payload.hex().upper()}`",
            ]
        )

    return "\n".join(lines) + "\n"
