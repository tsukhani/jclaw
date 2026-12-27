import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { after, before, test } from "node:test";
import { fileURLToPath } from "node:url";

const ROOT = dirname(dirname(fileURLToPath(import.meta.url)));
const PLANNER = join(ROOT, ".claude", "audit", "test-plan.mjs");
let repo;

const FILES = {
  "conf/routes": "GET /api/things Things.list\n",
  "app/services/Thing.java": "package services;\npublic class Thing {}\n",
  "app/services/Lonely.java": "package services;\npublic class Lonely {}\n",
  "test/PlainTest.java": "import services.Thing;\nclass PlainTest { @Test void a() {} }\n",
  "test/ParamsTest.java": "import services.Thing;\nclass ParamsTest { @ParameterizedTest void a(int n) {} }\n",
  "test/RepeatsTest.java": "class RepeatsTest { @RepeatedTest(3) void a() {} }\n",
  "test/FactoryTest.java": "class FactoryTest { @TestFactory Object a() { return null; } }\n",
  "test/TemplateTest.java": "class TemplateTest { @TestTemplate void a() {} }\n",
  "test/BaseUnitTest.java": "abstract class BaseUnitTest {}\n",
  "test/ShapeConformanceTest.java": "class ShapeConformanceTest { @Test void a() {} }\n",
  "test/ThingFixture.java": "class ThingFixture {}\n",
};

before(() => {
  repo = mkdtempSync(join(tmpdir(), "audit-args-"));
  for (const [path, text] of Object.entries(FILES)) {
    mkdirSync(join(repo, dirname(path)), { recursive: true });
    writeFileSync(join(repo, path), text);
  }
  const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith("GIT_")));
  execFileSync("git", ["init", "-q"], { cwd: repo, env });
  execFileSync("git", ["add", "."], { cwd: repo, env });
});
after(() => rmSync(repo, { recursive: true, force: true }));

function plan(...args) {
  const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith("GIT_")));
  const { status, stdout, stderr } = spawnSync("node", [PLANNER, ...args], { cwd: repo, env, encoding: "utf8" });
  return { status, stderr, plan: status === 0 ? JSON.parse(stdout) : null };
}
const testPaths = (p) => p.units.flatMap((u) => u.tests.map((t) => t.path)).sort();

test("a class whose only tests are parameterized, repeated, factories or templates gets a unit", () => {
  const { plan: p } = plan("test");
  assert.deepEqual(testPaths(p), ["test/FactoryTest.java", "test/ParamsTest.java", "test/PlainTest.java",
    "test/RepeatsTest.java", "test/TemplateTest.java"]);
  assert.equal(p.totalFiles, 5);
});

test("a Test class in no unit is listed under excluded with why", () => {
  const { plan: p } = plan("test");
  assert.deepEqual(p.excluded, [
    { path: "test/BaseUnitTest.java", reason: "holds no test method" },
    { path: "test/ShapeConformanceTest.java", reason: "rule check (ArchUnit or conformance): guards the tree, not a behaviour" },
  ]);
});

test("a named file that would land in no unit fails the plan by name", () => {
  const { status, stderr } = plan("test/PlainTest.java", "test/ThingFixture.java");
  assert.equal(status, 1);
  assert.match(stderr, /neither a test nor audited code, so in no unit: test\/ThingFixture\.java\n/);
});

test("a pathspec that matches no tracked file fails the plan by name, beside one that matches", () => {
  const { status, stderr } = plan("test/PlainTest.java", "test/PlianTest.java");
  assert.equal(status, 1);
  assert.match(stderr, /no tracked file under test\/PlianTest\.java\n/);
});

test("a named test, a named code file and an exclusion pathspec each still plan", () => {
  assert.deepEqual(testPaths(plan("test/ParamsTest.java").plan), ["test/ParamsTest.java"]);
  const code = plan("app/services/Lonely.java").plan;
  assert.deepEqual(code.units.map((u) => [u.kind, u.cut]), [["code", ["app/services/Lonely.java"]]]);
  assert.deepEqual(testPaths(plan("test", ":!test/PlainTest.java").plan).includes("test/PlainTest.java"), false);
});

test("the plan names each unit's code once, not once per test", () => {
  const { plan: p } = plan("test");
  assert.deepEqual(p.units[0].cut, ["app/services/Thing.java"]);
  for (const t of p.units[0].tests) assert.deepEqual(Object.keys(t).sort(), ["loc", "path", "routes"]);
});

// A workflow script runs as an async function's body, with its one export stripped and these names in scope.
const AsyncFunction = (async () => {}).constructor;
async function start(name, args) {
  const text = readFileSync(join(ROOT, ".claude", "workflows", `${name}.js`), "utf8").replace(/^export const meta/m, "const meta");
  const stop = () => { throw new Error("started"); };
  const names = { args, log: stop, phase: stop, agent: stop, parallel: stop, pipeline: stop, workflow: stop, budget: { total: null, spent: () => 0, remaining: () => Infinity } };
  try {
    await new AsyncFunction(...Object.keys(names), text)(...Object.values(names));
    return "finished";
  } catch (error) {
    return error.message;
  }
}

const UNITS = { totalFiles: 1, totalLoc: 5, head: "a", root: "/r", logDir: "/l", scope: "test",
  units: [{ id: "t001", kind: "tests", lang: "java", count: 1, loc: 5, tests: [{ path: "test/A.java", loc: 5, routes: [] }], cut: [], slices: [] }] };
const VALID = {
  "test-audit": UNITS,
  "code-audit": UNITS,
  "resilience-audit": { groups: ["no-such-group"] },
  "audit-backlog": { source: "code-audit", findings: [], themes: [] },
};

for (const [name, args] of Object.entries(VALID)) {
  test(`${name} reads args handed over as JSON text as it reads the object`, async () => {
    const asObject = await start(name, args);
    assert.equal(await start(name, JSON.stringify(args)), asObject);
    assert.doesNotMatch(asObject, /takes/);
  });

  test(`${name} says so when its args are text that is not JSON`, async () => {
    assert.match(await start(name, '{"units": ['), new RegExp(`^${name}'s args arrived as 11 characters of text that is not JSON`));
  });
}
