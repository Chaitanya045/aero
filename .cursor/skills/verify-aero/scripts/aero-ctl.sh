#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../.." && pwd)"
ANDROID_HOME="${ANDROID_HOME:-/home/chaitanya/Android/Sdk}"
ADB="${ADB:-$ANDROID_HOME/platform-tools/adb}"
EMULATOR_BIN="${EMULATOR_BIN:-$ANDROID_HOME/emulator/emulator}"
JAVA_HOME="${JAVA_HOME:-/home/chaitanya/.local/share/mise/installs/java/temurin-21}"
export JAVA_HOME ANDROID_HOME
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"

PKG="com.skydive.mobile"
MAIN_ACTIVITY="$PKG/.ui.MainActivity"
A11Y_SERVICE="$PKG/com.skydive.mobile.system.SkydiveAccessibilityService"
APK_PATH="$REPO_ROOT/app/build/outputs/apk/debug/app-debug.apk"
ARTIFACTS_ROOT="$REPO_ROOT/verification-artifacts"
AVD_NAME="${AERO_AVD:-bone-api36}"

pick_device() {
  if [[ -n "${AERO_DEVICE:-}" ]]; then
    echo "$AERO_DEVICE"
    return 0
  fi
  local dev
  dev="$("$ADB" devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
  if [[ -z "$dev" ]]; then
    echo "ERROR: no booted adb device found. Connect a phone or pass --start-emulator." >&2
    return 1
  fi
  echo "$dev"
}

adb_cmd() {
  local dev="$1"; shift
  "$ADB" -s "$dev" "$@"
}

dump_ui_to_file() {
  local dev="$1"
  local out_file="$2"
  adb_cmd "$dev" shell rm -f /sdcard/aero_window_dump.xml >/dev/null 2>&1 || true
  adb_cmd "$dev" shell uiautomator dump /sdcard/aero_window_dump.xml >/dev/null 2>&1 || true
  adb_cmd "$dev" pull /sdcard/aero_window_dump.xml "$out_file" >/dev/null 2>&1
  adb_cmd "$dev" shell rm -f /sdcard/aero_window_dump.xml >/dev/null 2>&1 || true
}

find_node_center() {
  local xml_file="$1"
  local mode="$2"
  local needle="$3"
  python3 - "$xml_file" "$mode" "$needle" <<'PY'
import sys, re, xml.etree.ElementTree as ET

xml_file, mode, needle = sys.argv[1], sys.argv[2], sys.argv[3].lower()
tree = ET.parse(xml_file)
root = tree.getroot()

matches = []
for node in root.iter('node'):
    text = (node.attrib.get('text') or '').strip()
    desc = (node.attrib.get('content-desc') or '').strip()
    rid = (node.attrib.get('resource-id') or '').strip()
    bounds = node.attrib.get('bounds') or ''
    m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', bounds)
    if not m:
        continue
    l, t, r, b = map(int, m.groups())
    if r <= l or b <= t:
        continue
    if mode == 'text':
        hay = text.lower()
        alt = desc.lower()
    elif mode == 'desc':
        hay = desc.lower()
        alt = text.lower()
    elif mode == 'id':
        hay = rid.lower()
        alt = ''
    else:
        hay = (text + ' ' + desc).lower()
        alt = ''

    score = 0
    if hay == needle:
        score = 100
    elif alt == needle:
        score = 95
    elif needle in hay:
        score = 80
    elif alt and needle in alt:
        score = 70
    if score > 0:
        if node.attrib.get('clickable') == 'true':
            score += 5
        matches.append((score, (l + r) // 2, (t + b) // 2, text or desc or rid, bounds))

if not matches:
    sys.exit(1)
matches.sort(key=lambda x: -x[0])
best = matches[0]
print(f"{best[1]} {best[2]} {best[3]} {best[4]}")
PY
}

cmd_doctor() {
  local check_net=0
  for arg in "$@"; do
    [[ "$arg" == "--network" ]] && check_net=1
  done

  local dev
  dev="$(pick_device)"
  local boot
  boot="$(adb_cmd "$dev" shell getprop sys.boot_completed | tr -d '\r')"
  local api
  api="$(adb_cmd "$dev" shell getprop ro.build.version.sdk | tr -d '\r')"
  local ver
  ver="$(adb_cmd "$dev" shell dumpsys package "$PKG" 2>/dev/null | grep -E "versionCode|versionName" | head -n 2 | tr '\n' ' ' | tr -d '\r' || true)"
  local a11y
  a11y="$(adb_cmd "$dev" shell settings get secure enabled_accessibility_services | tr -d '\r')"
  local a11y_ok="false"
  [[ "$a11y" == *"$A11Y_SERVICE"* ]] && a11y_ok="true"
  local mic_ok="false"
  if adb_cmd "$dev" shell dumpsys package "$PKG" 2>/dev/null | grep -q "android.permission.RECORD_AUDIO: granted=true"; then
    mic_ok="true"
  fi
  local key_present="false"
  if [[ -f "$REPO_ROOT/local.properties" ]] && grep -qE "^opencode\.go\.apiKey=.+" "$REPO_ROOT/local.properties"; then
    key_present="true"
  fi

  echo "device=$dev"
  echo "boot_completed=$boot"
  echo "android_api=$api"
  echo "package_info=${ver:-NOT_INSTALLED}"
  echo "accessibility_enabled=$a11y_ok"
  echo "record_audio_granted=$mic_ok"
  echo "opencode_go_key_configured=$key_present"

  if [[ "$check_net" -eq 1 && "$key_present" == "true" ]]; then
    python3 - "$REPO_ROOT/local.properties" <<'PY'
import sys, urllib.request
key = ""
with open(sys.argv[1]) as f:
    for line in f:
        if line.startswith("opencode.go.apiKey="):
            key = line.split("=", 1)[1].strip()
req = urllib.request.Request(
    "https://opencode.ai/zen/go/v1/models",
    headers={
        "Authorization": f"Bearer {key}",
        "x-opencode-session": "ses_aero_doctor",
        "x-opencode-request": "req_aero_doctor",
        "User-Agent": "opencode/1.0",
    },
)
with urllib.request.urlopen(req, timeout=15) as r:
    print(f"opencode_go_http={r.status}")
PY
  fi

  [[ "$boot" == "1" && -n "$ver" && "$a11y_ok" == "true" ]]
}

cmd_launch() {
  local do_build=0
  local start_emu=0
  for arg in "$@"; do
    case "$arg" in
      --build) do_build=1 ;;
      --start-emulator) start_emu=1 ;;
    esac
  done

  if [[ "$do_build" -eq 1 ]]; then
    (cd "$REPO_ROOT" && ./gradlew :app:assembleDebug --no-daemon)
  fi

  if [[ "$start_emu" -eq 1 ]] && ! "$ADB" devices | awk 'NR>1 && $2=="device" {found=1} END {exit !found}'; then
    nohup "$EMULATOR_BIN" -avd "$AVD_NAME" -no-window -no-boot-anim -no-audio -gpu swiftshader_indirect -no-snapshot-save >/tmp/aero-verify-emu.log 2>&1 &
    echo $! > /tmp/aero-verify-emu.pid
    "$ADB" wait-for-device
    for _ in $(seq 1 60); do
      if [[ "$("$ADB" shell getprop sys.boot_completed | tr -d '\r')" == "1" ]]; then
        break
      fi
      sleep 1
    done
  fi

  local dev
  dev="$(pick_device)"

  [[ -f "$APK_PATH" ]] || { echo "ERROR: APK missing at $APK_PATH. Run with --build." >&2; exit 1; }
  adb_cmd "$dev" install -r -g "$APK_PATH" >/dev/null
  adb_cmd "$dev" shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
  adb_cmd "$dev" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
  adb_cmd "$dev" logcat -c
  adb_cmd "$dev" shell am force-stop "$PKG"
  sleep 0.4
  adb_cmd "$dev" shell settings delete secure enabled_accessibility_services >/dev/null 2>&1 || true
  sleep 0.3
  adb_cmd "$dev" shell settings put secure enabled_accessibility_services "$A11Y_SERVICE"
  adb_cmd "$dev" shell settings put secure accessibility_enabled 1
  sleep 0.8
  adb_cmd "$dev" shell am start -W -n "$MAIN_ACTIVITY" >/dev/null

  for _ in $(seq 1 15); do
    local tmp_xml="/tmp/aero-launch-check-$$.xml"
    if dump_ui_to_file "$dev" "$tmp_xml" && grep -qi "AERO" "$tmp_xml"; then
      rm -f "$tmp_xml"
      echo "READY device=$dev activity=$MAIN_ACTIVITY"
      return 0
    fi
    rm -f "$tmp_xml"
    sleep 0.5
  done
  echo "ERROR: AERO UI did not become ready within timeout" >&2
  return 1
}

cmd_dump_ui() {
  local dev
  dev="$(pick_device)"
  local out="${1:-/tmp/aero-ui-dump.xml}"
  dump_ui_to_file "$dev" "$out"
  echo "$out"
}

cmd_tap() {
  local mode="$1"
  local needle="$2"
  local dev
  dev="$(pick_device)"
  local tmp_xml="/tmp/aero-tap-$$.xml"
  dump_ui_to_file "$dev" "$tmp_xml"
  local hit
  if ! hit="$(find_node_center "$tmp_xml" "$mode" "$needle")"; then
    rm -f "$tmp_xml"
    echo "ERROR: node not found ($mode='$needle')" >&2
    return 1
  fi
  rm -f "$tmp_xml"
  local x y
  x="$(awk '{print $1}' <<<"$hit")"
  y="$(awk '{print $2}' <<<"$hit")"
  adb_cmd "$dev" shell input tap "$x" "$y"
  echo "TAPPED ($x,$y) matched='$hit'"
}

cmd_type_text() {
  local text="$1"
  local dev
  dev="$(pick_device)"
  local escaped
  escaped="$(python3 -c 'import sys; s=sys.argv[1]; print(s.replace(" ", "%s").replace("&", "\\&").replace("(", "\\(").replace(")", "\\)").replace("$", "\\$").replace("\x27", "\\\x27"))' "$text")"
  adb_cmd "$dev" shell input text "$escaped"
  echo "TYPED text='$text'"
}

cmd_scroll() {
  local dir="${1:-down}"
  local dev
  dev="$(pick_device)"
  case "$dir" in
    down) adb_cmd "$dev" shell input swipe 540 1750 540 650 300 ;;
    up) adb_cmd "$dev" shell input swipe 540 650 540 1750 300 ;;
    left) adb_cmd "$dev" shell input swipe 900 1200 180 1200 300 ;;
    right) adb_cmd "$dev" shell input swipe 180 1200 900 1200 300 ;;
    *) echo "ERROR: unknown direction $dir" >&2; return 1 ;;
  esac
  echo "SCROLLED $dir"
}

cmd_key() {
  local k="${1:-back}"
  local dev
  dev="$(pick_device)"
  case "$k" in
    home) adb_cmd "$dev" shell input keyevent KEYCODE_HOME ;;
    back) adb_cmd "$dev" shell input keyevent KEYCODE_BACK ;;
    enter) adb_cmd "$dev" shell input keyevent KEYCODE_ENTER ;;
    vol_down) adb_cmd "$dev" shell input keyevent KEYCODE_VOLUME_DOWN ;;
    *) adb_cmd "$dev" shell input keyevent "$k" ;;
  esac
  echo "KEY $k"
}

cmd_wait_text() {
  local needle="$1"
  local timeout="${2:-15}"
  local dev
  dev="$(pick_device)"
  local deadline=$(( $(date +%s) + timeout ))
  while (( $(date +%s) <= deadline )); do
    local tmp_xml="/tmp/aero-wait-$$.xml"
    if dump_ui_to_file "$dev" "$tmp_xml" && grep -qi "$needle" "$tmp_xml"; then
      rm -f "$tmp_xml"
      echo "FOUND text='$needle'"
      return 0
    fi
    rm -f "$tmp_xml"
    sleep 0.6
  done
  echo "TIMEOUT waiting for text='$needle'" >&2
  return 1
}

cmd_evidence() {
  local run_id="${1:?run-id required}"
  local step="${2:?step-name required}"
  local dev
  dev="$(pick_device)"
  local out_dir="$ARTIFACTS_ROOT/$run_id/$step"
  mkdir -p "$out_dir"
  adb_cmd "$dev" exec-out screencap -p > "$out_dir/screen.png"
  dump_ui_to_file "$dev" "$out_dir/ui.xml" || true
  adb_cmd "$dev" logcat -d -t 200 | grep -E "Skydive|AERO|OpenCode|AgentSession|Voice|AndroidRuntime" > "$out_dir/logcat.txt" || true
  local top_act
  top_act="$(adb_cmd "$dev" shell dumpsys activity activities | grep -E "topResumedActivity|mResumedActivity" | head -n 2 | tr -d '\r' || true)"
  cat > "$out_dir/meta.json" <<JSON
{
  "run_id": "$run_id",
  "step": "$step",
  "device": "$dev",
  "timestamp_utc": "$(date -u +%Y-%m-%dT%H:%M:%SZ)",
  "top_activity": $(python3 -c 'import json,sys; print(json.dumps(sys.argv[1]))' "$top_act")
}
JSON
  echo "EVIDENCE saved to $out_dir"
}

cmd_logs() {
  local lines="${1:-120}"
  local dev
  dev="$(pick_device)"
  adb_cmd "$dev" logcat -d -t "$lines" | grep -E "Skydive|AERO|OpenCode|AgentSession|Voice|AndroidRuntime" || true
}

cmd_cleanup() {
  local dev=""
  dev="$(pick_device 2>/dev/null || true)"
  if [[ -n "$dev" ]]; then
    adb_cmd "$dev" shell am force-stop "$PKG" >/dev/null 2>&1 || true
    adb_cmd "$dev" shell rm -f /sdcard/aero_window_dump.xml >/dev/null 2>&1 || true
  fi
  if [[ -f /tmp/aero-verify-emu.pid ]]; then
    local pid
    pid="$(cat /tmp/aero-verify-emu.pid)"
    kill "$pid" >/dev/null 2>&1 || true
    rm -f /tmp/aero-verify-emu.pid
  fi
  echo "CLEANUP complete (verification-artifacts preserved at $ARTIFACTS_ROOT)"
}

sub="${1:-help}"
shift || true
case "$sub" in
  doctor) cmd_doctor "$@" ;;
  launch) cmd_launch "$@" ;;
  dump-ui) cmd_dump_ui "$@" ;;
  tap-text) cmd_tap text "$@" ;;
  tap-desc) cmd_tap desc "$@" ;;
  tap-id) cmd_tap id "$@" ;;
  type-text) cmd_type_text "$@" ;;
  scroll) cmd_scroll "$@" ;;
  key) cmd_key "$@" ;;
  wait-text) cmd_wait_text "$@" ;;
  evidence) cmd_evidence "$@" ;;
  logs) cmd_logs "$@" ;;
  cleanup) cmd_cleanup "$@" ;;
  *)
    echo "Usage: aero-ctl.sh {doctor|launch|dump-ui|tap-text|tap-desc|tap-id|type-text|scroll|key|wait-text|evidence|logs|cleanup}"
    exit 1
    ;;
esac
