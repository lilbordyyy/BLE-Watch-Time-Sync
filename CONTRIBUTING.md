# Contributing

Thanks for helping expand offline BLE time-sync support. We welcome **substantive contributions only** (new watch drivers, real bug fixes, or features) — we decline drive-by micro-PRs and isolated minor test PRs. Link a `help wanted` issue (or open an Issue to discuss first), disclose any AI assistance, and follow the privacy and clean-room rules below.

## Rules

- **Clean-room only:** Write fresh Kotlin and Python code from verified byte specifications. Never copy third-party or decompiled code.
- **No personal data:** Never commit MAC addresses, real emails, raw BLE captures (`captures/*` is gitignored), keystores, or local paths.
- **No `INTERNET` permission:** Android PRs must keep `android.permission.INTERNET` out of both source and merged manifests. CI enforces this.
- **Never guess proprietary bytes:** Mark new unconfirmed drivers `PENDING` (or `INFERRED` when extracted from a spec/app) and only promote to `VERIFIED` after testing on physical hardware.

## Adding a Watch Driver

1. **Capture the GATT map:** Use the **Inspect** button in `Watch TimeSync` (or `watch-timesync inspect --json-out ../captures/gatt.json`) and save the redacted table in `docs/protocols/<watch-name>.md`.
2. **Analyze the capture offline:** Run `watch-timesync analyze-snoop ../captures/btsnoop_hci.log --gatt-json ../captures/gatt.json --markdown-draft ../captures/draft.md` (or `parse-snoop --gatt-json`) to map ATT handles to UUIDs, locate candidate time-sync writes, and check CRC/checksum hints.
3. **Document the protocol:** Record Service/Write/Notify UUIDs, write type, CCCD notify setup, handshake steps, packet layout, and CRC/checksum.
4. **Implement `WatchDriver`:**
   - Android: add a driver under `android/app/src/main/java/io/github/lilbordyyy/watchtimesync/driver/` and register it in `DriverRegistry.kt`.
   - Python: add a matching encoder under `poc-python/src/ble_watch_timesync/drivers/` and register it in `drivers/__init__.py`.
5. **Add offline unit tests:** Cover exact byte outputs, timezone offsets, edge cases (leap day, midnight, Sunday), and negative scan-match tests so unrelated devices do not falsely match.
6. **Run checks:**
   - `cd poc-python && uv run ruff check . && uv run pytest`
   - Open a PR and wait for both `python-poc` and `android-app` CI jobs to pass green.
