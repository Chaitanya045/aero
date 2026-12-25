# CRED Mobile UX Composition & Anti-Patterns Audit

Grounded in visual audits of `cred.club`, `cred.club/garage`, `cred.club/cred-pay`, `cred.club/money`, and `playground.cred.club`.

## 1. Screen Composition Laws

1. **One Sacred Artifact per Viewport.** Every screen centers on ONE physical-digital focal object (a single hero orb, a metallic card, a floating tilted CTA, or a bold editorial statement). Never stack 4–6 competing cards on the home screen.
2. **45–60% Dark Negative Space.** Generous stepped-obsidian `#0D0D0D` space is what signals calm luxury. If a screen feels busy, delete cards or move them into a contextual bottom sheet.
3. **Progressive Disclosure via NeoPOP Sheets.** Keep permissions, API keys, model pickers, execution modes, logs, and developer test labs off the home screen inside sharp-edged, 45-degree chamfered bottom sheets.
4. **Macro-to-Micro Editorial Copy Rhythm.** Pair a wide-tracked ALL-CAPS architectural eyebrow (`HANDS-FREE · HEY JARVIS`, `10.sp`, `+2.sp` tracking, `0.50` alpha) directly over a calm lowercase high-contrast serif headline (`say it once. done end to end.`, `34.sp`, `Playfair Display`), followed by crisp concise action verbs (`Speak Now ->`, `Confirm`, `Manage`). Avoid sterile enterprise labels (`Submit Transaction`, `System Readiness Diagnostics`).
5. **Physical Metaphors Over Flat Icons.** Give interactive centerpieces directional metallic gradients, specular `0.10–0.30` top-left rim highlights, and twin-stripe diagonal shimmer so they feel machined rather than pasted.

## 2. Ten Ways Generic Dark Apps Fail the CRED Bar

| # | Amateur Anti-Pattern | Exact Structural CRED Fix |
|---|---|---|
| 1 | Flat shifted rectangle (`drawRect(Offset(d, d))`) or CSS `box-shadow: 4px 4px 0` | Render 5 explicit polygon planes with 45-degree mitered seams and distinct right (`L-0.10`) vs bottom (`L-0.20`) lighting. |
| 2 | Plain Android system `FontFamily.SansSerif` / Roboto everywhere | Bundle `Playfair Display` + `Plus Jakarta Sans` + `Overpass Mono` `.ttf` in `res/font/` and enforce the 4-tier hierarchy. |
| 3 | Bubbly `12–24.dp` rounded Material cards and pill switches everywhere | Default to razor-sharp `0.dp` corners on buttons, cards, inputs, tags, and `40x22.dp` rectangular toggles with `8.dp` inner square pip. |
| 4 | Multi-color neon rainbow accents across one screen | Enforce 70/20/10: obsidian neutrals + monochrome white (`0.9/0.7/0.5/0.3` alpha) + at most ONE accent per viewport. |
| 5 | Pure `#000000` body cards with 100% `#FFFFFF` body text or muddy `#242424` gray | Step obsidian `#0D0D0D -> #121212 -> #161616` separated by `1.dp` `0x1AFFFFFF` / `#3D3D3D` hairlines and `0.90/0.70/0.50/0.30` ink opacity. |
| 6 | Instant static view swaps and dead zero-motion buttons | Animate `50ms` 3D plunge + spring rebound (`0.68 / 950`), `CredEaseOut` staggered entrances (`50ms` step), and spring Dynamic Island morphs (`0.72/380`, `0.86/520`). |
| 7 | Lifeless matte CTA with no light response | Add twin-stripe diagonal shimmer (`#7EFFF8E5`, `1500ms` sweep + `2000ms` pause) and crisp top specular edge on the single hero CTA. |
| 8 | Developer telemetry, setup checklists, and mode switches stacked on Home | Keep Home purely focused on the primary ritual; move setup, mode, keys, and logs into NeoPOP bottom sheets. |
| 9 | Missing or single-edge haptics | Fire `CredHaptics` on BOTH press down (`KEYBOARD_PRESS`) and release (`KEYBOARD_RELEASE`), plus `TOGGLE_ON/OFF`, `SEGMENT_TICK`, `CONFIRM`, and `REJECT`. |
| 10 | Duplicate controls (e.g., an orb AND a giant Speak button, or an overlay floating over the app's own Home screen) | Keep one clear trigger per action and suppress redundant floating chrome when the main app itself is open and idle. |
