# Kospet Tank T2 Protocol

## Status

`PENDING CAPTURE`

## Confidence

`pending` (allowed values: `verified`, `inferred`, `public spec`, `pending`)

## Device Name / Chipset

TBD (record exact advertised BLE local name and chipset if confirmed).

## Target Service UUID

- `00005536-0000-1000-8000-00805f9b34fb` (observed service on Tank T2; confirm role during capture)

## Write & Notify Characteristic UUIDs

| Role | UUID | Write Type / Properties | Notes |
| --- | --- | --- | --- |
| Write | TBD | TBD (with / without response) | Confirm via GATT inspect + HCI snoop |
| Notify / Indicate | TBD | TBD | Confirm whether CCCD enable is required |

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
