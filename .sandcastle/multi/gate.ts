// The gate: whether a story's branch breaks what its base branch does not, by the commands of the settings file and the
// JUnit XML its test commands write, whatever the language. README.md, "The gate".
import type { Markup } from "../tracker.ts";
import type { Exec, Failure, Gate, GateResult, Settings, TestCommand, TestId } from "./contract.ts";
import { parseJUnit, type Case } from "./junit.ts";
import { SETTINGS_PATH } from "./settings.ts";

export const quote = (text: string) => `'${text.replaceAll("'", `'\\''`)}'`;

// Several tests can share a name, such as the cases of a parameterized one, so each name holds a list.
type Tests = Map<string, Case[]>;
const keyOf = (c: Case) => JSON.stringify([c.classname, c.name, c.file]);
const byName = (cases: Case[]): Tests => Map.groupBy(cases, keyOf);
const ran = (c: Case) => c.outcome !== "skipped";
const failed = (c: Case) => c.outcome === "failed";
const nameOf = ({ file, classname, name }: Omit<TestId, "suite">) => [file, classname, name].filter(Boolean).join(" > ").replace(/\s+/g, " ");

// Why a run showed nothing, worded to follow the command's name, with the end of its output.
type Broken = string;
// `error` is how a run that ended with one ended, with the end of its output.
type Run = { cases: Case[]; error?: string };
// What a test command showed on one side, the branch or its base. A test in `failing` failed and has not passed since. One
// in `unsure` has not failed again either: no later run named it.
type Shown = Run & { failing: Tests; unsure: Set<string>; flakes: Case[] };

// How a test command's rerun names a test. Several tests can go by one, such as all of a class.
const pick = ({ rerun }: TestCommand, c: Case): string =>
  rerun?.each.replace(/\{(classname|name|file)\}/g, (_, key: "classname" | "name" | "file") => quote(c[key] ?? "")) ?? "";

// The command that runs `cases` again: the test command's own, or its whole suite when it has none.
const again = (test: TestCommand, cases: Case[]): string => {
  if (!test.rerun) return test.run;
  const named = [...new Set(cases.map((c) => pick(test, c)))];
  const command = test.rerun.run.replaceAll("{tests}", () => named.join(" "));
  return tooLong(command) ? test.run : command;
};
// Linux takes 128 KB in one argument, and exec passes the whole command as one.
const tooLong = (command: string): boolean => Buffer.byteLength(quote(command)) > 100_000;

// How many processes the container has ended for want of memory.
const endedForMemory = async (exec: Exec) => Number(/^oom_kill (\d+)/m.exec((await exec("cat /sys/fs/cgroup/memory.events 2>/dev/null")).stdout)?.[1] ?? 0);

// What `wrapped` ended with and said, which is `command` of the settings file as the container runs it. One that failed
// while the container ran out of memory is an error that says so, whatever else it shows: a repair round would look for a
// fault the story does not have. JF-1291's took 40 minutes and ran out twice more.
export const withinMemory = async ({ memoryGb }: Settings["limits"], exec: Exec, command: string, wrapped: string): Promise<{ exitCode: number; said: string }> => {
  const before = await endedForMemory(exec);
  const { stdout, exitCode } = await exec(wrapped);
  // Without the color codes: it goes into a repair prompt and a ticket comment.
  const said = stdout.replace(/\x1b\[[0-9;]*m/g, "");
  if (exitCode !== 0 && (await endedForMemory(exec)) > before) {
    const named = command.length > 80 ? `${command.slice(0, 80)}…` : command;
    throw new Error(`the container ran out of its ${memoryGb} GB of memory while "${named}" ran, so what it shows is not the story's doing. Raise limits.memoryGb in ${SETTINGS_PATH}\n${said}`.trim());
  }
  return { exitCode, said };
};

const commandsOf = ({ limits, limits: { commandMinutes } }: Settings, exec: Exec) => {
  const run = async (command: string) => {
    const { exitCode, said } = await withinMemory(
      limits, exec, command,
      `log=$(mktemp); timeout -k 10 ${Math.ceil(commandMinutes * 60)} sh -c ${quote(command)} > "$log" 2>&1; code=$?; tail -n 40 "$log" | tail -c 4000; rm -f "$log"; exit $code`,
    );
    const ended = exitCode === 124 ? `did not finish within ${commandMinutes} minutes` : `ended with exit code ${exitCode}`;
    return { exitCode, ended: `${ended}\n${said}`.trim() };
  };

  const report = async (command: string, reports: string): Promise<Run | Broken> => {
    // One left by an earlier run would stand in for the one this run did not write.
    await exec(`rm -f ./${reports}`);
    const { exitCode, ended } = await run(command);
    // timeout, the shell and a signal all end a command with 124 or more, and the reports it had finished look whole.
    if (exitCode >= 124) return ended;
    // In base64, since exec joins its output from pieces that can split a letter of a test's name.
    const { stdout } = await exec(`for f in ./${reports}; do if [ -f "$f" ]; then echo ">$f"; base64 < "$f"; fi; done`);
    const files = stdout.split(/^>\.\//m).slice(1);
    if (files.length === 0) return `wrote no report at ${reports} and ${ended}`;
    const cases: Case[] = [];
    for (const text of files) {
      const [file, ...lines] = text.split("\n");
      try {
        cases.push(...parseJUnit(new TextDecoder().decode(Buffer.from(lines.join(""), "base64"))));
      } catch (error) {
        return `wrote a report the gate cannot read, ${file}: ${(error as Error).message}. It ${ended}`;
      }
    }
    if (!cases.some(ran)) return `wrote a report in which no test ran and ${ended}`;
    if (exitCode === 0) return { cases };
    return cases.some(failed) ? { cases, error: ended } : `named no failing test in its report but ${ended}`;
  };

  const show = async (test: TestCommand): Promise<Shown | Broken> => {
    const first = await report(test.run, test.reports);
    if (typeof first === "string") return first;
    const failures = first.cases.filter(failed);
    const failing = byName(failures);
    const shown: Shown = { ...first, failing, unsure: new Set(failing.keys()), flakes: [] };
    // The whole suite settles what the rerun did not: one that broke, or that cannot name such a failure.
    for (const command of new Set([again(test, failures), test.run])) {
      if (shown.unsure.size === 0) break;
      const rerun = await report(command, test.reports);
      // A test the rerun skipped or did not name has not passed, and a broken rerun names none.
      for (const [name, tries] of byName(typeof rerun === "string" ? [] : rerun.cases.filter(ran))) {
        if (!shown.unsure.delete(name)) continue;
        const still = tries.filter(failed);
        if (still.length > 0) failing.set(name, still);
        else {
          shown.flakes.push(...failing.get(name)!);
          failing.delete(name);
        }
      }
    }
    return shown;
  };

  // What the branch's run of a test command shows beside its base's, or why it shows nothing. A run that names a failure
  // ends with an error for that, which hides one that also broke off. So the tests it left out run again by name, and
  // only a rerun that ends well, runs none of them and names each one the run skipped shows that the story left them out.
  const judge = async (test: TestCommand, branch: Shown, base: Shown | undefined): Promise<Found | Broken> => {
    const found = compare(branch, base);
    const onBase = byName(base?.cases ?? []);
    // A test whose process died can be reported as skipped, and it can be one the story adds.
    const skipped = [...found.skipped, ...branch.cases.filter((c) => !ran(c) && !onBase.has(keyOf(c)))];
    const leftOut = [...found.deleted, ...skipped];
    if (!branch.error || found.fresh.length > 0 || leftOut.length === 0) return found;

    // Beside one that passed: a runner asked only for tests that are gone ends with an error for that.
    const red = new Set(branch.cases.filter(failed).map((c) => pick(test, c)));
    const passed = branch.cases.filter((c) => c.outcome === "passed" && !red.has(pick(test, c))).slice(0, 1);
    const rerun = await report(again(test, [...passed, ...leftOut]), test.reports);
    const { cases, error } = typeof rerun === "string" ? { cases: [], error: rerun } : rerun;
    const [before, now] = [branch.cases, cases].map((list) => byName(list.filter(ran)));
    const times = (tests: Tests, c: Case) => tests.get(keyOf(c))?.length ?? 0;

    const [ended, ...output] = branch.error.split("\n");
    const broke = (why: string, tests: Case[], rest = output): Broken => {
      const names = [...new Set(tests.map(nameOf))];
      const more = names.length > 20 ? ` and ${names.length - 20} more` : "";
      // On a line of its own: the ticket comment quotes the first one, and a test's name can hold markup.
      return [why, `Left out: ${names.slice(0, 20).join(", ")}${more}`, ...rest].join("\n");
    };
    if (leftOut.some((c) => times(now, c) > times(before, c))) return broke(`broke off: it ${ended}, and tests it left out run when asked for by name`, leftOut);
    const may = `may have broken off: it ${ended}, and the rerun of the tests it left out`;
    if (error) {
      const [why, ...rest] = error.split("\n");
      return broke(`${may} ${why}`, leftOut, rest);
    }
    // Gradle reports a class whose process died before its first test under a name of its own, which no rerun can ask for.
    const named = byName(cases);
    const unnamed = skipped.filter((c) => !named.has(keyOf(c)));
    return unnamed.length === 0 ? found : broke(`${may} does not name every one it reported as skipped`, unnamed);
  };
  // `test` as it runs on both sides, when the repository can say which tests the change since `base` reaches: with those
  // alone, or undefined for none. The base branch cannot be asked, since there is no change on it.
  const choose = async (test: TestCommand, base: string): Promise<Chosen> => {
    if (!test.select) return { test };
    const { stdout, exitCode } = await exec(`FACTORY_BASE=${base} timeout -k 10 ${Math.ceil(commandMinutes * 60)} sh -c ${quote(test.select)}`);
    const said = stdout.trim().split("\n");
    const whole = (why: string): Chosen => ({ test, note: `, every test having run, since select ${why}` });
    if (exitCode !== 0) return whole(`ended with exit code ${exitCode}`);
    if (said.at(-1) === "") return whole("named none and did not say NONE");
    if (said.at(-1) === "NONE") return {};
    if (said.at(-1) === "ALL") return { test };
    const run = test.rerun!.run.replaceAll("{tests}", () => said.join(" "));
    return tooLong(run) ? whole("named more than one command line takes") : { test: { ...test, run }, note: ", of those the change reaches", narrowed: true };
  };
  return { run, choose, show, judge };
};
type Chosen = { test?: TestCommand; note?: string; narrowed?: true };

type Found = { fresh: Case[]; onBaseToo: Case[]; flakes: Case[]; deleted: Case[]; skipped: Case[]; passed: number };

// `base` is undefined when the run showed nothing there: then nothing excuses a failure, and what the branch no longer
// runs is not known.
const compare = (branch: Shown, base: Shown | undefined): Found => {
  const found: Found = { fresh: [], onBaseToo: [], flakes: branch.flakes, deleted: [], skipped: [], passed: branch.cases.filter((c) => c.outcome === "passed").length };
  for (const [name, cases] of branch.failing) {
    const known = base?.unsure.has(name) ? 0 : (base?.failing.get(name)?.length ?? 0);
    (cases.length > known ? found.fresh : found.onBaseToo).push(...cases);
  }
  const named = byName(branch.cases);
  for (const [name, cases] of byName(base?.cases.filter(ran) ?? [])) {
    const here = named.get(name) ?? [];
    if (here.filter(ran).length < cases.length) (here.some((c) => !ran(c)) ? found.skipped : found.deleted).push(cases[0]);
  }
  return found;
};

// What the test commands showed on the base branch, so that a story's next gate, after a repair or its review, does not
// run them there again. `ran` is the commit and the commands, which a change that reaches other tests alters. Kept for as
// long as the story keeps its settings.
const shownOnBase = new WeakMap<Settings, { ran: string; tests: (Shown | Broken)[] }>();

export const gate: Gate = async (settings, exec, onBase) => {
  const { baseBranch, tests } = settings;
  const { run, choose, show, judge } = commandsOf(settings, exec);
  const result: GateResult = { fresh: [], onBaseToo: [], flakes: [], deleted: [], skipped: [], summary: "" };

  // Not the base branch's newest commit: a test it has gained since the branch was cut is not one the story deletes.
  const commit = (await exec(`git merge-base HEAD ${quote(baseBranch)}`)).stdout.trim();
  if (!commit) throw new Error(`the branch shares no commit with ${baseBranch}`);
  const there = <T>(body: () => Promise<T>) =>
    onBase(async () => {
      if ((await exec(`git switch --quiet --detach ${commit}`)).exitCode !== 0) throw new Error(`git switch to ${commit} failed`);
      return body();
    });

  const ready = await run(settings.setup);
  if (ready.exitCode !== 0) {
    const base = await there(() => run(settings.setup));
    if (base.exitCode !== 0) throw new Error(`setup ${ready.ended}\nOn ${baseBranch} it ${base.ended}`);
    return { ...result, fresh: [{ command: "setup", message: `setup ${ready.ended}` }], summary: "setup failed, so nothing else ran" };
  }
  // Each side installs its own dependencies: with the branch's, a test that a new version breaks would fail on the base too.
  const prepared = async <T>(body: (unprepared?: Broken) => Promise<T>): Promise<T> => {
    const found = await there(async () => {
      const base = await run(settings.setup);
      return body(base.exitCode === 0 ? undefined : `did not run: setup ${base.ended}`);
    });
    const back = await run(settings.setup);
    if (back.exitCode !== 0) throw new Error(`back on the branch, setup ${back.ended}`);
    return found;
  };

  const lines: string[] = [];
  const check = await run(settings.check);
  if (check.exitCode === 0) {
    lines.push("check passed");
  } else {
    const failure: Failure = { command: "check", message: `check ${check.ended}` };
    const redThere = await prepared(async (unprepared) => !unprepared && (await run(settings.check)).exitCode !== 0);
    if (!redThere) return { ...result, fresh: [failure], summary: "check failed, so the tests did not run" };
    result.onBaseToo.push(failure);
    lines.push(`check fails on ${baseBranch} too`);
  }

  const chosen: { name: string; test: TestCommand; note?: string; narrowed?: true }[] = [];
  for (const each of tests) {
    const { test, ...how } = await choose(each, commit);
    if (test) chosen.push({ name: each.name, test, ...how });
    else lines.push(`${each.name}: not run, since no test reaches the change`);
  }
  if (chosen.length === 0) return { ...result, summary: lines.join("; ") };

  const showAll = async () => {
    const shown: (Shown | Broken)[] = [];
    for (const { test } of chosen) shown.push(await show(test));
    return shown;
  };
  const here = await showAll();
  const ran = JSON.stringify([commit, ...chosen.map(({ test }) => [test.name, test.run])]);
  let known = shownOnBase.get(settings);
  if (known?.ran !== ran) {
    known = { ran, tests: await prepared(async (unprepared) => (unprepared ? chosen.map(() => unprepared) : showAll())) };
    if (known.tests.every((shown) => typeof shown !== "string")) shownOnBase.set(settings, known);
  }

  for (const [i, { name, test, note = "", narrowed }] of chosen.entries()) {
    const [branch, base] = [here[i], known.tests[i]];
    const found = typeof branch === "string" ? branch : await judge(test, branch, typeof base === "string" ? undefined : base);
    if (typeof found === "string") {
      // The tests named can be the story's own alone, which the base does not have: it showing nothing excuses nothing.
      if (typeof base === "string" && !narrowed) throw new Error(`${name} ${found}\nOn ${baseBranch} it ${base}`);
      result.fresh.push({ command: name, message: `${name} ${found}` });
      lines.push(`${name} ${found.split("\n")[0]}`);
      continue;
    }
    const idOf = (c: Case): TestId => ({ suite: name, classname: c.classname, name: c.name, ...(c.file ? { file: c.file } : {}) });
    const failureOf = (c: Case): Failure => ({ command: name, test: idOf(c), message: c.message });
    result.fresh.push(...found.fresh.map(failureOf));
    result.onBaseToo.push(...found.onBaseToo.map(failureOf));
    result.flakes.push(...found.flakes.map(failureOf));
    result.deleted.push(...found.deleted.map(idOf));
    result.skipped.push(...found.skipped.map(idOf));
    const count = (n: number, what: string) => (n === 0 ? [] : [`${n} ${what}`]);
    lines.push(
      [
        `${name}: ${found.passed} passed`,
        found.fresh.length === 0 ? "no new failures" : `${found.fresh.length} new failure${found.fresh.length === 1 ? "" : "s"}`,
        ...count(found.onBaseToo.length, `that ${baseBranch} has too`),
        ...count(found.flakes.length, "that passed when run again"),
        ...count(found.deleted.length, "no longer run"),
        ...count(found.skipped.length, "now skipped"),
      ].join(", ") + note,
    );
    if (typeof base === "string") lines.push(`what this branch no longer runs is not known, since on ${baseBranch} ${name} ${base.split("\n")[0]}`);
  }
  return { ...result, summary: lines.join("; ") };
};

// Jira refuses a comment over 32,767 characters.
const LIST_LIMIT = 5000;

// A gate's lines for the ticket comment: its summary, and by name what it did not count and what the story no longer tests.
export const gateLines = (result: GateResult, m: Markup): string[] => {
  // A backtick would end GitHub's code early, and an @name after it notifies whoever owns the name.
  const label = (id: TestId) => `${id.suite}: ${nameOf(id)}`.replaceAll("`", "'");
  const listed = (what: string, names: string[]): string[] => {
    let size = 0;
    const shown = names.filter((name) => (size += name.length) <= LIST_LIMIT);
    const more = names.length - shown.length;
    return names.length === 0 ? [] : [m.bullet(`${what}: ${shown.map(m.code).join(", ")}${more > 0 ? ` and ${more} more` : ""}`)];
  };
  const failures = (list: Failure[]) => list.map((f) => (f.test ? label(f.test) : f.command));
  return [
    m.bullet(result.summary),
    ...listed("Fails on the base branch too, so not counted", failures(result.onBaseToo)),
    ...listed("Failed and then passed when run again, so not counted", failures(result.flakes)),
    ...listed("(!) Runs on the base branch and no longer on this one", result.deleted.map(label)),
    ...listed("(!) Runs on the base branch and is skipped on this one", result.skipped.map(label)),
  ];
};
