#!/usr/bin/env node
/**
 * Names each full test suite running in another checkout, and each pre-push hook this run does not belong to, for the
 * Gradle test task to warn about (JF-1593): two such runs starve each other, and tests with a timeout then fail through
 * no fault in either change. It only prints. It never waits, stops anything or fails, whatever it finds.
 *
 *   node bin/other-test-runs.mjs <this checkout's root>
 */

import { spawnSync } from "node:child_process";
import { realpathSync } from "node:fs";
import { fileURLToPath } from "node:url";

const WRAPPER = /^(?:.*\/)?java(?: .*?)? -(?:jar|classpath) (\/.*?)\/gradle\/wrapper\/gradle-wrapper\.jar (.*)$/;
const HOOK = /^(?:\S*\/)?(?:env )?(?:ba)?sh (?:\S*\/)?\.githooks\/pre-push(?: |$)/;

/** `ps`'s rows, each a process id, its parent's and its command line. */
export function processes(ps) {
  return ps.split("\n").map((line) => /^\s*(\d+)\s+(\d+)\s+(.*)$/.exec(line)).filter(Boolean)
    .map(([, pid, parent, command]) => ({ pid, parent, command }));
}

/** The Gradle build a command line starts: its checkout, and which tests it runs (`null` for a build that runs none). */
function gradleRun(command) {
  const [, root, args] = WRAPPER.exec(command) ?? [];
  if (!root || !/(?:^| ):?(?:test|playAutotest)(?: |$)/.test(args)) return null;
  return { root, full: !/(?:^| )(?:--tests[ =]|-Ptests=)/.test(args) };
}

/** Each run beside the one in `root`, as text that holds a checkout's path and a process id, never a command line. */
export function otherRuns(ps, root) {
  const rows = processes(ps);
  const byPid = new Map(rows.map((row) => [row.pid, row]));
  const own = new Set();
  for (const { pid, command } of rows) {
    if (gradleRun(command)?.root !== root) continue;
    for (let row = byPid.get(pid); row && !own.has(row.pid); row = byPid.get(row.parent)) own.add(row.pid);
  }
  return rows.filter(({ pid }) => !own.has(pid)).flatMap(({ pid, command }) => {
    const run = gradleRun(command);
    if (run?.full) return [`a full test suite in ${run.root} (pid ${pid})`];
    return HOOK.test(command) ? [`a pre-push hook (pid ${pid})`] : [];
  });
}

export function warning(runs) {
  return runs.length === 0 ? "" : `WARNING: this test run started beside ${runs.join(" and ")}. They compete for the CPU, so a test with a `
    + "timeout can fail in either through no fault in the change. This run goes on.";
}

if (process.argv[1] && realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const text = warning(otherRuns(spawnSync("ps", ["-axww", "-o", "pid=,ppid=,command="], { encoding: "utf8" }).stdout ?? "", process.argv[2]));
  if (text) console.log(text);
}
