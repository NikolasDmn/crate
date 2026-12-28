#!/usr/bin/env bash
# Install the debug app on the running emulator and run its tests.
# Leaves screenshots and the app's log in the folder given as $1.
set -euo pipefail
out=$1
mkdir -p "$out"
app=io.github.nikolasdmn.crate
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -c
timeout 600 adb shell am instrument -w "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee "$out/result.txt" || true
adb pull "/sdcard/Android/data/$app/files/shots" "$out/" || true
adb logcat -d >"$out/log.txt"
grep GAPLESS "$out/log.txt" || true
grep -q "^OK (" "$out/result.txt"
