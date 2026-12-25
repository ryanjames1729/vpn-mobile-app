#!/usr/bin/env bash
# Installs a signed APK on a headless Android emulator and drives it:
#
#   1. The Posture screen appears with all 13 items and a score.
#   2. Changing a setting behind the app's back (Private DNS) turns that item
#      to "Fail" after "Check again", with one more failing item and a lower
#      score.
#   3. Tapping the failing item opens the Settings app. With the setting put
#      right, coming back shows the item as "Pass" without any tap. On an
#      image with no Settings app, the tap must show the path to the setting,
#      and the return is made through the home screen.
#   4. The Apps tab lists what is installed. Installing a second app with adb
#      while homeshield is open adds it to the list as sideloaded and raises a
#      notification; removing it takes it off the list again.
#   5. On the Diagnostics tab, "Run checks" finishes all 14 probes.
#   6. Opening the app the way the notification does shows the Apps tab.
#   7. With a third argument, the real server program is started on this
#      machine and the app is enrolled with it through the screen: a link is
#      ignored until "Enroll" is tapped, the screen shows the server's own
#      fingerprint, the device key is made in the emulator's keystore, and
#      the server accepts the enrollment and the first report. A setting
#      changed afterwards reaches the server as a posture alert, a newly
#      installed app as an app alert, a server with a different certificate
#      is refused, and a revoked device is told so.
#
# This catches what unit tests cannot: a crash on start, code removed by the
# release build's minifier, and a screen that does not follow the phone's real
# settings. An emulator is not the real phone, so the states it shows are not
# the owner's; acceptance check 7 is still run by hand on the Pixel.
#
# Needs ANDROID_HOME, hardware virtualization (KVM), and python3.
# Usage: emulator-smoke-test.sh <signed.apk> <second.apk> [homeshield-api [local-network.apk]]
#   <second.apk> is any other app, installed during the test to stand in for
#   a sideloaded one. CI passes the debug build, which has its own package name.
#   [homeshield-api] is the server program built from server/api. Without it,
#   step 7 is skipped.
#   [local-network.apk] is the same app as <signed.apk>, signed with the same
#   key, plus Android's Local Network permission (the "smoke" build). Step 7
#   installs it over <signed.apk> if the app cannot reach the server without
#   that permission, which is the case on an emulator: see step 7.
set -euo pipefail

usage="usage: emulator-smoke-test.sh <signed.apk> <second.apk> [homeshield-api [local-network.apk]]"
apk="${1:?$usage}"
second_apk="${2:?$usage}"
api="${3:-}"
local_network_apk="${4:-}"
sdk="${ANDROID_HOME:?ANDROID_HOME is not set}"
image="system-images;android-37.2;aosp_atd;x86_64"
avd="hs-smoke"
package="dev.homeshield.app"
second_package="dev.homeshield.app.debug"

sdkmanager="$sdk/cmdline-tools/latest/bin/sdkmanager"
avdmanager="$sdk/cmdline-tools/latest/bin/avdmanager"
adb="$sdk/platform-tools/adb"

yes | "$sdkmanager" --licenses >/dev/null || true
"$sdkmanager" "platform-tools" "emulator" "$image" >/dev/null

work="$(mktemp -d)"
emulator_pid=""
api_pid=""
cleanup() {
  if [[ -n "$api_pid" ]]; then
    kill "$api_pid" 2>/dev/null || true
  fi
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

wait_for_boot() {
  local booted=""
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
}

echo "waiting for the emulator to boot"
wait_for_boot
echo "emulator booted: Android $("$adb" shell getprop ro.build.version.release | tr -d '\r'), SDK $("$adb" shell getprop ro.build.version.sdk | tr -d '\r'), $("$adb" shell getprop ro.build.type | tr -d '\r') build"

timeout 180 "$adb" install "$apk"
# The test counts the app's log lines from start to end, so the log must not roll over.
"$adb" logcat -G 16M || true
"$adb" logcat -c
timeout 60 "$adb" shell am start -W -n "$package/.MainActivity" >/dev/null
sleep 5

# Prints the text in the last screen dump: centre x and y, then the text.
show_screen() {
  [[ -s "$work/ui.xml" ]] || return 0
  python3 - "$work/ui.xml" <<'PY' || true
import re, sys
import xml.etree.ElementTree as ET
for node in ET.parse(sys.argv[1]).iter("node"):
    text = node.get("text") or node.get("content-desc")
    if text:
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
        print((x1 + x2) // 2, (y1 + y2) // 2, text[:100])
PY
}

fail() {
  echo "SMOKE TEST FAILED: $1" >&2
  echo "--- crash and app log ---" >&2
  "$adb" logcat -d -s AndroidRuntime:E homeshield:I | tail -n 60 >&2 || true
  echo "--- text on screen at the last look ---" >&2
  show_screen >&2
  if [[ -s "$work/api.log" ]]; then
    echo "--- server log (end) ---" >&2
    tail -n 30 "$work/api.log" >&2
  fi
  exit 1
}

"$adb" shell pidof "$package" >/dev/null || fail "the app is not running after launch"

check_no_crash() {
  if [[ "$("$adb" logcat -d -s AndroidRuntime:E)" == *"FATAL EXCEPTION"* ]]; then
    fail "the app crashed"
  fi
}

# How many times the posture checks have finished since the log was cleared.
posture_runs() {
  "$adb" logcat -d -s homeshield:I | grep -c 'posture finished' || true
}

last_posture_line() {
  "$adb" logcat -d -s homeshield:I | tr -d '\r' | grep -o 'posture finished.*' | tail -n 1 || true
}

# Waits until the posture checks have finished more than $1 times.
wait_for_posture_run() {
  local before="$1"
  for _ in $(seq 1 30); do
    check_no_crash
    if (( $(posture_runs) > before )); then
      return 0
    fi
    sleep 2
  done
  fail "the posture checks did not finish within 60 seconds"
}

# Looks on screen for text (or a spoken description). Prints "<x> <y> <state>" for the first match: the
# centre of the node, and for a posture item the state shown with it ("Pass",
# "Fail" or "Check manually"), or "-" when none is shown.
#   locate exact <text>      the node's text is exactly <text>
#   locate contains <text>   the node's text contains <text>
#   locate item <title>      the posture item with this title
locate() {
  # Remove the last dump first, so a failed dump cannot be mistaken for a new one.
  "$adb" shell rm -f /sdcard/ui.xml
  "$adb" shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || return 1
  "$adb" pull /sdcard/ui.xml "$work/ui.xml" >/dev/null 2>&1 || return 1
  python3 - "$work/ui.xml" "$1" "$2" <<'PY'
import re, sys
import xml.etree.ElementTree as ET
path, how, wanted = sys.argv[1:4]
states = ("Pass", "Fail", "Check manually")
def label(node):
    # A node that speaks for a group carries its words as a description.
    return node.get("text") or node.get("content-desc") or ""
texts = [n for n in ET.parse(path).iter("node") if label(n)]
for i, node in enumerate(texts):
    text = label(node)
    if how == "exact":
        match = text == wanted
    elif how == "contains":
        match = wanted in text
    else:
        # A posture item's title: a node of its own, or part of a card that
        # Android reports as one item starting with its state.
        merged = re.match(r"(?:%s)\W+%s" % ("|".join(states), re.escape(wanted)), text)
        match = text == wanted or merged is not None
    if not match:
        continue
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
    # The state is either part of the same node (when Android reports a card
    # as one item) or the text node just before the title.
    state = next((s for s in states if text.startswith(s)), None)
    if state is None and i > 0 and label(texts[i - 1]) in states:
        state = label(texts[i - 1])
    print((x1 + x2) // 2, (y1 + y2) // 2, state or "-")
    sys.exit(0)
sys.exit(1)
PY
}

scroll_to_top() {
  for _ in 1 2 3 4 5 6; do
    "$adb" shell input swipe 540 700 540 1900 100
  done
  sleep 1
}

# True when what locate printed is clear of the top bar and the bottom edge,
# so that a tap on it lands on it.
tappable() {
  local y
  y="$(cut -d' ' -f2 <<<"$1")"
  # The screen is 2400 high; the strip below 2250 is left to the system's gesture bar.
  (( y > 500 && y < 2250 ))
}

# Brings the text on screen and prints what locate prints. Looks where the
# list already is, then from the top down, for up to $3 drags (20 if not
# given). Returns 1 if it is not found.
find_on_screen() {
  local how="$1" text="$2" drags="${3:-20}" found
  if found="$(locate "$how" "$text")" && tappable "$found"; then
    echo "$found"
    return 0
  fi
  scroll_to_top
  for _ in $(seq 1 "$drags"); do
    if found="$(locate "$how" "$text")" && tappable "$found"; then
      echo "$found"
      return 0
    fi
    # Slow, so the list moves by the distance dragged and does not coast on.
    "$adb" shell input swipe 540 1600 540 900 1500
    sleep 1
  done
  return 1
}

tap() {
  local found="$1" x y
  x="$(cut -d' ' -f1 <<<"$found")"
  y="$(cut -d' ' -f2 <<<"$found")"
  "$adb" shell input tap "$x" "$y"
}

# The state shown for one posture item.
item_state() {
  local found
  found="$(find_on_screen item "$1")" || fail "the posture item \"$1\" is not on screen"
  cut -d' ' -f3- <<<"$found"
}

check_again() {
  local before found
  before="$(posture_runs)"
  found="$(find_on_screen exact "Check again")" || fail "could not find the Check again button"
  tap "$found"
  wait_for_posture_run "$before"
}

# --- 1. The Posture screen -------------------------------------------------

wait_for_posture_run 0
first="$(last_posture_line)"
echo "$first"
[[ "$first" == *"items=13 "* ]] || fail "expected 13 posture items"
# The score sits just under the top bar, so it is looked for where it is.
scroll_to_top
locate contains "out of 100" >/dev/null || fail "the Posture screen shows no score"
echo "--- the top of the Posture screen on this emulator ---"
show_screen
echo "---"

# --- 2. The screen follows a setting changed outside the app ---------------
#
# Private DNS is used because the test can change it without touching the
# screen. USB debugging cannot stand in: this emulator image reports it as
# off even while adb is connected, and switching the setting would cut adb.

dns_before="$("$adb" shell settings get global private_dns_mode | tr -d '\r')"
restore_dns() {
  if [[ "$dns_before" == "null" || -z "$dns_before" ]]; then
    "$adb" shell settings delete global private_dns_mode >/dev/null
  else
    "$adb" shell settings put global private_dns_mode "$dns_before"
  fi
}

# A fresh baseline: on an emulator that has only just booted, an item can go
# from "check manually" to readable between the first run and the next.
check_again
baseline="$(last_posture_line)"
dns="$(item_state "Private DNS")"
[[ "$dns" == "Pass" ]] || fail "Private DNS is \"$dns_before\", but the item shows \"$dns\""

"$adb" shell settings put global private_dns_mode hostname
check_again
dns="$(item_state "Private DNS")"
after="$(last_posture_line)"
[[ "$dns" == "Fail" ]] || fail "a Private DNS provider was set, but the item shows \"$dns\""

fails() { sed -n 's/.* fail=\([0-9]*\) .*/\1/p' <<<"$1"; }
# The score before any cap, so the effect of one item shows even on a phone
# whose score is held at the cap.
uncapped() { sed -n 's/.* uncapped=\([0-9]*\)$/\1/p' <<<"$1"; }
if (( $(fails "$after") != $(fails "$baseline") + 1 )); then
  fail "expected one more failing item after setting a Private DNS provider: \"$baseline\" then \"$after\""
fi
if (( $(uncapped "$after") >= $(uncapped "$baseline") )); then
  fail "expected a lower score after setting a Private DNS provider: \"$baseline\" then \"$after\""
fi
echo "posture: with a Private DNS provider set, the item shows Fail: $after"

# --- 3. Tapping the failing item opens Settings; fixing it there shows on return

top_activity() {
  "$adb" shell dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' || true
}

if "$adb" shell pm path com.android.settings >/dev/null 2>&1; then
  before="$(posture_runs)"
  found="$(find_on_screen item "Private DNS")" || fail "the Private DNS item is not on screen"
  tap "$found"
  opened=""
  for _ in $(seq 1 10); do
    if [[ "$(top_activity)" == *com.android.settings* ]]; then
      opened=1
      break
    fi
    sleep 1
  done
  [[ -n "$opened" ]] || fail "tapping the Private DNS item did not open Settings"
  echo "posture: tapping the item opened $(top_activity | grep -o 'com.android.settings[^ }]*' | head -n 1 || true)"

  # Put the setting right while Settings is in front, as the owner would,
  # then go back. The app must check again by itself.
  restore_dns
  "$adb" shell input keyevent KEYCODE_BACK
  wait_for_posture_run "$before"
  echo "posture: the checks ran again on return from Settings"
else
  # The test image has no Settings app. What can be tested here is the other
  # half: the app says so and shows the path, and it checks again by itself
  # when it comes back to the front.
  found="$(find_on_screen item "Private DNS")" || fail "the Private DNS item is not on screen"
  tap "$found"
  told=""
  for _ in 1 2 3; do
    if locate contains "Settings did not open. Go to: Settings > Network & internet > Private DNS" >/dev/null; then
      told=1
      break
    fi
  done
  [[ -n "$told" ]] || fail "with no Settings app, tapping the item did not show where the setting is"
  echo "posture: this emulator image has no Settings app; tapping the item showed the path instead"

  before="$(posture_runs)"
  "$adb" shell input keyevent KEYCODE_HOME
  restore_dns
  sleep 2
  timeout 60 "$adb" shell am start -W -n "$package/.MainActivity" >/dev/null
  wait_for_posture_run "$before"
  echo "posture: the checks ran again when the app came back to the front"
fi
dns="$(item_state "Private DNS")"
[[ "$dns" == "Pass" ]] || fail "Private DNS was restored, but the item shows \"$dns\""
echo "posture: with the setting restored, the item shows Pass: $(last_posture_line)"
check_no_crash

# --- 4. The Apps tab and the new-app notification --------------------------

app_log() {
  "$adb" logcat -d -s homeshield:I | tr -d '\r'
}

audit_runs() {
  app_log | grep -c 'audit finished' || true
}

last_audit_line() {
  app_log | grep -o 'audit finished.*' | tail -n 1 || true
}

# Waits until the app list has been read more than $1 times.
wait_for_audit_run() {
  local before="$1"
  for _ in $(seq 1 30); do
    check_no_crash
    if (( $(audit_runs) > before )); then
      return 0
    fi
    sleep 2
  done
  fail "the app list was not read within 60 seconds"
}

audit_again() {
  local before found
  before="$(audit_runs)"
  found="$(find_on_screen exact "Check again")" || fail "could not find the Check again button on the Apps tab"
  tap "$found"
  wait_for_audit_run "$before"
}

# Prints the text that follows the node with exactly this text in the last
# screen dump. In an app's row, the line after its package name says where
# the app came from.
text_after() {
  python3 - "$work/ui.xml" "$1" <<'PY'
import sys
import xml.etree.ElementTree as ET
texts = [n.get("text") for n in ET.parse(sys.argv[1]).iter("node") if n.get("text")]
for i, text in enumerate(texts[:-1]):
    if text == sys.argv[2]:
        print(texts[i + 1])
        break
PY
}

outside_play() { sed -n 's/.* outside_play=\([0-9]*\) .*/\1/p' <<<"$1"; }

# The tabs sit in the top bar, so there is nothing to scroll to.
found="$(locate exact "Apps")" || fail "could not find the Apps tab"
tap "$found"
wait_for_audit_run 0
sleep 2
locate contains "installed by you or a store" >/dev/null || fail "the Apps tab shows no summary"
echo "--- the top of the Apps tab on this emulator ---"
show_screen
echo "---"

# A fresh install has not been allowed to post notifications, and the screen
# must say so. Allowing it (here with adb, on the phone with the button) must
# take the card away.
locate exact "Notifications are off" >/dev/null || fail "notifications are not allowed yet, but the Apps tab does not say so"
"$adb" shell pm grant "$package" android.permission.POST_NOTIFICATIONS
audit_again
scroll_to_top
if locate exact "Notifications are off" >/dev/null; then
  fail "notifications were allowed, but the Apps tab still says they are off"
fi
echo "apps: the notifications card went away once notifications were allowed"

# homeshield itself was installed with adb, so it must be on the list.
find_on_screen exact "$package" >/dev/null || fail "homeshield itself is not listed as installed outside the Play Store"
# A new app would be near the top, under "Installed in the last 7 days", so
# a few drags are enough to say it is not there.
if find_on_screen exact "$second_package" 4 >/dev/null; then
  fail "$second_package is listed before it was installed"
fi
baseline="$(last_audit_line)"
echo "apps: $baseline"

# Install a second app while homeshield is open. Android tells homeshield,
# which must list it and raise a notification without anything being tapped.
before="$(audit_runs)"
timeout 180 "$adb" install "$second_apk"
noticed=""
for _ in $(seq 1 30); do
  check_no_crash
  noticed="$(app_log | grep -o 'new-app check: apps=[0-9]* new=1 notified=[a-z]*' | tail -n 1 || true)"
  [[ -n "$noticed" ]] && break
  sleep 2
done
[[ -n "$noticed" ]] || fail "installing a second app was not noticed within 60 seconds"
echo "apps: $noticed"
[[ "$noticed" == *"notified=true" ]] || fail "the new app was noticed, but no notification was raised"
wait_for_audit_run "$before"
after="$(last_audit_line)"
if (( $(outside_play "$after") != $(outside_play "$baseline") + 1 )); then
  fail "expected one more app from outside the Play Store: \"$baseline\" then \"$after\""
fi
find_on_screen exact "$second_package" >/dev/null || fail "the new app is not on the Apps tab"
source_shown="$(text_after "$second_package")"
[[ "$source_shown" == "Sideloaded: installed from a computer over adb" ]] \
  || fail "the new app is on the Apps tab, but described as \"$source_shown\""
echo "apps: the new app is listed as sideloaded: $after"

# The notification itself, as Android holds it.
posted="$("$adb" shell dumpsys notification --noredact | tr -d '\r' | grep -c 'New app installed: ' || true)"
(( posted > 0 )) || fail "Android holds no \"New app installed\" notification from homeshield"
echo "apps: Android holds the notification: $("$adb" shell dumpsys notification --noredact | tr -d '\r' | grep -o 'New app installed: [^)]*' | head -n 1 || true)"

# Reading the list again must not announce the same app twice.
audit_again
repeats="$(app_log | grep -c 'new-app check: apps=[0-9]* new=1 ' || true)"
(( repeats == 1 )) || fail "the same new app was announced $repeats times"

# Removing it takes it off the list.
before="$(audit_runs)"
timeout 60 "$adb" uninstall "$second_package" >/dev/null
wait_for_audit_run "$before"
after="$(last_audit_line)"
if (( $(outside_play "$after") != $(outside_play "$baseline") )); then
  fail "expected the count to return after the app was removed: \"$baseline\" then \"$after\""
fi
if find_on_screen exact "$second_package" 4 >/dev/null; then
  fail "the removed app is still on the Apps tab"
fi
echo "apps: the removed app is off the list: $after"
check_no_crash

# --- 5. The Diagnostics tab ------------------------------------------------

found="$(locate exact "Diagnostics")" || fail "could not find the Diagnostics tab"
tap "$found"
sleep 2

tapped=""
for _ in $(seq 1 6); do
  if found="$(locate exact "Run checks")"; then
    tap "$found"
    tapped=1
    break
  fi
  sleep 5
done
[[ -n "$tapped" ]] || fail "could not find the Run checks button"

finished=""
for _ in $(seq 1 30); do
  check_no_crash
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

# --- 6. A tapped notification opens the Apps tab ---------------------------
#
# The notification starts the app with a note saying which tab to show. The
# same start is made here, from the Diagnostics tab.

timeout 60 "$adb" shell am start -W -n "$package/.MainActivity" \
  --activity-clear-top --activity-single-top --es dev.homeshield.app.tab apps >/dev/null
shown=""
for _ in 1 2 3 4 5; do
  if locate contains "installed by you or a store" >/dev/null; then
    shown=1
    break
  fi
  sleep 1
done
[[ -n "$shown" ]] || fail "opening the app the way the notification does did not show the Apps tab"
echo "apps: opening the app the way the notification does shows the Apps tab"
check_no_crash

# --- 7. Enrollment and check-in against the real server --------------------

if [[ -n "$api" ]]; then
  # The emulator reaches this machine's own 127.0.0.1 as 10.0.2.2.
  server_port=8443
  mkdir -p "$work/server/data" "$work/server/tls"
  api_cmd() {
    HS_API_LISTEN="127.0.0.1:$server_port" HS_API_DATA_DIR="$work/server/data" HS_API_TLS_DIR="$work/server/tls" "$api" "$@"
  }
  start_api() {
    # Started directly, not through api_cmd: the process ID kept must be the server's own, so
    # that stop_api stops the server and not a shell around it.
    HS_API_LISTEN="127.0.0.1:$server_port" HS_API_DATA_DIR="$work/server/data" HS_API_TLS_DIR="$work/server/tls" \
      "$api" serve >>"$work/api.log" 2>&1 &
    api_pid=$!
    for _ in $(seq 1 30); do
      if api_cmd healthcheck >/dev/null 2>&1; then
        return 0
      fi
      sleep 1
    done
    fail "the server program did not start"
  }
  stop_api() {
    kill "$api_pid" 2>/dev/null || true
    wait "$api_pid" 2>/dev/null || true
    api_pid=""
  }
  start_api
  fingerprint="$(api_cmd admin pin | sed -n 's/^fingerprint: //p')"
  [[ -n "$fingerprint" ]] || fail "the server printed no fingerprint"
  link="$(api_cmd admin enroll-link smoke-phone)"
  # The link names the server by the address it listens on; the emulator needs its own name for it.
  link="${link//127.0.0.1/10.0.2.2}"

  count_log() { app_log | grep -c -- "$1" || true; }
  last_log() { app_log | grep -o -- "$1.*" | tail -n 1 || true; }

  # Waits until the log holds more than $2 lines matching $1.
  wait_for_log() {
    local pattern="$1" before="$2"
    for _ in $(seq 1 45); do
      check_no_crash
      if (( $(count_log "$pattern") > before )); then
        return 0
      fi
      sleep 2
    done
    fail "waited 90 seconds for \"$pattern\" in the app's log"
  }

  on_screen() {
    for _ in 1 2 3 4 5; do
      if locate "$1" "$2" >/dev/null; then
        return 0
      fi
      sleep 1
    done
    return 1
  }

  open_server_tab() {
    local found
    found="$(locate exact "Server")" || fail "could not find the Server tab"
    tap "$found"
    sleep 1
  }

  # Sends the link the way a scanned QR code arrives: as a link to open, to whatever app takes it.
  send_link() {
    "$adb" shell "am start -W -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d '$link'" >/dev/null
    sleep 2
  }

  tap_text() {
    local found
    found="$(find_on_screen exact "$1" 6)" || fail "could not find \"$1\" on screen"
    tap "$found"
  }

  open_server_tab
  on_screen exact "Not enrolled" || fail "the Server tab does not say the phone is not enrolled"

  # A link that arrives before "Enroll" is tapped must do nothing.
  ignored="$(count_log 'enrollment link: ignored')"
  send_link
  wait_for_log 'enrollment link: ignored' "$ignored"
  on_screen contains "The link was ignored" || fail "a link sent before Enroll was tapped was not reported as ignored"
  on_screen exact "Not enrolled" || fail "a link sent before Enroll was tapped changed the screen"
  if [[ "$(api_cmd admin devices)" == *smoke-phone* ]]; then
    fail "a link sent before Enroll was tapped enrolled the phone"
  fi
  echo "server: a link sent before Enroll was tapped was ignored"

  # Taps Enroll, sends the link, checks what the screen asks to be confirmed, confirms.
  # Leaves the outcome word from the app's log in $enroll_word.
  enroll_word=""
  enroll_through_the_screen() {
    local before
    tap_text "Enroll"
    on_screen exact "Waiting for the enrollment link" || fail "tapping Enroll did not open the window for a link"
    send_link
    on_screen exact "Is this your server?" || fail "the link was sent, but the app does not ask to confirm the server"
    on_screen exact "https://10.0.2.2:$server_port" || fail "the confirmation does not show the server's address"
    on_screen exact "$fingerprint" || fail "the confirmation does not show the fingerprint the server prints ($fingerprint)"
    on_screen exact "smoke-phone" || fail "the confirmation does not show the device name"
    before="$(count_log 'enroll: ')"
    tap_text "They match: enroll"
    wait_for_log 'enroll: ' "$before"
    enroll_word="$(last_log 'enroll: ' | cut -d' ' -f2)"
    if [[ "$enroll_word" != "accepted" ]]; then
      # Look again, so that what the app says about the failure is in the output.
      sleep 2
      locate exact "Server" >/dev/null || true
      echo "server: enrollment ended as \"$enroll_word\"; the screen says:"
      show_screen | grep -v -e ' Posture$' -e ' Apps$' -e ' Diagnostics$' | cut -d' ' -f3- | sed 's/^/    /'
    fi
  }

  # Can the emulator reach the server at all? Asked as the shell user, which Android's
  # rules for apps do not apply to.
  if "$adb" shell "nc -w 5 10.0.2.2 $server_port </dev/null" >/dev/null 2>&1; then
    echo "server: the emulator's shell can open a connection to 10.0.2.2:$server_port"
  else
    echo "server: the emulator's shell could NOT open a connection to 10.0.2.2:$server_port (or has no nc)"
  fi

  enroll_through_the_screen
  echo "server: the app asked to confirm $fingerprint, the fingerprint the server prints"
  if [[ "$enroll_word" == "unreachable" ]]; then
    # Android 17 keeps apps off the local network unless they hold a permission homeshield does not
    # ask for. On the owner's phone the server is reached through the VPN, which that rule leaves
    # alone. Here it is reached over the emulator's ordinary network, so the rule is lifted for the test.
    # Android 17 keeps apps off the local network unless they hold the Local Network permission,
    # which homeshield does not ask for: on the owner's phone the server is reached through the
    # VPN, which that rule leaves alone. Here the server is on the emulator's ordinary network.
    echo "server: the app cannot reach the server over the emulator's ordinary network"
    # Is it Android's rule, or something in homeshield? Another app, with nothing of homeshield's
    # networking in it, tries the same connection.
    timeout 180 "$adb" install "$second_apk" >/dev/null
    if "$adb" shell "run-as $second_package nc -w 5 10.0.2.2 $server_port </dev/null" >/dev/null 2>&1; then
      echo "server: another app without the permission CAN open the connection, so the cause is in homeshield"
    else
      echo "server: another app without the permission cannot open the connection either: Android's local-network rule"
    fi
    timeout 60 "$adb" uninstall "$second_package" >/dev/null
    [[ -n "$local_network_apk" ]] || fail "the app cannot reach the server, and no build with the Local Network permission was given"
    echo "server: installing the same build with the Local Network permission, for the rest of this test"
    timeout 180 "$adb" install -r "$local_network_apk" >/dev/null
    "$adb" shell pm grant "$package" android.permission.ACCESS_LOCAL_NETWORK
    sleep 2
    timeout 60 "$adb" shell am start -W -n "$package/.MainActivity" >/dev/null
    sleep 5
    open_server_tab
    enroll_through_the_screen
  else
    echo "server: reachable over the emulator's network without the Local Network permission"
  fi
  [[ "$enroll_word" == "accepted" ]] || fail "enrollment ended as \"$enroll_word\""
  on_screen exact "Enrolled as smoke-phone" || fail "the server accepted the enrollment, but the screen does not say so"
  devices="$(api_cmd admin devices)"
  [[ "$devices" == *smoke-phone*active* ]] || fail "the server does not list the device: $devices"
  device_id="$(awk '$2 == "smoke-phone" {print $1}' <<<"$devices")"
  echo "server: enrolled, and the server lists the device as active"

  # The first report follows the enrollment without anything being tapped.
  wait_for_log 'check-in: accepted' 0
  devices="$(api_cmd admin devices)"
  score_on_server="$(awk '$2 == "smoke-phone" {print $NF}' <<<"$devices")"
  score_on_phone="$(sed -n 's/.* score=\([0-9]*\) .*/\1/p' <<<"$(last_posture_line)")"
  [[ "$score_on_server" == "$score_on_phone" ]] \
    || fail "the server holds score \"$score_on_server\", the phone shows \"$score_on_phone\""
  echo "server: the first report was accepted; the server holds score $score_on_server, as the phone shows"

  # The emulator has no VPN, so an enrolled phone must warn about it itself.
  warned=""
  for _ in $(seq 1 15); do
    if [[ "$("$adb" shell dumpsys notification --noredact | tr -d '\r')" == *"VPN is not connected"* ]]; then
      warned=1
      break
    fi
    sleep 2
  done
  [[ -n "$warned" ]] || fail "the phone is enrolled with no VPN, but raised no warning about it"
  echo "server: with no VPN, the phone raised its own warning"

  # A protection switched off must reach the server by itself once the app is in front again.
  accepted="$(count_log 'check-in: accepted')"
  "$adb" shell settings put secure always_on_vpn_lockdown 0
  "$adb" shell input keyevent KEYCODE_HOME
  sleep 2
  timeout 60 "$adb" shell am start -W -n "$package/.MainActivity" >/dev/null
  wait_for_log 'check-in: accepted' "$accepted"
  alerts="$(api_cmd admin alerts)"
  [[ "$alerts" == *posture_drop*vpn_lockdown* ]] || fail "the server raised no posture alert for the kill switch: $alerts"
  echo "server: switching the kill switch setting off raised: $(grep posture_drop <<<"$alerts" | head -n 1 | sed 's/  */ /g')"
  "$adb" shell settings delete secure always_on_vpn_lockdown >/dev/null

  # A newly installed app must reach the server too.
  accepted="$(count_log 'check-in: accepted')"
  timeout 180 "$adb" install "$second_apk" >/dev/null
  wait_for_log 'check-in: accepted' "$accepted"
  alerts="$(api_cmd admin alerts)"
  for _ in 1 2 3 4 5; do
    [[ "$alerts" == *risky_app_new* ]] && break
    # The first check-in after the install may have carried only the setting put back above.
    sleep 5
    alerts="$(api_cmd admin alerts)"
  done
  [[ "$alerts" == *risky_app_new* ]] || fail "the server raised no alert for the newly installed app: $alerts"
  echo "server: installing an app with adb raised: $(grep risky_app_new <<<"$alerts" | head -n 1 | sed 's/  */ /g')"
  timeout 60 "$adb" uninstall "$second_package" >/dev/null

  # The "Check in now" button.
  open_server_tab
  sleep 5
  accepted="$(count_log 'check-in: accepted')"
  tap_text "Check in now"
  wait_for_log 'check-in: accepted' "$accepted"
  echo "server: Check in now was accepted"

  # A server with another certificate at the same address must be refused, and sent nothing.
  stop_api
  mv "$work/server/tls" "$work/server/tls.real"
  mkdir "$work/server/tls"
  requests_before="$(grep -c '"endpoint"' "$work/api.log" || true)"
  start_api
  mismatches="$(count_log 'check-in: pin_mismatch')"
  tap_text "Check in now"
  wait_for_log 'check-in: pin_mismatch' "$mismatches"
  requests_after="$(grep -c '"endpoint"' "$work/api.log" || true)"
  (( requests_after == requests_before )) || fail "a server with the wrong certificate received a request"
  find_on_screen contains "different certificate" 4 >/dev/null || fail "the screen does not say the certificate was wrong"
  echo "server: a server with a different certificate was refused, and received nothing"
  stop_api
  rm -rf "$work/server/tls"
  mv "$work/server/tls.real" "$work/server/tls"
  start_api

  # A revoked device is refused, and the screen says what to do.
  api_cmd admin revoke "$device_id" >/dev/null
  refused="$(count_log 'check-in: refused')"
  tap_text "Check in now"
  wait_for_log 'check-in: refused' "$refused"
  find_on_screen contains "The server refused the check-in" 4 >/dev/null || fail "the screen does not say the check-in was refused"
  echo "server: after the device was revoked, the check-in was refused and the screen says so"

  # Reset removes the enrollment from the phone.
  tap_text "Reset enrollment"
  on_screen exact "Reset enrollment?" || fail "Reset enrollment did not ask for confirmation"
  tap_text "Reset"
  wait_for_log 'enroll: reset' 0
  on_screen exact "Not enrolled" || fail "after the reset the screen does not say the phone is not enrolled"
  echo "server: the enrollment was reset"
  check_no_crash
fi

echo "smoke test passed: the release build starts, the Posture screen follows the phone's settings, the Apps tab notices a newly installed app, and all probes complete without a crash"
