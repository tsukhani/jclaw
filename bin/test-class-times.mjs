#!/usr/bin/env node
// How each backend test class's time in a release's candidate build compares with earlier releases' candidates, for
// /deploy's report, and the slowest classes, for /test-profile (JF-968). Contract and exit codes: bin/README.md.

import { readdirSync, readFileSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { jenkinsFrom, testedCommit, vouchingBuild } from "./candidate-vouch.mjs";

const JOB = "JClaw-candidate";
const TIMEOUT_MS = 30_000;
const LISTED_BUILDS = 100;
const SHA = /^[0-9a-f]{40}$/;
// Test sources are the default package, so a backend class's suite is a bare name; the frontend's are file names.
const CLASS = /^[A-Za-z_$][\w$]*$/;
const RECENT_BUILDS = 5;
const OLDEST_BUILDS = 3;
const DEFAULT_SLOWEST = 9;
const TEST_DIR = join(dirname(fileURLToPath(import.meta.url)), "..", "test");

/**
 * A class is slower when its time is at least {@code ratio} times its baseline and {@code seconds} above it. On the
 * shared Jenkins host, the candidates of v1.1.3 to v1.1.5 against the five before each flagged 4 to 7 classes at 1.5
 * times and 2 s through noise alone, and 0 to 2 at 1.5 times and 5 s (2026-12-09). The classes both sides ran grew
 * 3.7% to 10.5% over the oldest candidates then listed, so {@code totalShare} flags growth beyond that.
 */
export const THRESHOLDS = { ratio: 1.5, seconds: 5, newSeconds: 15, totalShare: 0.15 };

/**
 * Fixtures each test JVM builds once, for whichever of the classes reading them it runs first, so their cost moves
 * between those classes from build to build and no one class's median holds it. {@code owner}'s static initializer
 * builds {@code field}, so the owner pays too. ArchUnit's import of app/ cost 3 to 5 s a JVM on v1.1.8's candidates,
 * and flagged whichever reader carried it at 16 times its median (JF-1000). Each reader is still judged alone with
 * {@code allowance} seconds added to the floor, since the group's sum hides one class's own slowdown: the import
 * raised one class at most 5.27 s over its lowest time on the six green candidates Jenkins kept, #68 to #87.
 */
export const SHARED_FIXTURES = [{ owner: "ArchitectureTest", field: "APP_CLASSES", allowance: 6 }];

const withoutComments = (source) => source.replace(/\/\*[\s\S]*?\*\//g, "").replace(/\/\/.*$/gm, "");

/** Each shared fixture's group: the test classes in {@code testDir} that build or read it, by name. */
export function fixtureGroups(testDir, fixtures = SHARED_FIXTURES) {
  let sources;
  try {
    sources = readdirSync(testDir).filter((file) => file.endsWith(".java"))
      .map((file) => [file.slice(0, -".java".length), withoutComments(readFileSync(join(testDir, file), "utf8"))]);
  } catch {
    return [];
  }
  return fixtures.map(({ owner, field, allowance }) => {
    const read = new RegExp(`\\b${owner}\\.${field}\\b`);
    const built = new RegExp(`\\b${field}\\b`);
    const members = sources.filter(([name, source]) => (name === owner ? built : read).test(source)).map(([name]) => name).sort();
    return { name: `${owner}.${field}`, members, allowance };
  }).filter((group) => group.members.length > 0);
}

/** The version an rc label names, such as v1.1.5 for v1.1.5-rc.3, or null. */
export function versionOf(label) {
  return (label ?? "").match(/^(v\d+\.\d+\.\d+)-rc\.\d+$/)?.[1] ?? null;
}

/**
 * The green candidate build that tested {@code sha}, and two sets of green candidates of earlier versions to compare
 * it with: the five newest, which show a sudden jump, and the three oldest Jenkins still lists, which show a slowdown
 * the recent median has absorbed and a slow creep. A candidate of the same version tested an rc of this release, not
 * an earlier one. Builds come newest first, as Jenkins lists them. Null when no green candidate tested the commit.
 */
export function comparisonBuilds(builds, sha) {
  const target = vouchingBuild(builds, sha);
  if (!target) return null;
  const version = versionOf(target.displayName);
  const earlier = builds.slice(builds.indexOf(target) + 1)
    .filter((b) => b.result === "SUCCESS" && b.building === false && testedCommit(b, JOB)
      && (version === null || versionOf(b.displayName) !== version));
  return { target, recent: earlier.slice(0, RECENT_BUILDS), oldest: earlier.slice(-OLDEST_BUILDS) };
}

/** The backend classes of a test report, by name, in seconds. */
export function classTimes(report) {
  return new Map((report?.suites ?? []).filter((s) => CLASS.test(s.name ?? "")).map((s) => [s.name, s.duration]));
}

function median(values) {
  const sorted = [...values].sort((a, b) => a - b);
  const middle = sorted.length >> 1;
  return sorted.length % 2 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2;
}

/**
 * Each class of {@code target} against its median over the {@code baselines} it appears in: the slower ones, the new
 * ones already slow, and the total of the classes both sides ran. The classes of each of {@code groups} that
 * {@code target} ran are judged as one, by the sum of their times, and listed in {@code together} as well, and each
 * alone with the group's {@code allowance} added to the seconds a class must rise by.
 */
export function compare(target, baselines, thresholds = THRESHOLDS, groups = []) {
  const grouped = new Set(groups.flatMap((g) => g.members));
  const subjects = [];
  for (const [name, now] of target) {
    if (!grouped.has(name)) subjects.push({ name, now, earlier: baselines.map((times) => times.get(name)).filter((t) => t !== undefined) });
  }
  const alone = [];
  for (const { name, members, allowance } of groups) {
    const ran = members.filter((m) => target.has(m));
    if (ran.length === 0) continue;
    for (const m of ran) alone.push({ name: m, now: target.get(m), allowance, earlier: baselines.map((times) => times.get(m)).filter((t) => t !== undefined) });
    const sum = (times) => members.reduce((total, m) => total + (times.get(m) ?? 0), 0);
    subjects.push({ name, members: ran, now: sum(target), earlier: baselines.filter((times) => members.some((m) => times.has(m))).map(sum) });
  }
  const slower = [];
  const added = [];
  const together = [];
  const both = { classes: 0, now: 0, before: 0 };
  for (const { name, members, now, earlier } of subjects) {
    const group = members ? { members } : {};
    if (earlier.length === 0) {
      if (now >= thresholds.newSeconds) added.push({ name, ...group, now });
      continue;
    }
    const before = median(earlier);
    both.classes += members?.length ?? 1;
    both.now += now;
    both.before += before;
    if (members) together.push({ name, members, before, now });
    if (now >= thresholds.ratio * before && now - before >= thresholds.seconds) slower.push({ name, ...group, before, now });
  }
  for (const { name, now, allowance, earlier } of alone) {
    if (earlier.length === 0) continue;
    const before = median(earlier);
    if (now >= thresholds.ratio * before && now - before >= thresholds.seconds + allowance) slower.push({ name, before, now });
  }
  slower.sort((a, b) => (b.now - b.before) - (a.now - a.before) || a.name.localeCompare(b.name));
  added.sort((a, b) => b.now - a.now || a.name.localeCompare(b.name));
  return { slower, added, both, together };
}

const s = (seconds) => `${seconds.toFixed(1)} s`;
const named = (b) => `#${b.number}${b.displayName ? ` (${b.displayName})` : ""}`;
const growth = ({ now, before }) => (before > 0 ? (now - before) / before : 0);
const signed = (share) => `${share >= 0 ? "+" : ""}${(100 * share).toFixed(1)}%`;
const label = (c) => (c.members ? `The ${c.members.length} classes sharing ${c.name}, together` : c.name);

/**
 * What a comparison flags: the classes slower than the recent median, those slower than the oldest median that the
 * recent one no longer shows, the new classes already slow, and growth of the classes both sides ran past
 * {@code totalShare} of the oldest median.
 */
export function flagged(recent, oldest, thresholds = THRESHOLDS) {
  const jumped = new Set(recent.slower.map((c) => c.name));
  const lasting = oldest ? oldest.slower.filter((c) => !jumped.has(c.name)) : [];
  const crept = oldest !== null && growth(oldest.both) >= thresholds.totalShare;
  return { jumped: recent.slower, lasting, added: recent.added, crept };
}

/** The report's lines. {@code oldest} is null when the oldest builds are the recent ones. */
export function reportLines(target, recent, oldest, thresholds = THRESHOLDS) {
  if (recent.builds.length === 0) {
    return [`Test class times: no green candidate of an earlier version to compare candidate ${named(target)} with, so nothing is flagged.`];
  }
  const flags = flagged(recent.result, oldest?.result ?? null, thresholds);
  const rule = `${thresholds.ratio}x and ${thresholds.seconds} s or more`;
  const lines = [`Test class times: candidate ${named(target)} against the median of ${recent.builds.map(named).join(", ")}${oldest ? `, and of the oldest candidates Jenkins still lists, ${oldest.builds.map(named).join(", ")}` : ""}.`];
  const list = (title, classes) => {
    lines.push(`${title}: ${classes.length}`);
    for (const c of classes) lines.push(`  ${label(c)}: ${s(c.before)} -> ${s(c.now)} (${(c.now / c.before).toFixed(1)}x)`);
  };
  if (flags.jumped.length) list(`Slower than the recent median by ${rule}`, flags.jumped);
  if (flags.lasting.length) list(`Slower than the oldest median by ${rule}, still unfixed`, flags.lasting);
  if (flags.added.length) {
    lines.push(`New classes taking ${thresholds.newSeconds} s or more: ${flags.added.length}`);
    for (const c of flags.added) lines.push(`  ${label(c)}: ${s(c.now)}`);
  }
  if (!flags.jumped.length && !flags.lasting.length && !flags.added.length) {
    lines.push(`No class is slower by ${rule}, and no new class takes ${thresholds.newSeconds} s or more.`);
  }
  const total = (label, { both }) => `${label}: the ${both.classes} classes both ran took ${s(both.now)} against ${s(both.before)} (${signed(growth(both))})`;
  const shared = (title, { together = [] }) => together.map((g) => `${title}: the ${g.members.length} classes sharing ${g.name}, which each test JVM builds once for whichever runs first, took ${s(g.now)} together against ${s(g.before)} (${signed(growth(g))}).`);
  lines.push(`${total("Against the recent median", recent.result)}.`, ...shared("Against the recent median", recent.result));
  if (oldest) {
    lines.push(`${total("Against the oldest median", oldest.result)}${flags.crept ? `, past the ${Math.round(100 * thresholds.totalShare)}% that flags a creep across the suite` : ""}.`);
    lines.push(...shared("Against the oldest median", oldest.result));
  }
  const names = [...new Set([...flags.jumped, ...flags.lasting, ...flags.added].flatMap((c) => c.members ?? [c.name]))];
  if (names.length) lines.push(`To see where their time goes: /test-profile ${names.join(",")}`);
  else if (flags.crept) lines.push("To see where the suite's time goes: /test-profile");
  return lines;
}

export function anyFlag(recent, oldest, thresholds = THRESHOLDS) {
  if (recent.builds.length === 0) return false;
  const f = flagged(recent.result, oldest?.result ?? null, thresholds);
  return f.jumped.length > 0 || f.lasting.length > 0 || f.added.length > 0 || f.crept;
}

export function slowest(times, count) {
  return [...times].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0])).slice(0, count).map(([name]) => name);
}

async function jenkinsJson(jenkins, path) {
  const response = await fetch(`${jenkins.base}${path}`, {
    headers: { Authorization: jenkins.authorization },
    signal: AbortSignal.timeout(TIMEOUT_MS),
  });
  if (response.status === 404) return null;
  if (!response.ok) throw new Error(`Jenkins answered ${response.status} for ${path.split("?")[0]}`);
  return response.json();
}

const listPath = `/job/${JOB}/api/json?tree=builds[number,result,building,displayName,description]{0,${LISTED_BUILDS}}`;
const reportPath = (number) => `/job/${JOB}/${number}/testReport/api/json?tree=suites[name,duration]`;

/** The builds whose test report Jenkins still holds, with their class times: retention may have deleted some. */
async function withReports(jenkins, builds) {
  const kept = [];
  for (const build of builds) {
    const times = classTimes(await jenkinsJson(jenkins, reportPath(build.number)));
    if (times.size > 0) kept.push({ build, times });
  }
  return kept;
}

/** 0 and the report with nothing flagged, 1 with something flagged, 2 when nothing could be compared. */
export async function run(args, configPath, testDir = TEST_DIR) {
  const compareMode = args[0] === "compare" && args.length === 2 && SHA.test(args[1]);
  const count = args.length === 2 ? Number(args[1]) : DEFAULT_SLOWEST;
  const slowestMode = args[0] === "slowest" && args.length <= 2 && Number.isInteger(count) && count > 0;
  if (!compareMode && !slowestMode) return { code: 2, lines: ["give compare <full sha>, or slowest [count]"] };
  let jenkins;
  try {
    jenkins = jenkinsFrom(JSON.parse(readFileSync(configPath, "utf8")));
  } catch {
    jenkins = null;
  }
  if (!jenkins) return { code: 2, lines: ["no jenkins MCP server with an Authorization header in " + configPath] };
  try {
    const builds = (await jenkinsJson(jenkins, listPath))?.builds ?? [];
    if (slowestMode) {
      const latest = builds.find((b) => b.result === "SUCCESS" && b.building === false && testedCommit(b, JOB));
      if (!latest) return { code: 2, lines: [`no green ${JOB} build to read class times from`] };
      const times = classTimes(await jenkinsJson(jenkins, reportPath(latest.number)));
      if (times.size === 0) return { code: 2, lines: [`candidate ${named(latest)} has no test report`] };
      return { code: 0, lines: [slowest(times, count).join(",")] };
    }
    const picked = comparisonBuilds(builds, args[1]);
    if (!picked) return { code: 2, lines: [`no green ${JOB} build tested ${args[1]}`] };
    const target = classTimes(await jenkinsJson(jenkins, reportPath(picked.target.number)));
    if (target.size === 0) return { code: 2, lines: [`candidate ${named(picked.target)} has no test report`] };
    const groups = fixtureGroups(testDir);
    const recentKept = await withReports(jenkins, picked.recent);
    const recent = { builds: recentKept.map((k) => k.build), result: compare(target, recentKept.map((k) => k.times), THRESHOLDS, groups) };
    // With three earlier candidates or fewer, the oldest are the recent ones, and a second comparison says nothing new.
    const oldestKept = picked.recent.length <= OLDEST_BUILDS ? [] : await withReports(jenkins, picked.oldest);
    const oldest = oldestKept.length ? { builds: oldestKept.map((k) => k.build), result: compare(target, oldestKept.map((k) => k.times), THRESHOLDS, groups) } : null;
    return { code: anyFlag(recent, oldest) ? 1 : 0, lines: reportLines(picked.target, recent, oldest) };
  } catch (error) {
    return { code: 2, lines: [`Jenkins could not be asked: ${error.message}`] };
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const configPath = process.env.JCLAW_CLAUDE_JSON ?? join(homedir(), ".claude.json");
  const { code, lines } = await run(process.argv.slice(2), configPath);
  (code === 2 ? process.stderr : process.stdout).write(`${lines.join("\n")}\n`);
  process.exit(code);
}
