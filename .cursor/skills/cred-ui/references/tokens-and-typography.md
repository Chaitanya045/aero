# CRED Tokens, Surface Ladder, Typography & 8-Point Grid

Exact design tokens verified from `CRED-CLUB/neopop-web`, `CRED-CLUB/neopop-android`, and live `cred.club`.

## 1. Core Neutral & Surface Elevation Ladder

Depth in CRED comes from stepped dark luminance, `1.dp` specular hairlines, and 45-degree beveled geometry. Never use blurred Material drop shadows.

| Level | Token | Hex | Android ARGB | Usage |
|---|---|---|---|---|
| Void | `VoidBlack` | `#000000` | `0xFF000000` | Hero edge backdrops, ground shadows, modal scrim edges |
| L0 Canvas | `PopBlack500` | `#0D0D0D` | `0xFF0D0D0D` | Primary app scaffold canvas (`mainAppBackground`) |
| L1 Card | `PopBlack400` | `#121212` | `0xFF121212` | Container cards, search inputs, radio containers |
| L2 Raised | `PopBlack300` | `#161616` | `0xFF161616` | Raised inner modules, score containers, active tiles |
| L3 Elevated | `SurfaceElevated` | `#1E1E1E` | `0xFF1E1E1E` | Selected dark cards, nested controls |
| L4 Rim / Sheet | `SurfaceOverlay` | `#262626` | `0xFF262626` | Dark bottom-sheet face, top rim bevels |
| L5 Plunk | `PopBlack200` | `#3D3D3D` | `0xFF3D3D3D` | Dark button bottom bevel, structural borders |
| Muted Ink | `PopBlack100` | `#8A8A8A` | `0xFF8A8A8A` | Dark button right bevel, drag notch, disabled fill |

### Light Face Neutrals (`PopWhite`)
- `PopWhite500`: `#FFFFFF` (`0xFFFFFFFF`) — primary white CTA face and pure display headlines
- `PopWhite400`: `#FBFBFB` (`0xFFFBFBFB`) — light sheet face / toast ink
- `PopWhite300`: `#EFEFEF` (`0xFFEFEFEF`) — subtle light card
- `PopWhite200`: `#E0E0E0` (`0xFFE0E0E0`) — white button right bevel (`L - 0.10`)
- `PopWhite100`: `#D2D2D2` (`0xFFD2D2D2`) — white button bottom bevel

## 2. Pop Accents & Semantic States

Use **at most ONE** pop accent per viewport alongside monochrome obsidian and white. Each ramp maps `500` to face, `600` to right bevel, `700` to bottom bevel, `800` to deep umbra.

| Palette | 100 | 300 | **500 (Face)** | 600 (Right) | 700 (Bottom) | 800 (Deep) |
|---|---|---|---|---|---|---|
| `PoliPurple` | `#E8DFFF` | `#B49AFF` | **`#6A35FF`** | `#4A25B3` | `#351A80` | `#20104D` |
| `ParkGreen` | `#DDFFF1` | `#9DFFD6` | **`#3BFFAD`** | `#29B379` | `#1E8057` | `#124D34` |
| `NeoPaccha` | `#FBFFE6` | `#F2FF9F` | **`#E5FE40`** | `#A0B22D` | `#727F20` | `#454C13` |
| `MannaGold` | `#FFF8E5` | `#FFE5A2` | **`#FFCB45`** | `#B38E30` | `#806623` | `#4D3D15` |
| `YoyoViolet` | `#F4E5FF` | `#D59FFF` | **`#AA3FFF`** | `#772CB3` | `#552080` | `#33134D` |
| `OrangeSun` | `#FFEFE6` | `#FFC3A2` | **`#FF8744`** | `#B35F30` | `#804322` | `#4D2914` |
| `PinkPong` | `#FFE1E9` | `#FFA0B7` | **`#FF426F`** | `#B32E4E` | `#802138` | `#4D1421` |

### Signature Android Tilt & Semantic Tokens
- `PopYellow` (Floating Tilt CTA): `#FFEB34` (right `#E5D020`, bottom `#B8A40E`)
- `PopGreenStroke` (Stroked Tilt CTA): face `#0D0D0D`, stroke `#8DD04A`, right `#629F25`, bottom `#3F6915`
- `Success`: `#06C270` (tint `#E6F9F1`, toggle ON track `#B4EDD4`, thumb `#38B36F`)
- `Warning`: `#F08D32` (tint `#FBDDC2`)
- `Error`: `#EE4D37` (tint `#FCE2DD`)
- `Info`: `#144CC7` (tint `#C2D0F2`, input caret `#144CC7`)

## 3. Specular Hairlines & Anti-Halation Opacity Scale

| Token | CSS `rgba` | Android ARGB | Role |
|---|---|---|---|
| `StrokeSubtle` | `rgba(255,255,255,0.10)` | `0x1AFFFFFF` | Container card borders, dropdown borders |
| `StrokeArchitectural` | `rgba(255,255,255,0.20)` | `0x33FFFFFF` | Primary `1.dp` sharp frames and nav dividers |
| `StrokeSpecular` | `rgba(255,255,255,0.30)` | `0x4DFFFFFF` | Focused top-left rim catch, disabled borders |
| `MetallicDivider` | `linear-gradient(90deg,#000,#4A4949,#000)` | `Brush.horizontalGradient` | Editorial section divider on `#0D0D0D` |
| `SheetScrim` | `rgba(13,13,13,0.90)` | `0xE60D0D0D` | Modal bottom sheet backdrop |
| `InkHeading` | `rgba(255,255,255,0.90)` | `0xE6FFFFFF` | Primary headings (prevents pure `#FFF` OLED halation on body) |
| `InkSubHeading` | `rgba(255,255,255,0.70)` | `0xB3FFFFFF` | Secondary headings and card copy |
| `InkBody` | `rgba(255,255,255,0.50)` | `0x80FFFFFF` | Supporting descriptions and field labels |
| `InkMuted` | `rgba(255,255,255,0.30)` | `0x4DFFFFFF` | Placeholders, inactive captions |

## 4. 4-Tier Editorial Typography Stack & Android Font Bundling

Real CRED pairs **Denton / PP Cirka** (editorial display serif), **Gilroy** (geometric UI sans), and **Overpass Mono** (tabular financial mono). Never fall back to plain system Roboto.

### Free Open-Source Static `.ttf` Equivalents for `app/src/main/res/font/`
1. **Editorial Serif:** `Playfair Display` (`500`, `600`, `700`, `800`) — optional `Instrument Serif` (`400`) for dramatic italics.
2. **Geometric UI Sans:** `Plus Jakarta Sans` (`400`, `500`, `600`, `700`, `800`).
3. **Tabular Monospace:** `Overpass Mono` (`400`, `500`, `600`, `700`) — exact font used live on `cred.club`.

Fetch static `.ttf` files cleanly into `app/src/main/res/font/` (omit modern browser User-Agent so Google Fonts returns static `.ttf` URLs):

```bash
curl -sL "https://fonts.googleapis.com/css2?family=Playfair+Display:wght@500;600;700;800&family=Plus+Jakarta+Sans:wght@400;500;600;700;800&family=Overpass+Mono:wght@400;500;600;700&display=swap"
```

### Mobile Typography Scale

| Tier | Font Family | Size | Weight | Line Height | Tracking | Transform & Ink |
|---|---|---|---|---|---|---|
| `HeroSerif` | Playfair Display | `36–44.sp` | `700` | `1.05x` | `-0.4.sp` | Lowercase/sentence, `#FFFFFF` |
| `SectionSerif` | Playfair Display | `22–28.sp` | `700` | `1.20x` | `+0.2.sp` | Sentence/lowercase, `InkHeading` |
| `HeadingSans` | Plus Jakarta Sans | `16–22.sp` | `700` | `1.25x` | `+0.2.sp` | Default, `InkHeading` |
| `CtaLabel` | Plus Jakarta Sans | `13–14.sp` | `700–800` | `1.20x` | `+0.4.sp` | Sentence or uppercase, high contrast |
| `Body` | Plus Jakarta Sans | `13–14.sp` | `400–500` | `1.50x` | `+0.4.sp` | Default, `InkSubHeading` / `InkBody` |
| `ArchCaps` | Plus Jakarta Sans | `9–11.sp` | `700–800` | `1.25x` | **`+2.0.sp`** (`0.20em`) | **`UPPERCASE`**, `InkBody` |
| `TabularMono` | Overpass Mono | `12–28.sp` | `500–700` | `1.20x` | `+0.4.sp` | `fontFeatureSettings = "tnum"` |

## 5. 8-Point Architectural Grid & Radii

- **Spacing scale:** `4.dp` micro | `8.dp` tight | `16.dp` card padding & gutter | `24.dp` luxury screen margin & inter-card gap | `32.dp` section break | `48.dp` / `56.dp` editorial hero breathing room.
- **Official button heights:** `50.dp` (Big CTA, `+3.dp` plunk = `53.dp`), `40.dp` (Medium, `+3.dp` = `43.dp`), `30.dp` (Small), `63.dp` (Floating Tilt CTA with `8.dp` depth + `13.dp` ground shadow).
- **Corner radii:** **`0.dp`** everywhere by default. Exceptions only: `4.dp` inset floating toast, `50%` circle for radio/gauges/avatars, and capsule radii for the Dynamic Island hardware cutout.
