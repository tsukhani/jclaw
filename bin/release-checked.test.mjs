// node --test bin/release-checked.test.mjs
// The CLI runs in scratch repositories; the hook's use of it is tested in bin/candidate-vouch.test.mjs.

import { deepStrictEqual, strictEqual } from "node:assert";
import { spawnSync } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { addEntry, KEEP, MAX_AGE_MS, parseRecord, RECORD, verdict } from "./release-checked.mjs";

const SCRIPT = join(resolve(dirname(fileURLToPath(import.meta.url))), "release-checked.mjs");
const A = "a".repeat(40);
const B = "b".repeat(40);
const T = "1".repeat(40);
const U = "2".repeat(40);
const NOW = Date.parse("2026-12-27T12:00:00.000Z");
const at = (ms) => new Date(ms).toISOString();
const entry = (over = {}) => ({ commit: A, tree: T, checkedAt: at(NOW - 60_000), ...over });

test("a pass recorded on the commit and its tree within the day vouches for it, the limit itself included", () => {
  deepStrictEqual(verdict([entry()], A, T, NOW), { hit: true, ageMs: 60_000 });
  deepStrictEqual(verdict([entry({ checkedAt: at(NOW) })], A, T, NOW), { hit: true, ageMs: 0 });
  deepStrictEqual(verdict([entry({ checkedAt: at(NOW - MAX_AGE_MS) })], A, T, NOW), { hit: true, ageMs: MAX_AGE_MS });
  deepStrictEqual(verdict([entry({ commit: B }), entry()], A, T, NOW), { hit: true, ageMs: 60_000 });
});

test("another commit, another tree, a pass over a day old or later than now, and an unreadable record vouch for nothing", () => {
  deepStrictEqual(verdict([entry({ commit: B })], A, T, NOW), { hit: false, reason: "no pass recorded for this commit" });
  deepStrictEqual(verdict([], A, T, NOW), { hit: false, reason: "no pass recorded for this commit" });
  deepStrictEqual(verdict([entry({ tree: U })], A, T, NOW),
    { hit: false, reason: "the pass recorded for this commit names another tree" });
  deepStrictEqual(verdict([entry({ checkedAt: at(NOW - MAX_AGE_MS - 1) })], A, T, NOW),
    { hit: false, reason: "the pass was recorded 24 h ago, over the 24 h limit" });
  deepStrictEqual(verdict([entry({ checkedAt: at(NOW + 1) })], A, T, NOW),
    { hit: false, reason: "the pass is recorded as later than now" });
  deepStrictEqual(verdict(null, A, T, NOW), { hit: false, reason: "the record is unreadable" });
});

test("only a record of well-formed entries parses; anything else is unreadable", () => {
  deepStrictEqual(parseRecord(JSON.stringify({ entries: [entry()] })), [entry()]);
  deepStrictEqual(parseRecord(JSON.stringify({ entries: [] })), []);
  for (const text of ["", "{", "null", "[]", '{"entries":{}}', JSON.stringify({ entries: [entry({ commit: A.slice(0, 12) })] }),
    JSON.stringify({ entries: [entry({ tree: 7 })] }), JSON.stringify({ entries: [entry({ checkedAt: "yesterday" })] }),
    JSON.stringify({ entries: [entry(), { commit: A, tree: T }] }), JSON.stringify({ entries: [null] })]) {
    strictEqual(parseRecord(text), null, text);
  }
});

test("a new pass replaces its commit's older one and drops passes that no longer vouch, keeping at most KEEP", () => {
  const fresh = entry({ checkedAt: at(NOW) });
  deepStrictEqual(addEntry([entry(), entry({ commit: B })], fresh, NOW), [fresh, entry({ commit: B })]);
  deepStrictEqual(addEntry([entry({ commit: B, checkedAt: at(NOW - MAX_AGE_MS - 1) }),
    entry({ commit: B, checkedAt: at(NOW + 1) })], fresh, NOW), [fresh]);
  const others = (n) => Array.from({ length: n }, (_, i) => entry({ commit: i.toString(16).padStart(40, "c") }));
  strictEqual(addEntry(others(KEEP - 2), fresh, NOW).length, KEEP - 1);
  deepStrictEqual(addEntry(others(KEEP - 1), fresh, NOW), [fresh, ...others(KEEP - 1)]);
  deepStrictEqual(addEntry(others(KEEP), fresh, NOW), [fresh, ...others(KEEP - 1)]);
});

const inRepo = (body) => {
  const dir = mkdtempSync(join(tmpdir(), "release-checked-"));
  const env = { ...process.env, GIT_CONFIG_GLOBAL: "/dev/null", GIT_CONFIG_NOSYSTEM: "1" };
  for (const k of Object.keys(env)) if (k.startsWith("GIT_") && !k.startsWith("GIT_CONFIG")) delete env[k];
  const git = (cwd, ...args) => spawnSync("git", args, { cwd, env, encoding: "utf8" }).stdout.trim();
  const work = join(dir, "work");
  try {
    git(dir, "init", "-q", "-b", "main", work);
    for (const [k, v] of [["user.name", "t"], ["user.email", "t@example.invalid"], ["commit.gpgsign", "false"]]) git(work, "config", k, v);
    const commit = (file, text) => {
      writeFileSync(join(work, file), text);
      git(work, "add", "-A");
      git(work, "commit", "-q", "-m", file);
      return git(work, "rev-parse", "HEAD");
    };
    const cli = (cwd, ...args) => {
      const r = spawnSync(process.execPath, [SCRIPT, ...args], { cwd, env, encoding: "utf8" });
      return { code: r.status, stdout: r.stdout, stderr: r.stderr };
    };
    body({ dir, work, git, commit, cli, record: join(work, ".git", RECORD) });
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
};

test("the CLI records HEAD and its tree, and a check of that commit then passes", () => {
  inRepo(({ work, git, commit, cli, record }) => {
    const sha = commit("a.txt", "a\n");
    deepStrictEqual(cli(work, "record"), { code: 0, stdout: `recorded ${sha}\n`, stderr: "" });
    const [written] = JSON.parse(readFileSync(record, "utf8")).entries;
    deepStrictEqual([written.commit, written.tree], [sha, git(work, "rev-parse", "HEAD^{tree}")]);
    deepStrictEqual(cli(work, "check", sha), { code: 0, stdout: "recorded 0 min ago\n", stderr: "" });
  });
});

test("a check runs the checks for a commit after the recorded one, and for a stale, corrupt or missing record", () => {
  inRepo(({ work, git, commit, cli, record }) => {
    const sha = commit("a.txt", "a\n");
    deepStrictEqual(cli(work, "check", sha), { code: 1, stdout: "", stderr: "no pass recorded\n" });
    cli(work, "record");
    const next = commit("b.txt", "b\n");
    deepStrictEqual(cli(work, "check", next), { code: 1, stdout: "", stderr: "no pass recorded for this commit\n" });
    const tree = git(work, "rev-parse", `${sha}^{tree}`);
    writeFileSync(record, JSON.stringify({ entries: [{ commit: sha, tree, checkedAt: at(Date.now() - MAX_AGE_MS - 60_000) }] }));
    deepStrictEqual(cli(work, "check", sha),
      { code: 1, stdout: "", stderr: "the pass was recorded 24 h ago, over the 24 h limit\n" });
    writeFileSync(record, JSON.stringify({ entries: [{ commit: sha, tree: U, checkedAt: at(Date.now()) }] }));
    deepStrictEqual(cli(work, "check", sha),
      { code: 1, stdout: "", stderr: "the pass recorded for this commit names another tree\n" });
    writeFileSync(record, "{ not json");
    deepStrictEqual(cli(work, "check", sha), { code: 1, stdout: "", stderr: "the record is unreadable\n" });
  });
});

test("a corrupt record is replaced by the next pass rather than stopping it", () => {
  inRepo(({ work, commit, cli, record }) => {
    const sha = commit("a.txt", "a\n");
    writeFileSync(record, "{ not json");
    strictEqual(cli(work, "record").code, 0);
    deepStrictEqual(cli(work, "check", sha), { code: 0, stdout: "recorded 0 min ago\n", stderr: "" });
  });
});

test("the CLI records nothing for a checkout holding a change or a file HEAD does not", () => {
  const refused = "the checkout holds changes or files HEAD does not, so its checks were not of a commit: nothing recorded\n";
  inRepo(({ work, commit, cli, record }) => {
    commit("a.txt", "a\n");
    writeFileSync(join(work, "a.txt"), "changed\n");
    deepStrictEqual(cli(work, "record"), { code: 1, stdout: "", stderr: refused });
    strictEqual(existsSync(record), false);
  });
  inRepo(({ work, commit, cli, record }) => {
    commit("a.txt", "a\n");
    writeFileSync(join(work, "new.txt"), "new\n");
    deepStrictEqual(cli(work, "record"), { code: 1, stdout: "", stderr: refused });
    strictEqual(existsSync(record), false);
  });
});

test("a pass recorded in a linked worktree vouches for its commit in the main checkout", () => {
  inRepo(({ dir, work, git, commit, cli, record }) => {
    commit("a.txt", "a\n");
    const linked = join(dir, "linked");
    git(work, "worktree", "add", "-q", "--detach", linked, "HEAD");
    const sha = commit("b.txt", "b\n");
    git(linked, "checkout", "-q", "--detach", sha);
    deepStrictEqual(cli(linked, "record"), { code: 0, stdout: `recorded ${sha}\n`, stderr: "" });
    strictEqual(existsSync(record), true);
    deepStrictEqual(cli(work, "check", sha), { code: 0, stdout: "recorded 0 min ago\n", stderr: "" });
  });
});

test("the CLI reached through a symlinked path still checks, rather than exiting 0 having checked nothing", () => {
  inRepo(({ dir, work, commit }) => {
    const sha = commit("a.txt", "a\n");
    const linked = join(dir, "linked-bin");
    symlinkSync(dirname(SCRIPT), linked);
    const r = spawnSync(process.execPath, [join(linked, "release-checked.mjs"), "check", sha], { cwd: work, encoding: "utf8",
      env: { ...process.env, GIT_CONFIG_GLOBAL: "/dev/null", GIT_CONFIG_NOSYSTEM: "1" } });
    deepStrictEqual({ code: r.status, stderr: r.stderr }, { code: 1, stderr: "no pass recorded\n" });
  });
});

test("the CLI exits 2 for a sha that is not a full one, a commit the clone lacks, or other arguments", () => {
  inRepo(({ work, commit, cli }) => {
    const sha = commit("a.txt", "a\n");
    deepStrictEqual(cli(work, "check", sha.slice(0, 12)), { code: 2, stdout: "", stderr: "give the commit's full sha\n" });
    deepStrictEqual(cli(work, "check", B), { code: 2, stdout: "", stderr: `no commit ${B} in this clone\n` });
    const usage = "usage: release-checked.mjs record | release-checked.mjs check <full sha>\n";
    for (const args of [[], ["check"], ["record", sha], ["check", sha, sha], ["vouch", sha]]) {
      deepStrictEqual(cli(work, ...args), { code: 2, stdout: "", stderr: usage }, args.join(" "));
    }
  });
});
