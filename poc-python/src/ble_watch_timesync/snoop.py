"""Offline RFC 1761 / Android BTSnoop v1 parser for BLE ATT packets."""

from __future__ import annotations

import fnmatch
import struct
import zipfile
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Literal

BTSNOOP_EPOCH_DELTA_US = 0x00DCDDB30F2F8000
BTSNOOP_MAGIC = b"btsnoop\x00"
BTSNOOP_VERSION = 1
DATALINK_H1 = 1001
DATALINK_H4 = 1002
DEFAULT_MAX_ZIP_BYTES = 256 * 1024 * 1024

ATT_CID = 0x0004
HCI_ACL_INDICATOR = 0x02
ACL_PB_CONTINUATION = 0x01

ATT_OPCODES: dict[int, str] = {
    0x12: "WRITE_REQ",
    0x52: "WRITE_CMD",
    0x1B: "NOTIFY",
    0x1D: "INDICATE",
}

WRITE_OPCODES: set[int] = {0x12, 0x52}

_UNIX_EPOCH = datetime(1970, 1, 1, tzinfo=UTC)
_FILE_HEADER_STRUCT = struct.Struct(">8sII")
_RECORD_HEADER_STRUCT = struct.Struct(">IIIIQ")
_ACL_HEADER_STRUCT = struct.Struct("<HH")
_L2CAP_HEADER_STRUCT = struct.Struct("<HH")


@dataclass(frozen=True)
class AttPacket:
    """Decoded BLE ATT packet extracted from a BTSnoop record."""

    index: int
    timestamp: datetime
    direction: Literal["TX", "RX"]
    opcode: int
    opcode_name: str
    handle: int
    payload: bytes


def _btsnoop_timestamp(ts_us: int) -> datetime:
    """Convert a BTSnoop microsecond timestamp safely across Windows and Linux."""
    delta_us = ts_us - BTSNOOP_EPOCH_DELTA_US
    try:
        return _UNIX_EPOCH + timedelta(microseconds=delta_us)
    except OverflowError:
        return datetime.max.replace(tzinfo=UTC) if delta_us > 0 else _UNIX_EPOCH


def parse_btsnoop_bytes(
    data: bytes,
    opcodes: set[int] | None = None,
) -> list[AttPacket]:
    """Parse raw BTSnoop v1 bytes and return matching BLE ATT packets."""
    if len(data) < _FILE_HEADER_STRUCT.size:
        raise ValueError("Invalid BTSnoop header: data shorter than 16 bytes")

    magic, version, datalink = _FILE_HEADER_STRUCT.unpack_from(data, 0)
    if magic != BTSNOOP_MAGIC:
        raise ValueError("Invalid BTSnoop header: bad magic bytes")
    if version != BTSNOOP_VERSION:
        raise ValueError(f"Unsupported BTSnoop version: {version}")
    if datalink not in {DATALINK_H1, DATALINK_H4}:
        raise ValueError(f"Unsupported BTSnoop datalink type: {datalink}")

    wanted_opcodes = set(ATT_OPCODES) if opcodes is None else opcodes
    packets: list[AttPacket] = []

    offset = _FILE_HEADER_STRUCT.size
    data_len = len(data)
    record_index = 0

    while offset + _RECORD_HEADER_STRUCT.size <= data_len:
        _orig_len, incl_len, flags, _drops, ts_us = _RECORD_HEADER_STRUCT.unpack_from(data, offset)
        offset += _RECORD_HEADER_STRUCT.size

        if offset + incl_len > data_len:
            # Stop cleanly on a truncated trailing record.
            break

        record_index += 1
        frame = data[offset : offset + incl_len]
        offset += incl_len

        if datalink == DATALINK_H4:
            if not frame or frame[0] != HCI_ACL_INDICATOR:
                continue
            acl_frame = frame[1:]
        else:
            # Datalink 1001 (H1): bit 1 marks command/event vs data packet.
            if (flags & 0x02) != 0:
                continue
            acl_frame = frame

        if len(acl_frame) < _ACL_HEADER_STRUCT.size + _L2CAP_HEADER_STRUCT.size:
            continue

        handle_flags, acl_len = _ACL_HEADER_STRUCT.unpack_from(acl_frame, 0)
        pb_flag = (handle_flags >> 12) & 0x03
        if pb_flag == ACL_PB_CONTINUATION:
            continue

        l2cap_frame = acl_frame[_ACL_HEADER_STRUCT.size : _ACL_HEADER_STRUCT.size + acl_len]
        if len(l2cap_frame) < _L2CAP_HEADER_STRUCT.size:
            continue

        l2cap_len, cid = _L2CAP_HEADER_STRUCT.unpack_from(l2cap_frame, 0)
        if cid != ATT_CID:
            continue

        att_pdu = l2cap_frame[_L2CAP_HEADER_STRUCT.size : _L2CAP_HEADER_STRUCT.size + l2cap_len]
        if len(att_pdu) < 3:
            continue

        opcode = att_pdu[0]
        if opcode not in wanted_opcodes:
            continue

        handle = int.from_bytes(att_pdu[1:3], "little")
        payload = bytes(att_pdu[3:])
        direction: Literal["TX", "RX"] = "TX" if (flags & 0x01) == 0 else "RX"
        timestamp = _btsnoop_timestamp(ts_us)

        packets.append(
            AttPacket(
                index=record_index,
                timestamp=timestamp,
                direction=direction,
                opcode=opcode,
                opcode_name=ATT_OPCODES.get(opcode, f"0x{opcode:02x}"),
                handle=handle,
                payload=payload,
            )
        )

    return packets


def _select_btsnoop_member(names: list[str]) -> str | None:
    """Pick the best matching BTSnoop log inside a zip archive."""
    matches = [name for name in names if fnmatch.fnmatch(name.lower(), "*btsnoop*.log")]
    if not matches:
        return None
    for name in matches:
        if Path(name).name.lower() == "btsnoop_hci.log":
            return name
    return matches[0]


def parse_btsnoop_file(
    path: Path,
    opcodes: set[int] | None = None,
    *,
    max_bytes: int = DEFAULT_MAX_ZIP_BYTES,
) -> list[AttPacket]:
    """Parse ATT packets from a raw btsnoop log or an Android bugreport .zip."""
    if not path.is_file():
        raise FileNotFoundError(f"Capture file not found: {path}")

    if path.suffix.lower() == ".zip" or zipfile.is_zipfile(path):
        try:
            with zipfile.ZipFile(path, "r") as zf:
                member = _select_btsnoop_member(zf.namelist())
                if member is None:
                    raise ValueError(f"No *btsnoop*.log file found in zip archive: {path}")
                info = zf.getinfo(member)
                if info.file_size > max_bytes:
                    raise ValueError(
                        f"BTSnoop member '{member}' exceeds max size "
                        f"({info.file_size} > {max_bytes})"
                    )
                with zf.open(member, "r") as stream:
                    raw_bytes = stream.read(max_bytes + 1)
                if len(raw_bytes) > max_bytes:
                    raise ValueError(
                        f"BTSnoop member '{member}' exceeds max size (> {max_bytes} bytes)"
                    )
        except zipfile.BadZipFile as exc:
            raise ValueError(f"Corrupt zip archive: {path}") from exc
        return parse_btsnoop_bytes(raw_bytes, opcodes=opcodes)

    return parse_btsnoop_bytes(path.read_bytes(), opcodes=opcodes)
