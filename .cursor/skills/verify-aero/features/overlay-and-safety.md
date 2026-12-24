# Overlay and safety

Overlay and safety lets a user control AERO from any screen via the floating edge handle and active HUD while enforcing Dry-Run zero-mutation previews, Guide Mode highlights, irreversible-action confirmation, Hard Stop, and `FLAG_SECURE` banking auto-pause.

## Sub-features

- `idle-handle` floats unobtrusively on the right edge without blocking screen taps.
- `dry-run-preview` renders a dashed target highlight and performs zero clicks on the underlying app.
- `confirm-gate` pauses before irreversible financial actions (`Send $25 to Alex`) and asks for explicit confirmation.
- `hard-stop` cancels active loops immediately via the red Stop button or Volume Down.
- `secure-pause` auto-pauses when `VaultBank Secure Mode` enables `FLAG_SECURE`.

## How to get to it (user POV)

- Tap the floating right-edge handle while using any app.
- Switch mode between `Act`, `Guide`, and `Dry-Run` in AERO.
- Press Volume Down or tap `Stop` during any active step.

## Driving it with aero-ctl

Preconditions:

- `SkydiveAccessibilityService` enabled (`aero-ctl.sh doctor` shows `accessibility_enabled=true`).

- **Verify non-blackout overlay.** With overlay active on Android 16, run `.cursor/skills/verify-aero/scripts/aero-ctl.sh evidence <run-id> overlay-visible`. Verify `screen.png` is NOT black (regression guard for Android 16 `FLAG_SECURE` overlay bug).
- **Verify Dry-Run zero-mutation.** Select `Dry-Run`, run a tap command, capture `evidence <run-id> dry-run-preview`, and confirm the target button's tap count remained `0`.
- **Verify Confirmation Gate.** In `Act` mode inside Test Lab, submit `"Send $25 to Alex"`. Confirm AERO enters `AwaitingConfirm` and does NOT tap the button until approved. Capture `evidence <run-id> confirm-gate`.
- **Verify Hard Stop.** Tap `Stop` or send `aero-ctl.sh key vol_down`. Confirm overlay collapses/stops cleanly.

## Gotchas

- Never place `FLAG_SECURE` on full-screen `TYPE_ACCESSIBILITY_OVERLAY` windows on Android 16; SurfaceFlinger will black out all screenshots and `MediaProjection` frames.
- `MainActivity` suppresses the floating confirmation card when `MainActivity` itself is in the foreground to avoid duplicate dialogs.
