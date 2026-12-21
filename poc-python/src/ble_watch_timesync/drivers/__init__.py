"""Driver registry for BLE watch time sync."""

from __future__ import annotations

from collections.abc import Sequence

from ble_watch_timesync.driver import WatchDriver
from ble_watch_timesync.drivers.standard_cts import StandardCtsDriver

_DRIVERS: dict[str, WatchDriver] = {
    "cts": StandardCtsDriver(),
}


def get_driver(driver_id: str) -> WatchDriver:
    """Return the registered driver for the given id."""
    try:
        return _DRIVERS[driver_id]
    except KeyError as exc:
        available = ", ".join(sorted(_DRIVERS))
        raise KeyError(f"Unknown driver '{driver_id}'. Available drivers: {available}") from exc


def list_drivers() -> list[WatchDriver]:
    """Return all registered drivers in sorted id order."""
    return [_DRIVERS[key] for key in sorted(_DRIVERS)]


def match_drivers(name: str | None, service_uuids: Sequence[str]) -> list[WatchDriver]:
    """Return all registered drivers matching the advertised device."""
    return [driver for driver in list_drivers() if driver.matches_device(name, service_uuids)]
