# BLE-Watch-Time-Sync

[![CI](https://github.com/lilbordyyy/BLE-Watch-Time-Sync/actions/workflows/ci.yml/badge.svg)](https://github.com/lilbordyyy/BLE-Watch-Time-Sync/actions/workflows/ci.yml)

Offline Bluetooth Low Energy (BLE) time sync for smartwatches. No vendor cloud, no accounts, and no phone telemetry.

## Supported Watches (`v1.0.1`)

| Watch / Protocol | Driver ID | Confidence | Notes |
| --- | --- | --- | --- |
| **Kospet Tank T2** | `kospet_tank_t2` | `verified` | 8-byte `0xA3` command over `0x55FF`/`0x33F1` (notify `0x33F2`) |
| **Swiss Military DOM 3** (SM Fit Pro / SMA BLE v3) | `sm_fit_dom3` | `verified` | `IDENTITY`/`SESSION` handshake + CRC-16/ARC `TIME_ZONE` & `TIME` over NUS |
| **Standard BLE CTS (`0x1805`)** | `cts` | `public spec` | 10-byte Bluetooth SIG Current Time Service (`0x2A2B`) |

See `docs/protocols/` for clean-room protocol tables.

## Android App (`Watch TimeSync`)

Install the latest APK from [GitHub Releases](https://github.com/lilbordyyy/BLE-Watch-Time-Sync/releases) (or download `watch-timesync-debug-apk` from GitHub Actions runs). Note: published CI APKs are currently **debug builds** (no release signing keystore is configured in GitHub Secrets yet).

- **Offline only:** Requests Bluetooth permissions only. Zero `android.permission.INTERNET` permission (enforced against both source and merged manifests in CI).
- **Built-in GATT Inspector:** Inspect any BLE device's services, characteristics, and Battery `%`, then copy a redacted text report (`Address: REDACTED`).
- **Safety guard:** Blocks live writes for drivers marked `pending`.
- **Scope:** Time sync only (no health tracking, notifications, watch faces, or firmware updates).

## Python CLI PoC

Requires Python 3.12+ and [uv](https://docs.astral.sh/uv/). On Windows 11, install `uv` in PowerShell with `irm https://astral.sh/uv/install.ps1 | iex` and ensure Bluetooth + Location Services are enabled for BLE scanning.

```powershell
cd poc-python
uv sync --dev
```

```bash
# Scan nearby BLE devices
uv run watch-timesync scan --timeout 8

# Inspect GATT services, characteristics, and ATT handles (optional redacted JSON export)
uv run watch-timesync inspect --address XX:XX:XX:XX:XX:XX --json-out ../captures/gatt.json

# Parse ATT writes/notifications from an Android btsnoop log or bugreport .zip
uv run watch-timesync parse-snoop ../captures/btsnoop_hci.log --writes-only --handle 0x001a

# Dry-run payload encoding (no Bluetooth hardware needed)
uv run watch-timesync sync --driver cts --address 00:00:00:00:00:00 --dry-run
uv run watch-timesync sync --driver kospet_tank_t2 --address 00:00:00:00:00:00 --dry-run
uv run watch-timesync sync --driver sm_fit_dom3 --address 00:00:00:00:00:00 --dry-run
```

## Checks

```bash
cd poc-python
uv run ruff check .
uv run pytest
```

Android unit tests, manifest `INTERNET` checks, and APK builds run automatically in `.github/workflows/ci.yml`.

## Contributing

Contributions for new watches are welcome. See [CONTRIBUTING.md](CONTRIBUTING.md).

Built and tested with help from Google Antigravity.

## License

MIT — see [LICENSE](LICENSE).
