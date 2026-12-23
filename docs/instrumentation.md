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

Use the development distribution inputs in [the release guide](release.md#manual-development-packaging),
with `PINGLIDE_DEV_SERVICE_URL` set to the isolated development HTTPS Service.
The **Package development APK** workflow on Ubuntu and local Windows packaging
in Git Bash use the same assembly and verification commands. Set
`PINGLIDE_SIGNING_CERT_SHA256` to the independently approved Dev certificate
fingerprint before running them.

```sh
bash ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest -Ppinglide.devDistribution=true \
  --no-build-cache --no-configuration-cache --no-daemon --console=plain
node scripts/distribution/verify-apk.mjs debug app/build/outputs/apk/debug/app-debug.apk
```

After verification, boot a dedicated fresh emulator as above with the versions
pinned in the shared emulator setup action and the same Pixel 2 profile, four
cores and 4096 MB RAM. Select it with
`ANDROID_SERIAL` and run `bash scripts/quality/prepare-instrumentation-emulator.sh`
to apply the shared English locale, display, navigation and animation requirements.
The smoke drives Chrome's English first-run prompts and Custom Tab.
Run the same Gradle smoke task on both hosts. It uses the existing verified APKs.

```sh
bash ./gradlew successfulSenderSmoke --no-build-cache --no-configuration-cache --no-daemon --console=plain
```

The opt-in instrumentation scenario creates a Keystore-encrypted run checkpoint
before login, records the Sender and disposable Receiver as they are acquired,
and records the negotiated Pairing key fingerprint. The runner force-stops and
relaunches the Sender, verifies the restored key and Receipt, and invokes
owner-authorized teardown using the checkpoint even when the first phase fails.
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
retains allowlisted logcat milestones, numeric Service HTTP outcomes and domain
result categories for each instrumentation invocation. It records the first
foreground category for that invocation before in-process cleanup and at host
failure collection. It captures a current Sender screenshot only after
successful Chrome shutdown and confirmation of Sender focus and a hidden input
method both before and after capture. Browser, changed, and other unverified
surfaces receive redacted evidence.
A separate startup screenshot is captured if the Sender can safely relaunch
after teardown under the same checks.
The workflow uploads this directory on failure and stops the emulator. Raw
instrumentation output, browser screenshots, full logcat and device dumps are
excluded from the artifacts. Stop the dedicated emulator after a local run.
