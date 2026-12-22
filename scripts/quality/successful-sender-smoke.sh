#!/usr/bin/env bash
set -euo pipefail

: "${ANDROID_SERIAL:?Select a dedicated, fresh development emulator}"
[[ "$ANDROID_SERIAL" =~ ^emulator-[0-9]+$ ]]

app=com.buddylabs.pinglide.dev
activity="$app/com.buddylabs.pinglide.app.MainActivity"
runner="$app.test/com.buddylabs.pinglide.app.PinGlideTestRunner"
test_class=com.buddylabs.pinglide.smoke.SuccessfulSenderSmokeTest
run_id=$(node -e 'process.stdout.write(require("node:crypto").randomBytes(12).toString("hex"))')
original_name=$(adb shell settings get global device_name | tr -d '\r')

run_phase() {
  local method=$1 cleanup_only=$2 output
  local result=0
  output=$(timeout --kill-after=30s 25m adb shell am instrument -w -r \
    -e class "$test_class#$method" -e smokeRunId "$run_id" \
    -e smokeCleanupOnly "$cleanup_only" "$runner") || result=$?
  printf '%s\n' "$output"
  [[ "$result" == 0 && "$output" == *"OK (1 test)"* && "$output" == *"INSTRUMENTATION_CODE: -1"* ]]
}

finish() {
  local status=$? cleanup_only=true
  trap - EXIT
  if [[ "$status" == 0 ]]; then cleanup_only=false; fi
  # Force-stop kills instrumentation itself; the second invocation opens the protected checkpoint.
  adb shell am force-stop "$app" || status=1
  if ! adb shell am start -W -n "$activity"; then status=1; fi
  if ! run_phase restoreDeliverAndTeardown "$cleanup_only"; then status=1; fi
  if [[ "$original_name" == null ]]; then
    adb shell settings delete global device_name || status=1
  else
    adb shell settings put global device_name "'${original_name//\'/\'\\\'\'}'" || status=1
  fi
  exit "$status"
}

adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm grant "$app" android.permission.RECEIVE_SMS
adb shell settings put global device_name "'Smoke Sender $run_id'"
trap finish EXIT
trap 'exit 130' INT TERM
adb shell am start -W -n "$activity"
run_phase loginAndPair false
