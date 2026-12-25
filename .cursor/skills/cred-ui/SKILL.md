---
name: cred-ui
description: Design and implement authentic CRED NeoPOP dark-luxury UIs, 3D beveled geometry, perspective-bending shimmers, spring transitions, and dual-edge haptics for Android Jetpack Compose, Android Canvas overlays, and web. Use whenever building or upgrading an app to CRED UI/UX quality.
---

# CRED UI (NeoPOP Design, Motion & Craft System)

Enforce authentic CRED visual craft grounded in `CRED-CLUB/neopop-android`, `CRED-CLUB/neopop-web`, `CRED-CLUB/neopop-flutter`, `CRED-CLUB/neopop-ios`, and live `cred.club`. Never build a generic Material dark mode with rounded cards and flat offset shadows.

## Non-Negotiable Laws

1. **Razor-sharp `0dp` architecture.** Default every button, card, input, tag, checkbox, toggle, and bottom-sheet rim to `0.dp` corners. Reserve curves strictly for inherently circular objects (radio buttons, scoremeter arcs, circular dials, Dynamic Island capsule, and `4.dp` inset toasts).
2. **True 45-degree mitered 3D polygons, never offset boxes.** Draw elevated buttons and cards with 5 explicit polygon planes (`main`, `right`, `bottom`, plus recessed `top` and `left` cavities revealed on press) using `3.dp` standard depth (`8.dp` on tilted hero CTAs). Never use `Modifier.shadow`, radial blur, or flat shifted rectangles.
3. **HSL auto-shading with the `0.30` lightness flip.** Compute 3D bevel shades from `centerSurfaceColor` in HSL:
   - `L >= 0.30` (light or saturated faces): `right = L - 0.10`, `bottom = L - 0.20`.
   - `L < 0.30` (dark `#0D0D0D` faces): `right = L + 0.20`, `bottom = L + 0.10` (rim-lit obsidian bevels).
   - Always keep `Luminance(top/left specular) > Luminance(right) > Luminance(bottom)`.
4. **Real 4-tier editorial typography, never system Roboto.** Bundle static `.ttf` fonts in `res/font/` (`Playfair Display` for editorial serif headlines, `Plus Jakarta Sans` for geometric UI sans, `Overpass Mono` with `tnum` for tabular numbers and telemetry). Pair large lowercase serif statements (`32–44sp`, tight `1.0–1.2x` leading) directly against wide-tracked ALL-CAPS architectural eyebrows (`8–12sp`, `+1.5` to `+2.5sp` tracking).
5. **70 / 20 / 10 obsidian discipline.** Keep 70% of each viewport stepped obsidian (`#0D0D0D` canvas, `#121212` / `#161616` cards, `1.dp` `rgba(255,255,255,0.10–0.20)` hairlines), 20% monochrome white stepped via `FontOpacity` (`0.90 / 0.70 / 0.50 / 0.30` to prevent OLED halation), and at most 10% single high-voltage accent (`#FFEB34`, `#E5FE40`, `#6A35FF`, `#3BFFAD`, or `#8DD04A`).
6. **One sacred artifact per viewport.** Frame one centerpiece per screen (one floating tilted CTA, one metallic card, or one living voice orb) with 45–60% dark breathing room. Move setup checklists, mode toggles, API keys, and diagnostic telemetry into contextual NeoPOP bottom sheets.
7. **Physical motion and dual-edge haptics.** Plunge flat buttons `(+3dp, +3dp)` in `50ms` (`100ms` on tilted CTAs) with spring rebound (`dampingRatio = 0.68f, stiffness = 950f`), sweep twin-stripe `45°` metallic shimmer (`#7EFFF8E5`, `1500ms` + `2000ms` delay) on at most one hero surface per screen, and fire haptics on both press down and release (`CredHaptics`).
8. **Spring-morphed overlays and sheets.** Bottom sheets use a `4.dp` 45-degree chamfered top bevel rim, a floating `60dp x 2dp` rectangular drag notch `18dp` above the sheet, `#0D0D0D` 90% scrim, and heavy spring `{ dampingRatio = 0.93f, stiffness = 180f }`. Dynamic Island overlays morph smoothly via `SpringAnimation` (`0.72 / 380` expand, `0.86 / 520` collapse).

## Workflow When Building or Upgrading a Screen

1. **Read the matching reference before writing code:**
   - Colors, surface ladder, 8pt grid, and Android font bundling -> [references/tokens-and-typography.md](./references/tokens-and-typography.md)
   - Exact `DrawScope` / `Path` polygon code for `NeoPopButton`, `NeoPopTiltedButton`, `NeoPopCard`, `NeoPopToggle`, `NeoPopBottomSheet`, `NeoPopTag`, `NeoPopInputField` -> [references/neopop-geometry-components.md](./references/neopop-geometry-components.md)
   - Shimmer shaders, levitation, staggered entrances, Dynamic Island spring morph, and API 28–36 `CredHaptics` -> [references/motion-shimmer-haptics.md](./references/motion-shimmer-haptics.md)
   - Screen composition, copy tone, and the 10-point anti-pattern checklist -> [references/ux-composition-and-antipatterns.md](./references/ux-composition-and-antipatterns.md)
2. **Audit before shipping.** Run the structural anti-pattern checker against your UI directory and resolve every error before building:
   ```bash
   .cursor/skills/cred-ui/scripts/audit-cred-ui.sh app/src/main/java/com/skydive/mobile/ui
   ```
3. **Verify visually on the real rendered target.** Capture screenshots on device/emulator (or `html_preview` for web) and inspect them directly for `0dp` crispness, 45-degree bevel seams, serif/sans contrast, and breathing room. Never judge a CRED UI from code alone.
