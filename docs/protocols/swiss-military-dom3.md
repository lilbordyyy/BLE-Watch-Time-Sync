# Swiss Military DOM 3 Protocol

## Status

`VERIFIED` (confirmed on physical Swiss Military DOM 3 hardware, `21-12-2026`)

## Confidence

`verified` (protocol spec extracted from **SM Fit Pro** `com.smart.sm_fit_pro` `v2.1.0.2`, `versionCode=7956`, SMA BLE v3 protocol; live clock sync verified on physical watch `21-12-2026`)

## Device Name / Chipset

Companion app: **SM Fit Pro** (`com.smart.sm_fit_pro`, SMA BLE v3). Match on advertised name tokens `DOM 3`, `DOM3`, or `SMDOM3`.

## Time-Sync Channel

- **Service UUID:** `6e400001-b5a3-f393-e0a9-e50e24dcca9e` (Nordic UART Service)
- **Write Characteristic UUID:** `6e400002-b5a3-f393-e0a9-e50e24dcca9e` (write with response)
- **Notify Characteristic UUID:** `6e400003-b5a3-f393-e0a9-e50e24dcca9e` (enable CCCD `0x2902` notifications before writing)
- Note: `0000ae00` / `0000ae01` / `0000ae02` is the JieLi OTA channel and is NOT used for time sync.

## Verified GATT Table (Address REDACTED)

Source: `Watch TimeSync` in-app GATT Inspector.

- `CTS (0x1805)`: `NO`
- `Battery (0x180F)`: `NO`

| Service UUID | Characteristic UUID | Properties / Descriptors | Role |
| --- | --- | --- | --- |
| `00001800-0000-1000-8000-00805f9b34fb` | `00002a00-0000-1000-8000-00805f9b34fb` | `read`, `write` | Generic Access (Device Name) |
| `6e400001-b5a3-f393-e0a9-e50e24dcca9e` | `6e400002-b5a3-f393-e0a9-e50e24dcca9e` | `write`, `write-no-resp` | **Time-sync write** (SMA BLE v3) |
| `6e400001-b5a3-f393-e0a9-e50e24dcca9e` | `6e400003-b5a3-f393-e0a9-e50e24dcca9e` | `notify`, CCCD `0x2902` | **Time-sync notify** (SMA BLE v3) |
| `0000ae00-0000-1000-8000-00805f9b34fb` | `0000ae01-0000-1000-8000-00805f9b34fb` | `write-no-resp` | JieLi OTA (unused for time sync) |
| `0000ae00-0000-1000-8000-00805f9b34fb` | `0000ae02-0000-1000-8000-00805f9b34fb` | `notify`, CCCD `0x2902` | JieLi OTA (unused for time sync) |

## Handshake / Auth / Bonding Notes

SMA BLE v3 requires a bind/session handshake before accepting time-sync commands:

1. Connect to the watch.
2. Enable CCCD (`0x2902`) notifications on `6e400003`.
3. Request MTU (`requestMtu(247)`, best-effort; proceed even if the watch negotiates a lower MTU).
4. **`IDENTITY` (first bind, 13 bytes):** `cmd = 0x03`, `key = 0x01`, `flag = 0x20` (`CREATE`), payload = random 4-byte `uint32` BE (`1..Int.MAX_VALUE - 1`, non-zero). The watch may prompt the user to confirm pairing and replies with `mId` (cached locally by device address).
5. **`SESSION` (subsequent connects, 13 bytes):** `cmd = 0x03`, `key = 0x02`, `flag = 0x20` (`CREATE`), payload = saved 4-byte `mId` BE. If NACKed or rejected, clear the cached `mId` and fall back to `IDENTITY`.
6. Only after the session ACK, send two frames sequentially with response and wait for a notification reply between each:
   - `TIME_ZONE` (10 bytes) → wait for notify ACK
   - `TIME` (15 bytes) → wait for notify ACK

Reply frames set bit `0x10` in header byte `1`; NACK frames set bit `0x20` in header byte `1`.

## Packet Byte Layout Table (SMA BLE v3 Frame)

### Common Header (9 bytes)

| Offset | Field | Type / Endianness | Notes |
| --- | --- | --- | --- |
| `0` | Magic | `uint8` | Constant `0xAB` |
| `1` | Version / Flags | `uint8` | `0x01` |
| `2..3` | Length | `uint16` BE | `data.length + 3` (`0x0004` for `TIME_ZONE`, `0x0009` for `TIME`) |
| `4..5` | CRC-16 | `uint16` BE | CRC-16/ARC over bytes `[6..end]` |
| `6` | Command | `uint8` | `0x02` |
| `7` | Key | `uint8` | `0x02` (`TIME_ZONE`) or `0x01` (`TIME`) |
| `8` | Key Flag | `uint8` | `0x00` (`UPDATE`) |

### Packet 1: `TIME_ZONE` (10 bytes total)

| Offset | Field | Type / Endianness | Notes |
| --- | --- | --- | --- |
| `9` | UTC Offset | `int8` | `utcOffsetSeconds / 900` (15-min units; e.g., UTC+6 -> `24` / `0x18`, UTC-5 -> `-20` / `0xEC`) |

### Packet 2: `TIME` (15 bytes total)

| Offset | Field | Type / Endianness | Notes |
| --- | --- | --- | --- |
| `9` | Year | `uint8` | `year - 2000` (`2000..2255`) |
| `10` | Month | `uint8` | `1..12` |
| `11` | Day | `uint8` | `1..31` |
| `12` | Hour | `uint8` | `0..23` |
| `13` | Minute | `uint8` | `0..59` |
| `14` | Second | `uint8` | `0..59` |

## Checksum / CRC Algorithm

**CRC-16/ARC (IBM)**: reflected polynomial `0xA001`, initial value `0x0000`, no final XOR. Computed over bytes `[6..end]` (command + key + keyFlag + data) and stored big-endian at offsets `4..5`.

Known check vector: `CRC-16/ARC("123456789") = 0xBB3D`.

## Reference Capture

- Live watch confirmation: Verified on physical Swiss Military DOM 3 (`21-12-2026`)
