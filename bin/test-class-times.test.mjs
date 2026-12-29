// node --test bin/test-class-times.test.mjs
// The CLI runs against a local HTTP stub of Jenkins, so no test reaches the real one or reads ~/.claude.json.

import { deepStrictEqual, strictEqual } from "node:assert";
import { spawn, spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { withJenkins } from "./jenkins-stub.mjs";
import { anyFlag, classTests, classTimes, compare, comparisonBuilds, fixtureGroups, flagged, reportLines, run, slowest, THRESHOLDS, versionOf } from "./test-class-times.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const SHA = "a".repeat(40);
const sha = (n) => n.toString(16).padStart(40, "0");
const green = (number, label, commit = sha(number)) => ({ number, result: "SUCCESS", building: false, displayName: label, description: `tested ${commit}` });
const times = (entries) => new Map(Object.entries(entries));

test("an rc label names its version, and anything else names none", () => {
  strictEqual(versionOf("v1.1.5-rc.3"), "v1.1.5");
  strictEqual(versionOf("v10.0.12-rc.1"), "v10.0.12");
  for (const label of ["v1.1.5", "#7", "candidate abc", "", null, undefined]) strictEqual(versionOf(label), null, String(label));
});

test("the release is compared with the five newest and the three oldest green candidates of earlier versions", () => {
  const target = green(90, "v1.2.0-rc.2", SHA);
  const builds = [
    { number: 91, result: null, building: true, displayName: "v1.2.1-rc.1", description: null },
    target,
    { number: 89, result: "FAILURE", building: false, displayName: "v1.2.0-rc.1", description: null },
    green(88, "v1.2.0-rc.0"),
    ...[80, 70, 60, 50, 40, 30, 20].map((n, i) => green(n, `v1.1.${9 - i}-rc.1`)),
    { number: 15, result: "SUCCESS", building: false, displayName: "v1.0.9-rc.1", description: null },
  ];
  const picked = comparisonBuilds(builds, SHA);
  strictEqual(picked.target, target);
  deepStrictEqual(picked.recent.map((b) => b.number), [80, 70, 60, 50, 40]);
  deepStrictEqual(picked.oldest.map((b) => b.number), [40, 30, 20]);
  strictEqual(comparisonBuilds(builds, "b".repeat(40)), null);
  deepStrictEqual(comparisonBuilds([target], SHA), { target, recent: [], oldest: [] });
});

test("only backend classes count: the frontend's suites are file names", () => {
  deepStrictEqual(classTimes({ suites: [{ name: "ApiChatControllerTest", duration: 38.9 }, { name: "test_chat.test.ts", duration: 4 },
    { name: "Foo$Bar", duration: 1 }] }), times({ ApiChatControllerTest: 38.9, Foo$Bar: 1 }));
  deepStrictEqual(classTimes(null), new Map());
});

test("a class is slower at 1.5 times and 5 s above its median, and not short of either", () => {
  const before = [times({ A: 10, B: 10, C: 2, D: 2, E: 8 }), times({ A: 10, B: 10, C: 2, D: 2, E: 12 })];
  const result = compare(times({ A: 15, B: 14.9, C: 6.9, D: 7, E: 15 }), before);
  deepStrictEqual(result.slower, [{ name: "A", before: 10, now: 15 }, { name: "D", before: 2, now: 7 }, { name: "E", before: 10, now: 15 }]);
  deepStrictEqual([result.both.classes, result.both.now.toFixed(1), result.both.before], [5, "58.8", 34]);
});

test("a new class is flagged from 15 s, and the median of an even count is the middle pair's mean", () => {
  const result = compare(times({ New: 15, Newer: 14.9, Old: 9 }), [times({ Old: 2 }), times({ Old: 4 }), times({ Old: 6 }), times({ Old: 100 })]);
  deepStrictEqual(result.added, [{ name: "New", now: 15 }]);
  deepStrictEqual(result.slower, []);
  strictEqual(result.both.before, 5);
});

test("growth of 15% over the oldest median flags a creep, and 14.9% does not", () => {
  const recent = { slower: [], added: [], both: { classes: 1, now: 115, before: 110 } };
  strictEqual(flagged(recent, { slower: [], added: [], both: { classes: 1, now: 115, before: 100 } }).crept, true);
  strictEqual(flagged(recent, { slower: [], added: [], both: { classes: 1, now: 114.9, before: 100 } }).crept, false);
  strictEqual(flagged(recent, null).crept, false);
});

test("a slowdown the recent median absorbed is still flagged against the oldest, once", () => {
  const recent = { slower: [{ name: "Jumped", before: 2, now: 20 }], added: [], both: { classes: 2, now: 40, before: 22 } };
  const oldest = { slower: [{ name: "Jumped", before: 2, now: 20 }, { name: "Lasting", before: 3, now: 20 }], added: [], both: { classes: 2, now: 40, before: 5 } };
  const f = flagged(recent, oldest);
  deepStrictEqual(f.jumped.map((c) => c.name), ["Jumped"]);
  deepStrictEqual(f.lasting.map((c) => c.name), ["Lasting"]);
});

/** Each class's tests as {@link classTests} reads them: a number is the seconds of one run, a list those of several. */
const testsOf = (classes) => new Map(Object.entries(classes).map(([name, tests]) => [name, new Map(Object.entries(tests)
  .map(([test, seconds]) => [test, [seconds].flat()])
  .map(([test, runs]) => [test, { runs: runs.length, seconds: runs.reduce((total, one) => total + one, 0) }]))]));
const compareTests = (now, before, nowTests, beforeTests, groups = []) =>
  compare(times(now), before.map(times), THRESHOLDS, groups, { target: testsOf(nowTests), baselines: beforeTests.map(testsOf) });

test("a report's tests are read by class, a parameterized one's runs together, and the frontend's left out", () => {
  const read = classTests({ suites: [
    { name: "ATest", duration: 4, cases: [{ name: "one()", duration: 1 }, { name: "[1] x", duration: 0.5 }, { name: "[1] x", duration: 1.5 }, { name: "untimed()" }] },
    { name: "test_x.test.ts", duration: 9, cases: [{ name: "a", duration: 9 }] },
    { name: "NoCases", duration: 2 }] });
  deepStrictEqual(read, testsOf({ ATest: { "one()": 1, "[1] x": [0.5, 1.5], "untimed()": 0 } }));
  deepStrictEqual(classTests(null), new Map());
});

test("a class that is longer through new tests alone grew and is not slower, and flags nothing", () => {
  // OrphanJvmSweepScriptTest's shape on v1.2.0's candidate.
  const result = compareTests({ Sweep: 21 }, [{ Sweep: 9 }, { Sweep: 9 }], { Sweep: { a: 3, b: 6, c: 3, d: 9 } }, [{ Sweep: { a: 3, b: 6 } }, { Sweep: { a: 3, b: 6 } }]);
  deepStrictEqual(result.slower, []);
  deepStrictEqual(result.grew, [{ name: "Sweep", before: 9, now: 21, fresh: { tests: 2, seconds: 12 } }]);
  const recent = { builds: [B(80, 9)], result };
  deepStrictEqual(reportLines(T, recent, null).slice(1), [
    "No class is slower by 1.5x and 5 s or more, and no new class takes 15 s or more.",
    "Longer than the recent median through new tests alone, so not slower: 1",
    "  Sweep: 9.0 s -> 21.0 s (2.3x), with 2 new tests taking 12.0 s",
    "Against the recent median: the 1 classes both ran took 21.0 s against 9.0 s (+133.3%).",
  ]);
  strictEqual(anyFlag(recent, null), false);
});

test("a class whose old tests got slower is flagged though it gained tests too, from 1.5 times and 5 s without them", () => {
  const before = [{ A: 10 }];
  const beforeTests = [{ A: { old: 10 } }];
  const slowed = compareTests({ A: 19 }, before, { A: { old: 15, added: 4 } }, beforeTests);
  deepStrictEqual(slowed.slower, [{ name: "A", before: 10, now: 19, fresh: { tests: 1, seconds: 4 } }]);
  deepStrictEqual(slowed.grew, []);
  deepStrictEqual(reportLines(T, { builds: [B(80, 9)], result: slowed }, null).slice(1, 3), [
    "Slower than the recent median by 1.5x and 5 s or more: 1",
    "  A: 10.0 s -> 19.0 s (1.9x), with 1 new test taking 4.0 s",
  ]);
  const short = compareTests({ A: 18.5 }, before, { A: { old: 14.5, added: 4 } }, beforeTests);
  deepStrictEqual([short.slower, short.grew.length], [[], 1]);
});

test("a slower setup is the class's own, whatever tests it gained", () => {
  const result = compareTests({ A: 20 }, [{ A: 4 }], { A: { old: 3, added: 1 } }, [{ A: { old: 3 } }]);
  deepStrictEqual(result.slower.map((c) => c.name), ["A"]);
});

test("a parameterized test's added runs are new, by their share of its time", () => {
  const result = compareTests({ A: 24 }, [{ A: 8 }], { A: { "[1] x": [6, 6, 6, 6] } }, [{ A: { "[1] x": [8] } }]);
  deepStrictEqual(result.slower, []);
  deepStrictEqual(result.grew[0].fresh, { tests: 3, seconds: 18 });
});

test("a build whose report names no tests is compared by the class's whole time", () => {
  const before = [{ A: 9 }];
  for (const [now, earlier] of [[{}, [{ A: { a: 9 } }]], [{ A: { a: 9, b: 12 } }, [{}]], [{}, []]]) {
    deepStrictEqual(compareTests({ A: 21 }, before, now, earlier).slower, [{ name: "A", before: 9, now: 21 }]);
  }
});

test("new tests that take 15 s in one class flag it, as a new class is, and 14.9 s do not", () => {
  const judged = (seconds) => ({ builds: [B(80, 9)], result: compareTests({ A: 1 + seconds, Steady: 200 }, [{ A: 1, Steady: 200 }], { A: { a: 1, b: seconds } }, [{ A: { a: 1 } }]) });
  strictEqual(anyFlag(judged(14.9), null), false);
  strictEqual(anyFlag(judged(15), null), true);
  strictEqual(reportLines(T, judged(15), null).at(-1), "To see where their time goes: /test-profile A");
});

test("classes sharing a fixture are judged together without the tests they gained", () => {
  const shared = { name: "Shared.FIXTURE", members: ["A", "B"], allowance: 6 };
  const result = compareTests({ A: 6, B: 13 }, [{ A: 6, B: 1 }], { A: { a: 6 }, B: { b: 1, c: 12 } }, [{ A: { a: 6 }, B: { b: 1 } }], [shared]);
  deepStrictEqual(result.slower, []);
  deepStrictEqual(result.grew.map((c) => [c.name, c.fresh]), [["B", { tests: 1, seconds: 12 }], ["Shared.FIXTURE", { tests: 1, seconds: 12 }]]);
});

const T = green(90, "v1.2.0-rc.2", SHA);
const B = (n, v) => green(n, `v1.1.${v}-rc.1`);

// The candidates of v1.1.8 (#87) and of the two builds before it, in seconds: each test JVM built
// ArchitectureTest.APP_CLASSES once, 3 to 5 s, for whichever of its 12 readers it ran first. WallClockDisciplineTest
// imports app/ itself, every time it runs.
const V118_TIMES = {
  84: times({ ArchitectureTest: 0.112, CapabilityRulesTest: 5.048, CredentialEncryptionConformanceTest: 4.095, EvalRunnerTest: 3.878,
    GuardedTierCallersTest: 0.141, H2MaintenanceTest: 6.611, PeriodicJobConformanceTest: 4.304, PrintBackendTest: 5.233,
    ReleaseSignatureTest: 0.085, ResourceLeakGateConformanceTest: 0.333, RestartNarratorTest: 13.227, UpgradeServiceTest: 0.095,
    WallClockDisciplineTest: 2.598 }),
  86: times({ ArchitectureTest: 3.703, CapabilityRulesTest: 4.958, CredentialEncryptionConformanceTest: 5.238, EvalRunnerTest: 4.012,
    GuardedTierCallersTest: 4.091, H2MaintenanceTest: 6.7, PeriodicJobConformanceTest: 3.997, PrintBackendTest: 0.35,
    ReleaseSignatureTest: 0.05, ResourceLeakGateConformanceTest: 0.321, RestartNarratorTest: 13.077, UpgradeServiceTest: 3.971,
    WallClockDisciplineTest: 2.552 }),
  87: times({ ArchitectureTest: 0.09, CapabilityRulesTest: 5.249, CredentialEncryptionConformanceTest: 3.94, EvalRunnerTest: 4.287,
    GuardedTierCallersTest: 0.121, H2MaintenanceTest: 7.356, PeriodicJobConformanceTest: 0.095, PrintBackendTest: 4.562,
    ReleaseSignatureTest: 3.618, ResourceLeakGateConformanceTest: 5.451, RestartNarratorTest: 13.04, UpgradeServiceTest: 4.207,
    WallClockDisciplineTest: 6.37 }),
};
const READERS = { name: "ArchitectureTest.APP_CLASSES", members: [...V118_TIMES[87].keys()].filter((name) => name !== "WallClockDisciplineTest"), allowance: 6 };

test("v1.1.8's import moving between the classes sharing it flags none of them once they are compared together", () => {
  const baselines = [V118_TIMES[84], V118_TIMES[86]];
  deepStrictEqual(compare(V118_TIMES[87], baselines).slower.map((c) => c.name), ["ResourceLeakGateConformanceTest"]);
  const result = compare(V118_TIMES[87], baselines, THRESHOLDS, [READERS]);
  deepStrictEqual(result.slower, []);
  deepStrictEqual(result.together.map((g) => [g.name, g.members, g.now.toFixed(3), g.before.toFixed(3)]),
    [["ArchitectureTest.APP_CLASSES", READERS.members, "52.016", "46.815"]]);
  deepStrictEqual([result.both.classes, result.both.now.toFixed(3), result.both.before.toFixed(3)], [13, "58.386", "49.390"]);
  const recent = { builds: [B(80, 9), B(70, 8)], result };
  deepStrictEqual(reportLines(T, recent, null), [
    "Test class times: candidate #90 (v1.2.0-rc.2) against the median of #80 (v1.1.9-rc.1), #70 (v1.1.8-rc.1).",
    "No class is slower by 1.5x and 5 s or more, and no new class takes 15 s or more.",
    "Against the recent median: the 13 classes both ran took 58.4 s against 49.4 s (+18.2%).",
    "Against the recent median: the 12 classes sharing ArchitectureTest.APP_CLASSES, which each test JVM builds once for whichever runs first, took 52.0 s together against 46.8 s (+11.1%).",
  ]);
  strictEqual(anyFlag(recent, null), false);
});

const withTestDir = async (files, body) => {
  const dir = mkdtempSync(join(tmpdir(), "test-class-times-src-"));
  try {
    for (const [file, source] of Object.entries(files)) writeFileSync(join(dir, file), source);
    await body(dir);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
};
const OWN_IMPORT = "class WallClockDisciplineTest { private static final JavaClasses APP_CLASSES = importAppClasses(); }";
const READ_IT = "class X { void t() { var c = ArchitectureTest.APP_CLASSES; } }";

test("one class sharing the import is flagged alone when it rises past what the import could add, which the group's sum hides", () => {
  const now = new Map(V118_TIMES[87]);
  now.set("RestartNarratorTest", 2 * V118_TIMES[87].get("RestartNarratorTest"));
  const result = compare(now, [V118_TIMES[84], V118_TIMES[86]], THRESHOLDS, [READERS]);
  deepStrictEqual(result.slower.map((c) => [c.name, c.members, c.before.toFixed(3), c.now.toFixed(3)]),
    [["RestartNarratorTest", undefined, "13.152", "26.080"]]);
  deepStrictEqual(result.together.map((g) => [g.now.toFixed(3), g.before.toFixed(3)]), [["65.056", "46.815"]]);
  const lines = reportLines(T, { builds: [B(80, 9)], result }, null);
  deepStrictEqual([...lines.slice(1, 3), lines.at(-1)], [
    "Slower than the recent median by 1.5x and 5 s or more: 1",
    "  RestartNarratorTest: 13.2 s -> 26.1 s (2.0x)",
    "To see where their time goes: /test-profile RestartNarratorTest",
  ]);
});

test("a class sharing a fixture is flagged alone from 1.5x and 5 s plus the fixture's allowance, and not short of either", () => {
  const shared = { name: "Shared.FIXTURE", members: ["A", "B", "C"], allowance: 6 };
  const before = [times({ A: 2, B: 20, C: 30 }), times({ A: 2, B: 20, C: 30 })];
  const past = compare(times({ A: 2, B: 31, C: 41 }), before, THRESHOLDS, [shared]);
  deepStrictEqual(past.slower, [{ name: "B", before: 20, now: 31 }]);
  deepStrictEqual(past.both, { classes: 3, now: 74, before: 52 });
  deepStrictEqual(compare(times({ A: 2, B: 30.5, C: 30 }), before, THRESHOLDS, [shared]).slower, []);
});

test("a test class joins the import's group by reading ArchitectureTest.APP_CLASSES, and leaves when it stops", async () => {
  await withTestDir({
    "ArchitectureTest.java": "class ArchitectureTest { static final JavaClasses APP_CLASSES = importAppClasses(); }",
    "Reader.java": READ_IT,
    "Commented.java": "// reads ArchitectureTest.APP_CLASSES? no\n/* ArchitectureTest.APP_CLASSES */ class Commented {}",
    "Linked.java": "/** {@link ArchitectureTest#APP_CLASSES} */ class Linked {}",
    "WallClockDisciplineTest.java": OWN_IMPORT,
    "Other.java": "class Other {}",
    "notes.txt": "ArchitectureTest.APP_CLASSES",
  }, (dir) => {
    deepStrictEqual(fixtureGroups(dir), [{ name: "ArchitectureTest.APP_CLASSES", members: ["ArchitectureTest", "Reader"], allowance: 6 }]);
    writeFileSync(join(dir, "Later.java"), READ_IT);
    writeFileSync(join(dir, "Reader.java"), "class Reader {}");
    deepStrictEqual(fixtureGroups(dir), [{ name: "ArchitectureTest.APP_CLASSES", members: ["ArchitectureTest", "Later"], allowance: 6 }]);
  });
  await withTestDir({ "Other.java": "class Other {}" }, (dir) => deepStrictEqual(fixtureGroups(dir), []));
  deepStrictEqual(fixtureGroups(join(tmpdir(), "no-such-test-dir-jf1000")), []);
});

const SHARED = { name: "Shared.FIXTURE", members: ["A", "B", "Gone"], allowance: 6 };
const UNRUN = { name: "Unrun.FIXTURE", members: ["X"], allowance: 6 };
const SHARED_BEFORE = [times({ A: 6, B: 1, C: 2, Gone: 1 }), times({ A: 6, B: 1, C: 2 })];

test("a cost moving from one class sharing a fixture to another flags neither", () => {
  const now = times({ A: 1, B: 6.5, C: 2 });
  deepStrictEqual(compare(now, SHARED_BEFORE).slower, [{ name: "B", before: 1, now: 6.5 }]);
  const result = compare(now, SHARED_BEFORE, THRESHOLDS, [SHARED, UNRUN]);
  deepStrictEqual(result.slower, []);
  deepStrictEqual(result.together, [{ name: "Shared.FIXTURE", members: ["A", "B"], before: 7.5, now: 7.5 }]);
});

test("the classes sharing a fixture are flagged together when their sum rises, and a class outside it alone", () => {
  const result = compare(times({ A: 9, B: 7, C: 9 }), SHARED_BEFORE, THRESHOLDS, [SHARED, UNRUN]);
  deepStrictEqual(result.slower, [{ name: "Shared.FIXTURE", members: ["A", "B"], before: 7.5, now: 16 }, { name: "C", before: 2, now: 9 }]);
  deepStrictEqual(result.both, { classes: 3, now: 25, before: 9.5 });
  const recent = { builds: [B(80, 9)], result };
  deepStrictEqual(reportLines(T, recent, null), [
    "Test class times: candidate #90 (v1.2.0-rc.2) against the median of #80 (v1.1.9-rc.1).",
    "Slower than the recent median by 1.5x and 5 s or more: 2",
    "  The 2 classes sharing Shared.FIXTURE, together: 7.5 s -> 16.0 s (2.1x)",
    "  C: 2.0 s -> 9.0 s (4.5x)",
    "Against the recent median: the 3 classes both ran took 25.0 s against 9.5 s (+163.2%).",
    "Against the recent median: the 2 classes sharing Shared.FIXTURE, which each test JVM builds once for whichever runs first, took 16.0 s together against 7.5 s (+113.3%).",
    "To see where their time goes: /test-profile A,B,C",
  ]);
  strictEqual(anyFlag(recent, null), true);
});

test("classes sharing a fixture that no earlier candidate ran are flagged together from 15 s, as a new class is", () => {
  const before = [times({ C: 1 })];
  const shared = { name: "Shared.FIXTURE", members: ["A", "B"], allowance: 6 };
  deepStrictEqual(compare(times({ A: 8, B: 6.9, C: 1 }), before, THRESHOLDS, [shared]).added, []);
  const result = compare(times({ A: 8, B: 7, C: 1 }), before, THRESHOLDS, [shared]);
  deepStrictEqual(result.added, [{ name: "Shared.FIXTURE", members: ["A", "B"], now: 15 }]);
  const lines = reportLines(T, { builds: [B(80, 9)], result }, null);
  deepStrictEqual([...lines.slice(1, 3), lines.at(-1)], [
    "New classes taking 15 s or more: 1",
    "  The 2 classes sharing Shared.FIXTURE, together: 15.0 s",
    "To see where their time goes: /test-profile A,B",
  ]);
});

test("the report says so when there is nothing to compare with, and flags nothing", () => {
  const recent = { builds: [], result: compare(times({ A: 100 }), []) };
  deepStrictEqual(reportLines(T, recent, null), ["Test class times: no green candidate of an earlier version to compare candidate #90 (v1.2.0-rc.2) with, so nothing is flagged."]);
  strictEqual(anyFlag(recent, null), false);
});

test("a report with nothing flagged gives both totals", () => {
  const recent = { builds: [B(80, 9), B(70, 8)], result: compare(times({ A: 10, B: 20 }), [times({ A: 10, B: 19 })]) };
  const oldest = { builds: [B(70, 8)], result: compare(times({ A: 10, B: 20 }), [times({ A: 9, B: 19 })]) };
  deepStrictEqual(reportLines(T, recent, oldest), [
    "Test class times: candidate #90 (v1.2.0-rc.2) against the median of #80 (v1.1.9-rc.1), #70 (v1.1.8-rc.1), and of the oldest candidates among the last 20 builds, #70 (v1.1.8-rc.1).",
    "No class is slower by 1.5x and 5 s or more, and no new class takes 15 s or more.",
    "Against the recent median: the 2 classes both ran took 30.0 s against 29.0 s (+3.4%).",
    "Against the oldest median: the 2 classes both ran took 30.0 s against 28.0 s (+7.1%).",
  ]);
  strictEqual(anyFlag(recent, oldest), false);
});

test("a report lists each kind of flag and the classes to profile", () => {
  const now = times({ Jumped: 20, Lasting: 20, New: 30, Steady: 100 });
  const recent = { builds: [B(80, 9)], result: compare(now, [times({ Jumped: 2, Lasting: 20, Steady: 100 })]) };
  const oldest = { builds: [B(70, 8)], result: compare(now, [times({ Jumped: 2, Lasting: 4, Steady: 50 })]) };
  deepStrictEqual(reportLines(T, recent, oldest), [
    "Test class times: candidate #90 (v1.2.0-rc.2) against the median of #80 (v1.1.9-rc.1), and of the oldest candidates among the last 20 builds, #70 (v1.1.8-rc.1).",
    "Slower than the recent median by 1.5x and 5 s or more: 1",
    "  Jumped: 2.0 s -> 20.0 s (10.0x)",
    "Slower than the oldest median by 1.5x and 5 s or more, still unfixed: 2",
    "  Steady: 50.0 s -> 100.0 s (2.0x)",
    "  Lasting: 4.0 s -> 20.0 s (5.0x)",
    "New classes taking 15 s or more: 1",
    "  New: 30.0 s",
    "Against the recent median: the 3 classes both ran took 140.0 s against 122.0 s (+14.8%).",
    "Against the oldest median: the 3 classes both ran took 140.0 s against 56.0 s (+150.0%), past the 15% that flags a creep across the suite.",
    "To see where their time goes: /test-profile Jumped,Steady,Lasting,New",
  ]);
  strictEqual(anyFlag(recent, oldest), true);
});

test("a creep alone points at the whole suite", () => {
  const recent = { builds: [B(80, 9)], result: compare(times({ A: 12 }), [times({ A: 11 })]) };
  const oldest = { builds: [B(70, 8)], result: compare(times({ A: 12 }), [times({ A: 10 })]) };
  deepStrictEqual(reportLines(T, recent, oldest).slice(-2), [
    "Against the oldest median: the 1 classes both ran took 12.0 s against 10.0 s (+20.0%), past the 15% that flags a creep across the suite.",
    "To see where the suite's time goes: /test-profile",
  ]);
  strictEqual(anyFlag(recent, oldest), true);
});

test("the slowest classes come first, ties by name", () => {
  const t = times({ B: 5, A: 5, C: 9, D: 1 });
  deepStrictEqual(slowest(t, 3), ["C", "A", "B"]);
  deepStrictEqual(slowest(t, 9), ["C", "A", "B", "D"]);
});

const LIST = "/job/JClaw-candidate/api/json";
const report = (n) => `/job/JClaw-candidate/${n}/testReport/api/json`;
const suites = (entries) => ({ suites: Object.entries(entries).map(([name, duration]) => ({ name, duration })) });
const builds = [T, ...[80, 70, 60, 50, 40, 30].map((n, i) => B(n, 9 - i))];

test("compare reads the candidate and its baselines from Jenkins, skipping a build whose report is gone", async () => {
  const routes = { [LIST]: { builds }, [report(90)]: suites({ Slow: 30, Same: 10, "test_x.test.ts": 99 }) };
  for (const n of [80, 70, 60, 50]) routes[report(n)] = suites({ Slow: 3, Same: 10 });
  routes[report(30)] = suites({ Slow: 3, Same: 10 });
  await withJenkins(routes, async ({ config, seen }) => {
    const result = await run(["compare", SHA], config);
    strictEqual(result.code, 1);
    deepStrictEqual(result.lines.slice(0, 3), [
      "Test class times: candidate #90 (v1.2.0-rc.2) against the median of #80 (v1.1.9-rc.1), #70 (v1.1.8-rc.1), #60 (v1.1.7-rc.1), #50 (v1.1.6-rc.1), and of the oldest candidates among the last 20 builds, #50 (v1.1.6-rc.1), #30 (v1.1.4-rc.1).",
      "Slower than the recent median by 1.5x and 5 s or more: 1",
      "  Slow: 3.0 s -> 30.0 s (10.0x)",
    ]);
    strictEqual(seen.some((url) => url.startsWith(`${report(40)}?`)), true);
  });
});

test("compare reads each test's time from Jenkins, so a class that gained tests is no slowdown", async () => {
  const withCases = (name, tests) => ({ suites: [{ name, duration: Object.values(tests).reduce((total, one) => total + one, 0),
    cases: Object.entries(tests).map(([test, duration]) => ({ className: name, name: test, duration, status: "PASSED" })) }] });
  const routes = { [LIST]: { builds: [T, B(80, 9)] }, [report(90)]: withCases("A", { a: 9, b: 12 }), [report(80)]: withCases("A", { a: 9 }) };
  await withJenkins(routes, async ({ config }) => {
    const { code, lines } = await run(["compare", SHA], config);
    strictEqual(code, 0);
    strictEqual(lines[3], "  A: 9.0 s -> 21.0 s (2.3x), with 1 new test taking 12.0 s");
  });
});

test("compare sets a release against the 20 newest builds alone, however many more Jenkins keeps", async () => {
  const listed = [T, ...Array.from({ length: 24 }, (_, i) => B(89 - i, 60 - i))];
  const routes = { [LIST]: { builds: listed } };
  for (const { number } of listed) routes[report(number)] = suites({ A: number === 90 ? 30 : number < 71 ? 1 : 28 });
  await withJenkins(routes, async ({ config }) => {
    const { code, lines } = await run(["compare", SHA], config);
    strictEqual(lines[0], "Test class times: candidate #90 (v1.2.0-rc.2) against the median of #89 (v1.1.60-rc.1), #88 (v1.1.59-rc.1), #87 (v1.1.58-rc.1), #86 (v1.1.57-rc.1), #85 (v1.1.56-rc.1), and of the oldest candidates among the last 20 builds, #73 (v1.1.44-rc.1), #72 (v1.1.43-rc.1), #71 (v1.1.42-rc.1).");
    strictEqual(code, 0);
  });
});

test("compare groups the readers it finds in the test sources, and without them flags the one that carried the import", async () => {
  const routes = { [LIST]: { builds: [T, B(80, 9), B(70, 8)] } };
  for (const [n, build] of [[90, 87], [80, 84], [70, 86]]) routes[report(n)] = suites(Object.fromEntries(V118_TIMES[build]));
  const sources = Object.fromEntries(READERS.members.map((name) => [`${name}.java`,
    name === "ArchitectureTest" ? "class ArchitectureTest { static final JavaClasses APP_CLASSES = importAppClasses(); }" : READ_IT]));
  sources["WallClockDisciplineTest.java"] = OWN_IMPORT;
  await withJenkins(routes, async ({ config }) => {
    await withTestDir(sources, async (dir) => {
      const result = await run(["compare", SHA], config, dir);
      strictEqual(result.code, 0);
      strictEqual(result.lines.at(-1), "Against the recent median: the 12 classes sharing ArchitectureTest.APP_CLASSES, which each test JVM builds once for whichever runs first, took 52.0 s together against 46.8 s (+11.1%).");
    });
    await withTestDir({}, async (dir) => {
      const result = await run(["compare", SHA], config, dir);
      strictEqual(result.code, 1);
      deepStrictEqual(result.lines.slice(1, 3), ["Slower than the recent median by 1.5x and 5 s or more: 1", "  ResourceLeakGateConformanceTest: 0.3 s -> 5.5 s (16.7x)"]);
    });
  });
});

test("compare exits 0 when nothing is flagged", async () => {
  const routes = { [LIST]: { builds: [T, B(80, 9)] }, [report(90)]: suites({ A: 10 }), [report(80)]: suites({ A: 10 }) };
  await withJenkins(routes, async ({ config }) => {
    deepStrictEqual(await run(["compare", SHA], config), { code: 0, lines: [
      "Test class times: candidate #90 (v1.2.0-rc.2) against the median of #80 (v1.1.9-rc.1).",
      "No class is slower by 1.5x and 5 s or more, and no new class takes 15 s or more.",
      "Against the recent median: the 1 classes both ran took 10.0 s against 10.0 s (+0.0%).",
    ] });
  });
});

test("compare exits 2 when no green candidate tested the commit, its report is gone, or Jenkins refuses", async () => {
  await withJenkins({ [LIST]: { builds } }, async ({ config }) => {
    deepStrictEqual(await run(["compare", "b".repeat(40)], config), { code: 2, lines: [`no green JClaw-candidate build tested ${"b".repeat(40)}`] });
    deepStrictEqual(await run(["compare", SHA], config), { code: 2, lines: ["candidate #90 (v1.2.0-rc.2) has no test report"] });
  });
  await withJenkins({ [LIST]: 403 }, async ({ config }) => {
    deepStrictEqual(await run(["compare", SHA], config), { code: 2, lines: ["Jenkins could not be asked: Jenkins answered 403 for /job/JClaw-candidate/api/json"] });
  });
});

test("slowest names the latest green candidate's slowest backend classes", async () => {
  const routes = { [LIST]: { builds: [{ ...T, result: "FAILURE" }, B(80, 9)] }, [report(80)]: suites({ A: 1, B: 9, C: 5, "x.test.ts": 50 }) };
  await withJenkins(routes, async ({ config }) => {
    deepStrictEqual(await run(["slowest", "2"], config), { code: 0, lines: ["B,C"] });
    deepStrictEqual(await run(["slowest"], config), { code: 0, lines: ["B,C,A"] });
  });
});

test("bad arguments and a config without Jenkins exit 2 before asking anything", async () => {
  for (const args of [[], ["compare"], ["compare", "abc"], ["slowest", "0"], ["slowest", "x"], ["other"]]) {
    deepStrictEqual(await run(args, "/nonexistent"), { code: 2, lines: ["give compare <full sha>, or slowest [count]"] }, args.join(" "));
  }
  deepStrictEqual(await run(["slowest"], "/nonexistent"), { code: 2, lines: ["no jenkins MCP server with an Authorization header in /nonexistent"] });
});

test("the CLI prints a report on stdout and exits with its code", async () => {
  const routes = { [LIST]: { builds: [T, B(80, 9)] }, [report(90)]: suites({ A: 10 }), [report(80)]: suites({ A: 10 }) };
  await withJenkins(routes, async ({ config }) => {
    const cli = await new Promise((settle) => {
      const child = spawn(process.execPath, [join(ROOT, "bin", "test-class-times.mjs"), "compare", SHA], { env: { ...process.env, JCLAW_CLAUDE_JSON: config } });
      let out = "";
      child.stdout.on("data", (d) => { out += d; });
      child.on("close", (code) => settle({ code, out }));
    });
    strictEqual(cli.code, 0);
    strictEqual(cli.out.split("\n")[0], "Test class times: candidate #90 (v1.2.0-rc.2) against the median of #80 (v1.1.9-rc.1).");
  });
  const bad = spawnSync(process.execPath, [join(ROOT, "bin", "test-class-times.mjs")], { encoding: "utf8" });
  strictEqual(bad.status, 2);
  strictEqual(bad.stderr, "give compare <full sha>, or slowest [count]\n");
});

test("a reader that falls behind still gets every class name, past the 64 KB a pipe holds", async () => {
  const names = Array.from({ length: 5000 }, (_, i) => `SomeLongerClassName${i}Test`);
  const routes = { [LIST]: { builds: [B(80, 9)] }, [report(80)]: suites(Object.fromEntries(names.map((name, i) => [name, 5000 - i]))) };
  await withJenkins(routes, async ({ config }) => {
    // One byte once the script has written, then a pause: a script that calls process.exit is gone by then (JF-1653).
    const late = await new Promise((settle) => {
      const child = spawn("/bin/bash", ["-c", 'set -o pipefail; "$@" | { dd bs=1 count=1 2>/dev/null; sleep 0.5; cat; }', "bash",
        process.execPath, join(ROOT, "bin", "test-class-times.mjs"), "slowest", "5000"], { env: { ...process.env, JCLAW_CLAUDE_JSON: config } });
      let out = "";
      child.stdout.on("data", (d) => { out += d; });
      child.on("close", (code) => settle({ code, out }));
    });
    deepStrictEqual(late, { code: 0, out: `${names.join(",")}\n` });
  });
});

test("the thresholds are the measured ones", () => {
  deepStrictEqual(THRESHOLDS, { ratio: 1.5, seconds: 5, newSeconds: 15, totalShare: 0.15 });
});
