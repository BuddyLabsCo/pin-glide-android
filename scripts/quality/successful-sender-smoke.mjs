import { execFile } from "node:child_process";
import { randomBytes } from "node:crypto";
import { appendFileSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { createConnection } from "node:net";
import { isAbsolute, join, resolve } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { pathToFileURL } from "node:url";
import { promisify } from "node:util";

const app = "com.buddylabs.pinglide.dev";
const activity = `${app}/com.buddylabs.pinglide.app.MainActivity`;
const runner = `${app}.test/com.buddylabs.pinglide.app.PinGlideTestRunner`;
const testClass = "com.buddylabs.pinglide.smoke.SuccessfulSenderSmokeTest";
const phaseTimeout = 25 * 60 * 1000;
const pngSignature = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]);
const milestone = /^I\/SenderSmoke\( *\d+\): (Browser form submitted|Login started|Login established|Pairing started|Pairing activated|Restore started|Target restored|System SMS push verified|Teardown started|Cleanup started|Smoke phase failed|(?:Invocation started|Teardown verified|Cleanup verified) (loginAndPair|restoreDeliverAndTeardown(?:-recovery)?)|Failure surface (loginAndPair|restoreDeliverAndTeardown(?:-recovery)?) (Sender|Chrome|Other))$/;
const service = /^I\/SenderSmokeService\( *\d+\): (HTTP [1-5]\d{2}|HTTP transport failure|Login (Restoring|Entry|Cancelled|Loading|Error|Unavailable|RestorationError|StorageError|FirstDevice|Revoked|Welcome)|Delivery (Received|Offline|Rejected|SendFailed|AckTimeout|Interrupted|RequestError|InvalidPairing|InvalidPayload|UnsupportedEncryption|DuplicateTarget|Uncertain|NoKey|LoginRequired|AccessRefreshed))$/;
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

function receiveCameraFrame(port, stage, signal) {
  return new Promise(resolve => {
    const socket = createConnection({ host: "127.0.0.1", port, signal });
    const finish = result => {
      socket.destroy();
      resolve(result);
    };
    let bytes = Buffer.alloc(0);
    let acknowledged = false;
    socket.setTimeout(5_000, () => finish(false));
    socket.once("error", () => finish(false));
    socket.once("end", () => finish(acknowledged));
    socket.once("close", () => finish(false));
    socket.on("data", chunk => {
      if (acknowledged) return finish(false);
      bytes = Buffer.concat([bytes, chunk]);
      if (bytes.length < 4) return;
      const size = bytes.readUInt32BE();
      if (size < pngSignature.length || size > 1024 * 1024 || bytes.length > size + 4) return finish(false);
      if (bytes.length < size + 4) return;
      const frame = bytes.subarray(4);
      if (!frame.subarray(0, pngSignature.length).equals(pngSignature)) return finish(false);
      try {
        stage(frame);
        acknowledged = true;
        socket.write(Buffer.of(1));
      } catch {
        finish(false);
      } finally {
        bytes.fill(0);
      }
    });
  });
}

function emulatorInput(cameraImage, runId, adb) {
  if (!isAbsolute(cameraImage ?? "")) throw new Error("Set PINGLIDE_SMOKE_CAMERA_IMAGE to the emulator's absolute imagefile path");
  const placeholder = readFileSync(cameraImage);
  let qrLoaded = false;

  async function supplyCamera(signal) {
    const forwarded = await adb(["forward", "tcp:0", `localabstract:sender-smoke-${runId}`], 10_000);
    const port = Number(forwarded.stdout.toString().trim());
    if (!forwarded.ok || !Number.isInteger(port) || port < 1 || port > 65535) return false;
    try {
      while (!signal.aborted) {
        const received = await receiveCameraFrame(port, frame => {
          qrLoaded = true;
          // The scanner opens after acknowledgement, so only the required frame file is written.
          writeFileSync(cameraImage, frame);
        }, signal);
        if (received || qrLoaded) return received;
        await delay(250, undefined, { signal });
      }
      return false;
    } finally {
      const removed = await adb(["forward", "--remove", `tcp:${port}`], 10_000);
      if (!removed.ok) throw new Error("Smoke camera forward cleanup failed");
    }
  }

  async function supplySms(inputSignal) {
    while (!inputSignal.aborted) {
      const ready = await adb(["shell", "-T", "run-as", app, "test", "-f", "cache/sender-smoke-sms-ready"], 10_000, inputSignal);
      if (inputSignal.aborted) return false;
      if (ready.ok) {
        const sent = await adb(["emu", "sms", "send", "2025550147", `Pin Glide smoke ${runId}`], 10_000, inputSignal);
        return sent.ok && outputLines(sent).includes("OK");
      }
      await delay(250, undefined, { signal: inputSignal });
    }
    return false;
  }

  return {
    get qrLoaded() { return qrLoaded; },
    resetCamera() {
      if (!qrLoaded) return;
      writeFileSync(cameraImage, placeholder);
      if (!readFileSync(cameraImage).equals(placeholder)) throw new Error("Smoke camera frame was not restored");
      qrLoaded = false;
    },
    async run(instrumentation, method, signal) {
      const input = new AbortController();
      const inputSignal = signal ? AbortSignal.any([input.signal, signal]) : input.signal;
      const supplied = (method === "loginAndPair" ? supplyCamera(inputSignal) : supplySms(inputSignal)).catch(() => false);
      const result = await instrumentation.finally(() => input.abort());
      return { result, inputSucceeded: await supplied };
    },
  };
}

export async function runSmoke(serial, cwd, execute = runAdb, signal, cameraImage = process.env.PINGLIDE_SMOKE_CAMERA_IMAGE) {
  if (!/^emulator-\d+$/.test(serial ?? "")) throw new Error("Select a dedicated emulator with ANDROID_SERIAL");
  const runId = randomBytes(12).toString("hex");
  const adb = (args, timeout = 30_000, abortSignal) => execute(["-s", serial, ...args], timeout, cwd, abortSignal);
  const input = emulatorInput(cameraImage, runId, adb);
  const reports = join(cwd, "build", "successful-sender-smoke", runId);
  mkdirSync(reports, { recursive: true });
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
    const instrumentation = adb(["shell", "am", "instrument", "-w", "-r", "-e", "class", `${testClass}#${method}`,
      "-e", "smokeRunId", runId, "-e", "smokeCleanupOnly", String(cleanupOnly), "-e", "smokeInvocation", name, runner],
    phaseTimeout, cleanupOnly ? undefined : signal);
    const { result, inputSucceeded } = cleanupOnly
      ? { result: await instrumentation, inputSucceeded: true }
      : await input.run(instrumentation, method, signal);
    const lines = new Set(outputLines(result));
    const complete = lines.has("INSTRUMENTATION_CODE: -1");
    const skipped = lines.has("INSTRUMENTATION_STATUS_CODE: -4") || lines.has("INSTRUMENTATION_STATUS_CODE: -3");
    const passed = lines.has("OK (1 test)") && lines.has("INSTRUMENTATION_STATUS_CODE: 0") && !lines.has("FAILURES!!!");
    const failed = lines.has("INSTRUMENTATION_STATUS_CODE: -1") || lines.has("INSTRUMENTATION_STATUS_CODE: -2");
    let outcome = "interrupted";
    if (complete && skipped && !failed) outcome = "skipped";
    else if (complete && result.ok && failed) outcome = "failed";
    else if (complete && result.ok && passed) outcome = inputSucceeded ? "passed" : "failed";
    report(name, method, outcome);
    console.log(`${name} (cleanup-only=${cleanupOnly}): ${outcome}`);
    if (outcome !== "passed") return { outcome, cleanupVerified: await failureEvidence(name) };
    try { await collectLogs(name); } catch { console.error("Smoke phase diagnostics unavailable"); }
    return { outcome, cleanupVerified: true };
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
    const boundary = lines.findLastIndex(line => milestone.test(line) && line.endsWith(`: Invocation started ${label}`));
    const scoped = result.ok && boundary >= 0;
    const invocationLines = boundary >= 0 ? lines.slice(boundary) : lines.filter(line => milestone.test(line) &&
      (line.endsWith(`: Cleanup verified ${label}`) || line.endsWith(`: Teardown verified ${label}`) ||
        line.includes(`: Failure surface ${label} `)));
    const milestones = invocationLines.filter(line => milestone.test(line));
    const heading = scoped ? label : `${label} (invocation boundary unavailable)`;
    for (const [file, entries] of [["logcat.txt", milestones], ["service-diagnostics.txt", invocationLines.filter(line => service.test(line))]]) {
      appendFileSync(join(reports, file), `${heading}\n${entries.join("\n")}\n`);
    }
    return { milestones, scoped };
  }

  async function failureEvidence(name) {
    let cleanupVerified = false;
    try {
      const surface = await foreground();
      const { milestones, scoped } = await collectLogs(name);
      cleanupVerified = milestones.some(line => line.endsWith(`: Cleanup verified ${name}`) ||
        line.endsWith(`: Teardown verified ${name}`));
      const original = milestones.find(line => line.includes(`: Failure surface ${name} `))?.split(" ").at(-1);
      note(`${name} failure surface: ${original ?? surface}`);
      note(`${name} foreground at collection: ${surface}`);
      const safe = !input.qrLoaded && cleanupNeeded && scoped && surface === "Sender" && (original === undefined || original === "Sender");
      if (safe && await stopChrome() && await captureSender(`${name}-failure-sender.png`)) {
        note(`${name} Sender failure screenshot captured`);
      } else {
        note(`${name} failure screenshot redacted`);
      }
    } catch {
      console.error("Smoke failure evidence unavailable");
    }
    return cleanupVerified;
  }

  const stopSender = () => adb(["shell", "am", "force-stop", app]);
  const startSender = () => adb(["shell", "am", "start", "-W", "-n", activity]);

  async function restartSender() {
    return (await stopSender()).ok && (await startSender()).ok;
  }

  async function startupEvidence() {
    try {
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
    const installed = await requireDevice(["shell", "pm", "list", "packages", app]);
    if (installed) throw new Error("Smoke requires a fresh Sender installation");
    await requireDevice(["install", "-r", "app/build/outputs/apk/debug/app-debug.apk"], 120_000);
    await requireDevice(["install", "-r", "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"], 120_000);
    await requireDevice(["shell", "pm", "grant", app, "android.permission.RECEIVE_SMS"]);
    await requireDevice(["shell", "pm", "grant", app, "android.permission.CAMERA"]);
    nameChanged = true;
    await requireDevice(["shell", "settings", "put", "global", "device_name", `'Smoke Sender ${runId}'`]);
    cleanupNeeded = true;
    await requireDevice(["shell", "am", "start", "-W", "-n", activity]);
    failed = (await phase("loginAndPair", false)).outcome !== "passed";
  } catch {
    failed = true;
    try { report("setup", "setup", "failed"); } catch { console.error("Smoke setup report unavailable"); }
    await failureEvidence("setup");
  } finally {
    try {
      input.resetCamera();
    } catch {
      failed = true;
      console.error("Smoke camera frame cleanup failed");
    }
    if (cleanupNeeded) {
      failed ||= signal?.aborted === true;
      const method = "restoreDeliverAndTeardown";
      let restore = { outcome: "interrupted", cleanupVerified: false };
      try {
        if (await restartSender()) restore = await phase(method, failed);
        else {
          report(method, method, restore.outcome);
          restore.cleanupVerified = await failureEvidence(method);
        }
      } catch {
        console.error("Smoke restore report unavailable");
        restore.cleanupVerified = await failureEvidence(method);
      }
      if (restore.outcome !== "passed") {
        failed = true;
        if (!restore.cleanupVerified) {
          // A failed test or activity launch may never reach its in-process cleanup.
          const recovery = `${method}-recovery`;
          try {
            await stopChrome();
            if (!await restartSender()) console.error("Smoke recovery relaunch failed; attempting cleanup instrumentation");
          } catch {
            console.error("Smoke recovery preparation failed; attempting cleanup instrumentation");
          }
          try {
            await phase(method, true, recovery);
          } catch {
            console.error("Smoke recovery report unavailable");
            await failureEvidence(recovery);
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
      if (cleanupNeeded && !input.qrLoaded) await startupEvidence();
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
    console.error("Smoke orchestration failed. Check ANDROID_SERIAL, PINGLIDE_SMOKE_CAMERA_IMAGE and the safe reports.");
    process.exitCode = 1;
  }
}
