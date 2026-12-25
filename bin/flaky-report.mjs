#!/usr/bin/env node
// The tests that failed in one JClaw-candidate build and passed in another, so a recurring flake gets a ticket instead
// of a rerun (JF-966). A report: it changes nothing and gates nothing. Contract and exit codes: bin/README.md.

import { spawnSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

import { isBackendClass, jenkinsAt, listBuilds, testReport } from "./jenkins-results.mjs";
import { changedFiles, isRuleCheck, loadGraph, namesFile, outerClass, select, versionOnly } from "./select-tests.mjs";
import { fixtureGroups } from "./test-class-times.mjs";

const ROOT = resolve(fileURLToPath(import.meta.url), "..", "..");
const JOB = "JClaw-candidate";
export const DEFAULT_BUILDS = 50;
const MESSAGE_LIMIT = 300;
// Jira refuses a longer summary.
const SUMMARY_LIMIT = 255;
const SUMMARY_BUILDS = 4;
const OUTCOMES = { FAILED: "failed", REGRESSION: "failed", PASSED: "passed", FIXED: "passed" };

/** {@code make} by its one argument, run once for each: several tests that failed together ask the same of a build and a range. */
function remembered(make) {
  const made = new Map();
  return (key) => {
    if (!made.has(key)) made.set(key, make(key));
    return made.get(key);
  };
}

const clip = (text, limit) => (text.length > limit ? `${text.slice(0, limit - 1)}…` : text);

function firstLine(text) {
  return clip((text ?? "").split("\n").map((l) => l.trim()).find(Boolean) ?? "", MESSAGE_LIMIT);
}

/**
 * A report's cases by class, then by name, each {outcome, message}. Names repeat where a parameterized test's runs
 * print alike, and a name fails when any of its runs did.
 */
export function outcomesByClass(report) {
  const classes = new Map();
  for (const { className, name, status, errorDetails, errorStackTrace } of (report?.suites ?? []).flatMap((s) => s.cases ?? [])) {
    if (!classes.has(className)) classes.set(className, new Map());
    const cases = classes.get(className);
    const outcome = OUTCOMES[status] ?? "skipped";
    if (cases.has(name) && outcome !== "failed") continue;
    cases.set(name, { outcome, message: outcome === "failed" ? firstLine(errorDetails) || firstLine(errorStackTrace) : null });
  }
  return classes;
}

/**
 * What a build made of a test: "passed", "failed", or null when it did not run it. A class that fails before its tests
 * start reports one case in their place, which a green run of the class does not hold, so that run counts as a pass.
 */
export function outcomeOf(classes, { className, name }) {
  const cases = classes?.get(className);
  if (!cases) return null;
  if (cases.has(name)) {
    const { outcome } = cases.get(name);
    return outcome === "skipped" ? null : outcome;
  }
  const all = [...cases.values()].map((c) => c.outcome);
  return all.includes("passed") && !all.includes("failed") ? "passed" : null;
}

/**
 * Every failure in {@code builds} (finished ones, newest first), oldest first, each with its verdict:
 * - "certain": another build of the same git tree passed the test.
 * - "suspected": the next build that ran it passed it, and nothing changed between them reaches it.
 * - "changed": the same, but {@code cause} reaches it, so the change may have fixed it.
 * - "repeated": the next build that ran it failed it too.
 * - "unjudged": {@code cause} says why there is nothing to judge it by.
 *
 * {@code outcomes(build)} gives a build's {@link outcomesByClass}, {@code treeOf(sha)} a commit's tree or null when the
 * clone lacks it, and {@code causeBetween(test, from, to)} how many {files} changed between two commits and the
 * {cause} among them that reaches the test, null when none does, or why that is {unjudged}.
 */
async function judge(builds, { outcomes, treeOf, causeBetween }) {
  // Without the clone's tree, a build still matches another of the very same commit.
  const codeOf = new Map(builds.map((b) => [b, b.commit && (treeOf(b.commit) ?? b.commit)]));
  const failures = [];
  for (const [i, build] of [...builds.entries()].reverse()) {
    if (!build.failedTests) continue;
    const classes = await outcomes(build);
    const sameTree = builds.filter((b) => codeOf.get(b) && codeOf.get(b) === codeOf.get(build));
    for (const [className, cases] of classes) {
      for (const [name, { outcome, message }] of cases) {
        if (outcome !== "failed") continue;
        const test = { className, name };
        failures.push({ test, build, message, ...await verdictOf(test, build, sameTree, builds.slice(0, i).reverse(), { outcomes, causeBetween }) });
      }
    }
  }
  return failures;
}

async function verdictOf(test, build, sameTree, later, { outcomes, causeBetween }) {
  const passedIn = [];
  for (const other of sameTree) {
    if (outcomeOf(await outcomes(other), test) === "passed") passedIn.push(other);
  }
  if (passedIn.length > 0) return { verdict: "certain", passedIn: passedIn.reverse() };
  for (const next of later) {
    const outcome = outcomeOf(await outcomes(next), test);
    if (outcome === "failed") return { verdict: "repeated" };
    if (outcome !== "passed") continue;
    if (!build.commit || !next.commit) return { verdict: "unjudged", cause: `passed in ${named(next)}, but Jenkins recorded no commit for ${named(build.commit ? next : build)}` };
    const { cause, unjudged, files } = causeBetween(test, build.commit, next.commit);
    if (unjudged) return { verdict: "unjudged", cause: `passed in ${named(next)}, but ${unjudged}` };
    return { verdict: cause ? "changed" : "suspected", passedIn: [next], cause, files };
  }
  return { verdict: "unjudged", cause: "no later build has run it" };
}

// The sources, and the stores ArchUnit's frozen rules compare them with.
const RULE_INPUT = /^(?:(?:app|test)\/.+\.java$|archunit_store\/)/;
const REASONS = { changed: "its class changed", "depends on a changed class": "it depends on a class that changed" };

/**
 * The folder holding {@code path} that the test class {@code cls} names, so may read whole, or undefined. Outside the
 * rule checks a folder's bare name is mostly one in an agent's workspace, so there only a path to it counts.
 */
function namedFolder(cls, source, path) {
  const folders = path.split("/").slice(0, -1).map((_, i, parts) => parts.slice(0, i + 1).join("/"));
  return folders.find((f) => source.includes(isRuleCheck(cls) ? `"${f}"` : `Path.of("${f}")`));
}

/**
 * What of {@code changes} reaches the backend test class {@code cls}, or null, by the {@code selection} select-tests.mjs
 * made for them and the test's {@code source}. {@code treeReaders} are the classes that import all of app/, which no
 * class graph shows.
 */
export function backendCause(cls, changes, { mode, fullBecause, reasons }, { treeReaders, source }) {
  if (mode === "all") return `${fullBecause[0]} changed, which can reach any test`;
  const reason = reasons[cls];
  if (reason && reason !== "rule check") return REASONS[reason] ?? `it ${reason}, which changed`;
  const read = isRuleCheck(cls) || treeReaders.has(cls) ? changes.find(({ path }) => RULE_INPUT.test(path)) : undefined;
  if (read) return `it reads the whole source tree, and ${read.path} changed`;
  for (const { path } of changes) {
    const folder = namedFolder(cls, source, path);
    if (folder) return `it names the folder ${folder}, and ${path} changed`;
  }
  return null;
}

// Vitest runs each file with modules of its own, so a change to one spec reaches no other.
const SPEC = /^frontend\/(?:test\/.*\.(?:test|spec)\.ts$|tests\/)/;
// The SPA bundles the user guide.
const SPA_INPUT = /^(?:frontend|docs\/user-guide)\//;

/**
 * What of {@code changes} reaches a vitest file, or null. Nuxt's auto-imports leave no import to follow, so every
 * frontend file but another spec counts.
 */
export function frontendCause(file, changes, source) {
  const own = `frontend/${file}`;
  if (changes.some((c) => c.path === own)) return "its file changed";
  const hit = changes.find(({ path }) => (SPA_INPUT.test(path) && !SPEC.test(path)) || namesFile(source, path));
  return hit ? `${hit.path} changed` : null;
}

/** {@link judge}'s view of the code: git and the compiled classes of the checkout at {@code root}. */
function codeAt(root) {
  const treeOf = remembered((sha) => {
    const r = spawnSync("/usr/bin/git", ["rev-parse", "--verify", "--quiet", `${sha}^{tree}`], { cwd: root, encoding: "utf8" });
    return r.status === 0 ? r.stdout.trim() : null;
  });
  const graph = remembered(() => loadGraph(root, { samePackage: true }));
  const treeReaders = remembered(() => new Set(fixtureGroups(join(root, "test")).flatMap((g) => g.members)));
  const changesIn = remembered((range) => changedFiles(range, root));
  // Any number of hops: a change far below a test can be what fixed it.
  const selectionIn = remembered((range) => select(changesIn(range), graph(), versionOnly(range, root), Infinity));
  const specSource = remembered((file) => {
    try {
      return readFileSync(join(root, "frontend", file), "utf8");
    } catch {
      return "";
    }
  });
  const causeBetween = ({ className }, from, to) => {
    const missing = [from, to].find((sha) => !treeOf(sha));
    if (missing) return { unjudged: `this clone does not hold ${missing.slice(0, 12)}, so what changed is unknown` };
    const range = `${from}..${to}`;
    const changes = changesIn(range);
    const files = changes.length;
    if (!isBackendClass(className)) return { files, cause: frontendCause(className, changes, specSource(className)) };
    const cls = outerClass(className);
    try {
      if (!graph().edges.has(cls)) return { unjudged: `${cls} is not among this checkout's compiled classes, so what it depends on is unknown` };
    } catch (error) {
      return { unjudged: `what it depends on is unknown: ${error.message}` };
    }
    return { files, cause: backendCause(cls, changes, selectionIn(range), { treeReaders: treeReaders(), source: graph().testSources.get(cls) ?? "" }) };
  };
  return { treeOf, causeBetween };
}

const labelOf = ({ className, name }) => `${className}${isBackendClass(className) ? "." : " > "}${name}`.replace(/\s+/g, " ");
const named = (b) => `#${b.number}${b.displayName && b.displayName !== `#${b.number}` ? ` (${b.displayName})` : ""}`;
const plural = (n, noun) => `${n} ${noun}${n === 1 ? "" : "s"}`;
const numbers = (builds) => builds.map((b) => `#${b.number}`).join(", ");
const failedIn = (label, failures) => `${label}: failed in ${plural(failures.length, "build")}, ${numbers(failures.map((f) => f.build))}`;

/** A Jira summary for a test that flaked in {@code builds}, oldest first: the newest ones named, the test's name cut to fit. */
export function bugSummary(label, builds) {
  const listed = `${builds.length > SUMMARY_BUILDS ? "…, " : ""}${numbers(builds.slice(-SUMMARY_BUILDS))}`;
  const rest = ` is flaky: it failed in ${builds.length} ${JOB} builds (${listed}) and passed again with no change that reaches it`;
  return `${clip(label, SUMMARY_LIMIT - rest.length)}${rest}`;
}

const rangeOf = ({ build, passedIn }) => `${build.commit.slice(0, 12)}..${passedIn[0].commit.slice(0, 12)}`;
const DETAIL = {
  certain: (f) => `passed in ${f.passedIn.map(named).join(", ")}, the same tree`,
  suspected: (f) => `passed in ${named(f.passedIn[0])}; checked ${rangeOf(f)}: ${plural(f.files, "file")} changed, none reaching the test`,
  changed: (f) => `passed in ${named(f.passedIn[0])}; checked ${rangeOf(f)}: ${f.cause}`,
  unjudged: (f) => f.cause,
};
const SECTIONS = [
  ["certain", "Certain flakes, which failed in one build and passed in another of the same git tree"],
  ["suspected", "Suspected flakes, which failed in one build and passed in the next with no change between them that reaches the test"],
  ["changed", "Not counted as flakes, since a change between the failure and the pass reaches the test"],
  ["unjudged", "Not judged"],
];

/** The report on {@code failures}, {@link judge}'s verdicts over {@code builds}. */
function reportLines(builds, failures) {
  const byTest = Map.groupBy(failures, (f) => labelOf(f.test));
  const without = builds.filter((b) => b.failedTests === null);
  const failing = builds.filter((b) => b.failedTests).reverse();
  const lines = [`Flaky tests in the last ${plural(builds.length, "finished build")} of ${JOB}, #${builds.at(-1).number} to #${builds[0].number}. ${failing.length ? `Tests failed in ${failing.length}: ${numbers(failing)}.` : "No test failed in any."}`];
  if (without.length) lines.push(`Without test results: ${numbers(without.reverse())}.`);
  for (const [verdict, title] of SECTIONS) {
    const tests = [...byTest].map(([label, all]) => ({ label, all, judged: all.filter((f) => f.verdict === verdict) })).filter((t) => t.judged.length > 0);
    // The two kinds of flake are the question asked, so each is answered even with none.
    if (tests.length === 0 && verdict !== "certain" && verdict !== "suspected") continue;
    lines.push("", `${title}: ${tests.length || "none"}`);
    for (const { label, all, judged } of tests) {
      lines.push(`  ${failedIn(label, all)}`);
      for (const f of judged) lines.push(`    ${named(f.build)}: ${f.message || "no failure message"}`, `      ${DETAIL[verdict](f)}`);
    }
  }
  // Unless a failure is "repeated", the test passed before it failed again. A certain flake needs no "perhaps".
  const perhaps = [...byTest].filter(([, all]) => all.every((f) => f.verdict !== "certain")
    && all.filter((f) => f.verdict === "suspected").length < 2 && all.filter((f) => f.verdict !== "repeated").length > 1);
  if (perhaps.length) {
    lines.push("", `Perhaps flakes, which failed, passed and failed again but were not judged flakes twice: ${perhaps.length}`, ...perhaps.map(([label, all]) => `  ${failedIn(label, all)}`));
  }
  const recurring = [...byTest].map(([label, all]) => [label, all.filter((f) => f.verdict === "certain" || f.verdict === "suspected").map((f) => f.build)])
    .filter(([, flaked]) => flaked.length > 1);
  if (recurring.length) {
    lines.push("", "Bug summaries to file, one for each test that flaked in two or more builds:", ...recurring.map(([label, flaked]) => `  ${bugSummary(label, flaked)}`));
  }
  return lines;
}

/** 0 and the report, whatever it lists; 2 when it could not be made. */
export async function run(args, configPath, root = ROOT) {
  const count = args.length === 0 ? DEFAULT_BUILDS : Number(args[0]);
  if (args.length > 1 || !Number.isInteger(count) || count < 1) {
    return { code: 2, lines: [`give how many builds to read, or nothing for the last ${DEFAULT_BUILDS}`] };
  }
  const jenkins = jenkinsAt(configPath);
  if (!jenkins) return { code: 2, lines: [`no jenkins MCP server with an Authorization header in ${configPath}`] };
  try {
    const builds = (await listBuilds(jenkins, JOB, count)).filter((b) => b.building === false);
    if (builds.length === 0) return { code: 2, lines: [`no finished ${JOB} build to read`] };
    // Asked only for the builds a verdict needs, since a report with its cases is some 3.5 MB.
    const outcomes = remembered(async (build) => {
      const report = build.failedTests === null ? null : await testReport(jenkins, JOB, build.number, { cases: true });
      // The build's record outlives a report deleted by hand: listed as without results, not as a build that passed.
      if (!report) build.failedTests = null;
      return outcomesByClass(report);
    });
    return { code: 0, lines: reportLines(builds, await judge(builds, { outcomes, ...codeAt(root) })) };
  } catch (error) {
    return { code: 2, lines: [`the report could not be made: ${error.message}`] };
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const configPath = process.env.JCLAW_CLAUDE_JSON ?? join(homedir(), ".claude.json");
  const { code, lines } = await run(process.argv.slice(2), configPath);
  (code === 0 ? process.stdout : process.stderr).write(`${lines.join("\n")}\n`);
  process.exitCode = code;
}
