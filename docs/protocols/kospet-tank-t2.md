# Kospet Tank T2 Protocol

## Status

`VERIFIED` (confirmed on physical Kospet Tank T2 hardware, `2026-12-21`)

## Confidence

`verified` (protocol spec extracted from `com.yc.kospetfit` `v1.0.29`, `versionCode=176`; live clock sync verified on physical watch `2026-12-21`)

## Device Name / Chipset

Realtek-based BLE chipset (inferred from Realtek chip/DFU services below). Match on advertised name token `TANK T2` / `TANK_T2` or exact advertisement UUID `00005536-0000-1000-8000-00805f9b34fb`.

## Time-Sync Channel

- **Service UUID:** `000055ff-0000-1000-8000-00805f9b34fb`
- **Write Characteristic UUID:** `000033f1-0000-1000-8000-00805f9b34fb` (write with response)
- **Notify Characteristic UUID:** `000033f2-0000-1000-8000-00805f9b34fb` (enable CCCD `0x2902` notifications before writing)
- Observed scan advertisement UUID: `00005536-0000-1000-8000-00805f9b34fb` (not present as a GATT service in the connected table below).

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

### Vendor Command / Data Services

| Service UUID | Characteristic UUID | Properties / Descriptors | Notes |
| --- | --- | --- | --- |
| `000055ff-0000-1000-8000-00805f9b34fb` | `000033f1` | `read`, `write` | **Time-sync write** |
| `000055ff-0000-1000-8000-00805f9b34fb` | `000033f2` | `notify`, CCCD `0x2902` | **Time-sync notify** |
| `000056ff-0000-1000-8000-00805f9b34fb` | `000034f1` | `read`, `write-no-resp` | Secondary vendor write |
| `000056ff-0000-1000-8000-00805f9b34fb` | `000034f2` | `notify`, CCCD `0x2902` | Secondary vendor notify |
| `000060ff-0000-1000-8000-00805f9b34fb` | `00006001` | `read`, `write` | Auxiliary vendor service |
| `000060ff-0000-1000-8000-00805f9b34fb` | `00006002` | `notify`, CCCD `0x2902` | Auxiliary vendor notify |
| `000061ff-0000-1000-8000-00805f9b34fb` | `00006101` | `read`, `write-no-resp` | Auxiliary vendor service |
| `000061ff-0000-1000-8000-00805f9b34fb` | `00006102` | `notify`, CCCD `0x2902` | Auxiliary vendor notify |

### Do-Not-Touch Realtek Chip / DFU Services

> **Warning:** Do NOT write to these services. They belong to Realtek chip info / DFU / OTA subsystems and writing arbitrary bytes risks bricking the watch.

| Service UUID | Characteristic UUIDs | Properties / Descriptors |
| --- | --- | --- |
| `0000d0ff-3c17-d293-8e48-14fe2e4da212` | `0000ffd1` (`write-no-resp`); `ffd2`, `ffd3`, `ffd4`, `fff1`, `ffe0`, `ffe1`, `fff3`, `fff4`, `fff5` (`read`) | Characteristic base `-0000-1000-8000-00805f9b34fb` |
| `00006287-3c17-d293-8e48-14fe2e4da212` | `00006387-3c17-d293-8e48-14fe2e4da212` (`write-no-resp`); `00006487-3c17-d293-8e48-14fe2e4da212` (`write`, `notify`, CCCD `0x2902`) | Realtek DFU / vendor service |
| `000002fd-3c17-d293-8e48-14fe2e4da212` | `0000fd03-3c17-d293-8e48-14fe2e4da212` (`write`, `write-no-resp`); `0000fd04-3c17-d293-8e48-14fe2e4da212` (`notify`, CCCD `0x2902`) | Realtek DFU / vendor service |

## Handshake / Auth / Bonding Notes

Enable CCCD (`0x2902`) notifications on `000033f2` before writing the time command. No separate auth or handshake bytes are required for time sync.

## Packet Byte Layout Table (8 bytes total)

| Offset | Field | Type / Endianness | Notes |
| --- | --- | --- | --- |
| `0` | Command ID | `uint8` | Constant `0xA3` |
| `1` | Year (high byte) | `uint8` | `(year >> 8) & 0xFF` (`uint16` BE) |
| `2` | Year (low byte) | `uint8` | `year & 0xFF` |
| `3` | Month | `uint8` | `1..12` |
| `4` | Day | `uint8` | `1..31` |
| `5` | Hour | `uint8` | `0..23` |
| `6` | Minute | `uint8` | `0..59` |
| `7` | Second | `uint8` | `0..59` |

## Checksum / CRC Algorithm

None.

## Reference Test Vector

- Timestamp: `2026-12-21T21:30:45+06:00`
- Hex Payload: `A307EA0C15151E2D`
- Live watch confirmation: Verified on physical Kospet Tank T2 (`2026-12-21`)
