// node --test bin/jira-release.test.mjs
// The CLI runs against a local HTTP stub of Jira and a scratch git repository, so no test reaches the real one.

import { deepStrictEqual, strictEqual } from "node:assert";
import { spawn, spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { jiraFrom, ticketKeys, unverifiedIn } from "./jira-release.mjs";

const SCRIPT = join(resolve(dirname(fileURLToPath(import.meta.url))), "jira-release.mjs");
const TOKEN = "stand-in-token-123";
const USAGE = "give tickets <from> <to>, record <vX.Y.Z> <YYYY-MM-DD> <description> [<key>…], done <vX.Y.Z> <key>…, "
  + "close <key> <reason>, drop <key> <reason>, move <key> <To Do|In Progress|Review>, audit [<from>], "
  + "unverified <from> [<to>], "
  + "or estimate <key>=<points>… on 1, 2, 3, 5, 8 or 13\n";

test("the keys are the JF tickets the subjects name, each once, in number order", () => {
  deepStrictEqual(ticketKeys([
    "fix(release): candidates build in a job of their own (JF-453)",
    "feat(release): a release candidate rehearses an upgrade (JF-450, JF-9)",
    "Release v1.0.21",
    "test(browser): a follow-up (JF-450)",
    "chore: JCLAW-12, JF-12a and XJF-3 are not JF keys",
    "",
  ]), ["JF-9", "JF-450", "JF-453"]);
  deepStrictEqual(ticketKeys([]), []);
});

test("Jira's address and token come from the jira-confluence MCP server's env, or nothing does", () => {
  const config = (env) => ({ mcpServers: { "jira-confluence": { command: "docker", env } } });
  deepStrictEqual(jiraFrom(config({ JIRA_URL: "https://jira.example.test/", JIRA_PERSONAL_TOKEN: TOKEN })),
    { base: "https://jira.example.test", token: TOKEN });
  strictEqual(jiraFrom(config({ JIRA_URL: "https://jira.example.test" })), null);
  strictEqual(jiraFrom(config({ JIRA_URL: "jira.example.test", JIRA_PERSONAL_TOKEN: TOKEN })), null);
  strictEqual(jiraFrom(config({ JIRA_URL: "https://jira.example.test", JIRA_PERSONAL_TOKEN: "" })), null);
  strictEqual(jiraFrom({ mcpServers: {} }), null);
  strictEqual(jiraFrom(undefined), null);
});

const withJira = async (handle, body) => {
  const seen = [];
  const server = createServer((req, res) => {
    let data = "";
    req.on("data", (d) => { data += d; });
    req.on("end", () => {
      seen.push({ method: req.method, url: req.url, auth: req.headers.authorization, body: data ? JSON.parse(data) : undefined });
      const [status, json] = handle(req.method, req.url);
      res.writeHead(status, { "Content-Type": "application/json" });
      res.end(json === undefined ? "" : JSON.stringify(json));
    });
  });
  await new Promise((ready) => server.listen(0, "127.0.0.1", ready));
  const dir = mkdtempSync(join(tmpdir(), "jira-release-"));
  try {
    const config = join(dir, "claude.json");
    writeFileSync(config, JSON.stringify({ mcpServers: { "jira-confluence": { env: {
      JIRA_URL: `http://127.0.0.1:${server.address().port}`, JIRA_PERSONAL_TOKEN: TOKEN } } } }));
    await body({ config, dir, seen });
  } finally {
    await new Promise((closed) => server.close(closed));
    rmSync(dir, { recursive: true, force: true });
  }
};

const cli = (args, config, cwd) => new Promise((settle) => {
  const child = spawn(process.execPath, [SCRIPT, ...args], { cwd, env: { ...process.env, JCLAW_CLAUDE_JSON: config } });
  let stdout = "";
  let stderr = "";
  child.stdout.on("data", (d) => { stdout += d; });
  child.stderr.on("data", (d) => { stderr += d; });
  child.on("close", (code) => {
    strictEqual(`${stdout}${stderr}`.includes(TOKEN), false, "the token is never printed");
    settle({ code, stdout, stderr });
  });
});

const RECORD = ["record", "v1.0.21", "2026-11-17", "Release v1.0.21: tag v1.0.21 on commit 0123456789a"];

test("record creates the release's version when Jira has none, then adds it to each ticket's Fix Versions", async () => {
  const jira = (method, url) => {
    if (method === "GET") return [200, [{ name: "v1.0" }, { name: "v1.0.20" }]];
    if (url === "/rest/api/2/version") return [201, { id: "1" }];
    return [204];
  };
  await withJira(jira, async ({ config, seen }) => {
    deepStrictEqual(await cli([...RECORD, "JF-453", "JF-462"], config), { code: 0, stderr: "",
      stdout: "Created version v1.0.21, released 2026-11-17.\nJF-453: Fix Version v1.0.21.\nJF-462: Fix Version v1.0.21.\n" });
    deepStrictEqual(seen, [
      { method: "GET", url: "/rest/api/2/project/JF/versions", auth: `Bearer ${TOKEN}`, body: undefined },
      { method: "POST", url: "/rest/api/2/version", auth: `Bearer ${TOKEN}`, body: { name: "v1.0.21", project: "JF",
        released: true, releaseDate: "2026-11-17", description: RECORD[3] } },
      { method: "PUT", url: "/rest/api/2/issue/JF-453", auth: `Bearer ${TOKEN}`,
        body: { update: { fixVersions: [{ add: { name: "v1.0.21" } }] } } },
      { method: "PUT", url: "/rest/api/2/issue/JF-462", auth: `Bearer ${TOKEN}`,
        body: { update: { fixVersions: [{ add: { name: "v1.0.21" } }] } } },
    ]);
  });
});

test("record leaves a version that exists as it is, and a release with no tickets still records its version", async () => {
  await withJira((method) => (method === "GET" ? [200, [{ name: "v1.0.21" }]] : [204]), async ({ config, seen }) => {
    deepStrictEqual(await cli([...RECORD, "JF-453"], config),
      { code: 0, stderr: "", stdout: "Version v1.0.21 exists.\nJF-453: Fix Version v1.0.21.\n" });
    strictEqual(seen.some((s) => s.method === "POST"), false);
  });
  await withJira((method) => (method === "GET" ? [200, []] : [201, {}]), async ({ config, seen }) => {
    deepStrictEqual(await cli(RECORD, config), { code: 0, stderr: "", stdout: "Created version v1.0.21, released 2026-11-17.\n" });
    strictEqual(seen.length, 2);
  });
});

test("record stops with exit 2 at the first refusal, after naming what it did", async () => {
  await withJira((method) => (method === "GET" ? [200, []] : [400, {}]), async ({ config, seen }) => {
    deepStrictEqual(await cli([...RECORD, "JF-453"], config), { code: 2, stdout: "", stderr: "Jira answered 400 to creating v1.0.21\n" });
    strictEqual(seen.some((s) => s.method === "PUT"), false);
  });
  await withJira((method, url) => (method === "GET" ? [200, [{ name: "v1.0.21" }]] : [url.endsWith("JF-462") ? 403 : 204]),
    async ({ config }) => {
      deepStrictEqual(await cli([...RECORD, "JF-453", "JF-462", "JF-463"], config), { code: 2, stdout: "",
        stderr: "Version v1.0.21 exists.\nJF-453: Fix Version v1.0.21.\nJira answered 403 to adding v1.0.21 to JF-462\n" });
    });
  await withJira(() => [503], async ({ config }) => {
    deepStrictEqual(await cli([...RECORD, "JF-453"], config), { code: 2, stdout: "", stderr: "Jira answered 503 for JF's versions\n" });
  });
});

const fixed = { fixVersions: [{ name: "v1.0.21" }] };
const fieldsOf = {
  "JF-450": { status: { name: "Done" }, ...fixed },
  "JF-453": { status: { name: "Review" }, ...fixed },
  "JF-457": { status: { name: "To Do" } },
  "JF-462": { status: { name: "Review" }, fixVersions: [{ name: "v1.0.20" }] },
};
const transitions = { transitions: [{ id: "21", to: { name: "In Progress" } }, { id: "31", to: { name: "Done" } }] };
const STATUS = "?fields=status,fixVersions";

test("done moves each ticket in Review that carries the release to Done, by the transition that leads there", async () => {
  const jira = (method, url) => {
    const key = url.match(/JF-\d+/)[0];
    if (method === "GET" && url.endsWith(STATUS)) return [200, { fields: fieldsOf[key] }];
    if (method === "GET") return [200, transitions];
    return [204];
  };
  await withJira(jira, async ({ config, seen }) => {
    deepStrictEqual(await cli(["done", "v1.0.21", "JF-450", "JF-453", "JF-457", "JF-462"], config), { code: 0, stderr: "",
      stdout: "JF-450: left as Done.\nJF-453: Review to Done.\nJF-457: left as To Do.\n"
        + "JF-462: left in Review, since it carries no Fix Version v1.0.21.\n" });
    deepStrictEqual(seen.filter((s) => s.method === "POST"),
      [{ method: "POST", url: "/rest/api/2/issue/JF-453/transitions", auth: `Bearer ${TOKEN}`, body: { transition: { id: "31" } } }]);
    strictEqual(seen.find((s) => s.url.startsWith("/rest/api/2/issue/JF-450")).url, `/rest/api/2/issue/JF-450${STATUS}`);
  });
});

test("done stops with exit 2 when Jira offers no way to Done, refuses the move, or cannot read the ticket", async () => {
  const review = [200, { fields: fieldsOf["JF-453"] }];
  await withJira((method, url) => (url.endsWith(STATUS) ? review : [200, { transitions: [transitions.transitions[0]] }]),
    async ({ config, seen }) => {
      deepStrictEqual(await cli(["done", "v1.0.21", "JF-453"], config), { code: 2, stdout: "",
        stderr: "Jira offers JF-453 no transition to Done (answered 200)\n" });
      strictEqual(seen.some((s) => s.method === "POST"), false);
    });
  await withJira((method, url) => (method === "POST" ? [400] : url.endsWith(STATUS) ? review : [200, transitions]),
    async ({ config }) => {
      deepStrictEqual(await cli(["done", "v1.0.21", "JF-453"], config), { code: 2, stdout: "",
        stderr: "Jira answered 400 to moving JF-453 to Done\n" });
    });
  await withJira(() => [404], async ({ config }) => {
    deepStrictEqual(await cli(["done", "v1.0.21", "JF-453"], config), { code: 2, stdout: "", stderr: "Jira answered 404 for JF-453\n" });
  });
});

test("a malformed argument or a config without the server answers 2 without asking Jira", async () => {
  await withJira(() => [200, []], async ({ config, dir, seen }) => {
    for (const args of [[], ["done"], ["done", "JF-1"], ["done", "v1.0.21"], ["done", "v1.0.21", "JF-1x"],
      ["done", "v1.0.21", "JCLAW-12"], ["record", "1.0.21", "2026-11-17", "d"],
      ["record", "v1.0.21", "17-11-2026", "d"], ["record", "v1.0.21", "2026-11-17", " "], ["record", "v1.0.21", "2026-11-17"],
      [...RECORD, "jf-1"], ["tickets", "v1.0.20"], ["undo", "JF-1"], ["close"], ["close", "JF-1"], ["close", "JF-1", " "],
      ["close", "JCLAW-12", "a duplicate"], ["close", "JF-1", "a", "duplicate"], ["drop"], ["drop", "JF-1"],
      ["drop", "JF-1", " "], ["drop", "JCLAW-12", "a duplicate"], ["drop", "JF-1", "a", "duplicate"], ["audit", "v1.0.20", "HEAD"],
      ["unverified"], ["unverified", "v1.0.20", "HEAD", "JF-1"]]) {
      deepStrictEqual(await cli(args, config), { code: 2, stdout: "", stderr: USAGE }, args.join(" "));
    }
    strictEqual(seen.length, 0);
    const empty = join(dir, "empty.json");
    writeFileSync(empty, "{}");
    deepStrictEqual(await cli(["done", "v1.0.21", "JF-1"], empty), { code: 2, stdout: "",
      stderr: `no jira-confluence MCP server with JIRA_URL and JIRA_PERSONAL_TOKEN in ${empty}\n` });
  });
});

// A scratch repository holding one commit that names no ticket, so every range and branch walk has a start.
const inRepo = async (body) => {
  const repo = mkdtempSync(join(tmpdir(), "jira-release-repo-"));
  const git = (...args) => spawnSync("git", args, { cwd: repo, encoding: "utf8",
    env: { ...process.env, GIT_AUTHOR_NAME: "t", GIT_AUTHOR_EMAIL: "t@example.test", GIT_COMMITTER_NAME: "t",
      GIT_COMMITTER_EMAIL: "t@example.test" } });
  const commit = (...messages) => git("commit", "-q", "--allow-empty", "--no-gpg-sign", ...messages.flatMap((m) => ["-m", m]));
  const tag = (name) => git("-c", "tag.gpgSign=false", "tag", name);
  // A commit on no branch, under the ref given, so a test can place one where a branch walk does or does not look.
  const refTo = (ref, subject) => {
    const sha = git("commit-tree", "--no-gpg-sign", "-p", "HEAD", "-m", subject, "HEAD^{tree}").stdout.trim();
    git("update-ref", ref, sha);
  };
  try {
    git("init", "-q");
    commit("chore: start");
    await body({ repo, git, commit, tag, refTo });
  } finally {
    rmSync(repo, { recursive: true, force: true });
  }
};

test("tickets lists the keys in the subjects of the range's commits, and a range git cannot read answers 2", async () => {
  await inRepo(async ({ repo, commit, tag }) => {
    commit("feat: the old release's work (JF-440)");
    tag("v1.0.20");
    commit("fix: a fix (JF-453)", "The body names JF-17, which is not shipped here.");
    commit("feat: a story (JF-462, JF-453)");
    commit("Release v1.0.21");
    deepStrictEqual(await cli(["tickets", "v1.0.20", "HEAD"], "/nonexistent", repo), { code: 0, stdout: "JF-453 JF-462\n", stderr: "" });
    const bad = await cli(["tickets", "v9.9.9", "HEAD"], "/nonexistent", repo);
    strictEqual(bad.code, 2);
    strictEqual(bad.stderr.startsWith("git log v9.9.9..HEAD failed: "), true, bad.stderr);
  });
});

test("a reader that falls behind still gets every key, past the 64 KB a pipe holds", async () => {
  await inRepo(async ({ repo, commit, tag }) => {
    tag("v1.0.20");
    const keys = Array.from({ length: 12_000 }, (_, i) => `JF-${i + 1}`);
    commit(`feat: many stories (${keys.join(", ")})`);
    // One byte once the script has written, then a pause: a script that calls process.exit is gone by then (JF-1653).
    const late = spawnSync("/bin/bash", ["-c", 'set -o pipefail; "$@" | { dd bs=1 count=1 2>/dev/null; sleep 0.5; cat; }', "bash",
      process.execPath, SCRIPT, "tickets", "v1.0.20", "HEAD"], { cwd: repo, encoding: "utf8", maxBuffer: 1 << 24 });
    deepStrictEqual({ code: late.status, stdout: late.stdout, stderr: late.stderr }, { code: 0, stdout: `${keys.join(" ")}\n`, stderr: "" });
  });
});

test("close and drop refuse with exit 1, asking Jira nothing, when a commit on a branch or a remote-tracking branch names it", async () => {
  await withJira(() => [200, {}], async ({ config, seen }) => {
    await inRepo(async ({ repo, git, commit, refTo }) => {
      commit("feat: a story (JF-389)");
      commit("fix: its follow-up (JF-389)");
      git("checkout", "-q", "-b", "side");
      commit("fix: on a branch (JF-410)");
      git("checkout", "-q", "-");
      refTo("refs/remotes/origin/feature", "chore: from origin (JF-420)");
      for (const [command, verb] of [["close", "closed"], ["drop", "dropped"]]) {
        for (const [key, subject] of [["JF-389", "fix: its follow-up (JF-389)"], ["JF-410", "fix: on a branch (JF-410)"],
          ["JF-420", "chore: from origin (JF-420)"]]) {
          deepStrictEqual(await cli([command, key, "Folded into JF-1."], config, repo), { code: 1, stderr: "",
            stdout: `${key}: not ${verb}, since "${subject}" names it: /deploy moves it to Done when a release ships it.\n` },
            `${command} ${key}`);
        }
      }
      strictEqual(seen.length, 0);
    });
  });
});

const toDo = [200, { fields: { status: { name: "To Do" } } }];
const CLOSE_READ = "?fields=status,issuetype";

test("close posts the reason and then moves a ticket no branch names to Done, and leaves one already Done", async () => {
  const jira = (method, url) => {
    if (method === "GET" && url.endsWith(CLOSE_READ)) {
      return url.includes("JF-432") ? [200, { fields: { status: { name: "Done" } } }] : toDo;
    }
    if (method === "GET") return [200, transitions];
    return url.endsWith("/comment") ? [201, { id: "1" }] : [204];
  };
  await withJira(jira, async ({ config, seen }) => {
    await inRepo(async ({ repo, commit, refTo }) => {
      commit("feat: a story (JF-389)");
      refTo("refs/stash", "WIP on main: a stash is no branch (JF-431)");
      deepStrictEqual(await cli(["close", "JF-431", "Folded into JF-410."], config, repo),
        { code: 0, stderr: "", stdout: "JF-431: To Do to Done, with the reason posted.\n" });
      deepStrictEqual(seen.filter((s) => s.method === "POST"), [
        { method: "POST", url: "/rest/api/2/issue/JF-431/comment", auth: `Bearer ${TOKEN}`,
          body: { body: "Closed without a release, since no commit names JF-431: Folded into JF-410." } },
        { method: "POST", url: "/rest/api/2/issue/JF-431/transitions", auth: `Bearer ${TOKEN}`, body: { transition: { id: "31" } } },
      ]);
      // A spike's points are delivered work, so close leaves its sprint, points and Fix Version alone.
      strictEqual(seen.some((s) => s.method === "PUT" || s.url.startsWith("/rest/agile/")), false);
      seen.length = 0;
      deepStrictEqual(await cli(["close", "JF-432", "A duplicate of JF-410."], config, repo),
        { code: 0, stderr: "", stdout: "JF-432: left as Done.\n" });
      deepStrictEqual(seen.map((s) => `${s.method} ${s.url}`), [`GET /rest/api/2/issue/JF-432${CLOSE_READ}`]);
    });
  });
});

test("close stops with exit 2 when Jira refuses the reason or the move, or git cannot read the branches", async () => {
  await withJira((method) => (method === "GET" ? toDo : [403]), async ({ config, seen }) => {
    await inRepo(async ({ repo }) => {
      deepStrictEqual(await cli(["close", "JF-431", "A duplicate."], config, repo),
        { code: 2, stdout: "", stderr: "Jira answered 403 to posting the reason on JF-431\n" });
      strictEqual(seen.some((s) => s.url.includes("/transitions")), false);
    });
  });
  const jira = (method, url) => {
    if (url.endsWith("/comment")) return [201, {}];
    if (method === "POST") return [400];
    return url.endsWith(CLOSE_READ) ? toDo : [200, transitions];
  };
  await withJira(jira, async ({ config }) => {
    await inRepo(async ({ repo }) => {
      deepStrictEqual(await cli(["close", "JF-431", "A duplicate."], config, repo),
        { code: 2, stdout: "", stderr: "Jira answered 400 to moving JF-431 to Done\n" });
    });
  });
  await withJira(() => [404], async ({ config }) => {
    await inRepo(async ({ repo }) => {
      deepStrictEqual(await cli(["close", "JF-431", "A duplicate."], config, repo),
        { code: 2, stdout: "", stderr: "Jira answered 404 for JF-431\n" });
    });
  });
  const notRepo = mkdtempSync(join(tmpdir(), "jira-release-plain-"));
  try {
    const out = await cli(["close", "JF-431", "A duplicate."], "/nonexistent", notRepo);
    strictEqual(out.code, 2);
    strictEqual(out.stderr.startsWith("git log --branches --remotes failed: "), true, out.stderr);
  } finally {
    rmSync(notRepo, { recursive: true, force: true });
  }
});

const REVIEW_SEARCH = `/rest/api/2/search?jql=${encodeURIComponent("project = JF AND status = Review ORDER BY key ASC")}`
  + "&fields=fixVersions&startAt=";
const auditJira = (fields, pages) => (method, url) => {
  if (url.startsWith("/rest/api/2/search")) return [200, pages[Number(url.match(/startAt=(\d+)/)[1])]];
  const key = url.match(/JF-\d+/)[0];
  return fields[key] ? [200, { fields: fields[key] }] : [404, { errorMessages: ["Issue Does Not Exist"] }];
};

const DROP_READ = "?fields=status,issuetype,fixVersions,customfield_10006,sprint";
const DROPPED = (key, reason) => `Closed without being built, since no commit names ${key}: no code was delivered, and Done `
  + `closes it out rather than recording a shipped change. ${reason}`;
// The agile read lists a ticket's sprint only while that sprint is open, and leaves the field out otherwise.
const ticket = (status, { type = "Story", points = null, versions = [], sprint } = {}) => [200, { fields: {
  status: { name: status }, issuetype: { name: type }, customfield_10006: points,
  fixVersions: versions.map((name) => ({ name })), ...(sprint ? { sprint: { id: 117, name: sprint, state: "future" } } : {}) } }];

/** A Jira that answers each drop call as it should, with the tickets given for the agile read and the epic read. */
const dropJira = (tickets, epics = {}) => (method, url) => {
  const key = url.match(/JF-\d+/)?.[0];
  if (method === "GET" && url.endsWith(DROP_READ)) return tickets[key] ?? [404];
  if (method === "GET" && url.startsWith("/rest/agile/1.0/epic/")) return [200, { done: epics[key] ?? false }];
  if (method === "GET") return [200, transitions];
  if (url.endsWith("/comment")) return [201, { id: "1" }];
  if (url.includes("/estimation")) return [200, { fieldId: "customfield_10006" }];
  if (url.startsWith("/rest/agile/1.0/epic/")) return [200, { done: true }];
  return [204];
};

const calls = (seen) => seen.map(({ method, url, body }) => (body === undefined ? `${method} ${url}` : [`${method} ${url}`, body]));

test("drop posts the reason, takes the ticket out of its sprint, moves it to Done and clears its points and Fix Version",
  async () => {
    const jira = dropJira({ "JF-7": ticket("To Do", { points: 13, versions: ["v1.3"], sprint: "v1.3" }) });
    await withJira(jira, async ({ config, seen }) => {
      await inRepo(async ({ repo }) => {
        deepStrictEqual(await cli(["drop", "JF-7", "Superseded by PF-228."], config, repo), { code: 0, stderr: "",
          stdout: "JF-7: To Do to Done, with the reason posted. Out of sprint v1.3, 13 points cleared, "
            + "Fix Version v1.3 cleared.\n" });
        deepStrictEqual(calls(seen), [
          `GET /rest/agile/1.0/issue/JF-7${DROP_READ}`,
          ["POST /rest/api/2/issue/JF-7/comment", { body: DROPPED("JF-7", "Superseded by PF-228.") }],
          ["POST /rest/agile/1.0/backlog/issue", { issues: ["JF-7"] }],
          "GET /rest/api/2/issue/JF-7/transitions",
          ["POST /rest/api/2/issue/JF-7/transitions", { transition: { id: "31" } }],
          ["PUT /rest/agile/1.0/issue/JF-7/estimation?boardId=31", { value: null }],
          ["PUT /rest/api/2/issue/JF-7", { fields: { fixVersions: [] } }],
        ]);
        strictEqual(seen.every((s) => s.auth === `Bearer ${TOKEN}`), true);
      });
    });
  });

test("drop marks an open epic done, and clears only what a ticket holds", async () => {
  const jira = dropJira({
    "JF-5": ticket("To Do", { type: "Epic", sprint: "v1.1" }),
    "JF-14": ticket("In Progress", { points: 1 }),
    "JF-15": ticket("To Do", { versions: ["v1.2", "v1.3"] }),
    "JF-16": ticket("To Do"),
  });
  await withJira(jira, async ({ config, seen }) => {
    await inRepo(async ({ repo }) => {
      deepStrictEqual(await cli(["drop", "JF-5", "Not built."], config, repo), { code: 0, stderr: "",
        stdout: "JF-5: To Do to Done, with the reason posted. Out of sprint v1.1, epic marked done.\n" });
      deepStrictEqual(calls(seen), [
        `GET /rest/agile/1.0/issue/JF-5${DROP_READ}`,
        "GET /rest/agile/1.0/epic/JF-5",
        ["POST /rest/api/2/issue/JF-5/comment", { body: DROPPED("JF-5", "Not built.") }],
        ["POST /rest/agile/1.0/backlog/issue", { issues: ["JF-5"] }],
        "GET /rest/api/2/issue/JF-5/transitions",
        ["POST /rest/api/2/issue/JF-5/transitions", { transition: { id: "31" } }],
        ["POST /rest/agile/1.0/epic/JF-5", { done: true }],
      ]);
      for (const [key, stdout, last] of [
        ["JF-14", "JF-14: In Progress to Done, with the reason posted. 1 point cleared.\n",
          ["PUT /rest/agile/1.0/issue/JF-14/estimation?boardId=31", { value: null }]],
        ["JF-15", "JF-15: To Do to Done, with the reason posted. Fix Versions v1.2, v1.3 cleared.\n",
          ["PUT /rest/api/2/issue/JF-15", { fields: { fixVersions: [] } }]],
        ["JF-16", "JF-16: To Do to Done, with the reason posted. Nothing to clear.\n",
          ["POST /rest/api/2/issue/JF-16/transitions", { transition: { id: "31" } }]],
      ]) {
        seen.length = 0;
        deepStrictEqual(await cli(["drop", key, "Not built."], config, repo), { code: 0, stderr: "", stdout }, key);
        deepStrictEqual(calls(seen).at(-1), last, key);
        strictEqual(seen.some((s) => s.url.startsWith("/rest/agile/1.0/epic/")), false, key);
      }
    });
  });
});

test("drop repairs a ticket already Done that still counts as delivered, and leaves one with nothing left alone", async () => {
  const jira = dropJira({
    "JF-8": ticket("Done", { points: 8, sprint: "v1.3" }),
    "JF-9": ticket("Done"),
    "JF-10": ticket("Done", { type: "Epic" }),
    "JF-11": ticket("Done", { type: "Epic" }),
  }, { "JF-10": true, "JF-11": false });
  await withJira(jira, async ({ config, seen }) => {
    await inRepo(async ({ repo }) => {
      deepStrictEqual(await cli(["drop", "JF-8", "Not built."], config, repo), { code: 0, stderr: "",
        stdout: "JF-8: already Done, with the reason posted. Out of sprint v1.3, 8 points cleared.\n" });
      deepStrictEqual(calls(seen), [
        `GET /rest/agile/1.0/issue/JF-8${DROP_READ}`,
        ["POST /rest/api/2/issue/JF-8/comment", { body: DROPPED("JF-8", "Not built.") }],
        ["POST /rest/agile/1.0/backlog/issue", { issues: ["JF-8"] }],
        ["PUT /rest/agile/1.0/issue/JF-8/estimation?boardId=31", { value: null }],
      ]);
      seen.length = 0;
      deepStrictEqual(await cli(["drop", "JF-11", "Not built."], config, repo), { code: 0, stderr: "",
        stdout: "JF-11: already Done, with the reason posted. Epic marked done.\n" });
      deepStrictEqual(calls(seen).at(-1), ["POST /rest/agile/1.0/epic/JF-11", { done: true }]);
      for (const [key, reads] of [["JF-9", [`GET /rest/agile/1.0/issue/JF-9${DROP_READ}`]],
        ["JF-10", [`GET /rest/agile/1.0/issue/JF-10${DROP_READ}`, "GET /rest/agile/1.0/epic/JF-10"]]]) {
        seen.length = 0;
        deepStrictEqual(await cli(["drop", key, "Not built."], config, repo),
          { code: 0, stderr: "", stdout: `${key}: left as Done, with nothing to clear.\n` }, key);
        deepStrictEqual(calls(seen), reads, key);
      }
    });
  });
});

test("drop stops with exit 2 at the first refusal, after the line for what it did", async () => {
  const full = { "JF-7": ticket("To Do", { points: 13, versions: ["v1.3"], sprint: "v1.3" }),
    "JF-5": ticket("To Do", { type: "Epic" }) };
  const refusing = (match, status) => {
    const base = dropJira(full);
    return (method, url) => (match(method, url) ? [status] : base(method, url));
  };
  for (const [key, match, status, stderr, writes] of [
    ["JF-404", () => false, 0, "Jira answered 404 for JF-404\n", 0],
    ["JF-5", (m, u) => m === "GET" && u.startsWith("/rest/agile/1.0/epic/"), 500, "Jira answered 500 for the epic JF-5\n", 0],
    ["JF-7", (_, u) => u.endsWith("/comment"), 403, "Jira answered 403 to posting the reason on JF-7\n", 1],
    ["JF-7", (_, u) => u.includes("/backlog/"), 400, "Jira answered 400 to taking JF-7 out of sprint v1.3\n", 2],
    ["JF-7", (m, u) => m === "POST" && u.endsWith("/transitions"), 400,
      "JF-7: out of sprint v1.3, with the reason posted.\nJira answered 400 to moving JF-7 to Done\n", 3],
    ["JF-5", (m, u) => m === "POST" && u.endsWith("/transitions"), 400, "Jira answered 400 to moving JF-5 to Done\n", 2],
    ["JF-7", (_, u) => u.includes("/estimation"), 400, "JF-7: To Do to Done, with the reason posted. Out of sprint v1.3.\n"
      + "Jira answered 400 to clearing the points of JF-7\n", 4],
    ["JF-7", (m, u) => m === "PUT" && u === "/rest/api/2/issue/JF-7", 400, "JF-7: To Do to Done, with the reason posted. "
      + "Out of sprint v1.3, 13 points cleared.\nJira answered 400 to clearing the Fix Version of JF-7\n", 5],
    ["JF-5", (m, u) => m === "POST" && u.startsWith("/rest/agile/1.0/epic/"), 400,
      "JF-5: To Do to Done, with the reason posted.\nJira answered 400 to marking the epic JF-5 done\n", 3],
  ]) {
    await withJira(refusing(match, status), async ({ config, seen }) => {
      await inRepo(async ({ repo }) => {
        deepStrictEqual(await cli(["drop", key, "Not built."], config, repo), { code: 2, stdout: "", stderr }, stderr);
        strictEqual(seen.filter((s) => s.method !== "GET").length, writes, stderr);
      });
    });
  }
});

/** A Jira that answers each close call as it should, with the tickets given for the issue read and the epic read. */
const closeJira = (tickets, epics = {}) => (method, url) => {
  const key = url.match(/JF-\d+/)?.[0];
  if (method === "GET" && url.includes("?fields=")) return tickets[key] ?? [404];
  if (method === "GET" && url.startsWith("/rest/agile/1.0/epic/")) return [200, { done: epics[key] ?? false }];
  if (method === "GET") return [200, transitions];
  if (url.endsWith("/comment")) return [201, { id: "1" }];
  if (url.startsWith("/rest/agile/1.0/epic/")) return [200, { done: true }];
  return [204];
};

test("close marks an epic's Epic Status done once the epic is Done, and leaves one already marked", async () => {
  const jira = closeJira({
    "JF-5": ticket("In Progress", { type: "Epic" }),
    "JF-6": ticket("To Do", { type: "Epic" }),
    "JF-10": ticket("Done", { type: "Epic" }),
    "JF-11": ticket("Done", { type: "Epic" }),
  }, { "JF-6": true, "JF-10": true });
  await withJira(jira, async ({ config, seen }) => {
    await inRepo(async ({ repo }) => {
      deepStrictEqual(await cli(["close", "JF-5", "Its stories shipped."], config, repo), { code: 0, stderr: "",
        stdout: "JF-5: In Progress to Done, with the reason posted. Epic marked done.\n" });
      deepStrictEqual(calls(seen), [
        `GET /rest/api/2/issue/JF-5${CLOSE_READ}`,
        "GET /rest/agile/1.0/epic/JF-5",
        ["POST /rest/api/2/issue/JF-5/comment", { body: "Closed without a release, since no commit names JF-5: Its stories shipped." }],
        "GET /rest/api/2/issue/JF-5/transitions",
        ["POST /rest/api/2/issue/JF-5/transitions", { transition: { id: "31" } }],
        ["POST /rest/agile/1.0/epic/JF-5", { done: true }],
      ]);
      seen.length = 0;
      deepStrictEqual(await cli(["close", "JF-11", "Its stories shipped."], config, repo), { code: 0, stderr: "",
        stdout: "JF-11: already Done. Epic marked done.\n" });
      deepStrictEqual(calls(seen), [`GET /rest/api/2/issue/JF-11${CLOSE_READ}`, "GET /rest/agile/1.0/epic/JF-11",
        ["POST /rest/agile/1.0/epic/JF-11", { done: true }]]);
      seen.length = 0;
      deepStrictEqual(await cli(["close", "JF-6", "Its stories shipped."], config, repo), { code: 0, stderr: "",
        stdout: "JF-6: To Do to Done, with the reason posted.\n" });
      deepStrictEqual(calls(seen).at(-1), ["POST /rest/api/2/issue/JF-6/transitions", { transition: { id: "31" } }]);
      seen.length = 0;
      deepStrictEqual(await cli(["close", "JF-10", "Its stories shipped."], config, repo),
        { code: 0, stderr: "", stdout: "JF-10: left as Done.\n" });
      deepStrictEqual(calls(seen), [`GET /rest/api/2/issue/JF-10${CLOSE_READ}`, "GET /rest/agile/1.0/epic/JF-10"]);
    });
  });
});

test("close stops with exit 2 when Jira cannot say whether an epic is marked done, or refuses to mark it", async () => {
  const base = closeJira({ "JF-5": ticket("To Do", { type: "Epic" }) });
  for (const [match, status, stderr, writes] of [
    [(m, u) => m === "GET" && u.startsWith("/rest/agile/1.0/epic/"), 500, "Jira answered 500 for the epic JF-5\n", 0],
    [(m, u) => m === "POST" && u.startsWith("/rest/agile/1.0/epic/"), 400,
      "JF-5: To Do to Done, with the reason posted.\nJira answered 400 to marking the epic JF-5 done\n", 3],
  ]) {
    await withJira((method, url) => (match(method, url) ? [status] : base(method, url)), async ({ config, seen }) => {
      await inRepo(async ({ repo }) => {
        deepStrictEqual(await cli(["close", "JF-5", "Its stories shipped."], config, repo), { code: 2, stdout: "", stderr }, stderr);
        strictEqual(seen.filter((s) => s.method !== "GET").length, writes, stderr);
      });
    });
  }
});

test("audit lists each ticket named since the last version tag that is not in Review, and each in Review none names", async () => {
  const fields = {
    "JF-440": { status: { name: "Done" }, fixVersions: [{ name: "v1.0.20", released: true }] },
    "JF-450": { status: { name: "Review" }, fixVersions: [] },
    "JF-451": { status: { name: "In Progress" }, fixVersions: [] },
    "JF-452": { status: { name: "To Do" }, fixVersions: [] },
    "JF-453": { status: { name: "Done" }, fixVersions: [] },
    "JF-454": { status: { name: "Done" }, fixVersions: [{ name: "v1.3", released: false }] },
  };
  const review = { 0: { startAt: 0, total: 3, issues: [
    { key: "JF-450", fields: { fixVersions: [] } },
    { key: "JF-460", fields: { fixVersions: [{ name: "v1.0.19", released: true }, { name: "v1.0.20", released: true }] } },
    { key: "JF-461", fields: { fixVersions: [{ name: "v1.3", released: false }] } },
  ] } };
  await withJira(auditJira(fields, review), async ({ config, seen }) => {
    await inRepo(async ({ repo, commit, tag }) => {
      commit("feat: the old release's work (JF-440)");
      tag("v1.0.20");
      for (const subject of ["feat: a (JF-450)", "fix: b (JF-451)", "feat: c (JF-452, JF-453)", "chore: d (JF-454)",
        "fix: a follow-up to a released ticket (JF-440)", "feat: e (JF-455)"]) commit(subject);
      deepStrictEqual(await cli(["audit"], config, repo), { code: 1, stderr: "", stdout: [
        "JF-451: In Progress, though a commit since v1.0.20 names it.",
        "JF-452: To Do, though a commit since v1.0.20 names it.",
        "JF-453: Done, though no release carries the commit since v1.0.20 that names it.",
        "JF-454: Done, though no release carries the commit since v1.0.20 that names it.",
        "JF-455: named by a commit since v1.0.20, but Jira has no such ticket.",
        "JF-460: in Review, though v1.0.19, v1.0.20 released it.",
        "JF-461: in Review, though no commit since v1.0.20 names it.",
      ].map((line) => `${line}\n`).join("") });
      strictEqual(seen.every((s) => s.method === "GET"), true, "audit changes nothing");
      deepStrictEqual(seen.filter((s) => s.url.startsWith("/rest/api/2/search")).map((s) => s.url), [`${REVIEW_SEARCH}0&maxResults=100`]);
    });
  });
});

test("audit answers 0 when every ticket is in step, reads every page of Review, and starts from the ref it is given", async () => {
  const fields = {
    "JF-450": { status: { name: "Review" }, fixVersions: [] },
    "JF-451": { status: { name: "In Progress" }, fixVersions: [] },
    "JF-456": { status: { name: "Review" }, fixVersions: [] },
  };
  const review = {
    0: { startAt: 0, total: 2, issues: [{ key: "JF-450", fields: { fixVersions: [] } }] },
    1: { startAt: 1, total: 2, issues: [{ key: "JF-456", fields: { fixVersions: [] } }] },
  };
  await withJira(auditJira(fields, review), async ({ config, seen }) => {
    await inRepo(async ({ repo, commit, tag }) => {
      commit("fix: b (JF-451)");
      tag("v1.0.20");
      commit("feat: a (JF-450)");
      commit("feat: f (JF-456)");
      deepStrictEqual(await cli(["audit"], config, repo), { code: 0, stderr: "",
        stdout: "Every ticket named since v1.0.20 is in Review, and every ticket in Review is named since then.\n" });
      deepStrictEqual(seen.filter((s) => s.url.startsWith("/rest/api/2/search")).map((s) => s.url),
        [`${REVIEW_SEARCH}0&maxResults=100`, `${REVIEW_SEARCH}1&maxResults=100`]);
      deepStrictEqual(await cli(["audit", "HEAD~3"], config, repo),
        { code: 1, stderr: "", stdout: "JF-451: In Progress, though a commit since HEAD~3 names it.\n" });
    });
  });
});

test("audit answers 2 when no version tag precedes HEAD, git cannot read the range, or Jira cannot be asked", async () => {
  await inRepo(async ({ repo }) => {
    const untagged = await cli(["audit"], "/nonexistent", repo);
    strictEqual(untagged.code, 2);
    strictEqual(untagged.stderr.startsWith("no version tag to start from: "), true, untagged.stderr);
    const bad = await cli(["audit", "v9.9.9"], "/nonexistent", repo);
    strictEqual(bad.code, 2);
    strictEqual(bad.stderr.startsWith("git log v9.9.9..HEAD failed: "), true, bad.stderr);
  });
  const review = { 0: { startAt: 0, total: 0, issues: [] } };
  await withJira((method, url) => (url.startsWith("/rest/api/2/search") ? [503] : [200, { fields: { status: { name: "Review" } } }]),
    async ({ config }) => {
      await inRepo(async ({ repo, commit, tag }) => {
        tag("v1.0.20");
        commit("feat: a (JF-450)");
        deepStrictEqual(await cli(["audit"], config, repo), { code: 2, stdout: "", stderr: "Jira answered 503 for the tickets in Review\n" });
      });
    });
  await withJira((method, url) => (url.startsWith("/rest/api/2/search") ? [200, review[0]] : [500]), async ({ config }) => {
    await inRepo(async ({ repo, commit, tag }) => {
      tag("v1.0.20");
      commit("feat: a (JF-450)");
      deepStrictEqual(await cli(["audit"], config, repo), { code: 2, stdout: "", stderr: "Jira answered 500 for JF-450\n" });
    });
  });
});

const ESTIMATE_READ = "?fields=issuetype,customfield_10006";

/** A Jira stub for estimate: each ticket's type and points, and a refusal for the estimation PUTs it names. */
const estimateJira = (tickets, refusals = {}) => (method, url) => {
  const key = url.match(/\/issue\/(JF-\d+)/)?.[1];
  const held = tickets[key];
  if (method === "GET") {
    return held ? [200, { fields: { issuetype: { name: held.type ?? "Story" }, customfield_10006: held.points ?? null } }] : [404];
  }
  return refusals[key] ?? [200, {}];
};

test("estimate writes each ticket's points through the board's estimation endpoint", async () => {
  await withJira(estimateJira({ "JF-1": {}, "JF-2": { type: "Bug" } }), async ({ config, seen }) => {
    deepStrictEqual(await cli(["estimate", "JF-1=1", "JF-2=13"], config), { code: 0, stderr: "",
      stdout: "JF-1: 1 point.\nJF-2: 13 points.\n" });
    deepStrictEqual(calls(seen), [
      `GET /rest/agile/1.0/issue/JF-1${ESTIMATE_READ}`,
      ["PUT /rest/agile/1.0/issue/JF-1/estimation?boardId=31", { value: 1 }],
      `GET /rest/agile/1.0/issue/JF-2${ESTIMATE_READ}`,
      ["PUT /rest/agile/1.0/issue/JF-2/estimation?boardId=31", { value: 13 }],
    ]);
    strictEqual(seen.every((s) => s.auth === `Bearer ${TOKEN}`), true);
  });
});

test("estimate leaves a ticket already estimated and an epic as they were, with exit 1, and estimates the rest", async () => {
  await withJira(estimateJira({ "JF-3": { points: 5 }, "JF-4": { type: "Epic" }, "JF-5": { type: "Task" } }),
    async ({ config, seen }) => {
      deepStrictEqual(await cli(["estimate", "JF-3=2", "JF-4=8", "JF-5=3"], config), { code: 1, stderr: "",
        stdout: "JF-3: left at 5 points, since it is already estimated.\n"
          + "JF-4: an epic, left without points, since its stories carry them.\nJF-5: 3 points.\n" });
      deepStrictEqual(seen.filter((s) => s.method === "PUT").map((s) => [s.url, s.body]),
        [["/rest/agile/1.0/issue/JF-5/estimation?boardId=31", { value: 3 }]]);
    });
});

test("estimate refuses a pair off the scale or malformed with exit 2, asking Jira nothing", async () => {
  await withJira(estimateJira({ "JF-1": {} }), async ({ config, seen }) => {
    for (const args of [[], ["JF-1=4"], ["JF-1=0"], ["JF-1=21"], ["JF-1=3.5"], ["JF-1"], ["JF-1=three"], ["JCLAW-1=3"],
      ["JF-1=3", "JF-2=20"]]) {
      deepStrictEqual(await cli(["estimate", ...args], config), { code: 2, stdout: "", stderr: USAGE }, args.join(" "));
    }
    deepStrictEqual(seen, []);
  });
});

test("estimate stops with exit 2 at Jira's first refusal, naming its answer, after the lines for what it did", async () => {
  const refusal = [400, { errorMessages: ["Field 'Story Points' is not editable due to its issue type"], errors: {} }];
  for (const [args, stderr, writes] of [
    [["JF-1=2", "JF-9=3", "JF-1=5"], "JF-1: 2 points.\n"
      + "Jira answered 400 to estimating JF-9: Field 'Story Points' is not editable due to its issue type\n", 2],
    [["JF-1=2", "JF-404=3"], "JF-1: 2 points.\nJira answered 404 for JF-404\n", 1],
    [["JF-8=2"], "Jira answered 500 to estimating JF-8\n", 1],
  ]) {
    const jira = estimateJira({ "JF-1": {}, "JF-8": {}, "JF-9": { type: "Bug" } }, { "JF-9": refusal, "JF-8": [500] });
    await withJira(jira, async ({ config, seen }) => {
      deepStrictEqual(await cli(["estimate", ...args], config), { code: 2, stdout: "", stderr }, stderr);
      strictEqual(seen.filter((s) => s.method === "PUT").length, writes, stderr);
      strictEqual(seen.some((s) => s.url.startsWith("/rest/agile/1.0/issue/JF-1/") && s.body?.value === 5), false, stderr);
    });
  }
});

const MOVE_READ = "?fields=status";
// JF's workflow: each transition is named for the status it reaches, and Done's is offered beside the others.
const JF_TRANSITIONS = { transitions: [{ id: "11", name: "To Do", to: { name: "To Do" } },
  { id: "21", name: "In Progress", to: { name: "In Progress" } }, { id: "31", name: "Done", to: { name: "Done" } },
  { id: "41", name: "Review", to: { name: "Review" } }] };

/** A Jira stub for move: each ticket's status, the JF transitions, and the answers the test overrides. */
const moveJira = (statuses, { offered = [200, JF_TRANSITIONS], posted = [204] } = {}) => (method, url) => {
  const key = url.match(/\/issue\/(JF-\d+)/)?.[1];
  if (method === "GET" && url.endsWith(MOVE_READ)) return statuses[key] ? [200, { fields: { status: { name: statuses[key] } } }] : [404];
  if (method === "GET") return offered;
  return posted;
};

test("move takes a ticket to In Progress or Review by the transition to that status, and prints one line", async () => {
  await withJira(moveJira({ "JF-20": "To Do", "JF-21": "In Progress" }), async ({ config, seen }) => {
    deepStrictEqual(await cli(["move", "JF-20", "In Progress"], config), { code: 0, stderr: "",
      stdout: "JF-20: To Do to In Progress.\n" });
    deepStrictEqual(calls(seen), [
      `GET /rest/api/2/issue/JF-20${MOVE_READ}`,
      "GET /rest/api/2/issue/JF-20/transitions",
      ["POST /rest/api/2/issue/JF-20/transitions", { transition: { id: "21" } }],
    ]);
    strictEqual(seen.every((s) => s.auth === `Bearer ${TOKEN}`), true);
    seen.length = 0;
    deepStrictEqual(await cli(["move", "JF-21", "Review"], config), { code: 0, stderr: "", stdout: "JF-21: In Progress to Review.\n" });
    deepStrictEqual(calls(seen), [
      `GET /rest/api/2/issue/JF-21${MOVE_READ}`,
      "GET /rest/api/2/issue/JF-21/transitions",
      ["POST /rest/api/2/issue/JF-21/transitions", { transition: { id: "41" } }],
    ]);
  });
});

test("move takes a status by JF's transition id, by name in any case, or unquoted, and To Do too", async () => {
  for (const [args, status, stdout, id] of [
    [["21"], "To Do", "JF-20: To Do to In Progress.\n", "21"],
    [["41"], "In Progress", "JF-20: In Progress to Review.\n", "41"],
    [["11"], "Review", "JF-20: Review to To Do.\n", "11"],
    [["To Do"], "In Progress", "JF-20: In Progress to To Do.\n", "11"],
    [["in progress"], "To Do", "JF-20: To Do to In Progress.\n", "21"],
    [["In", "Progress"], "To Do", "JF-20: To Do to In Progress.\n", "21"],
    [["REVIEW"], "In Progress", "JF-20: In Progress to Review.\n", "41"],
  ]) {
    await withJira(moveJira({ "JF-20": status }), async ({ config, seen }) => {
      deepStrictEqual(await cli(["move", "JF-20", ...args], config), { code: 0, stderr: "", stdout }, args.join(" "));
      deepStrictEqual(calls(seen).at(-1), ["POST /rest/api/2/issue/JF-20/transitions", { transition: { id } }], args.join(" "));
    });
  }
});

test("move leaves a ticket already in that status, reading only its status", async () => {
  await withJira(moveJira({ "JF-22": "In Progress", "JF-23": "Review" }), async ({ config, seen }) => {
    deepStrictEqual(await cli(["move", "JF-22", "In Progress"], config), { code: 0, stderr: "",
      stdout: "JF-22: already In Progress.\n" });
    deepStrictEqual(await cli(["move", "JF-23", "41"], config), { code: 0, stderr: "", stdout: "JF-23: already Review.\n" });
    deepStrictEqual(calls(seen), [`GET /rest/api/2/issue/JF-22${MOVE_READ}`, `GET /rest/api/2/issue/JF-23${MOVE_READ}`]);
  });
});

test("move refuses Done by name in any case or by id, naming done, close and drop, and an unknown status, asking Jira nothing",
  async () => {
    await withJira(moveJira({ "JF-24": "Review" }), async ({ config, seen }) => {
      for (const target of ["Done", "done", "DONE", "31", " Done "]) {
        deepStrictEqual(await cli(["move", "JF-24", target], config), { code: 2, stdout: "",
          stderr: "JF-24: not moved, since move never takes a ticket to Done. done <vX.Y.Z> <key> moves it there once a "
            + "release ships it, close <key> <reason> when its work was done with no commit to name it, and "
            + "drop <key> <reason> when it delivered nothing.\n" }, target);
      }
      for (const args of [["JF-24", "Blocked"], ["JF-24", "51"], ["JF-24", "In Review"], ["JF-24", "Review", "Done"],
        ["JF-24", "InProgress"], ["JF-24", " "], ["JF-24"], [], ["jf-24", "Review"], ["JCLAW-24", "Review"], ["JF-24x", "Done"]]) {
        deepStrictEqual(await cli(["move", ...args], config), { code: 2, stdout: "", stderr: USAGE }, args.join(" "));
      }
      deepStrictEqual(seen, []);
    });
  });

test("move answers 2 for a key Jira does not know, a status it cannot read, and a transition it withholds or refuses",
  async () => {
    for (const [key, options, stderr, posts] of [
      ["JF-404", {}, "Jira answered 404 for JF-404\n", 0],
      ["JF-25", { offered: [500] }, "Jira offers JF-25 no transition to Review (answered 500)\n", 0],
      ["JF-25", { offered: [200, { transitions: JF_TRANSITIONS.transitions.filter((t) => t.id !== "41") }] },
        "Jira offers JF-25 no transition to Review (answered 200)\n", 0],
      ["JF-25", { posted: [400, { errorMessages: [], errors: {} }] }, "Jira answered 400 to moving JF-25 to Review\n", 1],
      ["JF-25", { posted: [403] }, "Jira answered 403 to moving JF-25 to Review\n", 1],
    ]) {
      await withJira(moveJira({ "JF-25": "In Progress" }, options), async ({ config, seen }) => {
        deepStrictEqual(await cli(["move", key, "Review"], config), { code: 2, stdout: "", stderr }, stderr);
        strictEqual(seen.filter((s) => s.method === "POST").length, posts, stderr);
      });
    }
    await withJira(() => [503], async ({ config, seen }) => {
      deepStrictEqual(await cli(["move", "JF-25", "Review"], config), { code: 2, stdout: "", stderr: "Jira answered 503 for JF-25\n" });
      deepStrictEqual(calls(seen), [`GET /rest/api/2/issue/JF-25${MOVE_READ}`]);
    });
  });

const comment = (...lines) => lines.join("\n");
const CHECKED = "{{land}} ran {{check}} and {{check-arch}}.";
const nothing = { checks: [], settled: [], outside: [], answered: false };

test("the landing form reads as no check for None. and as one check per bullet, whatever precedes the heading", () => {
  deepStrictEqual(unverifiedIn(comment("h3. Landed on main: {{f5bbb7b88}}", "", "* *D1:* the step takes the newest jar.", "", CHECKED,
    "", "h3. Unverified", "", "None.")), { ...nothing, answered: true });
  deepStrictEqual(unverifiedIn(comment("h3. Landed on main: {{5e6c03ef9}}", "", "* *S2:* 19 descriptions rewritten.", "** nested",
    "", CHECKED, "", "h3. Unverified", "", "* A new session's skill listing. No new session was opened.")),
  { ...nothing, checks: [["A new session's skill listing. No new session was opened."]], answered: true });
});

test("the heading counts at any level, in bold, in any case and with a colon", () => {
  for (const heading of ["h3. Unverified", "h1. Unverified", "h4. Unverified", "h3. UNVERIFIED", "h3. unverified:", "H3. Unverified",
    "h3. *Unverified*", "h3. *Unverified:*", "*Unverified*", "*Unverified:*", "*unverified*:", " h3.  Unverified ", "h3. Unverified\r"]) {
    deepStrictEqual(unverifiedIn(comment(CHECKED, heading, "* A real upgrade.", "* NixOS.")),
      { ...nothing, checks: [["A real upgrade."], ["NixOS."]], answered: true }, heading);
    deepStrictEqual(unverifiedIn(comment(heading, "None.")), { ...nothing, answered: true }, heading);
  }
});

test("a comment that says so in any other way answers nothing, and the line that says it is kept", () => {
  for (const line of ["h3. Not verified", "h3. Left unverified", "h3. Still not verified", "h3. Unverified on Linux", "*Unverified:* the NFS run.",
    "* *Unverified:* the six live-browser classes.", "x86_64 Linux was not run.", "* The badge is not yet verified.", "It has not been tested.",
    "The upgrade is still open.", "The time is to be confirmed."]) {
    deepStrictEqual(unverifiedIn(comment("h3. Landed on main", line, "* NixOS.")), { ...nothing, outside: [line] }, line);
  }
  deepStrictEqual(unverifiedIn(comment("h3. Landed on main", "All 12 tests pass.")), nothing);
  deepStrictEqual(unverifiedIn(""), nothing);
});

test("a heading with nothing under it answers nothing, and None. beside a check does not hide it", () => {
  for (const body of ["h3. Unverified", "h3. Unverified\n\n", "h3. Unverified\n\nh3. Decisions\n* We kept the list."]) {
    deepStrictEqual(unverifiedIn(body), nothing, body);
  }
  for (const none of ["None.", "none", "* None.", "_None._", "*None.*", "Nothing.", "N/A"]) {
    deepStrictEqual(unverifiedIn(`h3. Unverified\n${none}`), { ...nothing, answered: true }, none);
  }
  deepStrictEqual(unverifiedIn(comment("h3. Unverified", "None on macOS.", "", "* NixOS.", "* None.")),
    { ...nothing, checks: [["None on macOS."], ["NixOS."]], answered: true });
});

test("a wrapped line and a nested bullet stay with their check, and text that is no bullet is a check too", () => {
  deepStrictEqual(unverifiedIn(comment("h3. Unverified", "* A kernel older than 5.8,", "Rocky Linux 8's own among them.", "** 4.18", "wrapped",
    "*** 4.18.0", "** 5.4", "* NixOS.", "- A dash.", "# A number.")).checks,
  [["A kernel older than 5.8, Rocky Linux 8's own among them.", "4.18 wrapped", "4.18.0", "5.4"], ["NixOS."], ["A dash."], ["A number."]]);
  deepStrictEqual(unverifiedIn(comment("h3. Unverified", "The NFS run", "waits for a host.", "", "*On Linux:*", "* As root.",
    "h4. On Windows", "* The folder check.")).checks,
  [["The NFS run waits for a host."], ["On Linux:", "As root."], ["On Windows", "The folder check."]]);
});

test("the section ends at a heading of its own rank or above, and a bold one at the next bold line", () => {
  for (const next of ["h3. Decisions", "h2. Decisions"]) {
    deepStrictEqual(unverifiedIn(comment("h3. Unverified", "* NixOS.", next, "* We kept the list.")).checks, [["NixOS."]], next);
  }
  deepStrictEqual(unverifiedIn(comment("*Unverified*", "* NixOS.", "", "*Decisions:*", "* We kept the list.")).checks, [["NixOS."]]);
});

test("the heading twice in one comment gives the checks of both, and Settled is a list of its own", () => {
  deepStrictEqual(unverifiedIn(comment("h3. Unverified", "* NixOS.", "h3. Decisions", "* We kept the list.", "h3. Unverified", "* A real upgrade.")),
    { ...nothing, checks: [["NixOS."], ["A real upgrade."]], answered: true });
  deepStrictEqual(unverifiedIn(comment("h3. Settled", "* NixOS: 12 tests passed, not run as root.")),
    { ...nothing, settled: [["NixOS: 12 tests passed, not run as root."]] });
});

test("a quoted block is no heading and no bullet, so a comment that shows the form does not answer", () => {
  for (const tag of ["{noformat}", "{code}", "{code:none}"]) {
    const close = tag.replace(":none", "");
    deepStrictEqual(unverifiedIn(comment("The form:", tag, "h3. Unverified", "", "None.", close)), { ...nothing, outside: ["h3. Unverified"] }, tag);
    deepStrictEqual(unverifiedIn(comment("h3. Unverified", "* Run this:", tag, "* a", "", "h3. b", close, "* NixOS.")).checks,
      [[`Run this: ${tag} * a h3. b ${close}`], ["NixOS."]], tag);
  }
  deepStrictEqual(unverifiedIn(comment("Ran {noformat}gradlew test --rerun{noformat}.", "h3. Unverified", "* NixOS.")).checks, [["NixOS."]]);
});

const UNVERIFIED_READ = "?fields=status,issuelinks,comment";
const relates = (key, status, summary) => ({ type: { name: "Relates" }, outwardIssue: { key, fields: { summary, status: { name: status } } } });
/** A Jira stub for unverified: each ticket's status, links and comment bodies, numbered from 101 in the order given. */
const landedJira = (tickets) => (method, url) => {
  const ticket = tickets[url.match(/JF-\d+/)[0]];
  if (!ticket) return [404];
  const { status = "Review", links = [], bodies = [], total = bodies.length } = ticket;
  return [200, { fields: { status: { name: status }, issuelinks: links,
    comment: { comments: bodies.map((body, i) => ({ id: String(101 + i), body })), total } } }];
};

test("unverified prints each check of the range's tickets with what else its comments and links say, and only reads", async () => {
  const jira = landedJira({
    "JF-20": { bodies: ["h3. Unverified\n* A real upgrade.\n** From v1.0.\n* NixOS.", "h3. Unverified\n* NixOS.\n* Windows.",
      "h3. Settled\n* A real upgrade: the run saved in docs/spikes/live-checks/."],
    links: [relates("JF-30", "To Do", "Run it on NixOS"), relates("JF-31", "Done", "An old one"),
      { type: { name: "Blocks" }, inwardIssue: { key: "JF-32", fields: { summary: "A blocker", status: { name: "Review" } } } }] },
    "JF-21": { bodies: [`Built.\n\nh3. Not verified\n* x86_64.`, "h3. Unverified\n\nNone."] },
    "JF-22": { bodies: ["h3. Unverified\n\nNone."] },
    "JF-23": { bodies: ["Landed. The live run was not done, and is unverified."] },
    "JF-24": { status: "Done", bodies: ["Landed."] },
    "JF-25": { status: "To Do" },
    "JF-26": { bodies: ["h3. Unverified\n\nNone."], total: 2 },
  });
  await withJira(jira, async ({ config, seen }) => {
    await inRepo(async ({ repo, commit, tag }) => {
      commit("feat: the old release's work (JF-19)");
      tag("v1.0.20");
      commit("feat: a story (JF-20, JF-21)", "The body names JF-17, which is not shipped here.");
      for (const n of [22, 23, 24, 25, 26]) commit(`fix: a fix (JF-${n})`);
      tag("v1.0.21");
      commit("fix: the next release's (JF-40)");
      deepStrictEqual(await cli(["unverified", "v1.0.20", "v1.0.21"], config, repo), { code: 0, stderr: "", stdout: comment(
        "Read 7 tickets of v1.0.20..v1.0.21.",
        "JF-20", "  * A real upgrade.", "    ** From v1.0.", "  * NixOS.", "  * Windows.",
        "  Comment 103 calls settled: A real upgrade: the run saved in docs/spikes/live-checks/.",
        "  Open linked ticket: JF-30 Run it on NixOS", "  Open linked ticket: JF-32 A blocker",
        "JF-21", "  Comment 101 says elsewhere: h3. Not verified",
        "Nothing left unverified: JF-22",
        "No Unverified heading, so read these yourself: JF-23, JF-24 (Done), JF-25 (To Do, no comments), "
          + "JF-26 (Jira gave 1 of its 2 comments)", "") });
      deepStrictEqual(calls(seen), [20, 21, 22, 23, 24, 25, 26].map((n) => `GET /rest/api/2/issue/JF-${n}${UNVERIFIED_READ}`));
      strictEqual(seen.every((s) => s.auth === `Bearer ${TOKEN}`), true);
    });
  });
});

test("unverified reads up to HEAD when given no end, and clips a long line around the words it was kept for", async () => {
  const long = `${"a".repeat(150)} not run ${"b".repeat(150)}`;
  await withJira(landedJira({ "JF-40": { bodies: [`${long}\nh3. Unverified\nNone.`] } }), async ({ config }) => {
    await inRepo(async ({ repo, commit, tag }) => {
      tag("v1.0.21");
      deepStrictEqual(await cli(["unverified", "v1.0.21"], config, repo), { code: 0, stderr: "", stdout: "Read 0 tickets of v1.0.21..HEAD.\n" });
      commit("fix: the next release's (JF-40)");
      deepStrictEqual(await cli(["unverified", "v1.0.21"], config, repo), { code: 0, stderr: "", stdout: comment(
        "Read 1 ticket of v1.0.21..HEAD.", "JF-40", `  Comment 101 says elsewhere: …${"a".repeat(99)} not run ${"b".repeat(92)}…`, "") });
    });
  });
});

test("unverified answers 2 and prints no list when Jira refuses a ticket or git cannot read the range", async () => {
  await withJira(landedJira({ "JF-20": { bodies: ["h3. Unverified\n* NixOS."] } }), async ({ config, seen }) => {
    await inRepo(async ({ repo, commit, tag }) => {
      tag("v1.0.20");
      commit("feat: a story (JF-20, JF-404)");
      deepStrictEqual(await cli(["unverified", "v1.0.20"], config, repo), { code: 2, stdout: "", stderr: "Jira answered 404 for JF-404\n" });
      seen.length = 0;
      const bad = await cli(["unverified", "v9.9.9", "HEAD"], config, repo);
      strictEqual(bad.code, 2);
      strictEqual(bad.stderr.startsWith("git log v9.9.9..HEAD failed: "), true, bad.stderr);
      strictEqual(seen.length, 0);
    });
  });
});
