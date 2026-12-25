// node --test bin/flaky-report.test.mjs
// flaky-report.fixture.json holds what Jenkins published of three candidates that failed (#103, #107, #112) and of the
// one after each, cut to the class that failed. The reports are made from a stub Jenkins serving them, a scratch git
// repository and classes javac compiles there.

import { deepStrictEqual, strictEqual } from "node:assert";
import { spawn, spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { after, before, test } from "node:test";
import { fileURLToPath } from "node:url";

import { backendCause, bugSummary, DEFAULT_BUILDS, frontendCause, outcomeOf, outcomesByClass, run } from "./flaky-report.mjs";
import { withJenkins } from "./jenkins-stub.mjs";

const BIN = dirname(fileURLToPath(import.meta.url));
const RECORDED = JSON.parse(readFileSync(join(BIN, "flaky-report.fixture.json"), "utf8"));
const JOB = "/job/JClaw-candidate";
const env = { ...process.env, GIT_CONFIG_GLOBAL: "/dev/null", GIT_CONFIG_NOSYSTEM: "1" };

const JAVA = {
  "app/services/Rows.java": "package services; public class Rows { public static int n() { return Marks.n(); } }",
  "app/services/Marks.java": "package services; public class Marks { public static int n() { return Clocks.n(); } }",
  "app/services/Clocks.java": "package services; public class Clocks { public static int n() { return 1; } }",
  "app/services/Unrelated.java": "package services; public class Unrelated { }",
  "test/ApiConversationsWaitingTest.java": "public class ApiConversationsWaitingTest { int n = services.Rows.n(); }",
  "test/ArchitectureTest.java": "public class ArchitectureTest { static final Object APP_CLASSES = new Object(); }",
  "test/GuardedTierCallersTest.java": "public class GuardedTierCallersTest { Object classes = ArchitectureTest.APP_CLASSES; }",
  "test/DangerousActionGateTest.java": "public class DangerousActionGateTest { }",
};
const OTHER = {
  ".gitignore": "build/\n",
  "conf/routes": "GET /api/status ApiController.status\n",
  "conf/application.conf": "application.version=1.1.14\n",
  "frontend/test/setup.ts": "export {}\n",
  "frontend/test/agents.flows.test.ts": "export {}\n",
  "frontend/test/mcp-servers.page.test.ts": "export {}\n",
};

let root;
let base;

function git(...args) {
  const r = spawnSync("/usr/bin/git", args, { cwd: root, env, encoding: "utf8" });
  strictEqual(r.status, 0, r.stderr);
  return r.stdout.trim();
}

function write(files) {
  for (const [path, text] of Object.entries(files)) {
    mkdirSync(dirname(join(root, path)), { recursive: true });
    writeFileSync(join(root, path), text);
  }
}

/** A commit of {@code files} over {@code parent}, on no branch, as a candidate's is; the working tree goes back to main. */
function commit(parent, files, message = "a change") {
  git("checkout", "-q", "--detach", parent);
  write(files);
  git("add", "-A");
  git("commit", "-q", "--allow-empty", "-m", message);
  const sha = git("rev-parse", "HEAD");
  git("checkout", "-q", "main");
  return sha;
}

const release = (parent, message = "Release v1.1.15") => commit(parent, { "conf/application.conf": "application.version=1.1.15\n" }, message);

before(() => {
  root = mkdtempSync(join(tmpdir(), "flaky-report-"));
  git("init", "-q", "-b", "main");
  for (const [k, v] of [["user.name", "t"], ["user.email", "t@example.invalid"], ["commit.gpgsign", "false"]]) git("config", k, v);
  write({ ...JAVA, ...OTHER });
  git("add", "-A");
  git("commit", "-q", "-m", "base");
  base = git("rev-parse", "HEAD");
  for (const tree of ["app", "test"]) {
    const out = join(root, "build", "classes", "java", tree === "app" ? "main" : "test");
    mkdirSync(out, { recursive: true });
    const sources = Object.keys(JAVA).filter((p) => p.startsWith(`${tree}/`)).map((p) => join(root, p));
    const r = spawnSync("javac", ["-d", out, "-cp", join(root, "build", "classes", "java", "main"), ...sources], { encoding: "utf8" });
    strictEqual(r.status, 0, r.stderr);
  }
});
after(() => rmSync(root, { recursive: true, force: true }));

const failures = (report) => report.suites.flatMap((s) => s.cases).filter((c) => c.status === "FAILED").length;

/** The routes of a job whose builds are {@code builds}, newest first, each {number, label, sha, report}. */
function jenkins(builds) {
  const routes = { [`${JOB}/api/json`]: { builds: builds.map(({ number, label, sha, report, building = false }) => {
    const failCount = report && failures(report);
    const green = report && !failCount;
    return { number, result: green ? "SUCCESS" : "FAILURE", building, displayName: label ?? `#${number}`,
      description: green && sha ? `tested ${sha}` : null,
      actions: [{}, ...(sha ? [{ lastBuiltRevision: { SHA1: sha } }] : []), {}, ...(report ? [{ failCount }] : [])] };
  }) } };
  for (const { number, report } of builds) if (report) routes[`${JOB}/${number}/testReport/api/json`] = report;
  return routes;
}

/** The report's lines on {@code builds}, which must come with exit code 0. */
async function reportOn(builds, args = []) {
  let lines;
  await withJenkins(jenkins(builds), async ({ config }) => {
    const result = await run(args, config, root);
    strictEqual(result.code, 0, result.lines.join("\n"));
    ({ lines } = result);
  });
  return lines;
}

const one = (className, name, status, errorDetails = null) => ({ suites: [{ name: className, duration: 1, cases: [{ className, name, status, errorDetails, errorStackTrace: null }] }] });
const short = (sha) => sha.slice(0, 12);

const CERTAIN = "Certain flakes, which failed in one build and passed in another of the same git tree";
const SUSPECTED = "Suspected flakes, which failed in one build and passed in the next with no change between them that reaches the test";
const CHANGED = "Not counted as flakes, since a change between the failure and the pass reaches the test";
const PERHAPS = "Perhaps flakes, which failed, passed and failed again but were not judged flakes twice";
const BUGS = "Bug summaries to file, one for each test that flaked in two or more builds:";
const WAITING = "org.opentest4j.AssertionFailedError: expected: <1 until 2026-12-21T09:05:00Z> but was: <none>";
const WAITING_TESTS = ["aSelfEditRequestMarksItsOwnRowAloneUntilTheOperatorDeclinesIt()",
  "aWaitingRowIsMarkedInItsLinkedGroupAndAmongTheUnlinkedRunningRows()", "stoppingTheTurnTakesTheMarkOffBothKinds()"]
  .map((name) => `ApiConversationsWaitingTest.${name}`);

test("three recorded candidates: a flake no change reached is suspected, and the two a fix reached are not", async () => {
  const failed103 = release(base);
  const pinned = commit(base, { "test/GuardedTierCallersTest.java": `${JAVA["test/GuardedTierCallersTest.java"]} // pinned` });
  const passed104 = release(pinned);
  const failed107 = release(pinned);
  const unmounted = commit(pinned, { "frontend/test/agents.flows.test.ts": "export { }\n", "frontend/test/setup.ts": "export { }\n" });
  const passed108 = release(unmounted);
  const failed112 = release(unmounted);
  const putBack = commit(unmounted, { "test/DangerousActionGateTest.java": `${JAVA["test/DangerousActionGateTest.java"]} // puts it back` });
  const passed113 = release(putBack);
  const lines = await reportOn([
    { number: 113, label: "v1.1.15-rc.5", sha: passed113, report: RECORDED[113] },
    { number: 112, label: "v1.1.15-rc.4", sha: failed112, report: RECORDED[112] },
    { number: 108, label: "v1.1.14-rc.3", sha: passed108, report: RECORDED[108] },
    { number: 107, label: "v1.1.14-rc.2", sha: failed107, report: RECORDED[107] },
    { number: 104, label: "v1.1.13-rc.2", sha: passed104, report: RECORDED[104] },
    { number: 103, label: "v1.1.13-rc.1", sha: failed103, report: RECORDED[103] },
  ]);
  deepStrictEqual(lines, [
    "Flaky tests in the last 6 finished builds of JClaw-candidate, #103 to #113. Tests failed in 3: #103, #107, #112.",
    "",
    `${CERTAIN}: none`,
    "",
    `${SUSPECTED}: 3`,
    ...WAITING_TESTS.flatMap((label) => [
      `  ${label}: failed in 1 build, #112`,
      `    #112 (v1.1.15-rc.4): ${WAITING}`,
      `      passed in #113 (v1.1.15-rc.5); checked ${short(failed112)}..${short(passed113)}: 1 file changed, none reaching the test`,
    ]),
    "",
    `${CHANGED}: 2`,
    "  GuardedTierCallersTest.theMethodsThatDialAChosenAddressUseTheGuardedTier(): failed in 1 build, #103",
    `    #103 (v1.1.13-rc.1): ${RECORDED[103].suites[0].cases[1].errorDetails.slice(0, 299)}…`,
    `      passed in #104 (v1.1.13-rc.2); checked ${short(failed103)}..${short(passed104)}: its class changed`,
    "  test/mcp-servers.page.test.ts > MCP servers page — a failed Test says why on the server's row (JF-1232) > starts no clear timer for an answer that lands after the page is gone: failed in 1 build, #107",
    "    #107 (v1.1.14-rc.2): expected 1 to be +0 // Object.is equality",
    `      passed in #108 (v1.1.14-rc.3); checked ${short(failed107)}..${short(passed108)}: frontend/test/setup.ts changed`,
  ]);
});

test("a test that failed and passed on one git tree is a certain flake, whichever came first and whatever the commit", async () => {
  const first = release(base, "Release v1.1.15");
  const second = release(base, "Release v1.1.15, made again");
  strictEqual(first === second, false);
  const passed = { sha: first, report: RECORDED[113] };
  const failed = { sha: second, report: RECORDED[112] };
  for (const [newer, older, failedIn, passedIn] of [[passed, failed, 112, 113], [failed, passed, 113, 112]]) {
    const lines = await reportOn([{ number: 113, ...newer }, { number: 112, ...older }]);
    deepStrictEqual(lines.slice(2), [
      `${CERTAIN}: 3`,
      ...WAITING_TESTS.flatMap((label) => [`  ${label}: failed in 1 build, #${failedIn}`, `    #${failedIn}: ${WAITING}`, `      passed in #${passedIn}, the same tree`]),
      "",
      `${SUSPECTED}: none`,
    ]);
  }
});

test("a test that failed on every build of a commit is no flake, and the fix that then landed is named", async () => {
  const failed = release(base);
  const fix = commit(base, { "app/services/Clocks.java": `${JAVA["app/services/Clocks.java"]} // fixed` });
  const passed = release(fix);
  const lines = await reportOn([
    { number: 12, sha: passed, report: RECORDED[113] },
    { number: 11, sha: failed, report: RECORDED[112] },
    { number: 10, sha: failed, report: RECORDED[112] },
  ]);
  deepStrictEqual(lines.slice(2), [
    `${CERTAIN}: none`,
    "",
    `${SUSPECTED}: none`,
    "",
    `${CHANGED}: 3`,
    ...WAITING_TESTS.flatMap((label) => [
      `  ${label}: failed in 2 builds, #10, #11`,
      `    #11: ${WAITING}`,
      `      passed in #12; checked ${short(failed)}..${short(passed)}: it depends on a class that changed`,
    ]),
  ]);
});

test("a test that flaked in two builds gets a Bug summary, and one that flaked in one gets none", async () => {
  const c1 = release(base);
  const c2 = release(commit(base, { "app/services/Unrelated.java": `${JAVA["app/services/Unrelated.java"]} // 2` }));
  const c3 = release(commit(base, { "app/services/Unrelated.java": `${JAVA["app/services/Unrelated.java"]} // 3` }));
  const twice = (status) => ({ className: "ApiConversationsWaitingTest", name: "twice()", status, errorDetails: "late", errorStackTrace: null });
  const once = (status) => ({ ...twice(status), name: "once()" });
  const report = (...cases) => ({ suites: [{ name: "ApiConversationsWaitingTest", duration: 1, cases }] });
  const lines = await reportOn([
    { number: 5, sha: c3, report: report(twice("PASSED"), once("PASSED")) },
    { number: 4, sha: c3, report: report(twice("FAILED"), once("PASSED")) },
    { number: 3, sha: c2, report: report(twice("PASSED"), once("PASSED")) },
    { number: 2, sha: c1, report: report(twice("FAILED"), once("FAILED")) },
  ]);
  deepStrictEqual(lines.slice(2), [
    `${CERTAIN}: 1`,
    "  ApiConversationsWaitingTest.twice(): failed in 2 builds, #2, #4",
    "    #4: late",
    "      passed in #5, the same tree",
    "",
    `${SUSPECTED}: 2`,
    "  ApiConversationsWaitingTest.twice(): failed in 2 builds, #2, #4",
    "    #2: late",
    `      passed in #3; checked ${short(c1)}..${short(c2)}: 1 file changed, none reaching the test`,
    "  ApiConversationsWaitingTest.once(): failed in 1 build, #2",
    "    #2: late",
    `      passed in #3; checked ${short(c1)}..${short(c2)}: 1 file changed, none reaching the test`,
    "",
    BUGS,
    "  ApiConversationsWaitingTest.twice() is flaky: it failed in 2 JClaw-candidate builds (#2, #4) and passed again with no change that reaches it",
  ]);
});

test("a test that failed again after passing is pointed out when a change that reaches it kept it from being judged a flake twice", async () => {
  const clocks = (n) => commit(base, { "app/services/Clocks.java": `${JAVA["app/services/Clocks.java"]} // ${n}` });
  const second = clocks(2);
  const third = clocks(3);
  const fourth = commit(third, { "app/services/Unrelated.java": `${JAVA["app/services/Unrelated.java"]} // 4` });
  // No change of these reaches DangerousActionGateTest, so its two failures are both suspected.
  const report = ({ flaky, ...outcomes }) => ({ suites: [...one("DangerousActionGateTest", "flaky", flaky, "late").suites,
    ...Object.entries(outcomes).flatMap(([name, status]) => one("ApiConversationsWaitingTest", name, status, "late").suites)] });
  const [P, F, S] = ["PASSED", "FAILED", "SKIPPED"];
  const lines = await reportOn([
    { number: 4, sha: fourth, report: report({ flaky: P, cameBack: P, stillFails: S, brokenOnce: P }) },
    { number: 3, sha: third, report: report({ flaky: F, cameBack: F, stillFails: F, brokenOnce: F }) },
    { number: 2, sha: second, report: report({ flaky: P, cameBack: P, stillFails: P, brokenOnce: F }) },
    { number: 1, sha: base, report: report({ flaky: F, cameBack: F, stillFails: F, brokenOnce: F }) },
  ]);
  deepStrictEqual(lines.slice(lines.indexOf("Not judged: 1")), [
    "Not judged: 1",
    "  ApiConversationsWaitingTest.stillFails: failed in 2 builds, #1, #3",
    "    #3: late",
    "      no later build has run it",
    "",
    `${PERHAPS}: 2`,
    "  ApiConversationsWaitingTest.cameBack: failed in 2 builds, #1, #3",
    "  ApiConversationsWaitingTest.stillFails: failed in 2 builds, #1, #3",
    "",
    BUGS,
    "  DangerousActionGateTest.flaky is flaky: it failed in 2 JClaw-candidate builds (#1, #3) and passed again with no change that reaches it",
  ]);
});

test("a change no class shows still counts: any of app/ for a test that imports it all, and a build file for every test", async () => {
  const failed = release(base);
  const guarded = (status) => one("GuardedTierCallersTest", "pinned()", status, "list");
  const waiting = (status) => one("ApiConversationsWaitingTest", "waits()", status, "late");
  const inApp = release(commit(base, { "app/services/Unrelated.java": `${JAVA["app/services/Unrelated.java"]} // other` }));
  strictEqual((await reportOn([{ number: 2, sha: inApp, report: guarded("PASSED") }, { number: 1, sha: failed, report: guarded("FAILED") }])).at(-1),
    `      passed in #2; checked ${short(failed)}..${short(inApp)}: it reads the whole source tree, and app/services/Unrelated.java changed`);
  const inBuild = release(commit(base, { "build.gradle.kts": "// new\n" }));
  strictEqual((await reportOn([{ number: 2, sha: inBuild, report: waiting("PASSED") }, { number: 1, sha: failed, report: waiting("FAILED") }])).at(-1),
    `      passed in #2; checked ${short(failed)}..${short(inBuild)}: build.gradle.kts changed, which can reach any test`);
  // The version line alone, as between the candidates of two releases, reaches nothing.
  strictEqual((await reportOn([{ number: 2, sha: failed, report: waiting("PASSED") }, { number: 1, sha: base, report: waiting("FAILED") }])).at(-1),
    `      passed in #2; checked ${short(base)}..${short(failed)}: 1 file changed, none reaching the test`);
});

test("the next build is the next one that ran the test: not one without results, still running, or that skipped it", async () => {
  const sha = release(base);
  const next = release(commit(base, { "app/services/Unrelated.java": `${JAVA["app/services/Unrelated.java"]} // next` }));
  const waiting = (status) => one("ApiConversationsWaitingTest", "waits()", status, "late");
  const builds = [
    { number: 6, sha: next, report: waiting("PASSED"), building: true },
    { number: 5, sha: next, report: waiting("PASSED") },
    { number: 4, sha: next, report: waiting("SKIPPED") },
    { number: 3, sha: next, report: one("GuardedTierCallersTest", "pinned()", "PASSED") },
    { number: 2, sha: next },
    { number: 1, sha, report: waiting("FAILED") },
  ];
  const range = `${short(sha)}..${short(next)}: 1 file changed, none reaching the test`;
  const lines = await reportOn(builds);
  deepStrictEqual([lines[0], lines[1], lines.at(-1)], [
    "Flaky tests in the last 5 finished builds of JClaw-candidate, #1 to #5. Tests failed in 1: #1.",
    "Without test results: #2.",
    `      passed in #5; checked ${range}`,
  ]);
  deepStrictEqual((await reportOn([builds[0], ...builds.slice(2)])).slice(-4), [
    "Not judged: 1",
    "  ApiConversationsWaitingTest.waits(): failed in 1 build, #1",
    "    #1: late",
    "      no later build has run it",
  ]);
});

test("what cannot be judged says why: a commit this clone lacks, a class it does not compile, a build with no commit", async () => {
  const sha = release(base);
  const gone = "f".repeat(40);
  const last = async (name, failed, passed) => (await reportOn([
    { number: 2, sha: passed, report: one(name, "t()", "PASSED") }, { number: 1, sha: failed, report: one(name, "t()", "FAILED", "late") },
  ])).at(-1);
  strictEqual(await last("ApiConversationsWaitingTest", gone, sha), "      passed in #2, but this clone does not hold ffffffffffff, so what changed is unknown");
  strictEqual(await last("ApiConversationsWaitingTest", sha, gone), "      passed in #2, but this clone does not hold ffffffffffff, so what changed is unknown");
  strictEqual(await last("RenamedTest", base, sha), "      passed in #2, but RenamedTest is not among this checkout's compiled classes, so what it depends on is unknown");
  strictEqual(await last("ApiConversationsWaitingTest", null, sha), "      passed in #2, but Jenkins recorded no commit for #1");
  strictEqual(await last("ApiConversationsWaitingTest", sha, null), "      passed in #2, but Jenkins recorded no commit for #2");
});

test("builds of one commit this clone lacks still show a certain flake, with every build that passed it", async () => {
  const gone = "f".repeat(40);
  const passed = one("AnyTest", "t()", "PASSED");
  const lines = await reportOn([
    { number: 3, sha: gone, report: passed }, { number: 2, sha: gone, report: one("AnyTest", "t()", "FAILED", "late") }, { number: 1, sha: gone, report: passed },
  ]);
  deepStrictEqual(lines.slice(2, 6), [`${CERTAIN}: 1`, "  AnyTest.t(): failed in 1 build, #2", "    #2: late", "      passed in #1, #3, the same tree"]);
});

test("without compiled classes a backend test is left unjudged, and a frontend one is judged all the same", async () => {
  const passed = commit(base, { "app/services/Unrelated.java": `${JAVA["app/services/Unrelated.java"]} // uncompiled` });
  const uncompiled = mkdtempSync(join(tmpdir(), "flaky-report-uncompiled-"));
  try {
    // A clone by path takes the whole object store, so the commit on no branch comes along, and build/ does not.
    strictEqual(spawnSync("/usr/bin/git", ["clone", "-q", root, uncompiled], { env }).status, 0);
    const both = (status) => ({ suites: ["ApiConversationsWaitingTest", "test/agents.flows.test.ts"].flatMap((name) => one(name, "waits", status, "late").suites) });
    await withJenkins(jenkins([{ number: 2, sha: passed, report: both("PASSED") }, { number: 1, sha: base, report: both("FAILED") }]), async ({ config }) => {
      const { code, lines } = await run([], config, uncompiled);
      strictEqual(code, 0);
      deepStrictEqual(lines.slice(4), [
        `${SUSPECTED}: 1`,
        "  test/agents.flows.test.ts > waits: failed in 1 build, #1",
        "    #1: late",
        `      passed in #2; checked ${short(base)}..${short(passed)}: 1 file changed, none reaching the test`,
        "",
        "Not judged: 1",
        "  ApiConversationsWaitingTest.waits: failed in 1 build, #1",
        "    #1: late",
        "      passed in #2, but what it depends on is unknown: no compiled classes: run ./gradlew compileJava compileTestJava first",
      ]);
    });
  } finally {
    rmSync(uncompiled, { recursive: true, force: true });
  }
});

test("a failed build whose report Jenkins has lost is listed as without results, not as one that passed", async () => {
  const sha = release(base);
  const routes = jenkins([{ number: 2, sha, report: RECORDED[113] }, { number: 1, sha, report: RECORDED[112] }]);
  delete routes[`${JOB}/1/testReport/api/json`];
  await withJenkins(routes, async ({ config }) => {
    deepStrictEqual(await run([], config, root), { code: 0, lines: [
      "Flaky tests in the last 2 finished builds of JClaw-candidate, #1 to #2. No test failed in any.",
      "Without test results: #1.",
      "", `${CERTAIN}: none`, "", `${SUSPECTED}: none`,
    ] });
  });
});

test("it asks for the last 50 builds unless told how many, and for no report when none failed", async () => {
  const routes = jenkins([{ number: 3, sha: base, report: RECORDED[113] }, { number: 2, sha: base, report: RECORDED[113] }, { number: 1, sha: base, report: RECORDED[112] }]);
  const list = (n) => `${JOB}/api/json?tree=builds[number,result,building,displayName,description,actions[lastBuiltRevision[SHA1],failCount]]{0,${n}}`;
  await withJenkins(routes, async ({ config, seen }) => {
    deepStrictEqual(await run(["2"], config, root), { code: 0, lines: [
      "Flaky tests in the last 2 finished builds of JClaw-candidate, #2 to #3. No test failed in any.", "", `${CERTAIN}: none`, "", `${SUSPECTED}: none`,
    ] });
    deepStrictEqual(seen, [list(2)]);
    await run([], config, root);
    strictEqual(seen[1], list(50));
  });
});

test("Jenkins keeps the builds the report reads, and the last 5 builds' files", () => {
  const jenkinsfile = readFileSync(join(BIN, "..", "Jenkinsfile"), "utf8");
  const kept = (key) => Number(jenkinsfile.match(new RegExp(`\\b${key}: '(\\d+)'`))[1]);
  deepStrictEqual([DEFAULT_BUILDS, kept("numToKeepStr"), kept("artifactNumToKeepStr")], [50, 60, 5]);
});

test("a report that cannot be made exits 2 and says why", async () => {
  const usage = { code: 2, lines: ["give how many builds to read, or nothing for the last 50"] };
  for (const args of [["0"], ["-1"], ["1.5"], ["x"], [""], ["5", "6"]]) deepStrictEqual(await run(args, "/nonexistent", root), usage, args.join(" "));
  deepStrictEqual(await run([], "/nonexistent", root), { code: 2, lines: ["no jenkins MCP server with an Authorization header in /nonexistent"] });
  await withJenkins({}, async ({ config }) => {
    deepStrictEqual(await run([], config, root), { code: 2, lines: ["no finished JClaw-candidate build to read"] });
  });
  await withJenkins({ [`${JOB}/api/json`]: 403 }, async ({ config }) => {
    deepStrictEqual(await run([], config, root), { code: 2, lines: ["the report could not be made: Jenkins answered 403 for /job/JClaw-candidate/api/json"] });
  });
});

test("the CLI prints the report on stdout and exits 0 whatever flaked, and 2 with its reason on stderr", async () => {
  const cli = (args, config) => new Promise((settle) => {
    const child = spawn(process.execPath, [join(BIN, "flaky-report.mjs"), ...args], { env: { ...process.env, JCLAW_CLAUDE_JSON: config } });
    const said = { out: "", err: "" };
    child.stdout.on("data", (d) => { said.out += d; });
    child.stderr.on("data", (d) => { said.err += d; });
    child.on("close", (code) => settle({ code, ...said }));
  });
  const sha = "f".repeat(40);
  await withJenkins(jenkins([{ number: 113, sha, report: RECORDED[113] }, { number: 112, sha, report: RECORDED[112] }]), async ({ config }) => {
    const { code, out, err } = await cli([], config);
    deepStrictEqual([code, out.split("\n")[2], err], [0, `${CERTAIN}: 3`, ""]);
  });
  deepStrictEqual(await cli(["none"], "/nonexistent"), { code: 2, out: "", err: "give how many builds to read, or nothing for the last 50\n" });
});

test("a case fails under either of Jenkins' names for it, and a name printed twice fails when one of them did", () => {
  const c = (name, status, errorDetails = null, errorStackTrace = null) => ({ className: "T", name, status, errorDetails, errorStackTrace });
  const long = "x".repeat(300);
  const report = { suites: [{ name: "T", cases: [c("a", "FAILED", "\n  why it failed \nmore"), c("b", "REGRESSION", null, "\nTrace: here\n at x"),
    c("c", "PASSED"), c("d", "FIXED"), c("e", "SKIPPED"), c("f", "FAILED", "first"), c("f", "PASSED"), c("g", "PASSED"), c("g", "FAILED", "second"),
    c("h", "FAILED", long), c("i", "FAILED", `${long}y`), c("j", "FAILED")] }, { name: "no cases" }] };
  deepStrictEqual([...outcomesByClass(report).get("T")].map(([name, { outcome, message }]) => [name, outcome, message]), [
    ["a", "failed", "why it failed"], ["b", "failed", "Trace: here"], ["c", "passed", null], ["d", "passed", null], ["e", "skipped", null],
    ["f", "failed", "first"], ["g", "failed", "second"], ["h", "failed", long], ["i", "failed", `${"x".repeat(299)}…`], ["j", "failed", ""],
  ]);
  deepStrictEqual(outcomesByClass(null), new Map());
});

test("a class that failed before its tests started passed in the next build only when the class ran green there", () => {
  const started = { className: "T", name: "initializationError" };
  const ran = (...cases) => new Map([["T", new Map(cases.map(([name, outcome]) => [name, { outcome }]))]]);
  strictEqual(outcomeOf(ran(["a", "passed"], ["b", "skipped"]), started), "passed");
  strictEqual(outcomeOf(ran(["a", "passed"], ["b", "failed"]), started), null);
  strictEqual(outcomeOf(ran(["a", "skipped"]), started), null);
  strictEqual(outcomeOf(new Map(), started), null);
  strictEqual(outcomeOf(null, started), null);
  strictEqual(outcomeOf(ran(["a", "skipped"]), { className: "T", name: "a" }), null);
  strictEqual(outcomeOf(ran(["a", "failed"]), { className: "T", name: "a" }), "failed");
});

test("a backend test is reached by what select-tests.mjs picks it for, and a rule check by the sources and ArchUnit's stores", () => {
  const some = (reasons) => ({ mode: "some", fullBecause: [], reasons });
  const none = { mode: "none", fullBecause: [], reasons: {} };
  const cause = (cls, path, selection) => backendCause(cls, [{ status: "M", path }], selection, { treeReaders: new Set(), source: "" });
  strictEqual(cause("ATest", "jclaw.sh", some({ ATest: "names jclaw.sh" })), "it names jclaw.sh, which changed");
  strictEqual(cause("ATest", "app/controllers/C.java", some({ ATest: "calls /api/status" })), "it calls /api/status, which changed");
  strictEqual(cause("ATest", "app/x/Y.java", some({ BTest: "changed" })), null);
  const rule = some({ AConformanceTest: "rule check" });
  strictEqual(cause("AConformanceTest", "test/BTest.java", rule), "it reads the whole source tree, and test/BTest.java changed");
  strictEqual(cause("AConformanceTest", "archunit_store/stored.rules", none), "it reads the whole source tree, and archunit_store/stored.rules changed");
  strictEqual(cause("AConformanceTest", "jclaw.sh", rule), null);
});

test("a folder a test reads whole reaches it: one a rule check names, and for another test one it opens by path", () => {
  const cause = (cls, source, ...paths) => backendCause(cls, paths.map((path) => ({ status: "M", path })), { mode: "none", fullBecause: [], reasons: {} }, { treeReaders: new Set(), source });
  strictEqual(cause("AConformanceTest", 'repo("frontend")', "docs/a.md", "frontend/pages/chat.vue"), "it names the folder frontend, and frontend/pages/chat.vue changed");
  strictEqual(cause("AConformanceTest", 'repo("frontend/pages")', "frontend/pages/a/b.vue"), "it names the folder frontend/pages, and frontend/pages/a/b.vue changed");
  strictEqual(cause("AConformanceTest", 'repo("frontend/pages")', "frontend/pages2/a.vue", "frontend/app.vue"), null);
  strictEqual(cause("ATest", 'Files.list(Path.of("skills"))', "skills/git/SKILL.md"), "it names the folder skills, and skills/git/SKILL.md changed");
  // An agent's workspace has a skills folder too, which most tests that name one mean.
  strictEqual(cause("ATest", 'workspace.resolve("skills")', "skills/git/SKILL.md"), null);
});

test("a vitest file is reached by any frontend file but another spec, by the user guide, and by a file it names", () => {
  const cause = (paths, source = "") => frontendCause("test/a.test.ts", paths.map((path) => ({ status: "M", path })), source);
  strictEqual(cause(["frontend/pages/chat.vue", "frontend/test/a.test.ts"]), "its file changed");
  strictEqual(cause(["frontend/test/b.test.ts", "frontend/composables/useChat.ts"]), "frontend/composables/useChat.ts changed");
  strictEqual(cause(["frontend/test/until.ts"]), "frontend/test/until.ts changed");
  strictEqual(cause(["docs/user-guide/chat.md"]), "docs/user-guide/chat.md changed");
  strictEqual(cause(["conf/mcp-app-input-relay.js"], "join('conf', 'mcp-app-input-relay.js')"), "conf/mcp-app-input-relay.js changed");
  strictEqual(cause(["frontend/test/b.test.ts", "frontend/test/schemas.spec.ts", "frontend/tests/e2e/chat.uat.spec.ts", "app/x/Y.java", "conf/mcp-app-input-relay.js"]), null);
});

test("a Bug summary fits Jira's 255 characters, naming the newest four builds and cutting only the test's name", () => {
  const builds = (...ns) => ns.map((number) => ({ number }));
  const rest = " is flaky: it failed in 2 JClaw-candidate builds (#1, #2) and passed again with no change that reaches it";
  const fits = "T".repeat(255 - rest.length);
  strictEqual(bugSummary(fits, builds(1, 2)), `${fits}${rest}`);
  const cut = bugSummary(`${fits}T`, builds(1, 2));
  strictEqual(cut, `${fits.slice(1)}…${rest}`);
  strictEqual(cut.length, 255);
  strictEqual(bugSummary("T.a()", builds(1, 2, 3, 4)), "T.a() is flaky: it failed in 4 JClaw-candidate builds (#1, #2, #3, #4) and passed again with no change that reaches it");
  strictEqual(bugSummary("T.a()", builds(1, 2, 3, 4, 5)), "T.a() is flaky: it failed in 5 JClaw-candidate builds (…, #2, #3, #4, #5) and passed again with no change that reaches it");
});
