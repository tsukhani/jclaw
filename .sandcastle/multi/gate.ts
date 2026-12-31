// The gate: whether a story's branch breaks what its base branch does not, by the commands of the settings file and the
// JUnit XML its test commands write, whatever the language. README.md, "The gate".
import type { Markup } from "../tracker.ts";
import type { Exec, Failure, Gate, GateResult, Settings, TestCommand, TestId } from "./contract.ts";
import { parseJUnit, type Case } from "./junit.ts";

const quote = (text: string) => `'${text.replaceAll("'", `'\\''`)}'`;

// Several tests can share a name, such as the cases of a parameterized one, so each name holds a list.
type Tests = Map<string, Case[]>;
const byName = (cases: Case[]): Tests => Map.groupBy(cases, (c) => JSON.stringify([c.classname, c.name, c.file]));
const ran = (c: Case) => c.outcome !== "skipped";
const failed = (c: Case) => c.outcome === "failed";

// What a test command showed on one side, the branch or its base. A test in `failing` failed in the run and in the rerun.
type Shown = { cases: Case[]; failing: Tests; flakes: Case[] };
// Why a run showed nothing, worded to follow the command's name, with the end of its output.
type Broken = string;

// The command that runs `cases` again: the test command's own, or its whole suite when it has none.
const again = (test: TestCommand, cases: Case[]): string => {
  if (!test.rerun) return test.run;
  const { run, each } = test.rerun;
  const named = [...new Set(cases.map((c) => each.replace(/\{(classname|name|file)\}/g, (_, key: "classname" | "name" | "file") => quote(c[key] ?? ""))))];
  const command = run.replaceAll("{tests}", () => named.join(" "));
  // Linux takes 128 KB in one argument, and exec passes the whole command as one.
  return Buffer.byteLength(quote(command)) > 100_000 ? test.run : command;
};

const commandsOf = ({ limits: { commandMinutes } }: Settings, exec: Exec) => {
  const run = async (command: string) => {
    const { stdout, exitCode } = await exec(
      `log=$(mktemp); timeout -k 10 ${Math.ceil(commandMinutes * 60)} sh -c ${quote(command)} > "$log" 2>&1; code=$?; tail -n 40 "$log" | tail -c 4000; rm -f "$log"; exit $code`,
    );
    const ended = exitCode === 124 ? `did not finish within ${commandMinutes} minutes` : `ended with exit code ${exitCode}`;
    // Without the color codes: it goes into a repair prompt and a ticket comment.
    return { exitCode, ended: `${ended}\n${stdout.replace(/\x1b\[[0-9;]*m/g, "")}`.trim() };
  };

  const report = async (command: string, reports: string): Promise<Case[] | Broken> => {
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
    if (exitCode !== 0 && !cases.some(failed)) return `named no failing test in its report but ${ended}`;
    return cases;
  };

  const show = async (test: TestCommand): Promise<Shown | Broken> => {
    const cases = await report(test.run, test.reports);
    if (typeof cases === "string") return cases;
    const shown: Shown = { cases, failing: byName(cases.filter(failed)), flakes: [] };
    if (shown.failing.size === 0) return shown;
    const rerun = await report(again(test, cases.filter(failed)), test.reports);
    // A test the rerun skipped or did not name has not passed, and a broken rerun names none.
    for (const [name, tries] of byName(typeof rerun === "string" ? [] : rerun.filter(ran))) {
      const first = shown.failing.get(name);
      if (!first) continue;
      const still = tries.filter(failed);
      if (still.length > 0) shown.failing.set(name, still);
      else {
        shown.failing.delete(name);
        shown.flakes.push(...first);
      }
    }
    return shown;
  };
  return { run, show };
};

// What the branch's run of a test command shows beside its base's. `base` is undefined when it showed nothing there: then
// nothing excuses a failure, and what the branch no longer runs is not known.
const compare = (branch: Shown, base: Shown | undefined) => {
  const found = { fresh: [] as Case[], onBaseToo: [] as Case[], deleted: [] as Case[], skipped: [] as Case[] };
  for (const [name, cases] of branch.failing) {
    const known = base?.failing.get(name)?.length ?? 0;
    (cases.length > known ? found.fresh : found.onBaseToo).push(...cases);
  }
  const named = byName(branch.cases);
  for (const [name, cases] of byName(base?.cases.filter(ran) ?? [])) {
    const here = named.get(name) ?? [];
    if (here.filter(ran).length < cases.length) (here.some((c) => !ran(c)) ? found.skipped : found.deleted).push(cases[0]);
  }
  return found;
};

// What the test commands showed on a commit of the base branch, so that a story's next gate, after a repair or its
// review, does not run them there again. Kept for as long as the story keeps its settings.
const shownOnBase = new WeakMap<Settings, { commit: string; tests: (Shown | Broken)[] }>();

export const gate: Gate = async (settings, exec, onBase) => {
  const { baseBranch, tests } = settings;
  const { run, show } = commandsOf(settings, exec);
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

  const showAll = async () => {
    const shown: (Shown | Broken)[] = [];
    for (const test of tests) shown.push(await show(test));
    return shown;
  };
  const here = await showAll();
  let known = shownOnBase.get(settings);
  if (known?.commit !== commit) {
    known = { commit, tests: await prepared(async (unprepared) => (unprepared ? tests.map(() => unprepared) : showAll())) };
    if (known.tests.every((shown) => typeof shown !== "string")) shownOnBase.set(settings, known);
  }

  for (const [i, { name }] of tests.entries()) {
    const [branch, base] = [here[i], known.tests[i]];
    if (typeof branch === "string") {
      if (typeof base === "string") throw new Error(`${name} ${branch}\nOn ${baseBranch} it ${base}`);
      result.fresh.push({ command: name, message: `${name} ${branch}` });
      lines.push(`${name} ${branch.split("\n")[0]}`);
      continue;
    }
    const idOf = (c: Case): TestId => ({ suite: name, classname: c.classname, name: c.name, ...(c.file ? { file: c.file } : {}) });
    const failureOf = (c: Case): Failure => ({ command: name, test: idOf(c), message: c.message });
    const found = compare(branch, typeof base === "string" ? undefined : base);
    result.fresh.push(...found.fresh.map(failureOf));
    result.onBaseToo.push(...found.onBaseToo.map(failureOf));
    result.flakes.push(...branch.flakes.map(failureOf));
    result.deleted.push(...found.deleted.map(idOf));
    result.skipped.push(...found.skipped.map(idOf));
    const count = (n: number, what: string) => (n === 0 ? [] : [`${n} ${what}`]);
    lines.push(
      [
        `${name}: ${branch.cases.filter((c) => c.outcome === "passed").length} passed`,
        found.fresh.length === 0 ? "no new failures" : `${found.fresh.length} new failure${found.fresh.length === 1 ? "" : "s"}`,
        ...count(found.onBaseToo.length, `that ${baseBranch} has too`),
        ...count(branch.flakes.length, "that passed when run again"),
        ...count(found.deleted.length, "no longer run"),
        ...count(found.skipped.length, "now skipped"),
      ].join(", "),
    );
    if (typeof base === "string") lines.push(`what this branch no longer runs is not known, since on ${baseBranch} ${name} ${base.split("\n")[0]}`);
  }
  return { ...result, summary: lines.join("; ") };
};

// Jira refuses a comment over 32,767 characters.
const LIST_LIMIT = 5000;

// A gate's lines for the ticket comment: its summary, and by name what it did not count and what the story no longer tests.
export const gateLines = (result: GateResult, m: Markup): string[] => {
  const label = ({ suite, file, classname, name }: TestId) => `${suite}: ${[file, classname, name].filter(Boolean).join(" > ")}`.replace(/\s+/g, " ");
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
