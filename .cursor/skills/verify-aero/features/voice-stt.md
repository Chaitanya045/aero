# Voice and STT

Voice and STT lets a user speak natural multi-clause commands into AERO using Cloud Voice AI (OpenCode Go audio transcription via `AudioRecord` + energy VAD) with an offline Android speech fallback.

## Sub-features

- `cloud-audio-stt` records 16kHz PCM audio, encodes WAV, and transcribes cleanly via OpenCode Go without cutting off mid-sentence.
- `vad-and-manual-stop` shows live voice level feedback and lets the user stop talking automatically after silence or tap the orb to send immediately.
- `device-fallback` falls back cleanly to Android speech recognition when offline or selected in Settings.
- `stt-error-recovery` handles silence or network failure without crashing or stranding the orb in Listening state.

## How to get to it (user POV)

- Tap the floating right-edge Idle Handle from any app.
- Tap the Voice Orb / Speak button inside AERO.

## Driving it with aero-ctl

Preconditions:

- `RECORD_AUDIO` permission granted (`aero-ctl.sh doctor` shows `record_audio_granted=true`).
- OpenCode Go key configured and reachable.

- **Activate listening.** Tap the Voice / Speak trigger or floating edge handle. Run `.cursor/skills/verify-aero/scripts/aero-ctl.sh tap-text "Speak"` and `evidence <run-id> voice-listening`.
- **Verify active HUD.** Confirm `screen.png` displays the listening aura, live mic state, and Stop control.
- **Stop cleanly.** Tap `Stop` (`aero-ctl.sh tap-text "Stop"`). Confirm overlay returns cleanly to Idle or stopped state with zero orphan AudioRecord locks in `logcat.txt`.
- **Verify STT engine unit + live audio proof.** Run `./gradlew :app:testDebugUnitTest --tests "*Voice*" --tests "*OpenCodeGo*" --no-daemon` and live WAV transcription check against OpenCode Go.

## Gotchas

- Headless emulators do not have a live human microphone; verify the live audio-to-transcript OpenCode Go HTTP pipeline using a real spoken WAV fixture in addition to verifying UI mic capture lifecycle on the emulator.
- On speakerphone, half-duplex guard must mute mic recording while TTS speaks to prevent self-echo loops.
