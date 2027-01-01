"""Offline unit tests for GATT handle discovery mapping and BTSnoop time-packet analysis."""

from __future__ import annotations

import io
import json
import random
import struct
import uuid as uuid_lib
import zipfile
from datetime import UTC, datetime, timedelta, timezone
from pathlib import Path

import pytest

from ble_watch_timesync.analyzer import (
    analyze_btsnoop_file,
    analyze_snoop_packets,
    crc16_ccitt_false,
    detect_checksum_hints,
    parse_tz_offset,
    sum8,
    xor8,
)
from ble_watch_timesync.cli import main
from ble_watch_timesync.drivers.kospet_t2 import KospetT2Driver
from ble_watch_timesync.drivers.sm_fit_dom3 import SmFitDom3Driver, crc16_arc
from ble_watch_timesync.drivers.standard_cts import StandardCtsDriver
from ble_watch_timesync.snoop import (
    BTSNOOP_EPOCH_DELTA_US,
    DATALINK_H4,
    load_gatt_json,
    parse_btsnoop_bytes_with_gatt,
    parse_btsnoop_file_with_gatt,
    parse_btsnoop_stream_with_gatt,
)


def _btsnoop_ts(dt: datetime) -> int:
    return int(round(dt.timestamp() * 1_000_000)) + BTSNOOP_EPOCH_DELTA_US


def _header(datalink: int = DATALINK_H4) -> bytes:
    return struct.pack(">8sII", b"btsnoop\x00", 1, datalink)


def _record(frame: bytes, flags: int, ts: datetime) -> bytes:
    return struct.pack(">IIIIQ", len(frame), len(frame), flags, 0, _btsnoop_ts(ts)) + frame


def _acl_frame(
    att_pdu: bytes,
    *,
    conn_handle: int = 0x0040,
    pb_flag: int = 0x00,
) -> bytes:
    l2cap = struct.pack("<HH", len(att_pdu), 0x0004) + att_pdu
    acl = struct.pack("<HH", (pb_flag << 12) | (conn_handle & 0x0FFF), len(l2cap)) + l2cap
    return bytes([0x02]) + acl


def _att_write(handle: int, payload: bytes, *, opcode: int = 0x12) -> bytes:
    return bytes([opcode]) + struct.pack("<H", handle) + payload


def _uuid128_le(uuid_str: str) -> bytes:
    return uuid_lib.UUID(uuid_str).bytes[::-1]


def _req_read_by_group_type(start: int, end: int, uuid16: int = 0x2800) -> bytes:
    return bytes([0x10]) + struct.pack("<HHH", start, end, uuid16)


def _rsp_primary_services_16(entries: list[tuple[int, int, int]]) -> bytes:
    body = b"".join(struct.pack("<HHH", s, e, u) for s, e, u in entries)
    return bytes([0x11, 6]) + body


def _rsp_primary_services_128(entries: list[tuple[int, int, str]]) -> bytes:
    body = b"".join(struct.pack("<HH", s, e) + _uuid128_le(u) for s, e, u in entries)
    return bytes([0x11, 20]) + body


def _req_read_by_type(start: int, end: int, uuid16: int = 0x2803) -> bytes:
    return bytes([0x08]) + struct.pack("<HHH", start, end, uuid16)


def _rsp_chars_16(entries: list[tuple[int, int, int, int]]) -> bytes:
    # (decl_handle, props, value_handle, uuid16)
    body = b"".join(struct.pack("<HBHH", dh, p, vh, u) for dh, p, vh, u in entries)
    return bytes([0x09, 7]) + body


def _rsp_chars_128(entries: list[tuple[int, int, int, str]]) -> bytes:
    # (decl_handle, props, value_handle, uuid128_str)
    body = b"".join(struct.pack("<HBH", dh, p, vh) + _uuid128_le(u) for dh, p, vh, u in entries)
    return bytes([0x09, 21]) + body


def _rsp_find_info_16(entries: list[tuple[int, int]]) -> bytes:
    body = b"".join(struct.pack("<HH", h, u) for h, u in entries)
    return bytes([0x05, 0x01]) + body


def _rsp_find_info_128(entries: list[tuple[int, str]]) -> bytes:
    body = b"".join(struct.pack("<H", h) + _uuid128_le(u) for h, u in entries)
    return bytes([0x05, 0x02]) + body


def _fragmented_att_records(
    att_pdu: bytes,
    chunk_sizes: list[int],
    *,
    flags: int,
    ts: datetime,
    conn_handle: int = 0x0040,
) -> bytes:
    assert sum(chunk_sizes) == len(att_pdu)
    pos = 0
    recs: list[bytes] = []
    for idx, size in enumerate(chunk_sizes):
        piece = att_pdu[pos : pos + size]
        pos += size
        if idx == 0:
            payload = struct.pack("<HH", len(att_pdu), 0x0004) + piece
            pb = 0x00
        else:
            payload = piece
            pb = 0x01
        acl = struct.pack("<HH", (pb << 12) | conn_handle, len(payload)) + payload
        recs.append(_record(bytes([0x02]) + acl, flags=flags, ts=ts))
    return b"".join(recs)


def test_in_log_att_discovery_16bit_and_128bit_and_cccd() -> None:
    ts = datetime(2026, 12, 21, 15, 30, 45, tzinfo=UTC)
    nus_svc = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
    nus_tx = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
    nus_rx = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"

    raw = b"".join(
        [
            _header(),
            # Primary services: 16-bit 0x55FF and 128-bit NUS
            _record(_acl_frame(_req_read_by_group_type(0x0001, 0xFFFF, 0x2800)), 0, ts),
            _record(_acl_frame(_rsp_primary_services_16([(0x0018, 0x001E, 0x55FF)])), 1, ts),
            _record(_acl_frame(_req_read_by_group_type(0x001F, 0xFFFF, 0x2800)), 0, ts),
            _record(_acl_frame(_rsp_primary_services_128([(0x0020, 0x0028, nus_svc)])), 1, ts),
            # Secondary service request (0x2801) must be ignored
            _record(_acl_frame(_req_read_by_group_type(0x0001, 0xFFFF, 0x2801)), 0, ts),
            _record(_acl_frame(_rsp_primary_services_16([(0x0030, 0x0035, 0x9999)])), 1, ts),
            # Non-0x2803 Read By Type (0x2A00 Device Name "Watch" -> 7 bytes) must be ignored
            _record(_acl_frame(_req_read_by_type(0x0001, 0x0005, 0x2A00)), 0, ts),
            _record(
                _acl_frame(bytes([0x09, 7]) + struct.pack("<H", 0x0003) + b"Watch"),
                1,
                ts,
            ),
            # Characteristic declarations (16-bit and 128-bit)
            _record(_acl_frame(_req_read_by_type(0x0018, 0x001E, 0x2803)), 0, ts),
            _record(
                _acl_frame(
                    _rsp_chars_16(
                        [
                            (0x0019, 0x0A, 0x001A, 0x33F1),
                            (0x001B, 0x10, 0x001C, 0x33F2),
                        ]
                    )
                ),
                1,
                ts,
            ),
            _record(_acl_frame(_req_read_by_type(0x0020, 0x0028, 0x2803)), 0, ts),
            _record(
                _acl_frame(
                    _rsp_chars_128(
                        [
                            (0x0021, 0x0C, 0x0022, nus_tx),
                            (0x0023, 0x10, 0x0024, nus_rx),
                        ]
                    )
                ),
                1,
                ts,
            ),
            # Find Information (CCCD 0x2902 for both notify chars + declaration handles ignored)
            _record(
                _acl_frame(
                    _rsp_find_info_16([(0x0019, 0x2803), (0x001D, 0x2902), (0x0025, 0x2902)])
                ),
                1,
                ts,
            ),
            # Watch-to-phone GATT discovery response (TX direction) must not overwrite 0x001A
            _record(
                _acl_frame(_rsp_chars_16([(0x0019, 0x02, 0x001A, 0xDEAD)])),
                0,
                ts,
            ),
            # ATT writes to resolved handles
            _record(_acl_frame(_att_write(0x001D, b"\x01\x00")), 0, ts),
            _record(_acl_frame(_att_write(0x001A, b"\xa3\x07\xea\x0c\x15\x15\x1e\x2d")), 0, ts),
            _record(_acl_frame(_att_write(0x0022, b"\xab\x01\x00\x00")), 0, ts),
        ]
    )

    parsed_bytes = parse_btsnoop_bytes_with_gatt(raw)
    parsed_stream = parse_btsnoop_stream_with_gatt(io.BytesIO(raw), chunk_size=19)
    assert parsed_bytes == parsed_stream
    assert len(parsed_bytes.packets) == 3

    info_33f1 = parsed_bytes.gatt_map.resolve(0x001A)
    assert info_33f1 is not None
    assert info_33f1.uuid == "000033f1-0000-1000-8000-00805f9b34fb"
    assert info_33f1.service_uuid == "000055ff-0000-1000-8000-00805f9b34fb"
    assert info_33f1.properties == ("read", "write")

    info_33f2 = parsed_bytes.gatt_map.resolve(0x001C)
    assert info_33f2 is not None
    assert info_33f2.descriptors == ("00002902-0000-1000-8000-00805f9b34fb",)

    info_cccd = parsed_bytes.gatt_map.resolve(0x001D)
    assert info_cccd is not None
    assert info_cccd.kind == "descriptor"
    assert info_cccd.uuid == "00002902-0000-1000-8000-00805f9b34fb"
    assert info_cccd.parent_char_uuid == "000033f2-0000-1000-8000-00805f9b34fb"

    info_nus_tx = parsed_bytes.gatt_map.resolve(0x0022)
    assert info_nus_tx is not None
    assert info_nus_tx.uuid == nus_tx
    assert info_nus_tx.service_uuid == nus_svc
    assert info_nus_tx.properties == ("write-without-response", "write")

    # Ignored entries must not appear
    assert parsed_bytes.gatt_map.resolve(0x0003) is None
    assert all(
        svc.uuid != "00009999-0000-1000-8000-00805f9b34fb"
        for svc in parsed_bytes.gatt_map.services
    )


def test_standalone_and_malformed_discovery_pdus_handled_safely() -> None:
    ts = datetime(2026, 12, 21, 15, 30, 45, tzinfo=UTC)
    raw = b"".join(
        [
            _header(),
            # Malformed 0x11 (bad entry_len=5), malformed 0x09 (truncated), malformed 0x05 (fmt=9)
            _record(_acl_frame(bytes([0x11, 5, 1, 0, 2, 0, 0])), 1, ts),
            _record(_acl_frame(bytes([0x09, 7, 1, 0, 2])), 1, ts),
            _record(_acl_frame(bytes([0x05, 9, 1, 0, 2, 0x29])), 1, ts),
            # Error response clears pending non-0x2803 request
            _record(_acl_frame(_req_read_by_type(1, 0xFFFF, 0x2A00)), 0, ts),
            _record(_acl_frame(bytes([0x01, 0x08, 0x01, 0x00, 0x0A])), 1, ts),
            # Standalone 0x11 and 0x09 (no preceding request)
            _record(_acl_frame(_rsp_primary_services_16([(0x0018, 0x001E, 0x55FF)])), 1, ts),
            _record(_acl_frame(_rsp_chars_16([(0x0019, 0x0A, 0x001A, 0x33F1)])), 1, ts),
            # Standalone non-0x2803 0x09 ("Watch" -> val_handle != decl_handle + 1) must be rejected
            _record(_acl_frame(bytes([0x09, 7]) + struct.pack("<H", 0x0003) + b"Watch"), 1, ts),
            _record(_acl_frame(_att_write(0x001A, b"\xa3\x07\xea\x0c\x15\x15\x1e\x2d")), 0, ts),
        ]
    )
    parsed = parse_btsnoop_bytes_with_gatt(raw)
    assert len(parsed.packets) == 1
    info = parsed.resolve_packet(0)
    assert info is not None
    assert info.uuid == "000033f1-0000-1000-8000-00805f9b34fb"
    assert info.service_uuid == "000055ff-0000-1000-8000-00805f9b34fb"
    assert parsed.gatt_map.resolve(0x0003) is None


def test_fragmented_discovery_pdu_and_handle_filter() -> None:
    ts = datetime(2026, 12, 21, 15, 30, 45, tzinfo=UTC)
    nus_svc = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
    nus_tx = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
    svc_rsp = _rsp_primary_services_128([(0x0010, 0x0018, nus_svc)])
    char_rsp = _rsp_chars_128([(0x0011, 0x08, 0x0012, nus_tx)])
    find_128 = _rsp_find_info_128([(0x0013, "00002902-0000-1000-8000-00805f9b34fb")])

    raw = b"".join(
        [
            _header(),
            _record(_acl_frame(_req_read_by_group_type(0x0001, 0xFFFF, 0x2800)), 0, ts),
            _fragmented_att_records(svc_rsp, [10, len(svc_rsp) - 10], flags=1, ts=ts),
            _record(_acl_frame(_req_read_by_type(0x0010, 0x0018, 0x2803)), 0, ts),
            _fragmented_att_records(char_rsp, [11, len(char_rsp) - 11], flags=1, ts=ts),
            _fragmented_att_records(find_128, [8, len(find_128) - 8], flags=1, ts=ts),
            _record(_acl_frame(_att_write(0x0012, b"\x01\x02\x03\x04")), 0, ts),
            _record(_acl_frame(_att_write(0x0099, b"\xff\xff")), 0, ts),
        ]
    )

    # Even with handle=0x0012 filter, discovery PDUs must still populate the handle map!
    parsed = parse_btsnoop_bytes_with_gatt(raw, handle=0x0012)
    streamed = parse_btsnoop_stream_with_gatt(io.BytesIO(raw), handle=0x0012, chunk_size=13)
    assert parsed == streamed
    assert len(parsed.packets) == 1
    resolved = parsed.resolve_packet(0)
    assert resolved is not None
    assert resolved.uuid == nus_tx
    assert resolved.service_uuid == nus_svc
    assert parsed.gatt_map.resolve(0x0013) is not None


def test_multi_connection_handle_resolution_and_reconnect_fallback() -> None:
    ts = datetime(2026, 12, 21, 15, 30, 45, tzinfo=UTC)
    raw = b"".join(
        [
            _header(),
            # Conn 0x0040 maps handle 0x001A -> 0x33F1
            _record(_acl_frame(_req_read_by_type(1, 0xFFFF, 0x2803), conn_handle=0x0040), 0, ts),
            _record(
                _acl_frame(_rsp_chars_16([(0x0019, 0x08, 0x001A, 0x33F1)]), conn_handle=0x0040),
                1,
                ts,
            ),
            # Conn 0x0041 maps handle 0x001A -> 0x2A2B
            _record(_acl_frame(_req_read_by_type(1, 0xFFFF, 0x2803), conn_handle=0x0041), 0, ts),
            _record(
                _acl_frame(_rsp_chars_16([(0x0019, 0x08, 0x001A, 0x2A2B)]), conn_handle=0x0041),
                1,
                ts,
            ),
            # Writes on conn 0x0040, conn 0x0041, and cached reconnect conn 0x0042 (no discovery)
            _record(_acl_frame(_att_write(0x001A, b"\x01\x02"), conn_handle=0x0040), 0, ts),
            _record(_acl_frame(_att_write(0x001A, b"\x03\x04"), conn_handle=0x0041), 0, ts),
            _record(_acl_frame(_att_write(0x001A, b"\x05\x06"), conn_handle=0x0042), 0, ts),
        ]
    )
    parsed = parse_btsnoop_bytes_with_gatt(raw)
    assert len(parsed.packets) == 3
    assert parsed.resolve_packet(0).uuid == "000033f1-0000-1000-8000-00805f9b34fb"
    assert parsed.resolve_packet(1).uuid == "00002a2b-0000-1000-8000-00805f9b34fb"
    # Conn 0x0042 had no discovery; falls back to merged map cleanly
    assert parsed.resolve_packet(2) is not None


def test_gatt_json_loading_merge_and_parse_snoop_cli(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    ts = datetime(2026, 12, 21, 15, 30, 45, tzinfo=UTC)
    gatt_json = tmp_path / "gatt.json"
    gatt_json.write_text(
        json.dumps(
            {
                "address": "AA:BB:CC:DD:EE:FF",
                "services": [
                    {
                        "uuid": "000055ff-0000-1000-8000-00805f9b34fb",
                        "description": "Vendor",
                        "characteristics": [
                            {
                                "uuid": "000033f1-0000-1000-8000-00805f9b34fb",
                                "handle": "0x001a",
                                "properties": ["read", "write"],
                                "description": "Time Write",
                                "descriptors": [],
                            },
                            {
                                "uuid": "000033f2-0000-1000-8000-00805f9b34fb",
                                "handle": "0x001c",
                                "properties": ["notify"],
                                "description": "Time Notify",
                                "descriptors": [
                                    {
                                        "uuid": "00002902-0000-1000-8000-00805f9b34fb",
                                        "description": "CCCD",
                                    }
                                ],
                            },
                        ],
                    }
                ],
            }
        ),
        encoding="utf-8",
    )

    loaded = load_gatt_json(gatt_json)
    assert loaded.resolve(0x001A).uuid == "000033f1-0000-1000-8000-00805f9b34fb"
    assert loaded.resolve(0x001C).descriptors == ("00002902-0000-1000-8000-00805f9b34fb",)

    log_path = tmp_path / "tank.log"
    # In-log has a conflicting UUID for 0x001A plus CCCD 0x001D
    log_path.write_bytes(
        b"".join(
            [
                _header(),
                _record(_acl_frame(_req_read_by_type(1, 0xFFFF, 0x2803)), 0, ts),
                _record(_acl_frame(_rsp_chars_16([(0x0019, 0x08, 0x001A, 0x9999)])), 1, ts),
                _record(_acl_frame(_rsp_find_info_16([(0x001D, 0x2902)])), 1, ts),
                _record(_acl_frame(_att_write(0x001A, bytes.fromhex("a307ea0c15151e2d"))), 0, ts),
                _record(_acl_frame(_att_write(0x001D, b"\x01\x00")), 0, ts),
            ]
        )
    )

    parsed = parse_btsnoop_file_with_gatt(log_path, gatt_json_path=gatt_json)
    # --gatt-json wins on 0x001A, while in-log discovery supplies 0x001D
    assert parsed.resolve_packet(0).uuid == "000033f1-0000-1000-8000-00805f9b34fb"
    assert parsed.resolve_packet(1).uuid == "00002902-0000-1000-8000-00805f9b34fb"

    rc = main(["parse-snoop", str(log_path), "--writes-only", "--gatt-json", str(gatt_json)])
    assert rc == 0
    out = capsys.readouterr().out
    assert "000033f1-0000-1000-8000-00805f9b34fb" in out
    assert "00002902-0000-1000-8000-00805f9b34fb" in out
    assert "AA:BB:CC:DD:EE:FF" not in out

    # Invalid GATT JSON returns rc=1 cleanly
    bad_json = tmp_path / "bad.json"
    bad_json.write_text('{"wrong": true}', encoding="utf-8")
    assert main(["parse-snoop", str(log_path), "--gatt-json", str(bad_json)]) == 1
    assert "Invalid GATT JSON" in capsys.readouterr().err


def test_analyze_reference_drivers_tank_t2_dom3_and_cts() -> None:
    tz_plus_6 = timezone(timedelta(hours=6))
    dt_local = datetime(2026, 12, 21, 21, 30, 45, tzinfo=tz_plus_6)
    dt_utc = dt_local.astimezone(UTC)

    tank_payload = KospetT2Driver().encode_time_payload(dt_local)
    dom3_tz, dom3_time = SmFitDom3Driver().build_sync_packets(dt_local)
    cts_payload = StandardCtsDriver().encode_time_payload(dt_local)

    nus_svc = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
    nus_tx = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"

    raw = b"".join(
        [
            _header(),
            _record(_acl_frame(_req_read_by_group_type(1, 0xFFFF, 0x2800)), 0, dt_utc),
            _record(
                _acl_frame(
                    _rsp_primary_services_16([(0x0010, 0x0014, 0x1805), (0x0018, 0x001E, 0x55FF)])
                ),
                1,
                dt_utc,
            ),
            _record(_acl_frame(_req_read_by_group_type(0x0020, 0xFFFF, 0x2800)), 0, dt_utc),
            _record(_acl_frame(_rsp_primary_services_128([(0x0020, 0x0026, nus_svc)])), 1, dt_utc),
            _record(_acl_frame(_req_read_by_type(1, 0x001E, 0x2803)), 0, dt_utc),
            _record(
                _acl_frame(
                    _rsp_chars_16(
                        [
                            (0x0011, 0x0A, 0x0012, 0x2A2B),
                            (0x0019, 0x0A, 0x001A, 0x33F1),
                        ]
                    )
                ),
                1,
                dt_utc,
            ),
            _record(_acl_frame(_req_read_by_type(0x0020, 0x0026, 0x2803)), 0, dt_utc),
            _record(_acl_frame(_rsp_chars_128([(0x0021, 0x0C, 0x0022, nus_tx)])), 1, dt_utc),
            # Noise + DOM 3 TZ + all 3 reference time packets
            _record(_acl_frame(_att_write(0x0022, dom3_tz)), 0, dt_utc),
            _record(_acl_frame(_att_write(0x001A, tank_payload)), 0, dt_utc),
            _record(_acl_frame(_att_write(0x0022, dom3_time)), 0, dt_utc),
            _record(_acl_frame(_att_write(0x0012, cts_payload)), 0, dt_utc),
        ]
    )

    parsed = parse_btsnoop_bytes_with_gatt(raw)
    analysis = analyze_snoop_packets(parsed)
    assert analysis.write_packets_analyzed == 4
    assert len(analysis.candidates) == 3

    by_handle = {c.handle: c for c in analysis.candidates}

    # Tank T2
    tank = by_handle[0x001A]
    assert tank.encoding == "uint16_be_ymdhms"
    assert tank.byte_offset == 1
    assert tank.byte_length == 7
    assert tank.decoded_timestamp == dt_local
    assert tank.delta_seconds == 0.0
    assert tank.characteristic_uuid == "000033f1-0000-1000-8000-00805f9b34fb"
    assert tank.service_uuid == "000055ff-0000-1000-8000-00805f9b34fb"
    assert tank.checksum_hints == ()

    # DOM 3 (with CRC-16/ARC header hint)
    dom3 = by_handle[0x0022]
    assert dom3.encoding == "uint8_y2k_ymdhms"
    assert dom3.byte_offset == 9
    assert dom3.byte_length == 6
    assert dom3.decoded_timestamp == dt_local
    assert dom3.characteristic_uuid == nus_tx
    assert dom3.service_uuid == nus_svc
    assert any(
        h.algorithm == "CRC-16/ARC"
        and h.endianness == "BE"
        and h.offset == 4
        and h.data_start == 6
        and h.data_end == 15
        for h in dom3.checksum_hints
    )

    # Standard CTS
    cts = by_handle[0x0012]
    assert cts.encoding == "uint16_le_ymdhms"
    assert cts.byte_offset == 0
    assert cts.byte_length == 7
    assert cts.decoded_timestamp == dt_local
    assert cts.characteristic_uuid == "00002a2b-0000-1000-8000-00805f9b34fb"
    assert cts.checksum_hints == ()
    # CTS ranks #1 due to CTS UUID + weekday structure
    assert analysis.candidates[0].handle == 0x0012


def test_analyze_unix_epoch_bcd_and_ascii_encodings() -> None:
    tz_plus_6 = timezone(timedelta(hours=6))
    dt_local = datetime(2026, 12, 21, 21, 30, 45, tzinfo=tz_plus_6)
    dt_utc = dt_local.astimezone(UTC)
    epoch_utc = int(dt_utc.timestamp())
    epoch_local_plus6 = epoch_utc + 6 * 3600

    p_le_utc = b"\xaa\x01" + struct.pack("<I", epoch_utc)
    p_be_utc = b"\xbb\x02" + struct.pack(">I", epoch_utc)
    p_le_local = b"\xcc\x03" + struct.pack("<I", epoch_local_plus6)
    p_be_local = b"\xdd\x04" + struct.pack(">I", epoch_local_plus6)
    # BCD YY MM DD HH mm ss: 26 12 21 21 30 45
    p_bcd = b"\xfe" + bytes([0x26, 0x12, 0x21, 0x21, 0x30, 0x45])
    # ASCII compact YYYYMMDDHHMMSS
    p_ascii = b"SET:" + b"20261221213045" + b"\r\n"
    # ASCII ISO-8601 (local without tz and explicit UTC Z)
    p_iso_local = b"T=" + b"2026-12-21T21:30:45"
    p_iso_z = b"2026-12-21T15:30:45Z"

    raw = b"".join(
        [
            _header(),
            _record(_acl_frame(_att_write(0x0011, p_le_utc)), 0, dt_utc),
            _record(_acl_frame(_att_write(0x0012, p_be_utc)), 0, dt_utc),
            _record(_acl_frame(_att_write(0x0013, p_le_local)), 0, dt_utc),
            _record(_acl_frame(_att_write(0x0014, p_be_local)), 0, dt_utc),
            _record(_acl_frame(_att_write(0x0015, p_bcd)), 0, dt_utc),
            _record(_acl_frame(_att_write(0x0016, p_ascii)), 0, dt_utc),
            _record(_acl_frame(_att_write(0x0017, p_iso_local)), 0, dt_utc),
            _record(_acl_frame(_att_write(0x0018, p_iso_z)), 0, dt_utc),
        ]
    )

    analysis = analyze_snoop_packets(parse_btsnoop_bytes_with_gatt(raw))
    by_handle = {c.handle: c for c in analysis.candidates}

    assert by_handle[0x0011].encoding == "uint32_le_epoch_utc"
    assert by_handle[0x0011].byte_offset == 2
    assert by_handle[0x0011].decoded_timestamp == dt_utc

    assert by_handle[0x0012].encoding == "uint32_be_epoch_utc"
    assert by_handle[0x0012].decoded_timestamp == dt_utc

    assert by_handle[0x0013].encoding == "uint32_le_epoch_local"
    assert by_handle[0x0013].decoded_timestamp == dt_local

    assert by_handle[0x0014].encoding == "uint32_be_epoch_local"
    assert by_handle[0x0014].decoded_timestamp == dt_local

    assert by_handle[0x0015].encoding == "bcd_y2k_ymdhms"
    assert by_handle[0x0015].byte_offset == 1
    assert by_handle[0x0015].decoded_timestamp == dt_local

    assert by_handle[0x0016].encoding == "ascii_ymdhms"
    assert by_handle[0x0016].byte_offset == 4
    assert by_handle[0x0016].decoded_timestamp == dt_local

    assert by_handle[0x0017].encoding == "ascii_iso8601"
    assert by_handle[0x0017].byte_offset == 2
    assert by_handle[0x0017].decoded_timestamp == dt_local

    assert by_handle[0x0018].encoding == "ascii_iso8601"
    assert by_handle[0x0018].decoded_timestamp == dt_utc


def test_tz_offset_filter_date_rollover_and_large_tolerance_dedup() -> None:
    # UTC 2026-12-31 21:00:00Z -> +06:00 is 2027-01-01 03:00:00 (year rollover!)
    tz_plus_6 = timezone(timedelta(hours=6))
    dt_local = datetime(2027, 1, 1, 3, 0, 0, tzinfo=tz_plus_6)
    dt_utc = dt_local.astimezone(UTC)

    tank_payload = KospetT2Driver().encode_time_payload(dt_local)
    utc_epoch_payload = struct.pack("<I", int(dt_utc.timestamp()))

    raw = b"".join(
        [
            _header(),
            _record(_acl_frame(_att_write(0x001A, tank_payload)), 0, dt_utc),
            _record(_acl_frame(_att_write(0x001B, utc_epoch_payload)), 0, dt_utc),
        ]
    )
    parsed = parse_btsnoop_bytes_with_gatt(raw)

    # Matching --tz-offset +06:00 finds both Tank T2 (+06:00) and UTC epoch
    a_plus6 = analyze_snoop_packets(parsed, tz_offset_minutes=parse_tz_offset("+06:00"))
    assert {c.handle for c in a_plus6.candidates} == {0x001A, 0x001B}

    # Mismatched --tz-offset -05:00 rejects Tank T2 (+06:00) but keeps UTC epoch
    a_minus5 = analyze_snoop_packets(parsed, tz_offset_minutes=parse_tz_offset("-05:00"))
    assert [c.handle for c in a_minus5.candidates] == [0x001B]

    # Large tolerance without --tz-offset must still pick only ONE best tz offset per packet
    a_wide = analyze_snoop_packets(parsed, tolerance_seconds=7200.0)
    tank_matches = [c for c in a_wide.candidates if c.handle == 0x001A]
    assert len(tank_matches) == 1
    assert tank_matches[0].tz_offset_minutes == 360

    # Parse half-hour / 45-minute and invalid offsets
    assert parse_tz_offset("+05:30") == 330
    assert parse_tz_offset("+0545") == 345
    assert parse_tz_offset("-03:30") == -210
    assert parse_tz_offset("UTC") == 0
    assert parse_tz_offset("Z") == 0
    for bad in ("", "+15:00", "-13:00", "+05:60", "abc"):
        with pytest.raises(ValueError):
            parse_tz_offset(bad)


def test_checksum_and_crc_hint_detection() -> None:
    assert crc16_arc(b"123456789") == 0xBB3D
    assert crc16_ccitt_false(b"123456789") == 0x29B1

    ts_bytes = struct.pack(">HBBBBB", 2026, 12, 21, 21, 30, 45)  # 7 bytes

    # 1) Trailing CRC-16/CCITT-FALSE BE over [0..8]
    body = b"\x55\x01" + ts_bytes
    p_ccitt_be = body + struct.pack(">H", crc16_ccitt_false(body))
    hints = detect_checksum_hints(p_ccitt_be, ts_offset=2, ts_length=7)
    assert any(h.algorithm == "CRC-16/CCITT-FALSE" and h.endianness == "BE" for h in hints)

    # 2) Trailing CRC-16/ARC LE over [1..8] (skipping magic 0xAA)
    body_arc = b"\x02" + ts_bytes
    p_arc_le = b"\xaa" + body_arc + struct.pack("<H", crc16_arc(body_arc))
    hints = detect_checksum_hints(p_arc_le, ts_offset=2, ts_length=7)
    assert any(
        h.algorithm == "CRC-16/ARC" and h.endianness == "LE" and h.data_start == 1 for h in hints
    )

    # 3) Trailing sum8 over [0..8]
    p_sum8 = b"\xaa\x03" + ts_bytes + bytes([sum8(b"\xaa\x03" + ts_bytes)])
    hints = detect_checksum_hints(p_sum8, ts_offset=2, ts_length=7)
    assert any(h.algorithm == "sum8" and h.offset == 9 and h.data_start == 0 for h in hints)

    # 4) Trailing xor8 over [1..8]
    p_xor8 = b"\xaa\x04" + ts_bytes + bytes([xor8(b"\x04" + ts_bytes)])
    hints = detect_checksum_hints(p_xor8, ts_offset=2, ts_length=7)
    assert any(h.algorithm == "xor8" and h.offset == 9 and h.data_start == 1 for h in hints)


def test_false_positive_rejection_on_random_and_edge_payloads() -> None:
    rng = random.Random(20261229)
    ts = datetime(2026, 12, 21, 15, 30, 45, tzinfo=UTC)
    records = [_header()]

    # 500 deterministic random payloads of varied lengths
    for idx in range(500):
        length = rng.randint(4, 32)
        payload = rng.randbytes(length)
        records.append(_record(_acl_frame(_att_write(0x0010 + (idx % 16), payload)), 0, ts))

    # Edge / adversarial payloads: zeros, 0xFF, invalid date (Feb 30), invalid BCD, old date
    adversarial = [
        b"\x00" * 16,
        b"\xff" * 16,
        struct.pack(">HBBBBB", 2026, 2, 30, 12, 0, 0),  # invalid date
        bytes([0x26, 0x1A, 0x21, 0x21, 0x30, 0x45]),  # invalid BCD nibble
        struct.pack(">HBBBBB", 2020, 1, 1, 0, 0, 0),  # far outside tolerance
        b"2026-02-30T15:30:45Z",  # invalid ISO-8601 date
    ]
    for payload in adversarial:
        records.append(_record(_acl_frame(_att_write(0x0020, payload)), 0, ts))

    # Extreme timestamps (ts_us = 0 and 0xFFFFFFFFFFFFFFFF) must not crash or match
    frame = _acl_frame(_att_write(0x0021, struct.pack("<I", 0)))
    records.append(struct.pack(">IIIIQ", len(frame), len(frame), 0, 0, 0) + frame)
    records.append(
        struct.pack(">IIIIQ", len(frame), len(frame), 0, 0, 0xFFFFFFFFFFFFFFFF) + frame
    )

    parsed = parse_btsnoop_bytes_with_gatt(b"".join(records))
    analysis = analyze_snoop_packets(parsed)
    assert analysis.candidates == ()


def test_cli_analyze_snoop_zip_json_and_markdown_draft_redacted(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    tz_plus_6 = timezone(timedelta(hours=6))
    dt_local = datetime(2026, 12, 21, 21, 30, 45, tzinfo=tz_plus_6)
    dt_utc = dt_local.astimezone(UTC)
    dom3_tz, dom3_time = SmFitDom3Driver().build_sync_packets(dt_local)

    nus_svc = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
    nus_tx = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
    nus_rx = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"

    snoop_bytes = b"".join(
        [
            _header(),
            _record(_acl_frame(_req_read_by_group_type(1, 0xFFFF, 0x2800)), 0, dt_utc),
            _record(_acl_frame(_rsp_primary_services_128([(0x0010, 0x0018, nus_svc)])), 1, dt_utc),
            _record(_acl_frame(_req_read_by_type(0x0010, 0x0018, 0x2803)), 0, dt_utc),
            _record(
                _acl_frame(
                    _rsp_chars_128(
                        [
                            (0x0011, 0x0C, 0x0012, nus_tx),
                            (0x0013, 0x10, 0x0014, nus_rx),
                        ]
                    )
                ),
                1,
                dt_utc,
            ),
            _record(_acl_frame(_rsp_find_info_16([(0x0015, 0x2902)])), 1, dt_utc),
            # Enable notifications on NUS RX CCCD, then send DOM 3 TZ + TIME
            _record(_acl_frame(_att_write(0x0015, b"\x01\x00")), 0, dt_utc),
            _record(_acl_frame(_att_write(0x0012, dom3_tz)), 0, dt_utc),
            _record(_acl_frame(_att_write(0x0012, dom3_time)), 0, dt_utc),
        ]
    )

    bugreport = tmp_path / "bugreport.zip"
    with zipfile.ZipFile(bugreport, "w") as zf:
        zf.writestr("FS/data/misc/bluetooth/logs/btsnoop_hci.log", snoop_bytes)

    # Provide a GATT JSON containing a raw MAC address to verify redaction!
    secret_mac = "DE:AD:BE:EF:12:34"
    gatt_json = tmp_path / "gatt.json"
    gatt_json.write_text(
        json.dumps(
            {
                "address": secret_mac,
                "services": [
                    {
                        "uuid": nus_svc,
                        "description": "Nordic UART",
                        "characteristics": [
                            {
                                "uuid": nus_tx,
                                "handle": "0x0012",
                                "properties": ["write", "write-without-response"],
                                "descriptors": [],
                            },
                            {
                                "uuid": nus_rx,
                                "handle": "0x0014",
                                "properties": ["notify"],
                                "descriptors": [
                                    {"uuid": "00002902-0000-1000-8000-00805f9b34fb"}
                                ],
                            },
                        ],
                    }
                ],
            }
        ),
        encoding="utf-8",
    )

    json_out = tmp_path / "out" / "analysis.json"
    md_out = tmp_path / "out" / "protocol-draft.md"

    rc = main(
        [
            "analyze-snoop",
            str(bugreport),
            "--gatt-json",
            str(gatt_json),
            "--tz-offset",
            "+06:00",
            "--json-out",
            str(json_out),
            "--markdown-draft",
            str(md_out),
        ]
    )
    assert rc == 0
    stdout = capsys.readouterr().out
    assert secret_mac not in stdout
    assert "uint8_y2k_ymdhms" in stdout
    assert "CRC-16/ARC" in stdout

    # Verify sanitized JSON output
    exported = json.loads(json_out.read_text(encoding="utf-8"))
    assert exported["address"] == "REDACTED"
    assert exported["source_file"] == "bugreport.zip"
    assert secret_mac not in json_out.read_text(encoding="utf-8")
    assert len(exported["candidates"]) == 1
    top = exported["candidates"][0]
    assert top["encoding"] == "uint8_y2k_ymdhms"
    assert top["byte_offset"] == 9
    assert top["characteristic_uuid"] == nus_tx
    assert top["checksum_hints"][0]["algorithm"] == "CRC-16/ARC"
    assert exported["cccd_enabled_characteristics"][0]["characteristic_uuid"] == nus_rx

    # Verify sanitized Markdown draft
    md_text = md_out.read_text(encoding="utf-8")
    assert secret_mac not in md_text
    assert str(tmp_path) not in md_text
    assert "Address: `REDACTED`" in md_text
    assert "## Redacted GATT Table (Address: REDACTED)" in md_text
    assert f"**Service UUID:** `{nus_svc}`" in md_text
    assert f"**Write Characteristic UUID:** `{nus_tx}`" in md_text
    assert f"**Notify Characteristic UUID:** `{nus_rx}`" in md_text
    assert "CRC-16/ARC (BE) @4..5 over [6..14]" in md_text
    assert dom3_time.hex().upper() in md_text


def test_cli_analyze_snoop_error_handling(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    empty_log = tmp_path / "empty.log"
    empty_log.write_bytes(_header())

    assert main(["analyze-snoop", str(empty_log), "--tz-offset", "invalid"]) == 1
    assert "Invalid timezone offset" in capsys.readouterr().err

    assert main(["analyze-snoop", str(empty_log), "--handle", "zz"]) == 1
    assert "invalid literal" in capsys.readouterr().err

    with pytest.raises(SystemExit):
        main(["analyze-snoop", str(empty_log), "--tolerance", "-1"])

    with pytest.raises(SystemExit):
        main(["analyze-snoop", str(empty_log), "--tolerance", "nan"])

    # Direct API file check on empty capture returns 0 candidates cleanly
    analysis = analyze_btsnoop_file(empty_log)
    assert analysis.write_packets_analyzed == 0
    assert analysis.candidates == ()


def test_disconnect_isolates_reused_conn_handle_and_clears_pending_fragments() -> None:
    from ble_watch_timesync.snoop import DATALINK_H1

    ts = datetime(2026, 12, 21, 15, 30, 45, tzinfo=UTC)
    disc_payload = bytes([0x05, 0x04, 0x00, 0x40, 0x00, 0x13])  # status=0x00, handle=0x0040
    # Failed disconnect event (status=0x02) must NOT reset the active session.
    failed_disc_payload = bytes([0x05, 0x04, 0x02, 0x40, 0x00, 0x00])

    # Incomplete first fragment for Device A on handle 0x001A (expects 16-byte ATT PDU, sends 8)
    stale_pdu = _att_write(0x001A, b"\xaa" * 13)
    stale_first = struct.pack("<HH", len(stale_pdu), 0x0004) + stale_pdu[:8]
    orphan_cont = stale_pdu[8:]

    def _make_acl(l2cap_or_cont: bytes, *, pb: int, h4: bool) -> bytes:
        acl = struct.pack("<HH", (pb << 12) | 0x0040, len(l2cap_or_cont)) + l2cap_or_cont
        return (bytes([0x02]) + acl) if h4 else acl

    def _make_att(att_pdu: bytes, *, h4: bool) -> bytes:
        l2cap = struct.pack("<HH", len(att_pdu), 0x0004) + att_pdu
        return _make_acl(l2cap, pb=0x00, h4=h4)

    for datalink, h4 in ((DATALINK_H4, True), (DATALINK_H1, False)):
        disc_frame = (bytes([0x04]) + disc_payload) if h4 else disc_payload
        failed_disc_frame = (bytes([0x04]) + failed_disc_payload) if h4 else failed_disc_payload
        disc_flags = 1 if h4 else 0x03

        raw = b"".join(
            [
                _header(datalink),
                # Session 1 (Device A on 0x0040): wider service 0x0008..0x0020 (0xAAAA), char 0x1111
                _record(_make_att(_req_read_by_group_type(1, 0xFFFF, 0x2800), h4=h4), 0, ts),
                _record(
                    _make_att(_rsp_primary_services_16([(0x0008, 0x0020, 0xAAAA)]), h4=h4),
                    1,
                    ts,
                ),
                _record(_make_att(_req_read_by_type(0x0008, 0x0020, 0x2803), h4=h4), 0, ts),
                _record(
                    _make_att(_rsp_chars_16([(0x0019, 0x08, 0x001A, 0x1111)]), h4=h4),
                    1,
                    ts,
                ),
                # Failed disconnect must leave Session 1 active
                _record(failed_disc_frame, disc_flags, ts),
                _record(_make_att(_att_write(0x001A, b"\x01\x01"), h4=h4), 0, ts),
                # Stale fragmented write started just before real disconnect
                _record(_make_acl(stale_first, pb=0x00, h4=h4), 0, ts),
                _record(disc_frame, disc_flags, ts),
                # Orphan continuation on reused 0x0040 must NOT complete Device A's fragment
                _record(_make_acl(orphan_cont, pb=0x01, h4=h4), 0, ts),
                # Session 2 (Watch B on reused 0x0040): service 0x0010..0x001E (0x55FF), char 0x33F1
                _record(_make_att(_req_read_by_group_type(1, 0xFFFF, 0x2800), h4=h4), 0, ts),
                _record(
                    _make_att(_rsp_primary_services_16([(0x0010, 0x001E, 0x55FF)]), h4=h4),
                    1,
                    ts,
                ),
                _record(_make_att(_req_read_by_type(0x0010, 0x001E, 0x2803), h4=h4), 0, ts),
                _record(
                    _make_att(_rsp_chars_16([(0x0019, 0x08, 0x001A, 0x33F1)]), h4=h4),
                    1,
                    ts,
                ),
                _record(_make_att(_att_write(0x001A, b"\x02\x02"), h4=h4), 0, ts),
                # Session 3 (cached reconnect on 0x0040 with no discovery) falls back to Watch B
                _record(disc_frame, disc_flags, ts),
                _record(_make_att(_att_write(0x001A, b"\x03\x03"), h4=h4), 0, ts),
            ]
        )

        parsed_bytes = parse_btsnoop_bytes_with_gatt(raw)
        parsed_stream = parse_btsnoop_stream_with_gatt(io.BytesIO(raw), chunk_size=17)
        assert parsed_bytes == parsed_stream
        assert [p.payload for p in parsed_bytes.packets] == [b"\x01\x01", b"\x02\x02", b"\x03\x03"]

        info0 = parsed_bytes.resolve_packet(0)
        assert info0 is not None
        assert info0.uuid == "00001111-0000-1000-8000-00805f9b34fb"
        assert info0.service_uuid == "0000aaaa-0000-1000-8000-00805f9b34fb"

        info1 = parsed_bytes.resolve_packet(1)
        assert info1 is not None
        assert info1.uuid == "000033f1-0000-1000-8000-00805f9b34fb"
        assert info1.service_uuid == "000055ff-0000-1000-8000-00805f9b34fb"

        info2 = parsed_bytes.resolve_packet(2)
        assert info2 is not None
        assert info2.uuid == "000033f1-0000-1000-8000-00805f9b34fb"


async def test_inspect_json_exports_descriptor_handles_for_cached_snoop_analysis(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    import sys
    from types import SimpleNamespace

    from ble_watch_timesync.analyzer import render_markdown_draft
    from ble_watch_timesync.cli import _cmd_inspect

    nus_svc = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
    nus_tx = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
    nus_rx = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"
    cccd_uuid = "00002902-0000-1000-8000-00805f9b34fb"

    fake_services = [
        SimpleNamespace(
            uuid=nus_svc,
            description="Nordic UART",
            characteristics=[
                SimpleNamespace(
                    uuid=nus_tx,
                    handle=0x0012,
                    properties=["write"],
                    description="NUS TX",
                    descriptors=[],
                ),
                SimpleNamespace(
                    uuid=nus_rx,
                    handle=0x0014,
                    properties=["notify"],
                    description="NUS RX",
                    descriptors=[
                        SimpleNamespace(
                            uuid=cccd_uuid,
                            handle=0x0015,
                            description="Client Characteristic Configuration",
                        )
                    ],
                ),
            ],
        )
    ]

    class _FakeInspectClient:
        services = fake_services

        def __init__(self, _address: str, timeout: float) -> None:
            assert timeout == 5.0

        async def __aenter__(self) -> _FakeInspectClient:
            return self

        async def __aexit__(self, *_args: object) -> None:
            return None

    monkeypatch.setitem(
        sys.modules,
        "bleak",
        SimpleNamespace(
            BleakClient=_FakeInspectClient,
            BleakError=type("BleakError", (Exception,), {}),
        ),
    )

    gatt_json = tmp_path / "gatt.json"
    rc = await _cmd_inspect("AA:BB:CC:DD:EE:FF", 5.0, gatt_json, include_address=False)
    assert rc == 0

    exported = json.loads(gatt_json.read_text(encoding="utf-8"))
    assert exported["services"][0]["characteristics"][1]["descriptors"][0]["handle"] == "0x0015"

    # Cached-GATT capture (no in-log discovery): only CCCD write + DOM 3 time write
    tz_plus_6 = timezone(timedelta(hours=6))
    dt_local = datetime(2026, 12, 21, 21, 30, 45, tzinfo=tz_plus_6)
    dt_utc = dt_local.astimezone(UTC)
    _tz_pkt, time_pkt = SmFitDom3Driver().build_sync_packets(dt_local)

    log_path = tmp_path / "cached.log"
    log_path.write_bytes(
        b"".join(
            [
                _header(),
                _record(_acl_frame(_att_write(0x0015, b"\x01\x00")), 0, dt_utc),
                _record(_acl_frame(_att_write(0x0012, time_pkt)), 0, dt_utc),
            ]
        )
    )

    analysis = analyze_btsnoop_file(log_path, gatt_json_path=gatt_json)
    assert analysis.cccd_enabled_chars == ((nus_svc, nus_rx, 0x0015),)
    md = render_markdown_draft(analysis)
    assert f"**Notify Characteristic UUID:** `{nus_rx}`" in md


def test_analyze_snoop_packets_rejects_non_finite_tolerance() -> None:
    parsed = parse_btsnoop_bytes_with_gatt(_header())
    for bad in (float("nan"), float("inf"), float("-inf")):
        with pytest.raises(ValueError, match="finite"):
            analyze_snoop_packets(parsed, tolerance_seconds=bad)


def test_window_plan_boundaries_rollovers_regex_chars_and_wide_tolerance() -> None:
    tz_plus_6 = timezone(timedelta(hours=6))
    dt_y2000 = datetime(2000, 1, 1, 0, 0, 0, tzinfo=UTC)
    dt_month_end = datetime(2026, 1, 31, 23, 59, 59, tzinfo=UTC)
    dt_month_next = datetime(2026, 2, 1, 0, 0, 1, tzinfo=UTC)
    dt_hi16_lo = datetime(1970, 1, 1, tzinfo=UTC) + timedelta(seconds=(27433 << 16) - 1)
    dt_hi16_hi = datetime(1970, 1, 1, tzinfo=UTC) + timedelta(seconds=(27433 << 16))
    dt_2056 = datetime(2056, 8, 8, 8, 8, 8, tzinfo=UTC)

    # Order intentionally jumps across months/years to exercise window cache invalidation.
    raw = b"".join(
        [
            _header(),
            _record(
                _acl_frame(
                    _att_write(
                        0x0011,
                        b".*+?[](){}^$|\\"
                        + KospetT2Driver().encode_time_payload(dt_month_end.astimezone(tz_plus_6)),
                    )
                ),
                0,
                dt_month_end,
            ),
            _record(
                _acl_frame(_att_write(0x0012, b"2000-01-01T00:00:00Z")),
                0,
                dt_y2000,
            ),
            _record(
                _acl_frame(
                    _att_write(
                        0x0013,
                        StandardCtsDriver().encode_time_payload(
                            dt_month_next.astimezone(tz_plus_6)
                        ),
                    )
                ),
                0,
                dt_month_next,
            ),
            _record(
                _acl_frame(_att_write(0x0014, struct.pack("<I", int(dt_hi16_lo.timestamp())))),
                0,
                dt_hi16_lo,
            ),
            _record(
                _acl_frame(_att_write(0x0015, struct.pack(">I", int(dt_hi16_hi.timestamp())))),
                0,
                dt_hi16_hi,
            ),
            _record(
                _acl_frame(_att_write(0x0016, StandardCtsDriver().encode_time_payload(dt_2056))),
                0,
                dt_2056,
            ),
        ]
    )

    parsed = parse_btsnoop_bytes_with_gatt(raw)

    # Default narrow window (fast needle + prefilter path)
    narrow = analyze_snoop_packets(parsed)
    assert {c.handle for c in narrow.candidates} == {
        0x0011,
        0x0012,
        0x0013,
        0x0014,
        0x0015,
        0x0016,
    }

    # Explicit -12:00 at 2000-01-01Z (empty wall-time ym_range) still matches explicit-TZ ISO-8601
    at_min_year = analyze_snoop_packets(parsed, tz_offset_minutes=-720, tolerance_seconds=60.0)
    assert 0x0012 in {c.handle for c in at_min_year.candidates}

    # Wide tolerance (> 6 months) exercises fallback byte-scan path and matches all 6 packets
    wide = analyze_snoop_packets(parsed, tolerance_seconds=25_000_000.0)
    assert {c.handle for c in wide.candidates} == {
        0x0011,
        0x0012,
        0x0013,
        0x0014,
        0x0015,
        0x0016,
    }

