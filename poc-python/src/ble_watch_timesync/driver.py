"""Abstract base class for BLE watch time sync drivers."""

from __future__ import annotations

from abc import ABC, abstractmethod
from collections.abc import Callable, Sequence
from datetime import datetime
from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from bleak import BleakClient


def require_aware_datetime(dt: datetime) -> None:
    """Validate that a datetime carries timezone info."""
    if dt.tzinfo is None:
        raise ValueError("dt must be a timezone-aware datetime")


class WatchDriver(ABC):
    """Base interface implemented by each watch protocol driver."""

    id: str
    display_name: str
    confidence: str = "pending"
    service_uuids: tuple[str, ...] = ()
    align_to_second_boundary: bool = False

    def can_write_safely(self) -> bool:
        """Return True if this driver is safe to send live BLE writes."""
        return self.confidence in {"verified", "public spec", "inferred"}

    def matches_device(self, name: str | None, service_uuids: Sequence[str]) -> bool:
        """Return True if an advertised device matches this driver's service UUIDs."""
        del name  # Subclasses may override to inspect advertised local name.
        advertised = {uuid.lower() for uuid in service_uuids}
        return any(target.lower() in advertised for target in self.service_uuids)

    @abstractmethod
    def encode_time_payload(self, dt: datetime) -> bytes:
        """Encode a timezone-aware datetime into the final time-sync payload bytes."""

    @abstractmethod
    async def sync(
        self,
        client: BleakClient,
        dt: datetime,
        *,
        align_second: bool = True,
        now_provider: Callable[[], datetime] | None = None,
    ) -> bytes:
        """Write time (and any required handshake/CCCD steps) over BLE.

        Returns the final time payload bytes written to the device.
        """
