# Android App Specification (`Watch TimeSync`)

## Purpose

Offline Android app for BLE watch time sync and GATT inspection. No vendor cloud, no accounts, and no `INTERNET` permission.

## Minimal Stack

- Kotlin + Jetpack Compose + Material 3 (dark mode aware)
- Kotlin Coroutines (`Dispatchers.IO` / `Dispatchers.Main`)
- `SharedPreferences` with `org.json` for saved watches and last-synced timestamps
- Zero network, database, or background-job libraries (no Retrofit, Room, or WorkManager)

## Permissions

- `BLUETOOTH` (`maxSdkVersion="30"`)
- `BLUETOOTH_ADMIN` (`maxSdkVersion="30"`)
- `ACCESS_FINE_LOCATION` (`maxSdkVersion="30"`)
- `BLUETOOTH_SCAN` (`usesPermissionFlags="neverForLocation"`)
- `BLUETOOTH_CONNECT`
- Explicitly NO `android.permission.INTERNET` (enforced in CI)

## Pluggable Driver Contract (`WatchDriver`)

Every watch protocol implements:

- `id: String`
- `displayName: String`
- `confidence: DriverConfidence` (`VERIFIED`, `PUBLIC_SPEC`, `INFERRED`, `PENDING`)
- `serviceUuids: List<UUID>`
- `notifyTargets: List<GattNotifyTarget>` (optional CCCD `0x2902` notifications enabled before writes)
- `matchScore(name: String?, advertisedUuids: List<UUID>): Int`
- `encodeTimePayload(now: ZonedDateTime): ByteArray`
- `buildSyncCommands(now: ZonedDateTime): List<GattWriteCommand>`
- `canWriteSafely(): Boolean`

### Safety Guard

Live time-sync writes are allowed for `VERIFIED`, `PUBLIC_SPEC`, and `INFERRED` (APK-extracted) drivers. Both the UI and `BleManager` refuse writes when `canWriteSafely()` is `false` (`PENDING`).

## BLE Manager & Command Queue

- `BleCommandQueue` runs writes strictly FIFO using a coroutine `Mutex` with a configurable pacing delay (default `60L` ms) and per-command timeout.
- `BleManager` handles scan, connect, best-effort MTU request, service discovery, optional standard Battery Level read (`0x180F` / `0x2A19`), optional CCCD `0x2902` notification setup (`driver.notifyTargets`), queued writes awaiting `onCharacteristicWrite`, and clean disconnect/close on success, failure, or timeout.
- GATT Inspector formats a shareable report with the device MAC address redacted by default (`REDACTED`), listing service UUIDs, characteristic UUIDs, properties, descriptors, and whether `0x1805` (CTS) or `0x180F` (Battery) is present.
