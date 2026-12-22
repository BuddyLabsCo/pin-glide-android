import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, readdirSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { runSmoke } from "./successful-sender-smoke.mjs";

const serial = "emulator-5556";
const app = "com.buddylabs.pinglide.dev";
const activity = `${app}/com.buddylabs.pinglide.app.MainActivity`;
const stop = `shell am force-stop ${app}`;
const start = `shell am start -W -n ${activity}`;
const debugInstall = "install -r app/build/outputs/apk/debug/app-debug.apk";
const testInstall = "install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk";
const sensitive = "private-fixture-value";
const png = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]);

async function runFixture(t, mode) {
  const directory = mkdtempSync(join(tmpdir(), "sender-smoke-test-"));
  const calls = [];
  const deadlines = [];
  const logs = ["I/SenderSmoke( 123): Login started", "I/SenderSmokeService( 123): HTTP 503",
    `I/SenderSmoke( 123): ${sensitive}`, `I/SenderSmokeService( 123): HTTP 503 ${sensitive}`,
    `I/Other( 123): ${sensitive}`];
  let surface = "Sender";
  const consoleLog = t.mock.method(console, "log", () => {});
  const consoleError = t.mock.method(console, "error", () => {});
  const response = (text = "", ok = true) => ({ ok, stdout: Buffer.from(text) });
  const complete = code => response(`${sensitive}\r\n${code === -2 ? "FAILURES!!!" : "OK (1 test)"}\r\nINSTRUMENTATION_STATUS_CODE: ${code}\r\nINSTRUMENTATION_CODE: -1\r\n`);
  try {
    const result = await runSmoke(serial, directory, async (args, timeout) => {
      assert.deepEqual(args.slice(0, 2), ["-s", serial]);
      const command = args.slice(2).join(" ");
      calls.push(command);
      deadlines.push(timeout);
      if (command === "shell settings get global device_name") return response(" Original 'emulator' \r\n");
      if (command.startsWith("install -r") && mode === "install-fails") return response(sensitive, false);
      if (command.includes("#loginAndPair")) {
        if (["login-fails", "chrome-stop-fails", "browser-focus", "browser-to-sender", "input-visible"].includes(mode)) {
          const failureSurface = mode.startsWith("browser-") ? "Chrome" : "Sender";
          logs.push(`I/SenderSmoke( 123): Failure surface loginAndPair ${failureSurface}`);
          surface = mode === "browser-focus" ? "Chrome" : "Sender";
          return complete(-2);
        }
        if (mode === "login-skipped") return { ...complete(-4), ok: false };
        return complete(0);
      }
      if (command.includes("#restoreDeliverAndTeardown")) {
        if (mode === "teardown-fails") return complete(-2);
        if (["restore-interrupted", "restore-recovery-fails"].includes(mode) && command.includes("smokeCleanupOnly false")) {
          surface = "Chrome";
          return response(`partial instrumentation ${sensitive}`, false);
        }
        if (mode === "restore-recovery-fails") return complete(-2);
        if (mode === "restore-skipped" && command.includes("smokeCleanupOnly false")) return complete(-4);
        if (mode === "restore-crashed" && command.includes("smokeCleanupOnly false")) {
          return response(`INSTRUMENTATION_RESULT: shortMsg=Process crashed. ${sensitive}\nINSTRUMENTATION_CODE: 0\n`);
        }
        return complete(0);
      }
      if (command.startsWith("logcat -d")) return response(logs.join("\r\n"));
      if (command === "shell am force-stop com.android.chrome" && mode === "chrome-stop-fails") return response(sensitive, false);
      if (command === start) surface = mode === "browser-focus" ? "Chrome" : "Sender";
      if (command === "shell dumpsys window") {
        const component = surface === "Sender" ? activity : "com.android.chrome/com.example.BrowserActivity";
        return response(`mCurrentFocus=Window{123 u0 ${component}}\n`);
      }
      if (command === "shell dumpsys input_method") return response(`mInputShown=${mode === "input-visible"}\n`);
      if (command === "exec-out screencap -p") return response(png);
      return response();
    });
    const reports = join(directory, "build", "successful-sender-smoke");
    const runs = readdirSync(reports);
    assert.equal(runs.length, 1);
    const files = join(reports, runs[0]);
    const evidence = Object.fromEntries(readdirSync(files).map(name => [name, readFileSync(join(files, name))]));
    const messages = [...consoleLog.mock.calls, ...consoleError.mock.calls].flatMap(call => call.arguments).join("\n");
    assert.doesNotMatch([messages, ...Object.values(evidence).map(value => value.toString())].join("\n"), new RegExp(sensitive));
    return { result, calls, deadlines, evidence: Object.fromEntries(Object.entries(evidence).map(([name, value]) => [name, value.toString()])) };
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
}

function phaseCalls(calls) {
  return calls.filter(call => call.includes("shell am instrument"));
}

function assertRestart(calls, phaseBefore, phaseAfter) {
  const before = calls.indexOf(phaseBefore);
  const after = calls.indexOf(phaseAfter);
  assert.ok(before >= 0 && after > before);
  const between = calls.slice(before + 1, after);
  const stopped = between.indexOf(stop);
  const started = between.indexOf(start);
  assert.ok(stopped >= 0 && started > stopped, "Sender must be force-stopped and relaunched between phases");
}

test("successful packaging smoke installs each APK once and restarts between both phases", async t => {
  const { result, calls, evidence } = await runFixture(t, "success");
  assert.equal(result, 0);
  assert.deepEqual(calls.filter(call => call.startsWith("install -r")), [debugInstall, testInstall]);
  const phases = phaseCalls(calls);
  assert.equal(phases.length, 2);
  assert.match(phases[0], /#loginAndPair .*smokeCleanupOnly false/);
  assert.match(phases[1], /#restoreDeliverAndTeardown .*smokeCleanupOnly false/);
  assert.ok(calls.indexOf(testInstall) < calls.indexOf(phases[0]));
  assertRestart(calls, phases[0], phases[1]);
  const ids = phases.map(call => call.match(/smokeRunId ([a-z0-9]+)/)[1]);
  assert.equal(ids[0], ids[1]);
  assert.ok(calls.includes(String.raw`shell settings put global device_name ' Original '\''emulator'\'' '`));
  assert.match(evidence["loginAndPair.xml"], /failures="0" skipped="0"/);
  assert.match(evidence["restoreDeliverAndTeardown.xml"], /failures="0" skipped="0"/);
});

test("failed login still invokes cleanup and captures safe failure and startup evidence", async t => {
  const { result, calls, evidence } = await runFixture(t, "login-fails");
  assert.equal(result, 1);
  assert.match(phaseCalls(calls)[1], /#restoreDeliverAndTeardown .*smokeCleanupOnly true/);
  assert.match(evidence["loginAndPair.xml"], /failures="1" skipped="0"/);
  assert.match(evidence["restoreDeliverAndTeardown.xml"], /failures="0" skipped="0"/);
  assert.match(evidence["logcat.txt"], /Login started/);
  assert.match(evidence["service-diagnostics.txt"], /HTTP 503/);
  assert.equal(evidence["loginAndPair-failure-sender.png"], png.toString());
  assert.equal(evidence["post-failure-sender.png"], png.toString());
  const chromeStop = calls.indexOf("shell am force-stop com.android.chrome");
  const capture = calls.indexOf("exec-out screencap -p");
  assert.ok(chromeStop >= 0 && capture >= 0 && chromeStop < capture);
  assert.ok(capture < calls.indexOf(phaseCalls(calls)[1]), "current failure evidence precedes cleanup");
});

test("teardown failure fails the smoke even after successful login and Pairing", async t => {
  const { result, calls, evidence } = await runFixture(t, "teardown-fails");
  assert.equal(result, 1);
  assert.equal(phaseCalls(calls).length, 2);
  assert.match(evidence["loginAndPair.xml"], /failures="0" skipped="0"/);
  assert.match(evidence["restoreDeliverAndTeardown.xml"], /failures="1" skipped="0"/);
});

for (const mode of ["restore-interrupted", "restore-crashed"]) {
  test(`${mode} retries cleanup in a fresh process and preserves the original failure`, async t => {
    const { result, calls, deadlines, evidence } = await runFixture(t, mode);
    assert.equal(result, 1);
    const phases = phaseCalls(calls);
    assert.equal(phases.length, 3);
    assert.match(phases[1], /#restoreDeliverAndTeardown .*smokeCleanupOnly false/);
    assert.match(phases[2], /#restoreDeliverAndTeardown .*smokeCleanupOnly true/);
    assertRestart(calls, phases[1], phases[2]);
    assert.equal(new Set(phases.map(call => call.match(/smokeRunId ([a-z0-9]+)/)[1])).size, 1);
    assert.deepEqual(calls.filter(call => call.startsWith("install -r")), [debugInstall, testInstall]);
    assert.equal(deadlines[calls.indexOf(phases[2])], 25 * 60 * 1000);
    assert.match(evidence["restoreDeliverAndTeardown.xml"], /failures="1" skipped="0".*interrupted/);
    assert.match(evidence["restoreDeliverAndTeardown-recovery.xml"], /failures="0" skipped="0"/);
  });
}

test("an assumption skip is separately reported and still requires cleanup and failure", async t => {
  const { result, calls, evidence } = await runFixture(t, "login-skipped");
  assert.equal(result, 1);
  assert.match(phaseCalls(calls)[1], /#restoreDeliverAndTeardown .*smokeCleanupOnly true/);
  assert.match(evidence["loginAndPair.xml"], /failures="0" skipped="1".*<skipped\/>/);
  assert.doesNotMatch(evidence["loginAndPair.xml"], /<failure /);
});

test("a skipped restore still runs cleanup-only recovery and preserves the skipped report", async t => {
  const { result, calls, evidence } = await runFixture(t, "restore-skipped");
  assert.equal(result, 1);
  const phases = phaseCalls(calls);
  assert.equal(phases.length, 3);
  assert.match(phases[2], /smokeCleanupOnly true/);
  assertRestart(calls, phases[1], phases[2]);
  assert.match(evidence["restoreDeliverAndTeardown.xml"], /failures="0" skipped="1".*<skipped\/>/);
  assert.match(evidence["restoreDeliverAndTeardown-recovery.xml"], /failures="0" skipped="0"/);
});

test("failed recovery is bounded to one attempt and retains both failures", async t => {
  const { result, calls, evidence } = await runFixture(t, "restore-recovery-fails");
  assert.equal(result, 1);
  assert.equal(phaseCalls(calls).length, 3);
  assert.match(evidence["restoreDeliverAndTeardown.xml"], /failures="1" skipped="0".*interrupted/);
  assert.match(evidence["restoreDeliverAndTeardown-recovery.xml"], /failures="1" skipped="0"/);
});

test("instrumented browser failure is redacted even after the Sender regains focus", async t => {
  const { result, calls, evidence } = await runFixture(t, "browser-to-sender");
  assert.equal(result, 1);
  assert.match(evidence["ui-evidence.txt"], /loginAndPair failure surface: Chrome/);
  assert.match(evidence["ui-evidence.txt"], /loginAndPair foreground at collection: Sender/);
  assert.match(evidence["ui-evidence.txt"], /loginAndPair failure screenshot redacted/);
  assert.equal(evidence["loginAndPair-failure-sender.png"], undefined);
  assert.equal(evidence["post-failure-sender.png"], png.toString());
  assert.ok(calls.indexOf("shell dumpsys window") < calls.indexOf(phaseCalls(calls)[1]));
});

for (const mode of ["browser-focus", "chrome-stop-fails", "input-visible"]) {
  test(`${mode} prevents any screen capture while retaining safe failure evidence`, async t => {
    const { result, calls, evidence } = await runFixture(t, mode);
    assert.equal(result, 1);
    assert.ok(calls.includes("shell am force-stop com.android.chrome"));
    assert.ok(!calls.includes("exec-out screencap -p"));
    assert.match(evidence["ui-evidence.txt"], /failure screenshot redacted/);
    assert.match(evidence["ui-evidence.txt"], /startup screenshot unavailable/);
    if (mode === "chrome-stop-fails") assert.match(evidence["ui-evidence.txt"], /foreground at collection: Sender/);
    assert.match(evidence["logcat.txt"], /Login started/);
    assert.match(evidence["service-diagnostics.txt"], /HTTP 503/);
  });
}

test("APK installation failure is reported before any remote smoke activity", async t => {
  const { result, calls, evidence } = await runFixture(t, "install-fails");
  assert.equal(result, 1);
  assert.equal(phaseCalls(calls).length, 0);
  assert.match(evidence["setup.xml"], /failures="1"/);
});
