# AGENTS.md

Instructions for Google Jules and other automated coding agents working in this repo.

## Commands
- **Python PoC** (run from `poc-python/`):
  - Install dev dependencies: `uv sync --dev`
  - Lint: `uv run ruff check .`
  - Test: `uv run pytest`
- **Android app** (run from `android/`):
  - Test and build debug APK: `gradle testDebugUnitTest assembleDebug --no-daemon`

## Repo Structure
- `android/` — Kotlin/Gradle Android app
- `poc-python/` — Python BLE proof of concept and unit tests
- `docs/` — App spec and plan (`ANDROID_SPEC.md`, `PLAN.md`)
- `docs/protocols/` — BLE watch protocol tables (`kospet-tank-t2.md`, `swiss-military-dom3.md`)

## Guardrails
- **Never add `android.permission.INTERNET`** anywhere (CI fails if it appears in source or merged manifests).
- Keep the app 100% offline with no telemetry or cloud calls.
- Write READMEs and docs in short, plain sentences with no marketing buzzwords.
- Never commit personal names, local machine paths, secrets, or private BLE captures.

## Testing & PR Rules
- Keep each PR focused on one task.
- Add or update unit tests for every protocol or Android app change.
- Ensure both `poc-python` (`ruff` + `pytest`) and `android` (`testDebugUnitTest assembleDebug`) pass before finishing.
