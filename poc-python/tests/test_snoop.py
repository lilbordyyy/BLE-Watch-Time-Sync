"""Offline unit tests for the BTSnoop v1 ATT parser and parse-snoop CLI."""

from __future__ import annotations

import io
import struct
import zipfile
from datetime import UTC, datetime
from pathlib import Path

import pytest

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
