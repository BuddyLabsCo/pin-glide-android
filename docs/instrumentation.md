# Android Instrumentation

CI: Actions → **Android Instrumentation** → **Run workflow** (select ref).

The `manual-instrumentation` job shares the [Instrumentation action](../.github/actions/run-instrumentation/action.yml)
with the `instrumentation` job in **Android quality**.
Quality runs the suite on main and UI/SMS-facing PRs. PR selection includes `ui/`, `domain/identity/`,
`domain/pairing/`, `domain/settings/`, and
`domain/forwarding/PairingTestMessage.kt`, `domain/forwarding/SmsForwarding.kt`
and `platform/sms/` under the main Kotlin package,
`app/src/main/res/`, `app/src/androidTest/`, and `app/src/testShared/`. Other PRs still compile
the Instrumentation APK unless the change is documentation-only.
Formatting and file-size checks run on every PR. Uncertain comparisons
select the full baseline.

Quality jobs restore Gradle and npm download caches; only main pushes
write caches, with the Android job owning the shared npm cache.

## Local execution

Install the SDK pinned in [the shared SDK setup action](../.github/actions/setup-android-sdk/action.yml), the emulator and image pinned in [the shared emulator setup action](../.github/actions/setup-instrumentation-emulator/action.yml), and the toolchain pinned in [the Instrumentation action](../.github/actions/run-instrumentation/action.yml). Authenticate `gh` and use a dedicated accelerated Google APIs (non-Play-Store) emulator.

```sh
bash ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
echo no | avdmanager create avd -n pinglide-instrumentation \
  -k 'system-images;android-37.0;google_apis;x86_64' -d pixel_2
emulator -avd pinglide-instrumentation -port 5556 \
  -no-window -no-snapshot -no-audio -no-boot-anim -gpu swiftshader_indirect \
  -memory 4096 -cores 4 -camera-back emulated -camera-front emulated
```

In a second Bash shell:

```sh
export ANDROID_SERIAL=emulator-5556
bash scripts/quality/prepare-instrumentation-emulator.sh
timeout --kill-after=30s 25m bash ./gradlew :app:connectedDebugAndroidTest --console=plain
```

On Windows, use Git Bash and `avdmanager.bat`. For a single class, add `-Pandroid.testInstrumentationRunnerArguments.class=<fully-qualified-class>`.

## Reports and failures

- CI: `instrumentation-reports` artifact (including diagnostics).
- Local: `app/build/outputs/androidTest-results/connected/` (XML), `app/build/reports/androidTests/connected/` (HTML).
- Diagnose failures using assertions, logcat and window focus. Rerun the full suite after fixes or toolchain changes; report passes, failures and skips separately.

## Conditional coverage

- Camera QR sequence: skipped by default; requires `cameraQrSequence=true` and a back-camera feed with an invalid QR followed by the fixture's valid QR.
- TalkBack speech: install and enable TalkBack and set `verifyTalkBackSpeech=true`; native live-region checks always run.

## Successful development Service smoke

Run locally in Git Bash on Windows with the standard Android Debug signing
configuration. Authenticate `gh` to read `PINGLIDE_SERVICE_URL` from the GitHub
`development` environment and download the Service contracts. Build both Debug
APKs for that isolated HTTPS Service. Read the expected signer for APK
verification from the standard Android Debug keystore.

```sh
(
  set -euo pipefail
  PINGLIDE_DEV_SERVICE_URL=$(gh variable get PINGLIDE_SERVICE_URL --env development)
  export PINGLIDE_DEV_SERVICE_URL
  bash ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest \
    --no-build-cache --no-configuration-cache --no-daemon --console=plain
  debug_keystore="${ANDROID_USER_HOME:-$USERPROFILE/.android}/debug.keystore"
  export PINGLIDE_LOCAL_DEBUG_STORE_PASS=android
  PINGLIDE_SIGNING_CERT_SHA256=$(
    keytool -J-Duser.language=en -list -v -keystore "$debug_keystore" \
      -alias androiddebugkey -storepass:env PINGLIDE_LOCAL_DEBUG_STORE_PASS |
      awk '{ sub(/\r$/, "") } /^[[:space:]]*SHA-?256:/ { print $2 }'
  )
  unset PINGLIDE_LOCAL_DEBUG_STORE_PASS
  export PINGLIDE_SIGNING_CERT_SHA256
  node scripts/distribution/verify-apk.mjs debug app/build/outputs/apk/debug/app-debug.apk
)
```

The **Package development APK** workflow on Ubuntu uses the approved
[development distribution inputs](release.md#manual-development-packaging),
verifies the approved signer, and requires the same smoke and Service cleanup
before uploading the APK.

After verification, create a dedicated fresh Android 37 Google APIs x86_64 AVD.
Use an emulator whose `-help-camera-back` lists `imagefile:<filename>`.
The [shared emulator setup action](../.github/actions/setup-instrumentation-emulator/action.yml)
pins the versions used on CI.
The back camera reads a private, replaceable image file when the scanner opens.
Use an absolute native host path with `imagefile:`. In Windows Git Bash, use
`cygpath -am` and disable MSYS argument conversion for the emulator command.

```sh
avd_name="pinglide-sender-smoke-$(date +%s)"
echo no | avdmanager.bat create avd -n "$avd_name" \
  -k 'system-images;android-37.0;google_apis;x86_64' -d pixel_2
umask 077
camera_dir=$(mktemp -d)
cp "$ANDROID_HOME/emulator/resources/poster.png" "$camera_dir/frame.png"
export PINGLIDE_SMOKE_CAMERA_IMAGE=$(cygpath -am "$camera_dir/frame.png")
export ANDROID_SERIAL=emulator-5556
MSYS2_ARG_CONV_EXCL='*' emulator -avd "$avd_name" -port 5556 \
  -no-window -no-snapshot -no-audio -no-boot-anim -gpu swiftshader_indirect \
  -memory 4096 -cores 4 -camera-back "imagefile:$PINGLIDE_SMOKE_CAMERA_IMAGE" \
  -camera-front emulated >"$camera_dir/emulator.log" 2>&1 &
```

In the same shell, apply the shared display, navigation and animation setup.
Use an English emulator and Chrome. Run the same Gradle smoke task on both
hosts against the verified APKs. The smoke requires a fresh Sender installation.

```sh
bash scripts/quality/prepare-instrumentation-emulator.sh
(
  trap 'cp "$ANDROID_HOME/emulator/resources/poster.png" "$PINGLIDE_SMOKE_CAMERA_IMAGE"' EXIT
  bash ./gradlew successfulSenderSmoke --no-build-cache --no-configuration-cache --no-daemon --console=plain
)
```

After installing both APKs, the runner explicitly grants `RECEIVE_SMS` and
`CAMERA` to the Sender on the dedicated emulator before opening the app.
The opt-in instrumentation scenario drives the app's onboarding screens and
Casdoor sign-in in Chrome. It checks that the first-device screen opens, loads
the disposable Receiver QR into the virtual camera, and confirms Pairing in
the app. It creates a Keystore-encrypted run checkpoint before login and
records the Sender, Receiver, and Pairing identifiers as they become available.
The runner force-stops and relaunches the Sender, verifies the restored target,
and injects a uniquely marked SMS with the emulator console. The Sender must
observe the Service's `Received` delivery result for that SMS and the run's
Pairing and Receiver. The Receiver harness participates in the protocol and
cleanup.

The runner invokes owner-authorized teardown using the checkpoint even when the
first phase fails.
If the second phase fails, is interrupted, or is skipped without confirming
cleanup, the runner makes one bounded cleanup-only recovery with the same run
checkpoint. It attempts instrumentation even if the activity relaunch fails.
The original failed or skipped result is preserved. Use a fresh installation
for each run. A cleanup failure fails the task.
The default Instrumentation suite skips the live smoke.

The task allows 25 minutes for each instrumentation phase, including the single
recovery attempt, and writes separate phase-level JUnit XML under
`build/successful-sender-smoke/<run-id>/`. Skips have their own JUnit count and
fail the task because packaging requires an actual pass. On failure, the runner
retains allowlisted logcat milestones, numeric Service HTTP outcomes, failed
UI login states, and domain result categories for each instrumentation
invocation. It records the first
foreground category for that invocation before in-process cleanup and at host
failure collection. It captures a current Sender screenshot only after
successful Chrome shutdown and confirmation of Sender focus and a hidden input
method both before and after capture. While a live QR is staged, the entire
camera phase screenshot is redacted. Browser and unverified surfaces also
receive redacted evidence. Instrumentation streams the QR from memory over a
run-scoped ADB forward. The host closes the forward and verifies that the
camera file is restored after the camera phase, including an instrumentation
crash. CI stages the camera image in shared memory when available and removes
the file in its emulator cleanup step.
A separate startup screenshot is captured if the Sender can safely relaunch
after teardown under the same checks.
The workflow uploads this directory on failure and stops the emulator. Raw
instrumentation output, browser screenshots, full logcat and device dumps are
excluded from the artifacts. After a local run, stop the dedicated emulator and
remove the private camera directory from the same shell.

```sh
adb -s "$ANDROID_SERIAL" emu kill
wait
avdmanager.bat delete avd -n "$avd_name"
rm -f -- "$camera_dir/frame.png" "$camera_dir/emulator.log"
rmdir -- "$camera_dir"
```
