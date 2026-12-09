// node --test bin/test-class-times.test.mjs
// The CLI runs against a local HTTP stub of Jenkins, so no test reaches the real one or reads ~/.claude.json.

import { deepStrictEqual, strictEqual } from "node:assert";
import { spawn, spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { anyFlag, classTimes, compare, comparisonBuilds, flagged, reportLines, run, slowest, THRESHOLDS, versionOf } from "./test-class-times.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const SHA = "a".repeat(40);
const sha = (n) => n.toString(16).padStart(40, "0");
const green = (number, label, commit = sha(number)) => ({ number, result: "SUCCESS", building: false, displayName: label, description: `tested ${commit}` });
const times = (entries) => new Map(Object.entries(entries));

test("an rc label names its version, and anything else names none", () => {
  strictEqual(versionOf("v1.1.5-rc.3"), "v1.1.5");
  strictEqual(versionOf("v10.0.12-rc.1"), "v10.0.12");
  for (const label of ["v1.1.5", "#7", "candidate abc", "", null, undefined]) strictEqual(versionOf(label), null, String(label));
});

test("the release is compared with the five newest and the three oldest green candidates of earlier versions", () => {
  const target = green(90, "v1.2.0-rc.2", SHA);
  const builds = [
    { number: 91, result: null, building: true, displayName: "v1.2.1-rc.1", description: null },
    target,
    { number: 89, result: "FAILURE", building: false, displayName: "v1.2.0-rc.1", description: null },
    green(88, "v1.2.0-rc.0"),
    ...[80, 70, 60, 50, 40, 30, 20].map((n, i) => green(n, `v1.1.${9 - i}-rc.1`)),
    { number: 15, result: "SUCCESS", building: false, displayName: "v1.0.9-rc.1", description: null },
  ];
  const picked = comparisonBuilds(builds, SHA);
  strictEqual(picked.target, target);
  deepStrictEqual(picked.recent.map((b) => b.number), [80, 70, 60, 50, 40]);
  deepStrictEqual(picked.oldest.map((b) => b.number), [40, 30, 20]);
  strictEqual(comparisonBuilds(builds, "b".repeat(40)), null);
  deepStrictEqual(comparisonBuilds([target], SHA), { target, recent: [], oldest: [] });
});

test("only backend classes count: the frontend's suites are file names", () => {
  deepStrictEqual(classTimes({ suites: [{ name: "ApiChatControllerTest", duration: 38.9 }, { name: "test_chat.test.ts", duration: 4 },
    { name: "Foo$Bar", duration: 1 }] }), times({ ApiChatControllerTest: 38.9, Foo$Bar: 1 }));
  deepStrictEqual(classTimes(null), new Map());
});

test("a class is slower at 1.5 times and 5 s above its median, and not short of either", () => {
  const before = [times({ A: 10, B: 10, C: 2, D: 2, E: 8 }), times({ A: 10, B: 10, C: 2, D: 2, E: 12 })];
  const result = compare(times({ A: 15, B: 14.9, C: 6.9, D: 7, E: 15 }), before);
  deepStrictEqual(result.slower, [{ name: "A", before: 10, now: 15 }, { name: "D", before: 2, now: 7 }, { name: "E", before: 10, now: 15 }]);
  deepStrictEqual([result.both.classes, result.both.now.toFixed(1), result.both.before], [5, "58.8", 34]);
});

test("a new class is flagged from 15 s, and the median of an even count is the middle pair's mean", () => {
  const result = compare(times({ New: 15, Newer: 14.9, Old: 9 }), [times({ Old: 2 }), times({ Old: 4 }), times({ Old: 6 }), times({ Old: 100 })]);
  deepStrictEqual(result.added, [{ name: "New", now: 15 }]);
  deepStrictEqual(result.slower, []);
  strictEqual(result.both.before, 5);
});

test("growth of 15% over the oldest median flags a creep, and 14.9% does not", () => {
  const recent = { slower: [], added: [], both: { classes: 1, now: 115, before: 110 } };
  strictEqual(flagged(recent, { slower: [], added: [], both: { classes: 1, now: 115, before: 100 } }).crept, true);
  strictEqual(flagged(recent, { slower: [], added: [], both: { classes: 1, now: 114.9, before: 100 } }).crept, false);
  strictEqual(flagged(recent, null).crept, false);
});

test("a slowdown the recent median absorbed is still flagged against the oldest, once", () => {
  const recent = { slower: [{ name: "Jumped", before: 2, now: 20 }], added: [], both: { classes: 2, now: 40, before: 22 } };
  const oldest = { slower: [{ name: "Jumped", before: 2, now: 20 }, { name: "Lasting", before: 3, now: 20 }], added: [], both: { classes: 2, now: 40, before: 5 } };
  const f = flagged(recent, oldest);
  deepStrictEqual(f.jumped.map((c) => c.name), ["Jumped"]);
  deepStrictEqual(f.lasting.map((c) => c.name), ["Lasting"]);
});

const T = green(90, "v1.2.0-rc.2", SHA);
const B = (n, v) => green(n, `v1.1.${v}-rc.1`);

test("the report says so when there is nothing to compare with, and flags nothing", () => {
  const recent = { builds: [], result: compare(times({ A: 100 }), []) };
  deepStrictEqual(reportLines(T, recent, null), ["Test class times: no green candidate of an earlier version to compare candidate #90 (v1.2.0-rc.2) with, so nothing is flagged."]);
  strictEqual(anyFlag(recent, null), false);
});

test("a report with nothing flagged gives both totals", () => {
  const recent = { builds: [B(80, 9), B(70, 8)], result: compare(times({ A: 10, B: 20 }), [times({ A: 10, B: 19 })]) };
  const oldest = { builds: [B(70, 8)], result: compare(times({ A: 10, B: 20 }), [times({ A: 9, B: 19 })]) };
  deepStrictEqual(reportLines(T, recent, oldest), [
    "Test class times: candidate #90 (v1.2.0-rc.2) against the median of #80 (v1.1.9-rc.1), #70 (v1.1.8-rc.1), and of the oldest candidates Jenkins still lists, #70 (v1.1.8-rc.1).",
    "No class is slower by 1.5x and 5 s or more, and no new class takes 15 s or more.",
    "Against the recent median: the 2 classes both ran took 30.0 s against 29.0 s (+3.4%).",
    "Against the oldest median: the 2 classes both ran took 30.0 s against 28.0 s (+7.1%).",
  ]);
  strictEqual(anyFlag(recent, oldest), false);
});

test("a report lists each kind of flag and the classes to profile", () => {
  const now = times({ Jumped: 20, Lasting: 20, New: 30, Steady: 100 });
  const recent = { builds: [B(80, 9)], result: compare(now, [times({ Jumped: 2, Lasting: 20, Steady: 100 })]) };
  const oldest = { builds: [B(70, 8)], result: compare(now, [times({ Jumped: 2, Lasting: 4, Steady: 50 })]) };
  deepStrictEqual(reportLines(T, recent, oldest), [
    "Test class times: candidate #90 (v1.2.0-rc.2) against the median of #80 (v1.1.9-rc.1), and of the oldest candidates Jenkins still lists, #70 (v1.1.8-rc.1).",
    "Slower than the recent median by 1.5x and 5 s or more: 1",
    "  Jumped: 2.0 s -> 20.0 s (10.0x)",
    "Slower than the oldest median by 1.5x and 5 s or more, still unfixed: 2",
    "  Steady: 50.0 s -> 100.0 s (2.0x)",
    "  Lasting: 4.0 s -> 20.0 s (5.0x)",
    "New classes taking 15 s or more: 1",
    "  New: 30.0 s",
    "Against the recent median: the 3 classes both ran took 140.0 s against 122.0 s (+14.8%).",
    "Against the oldest median: the 3 classes both ran took 140.0 s against 56.0 s (+150.0%), past the 15% that flags a creep across the suite.",
    "To see where their time goes: /test-profile Jumped,Steady,Lasting,New",
  ]);
  strictEqual(anyFlag(recent, oldest), true);
});

test("a creep alone points at the whole suite", () => {
  const recent = { builds: [B(80, 9)], result: compare(times({ A: 12 }), [times({ A: 11 })]) };
  const oldest = { builds: [B(70, 8)], result: compare(times({ A: 12 }), [times({ A: 10 })]) };
  deepStrictEqual(reportLines(T, recent, oldest).slice(-2), [
    "Against the oldest median: the 1 classes both ran took 12.0 s against 10.0 s (+20.0%), past the 15% that flags a creep across the suite.",
    "To see where the suite's time goes: /test-profile",
  ]);
  strictEqual(anyFlag(recent, oldest), true);
});

test("the slowest classes come first, ties by name", () => {
  const t = times({ B: 5, A: 5, C: 9, D: 1 });
  deepStrictEqual(slowest(t, 3), ["C", "A", "B"]);
  deepStrictEqual(slowest(t, 9), ["C", "A", "B", "D"]);
});

const withJenkins = async (routes, body) => {
  const seen = [];
  const server = createServer((req, res) => {
    seen.push(req.url);
    const path = req.url.split("?")[0];
    const answer = routes[path];
    if (answer === undefined) {
      res.writeHead(404).end();
      return;
    }
    if (typeof answer === "number") {
      res.writeHead(answer).end();
      return;
    }
    res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify(answer));
  });
  await new Promise((ready) => server.listen(0, "127.0.0.1", ready));
  const dir = mkdtempSync(join(tmpdir(), "test-class-times-"));
  try {
    const config = join(dir, "claude.json");
    const url = `http://127.0.0.1:${server.address().port}/mcp-server/mcp`;
    writeFileSync(config, JSON.stringify({ mcpServers: { jenkins: { args: ["mcp-remote", url, "--header", "Authorization: Basic dGVzdA=="] } } }));
    await body({ config, seen });
  } finally {
    await new Promise((closed) => server.close(closed));
    rmSync(dir, { recursive: true, force: true });
  }
};

const LIST = "/job/JClaw-candidate/api/json";
const report = (n) => `/job/JClaw-candidate/${n}/testReport/api/json`;
const suites = (entries) => ({ suites: Object.entries(entries).map(([name, duration]) => ({ name, duration })) });
const builds = [T, ...[80, 70, 60, 50, 40, 30].map((n, i) => B(n, 9 - i))];

test("compare reads the candidate and its baselines from Jenkins, skipping a build whose report is gone", async () => {
  const routes = { [LIST]: { builds }, [report(90)]: suites({ Slow: 30, Same: 10, "test_x.test.ts": 99 }) };
  for (const n of [80, 70, 60, 50]) routes[report(n)] = suites({ Slow: 3, Same: 10 });
  routes[report(30)] = suites({ Slow: 3, Same: 10 });
  await withJenkins(routes, async ({ config, seen }) => {
    const result = await run(["compare", SHA], config);
    strictEqual(result.code, 1);
    deepStrictEqual(result.lines.slice(0, 3), [
      "Test class times: candidate #90 (v1.2.0-rc.2) against the median of #80 (v1.1.9-rc.1), #70 (v1.1.8-rc.1), #60 (v1.1.7-rc.1), #50 (v1.1.6-rc.1), and of the oldest candidates Jenkins still lists, #50 (v1.1.6-rc.1), #30 (v1.1.4-rc.1).",
      "Slower than the recent median by 1.5x and 5 s or more: 1",
      "  Slow: 3.0 s -> 30.0 s (10.0x)",
    ]);
    strictEqual(seen.some((url) => url.startsWith(`${report(40)}?`)), true);
  });
});

test("compare exits 0 when nothing is flagged", async () => {
  const routes = { [LIST]: { builds: [T, B(80, 9)] }, [report(90)]: suites({ A: 10 }), [report(80)]: suites({ A: 10 }) };
  await withJenkins(routes, async ({ config }) => {
    deepStrictEqual(await run(["compare", SHA], config), { code: 0, lines: [
      "Test class times: candidate #90 (v1.2.0-rc.2) against the median of #80 (v1.1.9-rc.1).",
      "No class is slower by 1.5x and 5 s or more, and no new class takes 15 s or more.",
      "Against the recent median: the 1 classes both ran took 10.0 s against 10.0 s (+0.0%).",
    ] });
  });
});

test("compare exits 2 when no green candidate tested the commit, its report is gone, or Jenkins refuses", async () => {
  await withJenkins({ [LIST]: { builds } }, async ({ config }) => {
    deepStrictEqual(await run(["compare", "b".repeat(40)], config), { code: 2, lines: [`no green JClaw-candidate build tested ${"b".repeat(40)}`] });
    deepStrictEqual(await run(["compare", SHA], config), { code: 2, lines: ["candidate #90 (v1.2.0-rc.2) has no test report"] });
  });
  await withJenkins({ [LIST]: 403 }, async ({ config }) => {
    deepStrictEqual(await run(["compare", SHA], config), { code: 2, lines: ["Jenkins could not be asked: Jenkins answered 403 for /job/JClaw-candidate/api/json"] });
  });
});

test("slowest names the latest green candidate's slowest backend classes", async () => {
  const routes = { [LIST]: { builds: [{ ...T, result: "FAILURE" }, B(80, 9)] }, [report(80)]: suites({ A: 1, B: 9, C: 5, "x.test.ts": 50 }) };
  await withJenkins(routes, async ({ config }) => {
    deepStrictEqual(await run(["slowest", "2"], config), { code: 0, lines: ["B,C"] });
    deepStrictEqual(await run(["slowest"], config), { code: 0, lines: ["B,C,A"] });
  });
});

test("bad arguments and a config without Jenkins exit 2 before asking anything", async () => {
  for (const args of [[], ["compare"], ["compare", "abc"], ["slowest", "0"], ["slowest", "x"], ["other"]]) {
    deepStrictEqual(await run(args, "/nonexistent"), { code: 2, lines: ["give compare <full sha>, or slowest [count]"] }, args.join(" "));
  }
  deepStrictEqual(await run(["slowest"], "/nonexistent"), { code: 2, lines: ["no jenkins MCP server with an Authorization header in /nonexistent"] });
});

test("the CLI prints a report on stdout and exits with its code", async () => {
  const routes = { [LIST]: { builds: [T, B(80, 9)] }, [report(90)]: suites({ A: 10 }), [report(80)]: suites({ A: 10 }) };
  await withJenkins(routes, async ({ config }) => {
    const cli = await new Promise((settle) => {
      const child = spawn(process.execPath, [join(ROOT, "bin", "test-class-times.mjs"), "compare", SHA], { env: { ...process.env, JCLAW_CLAUDE_JSON: config } });
      let out = "";
      child.stdout.on("data", (d) => { out += d; });
      child.on("close", (code) => settle({ code, out }));
    });
    strictEqual(cli.code, 0);
    strictEqual(cli.out.split("\n")[0], "Test class times: candidate #90 (v1.2.0-rc.2) against the median of #80 (v1.1.9-rc.1).");
  });
  const bad = spawnSync(process.execPath, [join(ROOT, "bin", "test-class-times.mjs")], { encoding: "utf8" });
  strictEqual(bad.status, 2);
  strictEqual(bad.stderr, "give compare <full sha>, or slowest [count]\n");
});

test("the thresholds are the measured ones", () => {
  deepStrictEqual(THRESHOLDS, { ratio: 1.5, seconds: 5, newSeconds: 15, totalShare: 0.15 });
});
