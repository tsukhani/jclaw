import { HOME } from "./check-home.ts";
import assert from "node:assert/strict";
import { once } from "node:events";
import * as fs from "node:fs";
import * as net from "node:net";
import * as path from "node:path";
import { beforeEach, test } from "node:test";
import { rejectionFeedback } from "../tracker.ts";
import { commit, gitIn, newRepo } from "./check-repo.ts";
import { Github, Jira, ME, connect } from "./check-tickets.ts";
import type { Repository, Settings, TicketSettings, TicketSource } from "./contract.ts";
import { openTicketSources, readEach } from "./intake.ts";

const jira = new Jira({
  JF: { review: ["Story", "Bug"], board: "scrum" }, LF: { review: [], board: "scrum" }, KB: { review: ["Story", "Bug"], board: "kanban" },
  MIX: { review: ["Story"], board: "scrum" }, OPS: { review: ["Story", "Bug"], board: "scrum" },
});
const github = new Github();
await connect(jira, github);

const served: Repository[] = [];
const serve = (name: string, tickets: TicketSettings, baseBranch = "main"): Repository => {
  const own = (folder: string) => path.join(HOME, "repositories", name, folder);
  const repository: Repository = {
    name, checkout: newRepo(name), settings: { baseBranch, tickets } as Settings,
    folders: { clone: own("clone"), logs: own("logs"), state: own("state"), caches: own("caches"), board: own("board.json") },
  };
  served.push(repository);
  return repository;
};
const jclaw = serve("jclaw", { source: "jira", project: "JF" }, "develop");
const leaveflow = serve("leaveflow", { source: "jira", project: "LF" });
const kanban = serve("kanban", { source: "jira", project: "KB" });
const mixed = serve("mixed", { source: "jira", project: "MIX" });
const one = serve("one", { source: "github", repository: "example/one" });
const two = serve("two", { source: "github", repository: "example/two" });
const open = (repository: Repository) => openTicketSources(repository, served)[0];

beforeEach(() => {
  jira.tickets.clear();
  jira.writes.length = 0;
  jira.writesLeft = Infinity;
  github.repositories.clear();
  for (const name of ["example/one", "example/two"]) github.repositories.set(name, []);
});

const picked = async (repository: Repository) => (await open(repository).intake()).map((s) => s.key);
// The order main.ts works a story in, up to its offer for review.
const offer = async (source: TicketSource, key: string) => {
  assert.equal(await source.claim(key), true);
  await source.started(key);
  await source.reviewing(key);
  await source.comment(key, `${source.header}: ready for review\nbranch agent/${key}`);
};
const label = (name: string) => ({ name, by: ME });

test("stories of two Jira projects are both picked up, and each ends with its comment and status on its own ticket", async () => {
  jira.add("JF-1");
  jira.add("LF-1");
  const found = await readEach([open(jclaw), open(leaveflow)], (source) => source.intake());
  assert.deepEqual(found.map((r) => "found" in r && r.found.map((s) => s.key)), [["jclaw-JF-1"], ["leaveflow-LF-1"]]);
  await Promise.all([offer(open(jclaw), "jclaw-JF-1"), offer(open(leaveflow), "leaveflow-LF-1")]);
  const at = ({ status, labels, assignee, comments }: ReturnType<Jira["ticket"]>) => ({ status, labels, assignee, comments: comments.map((c) => c.body) });
  assert.deepEqual(at(jira.ticket("JF-1")), { status: "Review", labels: ["afk", "afk-review"], assignee: ME, comments: ["h3. AFK factory: ready for review\nbranch agent/jclaw-JF-1"] });
  assert.deepEqual(at(jira.ticket("LF-1")), { status: "In Progress", labels: ["afk", "afk-review"], assignee: ME, comments: ["h3. AFK factory: ready for review\nbranch agent/leaveflow-LF-1"] });
  const saved = (r: Repository) => fs.readdirSync(r.folders.state).map((f) => [f, JSON.parse(fs.readFileSync(path.join(r.folders.state, f), "utf8")).key]);
  assert.deepEqual([saved(jclaw), saved(leaveflow)], [[["jclaw-JF-1.json", "jclaw-JF-1"]], [["leaveflow-LF-1.json", "leaveflow-LF-1"]]]);
});

test("without a Review status, an offered story waits In Progress and is not taken, requeued or resumed", async () => {
  jira.add("LF-1", { status: "In Progress", labels: ["afk", "afk-review"], assignee: ME });
  const source = open(leaveflow);
  assert.deepEqual([await source.intake(), await source.orphaned(), await source.inReview()], [[], [], ["leaveflow-LF-1"]]);
  await source.blocked("leaveflow-LF-1");
  await source.removeLabel("leaveflow-LF-1", "afk-blocked");
  assert.equal(await source.unblocked!("leaveflow-LF-1"), false);
  jira.add("LF-2", { status: "In Progress", assignee: ME });
  assert.equal(await source.unblocked!("leaveflow-LF-2"), true, "one the factory gave up on before offering it is");
  jira.add("LF-3", { status: "In Progress", labels: ["afk", "afk-merged"], assignee: ME });
  assert.equal(await source.unblocked!("leaveflow-LF-3"), false, "nor is a merged one requeued");
});

test("a project whose bugs have no Review status is one without it, for its stories too", async () => {
  jira.add("MIX-1", { type: "Bug" });
  jira.add("MIX-2");
  const source = open(mixed);
  for (const n of [1, 2]) {
    await offer(source, `mixed-MIX-${n}`);
    assert.deepEqual([jira.ticket(`MIX-${n}`).status, jira.ticket(`MIX-${n}`).labels], ["In Progress", ["afk", "afk-review"]]);
  }
  assert.deepEqual(await source.inReview(), ["mixed-MIX-1", "mixed-MIX-2"]);
});

test("without a Review status, a stop at any write leaves a story in exactly one of the queue, the interrupted and the offered", async () => {
  const where = async () => {
    const source = open(leaveflow);
    return { queued: (await source.intake()).length, interrupted: (await source.orphaned()).length, offered: (await source.inReview()).length };
  };
  const seen: object[] = [];
  for (let writes = 0; writes <= 3; writes++) {
    jira.add("LF-1", { assignee: ME, labels: ["afk", "afk-review"] });
    jira.writesLeft = writes;
    const source = open(leaveflow);
    await source.started("leaveflow-LF-1").then(() => source.reviewing("leaveflow-LF-1")).catch(() => {});
    seen.push(await where());
  }
  assert.deepEqual(seen, [
    { queued: 1, interrupted: 0, offered: 0 }, { queued: 1, interrupted: 0, offered: 0 },
    { queued: 0, interrupted: 1, offered: 0 }, { queued: 0, interrupted: 0, offered: 1 },
  ]);
});

test("a story sent back to To Do is taken again, with the comment as its feedback, and is no longer in review", async () => {
  const comments = [{ author: { displayName: "Factory" }, body: "h3. AFK factory: ready for review" }, { author: { displayName: "Reviewer" }, body: "rename it" }];
  for (const [repository, ticket] of [[jclaw, "JF-1"], [leaveflow, "LF-1"]] as const) {
    jira.add(ticket, { labels: ["afk", "afk-review"], assignee: ME, comments });
    const source = open(repository);
    const [story] = await source.intake();
    assert.equal(rejectionFeedback(story, source.header), "Reviewer: rename it");
    assert.deepEqual(await source.inReview(), []);
    await source.started(story.key);
    assert.deepEqual([jira.ticket(ticket).status, jira.ticket(ticket).labels], ["In Progress", ["afk", "afk-running"]]);
  }
});

test("a merged story stays in Review where its project has one, and is Done where it has none", async () => {
  jira.add("JF-1", { status: "Review", labels: ["afk", "afk-review"] });
  jira.add("LF-1", { status: "In Progress", labels: ["afk", "afk-review"] });
  await open(jclaw).merged("jclaw-JF-1");
  await open(leaveflow).merged("leaveflow-LF-1");
  assert.deepEqual([jira.ticket("JF-1").status, jira.ticket("JF-1").labels], ["Review", ["afk", "afk-merged"]]);
  assert.deepEqual([jira.ticket("LF-1").status, jira.ticket("LF-1").labels], ["Done", ["afk", "afk-merged"]]);
  assert.deepEqual([await open(jclaw).inReview(), await open(leaveflow).inReview()], [[], []]);
});

test("without a Review status, a merge cut short at any write leaves the story in the merge queue or Done", async () => {
  const seen: object[] = [];
  for (let writes = 0; writes <= 2; writes++) {
    jira.add("LF-1", { status: "In Progress", labels: ["afk", "afk-merge", "afk-review"] });
    jira.writesLeft = writes;
    await open(leaveflow).merged("leaveflow-LF-1").catch(() => {});
    seen.push([jira.ticket("LF-1").status, await open(leaveflow).mergeQueue(), jira.ticket("LF-1").labels]);
  }
  assert.deepEqual(seen, [
    ["In Progress", ["leaveflow-LF-1"], ["afk", "afk-merge", "afk-review"]], ["Done", [], ["afk", "afk-merge", "afk-review"]],
    ["Done", [], ["afk", "afk-merge", "afk-merged"]],
  ]);
});

test("a story finished by hand is Done only if it landed, and one the operator has moved since stays where they put it", async () => {
  const after = async (repository: Repository, ticket: string, status: string, landed: boolean) => {
    jira.add(ticket, { status, labels: ["afk", "afk-review"] });
    await open(repository).settled(`${repository.name}-${ticket}`, landed);
    return [jira.ticket(ticket).status, jira.ticket(ticket).labels];
  };
  assert.deepEqual(await after(leaveflow, "LF-1", "In Progress", true), ["Done", ["afk", "afk-merged"]]);
  assert.deepEqual(await after(leaveflow, "LF-2", "Done", false), ["Done", ["afk"]]);
  assert.deepEqual(await after(leaveflow, "LF-3", "To Do", true), ["To Do", ["afk", "afk-merged"]]);
  assert.deepEqual(await after(leaveflow, "LF-4", "In Progress", false), ["In Progress", ["afk"]]);
  assert.deepEqual(await after(jclaw, "JF-1", "Review", true), ["Review", ["afk", "afk-merged"]]);
  assert.deepEqual(await after(jclaw, "JF-2", "In Progress", true), ["In Progress", ["afk", "afk-merged"]]);
});

test("the merge queue holds the offered stories labelled afk-merge, themselves or through their epic", async () => {
  for (const [repository, project, status] of [[jclaw, "JF", "Review"], [leaveflow, "LF", "In Progress"]] as const) {
    jira.add(`${project}-9`, { type: "Epic", labels: ["afk-merge"] });
    const offered = (n: number, labels: string[], epic?: string) => jira.add(`${project}-${n}`, { status, labels: ["afk", "afk-review", ...labels], epic });
    offered(1, []);
    offered(2, ["afk-merge"]);
    offered(3, [], `${project}-9`);
    offered(4, ["no-afk-merge"], `${project}-9`);
    offered(5, ["afk-merge", "afk-merged"]);
    jira.add(`${project}-6`, { labels: ["afk", "afk-merge"] });
    assert.deepEqual(await open(repository).mergeQueue(), [`${repository.name}-${project}-2`, `${repository.name}-${project}-3`]);
  }
  jira.add("LF-7", { status: "In Progress", labels: ["afk", "afk-running", "afk-merge"] });
  assert.deepEqual(await open(leaveflow).mergeQueue(), ["leaveflow-LF-2", "leaveflow-LF-3"], "one still being built is not");
});

test("a project with a scrum board gives the active sprint's stories, and one without gives every one", async () => {
  for (const project of ["LF", "KB"]) {
    jira.add(`${project}-1`, { sprint: "active" });
    jira.add(`${project}-2`, { sprint: "future" });
    jira.add(`${project}-3`, { sprint: undefined });
  }
  assert.deepEqual(await picked(leaveflow), ["leaveflow-LF-1"]);
  assert.deepEqual(await picked(kanban), ["kanban-KB-1", "kanban-KB-2", "kanban-KB-3"]);
  jira.ticket("LF-1").sprint = undefined;
  assert.deepEqual(await picked(leaveflow), [], "between sprints nothing starts");
});

test("a story is taken through its own afk label or its epic's, unless a label holds it or another person has it", async () => {
  jira.add("LF-9", { type: "Epic" });
  jira.add("LF-1", { labels: [] });
  jira.add("LF-2", { labels: [], epic: "LF-9" });
  for (const [i, held] of ["afk-blocked", "wont-do", "no-afk"].entries()) jira.add(`LF-${i + 3}`, { labels: ["afk", held] });
  jira.add("LF-6", { assignee: "somebody" });
  jira.add("LF-7", { assignee: ME });
  assert.deepEqual(await picked(leaveflow), ["leaveflow-LF-2", "leaveflow-LF-7"]);
});

test("two GitHub repositories with an issue 15 each give two stories, and what is written on one stays off the other", async () => {
  const [mine, theirs] = [github.add("example/one", 15), github.add("example/two", 15)];
  const [story] = await open(one).intake(), [other] = await open(two).intake();
  assert.deepEqual([[story.key, story.summary], [other.key, other.summary]], [["one-GH-15", "Issue 15 of example/one"], ["two-GH-15", "Issue 15 of example/two"]]);
  assert.deepEqual([fs.readdirSync(one.folders.state), fs.readdirSync(two.folders.state)], [["one-GH-15.json"], ["two-GH-15.json"]]);
  await offer(open(one), "one-GH-15");
  assert.deepEqual([mine.labels.map((l) => l.name), mine.comments], [["afk", "afk-review"], ["### AFK factory: ready for review\nbranch agent/one-GH-15"]]);
  assert.deepEqual([theirs.labels.map((l) => l.name), theirs.comments, theirs.assignees], [["afk"], [], []]);
  assert.deepEqual([await picked(one), await open(one).inReview(), await picked(two)], [[], ["one-GH-15"], ["two-GH-15"]]);
  assert.equal(open(one).mergeMessage("one-GH-15"), "Closes #15");
});

test("the GitHub rules hold in each repository: afk-merge and afk-blocked, and only the owner's labels count", async () => {
  github.add("example/one", 1, { labels: [label("afk"), label("afk-blocked")] });
  github.add("example/one", 2, { labels: [{ name: "afk", by: "stranger" }] });
  github.add("example/one", 3, { labels: [label("afk"), label("afk-review"), label("afk-merge")] });
  github.add("example/one", 4, { labels: [label("afk"), label("afk-review"), { name: "afk-merge", by: "stranger" }] });
  github.add("example/one", 5, { labels: [label("afk"), label("afk-running")], assignees: [ME] });
  const source = open(one);
  assert.deepEqual([await source.intake(), await source.mergeQueue(), await source.orphaned()], [[], ["one-GH-3"], ["one-GH-5"]]);
});

test("a ticket source that cannot be read stops only its own repository's intake", async (t) => {
  jira.add("LF-1");
  github.add("example/one", 15);
  const gone = { ...jclaw, name: "gone", settings: { ...jclaw.settings, tickets: { source: "jira" as const, project: "GONE" } } };
  const missing = { ...two, name: "missing", settings: { ...two.settings, tickets: { source: "github" as const, repository: "example/none" } } };
  const silent = { ...open(two), intake: () => new Promise<never>(() => {}) };
  const read = async (sources: TicketSource[]) => Object.fromEntries((await readEach(sources, (s) => s.intake(), 0.5)).map((r) => [r.source.repository, "found" in r ? r.found.map((s) => s.key) : r.unread]));
  assert.deepEqual(await read([open(gone), open(leaveflow), open(missing), open(one), silent]), {
    gone: "Jira GET /rest/api/2/project/GONE/statuses: 404 ", leaveflow: ["leaveflow-LF-1"], one: ["one-GH-15"],
    missing: "GitHub GET /repos/example/none/issues?state=open&labels=afk&per_page=100: 404 ", two: "no answer after 0.5 seconds",
  });

  const file = path.join(HOME, "jira.env"), credentials = fs.readFileSync(file, "utf8");
  t.after(() => fs.writeFileSync(file, credentials));
  const [jiraSource, githubSource] = [open(leaveflow), open(one)];
  const closed = net.createServer().listen(0, "127.0.0.1");
  await once(closed, "listening");
  const { port } = closed.address() as net.AddressInfo;
  closed.close();
  fs.writeFileSync(file, credentials.replace(/127\.0\.0\.1:\d+/, `127.0.0.1:${port}`));
  assert.deepEqual(await read([jiraSource, githubSource]), { leaveflow: `fetch failed: connect ECONNREFUSED 127.0.0.1:${port}`, one: ["one-GH-15"] });
  fs.rmSync(file);
  assert.deepEqual(await read([open(leaveflow), githubSource]), { leaveflow: `${file} holds no JIRA_URL`, one: ["one-GH-15"] });
  fs.writeFileSync(file, credentials);
  assert.deepEqual(await read([jiraSource]), { leaveflow: ["leaveflow-LF-1"] }, "and it is read again once it answers");
});

test("a label on a ticket of a project nobody serves does nothing, whatever epic the ticket is in", async () => {
  jira.add("OPS-9", { type: "Epic", labels: ["afk", "afk-merge"] });
  jira.add("OPS-1");
  jira.add("LF-9", { type: "Epic" });
  jira.add("OPS-2", { labels: [], epic: "LF-9" });
  jira.add("OPS-3", { status: "Review", labels: ["afk", "afk-merge"] });
  jira.add("OPS-4", { status: "In Progress", labels: ["afk", "afk-running"], assignee: ME });
  jira.add("LF-1", { labels: [], epic: "OPS-9" });
  const reads = (["intake", "inReview", "mergeQueue", "orphaned"] as const).flatMap((read) => served.map(async (r) => (await open(r)[read]()).length));
  assert.deepEqual(new Set(await Promise.all(reads)), new Set([0]));
  assert.deepEqual(jira.writes, []);
});

test("a source writes on no ticket but its own", () => {
  const source = open(leaveflow);
  for (const key of ["LF-1", "jclaw-JF-1", "jclaw-LF-1", "leaveflow-JF-1", "leaveflow-OPS-1", "leaveflow-GH-15"]) {
    assert.equal(source.owns(key), false, key);
    assert.throws(() => source.comment(key, "text"), { message: `${key} is not a story of leaveflow` });
    assert.throws(() => source.addLabel(key, "afk-blocked"), { message: `${key} is not a story of leaveflow` });
  }
  assert.equal(source.owns("leaveflow-LF-1"), true);
  assert.deepEqual(jira.writes, []);
});

test("a blocker is named by the repository that holds it, and clears once its work is on that one's base branch", async () => {
  jira.add("LF-1", { blockedBy: ["LF-2", "LF-3", "JF-1", "JF-2", "OPS-1"] });
  jira.add("LF-2", { status: "In Progress", labels: ["afk", "afk-review"] });
  jira.add("LF-3", { status: "Done" });
  jira.add("JF-1", { status: "Review" });
  jira.add("JF-2", { status: "Review" });
  jira.add("OPS-1", { status: "Review", labels: ["no-afk"], blockedBy: ["LF-2", "OPS-2", "LF-3"] });
  jira.add("OPS-2");
  commit(jclaw.checkout, "develop", { "a.txt": "a" });
  gitIn(jclaw.checkout, "commit", "--quiet", "--allow-empty", "-m", "feat: JF-1 the first half");
  gitIn(leaveflow.checkout, "commit", "--quiet", "--allow-empty", "-m", "docs: JF-2 is named here, which is not its repository, and OPS-1");
  const source = open(leaveflow);
  const [story] = await source.intake();
  const blockers = [
    { key: "leaveflow-LF-2", status: "In Progress", done: false }, { key: "leaveflow-LF-3", status: "Done", done: true },
    { key: "jclaw-JF-1", status: "Review", done: true }, { key: "jclaw-JF-2", status: "Review", done: false }, { key: "OPS-1", status: "Review", done: false },
  ];
  assert.deepEqual(story.blockedBy, blockers);
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(leaveflow.folders.state, "leaveflow-LF-1.json"), "utf8")).blockedBy, blockers);
  assert.deepEqual(await source.blocker!("OPS-1"), { key: "OPS-1", summary: "Summary of OPS-1", status: "Review", done: false, reason: "labelled no-afk", blockedBy: ["leaveflow-LF-2", "OPS-2"] });
  assert.deepEqual(await source.blocker!("jclaw-JF-1"), { key: "jclaw-JF-1", summary: "Summary of JF-1", status: "Review", done: true, reason: "Review", blockedBy: [] });
  assert.equal(open(one).blocker, undefined);
});

test("a story has landed once its branch, its merge or, with neither left, its key in a subject is on the base branch", async () => {
  const { checkout } = jclaw;
  const done = (n: number) => open(jclaw).done(`jclaw-JF-${n}`);
  for (const n of [21, 22, 23, 24, 25]) jira.add(`JF-${n}`, { status: "Review" });
  commit(checkout, "agent/jclaw-JF-21", { "b.txt": "b" });
  commit(checkout, "develop", { "c.txt": "c" });
  gitIn(checkout, "commit", "--quiet", "--allow-empty", "-m", "fix: JF-21 an earlier part, and jclaw-JF-22, and jclaw-JF-230");
  assert.deepEqual([await done(21), await done(22), await done(23)], [false, true, false]);
  gitIn(checkout, "commit", "--quiet", "--allow-empty", "-m", "Merge branch 'agent/jclaw-JF-21'");
  assert.equal(await done(21), true, "merged by the factory, which signs the commits again, so the branch itself is not on it");
  commit(checkout, "agent/jclaw-JF-23", { "d.txt": "d" });
  assert.equal(await done(23), false);
  gitIn(checkout, "switch", "--quiet", "develop");
  gitIn(checkout, "merge", "--quiet", "agent/jclaw-JF-23", "-m", "a merge by hand");
  assert.equal(await done(23), true);
  gitIn(checkout, "switch", "--quiet", "main");
  gitIn(checkout, "commit", "--quiet", "--allow-empty", "-m", "fix: JF-24 on a branch that is not the base");
  assert.equal(await done(24), false);
  jira.ticket("JF-25").status = "Done";
  assert.equal(await done(25), true);
});

test("a defect found outside a story is filed once in its own project, and a GitHub repository files none", async () => {
  jira.add("LF-9", { type: "Epic" });
  jira.add("LF-1", { epic: "LF-9" });
  const source = open(leaveflow);
  const [story] = await source.intake();
  const filed = await source.findings!.fileFinding(story, { location: "src/a.ts:1", defect: "it leaks" });
  assert.match(filed, /^LF-\d+$/);
  assert.deepEqual(jira.writes, [`${filed} filed: Pre-existing defect at src/a.ts:1: it leaks`, `${filed} linked to LF-1`]);
  assert.deepEqual([jira.ticket(filed).epic, jira.ticket(filed).labels], ["LF-9", ["factory-found"]]);
  jira.ticket(filed).status = "Done";
  assert.deepEqual(await source.findings!.filedFindings(), new Map([["src/a.ts:1", filed]]));
  assert.deepEqual(await open(jclaw).findings!.filedFindings(), new Map());
  assert.equal(open(one).findings, undefined);
});

test("a repository with a Jira project and a GitHub repository has a source for each, and the defects of either go to Jira alone", async () => {
  jira.add("LF-1");
  github.add("example/one", 15);
  const both = { ...leaveflow, settings: { ...leaveflow.settings, tickets: [leaveflow.settings.tickets, one.settings.tickets].flat() } };
  const sources = openTicketSources(both, [both]);
  assert.deepEqual(sources.map((s) => [s.name, s.others, ["leaveflow-LF-1", "leaveflow-GH-15", "one-GH-15"].filter(s.owns)]), [
    ["Jira", false, ["leaveflow-LF-1"]],
    ["GitHub", true, ["leaveflow-GH-15"]],
  ]);
  const [[story], [issue]] = await Promise.all(sources.map((s) => s.intake()));
  assert.deepEqual([story.key, issue.key], ["leaveflow-LF-1", "leaveflow-GH-15"]);
  const filed = await sources[1].findings!.fileFinding(issue, { location: "src/a.ts:1", defect: "it leaks" });
  assert.deepEqual(jira.writes, [`${filed} filed: Pre-existing defect at src/a.ts:1: it leaks`]);
  assert.deepEqual(github.repositories.get("example/one")!.length, 1);
  assert.throws(() => sources[1].comment("leaveflow-LF-1", "x"), /^Error: leaveflow-LF-1 is not a story of leaveflow$/);
});
