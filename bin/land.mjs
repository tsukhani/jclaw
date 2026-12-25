#!/usr/bin/env node
// Lands a Jira ticket's branch on main (JF-1492). The tests and checks are run here, on the commit that lands, so
// "tested" is never the word of the agent that wrote the code. It catches mistakes, not a deliberate bypass: agents
// run as the operator and could write a record themselves.
//
//   node bin/land.mjs reviewed <branch> --by "<who>"
//   node bin/land.mjs delta <branch>
//   node bin/land.mjs land <branch> [--tests <name>,...] [--unreviewed "<why>"]
//   node bin/land.mjs audit [<from>]
import { spawnSync } from "node:child_process";
import { closeSync, existsSync, mkdirSync, openSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { basename, join, resolve } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import { fileURLToPath } from "node:url";

import { ticketKeys } from "./jira-release.mjs";
import { TICKET_BRANCH } from "./policy-guard.mjs";
import { classOfPath } from "./select-tests.mjs";

const USAGE = `usage: node bin/land.mjs reviewed <branch> --by "<who>"
       node bin/land.mjs delta <branch>
       node bin/land.mjs land <branch> [--tests <name>,...] [--unreviewed "<why>"]
       node bin/land.mjs audit [<from>]`;
const MAIN = "refs/heads/main";
const BUFFER = 256 * 1024 * 1024;

class Stop extends Error {
  constructor(code, message) {
    super(message);
    this.code = code;
  }
}
const refuse = (message) => { throw new Stop(1, message); };
const fail = (message) => { throw new Stop(2, message); };

// ─── Git ───

function git(dir, ...args) {
  const r = spawnSync("git", ["-C", dir, ...args], { encoding: "utf8", maxBuffer: BUFFER });
  if (r.status !== 0) fail(`git ${args.join(" ")} failed: ${(r.stderr || r.error?.message || "").trim()}`);
  return r.stdout.trimEnd();
}

const gitSays = (dir, ...args) => spawnSync("git", ["-C", dir, ...args]).status === 0;
const linesOf = (text) => text.split("\n").filter(Boolean);

function repository(cwd) {
  const worktrees = git(cwd, "worktree", "list", "--porcelain").split("\n\n").filter(Boolean).map((entry) => ({
    path: entry.match(/^worktree (.*)$/m)[1], branch: entry.match(/^branch refs\/heads\/(.*)$/m)?.[1] }));
  return { main: worktrees[0].path, worktrees,
    records: join(git(cwd, "rev-parse", "--path-format=absolute", "--git-common-dir"), "landing") };
}

function ticketBranch(repo, branch) {
  const key = TICKET_BRANCH.exec(branch)?.[1];
  if (!key) fail(`${branch} is not a ticket's branch: expected epic/<EPIC>/<type>/<KEY> or <type>/<KEY>.`);
  if (!gitSays(repo.main, "rev-parse", "--verify", "--quiet", `refs/heads/${branch}`)) fail(`no branch ${branch}.`);
  const tip = git(repo.main, "rev-parse", `refs/heads/${branch}^{commit}`);
  const base = git(repo.main, "merge-base", MAIN, tip);
  if (base === tip) refuse(`${branch} holds nothing main lacks.`);
  return { key, branch, tip, base, worktree: repo.worktrees.find((w) => w.branch === branch)?.path };
}

function requireClean(ticket) {
  if (!ticket.worktree) refuse(`${ticket.branch} is checked out in no worktree, so nothing can be tested there.`);
  const changes = linesOf(git(ticket.worktree, "status", "--porcelain"));
  if (changes.length > 0) refuse(`${ticket.branch}'s worktree holds uncommitted changes:\n${changes.join("\n")}`);
}

// ─── The review ───

const reviewFile = (repo, key) => join(repo.records, "reviews", `${key}.json`);

function readJson(path) {
  return existsSync(path) ? JSON.parse(readFileSync(path, "utf8")) : null;
}

function writeJson(path, value) {
  mkdirSync(resolve(path, ".."), { recursive: true });
  writeFileSync(path, `${JSON.stringify(value, null, 2)}\n`);
}

/**
 * The tree the reviewed commit gives once replayed over the branch's present base: the branch's own tree when only a
 * clean rebase came after the review. Not git patch-id, which ignores whitespace and so a re-indented Python line.
 */
function reviewedTree(repo, review, base) {
  if (!gitSays(repo.main, "cat-file", "-e", `${review.tip}^{commit}`)) {
    refuse(`the reviewed commit ${review.tip.slice(0, 9)} is gone from this repository: review the branch again.`);
  }
  const args = ["merge-tree", "--write-tree", `--merge-base=${review.base}`, base, review.tip];
  const r = spawnSync("git", ["-C", repo.main, ...args], { encoding: "utf8", maxBuffer: BUFFER });
  // 1 is a conflict: the tree then holds its markers, so it differs from the branch and the diff shows the resolution.
  if (r.status !== 0 && r.status !== 1) fail(`git ${args.join(" ")} failed: ${r.stderr.trim()}`);
  return r.stdout.split("\n")[0];
}

function changedSinceReview(repo, review, ticket) {
  const tree = reviewedTree(repo, review, ticket.base);
  return tree === git(repo.main, "rev-parse", `${ticket.tip}^{tree}`) ? null : tree;
}

function recordReview(repo, branch, by) {
  const ticket = ticketBranch(repo, branch);
  if (ticket.worktree) requireClean(ticket);
  writeJson(reviewFile(repo, ticket.key), { key: ticket.key, branch, by, tip: ticket.tip, base: ticket.base,
    at: new Date().toISOString() });
  return { code: 0, lines: [`${ticket.key}: review by ${by} recorded for ${ticket.tip.slice(0, 9)}.`] };
}

function delta(repo, branch) {
  const ticket = ticketBranch(repo, branch);
  const review = readJson(reviewFile(repo, ticket.key));
  if (!review) refuse(`${ticket.key} has no recorded review.`);
  const tree = changedSinceReview(repo, review, ticket);
  return tree ? { code: 1, lines: [git(repo.main, "diff", tree, ticket.tip)] }
    : { code: 0, lines: [`${ticket.key}: nothing changed since the review by ${review.by}.`] };
}

function reviewFor(repo, ticket, unreviewed) {
  const review = readJson(reviewFile(repo, ticket.key));
  if (!review) {
    if (unreviewed) return { unreviewed };
    refuse(`${ticket.key} has no recorded review. After a passing one run node bin/land.mjs reviewed ${ticket.branch} `
      + `--by "<who>"; if none covers it, land it with --unreviewed "<why>", which the record keeps.`);
  }
  if (changedSinceReview(repo, review, ticket)) {
    refuse(`${ticket.branch} changed after the review by ${review.by}: node bin/land.mjs delta ${ticket.branch} shows `
      + "how. Have that change reviewed, then record the review again.");
  }
  return { review: { by: review.by, tip: review.tip, at: review.at } };
}

// ─── The tests ───

const ATTRIBUTES = String.raw`(?:\s+[\w:.-]+="[^"]*")*`;
const TESTCASE = new RegExp(String.raw`<testcase(${ATTRIBUTES})\s*(?:/>|>([\s\S]*?)</testcase>)`, "g");

/** The outcome of each test case in a JUnit report, as Gradle, vitest and node --test write it. */
export function testCases(xml) {
  return [...xml.replace(/<!\[CDATA\[[\s\S]*?\]\]>/g, "").matchAll(TESTCASE)].map(([, , body = ""]) =>
    /<(?:failure|error)\b/.test(body) ? "failed" : /<skipped\b/.test(body) ? "skipped" : "passed");
}

const VITEST = /^frontend\/test\/.+\.(?:test|spec)\.ts$/;
const NODE_TEST = /\.test\.mjs$/;
const JAVA_TEST = /^test\/.*Test\.java$/;
const JAVA_CLASS = /^(?:\w+\.)*[A-Z]\w*$/;

/** The runner and the name a test goes by, from a changed path or a --tests entry; null for no test this can run. */
export function testOf(name) {
  if (JAVA_TEST.test(name)) return { kind: "java", name: classOfPath(name) };
  if (VITEST.test(name)) return { kind: "vitest", name };
  if (NODE_TEST.test(name)) return { kind: "node", name };
  return JAVA_CLASS.test(name) ? { kind: "java", name } : null;
}

function isAbstractBase(worktree, path) {
  return JAVA_TEST.test(path)
    && new RegExp(String.raw`\babstract\s+class\s+${basename(path, ".java")}\b`).test(readFileSync(join(worktree, path), "utf8"));
}

function testsToRun(ticket, changed, named) {
  const tests = new Map();
  for (const name of named) {
    const test = testOf(name);
    if (!test) fail(`--tests ${name}: expected a Java test class, a frontend/test/ file or a *.test.mjs file.`);
    tests.set(test.name, test);
  }
  for (const path of changed) {
    const test = path.includes("/") && testOf(path);
    if (test && !isAbstractBase(ticket.worktree, path)) tests.set(test.name, test);
  }
  return [...tests.values()];
}

function runStep(ctx, ticket, label, dir, command, args) {
  const log = join(ticket.worktree, "logs", `land-${label}.log`);
  mkdirSync(join(ticket.worktree, "logs"), { recursive: true });
  ctx.say(`${label}: ${[command, ...args].join(" ")}`);
  const out = openSync(log, "w");
  const r = spawnSync(command, args, { cwd: dir, env: ctx.env, stdio: ["ignore", out, out] });
  closeSync(out);
  if (r.error) fail(`${command} could not run: ${r.error.message}`);
  return { ok: r.status === 0, log };
}

function reportsOf(dir, test) {
  if (!existsSync(dir)) return [];
  // A nested class reports in a file of its own, named after the class that holds it.
  return readdirSync(dir).filter((f) => f === `TEST-${test}.xml` || f.startsWith(`TEST-${test}$`)).map((f) => join(dir, f));
}

function runTests(ctx, ticket, tests) {
  const of = (kind) => tests.filter((t) => t.kind === kind).map((t) => t.name);
  const results = [];
  const record = (step, name, outcomes) => {
    if (outcomes.length === 0) refuse(`${name} produced no result, so it did not run: ${step.log}`);
    const count = (outcome) => outcomes.filter((o) => o === outcome).length;
    results.push({ name, passed: count("passed"), failed: count("failed"), skipped: count("skipped") });
  };
  const settle = (step, names) => {
    const failed = results.filter((r) => names.includes(r.name) && r.failed > 0).map((r) => r.name);
    if (failed.length > 0 || !step.ok) refuse(`tests failed${failed.length ? `: ${failed.join(", ")}` : ""}. Log: ${step.log}`);
  };

  for (const name of of("node")) {
    const report = join(ticket.worktree, "logs", "land-node.xml");
    rmSync(report, { force: true });
    const step = runStep(ctx, ticket, "node", ticket.worktree, "node", ["--test", "--test-reporter=spec",
      "--test-reporter-destination=stdout", "--test-reporter=junit", `--test-reporter-destination=${report}`, name]);
    record(step, name, existsSync(report) ? testCases(readFileSync(report, "utf8")) : []);
    settle(step, [name]);
  }

  const vitest = of("vitest");
  if (vitest.length > 0) {
    const report = join(ticket.worktree, "frontend", "test-report", "junit.xml");
    rmSync(report, { force: true });
    const files = vitest.map((name) => name.slice("frontend/".length));
    const step = runStep(ctx, ticket, "vitest", join(ticket.worktree, "frontend"), "pnpm", ["exec", "vitest", "run", ...files]);
    const suites = existsSync(report) ? readFileSync(report, "utf8").split(/(?=<testsuite )/) : [];
    vitest.forEach((name, i) => record(step, name,
      suites.filter((s) => s.startsWith(`<testsuite name="${files[i]}"`)).flatMap(testCases)));
    settle(step, vitest);
  }

  const java = of("java");
  if (java.length > 0) {
    const dir = join(ticket.worktree, "build", "test-results", "test");
    for (const name of java) for (const old of reportsOf(dir, name)) rmSync(old);
    const step = runStep(ctx, ticket, "gradle", ticket.worktree, "./gradlew",
      ["test", "--rerun", ...java.flatMap((name) => ["--tests", name])]);
    for (const name of java) {
      record(step, name, reportsOf(dir, name).flatMap((path) => testCases(readFileSync(path, "utf8"))));
    }
    settle(step, java);
  }
  return results;
}

// AGENTS.md, Running and verifying: a run started beside a full suite or /deploy's pre-push hook starves, and both fail
// on timeouts neither change caused.
const BUSY = [["a full test suite", "gradle-wrapper[.]jar.* (test|playAutotest)( |$)", / --tests | -Ptests=/],
  ["/deploy's pre-push hook", "[.]githooks/pre-push", null]];

function busyWith(env) {
  return BUSY.find(([, pattern, narrowed]) => {
    const found = spawnSync("pgrep", ["-fl", pattern], { encoding: "utf8", env, maxBuffer: BUFFER });
    if (found.error || found.status > 1) fail(`pgrep could not run: ${found.error?.message ?? found.stderr.trim()}`);
    return linesOf(found.stdout).some((line) => !narrowed?.test(line));
  })?.[0];
}

async function waitForQuiet(ctx) {
  const until = Date.now() + ctx.waitMs;
  for (let said = null, busy; (busy = busyWith(ctx.env)); said = busy) {
    if (Date.now() >= until) fail(`${busy} is still running, so the tests were not started. Try again once it ends.`);
    if (busy !== said) ctx.say(`waiting for ${busy} to end`);
    await sleep(ctx.pollMs);
  }
}

// ─── Landing ───

function requireSigned(repo, ticket) {
  const me = git(repo.main, "config", "user.email");
  const bad = linesOf(git(repo.main, "log", "--format=%G?%x09%ce%x09%h %s", `${ticket.base}..${ticket.tip}`))
    .map((line) => line.split("\t")).filter(([status, committer]) => status !== "G" || committer !== me);
  if (bad.length > 0) {
    refuse(`these commits are not signed by this checkout's own identity:\n${bad.map(([, , commit]) => commit).join("\n")}`);
  }
}

function requireFreeMainCheckout(repo, changed, added) {
  if (repo.worktrees[0].branch !== "main") refuse(`the main checkout is on ${repo.worktrees[0].branch ?? "no branch"}, not main.`);
  const edited = git(repo.main, "status", "--porcelain", "-z", "--no-renames", "--untracked-files=all").split("\0")
    .filter(Boolean).map((entry) => entry.slice(3));
  // A file the branch adds and the main checkout already holds is untracked or ignored there: git would overwrite an ignored one.
  const blocking = new Set([...edited.filter((path) => changed.includes(path)),
    ...added.filter((path) => existsSync(join(repo.main, path)))]);
  if (blocking.size > 0) {
    refuse("the main checkout holds uncommitted edits to files this branch changes, which may be another session's: "
      + `stop and ask the operator.\n${[...blocking].join("\n")}`);
  }
}

async function land(ctx, repo, branch, { tests: named, unreviewed }) {
  const ticket = ticketBranch(repo, branch);
  requireClean(ticket);
  const main = git(repo.main, "rev-parse", MAIN);
  if (ticket.base !== main) refuse(`${branch} is not rebased onto main: run git rebase main in ${ticket.worktree}.`);
  const paths = (...filter) => git(repo.main, "diff", "--name-only", "--no-renames", "-z", ...filter, main, ticket.tip)
    .split("\0").filter(Boolean);
  const mainIsFree = () => requireFreeMainCheckout(repository(repo.main), paths(), paths("--diff-filter=A"));
  mainIsFree();
  requireSigned(repo, ticket);
  const review = reviewFor(repo, ticket, unreviewed);
  const selected = testsToRun(ticket, paths("--diff-filter=d"), named);

  await waitForQuiet(ctx);
  const checks = ["check", "check-arch"];
  const check = (name) => {
    const step = runStep(ctx, ticket, name, ticket.worktree, "./jclaw.sh", [name]);
    if (!step.ok) refuse(`./jclaw.sh ${name} failed. Log: ${step.log}`);
  };
  check(checks[0]);
  const results = runTests(ctx, ticket, selected);
  check(checks[1]);

  requireClean(ticket);
  if (git(ticket.worktree, "rev-parse", "HEAD") !== ticket.tip) refuse(`${branch} moved while its tests ran: land it again.`);
  if (git(repo.main, "rev-parse", MAIN) !== main) refuse("main moved while the tests ran: rebase onto it and land again.");
  // Another session may have switched the main checkout's branch since, and the fast-forward moves whichever is out.
  mainIsFree();
  const commits = linesOf(git(repo.main, "rev-list", `${main}..${ticket.tip}`));
  const merged = spawnSync("git", ["-C", repo.main, "merge", "--ff-only", ticket.tip], { encoding: "utf8", env: ctx.env });
  if (merged.status !== 0) refuse(`the fast-forward was refused: ${merged.stderr.trim()}`);
  if (git(repo.main, "rev-parse", MAIN) !== ticket.tip) fail(`main is not at ${ticket.tip} after the merge.`);

  writeJson(join(repo.records, "landed", `${ticket.key}-${ticket.tip.slice(0, 12)}.json`), { key: ticket.key, branch,
    base: main, tip: ticket.tip, commits, ...review, tests: results, checks, at: new Date().toISOString() });
  // Used up: a later branch of the same ticket needs a review of its own.
  rmSync(reviewFile(repo, ticket.key), { force: true });
  const idle = results.filter((r) => r.passed === 0).map((r) => r.name);
  return { code: 0, lines: [
    `${ticket.key}: main is at ${ticket.tip}.`,
    review.review ? `Reviewed by ${review.review.by}.` : `Unreviewed: ${unreviewed}`,
    `Tests: ${results.map((r) => `${r.name} (${r.passed} passed${r.skipped ? `, ${r.skipped} skipped` : ""})`).join(", ")
      || "none changed and none named"}.`,
    ...(idle.length > 0 ? [`Every test was skipped in ${idle.join(", ")}: that proves nothing.`] : []),
    `Then: git worktree remove ${ticket.worktree} && git branch -d ${branch}, and move ${ticket.key} to Review.`,
  ] };
}

// ─── What landed without a record ───

function landings(repo) {
  const dir = join(repo.records, "landed");
  return existsSync(dir) ? readdirSync(dir).filter((f) => f.endsWith(".json")).map((f) => readJson(join(dir, f))) : [];
}

function audit(repo, from) {
  const start = from ?? git(repo.main, "describe", "--tags", "--abbrev=0", "--match", "v*", MAIN);
  // Commits from before this script reached main could have no record.
  const since = git(repo.main, "log", "--diff-filter=A", "--format=%H", MAIN, "--", "bin/land.mjs").split("\n").at(-1);
  if (!since) return { code: 0, lines: ["bin/land.mjs is not on main yet, so there is nothing to compare."] };
  const byCommit = new Map(landings(repo).flatMap((landing) => landing.commits.map((commit) => [commit, landing])));
  const lines = new Set();
  for (const line of linesOf(git(repo.main, "log", "--reverse", "--first-parent", "--format=%H%x09%s",
    MAIN, `^${start}`, `^${since}`))) {
    const [commit, subject] = line.split("\t");
    // The factory's own merge, which .sandcastle/merge.ts checks.
    if (/^Merge branch 'agent\//.test(subject)) continue;
    const landing = byCommit.get(commit);
    if (!landing) {
      if (ticketKeys([subject]).length > 0) lines.add(`${commit.slice(0, 9)} landed without bin/land.mjs: ${subject}`);
    } else if (landing.unreviewed) {
      lines.add(`${landing.key} landed unreviewed: ${landing.unreviewed}`);
    }
  }
  return lines.size > 0 ? { code: 1, lines: [...lines] }
    : { code: 0, lines: [`Every ticket's commit on main since ${start} landed through bin/land.mjs with a review.`] };
}

// ─── Command line ───

function parse(args) {
  const [command, ...rest] = args;
  const options = {};
  const names = [];
  for (let i = 0; i < rest.length; i++) {
    if (!rest[i].startsWith("--")) names.push(rest[i]);
    else if (rest[i + 1]?.trim() && !(rest[i] in options)) options[rest[i]] = rest[++i].trim();
    else return null;
  }
  const takes = { reviewed: ["--by"], delta: [], land: ["--tests", "--unreviewed"], audit: [] }[command];
  if (!takes || Object.keys(options).some((o) => !takes.includes(o))) return null;
  if (command === "audit" ? names.length > 1 : names.length !== 1) return null;
  if (command === "reviewed" && !options["--by"]) return null;
  return { command, name: names[0], options };
}

/** 0 when done or nothing to list, 1 when refused or something listed, 2 when misused or a tool could not run. */
export async function run(args, { cwd, env = process.env, say = () => {}, pollMs = 10_000, waitMs = 30 * 60_000 }) {
  const asked = parse(args);
  if (!asked) return { code: 2, lines: [USAGE] };
  const { command, name, options } = asked;
  try {
    const repo = repository(cwd);
    if (command === "reviewed") return recordReview(repo, name, options["--by"]);
    if (command === "delta") return delta(repo, name);
    if (command === "audit") return audit(repo, name);
    return await land({ env, say, pollMs, waitMs }, repo, name, { unreviewed: options["--unreviewed"],
      tests: (options["--tests"] ?? "").split(",").map((t) => t.trim()).filter(Boolean) });
  } catch (error) {
    if (error instanceof Stop) return { code: error.code, lines: [error.message] };
    throw error;
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const { code, lines } = await run(process.argv.slice(2), { cwd: process.cwd(),
    say: (line) => process.stderr.write(`[land] ${line}\n`) });
  (code === 2 ? process.stderr : process.stdout).write(`${lines.join("\n")}\n`);
  process.exitCode = code;
}
