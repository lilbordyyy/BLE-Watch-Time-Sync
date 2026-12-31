# Master Plan

## Visibility

This repository is **public** as of `v1.0.0` (verified on hardware and passed the privacy gate). Ongoing maintenance tracks `v1.1.1+`.

## Rules

- Never guess proprietary BLE bytes. Every field and checksum must come from a verified capture.
- Test every payload encoder offline with fixed timestamps and edge cases before sending it to a watch.
- Never commit raw BLE captures, HCI snoop logs, personal MAC addresses, real emails, or local paths.
- Keep `v1.0.0` strictly limited to offline time sync (no health, notifications, watch faces, or `INTERNET` permission).
- One PR per milestone. Keep CI green from M1 onward. Build Android APKs via GitHub Actions.

## Milestones

| Milestone | Scope | Exit Criteria |
| --- | --- | --- |
| M1 | Repo scaffold, Python PoC CLI, `WatchDriver` ABC, Standard BLE CTS driver, protocol templates, unit tests, CI | `ruff`, `pytest`, `--dry-run` smoke test, and GitHub Actions CI pass |
| M2 | BLE GATT inspection and packet capture for Kospet Tank T2 and Swiss Military DOM 3 | Both protocol docs filled with verified UUIDs, byte layouts, checksums, and reference captures |
| M3 | Proprietary Python watch drivers (`kospet_tank_t2`, `sm_fit_dom3`) | Offline encoder tests match reference captures; real watch clock sync verified |
| M4 | Android app specification | Permissions (no `INTERNET`), BLE flow, foreground/one-shot UX, and build workflow documented |
| M5 | Offline Android app + GitHub Actions APK build | CI builds installable APK; tested against both watches |
| M6 | Public release preparation | Privacy gate clean, README verified, `v1.0.0` tagged and published |

## Status

`v1.0.0` completed and published on `21-12-2026`. Current release is `v1.1.1` (`30-12-2026`).
