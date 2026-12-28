"""Offline RFC 1761 / Android BTSnoop v1 parser for BLE ATT packets."""

from __future__ import annotations

import fnmatch
import mmap
import struct
import zipfile
from collections.abc import Sequence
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


class _PendingAttPdu:
    """In-flight multi-fragment L2CAP ATT PDU awaiting ACL continuation packets."""

    __slots__ = ("expected_len", "buf")

    def __init__(self, expected_len: int, initial_chunk: memoryview) -> None:
        self.expected_len = expected_len
        self.buf = bytearray(initial_chunk)


class _AttRecordDecoder:
    """Shared HCI ACL/L2CAP/ATT record decoder with per-(conn_handle, direction) reassembly."""

    __slots__ = (
        "_is_h4",
        "_wanted_opcodes",
        "_handle",
        "_max_pdu_bytes",
        "_pending",
    )

    def __init__(
        self,
        *,
        is_h4: bool,
        wanted_opcodes: set[int],
        handle: int | None,
        max_pdu_bytes: int | None = None,
    ) -> None:
        self._is_h4 = is_h4
        self._wanted_opcodes = wanted_opcodes
        self._handle = handle
        self._max_pdu_bytes = (
            MAX_RECORD_FRAME_BYTES if max_pdu_bytes is None else max_pdu_bytes
        )
        self._pending: dict[tuple[int, Literal["TX", "RX"]], _PendingAttPdu] = {}

    def _build_packet(
        self,
        att_pdu: memoryview | bytearray,
        *,
        record_index: int,
        ts_us: int,
        direction: Literal["TX", "RX"],
    ) -> AttPacket | None:
        if len(att_pdu) < 3:
            return None
        opcode = att_pdu[0]
        if opcode not in self._wanted_opcodes:
            return None
        pkt_handle = att_pdu[1] | (att_pdu[2] << 8)
        if self._handle is not None and pkt_handle != self._handle:
            return None
        return AttPacket(
            index=record_index,
            timestamp=_btsnoop_timestamp(ts_us),
            direction=direction,
            opcode=opcode,
            opcode_name=ATT_OPCODES.get(opcode, f"0x{opcode:02x}"),
            handle=pkt_handle,
            payload=bytes(att_pdu[3:]),
        )

    def feed(
        self,
        mv: memoryview,
        frame_start: int,
        incl_len: int,
        flags: int,
        ts_us: int,
        record_index: int,
    ) -> AttPacket | None:
        if self._is_h4:
            if incl_len < 5 or mv[frame_start] != HCI_ACL_INDICATOR:
                return None
            acl_start = frame_start + 1
            acl_avail = incl_len - 1
        else:
            # Datalink 1001 (H1): bit 1 marks command/event vs data packet.
            if (flags & 0x02) != 0 or incl_len < 4:
                return None
            acl_start = frame_start
            acl_avail = incl_len

        handle_flags, acl_len = _ACL_HEADER_STRUCT.unpack_from(mv, acl_start)
        acl_payload_avail = acl_avail - 4
        acl_payload_len = acl_len if acl_len < acl_payload_avail else acl_payload_avail
        acl_payload_start = acl_start + 4

        conn_handle = handle_flags & 0x0FFF
        pb_flag = (handle_flags >> 12) & 0x03
        direction: Literal["TX", "RX"] = "TX" if (flags & 0x01) == 0 else "RX"
        key = (conn_handle, direction)

        if pb_flag == ACL_PB_CONTINUATION:
            pending = self._pending.get(key)
            if pending is None or acl_payload_len <= 0:
                return None
            new_len = len(pending.buf) + acl_payload_len
            if new_len > pending.expected_len or new_len > self._max_pdu_bytes:
                del self._pending[key]
                return None
            pending.buf.extend(mv[acl_payload_start : acl_payload_start + acl_payload_len])
            if len(pending.buf) < pending.expected_len:
                return None
            del self._pending[key]
            return self._build_packet(
                pending.buf,
                record_index=record_index,
                ts_us=ts_us,
                direction=direction,
            )

        # Any start packet resets stale incomplete reassembly on the same link+direction.
        if self._pending:
            self._pending.pop(key, None)

        if acl_payload_len < 4:
            return None

        l2cap_len, cid = _L2CAP_HEADER_STRUCT.unpack_from(mv, acl_payload_start)
        if cid != ATT_CID or l2cap_len < 3 or l2cap_len > self._max_pdu_bytes:
            return None

        att_start = acl_payload_start + 4
        first_chunk_len = acl_payload_len - 4

        if first_chunk_len >= l2cap_len:
            # Fast path: complete ATT PDU in a single ACL frame (zero-copy slice).
            return self._build_packet(
                mv[att_start : att_start + l2cap_len],
                record_index=record_index,
                ts_us=ts_us,
                direction=direction,
            )

        # Multi-fragment ATT PDU: reject early when opcode/handle are already present.
        if first_chunk_len >= 1 and mv[att_start] not in self._wanted_opcodes:
            return None
        if first_chunk_len >= 3 and self._handle is not None:
            pkt_handle = mv[att_start + 1] | (mv[att_start + 2] << 8)
            if pkt_handle != self._handle:
                return None

        self._pending[key] = _PendingAttPdu(
            expected_len=l2cap_len,
            initial_chunk=mv[att_start : att_start + first_chunk_len],
        )
        return None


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
    rec_hdr_size = _RECORD_HEADER_STRUCT.size

    with memoryview(data) as mv:
        datalink = _validate_header(mv)
        decoder = _AttRecordDecoder(
            is_h4=datalink == DATALINK_H4,
            wanted_opcodes=wanted_opcodes,
            handle=handle,
        )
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

            pkt = decoder.feed(mv, frame_start, incl_len, flags, ts_us, record_index)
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
    chunk_size: int = STREAM_CHUNK_BYTES,
) -> list[AttPacket]:
    """Stream BTSnoop v1 records using chunked sliding-window reads with early stop."""
    if chunk_size <= 0:
        raise ValueError("chunk_size must be greater than 0")

    wanted_opcodes = set(ATT_OPCODES) if opcodes is None else opcodes
    packets: list[AttPacket] = []

    unpack_record = _RECORD_HEADER_STRUCT.unpack_from
    file_hdr_size = _FILE_HEADER_STRUCT.size
    rec_hdr_size = _RECORD_HEADER_STRUCT.size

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
    decoder = _AttRecordDecoder(
        is_h4=datalink == DATALINK_H4,
        wanted_opcodes=wanted_opcodes,
        handle=handle,
    )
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

                pkt = decoder.feed(mv, frame_start, incl_len, flags, ts_us, record_index)
                if pkt is not None:
                    packets.append(pkt)
                    if limit > 0 and len(packets) >= limit:
                        reached_limit = True
                        break

        if reached_limit or not _fill(need_bytes):
            break

    return packets


def _member_rank(name: str, file_size: int | None) -> tuple[int, int] | None:
    """Return priority key (size_tier, name_tier) for a zip member, or None."""
    if name.endswith("/"):
        return None
    basename = name.replace("\\", "/").rsplit("/", 1)[-1].lower()
    if basename == "btsnoop_hci.log":
        name_tier = 0
    elif basename == "btsnoop_hci.log.last":
        name_tier = 1
    elif fnmatch.fnmatch(basename, "*btsnoop*.log*"):
        name_tier = 2
    elif fnmatch.fnmatch(basename, "*snoop*.cfa"):
        name_tier = 3
    else:
        return None

    if file_size is None or file_size > _FILE_HEADER_STRUCT.size:
        size_tier = 0
    elif file_size == _FILE_HEADER_STRUCT.size:
        size_tier = 1
    else:
        size_tier = 2
    return (size_tier, name_tier)


def _select_btsnoop_member(members: Sequence[str | zipfile.ZipInfo]) -> str | None:
    """Pick the best matching BTSnoop log inside a zip archive."""
    best_name: str | None = None
    best_key: tuple[int, int, int] | None = None
    for idx, entry in enumerate(members):
        if isinstance(entry, zipfile.ZipInfo):
            if entry.is_dir():
                continue
            name = entry.filename
            file_size: int | None = entry.file_size
        else:
            name = entry
            file_size = None
        rank = _member_rank(name, file_size)
        if rank is None:
            continue
        key = (rank[0], rank[1], idx)
        if best_key is None or key < best_key:
            best_key = key
            best_name = name
    return best_name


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
                member = _select_btsnoop_member(zf.infolist())
                if member is None:
                    raise ValueError(
                        f"No *btsnoop*.log* or *snoop*.cfa file found in zip archive: {path}"
                    )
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
