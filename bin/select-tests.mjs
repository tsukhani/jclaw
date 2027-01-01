#!/usr/bin/env node
// Picks the backend test classes a change can reach, for the pre-push and factory gates, and with --mac those only a
// Mac run tests, for /release-check; the full suite runs in Jenkins. Contract and exit codes: bin/README.md.

import { spawnSync } from "node:child_process";
import { existsSync, readdirSync, readFileSync } from "node:fs";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const PROJECT_ROOT = resolve(fileURLToPath(import.meta.url), "..", "..");

const USAGE = `Usage: node bin/select-tests.mjs [--base REF] [--head REF] [--depth N] [--json | --gradle]
       node bin/select-tests.mjs --mac [--json]
       node bin/select-tests.mjs --rules

  --base REF   compare against this commit (default origin/main); the diff is base...head
  --head REF   the change to test (default HEAD)
  --depth N    follow dependents N hops above a changed class (default 2; Infinity for all)
  --json       print {mode, tests, fullBecause, reasons} instead of the class list
  --gradle     print one --tests <Class> a line, for .software-factory.json; the classes the change deletes too
  --mac        print the classes only this Mac tests, whatever the change, for /release-check's Mac run
  --rules      print the rule checks alone, for ./jclaw.sh check-arch; needs no compiled classes

Prints ALL, NONE, or a comma-separated class list, each one a --tests of ./gradlew test.
Exit: 0 printed a selection, 2 the selection could not be made (no compiled classes, git failed).`;

// Rule checks guard the whole tree, not one class, so every gate runs them.
const ALWAYS = ["ArchitectureTest", "CapabilityRulesTest", "WallClockDisciplineTest"];
const ALWAYS_SUFFIX = "ConformanceTest";
export const isRuleCheck = (test) => ALWAYS.includes(test) || test.endsWith(ALWAYS_SUFFIX);

// A change to any of these reaches tests no class graph shows.
const FULL_PATHS = [/^conf\/(?!application\.conf$)/, /^build\.gradle\.kts$/, /^settings\.gradle\.kts$/, /^gradle\.lockfile$/,
  /^\.play-version$/, /^gradle\//, /^lib\//, /^app\/(?!.*\.java$)/];

/** The top-level class a jdeps name belongs to: inner and anonymous classes count as their outer class. */
export function outerClass(name) {
  return name.split("$")[0];
}

/** source → targets from `jdeps -verbose:class` output, outer classes only, self-edges dropped. */
export function parseJdeps(text) {
  const edges = new Map();
  for (const line of text.split("\n")) {
    const m = line.match(/^\s+(\S+)\s+->\s+(\S+)\s/);
    if (!m) continue;
    const from = outerClass(m[1]);
    const to = outerClass(m[2]);
    if (from === to) continue;
    if (!edges.has(from)) edges.set(from, new Set());
    edges.get(from).add(to);
  }
  return edges;
}

/** Every class within {@code maxDepth} hops above one of {@code changed} through {@code edges}, the changed ones included. */
export function dependents(edges, changed, maxDepth = Infinity) {
  const reverse = new Map();
  for (const [from, targets] of edges) {
    for (const to of targets) {
      if (!reverse.has(to)) reverse.set(to, new Set());
      reverse.get(to).add(from);
    }
  }
  const seen = new Set(changed);
  let frontier = [...changed];
  for (let depth = 0; depth < maxDepth && frontier.length > 0; depth++) {
    const next = [];
    for (const cls of frontier) {
      for (const up of reverse.get(cls) ?? []) {
        if (!seen.has(up)) {
          seen.add(up);
          next.push(up);
        }
      }
    }
    frontier = next;
  }
  return seen;
}

/** The class an app/ or test/ Java path declares, or undefined for any other path. */
export function classOfPath(path) {
  if (/^app\/.+\.java$/.test(path)) return path.slice("app/".length, -".java".length).replaceAll("/", ".");
  if (/^test\/.+\.java$/.test(path)) return path.slice("test/".length, -".java".length).replaceAll("/", ".");
  return undefined;
}

/** The URL paths conf/routes binds to {@code controller}, a simple class name such as ApiMemoryController. */
export function routesOf(routesText, controller) {
  const paths = new Set();
  for (const line of routesText.split("\n")) {
    const m = line.match(/^\s*[A-Z*]+\s+(\/\S*)\s+([\w.]+)\.\w+/);
    if (m && m[2].split(".").pop() === controller) paths.add(m[1].replace(/\{[^}]*\}.*$/, "").replace(/\/$/, ""));
  }
  return [...paths].filter((p) => p.length > 1);
}

/**
 * Whether a test's {@code source} names the file at {@code path}. A bare file name counts only when it is distinctive:
 * README.md and SKILL.md are named by tests about other files.
 */
export function namesFile(source, path) {
  const base = path.split("/").pop();
  const byName = base.includes(".") && base.length > 8 && !base.endsWith(".md");
  return source.includes(path) || (byName && source.includes(base));
}

/**
 * The selection for {@code changes}, a list of {status, path} from `git diff --name-status`.
 * {@code graph} gives the jdeps edges, the test class names, each test's source, and conf/routes.
 */
export function select(changes, graph, versionOnlyConf, maxDepth = Infinity) {
  const fullBecause = [];
  const changedClasses = new Set();
  const reasons = new Map();
  const note = (test, why) => {
    if (!reasons.has(test)) reasons.set(test, why);
  };
  for (const { status, path } of changes) {
    if (path === "conf/application.conf") {
      if (!versionOnlyConf) fullBecause.push(path);
      continue;
    }
    if (FULL_PATHS.some((re) => re.test(path))) {
      fullBecause.push(path);
      continue;
    }
    const cls = classOfPath(path);
    if (cls !== undefined) {
      if (status !== "D") changedClasses.add(cls);
      continue;
    }
    // Any other file (jclaw.sh, bin/, sidecar/, evals/, archunit_store/, frontend/, docs/, .sandcastle/): the tests
    // that name it.
    for (const [test, source] of graph.testSources) {
      if (namesFile(source, path)) note(test, `names ${path}`);
    }
  }
  if (fullBecause.length > 0) return { mode: "all", tests: [], fullBecause, reasons: {} };

  const reach = dependents(graph.edges, changedClasses, maxDepth);
  for (const test of graph.tests) {
    if (reach.has(test)) note(test, changedClasses.has(test) ? "changed" : "depends on a changed class");
  }
  // A FunctionalTest reaches a controller over HTTP, which no class edge records.
  for (const cls of reach) {
    if (!/^controllers\.\w+Controller$/.test(cls)) continue;
    for (const route of routesOf(graph.routes, cls.split(".").pop())) {
      for (const [test, source] of graph.testSources) {
        if (source.includes(`"${route}`)) note(test, `calls ${route}`);
      }
    }
  }
  if (reasons.size === 0 && changedClasses.size === 0) return { mode: "none", tests: [], fullBecause, reasons: {} };
  for (const test of graph.tests) {
    if (isRuleCheck(test)) note(test, "rule check");
  }
  const tests = [...reasons.keys()].sort();
  return { mode: "some", tests, fullBecause, reasons: Object.fromEntries([...reasons].sort()) };
}

/**
 * The selection as the software factory's gate takes it: ALL, NONE, or one `--tests` a line. The same arguments run on
 * the base branch, so a class the change deletes is among them: that is how the gate sees that it no longer runs. The
 * rule checks go with it, since Gradle fails when none of the classes named exists.
 */
export function asGradle(selection, changes, tests) {
  if (selection.mode === "all") return "ALL";
  const deleted = changes.filter(({ status, path }) => status === "D" && /^test\/\w+Test\.java$/.test(path)).map(({ path }) => classOfPath(path));
  if (selection.mode === "none" && deleted.length === 0) return "NONE";
  const classes = new Set([...selection.tests, ...deleted, ...tests.filter(isRuleCheck)]);
  return [...classes].sort().map((c) => `--tests ${c}`).join("\n");
}

// What only a Mac run tests (JF-1585). Jenkins runs every class on Linux, where a live-browser class skips, since
// JCLAW_PLAYWRIGHT_TEST is unset there, and a test that branches on the OS, or on whether the disk ignores letter case
// as a Mac's does, takes its Linux side.
const BROWSER_GATE = '"JCLAW_PLAYWRIGHT_TEST"';
const OS_CONDITION =
  /@(?:Enabled|Disabled)OnOs\b|\bOS\.current\(\)|\bOS\.[A-Z]+\.isCurrentOs\(\)|\bassume(?:True|False)\([^;]*?\b(?:macOS|Mac)\b/;
// A probe of the disk names neither an OS nor letter case, so the name of the helper that makes it, or the message of
// the assumption, is what tells it from any other Files.exists.
const LETTER_CASE = /\bignoresLetterCase\b|\bassume(?:True|False)\([^;]*?(?:\bletter cases?\b|\bcase-(?:in)?sensitive\b)/;
const OS_NAME_READ = /getProperty\("os\.name"/g;
const MESSAGE_CALL = /(?:\.formatted|\bString\.format)\s*$/;

/** Where the call whose arguments hold {@code at} opens its parenthesis, or -1 when {@code at} is in none. */
function enclosingCall(source, at) {
  let depth = 0;
  for (let i = at - 1; i >= 0; i--) {
    const c = source[i];
    if (c === ")") depth++;
    else if (c === "(") {
      if (depth === 0) return i;
      depth--;
    } else if (depth === 0 && (c === ";" || c === "{" || c === "}")) return -1;
  }
  return -1;
}

/**
 * Whether {@code source} reads os.name to act on it. A read that is an argument of a .formatted or String.format
 * call only prints the OS, as the system prompt's Platform line does, and so behaves alike on Linux.
 */
export function readsOsName(source) {
  for (const m of source.matchAll(OS_NAME_READ)) {
    const call = enclosingCall(source, m.index);
    if (call < 0 || !MESSAGE_CALL.test(source.slice(0, call))) return true;
  }
  return false;
}

/**
 * The test classes only this Mac tests: those that read {@code JCLAW_PLAYWRIGHT_TEST}, those that branch on the OS or on
 * whether the disk ignores letter case, and those that depend on an app/ class that branches on the OS.
 * {@code appSources} maps each app/ class to its source.
 */
export function macSelect(graph, appSources) {
  const osReaders = [...appSources].filter(([, source]) => readsOsName(source)).map(([cls]) => cls).sort();
  const reasons = new Map();
  for (const test of graph.tests) {
    const source = graph.testSources.get(test) ?? "";
    // Direct dependents only: within two hops, 432 of the 1,127 classes depended on an OS reader, against 63
    // directly (2026-12-27).
    const reader = osReaders.find((cls) => graph.edges.get(test)?.has(cls));
    if (source.includes(BROWSER_GATE)) reasons.set(test, "reads JCLAW_PLAYWRIGHT_TEST");
    else if (OS_CONDITION.test(source) || readsOsName(source)) reasons.set(test, "branches on the OS");
    else if (LETTER_CASE.test(source)) reasons.set(test, "depends on the disk ignoring letter case");
    else if (reader) reasons.set(test, `depends on ${reader}, which reads the OS`);
  }
  const tests = [...reasons.keys()].sort();
  return { mode: tests.length > 0 ? "some" : "none", tests, fullBecause: [], reasons: Object.fromEntries([...reasons].sort()) };
}

function git(root, ...args) {
  const r = spawnSync("/usr/bin/git", args, { cwd: root, encoding: "utf8", maxBuffer: 64 * 1024 * 1024 });
  if (r.status !== 0) throw new Error(`git ${args.join(" ")} failed: ${r.stderr.trim()}`);
  return r.stdout;
}

function jdeps(mainClasses, dir, filter) {
  const r = spawnSync("jdeps", ["-verbose:class", ...filter, "-cp", mainClasses, dir], { encoding: "utf8", maxBuffer: 256 * 1024 * 1024 });
  if (r.status !== 0) throw new Error(`jdeps failed: ${(r.stderr || r.error?.message || "").trim()}`);
  return r.stdout;
}

/** The {status, path} of each file {@code git diff <range>} finds changed, a rename as the two paths it touched. */
export function changedFiles(range, root = PROJECT_ROOT) {
  return git(root, "diff", "--name-status", "--no-renames", range)
    .split("\n").filter(Boolean)
    .map((l) => { const [status, path] = l.split("\t"); return { status, path }; });
}

function testClassNames(root = PROJECT_ROOT) {
  return readdirSync(join(root, "test"))
    .filter((f) => f.endsWith("Test.java"))
    .map((f) => f.slice(0, -".java".length));
}

/** Each test class under test/, by name, with its source. */
export function readTestSources(root = PROJECT_ROOT) {
  return new Map(testClassNames(root).map((t) => [t, readFileSync(join(root, "test", `${t}.java`), "utf8")]));
}

/** Each class under app/, by its name, with its source. */
export function readAppSources(root = PROJECT_ROOT) {
  const app = join(root, "app");
  return new Map(readdirSync(app, { recursive: true })
    .filter((f) => f.endsWith(".java"))
    .map((f) => [classOfPath(`app/${f.replaceAll("\\", "/")}`), readFileSync(join(app, f), "utf8")]));
}

/**
 * What {@link select} judges changes by, read from the checkout at {@code root} and its compiled classes. jdeps leaves
 * out what a class uses of its own package, a test's fixtures included, unless {@code samePackage}: the gates still
 * select without it, since it lengthens every pre-push run (JF-1503).
 */
export function loadGraph(root = PROJECT_ROOT, { samePackage = false } = {}) {
  const main = join(root, "build", "classes", "java", "main");
  const test = join(root, "build", "classes", "java", "test");
  if (!existsSync(main) || !existsSync(test)) throw new Error("no compiled classes: run ./gradlew compileJava compileTestJava first");
  const filter = samePackage ? ["-filter:none"] : [];
  const edges = parseJdeps(jdeps(main, main, filter) + jdeps(main, test, filter));
  const testSources = readTestSources(root);
  const routes = readFileSync(join(root, "conf", "routes"), "utf8");
  return { edges, tests: [...testSources.keys()], testSources, routes };
}

/** Whether {@code git diff <range>} changed conf/application.conf only in its application.version line and its comments. */
export function versionOnly(range, root = PROJECT_ROOT) {
  const diff = git(root, "diff", "-U0", range, "--", "conf/application.conf");
  const lines = diff.split("\n").filter((l) => /^[+-](?![+-])/.test(l));
  return lines.length > 0 && lines.every((l) => /^[+-](application\.version=|\s*#|\s*$)/.test(l));
}

function main(argv) {
  let base = "origin/main";
  let head = "HEAD";
  let json = false;
  // Measured over 39 changes (2026-10-30): unlimited picked 71% of the suite for a typical backend change,
  // 15.6 min median; depth 2 picked a median 2.4 min and still covered a test driving the class through a caller.
  let depth = 2;
  let mac = false;
  let gradle = false;
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === "--base") base = argv[++i];
    else if (argv[i] === "--head") head = argv[++i];
    else if (argv[i] === "--json") json = true;
    else if (argv[i] === "--mac") mac = true;
    else if (argv[i] === "--gradle") gradle = true;
    else if (argv[i] === "--rules") {
      process.stdout.write(`${testClassNames().filter(isRuleCheck).join(",")}\n`);
      return;
    }
    else if (argv[i] === "--depth") depth = Number(argv[++i]);
    else {
      process.stderr.write(`${USAGE}\n`);
      process.exit(argv[i] === "--help" ? 0 : 2);
    }
  }
  const range = `${base}...${head}`;
  if (mac && gradle) throw new Error("--mac takes no --gradle");
  const changes = mac ? [] : changedFiles(range);
  const graph = loadGraph();
  const result = mac ? macSelect(graph, readAppSources()) : select(changes, graph, versionOnly(range), depth);
  if (json) process.stdout.write(`${JSON.stringify(result, null, 2)}\n`);
  else if (gradle) process.stdout.write(`${asGradle(result, changes, graph.tests)}\n`);
  else process.stdout.write(`${result.mode === "all" ? "ALL" : result.mode === "none" ? "NONE" : result.tests.join(",")}\n`);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    main(process.argv.slice(2));
  } catch (error) {
    process.stderr.write(`select-tests: ${error.message}\n`);
    process.exit(2);
  }
}
