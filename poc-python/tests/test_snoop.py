"""Offline unit tests for the BTSnoop v1 ATT parser and parse-snoop CLI."""

from __future__ import annotations

import io
import struct
import zipfile
from datetime import UTC, datetime
from pathlib import Path

import pytest

import ble_watch_timesync.snoop as snoop_module
from ble_watch_timesync.cli import main
from ble_watch_timesync.snoop import (
    BTSNOOP_EPOCH_DELTA_US,
    DATALINK_H1,
    DATALINK_H4,
    MAX_RECORD_FRAME_BYTES,
    parse_btsnoop_bytes,
    parse_btsnoop_file,
    parse_btsnoop_stream,
)


def _btsnoop_ts(dt: datetime) -> int:
    return int(round(dt.timestamp() * 1_000_000)) + BTSNOOP_EPOCH_DELTA_US


def _build_header(datalink: int = DATALINK_H4, version: int = 1) -> bytes:
    return struct.pack(">8sII", b"btsnoop\x00", version, datalink)


def _build_record(frame: bytes, flags: int, ts: datetime) -> bytes:
    header = struct.pack(">IIIIQ", len(frame), len(frame), flags, 0, _btsnoop_ts(ts))
    return header + frame


def _build_att_acl_frame(
    opcode: int,
    handle: int,
    payload: bytes,
    *,
    cid: int = 0x0004,
    pb_flag: int = 0x00,
    include_h4_indicator: bool = True,
    h4_indicator: int = 0x02,
) -> bytes:
    att_pdu = bytes([opcode]) + handle.to_bytes(2, "little") + payload
    l2cap = struct.pack("<HH", len(att_pdu), cid) + att_pdu
    acl_handle_flags = (pb_flag << 12) | 0x0040
    acl = struct.pack("<HH", acl_handle_flags, len(l2cap)) + l2cap
    if include_h4_indicator:
        return bytes([h4_indicator]) + acl
    return acl


def test_parse_all_supported_att_opcodes() -> None:
    t0 = datetime(2026, 5, 13, 12, 0, 0, 123_000, tzinfo=UTC)
    t1 = datetime(2026, 5, 13, 12, 0, 1, 0, tzinfo=UTC)
    t2 = datetime(2026, 5, 13, 12, 0, 2, 0, tzinfo=UTC)
    t3 = datetime(2026, 5, 13, 12, 0, 3, 0, tzinfo=UTC)

    data = b"".join(
        [
            _build_header(DATALINK_H4),
            _build_record(_build_att_acl_frame(0x12, 0x001A, b"\x01\x02"), flags=0, ts=t0),
            _build_record(_build_att_acl_frame(0x52, 0x001A, b"\xaa\xbb\xcc"), flags=0, ts=t1),
            _build_record(_build_att_acl_frame(0x1B, 0x001D, b"\xfe"), flags=1, ts=t2),
            _build_record(_build_att_acl_frame(0x1D, 0x001F, b"\x99\x00"), flags=1, ts=t3),
        ]
    )

    packets = parse_btsnoop_bytes(data)
    assert len(packets) == 4

    assert packets[0].index == 1
    assert packets[0].timestamp == t0
    assert packets[0].direction == "TX"
    assert packets[0].opcode == 0x12
    assert packets[0].opcode_name == "WRITE_REQ"
    assert packets[0].handle == 0x001A
    assert packets[0].payload == b"\x01\x02"

    assert packets[1].opcode == 0x52
    assert packets[1].opcode_name == "WRITE_CMD"
    assert packets[1].direction == "TX"
    assert packets[1].payload == b"\xaa\xbb\xcc"

    assert packets[2].opcode == 0x1B
    assert packets[2].opcode_name == "NOTIFY"
    assert packets[2].direction == "RX"
    assert packets[2].handle == 0x001D

    assert packets[3].opcode == 0x1D
    assert packets[3].opcode_name == "INDICATE"
    assert packets[3].direction == "RX"
    assert packets[3].handle == 0x001F
    assert packets[3].payload.hex() == "9900"


def test_skips_non_att_non_acl_and_continuation_fragments() -> None:
    ts = datetime(2026, 6, 1, 8, 30, 0, tzinfo=UTC)
    data = b"".join(
        [
            _build_header(DATALINK_H4),
            # Non-ATT L2CAP channel (SMP = 0x0006)
            _build_record(_build_att_acl_frame(0x12, 0x001A, b"\x01", cid=0x0006), 0, ts),
            # Non-ACL H4 packet (HCI event = 0x04)
            _build_record(_build_att_acl_frame(0x12, 0x001A, b"\x02", h4_indicator=0x04), 0, ts),
            # ACL continuation fragment (pb_flag = 0x01)
            _build_record(_build_att_acl_frame(0x12, 0x001A, b"\x03", pb_flag=0x01), 0, ts),
            # Valid ATT write
            _build_record(_build_att_acl_frame(0x52, 0x0022, b"\xde\xad"), 0, ts),
        ]
    )

    packets = parse_btsnoop_bytes(data)
    assert len(packets) == 1
    assert packets[0].index == 4
    assert packets[0].handle == 0x0022
    assert packets[0].payload == b"\xde\xad"


def test_h1_datalink_skips_command_event_flag() -> None:
    ts = datetime(2026, 6, 1, 9, 0, 0, tzinfo=UTC)
    frame = _build_att_acl_frame(0x12, 0x001A, b"\x05", include_h4_indicator=False)
    data = b"".join(
        [
            _build_header(DATALINK_H1),
            _build_record(frame, flags=0x02, ts=ts),  # command/event -> skip
            _build_record(frame, flags=0x00, ts=ts),  # data TX -> keep
        ]
    )
    packets = parse_btsnoop_bytes(data)
    assert len(packets) == 1
    assert packets[0].index == 2
    assert packets[0].payload == b"\x05"


def test_truncated_trailing_record_stops_cleanly() -> None:
    ts = datetime(2026, 6, 2, 10, 0, 0, tzinfo=UTC)
    valid = _build_record(_build_att_acl_frame(0x52, 0x001A, b"\x11"), flags=0, ts=ts)
    # Header claims 50 bytes, but only 5 bytes follow.
    truncated = struct.pack(">IIIIQ", 50, 50, 0, 0, _btsnoop_ts(ts)) + b"\x02\x00\x00\x00\x00"
    packets = parse_btsnoop_bytes(_build_header(DATALINK_H4) + valid + truncated)
    assert len(packets) == 1
    assert packets[0].payload == b"\x11"


def test_invalid_header_raises_value_error() -> None:
    with pytest.raises(ValueError, match="bad magic"):
        parse_btsnoop_bytes(b"notmagic\x00\x00\x00\x01\x00\x00\x03\xea")


def test_parse_zip_archive_with_btsnoop_and_missing_log(tmp_path: Path) -> None:
    ts = datetime(2026, 7, 4, 15, 0, 0, tzinfo=UTC)
    snoop_bytes = _build_header(DATALINK_H4) + _build_record(
        _build_att_acl_frame(0x12, 0x001A, b"\xca\xfe"), flags=0, ts=ts
    )

    bugreport = tmp_path / "bugreport.zip"
    with zipfile.ZipFile(bugreport, "w") as zf:
        zf.writestr("FS/data/misc/bluetooth/logs/btsnoop_hci.log", snoop_bytes)

    packets = parse_btsnoop_file(bugreport)
    assert len(packets) == 1
    assert packets[0].payload.hex() == "cafe"

    empty_zip = tmp_path / "empty.zip"
    with zipfile.ZipFile(empty_zip, "w") as zf:
        zf.writestr("readme.txt", "nothing here")

    with pytest.raises(ValueError, match="No \\*btsnoop\\*\\.log"):
        parse_btsnoop_file(empty_zip)


def test_cli_parse_snoop_filters_writes_and_handle(
    tmp_path: Path,
    capsys: pytest.CaptureFixture[str],
) -> None:
    ts = datetime(2026, 8, 10, 6, 45, 0, tzinfo=UTC)
    log_file = tmp_path / "btsnoop_hci.log"
    log_file.write_bytes(
        b"".join(
            [
                _build_header(DATALINK_H4),
                _build_record(_build_att_acl_frame(0x12, 0x001A, b"\x01\x02"), flags=0, ts=ts),
                _build_record(_build_att_acl_frame(0x1B, 0x001A, b"\x03\x04"), flags=1, ts=ts),
                _build_record(_build_att_acl_frame(0x52, 0x002B, b"\x05\x06"), flags=0, ts=ts),
            ]
        )
    )

    exit_code = main(
        ["parse-snoop", str(log_file), "--writes-only", "--handle", "0x001a"]
    )
    assert exit_code == 0
    out = capsys.readouterr().out
    assert "WRITE_REQ" in out
    assert "0102" in out
    assert "NOTIFY" not in out
    assert "0506" not in out


def test_handles_extreme_timestamps_safely() -> None:
    frame = _build_att_acl_frame(0x52, 0x001A, b"\x01")
    rec_zero = struct.pack(">IIIIQ", len(frame), len(frame), 0, 0, 0) + frame
    rec_max = struct.pack(">IIIIQ", len(frame), len(frame), 0, 0, 0xFFFFFFFFFFFFFFFF) + frame
    packets = parse_btsnoop_bytes(_build_header(DATALINK_H4) + rec_zero + rec_max)
    assert len(packets) == 2
    assert packets[0].timestamp.tzinfo == UTC
    assert packets[1].timestamp.tzinfo == UTC


def test_corrupt_and_oversized_zip_archives(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    corrupt = tmp_path / "corrupt.zip"
    corrupt.write_bytes(b"PK\x03\x04corrupt")
    with pytest.raises(ValueError, match="Corrupt zip"):
        parse_btsnoop_file(corrupt)

    exit_code = main(["parse-snoop", str(corrupt)])
    assert exit_code == 1
    assert "Failed to parse BTSnoop file" in capsys.readouterr().err

    ts = datetime(2026, 7, 4, 15, 0, 0, tzinfo=UTC)
    snoop_bytes = _build_header(DATALINK_H4) + _build_record(
        _build_att_acl_frame(0x12, 0x001A, b"\xca\xfe"), flags=0, ts=ts
    )
    big_zip = tmp_path / "big.zip"
    with zipfile.ZipFile(big_zip, "w") as zf:
        zf.writestr("btsnoop_hci.log", snoop_bytes)

    with pytest.raises(ValueError, match="exceeds max size"):
        parse_btsnoop_file(big_zip, max_bytes=16)


def test_cli_rejects_negative_limit_and_non_positive_timeout(tmp_path: Path) -> None:
    dummy = tmp_path / "empty.log"
    dummy.write_bytes(_build_header(DATALINK_H4))
    with pytest.raises(SystemExit):
        main(["parse-snoop", str(dummy), "--limit", "-1"])
    with pytest.raises(SystemExit):
        main(["scan", "--timeout", "0"])
    with pytest.raises(SystemExit):
        main(["sync", "--driver", "cts", "--address", "00:00:00:00:00:00", "--timeout", "-2"])


def test_inline_handle_filter_and_early_limit_stop(tmp_path: Path) -> None:
    ts = datetime(2026, 9, 1, 10, 0, 0, tzinfo=UTC)
    truncated_tail = struct.pack(">IIIIQ", 500, 500, 0, 0, _btsnoop_ts(ts)) + b"\x02\x00"
    data = b"".join(
        [
            _build_header(DATALINK_H4),
            _build_record(_build_att_acl_frame(0x12, 0x001A, b"\x01"), flags=0, ts=ts),
            _build_record(_build_att_acl_frame(0x12, 0x002B, b"\x02"), flags=0, ts=ts),
            _build_record(_build_att_acl_frame(0x52, 0x001A, b"\x03"), flags=0, ts=ts),
            truncated_tail,
        ]
    )

    by_bytes = parse_btsnoop_bytes(data, handle=0x001A, limit=1)
    assert len(by_bytes) == 1
    assert by_bytes[0].handle == 0x001A
    assert by_bytes[0].payload == b"\x01"

    log_file = tmp_path / "btsnoop_hci.log"
    log_file.write_bytes(data)
    by_log = parse_btsnoop_file(log_file, handle=0x001A, limit=1)
    assert len(by_log) == 1
    assert by_log[0].payload == b"\x01"

    zip_file = tmp_path / "bugreport.zip"
    with zipfile.ZipFile(zip_file, "w") as zf:
        zf.writestr("FS/data/misc/bluetooth/logs/btsnoop_hci.log", data)
    by_zip = parse_btsnoop_file(zip_file, handle=0x001A, limit=2)
    assert [pkt.payload for pkt in by_zip] == [b"\x01", b"\x03"]

    stream = io.BytesIO(data)
    streamed = parse_btsnoop_stream(stream, handle=0x001A, limit=1, chunk_size=64)
    assert len(streamed) == 1
    assert stream.tell() < len(data) - len(truncated_tail)


def test_rejects_oversized_record_incl_len() -> None:
    ts = datetime(2026, 9, 2, 10, 0, 0, tzinfo=UTC)
    bogus = struct.pack(
        ">IIIIQ", MAX_RECORD_FRAME_BYTES + 1, MAX_RECORD_FRAME_BYTES + 1, 0, 0, _btsnoop_ts(ts)
    )
    raw = _build_header(DATALINK_H4) + bogus
    with pytest.raises(ValueError, match="incl_len exceeds max frame size"):
        parse_btsnoop_bytes(raw)
    with pytest.raises(ValueError, match="incl_len exceeds max frame size"):
        parse_btsnoop_stream(io.BytesIO(raw))


def test_cli_rejects_nan_and_inf_timeout(tmp_path: Path) -> None:
    dummy = tmp_path / "empty.log"
    dummy.write_bytes(_build_header(DATALINK_H4))
    with pytest.raises(SystemExit):
        main(["scan", "--timeout", "nan"])
    with pytest.raises(SystemExit):
        main(["scan", "--timeout", "inf"])


def test_empty_log_file_raises_value_error(tmp_path: Path) -> None:
    empty_log = tmp_path / "empty.log"
    empty_log.write_bytes(b"")
    with pytest.raises(ValueError, match="Invalid BTSnoop header"):
        parse_btsnoop_file(empty_log)


def test_stream_chunk_boundaries_match_bytes() -> None:
    ts = datetime(2026, 9, 3, 10, 0, 0, tzinfo=UTC)
    data = b"".join(
        [
            _build_header(DATALINK_H4),
            _build_record(_build_att_acl_frame(0x12, 0x001A, b"\x01\x02\x03"), flags=0, ts=ts),
            _build_record(_build_att_acl_frame(0x1B, 0x002B, b"\x04\x05"), flags=1, ts=ts),
            _build_record(_build_att_acl_frame(0x52, 0x003C, b"\x06" * 40), flags=0, ts=ts),
        ]
    )
    expected = parse_btsnoop_bytes(data)
    actual = parse_btsnoop_stream(io.BytesIO(data), chunk_size=17)
    assert actual == expected


def test_cli_non_ble_commands_do_not_import_bleak(tmp_path: Path) -> None:
    import subprocess
    import sys

    log_file = tmp_path / "btsnoop_hci.log"
    log_file.write_bytes(_build_header(DATALINK_H4))

    commands = [
        ["--help"],
        ["sync", "--driver", "cts", "--address", "00:00:00:00:00:00", "--dry-run"],
        ["parse-snoop", str(log_file)],
        ["analyze-snoop", str(log_file)],
    ]
    probe = (
        "import sys; "
        "from ble_watch_timesync.cli import main; "
        "rc = 0\n"
        "try:\n"
        "    rc = main(sys.argv[1:])\n"
        "except SystemExit as exc:\n"
        "    rc = int(exc.code or 0)\n"
        "assert 'bleak' not in sys.modules, 'bleak was imported unnecessarily'\n"
        "raise SystemExit(rc)"
    )
    for argv in commands:
        result = subprocess.run(
            [sys.executable, "-c", probe, *argv],
            capture_output=True,
            text=True,
            check=False,
        )
        assert result.returncode == 0, f"argv={argv} stderr={result.stderr}"


def test_parse_btsnoop_stream_enforces_max_bytes_mid_stream() -> None:
    ts = datetime(2026, 9, 4, 10, 0, 0, tzinfo=UTC)
    frame = _build_att_acl_frame(0x12, 0x001A, b"\x01\x02")
    raw = _build_header(DATALINK_H4) + _build_record(frame, flags=0, ts=ts) * 3
    with pytest.raises(ValueError, match="max size"):
        parse_btsnoop_stream(io.BytesIO(raw), chunk_size=16, max_bytes=40)


def test_parse_btsnoop_file_detects_pk_magic_zip_without_extension(tmp_path: Path) -> None:
    ts = datetime(2026, 9, 5, 10, 0, 0, tzinfo=UTC)
    snoop_bytes = _build_header(DATALINK_H4) + _build_record(
        _build_att_acl_frame(0x12, 0x001A, b"\xbe\xef"), flags=0, ts=ts
    )
    archive = tmp_path / "bugreport_no_ext.bin"
    with zipfile.ZipFile(archive, "w") as zf:
        zf.writestr("btsnoop_hci.log", snoop_bytes)

    packets = parse_btsnoop_file(archive)
    assert len(packets) == 1
    assert packets[0].payload.hex() == "beef"


def _build_acl_raw_frame(
    acl_payload: bytes,
    *,
    conn_handle: int = 0x0040,
    pb_flag: int = 0x00,
    include_h4_indicator: bool = True,
) -> bytes:
    acl_handle_flags = (pb_flag << 12) | (conn_handle & 0x0FFF)
    acl = struct.pack("<HH", acl_handle_flags, len(acl_payload)) + acl_payload
    if include_h4_indicator:
        return bytes([0x02]) + acl
    return acl


def _build_fragmented_att_frames(
    opcode: int,
    handle: int,
    payload: bytes,
    chunk_sizes: list[int],
    *,
    conn_handle: int = 0x0040,
    start_pb_flag: int = 0x00,
    cid: int = 0x0004,
    include_h4_indicator: bool = True,
) -> list[bytes]:
    att_pdu = bytes([opcode]) + handle.to_bytes(2, "little") + payload
    assert sum(chunk_sizes) == len(att_pdu)
    frames: list[bytes] = []
    pos = 0
    for idx, size in enumerate(chunk_sizes):
        piece = att_pdu[pos : pos + size]
        pos += size
        if idx == 0:
            l2cap = struct.pack("<HH", len(att_pdu), cid) + piece
            frames.append(
                _build_acl_raw_frame(
                    l2cap,
                    conn_handle=conn_handle,
                    pb_flag=start_pb_flag,
                    include_h4_indicator=include_h4_indicator,
                )
            )
        else:
            frames.append(
                _build_acl_raw_frame(
                    piece,
                    conn_handle=conn_handle,
                    pb_flag=0x01,
                    include_h4_indicator=include_h4_indicator,
                )
            )
    return frames


def test_zip_fallback_to_rotated_log_last_and_cfa_archives(tmp_path: Path) -> None:
    ts = datetime(2026, 10, 1, 12, 0, 0, tzinfo=UTC)
    header_only = _build_header(DATALINK_H4)
    active_log = header_only + _build_record(
        _build_att_acl_frame(0x12, 0x001A, b"\xaa\x01"), flags=0, ts=ts
    )
    rotated_log = header_only + _build_record(
        _build_att_acl_frame(0x52, 0x001A, b"\xbb\x02"), flags=0, ts=ts
    )
    cfa_log = header_only + _build_record(
        _build_att_acl_frame(0x1B, 0x001D, b"\xcc\x03"), flags=1, ts=ts
    )

    # 1) Header-only btsnoop_hci.log -> falls back to non-empty btsnoop_hci.log.last
    rotated_zip = tmp_path / "bugreport_rotated.zip"
    with zipfile.ZipFile(rotated_zip, "w") as zf:
        zf.writestr("FS/data/misc/bluetooth/logs/btsnoop_hci.log", header_only)
        zf.writestr("FS/data/misc/bluetooth/logs/btsnoop_hci.log.last", rotated_log)
    packets = parse_btsnoop_file(rotated_zip)
    assert len(packets) == 1
    assert packets[0].payload == b"\xbb\x02"

    # 2) Non-empty btsnoop_hci.log is still preferred over btsnoop_hci.log.last
    both_non_empty = tmp_path / "bugreport_both.zip"
    with zipfile.ZipFile(both_non_empty, "w") as zf:
        zf.writestr("FS/data/misc/bluetooth/logs/btsnoop_hci.log.last", rotated_log)
        zf.writestr("FS/data/misc/bluetooth/logs/btsnoop_hci.log", active_log)
    packets = parse_btsnoop_file(both_non_empty)
    assert len(packets) == 1
    assert packets[0].payload == b"\xaa\x01"

    # 3) Absent btsnoop_hci.log with only rotated .log.last
    only_last = tmp_path / "bugreport_only_last.zip"
    with zipfile.ZipFile(only_last, "w") as zf:
        zf.writestr("FS/data/misc/bluetooth/logs/btsnoop_hci.log.last", rotated_log)
    packets = parse_btsnoop_file(only_last)
    assert len(packets) == 1
    assert packets[0].payload == b"\xbb\x02"

    # 4) hci_snoop*.cfa archive (and fallback when btsnoop_hci.log is header-only)
    cfa_zip = tmp_path / "bugreport_cfa.zip"
    with zipfile.ZipFile(cfa_zip, "w") as zf:
        zf.writestr("FS/data/misc/bluetooth/logs/btsnoop_hci.log", header_only)
        zf.writestr("FS/data/log/bt/hci_snoop20261001120000.cfa", cfa_log)
    packets = parse_btsnoop_file(cfa_zip)
    assert len(packets) == 1
    assert packets[0].opcode == 0x1B
    assert packets[0].payload == b"\xcc\x03"

    # 5) Other rotated *btsnoop*.log* variant (e.g. btsnoop_hci.log.filtered)
    filtered_zip = tmp_path / "bugreport_filtered.zip"
    with zipfile.ZipFile(filtered_zip, "w") as zf:
        zf.writestr("FS/data/misc/bluetooth/logs/btsnoop_hci.log.filtered", rotated_log)
    packets = parse_btsnoop_file(filtered_zip)
    assert len(packets) == 1
    assert packets[0].payload == b"\xbb\x02"

    # 6) Only header-only btsnoop_hci.log -> still returns empty list cleanly
    header_only_zip = tmp_path / "bugreport_header_only.zip"
    with zipfile.ZipFile(header_only_zip, "w") as zf:
        zf.writestr("FS/data/misc/bluetooth/logs/btsnoop_hci.log", header_only)
    assert parse_btsnoop_file(header_only_zip) == []


def test_reassembles_fragmented_tx_and_rx_att_packets_bytes_and_stream(tmp_path: Path) -> None:
    t0 = datetime(2026, 10, 2, 9, 0, 0, tzinfo=UTC)
    t1 = datetime(2026, 10, 2, 9, 0, 1, tzinfo=UTC)
    t2 = datetime(2026, 10, 2, 9, 0, 2, tzinfo=UTC)

    tx_payload = bytes(range(36))  # 39-byte ATT PDU (> 20-byte MTU)
    rx_payload = bytes(range(100, 128))  # 31-byte ATT PDU

    # Split TX into 3 ACL fragments (including tiny 2-byte final fragment < 12 bytes total)
    tx_frames = _build_fragmented_att_frames(
        0x52, 0x001A, tx_payload, [20, 17, 2], conn_handle=0x0040, start_pb_flag=0x00
    )
    # Split RX into 2 ACL fragments with PB=0x02 start on same conn_handle (interleaved!)
    rx_frames = _build_fragmented_att_frames(
        0x1B, 0x001D, rx_payload, [15, 16], conn_handle=0x0040, start_pb_flag=0x02
    )
    # Split another connection's TX where first fragment has only 1 byte of ATT header
    other_payload = b"\xde\xad\xbe\xef" * 4
    other_frames = _build_fragmented_att_frames(
        0x12, 0x0022, other_payload, [1, 2, 16], conn_handle=0x0041, start_pb_flag=0x00
    )

    data = b"".join(
        [
            _build_header(DATALINK_H4),
            _build_record(tx_frames[0], flags=0, ts=t0),
            _build_record(rx_frames[0], flags=1, ts=t0),
            _build_record(other_frames[0], flags=0, ts=t0),
            _build_record(tx_frames[1], flags=0, ts=t1),
            _build_record(rx_frames[1], flags=1, ts=t1),  # completes RX (record 5)
            _build_record(other_frames[1], flags=0, ts=t1),
            _build_record(tx_frames[2], flags=0, ts=t2),  # completes TX (record 7)
            _build_record(other_frames[2], flags=0, ts=t2),  # completes other TX (record 8)
        ]
    )

    by_bytes = parse_btsnoop_bytes(data)
    by_stream = parse_btsnoop_stream(io.BytesIO(data), chunk_size=13)
    assert by_bytes == by_stream
    assert len(by_bytes) == 3

    assert by_bytes[0].direction == "RX"
    assert by_bytes[0].opcode == 0x1B
    assert by_bytes[0].handle == 0x001D
    assert by_bytes[0].payload == rx_payload

    assert by_bytes[1].direction == "TX"
    assert by_bytes[1].opcode == 0x52
    assert by_bytes[1].handle == 0x001A
    assert by_bytes[1].payload == tx_payload

    assert by_bytes[2].direction == "TX"
    assert by_bytes[2].opcode == 0x12
    assert by_bytes[2].handle == 0x0022
    assert by_bytes[2].payload == other_payload

    # Inline handle filter + early limit stop still work with fragmented packets
    filtered = parse_btsnoop_bytes(data, handle=0x001A, limit=1)
    assert len(filtered) == 1
    assert filtered[0].payload == tx_payload

    log_file = tmp_path / "fragmented.log"
    log_file.write_bytes(data)
    assert parse_btsnoop_file(log_file) == by_bytes


def test_reassembles_fragmented_h1_datalink() -> None:
    ts = datetime(2026, 10, 2, 10, 0, 0, tzinfo=UTC)
    payload = b"\x55" * 30
    frames = _build_fragmented_att_frames(
        0x12,
        0x001A,
        payload,
        [16, 17],
        conn_handle=0x0040,
        start_pb_flag=0x00,
        include_h4_indicator=False,
    )
    data = b"".join(
        [
            _build_header(DATALINK_H1),
            _build_record(frames[0], flags=0x00, ts=ts),
            _build_record(frames[1], flags=0x00, ts=ts),
        ]
    )
    assert parse_btsnoop_bytes(data)[0].payload == payload
    assert parse_btsnoop_stream(io.BytesIO(data), chunk_size=11)[0].payload == payload


def test_orphan_and_oversized_continuations_handled_safely(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    ts = datetime(2026, 10, 3, 12, 0, 0, tzinfo=UTC)

    # 1) Orphan PB=0x01 continuation + stale ATT start reset by non-ATT SMP start
    stale_att_start = _build_fragmented_att_frames(
        0x12, 0x001A, b"\xaa" * 20, [10, 13], conn_handle=0x0040
    )[0]
    smp_start = _build_att_acl_frame(0x12, 0x001A, b"\x01\x02", cid=0x0006)
    orphan_cont = _build_acl_raw_frame(b"\xbb" * 13, conn_handle=0x0040, pb_flag=0x01)

    # 2) Oversized continuation exceeding expected l2cap_len is discarded cleanly
    overflow_start = _build_fragmented_att_frames(
        0x52, 0x001A, b"\xcc" * 10, [8, 5], conn_handle=0x0040
    )[0]
    overflow_cont = _build_acl_raw_frame(b"\xdd" * 12, conn_handle=0x0040, pb_flag=0x01)

    # 3) Subsequent valid packet on same conn_handle still parses cleanly
    valid_after = _build_att_acl_frame(0x52, 0x001A, b"\xfe\xed")

    data = b"".join(
        [
            _build_header(DATALINK_H4),
            _build_record(orphan_cont, flags=0, ts=ts),
            _build_record(stale_att_start, flags=0, ts=ts),
            _build_record(smp_start, flags=0, ts=ts),
            _build_record(orphan_cont, flags=0, ts=ts),
            _build_record(overflow_start, flags=0, ts=ts),
            _build_record(overflow_cont, flags=0, ts=ts),
            _build_record(valid_after, flags=0, ts=ts),
        ]
    )

    by_bytes = parse_btsnoop_bytes(data)
    by_stream = parse_btsnoop_stream(io.BytesIO(data), chunk_size=19)
    assert by_bytes == by_stream
    assert len(by_bytes) == 1
    assert by_bytes[0].payload == b"\xfe\xed"

    # 4) Start packet whose l2cap_len exceeds MAX_RECORD_FRAME_BYTES is ignored safely
    monkeypatch.setattr(snoop_module, "MAX_RECORD_FRAME_BYTES", 64)
    huge_l2cap_start = _build_acl_raw_frame(
        struct.pack("<HH", 100, 0x0004) + bytes([0x52, 0x1A, 0x00]) + b"\x11" * 10,
        conn_handle=0x0040,
        pb_flag=0x00,
    )
    huge_cont = _build_acl_raw_frame(b"\x22" * 20, conn_handle=0x0040, pb_flag=0x01)
    capped_data = b"".join(
        [
            _build_header(DATALINK_H4),
            _build_record(huge_l2cap_start, flags=0, ts=ts),
            _build_record(huge_cont, flags=0, ts=ts),
            _build_record(valid_after, flags=0, ts=ts),
        ]
    )
    assert [p.payload for p in parse_btsnoop_bytes(capped_data)] == [b"\xfe\xed"]
    assert [p.payload for p in parse_btsnoop_stream(io.BytesIO(capped_data), chunk_size=16)] == [
        b"\xfe\xed"
    ]


def test_corrupt_deflate_encrypted_and_unsupported_zip_raise_value_error(
    tmp_path: Path,
    capsys: pytest.CaptureFixture[str],
) -> None:
    payload = _build_header(DATALINK_H4) + (b"ABCDEFGHIJKLMNOP" * 200)
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("btsnoop_hci.log", payload)
    base_zip = buf.getvalue()

    # 1) Corrupt deflate stream inside zip member (triggers zlib.error during read)
    corrupt_deflate = bytearray(base_zip)
    data_start = 30 + len("btsnoop_hci.log")
    corrupt_deflate[data_start + 10] ^= 0x55
    corrupt_deflate[data_start + 11] ^= 0xAA
    bad_deflate_path = tmp_path / "bad_deflate.zip"
    bad_deflate_path.write_bytes(bytes(corrupt_deflate))

    # 2) Unsupported compression method (triggers NotImplementedError)
    unsupported = bytearray(base_zip)
    unsupported[8], unsupported[9] = 99, 0
    cd_off = unsupported.find(b"PK\x01\x02")
    unsupported[cd_off + 10], unsupported[cd_off + 11] = 99, 0
    unsupported_path = tmp_path / "unsupported_method.zip"
    unsupported_path.write_bytes(bytes(unsupported))

    # 3) Encrypted member flag set (triggers RuntimeError)
    encrypted = bytearray(base_zip)
    encrypted[6] |= 1
    encrypted[cd_off + 8] |= 1
    encrypted_path = tmp_path / "encrypted.zip"
    encrypted_path.write_bytes(bytes(encrypted))

    for archive in (bad_deflate_path, unsupported_path, encrypted_path):
        with pytest.raises(ValueError, match="Corrupt zip"):
            parse_btsnoop_file(archive)
        assert main(["parse-snoop", str(archive)]) == 1
        assert "Failed to parse BTSnoop file" in capsys.readouterr().err


def test_zero_length_records_and_zero_chunk_fragment_start_h4_and_h1() -> None:
    ts = datetime(2026, 12, 21, 15, 30, 45, tzinfo=UTC)
    att_pdu = bytes([0x12]) + (0x001A).to_bytes(2, "little") + b"\xde\xad\xbe\xef"
    l2cap_only = struct.pack("<HH", len(att_pdu), 0x0004)  # first_chunk_len == 0

    for datalink, include_h4 in ((DATALINK_H4, True), (DATALINK_H1, False)):
        start_frame = _build_acl_raw_frame(
            l2cap_only, conn_handle=0x0040, pb_flag=0x00, include_h4_indicator=include_h4
        )
        cont_frame = _build_acl_raw_frame(
            att_pdu, conn_handle=0x0040, pb_flag=0x01, include_h4_indicator=include_h4
        )
        single_frame = _build_att_acl_frame(
            0x52, 0x001A, b"\xaa\xbb", include_h4_indicator=include_h4
        )
        data = b"".join(
            [
                _build_header(datalink),
                _build_record(b"", flags=0, ts=ts),  # 0-byte record mid-stream
                _build_record(start_frame, flags=0, ts=ts),
                _build_record(cont_frame, flags=0, ts=ts),
                _build_record(single_frame, flags=0, ts=ts),
                _build_record(b"", flags=0, ts=ts),  # 0-byte record at exact EOF
            ]
        )

        by_bytes = parse_btsnoop_bytes(data)
        by_mv = parse_btsnoop_bytes(memoryview(data))
        by_stream = parse_btsnoop_stream(io.BytesIO(data), chunk_size=11)
        assert by_bytes == by_mv == by_stream
        assert [(p.index, p.payload) for p in by_bytes] == [
            (3, b"\xde\xad\xbe\xef"),
            (4, b"\xaa\xbb"),
        ]

