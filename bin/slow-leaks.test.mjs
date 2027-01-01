// node --test bin/slow-leaks.test.mjs
// loadtest/slow_leaks.py against GC logs and snapshots written here in the shape the JVM writes them, so no test needs
// a running JClaw.

import { doesNotMatch, match, strictEqual } from "node:assert";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const SCRIPT = join(resolve(dirname(fileURLToPath(import.meta.url))), "..", "loadtest", "slow_leaks.py");
const KEPT = "logs/slow-leaks/100-Fri-Jan-1-06-22-26-2027";
const AT = Date.UTC(2027, 0, 1);

const stamp = (hour) => `[${new Date(AT + hour * 3.6e6).toISOString().replace("Z", "+0000")}]`;
const START = (at) => `${stamp(at)}[0.006s][info][gc,init] Initializing The Z Garbage Collector`;
// `hour` is the process's uptime, and `at` the hour on the clock it started.
const collection = (hour, live, at = 0) => [
  `${stamp(at + hour)}[${(hour * 3600).toFixed(3)}s][info][gc,metaspace] GC(1) O: Metaspace: 59M used, 60M committed, 480M reserved`,
  `${stamp(at + hour)}[${(hour * 3600).toFixed(3)}s][info][gc,heap     ] GC(1) O: Max Capacity: 2048M(100%)`,
  `${stamp(at + hour)}[${(hour * 3600).toFixed(3)}s][info][gc,heap     ] GC(1) O:      Live:         -               ${live}M (15%)         ${live}M (15%)`,
].join("\n");
const hours = (from, to, live, at) =>
  Array.from({ length: to - from }, (_, i) => collection(from + i + 0.5, live(from + i), at));

const snapshot = ({ up, classes, processes = ["100 1 900M java"] }) => ({
  "uptime.txt": `100:\n${up * 3600}.000 s\n`,
  "processes.txt": processes.join("\n"),
  "heap.txt": " ZHeap           used 346M, capacity 788M, max capacity 2048M",
  "histo.txt": [
    " num     #instances         #bytes  class name (module)",
    ...Object.entries(classes).map(([name, n], i) => `   ${i + 1}:  ${n}  ${n * 32}  ${name}`),
    `Total  ${1_000}  ${300 * 2 ** 20}`,
  ].join("\n"),
  "metaspace.txt": "Total Usage - 1018 loaders, 20357 classes:\n  Both:  1 chunks,  60.0 MB capacity, 60.0 MB ( 99%) committed,  59.0 MB ( 98%) used",
  "threads.json": JSON.stringify({ threadDump: { threadContainers: [{ threads: [{ name: "main" }] }] } }),
  "lsof.txt": "COMMAND PID USER FD TYPE\njava 100 me 1u REG",
  "rss.txt": "900000",
});

const report = (logs, snapshots) => {
  const dir = mkdtempSync(join(tmpdir(), "slow-leaks-"));
  try {
    mkdirSync(join(dir, "logs"));
    for (const [name, lines] of Object.entries(logs)) writeFileSync(join(dir, "logs", name), lines.join("\n"));
    snapshots.forEach((files, i) => {
      const folder = join(dir, KEPT, `2027010${i + 1}T000000Z`);
      mkdirSync(folder, { recursive: true });
      for (const [name, text] of Object.entries(files)) writeFileSync(join(folder, `baseline.${name}`), text);
    });
    const run = spawnSync("python3", ["-B", SCRIPT, KEPT], { cwd: dir, encoding: "utf8" });
    strictEqual(run.status, 0, run.stderr);
    return run.stdout;
  } finally {
    rmSync(dir, { recursive: true });
  }
};

const IDLE = { "services.Row": 10 };

test("a heap that climbs 2 MB an hour reads as 48 MB a day, and when it meets the limit", () => {
  const text = report({ "gc.log": [START(0), ...hours(0, 48, (h) => 300 + 2 * h)] }, [snapshot({ up: 48, classes: IDLE })]);
  match(text, /whole run: lowest live heap 302 → 394 MB over 46 h, \+48 MB\/day; at that rate it meets the 2048 MB limit in 34 days\./);
});

test("one step up reads as flat in the half after it", () => {
  const text = report({ "gc.log": [START(0), ...hours(0, 48, (h) => (h < 10 ? 300 : 320))] }, [snapshot({ up: 48, classes: IDLE })]);
  match(text, /second half: lowest live heap 320 → 320 MB over 23 h, \+0 MB\/day\./);
});

test("a short run says it settles nothing, and names no day the limit is met", () => {
  const short = report({ "gc.log": [START(0), ...hours(0, 24, () => 300)] }, [snapshot({ up: 23.9, classes: IDLE })]);
  match(short, /Under 24 h: too short to rule a slow leak in or out/);
  const long = report({ "gc.log": [START(0), ...hours(0, 24, () => 300)] }, [snapshot({ up: 24, classes: IDLE })]);
  doesNotMatch(long, /too short/);
  const text = report({ "gc.log": [START(0), ...hours(0, 8, (h) => 300 + 2 * h)] }, [snapshot({ up: 8, classes: IDLE })]);
  match(text, /whole run: .* \+48 MB\/day\.$/m);
});

test("only the running process's readings count, across rotated files and up to the snapshot", () => {
  const text = report({
    // A later start reuses the lowest number, so the names say nothing about the order.
    "gc.log.0": hours(10, 20, () => 310, 100),
    "gc.log.1": [START(0), ...hours(0, 50, () => 905)],
    "gc.log.2": [START(100), ...hours(0, 10, () => 310, 100)],
    "gc.log": hours(20, 40, (h) => (h < 30 ? 310 : 705), 100),
    "aot-gen-gc.log": [START(200), collection(1.5, 5, 200)],
  }, [snapshot({ up: 30, classes: IDLE })]);
  match(text, /Readings: 30,/);
  match(text, /whole run: lowest live heap 310 → 310 MB over 28 h, \+0 MB\/day\./);
  doesNotMatch(text, /905|705|no longer reaches back/);
});

test("a log that has dropped its first file says so", () => {
  const text = report({ "gc.log": hours(20, 40, () => 310) }, [snapshot({ up: 40, classes: IDLE })]);
  match(text, /The log no longer reaches back to the start\./);
});

test("a class is listed only when it grew between every two snapshots", () => {
  const text = report({ "gc.log": [START(0), ...hours(0, 50, () => 300)] }, [
    snapshot({ up: 2, classes: { "services.Leak": 100, "services.Cache": 100, "org.h2.Row": 5 } }),
    snapshot({ up: 26, classes: { "services.Leak": 200, "services.Cache": 400, "org.h2.Row": 6 } }),
    snapshot({ up: 50, classes: { "services.Leak": 300, "services.Cache": 400, "org.h2.Row": 7 } }),
  ]);
  const grew = text.slice(text.indexOf("between every two snapshots: JClaw"));
  match(grew, /\| services\.Leak \| 100 \| 200 \| 300 \| \+100 \| \+6 \|/);
  doesNotMatch(grew, /services\.Cache/);
  match(grew, /\| org\.h2\.Row \| 5 \| 6 \| 7 \|/);
});

test("a snapshot taken while the JVM warmed up is not compared", () => {
  const text = report({ "gc.log": [START(0), ...hours(0, 30, () => 300)] }, [
    snapshot({ up: 0.5, classes: { "services.Leak": 1 } }),
    snapshot({ up: 30, classes: { "services.Leak": 300 } }),
  ]);
  match(text, /No earlier snapshot of this process to compare with/);
});

test("a process JClaw started that grew is named, and one it did not start is left out", () => {
  const text = report({ "gc.log": [START(0), ...hours(0, 50, () => 300)] }, [
    snapshot({ up: 2, classes: IDLE, processes: ["100 1 900M java", "200 100 50M python3.13", "300 200 10M node", "400 1 50M Other App"] }),
    snapshot({ up: 50, classes: IDLE, processes: ["100 1 1G java", "200 100 51M python3.13", "300 200 61440K node", "400 1 900M Other App"] }),
  ]);
  match(text, /\| 300 \| node \| 10 \| 60 \|/);
  match(text, /\| process memory MB \| 900 \| 1024 \| \+62 \|/);
  doesNotMatch(text, /Other App/);
  doesNotMatch(text, /\| 200 \| python3\.13 \| 50 \|/);
});
