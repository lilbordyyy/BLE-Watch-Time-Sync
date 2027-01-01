<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/hero-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/hero-light.svg">
  <img src="docs/hero-dark.svg" width="880" alt="Watch-Time-Sync supported protocols and offline CLI preview">
</picture>

<p>
  <a href="https://github.com/lilbordyyy/Watch-Time-Sync/releases"><img src="https://img.shields.io/github/v/release/lilbordyyy/Watch-Time-Sync?style=flat&amp;label=Release&amp;labelColor=0D1117&amp;color=F5C451" alt="Latest release"></a>
  <a href="https://github.com/lilbordyyy/Watch-Time-Sync/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/lilbordyyy/Watch-Time-Sync/ci.yml?branch=main&amp;style=flat&amp;label=CI&amp;labelColor=0D1117&amp;color=30D158" alt="CI status"></a>
  <a href="https://github.com/lilbordyyy/Watch-Time-Sync/security/code-scanning"><img src="https://github.com/lilbordyyy/Watch-Time-Sync/actions/workflows/github-code-scanning/codeql/badge.svg" alt="CodeQL status"></a>
  <a href="https://github.com/lilbordyyy/Watch-Time-Sync/releases"><img src="https://img.shields.io/github/downloads/lilbordyyy/Watch-Time-Sync/total?style=flat&amp;label=Downloads&amp;labelColor=0D1117&amp;color=409CFF" alt="Downloads"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-FF453A?style=flat&amp;labelColor=0D1117" alt="License: MIT"></a>
</p>

<p><a href="#quick-start">Quick Start</a> · <a href="#highlights">Highlights</a> · <a href="#faq">FAQ</a> · <a href="https://github.com/lilbordyyy/Watch-Time-Sync/releases">Releases</a></p>

</div>

Sync the clock on your Bluetooth smartwatch straight from your Android phone. No cloud accounts, no vendor apps, and zero internet access.

## Highlights

Think of this app like a quiet tap-to-set clock over Bluetooth: it connects, fixes your watch time, and gets out of the way.

| Watch / Protocol | Driver ID | Status | Notes |
| :--- | :--- | :--- | :--- |
| **Kospet Tank T2** | `kospet_tank_t2` | ![Verified](https://img.shields.io/badge/Verified-30D158?style=flat&labelColor=0D1117) | 8-byte `0xA3` command over `0x55FF`/`0x33F1` (notify `0x33F2`) |
| **Swiss Military DOM 3** (SM Fit Pro / SMA BLE v3) | `sm_fit_dom3` | ![Verified](https://img.shields.io/badge/Verified-30D158?style=flat&labelColor=0D1117) | `IDENTITY`/`SESSION` handshake + CRC-16/ARC `TIME_ZONE` & `TIME` over NUS |
| **Standard BLE CTS (`0x1805`)** | `cts` | ![Public spec](https://img.shields.io/badge/Public%20spec-409CFF?style=flat&labelColor=0D1117) | 10-byte Bluetooth SIG Current Time Service (`0x2A2B`) |

- **Offline Only:** CI checks both source and merged Android manifests for `android.permission.INTERNET`.
- **Safe by Default:** Blocks live writes for drivers marked `pending`.
- **GATT Inspector:** View services, characteristics, and Battery `%`, then copy a redacted report (`Address: REDACTED`).
- **Sync All & 1-Tap Triggers:** Sync saved watches from the app, Quick Settings tile, launcher shortcut, or Home Screen widget.
- **Optional Automation:** Time-zone/DST notifications, per-watch staleness reminders (~6h widget checks), and opt-in Android 12+ Companion Device Manager presence sync.
- **Optional CTS Time Server:** Foreground-only `0x1805` GATT server with optional `0x2A14` reference time. Stops when leaving the foreground.
- **Per-Watch Policy & Drift Tracking:** Set a per-watch timezone and fixed offset, and track CTS pre-sync clock drift across syncs.

See [docs/protocols/](docs/protocols/) for clean-room protocol tables.

## Quick Start

1. Open [GitHub Releases](https://github.com/lilbordyyy/Watch-Time-Sync/releases) and download the latest `.apk` (or `watch-timesync-debug-apk` from GitHub Actions runs).
2. Tap the file on your phone and confirm installing outside the Play Store.
3. Open the app, pick your watch, and tap **Sync** (then add the **Quick Settings tile** or **Home Screen widget** for 1-tap syncs).

> [!NOTE]
> Published CI APKs are currently **debug builds** (no release signing keystore is configured yet).

## Guides

<a id="faq"></a>
<details>
<summary><strong>FAQ</strong></summary>

**What does Watch TimeSync do?**<br>
It sets the time on supported Bluetooth smartwatches directly from your Android phone without installing the watch brand's companion app.

---

**Does it track my health data or connect to the internet?**<br>
**No.** The app has zero `INTERNET` permission (verified automatically on every build) and only syncs the clock.

---

**Can a watch read time from the phone?**<br>
**Yes.** Expand the CTS Time Server card and start it while the app is open. Advertising is optional; the GATT server can run without it.

---

**Why does Android ask me to allow installing unknown apps?**<br>
Because you download the APK directly from GitHub Releases instead of Google Play. Android always asks for confirmation before installing APKs outside the Play Store.

---

**Will it work with any smartwatch?**<br>
**No.** It works with supported protocols only:
- Works with standard Bluetooth Current Time Service (`0x1805`) watches.
- Tested with **Kospet Tank T2** and **SM Fit DOM 3** watches.
- Unsupported models marked `pending` are blocked from accidental writes.

---

**How do I remove it?**<br>
Uninstall `Watch TimeSync` like any normal Android app. It leaves no cloud account or background service behind.

</details>

<details>
<summary><strong>Python CLI PoC</strong></summary>

Requires Python 3.12+ and [uv](https://docs.astral.sh/uv/).

```powershell
cd poc-python
uv sync --dev
```

```bash
uv run watch-timesync scan --timeout 8
uv run watch-timesync inspect --address XX:XX:XX:XX:XX:XX --json-out ../captures/gatt.json
uv run watch-timesync parse-snoop ../captures/btsnoop_hci.log --writes-only --gatt-json ../captures/gatt.json
uv run watch-timesync analyze-snoop ../captures/btsnoop_hci.log --gatt-json ../captures/gatt.json --markdown-draft ../captures/protocol-draft.md
uv run watch-timesync sync --driver cts --address 00:00:00:00:00:00 --dry-run
uv run watch-timesync sync --driver kospet_tank_t2 --address 00:00:00:00:00:00 --dry-run
uv run watch-timesync sync --driver sm_fit_dom3 --address 00:00:00:00:00:00 --dry-run
uv run watch-timesync drift --address XX:XX:XX:XX:XX:XX --tz +06:00
```

`sync` supports `--no-align-second`, `--tz`, `--offset-seconds`, and `--at`. On Windows, IANA zones need `tzdata`.

</details>

<details>
<summary><strong>Tests &amp; CI Checks</strong></summary>

```bash
cd poc-python
uv run ruff check .
uv run pytest
```

Android unit tests, manifest `INTERNET` checks, and APK builds run automatically in `.github/workflows/ci.yml`.

</details>

## Contributing

We welcome **substantive contributions only** (new watch drivers, real bug fixes, or features — no drive-by micro-edits or minor test PRs). See [CONTRIBUTING.md](CONTRIBUTING.md) and browse [open `help wanted` issues](https://github.com/lilbordyyy/Watch-Time-Sync/issues?q=is%3Aopen+label%3A%22help+wanted%22):

- **Add support for a new BLE smartwatch driver** ([#19](https://github.com/lilbordyyy/Watch-Time-Sync/issues/19)) — `help wanted`
- **Declarative JSON watch profiles for app and CLI** ([#63](https://github.com/lilbordyyy/Watch-Time-Sync/issues/63)) — `help wanted`
- **Verified hardware notes** — test against real watches and document working CTS/BLE behavior

---

<div align="center">

**Built by [lilbordyyy](https://github.com/lilbordyyy)** · [Contributing](CONTRIBUTING.md) · [MIT License](LICENSE) · [Support via Finance HQ](https://lilbordyyy.github.io/Finance-HQ/)

<sub>Built and tested with help from Google Antigravity.</sub>

</div>
