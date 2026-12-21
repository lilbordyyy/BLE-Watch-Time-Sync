# Swiss Military DOM 3 Protocol

## Status

`PENDING CAPTURE` (GATT layout verified; time-sync bytes still pending)

## Confidence

`pending` (allowed values: `verified`, `inferred`, `public spec`, `pending`)

## Device Name / Chipset

TBD (record exact advertised BLE local name and chipset if confirmed).

## Target Service UUID

- `6e400001-b5a3-f393-e0a9-e50e24dcca9e` (Nordic UART Service, primary candidate)
- `0000ae00-0000-1000-8000-00805f9b34fb` (secondary vendor channel)

## Verified GATT Table (Address REDACTED)

Source: `Watch TimeSync` in-app GATT Inspector.

- `CTS (0x1805)`: `NO`
- `Battery (0x180F)`: `NO`

| Service UUID | Characteristic UUID | Properties / Descriptors | Role |
| --- | --- | --- | --- |
| `00001800-0000-1000-8000-00805f9b34fb` | `00002a00-0000-1000-8000-00805f9b34fb` | `read`, `write` | Generic Access (Device Name) |
| `6e400001-b5a3-f393-e0a9-e50e24dcca9e` | `6e400002-b5a3-f393-e0a9-e50e24dcca9e` | `write`, `write-no-resp` | Nordic UART Service — RX (primary candidate) |
| `6e400001-b5a3-f393-e0a9-e50e24dcca9e` | `6e400003-b5a3-f393-e0a9-e50e24dcca9e` | `notify`, CCCD `0x2902` | Nordic UART Service — TX (primary candidate) |
| `0000ae00-0000-1000-8000-00805f9b34fb` | `0000ae01-0000-1000-8000-00805f9b34fb` | `write-no-resp` | Secondary vendor channel (write) |
| `0000ae00-0000-1000-8000-00805f9b34fb` | `0000ae02-0000-1000-8000-00805f9b34fb` | `notify`, CCCD `0x2902` | Secondary vendor channel (notify) |

## Handshake / Auth / Bonding Notes

TBD. Document whether bonding, pairing, or a multi-step command handshake is required before time sync writes are accepted.

## Packet Byte Layout Table

| Offset | Field | Type / Endianness | Notes |
| --- | --- | --- | --- |
| TBD | TBD | TBD | Fill only from verified capture |

## Checksum / CRC Algorithm

TBD.

## Verified Reference Capture

- Timestamp: TBD
- Timezone / Offset: TBD
- Hex Payload: TBD
