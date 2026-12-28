#!/usr/bin/env bash
# For a disposable, rootable Android Emulator only.
set -euo pipefail
pkg=com.tile.screenoff
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
adb root
adb wait-for-device
test "$(adb shell id -u | tr -d '\r')" = 0
trap 'adb emu gsm cancel 5551234 >/dev/null || true; adb logcat -d -s ScreenOff AndroidRuntime; adb shell dumpsys power | grep -i ScreenOff || true' EXIT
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
expect_lock() {
  for i in {1..16}; do
    power=$(adb shell dumpsys power)
    actual=off
    if grep -q "SCREEN_BRIGHT_WAKE_LOCK.*ScreenOff:keepScreenOn" <<<"$power"; then actual=on; fi
    if [[ "$actual" == "$1" ]]; then echo "PASS $2 (lock $actual)"; return; fi
    sleep .5
  done
  echo "FAIL $2 (expected $1, got $actual)"
  exit 1
}
adb shell input keyevent VOLUME_DOWN
expect_lock on 'enter via key'
adb emu gsm call 5551234
expect_lock off 'release on ringing'
adb emu gsm accept 5551234
sleep 2
adb shell input keyevent VOLUME_DOWN
sleep 1
expect_lock off 'pass volume to call'
adb emu gsm cancel 5551234
sleep 3
expect_lock off 'no automatic blackout after hang-up'
adb shell input keyevent VOLUME_DOWN
expect_lock on 'first key after hang-up'
adb emu gsm call 5551234
expect_lock off 'second incoming call'
adb emu gsm cancel 5551234
sleep 3
adb shell input keyevent VOLUME_DOWN
expect_lock on 'first key after unanswered call'
adb shell input keyevent VOLUME_UP
expect_lock off 'manual exit'
