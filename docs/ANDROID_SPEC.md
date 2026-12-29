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
- `BLUETOOTH_ADVERTISE` is requested only when the user starts optional CTS advertising.
- `POST_NOTIFICATIONS` is requested when the user enables time-change alerts on Android 13+.
- Companion presence sync requires the user to opt in and complete Android's Companion Device Manager association on Android 12+.
- `REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE` is used for native companion-device presence events.
- Explicitly NO `android.permission.INTERNET` (enforced in CI)

## Pluggable Driver Contract (`WatchDriver`)

Every watch protocol implements:

- `id: String`
- `displayName: String`
- `confidence: DriverConfidence` (`VERIFIED`, `PUBLIC_SPEC`, `INFERRED`, `PENDING`)
- `serviceUuids: List<UUID>`
- `notifyTargets: List<GattNotifyTarget>` (optional CCCD `0x2902` notifications enabled before writes)
- `needsExtendedMtu: Boolean` (optional `requestMtu(247)` negotiation before discovery; default `false`)
- `alignToSecondBoundary: Boolean` (default `false`; enabled by Kospet Tank T2 and DOM 3)
- `matchScore(name: String?, advertisedUuids: List<UUID>): Int`
- `encodeTimePayload(now: ZonedDateTime): ByteArray`
- `buildSyncCommands(now: ZonedDateTime): List<GattWriteCommand>`
- `canWriteSafely(): Boolean`

### Safety Guard

Live time-sync writes are allowed for `VERIFIED`, `PUBLIC_SPEC`, and `INFERRED` (APK-extracted) drivers. Both the UI and `BleManager` refuse writes when `canWriteSafely()` is `false` (`PENDING`).

## BLE Manager & Command Queue

- `BleManager` serializes active BLE operations (`scanDevices`, `inspectDevice`, `syncTime`) with a `Mutex` (fail-fast if busy), awaits a single `requestMtu(247)` negotiation only when `driver.needsExtendedMtu` is `true` (`1.5s` timeout), and fails `connected` immediately on non-zero GATT status.
- `BleCommandQueue` runs writes strictly FIFO using a coroutine `Mutex` with a configurable pacing delay (default `60L` ms) and per-command timeout.
- For `SmFitDom3Driver` (SMA BLE v3), `BleManager` enables CCCD `0x2902` notifications on `6e400003`, caches the watch `mId` in `SharedPreferences` (`sm_fit_sessions`, keyed by uppercase address), runs `SESSION` (falling back to `IDENTITY` on NACK/timeout with `20s` confirm window), and awaits matching reply frames (6-byte header-only ACK/NACK or full frame) for `TIME_ZONE` and `TIME`. Removing a saved watch clears its cached session.
- `BleManager` builds time payloads using `nowProvider()` right before writing (after connection and handshake complete) and returns the exact `ZonedDateTime` sent.
- Saved watches can use the system timezone or an IANA timezone plus an adjustment from -60 to +60 minutes. The app shows recent drift and a seconds-per-day estimate, retaining at most 20 samples. Integer-second drivers wait until the next second immediately before the time write.
- Standard CTS sync reads `0x2A2B` first when it is readable, records drift, writes the time when writable, and writes Local Time Information (`0x2A0F`) when writable.
- `BleManager` handles scan (`onScanFailed` fails fast), connect, service discovery, optional standard Battery Level read (`0x180F` / `0x2A19`), optional CCCD `0x2902` notification setup (`driver.notifyTargets`), queued writes awaiting `onCharacteristicWrite`, and clean disconnect/close on success, failure, or timeout.
- Sync reports connection, notification, watch-pairing, and time-writing stages. Sync All processes safely writable saved watches in order, skips pending or unmatched watches, and records each successful timestamp.
- Sync All is available in the app, from a Quick Settings tile, and as a launcher shortcut. The tile opens the foreground activity; it does not run BLE work in the background.
- GATT Inspector formats a shareable report with the device MAC address redacted by default (`REDACTED`), listing service UUIDs, characteristic UUIDs, properties, descriptors, and whether `0x1805` (CTS) or `0x180F` (Battery) is present.
- The optional foreground-only CTS Time Server exposes `0x1805` (`0x2A2B` Current Time and `0x2A0F` Local Time Information). A toggle can also expose Reference Time Information (`0x2A14`, four-byte Bluetooth SIG value). Watches can subscribe to time notifications, and the app can push time while the server is active. The server stops when the app leaves the foreground; it does not use a background service or WorkManager.

## Sync Automation and Reminders

- Optional time-change alerts observe Android's time-zone and clock-change broadcasts. Zone ID, UTC offset, and daylight-saving changes are checked locally and notifications use a cooldown. Tapping the notification opens `Sync All`.
- Users can set a 7-, 14-, or 30-day staleness reminder for each saved watch. The reminder has its own cooldown.
- The native Home Screen widget shows sync ages for up to three saved watches. Its `Sync All` button is enabled when at least one saved watch has a safe, supported driver. Android controls its six-hour refresh interval; saving or syncing a watch also requests an immediate refresh.
- On Android 12+, a user can opt in to associate a watch with Companion Device Manager. The system reports its presence without a polling loop. A presence event syncs only an opted-in watch with a safely writable driver and Bluetooth Connect permission, while Bluetooth is enabled. A time-zone change since that watch's last sync bypasses the normal 12-hour presence cooldown.
- These features use platform APIs and the existing AndroidX Core dependency. The app remains offline: no `INTERNET` permission, cloud calls, WorkManager, or polling daemon.

## Python CLI Time Policy

`watch-timesync sync` accepts `--tz` (IANA name or fixed UTC offset), `--offset-seconds`, `--at` (ISO-8601 timestamp), and `--no-align-second`. The timezone defaults to the system timezone. IANA zones need timezone data on Windows. `watch-timesync drift --address ...` reads standard CTS `0x2A2B` and reports drift without writing.
