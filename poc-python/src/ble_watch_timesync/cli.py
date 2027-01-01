"""Command-line interface for ble-watch-timesync."""

from __future__ import annotations

import argparse
import json
import math
import os
import sys
import tempfile
from collections.abc import Sequence
from datetime import datetime
from pathlib import Path
from typing import Any


def get_driver(driver_id: str) -> Any:
    """Lazy wrapper so CLI startup avoids importing drivers until needed."""
    from ble_watch_timesync.drivers import get_driver as _get_driver

    return _get_driver(driver_id)


def _parse_hex_handle(value: str) -> int:
    """Parse a hex ATT handle like '0x001a' or '1a'."""
    text = value.strip()
    if text.lower().startswith("0x"):
        text = text[2:]
    if not text:
        raise ValueError(f"Invalid handle: {value!r}")
    handle = int(text, 16)
    if not (0 <= handle <= 0xFFFF):
        raise ValueError(f"Handle out of uint16 range: {value!r}")
    return handle


def _positive_float(value: str) -> float:
    parsed = float(value)
    if not math.isfinite(parsed) or parsed <= 0:
        raise argparse.ArgumentTypeError("Timeout must be a finite number greater than 0.")
    return parsed


def _non_negative_float(value: str) -> float:
    parsed = float(value)
    if not math.isfinite(parsed) or parsed < 0:
        raise argparse.ArgumentTypeError("Value must be a finite number >= 0.")
    return parsed


def _non_negative_int(value: str) -> int:
    parsed = int(value)
    if parsed < 0:
        raise argparse.ArgumentTypeError("Limit must be 0 or greater (0 = unlimited).")
    return parsed


def _session_id_uint32(value: str) -> int:
    parsed = int(value)
    if not (1 <= parsed <= 0xFFFFFFFF):
        raise argparse.ArgumentTypeError("Session id must be between 1 and 4294967295.")
    return parsed


def _atomic_write_text(dest: Path, text: str) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(dir=dest.parent, prefix=f".{dest.name}.", suffix=".tmp")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            handle.write(text)
        os.replace(tmp_name, dest)
    except Exception:
        if os.path.exists(tmp_name):
            os.unlink(tmp_name)
        raise


async def _cmd_scan(timeout: float) -> int:
    from bleak import BleakError, BleakScanner

    from ble_watch_timesync.drivers import match_drivers

    try:
        discovered = await BleakScanner.discover(timeout=timeout, return_adv=True)
    except (BleakError, OSError) as exc:
        print(f"BLE scan failed: {exc}", file=sys.stderr)
        return 1

    if not discovered:
        print("No BLE devices found.")
        return 0

    rows = sorted(
        discovered.values(),
        key=lambda pair: (-(pair[1].rssi if pair[1].rssi is not None else -999), pair[0].address),
    )
    for device, adv in rows:
        name = adv.local_name or device.name or "(unnamed)"
        uuids = sorted({uuid.lower() for uuid in adv.service_uuids})
        matches = [drv.id for drv in match_drivers(name, uuids)]
        rssi = adv.rssi if adv.rssi is not None else "n/a"
        print(f"{name} | {device.address} | RSSI: {rssi}")
        if uuids:
            print(f"  services: {', '.join(uuids)}")
        if matches:
            print(f"  matched drivers: {', '.join(matches)}")
    return 0


async def _cmd_inspect(
    address: str,
    timeout: float,
    json_out: Path | None,
    include_address: bool,
) -> int:
    from bleak import BleakClient, BleakError

    services_export: list[dict[str, Any]] = []
    try:
        async with BleakClient(address, timeout=timeout) as client:
            print(f"Connected to {address}")
            for service in client.services:
                print(f"Service {service.uuid} ({service.description})")
                chars_export: list[dict[str, Any]] = []
                for char in service.characteristics:
                    props = list(char.properties)
                    props_str = ", ".join(props)
                    handle_hex = f"0x{char.handle:04x}"
                    print(
                        f"  Char {char.uuid} handle={handle_hex} "
                        f"[{props_str}] ({char.description})"
                    )
                    descs_export: list[dict[str, str]] = []
                    for desc in char.descriptors:
                        desc_handle = getattr(desc, "handle", None)
                        desc_handle_hex = (
                            f"0x{desc_handle:04x}"
                            if isinstance(desc_handle, int) and not isinstance(desc_handle, bool)
                            else None
                        )
                        if desc_handle_hex is not None:
                            print(
                                f"    Desc {desc.uuid} handle={desc_handle_hex} "
                                f"({desc.description})"
                            )
                        else:
                            print(f"    Desc {desc.uuid} ({desc.description})")
                        desc_entry: dict[str, str] = {
                            "uuid": desc.uuid,
                            "description": desc.description,
                        }
                        if desc_handle_hex is not None:
                            desc_entry["handle"] = desc_handle_hex
                        descs_export.append(desc_entry)
                    chars_export.append(
                        {
                            "uuid": char.uuid,
                            "handle": handle_hex,
                            "properties": props,
                            "description": char.description,
                            "descriptors": descs_export,
                        }
                    )
                services_export.append(
                    {
                        "uuid": service.uuid,
                        "description": service.description,
                        "characteristics": chars_export,
                    }
                )
    except (TimeoutError, BleakError, OSError) as exc:
        print(f"BLE inspect failed for {address}: {exc}", file=sys.stderr)
        return 1

    if json_out is not None:
        snapshot = {
            "address": address if include_address else "REDACTED",
            "services": services_export,
        }
        try:
            _atomic_write_text(json_out, json.dumps(snapshot, indent=2) + "\n")
        except OSError as exc:
            print(f"Failed to write JSON export to {json_out}: {exc}", file=sys.stderr)
            return 1
        print(f"Exported GATT snapshot to {json_out}")
    return 0


def _cmd_parse_snoop(
    path: Path,
    writes_only: bool,
    handle_str: str | None,
    limit: int,
    gatt_json: Path | None = None,
) -> int:
    from ble_watch_timesync.snoop import WRITE_OPCODES, parse_btsnoop_file_with_gatt

    target_handle: int | None = None
    if handle_str is not None:
        try:
            target_handle = _parse_hex_handle(handle_str)
        except ValueError as exc:
            print(str(exc), file=sys.stderr)
            return 1

    opcodes = WRITE_OPCODES if writes_only else None
    try:
        parsed = parse_btsnoop_file_with_gatt(
            path,
            opcodes=opcodes,
            handle=target_handle,
            limit=limit,
            gatt_json_path=gatt_json,
        )
    except (FileNotFoundError, ValueError, OSError) as exc:
        print(f"Failed to parse BTSnoop file: {exc}", file=sys.stderr)
        return 1

    packets = parsed.packets
    if not packets:
        print("No matching ATT packets found.")
        return 0

    resolved_uuids = [
        (info.uuid if (info := parsed.resolve_packet(idx)) is not None else None)
        for idx in range(len(packets))
    ]
    show_uuid_col = any(uuid_str is not None for uuid_str in resolved_uuids)

    if show_uuid_col:
        header = (
            f"{'UTC Timestamp':<27} | {'Dir':<3} | {'Opcode':<9} | "
            f"{'Handle':<6} | {'UUID':<36} | {'Len':>3} | Hex Payload"
        )
        print(header)
        print("-" * len(header))
        for pkt, uuid_str in zip(packets, resolved_uuids, strict=True):
            ts_str = pkt.timestamp.isoformat(timespec="milliseconds")
            handle_hex = f"0x{pkt.handle:04x}"
            uuid_cell = uuid_str or "-"
            print(
                f"{ts_str:<27} | {pkt.direction:<3} | {pkt.opcode_name:<9} | "
                f"{handle_hex:<6} | {uuid_cell:<36} | {len(pkt.payload):>3} | {pkt.payload.hex()}"
            )
    else:
        header = (
            f"{'UTC Timestamp':<27} | {'Dir':<3} | {'Opcode':<9} | "
            f"{'Handle':<6} | {'Len':>3} | Hex Payload"
        )
        print(header)
        print("-" * len(header))
        for pkt in packets:
            ts_str = pkt.timestamp.isoformat(timespec="milliseconds")
            handle_hex = f"0x{pkt.handle:04x}"
            print(
                f"{ts_str:<27} | {pkt.direction:<3} | {pkt.opcode_name:<9} | "
                f"{handle_hex:<6} | {len(pkt.payload):>3} | {pkt.payload.hex()}"
            )
    return 0


def _cmd_analyze_snoop(
    path: Path,
    gatt_json: Path | None,
    handle_str: str | None,
    tz_offset_str: str | None,
    tolerance: float,
    limit: int,
    json_out: Path | None,
    markdown_draft: Path | None,
) -> int:
    from ble_watch_timesync.analyzer import (
        analysis_to_json_dict,
        analyze_btsnoop_file,
        parse_tz_offset,
        render_markdown_draft,
    )

    target_handle: int | None = None
    if handle_str is not None:
        try:
            target_handle = _parse_hex_handle(handle_str)
        except ValueError as exc:
            print(str(exc), file=sys.stderr)
            return 1

    tz_offset_minutes: int | None = None
    if tz_offset_str is not None:
        try:
            tz_offset_minutes = parse_tz_offset(tz_offset_str)
        except ValueError as exc:
            print(str(exc), file=sys.stderr)
            return 1

    try:
        analysis = analyze_btsnoop_file(
            path,
            gatt_json_path=gatt_json,
            handle=target_handle,
            tz_offset_minutes=tz_offset_minutes,
            tolerance_seconds=tolerance,
        )
    except (FileNotFoundError, ValueError, OSError) as exc:
        print(f"Failed to analyze BTSnoop file: {exc}", file=sys.stderr)
        return 1

    resolved_count = len(analysis.gatt_map.handles or {})
    print(
        f"Analyzed {analysis.write_packets_analyzed} ATT write packets "
        f"({resolved_count} GATT handles resolved)."
    )

    selected = analysis.candidates[:limit] if limit > 0 else analysis.candidates
    if not selected:
        print(f"No time-sync candidate packets found within +/-{tolerance:g}s.")
    else:
        for rank, cand in enumerate(selected, start=1):
            handle_hex = f"0x{cand.handle:04x}"
            uuid_part = f" ({cand.characteristic_uuid})" if cand.characteristic_uuid else ""
            svc_part = f" svc={cand.service_uuid}" if cand.service_uuid else ""
            hints_str = (
                "; ".join(h.format_short() for h in cand.checksum_hints)
                if cand.checksum_hints
                else "none"
            )
            print(
                f"#{rank} score={cand.score} rec={cand.packet_index} "
                f"{cand.opcode_name} handle={handle_hex}{uuid_part}{svc_part}"
            )
            end_off = cand.byte_offset + cand.byte_length - 1
            print(
                f"  encoding={cand.encoding} offset={cand.byte_offset}..{end_off} "
                f"decoded={cand.decoded_timestamp.isoformat()} delta={cand.delta_seconds:.1f}s"
            )
            print(f"  checksum_hints={hints_str}")
            print(f"  payload={cand.payload.hex()}")

    if json_out is not None:
        report = analysis_to_json_dict(analysis, limit=limit)
        try:
            _atomic_write_text(json_out, json.dumps(report, indent=2) + "\n")
        except OSError as exc:
            print(f"Failed to write JSON analysis to {json_out}: {exc}", file=sys.stderr)
            return 1
        print(f"Exported sanitized analysis JSON to {json_out}")

    if markdown_draft is not None:
        md_text = render_markdown_draft(analysis, limit=limit if limit > 0 else 10)
        try:
            _atomic_write_text(markdown_draft, md_text)
        except OSError as exc:
            print(f"Failed to write Markdown draft to {markdown_draft}: {exc}", file=sys.stderr)
            return 1
        print(f"Exported sanitized Markdown protocol draft to {markdown_draft}")

    return 0


def _cmd_sync_dry_run(
    driver_id: str,
    *,
    time_zone: str | None = None,
    adjustment_seconds: int = 0,
    at: str | None = None,
) -> int:
    from ble_watch_timesync.time_policy import apply_time_policy, parse_at, resolve_timezone

    try:
        driver = get_driver(driver_id)
    except KeyError as exc:
        print(str(exc), file=sys.stderr)
        return 1

    try:
        zone = resolve_timezone(time_zone)
        fixed_time = (
            apply_time_policy(parse_at(at, zone), zone, adjustment_seconds) if at else None
        )

        def now_provider() -> datetime:
            if fixed_time is not None:
                return fixed_time
            return apply_time_policy(datetime.now(zone), zone, adjustment_seconds)

        now = now_provider()
    except ValueError as exc:
        print(str(exc), file=sys.stderr)
        return 1
    print(f"driver: {driver.id}")
    print(f"timestamp: {now.isoformat()}")
    build_multi = getattr(driver, "build_sync_packets", None)
    if callable(build_multi):
        packets = build_multi(now)
        for idx, pkt in enumerate(packets, start=1):
            print(f"packet {idx}: {pkt.hex()}")
        print(f"payload: {packets[-1].hex()}")
    else:
        payload = driver.encode_time_payload(now)
        print(f"payload: {payload.hex()}")
    return 0


async def _cmd_sync(
    driver_id: str,
    address: str,
    timeout: float,
    dry_run: bool,
    session_id: int | None = None,
    time_zone: str | None = None,
    adjustment_seconds: int = 0,
    at: str | None = None,
    align_second: bool = True,
) -> int:
    if dry_run:
        return _cmd_sync_dry_run(
            driver_id,
            time_zone=time_zone,
            adjustment_seconds=adjustment_seconds,
            at=at,
        )

    try:
        driver = get_driver(driver_id)
    except KeyError as exc:
        print(str(exc), file=sys.stderr)
        return 1

    if not driver.can_write_safely():
        print(
            f"Refusing live write: {driver.display_name} is '{driver.confidence}'",
            file=sys.stderr,
        )
        return 1

    from ble_watch_timesync.drivers.sm_fit_dom3 import SmFitDom3Driver
    from ble_watch_timesync.drivers.standard_cts import StandardCtsDriver
    from ble_watch_timesync.time_policy import (
        apply_time_policy,
        format_drift,
        parse_at,
        resolve_timezone,
    )

    try:
        zone = resolve_timezone(time_zone)
        fixed_actual = parse_at(at, zone) if at else None
        fixed_time = (
            apply_time_policy(fixed_actual, zone, adjustment_seconds)
            if fixed_actual is not None
            else None
        )

        def actual_now_provider() -> datetime:
            if fixed_actual is not None:
                return fixed_actual
            return datetime.now(zone)

        def now_provider() -> datetime:
            if fixed_time is not None:
                return fixed_time
            return apply_time_policy(datetime.now(zone), zone, adjustment_seconds)

        now = now_provider()
    except ValueError as exc:
        print(str(exc), file=sys.stderr)
        return 1

    effective_align = align_second and fixed_time is None
    from bleak import BleakClient, BleakError

    try:
        async with BleakClient(address, timeout=timeout) as client:
            if isinstance(driver, SmFitDom3Driver):
                payload = await driver.sync(
                    client,
                    fixed_time,
                    session_id=session_id,
                    align_second=effective_align,
                    now_provider=now_provider,
                )
            elif isinstance(driver, StandardCtsDriver):
                payload = await driver.sync(
                    client,
                    now,
                    align_second=effective_align,
                    now_provider=now_provider,
                    local_info_now_provider=actual_now_provider,
                )
            else:
                payload = await driver.sync(
                    client,
                    now,
                    align_second=effective_align,
                    now_provider=now_provider,
                )
            now = getattr(driver, "last_synced_at", None) or now_provider()
    except (TimeoutError, BleakError, OSError, ValueError, RuntimeError) as exc:
        print(f"BLE sync failed for {address}: {exc}", file=sys.stderr)
        return 1

    print(f"driver: {driver.id}")
    print(f"timestamp: {now.isoformat()}")
    print(f"sent payload: {payload.hex()}")
    if isinstance(driver, StandardCtsDriver) and driver.last_drift_seconds is not None:
        print(f"pre-sync drift: {format_drift(driver.last_drift_seconds)}")
    if isinstance(driver, SmFitDom3Driver) and driver.last_session_id is not None:
        print(f"session id: {driver.last_session_id}")
    return 0


async def _cmd_drift(
    address: str,
    timeout: float,
    time_zone: str | None = None,
    adjustment_seconds: int = 0,
    at: str | None = None,
) -> int:
    """Read CTS Current Time once and report drift without writing to the watch."""
    from bleak import BleakClient, BleakError

    from ble_watch_timesync.drivers.standard_cts import StandardCtsDriver
    from ble_watch_timesync.time_policy import (
        apply_time_policy,
        format_drift,
        parse_at,
        resolve_timezone,
    )

    try:
        zone = resolve_timezone(time_zone)
        fixed_time = (
            apply_time_policy(parse_at(at, zone), zone, adjustment_seconds) if at else None
        )
        async with BleakClient(address, timeout=timeout) as client:
            characteristic = StandardCtsDriver._find_characteristic(
                client.services, StandardCtsDriver.CHAR_UUID
            )
            if characteristic is None or "read" not in characteristic.properties:
                raise ValueError("Watch does not expose a readable CTS Current Time (0x2A2B).")
            value = bytes(await client.read_gatt_char(StandardCtsDriver.CHAR_UUID))
            now = (
                fixed_time
                if fixed_time is not None
                else apply_time_policy(datetime.now(zone), zone, adjustment_seconds)
            )
            watch_wall = StandardCtsDriver.decode_time_payload(value)
            drift = StandardCtsDriver.calculate_drift_seconds(value, now)
    except (TimeoutError, BleakError, OSError, ValueError, RuntimeError) as exc:
        print(f"CTS drift read failed for {address}: {exc}", file=sys.stderr)
        return 1
    print(f"watch time: {watch_wall.isoformat(timespec='milliseconds')}")
    print(f"reference time: {now.isoformat(timespec='milliseconds')}")
    print(f"drift: {format_drift(drift)}")
    return 0


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="watch-timesync",
        description="Offline BLE watch time sync PoC.",
    )
    subparsers = parser.add_subparsers(dest="command", required=True)

    scan_parser = subparsers.add_parser("scan", help="Scan nearby BLE devices.")
    scan_parser.add_argument(
        "--timeout", type=_positive_float, default=8.0, help="Scan timeout in seconds (> 0)."
    )

    inspect_parser = subparsers.add_parser(
        "inspect",
        help="Connect to a device and dump its GATT services and characteristics.",
    )
    inspect_parser.add_argument("--address", required=True, help="Target BLE device address.")
    inspect_parser.add_argument(
        "--timeout",
        type=_positive_float,
        default=10.0,
        help="Connection timeout in seconds (> 0).",
    )
    inspect_parser.add_argument(
        "--json-out",
        type=Path,
        default=None,
        help="Write a JSON snapshot of discovered GATT services and handles.",
    )
    inspect_parser.add_argument(
        "--include-address",
        action="store_true",
        help="Include the raw device address in --json-out instead of REDACTED.",
    )

    snoop_parser = subparsers.add_parser(
        "parse-snoop",
        help="Parse ATT writes/notifications from a btsnoop_hci.log or bugreport .zip.",
    )
    snoop_parser.add_argument("path", type=Path, help="Path to btsnoop .log or bugreport .zip.")
    snoop_parser.add_argument(
        "--writes-only",
        action="store_true",
        help="Show only ATT Write Request (0x12) and Write Command (0x52) packets.",
    )
    snoop_parser.add_argument(
        "--handle",
        default=None,
        help="Filter by hex ATT handle (e.g. 0x001a or 1a).",
    )
    snoop_parser.add_argument(
        "--gatt-json",
        type=Path,
        default=None,
        help="Optional GATT JSON snapshot (from `inspect --json-out`) to resolve ATT handles.",
    )
    snoop_parser.add_argument(
        "--limit",
        type=_non_negative_int,
        default=100,
        help="Maximum number of rows to print (default: 100; 0 = unlimited).",
    )

    analyze_parser = subparsers.add_parser(
        "analyze-snoop",
        help="Rank candidate time-sync ATT write frames from a btsnoop log or bugreport .zip.",
    )
    analyze_parser.add_argument("path", type=Path, help="Path to btsnoop .log or bugreport .zip.")
    analyze_parser.add_argument(
        "--gatt-json",
        type=Path,
        default=None,
        help="Optional GATT JSON snapshot (from `inspect --json-out`) to resolve ATT handles.",
    )
    analyze_parser.add_argument(
        "--handle",
        default=None,
        help="Filter by hex ATT handle (e.g. 0x001a or 1a).",
    )
    analyze_parser.add_argument(
        "--tz-offset",
        default=None,
        help="Timezone offset to match (e.g. +06:00, -05:00, UTC). Defaults to UTC-12..UTC+14.",
    )
    analyze_parser.add_argument(
        "--tolerance",
        type=_non_negative_float,
        default=120.0,
        help="Max timestamp difference in seconds (default: 120).",
    )
    analyze_parser.add_argument(
        "--limit",
        type=_non_negative_int,
        default=20,
        help="Maximum number of ranked candidates to output (default: 20; 0 = unlimited).",
    )
    analyze_parser.add_argument(
        "--json-out",
        type=Path,
        default=None,
        help="Write a sanitized JSON analysis report (Address: REDACTED).",
    )
    analyze_parser.add_argument(
        "--markdown-draft",
        type=Path,
        default=None,
        help="Write a sanitized Markdown protocol draft matching docs/protocols/.",
    )

    sync_parser = subparsers.add_parser("sync", help="Sync current local time to a watch.")
    sync_parser.add_argument(
        "--driver",
        required=True,
        help="Driver id to use (cts, kospet_tank_t2, sm_fit_dom3; legacy aliases supported).",
    )
    sync_parser.add_argument("--address", required=True, help="Target BLE device address.")
    sync_parser.add_argument(
        "--timeout",
        type=_positive_float,
        default=10.0,
        help="Connection timeout in seconds (> 0).",
    )
    sync_parser.add_argument(
        "--session-id",
        type=_session_id_uint32,
        default=None,
        help="Optional cached DOM 3 session id (1..4294967295) to skip IDENTITY bind prompt.",
    )
    sync_parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Encode and print the payload without touching Bluetooth hardware.",
    )
    sync_parser.add_argument(
        "--tz",
        default=None,
        help="Timezone name or fixed UTC offset (default: system).",
    )
    sync_parser.add_argument(
        "--offset-seconds",
        type=int,
        default=0,
        help="Add seconds to the selected local time (default: 0).",
    )
    sync_parser.add_argument(
        "--at",
        default=None,
        help="Use this ISO-8601 datetime instead of the current time.",
    )
    sync_parser.add_argument(
        "--no-align-second",
        action="store_true",
        help="Do not wait for an integer-second boundary on watches that require it.",
    )

    drift_parser = subparsers.add_parser(
        "drift",
        help="Read CTS Current Time (0x2A2B) and report clock drift without writing.",
    )
    drift_parser.add_argument("--address", required=True, help="Target BLE device address.")
    drift_parser.add_argument(
        "--timeout",
        type=_positive_float,
        default=10.0,
        help="Connection timeout in seconds (> 0).",
    )
    drift_parser.add_argument(
        "--tz",
        default=None,
        help="Timezone name or fixed UTC offset (default: system).",
    )
    drift_parser.add_argument(
        "--offset-seconds",
        type=int,
        default=0,
        help="Add seconds to the expected local time (default: 0).",
    )
    drift_parser.add_argument(
        "--at",
        default=None,
        help="Compare watch time against this ISO-8601 reference time instead of now.",
    )
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    """Entry point for the watch-timesync CLI."""
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            try:
                stream.reconfigure(errors="replace")
            except Exception:
                pass
    parser = _build_parser()
    args = parser.parse_args(argv)

    if args.command == "scan":
        import asyncio

        return asyncio.run(_cmd_scan(timeout=args.timeout))
    if args.command == "inspect":
        import asyncio

        return asyncio.run(
            _cmd_inspect(
                address=args.address,
                timeout=args.timeout,
                json_out=args.json_out,
                include_address=args.include_address,
            )
        )
    if args.command == "parse-snoop":
        return _cmd_parse_snoop(
            path=args.path,
            writes_only=args.writes_only,
            handle_str=args.handle,
            limit=args.limit,
            gatt_json=args.gatt_json,
        )
    if args.command == "analyze-snoop":
        return _cmd_analyze_snoop(
            path=args.path,
            gatt_json=args.gatt_json,
            handle_str=args.handle,
            tz_offset_str=args.tz_offset,
            tolerance=args.tolerance,
            limit=args.limit,
            json_out=args.json_out,
            markdown_draft=args.markdown_draft,
        )
    if args.command == "sync":
        if args.dry_run:
            return _cmd_sync_dry_run(
                driver_id=args.driver,
                time_zone=args.tz,
                adjustment_seconds=args.offset_seconds,
                at=args.at,
            )

        import asyncio

        return asyncio.run(
            _cmd_sync(
                driver_id=args.driver,
                address=args.address,
                timeout=args.timeout,
                dry_run=False,
                session_id=args.session_id,
                time_zone=args.tz,
                adjustment_seconds=args.offset_seconds,
                at=args.at,
                align_second=not args.no_align_second,
            )
        )
    if args.command == "drift":
        import asyncio

        return asyncio.run(
            _cmd_drift(
                address=args.address,
                timeout=args.timeout,
                time_zone=args.tz,
                adjustment_seconds=args.offset_seconds,
                at=args.at,
            )
        )
    parser.error(f"Unknown command: {args.command}")
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
