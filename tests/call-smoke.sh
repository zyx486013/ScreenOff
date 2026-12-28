#!/usr/bin/env bash
# For a disposable, rootable Android Emulator only.
set -euo pipefail
pkg=com.tile.screenoff
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
adb root
adb wait-for-device
test "$(adb shell id -u | tr -d '\r')" = 0
trap 'adb emu gsm cancel 5551234 >/dev/null || true; adb logcat -d -s ScreenOff AndroidRuntime Parcel Bundle; adb shell dumpsys power | grep -i ScreenOff || true' EXIT
adb shell setprop log.tag.ScreenOff DEBUG
adb shell am force-stop "$pkg"
adb shell pm grant "$pkg" android.permission.READ_PHONE_STATE
dir=/data/user/0/$pkg
uid=$(adb shell stat -c %u "$dir" | tr -d '\r')
adb shell "mkdir -p $dir/shared_prefs; cat >$dir/shared_prefs/s.xml" <<'PREFS'
<map>
  <boolean name="first" value="false" />
  <boolean name="volume" value="true" />
  <boolean name="call_wake" value="true" />
  <boolean name="float" value="false" />
</map>
PREFS
adb shell "chown -R $uid:$uid $dir/shared_prefs; restorecon -R $dir/shared_prefs"
adb shell am start -W -n "$pkg/.MainActivity"
adb shell settings put secure enabled_accessibility_services "$pkg/.GlobalService"
adb shell settings put secure accessibility_enabled 1
sleep 3
apk=$(adb shell pm path "$pkg" | sed -n '1s/^package://p' | tr -d '\r')
adb shell "CLASSPATH=$apk nohup app_process /system/bin $pkg.ScreenController --client $uid </dev/null >/data/local/tmp/screenoff-smoke.log 2>&1 &"
sleep 4
adb shell cat /data/local/tmp/screenoff-smoke.log
adb shell input keyevent HOME
sleep 1
adb shell dumpsys accessibility | grep -iE 'screenoff|filter_key|bound services' || true
adb shell cat "$dir/shared_prefs/s.xml"
# Select the emulator's built-in volume-key device by capability.
devices=$(adb shell getevent -pl | tr -d '\r')
echo "$devices" | grep -E 'add device|name:|KEY_VOLUME' || true
keydev=$(awk '/add device/{dev=$NF}/KEY_VOLUMEDOWN/{print dev;exit}' <<<"$devices")
volume() {
  local code=114
  if [[ $1 = KEY_VOLUMEUP ]]; then code=115; fi
  if [[ $keydev =~ ^/dev/input/event[0-9]+$ ]]; then
    adb shell "sendevent $keydev 1 $code 1 && sendevent $keydev 0 0 0 && sleep 0.08 && sendevent $keydev 1 $code 0 && sendevent $keydev 0 0 0"
  else
    adb shell input keyevent "${1/KEY_VOLUME/VOLUME_}"
  fi
}
expect_lock() {
  for i in {1..16}; do
    power=$(adb shell dumpsys power)
    actual=off
    if grep -q "SCREEN_BRIGHT_WAKE_LOCK.*ScreenOff:keepScreenOn" <<<"$power"; then actual=on; fi
    if [[ "$actual" == "$1" ]]; then echo "PASS $2 (lock $actual)"; return; fi
    sleep .5
  done
  adb shell dumpsys accessibility | head -55 || true
  adb shell dumpsys input | grep -i -E 'filter|volume_' | tail -30 || true
  adb shell dumpsys telephony.registry | grep mCallState || true
  adb shell input keyevent VOLUME_DOWN
  sleep 1
  adb shell dumpsys power | grep 'ScreenOff:' || true
  adb shell dumpsys activity broadcasts | grep -i -A6 'act=action.ScrOff' | head -20 || true
  adb shell cat "$dir/shared_prefs/state.xml" || true
  adb shell dumpsys power | grep -Ei 'wake.lock|wakefulness' | tail -30 || true
  adb shell cat /data/local/tmp/screenoff-smoke.log
  echo "FAIL $2 (expected $1, got $actual)"
  exit 1
}
adb shell am start -W -n "$pkg/.ScrOff"
expect_lock on 'shortcut activation'
adb shell am start -W -n "$pkg/.ScrOn"
expect_lock off 'shortcut exit'
sleep 1
adb shell am start -W -n "$pkg/.ScrOff"
expect_lock on 'enter before call'
adb emu gsm call 5551234
expect_lock off 'release on ringing'
sleep 1
adb shell cat "$dir/shared_prefs/state.xml" | grep 'name="last" value="1"'
adb emu gsm accept 5551234
sleep 2
volume KEY_VOLUMEDOWN
sleep 1
expect_lock off 'pass volume to call'
adb emu gsm cancel 5551234
sleep 3
expect_lock off 'no automatic blackout after hang-up'
volume KEY_VOLUMEDOWN
expect_lock on 'first key after hang-up'
adb emu gsm call 5551234
expect_lock off 'second incoming call'
adb emu gsm cancel 5551234
sleep 3
volume KEY_VOLUMEDOWN
expect_lock on 'first key after unanswered call'
volume KEY_VOLUMEUP
expect_lock off 'manual exit'
