#!/usr/bin/env bash
set -euo pipefail

adb="$ANDROID_HOME/platform-tools/adb"
aapt="$ANDROID_HOME/build-tools/37.0.0/aapt"
signer="$ANDROID_HOME/build-tools/37.0.0/apksigner"
package_name=com.android.purebilibili.debug
# Resolve the same pinned AAR via Gitee's contents API; the raw-CDN redirect can time out.
aar_dir="$RUNNER_TEMP/sharedview-kit"
mkdir -p "$aar_dir"
curl -fsSL --retry 3 --max-time 30 'https://gitee.com/api/v5/repos/itgsa_sharedviewkit/SharedViewDemo/contents/app/libs/sharedview-kit-1.0.0.6.aar?ref=8a353abbd49ca922ae70253236efab81c68f1c3c' |
  python3 -c 'import base64, json, sys; sys.stdout.buffer.write(base64.b64decode(json.load(sys.stdin)["content"]))' \
  > "$aar_dir/sharedview-kit-1.0.0.6.aar"
(cd "$aar_dir" && printf '%s\n' '3aa639d89ea1d4a5f299f02ca5ea7e1491c36e358677e3988a81563a94a47b24  sharedview-kit-1.0.0.6.aar' | sha256sum -c -)
export BILIPAI_DIAGNOSTICS_AAR_DIR="$aar_dir"
cat > "$RUNNER_TEMP/bilipai-sharedview.init.gradle" <<'GRADLE'
gradle.settingsEvaluated { settings ->
    def repository = settings.dependencyResolutionManagement.repositories.findByName("SharedViewKit")
    repository?.setUrl(new File(System.getenv("BILIPAI_DIAGNOSTICS_AAR_DIR")).toURI())
}
GRADLE
a() { "$adb" -s emulator-5554 "$@"; }

export ANDROID_USER_HOME="$RUNNER_TEMP/bilipai-android"
export ANDROID_AVD_HOME="$ANDROID_USER_HOME/avd"
mkdir -p "$ANDROID_AVD_HOME"
emulator="$ANDROID_HOME/emulator/emulator"
avd=bilipai-api36
"$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd --force --name "$avd"   --path "$ANDROID_AVD_HOME/$avd.avd" --package "system-images;android-36;google_apis;x86_64" <<< no
"$emulator" -avd "$avd" -port 5554 -accel on -no-window -no-snapshot -no-boot-anim -no-metrics -gpu swiftshader   > "$RUNNER_TEMP/emulator.log" 2>&1 &
emu_pid=$!
cleanup() {
  status=$?
  if (( status != 0 )); then tail -80 "$RUNNER_TEMP/emulator.log"; fi
  timeout 5 "$adb" -s emulator-5554 emu kill || kill "$emu_pid" 2>/dev/null || true
}
trap cleanup EXIT
"$adb" start-server
boot_ok=0
for attempt in {1..90}; do
  kill -0 "$emu_pid"
  boot="$(timeout 5 "$adb" -s emulator-5554 shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
  if [[ "$boot" == 1 ]]; then boot_ok=1; break; fi
  sleep 3
done
[[ "$boot_ok" == 1 ]]
a shell getprop ro.product.cpu.abilist | grep -F arm64-v8a
a shell input keyevent KEYCODE_WAKEUP
a shell wm dismiss-keyguard

if ! command -v ffmpeg >/dev/null; then sudo apt-get update -qq && sudo apt-get install -y ffmpeg; fi
assets=app/src/debug/assets
ffmpeg -hide_banner -loglevel error -stream_loop 3 -i "$assets/player_speed_video.mp4"   -stream_loop 3 -i "$assets/player_speed_hires.flac" -map 0:v:0 -map 1:a:0 -t 120 -c:v copy -c:a aac "$RUNNER_TEMP/local-av.mp4"
cat > "$RUNNER_TEMP/download_tasks.json" <<TASKS
[{"bvid":"BV1E2ETest01","cid":1,"title":"Local A/V fixture","cover":"","ownerName":"","ownerFace":"","duration":120,"quality":16,"qualityDesc":"local","videoUrl":"","audioUrl":"","status":"COMPLETED","progress":1.0,"filePath":"/data/user/0/$package_name/files/local-av.mp4"}]
TASKS

check_playback() {
  local out=$1 test_package=$2 candidate=$3
  timeout 240 "$adb" -s emulator-5554 shell am instrument -w -r -e source offline -e candidate "$candidate"     -e class com.android.purebilibili.feature.video.BackgroundAudioLifecycleEmulatorTest     "$test_package/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$out/instrumentation.txt" || true
  a logcat -d -v threadtime -s BiliPaiAudioProbe:I BiliPaiEmulatorE2E:I '*:S' | tee "$out/playback.txt"
  grep -Eq '^OK \(1 test\)' "$out/instrumentation.txt" || return 1
  for event in app_background background_policy background_tracks_before background_tracks_after track_init audio_input audio_advancing heartbeat foreground_tracks_after first_frame; do
    grep -q " event=$event " "$out/playback.txt" || return 1
  done
  grep -q 'sample=60s' "$out/playback.txt" || return 1
  grep -q 'returned to foreground with A/V passed' "$out/playback.txt"
}

# Restore upstream context before applying the PR diff, then inject the same hooks again.
git diff -- app/src/main/java > "$RUNNER_TEMP/diagnostic-hooks.diff"
test -s "$RUNNER_TEMP/diagnostic-hooks.diff"

status=0
for variant in baseline candidate; do
  out="device-diagnostics/$variant"
  mkdir -p "$out"
  candidate=false
  if [[ "$variant" == candidate ]]; then
    candidate=true
    cp "$RUNNER_TEMP/diagnostics/background-audio.diff" "$out/"
    git apply --reverse "$RUNNER_TEMP/diagnostic-hooks.diff"
    git apply "$out/background-audio.diff"
    python3 "$RUNNER_TEMP/diagnostics/inject-audio-probe.py" "$RUNNER_TEMP/diagnostics/AudioOutputProbe.kt"
  fi
  echo "$REVISION $variant" | tee "$out/source.txt"
  ./gradlew --init-script "$RUNNER_TEMP/bilipai-sharedview.init.gradle" --no-daemon --max-workers=4 :app:assembleDebug :app:assembleDebugAndroidTest
  dbg="$(find app/build/outputs/apk/debug -maxdepth 1 -name '*.apk' -print -quit)"
  tst="$(find app/build/outputs/apk/androidTest/debug -maxdepth 1 -name '*.apk' -print -quit)"
  test -s "$dbg" && test -s "$tst"
  cp "$dbg" "$out/BiliPai-debug.apk"
  (cd "$out" && sha256sum BiliPai-debug.apk | tee SHA256SUMS && sha256sum -c SHA256SUMS)
  "$aapt" dump badging "$out/BiliPai-debug.apk" | grep -E '^(package:|native-code:)' | tee "$out/apk.txt"
  grep -q "name='$package_name'" "$out/apk.txt"
  grep -q "'arm64-v8a'" "$out/apk.txt"
  "$signer" verify --print-certs "$out/BiliPai-debug.apk" | tee -a "$out/apk.txt"
  awk '/ certificate SHA-256 digest: / { print $NF }' "$out/apk.txt" | sort -u > "$out/certificate.txt"
  grep -Eq '^[0-9a-f]{64}$' "$out/certificate.txt"
  if [[ "$candidate" == true ]]; then
    diff device-diagnostics/{baseline,candidate}/certificate.txt
    a install -r "$out/BiliPai-debug.apk" | tee "$out/upgrade-install.txt"
    grep -qx 'Success' "$out/upgrade-install.txt"
    a uninstall "$package_name"
  fi
  a shell getprop ro.build.fingerprint > "$out/emulator-image.txt"
  a install "$out/BiliPai-debug.apk"
  a install "$tst"
  test_package="$("$aapt" dump badging "$tst" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")"
  entry="$(a shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER "$package_name" | tail -1 | tr -d '\r')"
  a shell am start -W -n "$entry" | tee "$out/cold-launch.txt"
  grep -q '^Status: ok' "$out/cold-launch.txt"
  a shell am force-stop "$package_name"
  a shell run-as "$package_name" mkdir -p files
  a shell -T run-as "$package_name" tee files/local-av.mp4 < "$RUNNER_TEMP/local-av.mp4" >/dev/null
  a shell -T run-as "$package_name" tee files/download_tasks.json < "$RUNNER_TEMP/download_tasks.json" >/dev/null
  a logcat -c
  if ! check_playback "$out" "$test_package" "$candidate"; then status=1; fi
  a uninstall "$test_package"
  if [[ "$candidate" == true ]]; then a uninstall "$package_name"; fi
done
exit "$status"
