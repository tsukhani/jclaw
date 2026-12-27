// node --test bin/candidate-previous.test.mjs
// Against scratch repositories, whose release commits stand outside main as a red candidate's does once its branch is
// deleted, and a local stub of Jenkins, so no test reaches the real Jenkins or reads ~/.claude.json.

import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { after, before, describe, test } from "node:test";

import { lastCandidate, macRunGap, noteChange, run, secondCandidate } from "./candidate-previous.mjs";
import { withJenkins } from "./jenkins-stub.mjs";

const env = { ...process.env, GIT_CONFIG_GLOBAL: "/dev/null", GIT_CONFIG_NOSYSTEM: "1" };

const PASSED_LOG = [
  "==> Playwright 1.66.0's Chromium 1259 is installed in ~/Library/Caches/ms-playwright: running the live-browser tests too.",
  "BrowserToolTest > opensAPage() PASSED",
  "────────────────────────────────────────────────────────────",
  " jclaw test summary",
  "────────────────────────────────────────────────────────────",
  " backend  : PASSED  (41 classes, 1210 tests, 212s)",
  " frontend : SKIPPED (stylelint, lint and typecheck too: no frontend input changed)",
  "────────────────────────────────────────────────────────────",
  "",
].join("\n");

const FAILED_LOG = PASSED_LOG.replace(" backend  : PASSED  (41 classes, 1210 tests, 212s)",
  " backend  : FAILED  (40 classes passed / 1 failed, 212s)\n            log: logs/test-backend.log");

// What ./jclaw.sh test prints for JCLAW_TEST_BACKEND=none, step 12's scope when no backend input changed.
const NOTHING_TO_RUN_LOG = PASSED_LOG.replace("BrowserToolTest > opensAPage() PASSED",
  "==> Backend tests skipped: the change reaches none.")
  .replace(" backend  : PASSED  (41 classes, 1210 tests, 212s)", " backend  : SKIPPED (the change reaches no backend test)");

const NOTES = "Release v1.0.1\n\n### Chat\n\n- **Replies stream.** They stream now. (JF-1)\n\n"
  + "Co-Authored-By: Someone <noreply@example.invalid>\n";

function repo() {
  const dir = mkdtempSync(join(tmpdir(), "candidate-previous-"));
  const git = (...args) => {
    const r = spawnSync("git", args, { cwd: dir, env, encoding: "utf8" });
    assert.equal(r.status, 0, r.stderr);
    return r.stdout.trim();
  };
  git("init", "-q", "-b", "main");
  for (const [k, v] of [["user.name", "t"], ["user.email", "t@example.invalid"], ["commit.gpgsign", "false"],
    ["tag.gpgsign", "false"]]) git("config", k, v);
  const write = (path, text) => {
    mkdirSync(dirname(join(dir, path)), { recursive: true });
    writeFileSync(join(dir, path), text);
  };
  const commit = (message, files = {}) => {
    for (const [path, text] of Object.entries(files)) write(path, text);
    git("add", "-A", "--", ".", ":!logs");
    git("commit", "-q", "--allow-empty", "-m", message);
    return git("rev-parse", "HEAD");
  };
  // A release commit over `parent` that no branch holds, as a red candidate's is once step 14 deletes its branch.
  const release = (parent, message = NOTES) => git("commit-tree", `${parent}^{tree}`, "-p", parent, "-m", message);
  const macLog = (label, text) => write(`logs/release-check-${label}.log`, text);
  return { dir, git, commit, release, macLog };
}

const build = (number, displayName, result, commit) => ({ number, displayName, result, building: result === null, commit });

describe("a red candidate of the version, with fix commits after its base", () => {
  let r;
  const sha = {};
  before(() => {
    r = repo();
    r.commit("the release", { "app/A.java": "class A {}\n" });
    r.git("tag", "v1.0.0");
    sha.base = r.commit("feat(chat): replies stream (JF-1)", { "app/A.java": "class A { void stream() {} }\n" });
    sha.release = r.release(sha.base);
    sha.fix = r.commit("fix(sonar): the issue v1.0.1-rc.1 left open", { "app/A.java": "final class A { void stream() {} }\n" });
    r.macLog("v1.0.1-rc.1", PASSED_LOG);
  });
  after(() => rmSync(r.dir, { recursive: true, force: true }));

  test("its release commit's parent is the base, and a Sonar fix leaves the notes and lets the Mac run narrow",
    async () => {
      const raw = [{ number: 7, displayName: "v1.0.1-rc.1", result: "FAILURE", building: false, description: null,
        actions: [{}, { lastBuiltRevision: { SHA1: sha.release } }] }];
      await withJenkins({ "/job/JClaw-candidate/api/json": { builds: raw } }, async ({ config }) => {
        assert.deepEqual(await run(["1.0.1"], { configPath: config, cwd: r.dir }), { code: 0, out: [
          "previous v1.0.1-rc.1 #7 FAILURE", `release ${sha.release}`, `base ${sha.base}`, "fixes 1", "notes reuse",
          "mac narrow", `- ${sha.fix.slice(0, 12)} leaves the notes: fix(sonar): the issue v1.0.1-rc.1 left open`,
        ].join("\n") });
      });
    });

  test("the highest rc of the version is the one followed, whatever order Jenkins lists them in", () => {
    const older = r.release(r.git("rev-parse", "v1.0.0"));
    const record = secondCandidate(r.dir, "1.0.1", [build(5, "v1.0.1-rc.1", "FAILURE", older),
      build(6, "v1.0.1-rc.2", "FAILURE", sha.release)]);
    assert.deepEqual([record.label, record.base], ["v1.0.1-rc.2", sha.base]);
  });

  test("no candidate of the version takes the full path", async () => {
    await withJenkins({ "/job/JClaw-candidate/api/json": { builds: [] } }, async ({ config }) => {
      assert.deepEqual(await run(["1.0.1"], { configPath: config, cwd: r.dir }),
        { code: 1, out: "full: no candidate of v1.0.1 among the newest 30 candidate builds" });
    });
  });

  test("a red candidate of another version only takes the full path", () => {
    assert.deepEqual(secondCandidate(r.dir, "1.0.1", [build(9, "v1.0.2-rc.1", "FAILURE", sha.release),
      build(8, "v1.0.10-rc.1", "FAILURE", sha.release), build(4, "v1.0.0-rc.3", "FAILURE", sha.release)]),
    { full: "no candidate of v1.0.1 among the newest 30 candidate builds" });
  });

  test("a last candidate green on Jenkins and on the Mac is no second candidate, even after a red one of the same version", () => {
    for (const [rc, log] of [[2, PASSED_LOG], [3, NOTHING_TO_RUN_LOG]]) {
      r.macLog(`v1.0.1-rc.${rc}`, log);
      assert.deepEqual(secondCandidate(r.dir, "1.0.1", [build(6, `v1.0.1-rc.${rc}`, "SUCCESS", sha.release),
        build(5, "v1.0.1-rc.1", "FAILURE", sha.release)]),
      { full: `v1.0.1-rc.${rc} (#6) is green, so this is no second candidate` });
    }
  });

  test("a green build whose kept Mac log is red, cut short or missing is followed as a red one is, with the Mac run in full", () => {
    r.macLog("v1.0.1-rc.4", FAILED_LOG);
    r.macLog("v1.0.1-rc.5", PASSED_LOG.slice(0, PASSED_LOG.indexOf(" jclaw test summary")));
    for (const [rc, mac] of [[4, "its Mac run failed"], [5, "its Mac run did not finish"], [6, "no log of its Mac run is kept"]]) {
      const record = secondCandidate(r.dir, "1.0.1", [build(8, `v1.0.1-rc.${rc}`, "SUCCESS", sha.release)]);
      assert.deepEqual([record.full, record.label, record.result, record.base, record.fixes?.map((fix) => fix.sha), record.mac],
        [undefined, `v1.0.1-rc.${rc}`, "SUCCESS", sha.base, [sha.fix], mac]);
    }
  });

  test("a green build whose Mac run failed, with main still at its base, is followed with no fix to test", async () => {
    const raw = [{ number: 9, displayName: "v1.0.1-rc.7", result: "SUCCESS", building: false, description: null,
      actions: [{ lastBuiltRevision: { SHA1: r.release(sha.fix) } }] }];
    r.macLog("v1.0.1-rc.7", FAILED_LOG);
    await withJenkins({ "/job/JClaw-candidate/api/json": { builds: raw } }, async ({ config }) => {
      assert.deepEqual(await run(["1.0.1"], { configPath: config, cwd: r.dir }), { code: 0, out: [
        "previous v1.0.1-rc.7 #9 SUCCESS", `release ${raw[0].actions[0].lastBuiltRevision.SHA1}`, `base ${sha.fix}`, "fixes 0",
        "notes reuse", "mac full: its Mac run failed"].join("\n") });
    });
  });

  test("a candidate still building takes the full path", () => {
    assert.deepEqual(secondCandidate(r.dir, "1.0.1", [build(6, "v1.0.1-rc.2", null, sha.release)]),
      { full: "v1.0.1-rc.2 (#6) is still building" });
  });

  test("a red build that recorded no commit takes the full path", () => {
    assert.deepEqual(secondCandidate(r.dir, "1.0.1", [build(6, "v1.0.1-rc.2", "FAILURE", null)]),
      { full: "v1.0.1-rc.2 (#6) records no release commit" });
  });

  test("a release commit this clone does not hold takes the full path", () => {
    assert.deepEqual(secondCandidate(r.dir, "1.0.1", [build(6, "v1.0.1-rc.2", "ABORTED", "0".repeat(40))]),
      { full: `v1.0.1-rc.2's release commit ${"0".repeat(12)} is not in this clone` });
  });

  test("a commit that is not the version's release commit takes the full path", () => {
    assert.deepEqual(secondCandidate(r.dir, "1.0.1", [build(6, "v1.0.1-rc.2", "FAILURE", sha.base)]),
      { full: `v1.0.1-rc.2's commit ${sha.base.slice(0, 12)} is not a release commit of v1.0.1 over one parent` });
    const otherVersion = r.release(sha.base, "Release v1.0.2\n\nnotes\n");
    assert.match(secondCandidate(r.dir, "1.0.1", [build(6, "v1.0.1-rc.2", "FAILURE", otherVersion)]).full,
      /is not a release commit of v1\.0\.1/);
  });

  test("a base main no longer holds, as after a rewrite, takes the full path", () => {
    const rewritten = r.git("commit-tree", `${sha.base}^{tree}`, "-p", "v1.0.0", "-m", "feat(chat): replies stream, reworded (JF-1)");
    const release = r.release(rewritten);
    assert.deepEqual(secondCandidate(r.dir, "1.0.1", [build(6, "v1.0.1-rc.2", "FAILURE", release)]),
      { full: `HEAD no longer holds v1.0.1-rc.2's base ${rewritten.slice(0, 12)}` });
  });
});

describe("what the fix commits change", () => {
  let r;
  const sha = {};
  before(() => {
    r = repo();
    r.commit("the release");
    r.git("tag", "v1.0.0");
    sha.base = r.commit("feat(chat): replies stream (JF-1)", { "app/A.java": "class A {}\n" });
    sha.release = r.release(sha.base);
    sha.test = r.commit("test(loadtest): the read-timeout case takes either message (JF-9)", { "test/LoadTest.java": "x\n" });
    sha.refactor = r.commit("refactor: clear the Sonar findings of the v1.0.1 candidate", { "app/A.java": "final class A {}\n" });
  });
  after(() => rmSync(r.dir, { recursive: true, force: true }));

  test("a commit naming a ticket the notes do not rewrites them, and each fix commit is listed oldest first", () => {
    r.macLog("v1.0.1-rc.1", PASSED_LOG);
    const record = secondCandidate(r.dir, "1.0.1", [build(3, "v1.0.1-rc.1", "FAILURE", sha.release)]);
    assert.deepEqual(record.fixes.map((fix) => [fix.sha, fix.change]),
      [[sha.test, "names JF-9, which the notes do not"], [sha.refactor, null]]);
    assert.deepEqual(record.fixes[0].paths, ["test/LoadTest.java"]);
  });

  test("a release after the base takes the full path", () => {
    const tagged = repo();
    try {
      tagged.commit("the release");
      tagged.git("tag", "v1.0.0");
      const base = tagged.commit("feat: one (JF-1)");
      const release = tagged.release(base, "Release v1.0.2\n\nnotes\n");
      tagged.commit("fix: two (JF-2)");
      tagged.git("tag", "v1.0.1");
      tagged.commit("fix: three (JF-3)");
      assert.deepEqual(secondCandidate(tagged.dir, "1.0.2", [build(3, "v1.0.2-rc.1", "FAILURE", release)]),
        { full: `v1.0.1 came after v1.0.2-rc.1's base ${base.slice(0, 12)}` });
    } finally {
      rmSync(tagged.dir, { recursive: true, force: true });
    }
  });

  test("with no log of the last candidate's Mac run kept, the Mac run takes the full path", () => {
    rmSync(join(r.dir, "logs"), { recursive: true, force: true });
    assert.equal(secondCandidate(r.dir, "1.0.1", [build(3, "v1.0.1-rc.1", "FAILURE", sha.release)]).mac,
      "no log of its Mac run is kept");
  });
});

describe("the notes' rule", () => {
  const notes = "Release v1.0.1\n\n- **Replies stream.** (JF-1, JF-2)\n";
  const commit = (subject, paths = ["app/A.java"]) => ({ subject, paths });

  test("Sonar fixes, refactors and tests with no new ticket leave the notes", () => {
    for (const subject of ["fix(sonar): the seven issues v1.0.1's first candidate left open",
      "refactor: clear the Sonar findings of the v1.0.1 candidate", "test(workspace): write the size first",
      "test: a flaky case is fixed (JF-2)", "chore: tidy", "docs: say why (JF-1)", "style: format", "ci: cache",
      "build: tidy the task"]) {
      assert.equal(noteChange(commit(subject), notes), null, subject);
    }
  });

  test("a ticket the notes do not name rewrites them, whatever the type", () => {
    assert.equal(noteChange(commit("test(loadtest): either message (JF-1462)"), notes), "names JF-1462, which the notes do not");
    assert.equal(noteChange(commit("fix(sonar): the issues of JF-3 and JF-4 (JF-3)"), notes), "names JF-3, JF-4, which the notes do not");
  });

  test("a feature, fix, speed-up or revert in what an install runs rewrites them; one in tests or tooling does not", () => {
    assert.equal(noteChange(commit("fix(chat): a reply no longer stops", ["test/ChatTest.java", "app/Chat.java"]), notes),
      "a fix that changes app/Chat.java");
    assert.equal(noteChange(commit("feat: a page", ["frontend/pages/a.vue", "frontend/pages/b.vue", "frontend/pages/c.vue"]), notes),
      "a feat that changes frontend/pages/a.vue and 2 more");
    assert.equal(noteChange(commit("perf!: a faster boot", ["conf/application.conf"]), notes), "a perf that changes conf/application.conf");
    assert.equal(noteChange(commit("revert: the faster boot", ["app/Boot.java"]), notes), "a revert that changes app/Boot.java");
    assert.equal(noteChange(commit("feat: the guide's page", ["docs/user-guide/a.md"]), notes), "a feat that changes docs/user-guide/a.md");
    assert.equal(noteChange(commit("fix(release): a step", ["bin/a.mjs", ".claude/commands/a.md", "docs/agents/a.md", "test/A.java",
      "frontend/test/a.test.ts", "frontend/tests/a.spec.ts", ".githooks/pre-push", "archunit_store/a", "AGENTS.md", "CLAUDE.md"]), notes),
    null);
  });

  test("a dependency change rewrites them, and a subject of another shape is not judged to leave them", () => {
    assert.equal(noteChange(commit("chore(deps): update okhttp to v5.4", ["gradle.lockfile"]), notes),
      "changes a dependency, which the notes list");
    assert.equal(noteChange(commit("fix(deps, chat): two things"), notes), "changes a dependency, which the notes list");
    assert.equal(noteChange(commit("Make replies faster"), notes), "its subject has no conventional type to judge it by");
    assert.equal(noteChange(commit("wip: replies"), notes), "its type wip is not one the notes leave out");
  });
});

describe("a candidate's Mac run", () => {
  test("a run that ended with the live-browser tests on and nothing failed passed", () => {
    assert.equal(macRunGap(PASSED_LOG), null);
    assert.equal(macRunGap(PASSED_LOG.replace("opensAPage() PASSED", "opensAPage() FAILED")), null,
      "only the summary's verdict counts");
  });

  test("a run with no backend test to run passed, whether or not the browser its tests need is installed", () => {
    assert.equal(macRunGap(NOTHING_TO_RUN_LOG), null);
    assert.equal(macRunGap(NOTHING_TO_RUN_LOG.replace("running the live-browser tests too.", "the live-browser tests stay skipped.")), null);
  });

  test("a missing log, a run without the live-browser tests, one cut short or one that failed did not", () => {
    assert.equal(macRunGap(null), "no log of its Mac run is kept");
    assert.equal(macRunGap(PASSED_LOG.replace("running the live-browser tests too.", "the live-browser tests stay skipped.")),
      "its Mac run left the live-browser tests out");
    for (const end of [0, PASSED_LOG.indexOf(" jclaw test summary"), PASSED_LOG.indexOf(" backend  : "), PASSED_LOG.indexOf(" frontend : ")]) {
      assert.equal(macRunGap(PASSED_LOG.slice(0, end)), "its Mac run did not finish", `cut at ${end}`);
    }
    assert.equal(macRunGap(FAILED_LOG), "its Mac run failed");
    assert.equal(macRunGap(PASSED_LOG.replace(" frontend : SKIPPED", " frontend : FAILED ")), "its Mac run failed");
  });
});

describe("asked whether one candidate's Mac run passed, as /deploy asks", () => {
  let r;
  before(() => {
    r = repo();
    r.macLog("v1.0.1-rc.1", FAILED_LOG);
    r.macLog("v1.0.1-rc.2", PASSED_LOG);
    r.macLog("v1.0.1-rc.3", NOTHING_TO_RUN_LOG);
    r.macLog("v1.0.1-rc.4", PASSED_LOG.slice(0, PASSED_LOG.indexOf(" jclaw test summary")));
  });
  after(() => rmSync(r.dir, { recursive: true, force: true }));
  // No config: the question is answered from the log alone, with Jenkins out of reach too.
  const ask = (...labels) => run(["mac", ...labels], { configPath: "/nonexistent", cwd: r.dir });

  test("exits 0 for a run that passed or had nothing to run", async () => {
    for (const rc of [2, 3]) {
      assert.deepEqual(await ask(`v1.0.1-rc.${rc}`), { code: 0, out: `logs/release-check-v1.0.1-rc.${rc}.log: its Mac run passed` });
    }
  });

  test("exits 1 naming why for a run that failed, was cut short or left no log", async () => {
    for (const [rc, why] of [[1, "its Mac run failed"], [4, "its Mac run did not finish"], [5, "no log of its Mac run is kept"]]) {
      assert.deepEqual(await ask(`v1.0.1-rc.${rc}`), { code: 1, out: `logs/release-check-v1.0.1-rc.${rc}.log: ${why}` });
    }
  });

  test("exits 2 for anything but one candidate's label", async () => {
    const refused = { code: 2, err: "give the candidate's label, such as v1.1.20-rc.4" };
    for (const labels of [[], ["1.0.1"], ["v1.0.1"], ["v1.0.1-rc.2.log"], ["../v1.0.1-rc.2"], ["v1.0.1-rc.2", "v1.0.1-rc.3"]]) {
      assert.deepEqual(await ask(...labels), refused, labels.join(" "));
    }
  });
});

describe("the choice of the last candidate", () => {
  test("takes the highest rc of exactly that version", () => {
    const builds = [build(9, "v1.0.10-rc.4", "FAILURE"), build(8, "v1.0.1-rc.2", "FAILURE"), build(7, "v1.0.1-rc.1", "SUCCESS"),
      build(6, "#6", "FAILURE"), build(5, undefined, "FAILURE")];
    assert.deepEqual(lastCandidate(builds, "1.0.1"), { build: builds[1], rc: 2 });
    assert.equal(lastCandidate(builds, "1.0.2"), null);
  });
});

describe("refusals", () => {
  test("a malformed version, or a config naming no Jenkins, exits 2", async () => {
    assert.deepEqual(await run(["v1.0.1"], { configPath: "/nonexistent", cwd: tmpdir() }),
      { code: 2, err: "give the release's version, such as 1.1.20" });
    assert.deepEqual(await run([], { configPath: "/nonexistent", cwd: tmpdir() }),
      { code: 2, err: "give the release's version, such as 1.1.20" });
    assert.deepEqual(await run(["1.0.1"], { configPath: "/nonexistent", cwd: tmpdir() }),
      { code: 2, err: "no jenkins MCP server with an Authorization header in /nonexistent" });
  });

  test("a Jenkins that refuses exits 2 rather than taking any path", async () => {
    await withJenkins({ "/job/JClaw-candidate/api/json": 503 }, async ({ config }) => {
      assert.deepEqual(await run(["1.0.1"], { configPath: config, cwd: tmpdir() }),
        { code: 2, err: "Jenkins could not be asked: Jenkins answered 503 for /job/JClaw-candidate/api/json" });
    });
  });
});
