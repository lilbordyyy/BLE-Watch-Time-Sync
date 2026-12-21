"""Command-line interface for ble-watch-timesync."""

from __future__ import annotations

import argparse
import asyncio
import sys
from collections.abc import Sequence
from datetime import datetime

from bleak import BleakClient, BleakError, BleakScanner

from ble_watch_timesync.drivers import get_driver, list_drivers, match_drivers


async def _cmd_scan(timeout: float) -> int:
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


async def _cmd_inspect(address: str, timeout: float) -> int:
    try:
        async with BleakClient(address, timeout=timeout) as client:
            print(f"Connected to {address}")
            for service in client.services:
                print(f"Service {service.uuid} ({service.description})")
                for char in service.characteristics:
                    props = ", ".join(char.properties)
                    print(f"  Char {char.uuid} [{props}] ({char.description})")
                    for desc in char.descriptors:
                        print(f"    Desc {desc.uuid} ({desc.description})")
    except (TimeoutError, BleakError, OSError) as exc:
        print(f"BLE inspect failed for {address}: {exc}", file=sys.stderr)
        return 1
    return 0


async def _cmd_sync(driver_id: str, address: str, timeout: float, dry_run: bool) -> int:
    try:
        driver = get_driver(driver_id)
    except KeyError as exc:
        print(str(exc), file=sys.stderr)
        return 1

    now = datetime.now().astimezone()
    if dry_run:
        payload = driver.encode_time_payload(now)
        print(f"driver: {driver.id}")
        print(f"timestamp: {now.isoformat()}")
        print(f"payload: {payload.hex()}")
        return 0

    try:
        async with BleakClient(address, timeout=timeout) as client:
            payload = await driver.sync(client, now)
    except (TimeoutError, BleakError, OSError) as exc:
        print(f"BLE sync failed for {address}: {exc}", file=sys.stderr)
        return 1

    print(f"driver: {driver.id}")
    print(f"timestamp: {now.isoformat()}")
    print(f"sent payload: {payload.hex()}")
    return 0


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="watch-timesync",
        description="Offline BLE watch time sync PoC.",
    )
    subparsers = parser.add_subparsers(dest="command", required=True)

    scan_parser = subparsers.add_parser("scan", help="Scan nearby BLE devices.")
    scan_parser.add_argument("--timeout", type=float, default=8.0, help="Scan timeout in seconds.")

    inspect_parser = subparsers.add_parser(
        "inspect",
        help="Connect to a device and dump its GATT services and characteristics.",
    )
    inspect_parser.add_argument("--address", required=True, help="Target BLE device address.")
    inspect_parser.add_argument(
        "--timeout", type=float, default=10.0, help="Connection timeout in seconds."
    )

    driver_ids = [drv.id for drv in list_drivers()]
    sync_parser = subparsers.add_parser("sync", help="Sync current local time to a watch.")
    sync_parser.add_argument(
        "--driver", required=True, choices=driver_ids, help="Driver id to use."
    )
    sync_parser.add_argument("--address", required=True, help="Target BLE device address.")
    sync_parser.add_argument(
        "--timeout", type=float, default=10.0, help="Connection timeout in seconds."
    )
    sync_parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Encode and print the payload without touching Bluetooth hardware.",
    )
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    """Entry point for the watch-timesync CLI."""
    parser = _build_parser()
    args = parser.parse_args(argv)

    if args.command == "scan":
        return asyncio.run(_cmd_scan(timeout=args.timeout))
    if args.command == "inspect":
        return asyncio.run(_cmd_inspect(address=args.address, timeout=args.timeout))
    if args.command == "sync":
        return asyncio.run(
            _cmd_sync(
                driver_id=args.driver,
                address=args.address,
                timeout=args.timeout,
                dry_run=args.dry_run,
            )
        )
    parser.error(f"Unknown command: {args.command}")
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
