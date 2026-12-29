#!/usr/bin/env node
// How each backend test class's time in a release's candidate build compares with earlier releases' candidates, for
// /deploy's report, and the slowest classes, for /test-profile (JF-968). Contract and exit codes: bin/README.md.

import { readdirSync, readFileSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { testedCommit, vouchingBuild } from "./candidate-vouch.mjs";
import { isBackendClass, jenkinsAt, listBuilds, testReport } from "./jenkins-results.mjs";

const JOB = "JClaw-candidate";
// What Jenkins kept when THRESHOLDS were measured. It keeps 60 since JF-966, and the suite grows with every release, so
// an oldest median from three times as far back would flag a creep at each one.
const LISTED_BUILDS = 20;
const SHA = /^[0-9a-f]{40}$/;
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
 * it with: the five newest, which show a sudden jump, and the three oldest of {@code builds}, which show a slowdown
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
  return new Map((report?.suites ?? []).filter((s) => isBackendClass(s.name)).map((s) => [s.name, s.duration]));
}

/** Each backend class's tests in a report, by name: how often one ran, as a parameterized one does, and its seconds in all. */
export function classTests(report) {
  const classes = new Map();
  for (const { name, cases } of (report?.suites ?? []).filter((s) => isBackendClass(s.name) && s.cases)) {
    const tests = new Map();
    for (const c of cases) {
      const { runs, seconds } = tests.get(c.name) ?? { runs: 0, seconds: 0 };
      tests.set(c.name, { runs: runs + 1, seconds: seconds + (c.duration ?? 0) });
    }
    classes.set(name, tests);
  }
  return classes;
}

/** How many of {@code now}'s test runs {@code before} did not have, and their seconds. None when either report names no tests. */
function gained(now, before) {
  let tests = 0;
  let seconds = 0;
  for (const [name, test] of (now && before) ? now : []) {
    const extra = test.runs - (before.get(name)?.runs ?? 0);
    if (extra <= 0) continue;
    tests += extra;
    seconds += (test.seconds * extra) / test.runs;
  }
  return { tests, seconds };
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
 * alone with the group's {@code allowance} added to the seconds a class must rise by. {@code tests} holds the
 * {@link classTests} of both sides: a class past the thresholds only by the time of tests the baselines lacked is in
 * {@code grew}, not slower (JF-1688). Its setup counts as its old tests' time.
 */
export function compare(target, baselines, thresholds = THRESHOLDS, groups = [], tests = { target: new Map(), baselines: [] }) {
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
  const grew = [];
  const added = [];
  const judge = ({ name, members, now, before, allowance = 0 }) => {
    const isSlower = (seconds) => seconds >= thresholds.ratio * before && seconds - before >= thresholds.seconds + allowance;
    if (!isSlower(now)) return;
    const gains = baselines.map((times, i) => (members ?? [name]).filter((m) => times.has(m))
      .map((m) => gained(tests.target.get(m), tests.baselines[i]?.get(m))))
      .filter((g) => g.length > 0);
    const typical = (field) => median(gains.map((g) => g.reduce((total, one) => total + one[field], 0)));
    const fresh = { tests: Math.round(typical("tests")), seconds: typical("seconds") };
    const found = { name, ...(members ? { members } : {}), before, now, ...(fresh.tests > 0 ? { fresh } : {}) };
    (isSlower(now - fresh.seconds) ? slower : grew).push(found);
  };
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
    judge({ name, members, now, before });
  }
  for (const { name, now, allowance, earlier } of alone) {
    if (earlier.length === 0) continue;
    judge({ name, now, before: median(earlier), allowance });
  }
  for (const list of [slower, grew]) list.sort((a, b) => (b.now - b.before) - (a.now - a.before) || a.name.localeCompare(b.name));
  added.sort((a, b) => b.now - a.now || a.name.localeCompare(b.name));
  return { slower, grew, added, both, together };
}

const s = (seconds) => `${seconds.toFixed(1)} s`;
const named = (b) => `#${b.number}${b.displayName ? ` (${b.displayName})` : ""}`;
const growth = ({ now, before }) => (before > 0 ? (now - before) / before : 0);
const signed = (share) => `${share >= 0 ? "+" : ""}${(100 * share).toFixed(1)}%`;
const label = (c) => (c.members ? `The ${c.members.length} classes sharing ${c.name}, together` : c.name);

/**
 * What a comparison flags: the classes slower than the recent median, those slower than the oldest median that the
 * recent one no longer shows, the new classes already slow, the classes whose new tests alone take as long as such a
 * class, and growth of the classes both sides ran past {@code totalShare} of the oldest median.
 */
export function flagged(recent, oldest, thresholds = THRESHOLDS) {
  const jumped = new Set(recent.slower.map((c) => c.name));
  const lasting = oldest ? oldest.slower.filter((c) => !jumped.has(c.name)) : [];
  const crept = oldest !== null && growth(oldest.both) >= thresholds.totalShare;
  const heavier = (recent.grew ?? []).filter((c) => c.fresh.seconds >= thresholds.newSeconds);
  return { jumped: recent.slower, lasting, added: recent.added, heavier, crept };
}

/** The report's lines. {@code oldest} is null when the oldest builds are the recent ones. */
export function reportLines(target, recent, oldest, thresholds = THRESHOLDS) {
  if (recent.builds.length === 0) {
    return [`Test class times: no green candidate of an earlier version to compare candidate ${named(target)} with, so nothing is flagged.`];
  }
  const flags = flagged(recent.result, oldest?.result ?? null, thresholds);
  const rule = `${thresholds.ratio}x and ${thresholds.seconds} s or more`;
  const lines = [`Test class times: candidate ${named(target)} against the median of ${recent.builds.map(named).join(", ")}${oldest ? `, and of the oldest candidates among the last ${LISTED_BUILDS} builds, ${oldest.builds.map(named).join(", ")}` : ""}.`];
  const list = (title, classes) => {
    lines.push(`${title}: ${classes.length}`);
    for (const c of classes) {
      const fresh = c.fresh ? `, with ${c.fresh.tests} new ${c.fresh.tests === 1 ? "test" : "tests"} taking ${s(c.fresh.seconds)}` : "";
      lines.push(`  ${label(c)}: ${s(c.before)} -> ${s(c.now)} (${(c.now / c.before).toFixed(1)}x)${fresh}`);
    }
  };
  const grew = recent.result.grew ?? [];
  if (flags.jumped.length) list(`Slower than the recent median by ${rule}`, flags.jumped);
  if (flags.lasting.length) list(`Slower than the oldest median by ${rule}, still unfixed`, flags.lasting);
  if (flags.added.length) {
    lines.push(`New classes taking ${thresholds.newSeconds} s or more: ${flags.added.length}`);
    for (const c of flags.added) lines.push(`  ${label(c)}: ${s(c.now)}`);
  }
  if (!flags.jumped.length && !flags.lasting.length && !flags.added.length) {
    lines.push(`No class is slower by ${rule}, and no new class takes ${thresholds.newSeconds} s or more.`);
  }
  if (grew.length) list("Longer than the recent median through new tests alone, so not slower", grew);
  const total = (label, { both }) => `${label}: the ${both.classes} classes both ran took ${s(both.now)} against ${s(both.before)} (${signed(growth(both))})`;
  const shared = (title, { together = [] }) => together.map((g) => `${title}: the ${g.members.length} classes sharing ${g.name}, which each test JVM builds once for whichever runs first, took ${s(g.now)} together against ${s(g.before)} (${signed(growth(g))}).`);
  lines.push(`${total("Against the recent median", recent.result)}.`, ...shared("Against the recent median", recent.result));
  if (oldest) {
    lines.push(`${total("Against the oldest median", oldest.result)}${flags.crept ? `, past the ${Math.round(100 * thresholds.totalShare)}% that flags a creep across the suite` : ""}.`);
    lines.push(...shared("Against the oldest median", oldest.result));
  }
  const names = [...new Set([...flags.jumped, ...flags.lasting, ...flags.added, ...flags.heavier].flatMap((c) => c.members ?? [c.name]))];
  if (names.length) lines.push(`To see where their time goes: /test-profile ${names.join(",")}`);
  else if (flags.crept) lines.push("To see where the suite's time goes: /test-profile");
  return lines;
}

export function anyFlag(recent, oldest, thresholds = THRESHOLDS) {
  if (recent.builds.length === 0) return false;
  const f = flagged(recent.result, oldest?.result ?? null, thresholds);
  return [f.jumped, f.lasting, f.added, f.heavier].some((classes) => classes.length > 0) || f.crept;
}

export function slowest(times, count) {
  return [...times].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0])).slice(0, count).map(([name]) => name);
}

/** The builds whose test report Jenkins still holds, with their classes' times and tests: retention may have deleted some. */
async function withReports(jenkins, builds) {
  const kept = [];
  for (const build of builds) {
    const report = await testReport(jenkins, JOB, build.number, { cases: true });
    const times = classTimes(report);
    if (times.size > 0) kept.push({ build, times, tests: classTests(report) });
  }
  return kept;
}

/** 0 and the report with nothing flagged, 1 with something flagged, 2 when nothing could be compared. */
export async function run(args, configPath, testDir = TEST_DIR) {
  const compareMode = args[0] === "compare" && args.length === 2 && SHA.test(args[1]);
  const count = args.length === 2 ? Number(args[1]) : DEFAULT_SLOWEST;
  const slowestMode = args[0] === "slowest" && args.length <= 2 && Number.isInteger(count) && count > 0;
  if (!compareMode && !slowestMode) return { code: 2, lines: ["give compare <full sha>, or slowest [count]"] };
  const jenkins = jenkinsAt(configPath);
  if (!jenkins) return { code: 2, lines: ["no jenkins MCP server with an Authorization header in " + configPath] };
  try {
    const builds = await listBuilds(jenkins, JOB, LISTED_BUILDS);
    if (slowestMode) {
      const latest = builds.find((b) => b.result === "SUCCESS" && b.building === false && testedCommit(b, JOB));
      if (!latest) return { code: 2, lines: [`no green ${JOB} build to read class times from`] };
      const times = classTimes(await testReport(jenkins, JOB, latest.number));
      if (times.size === 0) return { code: 2, lines: [`candidate ${named(latest)} has no test report`] };
      return { code: 0, lines: [slowest(times, count).join(",")] };
    }
    const picked = comparisonBuilds(builds, args[1]);
    if (!picked) return { code: 2, lines: [`no green ${JOB} build tested ${args[1]}`] };
    const report = await testReport(jenkins, JOB, picked.target.number, { cases: true });
    const target = classTimes(report);
    if (target.size === 0) return { code: 2, lines: [`candidate ${named(picked.target)} has no test report`] };
    const groups = fixtureGroups(testDir);
    const tests = classTests(report);
    const against = (kept) => ({ builds: kept.map((k) => k.build),
      result: compare(target, kept.map((k) => k.times), THRESHOLDS, groups, { target: tests, baselines: kept.map((k) => k.tests) }) });
    const recentKept = await withReports(jenkins, picked.recent);
    const recent = against(recentKept);
    // With three earlier candidates or fewer, the oldest are the recent ones, and a second comparison says nothing new.
    const oldestKept = picked.recent.length <= OLDEST_BUILDS ? [] : await withReports(jenkins, picked.oldest);
    const oldest = oldestKept.length ? against(oldestKept) : null;
    return { code: anyFlag(recent, oldest) ? 1 : 0, lines: reportLines(picked.target, recent, oldest) };
  } catch (error) {
    return { code: 2, lines: [`Jenkins could not be asked: ${error.message}`] };
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const configPath = process.env.JCLAW_CLAUDE_JSON ?? join(homedir(), ".claude.json");
  const { code, lines } = await run(process.argv.slice(2), configPath);
  (code === 2 ? process.stderr : process.stdout).write(`${lines.join("\n")}\n`);
  // Not process.exit, which drops whatever a pipe has not taken yet (JF-1653).
  process.exitCode = code;
}
