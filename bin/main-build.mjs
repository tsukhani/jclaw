#!/usr/bin/env node
// Builds main in Jenkins between releases, so a failing test or an open Sonar issue shows when it lands rather than in
// a release's candidate (JF-1620). Contract and exit codes: bin/README.md.

import { execFileSync } from "node:child_process";
import { homedir } from "node:os";
import { join } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import { fileURLToPath } from "node:url";

import { postHeaders } from "./candidate-vouch.mjs";
import { jenkinsAt, jenkinsJson, listBuilds, testReport } from "./jenkins-results.mjs";

export const MAIN_JOB = "JClaw-main";
// These jobs take one lock and write to one Sonar project, so a build of main waits for none of them to be busy.
const SHARING = ["JClaw", "JClaw-candidate", MAIN_JOB];
const BRANCHES = "refs/heads/main-build/";
const POLL_MS = 20_000;
const WAIT_MS = 60 * 60_000;
const SHOWN = 10;
const VERDICTS = new Set(["SUCCESS", "FAILURE", "UNSTABLE"]);
const USAGE = "usage: main-build.mjs landed | check | wait";

/** Why no build was started or judged; `code` is the exit code `wait` gives it. */
class Refusal extends Error {
  constructor(message, code = 2) {
    super(message);
    this.code = code;
  }
}

function git(cwd, ...args) {
  try {
    return execFileSync("git", args, { cwd, encoding: "utf8", maxBuffer: 1 << 30, timeout: 120_000,
      stdio: ["ignore", "pipe", "pipe"], env: { ...process.env, GIT_TERMINAL_PROMPT: "0" } }).trim();
  } catch (error) {
    throw new Refusal(`git ${args[0]} failed: ${(error.stderr || error.message).trim().split("\n")[0]}`);
  }
}

// The formats whose match is a credential wherever it sits: those /secret-scan's Phase 2 lists for GitHub's push
// protection, and the AWS and Google keys and Telegram tokens of its battery. The rest of that scan needs a reader.
const CREDENTIALS = [
  /\bA(?:KIA|SIA)[0-9A-Z]{16}\b/g, /\bAIza[0-9A-Za-z_-]{35}\b/g, /\b\d{8,10}:[0-9A-Za-z_-]{35}\b/g,
  /\bsk_(?:live|test)_[0-9A-Za-z]{20,}/g, /\bhooks\.slack\.com\/(?:services|workflows)\/[0-9A-Za-z]+\/[0-9A-Za-z]+\/[0-9A-Za-z]{16,}/g,
  /\bxox[abposr]-[0-9]{8,}-[0-9]{8,}-[0-9A-Za-z-]{20,}/g, /\bgl(?:pat|oas|dt|rt|rtr|cbt|ft|imt|agent|soat|ffct)-[0-9A-Za-z_-]{20,}/g,
  /\bgh[pousr]_[0-9A-Za-z]{36}\b/g, /\bgithub_pat_[0-9A-Za-z_]{82}\b/g,
  /\bsk-(?:proj-|svcacct-|admin-)?[0-9A-Za-z_-]{20,}T3BlbkFJ[0-9A-Za-z_-]{20,}/g, /\bsk-ant-(?:api|admin)[0-9]{2}-[0-9A-Za-z_-]{80,}/g,
  /\bGOCSPX-[0-9A-Za-z_-]{28}\b/g, /\b(?:AC|SK)[0-9a-f]{32}\b/g, /\bSG\.[0-9A-Za-z_-]{22}\.[0-9A-Za-z_-]{43}\b/g,
  /\bnpm_[0-9A-Za-z]{36}\b/g,
];
const valuesIn = (line) => CREDENTIALS.flatMap((c) => [...line.matchAll(c)].map(([value]) => value));
const KEY_HEADER = /-----BEGIN(?: [A-Z0-9]+)* PRIVATE KEY(?: BLOCK)?-----(.*)$/;
const KEY_BODY = /[A-Za-z0-9+/=]{40,}/;
// A PGP block may put a version line and a blank one between its header and its key.
const KEY_REACH = 4;

/**
 * Where a `git log -p -U0` (each commit opened by a NUL, its short sha, then its message) adds a credential, as
 * `<sha> <path>` or `<sha> its message`, each once and never the value. A private key's header counts only with key
 * text after it, since tests hold bare ones. A value the commit also removes from that file is not added: its parent
 * held it, so the commit that brought it is on origin already or is reported here (JF-1632).
 */
export function credentialsIn(log) {
  const found = new Set();
  let sha = "";
  let path = null;
  let inHunk = false;
  let keyLines = 0;
  let added = new Set();
  let removed = new Set();
  const judge = () => {
    if ([...added].some((value) => !removed.has(value))) found.add(`${sha} ${path ?? "its message"}`);
    added = new Set();
    removed = new Set();
  };
  for (const line of log.split("\n")) {
    if (line.startsWith("\0")) { judge(); sha = line.slice(1); path = null; keyLines = 0; continue; }
    if (line.startsWith("diff --git ")) { judge(); path = ""; inHunk = false; keyLines = 0; continue; }
    if (path !== null && line.startsWith("@@ ")) inHunk = true;
    if (path !== null && !inHunk && line.startsWith("+++ ")) { path = line.replace(/^\+\+\+ (?:b\/)?/, ""); continue; }
    if (path !== null && inHunk && line.startsWith("-")) { for (const value of valuesIn(line)) removed.add(value); continue; }
    if (path !== null && !line.startsWith("+")) continue;
    const header = line.match(KEY_HEADER);
    const key = header ? KEY_BODY.test(header[1]) : keyLines > 0 && KEY_BODY.test(line);
    keyLines = header ? KEY_REACH : keyLines - 1;
    if (key) found.add(`${sha} ${path ?? "its message"}`);
    for (const value of valuesIn(line)) added.add(value);
  }
  judge();
  return [...found];
}

/** What a release under way is doing, or null. A scan of main then could close the release's own Sonar gate. */
function releaseUnderWay(cwd) {
  const making = git(cwd, "worktree", "list", "--porcelain").match(/^worktree .*\/\.claude\/worktrees\/release\/(v\S+)$/m);
  if (making) return `/release-check is making ${making[1]}`;
  const subject = git(cwd, "log", "-1", "--format=%s", "-E", "--grep=^Release v[0-9]+[.][0-9]+[.][0-9]+$", "refs/heads/main");
  const version = subject.match(/^Release (v\d+\.\d+\.\d+)$/)?.[1];
  return version && !git(cwd, "tag", "--list", version) ? `${version} is on main and not tagged yet` : null;
}

/** The main job's builds, whether Jenkins has that job, and which job sharing its lock is busy, or null. */
async function jenkinsState(jenkins) {
  const [builds, ...jobs] = await Promise.all([listBuilds(jenkins, MAIN_JOB, 20),
    ...SHARING.map((job) => jenkinsJson(jenkins, `/job/${job}/api/json?tree=inQueue,builds[number,building]{0,3}`))]);
  const busyWith = (i) => {
    const running = jobs[i]?.builds?.find((b) => b.building);
    if (running) return `${SHARING[i]} #${running.number} is running`;
    return jobs[i]?.inQueue ? `a ${SHARING[i]} build is queued` : null;
  };
  const busy = SHARING.map((_, i) => busyWith(i));
  return { builds, exists: jobs.at(-1) !== null, busy: busy.find(Boolean) ?? null, mainBusy: busy.at(-1) !== null };
}

const finished = (build) => !build.building && VERDICTS.has(build.result);

const listed = (items) => [...items.slice(0, SHOWN).map((i) => `  ${i}`),
  ...(items.length > SHOWN ? [`  and ${items.length - SHOWN} more`] : [])];

const counted = (n, thing) => `${n} ${thing}${n === 1 ? "" : "s"}`;

/** The open issues sonarOpenIssues() names in a build's log, behind the log's timestamps. */
export function issuesIn(log) {
  const stage = log.slice(Math.max(0, log.indexOf("{ (Sonar Analysis)")));
  return [...new Set([...stage.matchAll(/^(?:\[[^\]\n]*\] ?)* {2}([\w-]+:[\w-]+ \S+:(?:\d+|-) .+)$/gm)].map((m) => m[1].trimEnd()))];
}

/**
 * What the OpenRewrite stage of a build's log would change and whether its run ended well, or null when it did not run:
 * the build went red before it, or is older than the stage.
 */
export function openRewriteIn(log) {
  const at = log.indexOf("[Pipeline] { (OpenRewrite)");
  if (at < 0) return null;
  const next = log.indexOf("[Pipeline] { (", at + 1);
  const stage = log.slice(at, next < 0 ? undefined : next);
  if (stage.includes('Stage "OpenRewrite" skipped')) return null;
  const each = (pattern) => [...new Set([...stage.matchAll(pattern)].map((m) => m[1]))];
  return { files: each(/ make changes to (\S+):/g),
    recipes: each(/^(?:\[[^\]\n]*\] ?)*\s+org\.openrewrite\.[\w.]+\.(\w+)$/gm), finished: stage.includes("BUILD SUCCESSFUL") };
}

/** A build's log, or why it could not be read. */
async function consoleText(jenkins, build) {
  const response = await fetch(`${jenkins.base}/job/${MAIN_JOB}/${build.number}/consoleText`,
    { headers: { Authorization: jenkins.authorization }, signal: AbortSignal.timeout(30_000) });
  return response.ok ? { log: await response.text() } : { unread: `Jenkins answered ${response.status}` };
}

/** What OpenRewrite found in a green build. It is said and no more: a hit holds up no landing or release (JF-1433). */
async function openRewriteLines(jenkins, build) {
  const { log, unread } = await consoleText(jenkins, build).catch((error) => ({ unread: error.message }));
  if (unread) return [`What OpenRewrite found is not known, since the build's log could not be read: ${unread}`];
  const found = openRewriteIn(log);
  if (found?.files.length > 0) {
    return [`OpenRewrite would change ${counted(found.files.length, "file")} (${found.recipes.join(", ")}). `
      + "bin/openrewrite.sh --fix makes the changes:", ...listed(found.files)];
  }
  if (!found || found.finished) return [];
  return [`The OpenRewrite check did not run to its end, so main was not checked: see its stage in ${MAIN_JOB} #${build.number}.`];
}

/**
 * Why a build with no failed test ended red, first the kind and then its lines: the Sonar issues it left open, or the
 * pipeline's own error, or, when that only says a script failed, the compiler's errors or Gradle's reason.
 */
export function reasonIn(log) {
  const issues = issuesIn(log);
  if (issues.length > 0) return [counted(issues.length, "open Sonar issue"), ...listed(issues)];
  const matches = (pattern) => [...new Set([...log.matchAll(pattern)].map((m) => m[1].trimEnd()))];
  const error = matches(/^(?:\[[^\]\n]*\] ?)*ERROR: (.+)$/gm).findLast((e) => !/^script returned exit code/.test(e));
  if (error) return [error];
  const compile = matches(/^(?:\[[^\]\n]*\] ?)*\s*(?:\/\S*\/workspace\/[^/\s]+\/)?(\S+:\d+: error: .+)$/gm);
  if (compile.length > 0) return [counted(compile.length, "compile error"), ...listed(compile)];
  return [matches(/^(?:\[[^\]\n]*\] ?)*\* What went wrong:\n(?:\[[^\]\n]*\] ?)*(.+)$/gm)[0] ?? "its log names no error"];
}

/** What a red build failed on: its failed tests, or what its log says. */
async function whyRed(jenkins, build) {
  if (build.failedTests > 0) {
    const cases = (await testReport(jenkins, MAIN_JOB, build.number, { cases: true }))?.suites?.flatMap((s) => s.cases) ?? [];
    const failed = cases.filter((c) => c.status === "FAILED" || c.status === "REGRESSION").map((c) => `${c.className}.${c.name}`);
    return [counted(build.failedTests, "failed test"), ...listed(failed)];
  }
  const { log, unread } = await consoleText(jenkins, build);
  return unread ? [`its log could not be read: ${unread}`] : reasonIn(log);
}

async function verdict({ cwd, jenkins }, build, head) {
  let past = "";
  try {
    const n = Number(git(cwd, "rev-list", "--count", `${build.commit}..${head}`));
    if (n > 0) past = ` (main is ${counted(n, "commit")} past it)`;
  } catch {
    past = " (a commit this clone does not hold)";
  }
  const name = `Jenkins' build of main, #${build.number} of ${build.commit?.slice(0, 12)}${past},`;
  if (build.result === "SUCCESS") return [`${name} is green.`, ...await openRewriteLines(jenkins, build)];
  const [first, ...rest] = await whyRed(jenkins, build);
  return [`${name} is RED: ${first}`, ...rest];
}

/**
 * Pushes {@code sha} to a branch of its own on origin and starts its build. The same push deletes the branches of
 * earlier builds, so it is called only while none of the main job's builds runs.
 */
async function start({ cwd, jenkins }, sha) {
  const outgoing = git(cwd, "log", "-p", "-U0", "--no-ext-diff", "--no-color", "--diff-merges=first-parent",
    "--format=%x00%h%n%B", sha, "--not", "--remotes=origin");
  const found = credentialsIn(outgoing);
  if (found.length > 0) {
    throw new Refusal(["main was not pushed for a build: an unreleased commit adds what looks like a credential.",
      ...listed(found), "Read each as /secret-scan says; a real one is rotated first."].join("\n"), 1);
  }
  const branch = `${BRANCHES}${sha}`;
  const held = git(cwd, "ls-remote", "origin", `${BRANCHES}*`).split("\n").map((l) => l.split("\t")[1]).filter(Boolean);
  const refs = held.filter((ref) => ref !== branch).map((ref) => `:${ref}`);
  if (!held.includes(branch)) refs.push(`${sha}:${branch}`);
  if (refs.length > 0) git(cwd, "push", "--quiet", "origin", ...refs);
  const response = await fetch(`${jenkins.base}/job/${MAIN_JOB}/buildWithParameters?MAIN_BUILD=${sha}`,
    { method: "POST", redirect: "manual", headers: await postHeaders(jenkins), signal: AbortSignal.timeout(30_000) });
  if (response.status !== 201) throw new Refusal(`Jenkins answered ${response.status} to starting ${MAIN_JOB}`);
}

const missingJob = `Jenkins has no ${MAIN_JOB} job: node bin/candidate-job.mjs --main --apply creates it`;

/** For ./jclaw.sh land: main's last verdict, then a build of its HEAD unless one, or a release, is under way. */
async function landed(ctx) {
  const head = git(ctx.cwd, "rev-parse", "refs/heads/main");
  const { builds, exists, busy } = await jenkinsState(ctx.jenkins);
  if (!exists) throw new Refusal(missingJob);
  const last = builds.find(finished);
  const lines = last ? await verdict(ctx, last, head) : [];
  if (last?.commit === head) return { code: 0, lines };
  const why = busy ?? releaseUnderWay(ctx.cwd);
  if (why) return { code: 3, lines: [...lines, `No build of main started, since ${why}: a later landing or /release-check starts one.`] };
  try {
    await start(ctx, head);
  } catch (error) {
    if (!(error instanceof Refusal)) throw error;
    return { code: error.code, lines: [...lines, error.message] };
  }
  return { code: 0, lines: [...lines, `Started Jenkins' build of main at ${head.slice(0, 12)}: the next landing prints its result.`] };
}

/**
 * For the AFK factory before a merge of its own: whether main's last verdict is green. The factory asks again and again
 * while it is red, so this leaves out what only the build's log, some 90,000 lines, would tell.
 */
async function check(ctx) {
  const { builds, exists, busy } = await jenkinsState(ctx.jenkins);
  if (!exists) throw new Refusal(missingJob);
  const last = builds.find(finished);
  if (!last || last.result === "SUCCESS") return { code: 0, lines: [] };
  const failed = last.failedTests > 0 ? `: ${counted(last.failedTests, "failed test")}` : "";
  const lines = [`${MAIN_JOB} #${last.number}, Jenkins' build of main at ${last.commit?.slice(0, 12)}, is red${failed}.`];
  const head = git(ctx.cwd, "rev-parse", "refs/heads/main");
  // A fix that landed while Jenkins was busy has no build, and without one main would stay red here.
  if (last.commit !== head && !busy && !releaseUnderWay(ctx.cwd)) {
    try {
      await start(ctx, head);
    } catch (error) {
      if (!(error instanceof Refusal)) throw error;
      lines.push(error.message);
    }
  }
  return { code: 1, lines };
}

/** For /release-check: the verdict on main's HEAD, once its build, started here when it has none, has ended. */
async function wait(ctx) {
  const head = git(ctx.cwd, "rev-parse", "refs/heads/main");
  const until = Date.now() + WAIT_MS;
  let started = false;
  let unseen = 0;
  let failures = 0;
  while (Date.now() < until) {
    let state = null;
    try {
      state = await jenkinsState(ctx.jenkins);
      failures = 0;
    } catch (error) {
      if (++failures === 3) throw error;
    }
    if (state) {
      if (!state.exists) throw new Refusal(missingJob);
      const done = state.builds.find((b) => b.commit === head && finished(b));
      if (done) return { code: done.result === "SUCCESS" ? 0 : 1, lines: await verdict(ctx, done, head) };
      if (state.mainBusy) unseen = 0;
      else if (!started) {
        await start(ctx, head);
        started = true;
      } else if (++unseen === 3) {
        throw new Refusal(`the build of ${head.slice(0, 12)} never started, or ended without a verdict: see ${MAIN_JOB}`);
      }
    }
    await sleep(ctx.pollMs);
  }
  throw new Refusal(`no verdict on ${head.slice(0, 12)} after ${WAIT_MS / 60_000} minutes: see ${MAIN_JOB}`);
}

/**
 * {@code landed}, {@code check} and {@code wait}: 0 with what they found, 1 when the build check or wait judges is red, 2
 * when Jenkins gave no verdict, 3 when landed left HEAD unbuilt, since Jenkins or a release is busy.
 */
export async function run(args, { configPath, cwd, pollMs = POLL_MS }) {
  const command = { landed, check, wait }[args[0]];
  if (!command || args.length !== 1) return { code: 2, lines: [USAGE] };
  const jenkins = jenkinsAt(configPath);
  if (!jenkins) return { code: 2, lines: [`No build of main: no jenkins MCP server with an Authorization header in ${configPath}`] };
  try {
    return await command({ cwd, jenkins, pollMs });
  } catch (error) {
    return { code: error.code === 1 ? 1 : 2, lines: [error instanceof Refusal ? error.message : `Jenkins could not be asked: ${error.message}`] };
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const configPath = process.env.JCLAW_CLAUDE_JSON ?? join(homedir(), ".claude.json");
  const { code, lines } = await run(process.argv.slice(2), { configPath, cwd: process.cwd() });
  (code === 2 ? process.stderr : process.stdout).write(`${lines.join("\n")}\n`);
  process.exit(code);
}
