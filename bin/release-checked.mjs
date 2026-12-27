#!/usr/bin/env node
// The commits /release-check's step 9 passed the fast checks and the bin/ tests on, so .githooks/pre-push need not run
// them again on the release commit /deploy pushes (JF-1587). Contract and exit codes: bin/README.md.

import { execFileSync } from "node:child_process";
import { readFileSync, realpathSync, renameSync, writeFileSync } from "node:fs";
import { isAbsolute, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

/** The record's name in the clone's common git directory, which every worktree of the clone shares. */
export const RECORD = "jclaw-release-checked.json";
/** A pass older than this vouches for nothing: the tools the checks ran with, node's and the fork's, may have moved. */
export const MAX_AGE_MS = 24 * 60 * 60 * 1000;
export const KEEP = 20;
const SHA = /^[0-9a-f]{40}$/;
const isSha = (value) => typeof value === "string" && SHA.test(value);

/** The entries of a record's text, each {commit, tree, checkedAt}, or null when it is not a record this script writes. */
export function parseRecord(text) {
  let data;
  try {
    data = JSON.parse(text);
  } catch {
    return null;
  }
  const entries = data?.entries;
  if (!Array.isArray(entries)) return null;
  const wellFormed = entries.every((e) => isSha(e?.commit) && isSha(e?.tree) && typeof e?.checkedAt === "string"
    && Number.isFinite(Date.parse(e.checkedAt)));
  return wellFormed ? entries : null;
}

const age = (ms) => (ms < 2 * 60 * 60 * 1000 ? `${Math.floor(ms / 60_000)} min` : `${Math.floor(ms / 3_600_000)} h`);

/**
 * Whether {@code entries} vouch for {@code commit}, whose tree is {@code tree}, at {@code now}: {hit: true, ageMs} for a
 * pass recorded on that very commit and tree no more than MAX_AGE_MS before, else {hit: false, reason}. Null entries
 * are a record that could not be read.
 */
export function verdict(entries, commit, tree, now) {
  if (entries === null) return { hit: false, reason: "the record is unreadable" };
  const mine = entries.filter((e) => e.commit === commit);
  if (mine.length === 0) return { hit: false, reason: "no pass recorded for this commit" };
  const sameTree = mine.filter((e) => e.tree === tree);
  if (sameTree.length === 0) return { hit: false, reason: "the pass recorded for this commit names another tree" };
  const ageMs = now - Math.max(...sameTree.map((e) => Date.parse(e.checkedAt)));
  if (ageMs < 0) return { hit: false, reason: "the pass is recorded as later than now" };
  if (ageMs > MAX_AGE_MS) return { hit: false, reason: `the pass was recorded ${age(ageMs)} ago, over the 24 h limit` };
  return { hit: true, ageMs };
}

/** {@code entries} with {@code entry} first, less any other entry of its commit and any that no longer vouches, at most KEEP. */
export function addEntry(entries, entry, now) {
  const live = entries.filter((e) => e.commit !== entry.commit
    && now - Date.parse(e.checkedAt) >= 0 && now - Date.parse(e.checkedAt) <= MAX_AGE_MS);
  return [entry, ...live].slice(0, KEEP);
}

const git = (cwd, ...args) => execFileSync("git", args, { cwd, encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();

function recordPath(cwd) {
  const dir = git(cwd, "rev-parse", "--git-common-dir");
  return join(isAbsolute(dir) ? dir : resolve(cwd, dir), RECORD);
}

/** The record's entries, null when it cannot be read, or undefined when there is none. */
function readEntries(path) {
  let text;
  try {
    text = readFileSync(path, "utf8");
  } catch (error) {
    return error.code === "ENOENT" ? undefined : null;
  }
  return parseRecord(text);
}

const USAGE = "usage: release-checked.mjs record | release-checked.mjs check <full sha>";

/** The exit code and the line to print, for the arguments after the script's name, run in {@code cwd} at {@code now}. */
export function run(argv, cwd, now) {
  const [command, sha] = argv;
  try {
    if (command === "record" && argv.length === 1) {
      // The checks ran on the working tree, so they vouch for HEAD only when the tree is HEAD's own.
      if (git(cwd, "status", "--porcelain") !== "") {
        return { code: 1, message: "the checkout holds changes or files HEAD does not, so its checks were not of a commit: nothing recorded" };
      }
      const commit = git(cwd, "rev-parse", "HEAD");
      const tree = git(cwd, "rev-parse", "HEAD^{tree}");
      const path = recordPath(cwd);
      const entries = addEntry(readEntries(path) ?? [], { commit, tree, checkedAt: new Date(now).toISOString() }, now);
      const partial = `${path}.${process.pid}.tmp`;
      writeFileSync(partial, JSON.stringify({ entries }, null, 2) + "\n");
      renameSync(partial, path);
      return { code: 0, message: `recorded ${commit}` };
    }
    if (command === "check" && argv.length === 2) {
      if (!isSha(sha)) return { code: 2, message: "give the commit's full sha" };
      let tree;
      try {
        tree = git(cwd, "rev-parse", "--verify", "--quiet", `${sha}^{tree}`);
      } catch {
        return { code: 2, message: `no commit ${sha} in this clone` };
      }
      const entries = readEntries(recordPath(cwd));
      if (entries === undefined) return { code: 1, message: "no pass recorded" };
      const found = verdict(entries, sha, tree, now);
      return found.hit ? { code: 0, message: `recorded ${age(found.ageMs)} ago` } : { code: 1, message: found.reason };
    }
  } catch (error) {
    return { code: 2, message: `git failed: ${(error.stderr || error.message || "").toString().trim()}` };
  }
  return { code: 2, message: USAGE };
}

// Compared through realpath: a script reached by a symlinked path, as under macOS's /var, must still run rather than
// exit 0 having checked nothing.
if (process.argv[1] && realpathSync(process.argv[1]) === realpathSync(fileURLToPath(import.meta.url))) {
  const { code, message } = run(process.argv.slice(2), process.cwd(), Date.now());
  (code === 0 ? process.stdout : process.stderr).write(`${message}\n`);
  process.exit(code);
}
