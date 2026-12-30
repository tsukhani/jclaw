// The backend half of the gate: which of a run's test failures are new relative to main. It compares test by test: 17
// classes hold a test the sandbox cannot run on main either (2026-12-30), and judged by class each would hide every new
// failure beside it.
// It takes the sandbox's exec and the gate's switch to main, so the offline checks drive it with a scripted shell.

import type { Diagnostic, Exec, OnMain } from "./frontend-gate.ts";

export type TestGate = { fresh: Diagnostic[]; environment: string[]; flakes: string[]; onMainToo: number };
type Case = { name: string; failed: boolean };

// Gradle's test task writes one JUnit XML report per class.
export const REPORTS = "build/test-results/test";
// Each report's testcase tags, and the tag alone of a failure inside one, whose message can hold a whole stream.
const CASES = `grep -H -E '^ *<(testcase|failure|error)[ >]' ${REPORTS}/TEST-*.xml 2>/dev/null | sed -E 's/(: *<(failure|error)).*/\\1/'`;

// As bin/diagnostics.mjs decodes a name, so that a report's name matches the one in a record.
const decode = (text: string) =>
  text.replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&quot;/g, '"').replace(/&apos;/g, "'")
    .replace(/&#(\d+);/g, (_, code) => String.fromCharCode(Number(code))).replace(/&amp;/g, "&");

const readCases = (lines: string): Map<string, Case[]> => {
  const suites = new Map<string, Case[]>();
  let last: Case | undefined;
  for (const line of lines.split("\n")) {
    const tag = /\/TEST-(.+?)\.xml: *<(\w+)(.*)$/.exec(line);
    if (!tag) continue;
    if (tag[2] !== "testcase") {
      if (last) last.failed = true;
      continue;
    }
    last = { name: decode(/\bname="([^"]*)"/.exec(tag[3])?.[1] ?? ""), failed: false };
    suites.set(tag[1], [...(suites.get(tag[1]) ?? []), last]);
  }
  return suites;
};

const suiteOf = (r: Diagnostic) => r.message.split(".")[0];

// The cases a record can stand for: two parameterized methods of one class can both report a "[1] true".
const casesOf = (r: Diagnostic, suites: Map<string, Case[]>): Case[] => {
  const named = (suites.get(suiteOf(r)) ?? []).filter((c) => r.message.startsWith(`${suiteOf(r)}.${c.name}: `));
  const longest = Math.max(...named.map((c) => c.name.length));
  return named.filter((c) => c.name.length === longest);
};
const failures = (cases: Case[]) => cases.filter((c) => c.failed).length;

export const testGate = async (records: Diagnostic[], exec: Exec, onMain: OnMain): Promise<TestGate> => {
  const tests = records.filter((r) => r.kind === "test");
  const fresh = records.filter((r) => r.kind !== "test");
  if (tests.length === 0) return { fresh, environment: [], flakes: [], onMainToo: 0 };

  // JUnit reports a failure of its own, such as a heap that ran out, under its engine's name, and runs no class after it.
  const brokeOff = tests.find((r) => !/^[\w$]+$/.test(suiteOf(r)));
  if (brokeOff) throw new Error(`the test run broke off, so the classes after it are untested: ${brokeOff.message.split("\n")[0]}`);

  const rerun = async (suites: string[]) =>
    readCases((await exec(`rm -rf ${REPORTS}; ./gradlew test --rerun ${suites.map((s) => `--tests '${s}'`).join(" ")} > /tmp/rerun.log 2>&1; ${CASES}`)).stdout);
  const suitesOf = (rs: Diagnostic[]) => [...new Set(rs.map(suiteOf))];

  // A test that passes alone was a flake. One the re-run did not report has cleared nothing.
  const alone = await rerun(suitesOf(tests));
  const flaked = (r: Diagnostic) => casesOf(r, alone).length > 0 && failures(casesOf(r, alone)) === 0;
  const suspects = tests.filter((r) => !flaked(r));
  const flakes = tests.filter(flaked).map((r) => r.message.split("\n")[0]);
  if (suspects.length === 0) return { fresh, environment: [], flakes, onMainToo: 0 };

  const { there, main } = await onMain(async () => {
    // A class the branch added is not on main, so nothing there can excuse it.
    const there: string[] = [];
    for (const s of suitesOf(suspects)) if ((await exec(`test -f 'test/${s.split("$")[0]}.java'`)).exitCode === 0) there.push(s);
    return { there, main: there.length > 0 ? await rerun(there) : new Map<string, Case[]>() };
  });
  const failsThereToo = (r: Diagnostic) => {
    const suite = suiteOf(r);
    // A class that dies before its report on the branch and on main is one the sandbox cannot run.
    if (!main.has(suite)) return there.includes(suite) && !alone.has(suite);
    return failures(casesOf(r, main)) >= Math.max(1, failures(casesOf(r, alone)));
  };
  const excused = suspects.filter(failsThereToo);
  const environment = suitesOf(excused).map((s) => {
    const n = excused.filter((r) => suiteOf(r) === s).length;
    return `${s} (${n} test${n === 1 ? "" : "s"})`;
  });
  return { fresh: [...fresh, ...suspects.filter((r) => !failsThereToo(r))], environment, flakes, onMainToo: excused.length };
};
