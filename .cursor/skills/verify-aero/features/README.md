# AERO verification map

This directory is the maintained source for verifying the user-facing behavior of AERO (`com.skydive.mobile`). Read this index before driving the app, then follow the matching feature recipe.

## Baseline preconditions

- Booted Android 16 KVM emulator (`bone-api36`, `emulator-5554`) or USB Android device visible in `adb devices`.
- `local.properties` contains a valid `opencode.go.apiKey` for live cloud brain and voice STT verification.
- `.cursor/skills/verify-aero/scripts/aero-ctl.sh launch --build` completes with `READY`.
- `.cursor/skills/verify-aero/scripts/aero-ctl.sh doctor --network` exits `0` with `accessibility_enabled=true`, `record_audio_granted=true`, and `opencode_go_http=200`.

## Driving conventions

- Start each recipe from the baseline state unless its preconditions state otherwise.
- Prefer `tap-text`, `tap-desc`, and `wait-text` over raw coordinates.
- Capture `evidence <run-id> <step>` before and after critical actions so every proof has a screenshot, `ui.xml` dump, and `logcat.txt`.
- Never delete `verification-artifacts/` during cleanup.
- Report any unreachable path with the attempted command and the unmet precondition. Do not claim a skipped path passed.

## Feature entry contract

Each feature file starts with an H1 title and one summary paragraph, followed by exactly four H2 sections in order.

1. `Sub-features`
2. `How to get to it (user POV)`
3. `Driving it with aero-ctl`
4. `Gotchas`

## Features

- [Setup and health](./setup-and-health.md) verifies app launch, permissions status, model selection, and live OpenCode Go connection test.
- [Multi-step execution](./multi-step-execution.md) verifies chained multi-command execution loops in Test Lab and across Android apps.
- [Voice and STT](./voice-stt.md) verifies Cloud Voice AI (OpenCode Go audio transcription) and device speech fallback.
- [Overlay and safety](./overlay-and-safety.md) verifies the floating edge handle, active orb HUD, Dry-Run preview, Guide highlight, Hard Stop, and `FLAG_SECURE` banking auto-pause.
