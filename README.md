# ble-watch-timesync

Offline Bluetooth Low Energy (BLE) time sync for the Kospet Tank T2 and Swiss Military DOM 3.

No vendor cloud, no accounts, and no phone telemetry.

## v1.0.0 Scope

Time sync only. Out of scope for v1.0.0:

- Health or fitness tracking
- Notifications or call alerts
- Watch faces or firmware updates
- `INTERNET` permission on Android

## Python PoC Setup

Requires Python 3.12+ and [uv](https://docs.astral.sh/uv/).

```bash
cd poc-python
uv sync --dev
```

## Usage

```bash
# Scan nearby BLE devices
uv run watch-timesync scan --timeout 8

# Inspect GATT services, characteristics, and ATT handles (optional redacted JSON export)
uv run watch-timesync inspect --address XX:XX:XX:XX:XX:XX --json-out captures/gatt.json

# Parse ATT writes/notifications from an Android btsnoop log or bugreport .zip
uv run watch-timesync parse-snoop captures/btsnoop_hci.log --writes-only --handle 0x001a

# Dry-run time payload encoding (no Bluetooth hardware needed)
uv run watch-timesync sync --driver cts --address 00:00:00:00:00:00 --dry-run

# Sync current local time to a device supporting Standard BLE CTS
uv run watch-timesync sync --driver cts --address XX:XX:XX:XX:XX:XX
```

## Android App (`Watch TimeSync`)

The offline Kotlin/Jetpack Compose app lives in `android/` (see [docs/ANDROID_SPEC.md](docs/ANDROID_SPEC.md)).

- Requests Bluetooth permissions only — **no `INTERNET` permission** (enforced in CI).
- Enables CCCD (`0x2902`) notifications when required by a driver before sending time writes.
- Blocks live time-sync writes for `pending` drivers; supports `verified`, `public spec`, and `inferred` (APK-extracted) drivers (`kospet_tank_t2`, `sm_fit_dom3` for SM Fit Pro, and `cts`).
- Includes an in-app GATT Inspector with a **Copy Report** button (MAC address redacted by default).
- Download the latest debug APK from the `watch-timesync-debug-apk` artifact on GitHub Actions runs.

## Checks

```bash
cd poc-python
uv run ruff check .
uv run pytest
```

## Roadmap

1. **M1 — Scaffold + CTS:** Repo layout, Python PoC CLI, driver interface, Standard BLE CTS driver, tests, and CI.
2. **M2 — Protocol Discovery:** Capture and document verified BLE time-sync payloads for Tank T2 and DOM 3.
3. **M3 — Watch Drivers:** Implement and test proprietary Python drivers from verified captures.
4. **M4 — Android Spec:** Finalize Kotlin/BLE architecture, permissions, and UI scope.
5. **M5 — Android App:** Offline Android app built via GitHub Actions (no `INTERNET` permission).
6. **M6 — Release:** Privacy audit, hardware verification, docs polish, and `v1.0.0` tag.

## License

MIT — see [LICENSE](LICENSE).
