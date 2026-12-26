import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { appendFileSync, copyFileSync, mkdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { preflight } from "../distribution/preflight.mjs";
import { verifyApk } from "../distribution/verify-apk.mjs";
import { github } from "./github.mjs";
import { authorizeReleasePush, releaseIdentity, readVersionAt } from "./production-policy.mjs";
import {
  inspectPublication, publishCandidate, readCandidate, recordCandidate, recoverPublication, reserveCandidate,
} from "./production-publication.mjs";
const gradlePath = "app/build.gradle.kts";
const changelogPath = "CHANGELOG.md";

export async function runProduction(command, { env, event, git, gradle, changelog, api, directory, download, verify,
  sourceApk, output }) {
  assert.ok(env.GITHUB_EVENT_NAME === "push" && env.GITHUB_REF === "refs/heads/main" && !event.deleted,
    "Unauthorized production release event");
  const commit = git("rev-parse", "HEAD");
  assert.match(commit, /^[0-9a-f]{40}$/);
  assert.ok(commit === env.GITHUB_SHA && commit === event.after, "Push, workflow and checkout SHA mismatch");
  if (command === "authorize") {
    if (!await authorizeReleasePush(api, env.GITHUB_REPOSITORY, commit)) return;
  } else {
    assert.equal(commit, env.AUTHORIZED_COMMIT, "Unauthorized checkout");
  }
  const identity = releaseIdentity(commit, gradle, changelog);
  const readPublished = sha => readVersionAt(git, sha, commit);
  if (command === "authorize") {
    preflight(env.GITHUB_REF_TYPE, JSON.parse(env.PUBLIC_VARIABLES), env.SIGNING_FALLBACK);
    await inspectPublication(api, identity, gradle, changelog, readPublished);
    output({ commit });
    return;
  }
  const expected = {
    signerSha256: (env.PINGLIDE_SIGNING_CERT_SHA256 ?? "").replaceAll(":", "").toLowerCase(),
  };
  assert.match(expected.signerSha256, /^[0-9a-f]{64}$/, "Missing approved production signer");
  const verifyCandidate = apk => verify("release", apk, expected.signerSha256);
  const inspect = options => inspectPublication(api, identity, gradle, changelog, readPublished, expected.signerSha256, options);
  if (command === "candidate") {
    await reserveCandidate(api, identity, env.GITHUB_RUN_ID, await inspect());
    mkdirSync(directory, { recursive: true });
    copyFileSync(sourceApk, join(directory, identity.filename));
    recordCandidate(directory, identity, expected, verifyCandidate);
  } else {
    if (command === "prepare") {
      output(await recoverPublication(api, identity, await inspect(), env.GITHUB_RUN_ID,
        env.GITHUB_RUN_ATTEMPT, directory, download, expected, verifyCandidate));
    } else if (command === "publish") {
      const candidate = readCandidate(directory, identity, expected, verifyCandidate);
      await publishCandidate(api, identity, directory, candidate, inspect);
    } else {
      throw new Error("Expected authorize, prepare, candidate or publish");
    }
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const env = process.env;
  await runProduction(process.argv[2], {
    env, event: JSON.parse(readFileSync(env.GITHUB_EVENT_PATH, "utf8")),
    git: (...args) => execFileSync("git", args, { encoding: "utf8" }).trim(),
    gradle: readFileSync(gradlePath, "utf8"), changelog: readFileSync(changelogPath, "utf8"),
    api: github(env), directory: "build/production-candidate",
    sourceApk: "app/build/outputs/apk/release/app-release.apk", verify: verifyApk,
    download: (runId, name, directory) => execFileSync("gh", [
      "run", "download", runId, "--repo", env.GITHUB_REPOSITORY, "--name", name, "--dir", directory,
    ], { stdio: "inherit" }),
    output: values => appendFileSync(env.GITHUB_OUTPUT,
      Object.entries(values).map(([key, value]) => `${key}=${value}\n`).join("")),
  });
}
