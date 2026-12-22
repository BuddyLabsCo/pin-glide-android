#!/usr/bin/env bash
set -euo pipefail

: "${ANDROID_SERIAL:?Select a dedicated, fresh development emulator}"
[[ "$ANDROID_SERIAL" =~ ^emulator-[0-9]+$ ]]
# Git Bash must pass Android paths and component names through to adb unchanged.
export MSYS2_ARG_CONV_EXCL='*'

app=com.buddylabs.pinglide.dev
activity="$app/com.buddylabs.pinglide.app.MainActivity"
runner="$app.test/com.buddylabs.pinglide.app.PinGlideTestRunner"
test_class=com.buddylabs.pinglide.smoke.SuccessfulSenderSmokeTest
run_id=$(node -e 'process.stdout.write(require("node:crypto").randomBytes(12).toString("hex"))')
reports=build/successful-sender-smoke/$run_id
mkdir -p "$reports"
original_name=null
cleanup_needed=false
name_changed=false

run_phase() {
  local method=$1 cleanup_only=$2 output
  local result=0 failures=1 failure='<failure message="Smoke instrumentation failed; see safe diagnostics"/>'
  # Instrumentation can include exception messages from external libraries. Retain only the result.
  output=$(timeout --kill-after=30s 25m adb shell am instrument -w -r \
    -e class "$test_class#$method" -e smokeRunId "$run_id" \
    -e smokeCleanupOnly "$cleanup_only" "$runner" 2>&1) || result=$?
  output=${output//$'\r'/}
  if [[ "$result" == 0 ]] && grep -Fxq 'OK (1 test)' <<< "$output" &&
      grep -Fxq 'INSTRUMENTATION_STATUS_CODE: 0' <<< "$output" &&
      grep -Fxq 'INSTRUMENTATION_CODE: -1' <<< "$output" &&
      ! grep -Fxq 'FAILURES!!!' <<< "$output"; then
    failures=0
    failure=''
  fi
  printf '<testsuite name="%s" tests="1" failures="%s"><testcase classname="%s" name="%s">%s</testcase></testsuite>\n' \
    "$method" "$failures" "$test_class" "$method" "$failure" > "$reports/$method.xml" || return 1
  printf '%s (cleanup-only=%s): %s\n' "$method" "$cleanup_only" "$([[ "$failures" == 0 ]] && echo passed || echo failed)"
  [[ "$failures" == 0 ]]
}

collect_failure() {
  # Only allow fixed smoke milestones and numeric HTTP status codes through. Browser
  # and library logs can contain OIDC URLs, credentials, keys or message content.
  local logs focus
  logs=$(timeout 30s adb logcat -d -v brief -s SenderSmoke:I SenderSmokeService:I '*:S' 2>/dev/null) || true
  printf '%s\n' "$logs" | tr -d '\r' | grep -E '^I/SenderSmoke\( *[0-9]+\): (Browser form submitted|Login started|Login established|Pairing started|Pairing activated|Restore started|Target restored|Test message received|Teardown started|Teardown verified|Cleanup started|Cleanup verified|Smoke phase failed)$' > "$reports/logcat.txt" || true
  printf '%s\n' "$logs" | tr -d '\r' | grep -E '^I/SenderSmokeService\( *[0-9]+\): (HTTP [1-5][0-9]{2}|HTTP transport failure|Login (Restoring|Entry|Cancelled|Loading|Error|Unavailable|RestorationError|StorageError|FirstDevice|Revoked|Welcome)|Delivery (Received|Offline|Rejected|SendFailed|AckTimeout|Interrupted|RequestError|InvalidPairing|InvalidPayload|UnsupportedEncryption|DuplicateTarget|Uncertain|NoKey|LoginRequired|AccessRefreshed|null))$' > "$reports/service-diagnostics.txt" || true

  focus=$(timeout 30s adb shell dumpsys window 2>/dev/null | grep 'mCurrentFocus=' || true)
  case "$focus" in
    *" $activity}"*) echo 'Foreground at collection: Sender' ;;
    *' com.android.chrome/'*) echo 'Foreground at collection: Chrome' ;;
    *) echo 'Foreground at collection: other or unavailable' ;;
  esac > "$reports/ui-evidence.txt"

  # Capture the Sender's fresh startup UI only after closing the browser and stopping
  # the original process, so no credential form, callback URL or keyboard is visible.
  if timeout 30s adb shell am force-stop com.android.chrome >/dev/null 2>&1 &&
      timeout 30s adb shell am force-stop "$app" >/dev/null 2>&1 &&
      timeout 30s adb shell input keyevent KEYCODE_HOME >/dev/null 2>&1 &&
      timeout 30s adb shell am start -W -n "$activity" >/dev/null 2>&1; then
    sleep 2
    focus=$(timeout 30s adb shell dumpsys window 2>/dev/null | grep 'mCurrentFocus=' || true)
    if [[ "$focus" == *" $activity}"* ]] &&
        timeout 30s adb exec-out screencap -p > "$reports/post-failure-sender.png" 2>/dev/null; then
      echo 'Sender startup screenshot captured' >> "$reports/ui-evidence.txt"
      return
    fi
  fi
  rm -f -- "$reports/post-failure-sender.png"
  echo 'Sender startup screenshot unavailable' >> "$reports/ui-evidence.txt"
}

finish() {
  local status=$? cleanup_only=true
  trap - EXIT
  if [[ "$status" == 0 ]]; then cleanup_only=false; fi
  if [[ "$cleanup_needed" == true ]]; then
    # Force-stop kills instrumentation itself; the second invocation opens the protected checkpoint.
    if ! timeout 30s adb shell am force-stop "$app" >/dev/null 2>&1; then status=1; cleanup_only=true; fi
    if ! timeout 30s adb shell am start -W -n "$activity" >/dev/null 2>&1; then status=1; cleanup_only=true; fi
    if ! run_phase restoreDeliverAndTeardown "$cleanup_only"; then status=1; fi
  fi
  if [[ "$name_changed" == true ]]; then
    if [[ "$original_name" == null ]]; then
      timeout 30s adb shell settings delete global device_name >/dev/null 2>&1 || status=1
    else
      timeout 30s adb shell settings put global device_name "'${original_name//\'/\'\\\'\'}'" >/dev/null 2>&1 || status=1
    fi
  fi
  if [[ "$status" != 0 ]]; then
    if [[ ! -f "$reports/loginAndPair.xml" ]]; then
      printf '<testsuite name="setup" tests="1" failures="1"><testcase name="setup"><failure message="Smoke setup failed"/></testcase></testsuite>\n' > "$reports/setup.xml"
    fi
    collect_failure
    printf 'Smoke failure evidence: %s\n' "$reports"
  fi
  exit "$status"
}

trap finish EXIT
trap 'exit 130' INT TERM
original_name=$(timeout 30s adb shell settings get global device_name 2>/dev/null | tr -d '\r')
timeout 30s adb logcat -c >/dev/null 2>&1
timeout 120s adb install -r app/build/outputs/apk/debug/app-debug.apk >/dev/null 2>&1
timeout 120s adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk >/dev/null 2>&1
timeout 30s adb shell pm grant "$app" android.permission.RECEIVE_SMS >/dev/null 2>&1
name_changed=true
timeout 30s adb shell settings put global device_name "'Smoke Sender $run_id'" >/dev/null 2>&1
cleanup_needed=true
timeout 30s adb shell am start -W -n "$activity" >/dev/null 2>&1
run_phase loginAndPair false
