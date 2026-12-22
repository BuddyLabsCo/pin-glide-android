import { execFile } from "node:child_process";
import { randomBytes } from "node:crypto";
import { appendFileSync, mkdirSync, writeFileSync } from "node:fs";
import { join, resolve } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { pathToFileURL } from "node:url";
import { promisify } from "node:util";

const app = "com.buddylabs.pinglide.dev";
const activity = `${app}/com.buddylabs.pinglide.app.MainActivity`;
const runner = `${app}.test/com.buddylabs.pinglide.app.PinGlideTestRunner`;
const testClass = "com.buddylabs.pinglide.smoke.SuccessfulSenderSmokeTest";
const phaseTimeout = 25 * 60 * 1000;
const pngSignature = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]);
const milestone = /^I\/SenderSmoke\( *\d+\): (Browser form submitted|Login started|Login established|Pairing started|Pairing activated|Restore started|Target restored|Test message received|Teardown started|Teardown verified|Cleanup started|Cleanup verified|Smoke phase failed|Failure surface (loginAndPair|restoreDeliverAndTeardown) (Sender|Chrome|Other))$/;
const service = /^I\/SenderSmokeService\( *\d+\): (HTTP [1-5]\d{2}|HTTP transport failure|Login (Restoring|Entry|Cancelled|Loading|Error|Unavailable|RestorationError|StorageError|FirstDevice|Revoked|Welcome)|Delivery (Received|Offline|Rejected|SendFailed|AckTimeout|Interrupted|RequestError|InvalidPairing|InvalidPayload|UnsupportedEncryption|DuplicateTarget|Uncertain|NoKey|LoginRequired|AccessRefreshed|null))$/;
const executeFile = promisify(execFile);
const outputLines = result => result.stdout.toString().replaceAll("\r", "").split("\n");

async function runAdb(args, timeout, cwd, signal) {
  try {
    const { stdout } = await executeFile("adb", args, {
      cwd, timeout, signal, encoding: "buffer", killSignal: "SIGKILL", maxBuffer: 4 * 1024 * 1024, windowsHide: true,
    });
    return { ok: true, stdout };
  } catch (failure) {
    // Never print process errors or raw instrumentation output.
    return { ok: false, stdout: failure.stdout ?? Buffer.alloc(0) };
  }
}

export async function runSmoke(serial, cwd, execute = runAdb, signal) {
  if (!/^emulator-\d+$/.test(serial ?? "")) throw new Error("Select a dedicated emulator with ANDROID_SERIAL");
  const runId = randomBytes(12).toString("hex");
  const reports = join(cwd, "build", "successful-sender-smoke", runId);
  mkdirSync(reports, { recursive: true });
  const adb = (args, timeout = 30_000, abortSignal) => execute(["-s", serial, ...args], timeout, cwd, abortSignal);
  const save = (file, content) => writeFileSync(join(reports, file), content);
  const note = (content) => appendFileSync(join(reports, "ui-evidence.txt"), `${content}\n`);

  async function requireDevice(args, timeout) {
    const result = await adb(args, timeout, signal);
    if (!result.ok) throw new Error("Smoke device setup failed");
    return result.stdout.toString().replaceAll("\r", "").replace(/\n+$/, "");
  }

  function report(name, method, outcome) {
    const skipped = outcome === "skipped";
    const failed = outcome !== "passed" && !skipped;
    const details = skipped ? "<skipped/>" : failed
      ? `<failure message="Smoke instrumentation ${outcome}; see safe diagnostics"/>` : "";
    save(`${name}.xml`, `<testsuite name="${name}" tests="1" failures="${Number(failed)}" skipped="${Number(skipped)}"><testcase classname="${testClass}" name="${method}">${details}</testcase></testsuite>\n`);
  }

  async function phase(method, cleanupOnly, name = method) {
    const result = await adb(["shell", "am", "instrument", "-w", "-r", "-e", "class", `${testClass}#${method}`,
      "-e", "smokeRunId", runId, "-e", "smokeCleanupOnly", String(cleanupOnly), runner],
    phaseTimeout, cleanupOnly ? undefined : signal);
    const lines = new Set(outputLines(result));
    const complete = lines.has("INSTRUMENTATION_CODE: -1");
    const skipped = lines.has("INSTRUMENTATION_STATUS_CODE: -4") || lines.has("INSTRUMENTATION_STATUS_CODE: -3");
    const passed = lines.has("OK (1 test)") && lines.has("INSTRUMENTATION_STATUS_CODE: 0") && !lines.has("FAILURES!!!");
    const failed = lines.has("INSTRUMENTATION_STATUS_CODE: -1") || lines.has("INSTRUMENTATION_STATUS_CODE: -2");
    let outcome = "interrupted";
    if (complete && skipped && !failed) outcome = "skipped";
    else if (complete && result.ok && failed) outcome = "failed";
    else if (complete && result.ok && passed) outcome = "passed";
    report(name, method, outcome);
    console.log(`${name} (cleanup-only=${cleanupOnly}): ${outcome}`);
    return outcome;
  }

  async function foreground() {
    const result = await adb(["shell", "dumpsys", "window"]);
    const focus = outputLines(result).filter(line => line.trimStart().startsWith("mCurrentFocus="));
    if (!result.ok || focus.length !== 1) return "Other";
    if (focus[0].trim().endsWith(` ${activity}}`)) return "Sender";
    if (/ com\.android\.chrome\/[^\s}]+\}$/.test(focus[0].trim())) return "Chrome";
    return "Other";
  }

  async function stopChrome() {
    return (await adb(["shell", "am", "force-stop", "com.android.chrome"])).ok;
  }

  async function inputHidden() {
    const input = await adb(["shell", "dumpsys", "input_method"]);
    const status = input.stdout.toString();
    return input.ok && /\bmInputShown=false\b/.test(status) && !/\bmInputShown=true\b/.test(status);
  }

  async function captureSender(file) {
    // Only the dedicated Sender activity with no visible input method can be captured.
    if (await foreground() !== "Sender" || !await inputHidden()) return false;
    const screenshot = await adb(["exec-out", "screencap", "-p"]);
    if (!screenshot.ok || !screenshot.stdout.subarray(0, pngSignature.length).equals(pngSignature) ||
        await foreground() !== "Sender" || !await inputHidden()) return false;
    save(file, screenshot.stdout);
    return true;
  }

  async function collectLogs(label) {
    const result = await adb(["logcat", "-d", "-v", "brief", "-s", "SenderSmoke:I", "SenderSmokeService:I", "*:S"]);
    const lines = outputLines(result);
    const milestones = lines.filter(line => milestone.test(line));
    for (const [file, entries] of [["logcat.txt", milestones], ["service-diagnostics.txt", lines.filter(line => service.test(line))]]) {
      appendFileSync(join(reports, file), `${label}\n${entries.join("\n")}\n`);
    }
    return milestones;
  }

  async function failureEvidence(name, method) {
    try {
      const surface = await foreground();
      const logs = await collectLogs(name);
      const original = logs.find(line => line.includes(`: Failure surface ${method} `))?.split(" ").at(-1);
      note(`${name} failure surface: ${original ?? surface}`);
      note(`${name} foreground at collection: ${surface}`);
      const safe = cleanupNeeded && surface === "Sender" && (original === undefined || original === "Sender");
      if (safe && await stopChrome() && await captureSender(`${name}-failure-sender.png`)) {
        note(`${name} Sender failure screenshot captured`);
      } else {
        note(`${name} failure screenshot redacted`);
      }
    } catch {
      console.error("Smoke failure evidence unavailable");
    }
  }

  const stopSender = () => adb(["shell", "am", "force-stop", app]);
  const startSender = () => adb(["shell", "am", "start", "-W", "-n", activity]);

  async function restartSender() {
    return (await stopSender()).ok && (await startSender()).ok;
  }

  async function startupEvidence() {
    try {
      await collectLogs("after teardown");
      if (await stopChrome() && (await stopSender()).ok &&
          (await adb(["shell", "input", "keyevent", "KEYCODE_HOME"])).ok && (await startSender()).ok) {
        await delay(2000);
        if (await captureSender("post-failure-sender.png")) {
          note("Sender startup screenshot captured");
          return;
        }
      }
      note("Sender startup screenshot unavailable");
    } catch {
      console.error("Smoke startup evidence unavailable");
    }
  }

  let originalName = "null";
  let nameChanged = false;
  let cleanupNeeded = false;
  let failed = false;
  try {
    originalName = await requireDevice(["shell", "settings", "get", "global", "device_name"]);
    await requireDevice(["logcat", "-c"]);
    await requireDevice(["install", "-r", "app/build/outputs/apk/debug/app-debug.apk"], 120_000);
    await requireDevice(["install", "-r", "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"], 120_000);
    await requireDevice(["shell", "pm", "grant", app, "android.permission.RECEIVE_SMS"]);
    nameChanged = true;
    await requireDevice(["shell", "settings", "put", "global", "device_name", `'Smoke Sender ${runId}'`]);
    cleanupNeeded = true;
    await requireDevice(["shell", "am", "start", "-W", "-n", activity]);
    failed = await phase("loginAndPair", false) !== "passed";
    if (failed) await failureEvidence("loginAndPair", "loginAndPair");
  } catch {
    failed = true;
    try { report("setup", "setup", "failed"); } catch { console.error("Smoke setup report unavailable"); }
    await failureEvidence("setup");
  } finally {
    if (cleanupNeeded) {
      failed ||= signal?.aborted === true;
      const method = "restoreDeliverAndTeardown";
      let outcome = "interrupted";
      try {
        if (await restartSender()) outcome = await phase(method, failed);
        else report(method, method, outcome);
      } catch {
        console.error("Smoke restore report unavailable");
      }
      if (outcome !== "passed") {
        failed = true;
        await failureEvidence(method, method);
        if (outcome === "interrupted" || outcome === "skipped") {
          // An interrupted or skipped test may never have reached its in-process cleanup.
          const recovery = `${method}-recovery`;
          await stopChrome();
          try {
            if (await restartSender()) {
              if (await phase(method, true, recovery) !== "passed") await failureEvidence(recovery, method);
            } else {
              report(recovery, method, "interrupted");
              await failureEvidence(recovery, method);
            }
          } catch {
            console.error("Smoke recovery report unavailable");
          }
        }
      }
    }
    if (nameChanged) {
      const nameArgs = originalName === "null" ? ["delete", "global", "device_name"]
        : ["put", "global", "device_name", `'${originalName.replaceAll("'", "'\\''")}'`];
      if (!(await adb(["shell", "settings", ...nameArgs])).ok) {
        failed = true;
        await failureEvidence("device-name");
      }
    }
    if (failed) {
      if (cleanupNeeded) await startupEvidence();
      console.log(`Smoke failure evidence: ${reports}`);
    }
  }
  return failed || signal?.aborted ? 1 : 0;
}

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
  const controller = new AbortController();
  const interrupt = () => controller.abort();
  process.once("SIGINT", interrupt);
  process.once("SIGTERM", interrupt);
  try {
    process.exitCode = await runSmoke(process.env.ANDROID_SERIAL, process.cwd(), runAdb, controller.signal);
  } catch {
    console.error("Smoke orchestration failed. Select a dedicated emulator with ANDROID_SERIAL and check the safe reports.");
    process.exitCode = 1;
  }
}
