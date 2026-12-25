"""Offline RFC 1761 / Android BTSnoop v1 parser for BLE ATT packets."""

from __future__ import annotations

import fnmatch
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


def _read_exact(
    stream: BinaryIO,
    size: int,
    *,
    total_read: int,
    max_bytes: int | None,
) -> tuple[bytes, int]:
    """Read up to `size` bytes from stream, enforcing `max_bytes` if set."""
    chunks: list[bytes] = []
    remaining = size
    while remaining > 0:
        chunk = stream.read(remaining)
        if not chunk:
            break
        total_read += len(chunk)
        if max_bytes is not None and total_read > max_bytes:
            raise ValueError(f"BTSnoop stream exceeds max size (> {max_bytes} bytes)")
        chunks.append(chunk)
        remaining -= len(chunk)
    if not chunks:
        return b"", total_read
    return (chunks[0] if len(chunks) == 1 else b"".join(chunks)), total_read


def _decode_att_packet(
    mv: memoryview,
    frame_start: int,
    incl_len: int,
    flags: int,
    ts_us: int,
    record_index: int,
    datalink: int,
    wanted_opcodes: set[int],
    handle_filter: int | None,
) -> AttPacket | None:
    """Decode one record from a memoryview, allocating only if all filters match."""
    if datalink == DATALINK_H4:
        if incl_len < 1 or mv[frame_start] != HCI_ACL_INDICATOR:
            return None
        acl_start = frame_start + 1
        acl_avail = incl_len - 1
    else:
        # Datalink 1001 (H1): bit 1 marks command/event vs data packet.
        if (flags & 0x02) != 0:
            return None
        acl_start = frame_start
        acl_avail = incl_len

    if acl_avail < _ACL_HEADER_STRUCT.size + _L2CAP_HEADER_STRUCT.size:
        return None

    handle_flags, acl_len = _ACL_HEADER_STRUCT.unpack_from(mv, acl_start)
    if ((handle_flags >> 12) & 0x03) == ACL_PB_CONTINUATION:
        return None

    l2cap_start = acl_start + _ACL_HEADER_STRUCT.size
    l2cap_avail = min(acl_len, acl_avail - _ACL_HEADER_STRUCT.size)
    if l2cap_avail < _L2CAP_HEADER_STRUCT.size:
        return None

    l2cap_len, cid = _L2CAP_HEADER_STRUCT.unpack_from(mv, l2cap_start)
    if cid != ATT_CID:
        return None

    att_start = l2cap_start + _L2CAP_HEADER_STRUCT.size
    att_avail = min(l2cap_len, l2cap_avail - _L2CAP_HEADER_STRUCT.size)
    if att_avail < 3:
        return None

    opcode = mv[att_start]
    if opcode not in wanted_opcodes:
        return None

    pkt_handle = mv[att_start + 1] | (mv[att_start + 2] << 8)
    if handle_filter is not None and pkt_handle != handle_filter:
        return None

    payload = bytes(mv[att_start + 3 : att_start + att_avail])
    direction: Literal["TX", "RX"] = "TX" if (flags & 0x01) == 0 else "RX"
    return AttPacket(
        index=record_index,
        timestamp=_btsnoop_timestamp(ts_us),
        direction=direction,
        opcode=opcode,
        opcode_name=ATT_OPCODES.get(opcode, f"0x{opcode:02x}"),
        handle=pkt_handle,
        payload=payload,
    )


def parse_btsnoop_bytes(
    data: bytes | bytearray | memoryview,
    opcodes: set[int] | None = None,
    *,
    handle: int | None = None,
    limit: int = 0,
) -> list[AttPacket]:
    """Parse raw BTSnoop v1 bytes via zero-copy memoryview with inline filtering."""
    mv = memoryview(data)
    datalink = _validate_header(mv)

    wanted_opcodes = set(ATT_OPCODES) if opcodes is None else opcodes
    packets: list[AttPacket] = []

    offset = _FILE_HEADER_STRUCT.size
    data_len = len(mv)
    record_index = 0

    while offset + _RECORD_HEADER_STRUCT.size <= data_len:
        _orig_len, incl_len, flags, _drops, ts_us = _RECORD_HEADER_STRUCT.unpack_from(mv, offset)
        offset += _RECORD_HEADER_STRUCT.size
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

        pkt = _decode_att_packet(
            mv,
            frame_start,
            incl_len,
            flags,
            ts_us,
            record_index,
            datalink,
            wanted_opcodes,
            handle,
        )
        if pkt is not None:
            packets.append(pkt)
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
) -> list[AttPacket]:
    """Stream BTSnoop v1 records from a file-like object with early stop on limit."""
    header, total_read = _read_exact(
        stream, _FILE_HEADER_STRUCT.size, total_read=0, max_bytes=max_bytes
    )
    datalink = _validate_header(header)

    wanted_opcodes = set(ATT_OPCODES) if opcodes is None else opcodes
    packets: list[AttPacket] = []
    record_index = 0
    header_buf = bytearray(_RECORD_HEADER_STRUCT.size)
    header_mv = memoryview(header_buf)
    frame_buf = bytearray()

    while True:
        hdr_read = 0
        while hdr_read < _RECORD_HEADER_STRUCT.size:
            chunk = stream.read(_RECORD_HEADER_STRUCT.size - hdr_read)
            if not chunk:
                break
            total_read += len(chunk)
            if max_bytes is not None and total_read > max_bytes:
                raise ValueError(f"BTSnoop stream exceeds max size (> {max_bytes} bytes)")
            header_mv[hdr_read : hdr_read + len(chunk)] = chunk
            hdr_read += len(chunk)
        if hdr_read < _RECORD_HEADER_STRUCT.size:
            break

        _orig_len, incl_len, flags, _drops, ts_us = _RECORD_HEADER_STRUCT.unpack_from(header_mv, 0)
        if incl_len > MAX_RECORD_FRAME_BYTES:
            raise ValueError(
                f"BTSnoop record incl_len exceeds max frame size "
                f"({incl_len} > {MAX_RECORD_FRAME_BYTES})"
            )

        if len(frame_buf) < incl_len:
            frame_buf.extend(bytes(incl_len - len(frame_buf)))
        frame_mv = memoryview(frame_buf)
        got = 0
        while got < incl_len:
            chunk = stream.read(incl_len - got)
            if not chunk:
                break
            total_read += len(chunk)
            if max_bytes is not None and total_read > max_bytes:
                raise ValueError(f"BTSnoop stream exceeds max size (> {max_bytes} bytes)")
            frame_mv[got : got + len(chunk)] = chunk
            got += len(chunk)
        if got < incl_len:
            # Stop cleanly on a truncated trailing record.
            break

        record_index += 1
        pkt = _decode_att_packet(
            frame_mv,
            0,
            incl_len,
            flags,
            ts_us,
            record_index,
            datalink,
            wanted_opcodes,
            handle,
        )
        if pkt is not None:
            packets.append(pkt)
            if limit > 0 and len(packets) >= limit:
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


def parse_btsnoop_file(
    path: Path,
    opcodes: set[int] | None = None,
    *,
    handle: int | None = None,
    limit: int = 0,
    max_bytes: int = DEFAULT_MAX_ZIP_BYTES,
) -> list[AttPacket]:
    """Stream ATT packets from a raw btsnoop log or an Android bugreport .zip."""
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
                    return parse_btsnoop_stream(
                        stream,
                        opcodes=opcodes,
                        handle=handle,
                        limit=limit,
                        max_bytes=max_bytes,
                    )
        except zipfile.BadZipFile as exc:
            raise ValueError(f"Corrupt zip archive: {path}") from exc

    with path.open("rb") as stream:
        return parse_btsnoop_stream(stream, opcodes=opcodes, handle=handle, limit=limit)
