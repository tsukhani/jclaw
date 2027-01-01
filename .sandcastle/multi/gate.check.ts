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
  // One letter for each process the container ended for want of memory.
  const ended = path.join(root, "ended");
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
    switches: true,
    judge: (settings = settingsOf()) =>
      gate(
        settings,
        async (text) => {
          if (text === "git merge-base HEAD 'main'") return { stdout: `${s.cutFrom}\n`, exitCode: 0 };
          if (text === `git switch --quiet --detach ${s.cutFrom}`) return { stdout: "", exitCode: s.switches && side === "main" ? 0 : 1 };
          if (text.includes("memory.events")) return { stdout: `oom 9\noom_kill ${fs.existsSync(ended) ? fs.readFileSync(ended, "utf8").length : 0}\n`, exitCode: 0 };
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
    ended,
    // What ran since the last call, in order, by side.
    ran: () => {
      const lines = fs.readFileSync(asked, "utf8").trim().split("\n");
      fs.writeFileSync(asked, "");
      return lines;
    },
  };
  return s;
};

const saves = (xml: string, to = "tests/junit.xml") => {
  const file = path.join(HOME, `report-${++made}.xml`);
  fs.writeFileSync(file, xml);
  return `mkdir -p ${path.dirname(to)} && cp '${file}' ${to}`;
};
const writes = (xml: string, exitCode = 0, dir = "tests") => `${saves(xml, `${dir}/junit.xml`)}; exit ${exitCode}`;
const escape = (text: string) => text.replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll('"', "&quot;");
// A report of tests given as "name", "name failed" or "name skipped".
const parsed = (test: string) => /^(.*?)(?: (failed|skipped))?$/s.exec(test)!.slice(1);
const caseOf = (test: string) => {
  const [name, outcome] = parsed(test);
  return `<testcase classname="Suite" name="${escape(name)}">${outcome === "failed" ? '<failure message="wrong"/>' : outcome ? "<skipped/>" : ""}</testcase>`;
};
const xmlOf = (...tests: string[]) => `<testsuites><testsuite name="Suite">${tests.map(caseOf).join("")}</testsuite></testsuites>`;
const reports = (...tests: string[]) => writes(xmlOf(...tests), tests.some((t) => t.endsWith(" failed")) ? 1 : 0);
// A rerun as a real runner does it: of `tests`, the ones it is asked for, and an error when it is asked for none of them.
const picks = (...tests: string[]) =>
  `code=0; found=; for t; do case "$t" in ${tests.map((t) => `${parsed(t)[0]}) found="$found"'${caseOf(t)}'; ${t.endsWith(" failed") ? "code=1" : ""} ;;`).join(" ")} esac; done
  [ -n "$found" ] || { echo no such test; exit 4; }
  mkdir -p tests; echo "<testsuite>$found</testsuite>" > tests/junit.xml; exit $code`;
const once = (first: string, then: string) => `if [ ! -e once ]; then touch once; ${first}; else ${then}; fi`;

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
  ["a cut-off report beside a whole one", `${saves(whole)}; echo '<testsuite>' > tests/other.xml`, "wrote a report the gate cannot read, tests/other.xml: it is empty, cut off or not XML. It ended with exit code 0"],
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

// A run that writes a file for each class, as Gradle's does: one failure main has too, then a class whose process died in
// `inIt`, and none for the class after it.
const DIED = (inIt: string) => `${saves(xmlOf("old failed", "ok"), "tests/Old.xml")}; ${saves(xmlOf(`${inIt} skipped`), "tests/New.xml")}; echo the process died; exit 1`;
const ON_MAIN = { run: reports("old failed", "ok", "mid", "last") };
const heldFor = async (story: { judge: () => Promise<GateResult> }) => {
  const { fresh, summary, ...rest } = await story.judge();
  assert.deepEqual(rest, { onBaseToo: [], flakes: [], deleted: [], skipped: [] });
  assert.deepEqual([fresh.length, summary], [1, `check passed; ${fresh[0].message.split("\n")[0]}`]);
  return fresh[0].message;
};

test("a run that broke off after a failure main has too holds the story back", async () => {
  const broke = "tests broke off: it ended with exit code 1, and tests it left out run when asked for by name";
  const s = story(ON_MAIN, { run: DIED("mid"), again: picks("old failed", "ok", "mid", "last") });
  assert.equal(await heldFor(s), `${broke}\nLeft out: Suite > last, Suite > mid\nthe process died`);
  assert.deepEqual(s.ran().slice(-2), ["branch setup", "branch tests-again ok last mid"]);
  // One of them is enough: the story may have removed the other.
  assert.equal(await heldFor(story(ON_MAIN, { run: DIED("mid"), again: picks("old failed", "ok", "last") })), `${broke}\nLeft out: Suite > last, Suite > mid\nthe process died`);
  // Main does not know the test it died in, which the story adds.
  assert.equal(await heldFor(story({ run: reports("old failed", "ok") }, { run: DIED("new"), again: picks("old failed", "ok", "new failed") })), `${broke}\nLeft out: Suite > new\nthe process died`);
});

test("a run that breaks off each time holds the story back too, since nothing shows the story removed what it left out", async () => {
  const may = "tests may have broken off: it ended with exit code 1, and the rerun of the tests it left out";
  const left = "Left out: Suite > last, Suite > mid";
  const held = (again: string) => heldFor(story(ON_MAIN, { run: DIED("mid"), again: `[ "$*" = old ] && { ${reports("old failed")}; }; ${again}` }));
  assert.equal(await held(`${saves(xmlOf("ok", "mid skipped"))}; echo died again; exit 1`), `${may} named no failing test in its report but ended with exit code 1\n${left}\ndied again`);
  assert.equal(await held("echo died again; exit 1"), `${may} wrote no report at tests/*.xml and ended with exit code 1\n${left}\ndied again`);
  // The rerun's own failure could hide it the same way.
  assert.equal(await held(`${saves(xmlOf("ok failed", "mid skipped"))}; echo died again; exit 1`), `${may} ended with exit code 1\n${left}\ndied again`);
});

test("a test reported as skipped that its rerun does not name holds the story back", async () => {
  const may = "tests may have broken off: it ended with exit code 1, and the rerun of the tests it left out does not name every one it reported as skipped";
  // How Gradle reports a class whose process died before its first test.
  const lost = xmlOf("old failed", "ok", "held skipped", "New skipped").replace('"Suite" name="New"', '"Gradle Test Run :test" name="New"');
  const s = story({ run: reports("old failed", "ok", "gone", "held") }, { run: `${saves(lost)}; echo the process died; exit 1`, again: picks("old failed", "ok", "held skipped") });
  assert.equal(await heldFor(s), `${may}\nLeft out: Gradle Test Run :test > New\nthe process died`);
  assert.equal(s.ran().at(-1), "branch tests-again ok gone held New");
  // The same for a test main runs.
  assert.equal(await heldFor(story(ON_MAIN, { run: DIED("mid"), again: picks("old failed", "ok") })), `${may}\nLeft out: Suite > mid\nthe process died`);
});

test("tests the story removes or skips beside a failure main has too are only named", async () => {
  const s = story({ run: reports("old failed", "ok", "gone", "held") }, { run: reports("old failed", "ok", "held skipped", "new skipped"), again: picks("old failed", "ok", "held skipped", "new skipped") });
  assert.deepEqual(seen(await s.judge()), { ...nothing, onBaseToo: ["old"], deleted: ["gone"], skipped: ["held"] });
  // The runner ends with an error when it finds none of the tests it is asked for, hence `ok`.
  assert.equal(s.ran().at(-1), "branch tests-again ok gone held new");
  const oneOfTwo = story({ run: reports("old failed", "twice", "twice") }, { run: reports("old failed", "twice"), again: picks("old failed", "twice") });
  assert.deepEqual(seen(await oneOfTwo.judge()), { ...nothing, onBaseToo: ["old"], deleted: ["twice"] });
});

test("the passed test in that rerun shares no name there with one that failed", async () => {
  const [old, ok, gone] = [`${caseOf("old failed")}${caseOf("fine")}`, caseOf("ok").replace("Suite", "Ok"), caseOf("gone").replace("Suite", "Gone")];
  const run = (...cases: string[]) => writes(`<testsuite>${cases.join("")}</testsuite>`, 1);
  const s = story({ run: run(old, ok, gone) }, { run: run(old, ok), again: `case "$*" in *Suite*) ${run(old)};; *) ${writes(`<testsuite>${ok}</testsuite>`)};; esac` });
  assert.deepEqual(seen(await s.judge(settingsOf([command("tests", "{classname}")]))), { ...nothing, onBaseToo: ["old"], deleted: ["gone"] });
  assert.equal(s.ran().at(-1), "branch tests-again Ok Gone");
});

test("without a rerun of its own, a repository's whole suite must end well to show that the story removed a test", async () => {
  const { rerun: _, ...whole } = command("tests");
  const main = { run: reports("old failed", "ok", "gone") };
  const red = await story(main, { run: reports("old failed", "ok") }).judge(settingsOf([whole]));
  assert.deepEqual(red.fresh, [{ command: "tests", message: "tests may have broken off: it ended with exit code 1, and the rerun of the tests it left out ended with exit code 1\nLeft out: Suite > gone" }]);
  const flaky = await story({ run: reports("a", "gone") }, { run: once(reports("a failed"), reports("a")) }).judge(settingsOf([whole]));
  assert.deepEqual(seen(flaky), { ...nothing, flakes: ["a"], deleted: ["gone"] });
});

test("of the tests a run left out, 20 are named and the rest are counted", async () => {
  const left = async (count: number) => {
    const many = Array.from({ length: count }, (_, i) => `t${i}`);
    return (await heldFor(story({ run: reports("old failed", ...many) }, { run: reports("old failed", "ok") }))).split("\n")[1];
  };
  const twenty = `Left out: ${Array.from({ length: 20 }, (_, i) => `Suite > t${i}`).join(", ")}`;
  assert.deepEqual([await left(20), await left(21)], [twenty, `${twenty} and 1 more`]);
});

const ENDS_ONE = "printf x >> ../ended";
for (const [what, run] of [["was killed", "exit 137"], ["then failed a test", reports("a failed")]]) {
  test(`a run that ran out of the container's memory and ${what} blocks the story, and sends the agent nothing to repair`, async () => {
    const said = await thrown(story({ run: reports("a") }, { run: `echo the last line; ${ENDS_ONE}; ${run}` }).judge());
    assert.equal(said, `the container ran out of its ${example.limits.memoryGb} GB of memory while "sh tests.sh" ran, so what it shows is not the story's doing. Raise limits.memoryGb in ${SETTINGS_PATH}\nthe last line`);
  });
}

test("a run that went well counts although the container ended a process, and one ended before the run is not the run's", async () => {
  const well = await story({ run: reports("a") }, { run: `${ENDS_ONE}; ${reports("a")}` }).judge();
  assert.deepEqual(well, { ...nothing, summary: "check passed; tests: 1 passed, no new failures" });
  const s = story({ run: reports("a") }, { run: reports("a failed") });
  fs.writeFileSync(s.ended, "x");
  assert.deepEqual(names((await s.judge()).fresh), ["a"]);
});

test("a run that breaks off on main too has judged nothing, and is an error", async () => {
  const run = "echo out of memory; exit 137";
  assert.equal(await thrown(story({ run }, { run }).judge()), "tests ended with exit code 137\nout of memory\nOn main it ended with exit code 137\nout of memory");
});

test("a run past its time limit is stopped, and the whole report it had written does not count", async () => {
  const settings = { ...settingsOf(), limits: { ...example.limits, commandMinutes: 0.03 } };
  const result = await story({ run: reports("a") }, { run: `${saves(whole)}; sleep 20` }).judge(settings);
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
  assert.deepEqual(seen(await story({ run: reports("[1] x", "[1] x") }, { run: reports("[1] x") }).judge()), { ...nothing, deleted: ["[1] x"] });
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

test("a failure on main that nothing confirms excuses nothing, however its rerun ends", async () => {
  const branch = { run: reports("a failed", "b") };
  const judged = async (main: Scripts) => seen(await story(main, branch).judge());
  const passes = once(reports("a failed", "b"), reports("a", "b"));
  assert.deepEqual(await judged({ run: passes, again: writes(xmlOf("a"), 1) }), { ...nothing, fresh: ["a"] });
  assert.deepEqual(await judged({ run: passes, again: "exit 1" }), { ...nothing, fresh: ["a"] });
  // Vitest names a worker that died as a test, which neither a rerun nor a whole run without it names again.
  assert.deepEqual(await judged({ run: once(reports("a failed", "b"), reports("b")), again: "exit 1" }), { ...nothing, fresh: ["a"] });
  assert.deepEqual(await judged({ run: once(reports("a failed", "b"), "exit 1"), again: "exit 1" }), { ...nothing, fresh: ["a"] });
});

test("the whole suite settles a failure that its rerun could not", async () => {
  const broken = writes(xmlOf("a"), 1);
  const old = { run: reports("a failed", "b"), again: broken };
  const s = story(old, old);
  assert.deepEqual(seen(await s.judge()), { ...nothing, onBaseToo: ["a"] });
  assert.deepEqual(s.ran().slice(2), ["branch tests", "branch tests-again a", "branch tests", "main setup", "main tests", "main tests-again a", "main tests", "branch setup"]);
  const flake = story({ run: reports("a", "b") }, { run: once(reports("a failed", "b"), reports("a", "b")), again: broken });
  assert.deepEqual(seen(await flake.judge()), { ...nothing, flakes: ["a"] });
});

test("a repository that cannot choose its tests runs its whole suite again", async () => {
  const { rerun: _, ...whole } = command("tests");
  const s = story({ run: reports("a", "old failed") }, { run: reports("a failed", "old failed") });
  assert.deepEqual(seen(await s.judge(settingsOf([whole]))), { ...nothing, fresh: ["a"], onBaseToo: ["old"] });
  assert.deepEqual(s.ran(), ["branch setup", "branch check", "branch tests", "branch tests", "main setup", "main tests", "main tests", "branch setup"]);
});

test("a test's name reaches the rerun as it is written, whatever the shell makes of its characters", async () => {
  const name = `it's "$(touch hacked)" & \`x\` $& für * \\n`;
  const s = story({ run: reports(name) }, { run: reports(`${name} failed`), again: `[ "$#" = 1 ] && [ "$1" = "$(cat name)" ] && ${reports(name)}` });
  fs.writeFileSync(path.join(s.root, "branch/name"), name);
  assert.deepEqual(seen(await s.judge()).flakes, [name]);
  assert.equal(fs.existsSync(path.join(s.root, "branch/hacked")), false);
});

test("JClaw's failed Gradle tests run again by their class, since Gradle finds none by the name its report gives one", async () => {
  const settings = parseSettings(fs.readFileSync(path.join(import.meta.dirname, "../..", SETTINGS_PATH), "utf8"));
  const { select, ...backend } = settings.tests.find((t) => t.name === "backend")!;
  assert.ok(select);
  const s = story({}, {});
  // As JUnit names a method, a case of a parameterized test and a test with a name of its own.
  const report = `<testsuite>${["sums()", "[1] 5, true", "adds 'two' sums"].map((name) => `<testcase classname="MoneyTest" name="${name}"><failure message="wrong"/></testcase>`).join("")}</testsuite>`;
  for (const side of ["main", "branch"]) {
    fs.writeFileSync(path.join(s.root, side, "gradlew"), `#!/bin/sh\necho "${side} gradlew $*" >> ../asked\n${saves(report, "build/test-results/test/TEST-MoneyTest.xml")}; exit 1\n`, { mode: 0o755 });
  }
  assert.equal((await s.judge(settingsOf([backend]))).onBaseToo.length, 3);
  assert.deepEqual(s.ran().filter((line) => line.includes("gradlew")), ["branch", "main"].flatMap((side) => [`${side} gradlew test --rerun`, `${side} gradlew test --rerun --tests MoneyTest`]));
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

test("a story whose base commit is not known or cannot be checked out is an error, before main's tests run", async () => {
  const run = reports("a");
  const unrelated = story({ run }, { run });
  unrelated.cutFrom = "";
  assert.equal(await thrown(unrelated.judge()), "the branch shares no commit with main");
  const stuck = story({ run }, { run });
  stuck.switches = false;
  assert.equal(await thrown(stuck.judge()), "git switch to c0 failed");
  assert.deepEqual(stuck.ran(), ["branch setup", "branch check", "branch tests"]);
});

test("of a long output its last 40 lines are kept, and of those the last 4,000 characters", async () => {
  const run = reports("a");
  const said = async (check: string) => (await story({ run }, { run, check: `${check}; exit 1` }).judge()).fresh[0].message.split("\n").slice(1);
  const numbered = (count: number) => Array.from({ length: count }, (_, i) => `${i + 1}`);
  const counts = (count: number) => `i=0; while [ $i -lt ${count} ]; do i=$((i + 1)); echo $i; done`;
  assert.deepEqual(await said(counts(40)), numbered(40));
  assert.deepEqual(await said(counts(41)), numbered(41).slice(1));
  assert.deepEqual(await said("printf '%05000d the error' 0"), [`${"0".repeat(4000 - " the error".length)} the error`]);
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

// `asked` is what `select` prints, and FACTORY_BASE is on the line that says it ran.
const choosing = (asked: string, exitCode = 0) => ({ select: `echo "base $FACTORY_BASE" >> ../asked\nprintf '${asked}'\nexit ${exitCode}` });
const chosen = (extra: Partial<TestCommand> = {}): TestCommand => ({ ...command("tests"), select: "sh select.sh", ...extra });

test("a test command with a select runs the tests it names for the branch, the same ones on both sides", async () => {
  const s = story({ run: "exit 9", again: picks("a", "b failed", "gone") }, { run: "exit 9", again: picks("a", "b failed", "new") });
  s.add("branch", choosing("a\nb\ngone\nnew\n"));
  const result = await s.judge(settingsOf([chosen()]));
  assert.deepEqual(seen(result), { ...nothing, onBaseToo: ["b"], deleted: ["gone"] });
  assert.equal(result.summary, "check passed; tests: 2 passed, no new failures, 1 that main has too, 1 no longer run, of those the change reaches");
  assert.deepEqual(s.ran().slice(2, 8), ["branch select", "base c0", "branch tests-again a b gone new", "branch tests-again b", "main setup", "main tests-again a b gone new"]);
});

test("a select that says NONE runs nothing on either side, and the other test commands are judged as before", async () => {
  const s = story({ run: reports("a") }, { run: reports("a failed") });
  s.add("branch", { ...choosing("NONE\n"), more: writes(xmlOf("m"), 0, "more") });
  s.add("main", { more: writes(xmlOf("m"), 0, "more") });
  const result = await s.judge(settingsOf([chosen(), command("more")]));
  assert.deepEqual(seen(result), nothing);
  assert.equal(result.summary, "check passed; tests: not run, since no test reaches the change; more: 1 passed, no new failures");
  assert.equal(s.ran().some((line) => /tests/.test(line)), false);
});

test("a select that says ALL runs every test, and so does one that fails or says nothing, which the summary names", async () => {
  const ran = async (asked: string, exitCode = 0) => {
    const s = story({ run: reports("a") }, { run: reports("a") });
    s.add("branch", choosing(asked, exitCode));
    const { summary } = await s.judge(settingsOf([chosen()]));
    assert.deepEqual(s.ran().filter((line) => /tests/.test(line)), ["branch tests", "main tests"]);
    return summary;
  };
  const whole = "check passed; tests: 1 passed, no new failures";
  assert.equal(await ran("ALL\n"), whole);
  // As when the build that precedes it has its say on the same stream.
  assert.equal(await ran("BUILD SUCCESSFUL\nALL\n"), whole);
  assert.equal(await ran("a\n", 2), `${whole}, every test having run, since select ended with exit code 2`);
  assert.equal(await ran("\n"), `${whole}, every test having run, since select named none and did not say NONE`);
});

test("a story whose own new test breaks the run is sent back to repair it, though main, which has no such test, shows nothing either", async () => {
  const dies = "echo it died; exit 1";
  const judged = (run: string) => {
    const s = story({ run: reports("a"), again: "echo no such test; exit 4" }, { run, again: dies });
    s.add("branch", choosing("new\n"));
    return s.judge(settingsOf([chosen()]));
  };
  const result = await judged(reports("a"));
  assert.deepEqual([seen(result).fresh, result.summary], [["tests"], "check passed; tests wrote no report at tests/*.xml and ended with exit code 1"]);
  assert.match(result.fresh[0].message, /\nit died$/);
});

test("main's tests run again when the branch comes to reach others, and not while it reaches the same ones", async () => {
  const settings = settingsOf([chosen()]);
  const s = story({ again: picks("a", "b") }, { again: picks("a", "b") });
  const onMain = async (asked: string) => {
    s.add("branch", choosing(asked));
    const result = await s.judge(settings);
    assert.deepEqual(seen(result), nothing);
    return s.ran().filter((line) => line.startsWith("main tests"));
  };
  assert.deepEqual([await onMain("a"), await onMain("a"), await onMain("a\nb")], [["main tests-again a"], [], ["main tests-again a b"]]);
});

const wiki = { code: (t: string) => `{{${t}}}`, heading: (t: string) => t, bullet: (t: string) => `* ${t}`, met: "", unmet: "" };
test("the ticket comment names what did not count and every test the story deletes or skips", async () => {
  const main = { check: "exit 1", run: reports("a", "old failed", "gone", "held", "slow") };
  const result = await story(main, { check: "exit 1", run: reports("a", "old failed", "held skipped", "slow failed"), again: picks("a", "old failed", "held skipped", "slow") }).judge();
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

test("a test's name cannot end GitHub's code early, which would notify the owner of an @name in it", () => {
  const github = { ...wiki, code: (t: string) => `\`${t}\`` };
  const id = { suite: "s", classname: "a.test.ts", name: "treats `@media` as a rule" };
  assert.equal(gateLines({ ...nothing, summary: "", deleted: [id] }, github)[1], "* (!) Runs on the base branch and no longer on this one: `s: a.test.ts > treats '@media' as a rule`");
});

test("a list in the ticket comment stops at 5,000 characters and counts the rest", () => {
  const deleted = (count: number): TestId[] => Array.from({ length: count }, () => ({ suite: "s", file: "a.py", classname: "C", name: "x".repeat(100 - "s: a.py > C > ".length) }));
  const line = (count: number) => gateLines({ ...nothing, deleted: deleted(count), summary: "" }, wiki)[1];
  assert.equal(line(50).match(/\{\{/g)?.length, 50);
  assert.equal(line(50).endsWith("x}}"), true);
  assert.equal(line(52).match(/\{\{/g)?.length, 50);
  assert.equal(line(52).endsWith("x}} and 2 more"), true);
});
