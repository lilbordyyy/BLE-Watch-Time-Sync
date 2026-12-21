"""Driver registry for BLE watch time sync."""

from __future__ import annotations

from collections.abc import Sequence

from ble_watch_timesync.driver import WatchDriver
from ble_watch_timesync.drivers.kospet_t2 import KospetT2Driver
from ble_watch_timesync.drivers.sm_fit_dom3 import SmFitDom3Driver
from ble_watch_timesync.drivers.standard_cts import StandardCtsDriver

_DRIVERS: dict[str, WatchDriver] = {
    "cts": StandardCtsDriver(),
    "kospet_tank_t2": KospetT2Driver(),
    "sm_fit_dom3": SmFitDom3Driver(),
}

_ALIASES: dict[str, str] = {
    "fitcloud_dom3": "sm_fit_dom3",
    "swiss_military_dom3": "sm_fit_dom3",
}


def get_driver(driver_id: str) -> WatchDriver:
    """Return the registered driver for the given id (supports legacy aliases)."""
    canonical = _ALIASES.get(driver_id, driver_id)
    try:
        return _DRIVERS[canonical]
    except KeyError as exc:
        available = ", ".join(sorted(_DRIVERS))
        raise KeyError(f"Unknown driver '{driver_id}'. Available drivers: {available}") from exc


def list_drivers() -> list[WatchDriver]:
    """Return all registered drivers in sorted id order."""
    return [_DRIVERS[key] for key in sorted(_DRIVERS)]


def match_drivers(name: str | None, service_uuids: Sequence[str]) -> list[WatchDriver]:
    """Return all registered drivers matching the advertised device."""
    return [driver for driver in list_drivers() if driver.matches_device(name, service_uuids)]
