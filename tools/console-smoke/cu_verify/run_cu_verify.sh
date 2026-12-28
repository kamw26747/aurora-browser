#!/usr/bin/env bash
# Runs inside reactivecircus/android-emulator-runner (API 34 google_apis x86_64, pixel_5).
# Installs the release APK as shell uid, then adb root, then drives Console UI via adb/uiautomator.
set -uo pipefail
OUT=/tmp/aurora-out
APK=/tmp/aurora-apk/aurora-chrome-x64.apk
PKG=com.polydact.browser
mkdir -p "$OUT"
LOG="$OUT/run-cu-verify.txt"
exec > >(tee -a "$LOG") 2>&1
echo "== run_cu_verify $(date -u +%FT%TZ) host=$(hostname) =="

adb start-server >/dev/null 2>&1 || true
timeout 180 adb wait-for-device || true
BOOTED=0
for i in $(seq 1 150); do
  if [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then BOOTED=1; break; fi
  sleep 2
done
echo "boot_completed=$BOOTED"
if [ "$BOOTED" != "1" ]; then echo "FATAL: emulator never booted"; exit 2; fi
adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
adb shell wm dismiss-keyguard >/dev/null 2>&1 || true
adb shell settings put global stay_on_while_plugged_in 3 >/dev/null 2>&1 || true
for k in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb shell settings put global "$k" 0 >/dev/null 2>&1 || true
done
adb shell settings put global hide_error_dialogs 1 >/dev/null 2>&1 || true
echo "screen: $(adb shell wm size 2>/dev/null | tr -d '\r' | tr '\n' ' ')"

echo "--- install (shell uid, before adb root)"
{
  echo "--- adb install -r -g -d"
  adb install -r -g -d "$APK" 2>&1
  echo "--- pm path"
  adb shell pm path "$PKG" 2>/dev/null | tr -d '\r'
  echo "--- dumpsys package"
  adb shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' | grep -E "versionName|versionCode|AuroraConsoleActivity" | head -8
} | tee "$OUT/install.txt"

echo "--- adb root"
adb root >/dev/null 2>&1 || true
sleep 2
adb wait-for-device || true
echo "adb uid: $(adb shell id 2>/dev/null | tr -d '\r')"
adb logcat -c >/dev/null 2>&1 || true

export CU_OUT="$OUT/cu"
mkdir -p "$CU_OUT"
timeout 1900 python3 tools/console-smoke/cu_verify/cu_device_verify.py
RC=$?
echo "driver exit=$RC"

sleep 1
adb exec-out logcat -d -v time > "$OUT/logcat-full.txt" 2>/dev/null || true
adb exec-out screencap -p > "$OUT/final_screen.png" 2>/dev/null || true
echo "== run_cu_verify done rc=$RC $(date -u +%FT%TZ) =="
exit "$RC"
