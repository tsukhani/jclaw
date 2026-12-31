// The loop and a story's path with everything real but the containers, the agent and the tickets' servers: a box here is
// a worktree and a shell on this machine, and its agent a function that says and commits what a test asks of it.
import { HOME } from "./check-home.ts";
import assert from "node:assert/strict";
import { execFile, execFileSync, spawn } from "node:child_process";
import * as fs from "node:fs";
import * as path from "node:path";
import { test } from "node:test";
import { FOUND_LABEL } from "../brief.ts";
import { ENV_FILE } from "../paths.ts";
import { commit, gitIn, newRepo } from "./check-repo.ts";
import { Github, Jira, ME, connect, type Ticket } from "./check-tickets.ts";
import type { Image, NotReady, ReviewPoint, Settings, TicketSettings } from "./contract.ts";
import { Factory, optionsFrom, type Options, type Parts } from "./loop.ts";
import { REPOSITORIES_FILE } from "./repos.ts";
import { UNLISTED, type StoryReport } from "./review.ts";
import type { Box } from "./story.ts";

const key = path.join(HOME, "signing-key");
execFileSync("ssh-keygen", ["-q", "-t", "ed25519", "-N", "", "-C", "check", "-f", key]);
process.env.GIT_CONFIG_GLOBAL = path.join(HOME, "gitconfig");
fs.writeFileSync(`${key}.signers`, `operator@example.com ${fs.readFileSync(`${key}.pub`, "utf8")}`);
fs.writeFileSync(process.env.GIT_CONFIG_GLOBAL, `[user]\n\tname = Operator\n\temail = operator@example.com\n\tsigningKey = ${key}\n[gpg]\n\tformat = ssh\n[gpg "ssh"]\n\tallowedSignersFile = ${key}.signers\n`);
fs.writeFileSync(ENV_FILE, "ANTHROPIC_API_KEY=made-up\n");

// A claim waits two seconds for a rival, and no test here has one.
const later = globalThis.setTimeout;
// Nor does a test wait for a factory's next poll, which would keep this process up.
const POLL_SECONDS = 3600;
globalThis.setTimeout = ((run: () => void, ms?: number, ...rest: []) => {
  const timer = later(run, ms === 2000 ? 1 : ms, ...rest);
  return ms === POLL_SECONDS * 1000 ? timer.unref() : timer;
}) as typeof setTimeout;
const lines: string[] = [];
console.log = (...said: unknown[]) => void lines.push(said.join(" "));

const projects = Object.fromEntries(["AA", "BB", "CC", "DD", "EE", "FF", "GG", "HH", "II", "KK", "LL", "MM", "NN", "OO", "PP", "QQ", "RR", "SS", "TT", "VV", "WW", "XX", "YY", "ZZ", "AB", "AC", "JF"].map((p) => [p, { review: ["Story", "Bug"] as ("Story" | "Bug")[], board: "scrum" as const }]));
const jira = new Jira(projects);
const github = new Github();
await connect(jira, github);

// One test, which fails when there is a file called broken.
const TESTS = `failure=
[ -e broken ] && failure="<failure message='broken is there'/>"
echo "<testsuites><testsuite name='all'><testcase classname='all' name='works'>$failure</testcase></testsuite></testsuites>" > junit.xml
[ -z "$failure" ]
`;
type Listed = { name: string; checkout: string; baseBranch?: string; afterMerge?: string };
const repository = (name: string, tickets: TicketSettings, over: Partial<Settings> = {}, listed: Partial<Listed> = {}): Listed => {
  const checkout = newRepo(name);
  const settings: Settings = {
    baseBranch: "main", container: ".devcontainer/devcontainer.json", setup: "true", check: "true", tests: [{ name: "tests", run: "sh tests.sh", reports: "junit.xml" }],
    sensitivePaths: [], hosts: [], limits: { memoryGb: 4, cpus: 2, commandMinutes: 1 }, tickets, ...over,
  };
  commit(checkout, "main", { ".software-factory.json": JSON.stringify(settings), "tests.sh": TESTS, ".gitignore": "junit.xml\n", "notes.txt": "one\n" });
  return { name, checkout, ...listed };
};
const jiraIn = (project: string): TicketSettings => ({ source: "jira", project });
const list = (...repositories: Listed[]) => fs.writeFileSync(REPOSITORIES_FILE, JSON.stringify({ repositories }));

// What the agent is asked in one run, or in one message that goes on with it.
type Turn = { phase: string; story: string; folder: string; asked: string; values: Record<string, string>; commit: (files: Record<string, string | null>) => string };
type Agent = (turn: Turn) => string | Promise<string>;
const points = (...left: ReviewPoint[]) => `<points>${JSON.stringify(left)}</points>`;
const ruling = (rulings: object[] = [], own: ReviewPoint[] = []) => `<review>${JSON.stringify({ points: rulings, own })}</review>`;
const brief = { summary: "It does it.", acceptanceCriteria: [{ criterion: "It is done", met: true, evidence: "all > works" }], decisions: [], risks: [], preExisting: [], testsRun: [] };
const POINT: ReviewPoint = { point: "A name is unclear", where: "notes.txt:1", outcome: "dismissed", rating: "low", reason: "The code names it so everywhere", from: "code" };
const stands = (id: string, p = POINT) => ({ id, ruling: "stands", outcome: p.outcome, rating: p.rating, reason: p.reason, from: p.from });
// A story that goes well: each change is a file named after its story.
const well: Agent = ({ phase, story, asked, values, commit }) => {
  if (phase === "plan") {
    const keys = [...values.STORIES.matchAll(/^## (\S+): /gm)].map((m) => m[1]);
    return `<plan>${JSON.stringify(Object.fromEntries(keys.map((k) => [k, { files: [`${k}.txt`], bmad: false, why: "The ticket says it all." }])))}</plan>`;
  }
  if (phase === "implement") commit({ [`${story}.txt`]: "done\n" });
  if (phase === "rework") commit({ [`${story}.txt`]: "done again\n" });
  if (phase === "implement" || phase === "rework") return points();
  if (phase === "review") return ruling([...values.POINTS?.matchAll(/"id":"(P\d+)"/g) ?? []].map((m) => stands(m[1])));
  return phase === "brief" ? `<brief>${JSON.stringify(brief)}</brief>` : asked;
};
const but = (over: Record<string, Agent>): Agent => (turn) => (over[turn.phase] ?? well)(turn);

const boxes: string[] = [];
const seen: Turn[] = [];
// Sandcastle's own ways with a branch's folder: it takes one that is there as it is, and keeps one that has changes.
const openBox = (agent: Agent): Parts["openBox"] => async (repository, _image, _network, branch) => {
  const { clone } = repository.folders;
  const folder = path.join(clone, ".sandcastle/worktrees", branch.replaceAll("/", "-"));
  if (!fs.existsSync(folder)) gitIn(clone, "worktree", "add", "--quiet", folder, branch);
  boxes.push(`${branch} opened`);
  const temporary = fs.mkdtempSync(path.join(HOME, "box-"));
  const turn = async (name: string, asked: string, values: Record<string, string>) => {
    const [phase, story] = name.split(" ");
    const ref = `refs/heads/${branch}`;
    const before = gitIn(clone, "rev-parse", ref).trim();
    const said: Turn = {
      phase, story, folder, asked, values,
      commit: (files) => {
        for (const [file, text] of Object.entries(files)) {
          fs.mkdirSync(path.dirname(path.join(folder, file)), { recursive: true });
          if (text === null) fs.rmSync(path.join(folder, file));
          else fs.writeFileSync(path.join(folder, file), text);
        }
        gitIn(folder, "add", "--all");
        gitIn(folder, "commit", "--quiet", "-m", `${phase} of ${story}`);
        return gitIn(folder, "rev-parse", "HEAD").trim();
      },
    };
    seen.push(said);
    const stdout = await agent(said);
    const commits = gitIn(clone, "rev-list", `${before}..${ref}`).split("\n").filter(Boolean).map((sha) => ({ sha }));
    return { stdout, commits, resume: (message: string, options: { logging: { path: string } }) => turn(`${path.basename(options.logging.path, ".log").replace(`${story}-`, "")} ${story}`, message, {}) };
  };
  return {
    exec: (command: string) => new Promise((resolve) => {
      execFile("/bin/sh", ["-c", command.replaceAll("/tmp/", `${temporary}/`)], { cwd: folder }, (error, stdout, stderr) => resolve({ stdout, stderr, exitCode: error ? Number(error.code) : 0 }));
    }),
    run: ({ name, prompt, promptFile, promptArgs }: { name: string; prompt?: string; promptFile?: string; promptArgs?: Record<string, string> }) => turn(name, prompt ?? fs.readFileSync(promptFile!, "utf8"), promptArgs ?? {}),
    [Symbol.asyncDispose]: async () => {
      boxes.push(`${branch} closed`);
      if (gitIn(folder, "status", "--porcelain") === "") gitIn(clone, "worktree", "remove", "--force", folder);
    },
  } as unknown as Box;
};

const image: Image = { name: "stand-in", user: { uid: 1000, gid: 1000, home: "/home/agent" }, env: {} };
const factory = (agent: Agent = well, parts: Partial<Parts> = {}, options: Partial<Options> = {}) =>
  new Factory({ limit: 2, pollSeconds: POLL_SECONDS, ...options }, { ensureNetwork: async ({ name }) => ({ name, env: {} }), ensureImage: async () => image, openBox: openBox(agent), ...parts });
const once = async (one: Factory) => {
  one.poll();
  await one.settled();
};
const fileOf = (name: string, file: string) => path.join(HOME, "repositories", name, file);
const report = (story: string): StoryReport => JSON.parse(fs.readFileSync(fileOf(story.split("-")[0], `logs/${story}-report.json`), "utf8"));
const boardOf = (name: string) => JSON.parse(fs.readFileSync(fileOf(name, "board.json"), "utf8"));
const stateOf = (story: string) => boardOf(story.split("-")[0]).stories.find((s: { key: string }) => s.key === story)?.state;
const lastComment = (ticket: Ticket) => ticket.comments.at(-1)!.body;
const phases = (story: string) => seen.filter((t) => t.story === story).map((t) => t.phase);
// The factory stops as when it is killed: what it was doing never ends, and the next one finds what is there.
const killed = () => new Promise<never>(() => {});
const until = async (what: () => boolean) => {
  for (let i = 0; i < 2000 && !what(); i++) await new Promise((resolve) => later(resolve, 5));
  assert.ok(what(), "it did not happen");
};

test("a story goes from To Do to a branch that waits for review, and its ticket, report and board say so", async () => {
  const aa = repository("aa", jiraIn("AA"));
  list(aa);
  const ticket = jira.add("AA-1");
  const found = { location: "notes.txt:1", defect: "It is old" };
  await once(factory(but({
    implement: ({ commit }) => {
      commit({ ".devcontainer/setup.sh": "true\n", "aa.txt": "done\n" });
      return points(POINT);
    },
    brief: () => `<brief>${JSON.stringify({ ...brief, preExisting: [found] })}</brief>`,
  })));
  const clone = fileOf("aa", "clone");
  const head = gitIn(clone, "rev-parse", "agent/aa-AA-1").trim();
  assert.equal(gitIn(aa.checkout, "rev-parse", "agent/aa-AA-1").trim(), head);
  assert.deepEqual([ticket.status, ticket.labels, stateOf("aa-AA-1")], ["Review", ["afk", "afk-review"], "review"]);
  assert.equal(lastComment(ticket).replace(/ \d+s/g, " 0s"), `h3. AFK factory: ready for review
Local branch {{agent/aa-AA-1}} in the checkout of this comment's author, not pushed. It waits there until you land it. The rebase makes its commits yours:
* {{git rebase --force-rebase main agent/aa-AA-1}}
* {{git switch main}}
* {{git merge --no-ff -m "Merge branch 'agent/aa-AA-1'" agent/aa-AA-1}}
Or label it {{afk-merge}}, and the factory merges it. Model: claude-opus-5-5.
Built plain because: The ticket says it all.

h4. (!) Read these before you merge
* {{.devcontainer/setup.sh}}
They run on your machine once merged, or instruct later agents: read them line by line. The factory does not merge this branch.

It does it.

h4. Acceptance criteria
* (/) It is done: all > works

h4. Review points left unfixed
* Dismissed, low harm: A name is unclear (notes.txt:1). The code: The code names it so everywhere

h4. Pre-existing, left unchanged
* {{notes.txt:1}}: It is old (filed as AA-${100 + jira.tickets.size - 1})
The branch did not introduce these, so they do not block it. Each is filed as a story labelled {{${FOUND_LABEL}}}, outside any sprint, so the factory builds none until you plan it into one.

h4. Factory gates
* check passed; tests: 1 passed, no new failures
* Timings: implement 0s, gate-1 0s, review 0s, brief 0s. Peak memory not known.`);
  const { head: offered, review } = report("aa-AA-1");
  assert.deepEqual([offered, review], [head, { standing: [POINT], reopened: [], fixed: [] }]);
  const { repository: name, harness, stories } = boardOf("aa");
  assert.deepEqual([name, harness.pid, harness.main, stories[0].logs], ["aa", process.pid, gitIn(aa.checkout, "rev-parse", "main").trim(), ["aa-AA-1-report.json"]]);
  const { updatedAt: _, ...served } = JSON.parse(fs.readFileSync(path.join(HOME, "served.json"), "utf8"));
  assert.deepEqual(served, { schema: 1, repositories: [{ name: "aa", board: "repositories/aa/board.json", tickets: { source: "jira", project: "AA" } }] });
  assert.equal(fs.existsSync(fileOf("aa", "state/aa-AA-1-sessions")), false);
});

test("what the gate finds goes back to the builder twice, and then the story stops and its ticket names the test", async () => {
  list(repository("bb", jiraIn("BB")));
  const [repaired, given] = [jira.add("BB-1"), jira.add("BB-2")];
  await once(factory(but({
    implement: ({ story, commit }) => {
      commit({ [`${story}.txt`]: "done\n", broken: "" });
      return points();
    },
    "repair-1": ({ story, commit }) => {
      commit(story === "bb-BB-1" ? { broken: null } : { "bb-BB-2.txt": "tried\n" });
      return "";
    },
  })));
  assert.deepEqual([repaired.status, given.status, given.labels, stateOf("bb-BB-2")], ["Review", "In Progress", ["afk", "afk-blocked"], "blocked"]);
  assert.deepEqual(phases("bb-BB-1"), ["implement", "repair-1", "review", "brief"]);
  assert.deepEqual(phases("bb-BB-2"), ["implement", "repair-1", "repair-2"]);
  assert.deepEqual(JSON.parse(seen.find((t) => t.phase === "repair-1")!.asked.split("\n\n")[1]), [{ command: "tests", test: { suite: "tests", classname: "all", name: "works" }, message: "broken is there" }]);
  assert.match(lastComment(given), /^h3\. AFK factory gave up\nBranch \{\{agent\/bb-BB-2\}\}, in the factory's clone\. the gate is still red after 2 repair rounds: tests: all > works: broken is there\n\nTimings: implement \d+s, gate-1 \d+s, repair-1 /);
});

test("a story of each of two repositories runs at the same time, and a third waits for a slot", async () => {
  list(repository("cc", jiraIn("CC")), repository("dd", jiraIn("DD")));
  jira.add("CC-1");
  jira.add("DD-1");
  const together = new Set<string>();
  const one = factory(but({
    implement: async (turn) => {
      together.add(turn.story);
      if (turn.story !== "dd-DD-2") await until(() => stateOf("dd-DD-2") === "waiting");
      return well(turn);
    },
  }));
  one.poll();
  await until(() => together.size === 2);
  assert.equal(one.free(), 0);
  jira.add("DD-2");
  one.poll();
  await until(() => stateOf("dd-DD-2") === "waiting");
  assert.equal(boardOf("dd").stories.find((s: { key: string }) => s.key === "dd-DD-2").reason, "all 2 slots are busy");
  await one.settled();
  assert.deepEqual([[...together].sort(), one.free()], [["cc-CC-1", "dd-DD-1"], 2]);
  assert.deepEqual(["CC-1", "DD-1", "DD-2"].map((k) => jira.ticket(k).status), ["Review", "Review", "To Do"]);
  await once(one);
  assert.equal(jira.ticket("DD-2").status, "Review");
  // Two repositories that plan at the same time both see the one slot that is free.
  jira.add("CC-2");
  jira.add("DD-3");
  let planning = 0;
  const plan: Agent = async (turn) => {
    planning++;
    await until(() => planning === 2);
    return well(turn);
  };
  await once(factory(but({ plan }), {}, { limit: 1 }));
  assert.deepEqual(["CC-2", "DD-3"].map((k) => jira.ticket(k).status).sort(), ["Review", "To Do"]);
});

test("an image build holds up no other repository, and a second one never starts beside it", async () => {
  list(repository("ee", jiraIn("EE")), repository("ff", jiraIn("FF")));
  jira.add("EE-1");
  jira.add("FF-1");
  let finish = (_: Image | NotReady) => {};
  const asked: string[] = [];
  const one = factory(well, {
    ensureImage: async ({ name }) => {
      asked.push(name);
      return name === "ff" ? image : new Promise((resolve) => (finish = resolve));
    },
  });
  one.poll();
  await until(() => jira.ticket("FF-1").status === "Review");
  one.poll();
  one.poll();
  await until(() => asked.filter((name) => name === "ff").length === 2);
  assert.deepEqual([asked.filter((name) => name === "ee").length, jira.ticket("EE-1").status], [1, "To Do"]);
  // One that fails says so on the board, and the next poll asks again.
  finish({ notReady: "its image did not build, and the log says why" });
  await one.settled();
  const [entry] = boardOf("ee").stories;
  assert.deepEqual([entry.state, entry.reason], ["waiting", "its image did not build, and the log says why"]);
  one.poll();
  await until(() => asked.filter((name) => name === "ee").length === 2);
  finish(image);
  await one.settled();
  assert.equal(jira.ticket("EE-1").status, "Review");
});

test("a repository whose settings file is broken stops alone, and starts again once it is mended", async () => {
  const [gg, hh] = [repository("gg", jiraIn("GG")), repository("hh", jiraIn("HH"))];
  list(gg, hh);
  jira.add("GG-1");
  jira.add("HH-1");
  const whole = gitIn(gg.checkout, "show", "main:.software-factory.json");
  commit(gg.checkout, "main", { ".software-factory.json": "{" });
  const one = factory();
  await once(one);
  assert.deepEqual([jira.ticket("GG-1").status, jira.ticket("HH-1").status], ["To Do", "Review"]);
  const why = JSON.parse(fs.readFileSync(path.join(HOME, "served.json"), "utf8")).repositories.find((r: { name: string }) => r.name === "gg").refused;
  assert.match(why, /^\.software-factory\.json on main is not valid JSON: /);
  assert.ok(lines.includes(`[factory] gg is not served: ${why}`));
  commit(gg.checkout, "main", { ".software-factory.json": whole });
  // A list that cannot be read stops nothing either.
  fs.writeFileSync(REPOSITORIES_FILE, "{");
  await once(one);
  assert.equal(jira.ticket("GG-1").status, "To Do");
  list(gg, hh);
  await once(one);
  assert.equal(jira.ticket("GG-1").status, "Review");
});

const pointsIn = (turn: Turn): string[] => (turn.values.POINTS === "None." ? [] : turn.values.POINTS.split("\n").map((line) => JSON.parse(line).point));

test("a story stopped after its build goes on with it: the builder's list is kept, and a cut-off review's commit can be a fix", async () => {
  list(repository("kk", jiraIn("KK")));
  const ticket = jira.add("KK-1");
  const other: ReviewPoint = { ...POINT, point: "The limit is off by one", rating: "high", outcome: "deferred" };
  let fix = "";
  factory(but({
    implement: ({ commit }) => {
      commit({ "kk.txt": "done\n" });
      return points(POINT, other);
    },
    review: ({ commit }) => {
      fix = commit({ "kk.txt": "within the limit\n" });
      return killed();
    },
  })).poll();
  await until(() => fix !== "");
  assert.deepEqual([ticket.status, ticket.labels], ["In Progress", ["afk", "afk-running"]]);

  await once(factory(but({ review: () => ruling([stands("P1"), { id: "P2", ruling: "fixed", commit: fix.slice(0, 7) }]) })));
  assert.deepEqual(phases("kk-KK-1"), ["implement", "review", "review", "brief"]);
  assert.deepEqual(pointsIn(seen.findLast((t) => t.phase === "review" && t.story === "kk-KK-1")!), [POINT.point, other.point]);
  assert.deepEqual(report("kk-KK-1").review, { standing: [POINT], reopened: [], fixed: [{ ...other, commit: fix }] });
  assert.match(ticket.comments[0].body, /^h3\. AFK factory was interrupted\n/);
  assert.equal(ticket.status, "Review");
});

test("a builder cut off before it gave its list has left something not known, never nothing, and its story is not merged", async () => {
  list(repository("ll", jiraIn("LL")));
  const ticket = jira.add("LL-1", { labels: ["afk", "afk-merge"] });
  const one = factory(but({
    implement: ({ commit }) => {
      commit({ "ll.txt": "done\n" });
      throw new Error("the agent went away");
    },
  }));
  await once(one);
  assert.deepEqual([ticket.status, ticket.labels, stateOf("ll-LL-1")], ["In Progress", ["afk", "afk-merge", "afk-blocked"], "blocked"]);
  // The operator clears it for another try.
  ticket.labels = ["afk", "afk-merge"];
  await once(one);
  assert.deepEqual(phases("ll-LL-1"), ["implement", "review", "brief"]);
  assert.deepEqual(report("ll-LL-1").review, { standing: [], reopened: [UNLISTED], fixed: [] });
  assert.ok(lastComment(ticket).includes(`\n* Still open: ${UNLISTED.point}. The code: ${UNLISTED.reason}\n`));
  await once(one);
  assert.deepEqual([ticket.status, ticket.labels, stateOf("ll-LL-1")], ["Review", ["afk", "afk-review"], "refused"]);
  assert.ok(lastComment(ticket).startsWith(`h3. AFK factory: not merged\nreview points are still open: ${UNLISTED.point}.\n`));
});

test("a rework answers for what its earlier submission left, and a commit of its own can be what fixes a point", async () => {
  list(repository("mm", jiraIn("MM")));
  const ticket = jira.add("MM-1");
  const [open, standing, fresh]: ReviewPoint[] = [{ ...POINT, point: "Nothing checks the date" }, { ...POINT, point: "The log is long" }, { ...POINT, point: "The new name is long" }];
  await once(factory(but({
    implement: ({ commit }) => {
      commit({ "mm.txt": "done\n" });
      return points(standing, open);
    },
    review: () => ruling([stands("P1", standing), { id: "P2", ruling: "reopened", reason: "the ticket asks for it" }]),
  })));
  assert.deepEqual(report("mm-MM-1").review?.reopened.map((p) => p.point), [open.point]);

  ticket.status = "To Do";
  ticket.comments.push({ author: { displayName: "Operator" }, body: "Check the date." });
  let fix = "";
  let runs = 0;
  // Cut off after its commit, and run again with nothing left to commit.
  const rework: Agent = ({ values, commit }) => {
    assert.equal(values.FEEDBACK, "Operator: Check the date.");
    if (++runs === 1) {
      fix = commit({ "mm.txt": "with a date\n" });
      return killed();
    }
    return `<lesson>Check every date.</lesson>${points(fresh)}`;
  };
  factory(but({ rework })).poll();
  await until(() => fix !== "");
  await once(factory(but({ rework, review: () => ruling([{ id: "P1", ruling: "fixed", commit: fix }, stands("P2"), stands("P3")]) })));
  assert.deepEqual(pointsIn(seen.findLast((t) => t.phase === "review" && t.story === "mm-MM-1")!), [open.point, standing.point, fresh.point]);
  const { review } = report("mm-MM-1");
  assert.deepEqual([review?.fixed.map((p) => [p.point, p.commit]), review?.reopened, review?.standing.map((p) => p.point)], [[[open.point, fix]], [], [standing.point, fresh.point]]);
  assert.match(fs.readFileSync(fileOf("mm", "state/lessons.md"), "utf8"), /^- Check every date\. \(mm-MM-1 review, \d{4}-\d\d-\d\d\)\n$/);
  assert.ok(lastComment(ticket).includes("\nReworked after your review.\n"));
  assert.equal(ticket.status, "Review");
});

test("a story stopped while the gate had the base branch checked out is judged on its own branch", async () => {
  const nn = repository("nn", jiraIn("NN"));
  list(nn);
  jira.add("NN-1");
  const agent = but({
    implement: ({ story, commit }) => {
      commit({ [`${story}.txt`]: "done\n", broken: "" });
      return points();
    },
    "repair-1": ({ commit }) => (commit({ broken: null }), ""),
  });
  // The base's side of the gate is where the folder is on a commit and no branch.
  let folder = "";
  const stopping: Parts["openBox"] = async (...asked) => {
    const box = await openBox(agent)(...asked);
    if (!asked[3].startsWith("agent/")) return box;
    folder = path.join(asked[0].folders.clone, ".sandcastle/worktrees", asked[3].replaceAll("/", "-"));
    const exec: Box["exec"] = (command, options) => (command.includes("tests.sh") && gitIn(folder, "branch", "--show-current") === "" ? killed() : box.exec(command, options));
    return { ...box, exec };
  };
  factory(agent, { openBox: stopping }).poll();
  await until(() => folder !== "" && gitIn(folder, "branch", "--show-current") === "");
  // What a command of the repository's left there while the base was checked out.
  fs.writeFileSync(path.join(folder, "notes.txt"), "written by a test\n");

  await once(factory(agent));
  assert.deepEqual(phases("nn-NN-1"), ["implement", "repair-1", "review", "brief"]);
  assert.equal(jira.ticket("NN-1").status, "Review");
  assert.equal(gitIn(nn.checkout, "diff", "--name-only", "main...agent/nn-NN-1"), "nn-NN-1.txt\n");
});

test("a factory stopped while an agent planned plans again", async () => {
  list(repository("zz", jiraIn("ZZ")));
  jira.add("ZZ-1");
  let planned = 0;
  const plan: Agent = (turn) => (++planned === 1 ? killed() : well(turn));
  factory(but({ plan })).poll();
  await until(() => planned === 1);
  await once(factory(but({ plan })));
  assert.deepEqual([planned, jira.ticket("ZZ-1").status], [2, "Review"]);
});

test("work the agent did not commit is no part of the branch, so it goes back; what the tests write is not the agent's", async () => {
  list(repository("oo", jiraIn("OO"), { tests: [{ name: "tests", run: "sh tests.sh && echo more >> notes.txt", reports: "junit.xml" }] }));
  const ticket = jira.add("OO-1");
  await once(factory(but({
    implement: ({ folder, commit }) => {
      commit({ "oo.txt": "done\n" });
      fs.writeFileSync(path.join(folder, "oo.txt"), "better\n");
      return points();
    },
    "repair-1": ({ commit }) => (commit({}), ""),
    review: ({ commit }) => (commit({ "oo.txt": "best\n" }), ruling()),
  })));
  assert.deepEqual(phases("oo-OO-1"), ["implement", "repair-1", "review", "brief"]);
  assert.match(seen.find((t) => t.story === "oo-OO-1" && t.phase === "repair-1")!.asked, /these tracked files have changes that are in no commit, so commit or discard them:\\nM oo\.txt/);
  assert.equal(ticket.status, "Review");
  // Sandcastle keeps a folder that has changes, and the story's next run would refuse them.
  assert.equal(fs.existsSync(fileOf("oo", "clone/.sandcastle/worktrees/agent-oo-OO-1")), false);
});

test("a review that leaves the gate red, and a brief that commits, stop the story", async () => {
  list(repository("pp", jiraIn("PP")));
  const [red, late] = [jira.add("PP-1"), jira.add("PP-2")];
  await once(factory((turn) => {
    if (turn.phase === "review" && turn.story === "pp-PP-1") turn.commit({ broken: "" });
    if (turn.phase === "brief" && turn.story === "pp-PP-2") turn.commit({ broken: "" });
    return well(turn);
  }));
  assert.match(lastComment(red), /the review left the gate red: tests: all > works: broken is there\n/);
  assert.match(lastComment(late), /the agent committed to the branch while it wrote the brief, after the last gate\n/);
  assert.deepEqual([red.labels, late.labels], [["afk", "afk-blocked"], ["afk", "afk-blocked"]]);
});

test("an afk-merge story lands on the checkout's base branch, is gated again when that has moved, and runs the operator's command", async () => {
  const qq = repository("qq", jiraIn("QQ"), {}, { afterMerge: "git log -1 --format=%s > ../after-merge" });
  list(qq);
  const labels = ["afk", "afk-merge"];
  const one = factory();
  const first = jira.add("QQ-1", { labels });
  await once(one);
  assert.equal(first.status, "Review");
  boxes.length = 0;
  await once(one);
  assert.equal(gitIn(qq.checkout, "log", "-1", "--format=%s by %cn %G?", "main").trim(), "Merge branch 'agent/qq-QQ-1' by Operator G");
  assert.deepEqual([first.labels, stateOf("qq-QQ-1"), boxes], [["afk", "afk-merge", "afk-merged"], "merged", []]);
  assert.match(lastComment(first), /^h3\. AFK factory: merged\nRebased onto main with every commit signed again, then merged as \{\{[0-9a-f]{8}\}\}, in your checkout, whose main is not pushed\. main had not moved since the branch was built, so the gate in the review comment covers this exact tree\. Its branches are deleted\. /);

  const second = jira.add("QQ-2", { labels });
  await once(one);
  await until(() => fs.existsSync(path.join(qq.checkout, "../after-merge")));
  assert.equal(fs.readFileSync(path.join(qq.checkout, "../after-merge"), "utf8"), "Merge branch 'agent/qq-QQ-1'\n");
  commit(qq.checkout, "main", { broken: "" });
  commit(qq.checkout, "main", { "elsewhere.txt": "new\n" });
  boxes.length = 0;
  await once(one);
  // The base branch has that failure too, so it is not the story's.
  assert.deepEqual([second.labels, boxes], [["afk", "afk-merge", "afk-merged"], ["factory/land-qq-QQ-2 opened", "factory/land-qq-QQ-2 closed"]]);
  assert.match(lastComment(second), /main had moved since the branch was built, so the gate ran again on the rebased branch: check passed; tests: 0 passed, no new failures, 1 that main has too\. Its branches/);
});

test("a story that changes the container's files is never merged unread, though no sensitive path names them", async () => {
  const rr = repository("rr", jiraIn("RR"));
  list(rr);
  const ticket = jira.add("RR-1", { labels: ["afk", "afk-merge"] });
  const before = gitIn(rr.checkout, "rev-parse", "main");
  const one = factory(but({ implement: ({ commit }) => (commit({ ".devcontainer/Dockerfile": "FROM scratch\n" }), points()) }));
  await once(one);
  await once(one);
  assert.equal(gitIn(rr.checkout, "rev-parse", "main"), before);
  assert.deepEqual([ticket.status, ticket.labels, stateOf("rr-RR-1")], ["Review", ["afk", "afk-review"], "refused"]);
  assert.match(lastComment(ticket), /not merged\nit changes files that run on your Mac once merged, which a human must read first: \.devcontainer\/Dockerfile\.\n/);
});

test("a landing and a round that both need the image ask for one build", async () => {
  const ii = repository("ii", jiraIn("II"));
  list(ii);
  jira.add("II-1", { labels: ["afk", "afk-merge"] });
  await once(factory());
  commit(ii.checkout, "main", { "elsewhere.txt": "new\n" });
  jira.add("II-2");
  let [builds, most] = [0, 0];
  await once(factory(well, {
    ensureImage: async () => {
      most = Math.max(most, ++builds);
      await until(() => boardOf("ii").stories.some((s: { phase?: string }) => s.phase === "gate-merge"));
      await new Promise((resolve) => later(resolve, 50));
      builds--;
      return image;
    },
  }));
  assert.equal(most, 1);
  assert.deepEqual(["II-1", "II-2"].map((k) => jira.ticket(k).labels), [["afk", "afk-merge", "afk-merged"], ["afk", "afk-review"]]);
});

test("a story labelled bmad is refused with what to do, and one the planner would give to BMAD is built plain and says so", async () => {
  list(repository("ss", jiraIn("SS")));
  const [labelled, judged] = [jira.add("SS-1", { labels: ["afk", "bmad"] }), jira.add("SS-2")];
  await once(factory(but({ plan: () => `<plan>${JSON.stringify({ "ss-SS-2": { files: ["a"], bmad: true, why: "The shape is left open." } })}</plan>` })));
  assert.deepEqual([labelled.status, labelled.labels, stateOf("ss-SS-1")], ["To Do", ["afk", "bmad", "afk-blocked"], "blocked"]);
  assert.equal(lastComment(labelled), "h3. AFK factory will not start this\nIt is labelled {{bmad}}, and this factory cannot build with BMAD yet. To have it built plain, label it {{no-bmad}} and remove {{afk-blocked}}.");
  assert.ok(lastComment(judged).includes("\nBuilt plain, as this factory builds every story. The planner would have used BMAD because: The shape is left open.\n"));
});

test("today's factory keeps its own ticket source", async () => {
  list(repository("jclaw", jiraIn("JF")));
  const ticket = jira.add("JF-1");
  await once(factory());
  assert.deepEqual([ticket.status, ticket.comments], ["To Do", []]);
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(HOME, "served.json"), "utf8")).repositories, [{ name: "jclaw", refused: "today's factory works its ticket source, and a story has one factory" }]);
});

test("a model that is overloaded puts the story back in the queue, to be tried again later", async () => {
  list(repository("tt", jiraIn("TT")));
  const ticket = jira.add("TT-1");
  const one = factory(but({
    implement: ({ story }) => {
      fs.writeFileSync(fileOf("tt", `logs/${story}-implement.log`), "--- Run started: now\nAPI Error: Repeated 529 Overloaded errors\n");
      throw new Error("the agent ended with exit code 1");
    },
  }));
  await once(one);
  await once(one);
  assert.deepEqual([ticket.status, ticket.labels, phases("tt-TT-1")], ["To Do", ["afk"], ["implement"]]);
  assert.match(boardOf("tt").stories[0].reason, /^the model API was overloaded; eligible again at /);
  assert.match(lastComment(ticket), /^h3\. AFK factory: model API overloaded\nThe implement phase ended on \{\{API Error: Repeated 529 Overloaded errors\}\}/);
});

test("a GitHub story reaches review, and what its review found elsewhere is counted there and never told", async () => {
  github.repositories.set("example/uu", []);
  const issue = github.add("example/uu", 7);
  list(repository("uu", { source: "github", repository: "example/uu" }));
  await once(factory(but({ brief: () => `<brief>${JSON.stringify({ ...brief, preExisting: [{ location: "notes.txt:1", defect: "It lets anyone in" }] })}</brief>` })));
  const said = issue.comments.at(-1)!;
  assert.match(said, /^### AFK factory: ready for review\n/);
  assert.ok(said.includes("1 found, and not listed here, where others may read them: they are in the story's report, `uu-GH-7-report.json`, among the repository's logs."));
  assert.equal(said.includes("lets anyone in"), false);
  assert.ok(said.includes("-m \"Closes #7\""));
});

// The entry point itself, in a process of its own, as the operator starts it.
const started = async (env: Record<string, string>): Promise<{ code: number | null; said: string }> => {
  const child = spawn(process.execPath, ["--import", "tsx", path.join(import.meta.dirname, "main.ts")], { env: { ...process.env, ...env }, stdio: ["ignore", "pipe", "pipe"] });
  let said = "";
  for (const stream of [child.stdout, child.stderr]) stream.on("data", (d) => (said += d));
  const code = await new Promise<number | null>((resolve) => child.on("exit", resolve));
  return { code, said: said.replace(/^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d /gm, "") };
};

test("started for a story that cannot be, for no list or beside another factory, it says why and ends with an error", async () => {
  list(repository("vv", jiraIn("VV")), { ...repository("ww", jiraIn("WW")), baseBranch: "gone" });
  const start = (ticket: string) => started({ FACTORY_TICKET: ticket });
  assert.deepEqual(await start("VV-1"), { code: 1, said: `[factory] ww is not served: repositories.json: baseBranch gone is not a branch of ${path.join(HOME, "checkouts/ww")}\n[factory] FACTORY_TICKET: VV-1 is not a story's key, which is its repository's name and its ticket's key, such as leaveflow-LF-26\n` });
  assert.match((await start("ww-WW-1")).said, /\n\[factory\] FACTORY_TICKET: ww-WW-1 is of ww, which is not served\n$/);
  assert.match((await start("xx-XX-1")).said, /\n\[factory\] FACTORY_TICKET: xx-XX-1 is of xx, which .*repositories\.json does not list\n$/);
  // The lock it left is of a process that is gone, and one that is there is not to be joined.
  const lock = path.join(HOME, "repositories/factory.pid");
  assert.equal(fs.existsSync(lock), false);
  fs.writeFileSync(lock, String(process.pid));
  assert.deepEqual(await start("vv-VV-1"), { code: 1, said: `[factory] another factory for several repositories (pid ${process.pid}) is running; stop it first\n` });
  fs.rmSync(lock);
  fs.rmSync(REPOSITORIES_FILE);
  assert.deepEqual(await start("vv-VV-1"), { code: 1, said: `[factory] ${REPOSITORIES_FILE} is missing: it lists the repositories the factory serves\n` });
  fs.renameSync(ENV_FILE, `${ENV_FILE}.away`);
  assert.match((await start("vv-VV-1")).said, /^\[factory\] .*\.env is missing: it holds the model credential/);
  fs.renameSync(`${ENV_FILE}.away`, ENV_FILE);
});

test("started for named stories, it runs those alone, labels or sprint aside, and then ends", async () => {
  list(repository("xx", jiraIn("XX")), repository("yy", jiraIn("YY")));
  const interrupted = { status: "In Progress", labels: ["afk", "afk-running"], assignee: ME };
  const [named, other, elsewhere, goesOn, waits] = [jira.add("XX-1", { labels: [], sprint: undefined }), jira.add("XX-2"), jira.add("YY-1"), jira.add("XX-3", interrupted), jira.add("XX-4", interrupted)];
  const one = factory(well, {}, { pinned: ["xx-XX-1", "xx-XX-3"] });
  assert.equal(await one.run(), 0);
  const ready = ["To Do", ["afk"]];
  assert.deepEqual([named, other, elsewhere, goesOn, waits].map((t) => [t.status, t.labels]), [["Review", ["afk-review"]], ready, ready, ["Review", ["afk", "afk-review"]], ready]);
  assert.deepEqual(boardOf("xx").stories.map((s: { key: string; state: string }) => [s.key, s.state]).sort(), [["xx-XX-1", "review"], ["xx-XX-3", "review"], ["xx-XX-4", "waiting"]]);
  assert.equal(fs.existsSync(fileOf("yy", "clone")), false);
});

test("the limit, the seconds between polls and the named stories come from the environment, and a bad one is refused", () => {
  assert.deepEqual(optionsFrom({}), { limit: 2, pollSeconds: 120 });
  assert.deepEqual(optionsFrom({ FACTORY_MAX_PARALLEL: "1", FACTORY_POLL_SECONDS: "0.5", FACTORY_TICKET: " a-A-1, b-B-2," }), { limit: 1, pollSeconds: 0.5, pinned: ["a-A-1", "b-B-2"] });
  assert.deepEqual(optionsFrom({ FACTORY_TICKET: " " }), { limit: 2, pollSeconds: 120 });
  for (const bad of ["0", "1.5", "two"]) assert.throws(() => optionsFrom({ FACTORY_MAX_PARALLEL: bad }), { message: `FACTORY_MAX_PARALLEL must be a positive integer, got "${bad}"` });
  for (const bad of ["0", "-1", "soon"]) assert.throws(() => optionsFrom({ FACTORY_POLL_SECONDS: bad }), { message: `FACTORY_POLL_SECONDS must be a positive number, got "${bad}"` });
});

test("the loop looks again at once when a story ends, and only at the next poll after one that failed or has to wait", async () => {
  const ab = repository("ab", jiraIn("AB"));
  list(ab);
  const ticket = jira.add("AB-1", { labels: ["afk", "afk-merge"] });
  const lock = path.join(HOME, "repositories/factory.pid");
  // How many times a factory polls until nothing runs.
  const polls = async () => {
    fs.rmSync(lock, { force: true });
    const one = factory();
    let polled = 0;
    const poll = one.poll.bind(one);
    one.poll = () => {
      // One that polled without end would never be done.
      if (++polled <= 5) poll();
    };
    void one.run();
    await one.settled();
    return polled;
  };
  jira.writesLeft = 0;
  assert.deepEqual([await polls(), ticket.status], [1, "To Do"]);
  assert.ok(lines.at(-1)!.startsWith("[ab-AB-1] failed: "), lines.at(-1));
  jira.writesLeft = Infinity;

  // What the merge would overwrite.
  fs.writeFileSync(path.join(ab.checkout, "ab-AB-1.txt"), "mine\n");
  // The story's end, and then its landing, which waits.
  assert.deepEqual([await polls(), ticket.status, stateOf("ab-AB-1")], [2, "Review", "review"]);
  assert.match(lines.at(-1)!, /^\[factory\] ab: ab-AB-1 waits to be merged: your checkout's main could not fast-forward: /);
  fs.rmSync(path.join(ab.checkout, "ab-AB-1.txt"));
  assert.deepEqual([await polls(), stateOf("ab-AB-1")], [2, "merged"]);
  fs.rmSync(lock);
});

test("a list of the served repositories that cannot be written stops nothing", async () => {
  list(repository("ac", jiraIn("AC")));
  jira.add("AC-1");
  const served = path.join(HOME, "served.json");
  fs.rmSync(served, { force: true });
  fs.mkdirSync(served);
  await once(factory());
  fs.rmdirSync(served);
  assert.equal(jira.ticket("AC-1").status, "Review");
  assert.ok(lines.some((line) => line.startsWith("[factory] could not write served.json: ")));
});
