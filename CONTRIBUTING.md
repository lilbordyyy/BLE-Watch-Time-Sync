# Contributing

Thanks for helping expand offline BLE time-sync support. Keep PRs small and follow the privacy and clean-room rules below.

## Rules

- **Clean-room only:** Write fresh Kotlin and Python code from verified byte specifications. Never copy third-party or decompiled code.
- **No personal data:** Never commit MAC addresses, real emails, raw BLE captures (`captures/*` is gitignored), keystores, or local paths.
- **No `INTERNET` permission:** Android PRs must keep `android.permission.INTERNET` out of both source and merged manifests. CI enforces this.
- **Never guess proprietary bytes:** Mark new unconfirmed drivers `PENDING` (or `INFERRED` when extracted from a spec/app) and only promote to `VERIFIED` after testing on physical hardware.

## Adding a Watch Driver

1. **Capture the GATT map:** Use the **Inspect** button in `Watch TimeSync` (or `watch-timesync inspect`) and save the redacted table in `docs/protocols/<watch-name>.md`.
2. **Document the protocol:** Record Service/Write/Notify UUIDs, write type, CCCD notify setup, handshake steps, packet layout, and CRC/checksum.
3. **Implement `WatchDriver`:**
   - Android: add a driver under `android/app/src/main/java/io/github/lilbordyyy/watchtimesync/driver/` and register it in `DriverRegistry.kt`.
   - Python: add a matching encoder under `poc-python/src/ble_watch_timesync/drivers/` and register it in `drivers/__init__.py`.
4. **Add offline unit tests:** Cover exact byte outputs, timezone offsets, edge cases (leap day, midnight, Sunday), and negative scan-match tests so unrelated devices do not falsely match.
5. **Run checks:**
   - `cd poc-python && uv run ruff check . && uv run pytest`
   - Open a PR and wait for both `python-poc` and `android-app` CI jobs to pass green.
