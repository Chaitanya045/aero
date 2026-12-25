#!/usr/bin/env bash
set -euo pipefail

TARGET_DIR="${1:-.}"
if [[ ! -d "$TARGET_DIR" ]]; then
  echo "Usage: audit-cred-ui.sh <ui-source-dir>" >&2
  exit 2
fi

REPO_ROOT="$(cd "$TARGET_DIR" && git rev-parse --show-toplevel 2>/dev/null || pwd)"
WARNINGS=0
FAILURES=0

check_pattern() {
  local level="$1"
  local label="$2"
  local pattern="$3"
  local hits
  hits="$(grep -rnE "$pattern" "$TARGET_DIR" --include="*.kt" 2>/dev/null || true)"
  if [[ -n "$hits" ]]; then
    local count
    count="$(wc -l <<<"$hits")"
    echo "[$level] $label ($count match(es)):"
    echo "$hits" | head -n 6 | sed 's/^/  /'
    if [[ "$level" == "FAIL" ]]; then
      FAILURES=$((FAILURES + 1))
    else
      WARNINGS=$((WARNINGS + 1))
    fi
  else
    echo "[PASS] $label"
  fi
}

echo "=== CRED UI Structural Audit: $TARGET_DIR ==="

# 1. Custom bundled TTF fonts (Playfair Display / Plus Jakarta Sans / Overpass Mono)
FONT_DIR="$REPO_ROOT/app/src/main/res/font"
if [[ -d "$FONT_DIR" ]] && ls "$FONT_DIR"/*.ttf >/dev/null 2>&1; then
  echo "[PASS] Bundled custom TTF fonts present in $FONT_DIR"
else
  echo "[FAIL] Missing bundled static TTF fonts in app/src/main/res/font/ (Playfair Display + Plus Jakarta Sans + Overpass Mono)"
  FAILURES=$((FAILURES + 1))
fi

# 2. Avoid bare system FontFamily.SansSerif in theme tokens
check_pattern "WARN" "Generic FontFamily.SansSerif usage (replace with bundled Plus Jakarta Sans / Playfair Display)" "FontFamily\.SansSerif"

# 3. Avoid bubbly Material rounded cards/buttons (12..24.dp) in NeoPOP components
check_pattern "WARN" "RoundedCornerShape(12..24.dp) detected (NeoPOP defaults to 0.dp sharp geometry)" "RoundedCornerShape\((1[2-9]|2[0-4])\.dp\)|RadiusLg|RadiusMd"

# 4. Avoid blurry Material shadows instead of 45-degree beveled polygons
check_pattern "WARN" "Material blur shadow() detected (use 45-degree beveled polygon geometry)" "\.shadow\("

# 5. Check for authentic 45-degree mitered bevel polygon drawing or tilted CTA geometry
if grep -rqE "drawNeoPopBeveledSurface|drawNeoPopTiltedButton|NeoPopColors\.horizontalBevel|NeoPopColors\.verticalBevel" "$TARGET_DIR" --include="*.kt" 2>/dev/null; then
  echo "[PASS] Authentic NeoPOP 45-degree / tilted polygon geometry detected"
else
  echo "[FAIL] No authentic NeoPOP polygon geometry found (drawNeoPopBeveledSurface / drawNeoPopTiltedButton / NeoPopColors)"
  FAILURES=$((FAILURES + 1))
fi

# 6. Check for twin-stripe metallic shimmer
if grep -rqE "neoPopShimmer|NeoPopShimmer|0x7EFFF8E5" "$TARGET_DIR" --include="*.kt" 2>/dev/null; then
  echo "[PASS] NeoPOP metallic shimmer detected"
else
  echo "[WARN] No NeoPOP dual-band metallic shimmer detected on hero CTA"
  WARNINGS=$((WARNINGS + 1))
fi

# 7. Check for dual-edge haptics
if grep -rqE "CredHaptics|KEYBOARD_PRESS|KEYBOARD_RELEASE|TOGGLE_ON" "$TARGET_DIR" --include="*.kt" 2>/dev/null; then
  echo "[PASS] Tactile CRED haptics detected"
else
  echo "[WARN] No dual-edge CRED haptics (CredHaptics / KEYBOARD_PRESS / KEYBOARD_RELEASE) detected"
  WARNINGS=$((WARNINGS + 1))
fi

echo "=== Audit Summary: failures=$FAILURES warnings=$WARNINGS ==="
[[ "$FAILURES" -eq 0 ]]
