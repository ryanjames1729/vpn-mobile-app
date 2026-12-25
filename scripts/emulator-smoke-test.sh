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
#
# This catches what unit tests cannot: a crash on start, code removed by the
# release build's minifier, and a screen that does not follow the phone's real
# settings. An emulator is not the real phone, so the states it shows are not
# the owner's; acceptance check 7 is still run by hand on the Pixel.
#
# Needs ANDROID_HOME, hardware virtualization (KVM), and python3.
# Usage: emulator-smoke-test.sh <signed.apk> <second.apk>
#   <second.apk> is any other app, installed during the test to stand in for
#   a sideloaded one. CI passes the debug build, which has its own package name.
set -euo pipefail

apk="${1:?usage: emulator-smoke-test.sh <signed.apk> <second.apk>}"
second_apk="${2:?usage: emulator-smoke-test.sh <signed.apk> <second.apk>}"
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
  (( y > 500 && y < 2100 ))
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

echo "smoke test passed: the release build starts, the Posture screen follows the phone's settings, the Apps tab notices a newly installed app, and all probes complete without a crash"
