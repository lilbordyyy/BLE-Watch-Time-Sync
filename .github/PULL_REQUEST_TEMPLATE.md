## Summary
Briefly describe what this PR changes and why.

Closes #

## Checklist
- [ ] Clean-room code only (no copied third-party or decompiled code)
- [ ] No `android.permission.INTERNET` added to source or merged manifests
- [ ] No real MAC addresses, raw captures, emails, or local paths committed
- [ ] `cd poc-python && uv run ruff check . && uv run pytest` passes
- [ ] `cd android && gradle testDebugUnitTest assembleDebug --no-daemon` passes
