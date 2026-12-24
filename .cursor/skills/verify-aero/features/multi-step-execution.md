# Multi-step execution

Multi-step execution lets a user speak or type a compound request containing two or more actions and watch AERO autonomously observe, act, wait for the UI to settle, and repeat until the full goal finishes.

## Sub-features

- `compound-test-lab` runs two sequential actions inside Test Lab from a single command (for example, toggle Dark Theme and tap Open Maps).
- `cross-app-chain` opens a system app (for example, Android Settings), navigates to a sub-screen, and reports completion.
- `step-timeline` records each executed step with route, latency, and outcome in the live step history.
- `stuck-guard` stops gracefully if the screen stops changing or max steps are reached.

## How to get to it (user POV)

- Type a multi-step command in the AERO command bar and tap Run.
- Speak a multi-step command into the floating Voice Orb.

## Driving it with aero-ctl

Preconditions:

- `aero-ctl.sh doctor --network` exited `0`.
- AERO is in `Act` mode with a valid OpenCode Go key.

- **Enter Test Lab.** Run `.cursor/skills/verify-aero/scripts/aero-ctl.sh tap-text "Test Lab"` and `wait-text "Dark Theme" 10`. Capture baseline with `evidence <run-id> multistep-before`.
- **Submit compound command.** Trigger a two-step command from the command bar or floating dock (`"Turn off Dark Theme and then tap Open Maps"`).
- **Observe autonomous loop.** Wait for both steps to complete via `wait-text "Opened Maps" 30`. Confirm `ui.xml` shows both `Dark Theme` unchecked (light theme active) AND `Opened Maps — tap verified (#1)` (not just step 1!).
- **Capture proof.** Run `.cursor/skills/verify-aero/scripts/aero-ctl.sh evidence <run-id> multistep-after`. Inspect `logcat.txt` and `screen.png` to confirm at least 2 distinct actions ran and the loop terminated with a completion state.

## Gotchas

- Single-shot execution is a failure: if only step 1 runs and AERO stops without completing step 2, mark NOT VERIFIED.
- Allow 10 to 30 seconds for live cloud planning across 2 to 3 steps.
- `FixtureActivity.isForeground` must permit taps on Test Lab while keeping `MainActivity` protected against unintended self-clicks.
- Never run `uiautomator dump` (`aero-ctl.sh dump-ui`, `tap-text`, `wait-text`, or `evidence`) mid-loop while AERO is actively executing steps, because Android's `UiAutomation` temporarily disconnects running `AccessibilityService` instances; use `adb exec-out screencap -p` for mid-run captures and run `uiautomator` only after the loop finishes.
