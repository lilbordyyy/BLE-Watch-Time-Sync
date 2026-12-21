# Kospet Tank T2 Protocol

## Status

`PENDING CAPTURE` (GATT layout verified; time-sync bytes still pending)

## Confidence

`pending` (allowed values: `verified`, `inferred`, `public spec`, `pending`)

## Device Name / Chipset

Realtek-based BLE chipset (inferred from Realtek chip/DFU services below). Record exact advertised local name if confirmed.

## Target Service UUID

- Observed scan advertisement UUID: `00005536-0000-1000-8000-00805f9b34fb` (not present as a GATT service in the connected table below; confirm role during capture).
- Candidate vendor command/data services: `000055ff`, `000056ff`, `000060ff`, `000061ff` (base `-0000-1000-8000-00805f9b34fb`).

## Verified GATT Table (Address REDACTED)

Source: `Watch TimeSync` in-app GATT Inspector.

- `CTS (0x1805)`: `NO`
- `Battery (0x180F)`: `YES` (`00002a19` [`read`, `notify`, CCCD `0x2902`])

### Standard & Generic Services

| Service UUID | Characteristic UUID | Properties / Descriptors | Notes |
| --- | --- | --- | --- |
| `00001801-0000-1000-8000-00805f9b34fb` | `00002a05-0000-1000-8000-00805f9b34fb` | `indicate`, CCCD `0x2902` | Generic Attribute (Service Changed) |
| `00001801-0000-1000-8000-00805f9b34fb` | `00002b3a-0000-1000-8000-00805f9b34fb` | `read` | Server Supported Features |
| `00001800-0000-1000-8000-00805f9b34fb` | `00002a00`, `00002a01`, `00002a04`, `00002aa6` | `read` | Generic Access |
| `0000180f-0000-1000-8000-00805f9b34fb` | `00002a19-0000-1000-8000-00805f9b34fb` | `read`, `notify`, CCCD `0x2902` | Battery Level |

### Candidate Vendor Command / Data Services

| Service UUID | Characteristic UUID | Properties / Descriptors |
| --- | --- | --- |
| `000055ff-0000-1000-8000-00805f9b34fb` | `000033f1` | `read`, `write` |
| `000055ff-0000-1000-8000-00805f9b34fb` | `000033f2` | `notify`, CCCD `0x2902` |
| `000056ff-0000-1000-8000-00805f9b34fb` | `000034f1` | `read`, `write-no-resp` |
| `000056ff-0000-1000-8000-00805f9b34fb` | `000034f2` | `notify`, CCCD `0x2902` |
| `000060ff-0000-1000-8000-00805f9b34fb` | `00006001` | `read`, `write` |
| `000060ff-0000-1000-8000-00805f9b34fb` | `00006002` | `notify`, CCCD `0x2902` |
| `000061ff-0000-1000-8000-00805f9b34fb` | `00006101` | `read`, `write-no-resp` |
| `000061ff-0000-1000-8000-00805f9b34fb` | `00006102` | `notify`, CCCD `0x2902` |

### Do-Not-Touch Realtek Chip / DFU Services

> **Warning:** Do NOT write to these services. They belong to Realtek chip info / DFU / OTA subsystems and writing arbitrary bytes risks bricking the watch.

| Service UUID | Characteristic UUIDs | Properties / Descriptors |
| --- | --- | --- |
| `0000d0ff-3c17-d293-8e48-14fe2e4da212` | `0000ffd1` (`write-no-resp`); `ffd2`, `ffd3`, `ffd4`, `fff1`, `ffe0`, `ffe1`, `fff3`, `fff4`, `fff5` (`read`) | Characteristic base `-0000-1000-8000-00805f9b34fb` |
| `00006287-3c17-d293-8e48-14fe2e4da212` | `00006387-3c17-d293-8e48-14fe2e4da212` (`write-no-resp`); `00006487-3c17-d293-8e48-14fe2e4da212` (`write`, `notify`, CCCD `0x2902`) | Realtek DFU / vendor service |
| `000002fd-3c17-d293-8e48-14fe2e4da212` | `0000fd03-3c17-d293-8e48-14fe2e4da212` (`write`, `write-no-resp`); `0000fd04-3c17-d293-8e48-14fe2e4da212` (`notify`, CCCD `0x2902`) | Realtek DFU / vendor service |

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
