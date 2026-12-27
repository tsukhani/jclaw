// node --test bin/candidate-vouch.test.mjs
// The CLI runs against a local HTTP stub of Jenkins, so no test reaches the real one or reads ~/.claude.json.

import { deepStrictEqual, strictEqual } from "node:assert";
import { spawn, spawnSync } from "node:child_process";
import { chmodSync, copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { jenkinsFrom, vouchingBuild } from "./candidate-vouch.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const SCRIPT = join(ROOT, "bin", "candidate-vouch.mjs");
const SHA = "a".repeat(40);
const AUTH = "Basic dXNlcjp0b2tlbg==";
const mcp = (args) => ({ mcpServers: { jenkins: { command: "npx", args } } });
const ARGS = (url) => ["-y", "mcp-remote", url, "--header", `Authorization:${AUTH}`];
const candidate = (over = {}) => ({ number: 1418, result: "SUCCESS", building: false,
  displayName: `#1418 candidate ${SHA.slice(0, 12)}`, description: `tested ${SHA}`, ...over });

test("Jenkins' address and header come from the jenkins MCP server's arguments", () => {
  deepStrictEqual(jenkinsFrom(mcp(ARGS("https://jenkins.example.com/mcp-server/mcp"))),
    { base: "https://jenkins.example.com", authorization: AUTH });
  deepStrictEqual(jenkinsFrom(mcp(["mcp-remote", "https://ci.example.com/mcp-server/mcp/", "--header", "authorization: Bearer t"])),
    { base: "https://ci.example.com", authorization: "Bearer t" });
});

test("an http jenkins MCP server gives its url and Authorization header, whatever the header's case", () => {
  const http = (server) => ({ mcpServers: { jenkins: { type: "http", ...server } } });
  deepStrictEqual(jenkinsFrom(http({ url: "https://jenkins.example.com/mcp-server/mcp", headers: { Authorization: AUTH } })),
    { base: "https://jenkins.example.com", authorization: AUTH });
  deepStrictEqual(jenkinsFrom(http({ url: "https://ci.example.com/mcp-server/mcp/", headers: { authorization: " Bearer t " } })),
    { base: "https://ci.example.com", authorization: "Bearer t" });
  strictEqual(jenkinsFrom(http({ url: "https://j.example.com/mcp-server/mcp" })), null);
  strictEqual(jenkinsFrom(http({ url: "https://j.example.com/mcp-server/mcp", headers: { "X-Other": "1" } })), null);
  strictEqual(jenkinsFrom(http({ url: "https://j.example.com/mcp-server/mcp", headers: { Authorization: "  " } })), null);
  strictEqual(jenkinsFrom(http({ headers: { Authorization: AUTH } })), null);
  strictEqual(jenkinsFrom(http({ url: "ftp://j.example.com/mcp-server/mcp", headers: { Authorization: AUTH } })), null);
});

test("a config without the server, its URL or an Authorization header gives no Jenkins", () => {
  strictEqual(jenkinsFrom({}), null);
  strictEqual(jenkinsFrom(null), null);
  strictEqual(jenkinsFrom(mcp(["mcp-remote", "https://jenkins.example.com/mcp-server/mcp"])), null);
  strictEqual(jenkinsFrom(mcp(["mcp-remote", "--header", `Authorization:${AUTH}`])), null);
  strictEqual(jenkinsFrom(mcp(["mcp-remote", "https://j.example.com/mcp-server/mcp", "--header", "X-Other:1"])), null);
  strictEqual(jenkinsFrom(mcp(["mcp-remote", "https://j.example.com/mcp-server/mcp", "--header"])), null);
});

test("only a finished, green candidate build of the commit vouches for it", () => {
  deepStrictEqual(vouchingBuild([candidate({ number: 1419, description: "tested " + "b".repeat(40) }), candidate()], SHA),
    candidate());
  for (const over of [{ result: "FAILURE" }, { result: null, building: true }, { building: true },
    { description: `tested ${"b".repeat(40)}` }, { description: `tested ${SHA.slice(0, 12)}` }, { description: null }]) {
    strictEqual(vouchingBuild([candidate(over)], SHA), null, JSON.stringify(over));
  }
  strictEqual(vouchingBuild([], SHA), null);
  strictEqual(vouchingBuild(undefined, SHA), null);
});

test("a candidate job's build vouches whatever its name, and a legacy JClaw build only when named for the commit", () => {
  for (const displayName of ["v1.0.22-rc.2", "#7", undefined]) {
    deepStrictEqual(vouchingBuild([candidate({ displayName })], SHA), candidate({ displayName }), String(displayName));
  }
  const legacy = candidate({ job: "JClaw" });
  deepStrictEqual(vouchingBuild([legacy], SHA), legacy);
  for (const displayName of ["#1427", "#1418 candidate bbbbbbbbbbbb", "v1.0.20-rc.1"]) {
    strictEqual(vouchingBuild([candidate({ job: "JClaw", displayName })], SHA), null, displayName);
  }
});

const withJenkins = async (respond, body) => {
  const seen = [];
  const server = createServer((req, res) => {
    seen.push({ url: req.url, authorization: req.headers.authorization });
    respond(req, res);
  });
  await new Promise((ready) => server.listen(0, "127.0.0.1", ready));
  const dir = mkdtempSync(join(tmpdir(), "candidate-vouch-"));
  try {
    const config = join(dir, "claude.json");
    writeFileSync(config, JSON.stringify(mcp(ARGS(`http://127.0.0.1:${server.address().port}/mcp-server/mcp`))));
    await body({ config, dir, seen });
  } finally {
    await new Promise((closed) => server.close(closed));
    rmSync(dir, { recursive: true, force: true });
  }
};

const cli = (args, config) => new Promise((settle) => {
  const child = spawn(process.execPath, [SCRIPT, ...args], { env: { ...process.env, JCLAW_CLAUDE_JSON: config } });
  let stdout = "";
  let stderr = "";
  child.stdout.on("data", (d) => { stdout += d; });
  child.stderr.on("data", (d) => { stderr += d; });
  child.on("close", (code) => settle({ code, stdout, stderr }));
});

const json = (payload) => (req, res) => {
  res.writeHead(200, { "Content-Type": "application/json" });
  res.end(JSON.stringify(payload));
};

test("the CLI prints the vouching build and exits 0, asking for the job's last 30 builds with the header", async () => {
  await withJenkins(json({ builds: [candidate()] }), async ({ config, seen }) => {
    deepStrictEqual(await cli([SHA], config), { code: 0, stdout: "#1418\n", stderr: "" });
    deepStrictEqual(seen, [{ url: "/job/JClaw-candidate/api/json?tree=builds[number,result,building,displayName,description]{0,30}",
      authorization: AUTH }]);
  });
});

test("the CLI exits 1 when no green candidate build tested the commit", async () => {
  await withJenkins(json({ builds: [candidate({ result: "FAILURE" })] }), async ({ config }) => {
    deepStrictEqual(await cli([SHA], config), { code: 1, stdout: "", stderr: "no green candidate build tested it\n" });
  });
});

test("the CLI exits 2, never 0, when Jenkins refuses, answers what is no JSON, or is not there", async () => {
  await withJenkins((req, res) => { res.writeHead(401); res.end(); }, async ({ config }) => {
    deepStrictEqual(await cli([SHA], config), { code: 2, stdout: "", stderr: "Jenkins answered 401\n" });
  });
  await withJenkins((req, res) => { res.writeHead(200); res.end("<html>"); }, async ({ config }) => {
    const result = await cli([SHA], config);
    strictEqual(result.code, 2);
    strictEqual(result.stderr.startsWith("Jenkins could not be asked: "), true, result.stderr);
  });
  let closedPort;
  await withJenkins(json({}), async ({ dir }) => {
    const server = createServer();
    await new Promise((ready) => server.listen(0, "127.0.0.1", ready));
    closedPort = server.address().port;
    await new Promise((closed) => server.close(closed));
    const config = join(dir, "gone.json");
    writeFileSync(config, JSON.stringify(mcp(ARGS(`http://127.0.0.1:${closedPort}/mcp-server/mcp`))));
    const result = await cli([SHA], config);
    strictEqual(result.code, 2);
    strictEqual(result.stderr.startsWith("Jenkins could not be asked: "), true, result.stderr);
  });
});

test("the CLI exits 2 without asking Jenkins for a sha that is not a full one or a config it cannot read", async () => {
  await withJenkins(json({ builds: [candidate()] }), async ({ config, dir, seen }) => {
    deepStrictEqual(await cli([SHA.slice(0, 12)], config), { code: 2, stdout: "", stderr: "give the commit's full sha\n" });
    deepStrictEqual(await cli([], config), { code: 2, stdout: "", stderr: "give the commit's full sha\n" });
    const missing = join(dir, "missing.json");
    deepStrictEqual(await cli([SHA], missing), { code: 2, stdout: "",
      stderr: `no jenkins MCP server with an Authorization header in ${missing}\n` });
    deepStrictEqual(seen, []);
  });
});

// The real pre-push hook, policy guard, vouch script and factory frontend gate in a scratch repository, with ./jclaw.sh
// and ./gradlew stubbed to log how they were called: the suites they run are the boundary, and what the hook decides is
// under test. With tracking, main tracks origin/main and the backend selection, which reads compiled test classes the
// scratch repository has none of, is stubbed to select nothing.
const STUB = `#!/bin/sh
echo "$(basename "$0") $*\${JCLAW_TEST_FRONTEND:+ (JCLAW_TEST_FRONTEND=$JCLAW_TEST_FRONTEND)}" >> "$STUB_LOG"
[ "$1" = check ] && exit "\${STUB_CHECK_RC:-0}"
exit 0
`;

const inReleaseRepo = (respond, body, { tracking = false } = {}) => withJenkins(respond, async ({ config, dir, seen }) => {
  const stubLog = join(dir, "stub.log");
  const env = { ...process.env, GIT_CONFIG_GLOBAL: "/dev/null", GIT_CONFIG_NOSYSTEM: "1", JCLAW_CLAUDE_JSON: config,
    STUB_LOG: stubLog };
  for (const k of ["JCLAW_SKIP_TESTS", "JCLAW_TEST_BACKEND", "JCLAW_TEST_FRONTEND"]) delete env[k];
  const git = (cwd, ...args) => spawnSync("git", args, { cwd, env, encoding: "utf8" });
  const work = join(dir, "work");
  git(dir, "init", "-q", "--bare", "-b", "main", "origin.git");
  git(dir, "init", "-q", "-b", "main", work);
  for (const [k, v] of [["user.name", "t"], ["user.email", "t@example.invalid"], ["commit.gpgsign", "false"],
    ["core.hooksPath", ".githooks"]]) git(work, "config", k, v);
  for (const d of [".githooks", ".sandcastle", "bin", "conf", "frontend"]) mkdirSync(join(work, d));
  copyFileSync(join(ROOT, ".githooks", "pre-push"), join(work, ".githooks", "pre-push"));
  for (const f of ["frontend-gate.ts", "package.json"]) copyFileSync(join(ROOT, ".sandcastle", f), join(work, ".sandcastle", f));
  for (const f of ["policy-guard.mjs", "candidate-vouch.mjs", "release-checked.mjs"]) copyFileSync(join(ROOT, "bin", f), join(work, "bin", f));
  writeFileSync(join(work, "bin", "ok.test.mjs"), 'import { test } from "node:test";\ntest("ok", () => {});\n');
  if (tracking) writeFileSync(join(work, "bin", "select-tests.mjs"), 'console.log("NONE");\n');
  for (const f of ["jclaw.sh", "gradlew"]) {
    writeFileSync(join(work, f), STUB);
    chmodSync(join(work, f), 0o755);
  }
  chmodSync(join(work, ".githooks", "pre-push"), 0o755);
  writeFileSync(join(work, "conf", "application.conf"), "application.name=t\napplication.version=1.0.0\n");
  git(work, "add", "-A");
  git(work, "commit", "-q", "-m", "Release v1.0.0");
  git(work, "remote", "add", "origin", join(dir, "origin.git"));
  spawnSync("git", ["push", "-q", ...(tracking ? ["-u"] : []), "origin", "HEAD"], { cwd: work, env: { ...env, JCLAW_SKIP_TESTS: "1" } });
  const commit = (message, files) => {
    for (const [path, text] of Object.entries(files)) {
      mkdirSync(dirname(join(work, path)), { recursive: true });
      writeFileSync(join(work, path), text);
    }
    git(work, "add", "-A");
    git(work, "commit", "-q", "-m", message);
    return git(work, "rev-parse", "HEAD").stdout.trim();
  };
  const push = (extra = {}) => new Promise((settle) => {
    const child = spawn("git", ["push", "origin", "HEAD"], { cwd: work, env: { ...env, ...extra } });
    let out = "";
    child.stdout.on("data", (d) => { out += d; });
    child.stderr.on("data", (d) => { out += d; });
    child.on("close", (code) => settle({ code, lines: out.split("\n").filter((l) => l.startsWith("[jclaw pre-push]")) }));
  });
  const stubbed = () => (existsSync(stubLog) ? readFileSync(stubLog, "utf8").trim().split("\n") : []);
  const onOrigin = () => git(join(dir, "origin.git"), "rev-parse", "main").stdout.trim();
  const recordPass = () => spawnSync(process.execPath, [join(work, "bin", "release-checked.mjs"), "record"], { cwd: work, env, encoding: "utf8" });
  const record = join(work, ".git", "jclaw-release-checked.json");
  const treeOf = (sha) => git(work, "rev-parse", `${sha}^{tree}`).stdout.trim();
  await body({ commit, push, stubbed, onOrigin, seen, recordPass, record, treeOf });
});

const BUMP = { "conf/application.conf": "application.name=t\napplication.version=1.0.1\n" };
const testedAs = (sha, extra = {}) => candidate({ displayName: `#1418 candidate ${sha.slice(0, 12)}`, description: `tested ${sha}`,
  ...extra });
const EVERY_TEST = ["jclaw.sh check --backend-only", "gradlew --quiet compileTestJava", "jclaw.sh test (JCLAW_TEST_FRONTEND=1)"];

test("the release commit a green candidate tested runs only the fast checks and the bin/ tests, and says why", async () => {
  let builds = [];
  await inReleaseRepo((req, res) => json({ builds })(req, res), async ({ commit, push, stubbed, onOrigin, seen }) => {
    commit("feat: a page and a script", { "frontend/a.ts": "a\n", "bin/b.mjs": "b\n" });
    const release = commit("Release v1.0.1", BUMP);
    builds = [testedAs(release, { number: 1418 })];
    const pushed = await push();
    strictEqual(pushed.code, 0, pushed.lines.join("\n"));
    deepStrictEqual(pushed.lines, [
      `[jclaw pre-push] Candidate build #1418 passed ${release} whole: skipping the backend and frontend tests.`,
      `[jclaw pre-push] /release-check recorded no pass of the fast checks on ${release} to reuse (no pass recorded).`,
      "[jclaw pre-push] Running the fast checks...",
      "[jclaw pre-push] Running the bin/ script tests...",
      "[jclaw pre-push] Checks passed — proceeding with push.",
    ]);
    deepStrictEqual(stubbed(), ["jclaw.sh check"]);
    strictEqual(onOrigin(), release);
    strictEqual(seen.length, 1);
  });
});

test("over a candidate whose range touched neither the frontend nor bin/, only the backend fast checks run", async () => {
  let builds = [];
  await inReleaseRepo((req, res) => json({ builds })(req, res), async ({ commit, push, stubbed }) => {
    commit("feat: a backend change", { "conf/routes": "GET / x\n" });
    const release = commit("Release v1.0.1", BUMP);
    builds = [testedAs(release)];
    const pushed = await push();
    strictEqual(pushed.code, 0, pushed.lines.join("\n"));
    strictEqual(pushed.lines.includes("[jclaw pre-push] Running the bin/ script tests..."), false);
    deepStrictEqual(stubbed(), ["jclaw.sh check --backend-only"]);
  });
});

test("over a candidate whose range touched only chrome-extension/, the fast checks take in the frontend", async () => {
  let builds = [];
  await inReleaseRepo((req, res) => json({ builds })(req, res), async ({ commit, push, stubbed }) => {
    commit("feat: an extension change", { "chrome-extension/background.js": "b\n" });
    const release = commit("Release v1.0.1", BUMP);
    builds = [testedAs(release)];
    const pushed = await push();
    strictEqual(pushed.code, 0, pushed.lines.join("\n"));
    deepStrictEqual(stubbed(), ["jclaw.sh check"]);
  });
});

test("the release commit /release-check recorded passing the fast checks on skips them and the bin/ tests too", async () => {
  let builds = [];
  await inReleaseRepo((req, res) => json({ builds })(req, res), async ({ commit, push, stubbed, onOrigin, recordPass }) => {
    commit("feat: a page and a script", { "frontend/a.ts": "a\n", "bin/b.mjs": "b\n" });
    const release = commit("Release v1.0.1", BUMP);
    strictEqual(recordPass().status, 0);
    builds = [testedAs(release, { number: 1418 })];
    const pushed = await push();
    strictEqual(pushed.code, 0, pushed.lines.join("\n"));
    deepStrictEqual(pushed.lines, [
      `[jclaw pre-push] Candidate build #1418 passed ${release} whole: skipping the backend and frontend tests.`,
      `[jclaw pre-push] /release-check passed the fast checks and the bin/ tests on ${release} (recorded 0 min ago): skipping them too.`,
      "[jclaw pre-push] Checks passed — proceeding with push.",
    ]);
    deepStrictEqual(stubbed(), []);
    strictEqual(onOrigin(), release);
  });
});

test("a pass recorded for another commit, for another tree, over a day ago or in a corrupt record leaves the fast checks to run", async () => {
  const day = 24 * 60 * 60 * 1000;
  const cases = [
    ["no pass recorded for this commit", ({ feature, tree }) => ({ entries: [{ commit: feature, tree, checkedAt: new Date().toISOString() }] })],
    ["the pass recorded for this commit names another tree", ({ release }) => ({ entries: [{ commit: release, tree: "2".repeat(40),
      checkedAt: new Date().toISOString() }] })],
    ["the pass was recorded 24 h ago, over the 24 h limit", ({ release, tree }) => ({ entries: [{ commit: release, tree,
      checkedAt: new Date(Date.now() - day - 60_000).toISOString() }] })],
    ["the record is unreadable", () => "{ not json"],
  ];
  for (const [reason, written] of cases) {
    let builds = [];
    await inReleaseRepo((req, res) => json({ builds })(req, res), async ({ commit, push, stubbed, record, treeOf }) => {
      const feature = commit("feat: a page and a script", { "frontend/a.ts": "a\n", "bin/b.mjs": "b\n" });
      const release = commit("Release v1.0.1", BUMP);
      const content = written({ feature, release, tree: treeOf(release) });
      writeFileSync(record, typeof content === "string" ? content : JSON.stringify(content));
      builds = [testedAs(release)];
      const pushed = await push();
      strictEqual(pushed.code, 0, pushed.lines.join("\n"));
      deepStrictEqual(pushed.lines.slice(1, 4), [
        `[jclaw pre-push] /release-check recorded no pass of the fast checks on ${release} to reuse (${reason}).`,
        "[jclaw pre-push] Running the fast checks...",
        "[jclaw pre-push] Running the bin/ script tests...",
      ], reason);
      deepStrictEqual(stubbed(), ["jclaw.sh check"], reason);
    });
  }
});

test("a recorded pass does not let failed fast checks through once it no longer vouches", async () => {
  let builds = [];
  await inReleaseRepo((req, res) => json({ builds })(req, res), async ({ commit, push, onOrigin, recordPass }) => {
    const before = onOrigin();
    commit("feat: x", { "frontend/a.ts": "a\n" });
    strictEqual(recordPass().status, 0);
    const release = commit("Release v1.0.1", BUMP);
    builds = [testedAs(release)];
    const pushed = await push({ STUB_CHECK_RC: "1" });
    strictEqual(pushed.code, 1);
    strictEqual(pushed.lines.at(-1), "[jclaw pre-push] The fast checks failed: see the output above.");
    strictEqual(onOrigin(), before);
  });
});

const scopedRun = (release, frontend) => [
  `[jclaw pre-push] No green candidate vouches for ${release} (no green candidate build tested it): running the tests.`,
  "[jclaw pre-push] Running the fast checks...",
  "[jclaw pre-push] Compiling the tests...",
  `[jclaw pre-push] Backend: nothing the change reaches; frontend checks: ${frontend}; bin/ tests: skipped. Jenkins runs the Java suite.`,
  `[jclaw pre-push] Testing ${release} before push...`,
  "[jclaw pre-push] Tests passed — proceeding with push.",
];

test("without a candidate, a push that changes only chrome-extension/ runs the frontend checks", async () => {
  await inReleaseRepo(json({ builds: [] }), async ({ commit, push, stubbed }) => {
    commit("feat: an extension change", { "chrome-extension/background.js": "b\n" });
    const release = commit("Release v1.0.1", BUMP);
    const pushed = await push();
    strictEqual(pushed.code, 0, pushed.lines.join("\n"));
    deepStrictEqual(pushed.lines, scopedRun(release, "run"));
    deepStrictEqual(stubbed(), ["jclaw.sh check --backend-only", "gradlew --quiet compileTestJava",
      "jclaw.sh test (JCLAW_TEST_FRONTEND=1)"]);
  }, { tracking: true });
});

test("without a candidate, a push outside every frontend input, though one path shares an input's prefix, skips the frontend checks", async () => {
  await inReleaseRepo(json({ builds: [] }), async ({ commit, push, stubbed }) => {
    commit("feat: a backend change", { "conf/routes": "GET / x\n", "chrome-extension-old/a.js": "a\n" });
    const release = commit("Release v1.0.1", BUMP);
    const pushed = await push();
    strictEqual(pushed.code, 0, pushed.lines.join("\n"));
    deepStrictEqual(pushed.lines, scopedRun(release, "skipped"));
    deepStrictEqual(stubbed(), ["jclaw.sh check --backend-only", "gradlew --quiet compileTestJava",
      "jclaw.sh test (JCLAW_TEST_FRONTEND=0)"]);
  }, { tracking: true });
});

test("a factory gate whose FRONTEND_INPUTS the hook cannot read, or that lists none, runs the frontend checks, and says so", async () => {
  for (const gate of ["export const FRONTEND_INPUTS = [\n", "export const OTHER = [\"frontend\"];\n", "export const FRONTEND_INPUTS = [];\n"]) {
    let builds = [];
    await inReleaseRepo((req, res) => json({ builds })(req, res), async ({ commit, push, stubbed }) => {
      commit("feat: a backend change", { "conf/routes": "GET / x\n", ".sandcastle/frontend-gate.ts": gate });
      const release = commit("Release v1.0.1", BUMP);
      builds = [testedAs(release)];
      const pushed = await push();
      strictEqual(pushed.code, 0, pushed.lines.join("\n"));
      deepStrictEqual(pushed.lines, [
        "[jclaw pre-push] .sandcastle/frontend-gate.ts gave no FRONTEND_INPUTS, so the frontend checks run whatever the push changed.",
        `[jclaw pre-push] Candidate build #1418 passed ${release} whole: skipping the backend and frontend tests.`,
        `[jclaw pre-push] /release-check recorded no pass of the fast checks on ${release} to reuse (no pass recorded).`,
        "[jclaw pre-push] Running the fast checks...",
        "[jclaw pre-push] Checks passed — proceeding with push.",
      ], gate);
      deepStrictEqual(stubbed(), ["jclaw.sh check"], gate);
    });
  }
});

test("with no green candidate for the commit, or Jenkins down, the push runs every test as before", async () => {
  let builds = [];
  await inReleaseRepo((req, res) => json({ builds })(req, res), async ({ commit, push, stubbed }) => {
    commit("feat: x", { "frontend/a.ts": "a\n" });
    const release = commit("Release v1.0.1", BUMP);
    builds = [testedAs(release, { result: "FAILURE" })];
    const pushed = await push();
    strictEqual(pushed.code, 0, pushed.lines.join("\n"));
    strictEqual(pushed.lines[0],
      `[jclaw pre-push] No green candidate vouches for ${release} (no green candidate build tested it): running the tests.`);
    deepStrictEqual(stubbed(), EVERY_TEST);
  });
  await inReleaseRepo((req, res) => { res.writeHead(503); res.end(); }, async ({ commit, push, stubbed }) => {
    commit("feat: x", { "frontend/a.ts": "a\n" });
    const release = commit("Release v1.0.1", BUMP);
    const pushed = await push();
    strictEqual(pushed.lines[0], `[jclaw pre-push] No green candidate vouches for ${release} (Jenkins answered 503): running the tests.`);
    deepStrictEqual(stubbed(), EVERY_TEST);
  });
});

test("a green candidate of the release commit's parent vouches for nothing, so the push runs every test", async () => {
  let builds = [];
  await inReleaseRepo((req, res) => json({ builds })(req, res), async ({ commit, push, stubbed, seen }) => {
    const feature = commit("feat: x", { "frontend/a.ts": "a\n" });
    const release = commit("Release v1.0.1", BUMP);
    builds = [testedAs(feature)];
    const pushed = await push();
    strictEqual(pushed.code, 0, pushed.lines.join("\n"));
    strictEqual(pushed.lines[0],
      `[jclaw pre-push] No green candidate vouches for ${release} (no green candidate build tested it): running the tests.`);
    deepStrictEqual(stubbed(), EVERY_TEST);
    strictEqual(seen.length, 1);
  });
});

test("over a green candidate, failed fast checks still refuse the push", async () => {
  let builds = [];
  await inReleaseRepo((req, res) => json({ builds })(req, res), async ({ commit, push, onOrigin }) => {
    const before = onOrigin();
    commit("feat: x", { "frontend/a.ts": "a\n" });
    const release = commit("Release v1.0.1", BUMP);
    builds = [testedAs(release)];
    const pushed = await push({ STUB_CHECK_RC: "1" });
    strictEqual(pushed.code, 1);
    strictEqual(pushed.lines.at(-1), "[jclaw pre-push] The fast checks failed: see the output above.");
    strictEqual(onOrigin(), before);
  });
});
