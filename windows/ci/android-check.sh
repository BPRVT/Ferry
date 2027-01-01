#!/bin/bash
# Checks Ferry against a real Android: pairs with the emulator that is running, the way a person would
# (Settings → Wireless debugging → Pair device with pairing code), and mirrors it. See AndroidCheck.kt.
#   android-check.sh <folder for pictures>
set -euo pipefail
pictures=$(realpath "$1")
here=$(cd "$(dirname "$0")/.." && pwd)

# What is on the phone's screen, one element per line.
screen() {
  adb shell uiautomator dump /data/local/tmp/ui.xml >/dev/null 2>&1 || true
  adb shell cat /data/local/tmp/ui.xml 2>/dev/null | sed 's/<node/\n<node/g'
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
  echo "not on the screen: $1"; screen | grep -oE 'text="[^"]+"'; adb exec-out screencap -p > "$pictures/stuck.png"; exit 1
}

adb shell settings put global development_settings_enabled 1
adb shell settings put system accelerometer_rotation 0
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell am force-stop com.android.settings
adb shell am start -W -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS --es :settings:fragment_args_key toggle_adb_wireless >/dev/null
sleep 2
tap "Wireless debugging"
sleep 2
tap "Use wireless debugging"
sleep 1
# It asks whether that is wanted at all, and whether on this network.
port=
for try in $(seq 15); do
  port=$(adb shell getprop service.adb.tls.port | tr -d '\r')
  [ "${port:-0}" -gt 0 ] && break
  question=$(screen | grep -oiE 'text="(OK|Allow)"' | head -1 | cut -d'"' -f2 || true)
  [ -z "$question" ] || tap "$question"
  sleep 1
done
echo "wireless debugging is on port $port"
tap "Pair device with pairing code"
sleep 2
shown=$(screen)
adb exec-out screencap -p > "$pictures/pairing.png"
code=$(grep -oE 'text="[0-9]{6}"' <<<"$shown" | head -1 | tr -dc 0-9)
pairing=$(grep -oE 'text="[0-9.]+:[0-9]+"' <<<"$shown" | tail -1 | sed -E 's/.*:([0-9]+)"/\1/')
echo "pairing on port $pairing"

# The emulator's own network cannot be reached from outside, so let the usual adb carry Ferry's connections.
adb forward tcp:20001 "tcp:$pairing" >/dev/null
adb forward tcp:20002 "tcp:$port" >/dev/null
cd "$here/.."
./gradlew -p windows androidCheck --console=plain -PcheckArgs="127.0.0.1:20001|$code|127.0.0.1:20002|$pictures|adb shell settings put system user_rotation 1"
leftover=$(adb shell 'sleep 2; ls /data/local/tmp' | grep ferry || true)
[ -z "$leftover" ] || { echo "left on the phone: $leftover"; exit 1; }
echo "OK: nothing left on the phone"
