import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { delimiter, join, resolve } from "node:path";
import { test } from "node:test";

const runner = resolve("scripts/quality/successful-sender-smoke.sh").replaceAll("\\", "/");
const sensitive = "private-fixture-value";

function runSmoke(mode) {
  const directory = mkdtempSync(join(tmpdir(), "sender-smoke-test-"));
  try {
    const bin = join(directory, "bin");
    mkdirSync(bin);
    writeFileSync(join(bin, "adb"), `#!/usr/bin/env bash
printf '%s\\n' "$*" >> calls.txt
case "$*" in
  'shell settings get global device_name') echo 'Original emulator' ;;
  'install -r '* ) if [[ "$SMOKE_MODE" == install-fails ]]; then exit 1; fi ;;
  *'am instrument '* )
    echo '${sensitive}'
    if [[ "$*" == *'#loginAndPair '* && ( "$SMOKE_MODE" == login-fails || "$SMOKE_MODE" == browser-focus ) ]] ||
       [[ "$*" == *'#restoreDeliverAndTeardown '* && "$SMOKE_MODE" == teardown-fails ]]; then
      echo 'FAILURES!!!'
      echo 'INSTRUMENTATION_STATUS_CODE: -2'
    elif [[ "$*" == *'#loginAndPair '* && "$SMOKE_MODE" == login-skipped ]]; then
      echo 'OK (1 test)'
      echo 'INSTRUMENTATION_STATUS_CODE: -4'
    else
      echo 'OK (1 test)'
      echo 'INSTRUMENTATION_STATUS_CODE: 0'
    fi
    echo 'INSTRUMENTATION_CODE: -1'
    ;;
  'logcat -d '* )
    echo 'I/SenderSmoke( 123): Login started'
    echo 'I/SenderSmokeService( 123): HTTP 503'
    echo 'I/SenderSmoke( 123): ${sensitive}'
    echo 'I/SenderSmokeService( 123): HTTP 503 ${sensitive}'
    echo 'I/Other( 123): ${sensitive}'
    ;;
  'shell dumpsys window')
    if [[ "$SMOKE_MODE" == browser-focus ]]; then
      echo 'mCurrentFocus=Window{123 com.android.chrome/com.example.BrowserActivity}'
    else
      echo 'mCurrentFocus=Window{123 com.buddylabs.pinglide.dev/com.buddylabs.pinglide.app.MainActivity}'
    fi
    ;;
  'exec-out screencap -p') printf 'safe screenshot fixture' ;;
esac
`, { mode: 0o755 });
    const result = spawnSync("bash", [runner], {
      cwd: directory,
      env: {
        ...process.env,
        PATH: `${bin}${delimiter}${process.env.PATH}`,
        ANDROID_SERIAL: "emulator-5556",
        SMOKE_MODE: mode,
      },
      encoding: "utf8",
    });
    assert.ifError(result.error);
    const reports = join(directory, "build", "successful-sender-smoke");
    const files = join(reports, ...readdirSync(reports));
    const evidence = Object.fromEntries(readdirSync(files).map(name => [name, readFileSync(join(files, name), "utf8")]));
    return { ...result, calls: readFileSync(join(directory, "calls.txt"), "utf8"), evidence };
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
}

test("successful packaging smoke runs both phases against the same installed APKs", () => {
  const result = runSmoke("success");
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.calls, /install -r app\/build\/outputs\/apk\/debug\/app-debug\.apk/);
  assert.match(result.calls, /install -r app\/build\/outputs\/apk\/androidTest\/debug\/app-debug-androidTest\.apk/);
  assert.match(result.calls, /#loginAndPair .*smokeCleanupOnly false/);
  assert.match(result.calls, /#restoreDeliverAndTeardown .*smokeCleanupOnly false/);
  const ids = [...result.calls.matchAll(/smokeRunId ([a-z0-9]+)/g)].map(match => match[1]);
  assert.equal(ids.length, 2);
  assert.equal(ids[0], ids[1]);
  assert.match(result.evidence["loginAndPair.xml"], /failures="0"/);
  assert.match(result.evidence["restoreDeliverAndTeardown.xml"], /failures="0"/);
  assert.doesNotMatch([result.stdout, result.stderr, ...Object.values(result.evidence)].join("\n"), new RegExp(sensitive));
});

test("failed login and Pairing still invoke cleanup and publish allowlisted diagnostics", () => {
  const result = runSmoke("login-fails");
  assert.equal(result.status, 1);
  assert.match(result.calls, /#restoreDeliverAndTeardown .*smokeCleanupOnly true/);
  assert.match(result.evidence["loginAndPair.xml"], /failures="1"/);
  assert.match(result.evidence["restoreDeliverAndTeardown.xml"], /failures="0"/);
  assert.match(result.evidence["logcat.txt"], /Login started/);
  assert.match(result.evidence["service-diagnostics.txt"], /HTTP 503/);
  assert.equal(result.evidence["post-failure-sender.png"], "safe screenshot fixture");
  assert.ok(result.calls.indexOf("am force-stop com.android.chrome") < result.calls.indexOf("exec-out screencap"));
  assert.doesNotMatch([result.stdout, result.stderr, ...Object.values(result.evidence)].join("\n"), new RegExp(sensitive));
});

test("teardown failure fails the smoke even after successful login and Pairing", () => {
  const result = runSmoke("teardown-fails");
  assert.equal(result.status, 1);
  assert.match(result.evidence["loginAndPair.xml"], /failures="0"/);
  assert.match(result.evidence["restoreDeliverAndTeardown.xml"], /failures="1"/);
});

test("an assumption skip cannot satisfy the required successful smoke", () => {
  const result = runSmoke("login-skipped");
  assert.equal(result.status, 1);
  assert.match(result.calls, /#restoreDeliverAndTeardown .*smokeCleanupOnly true/);
  assert.match(result.evidence["loginAndPair.xml"], /failures="1"/);
});

test("no browser screenshot is captured when Sender startup cannot be confirmed", () => {
  const result = runSmoke("browser-focus");
  assert.equal(result.status, 1);
  assert.doesNotMatch(result.calls, /exec-out screencap/);
  assert.match(result.evidence["ui-evidence.txt"], /Foreground at collection: Chrome/);
  assert.match(result.evidence["ui-evidence.txt"], /screenshot unavailable/);
});

test("APK installation failure is reported before any remote smoke activity", () => {
  const result = runSmoke("install-fails");
  assert.equal(result.status, 1);
  assert.doesNotMatch(result.calls, /am instrument/);
  assert.match(result.evidence["setup.xml"], /failures="1"/);
});
