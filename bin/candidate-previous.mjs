#!/usr/bin/env node
// Whether a /release-check run is a second candidate: its version's last candidate went red, and main still holds that
// candidate's base, so the run reuses its notes and scans and tests on the Mac only what came after (JF-1584). Asked
// "mac <label>", whether that candidate's Mac run passed, which /deploy needs beside a green build.
// Contract and exit codes: bin/README.md.

import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

import { jenkinsAt, listBuilds } from "./jenkins-results.mjs";

const JOB = "JClaw-candidate";
const WINDOW = 30;
const VERSION = /^\d+\.\d+\.\d+$/;
const LABEL = /^v\d+\.\d+\.\d+-rc\.\d+$/;
const SHA = /^[0-9a-f]{40}$/;
const TICKET = /\b[A-Z][A-Z0-9]+-\d+\b/g;
const SUBJECT = /^([a-z]+)(?:\(([^)]*)\))?!?: /;
// The notes say what changed for a reader: a feature, a fix, a dependency. These types change nothing a reader sees.
const QUIET_TYPES = new Set(["refactor", "test", "style", "docs", "chore", "ci", "build"]);
const BEHAVIOUR_TYPES = new Set(["feat", "fix", "perf", "revert"]);
// Files no install runs: a feat or fix touching only these is tests or tooling, which the notes list by ticket alone.
const TOOLING = [/^test\//, /^frontend\/tests?\//, /^bin\//, /^docs\/(?!user-guide\/)/, /^\.claude\//, /^\.githooks\//,
  /^archunit_store\//, /^AGENTS\.md$/, /^CLAUDE\.md$/];

export class GitError extends Error {}

/** The version's candidate build with the highest rc, by the name each build takes from its branch, or null. */
export function lastCandidate(builds, version) {
  const named = new RegExp(`^v${version.replaceAll(".", "\\.")}-rc\\.(\\d+)$`);
  let last = null;
  for (const build of builds ?? []) {
    const rc = Number(build?.displayName?.match(named)?.[1]);
    if (rc && (!last || rc > last.rc)) last = { build, rc };
  }
  return last;
}

/**
 * Why the last candidate sends this run down the full path, or null when it is red with a commit to start from. A green
 * build is red all the same when {@code mac}, why its Mac run is not shown to have passed, is not null.
 */
export function fullPathReason(build, label, mac) {
  if (build.building) return `${label} (#${build.number}) is still building`;
  if (build.result === "SUCCESS" && !mac) return `${label} (#${build.number}) is green, so this is no second candidate`;
  if (!SHA.test(build.commit ?? "")) return `${label} (#${build.number}) records no release commit`;
  return null;
}

/**
 * Why a fix commit changes the notes, or null when the notes, which say what changed for a reader, would not list it.
 * They name the ticket of every change they list, tests and tooling included, and list each dependency bump.
 */
export function noteChange(commit, notes) {
  const named = new Set(notes.match(TICKET) ?? []);
  const unnamed = [...new Set(commit.subject.match(TICKET) ?? [])].filter((key) => !named.has(key));
  if (unnamed.length) return `names ${unnamed.join(", ")}, which the notes do not`;
  const kind = commit.subject.match(SUBJECT);
  if (!kind) return "its subject has no conventional type to judge it by";
  const [, type, scope = ""] = kind;
  const scopes = scope.split(",").map((s) => s.trim());
  if (scopes.includes("deps")) return "changes a dependency, which the notes list";
  if (scopes.includes("sonar") || QUIET_TYPES.has(type)) return null;
  if (!BEHAVIOUR_TYPES.has(type)) return `its type ${type} is not one the notes leave out`;
  const shipped = commit.paths.filter((path) => !TOOLING.some((tooling) => tooling.test(path)));
  return shipped.length ? `a ${type} that changes ${shipped[0]}${shipped.length > 1 ? ` and ${shipped.length - 1} more` : ""}` : null;
}

/**
 * Why a candidate's kept Mac log, or null for none, does not show that its Mac run passed, or null when it does: the
 * run ended with nothing failed, and with the live-browser tests on unless it had no backend test to run.
 */
export function macRunGap(log) {
  if (log === null) return "no log of its Mac run is kept";
  const at = log.search(/^ jclaw test summary$/m);
  const summary = at < 0 ? "" : log.slice(at);
  if (/^ *[a-z]+ *: FAILED/m.test(summary)) return "its Mac run failed";
  const backend = summary.match(/^ backend *: (PASSED|SKIPPED)[^]*^─+$/m)?.[1];
  if (!backend) return "its Mac run did not finish";
  if (backend === "SKIPPED" || log.includes("running the live-browser tests too.")) return null;
  return "its Mac run left the live-browser tests out";
}

const macLog = (label) => join("logs", `release-check-${label}.log`);

const macGapOf = (cwd, label) => macRunGap(readLog(join(cwd, macLog(label))));

function git(cwd, args, { status = false } = {}) {
  try {
    const out = execFileSync("git", args, { cwd, encoding: "utf8", maxBuffer: 1 << 28, stdio: ["ignore", "pipe", "pipe"] });
    return status ? 0 : out;
  } catch (error) {
    if (status && error.status === 1 && !error.stderr) return 1;
    throw new GitError((error.stderr || error.message).trim());
  }
}

/** The non-merge commits after {@code base} up to HEAD, oldest first, each with its subject and the paths it changes. */
function fixCommits(cwd, base) {
  const out = git(cwd, ["log", "--no-show-signature", "--reverse", "--no-merges", "--name-only", "--format=%x00%H%x00%s",
    `${base}..HEAD`]);
  return out.split("\0").slice(1).reduce((commits, field, i, fields) => {
    if (i % 2 === 0) {
      const [subject, ...paths] = fields[i + 1].split("\n");
      commits.push({ sha: field, subject, paths: paths.filter(Boolean) });
    }
    return commits;
  }, []);
}

function readLog(path) {
  try {
    return readFileSync(path, "utf8");
  } catch {
    return null;
  }
}

/**
 * The second-candidate record for {@code version} at {@code cwd}'s HEAD, given the candidate job's builds, or
 * {@code { full }} naming why the run takes the full path.
 */
export function secondCandidate(cwd, version, builds) {
  const last = lastCandidate(builds, version);
  if (!last) return { full: `no candidate of v${version} among the newest ${WINDOW} candidate builds` };
  const label = `v${version}-rc.${last.rc}`;
  const mac = macGapOf(cwd, label);
  const reason = fullPathReason(last.build, label, mac);
  if (reason) return { full: reason };
  const release = last.build.commit;
  if (git(cwd, ["rev-parse", "--verify", "--quiet", `${release}^{commit}`], { status: true }) !== 0) {
    return { full: `${label}'s release commit ${release.slice(0, 12)} is not in this clone` };
  }
  const [parents, subject, body] = git(cwd, ["log", "--no-show-signature", "-1", "--format=%P%x00%s%x00%B", release]).split("\0");
  const parentList = parents.split(" ").filter(Boolean);
  if (subject !== `Release v${version}` || parentList.length !== 1) {
    return { full: `${label}'s commit ${release.slice(0, 12)} is not a release commit of v${version} over one parent` };
  }
  const base = parentList[0];
  if (git(cwd, ["merge-base", "--is-ancestor", base, "HEAD"], { status: true }) !== 0) {
    return { full: `HEAD no longer holds ${label}'s base ${base.slice(0, 12)}` };
  }
  const tags = git(cwd, ["tag", "--list", "v[0-9]*", "--merged", "HEAD", "--no-merged", base]).split("\n").filter(Boolean);
  if (tags.length) return { full: `${tags.join(", ")} came after ${label}'s base ${base.slice(0, 12)}` };
  const notes = body.split("\n").filter((line) => !line.startsWith("Co-Authored-By: ")).join("\n");
  const fixes = fixCommits(cwd, base).map((commit) => ({ ...commit, change: noteChange(commit, notes) }));
  return { label, number: last.build.number, result: last.build.result, release, base, fixes, mac };
}

/** The record's lines: what the run starts from, whether the notes stand, and whether the Mac run narrows. */
export function recordLines(record) {
  const lines = [`previous ${record.label} #${record.number} ${record.result}`, `release ${record.release}`,
    `base ${record.base}`, `fixes ${record.fixes.length}`,
    record.fixes.some((fix) => fix.change) ? "notes rewrite" : "notes reuse",
    record.mac ? `mac full: ${record.mac}` : "mac narrow"];
  for (const fix of record.fixes) {
    lines.push(`- ${fix.sha.slice(0, 12)} ${fix.change ? `changes the notes: ${fix.change}` : "leaves the notes"}: ${fix.subject}`);
  }
  return lines;
}

/** 0 when the candidate's kept log shows its Mac run passed, 1 with what it shows instead, 2 for no label. */
function macVerdict(args, cwd) {
  const [label] = args;
  if (args.length !== 1 || !LABEL.test(label)) return { code: 2, err: "give the candidate's label, such as v1.1.20-rc.4" };
  const gap = macGapOf(cwd, label);
  return { code: gap ? 1 : 0, out: `${macLog(label)}: ${gap ?? "its Mac run passed"}` };
}

/** 0 with the record, 1 with why the run takes the full path, 2 when Jenkins or git could not be asked. */
export async function run(args, { configPath, cwd }) {
  if (args[0] === "mac") return macVerdict(args.slice(1), cwd);
  const [version] = args;
  if (args.length !== 1 || !VERSION.test(version)) return { code: 2, err: "give the release's version, such as 1.1.20" };
  const jenkins = jenkinsAt(configPath);
  if (!jenkins) return { code: 2, err: `no jenkins MCP server with an Authorization header in ${configPath}` };
  let builds;
  try {
    builds = await listBuilds(jenkins, JOB, WINDOW);
  } catch (error) {
    return { code: 2, err: `Jenkins could not be asked: ${error.message}` };
  }
  try {
    const record = secondCandidate(cwd, version, builds);
    if (record.full) return { code: 1, out: `full: ${record.full}` };
    return { code: 0, out: recordLines(record).join("\n") };
  } catch (error) {
    if (!(error instanceof GitError)) throw error;
    return { code: 2, err: `candidate-previous: ${error.message}` };
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const configPath = process.env.JCLAW_CLAUDE_JSON ?? join(homedir(), ".claude.json");
  const { code, out, err } = await run(process.argv.slice(2), { configPath, cwd: process.cwd() });
  if (out) process.stdout.write(`${out}\n`);
  if (err) process.stderr.write(`${err}\n`);
  process.exit(code);
}
