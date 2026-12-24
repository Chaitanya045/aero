# Skydive Mobile (Android Sideloaded APK)

Hands-free voice-and-screen Android assistant built around a fast local-first command engine, OpenCode Go vision models, and a zero-clutter `TYPE_ACCESSIBILITY_OVERLAY` experience.

## Architecture

- **Tier 0 Local Fast Path (`core/router/LocalCommandRouter.kt`):** Runs everyday commands (`scroll down`, `a little more`, `go back`, `open Maps`, `tap <label>`, `show me <label>`, `stop`) directly on-device with zero cloud latency and $0 cost.
- **Tier 1 Cloud Planner (`core/cloud/OpenCodeGoClient.kt`):** Escalates complex or multi-step visual tasks to OpenCode Go (`https://opencode.ai/zen/go/v1/chat/completions`) with multimodal JPEG screenshots, pruned `AccessibilityNodeInfo` trees, and OpenAI-style tool calls (`gpt-6-luna`, `glm-5.3-flash`, `deepseek-v4.1-flash`, `gemini-4-argon`).
- **Structural Safety Boundary (`core/router/SafetyGate.kt`):** Blocks self-clicks inside the overlay or settings app, blocks mutations in Guide Mode, pauses automatically on `FLAG_SECURE` banking and password screens, requires plain-English confirmation before irreversible actions, and enforces a Dual Verifier rule so click approvals never authorize text entry.
- **Android System Layer (`system/`):** Android 14–16 compliant `MediaProjection` foreground capture with interior `meanLuma` blackout detection, `AccessibilityService` gesture injection with `onCancelled()` touch takeover and Volume Down kill switch, bundled headless `InputMethodService` for Unicode/emoji typing, ToolCUA Android Intent shortcuts, and Speaker vs. Headphone `VoiceCoordinator`.
- **Consumer Overlay UX (`ui/`):** `TYPE_ACCESSIBILITY_OVERLAY` (no `SYSTEM_ALERT_WINDOW` needed, `FLAG_SECURE` so overlay never pollutes screenshots) collapsing to a tiny right-edge handle when idle, expanding into a breathing Voice Orb, glowing ambient edge aura, hand-drawn Guide Mode ovals, swipe-up Steps drawer, and `FixtureActivity` Test Lab.

## Setup & Build

1. Configure `local.properties` (gitignored):
   ```properties
   sdk.dir=/path/to/Android/Sdk
   opencode.go.apiKey=oc_sk_your_key_here
   ```
   Debug builds pick up `opencode.go.apiKey` automatically; release builds always omit baked keys so users enter their own key in Settings.

2. Compile the APK and run unit tests (JDK 21 / Android SDK 36):
   ```bash
   ./gradlew :app:assembleDebug :app:testDebugUnitTest
   ```

3. Install on a device or emulator:
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

4. Sideloaded Android 13–17 phones require a one-time unlock before toggling Accessibility on: open **Settings > Apps > Skydive Mobile > 3-dot menu > Allow restricted settings**, then enable **Skydive Assistant Control**.
