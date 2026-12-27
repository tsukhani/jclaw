// node --test bin/test-profile.test.mjs
// The pure parts run on fixtures; the CLI runs with a stub pgrep and stub profiler files, and where it goes on to
// profile, on a repository of the test's own with a stub gradlew. No test starts Gradle or a profiler.

import { deepStrictEqual, strictEqual } from "node:assert";
import { spawnSync } from "node:child_process";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, utimesSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import {
  areaOf, busyProcesses, junitResult, normalizeFrame, parseCollapsed, parseDurations, pickTargets, pickWarmups,
  queueWindows, recordedTimes, renderReport, run, summarize, threadGroup,
} from "./test-profile.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const tmp = (body) => {
  const dir = mkdtempSync(join(tmpdir(), "test-profile-"));
  try {
    return body(dir);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
};

test("durations are class and milliseconds per line, and anything else is skipped", () => {
  deepStrictEqual(parseDurations("ApiChatControllerTest\t11100\nbad line\nNoTime\t\nFoo\t12x\nA$B\t5\n\n"),
    new Map([["ApiChatControllerTest", 11100], ["A$B", 5]]));
});

test("a checkout's times are its durations file with its last run's done files over it", () => tmp((dir) => {
  strictEqual(recordedTimes(join(dir, "none")).size, 0);
  mkdirSync(join(dir, "run", "done"), { recursive: true });
  writeFileSync(join(dir, "durations"), "A\t100\nB\t200\n");
  writeFileSync(join(dir, "run", "done", "B-1a2b"), "B\t250\n");
  writeFileSync(join(dir, "run", "done", "C-3c4d"), "C\t50\n");
  deepStrictEqual(recordedTimes(dir), new Map([["A", 100], ["B", 250], ["C", 50]]));
}));

test("the targets are the slowest classes, ties by name", () => {
  const times = new Map([["B", 5], ["A", 5], ["C", 9], ["D", 1]]);
  deepStrictEqual(pickTargets(times, 1), ["C"]);
  deepStrictEqual(pickTargets(times, 3), ["C", "A", "B"]);
  deepStrictEqual(pickTargets(times, 9), ["C", "A", "B", "D"]);
});

test("warm-ups are FunctionalTests taking 0.5 to 3 s that are not targets", () => {
  const times = new Map([["Short", 499], ["Low", 500], ["Mid", 1500], ["High", 3000], ["Long", 3001], ["Target", 2000], ["Unit", 1000]]);
  const functional = (name) => name !== "Unit";
  deepStrictEqual(pickWarmups(times, ["Target"], functional), ["High", "Mid", "Low"]);
  deepStrictEqual(pickWarmups(times, ["Target"], functional, 2), ["High", "Mid"]);
  deepStrictEqual(pickWarmups(new Map(), [], functional), []);
});

test("a class's window runs from its claim to its done file, in the order the classes ran", () => tmp((dir) => {
  for (const d of ["claimed", "done"]) mkdirSync(join(dir, d));
  const at = (path, seconds) => utimesSync(path, seconds, seconds);
  const put = (file, line, claimed, done) => {
    writeFileSync(join(dir, "claimed", file), "");
    at(join(dir, "claimed", file), claimed);
    writeFileSync(join(dir, "done", file), line);
    at(join(dir, "done", file), done);
  };
  put("Second-bb", "Second\t3000\n", 1_700_000_010, 1_700_000_013);
  put("First-aa", "First\t9000\n", 1_700_000_001, 1_700_000_010);
  writeFileSync(join(dir, "done", "Orphan-cc"), "Orphan\t5\n");
  deepStrictEqual(queueWindows(dir), [
    { name: "First", ms: 9000, start: 1_700_000_001_000, end: 1_700_000_010_000 },
    { name: "Second", ms: 3000, start: 1_700_000_010_000, end: 1_700_000_013_000 },
  ]);
  deepStrictEqual(queueWindows(join(dir, "none")), []);
}));

test("frames lose their type suffix and lambda address, and threads their numbers", () => {
  strictEqual(normalizeFrame("play/vfs/VirtualFile.lastModified_[j]"), "play/vfs/VirtualFile.lastModified");
  strictEqual(normalizeFrame("SecretRedactorTest$$Lambda.0x0000060002310db8.call_[0]"), "SecretRedactorTest$$Lambda.call");
  strictEqual(normalizeFrame("stat64"), "stat64");
  strictEqual(threadGroup("[ForkJoinPool-1-worker-3 tid=12345]"), "ForkJoinPool-N-worker-N");
  strictEqual(threadGroup("[tid=777]"), "unnamed");
  strictEqual(threadGroup("[Test worker tid=9]"), "Test worker");
});

test("collapsed lines become thread, frames and count, and a malformed line is skipped", () => {
  deepStrictEqual(parseCollapsed("[main tid=1];a/B.c_[j];stat64 7\nno-count-here\n[x tid=2] 3\n[y tid=3];a/B.c x\n"),
    [{ thread: "main", frames: ["a/B.c", "stat64"], count: 7 }]);
});

const DETECT = ["java/lang/Thread.run", "play/Invoker$Invocation.run", "play/Play.detectChangesLocked",
  "play/classloading/ApplicationClassloader.detectChanges", "play/vfs/VirtualFile.lastModified", "java/io/File.lastModified", "stat64"];
const ROWS = [
  { thread: "ForkJoinPool-N-worker-N", frames: DETECT, count: 70 },
  { thread: "ForkJoinPool-N-worker-N", frames: [...DETECT.slice(0, 3), "play/classloading/hash/ClassStateHashCreator.scan", "java/io/File.list", "stat64"], count: 10 },
  { thread: "Java: CN CompilerThreadN", frames: ["C2Compiler::compile_method"], count: 15 },
  { thread: "Test worker", frames: ["java/lang/Thread.run", "ApiFooTest.lambda$x$0", "ApiFooTest$$Lambda.run", "java/util/regex/Pattern$Branch.match"], count: 5 },
];

test("a class spending its CPU in one call is reported by that frame, its callers and its area", () => {
  const s = summarize(ROWS);
  strictEqual(s.samples, 100);
  strictEqual(s.cpuSeconds, 0.5);
  deepStrictEqual(s.self[0], { frame: "stat64", share: 0.8 });
  deepStrictEqual(s.chains[0], { frame: "stat64", chain: "play/vfs/VirtualFile.lastModified < play/classloading/ApplicationClassloader.detectChanges < play/Play.detectChangesLocked" });
  deepStrictEqual(s.chains[2], { frame: "java/util/regex/Pattern$Branch.match", chain: "ApiFooTest.lambda$x$0" });
  deepStrictEqual(s.areas, [{ name: "file system", share: 0.8 }, { name: "JIT compiler", share: 0.15 }, { name: "regex", share: 0.05 }]);
  deepStrictEqual(s.threads, [{ name: "ForkJoinPool-N-worker-N", seconds: 0.4 }, { name: "Java: CN CompilerThreadN", seconds: 0.075 }, { name: "Test worker", seconds: 0.025 }]);
  deepStrictEqual(summarize([]), { samples: 0, cpuSeconds: 0, threads: [], areas: [], self: [], chains: [] });
});

test("the JIT and the collector are told by their thread, the rest by the innermost frame that names an area", () => {
  strictEqual(areaOf({ thread: "Java: CN CompilerThreadN", frames: ["org/h2/Foo.bar"] }), "JIT compiler");
  strictEqual(areaOf({ thread: "Java: GC Thread#N", frames: [] }), "garbage collector");
  strictEqual(areaOf({ thread: "w", frames: ["org/hibernate/A.b", "org/h2/C.d", "java/io/File.x"] }), "file system");
  strictEqual(areaOf({ thread: "w", frames: ["org/hibernate/A.b", "org/h2/C.d"] }), "H2");
  strictEqual(areaOf({ thread: "w", frames: ["services/Foo.bar"] }), "other");
});

test("the report gives each class's wall, CPU and busy cores, and says when CPU cannot explain the time", () => {
  const report = renderReport({
    head: ["Commit abc."],
    classes: [
      { name: "Busy", wallMs: 200, summary: summarize(ROWS.slice(0, 1)), result: "3 passed" },
      { name: "Waiting", wallMs: 10_000, summary: summarize(ROWS.slice(3)), result: "1 of 2 failed" },
      { name: "Silent", wallMs: 0, summary: summarize([]), result: "did not run" },
    ],
  });
  strictEqual(report, [
    "# Test profile", "", "Commit abc.", "",
    "| Class | Wall | CPU | Busy cores | Result |", "| --- | --- | --- | --- | --- |",
    "| Busy | 0.2 s | 0.3 s | 1.75 | 3 passed |",
    "| Waiting | 10.0 s | 0.0 s | 0.00 | 1 of 2 failed |",
    "| Silent | 0.0 s | 0.0 s | - | did not run |",
    "", "## Busy", "",
    "By area: file system 100.0%", "",
    "Threads: ForkJoinPool-N-worker-N 0.3 s", "",
    "Hottest frames (own CPU):", "",
    "- 100.0% `stat64`", "",
    "Called from (nearest code outside the JDK):", "",
    "- `stat64`: `play.vfs.VirtualFile.lastModified` < `play.classloading.ApplicationClassloader.detectChanges` < `play.Play.detectChangesLocked`",
    "", "## Waiting", "",
    "Under half a core busy: most of its time goes to waits or to processes it starts, which a CPU profile of the JVM cannot show, so look in its tests for sleeps, timeouts and child processes.", "",
    "By area: regex 100.0%", "",
    "Threads: Test worker 0.0 s", "",
    "Hottest frames (own CPU):", "",
    "- 100.0% `java.util.regex.Pattern$Branch.match`", "",
    "Called from (nearest code outside the JDK):", "",
    "- `java.util.regex.Pattern$Branch.match`: `ApiFooTest.lambda$x$0`",
    "", "## Silent", "",
    "No CPU samples in its window.", "",
  ].join("\n"));
});

test("half a core busy is enough to trust the CPU profile, and just under it is not", () => {
  const firstLineOf = (wallMs) => renderReport({ head: [], classes: [{ name: "Edge", wallMs, summary: summarize(ROWS), result: "1 passed" }] })
    .split("## Edge\n\n")[1].split("\n")[0];
  strictEqual(firstLineOf(1000), "By area: file system 80.0%, JIT compiler 15.0%, regex 5.0%");
  strictEqual(firstLineOf(1001), "Under half a core busy: most of its time goes to waits or to processes it starts, which a CPU profile of the JVM cannot show, so look in its tests for sleeps, timeouts and child processes.");
});

test("a class's result comes from its JUnit report", () => {
  strictEqual(junitResult('<testsuite name="A" tests="12" skipped="0" failures="0" errors="0">'), "12 passed");
  strictEqual(junitResult('<testsuite name="A" tests="12" failures="1" errors="2">'), "3 of 12 failed");
  strictEqual(junitResult(null), "did not run");
  strictEqual(junitResult("<html/>"), "did not run");
});

test("a test JVM, a Gradle test run or a pre-push hook anywhere counts as busy, by process id only", () => {
  const answers = { "Gradle Test Executor": "123\n456\n", "[.]githooks/pre-push": "", "gradle-wrapper[.]jar.* (test|playAutotest)( |$)": "789\n" };
  deepStrictEqual(busyProcesses((p) => answers[p]), ["a test JVM (pid 123)", "a test JVM (pid 456)", "a Gradle test run (pid 789)"]);
  deepStrictEqual(busyProcesses(() => ""), []);
});

const stubEnv = (dir, { busy }) => {
  const bin = join(dir, "bin");
  mkdirSync(bin, { recursive: true });
  writeFileSync(join(bin, "pgrep"), busy ? '#!/bin/sh\ncase "$*" in *"Test Executor"*) echo 4242;; esac\n' : "#!/bin/sh\nexit 1\n");
  writeFileSync(join(bin, "jfrconv"), "#!/bin/sh\nexit 0\n");
  for (const f of ["pgrep", "jfrconv"]) chmodSync(join(bin, f), 0o755);
  writeFileSync(join(dir, "libasyncProfiler.dylib"), "");
  return { ...process.env, PATH: `${bin}:${process.env.PATH}`, ASYNC_PROFILER_LIB: join(dir, "libasyncProfiler.dylib") };
};

const git = (cwd, ...args) => {
  const r = spawnSync("git", ["-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false", ...args],
    { cwd, encoding: "utf8" });
  strictEqual(r.status, 0, r.stderr);
  return r.stdout.trim();
};

/** A repository of the test's own: other sessions change this clone's worktrees while a test runs. */
const repository = (dir) => {
  const main = join(dir, "repo");
  mkdirSync(join(main, "test"), { recursive: true });
  writeFileSync(join(main, "test", "FooTest.java"), "class FooTest {}\n");
  writeFileSync(join(main, "gradlew"), "#!/bin/sh\ngit rev-parse HEAD > \"$PROFILED\"\n");
  chmodSync(join(main, "gradlew"), 0o755);
  git(main, "init", "-q");
  git(main, "add", ".");
  git(main, "commit", "-q", "-m", "main");
  return main;
};

test("it refuses while another test run uses the CPU, and makes no worktree", () => tmp((dir) => {
  const main = repository(dir);
  deepStrictEqual(run(["--classes", "FooTest"], stubEnv(dir, { busy: true }), main),
    { code: 2, lines: ["Another test run is using the CPU, so a profile now would measure it too:", "  a test JVM (pid 4242)"] });
  // The folder a worktree goes in outlives it, so this also sees one made and removed again.
  strictEqual(existsSync(join(main, ".claude")), false);
}));

test("it refuses without the profiler, an unknown class or bad arguments, before making anything", () => tmp((dir) => {
  const env = stubEnv(dir, { busy: false });
  deepStrictEqual(run([], { ...env, ASYNC_PROFILER_LIB: join(dir, "missing.dylib") }, ROOT),
    { code: 2, lines: [`no async-profiler library at ${join(dir, "missing.dylib")}: install async-profiler, or set ASYNC_PROFILER_LIB`] });
  deepStrictEqual(run([], { ...env, JFRCONV: join(dir, "no-jfrconv") }, ROOT),
    { code: 2, lines: [`${join(dir, "no-jfrconv")} is not on PATH: it comes with async-profiler, or set JFRCONV`] });
  deepStrictEqual(run(["--classes", "NoSuchTest"], env, ROOT), { code: 2, lines: [`no test class NoSuchTest in ${join(ROOT, "test")}`] });
  for (const args of [["--classes"], ["--classes", "a.b"], ["--top", "0"], ["--other"]]) {
    deepStrictEqual(run(args, env, ROOT), { code: 2, lines: ["give [--classes A,B] [--top n] [--out dir]"] }, args.join(" "));
  }
}));

test("called from a worktree, it profiles the commit checked out there and not the main checkout's", () => tmp((dir) => {
  const main = repository(dir);
  const ticket = join(dir, "ticket");
  git(main, "worktree", "add", "-q", "-b", "ticket", ticket);
  git(ticket, "commit", "-q", "--allow-empty", "-m", "the ticket's change");

  const profiled = join(dir, "profiled");
  run(["--classes", "FooTest", "--out", join(dir, "out")], { ...stubEnv(dir, { busy: false }), PROFILED: profiled }, ticket);

  strictEqual(readFileSync(profiled, "utf8").trim(), git(ticket, "rev-parse", "HEAD"));
  deepStrictEqual(readdirSync(join(main, ".claude", "worktrees")), []);
}));
