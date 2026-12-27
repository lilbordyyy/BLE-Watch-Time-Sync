"""Offline RFC 1761 / Android BTSnoop v1 parser for BLE ATT packets."""

from __future__ import annotations

import fnmatch
import mmap
import struct
import zipfile
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import BinaryIO, Literal

BTSNOOP_EPOCH_DELTA_US = 0x00DCDDB30F2F8000
BTSNOOP_MAGIC = b"btsnoop\x00"
BTSNOOP_VERSION = 1
DATALINK_H1 = 1001
DATALINK_H4 = 1002
DEFAULT_MAX_ZIP_BYTES = 256 * 1024 * 1024
MAX_RECORD_FRAME_BYTES = 65_536
STREAM_CHUNK_BYTES = 262_144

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
_ACL_L2CAP_STRUCT = struct.Struct("<HHHH")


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


def _validate_header(header: bytes | memoryview) -> int:
    """Validate the 16-byte BTSnoop v1 header and return its datalink type."""
    if len(header) < _FILE_HEADER_STRUCT.size:
        raise ValueError("Invalid BTSnoop header: data shorter than 16 bytes")

    magic, version, datalink = _FILE_HEADER_STRUCT.unpack_from(header, 0)
    if magic != BTSNOOP_MAGIC:
        raise ValueError("Invalid BTSnoop header: bad magic bytes")
    if version != BTSNOOP_VERSION:
        raise ValueError(f"Unsupported BTSnoop version: {version}")
    if datalink not in {DATALINK_H1, DATALINK_H4}:
        raise ValueError(f"Unsupported BTSnoop datalink type: {datalink}")
    return datalink


def parse_btsnoop_bytes(
    data: bytes | bytearray | memoryview,
    opcodes: set[int] | None = None,
    *,
    handle: int | None = None,
    limit: int = 0,
) -> list[AttPacket]:
    """Parse raw BTSnoop v1 bytes via zero-copy memoryview with inline fast-reject."""
    wanted_opcodes = set(ATT_OPCODES) if opcodes is None else opcodes
    packets: list[AttPacket] = []

    unpack_record = _RECORD_HEADER_STRUCT.unpack_from
    unpack_acl_l2cap = _ACL_L2CAP_STRUCT.unpack_from
    rec_hdr_size = _RECORD_HEADER_STRUCT.size
    att_opcodes = ATT_OPCODES

    with memoryview(data) as mv:
        datalink = _validate_header(mv)
        is_h4 = datalink == DATALINK_H4
        offset = _FILE_HEADER_STRUCT.size
        data_len = len(mv)
        record_index = 0

        while offset + rec_hdr_size <= data_len:
            _orig_len, incl_len, flags, _drops, ts_us = unpack_record(mv, offset)
            offset += rec_hdr_size
            if incl_len > MAX_RECORD_FRAME_BYTES:
                raise ValueError(
                    f"BTSnoop record incl_len exceeds max frame size "
                    f"({incl_len} > {MAX_RECORD_FRAME_BYTES})"
                )

            frame_end = offset + incl_len
            if frame_end > data_len:
                # Stop cleanly on a truncated trailing record.
                break

            record_index += 1
            frame_start = offset
            offset = frame_end

            if is_h4:
                if incl_len < 12 or mv[frame_start] != HCI_ACL_INDICATOR:
                    continue
                acl_start = frame_start + 1
                acl_avail = incl_len - 1
            else:
                # Datalink 1001 (H1): bit 1 marks command/event vs data packet.
                if (flags & 0x02) != 0 or incl_len < 11:
                    continue
                acl_start = frame_start
                acl_avail = incl_len

            handle_flags, acl_len, l2cap_len, cid = unpack_acl_l2cap(mv, acl_start)
            if cid != ATT_CID or ((handle_flags >> 12) & 0x03) == ACL_PB_CONTINUATION:
                continue

            l2cap_avail = acl_len if acl_len < acl_avail - 4 else acl_avail - 4
            if l2cap_avail < 4:
                continue

            att_avail = l2cap_len if l2cap_len < l2cap_avail - 4 else l2cap_avail - 4
            if att_avail < 3:
                continue

            att_start = acl_start + 8
            opcode = mv[att_start]
            if opcode not in wanted_opcodes:
                continue

            pkt_handle = mv[att_start + 1] | (mv[att_start + 2] << 8)
            if handle is not None and pkt_handle != handle:
                continue

            payload = bytes(mv[att_start + 3 : att_start + att_avail])
            direction: Literal["TX", "RX"] = "TX" if (flags & 0x01) == 0 else "RX"
            packets.append(
                AttPacket(
                    index=record_index,
                    timestamp=_btsnoop_timestamp(ts_us),
                    direction=direction,
                    opcode=opcode,
                    opcode_name=att_opcodes.get(opcode, f"0x{opcode:02x}"),
                    handle=pkt_handle,
                    payload=payload,
                )
            )
            if limit > 0 and len(packets) >= limit:
                break

    return packets


def parse_btsnoop_stream(
    stream: BinaryIO,
    opcodes: set[int] | None = None,
    *,
    handle: int | None = None,
    limit: int = 0,
    max_bytes: int | None = None,
    chunk_size: int = STREAM_CHUNK_BYTES,
) -> list[AttPacket]:
    """Stream BTSnoop v1 records using chunked sliding-window reads with early stop."""
    if chunk_size <= 0:
        raise ValueError("chunk_size must be greater than 0")

    wanted_opcodes = set(ATT_OPCODES) if opcodes is None else opcodes
    packets: list[AttPacket] = []

    unpack_record = _RECORD_HEADER_STRUCT.unpack_from
    unpack_acl_l2cap = _ACL_L2CAP_STRUCT.unpack_from
    file_hdr_size = _FILE_HEADER_STRUCT.size
    rec_hdr_size = _RECORD_HEADER_STRUCT.size
    att_opcodes = ATT_OPCODES

    buf = bytearray()
    pos = 0
    total_read = 0
    eof = False

    def _fill(needed: int) -> bool:
        nonlocal pos, total_read, eof
        if len(buf) - pos >= needed:
            return True
        if eof:
            return False
        if pos > 0:
            del buf[:pos]
            pos = 0
        while len(buf) < needed:
            if max_bytes is not None:
                remaining_allowed = max_bytes - total_read
                if remaining_allowed < 0:
                    raise ValueError(f"BTSnoop stream exceeds max size (> {max_bytes} bytes)")
                read_size = min(chunk_size, remaining_allowed + 1)
            else:
                read_size = chunk_size
            chunk = stream.read(read_size)
            if not chunk:
                eof = True
                return False
            total_read += len(chunk)
            if max_bytes is not None and total_read > max_bytes:
                raise ValueError(f"BTSnoop stream exceeds max size (> {max_bytes} bytes)")
            buf.extend(chunk)
        return True

    if not _fill(file_hdr_size):
        raise ValueError("Invalid BTSnoop header: data shorter than 16 bytes")

    with memoryview(buf) as mv:
        datalink = _validate_header(mv[pos : pos + file_hdr_size])
    pos += file_hdr_size
    is_h4 = datalink == DATALINK_H4
    record_index = 0

    while True:
        buf_len = len(buf)
        need_bytes = 0
        reached_limit = False

        with memoryview(buf) as mv:
            while True:
                avail = buf_len - pos
                if avail < rec_hdr_size:
                    need_bytes = rec_hdr_size
                    break
                _orig_len, incl_len, flags, _drops, ts_us = unpack_record(mv, pos)
                if incl_len > MAX_RECORD_FRAME_BYTES:
                    raise ValueError(
                        f"BTSnoop record incl_len exceeds max frame size "
                        f"({incl_len} > {MAX_RECORD_FRAME_BYTES})"
                    )
                needed_total = rec_hdr_size + incl_len
                if avail < needed_total:
                    need_bytes = needed_total
                    break

                frame_start = pos + rec_hdr_size
                pos += needed_total
                record_index += 1

                if is_h4:
                    if incl_len < 12 or mv[frame_start] != HCI_ACL_INDICATOR:
                        continue
                    acl_start = frame_start + 1
                    acl_avail = incl_len - 1
                else:
                    if (flags & 0x02) != 0 or incl_len < 11:
                        continue
                    acl_start = frame_start
                    acl_avail = incl_len

                handle_flags, acl_len, l2cap_len, cid = unpack_acl_l2cap(mv, acl_start)
                if cid != ATT_CID or ((handle_flags >> 12) & 0x03) == ACL_PB_CONTINUATION:
                    continue

                l2cap_avail = acl_len if acl_len < acl_avail - 4 else acl_avail - 4
                if l2cap_avail < 4:
                    continue

                att_avail = l2cap_len if l2cap_len < l2cap_avail - 4 else l2cap_avail - 4
                if att_avail < 3:
                    continue

                att_start = acl_start + 8
                opcode = mv[att_start]
                if opcode not in wanted_opcodes:
                    continue

                pkt_handle = mv[att_start + 1] | (mv[att_start + 2] << 8)
                if handle is not None and pkt_handle != handle:
                    continue

                payload = bytes(mv[att_start + 3 : att_start + att_avail])
                direction: Literal["TX", "RX"] = "TX" if (flags & 0x01) == 0 else "RX"
                packets.append(
                    AttPacket(
                        index=record_index,
                        timestamp=_btsnoop_timestamp(ts_us),
                        direction=direction,
                        opcode=opcode,
                        opcode_name=att_opcodes.get(opcode, f"0x{opcode:02x}"),
                        handle=pkt_handle,
                        payload=payload,
                    )
                )
                if limit > 0 and len(packets) >= limit:
                    reached_limit = True
                    break

        if reached_limit or not _fill(need_bytes):
            break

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


def _is_zip_candidate(path: Path) -> bool:
    """Return True if path has a .zip suffix or starts with zip magic bytes."""
    if path.suffix.lower() == ".zip":
        return True
    with path.open("rb") as f:
        magic = f.read(2)
    return magic == b"PK" and zipfile.is_zipfile(path)


def parse_btsnoop_file(
    path: Path,
    opcodes: set[int] | None = None,
    *,
    handle: int | None = None,
    limit: int = 0,
    max_bytes: int = DEFAULT_MAX_ZIP_BYTES,
) -> list[AttPacket]:
    """Parse ATT packets from a raw btsnoop log (mmap) or an Android bugreport .zip."""
    if not path.is_file():
        raise FileNotFoundError(f"Capture file not found: {path}")

    if _is_zip_candidate(path):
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
                    return parse_btsnoop_stream(
                        stream,
                        opcodes=opcodes,
                        handle=handle,
                        limit=limit,
                        max_bytes=max_bytes,
                    )
        except zipfile.BadZipFile as exc:
            raise ValueError(f"Corrupt zip archive: {path}") from exc

    if path.stat().st_size == 0:
        raise ValueError("Invalid BTSnoop header: data shorter than 16 bytes")

    with path.open("rb") as stream, mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as mm:
        return parse_btsnoop_bytes(mm, opcodes=opcodes, handle=handle, limit=limit)
