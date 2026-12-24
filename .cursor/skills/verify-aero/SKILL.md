---
name: verify-aero
description: Drive and verify the AERO Android APK on a real Android emulator or USB device via ADB, uiautomator, screencap, and live OpenCode Go checks. Use when testing AERO UI, multi-step execution, voice STT, or overlay safety end to end.
---

# Verify AERO

Scripted verification skill for the AERO (`com.skydive.mobile`) Android APK. Drives the real installed app over `adb` and `uiautomator` (stable text, content-description, and resource-id handles instead of fragile raw pixel guesses), captures screenshots + XML hierarchy + logcat evidence, and cleans up without deleting proof artifacts.

## Surface

- **Primary surface:** Android APK (`com.skydive.mobile`) running on the KVM Android 16 emulator (`bone-api36`, `emulator-5554`) or a USB-connected Android device.
- **Secondary surfaces:** JUnit 4 JVM unit tests (`./gradlew :app:testDebugUnitTest`) and live OpenCode Go API (`https://opencode.ai/zen/go/v1/chat/completions`).
- **Isolation:** One emulator serial (`$AERO_DEVICE`, default first connected `adb` device) owns one verification run. Do not drive the same serial concurrently from two agents; `aero-ctl.sh` acquires a lock file under `/tmp/aero-verify-<serial>.lock` and refuses to double-drive.

## Launch

Build, install, grant runtime permissions, enable `SkydiveAccessibilityService`, and launch `MainActivity` to a verified ready state:

```bash
.cursor/skills/verify-aero/scripts/aero-ctl.sh launch --build
```

Skip `--build` to reuse the current `app/build/outputs/apk/debug/app-debug.apk`. Pass `--start-emulator` only if no Android device is attached (starts `bone-api36` headless and tracks its PID so `cleanup` only stops what this run started).

Ready means:
1. `com.skydive.mobile/.ui.MainActivity` is the resumed top activity.
2. `com.skydive.mobile/com.skydive.mobile.system.SkydiveAccessibilityService` is listed in `enabled_accessibility_services`.
3. `uiautomator dump` returns visible AERO hierarchy text containing `AERO`.

## Doctor

Run this read-only health check first whenever anything looks off:

```bash
.cursor/skills/verify-aero/scripts/aero-ctl.sh doctor
```

Checks:
- ADB target serial reachable and `sys.boot_completed=1`.
- Installed `com.skydive.mobile` versionCode, versionName, and APK timestamp.
- Accessibility service enabled and bound.
- `RECORD_AUDIO` and `POST_NOTIFICATIONS` granted.
- `opencode.go.apiKey` present in `local.properties` (never prints the key value).
- Live OpenCode Go `/models` HTTP 200 reachability check (with `--network`).

## Drive

Use `aero-ctl.sh` commands against real UI handles (`text`, `content-desc`, or `resource-id`):

```bash
# Dump current UI tree XML to stdout or a file
.cursor/skills/verify-aero/scripts/aero-ctl.sh dump-ui /tmp/ui.xml

# Tap a visible control by exact or substring text / content-desc
.cursor/skills/verify-aero/scripts/aero-ctl.sh tap-text "Test Lab"
.cursor/skills/verify-aero/scripts/aero-ctl.sh tap-desc "Open Maps"

# Focus a text field by hint/text/desc, enter text, and submit
.cursor/skills/verify-aero/scripts/aero-ctl.sh type-text "Turn off dark theme then open maps"

# Scroll vertically or horizontally
.cursor/skills/verify-aero/scripts/aero-ctl.sh scroll down

# Press Android system keys
.cursor/skills/verify-aero/scripts/aero-ctl.sh key home
.cursor/skills/verify-aero/scripts/aero-ctl.sh key back

# Wait until text appears in the UI hierarchy (timeout seconds)
.cursor/skills/verify-aero/scripts/aero-ctl.sh wait-text "Dark Theme: OFF" 15

# Clear and inspect AERO logs
.cursor/skills/verify-aero/scripts/aero-ctl.sh logs 120
```

## Evidence

Capture atomic proof bundles (PNG screenshot + `uiautomator` XML hierarchy + filtered `logcat` + metadata JSON) to `verification-artifacts/<run-id>/<step-name>/`:

```bash
.cursor/skills/verify-aero/scripts/aero-ctl.sh evidence <run-id> <step-name>
```

Proof standards:
- Exercise real user entry points (tapping real buttons, floating edge handle, Test Lab controls, real apps) rather than test-only setters.
- Capture both the action state (before/during) and the observable end state (after).
- Verify observable side effects (UI status text changed, toggle flipped, target app resumed, logcat shows step-by-step OpenCode Go tool calls and completion) alongside screenshots.
- For Dry-Run or Guide mode, verify zero mutating side effects occurred on the underlying controls.
- Proof artifacts live in `verification-artifacts/` (gitignored) and survive `cleanup`.

## Cleanup

Stop the app under test and remove temporary device scratch files without deleting `verification-artifacts/`:

```bash
.cursor/skills/verify-aero/scripts/aero-ctl.sh cleanup
```

Cleanup never runs `killall` or kills emulators started outside this run. If `launch --start-emulator` booted an emulator, cleanup terminates only that recorded PID.

## Helpers

- Executable control script: [scripts/aero-ctl.sh](./scripts/aero-ctl.sh)
- Feature verification map: [features/README.md](./features/README.md)
