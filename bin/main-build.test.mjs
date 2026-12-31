// node --test bin/main-build.test.mjs
// Each test has a scratch repository with a bare origin and a local HTTP stub of Jenkins, so none reaches the real ones.

import { deepStrictEqual, strictEqual } from "node:assert";
import { spawnSync } from "node:child_process";
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { withJenkins } from "./jenkins-stub.mjs";
import { credentialsIn, issuesIn, openRewriteIn, reasonIn, run } from "./main-build.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const IDLE = { inQueue: false, builds: [] };
const START = "/job/JClaw-main/buildWithParameters";
const GITHUB_TOKEN = "gh" + "p_" + "a1B2".repeat(9);

const git = (cwd, ...args) => {
  const { GIT_DIR: _, GIT_INDEX_FILE: __, ...env } = process.env;
  const ran = spawnSync("git", args, { cwd, encoding: "utf8", env: { ...env, GIT_CONFIG_GLOBAL: "/dev/null", GIT_CONFIG_NOSYSTEM: "1" } });
  strictEqual(ran.status, 0, `git ${args.join(" ")}: ${ran.stderr}`);
  return ran.stdout.trim();
};

/** A main checkout whose origin holds its first commit, and the later commits `body` makes with `commit`. */
async function inRepo(body) {
  const scratch = realpathSync(mkdtempSync(join(tmpdir(), "main-build-")));
  try {
    const cwd = join(scratch, "work");
    git(scratch, "init", "-q", "--bare", "-b", "main", "origin.git");
    git(scratch, "init", "-q", "-b", "main", cwd);
    for (const [k, v] of [["user.name", "t"], ["user.email", "t@example.invalid"], ["commit.gpgsign", "false"]]) git(cwd, "config", k, v);
    const commit = (message, files = {}) => {
      for (const [path, text] of Object.entries(files)) writeFileSync(join(cwd, path), text);
      git(cwd, "add", "-A");
      git(cwd, "commit", "-q", "--allow-empty", "-m", message);
      return git(cwd, "rev-parse", "HEAD");
    };
    commit("base");
    git(cwd, "remote", "add", "origin", join(scratch, "origin.git"));
    git(cwd, "push", "-q", "origin", "main");
    const held = () => git(scratch, "--git-dir=origin.git", "for-each-ref", "--format=%(refname:short)", "refs/heads/main-build");
    await body({ cwd, commit, held, scratch });
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
}

const build = (number, commit, result, more = {}) => ({ number, result, building: result === null, displayName: `main ${commit.slice(0, 12)}`,
  description: result === "SUCCESS" ? `tested ${commit}` : null, actions: [{ lastBuiltRevision: { SHA1: commit } }, ...(more.actions ?? [])] });
const jobs = (main = IDLE, others = {}) => ({ "/job/JClaw/api/json": IDLE, "/job/JClaw-candidate/api/json": IDLE,
  "/job/JClaw-main/api/json": main, [START]: 201,
  ...Object.fromEntries([1, 2, 5].map((n) => [`/job/JClaw-main/${n}/consoleText`, CLEAN])), ...others });
const starts = (seen) => seen.filter((url) => url.startsWith(START));
const short = (sha) => sha.slice(0, 12);
const startedLine = (sha) => `Started Jenkins' build of main at ${short(sha)}: the next landing prints its result.`;
const skipped = (why) => `No build of main started, since ${why}: a later landing or /release-check starts one.`;

test("a landing pushes main to a branch of its own, starts its build, and deletes the branch of the last one", async () => {
  await inRepo(async ({ cwd, commit, held }) => {
    const first = commit("feat: one");
    await withJenkins(jobs(), async ({ config, seen }) => {
      deepStrictEqual(await run(["landed"], { configPath: config, cwd }), { code: 0, lines: [startedLine(first)] });
      deepStrictEqual(starts(seen), [`${START}?MAIN_BUILD=${first}`]);
    });
    strictEqual(held(), `main-build/${first}`);
    const second = commit("feat: two");
    await withJenkins(jobs({ inQueue: false, builds: [build(1, first, "SUCCESS")] }), async ({ config, seen }) => {
      deepStrictEqual(await run(["landed"], { configPath: config, cwd }), { code: 0, lines: [
        `Jenkins' build of main, #1 of ${short(first)} (main is 1 commit past it), is green.`, startedLine(second)] });
      deepStrictEqual(starts(seen), [`${START}?MAIN_BUILD=${second}`]);
    });
    strictEqual(held(), `main-build/${second}`);
  });
});

test("a landing starts nothing while a job that shares the lock runs or is queued", async () => {
  await inRepo(async ({ cwd, commit, held }) => {
    commit("feat: one");
    const cases = [["JClaw-main", { inQueue: false, builds: [{ number: 4, building: true }] }, "JClaw-main #4 is running"],
      ["JClaw-candidate", { inQueue: false, builds: [{ number: 9, building: true }] }, "JClaw-candidate #9 is running"],
      ["JClaw", { inQueue: true, builds: [{ number: 7, building: false }] }, "a JClaw build is queued"]];
    for (const [job, state, why] of cases) {
      await withJenkins(jobs(IDLE, { [`/job/${job}/api/json`]: state }), async ({ config, seen }) => {
        deepStrictEqual(await run(["landed"], { configPath: config, cwd }), { code: 3, lines: [skipped(why)] });
        deepStrictEqual(starts(seen), []);
      });
    }
    strictEqual(held(), "");
  });
});

test("a landing starts nothing while a release is made or its commit is not tagged yet", async () => {
  await inRepo(async ({ cwd, commit, scratch }) => {
    const landed = async () => {
      let result;
      await withJenkins(jobs(), async ({ config }) => { result = await run(["landed"], { configPath: config, cwd }); });
      return result;
    };
    const release = join(scratch, "work", ".claude", "worktrees", "release", "v1.2.0");
    git(cwd, "worktree", "add", "-q", "--detach", release, "HEAD");
    deepStrictEqual(await landed(), { code: 3, lines: [skipped("/release-check is making v1.2.0")] });
    git(cwd, "worktree", "remove", release);
    commit("Release v1.2.0");
    const after = commit("feat: landed during the release");
    deepStrictEqual(await landed(), { code: 3, lines: [skipped("v1.2.0 is on main and not tagged yet")] });
    git(cwd, "tag", "v1.2.0", "HEAD~1");
    deepStrictEqual(await landed(), { code: 0, lines: [startedLine(after)] });
  });
});

test("a red build names its failed tests, ten at most, and a landing starts the next one all the same", async () => {
  await inRepo(async ({ cwd, commit }) => {
    const red = commit("feat: breaks");
    const next = commit("feat: next");
    const failed = Array.from({ length: 12 }, (_, i) => ({ className: "FooTest", name: `t${i}`, status: i % 2 ? "FAILED" : "REGRESSION" }));
    const report = { suites: [{ name: "FooTest", duration: 1, cases: [{ className: "FooTest", name: "ok", status: "PASSED" }, ...failed] }] };
    const main = { inQueue: false, builds: [build(3, red, "FAILURE", { actions: [{ failCount: 12 }] })] };
    await withJenkins(jobs(main, { "/job/JClaw-main/3/testReport/api/json": report }), async ({ config }) => {
      deepStrictEqual(await run(["landed"], { configPath: config, cwd }), { code: 0, lines: [
        `Jenkins' build of main, #3 of ${short(red)} (main is 1 commit past it), is RED: 12 failed tests`,
        ...failed.slice(0, 10).map((c) => `  FooTest.${c.name}`), "  and 2 more", startedLine(next)] });
    });
  });
});

const T = "[2026-12-27T08:50:01.000Z]";
const SONAR_LOG = [`${T} java:S999 app/Before.java:1 not from the Sonar stage`, `${T} [Pipeline] { (Sonar Analysis)`, `${T} + ./gradlew sonar`,
  `${T}   java:S1192 app/A.java:12 Define a constant.`, `${T}   Web:S6853 frontend/pages/a.vue:- A form label needs a control.`,
  `${T}   java:S1192 app/A.java:12 Define a constant.`, "ERROR: main at x leaves 2 open Sonar issue(s), listed above", "Finished: FAILURE", ""].join("\n");

test("a red build names the Sonar issues it left open, and otherwise the error that ended it", async () => {
  deepStrictEqual(issuesIn(SONAR_LOG), ["java:S1192 app/A.java:12 Define a constant.",
    "Web:S6853 frontend/pages/a.vue:- A form label needs a control."]);
  await inRepo(async ({ cwd, commit }) => {
    const red = commit("feat: smells");
    const main = { inQueue: false, builds: [build(3, red, "FAILURE", { actions: [{ failCount: 0 }] })] };
    const lines = async (log) => {
      let got;
      await withJenkins(jobs(main, { "/job/JClaw-main/3/consoleText": log }), async ({ config, seen }) => {
        got = (await run(["landed"], { configPath: config, cwd })).lines;
        deepStrictEqual(starts(seen), [], "main's HEAD already has its verdict");
      });
      return got;
    };
    const name = `Jenkins' build of main, #3 of ${short(red)}, is RED: `;
    deepStrictEqual(await lines(SONAR_LOG), [`${name}2 open Sonar issues`, "  java:S1192 app/A.java:12 Define a constant.",
      "  Web:S6853 frontend/pages/a.vue:- A form label needs a control."]);
    deepStrictEqual(await lines("ERROR: the compile broke\nERROR: script returned exit code 1\n"), [`${name}the compile broke`]);
    deepStrictEqual(await lines("Finished: FAILURE\n"), [`${name}its log names no error`]);
    deepStrictEqual(await lines(500), [`${name}its log could not be read: Jenkins answered 500`]);
  });
});

test("a build whose script failed is told by the compiler's errors, each once, or else by Gradle's reason", () => {
  const scripted = "ERROR: script returned exit code 1\nFinished: FAILURE\n";
  const at = "/var/lib/jenkins/workspace/JClaw-main/test/FooTest.java:320: error: [Bar] Prefer the import";
  const wrong = `${T} * What went wrong:\n${T} Execution failed for task ':compileTestJava'.\n`;
  deepStrictEqual(reasonIn(`${T} ${at}\n${T}     @Bar\n${wrong}${T}   ${at}\n${T}   app/A.java:7: error: cannot find symbol\n${scripted}`),
    ["2 compile errors", "  test/FooTest.java:320: error: [Bar] Prefer the import", "  app/A.java:7: error: cannot find symbol"]);
  deepStrictEqual(reasonIn(`${wrong}${scripted}`), ["Execution failed for task ':compileTestJava'."]);
  deepStrictEqual(reasonIn(scripted), ["its log names no error"]);
});

const stageLog = (...lines) => [`${T} [Pipeline] { (Sonar Analysis)`, `${T} BUILD SUCCESSFUL in 1m 2s`, `${T} [Pipeline] { (OpenRewrite)`,
  `${T} + timeout 15m bin/openrewrite.sh`, `${T} All sources parsed, running active recipes: org.openrewrite.A, org.openrewrite.b.UseTryWithResources`, ...lines.map((l) => `${T} ${l}`), `${T} [Pipeline] { (Package)`,
  `${T} Stage "Package" skipped due to when conditional`, `${T} BUILD SUCCESSFUL in 3s`, "Finished: SUCCESS", ""].join("\n");
const wouldChange = (file, ...recipes) => [`These recipes would make changes to ${file}:`,
  ...recipes.map((r, i) => `${"    ".repeat(i + 1)}org.openrewrite.${r}`)];
const HIT = stageLog(...wouldChange("app/A.java", "java.migrate.util.ListFirstAndLast"),
  ...wouldChange("test/BTest.java", "java.migrate.util.ListFirstAndLast", "staticanalysis.UseDiamondOperator"),
  "Report available:", "    /w/build/reports/rewrite/rewrite.patch", "BUILD FAILED in 59s", "ERROR: script returned exit code 1");
const CLEAN = stageLog("> Task :rewriteDryRun", "BUILD SUCCESSFUL in 50s");
const CUT_SHORT = stageLog("> Could not resolve org.openrewrite:plugin:7.39.0.", "BUILD FAILED in 4s", "ERROR: script returned exit code 1");
const HIT_LINES = ["OpenRewrite would change 2 files (ListFirstAndLast, UseDiamondOperator). bin/openrewrite.sh --fix makes the changes:",
  "  app/A.java", "  test/BTest.java"];

test("a green build says what OpenRewrite would change, or that it did not finish, and stays green for landed and wait", async () => {
  await inRepo(async ({ cwd, commit }) => {
    const head = commit("feat: one");
    const printed = async (log) => {
      const main = jobs({ inQueue: false, builds: [build(5, head, "SUCCESS")] }, { "/job/JClaw-main/5/consoleText": log });
      let lines;
      await withJenkins(main, async ({ config }) => {
        const landed = await run(["landed"], { configPath: config, cwd });
        deepStrictEqual(await run(["wait"], { configPath: config, cwd, pollMs: 1 }), landed);
        strictEqual(landed.code, 0);
        ({ lines } = landed);
      });
      strictEqual(lines[0], `Jenkins' build of main, #5 of ${short(head)}, is green.`);
      return lines.slice(1);
    };
    deepStrictEqual(await printed(HIT), HIT_LINES);
    deepStrictEqual(await printed(CLEAN), []);
    deepStrictEqual(await printed(CUT_SHORT), ["The OpenRewrite check did not run to its end, so main was not checked: see its stage in JClaw-main #5."]);
    deepStrictEqual(await printed(500), ["What OpenRewrite found is not known, since the build's log could not be read: Jenkins answered 500"]);
  });
});

test("openRewriteIn reads its own stage alone, and a log without a run of it says nothing", () => {
  deepStrictEqual(openRewriteIn(HIT), { files: ["app/A.java", "test/BTest.java"], recipes: ["ListFirstAndLast", "UseDiamondOperator"], finished: false });
  deepStrictEqual(openRewriteIn(CLEAN), { files: [], recipes: [], finished: true });
  deepStrictEqual(openRewriteIn(CUT_SHORT), { files: [], recipes: [], finished: false });
  strictEqual(openRewriteIn(SONAR_LOG), null, "a build from before the stage");
  strictEqual(openRewriteIn(stageLog('Stage "OpenRewrite" skipped due to earlier failure(s)')), null);
});

test("the OpenRewrite stage runs after Sonar in a build of main alone, and its result leaves the build's as it was", () => {
  const jenkinsfile = readFileSync(join(ROOT, "Jenkinsfile"), "utf8");
  const at = jenkinsfile.indexOf("stage('OpenRewrite')");
  strictEqual(at > jenkinsfile.indexOf("stage('Sonar Analysis')") && at < jenkinsfile.indexOf("stage('Package')"), true);
  const code = jenkinsfile.slice(at, jenkinsfile.indexOf("stage('Package')", at)).split("\n").map((l) => l.trim())
    .filter((l) => l && !l.startsWith("//")).join("\n");
  strictEqual(code, `stage('OpenRewrite') {
when {
expression { params.MAIN_BUILD }
}
steps {
catchError(buildResult: 'SUCCESS', stageResult: 'UNSTABLE') {
sh 'timeout 15m bin/openrewrite.sh'
}
}
}`);
});

test("a credential in an unreleased commit stops the push, even one a later commit removed, and its value is not printed", async () => {
  await inRepo(async ({ cwd, commit, held }) => {
    const added = commit("feat: one", { "a.txt": `token ${GITHUB_TOKEN}\n` });
    commit("fix: remove it", { "a.txt": "none\n" });
    const said = commit(`docs: x\n\nused ${GITHUB_TOKEN}`);
    const abbreviated = (sha) => git(cwd, "rev-parse", "--short", sha);
    await withJenkins(jobs(), async ({ config, seen }) => {
      for (const [command, code] of [["landed", 1], ["wait", 1]]) {
        deepStrictEqual(await run([command], { configPath: config, cwd, pollMs: 1 }), { code, lines: [
          `main was not pushed for a build: an unreleased commit adds what looks like a credential.\n  ${abbreviated(said)} its message\n`
          + `  ${abbreviated(added)} a.txt\nRead each as /secret-scan says; a real one is rotated first.`] });
      }
      deepStrictEqual(starts(seen), []);
    });
    strictEqual(held(), "");
  });
});

test("credentialsIn counts a private key's header only with key text after it, and only added lines", () => {
  const log = (...lines) => ["\0abc1234", "feat: x", "", "diff --git a/k b/k", "--- a/k", "+++ b/k", "@@ -0,0 +1 @@", ...lines].join("\n");
  const header = "-----BEGIN " + "RSA PRIVATE KEY-----";
  const pgp = "-----BEGIN " + "PGP PRIVATE KEY BLOCK-----";
  const body = "MIIEow".repeat(8);
  const hit = ["abc1234 k"];
  deepStrictEqual(credentialsIn(log(`+${header}`, `+${body}`)), hit);
  deepStrictEqual(credentialsIn(log(`+"${header}\\n${body}"`)), hit);
  deepStrictEqual(credentialsIn(log(`+${pgp}`, "+Version: 1", "+", `+${body}`)), hit);
  deepStrictEqual(credentialsIn(log(`+assertRedacted("${header}");`, "+next();")), []);
  deepStrictEqual(credentialsIn(log(`+${body}`)), []);
  deepStrictEqual(credentialsIn(log(`-${header}`, `-${body}`, `-${GITHUB_TOKEN}`, "+gone")), []);
});

test("credentialsIn leaves out a value the commit also removes from that file, and reports it anywhere else", () => {
  const file = (path, ...lines) => [`diff --git a/${path} b/${path}`, `--- a/${path}`, `+++ b/${path}`, "@@ -1 +1 @@", ...lines];
  const commit = (message, ...files) => ["\0abc1234", message, "", ...files.flat()].join("\n");
  const before = `-assertEquals(true, found("${GITHUB_TOKEN}"));`;
  const after = `+assertTrue(found("${GITHUB_TOKEN}"));`;
  deepStrictEqual(credentialsIn(commit("test: x", file("a", before, after))), []);
  deepStrictEqual(credentialsIn(commit("test: x", file("a", after, "@@ -9 +9 @@", before))), [], "moved up the file");
  deepStrictEqual(credentialsIn(commit("test: x", file("a", before), file("b", after))), ["abc1234 b"]);
  deepStrictEqual(credentialsIn(commit("test: x", file("a", after), file("b", before))), ["abc1234 a"]);
  deepStrictEqual(credentialsIn(commit("test: x", file(GITHUB_TOKEN, after))), [`abc1234 ${GITHUB_TOKEN}`], "a header is not a removed line");
  deepStrictEqual(credentialsIn(commit("test: x", file("a", `+++ ${GITHUB_TOKEN}`))), ["abc1234 a"], "an added line that reads as a header");
  const another = "gh" + "p_" + "c3D4".repeat(9);
  deepStrictEqual(credentialsIn(commit("test: x", file("a", before, `${after} // ${another}`))), ["abc1234 a"]);
  deepStrictEqual(credentialsIn(commit(`test: ${GITHUB_TOKEN}`, file("a", before, after))), ["abc1234 its message"]);
  const both = `${commit("feat: x", file("a", after))}\n${commit("test: y", file("a", before, after)).replace("abc1234", "def5678")}`;
  deepStrictEqual(credentialsIn(both), ["abc1234 a"], "the commit that brought it is still named");
});

test("check holds a merge while the last finished build is red, and has the commit past it built", async () => {
  await inRepo(async ({ cwd, commit, held }) => {
    const first = commit("feat: one");
    const answers = async (builds, busy = false) => {
      let got;
      await withJenkins(jobs({ inQueue: busy, builds }), async ({ config, seen }) => {
        const { code, lines } = await run(["check"], { configPath: config, cwd });
        got = { code, lines, started: starts(seen).length, logs: seen.filter((url) => url.endsWith("/consoleText")).length };
      });
      return got;
    };
    const goes = { code: 0, lines: [], started: 0, logs: 0 };
    deepStrictEqual(await answers([]), goes, "no build has a verdict");
    deepStrictEqual(await answers([build(4, first, "SUCCESS"), build(3, first, "FAILURE")]), goes);
    // The build under way may be the one that turns main green again, and its verdict is not there yet.
    const red = (more = "") => `JClaw-main #4, Jenkins' build of main at ${short(first)}, is red${more}.`;
    const builds = [build(5, first, null), build(4, first, "FAILURE", { actions: [{ failCount: 2 }] })];
    deepStrictEqual(await answers(builds, true), { code: 1, lines: [red(": 2 failed tests")], started: 0, logs: 0 });
    deepStrictEqual(await answers([build(4, first, "UNSTABLE")]), { code: 1, lines: [red()], started: 0, logs: 0 });
    strictEqual(held(), "");

    const fix = commit("fix: one");
    deepStrictEqual(await answers([build(4, first, "FAILURE")], true), { code: 1, lines: [red()], started: 0, logs: 0 });
    deepStrictEqual(await answers([build(4, first, "FAILURE")]), { code: 1, lines: [red()], started: 1, logs: 0 });
    strictEqual(held(), `main-build/${fix}`);
  });
});

test("check says a credential that keeps the next build from starting", async () => {
  await inRepo(async ({ cwd, commit }) => {
    const first = commit("feat: one");
    const leaky = commit("feat: leaks", { "a.txt": `${GITHUB_TOKEN}\n` });
    await withJenkins(jobs({ inQueue: false, builds: [build(4, first, "FAILURE")] }), async ({ config }) => {
      const { code, lines } = await run(["check"], { configPath: config, cwd });
      deepStrictEqual([code, lines.length, lines[1].split("\n")[1]], [1, 2, `  ${git(cwd, "rev-parse", "--short", leaky)} a.txt`]);
    });
  });
});

test("wait gives the verdict main's HEAD already has: 0 when green, 1 when red", async () => {
  await inRepo(async ({ cwd, commit }) => {
    const head = commit("feat: one");
    await withJenkins(jobs({ inQueue: false, builds: [build(5, head, "SUCCESS")] }), async ({ config, seen }) => {
      deepStrictEqual(await run(["wait"], { configPath: config, cwd, pollMs: 1 }),
        { code: 0, lines: [`Jenkins' build of main, #5 of ${short(head)}, is green.`] });
      deepStrictEqual(starts(seen), []);
    });
    await withJenkins(jobs({ inQueue: false, builds: [build(5, head, "FAILURE")] }, { "/job/JClaw-main/5/consoleText": "ERROR: broke\n" }), async ({ config }) => {
      deepStrictEqual(await run(["wait"], { configPath: config, cwd, pollMs: 1 }),
        { code: 1, lines: [`Jenkins' build of main, #5 of ${short(head)}, is RED: broke`] });
    });
  });
});

test("wait lets an older build end, then starts HEAD's once and waits for it", async () => {
  await inRepo(async ({ cwd, commit, held }) => {
    const older = commit("feat: one");
    const head = commit("feat: two");
    let begun = false;
    let polls = 0;
    const main = () => {
      polls++;
      if (!begun) return polls < 6 ? { inQueue: false, builds: [build(1, older, null)] } : { inQueue: false, builds: [build(1, older, "SUCCESS")] };
      if (polls < 12) return { inQueue: true, builds: [build(1, older, "SUCCESS")] };
      return { inQueue: false, builds: [build(2, head, polls < 18 ? null : "SUCCESS"), build(1, older, "SUCCESS")] };
    };
    await withJenkins(jobs(main, { [START]: () => { begun = true; return 201; } }), async ({ config, seen }) => {
      deepStrictEqual(await run(["wait"], { configPath: config, cwd, pollMs: 1 }),
        { code: 0, lines: [`Jenkins' build of main, #2 of ${short(head)}, is green.`] });
      deepStrictEqual(starts(seen), [`${START}?MAIN_BUILD=${head}`]);
    });
    strictEqual(held(), `main-build/${head}`);
  });
});

test("wait exits 2 when the build it started never appears, when Jenkins stops answering, and when it refuses the start", async () => {
  await inRepo(async ({ cwd, commit }) => {
    const head = commit("feat: one");
    const waited = (config) => run(["wait"], { configPath: config, cwd, pollMs: 1 });
    await withJenkins(jobs(), async ({ config, seen }) => {
      deepStrictEqual(await waited(config), { code: 2, lines: [`the build of ${short(head)} never started, or ended without a verdict: see JClaw-main`] });
      strictEqual(starts(seen).length, 1);
    });
    await withJenkins(jobs(503), async ({ config }) => {
      deepStrictEqual(await waited(config), { code: 2, lines: ["Jenkins could not be asked: Jenkins answered 503 for /job/JClaw-main/api/json"] });
    });
    await withJenkins(jobs(IDLE, { [START]: 403 }), async ({ config }) => {
      deepStrictEqual(await waited(config), { code: 2, lines: ["Jenkins answered 403 to starting JClaw-main"] });
    });
  });
});

test("without the job, a Jenkins or a known command, nothing is pushed and the exit is 2", async () => {
  await inRepo(async ({ cwd, commit, held }) => {
    commit("feat: one");
    const { "/job/JClaw-main/api/json": _, ...without } = jobs();
    await withJenkins(without, async ({ config }) => {
      const missing = { code: 2, lines: ["Jenkins has no JClaw-main job: node bin/candidate-job.mjs --main --apply creates it"] };
      deepStrictEqual(await run(["landed"], { configPath: config, cwd }), missing);
      deepStrictEqual(await run(["check"], { configPath: config, cwd }), missing);
      deepStrictEqual(await run(["wait"], { configPath: config, cwd, pollMs: 1 }), missing);
      for (const args of [[], ["start"], ["wait", "x"]]) {
        deepStrictEqual(await run(args, { configPath: config, cwd }), { code: 2, lines: ["usage: main-build.mjs landed | check | wait"] });
      }
    });
    deepStrictEqual(await run(["landed"], { configPath: join(cwd, "none.json"), cwd }), { code: 2,
      lines: [`No build of main: no jenkins MCP server with an Authorization header in ${join(cwd, "none.json")}`] });
    strictEqual(held(), "");
  });
});

// The Jenkinsfile's block, run as Jenkins runs it (sh -xe), against a stub curl that answers with the analyses given.
const pin = (cwd, analyses) => {
  const jenkinsfile = readFileSync(join(ROOT, "Jenkinsfile"), "utf8");
  const at = jenkinsfile.indexOf("sh '''", jenkinsfile.indexOf("def pinNewCodeToLastRelease()")) + 6;
  const block = jenkinsfile.slice(at, jenkinsfile.indexOf("'''", at)).replaceAll("\\\\", "\\");
  const bin = join(cwd, "..", "stub-bin");
  const calls = join(cwd, "..", "curl-calls");
  mkdirSync(bin, { recursive: true });
  writeFileSync(calls, "");
  writeFileSync(join(bin, "curl"), `#!/bin/sh\ncase "$*" in *search*) cat "${join(cwd, "..", "analyses.json")}" ;; *) echo "$*" >> "${calls}" ;; esac\n`);
  chmodSync(join(bin, "curl"), 0o755);
  writeFileSync(join(cwd, "..", "analyses.json"), JSON.stringify({ analyses }));
  const ran = spawnSync("/bin/sh", ["-xe", "-c", block], { cwd, encoding: "utf8",
    env: { ...process.env, PATH: `${bin}:${process.env.PATH}`, SONAR_TOKEN: "t0k", SONAR_HOST_URL: "http://sonar.invalid/" } });
  return { code: ran.status, stdout: ran.stdout, stderr: ran.stderr, calls: readFileSync(calls, "utf8") };
};

test("a build of main has Sonar count new code from the last release's analysis, not from the last build of main", async () => {
  await inRepo(async ({ cwd, commit }) => {
    commit("Release v1.1.19");
    const release = commit("Release v1.1.20\n\nThe notes name Release v1.1.18 too.");
    const later = commit("feat: after it");
    const pinned = pin(cwd, [{ key: "K3", revision: later }, { key: "K2", revision: release }, { key: "K1", revision: "x" }]);
    strictEqual(pinned.code, 0, pinned.stderr);
    strictEqual(pinned.calls, "-fsS -u t0k: -X POST http://sonar.invalid/api/new_code_periods/set -d project=abundent:jclaw "
      + "-d branch=main -d type=SPECIFIC_ANALYSIS -d value=K2\n");
    strictEqual(pinned.stdout, `New code counts from the last release, commit ${release}.\n`);
    strictEqual(pinned.stderr.includes("t0k"), false, "the token stays out of the log");
    const missing = pin(cwd, [{ key: "K3", revision: later }]);
    strictEqual(missing.code, 1);
    strictEqual(missing.calls, "");
    strictEqual(missing.stderr.split("\n").at(-2), `Sonar holds no analysis of the last release, commit ${release}, to count new code from.`);
  });
});

test("the Sonar stage pins the baseline before it analyses main, under a name no release uses, and holds main to 0 open issues", () => {
  const jenkinsfile = readFileSync(join(ROOT, "Jenkinsfile"), "utf8");
  const at = jenkinsfile.indexOf("stage('Sonar Analysis')");
  const stage = jenkinsfile.slice(at, jenkinsfile.indexOf("stage('Package')", at));
  const analyses = stage.indexOf('sh "./gradlew sonar -Dsonar.projectVersion=${analysedAs}"');
  strictEqual(stage.includes("def analysedAs = params.MAIN_BUILD ? 'main' : \"v${env.APP_VERSION}\""), true);
  strictEqual(stage.indexOf("pinNewCodeToLastRelease()") < analyses && analyses > 0, true);
  strictEqual(stage.includes("if (params.MAIN_BUILD && !analysed) {"), true, "an analysis that did not finish is no verdict");
  strictEqual(stage.indexOf('error("main at ${params.MAIN_BUILD} leaves ${open} open Sonar issue(s)') > stage.indexOf("def gate"), true);
});
