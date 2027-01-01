// What becomes of a story labelled `afk-merge`: when it lands, what waits, and what is never merged.
import { HOME } from "./check-home.ts";
import assert from "node:assert/strict";
import * as fs from "node:fs";
import * as path from "node:path";
import { test } from "node:test";
import { POINT, TESTS, boxes, but, entryOf, factory, fileOf, github, image, jira, lastComment, lines, list, named, once, points, pollUntil, report, repository, stateOf, stopping, until, well, type Listed } from "./check-factory.ts";
import { commit, gitIn } from "./check-repo.ts";
import type { Image, NotReady } from "./contract.ts";

const labels = ["afk", "afk-merge"];
const LANDED = [...labels, "afk-merged"];
const WAITS = [...labels, "afk-review"];
const REFUSED = ["afk", "afk-review"];
const mainOf = ({ checkout }: Listed, branch = "main") => gitIn(checkout, "rev-parse", branch).trim();
const reasonOf = (ticket: { comments: { body: string }[] }) => ticket.comments.at(-1)!.body.match(/^h3\. AFK factory: not merged\n(.*)\.\n/)?.[1];

test("an afk-merge story lands on the checkout's base branch, is gated again when that has moved, and runs the operator's command", async () => {
  const qq = repository("qq", {}, { afterMerge: "git log -1 --format=%s > ../after-merge" });
  list(qq);
  const one = factory();
  const first = jira.add("QQ-1", { labels });
  await once(one);
  assert.equal(first.status, "Review");
  // It has the label already.
  assert.match(lastComment(first), /\nIt has \{\{afk-merge\}\}: the factory merges it, or says here why not\. Model: /);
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

test("while the operator's check before a merge says no, nothing is merged and the ticket says why, once", async () => {
  github.repositories.set("example/bg", []);
  const bg = repository("bg", { tickets: [{ source: "jira", project: "BG" }, { source: "github", repository: "example/bg" }] }, { beforeMerge: "cat ../red && exit 1 || true" });
  list(bg);
  const red = path.join(bg.checkout, "../red");
  const ticket = jira.add("BG-1", { labels });
  const issue = github.add("example/bg", 2, { labels: labels.map((name) => ({ name, by: "operator" })) });
  const one = factory(well, {}, { limit: 2 });
  await once(one);
  fs.writeFileSync(red, "build 4 is red\n");
  const [before, said] = [mainOf(bg), [ticket, issue].map((t) => t.comments.length)];
  boxes.length = 0;
  // Jira does not take the word the first time, which holds the story all the same.
  jira.refuses = (what) => what.startsWith("BG-1 comment: h3. AFK factory: waits");
  await once(one);
  jira.refuses = () => false;
  assert.deepEqual([ticket.labels, stateOf("bg-BG-1"), ticket.comments.length], [WAITS, "review", said[0]]);
  await once(one);
  await once(one);
  assert.deepEqual([mainOf(bg), boxes, ticket.labels, stateOf("bg-BG-1"), stateOf("bg-GH-2")], [before, [], WAITS, "review", "review"]);
  assert.deepEqual([ticket, issue].map((t, i) => t.comments.length - said[i]), [1, 1]);
  assert.equal(lastComment(ticket), "h3. AFK factory: waits to be merged\nThe check that runs before a merge into main does not pass: build 4 is red\n\nThe factory asks it again at each poll, and merges the story once it passes.");
  // Anyone may read an issue, and the command can say anything.
  assert.ok(issue.comments.at(-1)!.includes("does not pass: what it said is in the factory's log\n"), issue.comments.at(-1));

  fs.rmSync(red);
  await once(one);
  await once(one);
  assert.deepEqual([ticket.labels, stateOf("bg-BG-1"), stateOf("bg-GH-2")], [LANDED, "merged", "merged"]);
});

test("a merge waits as well while the operator's check cannot be asked, as with Jenkins out of reach or its script gone", async () => {
  const bh = repository("bh", {}, { beforeMerge: "[ ! -e ../away ] || { echo Nobody answers; exit $(cat ../away); }" });
  list(bh);
  const away = path.join(bh.checkout, "../away");
  const ticket = jira.add("BH-1", { labels });
  const one = factory();
  await once(one);
  const before = mainOf(bh);
  for (const code of ["2", "127"]) {
    fs.writeFileSync(away, code);
    await once(one);
    assert.deepEqual([mainOf(bh), ticket.labels, stateOf("bh-BH-1")], [before, WAITS, "review"], `exit code ${code}`);
  }
  assert.match(lastComment(ticket), /^h3\. AFK factory: waits to be merged\nThe check that runs before a merge into main does not pass: Nobody answers\n/);
  fs.rmSync(away);
  await once(one);
  assert.deepEqual([ticket.labels, stateOf("bh-BH-1")], [LANDED, "merged"]);
});

test("a merge whose second gate ends after the check has turned waits too, and leaves nothing behind", async () => {
  const red = path.join(HOME, "bf-red");
  const bf = repository("bf", { check: `[ ! -e moves.txt ] || touch ${red}` }, { beforeMerge: `[ ! -e ${red} ]` });
  list(bf);
  const ticket = jira.add("BF-1", { labels });
  const one = factory();
  await once(one);
  commit(bf.checkout, "main", { "moves.txt": "1\n" });
  const before = mainOf(bf);
  boxes.length = 0;
  await once(one);
  assert.ok(fs.existsSync(red), "the gate ran");
  assert.deepEqual([mainOf(bf), boxes.length, ticket.labels, stateOf("bf-BF-1")], [before, 2, WAITS, "review"]);
  // It printed nothing.
  assert.match(lastComment(ticket), /main does not pass: exit code 1\n/);
  assert.equal(gitIn(fileOf("bf", "clone"), "branch", "--list", "factory/land-*"), "");
});

test("a story that changes what the next image is built from is never merged unread, though no sensitive path names it", async () => {
  const rr = repository("rr");
  list(rr);
  commit(rr.checkout, "main", { ".devcontainer/devcontainer.json": '{ "build": { "dockerfile": "../Dockerfile", "context": ".." } }', Dockerfile: "FROM a\n" });
  const files: Record<string, string> = { "rr-RR-1": ".devcontainer/Dockerfile", "rr-RR-2": "Dockerfile", "rr-RR-3": ".sandcastle/.env" };
  const tickets = Object.keys(files).map((key) => jira.add(key.slice(3), { labels }));
  const before = mainOf(rr);
  const one = factory(but({ implement: ({ story, commit }) => (commit({ [files[story]]: "FROM scratch\n" }), points()) }), {}, { limit: 3 });
  await once(one);
  assert.deepEqual(tickets.map((t) => t.labels), Array(3).fill(WAITS));
  await once(one);
  assert.deepEqual([mainOf(rr), tickets.map((t) => t.labels), Object.keys(files).map(stateOf)], [before, Array(3).fill(REFUSED), Array(3).fill("refused")]);
  assert.deepEqual(tickets.map(reasonOf), Object.values(files).map((file) => `it changes files that run on your Mac once merged, which a human must read first: ${file}`));
});

test("a landing waits while its container and a running story's could take more memory than Docker has", async () => {
  list(repository("my", { limits: { memoryGb: 10, cpus: 1, commandMinutes: 1 } }));
  const lands = jira.add("MY-1");
  await once(factory());
  let go = false;
  const one = factory(but({ implement: async (turn) => (await until(() => go), well(turn)) }), { dockerMemoryGb: () => 15 });
  jira.add("MY-2");
  await pollUntil(one, () => stateOf("my-MY-2") === "running");
  lands.labels.push("afk-merge");
  let passes = 0;
  await pollUntil(one, () => ++passes > 3);
  assert.equal(stateOf("my-MY-1"), "review");
  go = true;
  await one.settled();
  await once(one);
  assert.equal(stateOf("my-MY-1"), "merged");
});

test("while an image is built, its repository's landings take no slot, and with none that builds they wait and keep their label", async () => {
  const as = repository("as");
  list(as, repository("at"));
  const [first, second, other] = ["AS-1", "AS-2", "AT-1"].map((key) => jira.add(key, { labels }));
  await once(factory(well, {}, { limit: 3 }));
  commit(as.checkout, "main", { "moves.txt": "1\n" });
  const before = mainOf(as);
  let finish = (_: Image | NotReady) => {};
  let builds = 0;
  const one = factory(well, { ensureImage: ({ name }) => (name === "at" ? Promise.resolve(image) : (builds++, new Promise((resolve) => (finish = resolve)))) });
  one.poll();
  await until(() => builds === 1 && other.labels.includes("afk-merged") && one.free() === 2);
  const later = jira.add("AT-2");
  await pollUntil(one, () => later.status === "Review" && one.free() === 2);
  assert.deepEqual([builds, first.labels, second.labels], [1, WAITS, WAITS]);

  finish({ notReady: "its image did not build" });
  await one.settled();
  assert.deepEqual([mainOf(as), first.labels, second.labels, stateOf("as-AS-1")], [before, WAITS, WAITS, "review"]);
  assert.ok(lines.includes("[factory] as: starts and merges no story: its image did not build"));
  await pollUntil(one, () => builds === 2);
  finish(image);
  await one.settled();
  // Both at once, so the second finds that main moved, and lands at the next poll.
  await pollUntil(one, () => builds === 3);
  finish(image);
  await one.settled();
  assert.deepEqual([first.labels, second.labels], [LANDED, LANDED]);
});

test("a landing that was cut off in its second gate lands at the next start", async () => {
  const au = repository("au");
  list(au);
  const ticket = jira.add("AU-1", { labels });
  await once(factory());
  commit(au.checkout, "main", { "moves.txt": "1\n" });
  const stop = stopping(well, (command, branch) => branch === "factory/land-au-AU-1" && command.includes("tests.sh"));
  factory(well, stop).poll();
  await until(() => stop.stopped);
  assert.equal(entryOf("au-AU-1").phase, "gate-merge");
  await once(factory());
  assert.deepEqual([ticket.labels, stateOf("au-AU-1")], [LANDED, "merged"]);
});

test("a landing that has to wait lands later, whatever the repository's own commands left behind", async () => {
  // A new file, which git would keep a folder for, and a change to one the repository has.
  const av = repository("av", { setup: "echo setup >> notes.txt", tests: [{ name: "tests", run: "sh tests.sh && echo new > left.txt", reports: "junit.xml" }] });
  list(av);
  const ticket = jira.add("AV-1", { labels });
  const one = factory();
  await once(one);
  commit(av.checkout, "main", { "moves.txt": "1\n" });
  const mine = path.join(av.checkout, "av-AV-1.txt");
  fs.writeFileSync(mine, "mine\n");
  await once(one);
  assert.deepEqual([ticket.labels, stateOf("av-AV-1")], [WAITS, "review"]);
  assert.match(lines.at(-1)!, /^\[factory\] av: av-AV-1 waits to be merged: your checkout's main could not fast-forward: /);
  fs.rmSync(mine);
  await once(one);
  assert.deepEqual([ticket.labels, stateOf("av-AV-1")], [LANDED, "merged"]);
  assert.equal(gitIn(av.checkout, "show", "main:notes.txt"), "one\n");
  assert.equal(gitIn(fileOf("av", "clone"), "branch", "--list", "agent/*", "factory/land-*"), "");
});

test("a merge whose ticket could not be written is told at the next poll, and is never called a failure", async () => {
  const aw = repository("aw");
  list(aw);
  const ticket = jira.add("AW-1", { labels });
  await once(factory());
  const before = mainOf(aw);
  const said = ticket.comments.length;
  jira.refuses = (what) => what.startsWith("AW-1 comment: h3. AFK factory: merged");
  await once(factory());
  jira.refuses = () => false;
  const merge = mainOf(aw);
  assert.notEqual(merge, before);
  assert.deepEqual([ticket.labels, ticket.comments.length], [WAITS, said]);
  await once(factory());
  assert.deepEqual([ticket.labels, stateOf("aw-AW-1"), mainOf(aw)], [LANDED, "merged", merge]);
  assert.ok(lastComment(ticket).startsWith(`h3. AFK factory: merged\nMerged earlier as {{${merge.slice(0, 8)}}}, in your checkout, whose main is not pushed; the factory could not finish its ticket then. `));
});

test("a merged story's labels change in one request and last, so one that the comment did not reach is still in the queue", async () => {
  const vc = repository("vc");
  list(vc);
  const ticket = jira.add("VC-1", { labels });
  await once(factory());
  const from = jira.writes.length;
  jira.refuses = (what) => what.startsWith("VC-1 +afk-merged");
  const one = factory();
  await once(one);
  const said = ticket.comments.length;
  // Tried again at each poll, and said once.
  await once(one);
  assert.equal(ticket.comments.length, said);
  jira.refuses = () => false;
  assert.deepEqual([ticket.labels, lastComment(ticket).split("\n")[0]], [WAITS, "h3. AFK factory: merged"]);
  await once(factory());
  assert.deepEqual([ticket.labels, stateOf("vc-VC-1")], [LANDED, "merged"]);
  assert.deepEqual(jira.writes.slice(from).filter((w) => !w.includes(" comment: ")), ["VC-1 +afk-merged -afk-review"]);
});

test("a repository with its own way to merge has it in each story's comment, and the line for a tracker only where it has one", async () => {
  github.repositories.set("example/vd", []);
  const landing = ["git worktree add ../{branch} {branch}", 'git -C ../{branch} commit --allow-empty -m "Merge branch \'{branch}\'" -m "{message}"', "./land {branch}"];
  list(repository("vd", { tickets: [{ source: "jira", project: "VD" }, { source: "github", repository: "example/vd" }] }, { landing }));
  const [ticket, issue] = [jira.add("VD-1"), github.add("example/vd", 2)];
  await once(factory());
  assert.ok(lastComment(ticket).includes("It waits there until you land it. In your checkout, run:\n* {{git worktree add ../agent/vd-VD-1 agent/vd-VD-1}}\n* {{./land agent/vd-VD-1}}\nOr label it"), lastComment(ticket));
  assert.ok(issue.comments.at(-1)!.includes("\n- `git -C ../agent/vd-GH-2 commit --allow-empty -m \"Merge branch 'agent/vd-GH-2'\" -m \"Closes #2\"`\n- `./land agent/vd-GH-2`\n"), issue.comments.at(-1));
});

test("a branch with a merge commit is not merged, since the rebase would leave out what only that commit changes", async () => {
  const ax = repository("ax");
  list(ax);
  const tickets = ["AX-1", "AX-2"].map((key) => jira.add(key, { labels }));
  await once(factory());
  const clone = fileOf("ax", "clone");
  const before = mainOf(ax);
  // One hides a file that a human must read, and one mends the gate, each in a merge commit alone.
  for (const [key, file] of [["ax-AX-1", ".devcontainer/Dockerfile"], ["ax-AX-2", "broken"]]) {
    const branch = `agent/${key}`;
    const tree = gitIn(clone, "rev-parse", `${branch}^{tree}`).trim();
    commit(clone, branch, { [file]: "FROM scratch\n" });
    const head = gitIn(clone, "commit-tree", tree, "-p", branch, "-p", "main", "-m", "merge main").trim();
    gitIn(clone, "switch", "--quiet", "main");
    gitIn(clone, "update-ref", `refs/heads/${branch}`, head);
    gitIn(ax.checkout, "fetch", "--quiet", clone, `+${branch}:${branch}`);
    fs.writeFileSync(fileOf("ax", `logs/${key}-report.json`), JSON.stringify({ ...report(key), head }));
  }
  await once(factory());
  assert.deepEqual([mainOf(ax), tickets.map((t) => t.labels)], [before, [REFUSED, REFUSED]]);
  for (const ticket of tickets) assert.match(reasonOf(ticket)!, /^the branch holds merge commits \([0-9a-f]{7,}\), and the rebase before a merge leaves those out with every change made in them: rebase it onto main, /);
});

test("a story that would undo a sensitive change of the base branch is not merged, though it changes none by itself", async () => {
  const ay = repository("ay");
  list(ay);
  const file = ".devcontainer/setup.sh";
  commit(ay.checkout, "main", { [file]: "one\n" });
  const ticket = jira.add("AY-1", { labels });
  await once(factory(but({
    implement: ({ commit }) => {
      commit({ [file]: "two\n" });
      commit({ [file]: "one\n" });
      commit({ "ay.txt": "done\n" });
      return points();
    },
  })));
  assert.equal(lastComment(ticket).includes("Read these first"), false);
  // The rebase leaves out the first commit, which main now has, and keeps the one that takes it back.
  commit(ay.checkout, "main", { [file]: "two\n" });
  const before = mainOf(ay);
  await once(factory());
  assert.deepEqual([mainOf(ay), ticket.labels, reasonOf(ticket)], [before, REFUSED, `it changes files that run on your Mac once merged, which a human must read first: ${file}`]);
});

test("a branch that moved, conflicts or fails its second gate is not merged, and is not tried again until the operator says so", async () => {
  const [az, ba, bc] = [repository("az"), repository("ba"), repository("bc")];
  list(az, ba, bc);
  jira.add("BA-9", { type: "Epic", labels: ["afk-merge"] });
  const [moved, conflicts, red] = [jira.add("AZ-1", { labels }), jira.add("BA-1", { epic: "BA-9" }), jira.add("BC-1", { labels })];
  await once(factory(but({ implement: ({ story, commit }) => (commit({ [story === "ba-BA-1" ? "notes.txt" : `${story}.txt`]: "done\n" }), points()) }), {}, { limit: 3 }));

  commit(fileOf("az", "clone"), "agent/az-AZ-1", { "az.txt": "more\n" });
  gitIn(fileOf("az", "clone"), "switch", "--quiet", "main");
  commit(ba.checkout, "main", { "notes.txt": "two\n" });
  // Red only with the story's file.
  commit(bc.checkout, "main", { "tests.sh": TESTS.replace("-e broken", "-e bc-BC-1.txt") });
  const heads = [az, ba, bc].map((r) => mainOf(r));
  const one = factory(well, {}, { limit: 3 });
  await once(one);
  assert.deepEqual([az, ba, bc].map((r) => mainOf(r)), heads);
  assert.deepEqual([moved, conflicts, red].map(reasonOf), [
    "agent/az-AZ-1 has moved since the factory offered it for review; merge it by hand",
    "agent/ba-BA-1 conflicts with main in notes.txt",
    "main had moved since the branch was built, and the suite is red on the rebased branch: tests: all > works: broken is there",
  ]);
  // One that lands through its epic's label is taken out of that.
  assert.deepEqual([moved.labels, conflicts.labels, red.labels], [REFUSED, [...REFUSED, "no-afk-merge"], REFUSED]);
  assert.match(lastComment(conflicts), /\nThe branch still waits for your review in your checkout\. Remove \{\{no-afk-merge\}\} to let the factory try again\.$/);
  const said = [moved, conflicts, red].map((t) => t.comments.length);
  await once(one);
  assert.deepEqual([moved, conflicts, red].map((t) => t.comments.length), said);
});

test("a repository whose base branch is develop goes the whole way on develop, and its main is left alone", async () => {
  const bd = repository("bd", { baseBranch: "develop" });
  list(bd);
  const ticket = jira.add("BD-1", { labels });
  const [main, develop] = [mainOf(bd), mainOf(bd, "develop")];
  await once(factory());
  assert.equal(gitIn(bd.checkout, "merge-base", "develop", "agent/bd-BD-1").trim(), develop);
  assert.ok(lastComment(ticket).includes("\n* {{git rebase --force-rebase develop agent/bd-BD-1}}\n* {{git switch develop}}\n"));
  commit(bd.checkout, "develop", { "moves.txt": "1\n" });
  await once(factory());
  assert.deepEqual([mainOf(bd), gitIn(bd.checkout, "log", "-1", "--format=%s", "develop").trim(), ticket.labels], [main, "Merge branch 'agent/bd-BD-1'", LANDED]);
  assert.match(lastComment(ticket), /^h3\. AFK factory: merged\nRebased onto develop with .* whose develop is not pushed\. develop had moved since the branch was built, so the gate ran again/);
});

test("a deferred point of medium harm holds a merge, and a run for named stories merges none", async () => {
  const be = repository("be");
  list(be);
  const [holds, lands] = [jira.add("BE-1", { labels }), jira.add("BE-2", { labels })];
  const deferred = { ...POINT, outcome: "deferred" as const, rating: "medium" as const };
  await once(factory(but({
    implement: ({ story, commit }) => (commit({ [`${story}.txt`]: "done\n" }), story === "be-BE-1" ? points(deferred) : points()),
    review: ({ story }) => `<review>${JSON.stringify({ points: story === "be-BE-1" ? [{ id: "P1", ruling: "stands", outcome: "deferred", rating: "medium", reason: deferred.reason, from: "code" }] : [], own: [] })}</review>`,
  })));
  const before = mainOf(be);
  jira.add("BE-3", { labels: [] });
  assert.equal(await named(["be-BE-3"]), 0);
  assert.deepEqual([mainOf(be), holds.labels, lands.labels, jira.ticket("BE-3").status], [before, WAITS, WAITS, "Review"]);
  await once(factory());
  assert.deepEqual([holds.labels, reasonOf(holds), lands.labels], [REFUSED, `it defers review points of medium or high harm, which you must settle first: ${POINT.point} (${POINT.where})`, LANDED]);
});
