"""Offline RFC 1761 / Android BTSnoop v1 parser for BLE ATT packets."""

from __future__ import annotations

import fnmatch
import json
import mmap
import struct
import uuid as uuid_lib
import zipfile
import zlib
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
HCI_EVENT_INDICATOR = 0x04
HCI_EVENT_DISCONNECTION_COMPLETE = 0x05
ACL_PB_CONTINUATION = 0x01

ATT_OPCODES: dict[int, str] = {
    0x12: "WRITE_REQ",
    0x52: "WRITE_CMD",
    0x1B: "NOTIFY",
    0x1D: "INDICATE",
}

WRITE_OPCODES: set[int] = {0x12, 0x52}

ATT_OP_ERROR_RSP = 0x01
ATT_OP_FIND_INFO_REQ = 0x04
ATT_OP_FIND_INFO_RSP = 0x05
ATT_OP_READ_BY_TYPE_REQ = 0x08
ATT_OP_READ_BY_TYPE_RSP = 0x09
ATT_OP_READ_BY_GROUP_TYPE_REQ = 0x10
ATT_OP_READ_BY_GROUP_TYPE_RSP = 0x11

_DISCOVERY_OPCODES: set[int] = {
    ATT_OP_ERROR_RSP,
    ATT_OP_FIND_INFO_REQ,
    ATT_OP_FIND_INFO_RSP,
    ATT_OP_READ_BY_TYPE_REQ,
    ATT_OP_READ_BY_TYPE_RSP,
    ATT_OP_READ_BY_GROUP_TYPE_REQ,
    ATT_OP_READ_BY_GROUP_TYPE_RSP,
}

UUID_PRIMARY_SERVICE = "00002800-0000-1000-8000-00805f9b34fb"
UUID_SECONDARY_SERVICE = "00002801-0000-1000-8000-00805f9b34fb"
UUID_INCLUDE = "00002802-0000-1000-8000-00805f9b34fb"
UUID_CHARACTERISTIC = "00002803-0000-1000-8000-00805f9b34fb"
UUID_CCCD = "00002902-0000-1000-8000-00805f9b34fb"

_DECLARATION_UUIDS: set[str] = {
    UUID_PRIMARY_SERVICE,
    UUID_SECONDARY_SERVICE,
    UUID_INCLUDE,
    UUID_CHARACTERISTIC,
}

_CHAR_PROPERTY_FLAGS: tuple[tuple[int, str], ...] = (
    (0x01, "broadcast"),
    (0x02, "read"),
    (0x04, "write-without-response"),
    (0x08, "write"),
    (0x10, "notify"),
    (0x20, "indicate"),
    (0x40, "authenticated-signed-writes"),
    (0x80, "extended-properties"),
)

_UNIX_EPOCH = datetime(1970, 1, 1, tzinfo=UTC)
_FILE_HEADER_STRUCT = struct.Struct(">8sII")
_RECORD_HEADER_STRUCT = struct.Struct(">IIIIQ")
_RECORD_LEN_FLAGS_STRUCT = struct.Struct(">4xII")
_RECORD_LEN_FLAGS_IND_STRUCT = struct.Struct(">4xII12xB")
_RECORD_TS_STRUCT = struct.Struct(">Q")
_ACL_HEADER_STRUCT = struct.Struct("<HH")
_L2CAP_HEADER_STRUCT = struct.Struct("<HH")
_ACL_L2CAP_STRUCT = struct.Struct("<HHHH")


@dataclass(frozen=True, slots=True)
class AttPacket:
    """Decoded BLE ATT packet extracted from a BTSnoop record."""

    index: int
    timestamp: datetime
    direction: Literal["TX", "RX"]
    opcode: int
    opcode_name: str
    handle: int
    payload: bytes


@dataclass(frozen=True, slots=True)
class GattServiceInfo:
    """GATT service discovered in-log or loaded from a GATT JSON snapshot."""

    uuid: str
    start_handle: int | None = None
    end_handle: int | None = None
    description: str = ""


@dataclass(frozen=True, slots=True)
class GattHandleInfo:
    """Resolved ATT handle metadata (characteristic or descriptor)."""

    handle: int
    uuid: str
    kind: Literal["characteristic", "descriptor"] = "characteristic"
    service_uuid: str | None = None
    properties: tuple[str, ...] = ()
    descriptors: tuple[str, ...] = ()
    parent_char_uuid: str | None = None
    description: str = ""
    source: Literal["snoop", "gatt_json"] = "snoop"


@dataclass(frozen=True, slots=True)
class GattHandleMap:
    """ATT handle-to-UUID lookup table from BTSnoop discovery and/or GATT JSON."""

    services: tuple[GattServiceInfo, ...] = ()
    handles: dict[int, GattHandleInfo] | None = None
    by_conn: dict[int, dict[int, GattHandleInfo]] | None = None

    def __post_init__(self) -> None:
        if self.handles is None:
            object.__setattr__(self, "handles", {})
        if self.by_conn is None:
            object.__setattr__(self, "by_conn", {})

    def resolve(self, handle: int, conn_handle: int | None = None) -> GattHandleInfo | None:
        """Resolve an ATT handle, preferring connection-scoped discovery when available."""
        if conn_handle is not None and self.by_conn:
            conn_handles = self.by_conn.get(conn_handle)
            if conn_handles is not None and handle in conn_handles:
                return conn_handles[handle]
        return self.handles.get(handle) if self.handles else None

    def is_empty(self) -> bool:
        """Return True if neither services nor handles were resolved."""
        return not self.handles and not self.services


@dataclass(frozen=True, slots=True)
class ParsedSnoop:
    """ATT packets plus resolved GATT handle map extracted from a BTSnoop capture."""

    packets: list[AttPacket]
    gatt_map: GattHandleMap
    packet_conn_handles: tuple[int, ...] = ()

    def resolve_packet(self, packet_idx: int) -> GattHandleInfo | None:
        """Resolve the GATT handle for self.packets[packet_idx]."""
        pkt = self.packets[packet_idx]
        conn_handle = (
            self.packet_conn_handles[packet_idx]
            if packet_idx < len(self.packet_conn_handles)
            else None
        )
        return self.gatt_map.resolve(pkt.handle, conn_handle=conn_handle)


def _format_uuid16(uuid16: int) -> str:
    return f"0000{uuid16:04x}-0000-1000-8000-00805f9b34fb"


def _decode_wire_uuid(raw: bytes | memoryview | bytearray) -> str | None:
    """Decode a 2-byte or 16-byte little-endian BLE ATT wire UUID."""
    length = len(raw)
    if length == 2:
        return _format_uuid16(raw[0] | (raw[1] << 8))
    if length == 16:
        return str(uuid_lib.UUID(bytes=bytes(raw[::-1])))
    return None


def _normalize_uuid(raw: str) -> str:
    """Normalize a 16-bit hex token or 128-bit UUID string to lowercase canonical form."""
    text = raw.strip().lower()
    if text.startswith("0x"):
        text = text[2:]
    if len(text) == 4:
        try:
            return _format_uuid16(int(text, 16))
        except ValueError:
            pass
    try:
        return str(uuid_lib.UUID(text))
    except ValueError:
        return raw.strip().lower()


def _decode_char_properties(prop_byte: int) -> tuple[str, ...]:
    return tuple(name for mask, name in _CHAR_PROPERTY_FLAGS if prop_byte & mask)


def _is_standard_descriptor_uuid(uuid_str: str) -> bool:
    return (
        len(uuid_str) == 36
        and uuid_str.startswith("000029")
        and uuid_str.endswith("-0000-1000-8000-00805f9b34fb")
    )


def _parse_json_handle(raw: object) -> int:
    if isinstance(raw, bool):
        raise ValueError(f"Invalid GATT JSON handle: {raw!r}")
    if isinstance(raw, int):
        handle = raw
    elif isinstance(raw, str):
        text = raw.strip()
        if text.lower().startswith("0x"):
            text = text[2:]
        if not text:
            raise ValueError(f"Invalid GATT JSON handle: {raw!r}")
        handle = int(text, 16)
    else:
        raise ValueError(f"Invalid GATT JSON handle: {raw!r}")
    if not (0 <= handle <= 0xFFFF):
        raise ValueError(f"GATT JSON handle out of uint16 range: {raw!r}")
    return handle


def load_gatt_json(path: Path) -> GattHandleMap:
    """Load an ATT handle map from JSON emitted by `watch-timesync inspect --json-out`."""
    if not path.is_file():
        raise FileNotFoundError(f"GATT JSON file not found: {path}")
    try:
        raw_text = path.read_text(encoding="utf-8")
        data = json.loads(raw_text)
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ValueError(f"Invalid GATT JSON file '{path}': {exc}") from exc

    if not isinstance(data, dict) or not isinstance(data.get("services"), list):
        raise ValueError(
            f"Invalid GATT JSON schema in '{path}': expected top-level 'services' list"
        )

    services: list[GattServiceInfo] = []
    handles: dict[int, GattHandleInfo] = {}

    for svc in data["services"]:
        if not isinstance(svc, dict) or not isinstance(svc.get("uuid"), str):
            raise ValueError(f"Invalid service entry in GATT JSON '{path}'")
        svc_uuid = _normalize_uuid(svc["uuid"])
        svc_desc = str(svc.get("description") or "")
        svc_start: int | None = None
        svc_end: int | None = None

        raw_chars = svc.get("characteristics", [])
        if not isinstance(raw_chars, list):
            raise ValueError(f"Invalid characteristics list for service '{svc_uuid}' in '{path}'")

        for char in raw_chars:
            if not isinstance(char, dict) or not isinstance(char.get("uuid"), str):
                raise ValueError(f"Invalid characteristic entry in GATT JSON '{path}'")
            if "handle" not in char:
                continue
            char_handle = _parse_json_handle(char["handle"])
            char_uuid = _normalize_uuid(char["uuid"])
            char_desc = str(char.get("description") or "")
            raw_props = char.get("properties", [])
            if not isinstance(raw_props, list):
                raise ValueError(f"Invalid properties for characteristic '{char_uuid}' in '{path}'")
            props = tuple(str(p) for p in raw_props)

            raw_descs = char.get("descriptors", [])
            if not isinstance(raw_descs, list):
                raise ValueError(
                    f"Invalid descriptors for characteristic '{char_uuid}' in '{path}'"
                )
            desc_uuids: list[str] = []
            for desc in raw_descs:
                if not isinstance(desc, dict) or not isinstance(desc.get("uuid"), str):
                    raise ValueError(f"Invalid descriptor entry in GATT JSON '{path}'")
                desc_uuid = _normalize_uuid(desc["uuid"])
                desc_uuids.append(desc_uuid)
                if "handle" in desc and desc["handle"] is not None:
                    desc_handle = _parse_json_handle(desc["handle"])
                    handles[desc_handle] = GattHandleInfo(
                        handle=desc_handle,
                        uuid=desc_uuid,
                        kind="descriptor",
                        service_uuid=svc_uuid,
                        parent_char_uuid=char_uuid,
                        description=str(desc.get("description") or ""),
                        source="gatt_json",
                    )
                    svc_start = desc_handle if svc_start is None else min(svc_start, desc_handle)
                    svc_end = desc_handle if svc_end is None else max(svc_end, desc_handle)

            handles[char_handle] = GattHandleInfo(
                handle=char_handle,
                uuid=char_uuid,
                kind="characteristic",
                service_uuid=svc_uuid,
                properties=props,
                descriptors=tuple(desc_uuids),
                description=char_desc,
                source="gatt_json",
            )
            svc_start = char_handle if svc_start is None else min(svc_start, char_handle)
            svc_end = char_handle if svc_end is None else max(svc_end, char_handle)

        services.append(
            GattServiceInfo(
                uuid=svc_uuid,
                start_handle=svc_start,
                end_handle=svc_end,
                description=svc_desc,
            )
        )

    return GattHandleMap(services=tuple(services), handles=handles, by_conn={})


def merge_gatt_maps(snoop_map: GattHandleMap, json_map: GattHandleMap | None) -> GattHandleMap:
    """Merge in-log ATT discovery with an explicit GATT JSON map (JSON wins on conflicts)."""
    if json_map is None or json_map.is_empty():
        return snoop_map
    if snoop_map.is_empty():
        return json_map

    merged_handles: dict[int, GattHandleInfo] = dict(snoop_map.handles or {})
    json_handles = json_map.handles or {}
    for handle, info in json_handles.items():
        merged_handles[handle] = info

    merged_by_conn: dict[int, dict[int, GattHandleInfo]] = {}
    for conn, conn_map in (snoop_map.by_conn or {}).items():
        combined = dict(conn_map)
        combined.update(json_handles)
        merged_by_conn[conn] = combined

    snoop_services_by_uuid = {svc.uuid: svc for svc in snoop_map.services}
    merged_services: list[GattServiceInfo] = []
    seen_uuids: set[str] = set()
    for svc in json_map.services:
        seen_uuids.add(svc.uuid)
        in_log = snoop_services_by_uuid.get(svc.uuid)
        merged_services.append(
            GattServiceInfo(
                uuid=svc.uuid,
                start_handle=(
                    in_log.start_handle
                    if in_log is not None and in_log.start_handle is not None
                    else svc.start_handle
                ),
                end_handle=(
                    in_log.end_handle
                    if in_log is not None and in_log.end_handle is not None
                    else svc.end_handle
                ),
                description=svc.description or (in_log.description if in_log else ""),
            )
        )
    for svc in snoop_map.services:
        if svc.uuid not in seen_uuids:
            merged_services.append(svc)

    return GattHandleMap(
        services=tuple(merged_services),
        handles=merged_handles,
        by_conn=merged_by_conn,
    )


class _ConnDiscoveryState:
    """Mutable ATT GATT discovery accumulator for a single ACL connection handle."""

    __slots__ = (
        "pending_group_uuid",
        "pending_read_type_uuid",
        "services",
        "characteristics",
        "find_info_entries",
    )

    def __init__(self) -> None:
        self.pending_group_uuid: str | None = None
        self.pending_read_type_uuid: str | None = None
        self.services: dict[tuple[int, int], str] = {}
        # value_handle -> (uuid, properties, decl_handle)
        self.characteristics: dict[int, tuple[str, tuple[str, ...], int]] = {}
        # handle -> uuid
        self.find_info_entries: dict[int, str] = {}


class _GattDiscoveryCollector:
    """Parses in-log ATT discovery responses (0x11, 0x09, 0x05) into a GattHandleMap."""

    __slots__ = ("_conns",)

    def __init__(self) -> None:
        self._conns: dict[int, _ConnDiscoveryState] = {}

    def _state(self, conn_handle: int) -> _ConnDiscoveryState:
        state = self._conns.get(conn_handle)
        if state is None:
            state = _ConnDiscoveryState()
            self._conns[conn_handle] = state
        return state

    def feed(
        self,
        conn_handle: int,
        direction: Literal["TX", "RX"],
        att_pdu: bytes | memoryview | bytearray,
    ) -> None:
        if len(att_pdu) < 2:
            return
        opcode = att_pdu[0]
        state = self._state(conn_handle)

        if opcode == ATT_OP_ERROR_RSP:
            if direction == "RX" and len(att_pdu) >= 5:
                req_opcode = att_pdu[1]
                if req_opcode == ATT_OP_READ_BY_GROUP_TYPE_REQ:
                    state.pending_group_uuid = None
                elif req_opcode == ATT_OP_READ_BY_TYPE_REQ:
                    state.pending_read_type_uuid = None
            return

        if opcode == ATT_OP_READ_BY_GROUP_TYPE_REQ:
            if direction == "TX" and len(att_pdu) in (7, 21):
                state.pending_group_uuid = _decode_wire_uuid(att_pdu[5:])
            return

        if opcode == ATT_OP_READ_BY_GROUP_TYPE_RSP:
            if direction != "RX":
                return
            pending = state.pending_group_uuid
            state.pending_group_uuid = None
            if pending is not None and pending != UUID_PRIMARY_SERVICE:
                return
            self._parse_read_by_group_type_rsp(state, att_pdu)
            return

        if opcode == ATT_OP_READ_BY_TYPE_REQ:
            if direction == "TX" and len(att_pdu) in (7, 21):
                state.pending_read_type_uuid = _decode_wire_uuid(att_pdu[5:])
            return

        if opcode == ATT_OP_READ_BY_TYPE_RSP:
            if direction != "RX":
                return
            pending = state.pending_read_type_uuid
            state.pending_read_type_uuid = None
            if pending is not None and pending != UUID_CHARACTERISTIC:
                return
            strict_without_req = pending is None
            self._parse_char_declarations_rsp(state, att_pdu, strict_without_req=strict_without_req)
            return

        if opcode == ATT_OP_FIND_INFO_RSP:
            if direction != "RX":
                return
            self._parse_find_info_rsp(state, att_pdu)
            return

    @staticmethod
    def _parse_read_by_group_type_rsp(
        state: _ConnDiscoveryState, att_pdu: bytes | memoryview | bytearray
    ) -> None:
        entry_len = att_pdu[1]
        if entry_len not in (6, 20):
            return
        body_len = len(att_pdu) - 2
        if body_len < entry_len or body_len % entry_len != 0:
            return
        parsed: list[tuple[int, int, str]] = []
        for pos in range(2, len(att_pdu), entry_len):
            start_h = att_pdu[pos] | (att_pdu[pos + 1] << 8)
            end_h = att_pdu[pos + 2] | (att_pdu[pos + 3] << 8)
            if start_h == 0 or start_h > end_h:
                return
            svc_uuid = _decode_wire_uuid(att_pdu[pos + 4 : pos + entry_len])
            if svc_uuid is None:
                return
            parsed.append((start_h, end_h, svc_uuid))
        for start_h, end_h, svc_uuid in parsed:
            state.services[(start_h, end_h)] = svc_uuid

    @staticmethod
    def _parse_char_declarations_rsp(
        state: _ConnDiscoveryState,
        att_pdu: bytes | memoryview | bytearray,
        *,
        strict_without_req: bool,
    ) -> None:
        entry_len = att_pdu[1]
        if entry_len not in (7, 21):
            return
        body_len = len(att_pdu) - 2
        if body_len < entry_len or body_len % entry_len != 0:
            return
        parsed: list[tuple[int, int, tuple[str, ...], str]] = []
        for pos in range(2, len(att_pdu), entry_len):
            decl_h = att_pdu[pos] | (att_pdu[pos + 1] << 8)
            props_byte = att_pdu[pos + 2]
            val_h = att_pdu[pos + 3] | (att_pdu[pos + 4] << 8)
            if decl_h == 0 or val_h <= decl_h:
                return
            if strict_without_req and (val_h != decl_h + 1 or props_byte == 0):
                return
            char_uuid = _decode_wire_uuid(att_pdu[pos + 5 : pos + entry_len])
            if char_uuid is None:
                return
            parsed.append((decl_h, val_h, _decode_char_properties(props_byte), char_uuid))
        for decl_h, val_h, props, char_uuid in parsed:
            state.characteristics[val_h] = (char_uuid, props, decl_h)

    @staticmethod
    def _parse_find_info_rsp(
        state: _ConnDiscoveryState, att_pdu: bytes | memoryview | bytearray
    ) -> None:
        fmt = att_pdu[1]
        if fmt == 0x01:
            entry_len = 4
        elif fmt == 0x02:
            entry_len = 18
        else:
            return
        body_len = len(att_pdu) - 2
        if body_len < entry_len or body_len % entry_len != 0:
            return
        parsed: list[tuple[int, str]] = []
        for pos in range(2, len(att_pdu), entry_len):
            attr_h = att_pdu[pos] | (att_pdu[pos + 1] << 8)
            if attr_h == 0:
                return
            attr_uuid = _decode_wire_uuid(att_pdu[pos + 2 : pos + entry_len])
            if attr_uuid is None:
                return
            parsed.append((attr_h, attr_uuid))
        for attr_h, attr_uuid in parsed:
            state.find_info_entries[attr_h] = attr_uuid

    def build_map(self) -> GattHandleMap:
        """Finalize collected ATT discovery responses into an immutable GattHandleMap."""
        by_conn: dict[int, dict[int, GattHandleInfo]] = {}
        merged_handles: dict[int, GattHandleInfo] = {}
        services_by_key: dict[tuple[int, int, str], GattServiceInfo] = {}

        for conn_handle, state in self._conns.items():
            sorted_services = sorted(state.services.items(), key=lambda item: item[0])
            for (start_h, end_h), svc_uuid in sorted_services:
                services_by_key[(start_h, end_h, svc_uuid)] = GattServiceInfo(
                    uuid=svc_uuid,
                    start_handle=start_h,
                    end_handle=end_h,
                )

            def _find_service(handle: int, svcs=sorted_services) -> str | None:
                for (s_start, s_end), s_uuid in svcs:
                    if s_start <= handle <= s_end:
                        return s_uuid
                return None

            sorted_char_handles = sorted(state.characteristics)
            char_descriptors: dict[int, list[str]] = {h: [] for h in sorted_char_handles}
            conn_handles: dict[int, GattHandleInfo] = {}

            # First attach descriptors / extra handles from Find Information (0x05).
            pending_find_info: list[tuple[int, str]] = []
            for attr_h, attr_uuid in sorted(state.find_info_entries.items()):
                if attr_uuid in _DECLARATION_UUIDS:
                    continue
                if attr_h in state.characteristics:
                    continue
                pending_find_info.append((attr_h, attr_uuid))

            for attr_h, attr_uuid in pending_find_info:
                svc_uuid = _find_service(attr_h)
                parent_char_handle: int | None = None
                parent_char_uuid: str | None = None
                for ch_h in sorted_char_handles:
                    if ch_h >= attr_h:
                        break
                    ch_svc_uuid = _find_service(ch_h)
                    if svc_uuid is None or ch_svc_uuid == svc_uuid:
                        parent_char_handle = ch_h
                        parent_char_uuid = state.characteristics[ch_h][0]

                is_desc = _is_standard_descriptor_uuid(attr_uuid) or parent_char_handle is not None
                if is_desc and parent_char_handle is not None:
                    if attr_uuid not in char_descriptors[parent_char_handle]:
                        char_descriptors[parent_char_handle].append(attr_uuid)

                conn_handles[attr_h] = GattHandleInfo(
                    handle=attr_h,
                    uuid=attr_uuid,
                    kind="descriptor" if is_desc else "characteristic",
                    service_uuid=svc_uuid,
                    parent_char_uuid=parent_char_uuid if is_desc else None,
                    source="snoop",
                )

            for val_h in sorted_char_handles:
                char_uuid, props, _decl_h = state.characteristics[val_h]
                svc_uuid = _find_service(val_h)
                conn_handles[val_h] = GattHandleInfo(
                    handle=val_h,
                    uuid=char_uuid,
                    kind="characteristic",
                    service_uuid=svc_uuid,
                    properties=props,
                    descriptors=tuple(char_descriptors[val_h]),
                    source="snoop",
                )

            if conn_handles:
                by_conn[conn_handle] = conn_handles
                merged_handles.update(conn_handles)

        ordered_services = tuple(
            services_by_key[k] for k in sorted(services_by_key, key=lambda item: (item[0], item[1]))
        )
        return GattHandleMap(
            services=ordered_services,
            handles=merged_handles,
            by_conn=by_conn,
        )


def _btsnoop_timestamp(ts_us: int) -> datetime:
    """Convert a BTSnoop microsecond timestamp safely across Windows and Linux."""
    delta_us = ts_us - BTSNOOP_EPOCH_DELTA_US
    try:
        return _UNIX_EPOCH + timedelta(microseconds=delta_us)
    except OverflowError:
        return datetime.max.replace(tzinfo=UTC) if delta_us > 0 else _UNIX_EPOCH


def _validate_header(header: bytes | bytearray | memoryview | mmap.mmap) -> int:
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

    def __init__(self, expected_len: int, initial_chunk: bytes | bytearray | memoryview) -> None:
        self.expected_len = expected_len
        self.buf = bytearray(initial_chunk)


class _AttRecordDecoder:
    """Shared HCI ACL/L2CAP/ATT record decoder with per-(conn_handle, direction) reassembly."""

    __slots__ = (
        "_is_h4",
        "_wanted_opcodes",
        "_tracked_opcodes",
        "_handle",
        "_max_pdu_bytes",
        "_pending",
        "_conn_gen",
        "_gatt_collector",
        "last_conn_handle",
    )

    def __init__(
        self,
        *,
        is_h4: bool,
        wanted_opcodes: set[int],
        handle: int | None,
        max_pdu_bytes: int | None = None,
        track_gatt: bool = False,
    ) -> None:
        self._is_h4 = is_h4
        self._wanted_opcodes = wanted_opcodes
        self._tracked_opcodes = (
            wanted_opcodes | _DISCOVERY_OPCODES if track_gatt else wanted_opcodes
        )
        self._handle = handle
        self._max_pdu_bytes = (
            MAX_RECORD_FRAME_BYTES if max_pdu_bytes is None else max_pdu_bytes
        )
        self._pending: dict[tuple[int, Literal["TX", "RX"]], _PendingAttPdu] = {}
        self._conn_gen: dict[int, int] = {}
        self._gatt_collector = _GattDiscoveryCollector() if track_gatt else None
        self.last_conn_handle: int = 0

    def _session_key(self, conn_handle: int) -> int:
        gen = self._conn_gen.get(conn_handle, 0)
        return conn_handle if gen == 0 else ((gen << 16) | conn_handle)

    def _handle_hci_event(
        self, buf: bytes | bytearray | memoryview | mmap.mmap, event_start: int, event_len: int
    ) -> None:
        if (
            event_len < 6
            or buf[event_start] != HCI_EVENT_DISCONNECTION_COMPLETE
            or buf[event_start + 1] < 4
            or buf[event_start + 2] != 0x00
        ):
            return
        disc_handle = (buf[event_start + 3] | (buf[event_start + 4] << 8)) & 0x0FFF
        if self._pending:
            self._pending.pop((disc_handle, "TX"), None)
            self._pending.pop((disc_handle, "RX"), None)
        self._conn_gen[disc_handle] = self._conn_gen.get(disc_handle, 0) + 1

    def build_gatt_map(self) -> GattHandleMap:
        """Build the resolved GATT handle map collected during decoding."""
        if self._gatt_collector is None:
            return GattHandleMap()
        return self._gatt_collector.build_map()

    def _build_packet(
        self,
        att_pdu: bytes | memoryview | bytearray,
        *,
        record_index: int,
        ts_us: int,
        direction: Literal["TX", "RX"],
        conn_handle: int,
    ) -> AttPacket | None:
        if len(att_pdu) < 2:
            return None
        opcode = att_pdu[0]
        if self._gatt_collector is not None and opcode in _DISCOVERY_OPCODES:
            self._gatt_collector.feed(conn_handle, direction, att_pdu)
        if len(att_pdu) < 3 or opcode not in self._wanted_opcodes:
            return None
        pkt_handle = att_pdu[1] | (att_pdu[2] << 8)
        if self._handle is not None and pkt_handle != self._handle:
            return None
        self.last_conn_handle = conn_handle
        return AttPacket(
            index=record_index,
            timestamp=_btsnoop_timestamp(ts_us),
            direction=direction,
            opcode=opcode,
            opcode_name=ATT_OPCODES.get(opcode, f"0x{opcode:02x}"),
            handle=pkt_handle,
            payload=bytes(att_pdu[3:]),
        )

    def _feed_acl_slow(
        self,
        buf: bytes | bytearray | memoryview | mmap.mmap,
        acl_start: int,
        acl_avail: int,
        flags: int,
        rec_off: int,
        record_index: int,
    ) -> AttPacket | None:
        """Handle ACL continuation fragments, pending resets, and multi-fragment starts."""
        if acl_avail < 4:
            return None
        handle_flags, acl_len = _ACL_HEADER_STRUCT.unpack_from(buf, acl_start)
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
            pending.buf.extend(buf[acl_payload_start : acl_payload_start + acl_payload_len])
            if len(pending.buf) < pending.expected_len:
                return None
            del self._pending[key]
            ts_us = _RECORD_TS_STRUCT.unpack_from(buf, rec_off + 16)[0]
            return self._build_packet(
                pending.buf,
                record_index=record_index,
                ts_us=ts_us,
                direction=direction,
                conn_handle=self._session_key(conn_handle),
            )

        # Any start packet resets stale incomplete reassembly on the same link+direction.
        if self._pending:
            self._pending.pop(key, None)

        if acl_payload_len < 4:
            return None

        l2cap_len, cid = _L2CAP_HEADER_STRUCT.unpack_from(buf, acl_payload_start)
        if cid != ATT_CID or l2cap_len < 3 or l2cap_len > self._max_pdu_bytes:
            return None

        att_start = acl_payload_start + 4
        first_chunk_len = acl_payload_len - 4

        if first_chunk_len >= l2cap_len:
            ts_us = _RECORD_TS_STRUCT.unpack_from(buf, rec_off + 16)[0]
            return self._build_packet(
                buf[att_start : att_start + l2cap_len],
                record_index=record_index,
                ts_us=ts_us,
                direction=direction,
                conn_handle=self._session_key(conn_handle),
            )

        # Multi-fragment ATT PDU: reject early when opcode/handle are already present.
        if first_chunk_len >= 1:
            first_op = buf[att_start]
            if first_op not in self._tracked_opcodes:
                return None
            if (
                first_chunk_len >= 3
                and self._handle is not None
                and first_op not in _DISCOVERY_OPCODES
            ):
                pkt_handle = buf[att_start + 1] | (buf[att_start + 2] << 8)
                if pkt_handle != self._handle:
                    return None

        self._pending[key] = _PendingAttPdu(
            expected_len=l2cap_len,
            initial_chunk=buf[att_start : att_start + first_chunk_len],
        )
        return None

    def parse_buffer(
        self,
        buf: bytes | bytearray | memoryview | mmap.mmap,
        pos: int,
        end: int,
        packets: list[AttPacket],
        conn_handles: list[int],
        *,
        limit: int,
        record_index: int,
    ) -> tuple[int, int, int, bool]:
        """Scan complete BTSnoop records in buf[pos:end] with inline non-ATT fast rejection.

        Returns (new_pos, new_record_index, needed_bytes_for_next_record, reached_limit).
        """
        max_frame = MAX_RECORD_FRAME_BYTES
        max_pdu_bytes = self._max_pdu_bytes
        wanted_opcodes = self._wanted_opcodes
        tracked_opcodes = self._tracked_opcodes
        discovery_opcodes = _DISCOVERY_OPCODES
        target_handle = self._handle
        pending = self._pending
        conn_gen = self._conn_gen
        gatt_collector = self._gatt_collector
        track_gatt = gatt_collector is not None
        att_names = ATT_OPCODES
        ts_fn = _btsnoop_timestamp
        unpack_rec_lf = _RECORD_LEN_FLAGS_STRUCT.unpack_from
        unpack_rec_lfi = _RECORD_LEN_FLAGS_IND_STRUCT.unpack_from
        unpack_ts = _RECORD_TS_STRUCT.unpack_from
        unpack_acl_l2 = _ACL_L2CAP_STRUCT.unpack_from
        handle_hci_event = self._handle_hci_event
        feed_acl_slow = self._feed_acl_slow
        session_key = self._session_key
        pkt_cls = AttPacket
        append_pkt = packets.append
        append_conn = conn_handles.append
        is_bytes_slice = isinstance(buf, (bytes, mmap.mmap))

        if self._is_h4:
            limit_end = end - 25
            while pos <= limit_end:
                incl_len, flags, ind = unpack_rec_lfi(buf, pos)
                if incl_len > max_frame:
                    raise ValueError(
                        f"BTSnoop record incl_len exceeds max frame size "
                        f"({incl_len} > {max_frame})"
                    )
                frame_start = pos + 24
                frame_end = frame_start + incl_len
                if frame_end > end:
                    return pos, record_index, 24 + incl_len, False
                rec_off = pos
                pos = frame_end
                record_index += 1

                if incl_len == 0:
                    continue
                if ind != HCI_ACL_INDICATOR:
                    if (
                        ind == HCI_EVENT_INDICATOR
                        and incl_len >= 7
                        and buf[frame_start + 1] == HCI_EVENT_DISCONNECTION_COMPLETE
                    ):
                        handle_hci_event(buf, frame_start + 1, incl_len - 1)
                    continue

                if pending or incl_len < 10:
                    if incl_len >= 5:
                        pkt = feed_acl_slow(
                            buf, frame_start + 1, incl_len - 1, flags, rec_off, record_index
                        )
                        if pkt is not None:
                            append_pkt(pkt)
                            if track_gatt:
                                append_conn(self.last_conn_handle)
                            if limit > 0 and len(packets) >= limit:
                                return pos, record_index, 0, True
                    continue

                # Fast path: no in-flight ACL reassembly; reject non-ATT L2CAP CID (0x0004) first.
                if buf[frame_start + 7] != 0x04 or buf[frame_start + 8] != 0x00:
                    continue

                handle_flags, acl_len, l2cap_len, _cid = unpack_acl_l2(buf, frame_start + 1)
                if (handle_flags & 0x3000) == 0x1000:
                    continue

                acl_avail = incl_len - 5
                acl_payload_len = acl_len if acl_len < acl_avail else acl_avail
                if acl_payload_len < 4 or l2cap_len < 3 or l2cap_len > max_pdu_bytes:
                    continue

                att_start = frame_start + 9
                first_chunk_len = acl_payload_len - 4
                if first_chunk_len < l2cap_len:
                    feed_acl_slow(buf, frame_start + 1, incl_len - 1, flags, rec_off, record_index)
                    continue

                op = buf[att_start]
                if op not in tracked_opcodes:
                    continue
                direction: Literal["TX", "RX"] = "TX" if (flags & 0x01) == 0 else "RX"
                conn_handle = handle_flags & 0x0FFF
                if gatt_collector is not None and op in discovery_opcodes:
                    sess = conn_handle if not conn_gen else session_key(conn_handle)
                    gatt_collector.feed(sess, direction, buf[att_start : att_start + l2cap_len])
                if op not in wanted_opcodes:
                    continue
                pkt_handle = buf[att_start + 1] | (buf[att_start + 2] << 8)
                if target_handle is not None and pkt_handle != target_handle:
                    continue
                ts_us = unpack_ts(buf, rec_off + 16)[0]
                payload_slice = buf[att_start + 3 : att_start + l2cap_len]
                append_pkt(
                    pkt_cls(
                        index=record_index,
                        timestamp=ts_fn(ts_us),
                        direction=direction,
                        opcode=op,
                        opcode_name=att_names.get(op, f"0x{op:02x}"),
                        handle=pkt_handle,
                        payload=payload_slice if is_bytes_slice else bytes(payload_slice),
                    )
                )
                if track_gatt:
                    append_conn(conn_handle if not conn_gen else session_key(conn_handle))
                if limit > 0 and len(packets) >= limit:
                    return pos, record_index, 0, True

            # Handle an exact 24-byte trailing record header (0-byte frame or needs more bytes).
            if end - pos >= 24:
                incl_len, _flags = unpack_rec_lf(buf, pos)
                if incl_len > max_frame:
                    raise ValueError(
                        f"BTSnoop record incl_len exceeds max frame size "
                        f"({incl_len} > {max_frame})"
                    )
                if pos + 24 + incl_len > end:
                    return pos, record_index, 24 + incl_len, False
                pos += 24 + incl_len
                record_index += 1
            return pos, record_index, 24, False

        # Datalink 1001 (H1): bit 1 = cmd/event vs data, bit 0 = controller->host.
        limit_end = end - 24
        while pos <= limit_end:
            incl_len, flags = unpack_rec_lf(buf, pos)
            if incl_len > max_frame:
                raise ValueError(
                    f"BTSnoop record incl_len exceeds max frame size "
                    f"({incl_len} > {max_frame})"
                )
            frame_start = pos + 24
            frame_end = frame_start + incl_len
            if frame_end > end:
                return pos, record_index, 24 + incl_len, False
            rec_off = pos
            pos = frame_end
            record_index += 1

            if (flags & 0x02) != 0:
                if (
                    (flags & 0x01) != 0
                    and incl_len >= 6
                    and buf[frame_start] == HCI_EVENT_DISCONNECTION_COMPLETE
                ):
                    handle_hci_event(buf, frame_start, incl_len)
                continue

            if pending or incl_len < 9:
                if incl_len >= 4:
                    pkt = feed_acl_slow(buf, frame_start, incl_len, flags, rec_off, record_index)
                    if pkt is not None:
                        append_pkt(pkt)
                        if track_gatt:
                            append_conn(self.last_conn_handle)
                        if limit > 0 and len(packets) >= limit:
                            return pos, record_index, 0, True
                continue

            if buf[frame_start + 6] != 0x04 or buf[frame_start + 7] != 0x00:
                continue

            handle_flags, acl_len, l2cap_len, _cid = unpack_acl_l2(buf, frame_start)
            if (handle_flags & 0x3000) == 0x1000:
                continue

            acl_avail = incl_len - 4
            acl_payload_len = acl_len if acl_len < acl_avail else acl_avail
            if acl_payload_len < 4 or l2cap_len < 3 or l2cap_len > max_pdu_bytes:
                continue

            att_start = frame_start + 8
            first_chunk_len = acl_payload_len - 4
            if first_chunk_len < l2cap_len:
                feed_acl_slow(buf, frame_start, incl_len, flags, rec_off, record_index)
                continue

            op = buf[att_start]
            if op not in tracked_opcodes:
                continue
            direction = "TX" if (flags & 0x01) == 0 else "RX"
            conn_handle = handle_flags & 0x0FFF
            if gatt_collector is not None and op in discovery_opcodes:
                sess = conn_handle if not conn_gen else session_key(conn_handle)
                gatt_collector.feed(sess, direction, buf[att_start : att_start + l2cap_len])
            if op not in wanted_opcodes:
                continue
            pkt_handle = buf[att_start + 1] | (buf[att_start + 2] << 8)
            if target_handle is not None and pkt_handle != target_handle:
                continue
            ts_us = unpack_ts(buf, rec_off + 16)[0]
            payload_slice = buf[att_start + 3 : att_start + l2cap_len]
            append_pkt(
                pkt_cls(
                    index=record_index,
                    timestamp=ts_fn(ts_us),
                    direction=direction,
                    opcode=op,
                    opcode_name=att_names.get(op, f"0x{op:02x}"),
                    handle=pkt_handle,
                    payload=payload_slice if is_bytes_slice else bytes(payload_slice),
                )
            )
            if track_gatt:
                append_conn(conn_handle if not conn_gen else session_key(conn_handle))
            if limit > 0 and len(packets) >= limit:
                return pos, record_index, 0, True

        return pos, record_index, 24, False


def _parse_btsnoop_bytes_impl(
    data: bytes | bytearray | memoryview | mmap.mmap,
    opcodes: set[int] | None = None,
    *,
    handle: int | None = None,
    limit: int = 0,
    track_gatt: bool = False,
) -> ParsedSnoop:
    """Parse raw BTSnoop v1 bytes via zero-copy buffer scanning with optional GATT discovery."""
    wanted_opcodes = set(ATT_OPCODES) if opcodes is None else opcodes
    packets: list[AttPacket] = []
    conn_handles: list[int] = []

    if isinstance(data, (bytes, bytearray, mmap.mmap)):
        datalink = _validate_header(data)
        decoder = _AttRecordDecoder(
            is_h4=datalink == DATALINK_H4,
            wanted_opcodes=wanted_opcodes,
            handle=handle,
            track_gatt=track_gatt,
        )
        decoder.parse_buffer(
            data,
            _FILE_HEADER_STRUCT.size,
            len(data),
            packets,
            conn_handles,
            limit=limit,
            record_index=0,
        )
    else:
        with memoryview(data) as mv:
            datalink = _validate_header(mv)
            decoder = _AttRecordDecoder(
                is_h4=datalink == DATALINK_H4,
                wanted_opcodes=wanted_opcodes,
                handle=handle,
                track_gatt=track_gatt,
            )
            decoder.parse_buffer(
                mv,
                _FILE_HEADER_STRUCT.size,
                len(mv),
                packets,
                conn_handles,
                limit=limit,
                record_index=0,
            )

    return ParsedSnoop(
        packets=packets,
        gatt_map=decoder.build_gatt_map(),
        packet_conn_handles=tuple(conn_handles),
    )


def parse_btsnoop_bytes(
    data: bytes | bytearray | memoryview,
    opcodes: set[int] | None = None,
    *,
    handle: int | None = None,
    limit: int = 0,
) -> list[AttPacket]:
    """Parse raw BTSnoop v1 bytes via zero-copy memoryview with inline fast-reject."""
    return _parse_btsnoop_bytes_impl(
        data, opcodes=opcodes, handle=handle, limit=limit, track_gatt=False
    ).packets


def parse_btsnoop_bytes_with_gatt(
    data: bytes | bytearray | memoryview,
    opcodes: set[int] | None = None,
    *,
    handle: int | None = None,
    limit: int = 0,
) -> ParsedSnoop:
    """Parse raw BTSnoop v1 bytes and resolve ATT handles from in-log discovery."""
    return _parse_btsnoop_bytes_impl(
        data, opcodes=opcodes, handle=handle, limit=limit, track_gatt=True
    )


def _parse_btsnoop_stream_impl(
    stream: BinaryIO,
    opcodes: set[int] | None = None,
    *,
    handle: int | None = None,
    limit: int = 0,
    max_bytes: int | None = None,
    chunk_size: int = STREAM_CHUNK_BYTES,
    track_gatt: bool = False,
) -> ParsedSnoop:
    """Stream BTSnoop v1 records using chunked sliding-window reads with optional GATT discovery."""
    if chunk_size <= 0:
        raise ValueError("chunk_size must be greater than 0")

    wanted_opcodes = set(ATT_OPCODES) if opcodes is None else opcodes
    packets: list[AttPacket] = []
    conn_handles: list[int] = []

    file_hdr_size = _FILE_HEADER_STRUCT.size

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

    datalink = _validate_header(buf)
    pos += file_hdr_size
    decoder = _AttRecordDecoder(
        is_h4=datalink == DATALINK_H4,
        wanted_opcodes=wanted_opcodes,
        handle=handle,
        track_gatt=track_gatt,
    )
    record_index = 0

    while True:
        pos, record_index, need_bytes, reached_limit = decoder.parse_buffer(
            buf,
            pos,
            len(buf),
            packets,
            conn_handles,
            limit=limit,
            record_index=record_index,
        )
        if reached_limit or not _fill(need_bytes):
            break

    return ParsedSnoop(
        packets=packets,
        gatt_map=decoder.build_gatt_map(),
        packet_conn_handles=tuple(conn_handles),
    )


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
    return _parse_btsnoop_stream_impl(
        stream,
        opcodes=opcodes,
        handle=handle,
        limit=limit,
        max_bytes=max_bytes,
        chunk_size=chunk_size,
        track_gatt=False,
    ).packets


def parse_btsnoop_stream_with_gatt(
    stream: BinaryIO,
    opcodes: set[int] | None = None,
    *,
    handle: int | None = None,
    limit: int = 0,
    max_bytes: int | None = None,
    chunk_size: int = STREAM_CHUNK_BYTES,
) -> ParsedSnoop:
    """Stream BTSnoop v1 records and resolve ATT handles from in-log discovery."""
    return _parse_btsnoop_stream_impl(
        stream,
        opcodes=opcodes,
        handle=handle,
        limit=limit,
        max_bytes=max_bytes,
        chunk_size=chunk_size,
        track_gatt=True,
    )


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


def _parse_btsnoop_file_impl(
    path: Path,
    opcodes: set[int] | None = None,
    *,
    handle: int | None = None,
    limit: int = 0,
    max_bytes: int = DEFAULT_MAX_ZIP_BYTES,
    track_gatt: bool = False,
) -> ParsedSnoop:
    """Parse ATT packets (and optional GATT map) from a btsnoop log (mmap) or bugreport .zip."""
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
                    return _parse_btsnoop_stream_impl(
                        stream,
                        opcodes=opcodes,
                        handle=handle,
                        limit=limit,
                        max_bytes=max_bytes,
                        track_gatt=track_gatt,
                    )
        except (
            zipfile.BadZipFile,
            zlib.error,
            EOFError,
            NotImplementedError,
            RuntimeError,
        ) as exc:
            raise ValueError(f"Corrupt zip archive: {path} ({exc})") from exc

    if path.stat().st_size == 0:
        raise ValueError("Invalid BTSnoop header: data shorter than 16 bytes")

    with path.open("rb") as stream, mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as mm:
        return _parse_btsnoop_bytes_impl(
            mm,
            opcodes=opcodes,
            handle=handle,
            limit=limit,
            track_gatt=track_gatt,
        )


def parse_btsnoop_file(
    path: Path,
    opcodes: set[int] | None = None,
    *,
    handle: int | None = None,
    limit: int = 0,
    max_bytes: int = DEFAULT_MAX_ZIP_BYTES,
) -> list[AttPacket]:
    """Parse ATT packets from a raw btsnoop log (mmap) or an Android bugreport .zip."""
    return _parse_btsnoop_file_impl(
        path,
        opcodes=opcodes,
        handle=handle,
        limit=limit,
        max_bytes=max_bytes,
        track_gatt=False,
    ).packets


def parse_btsnoop_file_with_gatt(
    path: Path,
    opcodes: set[int] | None = None,
    *,
    handle: int | None = None,
    limit: int = 0,
    max_bytes: int = DEFAULT_MAX_ZIP_BYTES,
    gatt_json_path: Path | None = None,
) -> ParsedSnoop:
    """Parse ATT packets from a btsnoop log/.zip and resolve handles via discovery + GATT JSON."""
    json_map = load_gatt_json(gatt_json_path) if gatt_json_path is not None else None
    parsed = _parse_btsnoop_file_impl(
        path,
        opcodes=opcodes,
        handle=handle,
        limit=limit,
        max_bytes=max_bytes,
        track_gatt=True,
    )
    if json_map is None:
        return parsed
    return ParsedSnoop(
        packets=parsed.packets,
        gatt_map=merge_gatt_maps(parsed.gatt_map, json_map),
        packet_conn_handles=parsed.packet_conn_handles,
    )
