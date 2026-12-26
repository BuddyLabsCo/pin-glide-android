import assert from "node:assert/strict";
import { checkVersion, readChangelog } from "./version-policy.mjs";

export function isReleasePull(pr, repository) {
  return pr.head?.ref === "auto-release" && pr.head.repo?.full_name === repository &&
    pr.base?.ref === "main" && pr.base.repo?.full_name === repository;
}

export function requireAuthorizedMerge(pr, repository) {
  assert.ok(pr?.merged === true && pr.merged_by?.type === "User" && !pr.auto_merge && repository &&
    isReleasePull(pr, repository),
  "Unauthorized production release merge");
  assert.match(pr.merge_commit_sha, /^[0-9a-f]{40}$/, "Invalid release merge SHA");
  return pr.merge_commit_sha;
}

export async function authorizeReleasePush(api, repository, commit) {
  const pulls = await api.list(`/commits/${commit}/pulls`);
  const matches = pulls.filter(pr => pr.merged_at && pr.merge_commit_sha === commit && isReleasePull(pr, repository));
  if (!matches.length) return false;
  assert.equal(matches.length, 1, "Ambiguous release merge");
  const detail = await api.request("GET", `/pulls/${matches[0].number}`);
  assert.equal(requireAuthorizedMerge(detail, repository), commit, "Release merge SHA mismatch");
  return true;
}

export function readVersionAt(git, commit, ancestorOf) {
  assert.match(commit, /^[0-9a-f]{40}$/);
  assert.equal(git("merge-base", commit, ancestorOf), commit, "Published release is not an ancestor of checkout");
  return releaseIdentity(commit, git("show", `${commit}:app/build.gradle.kts`), git("show", `${commit}:CHANGELOG.md`));
}

export function releaseIdentity(commit, gradle, changelog) {
  const version = checkVersion(gradle, changelog);
  const { notes, section } = readChangelog(changelog)[0];
  assert.ok(!notes.includes("<!-- verified-candidate:"), "Reserved release metadata marker");
  return {
    commit, ...version, tag: `v${version.versionName}`, notes, section,
    filename: `pin-glide-${version.versionName}.apk`,
  };
}
