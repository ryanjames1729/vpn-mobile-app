#!/usr/bin/env bash
# Installs a signed APK on a headless Android emulator, launches it, taps
# "Run checks", and fails if the app crashes or the diagnostics never finish.
#
# This catches what unit tests cannot: a crash on start, or code removed by
# the release build's minifier. An emulator is not the real phone, so the
# probe results it prints are not the answers the plan needs; those come from
# the Pixel.
#
# Needs ANDROID_HOME, hardware virtualization (KVM), and python3.
# Usage: emulator-smoke-test.sh <signed.apk>
set -euo pipefail

apk="${1:?usage: emulator-smoke-test.sh <signed.apk>}"
sdk="${ANDROID_HOME:?ANDROID_HOME is not set}"
image="system-images;android-37.2;aosp_atd;x86_64"
avd="hs-smoke"
package="dev.homeshield.app"

sdkmanager="$sdk/cmdline-tools/latest/bin/sdkmanager"
avdmanager="$sdk/cmdline-tools/latest/bin/avdmanager"
adb="$sdk/platform-tools/adb"

yes | "$sdkmanager" --licenses >/dev/null || true
"$sdkmanager" "platform-tools" "emulator" "$image" >/dev/null

work="$(mktemp -d)"
emulator_pid=""
cleanup() {
  if [[ -n "$emulator_pid" ]]; then
    kill "$emulator_pid" 2>/dev/null || true
  fi
  rm -rf "$work"
}
trap cleanup EXIT

# avdmanager and the emulator do not agree on a default AVD folder on every
# machine (one may use ~/.config/.android, the other ~/.android), so name it.
export ANDROID_AVD_HOME="$work/avd"
mkdir -p "$ANDROID_AVD_HOME"
echo no | "$avdmanager" create avd --force --name "$avd" --package "$image" --device pixel_6 >/dev/null

# Print whether hardware virtualization is usable; without it the boot below
# will time out, and this line says why.
"$sdk/emulator/emulator" -accel-check || true

# Called when the emulator fails to come up: the parts of its log that explain
# a failure, without the long key and property dump in the middle.
boot_diagnostics() {
  {
    echo "--- adb devices ---"
    timeout 15 "$adb" devices || true
    echo "--- boot properties ---"
    for prop in sys.boot_completed dev.bootcomplete init.svc.bootanim ro.build.version.sdk; do
      echo "$prop=$(timeout 15 "$adb" shell getprop "$prop" 2>&1 | tr -d '\r')"
    done
    echo "--- emulator log (start) ---"
    grep -v -e 'pubkey' -e 'adb public key' -e 'queryConfigs' "$work/emulator.log" | head -n 25
    echo "--- emulator log (end) ---"
    grep -v -e 'pubkey' -e 'adb public key' -e 'queryConfigs' "$work/emulator.log" | tail -n 25
    echo "--- device log (end) ---"
    timeout 30 "$adb" logcat -d 2>/dev/null | tail -n 40 || true
  } >&2
}

"$sdk/emulator/emulator" -avd "$avd" -no-window -no-audio -no-boot-anim -no-snapshot \
  -gpu swiftshader_indirect -accel on -memory 4096 -cores 2 >"$work/emulator.log" 2>&1 &
emulator_pid=$!

echo "waiting for the emulator to boot"
booted=""
for _ in $(seq 1 120); do
  if ! kill -0 "$emulator_pid" 2>/dev/null; then
    echo "the emulator exited early" >&2
    boot_diagnostics
    exit 1
  fi
  # A bounded call instead of "adb wait-for-device", which waits forever if
  # the emulator never comes up.
  if [[ "$(timeout 15 "$adb" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == "1" ]]; then
    booted=1
    break
  fi
  sleep 5
done
if [[ -z "$booted" ]]; then
  echo "the emulator did not boot in 10 minutes" >&2
  boot_diagnostics
  exit 1
fi
echo "emulator booted: Android $("$adb" shell getprop ro.build.version.release | tr -d '\r'), SDK $("$adb" shell getprop ro.build.version.sdk | tr -d '\r')"

timeout 180 "$adb" install "$apk"
"$adb" logcat -c
timeout 60 "$adb" shell am start -W -n "$package/.MainActivity" >/dev/null
sleep 5

fail() {
  echo "SMOKE TEST FAILED: $1" >&2
  echo "--- crash and app log ---" >&2
  "$adb" logcat -d -s AndroidRuntime:E homeshield:I | tail -n 60 >&2 || true
  exit 1
}

"$adb" shell pidof "$package" >/dev/null || fail "the app is not running after launch"

# Find the "Run checks" button on screen and tap its centre.
tap_text() {
  local text="$1" coords
  "$adb" shell uiautomator dump /sdcard/ui.xml >/dev/null
  "$adb" pull /sdcard/ui.xml "$work/ui.xml" >/dev/null
  coords="$(python3 - "$work/ui.xml" "$text" <<'PY'
import re, sys
import xml.etree.ElementTree as ET
path, wanted = sys.argv[1], sys.argv[2]
for node in ET.parse(path).iter("node"):
    if node.get("text") == wanted:
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
PY
)"
  [[ -n "$coords" ]] || return 1
  # shellcheck disable=SC2086 # two numbers, meant to be split
  "$adb" shell input tap $coords
}

tapped=""
for _ in $(seq 1 6); do
  if tap_text "Run checks"; then
    tapped=1
    break
  fi
  sleep 5
done
[[ -n "$tapped" ]] || fail "could not find the Run checks button"

finished=""
for _ in $(seq 1 30); do
  crash_log="$("$adb" logcat -d -s AndroidRuntime:E)"
  if [[ "$crash_log" == *"FATAL EXCEPTION"* ]]; then
    fail "the app crashed"
  fi
  finished="$("$adb" logcat -d -s homeshield:I | grep -o 'diagnostics finished.*' | tail -n 1 || true)"
  [[ -n "$finished" ]] && break
  sleep 3
done
[[ -n "$finished" ]] || fail "diagnostics did not finish within 90 seconds"

"$adb" shell pidof "$package" >/dev/null || fail "the app died while running diagnostics"

echo "$finished"
if [[ "$finished" != *"results=14 "* ]]; then
  fail "expected 14 probe results"
fi
echo "smoke test passed: the release build starts and all probes complete without a crash"
