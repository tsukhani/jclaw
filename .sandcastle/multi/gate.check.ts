import { HOME } from "./check-home.ts";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import * as fs from "node:fs";
import * as path from "node:path";
import { test } from "node:test";
import { commit, gitIn, newRepo } from "./check-repo.ts";
import type { Exec, Failure, GateResult, Settings, TestCommand, TestId } from "./contract.ts";
import { gate, gateLines } from "./gate.ts";
import { SETTINGS_PATH, parseSettings } from "./settings.ts";

// Each side, main and the story's branch, is a folder with four scripts of its own: what `setup`, `check`, a test
// command's `run` and its `rerun` do there. The gate drives them in a real shell; only git is played, but for one case.
type Scripts = { setup?: string; check?: string; run?: string; again?: string };
const example = parseSettings(fs.readFileSync(path.join(import.meta.dirname, "examples/leaveflow", SETTINGS_PATH), "utf8"));
const command = (name: string, each = "{name}"): TestCommand => ({ name, run: `sh ${name}.sh`, reports: `${name}/*.xml`, rerun: { run: `sh ${name}-again.sh {tests}`, each } });
const settingsOf = (tests: TestCommand[] = [command("tests")]): Settings => ({ ...example, setup: "sh setup.sh", check: "sh check.sh", tests, limits: { ...example.limits, commandMinutes: 1 } });

const shellIn = (cwd: string, text: string): Awaited<ReturnType<Exec>> => {
  const { stdout, status } = spawnSync("/bin/sh", ["-c", text], { cwd, maxBuffer: 1 << 28 });
  // The container's exec decodes its output piece by piece, wherever a piece happens to end.
  let decoded = "";
  for (let i = 0; i < stdout.length; i += 5) decoded += stdout.subarray(i, i + 5).toString();
  return { stdout: decoded, exitCode: status ?? 1 };
};

let made = 0;
const story = (main: Scripts, branch: Scripts, name = "tests") => {
  const root = path.join(HOME, `story-${++made}`);
  const asked = path.join(root, "asked");
  const add = (side: string, files: Record<string, string | undefined>) => {
    fs.mkdirSync(path.join(root, side), { recursive: true });
    for (const [file, body] of Object.entries(files)) {
      fs.writeFileSync(path.join(root, side, `${file}.sh`), `echo "${side} ${file}\${*:+ $*}" >> '${asked}'\n${body ?? "true"}\n`);
    }
  };
  for (const [side, s] of Object.entries({ main, branch })) add(side, { setup: s.setup, check: s.check, [name]: s.run, [`${name}-again`]: s.again ?? s.run });
  let side = "branch";
  const s = {
    root,
    add,
    cutFrom: "c0",
    judge: (settings = settingsOf()) =>
      gate(
        settings,
        async (text) => {
          if (text === "git merge-base HEAD 'main'") return { stdout: `${s.cutFrom}\n`, exitCode: 0 };
          if (text === `git switch --quiet --detach ${s.cutFrom}`) return { stdout: "", exitCode: side === "main" ? 0 : 1 };
          return shellIn(path.join(root, side), text);
        },
        async (body) => {
          side = "main";
          try {
            return await body();
          } finally {
            side = "branch";
          }
        },
      ),
    // What ran since the last call, in order, by side.
    ran: () => {
      const lines = fs.readFileSync(asked, "utf8").trim().split("\n");
      fs.writeFileSync(asked, "");
      return lines;
    },
  };
  return s;
};

const writes = (xml: string, exitCode = 0, dir = "tests") => {
  const file = path.join(HOME, `report-${++made}.xml`);
  fs.writeFileSync(file, xml);
  return `mkdir -p ${dir} && cp '${file}' ${dir}/junit.xml; exit ${exitCode}`;
};
const escape = (text: string) => text.replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll('"', "&quot;");
// A report of tests given as "name", "name failed" or "name skipped".
const xmlOf = (...tests: string[]) =>
  `<testsuites><testsuite name="Suite">${tests.map((t) => {
    const [, name, outcome] = /^(.*?)(?: (failed|skipped))?$/s.exec(t)!;
    return `<testcase classname="Suite" name="${escape(name)}">${outcome === "failed" ? '<failure message="wrong"/>' : outcome ? "<skipped/>" : ""}</testcase>`;
  }).join("")}</testsuite></testsuites>`;
const reports = (...tests: string[]) => writes(xmlOf(...tests), tests.some((t) => t.endsWith(" failed")) ? 1 : 0);

const names = (list: (Failure | TestId)[]) => list.map((f) => ("command" in f ? (f.test?.name ?? f.command) : f.name));
const seen = (r: GateResult) => ({ fresh: names(r.fresh), onBaseToo: names(r.onBaseToo), flakes: names(r.flakes), deleted: names(r.deleted), skipped: names(r.skipped) });
const nothing = { fresh: [], onBaseToo: [], flakes: [], deleted: [], skipped: [] };
const thrown = async (judged: Promise<GateResult>): Promise<string> => judged.then((r) => `judged: ${r.summary}`, (error: Error) => error.message);

// Reports of Vitest 5.0.5 and cargo-nextest 0.9.155 for one small booking library, from containers. On main one test
// fails, for want of a printer. The branch breaks the price that test's file also checks, adds a file with a failing
// test, removes one test and skips one. One test failed in the full run only.
const RUNNERS = [
  {
    runner: "vitest",
    each: "{classname}",
    again: "tests/booking.test.ts tests/guests.test.ts",
    againOnMain: "tests/booking.test.ts",
    seen: {
      fresh: ['booking > quotes <b>"two" & more</b> für 2 Gäste', "tests/guests.test.ts"],
      onBaseToo: ["booking > prints on the shop's printer"],
      flakes: ["booking > answers in time"],
      deleted: ["booking > refuses a stay of no nights"],
      skipped: ["booking > holds a room for an hour"],
    },
    summary: "check passed; vitest: 4 passed, 2 new failures, 1 that main has too, 1 that passed when run again, 1 no longer run, 1 now skipped",
  },
  {
    runner: "nextest",
    each: "{name}",
    again: "tests::answers_in_time tests::quotes_two_nights tests::prints_on_the_shops_printer counts_the_guests",
    againOnMain: "tests::prints_on_the_shops_printer",
    // cargo-nextest leaves an ignored test out of its report.
    seen: {
      fresh: ["tests::quotes_two_nights", "counts_the_guests"],
      onBaseToo: ["tests::prints_on_the_shops_printer"],
      flakes: ["tests::answers_in_time"],
      deleted: ["tests::holds_a_room_for_an_hour", "tests::refuses_a_stay_of_no_nights"],
      skipped: [],
    },
    summary: "check passed; nextest: 2 passed, 2 new failures, 1 that main has too, 1 that passed when run again, 2 no longer run",
  },
];
for (const { runner, each, again, againOnMain, seen: expected, summary } of RUNNERS) {
  test(`${runner}'s reports: what is new, what main has too, what passed again and what the branch no longer tests`, async () => {
    const copy = (name: string, exitCode: number) => writes(fs.readFileSync(path.join(import.meta.dirname, "fixtures", runner, `${name}.xml`), "utf8"), exitCode, runner);
    const s = story({ run: copy("main", 1) }, { run: copy("branch", 1), again: copy("alone", 1) }, runner);
    const result = await s.judge(settingsOf([command(runner, each)]));
    assert.deepEqual(seen(result), expected);
    assert.equal(result.summary, summary);
    assert.deepEqual(s.ran(), ["branch setup", "branch check", `branch ${runner}`, `branch ${runner}-again ${again}`, "main setup", `main ${runner}`, `main ${runner}-again ${againOnMain}`, "branch setup"]);
  });
}

test("a branch that breaks nothing passes, and its failures and tests are named by command, class and name", async () => {
  const clean = await story({ run: reports("a", "b", "off skipped") }, { run: reports("a", "b", "c", "off skipped") }).judge();
  assert.deepEqual(clean, { ...nothing, summary: "check passed; tests: 3 passed, no new failures" });
  const red = await story({ run: reports("a", "gone") }, { run: reports("a failed") }).judge();
  assert.deepEqual(red, {
    ...nothing,
    fresh: [{ command: "tests", test: { suite: "tests", classname: "Suite", name: "a" }, message: "wrong" }],
    deleted: [{ suite: "tests", classname: "Suite", name: "gone" }],
    summary: "check passed; tests: 0 passed, 1 new failure, 1 no longer run",
  });
});

const whole = xmlOf("a", "b");
const BROKEN: [what: string, run: string, says: string][] = [
  ["no report", "echo no such module; exit 1", "wrote no report at tests/*.xml and ended with exit code 1\nno such module"],
  ["no report, though it says it went well", "true", "wrote no report at tests/*.xml and ended with exit code 0"],
  ["an empty file", writes("", 1), "wrote a report the gate cannot read, tests/junit.xml: it is empty, cut off or not XML. It ended with exit code 1"],
  ["a report cut off after a test that passed", writes(whole.slice(0, whole.indexOf('<testcase classname="Suite" name="b"'))), "wrote a report the gate cannot read, tests/junit.xml: it is empty, cut off or not XML. It ended with exit code 0"],
  ["a cut-off report beside a whole one", `${writes(whole).replace("; exit 0", "")}; echo '<testsuite>' > tests/other.xml`, "wrote a report the gate cannot read, tests/other.xml: it is empty, cut off or not XML. It ended with exit code 0"],
  ["a report with no test in it", writes("<testsuites/>"), "wrote a report in which no test ran and ended with exit code 0"],
  ["a report of skipped tests alone", reports("a skipped"), "wrote a report in which no test ran and ended with exit code 0"],
  ["a report with no failure from a run that failed", writes(whole, 1), "named no failing test in its report but ended with exit code 1"],
  ["a run that was killed, with whole reports of the tests it had finished", writes(xmlOf("a", "old failed"), 137), "ended with exit code 137"],
];
for (const [what, run, says] of BROKEN) {
  test(`${what} holds the story back`, async () => {
    const result = await story({ run: reports("a") }, { run }).judge();
    assert.deepEqual(result, { ...nothing, fresh: [{ command: "tests", message: `tests ${says}` }], summary: `check passed; tests ${says.split("\n")[0]}` });
  });
}

test("a run that breaks off on main too has judged nothing, and is an error", async () => {
  const run = "echo out of memory; exit 137";
  assert.equal(await thrown(story({ run }, { run }).judge()), "tests ended with exit code 137\nout of memory\nOn main it ended with exit code 137\nout of memory");
});

test("a run past its time limit is stopped, and the whole report it had written does not count", async () => {
  const settings = { ...settingsOf(), limits: { ...example.limits, commandMinutes: 0.03 } };
  const result = await story({ run: reports("a") }, { run: `${writes(whole).replace("; exit 0", "")}; sleep 20` }).judge(settings);
  assert.deepEqual(result.fresh, [{ command: "tests", message: "tests did not finish within 0.03 minutes" }]);
});

test("a report left by an earlier run does not stand in for the one this run did not write", async () => {
  const s = story({ run: reports("a") }, { run: "true" });
  fs.mkdirSync(path.join(s.root, "branch/tests"));
  fs.writeFileSync(path.join(s.root, "branch/tests/junit.xml"), whole);
  assert.equal((await s.judge()).summary, "check passed; tests wrote no report at tests/*.xml and ended with exit code 0");
});

test("on a base branch whose run shows nothing, every failure counts, and the summary says what is not known", async () => {
  const result = await story({ run: "exit 3" }, { run: reports("a", "b failed") }).judge();
  assert.deepEqual(seen(result), { ...nothing, fresh: ["b"] });
  assert.equal(result.summary, "check passed; tests: 1 passed, 1 new failure; what this branch no longer runs is not known, since on main tests wrote no report at tests/*.xml and ended with exit code 3");
});

test("of tests that share a name, as many may fail as fail on main", async () => {
  const main = { run: reports("[1] x failed", "[1] x failed", "[1] x") };
  assert.deepEqual(seen(await story(main, { run: reports("[1] x failed", "[1] x failed", "[1] x") }).judge()), { ...nothing, onBaseToo: ["[1] x", "[1] x"] });
  assert.deepEqual(seen(await story(main, { run: reports("[1] x failed", "[1] x failed", "[1] x failed") }).judge()), { ...nothing, fresh: ["[1] x", "[1] x", "[1] x"] });
  assert.deepEqual(seen(await story(main, { run: reports("[1] x failed", "[1] x failed") }).judge()), { ...nothing, onBaseToo: ["[1] x", "[1] x"], deleted: ["[1] x"] });
});

test("tests of one name in two classes, or in two files, are told apart", async () => {
  const run = (...failing: string[]) =>
    writes(`<testsuite>${["A|a.py", "B|a.py", "A|b.py"].map((id) => {
      const [classname, file] = id.split("|");
      return `<testcase name="t" classname="${classname}" file="${file}">${failing.includes(id) ? "<failure/>" : ""}</testcase>`;
    }).join("")}</testsuite>`, 1);
  const { fresh, onBaseToo } = await story({ run: run("A|a.py") }, { run: run("A|a.py", "B|a.py", "A|b.py") }).judge();
  const where = (list: Failure[]) => list.map(({ test }) => `${test?.classname}|${test?.file}`);
  assert.deepEqual([where(fresh), where(onBaseToo)], [["B|a.py", "A|b.py"], ["A|a.py"]]);
});

test("a failure is cleared only by passing in the rerun", async () => {
  const main = { run: reports("a", "b") };
  const run = reports("a failed", "b failed");
  const rerun = async (again: string) => seen(await story(main, { run, again }).judge());
  assert.deepEqual(await rerun(reports("a", "b failed")), { ...nothing, fresh: ["b"], flakes: ["a"] });
  assert.deepEqual(await rerun(reports("a", "b skipped")), { ...nothing, fresh: ["b"], flakes: ["a"] });
  assert.deepEqual(await rerun(reports("a")), { ...nothing, fresh: ["b"], flakes: ["a"] });
  assert.deepEqual(await rerun("exit 1"), { ...nothing, fresh: ["a", "b"] });
});

test("a test that fails on main only now and then excuses nothing", async () => {
  const s = story({ run: reports("a failed"), again: reports("a") }, { run: reports("a failed") });
  assert.deepEqual(seen(await s.judge()), { ...nothing, fresh: ["a"] });
});

test("a repository that cannot choose its tests runs its whole suite again", async () => {
  const { rerun: _, ...whole } = command("tests");
  const s = story({ run: reports("a", "old failed") }, { run: reports("a failed", "old failed") });
  assert.deepEqual(seen(await s.judge(settingsOf([whole]))), { ...nothing, fresh: ["a"], onBaseToo: ["old"] });
  assert.deepEqual(s.ran(), ["branch setup", "branch check", "branch tests", "branch tests", "main setup", "main tests", "main tests", "branch setup"]);
});

test("a test's name reaches the rerun as it is written, whatever the shell makes of its characters", async () => {
  const name = `it's "$(touch hacked)" & \`x\` $& für * \\n`;
  const s = story({ run: reports("a") }, { run: reports(`${name} failed`), again: `[ "$#" = 1 ] && [ "$1" = "$(cat name)" ] && ${reports(name)}` });
  fs.writeFileSync(path.join(s.root, "branch/name"), name);
  assert.deepEqual(seen(await s.judge()).flakes, [name]);
  assert.equal(fs.existsSync(path.join(s.root, "branch/hacked")), false);
});

test("more names than one command line takes run the whole suite again", async () => {
  const many = (count: number) => Array.from({ length: count }, (_, i) => `${String(i).padStart(93, "x")} failed`);
  for (const [count, how] of [[900, "tests-again"], [1000, "tests"]] as const) {
    const s = story({ run: reports("a") }, { run: reports(...many(count)) });
    assert.equal((await s.judge()).fresh.length, count);
    assert.equal(s.ran()[3].split(" ")[1], how);
  }
});

test("each of several test commands is judged, and a failure in either holds the story back", async () => {
  const s = story({ run: writes(whole, 0, "backend") }, { run: writes(whole, 0, "backend") }, "backend");
  const red = writes(xmlOf("a failed"), 1, "frontend");
  s.add("main", { frontend: writes(whole, 0, "frontend") });
  s.add("branch", { frontend: red, "frontend-again": red });
  const result = await s.judge(settingsOf([command("backend"), command("frontend")]));
  assert.deepEqual(result.fresh, [{ command: "frontend", test: { suite: "frontend", classname: "Suite", name: "a" }, message: "wrong" }]);
  assert.equal(result.summary, "check passed; backend: 2 passed, no new failures; frontend: 0 passed, 1 new failure, 1 no longer run");
});

test("a check the branch breaks goes back for repair before any test runs, and one main fails too does not count", async () => {
  const run = reports("a");
  const fails = "printf '\\033[31mline too long\\033[0m\\n'; exit 2";
  const broken = story({ run }, { run, check: fails });
  assert.deepEqual(await broken.judge(), { ...nothing, fresh: [{ command: "check", message: "check ended with exit code 2\nline too long" }], summary: "check failed, so the tests did not run" });
  assert.deepEqual(broken.ran(), ["branch setup", "branch check", "main setup", "main check", "branch setup"]);
  const old = story({ run, check: fails }, { run, check: fails });
  assert.deepEqual(await old.judge(), { ...nothing, onBaseToo: [{ command: "check", message: "check ended with exit code 2\nline too long" }], summary: "check fails on main too; tests: 1 passed, no new failures" });
  // Where main cannot be set up, nothing shows that its check fails.
  assert.deepEqual(names((await story({ run, check: fails, setup: "exit 1" }, { run, check: fails }).judge()).fresh), ["check"]);
});

test("a setup the branch breaks holds it back, and one that fails on main too is an error", async () => {
  const run = reports("a");
  const broken = story({ run }, { run, setup: "echo lock file is out of date; exit 1" });
  assert.deepEqual(await broken.judge(), { ...nothing, fresh: [{ command: "setup", message: "setup ended with exit code 1\nlock file is out of date" }], summary: "setup failed, so nothing else ran" });
  assert.equal(await thrown(story({ run, setup: "exit 1" }, { run, setup: "exit 1" }).judge()), "setup ended with exit code 1\nOn main it ended with exit code 1");
  assert.equal(await thrown(story({ run }, { run, setup: "mkdir ran" }).judge()).then((said) => said.split("\n")[0]), "back on the branch, setup ended with exit code 1");
});

test("main is judged with its own dependencies, so a test the branch's new version breaks is not one main fails too", async () => {
  const run = `if [ "$(cat ../version)" = 2 ]; then ${reports("a failed")}; else ${reports("a")}; fi`;
  const s = story({ setup: "echo 1 > ../version", run }, { setup: "echo 2 > ../version", run });
  assert.deepEqual(seen(await s.judge()), { ...nothing, fresh: ["a"] });
  assert.equal(s.ran().at(-1), "branch setup");
});

test("the branch is compared with the commit it was cut from, so a test main has gained since is not one it deletes", async () => {
  const repo = newRepo("story");
  const files = (...tests: string[]) => ({ "setup.sh": "", "check.sh": "", "tests.sh": reports(...tests), ".gitignore": "tests\n" });
  commit(repo, "main", files("a", "gone"));
  commit(repo, "story", files("a"));
  commit(repo, "main", files("a", "gone", "newer"));
  gitIn(repo, "switch", "--quiet", "story");
  const result = await gate(settingsOf(), async (text) => shellIn(repo, text), async (body) => {
    gitIn(repo, "switch", "--quiet", "--detach", "main");
    try {
      return await body();
    } finally {
      gitIn(repo, "switch", "--quiet", "story");
    }
  });
  assert.deepEqual(seen(result), { ...nothing, deleted: ["gone"] });
});

test("main's tests run once for a story until its branch is rebased, and a run there that showed nothing is not kept", async () => {
  const mainRuns = async (s: ReturnType<typeof story>, settings: Settings) => {
    await s.judge(settings);
    return s.ran().filter((line) => line === "main tests").length;
  };
  const settings = settingsOf();
  const s = story({ run: reports("a") }, { run: reports("a") });
  const first = await mainRuns(s, settings), again = await mainRuns(s, settings);
  s.cutFrom = "c1";
  assert.deepEqual([first, again, await mainRuns(s, settings)], [1, 0, 1]);
  const red = story({ run: "exit 1" }, { run: reports("a") });
  assert.deepEqual([await mainRuns(red, settings), await mainRuns(red, settings)], [1, 1]);
});

const wiki = { code: (t: string) => `{{${t}}}`, heading: (t: string) => t, bullet: (t: string) => `* ${t}`, met: "", unmet: "" };
test("the ticket comment names what did not count and every test the story deletes or skips", async () => {
  const main = { check: "exit 1", run: reports("a", "old failed", "gone", "held", "slow") };
  const result = await story(main, { check: "exit 1", run: reports("a", "old failed", "held skipped", "slow failed"), again: reports("old failed", "slow") }).judge();
  assert.deepEqual(gateLines(result, wiki), [
    "* check fails on main too; tests: 1 passed, no new failures, 1 that main has too, 1 that passed when run again, 1 no longer run, 1 now skipped",
    "* Fails on the base branch too, so not counted: {{check}}, {{tests: Suite > old}}",
    "* Failed and then passed when run again, so not counted: {{tests: Suite > slow}}",
    "* (!) Runs on the base branch and no longer on this one: {{tests: Suite > gone}}",
    "* (!) Runs on the base branch and is skipped on this one: {{tests: Suite > held}}",
  ]);
  assert.deepEqual(gateLines({ ...nothing, summary: "check passed" }, wiki), ["* check passed"]);
  assert.equal(gateLines({ ...nothing, summary: "", deleted: [{ suite: "s", classname: "C", name: "two\n  lines" }] }, wiki)[1], "* (!) Runs on the base branch and no longer on this one: {{s: C > two lines}}");
});

test("a list in the ticket comment stops at 5,000 characters and counts the rest", () => {
  const deleted = (count: number): TestId[] => Array.from({ length: count }, () => ({ suite: "s", file: "a.py", classname: "C", name: "x".repeat(100 - "s: a.py > C > ".length) }));
  const line = (count: number) => gateLines({ ...nothing, deleted: deleted(count), summary: "" }, wiki)[1];
  assert.equal(line(50).match(/\{\{/g)?.length, 50);
  assert.equal(line(50).endsWith("x}}"), true);
  assert.equal(line(52).match(/\{\{/g)?.length, 50);
  assert.equal(line(52).endsWith("x}} and 2 more"), true);
});
