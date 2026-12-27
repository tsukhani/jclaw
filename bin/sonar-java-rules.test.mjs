// Tests for bin/sonar-java-rules.mjs: node --test bin/sonar-java-rules.test.mjs
// The CLI runs against a local HTTP stub of Sonar, so no test reaches the real one or reads ~/.claude.json.

import { spawn } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { deepStrictEqual, strictEqual, throws } from "node:assert/strict";
import { listedRules, sonarFrom } from "./sonar-java-rules.mjs";

const SCRIPT = fileURLToPath(new URL("sonar-java-rules.mjs", import.meta.url));
const TOKEN = "stub-token";
const rule = (n) => ({ key: `java:S${n}`, name: `Rule ${n}` });

async function compare(list, answer) {
  const asked = [];
  const server = createServer((req, res) => {
    const url = new URL(req.url, "http://stub");
    asked.push({ path: url.pathname, auth: req.headers.authorization, ...Object.fromEntries(url.searchParams) });
    const [status, body] = answer(url);
    res.writeHead(status, { "Content-Type": "application/json" }).end(JSON.stringify(body));
  });
  await new Promise((ready) => server.listen(0, "127.0.0.1", ready));
  const dir = mkdtempSync(join(tmpdir(), "sonar-java-rules-"));
  try {
    writeFileSync(join(dir, "claude.json"), JSON.stringify({ mcpServers: { sonarqube: { env: {
      SONARQUBE_URL: `http://127.0.0.1:${server.address().port}/`, SONARQUBE_TOKEN: TOKEN } } } }));
    writeFileSync(join(dir, "off.txt"), list);
    return await new Promise((settle) => {
      const child = spawn(process.execPath, [SCRIPT, join(dir, "off.txt")],
        { env: { ...process.env, JCLAW_CLAUDE_JSON: join(dir, "claude.json") } });
      let stdout = "";
      let stderr = "";
      child.stdout.on("data", (d) => { stdout += d; });
      child.stderr.on("data", (d) => { stderr += d; });
      child.on("close", (code) => {
        strictEqual(`${stdout}${stderr}`.includes(TOKEN), false, "the token is never printed");
        settle({ code, stdout, stderr, asked });
      });
    });
  } finally {
    await new Promise((closed) => server.close(closed));
    rmSync(dir, { recursive: true, force: true });
  }
}

const sonar = (off, removed = []) => (url) => {
  if (url.pathname === "/api/qualityprofiles/search") {
    return [200, { profiles: [{ name: "Sonar way", key: "built-in" }, { name: "JClaw Java", key: "ours" }] }];
  }
  const page = Number(url.searchParams.get("p"));
  const size = Number(url.searchParams.get("ps"));
  const rules = url.searchParams.get("statuses") === "REMOVED" ? removed : off;
  return [200, { total: rules.length, rules: rules.slice((page - 1) * size, page * size) }];
};

test("every rule that is off has a reason: exit 0, asking for JClaw's own profile", async () => {
  const { code, stdout, stderr, asked } = await compare("# why\nS1 S2 | a house style\n", sonar([rule(1), rule(2)]));
  deepStrictEqual({ code, stdout, stderr },
    { code: 0, stdout: "All 2 Java rules that are off have a reason, and the 0 Sonar removed.\n", stderr: "" });
  deepStrictEqual(asked[1], { path: "/api/rules/search", auth: `Bearer ${TOKEN}`, qprofile: "ours", activation: "false",
    repositories: "java", statuses: "READY,BETA", is_template: "false", f: "name", ps: "500", p: "1" });
  deepStrictEqual(asked[2], { path: "/api/rules/search", auth: `Bearer ${TOKEN}`,
    repositories: "java", statuses: "REMOVED", is_template: "false", f: "name", ps: "500", p: "1" });
});

test("a rule Sonar removed is named until the list says what covers it", async () => {
  const gone = [rule(7), rule(8)];
  const silent = await compare("S1 | a house style\nS7 | removed; the compiler covers it\n", sonar([rule(1)], gone));
  deepStrictEqual([silent.code, silent.stdout], [1, "removed by Sonar: S8 Rule 8\n"]);
  const answered = await compare("S1 | a house style\nS7 S8 | removed; the compiler covers it\n", sonar([rule(1)], gone));
  deepStrictEqual([answered.code, answered.stdout],
    [0, "All 1 Java rules that are off have a reason, and the 2 Sonar removed.\n"]);
});

test("a rule listed as off that Sonar has since removed is named, and so is one listed as removed that is back", async () => {
  const { code, stdout } = await compare("S1 | a house style\nS2 | removed; the compiler covers it\n", sonar([rule(2)], [rule(1)]));
  deepStrictEqual({ code, stdout },
    { code: 1, stdout: "undecided: S2 Rule 2\nremoved by Sonar: S1 Rule 1\n" });
});

test("a rule listed as removed that Sonar no longer knows, or has on, is a line to delete", async () => {
  const { code, stdout } = await compare("S2 | removed; the compiler covers it\n", sonar([]));
  deepStrictEqual({ code, stdout }, { code: 1, stdout: "listed, but on or gone: S2\n" });
});

test("a rule nobody decided on, and one the list calls off that is on, are each named: exit 1", async () => {
  const { code, stdout } = await compare("S1 | a house style\nS3 | a limit\n", sonar([rule(1), rule(2)]));
  deepStrictEqual({ code, stdout },
    { code: 1, stdout: "undecided: S2 Rule 2\nlisted, but on or gone: S3\n" });
});

test("a rule past the first page of 500 is still compared", async () => {
  const off = Array.from({ length: 501 }, (_, i) => rule(i + 1));
  const list = `${off.slice(0, 500).map((r) => r.key.replace("java:", "")).join(" ")} | a reason\n`;
  const { code, stdout } = await compare(list, sonar(off));
  deepStrictEqual({ code, stdout }, { code: 1, stdout: "undecided: S501 Rule 501\n" });
});

test("a Sonar that refuses, or has no such profile, is exit 2 and never reads as decided", async () => {
  const refused = await compare("S1 | a reason\n", () => [401, {}]);
  deepStrictEqual([refused.code, refused.stdout, refused.stderr],
    [2, "", "Sonar could not be asked: it answered 401 to /api/qualityprofiles/search\n"]);
  const missing = await compare("S1 | a reason\n", () => [200, { profiles: [{ name: "Sonar way", key: "built-in" }] }]);
  deepStrictEqual([missing.code, missing.stdout, missing.stderr], [2, "", "Sonar has no Java profile named JClaw Java\n"]);
});

test("a line with no reason and a rule listed twice are refused", () => {
  throws(() => listedRules("S1 S2\n"), /no reason on the line "S1 S2"/);
  throws(() => listedRules("S1 | \n"), /no reason/);
  throws(() => listedRules("S1 | a\nS2 S1 | b\n"), /S1 is listed twice/);
});

test("the tracked list reads whole", () => {
  strictEqual(listedRules(readFileSync(new URL("../.claude/audit/sonar-java-rules-off.txt", import.meta.url), "utf8")).get("S3437").includes("database"), true);
});

test("a config with no sonarqube address or token gives nothing to ask", () => {
  const config = (env) => ({ mcpServers: { sonarqube: { env } } });
  deepStrictEqual(sonarFrom(config({ SONARQUBE_URL: "https://sonar.example.test/", SONARQUBE_TOKEN: "t" })),
    { base: "https://sonar.example.test", token: "t" });
  strictEqual(sonarFrom(config({ SONARQUBE_URL: "https://sonar.example.test", SONARQUBE_TOKEN: "" })), null);
  strictEqual(sonarFrom(config({ SONARQUBE_TOKEN: "t" })), null);
  strictEqual(sonarFrom(undefined), null);
});
