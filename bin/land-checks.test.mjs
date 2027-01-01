// Tests for bin/land-checks.mjs: node --test bin/land-checks.test.mjs
// The CLI runs in a scratch repository with a stand-in gradlew, against a local HTTP stub of Sonar, so no test reaches
// the real one or reads ~/.claude.json.

import { execFileSync, spawn } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { deepStrictEqual, match, strictEqual } from "node:assert/strict";
import { javaFiles, newIssues, ownTests } from "./land-checks.mjs";

const SCRIPT = fileURLToPath(new URL("land-checks.mjs", import.meta.url));
const TOKEN = "stub-token";
const PREFIX = "abundent:jclaw-land-";
const HEADER = "==> Sonar on the 1 Java file the branch changes\n";
const issue = (rule, file, line, hash, message = `${rule} says no.`) => ({ rule: `java:${rule}`, component: `abundent:jclaw:${file}`, line, hash, message });

test("the Java files are those under app/ and test/ that the branch leaves in place, and its own tests leave out the rule checks", () => {
  const changes = [["M", "app/a/B.java"], ["A", "test/BTest.java"], ["M", "test/BFixture.java"], ["D", "test/GoneTest.java"], ["M", "test/ArchitectureTest.java"],
    ["A", "test/NewConformanceTest.java"], ["M", "test/data/OldTest.java"], ["M", "frontend/a.ts"], ["M", "sidecar/ATest.java"], ["D", "app/a/C.java"]]
    .map(([status, path]) => ({ status, path }));
  deepStrictEqual(javaFiles(changes), ["app/a/B.java", "test/BTest.java", "test/BFixture.java", "test/ArchitectureTest.java", "test/NewConformanceTest.java", "test/data/OldTest.java"]);
  deepStrictEqual(ownTests(changes), ["BTest"]);
});

test("an issue main has is not new when its line moved, its line was edited or it left its file, and a second copy of it is", () => {
  const known = [issue("S1", "app/A.java", 10, "h1"), issue("S2", "app/A.java", 20, "h2"), issue("S3", "app/A.java", 30, "h3", "Reviewed.")];
  const same = [issue("S1", "app/A.java", 90, "h1"), issue("S2", "app/New.java", 1, "h2"), issue("S3", "app/A.java", 31, "h3b", "Reviewed.")];
  const changed = ["app/A.java", "app/B.java", "app/New.java"];
  deepStrictEqual(newIssues(same, known, changed), []);
  const second = issue("S1", "app/A.java", 11, "h1");
  deepStrictEqual(newIssues([...same, second], known, changed), [second]);
  const others = [issue("S9", "app/A.java", 10, "h1"), issue("S1", "app/A.java", 10, "h9", "Another."), issue("S3", "app/B.java", 30, "h9", "Reviewed.")];
  deepStrictEqual(newIssues(others, known, changed), others);
  // A hotspot has no hash, and must not match an issue that has none either.
  const bare = { ...issue("S4", "app/B.java", 1), hash: undefined };
  deepStrictEqual(newIssues([bare], [{ ...bare, component: "abundent:jclaw:app/C.java" }], ["app/B.java", "app/C.java"]), [bare]);
});

test("an issue in another file is main's only when main's own is no longer where it was, and then only one of them is", () => {
  const old = issue("S1181", "app/Old.java", 10, "h1");
  const [one, two] = [issue("S1181", "app/New.java", 5, "h1"), issue("S1181", "app/Newer.java", 7, "h1")];
  deepStrictEqual(newIssues([one], [old], ["app/New.java"]), [one], "Old.java is not touched");
  deepStrictEqual(newIssues([one, { ...old, line: 12 }], [old], ["app/New.java", "app/Old.java"]), [one], "Old.java still holds it");
  deepStrictEqual(newIssues([one, { ...old, line: 12, hash: "h2" }], [old], ["app/New.java", "app/Old.java"]), [one], "Old.java holds it on an edited line");
  deepStrictEqual(newIssues([one], [old], ["app/New.java", "app/Old.java"]), [], "it left Old.java, or Old.java is gone");
  deepStrictEqual(newIssues([one, two], [old], ["app/New.java", "app/Newer.java", "app/Old.java"]), [two]);
});

// A repository that holds `base`, whose branch changes `files` and deletes those `gone`, and a stub that answers as Sonar
// does with `found` in the new project.
async function land(args, { ps, base = {}, gone = [], files = { "app/B.java": "class B {}\n" }, standIns = {}, env = {}, found = [], known = [], hotspots = [], left = [], gradle = 0, server: up = true, status = "SUCCESS", config } = {}) {
  const root = mkdtempSync(join(tmpdir(), "land-checks-"));
  const git = (...a) => execFileSync("/usr/bin/git", ["-c", "user.name=Land", "-c", "user.email=land@example.invalid", "-c", "commit.gpgsign=false", ...a], { cwd: root, stdio: "pipe" });
  const put = (name, text, mode) => {
    mkdirSync(dirname(join(root, name)), { recursive: true });
    writeFileSync(join(root, name), text, { mode });
  };
  const asked = [];
  const projects = new Set(left);
  const answers = {
    "GET /api/projects/search": () => ({ components: [...projects].map((key) => ({ key })) }),
    "POST /api/projects/create": (q) => (projects.add(q.project), {}),
    "POST /api/projects/delete": (q) => (projects.delete(q.project), {}),
    "POST /api/qualityprofiles/add_project": () => ({}),
    "GET /api/ce/component": () => ({ queue: [], current: { status } }),
    "GET /api/issues/search": (q) => {
      const all = (q.components === "abundent:jclaw" ? known.filter((i) => q.rules.split(",").includes(i.rule)) : found)
        .filter(({ issueStatus = "OPEN" }) => q.issueStatuses.split(",").includes(issueStatus));
      return { paging: { total: all.length }, issues: all.slice((q.p - 1) * q.ps, q.p * q.ps) };
    },
    "GET /api/hotspots/search": (q) => ({ paging: { total: hotspots.length }, hotspots: q.status === "REVIEWED" ? hotspots : [] }),
  };
  const server = createServer(async (req, res) => {
    const url = new URL(req.url, "http://stub");
    let body = "";
    for await (const chunk of req) body += chunk;
    const query = Object.fromEntries([...url.searchParams, ...new URLSearchParams(body)]);
    const name = `${req.method} ${url.pathname}`;
    asked.push([name, query]);
    if (req.headers.authorization !== `Bearer ${TOKEN}` || !answers[name]) res.writeHead(401).end();
    else res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify(answers[name](query)));
  });
  await new Promise((ready) => server.listen(0, "127.0.0.1", ready));
  const { port } = server.address();
  if (!up) await new Promise((closed) => server.close(closed));
  try {
    git("init", "-q", "-b", "main");
    put(".gitignore", "logs/\nclaude.json\n");
    put("gradlew", `#!/bin/sh\nprintf '%s\\n' "$SONAR_HOST_URL" "$SONAR_TOKEN" "$@" > logs/gradlew-ran\nexit ${gradle}\n`, 0o755);
    for (const [name, text] of Object.entries(base)) put(name, text, text.startsWith("#!") ? 0o755 : undefined);
    git("add", "-A");
    git("commit", "-q", "-m", "base");
    git("switch", "-q", "-c", "branch");
    for (const [name, text] of Object.entries(files)) put(name, text);
    for (const name of gone) rmSync(join(root, name));
    git("add", "-A");
    git("commit", "-q", "-m", "change");
    for (const [name, text] of Object.entries({ ...standIns, ...(ps === undefined ? {} : { ps }) })) put(`stand-ins/${name}`, text, 0o755);
    put("claude.json", config ?? JSON.stringify({ mcpServers: { sonarqube: { env: { SONARQUBE_URL: `http://127.0.0.1:${port}`, SONARQUBE_TOKEN: TOKEN } } } }));
    const { code, out } = await new Promise((settle) => {
      const child = spawn(process.execPath, [SCRIPT, ...args], { cwd: root, env: { ...process.env, PATH: `${join(root, "stand-ins")}:${process.env.PATH}`, JCLAW_CLAUDE_JSON: join(root, "claude.json"), ...env } });
      let text = "";
      child.stdout.on("data", (d) => { text += d; });
      child.stderr.on("data", (d) => { text += d; });
      child.on("close", (exit) => settle({ code: exit, out: text.replaceAll(root, "<root>") }));
    });
    strictEqual(out.includes(TOKEN), false, "the token is never printed");
    const lines = (name) => (existsSync(join(root, "logs", name)) ? readFileSync(join(root, "logs", name), "utf8").trim().split("\n") : undefined);
    return { code, out, asked, projects: [...projects], gradlew: lines("gradlew-ran"), calls: lines("calls") };
  } finally {
    if (up) await new Promise((closed) => server.close(closed));
    rmSync(root, { recursive: true, force: true });
  }
}

test("tests prints the branch's own test classes, comma-separated, or an empty line", async () => {
  const two = await land(["tests"], { files: { "test/ATest.java": "", "test/BTest.java": "", "app/C.java": "" } });
  deepStrictEqual([two.code, two.out], [0, "ATest,BTest\n"]);
  const none = await land(["tests"], { files: { "app/C.java": "" } });
  deepStrictEqual([none.code, none.out], [0, "\n"]);
});

test("a new issue refuses the landing with its rule, file, line and message, and the temporary project is gone", async () => {
  const accepted = issue("S2160", "app/B.java", 3, "h1");
  const run = await land(["sonar"], { files: { "app/B.java": "class B {}\n", "test/BTest.java": "class BTest {}\n" },
    found: [{ ...accepted, line: 8 }, issue("S3254", "app/B.java", 151, "h2", "Remove this default value.")], known: [accepted] });
  deepStrictEqual([run.code, run.out], [1, "==> Sonar on the 2 Java files the branch changes\nSonar issues main does not have:\n  java:S3254 app/B.java:151 Remove this default value.\n"]);
  deepStrictEqual(run.projects, []);
  const [, created] = run.asked.find(([name]) => name === "POST /api/projects/create");
  match(created.project, /^abundent:jclaw-land-\d{13}-\d+$/);
  strictEqual(created.visibility, "private");
  deepStrictEqual(run.asked.find(([name]) => name === "POST /api/qualityprofiles/add_project")[1], { language: "java", qualityProfile: "JClaw Java", project: created.project });
  strictEqual(run.gradlew[1], TOKEN);
  for (const option of ["sonar", `-Dsonar.projectKey=${created.project}`, "-Dsonar.inclusions=app/B.java", "-Dsonar.test.inclusions=test/BTest.java"]) strictEqual(run.gradlew.includes(option), true, option);
});

test("issues main holds as open, accepted, false positive or a reviewed hotspot do not hold the landing, and one it has fixed does", async () => {
  const accepted = Array.from({ length: 501 }, (_, i) => ({ ...issue("S2160", "app/B.java", i, `h${i}`, `Number ${i}.`), issueStatus: "ACCEPTED" }));
  const others = ["OPEN", "CONFIRMED", "FALSE_POSITIVE"].map((issueStatus, i) => ({ ...issue(`S10${i}`, "app/B.java", i, `o${i}`), issueStatus }));
  const hotspot = issue("S2077", "app/B.java", 1500, "h", "Make sure this query is safe.");
  const open = (i) => ({ ...i, issueStatus: "OPEN" });
  const main = { known: [...accepted, ...others], hotspots: [{ ruleKey: hotspot.rule, component: hotspot.component, message: hotspot.message, line: 1494 }] };
  const run = await land(["sonar"], { ...main, found: [open(accepted[500]), ...others.map(open), hotspot] });
  deepStrictEqual([run.code, run.out], [0, `${HEADER}Sonar found no new issue.\n`]);

  const fixed = issue("S2160", "app/B.java", 9, "f", "Fixed on main.");
  const back = await land(["sonar"], { known: [{ ...fixed, issueStatus: "FIXED" }], found: [fixed] });
  deepStrictEqual([back.code, back.out], [1, `${HEADER}Sonar issues main does not have:\n  java:S2160 app/B.java:9 Fixed on main.\n`]);
});

test("a fault copied into a new file refuses the landing though main has accepted it in a file the branch leaves alone, and one moved there does not", async () => {
  const old = { ...issue("S1181", "app/Old.java", 10, "h1", "Catch Exception."), issueStatus: "ACCEPTED" };
  const moved = { base: { "app/Old.java": "class Old {}\n" }, files: { "app/New.java": "class New {}\n" }, known: [old], found: [issue("S1181", "app/New.java", 5, "h1", "Catch Exception.")] };
  const copied = await land(["sonar"], moved);
  deepStrictEqual([copied.code, copied.out], [1, `${HEADER}Sonar issues main does not have:\n  java:S1181 app/New.java:5 Catch Exception.\n`]);
  const run = await land(["sonar"], { ...moved, gone: ["app/Old.java"] });
  deepStrictEqual([run.code, run.out], [0, `${HEADER}Sonar found no new issue.\n`]);
});

test("a rule the operator accepts is let through and named, and any other still refuses", async () => {
  const found = [issue("S1", "app/B.java", 1, "h1"), issue("S2", "app/B.java", 2, "h2")];
  const through = `${HEADER}Sonar issues let through, to mark with /sonar once Jenkins has analysed main:\n  java:S1 app/B.java:1 S1 says no.\n`;
  const one = await land(["sonar", "--accept", "java:S1"], { found });
  deepStrictEqual([one.code, one.out], [1, `${through}Sonar issues main does not have:\n  java:S2 app/B.java:2 S2 says no.\n`]);
  const both = await land(["sonar", "--accept", "java:S1,java:S2"], { found: [found[0]] });
  deepStrictEqual([both.code, both.out], [0, `${through}Sonar found no other new issue.\n`]);
});

test("a branch without Java changes asks Sonar nothing", async () => {
  const run = await land(["sonar"], { files: { "docs/a.md": "a\n" } });
  deepStrictEqual([run.code, run.out, run.asked, run.gradlew], [0, "", [], undefined]);
});

test("without a word from Sonar the check is skipped, saying why, and no project stays", async () => {
  const skipped = (why, asked = true) => `${asked ? HEADER : ""}Sonar did not check this branch: ${why}. Jenkins runs it once main has moved.\n`;
  for (const [setting, why, asked] of [
    [{ server: false }, "it could not be reached (ECONNREFUSED)"],
    [{ config: "{}" }, "Claude Code's config names no sonarqube MCP server with an address and a token", false],
    [{ config: "{" }, "Claude Code's config cannot be read (SyntaxError)", false],
    [{ gradle: 1 }, "the analysis failed: <root>/logs/land-sonar.log"],
    [{ status: "FAILED" }, "Sonar's own part of the analysis ended FAILED"],
  ]) {
    const run = await land(["sonar"], setting);
    deepStrictEqual([run.code, run.out.replace(/\/private(?=<root>)/, ""), run.projects], [3, skipped(why, asked), []]);
  }
});

test("a landing deletes the project of one cut off over an hour ago, and leaves one that may be running", async () => {
  const [old, running, other] = [`${PREFIX}${Date.now() - 61 * 60_000}-1`, `${PREFIX}${Date.now() - 59 * 60_000}-2`, "abundent:jclaw-landscape"];
  const run = await land(["sonar"], { left: [old, running, other] });
  deepStrictEqual([run.code, run.projects], [0, [running, other]]);
});

test("anything else prints the usage and exits 2", async () => {
  for (const args of [[], ["tests", "x"], ["sonar", "--accept"], ["sonar", "--accept", "S1"], ["sonar", "--accept", "java:S1", "x"], ["sonar", "x"], ["factory", "x"]]) {
    const run = await land(args);
    deepStrictEqual([run.code, run.out], [2, "usage: land-checks.mjs tests | wait | factory | sonar [--accept <rule>[,<rule>]]\n"], args.join(" "));
  }
});

test("the branch's tests wait for a full suite elsewhere to end, and say for what", async () => {
  const suite = "900 1 /jdk/bin/java -Dx=y -jar /work/other/gradle/wrapper/gradle-wrapper.jar test --rerun";
  // There the first time it is asked, and gone the second.
  const run = await land(["wait"], { ps: `#!/bin/sh\n[ -e logs/asked ] && exit 0\nmkdir -p logs; touch logs/asked\necho '${suite}'\n` });
  deepStrictEqual([run.code, run.out], [0, "Waiting for a full test suite in /work/other (pid 900) to end before the branch's tests start.\n"]);
  const free = await land(["wait"], { ps: `#!/bin/sh\necho '${suite} --tests ATest'\n` });
  deepStrictEqual([free.code, free.out], [0, ""]);
});

// A clock that moves only when the script sleeps, by 14 minutes each time.
const CLOCK = `--import=data:text/javascript,${encodeURIComponent(`
  import timers from "node:timers/promises";
  import { syncBuiltinESMExports } from "node:module";
  let now = 0;
  Date.now = () => now;
  timers.setTimeout = async () => { now += 14 * 60_000; };
  syncBuiltinESMExports();
`)}`;
const ENDLESS_SUITE = "#!/bin/sh\nmkdir -p logs; echo asked >> logs/calls\necho '900 1 /jdk/bin/java -jar /work/other/gradle/wrapper/gradle-wrapper.jar test --rerun'\n";

test("a full suite that has not ended after 15 minutes stops the landing, and one still running after 14 is waited for", async () => {
  const run = await land(["wait"], { ps: ENDLESS_SUITE, env: { NODE_OPTIONS: CLOCK } });
  deepStrictEqual([run.code, run.out, run.calls], [1, "Waiting for a full test suite in /work/other (pid 900) to end before the branch's tests start.\n"
    + "Still running after 15 minutes: a full test suite in /work/other (pid 900).\n", ["asked", "asked", "asked"]]);
});

// The factory's folder and what its checks read, with stand-ins for its installer and for pnpm, which print what `says` holds.
const factory = ({ says = "", fail = "", ps = "#!/bin/sh\n", ...rest }) => land(["factory"], { ps, ...rest,
  base: { ".sandcastle/run.sh": `#!/bin/sh\necho "run.sh $*" >> ../logs/calls\n[ '${fail}' != install ]\n`,
    ".sandcastle/multi/settings.check.ts": 'const GUARDS = ["bin/guard.mjs", ...["Gate"].map((name) => `app/${name}.java`)];', ".sandcastle/multi/loop.ts": "// Plain\n",
    ".software-factory.json": JSON.stringify({ setup: "sh bin/setup.sh", sensitivePaths: ["bin", "app/*Policy.java", "docs/agents", ".mcp.json"] }), ".devcontainer/Dockerfile": "COPY tools/version /opt/\n",
    ...Object.fromEntries(["bin/main-build.mjs", "bin/guard.mjs", "bin/setup.sh", "bin/a.mjs", "bin/a.test.mjs", "app/Gate.java", "app/Plain.java", "app/OnePolicy.java", "app/TwoPolicy.java", "docs/agents/only.md", "tools/version"].map((name) => [name, ""])), ...rest.base },
  standIns: { pnpm: `#!/bin/sh\necho "pnpm $* in $(basename "$PWD")" >> ../logs/calls\ncat <<'END'\n${says}\nEND\n[ '${fail}' != check ]\n` } });
const FACTORY = "==> The software factory's own checks, which take two to four minutes\n";

test("the factory's own checks run when the branch changes a file they read, or deletes one they need to be there", async () => {
  const gone = (...names) => ({ files: {}, gone: names });
  for (const change of [
    ...[".sandcastle/multi/loop.ts", ".software-factory.json", ".mcp.json", ".devcontainer/Dockerfile", "bin/main-build.mjs", "bin/fixtures/new.test.mjs"].map((name) => ({ files: { [name]: "{}" } })),
    gone(".sandcastle/multi/loop.ts"),
    // Named by a check, by its path and as a class, by the settings and by the Dockerfile.
    gone("bin/guard.mjs"), gone("app/Gate.java"), gone("bin/setup.sh"), gone("tools/version"),
    // The last that a sensitive path matched, one with a wildcard and a folder.
    gone("app/OnePolicy.java", "app/TwoPolicy.java"), gone("docs/agents/only.md"),
  ]) {
    const run = await factory(change);
    deepStrictEqual([run.code, run.out, run.calls], [0, `${FACTORY}They passed.\n`, ["run.sh --install-only", "pnpm run check in .sandcastle"]], JSON.stringify(change));
  }
});

test("no other change runs the factory's own checks, a new test in bin/ or a sensitive file fewer included", async () => {
  for (const change of [
    { files: { "app/B.java": "", "app/Gate.java": "1", "bin/new.test.mjs": "", "bin/a.mjs": "1", "bin/guard.mjs": "1", ".devcontainer/devcontainer.json": "{}", "docs/.sandcastle.md": "" } },
    { files: {}, gone: ["app/Plain.java", "app/OnePolicy.java", "bin/a.mjs", "bin/a.test.mjs"] },
    { base: { ".software-factory.json": "{}" }, files: {}, gone: ["app/Plain.java"] },
  ]) {
    const run = await factory({ ...change, ps: ENDLESS_SUITE, env: { NODE_OPTIONS: CLOCK } });
    deepStrictEqual([run.code, run.out, run.calls], [0, "", undefined], JSON.stringify(change));
  }
  // As in a repository without the factory.
  const none = await land(["factory"], { base: { "app/A.java": "" }, files: {}, gone: ["app/A.java"] });
  deepStrictEqual([none.code, none.out], [0, ""]);
});

test("a failed check of the factory's own refuses the landing, named, as does an install that fails", async () => {
  const files = { ".sandcastle/board.ts": "" };
  const says = "ok   a story waits: 1\nFAIL a story lands: 2\nboard.ts(3,5): error TS2322: Type 'a' is not 'b'.\n✔ the first (1ms)\n✖ the second (2ms)\n✖ failing tests:\n✖ the second (2ms)";
  const run = await factory({ files, says, fail: "check" });
  const plain = ({ out }) => out.replace(/\/private(?=<root>)/, "");
  deepStrictEqual([run.code, plain(run)], [1, `${FACTORY}They failed: <root>/logs/land-factory.log\n  FAIL a story lands: 2\n  board.ts(3,5): error TS2322: Type 'a' is not 'b'.\n  ✖ the second (2ms)\n`]);
  const install = await factory({ files, fail: "install" });
  deepStrictEqual([install.code, plain(install), install.calls], [1, `${FACTORY}They failed: <root>/logs/land-factory.log\n`, ["run.sh --install-only"]]);
});

test("the factory's own checks do not start beside a full suite that does not end", async () => {
  const run = await factory({ files: { ".sandcastle/board.ts": "" }, ps: ENDLESS_SUITE, env: { NODE_OPTIONS: CLOCK } });
  deepStrictEqual([run.code, run.out, run.calls], [1, "Waiting for a full test suite in /work/other (pid 900) to end before the factory's checks start.\n"
    + "Still running after 15 minutes: a full test suite in /work/other (pid 900).\n", ["asked", "asked", "asked"]]);
});
