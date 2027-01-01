#!/bin/bash
# Checks Ferry against a real Android: pairs with the emulator that is running, the way a person would
# (Settings → Wireless debugging → Pair device with pairing code), and mirrors it. See AndroidCheck.kt.
#   android-check.sh <folder for pictures>
set -euo pipefail
pictures=$(realpath "$1")
here=$(cd "$(dirname "$0")/.." && pwd)

# Nothing asked of the phone may hang the whole check.
adb() { timeout 30 adb "$@"; }

# What is on the phone's screen, one element per line.
screen() {
  adb shell 'rm -f /data/local/tmp/ui.xml; uiautomator dump /data/local/tmp/ui.xml >/dev/null 2>&1; cat /data/local/tmp/ui.xml' 2>/dev/null | sed 's/<node/\n<node/g' || true
}
# Taps the first element whose text matches, waiting for it, and scrolling down if it does not come.
tap() {
  for try in $(seq 15); do
    line=$(screen | grep -E "text=\"($1)\"" | head -1 || true)
    if [ -n "$line" ]; then
      read -r x1 y1 x2 y2 < <(sed -E 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\1 \2 \3 \4/' <<<"$line")
      adb shell input tap $(((x1 + x2) / 2)) $(((y1 + y2) / 2))
      echo "tapped: $1"
      return
    fi
    [ "$try" -gt 4 ] && adb shell input swipe 500 1500 500 700 300
    sleep 1
  done
  stuck "$1"
}
stuck() {
  echo "not on the screen: $1"
  adb exec-out screencap -p > "$pictures/stuck.png"
  screen | grep -oE 'text="[^"]+"' || true
  exit 1
}
# The port at the end of an address, such as 10.0.2.16:37123, in what the screen shows.
# Newer Androids show Android_ABC123.local:37123 and 4 more.
ports() { grep -oE 'text="[^" ]*[.:][^" ]*:[0-9]+( [^"]*)?"' | sed -E 's/^text="[^" ]*:([0-9]+).*/\1/' || true; }

adb shell settings put global development_settings_enabled 1
adb shell settings put system accelerometer_rotation 0
step() { echo "$(date +%T) $1"; }
step "setting up"
for what in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global $what 0; done
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell am force-stop com.android.settings
step "opening Developer options"
# Just after starting up, a phone can go back to its home screen by itself.
for try in $(seq 6); do
  adb shell am start -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS
  sleep 5
  adb shell dumpsys window | grep mCurrentFocus | grep -q com.android.settings && break
  adb shell dumpsys window | grep mCurrentFocus || true
done
adb exec-out screencap -p > "$pictures/settings.png"
step "looking for Wireless debugging"
tap "Wireless debugging"
sleep 2
tap "Use wireless debugging"
sleep 1
# It asks whether that is wanted at all, and whether on this network. Then it shows its address.
port=
for try in $(seq 20); do
  shown=$(screen)
  port=$(ports <<<"$shown" | head -1)
  [ -n "$port" ] && break
  question=$(grep -oiE 'text="(OK|Allow)"' <<<"$shown" | head -1 | cut -d'"' -f2 || true)
  [ -z "$question" ] || tap "$question"
  sleep 1
done
[ -n "$port" ] || stuck "the phone's address"
echo "wireless debugging is on port $port"
tap "Pair device with pairing code"
code=
for try in $(seq 15); do
  sleep 1
  shown=$(screen)
  code=$(grep -oE 'text="[0-9]{6}"' <<<"$shown" | head -1 | tr -dc 0-9 || true)
  pairing=$(ports <<<"$shown" | grep -vx "$port" | head -1 || true)
  [ -n "$code" ] && [ -n "$pairing" ] && break
done
adb exec-out screencap -p > "$pictures/pairing.png"
[ -n "$code" ] && [ -n "$pairing" ] || stuck "the pairing code and address"
echo "pairing on port $pairing"

# The emulator's own network cannot be reached from outside, so let the usual adb carry Ferry's connections.
adb forward tcp:20001 "tcp:$pairing" >/dev/null
adb forward tcp:20002 "tcp:$port" >/dev/null
cd "$here/.."
if ! ./gradlew -p windows androidCheck --console=plain -PcheckArgs="127.0.0.1:20001|$code|127.0.0.1:20002|$pictures|adb shell settings put system user_rotation 1"; then
  echo "Wireless debugging: $(adb shell settings get global adb_wifi_enabled), on port $(adb shell getprop service.adb.tls.port)"
  adb logcat -d | grep -iE " adbd|AdbDebugging|AndroidRuntime" | tail -60
  exit 1
fi
leftover=$(adb shell 'sleep 2; ls /data/local/tmp' | grep ferry || true)
[ -z "$leftover" ] || { echo "left on the phone: $leftover"; exit 1; }
echo "OK: nothing left on the phone"
