// The loop: which stories start and when, over several repositories, and what one factory does when it is started.
import { HOME } from "./check-home.ts";
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import * as fs from "node:fs";
import * as path from "node:path";
import { test } from "node:test";
import { ENV_FILE, GITHUB_ENV_FILE } from "../paths.ts";
import { LOCK, boardOf, brief, but, entryOf, factory, fileOf, github, image, jira, killed, lastComment, later, lines, list, named, once, phases, points, pollUntil, repository, seen, stateOf, until, well, type Agent } from "./check-factory.ts";
import { commit, gitIn } from "./check-repo.ts";
import { ME } from "./check-tickets.ts";
import type { Image, NotReady } from "./contract.ts";
import { optionsFrom } from "./loop.ts";
import { REPOSITORIES_FILE } from "./repos.ts";

const operator = (body: string) => ({ author: { displayName: "Operator" }, body });
const planned = (plans: Record<string, { files: string[]; wontDo?: string }>) => () => `<plan>${JSON.stringify(Object.fromEntries(Object.entries(plans).map(([key, plan]) => [key, { bmad: false, why: "It says all.", ...plan }])))}</plan>`;
const all = <T>(count: number, value: T): T[] => Array(count).fill(value);

test("a story of each of two repositories runs at the same time, and a third waits for a slot", async () => {
  list(repository("cc"), repository("dd"));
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
  await pollUntil(one, () => stateOf("dd-DD-2") === "waiting");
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

test("a story waits while its container and the running ones could take more memory than Docker has", async () => {
  list(repository("ma", { limits: { memoryGb: 10, cpus: 1, commandMinutes: 1 } }), repository("mb", { limits: { memoryGb: 5, cpus: 1, commandMinutes: 1 } }));
  for (const key of ["MA-1", "MA-2", "MB-1"]) jira.add(key);
  const together = new Set<string>();
  let go = false;
  const implement: Agent = async (turn) => {
    together.add(turn.story);
    await until(() => go);
    return well(turn);
  };
  const one = factory(but({ implement }), { dockerMemoryGb: () => 15 }, { limit: 3 });
  one.poll();
  await until(() => together.size === 2);
  await pollUntil(one, () => entryOf("ma-MA-2")?.reason === "its container may take 10 GB, and those running may take 15 of Docker's 15 GB");
  const plans = () => seen.filter((t) => t.phase === "plan" && t.values.STORIES.includes("## ma-MA-3:")).length;
  jira.add("MA-3");
  await pollUntil(one, () => stateOf("ma-MA-3") === "waiting");
  assert.equal(plans(), 0);
  go = true;
  await one.settled();
  assert.deepEqual([[...together].sort(), jira.ticket("MA-2").status], [["ma-MA-1", "mb-MB-1"], "To Do"]);
  // Alone it starts, though Docker has less than its limit: nothing it could wait for would change that.
  await once(factory(well, { dockerMemoryGb: () => 8 }));
  assert.equal(jira.ticket("MA-2").status, "Review");
});

test("a story whose memory cannot be counted starts as before", async () => {
  list(repository("mc", { limits: { memoryGb: 10, cpus: 1, commandMinutes: 1 } }));
  for (const key of ["MC-1", "MC-2"]) jira.add(key);
  await once(factory(well, { dockerMemoryGb: () => undefined }));
  assert.deepEqual(["MC-1", "MC-2"].map((k) => jira.ticket(k).status), ["Review", "Review"]);
});

test("an image build holds up no other repository, and a second one never starts beside it", async () => {
  list(repository("ee"), repository("ff"));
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
  await pollUntil(one, () => asked.filter((name) => name === "ff").length >= 2);
  assert.deepEqual([asked.filter((name) => name === "ee").length, jira.ticket("EE-1").status], [1, "To Do"]);
  // One that fails says so on the board, and the next poll asks again.
  finish({ notReady: "its image did not build, and the log says why" });
  await one.settled();
  const [entry] = boardOf("ee").stories;
  assert.deepEqual([entry.state, entry.reason], ["waiting", "its image did not build, and the log says why"]);
  await pollUntil(one, () => asked.filter((name) => name === "ee").length === 2);
  finish(image);
  await one.settled();
  assert.equal(jira.ticket("EE-1").status, "Review");
});

test("a repository whose settings file is broken stops alone, and starts again once it is mended", async () => {
  const [gg, hh] = [repository("gg"), repository("hh")];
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

test("a factory stopped while an agent planned plans again", async () => {
  list(repository("zz"));
  jira.add("ZZ-1");
  let planned = 0;
  const plan: Agent = (turn) => (++planned === 1 ? killed() : well(turn));
  factory(but({ plan })).poll();
  await until(() => planned === 1);
  // Its container could write there.
  fs.writeFileSync(fileOf("zz", "clone/.sandcastle/worktrees/factory-plan/.git"), "gitdir: /nowhere\n");
  await once(factory(but({ plan })));
  assert.deepEqual([planned, jira.ticket("ZZ-1").status], [2, "Review"]);
});

test("without BMAD in the checkout, a story labelled bmad is refused with what to do, and one the planner would give to BMAD is built plain and says so", async () => {
  list(repository("ss"));
  const [labelled, judged] = [jira.add("SS-1", { labels: ["afk", "bmad"] }), jira.add("SS-2")];
  await once(factory(but({ plan: () => `<plan>${JSON.stringify({ "ss-SS-2": { files: ["a"], bmad: true, why: "The shape is left open." } })}</plan>` })));
  assert.deepEqual([labelled.status, labelled.labels, stateOf("ss-SS-1")], ["To Do", ["afk", "bmad", "afk-blocked"], "blocked"]);
  assert.equal(lastComment(labelled), "h3. AFK factory will not start this\nIt is labelled {{bmad}}, and this repository's checkout has no BMAD: the factory looks for {{_bmad/_config/manifest.yaml}} and {{.claude/skills/bmad-build-auto}} there. Install it, or label the story {{no-bmad}} to have it built plain. Then remove {{afk-blocked}}.");
  assert.ok(lastComment(judged).includes("\nBuilt plain because: the planner would have used BMAD, which this repository does not have. The shape is left open.\n"), lastComment(judged));
});

test("while today's factory runs, it keeps its own ticket source", async () => {
  list(repository("jclaw", { tickets: { source: "jira", project: "JF" } }));
  const ticket = jira.add("JF-1");
  const today = path.join(HOME, "state/factory.pid");
  fs.mkdirSync(path.dirname(today), { recursive: true });
  fs.writeFileSync(today, String(process.pid));
  await once(factory());
  assert.deepEqual([ticket.status, ticket.comments], ["To Do", []]);
  const refused = JSON.parse(fs.readFileSync(path.join(HOME, "served.json"), "utf8")).repositories;
  // It was killed, and another program has its number.
  fs.utimesSync(today, new Date("2000-01-01"), new Date("2000-01-01"));
  await once(factory());
  fs.rmSync(today);
  assert.deepEqual([ticket.status, stateOf("jclaw-JF-1")], ["Review", "review"]);
  assert.deepEqual(refused, [{ name: "jclaw", refused: "today's factory works its ticket source, and a story has one factory" }]);
});

// In place of Docker, which none of these must reach: this factory's names are made up, but the daemon is this machine's.
const NO_DOCKER = path.join(HOME, "no-docker");
fs.mkdirSync(NO_DOCKER);
fs.writeFileSync(path.join(NO_DOCKER, "docker"), `#!/bin/sh\necho "$*" >> '${NO_DOCKER}/asked'\nexit 1\n`, { mode: 0o755 });

// The entry point itself, in a process of its own, as the operator starts it.
const started = async (env: Record<string, string>): Promise<{ code: number | null; said: string }> => {
  const child = spawn(process.execPath, ["--import", "tsx", path.join(import.meta.dirname, "main.ts")], { env: { ...process.env, PATH: `${NO_DOCKER}:${process.env.PATH}`, ...env }, stdio: ["ignore", "pipe", "pipe"] });
  let said = "";
  for (const stream of [child.stdout, child.stderr]) stream.on("data", (d) => (said += d));
  const code = await new Promise<number | null>((resolve) => child.on("exit", resolve));
  return { code, said: said.replace(/^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d /gm, "") };
};

test("started for a story that cannot be, for no list or beside another factory, it says why and ends with an error", async () => {
  list(repository("vv"), { ...repository("ww"), baseBranch: "gone" });
  const start = (ticket: string) => started({ FACTORY_TICKET: ticket });
  assert.deepEqual(await start("VV-1"), { code: 1, said: `[factory] ww is not served: repositories.json: baseBranch gone is not a branch of ${path.join(HOME, "checkouts/ww")}\n[factory] FACTORY_TICKET: VV-1 is not a story's key, which is its repository's name and its ticket's key, such as leaveflow-LF-26\n` });
  assert.match((await start("ww-WW-1")).said, /\n\[factory\] FACTORY_TICKET: ww-WW-1 is of ww, which is not served\n$/);
  assert.match((await start("xx-XX-1")).said, /\n\[factory\] FACTORY_TICKET: xx-XX-1 is of xx, which .*repositories\.json does not list\n$/);
  // The lock it left is of a process that is gone, and one that is there is not to be joined.
  assert.equal(fs.existsSync(LOCK), false);
  fs.writeFileSync(LOCK, String(process.pid));
  assert.deepEqual(await start("vv-VV-1"), { code: 1, said: `[factory] another factory for several repositories (pid ${process.pid}) is running; stop it first\n` });
  // Another program has the number of one that was killed.
  fs.utimesSync(LOCK, new Date("2000-01-01"), new Date("2000-01-01"));
  assert.match((await start("ww-WW-1")).said, /\n\[factory\] FACTORY_TICKET: ww-WW-1 is of ww, which is not served\n$/);
  fs.rmSync(REPOSITORIES_FILE);
  assert.deepEqual(await start("vv-VV-1"), { code: 1, said: `[factory] ${REPOSITORIES_FILE} is missing: it lists the repositories the factory serves\n` });
  fs.renameSync(ENV_FILE, `${ENV_FILE}.away`);
  assert.match((await start("vv-VV-1")).said, /^\[factory\] .*\.env is missing: it holds the model credential/);
  fs.renameSync(`${ENV_FILE}.away`, ENV_FILE);
  assert.equal(fs.existsSync(path.join(NO_DOCKER, "asked")), false);
});

test("started for named stories, it runs those alone, labels or sprint aside, and then ends", async () => {
  list(repository("xx"), repository("yy"));
  const interrupted = { status: "In Progress", labels: ["afk", "afk-running"], assignee: ME };
  const [one, other, elsewhere, goesOn, waits] = [jira.add("XX-1", { labels: [], sprint: undefined }), jira.add("XX-2"), jira.add("YY-1"), jira.add("XX-3", interrupted), jira.add("XX-4", interrupted)];
  assert.equal(await named(["xx-XX-1", "xx-XX-3"]), 0);
  const ready = ["To Do", ["afk"]];
  assert.deepEqual([one, other, elsewhere, goesOn, waits].map((t) => [t.status, t.labels]), [["Review", ["afk-review"]], ready, ready, ["Review", ["afk", "afk-review"]], ready]);
  assert.deepEqual(boardOf("xx").stories.map((s: { key: string; state: string }) => [s.key, s.state]).sort(), [["xx-XX-1", "review"], ["xx-XX-3", "review"], ["xx-XX-4", "waiting"]]);
  assert.equal(fs.existsSync(fileOf("yy", "clone")), false);
});

test("a story that was started by name, without the afk label, holds its files while it waits for its review", async () => {
  list(repository("ve"));
  const agent = but({ plan: planned({ "ve-VE-1": { files: ["shared.txt"] }, "ve-VE-2": { files: ["shared.txt"] } }), implement: ({ story, commit }) => (commit({ "shared.txt": `${story}\n` }), points()) });
  const ticket = jira.add("VE-1", { labels: [] });
  assert.equal(await named(["ve-VE-1"], agent), 0);
  jira.add("VE-2");
  await once(factory(agent));
  assert.deepEqual([ticket.labels, entryOf("ve-VE-2").reason], [["afk-review"], "shared.txt is changed by ve-VE-1 (in review)"]);
});

test("under launchd it ends once nothing runs and its code or its settings changed, so that it starts again with them", async () => {
  list(repository("vf"));
  const ticket = jira.add("VF-1");
  let version = "1";
  const asked: string[] = [];
  const run = async (supervised: boolean) => {
    fs.rmSync(LOCK, { force: true });
    const implement: Agent = async (turn) => {
      version = "2";
      // The next look finds the change and a story that runs.
      const looks = asked.length;
      if (supervised) await until(() => asked.length >= looks + 2);
      return well(turn);
    };
    return factory(but({ implement }), { version: () => (asked.push(version), version) }, { supervised, pollSeconds: supervised ? 0.05 : 3600 }).run();
  };
  assert.equal(await run(true), 0);
  assert.deepEqual([ticket.status, stateOf("vf-VF-1"), lines.at(-1)], ["Review", "review", "[factory] its code or its settings changed; it ends, and launchd starts it again with the change"]);
  version = "1";
  jira.add("VF-2");
  void run(false);
  await until(() => lines.at(-1) === "[factory] its code or its settings changed; restart it to load the change");
});

test("under launchd it ends once its list is taken away and nothing runs, and starts no story meanwhile", async () => {
  list(repository("vg"));
  const [first, second] = [jira.add("VG-1"), jira.add("VG-2")];
  let looks = 0;
  const implement: Agent = async (turn) => {
    fs.rmSync(REPOSITORIES_FILE);
    await until(() => lines.includes(`[factory] ${REPOSITORIES_FILE} is gone; it ends once nothing of it runs`));
    return well(turn);
  };
  fs.rmSync(LOCK, { force: true });
  // Its code cannot be read once, as while a merge rewrites it, and that ends nothing.
  const version = () => {
    if (++looks === 2) throw new Error("not a git repository");
    return "1";
  };
  assert.equal(await factory(but({ implement }), { version }, { supervised: true, limit: 1, pollSeconds: 0.05 }).run(), 0);
  assert.deepEqual([first.status, second.status], ["Review", "To Do"]);
  assert.ok(lines.some((l) => l.startsWith("[factory] could not read whether its code changed: ")));
});

test("named stories that wait for a slot or a file start once it is free, and one that cannot be read stops no other", async () => {
  list(repository("ca"));
  const [first, second, third] = ["CA-1", "CA-2", "CA-3"].map((key) => jira.add(key, { labels: [] }));
  // The first ends only once the third has the slot that the second leaves.
  const waits = but({ implement: async (turn) => (turn.story === "ca-CA-1" && (await until(() => phases("ca-CA-3").length > 0)), well(turn)) });
  assert.equal(await named(["ca-CA-1", "ca-CA-99", "ca-CA-2", "ca-CA-3"], waits), 1);
  assert.deepEqual([first, second, third].map((t) => t.status), all(3, "Review"));
  assert.match(lines.at(-1)!, /^\[factory\] did not build ca-CA-99: the lines above say why$/);
  assert.ok(lines.some((line) => line.startsWith("[factory] ca: could not read ca-CA-99 from Jira: Jira GET /rest/api/2/issue/CA-99")), lines.join("\n"));

  // Two that change one file: the second starts when the first gives up, and not while the first waits for its review.
  const files = Object.fromEntries([4, 5, 6].map((n) => [`ca-CA-${n}`, { files: ["shared.txt"] }]));
  const agent = but({
    plan: planned(files),
    implement: ({ story, commit }) => (commit({ "shared.txt": `${story}\n`, ...(story === "ca-CA-4" ? { broken: "" } : {}) }), points()),
  });
  const shared = [4, 5, 6].map((n) => jira.add(`CA-${n}`));
  assert.equal(await named(Object.keys(files), agent), 1);
  assert.deepEqual(shared.map((t) => [t.status, t.labels]), [["In Progress", ["afk", "afk-blocked"]], ["Review", ["afk", "afk-review"]], ["To Do", ["afk"]]]);
  assert.equal(entryOf("ca-CA-6").reason, "shared.txt is changed by ca-CA-5 (in review)");
  assert.equal(lines.at(-1), "[factory] did not build ca-CA-6: the lines above say why");
});

test("a named story starts though the slot it waits for came free while its repository was still being looked at", async () => {
  list(repository("cn"));
  jira.add("CN-9", { labels: [] });
  const [first, second] = [jira.add("CN-10"), jira.add("CN-11")];
  jira.add("CN-12", { blockedBy: ["CN-9"] });
  // The look ends with the blockers, for the board.
  const real = globalThis.fetch;
  globalThis.fetch = async (input, init) => {
    if (String(input).includes("/issue/CN-9?") && second.status === "To Do") {
      await until(() => stateOf("cn-CN-10") === "review");
      await new Promise((resolve) => later(resolve, 100));
    }
    return real(input, init);
  };
  const code = await named(["cn-CN-10", "cn-CN-11", "cn-CN-12"], well, {}, { limit: 1 });
  globalThis.fetch = real;
  assert.deepEqual([code, first.status, second.status], [1, "Review", "Review"]);
  assert.equal(lines.at(-1), "[factory] did not build cn-CN-12: the lines above say why");
});

test("a named story that is refused or taken by someone else is told so once, and the run ends with an error", async () => {
  list(repository("cb"));
  const [refused, taken, good] = [jira.add("CB-1", { labels: ["bmad"] }), jira.add("CB-2", { assignee: "rival" }), jira.add("CB-3")];
  assert.equal(await named(["cb-CB-1", "cb-CB-2", "cb-CB-3"], well, {}, { limit: 1 }), 1);
  assert.deepEqual([refused.comments.length, taken.comments.length, good.status], [1, 0, "Review"]);
  assert.equal(lines.at(-1), "[factory] did not build cb-CB-1, cb-CB-2: the lines above say why");
});

test("the limit, the seconds between polls and the named stories come from the environment, and a bad one is refused", () => {
  assert.deepEqual(optionsFrom({}), { limit: 2, pollSeconds: 120 });
  assert.deepEqual(optionsFrom({ FACTORY_MAX_PARALLEL: "1", FACTORY_POLL_SECONDS: "0.5", FACTORY_TICKET: " a-A-1, b-B-2," }), { limit: 1, pollSeconds: 0.5, pinned: ["a-A-1", "b-B-2"] });
  assert.deepEqual(optionsFrom({ FACTORY_TICKET: " " }), { limit: 2, pollSeconds: 120 });
  for (const bad of ["0", "1.5", "two"]) assert.throws(() => optionsFrom({ FACTORY_MAX_PARALLEL: bad }), { message: `FACTORY_MAX_PARALLEL must be a positive integer, got "${bad}"` });
  for (const bad of ["0", "-1", "soon"]) assert.throws(() => optionsFrom({ FACTORY_POLL_SECONDS: bad }), { message: `FACTORY_POLL_SECONDS must be a positive number, got "${bad}"` });
});

// How many times a factory polls until nothing runs.
const polls = async (agent?: Agent) => {
  fs.rmSync(LOCK, { force: true });
  const one = factory(agent);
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
test("the loop looks again at once when a story ends, and only at the next poll after one that failed or has to wait", async () => {
  const ab = repository("ab");
  list(ab);
  const ticket = jira.add("AB-1", { labels: ["afk", "afk-merge"] });
  jira.writesLeft = 0;
  assert.deepEqual([await polls(), ticket.status], [1, "To Do"]);
  assert.ok(lines.at(-1)!.startsWith("[ab-AB-1] failed: "), lines.at(-1));
  jira.writesLeft = Infinity;
  // Another developer's factory takes it while this one plans.
  const rival: Agent = (turn) => {
    if (turn.phase === "plan") ticket.assignee = "rival";
    return well(turn);
  };
  assert.deepEqual([await polls(rival), ticket.status, phases("ab-AB-1"), stateOf("ab-AB-1")], [1, "To Do", [], undefined]);
  assert.equal(lines.at(-1), "[ab-AB-1] not taken: it is not To Do, or someone else has it");
  ticket.assignee = undefined;

  // What the merge would overwrite.
  fs.writeFileSync(path.join(ab.checkout, "ab-AB-1.txt"), "mine\n");
  // The story's end, and then its landing, which waits.
  assert.deepEqual([await polls(), ticket.status, stateOf("ab-AB-1")], [2, "Review", "review"]);
  assert.match(lines.at(-1)!, /^\[factory\] ab: ab-AB-1 waits to be merged: your checkout's main could not fast-forward: /);
  fs.rmSync(path.join(ab.checkout, "ab-AB-1.txt"));
  assert.deepEqual([await polls(), stateOf("ab-AB-1")], [2, "merged"]);
});

test("a list of the served repositories that cannot be written stops nothing", async () => {
  list(repository("ac"));
  jira.add("AC-1");
  const served = path.join(HOME, "served.json");
  fs.rmSync(served, { force: true });
  fs.mkdirSync(served);
  await once(factory());
  fs.rmdirSync(served);
  assert.equal(jira.ticket("AC-1").status, "Review");
  assert.ok(lines.some((line) => line.startsWith("[factory] could not write served.json: ")));
});

test("a story waits for its blocker, and for the files of every story that is in review or running", async () => {
  const cc = repository("cd");
  list(cc);
  const blocker = jira.add("CD-9", { labels: [] });
  const [blocked, reviewed, clashes, free] = [jira.add("CD-1", { blockedBy: ["CD-9"] }), jira.add("CD-2"), jira.add("CD-3"), jira.add("CD-4")];
  const files: Record<string, string> = { "cd-CD-1": "one.txt", "cd-CD-2": "two.txt", "cd-CD-3": "two.txt", "cd-CD-4": "four.txt", "cd-CD-5": "four.txt" };
  const plan = planned(Object.fromEntries(Object.entries(files).map(([key, file]) => [key, { files: [file] }])));
  const implement: Agent = ({ story, commit }) => (commit({ [files[story]]: `${story}\n` }), points());
  jira.tickets.delete("CD-4");
  await once(factory(but({ plan, implement })));
  assert.deepEqual([reviewed.status, blocked.status, clashes.status], ["Review", "To Do", "To Do"]);
  assert.deepEqual([entryOf("cd-CD-1").reason, entryOf("cd-CD-1").blockedBy], ["blocked by cd-CD-9 (To Do)", ["cd-CD-9"]]);
  assert.deepEqual(boardOf("cd").blockers.map((b: { key: string; reason: string }) => [b.key, b.reason]), [["cd-CD-9", "not labelled afk"]]);

  // Now the one in review holds its file, and one that runs holds what the planner said.
  jira.tickets.set("CD-4", free);
  const late = jira.add("CD-5");
  let go = false;
  const one = factory(but({ plan, implement: async (turn) => (await until(() => go), implement(turn)) }), {}, { limit: 3 });
  one.poll();
  await until(() => phases("cd-CD-4").length === 1 && entryOf("cd-CD-5")?.state === "waiting");
  assert.equal(entryOf("cd-CD-3").reason, "two.txt is changed by cd-CD-2 (in review)");
  assert.equal(entryOf("cd-CD-5").reason, "four.txt is changed by cd-CD-4 (this run)");
  await pollUntil(one, () => entryOf("cd-CD-5").reason === "four.txt is changed by cd-CD-4 (in progress)");
  blocker.status = "Done";
  await pollUntil(one, () => phases("cd-CD-1").length === 1);
  go = true;
  await one.settled();
  assert.deepEqual([blocked, free, late, clashes].map((t) => t.status), ["Review", "Review", "To Do", "To Do"]);
});

test("a story whose files nobody could tell runs alone in its repository", async () => {
  list(repository("ce"));
  const [unknown, other] = [jira.add("CE-1"), jira.add("CE-2")];
  let go = false;
  const one = factory(but({
    plan: () => "I cannot tell.",
    implement: async (turn) => {
      await until(() => go);
      return well(turn);
    },
  }));
  one.poll();
  await until(() => phases("ce-CE-1").length === 1);
  assert.equal(entryOf("ce-CE-2").reason, "its files are unknown, so it runs only when nothing else is in flight");
  await pollUntil(one, () => entryOf("ce-CE-2").reason === "a running story's files are unknown, so nothing else of this repository starts until it finishes");
  go = true;
  await one.settled();
  assert.deepEqual([unknown.status, other.status], ["Review", "To Do"]);
});

test("a story the planner would not build is labelled and told why, unless you named it, sent it back or it is built already", async () => {
  list(repository("cf"));
  const declined = jira.add("CF-1");
  const agent = but({
    plan: ({ values }) => planned(Object.fromEntries([...values.STORIES.matchAll(/^## (\S+): /gm)].map(([, key]) => [key, { files: [`${key}.txt`], wontDo: "It is there already." }])))(),
    rework: ({ commit }) => (commit({ "cf.txt": "again\n" }), points()),
  });
  const one = factory(agent, {}, { limit: 4 });
  await once(one);
  assert.deepEqual([declined.status, declined.labels, phases("cf-CF-1"), entryOf("cf-CF-1").reason], ["To Do", ["afk", "wont-do"], [], "won't do: It is there already."]);
  assert.equal(lastComment(declined), "h3. AFK factory: won't do\nIt is there already.\n\nNothing was built. Close it if you agree. If not, remove the {{wont-do}} label, and the factory will build it as written without judging it again.");

  // Overruled, named, sent back after a review, and cut off after its build.
  declined.labels = ["afk"];
  const pinned = jira.add("CF-2", { labels: [] });
  assert.equal(await named(["cf-CF-2"], agent), 0);
  pinned.labels = ["afk"];
  pinned.status = "To Do";
  pinned.comments.push(operator("Again."));
  const built = jira.add("CF-3");
  commit(fileOf("cf", "clone"), "agent/cf-CF-3", { "cf-CF-3.txt": "done\n" });
  gitIn(fileOf("cf", "clone"), "switch", "--quiet", "main");
  await once(one);
  assert.deepEqual([declined, pinned, built].map((t) => t.status), all(3, "Review"));
  assert.deepEqual([phases("cf-CF-2").slice(3), phases("cf-CF-3")], [["rework", "review", "brief"], ["review", "brief"]]);
});

test("an issue that someone else edited after you labelled it is refused, and today's GitHub issues stay with today's factory", async () => {
  github.repositories.set("example/cg", []);
  const issue = github.add("example/cg", 4, { editedBy: "stranger" });
  list(repository("cg", { tickets: { source: "github", repository: "example/cg" } }));
  await once(factory());
  assert.deepEqual([issue.labels.map((l) => l.name), phases("cg-GH-4")], [["afk", "afk-blocked"], []]);
  assert.match(issue.comments.at(-1)!, /^### AFK factory will not start this\nstranger edited the issue after you labelled it afk, so the agent would read text you have not approved\. /);

  const env = fs.readFileSync(GITHUB_ENV_FILE, "utf8");
  const today = path.join(HOME, "state/factory.pid");
  fs.mkdirSync(path.dirname(today), { recursive: true });
  fs.writeFileSync(today, String(process.pid));
  fs.writeFileSync(GITHUB_ENV_FILE, `${env}GITHUB_REPO=Example/CG\n`);
  await once(factory());
  fs.writeFileSync(GITHUB_ENV_FILE, env);
  fs.rmSync(today);
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(HOME, "served.json"), "utf8")).repositories, [{ name: "cg", refused: "today's factory works its ticket source, and a story has one factory" }]);
});

test("a repository with two ticket sources builds and merges the stories of both, and tells each on its own ticket", async () => {
  github.repositories.set("example/va", []);
  const [story, issue] = [jira.add("VA-1", { labels: ["afk", "afk-merge"] }), github.add("example/va", 8, { labels: ["afk", "afk-merge"].map((name) => ({ name, by: ME })) })];
  const va = repository("va", { tickets: [{ source: "jira", project: "VA" }, { source: "github", repository: "example/va" }] });
  list(va);
  const one = factory(but({ brief: (turn) => (turn.story === "va-GH-8" ? `<brief>${JSON.stringify({ ...brief, preExisting: [{ location: "notes.txt:1", defect: "It lets anyone in" }] })}</brief>` : well(turn)) }));
  await once(one);
  assert.deepEqual([stateOf("va-VA-1"), stateOf("va-GH-8")], ["review", "review"]);
  const said = issue.comments.at(-1)!;
  const filed = [...jira.tickets.values()].find((t) => t.summary.startsWith("Pre-existing defect at notes.txt:1"))!;
  assert.ok(said.includes(`1 found, and not described here, where others may read them. Filed as ${filed.key}. They are in the story's report, \`va-GH-8-report.json\`, among the repository's logs.`), said);
  assert.equal(said.includes("lets anyone in"), false);
  await once(one);
  await once(one);
  assert.deepEqual([stateOf("va-VA-1"), stateOf("va-GH-8")], ["merged", "merged"]);
  assert.match(lastComment(story), /^h3\. AFK factory: merged\n/);
  assert.match(issue.comments.at(-1)!, /^### AFK factory: merged\n/);
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(HOME, "served.json"), "utf8")).repositories, [{ name: "va", board: "repositories/va/board.json", tickets: { project: "VA", repository: "example/va" } }]);
});

test("while one of a repository's two sources cannot be read, its stories keep their place and the other's go on", async () => {
  github.repositories.set("example/vb", []);
  jira.add("VB-1");
  github.add("example/vb", 9);
  list(repository("vb", { tickets: [{ source: "jira", project: "VB" }, { source: "github", repository: "example/vb" }] }));
  const one = factory(well, { ensureImage: async () => ({ notReady: "its image did not build" }) });
  await once(one);
  assert.deepEqual([stateOf("vb-VB-1"), stateOf("vb-GH-9")], ["waiting", "waiting"]);
  const issues = github.repositories.get("example/vb")!;
  github.repositories.delete("example/vb");
  jira.add("VB-2");
  await once(one);
  assert.deepEqual(["vb-VB-1", "vb-VB-2", "vb-GH-9"].map(stateOf), ["waiting", "waiting", "waiting"]);
  assert.ok(lines.some((l) => l.startsWith("[factory] vb: could not read its stories from GitHub: ")), lines.at(-1));
  await once(factory());
  assert.deepEqual(["vb-VB-1", "vb-VB-2", "vb-GH-9"].map(stateOf), ["review", "review", "waiting"]);
  // One it started before it stopped, which it can only learn of once it can read them again.
  github.repositories.set("example/vb", issues);
  const cut = github.add("example/vb", 10, { labels: ["afk", "afk-running"].map((name) => ({ name, by: ME })), assignees: [ME] });
  const restored = github.repositories.get("example/vb")!;
  github.repositories.delete("example/vb");
  const two = factory();
  await once(two);
  assert.equal(stateOf("vb-GH-10"), undefined);
  github.repositories.set("example/vb", restored);
  await once(two);
  assert.deepEqual([stateOf("vb-GH-9"), stateOf("vb-GH-10")], ["review", "review"]);
  assert.match(cut.comments[0], /was interrupted/);
});

test("a planner that fails or a network that is not ready stops its own repository alone, and both are tried again", async () => {
  list(repository("ch"), repository("ci"), repository("cj"));
  const tickets = ["CH-1", "CI-1", "CJ-1"].map((key) => jira.add(key));
  let faulty = true;
  const idle: Record<string, boolean[]> = {};
  const one = factory((turn) => {
    if (faulty && turn.phase === "plan" && turn.story === "ch") throw new Error("the agent went away");
    return well(turn);
  }, {
    ensureNetwork: async ({ name }, isIdle) => {
      (idle[name] ??= []).push(isIdle);
      return faulty && name === "ci" ? { notReady: "its gateway is exited" } : { name, env: {} };
    },
  }, { limit: 3 });
  await once(one);
  assert.deepEqual(tickets.map((t) => t.status), ["To Do", "To Do", "Review"]);
  assert.ok(lines.includes("[factory] ch: its round failed, and is tried again at the next poll: the agent went away"));
  assert.deepEqual([entryOf("ci-CI-1").state, entryOf("ci-CI-1").reason], ["waiting", "its gateway is exited"]);
  faulty = false;
  await once(one);
  assert.deepEqual(tickets.map((t) => t.status), all(3, "Review"));

  // A gateway is only replaced while none of its repository's stories run.
  let go = false;
  jira.add("CJ-2");
  const busy = factory(but({ implement: async (turn) => (await until(() => go), well(turn)) }), { ensureNetwork: async ({ name }, isIdle) => ((idle[name] ??= []).push(isIdle), { name, env: {} }) });
  idle.cj = [];
  busy.poll();
  await until(() => phases("cj-CJ-2").length === 1);
  await pollUntil(busy, () => idle.cj.length >= 2);
  go = true;
  await busy.settled();
  assert.deepEqual([idle.cj[0], idle.cj.at(-1)], [true, false]);
});

test("a factory that cannot read which stories it was working on starts none until it can", async () => {
  list(repository("ck"));
  const [cutOff, next] = [jira.add("CK-1", { status: "In Progress", labels: ["afk", "afk-running"], assignee: ME }), jira.add("CK-2")];
  const one = factory();
  jira.refuses = (said) => said.includes("labels = afk-running");
  await once(one);
  jira.refuses = () => false;
  assert.deepEqual([cutOff.status, next.status], ["In Progress", "To Do"]);
  assert.ok(lines.some((line) => line.startsWith("[factory] ck: could not read the interrupted stories from Jira: ")));
  await once(one);
  assert.deepEqual([cutOff.status, next.status], ["Review", "Review"]);
});

test("the board follows what you do with a story yourself: a merge by hand settles it, and one that leaves the queue is gone", async () => {
  const cl = repository("cl");
  list(cl);
  const [merged, leaves] = [jira.add("CL-1"), jira.add("CL-2")];
  const one = factory(well, {}, { limit: 1 });
  await once(one);
  assert.deepEqual([stateOf("cl-CL-1"), stateOf("cl-CL-2")], ["review", "waiting"]);
  gitIn(cl.checkout, "merge", "--quiet", "--no-ff", "-m", "Merge branch 'agent/cl-CL-1'", "agent/cl-CL-1");
  leaves.labels = [];
  await once(one);
  const entry = entryOf("cl-CL-1");
  assert.deepEqual([entry.state, entry.by, entry.sha, stateOf("cl-CL-2")], ["merged", "operator", gitIn(cl.checkout, "rev-parse", "main").trim(), undefined]);
  assert.deepEqual([merged.status, merged.labels, leaves.status], ["Review", ["afk", "afk-merged"], "To Do"]);
});
