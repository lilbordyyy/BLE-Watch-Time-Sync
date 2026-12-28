# AGENTS.md

Instructions for Google Antigravity, GitHub Copilot, and other automated coding agents working in this repo.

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

## Day Shift Mode
- **Scope:** This repository only; never read, search, or edit external vaults (`Antigravity-Brain`, `Personal`, `Study`) or unrelated repositories.
- **No Copilot Delegation (`no copilot`):** Execute all auditing, coding, debugging, and testing directly inside Antigravity. Never invoke `copilot.cmd` or assign `@copilot`.
- **Scout Mode (`/day-scout`):** Read-only audit plus prior-art check (`gh search repos` and `search_web`). Open at most 3 issues per repo using the Issue Polish Standard (capitalized prefix, max 2 labels: `<type>` + `proposal`, short `**Problem:**` / `**Goal:**` / `**Done when:**` / `**Scope/Constraints:**` body). Zero code edits and zero PRs.
- **Builder Mode (`/day-build`):** Execute up to 3 open `day-shift` issues in sequence per run. Use 1 short-lived branch and 1 Draft PR (`Closes #N`) per issue, run all local tests, linters, and Privacy Gate checks, allow at most 2 fix retries per issue, include exact `**Verification:**` output in the PR body, and never merge or push directly to `main`.
