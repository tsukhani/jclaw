// One story's path, from its claim to the branch that waits for a review, and what is left of it when it is cut off.
import { HOME } from "./check-home.ts";
import assert from "node:assert/strict";
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import { test } from "node:test";
import { FOUND_LABEL } from "../brief.ts";
import { POINT, boardOf, boxes, brief, but, factory, fileOf, github, jira, killed, lastComment, list, once, openBox, phases, points, report, repository, ruling, seen, stands, stateOf, stopping, until, well, type Agent, type Turn } from "./check-factory.ts";
import { commit, gitIn } from "./check-repo.ts";
import type { ReviewPoint } from "./contract.ts";
import type { Parts } from "./loop.ts";
import { UNLISTED } from "./review.ts";
import { fitting } from "./story.ts";

const operator = (body: string) => ({ author: { displayName: "Operator" }, body });
const pointsIn = (turn: Turn): string[] => (turn.values.POINTS === "None." ? [] : turn.values.POINTS.split("\n").map((line) => JSON.parse(line).point));

test("a story goes from To Do to a branch that waits for review, and its ticket, report and board say so", async () => {
  const aa = repository("aa");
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

h4. (!) Read these first
* {{.devcontainer/setup.sh}}
A file listed here can run on your machine, instruct later agents or decide what an agent may do. Read each one line by line before you run the commands below. The factory does not merge this branch.

Local branch {{agent/aa-AA-1}} in the checkout of this comment's author, not pushed. It waits there until you land it. The rebase makes its commits yours:
* {{git rebase --force-rebase main agent/aa-AA-1}}
* {{git switch main}}
* {{git merge --no-ff -m "Merge branch 'agent/aa-AA-1'" agent/aa-AA-1}}
Model: claude-opus-5-5.
Built plain because: The ticket says it all.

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
  assert.deepEqual([name, harness.pid, harness.main, stories[0].summary, stories[0].logs], ["aa", process.pid, gitIn(aa.checkout, "rev-parse", "main").trim(), ticket.summary, ["aa-AA-1-report.json"]]);
  const { updatedAt: _, ...served } = JSON.parse(fs.readFileSync(path.join(HOME, "served.json"), "utf8"));
  assert.deepEqual(served, { schema: 1, repositories: [{ name: "aa", board: "repositories/aa/board.json", tickets: { project: "AA" } }] });
});

// BMAD as its installer leaves it in the operator's checkout, which git ignores there.
const withBmad = (name: string) => {
  const listed = repository(name);
  commit(listed.checkout, "main", { ".gitignore": "junit.xml\n_bmad/\n_bmad-output/\n.claude/skills/\n" });
  const files = { "_bmad/_config/manifest.yaml": "installation:\n  version: 6.12.0\n", "_bmad/scripts/render_skill.py": "", "_bmad/render/old.md": "", "_bmad/custom/bmad-build-auto.user.toml": "mine", ".claude/skills/bmad-build-auto/SKILL.md": "skill", ".claude/skills/mine/SKILL.md": "" };
  for (const [file, text] of Object.entries(files)) {
    fs.mkdirSync(path.dirname(path.join(listed.checkout, file)), { recursive: true });
    fs.writeFileSync(path.join(listed.checkout, file), text);
  }
  return listed;
};
const SPEC = "_bmad-output/implementation-artifacts/spec-1.md";
const specs = (folder: string, status: string, more = "") => {
  fs.mkdirSync(path.join(folder, path.dirname(SPEC)), { recursive: true });
  fs.writeFileSync(path.join(folder, SPEC), `---\nstatus: ${status}\n---\n\n# Story\n${more}`);
};
const LOGGED = "\n## Review Triage Log\n\n### 2027-01-01 — Review pass\n- findings:\n  - `[low]` `[reject]` (edge) A name is unclear — the code names it so\n";

test("a story labelled bmad, or that the planner gives to BMAD, is specced and then built from its spec by the checkout's BMAD", async () => {
  list(withBmad("ta"));
  const [labelled, judged] = [jira.add("TA-1", { labels: ["afk", "bmad"] }), jira.add("TA-2")];
  const installed: string[][] = [];
  const agent = but({
    plan: () => `<plan>${JSON.stringify({ "ta-TA-1": { files: ["a"], bmad: false, why: "Clear." }, "ta-TA-2": { files: ["b"], bmad: true, why: "The shape is left open." } })}</plan>`,
    spec: ({ folder }) => {
      const there = (dir: string) => fs.readdirSync(path.join(folder, dir)).sort();
      installed.push([...there("_bmad"), ...there("_bmad/custom"), ...there(".claude/skills")], [fs.readFileSync(path.join(folder, "_bmad/custom/bmad-build-auto.user.toml"), "utf8")]);
      specs(folder, "ready-for-dev");
      return "";
    },
    build: ({ folder, story, commit }) => {
      commit({ [`${story}.txt`]: "done\n" });
      specs(folder, "done", LOGGED);
      return points(POINT);
    },
  });
  await once(factory(agent));
  assert.deepEqual([labelled.status, judged.status, judged.labels], ["Review", "Review", ["afk", "bmad", "afk-review"]]);
  assert.deepEqual([phases("ta-TA-1"), phases("ta-TA-2")], [["spec", "build", "review", "brief"], ["spec", "build", "review", "brief"]]);
  assert.deepEqual(installed[0], ["_config", "custom", "scripts", "bmad-build-auto.user.toml", "bmad-build-auto"]);
  assert.match(installed[1][0], /^\[workflow\]\npersistent_facts = \["This run is one phase of a software factory\./);
  assert.equal(seen.find((t) => t.phase === "build" && t.story === "ta-TA-1")!.values.SPEC, SPEC);
  assert.ok(lastComment(labelled).includes("\nBuilt by BMAD 6.12.0 because: labelled bmad\nIts spec, with what its own review found, is {{ta-TA-1-spec.md}} among the repository's logs.\n"), lastComment(labelled));
  assert.ok(lastComment(judged).includes("\nBuilt by BMAD 6.12.0 because: The shape is left open.\nIts spec, "));
  assert.match(fs.readFileSync(fileOf("ta", "logs/ta-TA-1-spec.md"), "utf8"), /^---\nstatus: done\n---/);
  // The spec's log is held against the list its builder gave.
  assert.deepEqual(report("ta-TA-1").review!.standing, [POINT]);
  // A rework is done plain, and what built the story first is still said.
  labelled.status = "To Do";
  labelled.comments.push(operator("Rename it."));
  await once(factory(agent));
  assert.deepEqual([labelled.status, phases("ta-TA-1").slice(4)], ["Review", ["rework", "review", "brief"]]);
  assert.ok(lastComment(labelled).includes("\nBuilt by BMAD.\nIts spec, with what its own review found, is {{ta-TA-1-spec.md}} among the repository's logs.\nReworked after your review.\n"), lastComment(labelled));
});

test("a story that was built plain, and only labelled bmad for its rework, is not said to be BMAD's", async () => {
  list(withBmad("te"));
  const ticket = jira.add("TE-1");
  await once(factory());
  ticket.status = "To Do";
  ticket.labels = ["afk", "bmad"];
  ticket.comments.push(operator("Rename it."));
  await once(factory());
  assert.equal(ticket.status, "Review");
  assert.ok(lastComment(ticket).includes("\nBuilt plain.\nReworked after your review.\n"), lastComment(ticket));
});

test("BMAD that stops, at the spec or in its build, stops the story, and its ticket has the reason or its questions", async () => {
  list(withBmad("tb"));
  const stopped = async (agent: Partial<Record<"spec" | "build", Agent>>) => {
    const ticket = jira.add(`TB-${jira.tickets.size}`, { labels: ["afk", "bmad"] });
    await once(factory(but({ spec: ({ folder }) => (specs(folder, "ready-for-dev"), ""), ...agent })));
    assert.deepEqual([ticket.status, ticket.labels], ["In Progress", ["afk", "bmad", "afk-blocked"]]);
    return lastComment(ticket).match(/in the factory's clone\. ([\s\S]*?)\n\nTimings: /)![1];
  };
  const asks = "\n## Auto Run Result\n\nBlocking condition: which of two dates?\n";
  assert.equal(await stopped({ spec: ({ folder }) => (specs(folder, "blocked", asks), "") }), "BMAD stopped at the spec (blocked):\nBlocking condition: which of two dates?");
  assert.equal(await stopped({ spec: () => "" }), "BMAD wrote no spec");
  assert.equal(await stopped({ build: ({ folder }) => (specs(folder, "blocked", asks), "<promise>COMPLETE</promise>") }), "BMAD stopped building (blocked):\nBlocking condition: which of two dates?");
  assert.equal(await stopped({ build: ({ folder }) => (specs(folder, "in-progress", asks), "") }), "BMAD stopped building (in-progress):\nThe build agent's run ended before BMAD finished, so it recorded no reason; its commits stay on the branch.");
  assert.equal(await stopped({ build: ({ folder }) => (specs(folder, "done"), points()) }), "the BMAD build made no commits");
});

test("what the gate finds goes back to the builder twice, and then the story stops and its ticket names the test", async () => {
  list(repository("bb"));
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

test("a repair round that changes an existing test is named on the ticket, and the factory does not merge the story", async () => {
  const rt = repository("rt");
  list(rt);
  commit(rt.checkout, "main", { "test/limits.txt": "under 900 ms\n", "test/names.txt": "one\n" });
  const labels = ["afk", "afk-merge"];
  const [loosened, added] = [jira.add("RT-1", { labels }), jira.add("RT-2", { labels })];
  const agent = but({
    implement: ({ story, commit: make }) => (make({ [`${story}.txt`]: "done\n", "test/names.txt": `${story}\n`, broken: "" }), points()),
    "repair-1": ({ story, commit: make }) => (make({ broken: null, [story === "rt-RT-1" ? "test/limits.txt" : "test/new.txt"]: "any time\n" }), ""),
  });
  await once(factory(agent));
  assert.deepEqual([report("rt-RT-1").repairedTests, report("rt-RT-2").repairedTests], [["test/limits.txt"], []]);
  assert.ok(lastComment(loosened).includes(`
Model: claude-opus-5-5.
Built plain because: The ticket says it all.

h4. (!) Tests changed after the factory's checks failed
* {{test/limits.txt}}
{{main}} already had these tests, and the agent changed them to fix a failed check. Look at whether each still fails when it should. The factory does not merge this branch.

It does it.
`), lastComment(loosened));
  assert.doesNotMatch(lastComment(added), /Tests changed after/);

  await once(factory(agent));
  assert.deepEqual([loosened.labels, stateOf("rt-RT-1"), stateOf("rt-RT-2")], [["afk", "afk-review"], "refused", "merged"]);
  assert.match(lastComment(loosened), /^h3\. AFK factory: not merged\nthe agent changed existing tests after the factory's checks failed, which a human must read first: test\/limits\.txt\.\n/);
});

test("a repair round's change to a test still counts when the round was cut off, and after a rework", async () => {
  const ru = repository("ru");
  list(ru);
  commit(ru.checkout, "main", { "test/limits.txt": "under 900 ms\n", "test/names.txt": "one\n" });
  const ticket = jira.add("RU-1");
  const implement: Agent = ({ commit: make }) => (make({ "ru.txt": "done\n", broken: "" }), points());
  let cut = false;
  factory(but({
    implement,
    "repair-1": ({ commit: make }) => {
      make({ broken: null, "test/limits.txt": "any time\n" });
      cut = true;
      return killed();
    },
  })).poll();
  await until(() => cut);
  // The second reviewer's own change to a test is no repair round's.
  await once(factory(but({ review: ({ commit: make }) => (make({ "test/names.txt": "two\n" }), ruling()) })));
  assert.deepEqual([phases("ru-RU-1"), report("ru-RU-1").repairedTests], [["implement", "repair-1", "review", "brief"], ["test/limits.txt"]]);

  ticket.status = "To Do";
  ticket.comments.push(operator("Say when it is done."));
  await once(factory(but({ rework: ({ commit: make }) => (make({ "ru.txt": "done at noon\n" }), points()) })));
  assert.deepEqual([phases("ru-RU-1").slice(4), report("ru-RU-1").repairedTests], [["rework", "review", "brief"], ["test/limits.txt"]]);
});

test("a story stopped after its build goes on with it: the builder's list is kept, and a cut-off review's commit can be a fix", async () => {
  list(repository("kk"));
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
  list(repository("ll"));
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
  list(repository("mm"));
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
  ticket.comments.push(operator("Check the date."));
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
  const nn = repository("nn");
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
  const stop = stopping(agent, (command, branch, at) => command.includes("tests.sh") && branch.startsWith("agent/") && gitIn((folder = at), "branch", "--show-current") === "");
  factory(agent, stop).poll();
  await until(() => stop.stopped);
  // What a command of the repository's left there while the base was checked out.
  fs.writeFileSync(path.join(folder, "notes.txt"), "written by a test\n");

  await once(factory(agent));
  assert.deepEqual(phases("nn-NN-1"), ["implement", "repair-1", "review", "brief"]);
  assert.equal(jira.ticket("NN-1").status, "Review");
  assert.equal(gitIn(nn.checkout, "diff", "--name-only", "main...agent/nn-NN-1"), "nn-NN-1.txt\n");
});

test("work the agent did not commit is no part of the branch, so it goes back; what the tests write is not the agent's", async () => {
  list(repository("oo", { tests: [{ name: "tests", run: "sh tests.sh && echo more >> notes.txt", reports: "junit.xml" }] }));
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
  assert.match(seen.find((t) => t.story === "oo-OO-1" && t.phase === "repair-1")!.asked, /these tracked files have changes that are in no commit, so commit or discard them: oo\.txt"/);
  assert.equal(ticket.status, "Review");
  // Sandcastle keeps a folder that has changes, and the story's next run would refuse them.
  assert.equal(fs.existsSync(fileOf("oo", "clone/.sandcastle/worktrees/agent-oo-OO-1")), false);
});

test("a review that leaves the gate red, and a brief that commits, stop the story", async () => {
  list(repository("pp"));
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

test("a model that is overloaded puts the story back in the queue, to be tried again later", async () => {
  list(repository("tt"));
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
  list(repository("uu", { tickets: { source: "github", repository: "example/uu" } }));
  await once(factory(but({ brief: () => `<brief>${JSON.stringify({ ...brief, preExisting: [{ location: "notes.txt:1", defect: "It lets anyone in" }] })}</brief>` })));
  const said = issue.comments.at(-1)!;
  assert.match(said, /^### AFK factory: ready for review\n/);
  assert.ok(said.includes("1 found, and not described here, where others may read them. They are in the story's report, `uu-GH-7-report.json`, among the repository's logs."));
  assert.equal(said.includes("lets anyone in"), false);
  assert.ok(said.includes("-m \"Closes #7\""));
});


test("a rework that gave up starts again with the comment written since, and one that was only cut off is not repeated", async () => {
  list(repository("ad"));
  const ticket = jira.add("AD-1");
  await once(factory());
  ticket.status = "To Do";
  ticket.comments.push(operator("Check the date."));
  const asked: string[] = [];
  const reworks: Agent = ({ values, commit }) => {
    asked.push(values.FEEDBACK);
    commit(asked.length === 1 ? { broken: "" } : { broken: null });
    return points();
  };
  await once(factory(but({ rework: reworks })));
  assert.deepEqual([ticket.labels, phases("ad-AD-1").slice(3)], [["afk", "afk-blocked"], ["rework", "repair-1", "repair-2"]]);

  ticket.labels = ["afk"];
  ticket.comments.push(operator("No file may be called broken."));
  let cut = false;
  factory(but({ rework: reworks, review: () => ((cut = true), killed()) })).poll();
  await until(() => cut);
  await once(factory(but({ rework: reworks })));
  assert.deepEqual(asked, ["Operator: Check the date.", "Operator: Check the date.\n\nOperator: No file may be called broken."]);
  assert.deepEqual(phases("ad-AD-1").slice(6), ["rework", "review", "review", "brief"]);
  assert.equal(ticket.status, "Review");
});

test("a story whose ticket cannot be written halfway through its start goes back to the queue once it can", async () => {
  list(repository("ae"));
  const ticket = jira.add("AE-1");
  const one = factory();
  jira.refuses = (said) => said.startsWith("AE-1 +");
  await once(one);
  jira.refuses = () => false;
  assert.deepEqual([ticket.status, ticket.labels, stateOf("ae-AE-1")], ["In Progress", ["afk"], "blocked"]);
  await once(one);
  assert.deepEqual([ticket.status, ticket.labels, stateOf("ae-AE-1")], ["Review", ["afk", "afk-review"], "review"]);
});

test("a story taken through its epic's label gets its own", async () => {
  list(repository("ag"));
  jira.add("AG-9", { type: "Epic" });
  const ticket = jira.add("AG-1", { labels: [], epic: "AG-9" });
  await once(factory());
  assert.deepEqual([ticket.status, ticket.labels], ["Review", ["afk", "afk-review"]]);
});

test("a branch with a merge commit goes back to be rebased, and the branch offered before is replaced in the checkout", async () => {
  const ah = repository("ah");
  list(ah);
  const ticket = jira.add("AH-1");
  const merge = ({ folder, commit }: Turn) => {
    commit({ "ah.txt": "done\n" });
    gitIn(folder, "switch", "--quiet", "--detach", "HEAD~1");
    const side = commit({ "side.txt": "done\n" });
    gitIn(folder, "switch", "--quiet", "-");
    gitIn(folder, "merge", "--quiet", "--no-ff", "-m", "take the side in", side);
    return points();
  };
  const rebase = ({ folder }: Turn) => (gitIn(folder, "rebase", "--quiet", "main"), "");
  await once(factory(but({ implement: merge, "repair-1": rebase })));
  assert.deepEqual(phases("ah-AH-1"), ["implement", "repair-1", "review", "brief"]);
  assert.match(seen.find((t) => t.story === "ah-AH-1" && t.phase === "repair-1")!.asked, /"the branch holds merge commits \([0-9a-f]{7,}\), and the rebase before a merge leaves those out with every change made in them: rebase it onto main, so that each change is in an ordinary commit"/);
  const offered = () => gitIn(ah.checkout, "rev-parse", "agent/ah-AH-1").trim();
  const first = offered();
  assert.deepEqual([ticket.status, gitIn(ah.checkout, "log", "--merges", "--format=%s", "main..agent/ah-AH-1")], ["Review", ""]);

  const again = (...comments: string[]) => {
    ticket.status = "To Do";
    ticket.labels = ["afk"];
    ticket.comments.push(...comments.map(operator));
  };
  const amended = but({ rework: ({ folder }) => (gitIn(folder, "commit", "--quiet", "--amend", "-m", `amended ${seen.length}`), points()) });
  again("Say it better.");
  await once(factory(amended));
  assert.deepEqual([ticket.status, offered() === first, offered()], ["Review", false, report("ah-AH-1").head]);
  // What the operator put on the branch is not the factory's to replace.
  gitIn(ah.checkout, "switch", "--quiet", "agent/ah-AH-1");
  gitIn(ah.checkout, "commit", "--quiet", "--allow-empty", "-m", "mine");
  gitIn(ah.checkout, "switch", "--quiet", "main");
  const mine = offered();
  again("And better.");
  await once(factory(amended));
  assert.deepEqual([ticket.labels, offered()], [["afk", "afk-blocked"], mine]);
  const why = () => lastComment(ticket).split("\n")[1];
  assert.equal(why(), "Branch {{agent/ah-AH-1}}, in the factory's clone. agent/ah-AH-1 in your checkout holds commits that are not the factory's, and it would replace them: merge the branch yourself, or delete it there and send the story back");
  // Told once the planner has read it, and before anything is built.
  const built = seen.length;
  gitIn(ah.checkout, "branch", "--quiet", "--force", "agent/ah-AH-1", report("ah-AH-1").head!);
  gitIn(ah.checkout, "switch", "--quiet", "agent/ah-AH-1");
  again("And better still.");
  await once(factory(amended));
  const held = `Branch {{agent/ah-AH-1}}, in the factory's clone. agent/ah-AH-1 is checked out in ${fs.realpathSync(ah.checkout)}, and git replaces no branch that is: switch to another branch there, then send the story back`;
  assert.deepEqual([ticket.labels, why(), seen.slice(built).map((t) => t.phase)], [["afk", "afk-blocked"], held, ["plan"]]);
  // One that stopped on a conflict is on no branch, and git still refuses to replace it.
  commit(ah.checkout, "main", { "ah.txt": "mine\n" });
  gitIn(ah.checkout, "switch", "--quiet", "agent/ah-AH-1");
  assert.throws(() => gitIn(ah.checkout, "rebase", "--quiet", "main"));
  const turns = seen.length;
  again("And better still.");
  await once(factory(amended));
  assert.deepEqual([ticket.labels, why(), seen.slice(turns).map((t) => t.phase)], [["afk", "afk-blocked"], held, ["plan"]]);
  gitIn(ah.checkout, "rebase", "--abort");
  gitIn(ah.checkout, "switch", "--quiet", "main");
  gitIn(ah.checkout, "reset", "--quiet", "--hard", "HEAD~1");
  again("And better still.");
  await once(factory(amended));
  assert.equal(ticket.status, "Review");
});

test("what the review leaves in no commit goes back to it once, and is then no part of the story", async () => {
  list(repository("ai"));
  const [commits, leaves] = [jira.add("AI-1"), jira.add("AI-2")];
  const agent = but({
    review: ({ story, folder, asked, commit }) => {
      if (!asked.startsWith("On your branch")) fs.writeFileSync(path.join(folder, `${story}.txt`), "better\n");
      else if (story === "ai-AI-1") commit({});
      return ruling();
    },
  });
  await once(factory(agent));
  const said = seen.filter((t) => t.phase === "review" && t.story === "ai-AI-1").at(-1)!.asked;
  assert.equal(said, "On your branch these tracked files have changes that are in no commit, so commit or discard them: ai-AI-1.txt. Then output <promise>COMPLETE</promise>.");
  assert.deepEqual([phases("ai-AI-1"), phases("ai-AI-2")], Array(2).fill(["implement", "review", "review", "brief"]));
  const clone = fileOf("ai", "clone");
  assert.deepEqual(["AI-1", "AI-2"].map((k) => gitIn(clone, "show", `agent/ai-${k}:ai-${k}.txt`)), ["better\n", "done\n"]);
  assert.equal(commits.status, "Review");
  assert.match(lastComment(commits), /\* Timings: implement \d+s, gate-1 \d+s, review \d+s, gate-review \d+s, brief /);
  // Its next run finds its folder clean.
  leaves.status = "To Do";
  leaves.comments.push(operator("Again."));
  await once(factory(but({ rework: ({ commit }) => (commit({ "ai.txt": "again\n" }), points()) })));
  assert.deepEqual([leaves.status, phases("ai-AI-2").slice(4)], ["Review", ["rework", "review", "brief"]]);
});

test("what the repository's own commands write in tracked files is never the story's, whenever the factory stops", async () => {
  const writes = (what: string) => `echo ${what} >> notes.txt`;
  // Setup fails on what an earlier one left, as an install does with a lock file that does not fit.
  list(repository("aj", { setup: `git diff --quiet && ${writes("setup")}`, tests: [{ name: "tests", run: `sh tests.sh && ${writes("tests")}`, reports: "junit.xml" }] }));
  const ticket = jira.add("AJ-1");
  const folder = fileOf("aj", "clone/.sandcastle/worktrees/agent-aj-AJ-1");
  const changed = () => gitIn(folder, "diff", "--name-only");
  // First in the setup of its container, before there is a commit to keep, and then in the gate.
  for (const at of ["echo setup", "tests.sh"]) {
    const stop = stopping(well, (command) => command.includes(at));
    factory(well, stop).poll();
    await until(() => stop.stopped);
    assert.equal(changed(), "notes.txt\n");
  }
  await once(factory());
  assert.deepEqual([ticket.status, phases("aj-AJ-1")], ["Review", ["implement", "review", "brief"]]);
  assert.equal(gitIn(fileOf("aj", "clone"), "diff", "--name-only", "main...agent/aj-AJ-1"), "aj-AJ-1.txt\n");
});

test("what an agent that was cut off left in no commit is for a human, and the ticket names it", async () => {
  list(repository("ak"));
  const ticket = jira.add("AK-1");
  let folder = "";
  factory(but({
    implement: (turn) => {
      turn.commit({ "ak.txt": "done\n" });
      fs.writeFileSync(path.join(turn.folder, "ak.txt"), "half\n");
      folder = turn.folder;
      return killed();
    },
  })).poll();
  await until(() => folder !== "");
  await once(factory());
  assert.deepEqual([ticket.labels, phases("ak-AK-1")], [["afk", "afk-blocked"], ["implement"]]);
  assert.match(lastComment(ticket), /an earlier run left uncommitted changes to ak\.txt in ~?\/.*agent-ak-AK-1: commit or discard them, then try again\n/);
  assert.equal(fs.readFileSync(path.join(folder, "ak.txt"), "utf8"), "half\n");
});

test("a story that cannot be worked stops with the reason on its ticket", async () => {
  list(repository("al"));
  const reworked = (key: string, ...comments: string[]) => jira.add(key, { comments: [{ author: { displayName: "Factory" }, body: "h3. AFK factory: ready for review\n" }, ...comments.map(operator)] });
  const [silent, theirs, idle] = [reworked("AL-1"), reworked("AL-2", "Again."), jira.add("AL-3")];
  await once(factory(but({ implement: () => points() }), {}, { limit: 3 }));
  const reasons = [silent, theirs, idle].map((t) => lastComment(t).split("\n")[1].replace(/^Branch \S+ in the factory's clone\. /, ""));
  assert.deepEqual(reasons, [
    "it came back from review without a comment: say in a comment what to change, then send it back",
    "agent/al-AL-2 is not in the factory's clone, so another developer's factory built it: assign the story to them",
    "the implementer made no commits",
  ]);
  assert.deepEqual([silent, theirs, idle].map((t) => t.labels), Array(3).fill(["afk", "afk-blocked"]));
});

test("a container whose setup fails is closed, and its story stops with what setup said", async () => {
  list(repository("am", { setup: "echo no such package; exit 3" }));
  const ticket = jira.add("AM-1");
  boxes.length = 0;
  await once(factory());
  assert.deepEqual(boxes.filter((b) => b.startsWith("agent/")), ["agent/am-AM-1 opened", "agent/am-AM-1 closed"]);
  assert.match(lastComment(ticket), /setup failed with exit code 3:\nno such package\n/);
});

test("a story whose first setup runs out of the container's memory says so on its ticket, with the limit to raise", async () => {
  const ay = repository("ay", { setup: "sh setup.sh", limits: { memoryGb: 2, cpus: 1, commandMinutes: 1 } });
  list(ay);
  commit(ay.checkout, "main", { "setup.sh": "echo unpacking; touch ended; exit 137\n", ".gitignore": "junit.xml\nended\n" });
  const ticket = jira.add("AY-1");
  // This machine keeps no count of the processes it ended for want of memory, as a container does.
  const counting: Parts["openBox"] = async (...asked) => {
    const box = await openBox(well)(...asked);
    const exec: typeof box.exec = (command, options) => box.exec(command.includes("memory.events") ? "echo oom_kill $(ls ended | wc -l)" : command, options);
    return { ...box, exec };
  };
  await once(factory(well, { openBox: counting }));
  assert.deepEqual([ticket.labels, phases("ay-AY-1"), stateOf("ay-AY-1")], [["afk", "afk-blocked"], [], "blocked"]);
  assert.equal(lastComment(ticket).split("\n\nTimings: ")[0], `h3. AFK factory gave up
Branch {{agent/ay-AY-1}}, in the factory's clone. the container ran out of its 2 GB of memory while "sh setup.sh" ran, so what it shows is not the story's doing. Raise limits.memoryGb in .software-factory.json
unpacking`);
});

test("a gate first ends what the agent left running, and then sets up again", async () => {
  const says = (what: string) => `echo ${what} >> '${path.join(HOME, "ran-ax")}'`;
  list(repository("ax", { setup: says("setup"), check: says("check") }));
  jira.add("AX-1");
  await once(factory());
  assert.equal(stateOf("ax-AX-1"), "review");
  assert.deepEqual(fs.readFileSync(path.join(HOME, "ran-ax"), "utf8").trim().split("\n").slice(0, 4), ["setup", "ended what was left", "setup", "check"]);
});

test("a brief that cannot be read is asked for once more, and one that still cannot leaves the branch to be read alone", async () => {
  list(repository("an"));
  const [second, never] = [jira.add("AN-1"), jira.add("AN-2")];
  await once(factory(but({ brief: ({ story, asked }) => (story === "an-AN-1" && asked.startsWith("Your <brief>") ? `<brief>${JSON.stringify(brief)}</brief>` : "<brief>{</brief>") })));
  assert.deepEqual([phases("an-AN-1").slice(2), phases("an-AN-2").slice(2)], Array(2).fill(["brief", "brief"]));
  assert.ok(lastComment(second).includes("\nIt does it.\n"));
  assert.ok(lastComment(never).includes("\nThe agent's brief did not validate; see the run log.\n"));
  assert.deepEqual([second.status, never.status], ["Review", "Review"]);
});

test("the third overload in a row stops the story, and a lesson of one story is told to the next", async () => {
  list(repository("ao"));
  const ticket = jira.add("AO-1");
  const one = factory(but({
    implement: ({ story }) => {
      fs.writeFileSync(fileOf("ao", `logs/${story}-implement.log`), "--- Run started: now\nAPI Error: Repeated 529 Overloaded errors\n");
      throw new Error("the agent ended with exit code 1");
    },
  }));
  const waits = fileOf("ao", "state/overloads.json");
  for (let i = 0; i < 3; i++) {
    if (i > 0) fs.writeFileSync(waits, fs.readFileSync(waits, "utf8").replace(/"until": "[^"]+"/, '"until": "2020-01-01T00:00:00.000Z"'));
    await once(one);
  }
  assert.deepEqual([ticket.labels, phases("ao-AO-1").length], [["afk", "afk-blocked"], 3]);
  assert.match(lastComment(ticket), /the model API was overloaded on 3 consecutive tries, the last in the implement phase: API Error: Repeated 529 Overloaded errors\n/);

  fs.writeFileSync(fileOf("ao", "state/lessons.md"), "- Check every date.\n");
  jira.add("AO-2");
  await once(factory());
  assert.equal(seen.find((t) => t.story === "ao-AO-2")!.values.LESSONS, "- Check every date.");
});

test("an agent may say nothing for longer than the repository's longest command runs, and for 20 minutes at least", async () => {
  list(repository("ap", { limits: { memoryGb: 4, cpus: 2, commandMinutes: 15 } }), repository("aq", { limits: { memoryGb: 4, cpus: 2, commandMinutes: 16 } }));
  jira.add("AP-1");
  jira.add("AQ-1");
  await once(factory());
  const idles = (story: string) => new Set(seen.filter((t) => t.story === story).map((t) => t.idle));
  assert.deepEqual([idles("ap-AP-1"), idles("aq-AQ-1")], [new Set([1200]), new Set([1260])]);
});

test("a comment names no home folder and is never longer than a ticket takes", () => {
  assert.equal(fitting(`in ${path.join(os.homedir(), "clone")}.`), "in ~/clone.");
  assert.equal(fitting("a".repeat(32_000)), "a".repeat(32_000));
  assert.equal(fitting("a".repeat(32_001)), `${"a".repeat(32_000)}\n\nCut here, since a ticket takes no longer comment.`);
});
