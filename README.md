<div align="center">

# Watch-Time-Sync

<p><strong>Offline Bluetooth time sync for smartwatches — zero cloud, zero INTERNET permission.</strong></p>

[![CI](https://img.shields.io/github/actions/workflow/status/lilbordyyy/Watch-Time-Sync/ci.yml?branch=main&style=flat-square&label=CI&logo=githubactions&logoColor=E6EDF3&labelColor=0D1117)](https://github.com/lilbordyyy/Watch-Time-Sync/actions/workflows/ci.yml)
[![CodeQL](https://img.shields.io/github/actions/workflow/status/lilbordyyy/Watch-Time-Sync/github-code-scanning/codeql?style=flat-square&label=CodeQL&logo=github&logoColor=E6EDF3&labelColor=0D1117)](https://github.com/lilbordyyy/Watch-Time-Sync/actions/workflows/github-code-scanning/codeql)
[![Release](https://img.shields.io/github/v/release/lilbordyyy/Watch-Time-Sync?style=flat-square&label=Release&logo=github&logoColor=E6EDF3&labelColor=0D1117&color=1F6FEB)](https://github.com/lilbordyyy/Watch-Time-Sync/releases)
[![Downloads](https://img.shields.io/github/downloads/lilbordyyy/Watch-Time-Sync/total?style=flat-square&label=Downloads&logo=github&logoColor=E6EDF3&labelColor=0D1117&color=2EA043)](https://github.com/lilbordyyy/Watch-Time-Sync/releases)
[![Platform](https://img.shields.io/badge/Platform-Android%20%7C%20Python%203.12%2B-8957E5?style=flat-square&logo=android&logoColor=E6EDF3&labelColor=0D1117)](https://github.com/lilbordyyy/Watch-Time-Sync#quick-start)
[![Privacy](https://img.shields.io/badge/INTERNET%20Perm-None-238636?style=flat-square&labelColor=0D1117)](#highlights)
[![License](https://img.shields.io/badge/License-MIT-30363D?style=flat-square&labelColor=0D1117)](LICENSE)

<p><a href="#quick-start">Quick Start</a> · <a href="#faq">FAQ</a> · <a href="#guides">Guides</a> · <a href="https://github.com/lilbordyyy/Watch-Time-Sync/releases">Releases</a></p>

<img src="docs/hero-preview.svg" width="860" alt="Watch-Time-Sync supported protocols and offline CLI preview">

</div>

## Highlights

- **Offline Only:** Zero `android.permission.INTERNET` permission — enforced against both source and merged Android manifests in CI.
- **No Vendor Apps:** No accounts, no cloud servers, and no phone telemetry. Time sync only (no health tracking, notifications, watch faces, or firmware updates).
- **Built-in GATT Inspector:** Inspect services, characteristics, and Battery `%`, then copy a redacted text report (`Address: REDACTED`).
- **Safe by Default:** Blocks live writes for drivers marked `pending`.
- **Sync All & 1-Tap Triggers:** Sync saved supported watches in order from the app (`Sync All`), the `Sync Watches` Quick Settings tile, or the `Sync All Watches` launcher shortcut, with live stage progress (including pairing confirmation prompts on DOM 3).
- **Optional Sync Automation:** Get a notification after a time-zone or daylight-saving change, set per-watch staleness reminders, and add a native Home Screen widget with sync ages and a `Sync All` button. On Android 12+, you can opt in to associate a watch through Android Companion Device Manager and sync when it comes into Bluetooth range.
- **Optional CTS Time Server:** Start the foreground-only `0x1805` GATT server to serve and notify the current time. It stops when the app leaves the foreground and does not run as a background service.
- **Per-watch Time Policy:** Choose a system or IANA timezone and a -60 to +60 minute adjustment. View CTS drift and its estimated daily rate.
- **CTS Reference Time:** Optionally expose Bluetooth CTS `0x2A14` from the local time server.

Automation is local to the phone. Periodic staleness checks run via the Home Screen widget (~6h), plus time-change and app-open checks. Companion presence sync is opt-in and uses the Android system association flow. The app still has no `INTERNET` permission, cloud calls, WorkManager, or polling service.

## Quick Start

**Android App (`Watch TimeSync`):** Download the latest APK from [GitHub Releases](https://github.com/lilbordyyy/Watch-Time-Sync/releases) (or `watch-timesync-debug-apk` from GitHub Actions runs). Note: published CI APKs are currently **debug builds** (no release signing keystore is configured in GitHub Secrets yet).

**Supported Watches:**

| Watch / Protocol | Driver ID | Confidence | Notes |
| --- | --- | --- | --- |
| **Kospet Tank T2** | `kospet_tank_t2` | `verified` | 8-byte `0xA3` command over `0x55FF`/`0x33F1` (notify `0x33F2`) |
| **Swiss Military DOM 3** (SM Fit Pro / SMA BLE v3) | `sm_fit_dom3` | `verified` | `IDENTITY`/`SESSION` handshake + CRC-16/ARC `TIME_ZONE` & `TIME` over NUS |
| **Standard BLE CTS (`0x1805`)** | `cts` | `public spec` | 10-byte Bluetooth SIG Current Time Service (`0x2A2B`) |

See `docs/protocols/` for clean-room protocol tables.

## Guides

<a id="faq"></a>
<details>
<summary><strong>FAQ</strong></summary>

**What does Watch TimeSync do?**
It sets the time on supported Bluetooth smartwatches directly from your Android phone without installing the watch brand's companion app.

**Does it track my health data or connect to the internet?**
No. The app has zero `INTERNET` permission (verified automatically on every build) and only syncs the clock.

**Can a watch read time from the phone?**
Yes. Expand the CTS Time Server card and start it while the app is open. Advertising is optional; the GATT server can run without it.

**Why does Android ask me to allow installing unknown apps?**
Because you download the APK directly from GitHub Releases instead of Google Play. Android always asks for confirmation before installing APKs outside the Play Store.

**Will it work with any smartwatch?**
It works with standard Bluetooth Current Time Service (`0x1805`) watches, plus tested Kospet Tank T2 and SM Fit DOM 3 watches. Unsupported models marked `pending` are blocked from accidental writes.

**How do I remove it?**
Uninstall `Watch TimeSync` like any normal Android app. It leaves no cloud account or background service behind.

</details>

<details>
<summary><strong>Python CLI PoC</strong></summary>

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
# (resolves ATT handles from in-log discovery and optional --gatt-json)
uv run watch-timesync parse-snoop ../captures/btsnoop_hci.log --writes-only --gatt-json ../captures/gatt.json

# Find ranked candidate time-sync packets and export sanitized JSON / Markdown protocol drafts
uv run watch-timesync analyze-snoop ../captures/btsnoop_hci.log --gatt-json ../captures/gatt.json --markdown-draft ../captures/protocol-draft.md

# Dry-run payload encoding (no Bluetooth hardware needed)
uv run watch-timesync sync --driver cts --address 00:00:00:00:00:00 --dry-run
uv run watch-timesync sync --driver kospet_tank_t2 --address 00:00:00:00:00:00 --dry-run
uv run watch-timesync sync --driver sm_fit_dom3 --address 00:00:00:00:00:00 --dry-run

# Select a timezone, add a watch-specific offset, or use a fixed ISO-8601 time (dry-run)
uv run watch-timesync sync --driver cts --address 00:00:00:00:00:00 --tz Europe/Paris --offset-seconds 30 --dry-run
uv run watch-timesync sync --driver cts --address 00:00:00:00:00:00 --tz +05:30 --at 2026-05-13T08:30:45Z --dry-run

# Read a standard CTS watch clock without writing
uv run watch-timesync drift --address XX:XX:XX:XX:XX:XX --tz +06:00
```

`sync` also accepts `--no-align-second` to disable the integer-second wait for Kospet Tank T2 and DOM 3. `--tz` accepts an IANA timezone or a fixed UTC offset; without it, the system timezone is used. On Windows, IANA zones require available timezone data (`tzdata`). The `drift` command only reads CTS `0x2A2B`.

The Android app stores a timezone and `-60m..+60m` (or seconds) offset per watch, shows recent CTS drift and an estimated seconds-per-day rate, and can optionally serve CTS Reference Time Information (`0x2A14`).

</details>

<details>
<summary><strong>Tests & CI Checks</strong></summary>

```bash
cd poc-python
uv run ruff check .
uv run pytest
```

Android unit tests, manifest `INTERNET` checks, and APK builds run automatically in `.github/workflows/ci.yml`.

</details>

---

<div align="center">

**Built by [lilbordyyy](https://github.com/lilbordyyy)** · [Contributing](CONTRIBUTING.md) · [MIT License](LICENSE) · [Support via Finance HQ](https://lilbordyyy.github.io/Finance-HQ/)

<sub>Built and tested with help from Google Antigravity.</sub>

</div>
