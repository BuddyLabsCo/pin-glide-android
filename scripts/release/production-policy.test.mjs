import assert from "node:assert/strict";
import { test } from "node:test";
import { authorizeReleasePush } from "./production-policy.mjs";

const repository = "BuddyLabsCo/pin-glide-android";
const sha = "a".repeat(40);
const repo = { full_name: repository };
const pull = {
  number: 227, merged_at: "2026-12-26T16:27:04Z", merge_commit_sha: sha,
  head: { ref: "auto-release", repo },
  base: { ref: "main", repo },
};

test("only the exact same-repository merged release PR authorizes publication", async () => {
  const detail = { ...pull, merged: true, merged_by: { type: "User" } };
  const api = {
    list(path) {
      assert.equal(path, `/commits/${sha}/pulls`);
      return [pull];
    },
    request(method, path) {
      assert.deepEqual([method, path], ["GET", "/pulls/227"]);
      return detail;
    },
  };
  assert.equal(await authorizeReleasePush(api, repository, sha), true);
  for (const change of [
    { merged_at: null },
    { merge_commit_sha: "b".repeat(40) },
    { head: { ref: "feature", repo } },
    { head: { ref: "auto-release", repo: { full_name: "fork/pin-glide-android" } } },
    { base: { ref: "other", repo } },
    { base: { ref: "main", repo: { full_name: "other/pin-glide-android" } } },
  ]) {
    assert.equal(await authorizeReleasePush({ list: () => [{ ...pull, ...change }] }, repository, sha), false);
  }
  for (const change of [
    { merged: false }, { merged_by: { type: "Bot" } }, { auto_merge: {} }, { merge_commit_sha: "b".repeat(40) },
  ]) {
    await assert.rejects(authorizeReleasePush({ ...api, request: () => ({ ...detail, ...change }) },
      repository, sha), /Unauthorized|SHA mismatch/);
  }
  await assert.rejects(authorizeReleasePush({ list: () => [pull, pull] }, repository, sha), /Ambiguous/);
});
