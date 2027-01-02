#!/usr/bin/env bash
# Install the debug app on the running emulator and run its tests.
# Leaves screenshots and the app's log in the folder given as $1.
set -euo pipefail
out=$1
mkdir -p "$out"
app=io.github.nikolasdmn.crate
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# Room for the whole run, so a failure late on can still be traced.
adb logcat -G 32M
adb logcat -c
# A slow emulator's own launcher can stop answering, and its dialog then covers every screenshot.
adb shell settings put global hide_error_dialogs 1
# One that is up by now stays up until the launcher is gone. Android starts it again.
adb shell am force-stop com.google.android.apps.nexuslauncher || true
run() {
  local ended=0
  timeout 600 adb shell am instrument -w -e class "crate.app.$1" "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee "$out/$1.txt" || ended=$?
  if [ "$ended" = 124 ]; then stuck "$1"; fi
}
# Shows in the log what a test that never ended was waiting for. None of this may stop the other tests.
stuck() {
  echo "$1 did not end"
  adb exec-out screencap -p >"$out/$1-stuck.png" || true
  adb shell dumpsys activity activities | grep -E "topResumedActivity|ResumedActivity" || true
  adb logcat -d -t 400 | grep -E "crate|ActivityTaskManager|AndroidRuntime|TestRunner|ANR" | tail -60 || true
  timeout 30 adb root || true
  timeout 30 adb wait-for-device || true
  timeout 60 adb shell "debuggerd -j \$(pidof $app)" | grep -A40 -E '^"(main|Instr|DefaultDispatcher)' | head -200 || true
  timeout 30 adb unroot || true
  timeout 30 adb wait-for-device || true
  timeout 30 adb shell am force-stop "$app" || true
}
# Downloads wait for Wi-Fi, which a freshly booted emulator can take a while to join.
# Android counts a network as working only after reaching the internet to check it. An emulator that booted
# without a network never managed that after joining again, and downloads then wait for Wi-Fi all run.
# The tests only talk to this machine, so the check is switched off.
adb shell settings put global captive_portal_mode 0
wifi() { adb shell cmd wifi status | grep -q "connected to"; }
adb shell svc wifi enable || true
for _ in $(seq 60); do wifi && break; sleep 2; done
wifi || { echo "The emulator has not joined its Wi-Fi."; adb shell cmd wifi status || true; }
# The first test fetches a file from this machine straight away, and has met "Failed to connect" just after
# the emulator booted. Wait until the emulator gets there, and say which side is at fault if it never does.
reach() { adb shell 'echo | nc -w 2 10.0.2.2 8000 >/dev/null'; }
for _ in $(seq 30); do reach && break; sleep 2; done
# It has booted with no network at all ("Network is unreachable"). Joining again has to be asked for.
if ! reach; then
  adb shell svc wifi disable || true
  adb shell svc data disable || true
  sleep 5
  adb shell svc data enable || true
  adb shell svc wifi enable || true
  for _ in $(seq 60); do reach && break; sleep 2; done
fi
if ! reach; then
  echo "The emulator cannot reach port 8000 of this machine."
  curl -sS -o /dev/null -w 'Here it answers %{http_code}\n' http://localhost:8000/ || true
  cat "$out/../files.log" || true
fi
# Joined is not enough: downloads are held until Android has checked that the Wi-Fi leads somewhere.
validated() { adb shell dumpsys connectivity | grep -q 'Transports: WIFI.*[&: ]VALIDATED'; }
for _ in $(seq 15); do validated && break; sleep 2; done
# A network that was already up keeps its old verdict until it is joined again. Switching Wi-Fi on does not always
# make the emulator join either, so its network is also asked for by name, a few times if needed.
for _ in 1 2 3 4 5; do
  validated && reach && break
  adb shell svc wifi disable || true
  sleep 3
  adb shell svc wifi enable || true
  sleep 5
  adb shell cmd wifi connect-network AndroidWifi open || true
  for _ in $(seq 20); do validated && reach && break; sleep 2; done
done
# Without it most tests can only time out, which hides what is wrong.
if ! { validated && reach; }; then
  echo "The emulator's Wi-Fi never worked, so the tests were not run."
  adb shell cmd wifi status || true
  adb shell cmd wifi list-scan-results || true
  adb shell dumpsys connectivity | grep "Transports:" | head -5 || true
  exit 1
fi
run ListeningTest
# For a download that never starts: which network the phone was on by then.
grep -q "^OK (" "$out/ListeningTest.txt" || adb shell cmd wifi status || true
# The second test starts in a new process, as after the phone was restarted.
adb shell am force-stop "$app"
run ResumeTest
# The other tests need the debug build. This is the one people get, with the unused code left out: it has to open
# on the same library and go on with the same queue.
released() {
  local tools apk=$out/release.apk
  tools=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
  "$tools/zipalign" -f -P 16 4 app/build/outputs/apk/release/app-release-unsigned.apk "$apk"
  "$tools/apksigner" sign --ks ~/.android/debug.keystore --ks-pass pass:android "$apk"
  ls -l "$apk"
  adb install -r "$apk"
  adb shell am force-stop "$app"
  for _ in 1 2 3 4 5; do
    adb shell am start -W -n "$app/crate.app.MainActivity" | grep TotalTime
    sleep 5
    adb shell am force-stop "$app"
  done
  adb shell am start -W -n "$app/crate.app.MainActivity"
  sleep 8
  adb shell uiautomator dump /data/local/tmp/window.xml
  adb exec-out screencap -p >"$out/release.png"
  adb shell cat /data/local/tmp/window.xml >"$out/release.xml"
  grep -q "Continue listening" "$out/release.xml" || return 1
  # Shown when reading from the server went wrong.
  if grep -q "Offline" "$out/release.xml"; then return 1; fi
  adb shell input keyevent KEYCODE_MEDIA_PLAY
  for _ in $(seq 15); do
    adb shell dumpsys media_session | grep -q "state=PLAYING" && return 0
    sleep 1
  done
  return 1
}
if released; then echo "OK (release)" >"$out/Release.txt"; else
  echo "The release build did not open and play."
  grep -oE '(text|content-desc)="[^"]+"' "$out/release.xml" | head -40 || true
fi
adb shell am force-stop "$app"
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell appwidget grantbind --package "$app" --user 0
run OutsideTest
adb shell am force-stop "$app"
run ExtrasTest
run ServersTest
# A ten inch tablet, on its side and upright.
adb shell wm density 320
adb shell wm size 2560x1600
run TabletTest
cp "$out/TabletTest.txt" "$out/TabletWide.txt"
adb shell wm size 1600x2560
run TabletTest
adb shell wm size reset
adb shell wm density reset
adb shell am force-stop "$app"
run CastTest
run DiaryTest
# One test leaves its queue and settings for the next, so a process holds only what belongs together.
for group in AheadTest QueueTest PlayerTest LibraryTest; do
  adb shell am force-stop "$app"
  run "$group"
done
adb shell am force-stop "$app"
python3 -m http.server 8001 --directory app/build/outputs/apk >/dev/null 2>&1 &
web=$!
run UpdateTest
kill "$web"
adb pull "/sdcard/Android/data/$app/files/shots" "$out/" || true
# The log is only for reading. An emulator that died after the last test must not turn passes into a failure.
adb logcat -d >"$out/log.txt" || echo "The emulator was gone before its log could be read"
grep -E "crate-test:|D Crossfade" "$out/log.txt" || true
# The same release build as above, now on a phone that never had the app.
python3 testservers/released.py "$out/release.apk" "$out" | tee "$out/Fresh.txt" || true
rm -f "$out/release.apk"
# Why a song would not play.
grep -A 12 "Playback error" "$out/log.txt" | head -60 || true
grep -A 12 "FATAL EXCEPTION" "$out/log.txt" || true
grep -q "^OK (" "$out/ListeningTest.txt"
grep -q "^OK (" "$out/ResumeTest.txt"
grep -q "^OK (" "$out/Release.txt"
grep -q "^OK (" "$out/Fresh.txt"
grep -q "^OK (" "$out/OutsideTest.txt"
grep -q "^OK (" "$out/ExtrasTest.txt"
grep -q "^OK (" "$out/ServersTest.txt"
grep -q "^OK (" "$out/TabletWide.txt"
grep -q "^OK (" "$out/TabletTest.txt"
grep -q "^OK (" "$out/CastTest.txt"
grep -q "^OK (" "$out/DiaryTest.txt"
grep -q "^OK (" "$out/AheadTest.txt"
grep -q "^OK (" "$out/QueueTest.txt"
grep -q "^OK (" "$out/PlayerTest.txt"
grep -q "^OK (" "$out/LibraryTest.txt"
grep -q "^OK (" "$out/UpdateTest.txt"
