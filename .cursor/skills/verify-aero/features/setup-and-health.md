# Setup and health

Setup and health lets a user confirm AERO permissions, choose a cloud vision model, verify their OpenCode Go API key live, and launch the Test Lab from the main screen.

## Sub-features

- `launch-ready` opens AERO with green permission indicators and clean shadcn/CRED layout.
- `model-switch` switches the active OpenCode Go brain model and persists selection.
- `live-ping` verifies real OpenCode Go API connectivity and displays measured latency.
- `open-test-lab` navigates into `AERO Test Lab`.

## How to get to it (user POV)

- Tap the AERO app icon in the Android app drawer.
- Open the Model & Key sheet or Setup drawer from the AERO main screen.
- Tap `Test Lab` from the main screen.

## Driving it with aero-ctl

Preconditions:

- `aero-ctl.sh launch --build` succeeded.
- `aero-ctl.sh doctor --network` exited `0`.

- **Capture main screen.** Run `.cursor/skills/verify-aero/scripts/aero-ctl.sh evidence <run-id> main-ready`. The screenshot and `ui.xml` show `AERO`, active permission state, and zero overlapping text under the status bar.
- **Open settings or models.** Tap the Models/Settings trigger. Run `.cursor/skills/verify-aero/scripts/aero-ctl.sh tap-text "Settings"` (or `"Models"`). The model list (`GPT-6 Luna`, `DeepSeek V4.1 Flash`, `Qwen 3.8 Flash`, `MiMo V2.6 Flash`) is visible.
- **Verify live API ping.** Choose `Test Connection`. Run `.cursor/skills/verify-aero/scripts/aero-ctl.sh tap-text "Test"` and `wait-text "ms" 15`. The UI shows a real round-trip latency in milliseconds and `logcat.txt` has zero exceptions.
- **Open Test Lab.** Return to Home and tap `Test Lab`. Run `.cursor/skills/verify-aero/scripts/aero-ctl.sh tap-text "Test Lab"` and `wait-text "VaultBank" 10`. `FixtureActivity` opens cleanly.
- **Proof.** Run `.cursor/skills/verify-aero/scripts/aero-ctl.sh evidence <run-id> setup-verified`.

## Gotchas

- Android 16 draws edge-to-edge under the status bar; verify top header padding visually in `screen.png`.
- On sideloaded phones, Accessibility requires "Allow restricted settings" once; `aero-ctl.sh launch` grants it via `adb` on emulator/USB dev targets.
