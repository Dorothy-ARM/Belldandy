#!/usr/bin/env bash
# Use only a fresh GitHub hosted VM, never a developer's connected phone.
set -euo pipefail
[[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_ENVIRONMENT:-}" == github-hosted ]]
[[ "${RUNNER_OS:-}" == Linux ]]
image='system-images;android-35;google_apis;x86_64'
sdkmanager "emulator" "$image"
sudo chgrp "$(id -gn)" /dev/kvm
sudo chmod g+rw /dev/kvm
export ANDROID_USER_HOME="$RUNNER_TEMP/android"
export ANDROID_EMULATOR_HOME="$ANDROID_USER_HOME"
export ANDROID_AVD_HOME="$ANDROID_USER_HOME/avd"
mkdir -p "$ANDROID_AVD_HOME"
avdmanager create avd -n hsa-isolation -k "$image" --device pixel_5 \
  --path "$ANDROID_AVD_HOME/hsa-isolation.avd" --force <<<no
# Different command-line tools may write the index in a different Android home.
if [[ ! -s "$ANDROID_AVD_HOME/hsa-isolation.ini" ]]; then
  test -s "$ANDROID_AVD_HOME/hsa-isolation.avd/config.ini"
  printf 'avd.ini.encoding=UTF-8\npath=%s\ntarget=android-35\n' \
    "$ANDROID_AVD_HOME/hsa-isolation.avd" > "$ANDROID_AVD_HOME/hsa-isolation.ini"
fi
"$ANDROID_HOME/emulator/emulator" -list-avds | grep -Fx hsa-isolation
export ANDROID_SERIAL=emulator-5554
adb start-server
"$ANDROID_HOME/emulator/emulator" -avd hsa-isolation -port 5554 -no-window -no-audio \
  -no-boot-anim -no-snapshot -gpu swiftshader -cores 2 -memory 3072 \
  > "$RUNNER_TEMP/hsa-emulator.log" 2>&1 &
emu_pid=$!
trap 'adb emu kill >/dev/null 2>&1 || true' EXIT
for attempt in {1..120}; do
  if ! kill -0 "$emu_pid" 2>/dev/null; then tail -100 "$RUNNER_TEMP/hsa-emulator.log"; exit 1; fi
  if [[ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]]; then break; fi
  sleep 3
done
[[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" == 1 ]]
adb shell input keyevent 82
for key in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb shell settings put global "$key" 0
done
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
tests=(
  dictionary.DictionaryLanguagesNativeTest
  features.reader.ProfileIsolationWebViewTest
  features.reader.ContentLanguageSelectionWebViewTest#readerAndRecursivePopupUseTheSelectedLanguagePolicy
  features.dictionary.LookupPopupMiningWebViewTest
  features.anki.AnkiHandlebarEditorTest#bothFuriganaFormatsCanBeInsertedFromTheSameSearch
  features.statistics.StatisticsNavigationTest#firstLoadWaitsForRealStatisticsAndRefreshKeepsTheDashboard
  features.sasayaki.SasayakiSubtitleExportTest
)
status=0
for test in "${tests[@]}"; do
  printf '\nRunning %s\n' "$test"
  report="$RUNNER_TEMP/$test.log"
  if ! timeout 140 adb shell am instrument -w -e class "moe.antimony.hoshi.$test" \
     moe.antimony.hoshi.debug.test/androidx.test.runner.AndroidJUnitRunner | tee "$report" ||
     ! grep -Eq '^OK \([1-9][0-9]* tests?\)' "$report"; then
    status=1
    adb logcat -b crash -d -t 40
  fi
done
exit "$status"
