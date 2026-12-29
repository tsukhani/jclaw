#!/usr/bin/env node
// Runs backend test classes in one JVM under async-profiler, in a temporary worktree, and reports for each its wall
// time, its CPU time and where that CPU went, for /test-profile (JF-968). Contract and exit codes: bin/README.md.

import { spawnSync } from "node:child_process";
import { closeSync, existsSync, mkdirSync, mkdtempSync, openSync, readdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

export const INTERVAL_MS = 5;
const DEFAULT_TOP = 9;
const WARMUPS = 3;
const DEFAULT_LIB = "/opt/homebrew/lib/libasyncProfiler.dylib";
const CLASS = /^[A-Za-z_$][\w$]*$/;
// A Java frame as async-profiler names it, package path and all: play/vfs/VirtualFile.lastModified.
const JAVA_FRAME = /^[A-Za-z_$][\w$]*(\/[\w$]+)*\.[\w$<>]+$/;
const JDK_FRAME = /^(java|javax|jdk|sun|com\/sun)\//;

/** Class name to milliseconds, from the queue's durations file: one class and its time, tab-separated, per line. */
export function parseDurations(text) {
  const times = new Map();
  for (const line of text.split("\n")) {
    const [name, ms] = line.split("\t");
    if (CLASS.test(name ?? "") && /^\d+$/.test(ms ?? "")) times.set(name, Number(ms));
  }
  return times;
}

/**
 * The class times a checkout's queue holds: its durations file, then its last run's done files, which hold the same
 * line and which the plugin merges into the file only when the next run starts.
 */
export function recordedTimes(queueDir) {
  const times = existsSync(join(queueDir, "durations")) ? parseDurations(readFileSync(join(queueDir, "durations"), "utf8")) : new Map();
  const done = join(queueDir, "run", "done");
  if (existsSync(done)) {
    for (const f of readdirSync(done)) for (const [name, ms] of parseDurations(readFileSync(join(done, f), "utf8"))) times.set(name, ms);
  }
  return times;
}

export function pickTargets(times, top) {
  return [...times].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0])).slice(0, top).map(([name]) => name);
}

/**
 * Classes to run before the targets, so a target is not charged for the JVM's first class loading and JIT: short
 * FunctionalTests, which start the application and make requests as most slow classes do.
 */
export function pickWarmups(times, targets, isFunctional, count = WARMUPS) {
  return [...times].filter(([name, ms]) => ms >= 500 && ms <= 3000 && !targets.includes(name) && isFunctional(name))
    .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0])).slice(0, count).map(([name]) => name);
}

/**
 * When each class ran: from its claim file's time to its done file's, in epoch milliseconds, in the order they ran.
 * The run directory holds claimed/ and done/ files named after each class, and a done file holds the class's line.
 */
export function queueWindows(runDir) {
  const done = join(runDir, "done");
  if (!existsSync(done)) return [];
  return readdirSync(done).flatMap((f) => {
    const claimed = join(runDir, "claimed", f);
    const [entry] = parseDurations(readFileSync(join(done, f), "utf8"));
    if (!entry || !existsSync(claimed)) return [];
    return [{ name: entry[0], ms: entry[1], start: statSync(claimed).mtimeMs, end: statSync(join(done, f)).mtimeMs }];
  }).sort((a, b) => a.start - b.start);
}

/** A frame with async-profiler's type suffix and a lambda's address dropped, so the same code counts as one frame. */
export function normalizeFrame(frame) {
  return frame.replace(/_\[[^\]]*\]$/, "").replace(/\$\$Lambda[.$]0x[0-9a-f]+/, "$$$$Lambda");
}

/** A thread's name with its numbers and id dropped, so a pool's threads count as one: ForkJoinPool-N-worker-N. */
export function threadGroup(name) {
  const group = name.replace(/^\[|\]$/g, "").replace(/(^| )tid=\d+$/, "").replace(/\d+/g, "N");
  return group || "unnamed";
}

// The first area whose prefix an innermost-first frame starts with; the JIT and the collector are told by thread.
const AREAS = [
  [/^org\/h2\//, "H2"],
  [/^org\/hibernate\//, "Hibernate"],
  [/^(play\/classloading\/|java\/lang\/ClassLoader\.|SystemDictionary::|ClassFileParser::)/, "class loading"],
  [/^java\/util\/regex\//, "regex"],
  [/^(org\/apache\/logging\/|services\/EventLogger\.)/, "logging"],
  [/^com\/google\/gson\//, "JSON"],
  [/^(java\/io\/|java\/nio\/|sun\/nio\/|play\/vfs\/)/, "file system"],
];

/** The area a sample's CPU belongs to, by its thread or its innermost frame that names one. */
export function areaOf(row) {
  if (/CompilerThread/.test(row.thread)) return "JIT compiler";
  if (/GC Thread|G1 |ZWorker|ZDriver/.test(row.thread)) return "garbage collector";
  for (let i = row.frames.length - 1; i >= 0; i--) {
    const area = AREAS.find(([prefix]) => prefix.test(row.frames[i]));
    if (area) return area[1];
  }
  return "other";
}

/** jfrconv's collapsed output with threads on (-t): each line a thread, its frames outermost first, and a count. */
export function parseCollapsed(text) {
  return text.split("\n").flatMap((line) => {
    const space = line.lastIndexOf(" ");
    if (space < 0) return [];
    const count = Number(line.slice(space + 1));
    const parts = line.slice(0, space).split(";");
    if (!Number.isInteger(count) || parts.length < 2) return [];
    return [{ thread: threadGroup(parts[0]), frames: parts.slice(1).map(normalizeFrame), count }];
  });
}

const isCodeFrame = (frame) => JAVA_FRAME.test(frame) && !JDK_FRAME.test(frame) && !frame.includes("$$Lambda");
export const display = (frame) => frame.replace(/\//g, ".");

/**
 * Where a class's CPU went: its CPU seconds, the thread groups and the innermost frames that took it, and for the
 * hottest frames the code that called them, the nearest three frames outside the JDK, innermost first.
 */
export function summarize(rows, intervalMs = INTERVAL_MS) {
  const samples = rows.reduce((n, r) => n + r.count, 0);
  const tally = (key) => {
    const counts = new Map();
    for (const r of rows) counts.set(key(r), (counts.get(key(r)) ?? 0) + r.count);
    return [...counts].sort((a, b) => b[1] - a[1] || String(a[0]).localeCompare(String(b[0])));
  };
  const leaf = (r) => r.frames.at(-1);
  const chainOf = (r) => r.frames.toReversed().filter(isCodeFrame).slice(0, 3).join(" < ");
  const self = tally(leaf).slice(0, 6);
  const chains = self.slice(0, 3).map(([frame]) => {
    const [chain] = tally((r) => (leaf(r) === frame ? chainOf(r) : null)).filter(([c]) => c !== null);
    return { frame, chain: chain?.[0] ?? "" };
  });
  return {
    samples,
    cpuSeconds: (samples * intervalMs) / 1000,
    threads: tally((r) => r.thread).slice(0, 4).map(([name, n]) => ({ name, seconds: (n * intervalMs) / 1000 })),
    areas: tally(areaOf).slice(0, 6).map(([name, n]) => ({ name, share: n / (samples || 1) })),
    self: self.map(([frame, n]) => ({ frame, share: n / (samples || 1) })),
    chains,
  };
}

const pct = (share) => `${(100 * share).toFixed(1)}%`;

export function renderReport({ head, classes }) {
  const lines = [`# Test profile`, "", ...head, "", "| Class | Wall | CPU | Busy cores | Result |", "| --- | --- | --- | --- | --- |"];
  for (const c of classes) {
    lines.push(`| ${c.name} | ${(c.wallMs / 1000).toFixed(1)} s | ${c.summary.cpuSeconds.toFixed(1)} s | ${c.wallMs > 0 ? (c.summary.cpuSeconds / (c.wallMs / 1000)).toFixed(2) : "-"} | ${c.result} |`);
  }
  for (const c of classes) {
    const { summary } = c;
    lines.push("", `## ${c.name}`, "");
    if (summary.samples === 0) {
      lines.push("No CPU samples in its window.");
      continue;
    }
    if (c.wallMs > 0 && summary.cpuSeconds / (c.wallMs / 1000) < 0.5) {
      lines.push("Under half a core busy: most of its time goes to waits or to processes it starts, which a CPU profile of the JVM cannot show, so look in its tests for sleeps, timeouts and child processes.", "");
    }
    lines.push(`By area: ${summary.areas.map((a) => `${a.name} ${pct(a.share)}`).join(", ")}`, "",
      `Threads: ${summary.threads.map((t) => `${t.name} ${t.seconds.toFixed(1)} s`).join(", ")}`, "", "Hottest frames (own CPU):", "");
    for (const f of summary.self) lines.push(`- ${pct(f.share)} \`${display(f.frame)}\``);
    lines.push("", "Called from (nearest code outside the JDK):", "");
    for (const c2 of summary.chains) lines.push(`- \`${display(c2.frame)}\`: ${c2.chain ? c2.chain.split(" < ").map((f) => `\`${display(f)}\``).join(" < ") : "no frame outside the JDK"}`);
  }
  return `${lines.join("\n")}\n`;
}

/** The JUnit result of a class: passed, or how many of its tests failed, or that it did not run. */
export function junitResult(xml) {
  const suite = xml?.match(/<testsuite\b[^>]*>/)?.[0];
  if (!suite) return "did not run";
  const n = (attr) => Number(suite.match(new RegExp(`\\b${attr}="(\\d+)"`))?.[1] ?? 0);
  const failed = n("failures") + n("errors");
  return failed ? `${failed} of ${n("tests")} failed` : `${n("tests")} passed`;
}

const PGREP = [
  ["Gradle Test Executor", "a test JVM"],
  ["gradle-wrapper[.]jar.* (test|playAutotest)( |$)", "a Gradle test run"],
  ["[.]githooks/pre-push", "a pre-push hook"],
];

/**
 * What would compete with the profile for the CPU: a test JVM, a Gradle test run or a pre-push hook, in any
 * checkout. Each as its kind and process id, never its command line, which holds the classpath.
 */
export function busyProcesses(pgrep = (pattern) => spawnSync("pgrep", ["-f", pattern], { encoding: "utf8" }).stdout ?? "") {
  return PGREP.flatMap(([pattern, kind]) => pgrep(pattern).split("\n").filter((l) => /^\d+$/.test(l.trim()))
    .map((pid) => `${kind} (pid ${pid.trim()})`));
}

function git(cwd, args) {
  const r = spawnSync("git", args, { cwd, encoding: "utf8" });
  if (r.status !== 0) throw new Error(`git ${args[0]} failed: ${(r.stderr || r.stdout || "").trim().split("\n")[0]}`);
  return r.stdout.trim();
}

function parseArgs(args) {
  const options = { classes: null, top: DEFAULT_TOP, out: null };
  for (let i = 0; i < args.length; i++) {
    const value = args[i + 1];
    if (args[i] === "--classes" && value && value.split(",").every((c) => CLASS.test(c))) options.classes = value.split(",");
    else if (args[i] === "--top" && /^[1-9]\d*$/.test(value ?? "")) options.top = Number(value);
    else if (args[i] === "--out" && value) options.out = resolve(value);
    else return null;
    i++;
  }
  return options;
}

const stamp = () => new Date().toISOString().replace(/[-:]/g, "").replace(/\..*$/, "").replace("T", "-");

/** 0 when every class ran and passed, 1 when the report is written but a class failed or did not run, 2 when nothing was profiled. */
export function run(args, env = process.env, cwd = process.cwd()) {
  const options = parseArgs(args);
  if (!options) return { code: 2, lines: ["give [--classes A,B] [--top n] [--out dir]"] };
  const lib = env.ASYNC_PROFILER_LIB ?? DEFAULT_LIB;
  if (!existsSync(lib)) return { code: 2, lines: [`no async-profiler library at ${lib}: install async-profiler, or set ASYNC_PROFILER_LIB`] };
  const jfrconv = env.JFRCONV ?? "jfrconv";
  if (spawnSync(jfrconv, ["--help"], { encoding: "utf8", env }).error) return { code: 2, lines: [`${jfrconv} is not on PATH: it comes with async-profiler, or set JFRCONV`] };
  const busy = busyProcesses((pattern) => spawnSync("pgrep", ["-f", pattern], { encoding: "utf8", env }).stdout ?? "");
  if (busy.length) return { code: 2, lines: ["Another test run is using the CPU, so a profile now would measure it too:", ...busy.map((b) => `  ${b}`)] };

  let top;
  let main;
  try {
    top = git(cwd, ["rev-parse", "--show-toplevel"]);
    main = dirname(git(cwd, ["rev-parse", "--path-format=absolute", "--git-common-dir"]));
  } catch (error) {
    return { code: 2, lines: [error.message] };
  }
  // A fresh worktree has run no test yet; the main checkout's history still ranks the same classes.
  let times = recordedTimes(join(top, ".gradle", "play", "test-queue"));
  if (times.size === 0) times = recordedTimes(join(main, ".gradle", "play", "test-queue"));
  const targets = options.classes ?? pickTargets(times, options.top);
  if (targets.length === 0) return { code: 2, lines: ["no class times recorded here: give --classes, such as the slowest on Jenkins from node bin/test-class-times.mjs slowest"] };
  const missing = targets.filter((c) => !existsSync(join(top, "test", `${c}.java`)));
  if (missing.length) return { code: 2, lines: [`no test class ${missing.join(", ")} in ${join(top, "test")}`] };
  const isFunctional = (name) => {
    try {
      return /\bextends\s+FunctionalTest\b/.test(readFileSync(join(top, "test", `${name}.java`), "utf8"));
    } catch {
      return false;
    }
  };
  const warmups = pickWarmups(times, targets, isFunctional);
  if (warmups.length < WARMUPS) {
    // With no recorded times, the smallest FunctionalTest sources stand in for short ones.
    const files = readdirSync(join(top, "test")).filter((f) => f.endsWith(".java")).map((f) => f.slice(0, -5))
      .filter((c) => CLASS.test(c) && !targets.includes(c) && !warmups.includes(c) && isFunctional(c))
      .map((c) => [c, statSync(join(top, "test", `${c}.java`)).size]).sort((a, b) => a[1] - b[1] || a[0].localeCompare(b[0]));
    warmups.push(...files.slice(0, WARMUPS - warmups.length).map(([c]) => c));
  }
  const out = options.out ?? mkdtempSync(join(tmpdir(), "jclaw-test-profile-"));
  mkdirSync(out, { recursive: true });
  const tree = join(main, ".claude", "worktrees", `tmp-test-profile-${stamp()}`);
  const head = git(cwd, ["rev-parse", "--short", "HEAD"]);

  let windows;
  let results;
  let gradleStatus;
  try {
    git(top, ["worktree", "add", "--detach", tree, "HEAD"]);
    const queue = join(tree, ".gradle", "play", "test-queue");
    mkdirSync(queue, { recursive: true });
    // Only the targets get a time, so the queue runs the warm-ups first: a class with no time goes ahead of the rest.
    writeFileSync(join(queue, "durations"), targets.map((c, i) => `${c}\t${times.get(c) ?? targets.length - i}\n`).join(""));
    const init = join(out, "profile.init.gradle");
    writeFileSync(init, `allprojects {\n  tasks.withType(Test).configureEach {\n    jvmArgs "-agentpath:${lib}=start,event=cpu,interval=${INTERVAL_MS}ms,file=${out}/ap-%p.jfr"\n  }\n}\n`);
    const log = openSync(join(out, "run.log"), "w");
    try {
      const gradle = spawnSync("./gradlew", ["test", "--rerun", "-PtestJvms=1", "--init-script", init,
        ...[...warmups, ...targets].flatMap((c) => ["--tests", c])], { cwd: tree, stdio: ["ignore", log, log], env });
      gradleStatus = gradle.status;
    } finally {
      closeSync(log);
    }
    windows = queueWindows(join(queue, "run"));
    results = new Map(targets.map((c) => {
      const xml = join(tree, "build", "test-results", "test", `TEST-${c}.xml`);
      return [c, junitResult(existsSync(xml) ? readFileSync(xml, "utf8") : null)];
    }));
  } catch (error) {
    return { code: 2, lines: [error.message, `Its output: ${out}`] };
  } finally {
    if (existsSync(tree)) spawnSync("git", ["worktree", "remove", "--force", tree], { cwd: main });
  }

  const recordings = readdirSync(out).filter((f) => /^ap-\d+\.jfr$/.test(f))
    .sort((a, b) => statSync(join(out, b)).size - statSync(join(out, a)).size);
  if (recordings.length === 0) return { code: 2, lines: [`no recording was written: see ${join(out, "run.log")}`] };
  const recording = join(out, recordings[0]);
  const classes = [];
  for (const name of targets) {
    const w = windows.find((x) => x.name === name);
    let summary = summarize([]);
    if (w) {
      const collapsed = join(out, `${name}.collapsed`);
      spawnSync(jfrconv, ["--cpu", "-t", "-o", "collapsed", "--from", `${Math.floor(w.start)}`, "--to", `${Math.ceil(w.end)}`, recording, collapsed], { encoding: "utf8", env });
      if (existsSync(collapsed)) summary = summarize(parseCollapsed(readFileSync(collapsed, "utf8")));
    }
    classes.push({ name, wallMs: w?.ms ?? 0, summary, result: results.get(name) });
  }
  classes.sort((a, b) => b.wallMs - a.wallMs);
  const reportPath = join(out, "report.md");
  const report = renderReport({
    head: [
      `Commit ${head}, one test JVM, async-profiler sampling CPU every ${INTERVAL_MS} ms.`,
      `Warm-up classes, not reported: ${warmups.length ? warmups.join(", ") : "none"}. Gradle exited ${gradleStatus}.`,
      `Recording and per-class stacks: ${out}`,
    ],
    classes,
  });
  writeFileSync(reportPath, report);
  const failed = classes.some((c) => !/ passed$/.test(c.result ?? ""));
  return { code: failed || gradleStatus !== 0 ? 1 : 0, lines: [report, `Report: ${reportPath}`] };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const { code, lines } = run(process.argv.slice(2));
  (code === 2 ? process.stderr : process.stdout).write(`${lines.join("\n")}\n`);
  // Not process.exit, which drops whatever a pipe has not taken yet (JF-1653).
  process.exitCode = code;
}
