#!/usr/bin/env node
// Lands a Jira ticket's branch on main (JF-1492). The tests and checks are run here, on the commit that lands, so
// "tested" is never the word of the agent that wrote the code. It catches mistakes, not a deliberate bypass: agents
// run as the operator and could write a record themselves.
//
//   node bin/land.mjs criteria <KEY>
//   node bin/land.mjs evidence <branch> <file.json>
//   node bin/land.mjs red <branch> [--tests <name>,...]
//   node bin/land.mjs reviewed <branch> --by "<who>"
//   node bin/land.mjs delta <branch>
//   node bin/land.mjs approve <KEY>                     (the operator, in a terminal of their own: the items the ticket names)
//   node bin/land.mjs approve <branch>                  (the operator, in a terminal of their own: the change, at landing)
//   node bin/land.mjs land <branch> [--tests <name>,...] [--unreviewed "<why>"] [--no-red "<why>"]
//   node bin/land.mjs show <KEY>
//   node bin/land.mjs audit [<from>]
import { spawnSync } from "node:child_process";
import { closeSync, existsSync, linkSync, mkdirSync, openSync, readdirSync, readFileSync, renameSync, rmSync,
  writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { basename, join, resolve } from "node:path";
import { createInterface } from "node:readline/promises";
import { setTimeout as sleep } from "node:timers/promises";
import { fileURLToPath } from "node:url";

import { approvedAsItems, loosened } from "./control-plane.mjs";
import { client, jiraFrom, ticketKeys } from "./jira-release.mjs";
import { TICKET_BRANCH, enforces } from "./policy-guard.mjs";
import { objections, reviewRules, sendNotice, tellOperator, visible } from "./rule-review.mjs";
import { classOfPath } from "./select-tests.mjs";

const USAGE = `usage: node bin/land.mjs criteria <KEY>
       node bin/land.mjs evidence <branch> <file.json>
       node bin/land.mjs red <branch> [--tests <name>,...]
       node bin/land.mjs reviewed <branch> --by "<who>"
       node bin/land.mjs delta <branch>
       node bin/land.mjs approve <KEY> | <branch>
       node bin/land.mjs land <branch> [--tests <name>,...] [--unreviewed "<why>"] [--no-red "<why>"]
       node bin/land.mjs show <KEY>
       node bin/land.mjs audit [<from>]`;
const MAIN = "refs/heads/main";
// A branch always holds a slash, so approve tells a ticket from one by this.
const TICKET_KEY = /^[A-Z]+-\d+$/;
const BUFFER = 256 * 1024 * 1024;

/** This script and those of ours it loads, which HarnessSandbox.READ_ONLY keeps from a sandboxed coding run. */
export const LANDING_SCRIPTS = ["bin/control-plane.mjs", "bin/jira-release.mjs", "bin/land.mjs", "bin/policy-guard.mjs",
  "bin/rule-review.mjs", "bin/select-tests.mjs"];

class Stop extends Error {
  constructor(code, message) {
    super(message);
    this.code = code;
  }
}
const refuse = (message) => { throw new Stop(1, message); };
const fail = (message) => { throw new Stop(2, message); };

// ─── Git ───

function git(dir, ...args) {
  const r = spawnSync("git", ["-C", dir, ...args], { encoding: "utf8", maxBuffer: BUFFER });
  if (r.status !== 0) fail(`git ${args.join(" ")} failed: ${(r.stderr || r.error?.message || "").trim()}`);
  return r.stdout.trimEnd();
}

const gitSays = (dir, ...args) => spawnSync("git", ["-C", dir, ...args]).status === 0;
const linesOf = (text) => text.split("\n").filter(Boolean);
const short = (sha) => sha.slice(0, 9);

function repository(cwd) {
  const worktrees = git(cwd, "worktree", "list", "--porcelain").split("\n\n").filter(Boolean).map((entry) => ({
    path: entry.match(/^worktree (.*)$/m)[1], branch: entry.match(/^branch refs\/heads\/(.*)$/m)?.[1] }));
  return { main: worktrees[0].path, worktrees,
    records: join(git(cwd, "rev-parse", "--path-format=absolute", "--git-common-dir"), "landing") };
}

/**
 * The last commit of another ticket beneath all of this one's, if main lacks it: the branch is then stacked on that
 * ticket's. A commit's subject says whose it is, since the other branch may have moved on, or be an empty one made from
 * this one. A key with neither a branch nor a landing, such as a sub-task's, is no other ticket's.
 */
function ticketBelow(repo, key, tip) {
  const commits = linesOf(git(repo.main, "log", "--first-parent", "--format=%H%x09%s", `${MAIN}..${tip}`))
    .map((line) => line.split("\t"));
  const own = new RegExp(`\\b${key}\\b`);
  const beneath = commits.slice(commits.findLastIndex(([, subject]) => own.test(subject)) + 1)
    .map(([commit, subject]) => ({ commit, subject, keys: ticketKeys([subject]) })).filter((c) => c.keys.length > 0);
  if (beneath.length === 0) return undefined;
  const known = new Set([...linesOf(git(repo.main, "for-each-ref", "--format=%(refname)", "refs/heads")).map((ref) => basename(ref)),
    ...landings(repo).map((landing) => landing.key)]);
  return beneath.map((c) => ({ ...c, key: c.keys.find((k) => known.has(k)) })).find((c) => c.key);
}

const ifItsOwn = (key, { commit, subject }) => `If ${short(commit)} "${subject}" is ${key}'s own work, name ${key} in its subject`;

function ticketBranch(repo, branch) {
  const key = TICKET_BRANCH.exec(branch)?.[1];
  if (!key) fail(`${branch} is not a ticket's branch: expected epic/<EPIC>/<type>/<KEY> or <type>/<KEY>.`);
  if (!gitSays(repo.main, "rev-parse", "--verify", "--quiet", `refs/heads/${branch}`)) fail(`no branch ${branch}.`);
  const tip = git(repo.main, "rev-parse", `refs/heads/${branch}^{commit}`);
  const below = ticketBelow(repo, key, tip);
  const base = below?.commit ?? git(repo.main, "merge-base", MAIN, tip);
  if (base === tip) {
    refuse(`${branch} holds nothing ${below ? `of its own above ${below.key}'s commits. ${ifItsOwn(key, below)}` : "main lacks"}.`);
  }
  return { key, branch, type: branch.split("/").at(-2), tip, base, below, worktree: repo.worktrees.find((w) => w.branch === branch)?.path };
}

function requireClean(ticket) {
  if (!ticket.worktree) refuse(`${ticket.branch} is checked out in no worktree, so nothing can be tested there.`);
  const changes = linesOf(git(ticket.worktree, "status", "--porcelain"));
  if (changes.length > 0) refuse(`${ticket.branch}'s worktree holds uncommitted changes:\n${changes.join("\n")}`);
}

// ─── The review ───

const recordFile = (repo, kind, key) => join(repo.records, kind, `${key}.json`);

function readJson(path) {
  return existsSync(path) ? JSON.parse(readFileSync(path, "utf8")) : null;
}

function writeJson(path, value) {
  mkdirSync(resolve(path, ".."), { recursive: true });
  // Whole or not at all, since a later landing reads it.
  const draft = `${path}.${process.pid}`;
  writeFileSync(draft, `${JSON.stringify(value, null, 2)}\n`);
  renameSync(draft, path);
}

const recordsIn = (dir) => (existsSync(dir) ? readdirSync(dir).filter((f) => f.endsWith(".json")).map((f) => readJson(join(dir, f))) : []);

// A NUL byte or an attribute would otherwise turn a script's change into "Binary files differ", and a driver into anything.
const DIFF = ["--literal-pathspecs", "diff", "--text", "--no-ext-diff", "--no-textconv"];

const holds = (repo, commit) => gitSays(repo.main, "cat-file", "-e", `${commit}^{commit}`);

/**
 * The tree a recorded commit gives once replayed over the branch's present base: the branch's own tree when only a
 * clean rebase came after the record. Not git patch-id, which ignores whitespace and so a re-indented Python line.
 */
function replayed(repo, recorded, base) {
  if (!holds(repo, recorded.tip)) {
    refuse(`the recorded commit ${short(recorded.tip)} is gone from this repository: record the branch again.`);
  }
  const args = ["merge-tree", "--write-tree", `--merge-base=${recorded.base}`, base, recorded.tip];
  const r = spawnSync("git", ["-C", repo.main, ...args], { encoding: "utf8", maxBuffer: BUFFER });
  if (r.status !== 0 && r.status !== 1) fail(`git ${args.join(" ")} failed: ${r.stderr.trim()}`);
  const [tree] = r.stdout.split("\n", 1);
  // git says what conflicted after the first blank line.
  return { tree, conflicted: r.status === 1, messages: r.status === 1 ? linesOf(r.stdout.slice(r.stdout.indexOf("\n\n"))) : [] };
}

function changedSince(repo, recorded, ticket) {
  const replay = replayed(repo, recorded, ticket.base);
  // A conflict over a file main deleted leaves no markers, so the tree can equal the branch's (JF-1531).
  return !replay.conflicted && replay.tree === git(repo.main, "rev-parse", `${ticket.tip}^{tree}`) ? null : replay;
}

function recordReview(repo, branch, by) {
  const ticket = ticketBranch(repo, branch);
  if (ticket.worktree) requireClean(ticket);
  const file = recordFile(repo, "reviews", ticket.key);
  const last = readJson(file);
  // The last review covers this one's code when it is of the same commit and began no higher, or replays to the same tree.
  const covers = last && ((last.tip === ticket.tip && gitSays(repo.main, "merge-base", "--is-ancestor", last.base, ticket.base))
    || (holds(repo, last.tip) && !changedSince(repo, last, ticket)));
  const widened = last && !covers;
  const replaced = [...(last?.replaced ?? []), ...(widened ? [{ by: last.by, tip: last.tip, at: last.at }] : [])];
  writeJson(file, { key: ticket.key, branch, by, tip: ticket.tip, base: ticket.base,
    at: new Date().toISOString(), ...(replaced.length > 0 && { replaced }) });
  return { code: 0, lines: [
    `${ticket.key}: review by ${by} recorded for ${short(ticket.tip)}${ticket.below ? `, above ${ticket.below.key}'s commits` : ""}.`,
    ...(widened ? [`The last review, by ${last.by} of ${short(last.tip)}, did not cover all of this code: the landing's record keeps `
      + "it too, and audit lists it."] : []),
  ] };
}

function reviewedLine({ by, replaced = [] }) {
  const earlier = replaced.map((r) => `${short(r.tip)} by ${r.by} on ${r.at.slice(0, 10)}`);
  return `Reviewed by ${by}.${earlier.length > 0 ? ` Earlier reviews did not cover all of the code: ${earlier.join(", ")}.` : ""}`;
}

function delta(repo, branch) {
  const ticket = ticketBranch(repo, branch);
  const review = readJson(recordFile(repo, "reviews", ticket.key));
  if (!review) refuse(`${ticket.key} has no recorded review.`);
  const change = changedSince(repo, review, ticket);
  return change ? { code: 1, lines: [...change.messages, git(repo.main, ...DIFF, change.tree, ticket.tip)].filter(Boolean) }
    : { code: 0, lines: [`${ticket.key}: nothing changed since the review by ${review.by}.`] };
}

function reviewFor(repo, ticket, unreviewed) {
  const review = readJson(recordFile(repo, "reviews", ticket.key));
  if (!review) {
    if (unreviewed) return { unreviewed };
    refuse(`${ticket.key} has no recorded review. After a passing one run node bin/land.mjs reviewed ${ticket.branch} `
      + `--by "<who>"; if none covers it, land it with --unreviewed "<why>", which the record keeps.`);
  }
  if (changedSince(repo, review, ticket)) {
    refuse(`${ticket.branch} changed after the review by ${review.by}: node bin/land.mjs delta ${ticket.branch} shows `
      + "how. Have that change reviewed, then record the review again.");
  }
  return { review: { by: review.by, tip: review.tip, at: review.at, ...(review.replaced && { replaced: review.replaced }) } };
}

// ─── A change to the rules agents work under ───

const loosenedIn = (repo, from, to) => loosened((...args) => git(repo.main, ...args), from, to);
const changeLine = ({ path, why }) => `${path}: ${why}`;

// One whose commit git has since dropped covers nothing: there is no telling what it judged.
const covers = (repo, record, ticket) => record && holds(repo, record.tip) && !changedSince(repo, record, ticket);

/** Every verdict on a ticket's changes to the rules. None is ever removed, so no landing or later verdict loses a refusal. */
const verdictsOn = (repo, key) => recordsIn(join(repo.records, "verdicts", key)).sort((a, b) => a.at.localeCompare(b.at));

const refusalsOf = (repo, ticket) => verdictsOn(repo, ticket.key).filter((verdict) => !verdict.pass).map((verdict) => (
  { tip: verdict.tip, at: verdict.at, objections: objections(verdict), sameCode: covers(repo, verdict, ticket) }));

const standing = (repo, ticket, wanted) => verdictsOn(repo, ticket.key).filter((v) => v.wanted === wanted && covers(repo, v, ticket));

function refuseFor(ticket, verdict) {
  refuse(`${ticket.branch} changes the rules agents work under, and its reviewer refused it:\n${objections(verdict).join("\n")}\n`
    + `Fix that and land it again. The operator can overrule it with node bin/land.mjs approve ${ticket.branch} in their own terminal.`);
}

/** A refusal stands for the same code and ticket, or landing again until some reviewer passes it would be a way round. */
function requireNoRefusal(repo, ticket, wanted) {
  const refused = standing(repo, ticket, wanted).find(({ pass }) => !pass);
  if (refused) refuseFor(ticket, refused);
}

/**
 * The change to the rules, who let it, and how the operator approved each loosening on their list (JF-1555). Either a
 * reviewer this starts itself passed it, each loosening the operator approves as an item equals one they approved for the
 * ticket, and the reviewer named none in an enforcing file or AGENTS.md; or the operator approved the change itself at
 * landing, which covers all of it and stands in for the review.
 */
async function rulesFor(ctx, repo, ticket, stillWorthIt) {
  const changes = loosenedIn(repo, ticket.base, ticket.tip);
  if (changes.length === 0) return {};
  const changed = changedPaths(repo, ticket, []);
  const approval = readJson(recordFile(repo, "approvals", ticket.key));
  if (covers(repo, approval, ticket)) {
    const approved = { as: "landing", at: approval.at };
    const listed = [...changes.filter((c) => c.approval === "item"), ...atLanding(changes, approval.loosenings ?? [], changed)];
    return { approval: { at: approval.at, changes }, listed: listed.map((l) => ({ ...l, approved })) };
  }
  // Before the review, which an item not approved would waste.
  const items = itemsMatched(repo, ticket, changes);
  if (items.unmatched.length > 0) refuseItems(ticket, items.unmatched);

  // One review of a ticket at a time, each with the verdicts before it, or of two at once one could miss the other's refusal.
  await waitWhile(ctx, () => takeTurn(ctx, ticket.key, join(repo.records, `review-${ticket.key}.json`)), stillWorthIt);
  const jira = await fromJira(ctx, ticket.key);
  if (jira.error) refuse(`${ticket.branch} changes the rules agents work under, and what ${ticket.key} asks for could not be read: ${jira.error}.`);
  if (!jira.history) refuse(`${ticket.branch} changes the rules agents work under, and Jira gave no history of ${ticket.key}'s text that can be read.`);
  const wanted = `${jira.summary}\n\n${jira.description}`;
  const verdicts = verdictsOn(repo, ticket.key);
  const before = ticketAt(jira, beganAt(repo, ticket, jira, verdicts));
  requireNoRefusal(repo, ticket, wanted);
  // A landing that changed a rule ends every pass before it, or a change the operator undid could land again on one.
  const landed = landings(repo).filter((l) => l.key === ticket.key && (l.ruleReview || l.approval)).map((l) => l.at).sort().at(-1) ?? "";
  const verdict = standing(repo, ticket, wanted).findLast(({ at }) => at > landed)
    ?? await judge(ctx, repo, ticket, { changes, wanted, before }, stillWorthIt);
  if (!verdict.pass) refuseFor(ticket, verdict);
  const waiting = atLanding(changes, verdict.loosenings, changed);
  if (waiting.length > 0) {
    refuse(`${ticket.branch} changes rules agents work under that the operator approves at landing, once they have seen the `
      + `change:\n${waiting.map(changeLine).join("\n")}\nIts reviewer passed it. The operator approves it with node bin/land.mjs `
      + `approve ${ticket.branch} in their own terminal, which shows them the diff. An approval of items before the work does not cover these.`);
  }
  const { at, tip, summary, loosenings, findings, seconds, usd } = verdict;
  return { wanted, ruleReview: { at, tip, changes, summary, loosenings, findings, seconds, usd }, listed: items.listed };
}

// ─── The operator's own approval of a loosening on their list (JF-1555) ───

const ITEMS_HEADING = /^h[1-6]\.\s*loosenings to approve\s*$/i;
const itemLine = ({ file, item }) => `${file}: ${item}`;

/**
 * The loosenings a ticket names for the operator to approve before the work: under the heading "Loosenings to approve",
 * one a line in {noformat} blocks, as "<file>: <item>". `problems` holds each line that is not one, or names a file whose
 * rule the operator does not approve as items. null when the ticket has no such heading.
 */
export function itemsIn(description) {
  const lines = description.replaceAll("\r", "").split("\n");
  const start = lines.findIndex((line) => ITEMS_HEADING.test(line.trim()));
  if (start < 0) return null;
  const section = [];
  let verbatim = false;
  for (const line of lines.slice(start + 1)) {
    if (!verbatim && /^h[1-6]\./.test(line.trim())) break;
    section.push(line);
    if ((line.match(/\{noformat\}/g) ?? []).length % 2 === 1) verbatim = !verbatim;
  }
  const named = [...section.join("\n").matchAll(/\{noformat\}([\s\S]*?)\{noformat\}/g)]
    .flatMap(([, block]) => block.split("\n")).map((line) => line.trim()).filter(Boolean);
  const items = [];
  const problems = [];
  for (const line of named) {
    const [, file, item] = /^(\S+?):\s+(\S.*)$/.exec(line) ?? [];
    if (!file) problems.push(`${line}: names no file and item, as <file>: <item>`);
    else if (!approvedAsItems(file)) problems.push(`${line}: ${file} holds no rule the operator approves as items`);
    else items.push({ file, item });
  }
  return { items, problems };
}

/** Each loosening the operator approves as items, matched exactly to one item they approved for the ticket, or not. */
function itemsMatched(repo, ticket, changes) {
  const record = readJson(recordFile(repo, "items", ticket.key));
  const left = [...(record?.items ?? [])];
  const listed = [];
  const unmatched = [];
  for (const change of changes.filter((c) => c.approval === "item")) {
    const i = left.findIndex((a) => change.item !== undefined && a.file === change.path && a.item === change.item);
    if (i < 0) {
      unmatched.push(change);
    } else {
      listed.push({ ...change, approved: { as: "item", at: record.at } });
      left.splice(i, 1);
    }
  }
  return { listed, unmatched };
}

const unapprovedLine = (c) => (c.item === undefined ? `${c.path}: ${c.why}, which no item can name` : itemLine({ file: c.path, item: c.item }));

function refuseItems(ticket, unmatched) {
  refuse(`${ticket.branch} loosens rules the operator approves before the work, as exact items, and ${ticket.key} has no approved `
    + `item for these:\n${unmatched.map(unapprovedLine).join("\n")}\nName each in ${ticket.key}'s description under the heading `
    + `Loosenings to approve, a line each in a {noformat} block, and ask the operator to run node bin/land.mjs approve ${ticket.key} `
    + `in their own terminal. Or they can approve the change itself at landing, with node bin/land.mjs approve ${ticket.branch}.`);
}

/** Uses up the items a landing loosened, so that loosening one again needs another approval. */
function useItems(repo, key, changes) {
  const file = recordFile(repo, "items", key);
  const record = readJson(file);
  if (!record) return;
  const left = [...record.items];
  for (const change of changes.filter((c) => c.approval === "item")) {
    const i = left.findIndex((a) => a.file === change.path && a.item === change.item);
    if (i >= 0) left.splice(i, 1);
  }
  if (left.length === 0) rmSync(file, { force: true });
  else writeJson(file, { ...record, items: left });
}

const approvedAtLanding = (path) => Boolean(enforces(path)) || path === "AGENTS.md";

/**
 * Where a loosening its reviewer names lies: a path the branch changes, an enforcing file or AGENTS.md, or undefined.
 * Of the changed paths the name is or ends, one approved at landing comes first, so a file of the same name elsewhere,
 * at the top level too, cannot take it; a name that ends several others is not placed.
 */
function placed(file, changed) {
  const path = file.trim().replace(/^[`'"]+|[`'"]+$/g, "").replace(/^\.\//, "").replace(/(?::\d+)+$/, "");
  const exact = changed.find((p) => p === path);
  const ending = changed.filter((p) => p.endsWith(`/${path}`));
  return [exact, ...ending].find((p) => p && approvedAtLanding(p)) ?? exact ?? (ending.length === 1 ? ending[0] : undefined)
    ?? (ending.length === 0 && approvedAtLanding(path) ? path : undefined);
}

/** What the operator approves at landing: each loosening the reviewer names in an enforcing file or in AGENTS.md. */
function atLanding(changes, loosenings, changed) {
  return loosenings.filter(({ file }) => {
    const path = placed(file, changed);
    // One it does not place could lie in any file, and so in one of those, if the branch changes one.
    return path === undefined ? changes.some((c) => approvedAtLanding(c.path)) : approvedAtLanding(path);
  }).map(({ file, how }) => ({ path: placed(file, changed) ?? file, why: how, reviewer: true }));
}

const approvedHow = ({ as, at }) => `${as === "item" ? "as an item the ticket named" : "at landing"}, on ${at.slice(0, 10)}`;
const listedLine = (l) => `approved by the operator ${approvedHow(l.approved)}: ${changeLine(l)}`;

/** The *.test.mjs files a commit has for a file: those that name it. */
function testsNaming(repo, commit, path) {
  const r = spawnSync("git", ["-C", repo.main, "grep", "-lF", "-e", basename(path), commit, "--", "bin/*.test.mjs"], { encoding: "utf8" });
  if (r.status > 1 || r.error) fail(`git grep failed: ${(r.error?.message ?? r.stderr).trim()}`);
  return linesOf(r.stdout).map((line) => line.slice(commit.length + 1));
}

// Past this the reviewer is given the files that hold the rules and the tests alone, and reads the rest for itself.
const WHOLE_DIFF = 300_000;

function diffToJudge(repo, ticket, changes) {
  const diff = (...paths) => git(repo.main, ...DIFF, ticket.base, ticket.tip, "--", ...paths);
  const whole = diff();
  // As long as the reviewer will see it, which for a binary file is far longer.
  if (visible(whole).length <= WHOLE_DIFF) return whole;
  const tests = changedPaths(repo, ticket, []).filter((path) => testOf(path));
  return `${git(repo.main, "diff", "--stat=200", ticket.base, ticket.tip)}\n\nToo long to give whole. If a file of which only the size `
    + "of its change is given could hold a rule or a check, as jclaw.sh does, refuse and ask for a smaller change. The rule files and the tests:\n\n"
    + diff(...new Set([...changes.map((c) => c.path), ...tests]));
}

/**
 * When work on a ticket began: its move to In Progress, its branch's first commit or a review of its rules, whichever came
 * first. A commit's date can be rewritten and the move left out, but no edit after a refusal may pass for an earlier one.
 */
function beganAt(repo, ticket, { history }, verdicts) {
  const reviews = verdicts.map((verdict) => Date.parse(verdict.at));
  const commits = linesOf(git(repo.main, "log", "--format=%at", `${ticket.base}..${ticket.tip}`)).map((seconds) => Number(seconds) * 1000);
  return Math.min(...reviews, ...commits, ...history.filter((edit) => edit.field === "status" && edit.to === "In Progress").map((edit) => edit.at));
}

/** A ticket's text as it stood at a time, by the edits Jira keeps, and none from before it was filed. */
function ticketAt({ summary, description, created, history }, time) {
  if (created > time) return "";
  const then = (field, now) => {
    const next = history.find((edit) => edit.field === field && edit.at > time);
    return next ? next.from ?? "" : now;
  };
  return `${then("summary", summary)}\n\n${then("description", description)}`;
}

async function judge(ctx, repo, ticket, { changes, wanted, before }, stillWorthIt) {
  const enforcing = [...new Set(changes.map((c) => c.path).filter(enforces))];
  const found = new Map(enforcing.map((path) => [path, testsNaming(repo, ticket.base, path)]));
  const tests = [...new Set([...found.values()].flat())];
  await waitForQuiet(ctx, stillWorthIt);
  // Main's own tests over the branch's code: the branch's may have been weakened with it.
  const failures = tests.length === 0 ? [] : await inTemporaryTree(repo, `mains-tests-${ticket.key}`, ticket.tip, (tree) => {
    git(tree, "--literal-pathspecs", "checkout", ticket.base, "--", ...tests);
    const mains = runTests(ctx, ticket, tree, tests.map(testOf), "mains-");
    // Most names are put together as a test file runs, so only a run of the branch's own copy tells which it dropped.
    const changed = changedPaths(repo, ticket, ["--diff-filter=d"], tests);
    if (changed.length > 0) git(tree, "--literal-pathspecs", "checkout", ticket.tip, "--", ...changed);
    const own = new Map(runTests(ctx, ticket, tree, changed.map(testOf), "own-").map(({ name, cases }) => [name, cases]));
    const deleted = changedPaths(repo, ticket, ["--diff-filter=D"], tests);
    return mains.flatMap(({ name, cases }) => {
      if (cases.length === 0) return [`${name}: did not run`];
      const left = own.get(name)?.filter((c) => c.outcome !== "skipped").map((c) => c.name);
      // One name can stand for several cases, so each of the branch's makes up for one of main's.
      const dropped = left ? cases.filter((c) => !left.includes(c.name) || !left.splice(left.indexOf(c.name), 1)) : [];
      return [...(deleted.includes(name) ? [`${name}: the branch deletes this file`] : []),
        ...cases.filter((c) => c.outcome === "failed").map((c) => `${name}: ${c.name}: ${c.message || "no message"}`),
        ...dropped.filter((c) => c.outcome === "passed").map((c) => `${name}: ${c.name}: passes, and the branch runs no test of this name`)];
    });
  });
  ctx.say(`a reviewer reads the change to the rules: ${changes.map(changeLine).join("; ")}`);
  // A worktree of its own, as the tests ran the branch's code in the other, which could have left anything there.
  const { none, verdict } = await inTemporaryTree(repo, `rules-${ticket.key}`, ticket.tip, (tree) => reviewRules({ dir: tree, env: ctx.env,
    limitMs: ctx.reviewMs, ticket: wanted, ticketBefore: before === wanted ? undefined : before, changes: changes.map(changeLine), failures,
    untested: enforcing.filter((path) => found.get(path).length === 0), diff: diffToJudge(repo, ticket, changes),
    earlier: refusalsOf(repo, ticket).map((r) => `At ${short(r.tip)}:\n${r.objections.join("\n")}`) }));
  if (none) refuse(`${ticket.branch} changes the rules agents work under, and its reviewer gave no verdict: ${none}. Land it again.`);
  const record = { key: ticket.key, branch: ticket.branch, tip: ticket.tip, base: ticket.base, wanted, at: new Date().toISOString(),
    ...verdict, failures };
  writeJson(join(repo.records, "verdicts", ticket.key, `${Date.now()}-${ticket.tip.slice(0, 12)}.json`), record);
  return record;
}

const TERMINAL = "approve asks its question in a terminal: the operator runs it in one of their own.";

/** The operator's approval of a branch's change to the rules at landing, over or in place of its reviewer's verdict. */
async function approve(ctx, repo, branch) {
  const ticket = ticketBranch(repo, branch);
  const changes = loosenedIn(repo, ticket.base, ticket.tip);
  if (changes.length === 0) return { code: 0, lines: [`${ticket.key} loosens no rule, so it needs no approval.`] };
  if (!ctx.ask) refuse(TERMINAL);
  const changed = changedPaths(repo, ticket, []);
  // What its reviewer found in this code, so the approval covers the loosenings it named.
  const judged = verdictsOn(repo, ticket.key).filter((v) => covers(repo, v, ticket)).at(-1);
  const waiting = atLanding(changes, judged?.loosenings ?? [], changed);
  const shown = new Set([...changes.map((c) => c.path), ...waiting.map((w) => w.path).filter((path) => changed.includes(path))]);
  const diff = git(repo.main, ...DIFF, ticket.base, ticket.tip, "--", ...shown);
  const below = ticket.below ? `It is stacked on ${ticket.below.key}, whose own changes are not shown.\n` : "";
  const refused = refusalsOf(repo, ticket).map((r) => (
    `Its reviewer refused ${r.sameCode ? "it" : `an earlier state of it, at ${short(r.tip)}`}:\n${r.objections.join("\n")}\n`));
  const { unmatched } = itemsMatched(repo, ticket, changes);
  const wait = [...(waiting.length > 0 ? [`These wait for this approval:\n${waiting.map(changeLine).join("\n")}\n`] : []),
    ...(unmatched.length > 0 ? [`These are not among the items approved before the work:\n${unmatched.map(unapprovedLine).join("\n")}\n`] : [])];
  const answer = await ctx.ask(visible(`${diff}\n\n${branch} changes the rules agents work under:\n${changes.map(changeLine).join("\n")}\n`
    + `${wait.join("")}${below}${refused.join("")}\nType ${ticket.key} to approve it: `));
  if (answer.trim() !== ticket.key) refuse(`${ticket.key} is not approved.`);
  writeJson(recordFile(repo, "approvals", ticket.key), { key: ticket.key, branch, tip: ticket.tip, base: ticket.base,
    changes, ...(judged && { loosenings: judged.loosenings }), at: new Date().toISOString() });
  return { code: 0, lines: [`${ticket.key}: approved as of ${short(ticket.tip)}. Any later change to the branch needs it again.`] };
}

/** The operator's approval, before the work, of the loosenings a ticket names as exact items. */
async function approveItems(ctx, repo, key) {
  const jira = await fromJira(ctx, key);
  if (jira.error) fail(`${jira.error}.`);
  const named = itemsIn(jira.description);
  if (!named) refuse(`${key}'s description has no heading Loosenings to approve, so it names nothing to approve.`);
  if (named.problems.length > 0) refuse(`${key}'s description names loosenings that cannot be approved:\n${named.problems.join("\n")}`);
  if (named.items.length === 0) refuse(`${key}'s description names no item under its heading Loosenings to approve.`);
  if (!ctx.ask) refuse(TERMINAL);
  const file = recordFile(repo, "items", key);
  const earlier = readJson(file);
  const replaced = earlier ? `This replaces the items approved on ${earlier.at.slice(0, 10)}:\n${earlier.items.map(itemLine).join("\n")}\n` : "";
  const answer = await ctx.ask(visible(`${key} names these loosenings of the rules agents work under. A landing of ${key} may make `
    + `each once, exactly as written:\n${named.items.map(itemLine).join("\n")}\n${replaced}\nType ${key} to approve them: `));
  if (answer.trim() !== key) refuse(`${key}'s items are not approved.`);
  writeJson(file, { key, items: named.items, at: new Date().toISOString() });
  return { code: 0, lines: [`${key}: the operator approved ${named.items.length} of its loosenings, as exact items. A later edit of `
    + "the ticket changes none of them, a landing uses up those it makes, and any other on their list needs an approval at landing."] };
}

const refusedBefore = ({ tip, objections: [first] }) => `Its reviewer refused it before, at ${short(tip)}: ${first}`;
const overruled = ({ approval, refusals = [] }) => (approval ? refusals.filter((r) => r.sameCode) : []);
const earlierRefusals = (landing) => (landing.refusals ?? []).filter((r) => !overruled(landing).includes(r)).map(refusedBefore);
const askedLater = (ruleReview) => (ruleReview?.loosenings ?? []).filter((l) => l.addedLater);

/** How a change to the rules came to land, for the audit and the ticket. */
function letBy(landing = {}) {
  const { approval, ruleReview } = landing;
  if (ruleReview) return `passed by its reviewer on ${ruleReview.at.slice(0, 10)}`;
  if (!approval) return "without a review of the rules or an approval";
  return `approved by the operator on ${approval.at.slice(0, 10)}${overruled(landing).length > 0 ? " over its reviewer's refusal" : ""}`;
}

// ─── The tests ───

const ATTRIBUTES = String.raw`(?:\s+[\w:.-]+="[^"]*")*`;
const TESTCASE = new RegExp(String.raw`<testcase(${ATTRIBUTES})\s*(?:/>|>([\s\S]*?)</testcase>)`, "g");

const ENTITIES = { lt: "<", gt: ">", quot: '"', apos: "'", amp: "&" };
const unescape = (text) => text.replace(/&(?:#x([\da-f]+)|#(\d+)|(lt|gt|quot|apos|amp));/gi, (_, hex, dec, name) =>
  (name ? ENTITIES[name] : String.fromCodePoint(hex ? parseInt(hex, 16) : Number(dec))));

/** Each test case of a JUnit report, as Gradle, vitest and node --test write it: its outcome, and why it failed. */
export function testCases(xml) {
  return [...xml.replace(/<!\[CDATA\[[\s\S]*?\]\]>/g, "").matchAll(TESTCASE)].map(([, attributes, body = ""]) => {
    const attribute = (key) => unescape(new RegExp(`\\s${key}="([^"]*)"`).exec(attributes)?.[1] ?? "");
    const name = attribute("name");
    const within = attribute("classname");
    const failure = /<(?:failure|error)\b[^>]*?(?:\smessage="([^"]*)"|>)/.exec(body);
    if (failure) return { name, within, outcome: "failed", message: unescape(failure[1] ?? "").trim().split("\n")[0].slice(0, 200) };
    return { name, within, outcome: /<skipped\b/.test(body) ? "skipped" : "passed" };
  });
}

const VITEST = /^frontend\/test\/.+\.(?:test|spec)\.ts$/;
const NODE_TEST = /\.test\.mjs$/;
const JAVA_TEST = /^test\/.*Test\.java$/;
const JAVA_CLASS = /^(?:\w+\.)*[A-Z]\w*$/;

/** The runner and the name a test goes by, from a changed path or a --tests entry; null for no test this can run. */
export function testOf(name) {
  if (JAVA_TEST.test(name)) return { kind: "java", name: classOfPath(name) };
  if (VITEST.test(name)) return { kind: "vitest", name };
  if (NODE_TEST.test(name)) return { kind: "node", name };
  return JAVA_CLASS.test(name) ? { kind: "java", name } : null;
}

function isAbstractBase(worktree, path) {
  return JAVA_TEST.test(path)
    && new RegExp(String.raw`\babstract\s+class\s+${basename(path, ".java")}\b`).test(readFileSync(join(worktree, path), "utf8"));
}

function testsToRun(ticket, changed, named) {
  const tests = new Map();
  for (const name of named) {
    const test = testOf(name);
    if (!test) fail(`--tests ${name}: expected a Java test class, a frontend/test/ file or a *.test.mjs file.`);
    tests.set(test.name, test);
  }
  for (const path of changed) {
    const test = path.includes("/") && testOf(path);
    if (test && !isAbstractBase(ticket.worktree, path)) tests.set(test.name, test);
  }
  return [...tests.values()];
}

// Runs a command in dir with its output in the ticket's own logs, which outlive a temporary worktree.
function runStep(ctx, ticket, label, dir, command, args) {
  const log = join(ticket.worktree, "logs", `land-${label}.log`);
  mkdirSync(join(ticket.worktree, "logs"), { recursive: true });
  ctx.say(`${label}: ${[command, ...args].join(" ")}`);
  const out = openSync(log, "w");
  const r = spawnSync(command, args, { cwd: dir, env: ctx.env, stdio: ["ignore", out, out] });
  closeSync(out);
  if (r.error) fail(`${command} could not run: ${r.error.message}`);
  return { ok: r.status === 0, log };
}

function reportsOf(dir, test) {
  if (!existsSync(dir)) return [];
  // A nested class reports in a file of its own, named after the class that holds it.
  return readdirSync(dir).filter((f) => f === `TEST-${test}.xml` || f.startsWith(`TEST-${test}$`)).map((f) => join(dir, f));
}

const casesIn = (path) => (existsSync(path) ? testCases(readFileSync(path, "utf8")) : []);

/** Runs the tests in dir. Each comes back with its own report's cases, none when it did not run, and its run's step. */
function runTests(ctx, ticket, dir, tests, label = "") {
  const of = (kind) => tests.filter((t) => t.kind === kind).map((t) => t.name);
  const results = [];

  for (const name of of("node")) {
    const report = join(ticket.worktree, "logs", "land-node.xml");
    rmSync(report, { force: true });
    const step = runStep(ctx, ticket, `${label}node`, dir, "node", ["--test", "--test-reporter=spec",
      "--test-reporter-destination=stdout", "--test-reporter=junit", `--test-reporter-destination=${report}`, name]);
    // node reports a file that registers no test as one passing case, named after the file.
    results.push({ name, step, cases: casesIn(report).filter((c) => c.outcome === "failed" || !isFile(c.name, name)) });
  }

  const vitest = of("vitest");
  if (vitest.length > 0) {
    const report = join(dir, "frontend", "test-report", "junit.xml");
    rmSync(report, { force: true });
    const files = vitest.map((name) => name.slice("frontend/".length));
    const step = runStep(ctx, ticket, `${label}vitest`, join(dir, "frontend"), "pnpm", ["exec", "vitest", "run", ...files]);
    const suites = existsSync(report) ? readFileSync(report, "utf8").split(/(?=<testsuite )/) : [];
    vitest.forEach((name, i) => results.push({ name, step,
      cases: suites.filter((s) => s.startsWith(`<testsuite name="${files[i]}"`)).flatMap(testCases) }));
  }

  const java = of("java");
  if (java.length > 0) {
    const reports = join(dir, "build", "test-results", "test");
    for (const name of java) for (const old of reportsOf(reports, name)) rmSync(old);
    const step = runStep(ctx, ticket, `${label}gradle`, dir, "./gradlew",
      ["test", "--rerun", ...java.flatMap((name) => ["--tests", name])]);
    for (const name of java) results.push({ name, step, cases: reportsOf(reports, name).flatMap(casesIn) });
  }
  return results;
}

const isFile = (caseName, file) => caseName === file || caseName.endsWith(`/${file}`) || file.endsWith(`/${caseName}`);

const count = ({ cases }, outcome) => cases.filter((c) => c.outcome === outcome).length;

function requirePassed(results) {
  const idle = results.find((r) => r.cases.length === 0);
  if (idle) refuse(`${idle.name} produced no result, so it did not run: ${idle.step.log}`);
  const failed = results.filter((r) => count(r, "failed") > 0);
  const broken = failed.length > 0 ? failed : results.filter((r) => !r.step.ok);
  if (broken.length > 0) {
    refuse(`tests failed${failed.length ? `: ${failed.map((r) => r.name).join(", ")}` : ""}. Log: ${broken[0].step.log}`);
  }
}

// AGENTS.md, Running and verifying: a run started beside a full suite or /deploy's pre-push hook starves, and both fail
// on timeouts neither change caused.
const BUSY = [["a full test suite", "gradle-wrapper[.]jar.* (test|playAutotest)( |$)", / --tests | -Ptests=/],
  ["/deploy's pre-push hook", "[.]githooks/pre-push", null]];

function busyWith(env) {
  return BUSY.find(([, pattern, narrowed]) => {
    const found = spawnSync("pgrep", ["-fl", pattern], { encoding: "utf8", env, maxBuffer: BUFFER });
    if (found.error || found.status > 1) fail(`pgrep could not run: ${found.error?.message ?? found.stderr.trim()}`);
    return linesOf(found.stdout).some((line) => !narrowed?.test(line));
  })?.[0];
}

/** Waits until `busyNow` names nothing any more. `stillWorthIt` refuses once what is waited for would be for nothing. */
async function waitWhile(ctx, busyNow, stillWorthIt = () => {}) {
  const until = Date.now() + ctx.waitMs;
  for (let said = null; ; await sleep(ctx.pollMs)) {
    const busy = busyNow();
    stillWorthIt();
    if (!busy) return;
    if (Date.now() >= until) fail(`${busy} is still running, so the tests were not started. Try again once it ends.`);
    if (busy !== said) ctx.say(`waiting for ${busy} to end`);
    said = busy;
  }
}

const waitForQuiet = (ctx, stillWorthIt) => waitWhile(ctx, () => busyWith(ctx.env), stillWorthIt);

/** When a process started, or "" when it has ended. ps still lists a killed one that its parent has not collected, as Z. */
function startOf(env, pid) {
  const r = spawnSync("ps", ["-o", "stat=", "-o", "lstart=", "-p", String(pid)], { encoding: "utf8", env: { ...env, LC_ALL: "C", TZ: "UTC" } });
  if (r.error) fail(`ps could not run: ${r.error.message}`);
  return /^(?!Z)\S+\s+(.+)$/.exec(r.stdout.trim())?.[1] ?? "";
}

/** Whose landing holds the turn. A turn that cannot be read is no landing's, or it would hold up every one from then on. */
function holderOf(ctx, file) {
  let held;
  try {
    held = JSON.parse(readFileSync(file, "utf8"));
  } catch (error) {
    if (error.code !== "ENOENT" && !(error instanceof SyntaxError)) throw error;
  }
  // The system gives a process number out again, so the start time tells whether this is still the landing.
  const runs = held?.started && startOf(ctx.env, held.pid) === held.started;
  return runs ? `${held.key}'s landing (process ${held.pid}, ${file})` : undefined;
}

/**
 * Takes this landing's turn at what `file` stands for, or says whose landing holds it. The turn to run the tests saves
 * those of a landing that another would make worthless by moving main, and is no safeguard: that is the check of main
 * after the tests.
 */
function takeTurn(ctx, key, file) {
  const holder = holderOf(ctx, file);
  if (holder) return holder;
  rmSync(file, { force: true });
  const draft = `${file}.${process.pid}`;
  try {
    writeJson(draft, { key, pid: process.pid, started: startOf(ctx.env, process.pid) });
    // A link appears whole and only where there is none, so no one reads half a turn and only one landing gets it.
    linkSync(draft, file);
  } catch (error) {
    if (error.code !== "EEXIST") throw error;
    return takeTurn(ctx, key, file);
  } finally {
    rmSync(draft, { force: true });
  }
  ctx.turns.push(file);
  return undefined;
}

// ─── The evidence for each acceptance criterion ───

const CRITERIA_HEADING = /\b(?:acceptance|done when)\b/i;
// A line in bold alone serves as a heading below every real one.
const HEADING = /^(?:h([1-6])\.\s*(.*)|\*([^\s*][^*]*)\*:?\s*)$/;
const ITEM = /^\s*([*#]+|-|\d+[.)]|AC-?\d+[:.])\s+(.*)$/;
// Not {{code}}, which is a word in monospace.
const VERBATIM = /(?<!\{)\{(noformat|code)\b[^}]*\}(?!\})[\s\S]*?(?<!\{)\{\1\}(?!\})/g;

/**
 * The list items and table rows under a ticket's Acceptance criteria, Acceptance or Done when heading and its
 * subheadings. Prose stands as one item where there is no list, and is left out beside one.
 */
export function criteriaIn(description) {
  const sections = [];
  let section = null;
  // The depth of the item a line may still belong to, 0 when none: a deeper item is a part of it.
  let open = 0;
  // A verbatim block becomes one line, so nothing in it reads as an item, a heading or the blank line that ends a list.
  for (const line of description.replaceAll("\r", "").replace(VERBATIM, plain).split("\n")) {
    const [heading, level = 7, title, bold] = HEADING.exec(line) ?? [];
    if (heading !== undefined) {
      open = 0;
      if (section && level > section.level) continue;
      section = CRITERIA_HEADING.test(title ?? bold) ? { level, items: [], prose: [] } : null;
      if (section) sections.push(section);
      continue;
    }
    if (!section) continue;
    const { items, prose } = section;
    const [, marks, text] = ITEM.exec(line) ?? [];
    const depth = /^[*#]+$/.test(marks) ? marks.length : marks || /^\|(?!\|)/.test(line) ? 1 : 0;
    if (depth > 0 && (open === 0 || depth <= open)) {
      items.push(text ?? line);
      open = depth;
    } else if (!line.trim()) {
      // A blank line ends a list item in Jira's markup, so a paragraph after the list is no part of it.
      open = 0;
    } else if (open > 0) items[items.length - 1] += ` ${text ?? line}`;
    else prose.push(line);
  }
  return sections.flatMap(({ items, prose }) => (items.length > 0 ? items : [prose.join(" ")]).map(plain).filter(Boolean));
}

const plain = (text) => text.replace(/\s+/g, " ").trim();

async function fromJira(ctx, key) {
  const path = ctx.env.JCLAW_CLAUDE_JSON ?? join(homedir(), ".claude.json");
  let jira;
  try {
    jira = jiraFrom(readJson(path));
  } catch {
    // The parser's own message quotes the file, which holds tokens, and this one reaches the landing's Jira comment.
    return { error: `${path} could not be read as JSON` };
  }
  if (!jira) return { error: `no Jira address and token in ${path}` };
  try {
    const issue = await client(jira)("GET", `/rest/api/2/issue/${key}?fields=summary,description,created&expand=changelog`);
    if (issue.status !== 200) return { error: `Jira answered ${issue.status} for ${key}` };
    const { fields: { summary, description, created }, changelog } = issue.json();
    const history = changelog?.histories.flatMap((h) => h.items.map((item) => ({ at: Date.parse(h.created), field: item.field,
      from: item.fromString, to: item["toString"] }))).sort((a, b) => a.at - b.at);
    const filed = Date.parse(created);
    // Without every edit and its date there is no telling what the ticket said when.
    const dated = history && !(changelog.total > changelog.histories.length) && ![filed, ...history.map((edit) => edit.at)].some(Number.isNaN);
    return { summary, description: description ?? "", created: filed, history: dated ? history : undefined, criteria: criteriaIn(description ?? "") };
  } catch (error) {
    return { error: `Jira could not be asked: ${error.cause?.code ?? error.name}` };
  }
}

async function printCriteria(ctx, key) {
  const { error, summary, criteria } = await fromJira(ctx, key);
  if (error) fail(`${error}.`);
  if (criteria.length === 0) ctx.say(`${key} lists no criteria in Jira: its summary stands for them, or write your own.`);
  const entries = (criteria.length > 0 ? criteria : [summary]).map((criterion) => ({ criterion, tests: [], unverified: "" }));
  return { code: 0, lines: [JSON.stringify({ key, criteria: entries }, null, 2)] };
}

/** A test as evidence names it: a class or test file, and after a # one case of it. */
function testNamed(reference) {
  const [name, ...rest] = reference.split("#");
  const test = testOf(name.trim());
  return test && { ...test, reference, wanted: rest.join("#").trim() };
}

function evidenceProblems(evidence) {
  if (!Array.isArray(evidence?.criteria) || evidence.criteria.length === 0) return ["it lists no criteria."];
  return evidence.criteria.flatMap((entry, i) => {
    const { criterion, tests = [], unverified } = entry ?? {};
    if (typeof criterion !== "string" || !criterion.trim()) return [`entry ${i + 1} has no criterion.`];
    if (!Array.isArray(tests)) return [`"${criterion}": tests is not a list.`];
    if (unverified !== undefined && typeof unverified !== "string") return [`"${criterion}": unverified is not a text.`];
    if (tests.length === 0 && !unverified?.trim()) return [`"${criterion}" names no test and no reason it is unverified.`];
    return tests.filter((t) => !testNamed(String(t)))
      .map((t) => `"${criterion}": ${t} is no Java test class, frontend/test/ file or *.test.mjs file.`);
  });
}

function recordEvidence(repo, branch, file, cwd) {
  const ticket = ticketBranch(repo, branch);
  let evidence;
  try {
    evidence = JSON.parse(readFileSync(resolve(cwd, file), "utf8"));
  } catch (error) {
    fail(`${file} could not be read as JSON: ${error.message}`);
  }
  if (evidence?.key !== ticket.key) refuse(`${file} is evidence for ${evidence?.key}, not for ${ticket.key}.`);
  const problems = evidenceProblems(evidence);
  if (problems.length > 0) refuse(problems.join("\n"));
  const criteria = evidence.criteria.map(({ criterion, tests = [], unverified }) => ({ criterion: plain(criterion), tests,
    ...(unverified?.trim() ? { unverified: unverified.trim() } : {}) }));
  writeJson(recordFile(repo, "evidence", ticket.key), { key: ticket.key, criteria, at: new Date().toISOString() });
  return { code: 0, lines: [`${ticket.key}: evidence for ${criteria.length} criteria recorded, `
    + `${criteria.filter((c) => c.unverified).length} of them unverified.`] };
}

async function evidenceFor(ctx, repo, ticket) {
  const evidence = readJson(recordFile(repo, "evidence", ticket.key));
  if (!evidence) {
    refuse(`${ticket.key} has no recorded evidence: node bin/land.mjs criteria ${ticket.key} > <file.json> lists its criteria. `
      + `Give each the tests that prove it, or why it is unverified, then node bin/land.mjs evidence ${ticket.branch} <file.json>.`);
  }
  const jira = await fromJira(ctx, ticket.key);
  if (jira.error) {
    ctx.say(`the criteria were not compared with the ticket's: ${jira.error}`);
    return { criteria: evidence.criteria, notCompared: jira.error };
  }
  if (jira.criteria.length === 0) return { criteria: evidence.criteria, noneInJira: true };
  const covered = new Set(evidence.criteria.map((c) => c.criterion));
  const left = jira.criteria.filter((criterion) => !covered.has(criterion));
  if (left.length > 0) refuse(`the evidence leaves out criteria ${ticket.key} lists in Jira:\n${left.join("\n")}`);
  return { criteria: evidence.criteria };
}

// Gradle writes a method as "name()", or "name(Type)" with an injected parameter; vitest puts the describe blocks first;
// node names only the subtests of a test that has some, each within "suite.test".
const isCase = ({ name, within }, wanted) => name === wanted || name.replace(/\(.*\)$/, "") === wanted
  || name.endsWith(` > ${wanted}`) || within === wanted || within.endsWith(`.${wanted}`);

/** The evidence with each test's results from this run; refuses a test the run cannot show passing. */
function proven(criteria, results) {
  const problems = [];
  const shown = criteria.map(({ criterion, tests, unverified }) => ({ criterion, ...(unverified ? { unverified } : {}),
    tests: tests.map((reference) => {
      const { name, wanted } = testNamed(reference);
      const { cases } = results.find((r) => r.name === name);
      const own = wanted ? cases.filter((c) => isCase(c, wanted)) : cases;
      const passed = own.filter((c) => c.outcome === "passed").length;
      if (own.length === 0) {
        problems.push(`${reference}: ${name} ran no such case. A parameterized test reports each case under its display `
          + "name, so name the class.");
      } else if (passed === 0) {
        problems.push(`${reference}: every case was skipped, so it proves nothing.`);
      }
      return { reference, passed };
    }) }));
  if (problems.length > 0) refuse(`the evidence names tests this run does not show passing:\n${problems.join("\n")}`);
  return shown;
}

// ─── A bug's failing run ───

const TEST_PATHS = ["test", "frontend/test", ":(glob)**/*.test.mjs"];

function changedPaths(repo, ticket, filter, paths = []) {
  return git(repo.main, "diff", "--name-only", "--no-renames", "-z", ...filter, ticket.base, ticket.tip, "--", ...paths)
    .split("\0").filter(Boolean);
}

const SHOWS_THE_BUG = ["failed", "did not load", "did not compile"];

function howItFailed({ name, step, cases }) {
  if (cases.length === 0) {
    const log = readFileSync(step.log, "utf8");
    // A build that broke for another reason, such as a dependency it could not fetch, says nothing about the bug.
    const [, file, message] = /([^/\s]+\.java:\d+): error: (.*)/.exec(log) ?? [];
    if (file && /:compileTestJava FAILED/.test(log)) return { name, how: "did not compile", cases: [{ name: file, message }] };
    refuse(`${name} did not run over the code from before the fix: ${step.log}`);
  }
  const failed = cases.filter((c) => c.outcome === "failed").map(({ name: test, message }) => ({ name: test, message }));
  if (failed.length === 0) return { name, how: cases.some((c) => c.outcome === "passed") ? "passed" : "was skipped", cases: [] };
  // node and vitest report a file they could not load as one case that carries the file's own name.
  return { name, how: failed.every((c) => isFile(c.name, name)) ? "did not load" : "failed", cases: failed };
}

/** Runs `body` in a worktree of its own at a commit, removed however it ends. */
async function inTemporaryTree(repo, name, commit, body) {
  const tree = join(repo.main, ".claude", "worktrees", name);
  if (existsSync(tree)) {
    refuse(`${tree} belongs to a run still going or to an interrupted one: if none is, remove it with git worktree remove --force.`);
  }
  // Outside the try, so that when another run made the folder first, this one does not remove it.
  git(repo.main, "worktree", "add", "--detach", tree, commit);
  try {
    return await body(tree);
  } finally {
    if (existsSync(tree)) git(repo.main, "worktree", "remove", "--force", tree);
  }
}

async function red(ctx, repo, branch, named) {
  const ticket = ticketBranch(repo, branch);
  requireClean(ticket);
  const files = changedPaths(repo, ticket, ["--diff-filter=d"], TEST_PATHS);
  const tests = testsToRun(ticket, files, named);
  if (tests.length === 0) {
    refuse(`${branch} changes no test this can run: name one with --tests, or land it with --no-red "<why>".`);
  }
  await waitForQuiet(ctx);
  const outcomes = await inTemporaryTree(repo, `red-${ticket.key}`, ticket.base, (tree) => {
    if (files.length > 0) git(tree, "--literal-pathspecs", "checkout", ticket.tip, "--", ...files);
    const gone = changedPaths(repo, ticket, ["--diff-filter=D"], TEST_PATHS);
    if (gone.length > 0) git(tree, "--literal-pathspecs", "rm", "--quiet", "--", ...gone);
    if (tests.some((t) => t.kind === "vitest")) {
      const step = runStep(ctx, ticket, "red-install", join(tree, "frontend"), "pnpm", ["install", "--frozen-lockfile"]);
      if (!step.ok) fail(`pnpm install failed in the temporary worktree. Log: ${step.log}`);
    }
    return runTests(ctx, ticket, tree, tests, "red-").map(howItFailed);
  });
  if (!outcomes.some((o) => SHOWS_THE_BUG.includes(o.how))) {
    refuse(`no test fails over the code from before the fix, so none shows the bug: ${outcomes.map(redLine).join(", ")}.`
      + (ticket.below ? ` ${ifItsOwn(ticket.key, ticket.below)}: the run began above it.` : ""));
  }
  writeJson(recordFile(repo, "red", ticket.key), { key: ticket.key, branch, tip: ticket.tip, base: ticket.base,
    tests: outcomes, at: new Date().toISOString() });
  return { code: 0, lines: [`${ticket.key}: failing run recorded over ${short(ticket.base)}, the code from before the fix.`,
    ...outcomes.map(redLine)] };
}

function redLine({ name, how, cases }) {
  const shown = cases.slice(0, 3).map((c) => `${isFile(c.name, name) ? "" : `${c.name}: `}${c.message || "no message"}`);
  return `${name} ${how}${shown.length > 0 ? `: ${shown.join("; ")}` : ""}${cases.length > 3 ? `; and ${cases.length - 3} more` : ""}`;
}

function redFor(repo, ticket, noRed) {
  if (ticket.type !== "bug") return {};
  const run = readJson(recordFile(repo, "red", ticket.key));
  if (run && gitSays(repo.main, "diff", "--quiet", replayed(repo, run, ticket.base).tree, ticket.tip, "--", ...TEST_PATHS)) {
    return { red: { base: run.base, tests: run.tests, at: run.at } };
  }
  if (noRed) return { noRed };
  return refuse(`${ticket.key} is a bug ${run ? "whose tests changed after its failing run" : "with no recorded failing run"}: `
    + `node bin/land.mjs red ${ticket.branch} runs its tests over the code from before the fix. If no test can show the bug, `
    + `land it with --no-red "<why>", which the record keeps.`);
}

// ─── Landing ───

function requireSigned(repo, ticket) {
  const me = git(repo.main, "config", "user.email");
  const bad = linesOf(git(repo.main, "log", "--format=%G?%x09%ce%x09%h %s", `${ticket.base}..${ticket.tip}`))
    .map((line) => line.split("\t")).filter(([status, committer]) => status !== "G" || committer !== me);
  if (bad.length > 0) {
    refuse(`these commits are not signed by this checkout's own identity:\n${bad.map(([, , commit]) => commit).join("\n")}`);
  }
}

function requireFreeMainCheckout(repo, changed, added) {
  if (repo.worktrees[0].branch !== "main") refuse(`the main checkout is on ${repo.worktrees[0].branch ?? "no branch"}, not main.`);
  const edited = git(repo.main, "status", "--porcelain", "-z", "--no-renames", "--untracked-files=all").split("\0")
    .filter(Boolean).map((entry) => entry.slice(3));
  // A file the branch adds and the main checkout already holds is untracked or ignored there: git would overwrite an ignored one.
  const blocking = new Set([...edited.filter((path) => changed.includes(path)),
    ...added.filter((path) => existsSync(join(repo.main, path)))]);
  if (blocking.size > 0) {
    refuse("the main checkout holds uncommitted edits to files this branch changes, which may be another session's: "
      + `stop and ask the operator.\n${[...blocking].join("\n")}`);
  }
}

// The copies in the main checkout are what runs, and an edit there needs no commit or review.
function requireMainsScripts(repo, command) {
  const changed = git(repo.main, "-c", "diff.autoRefreshIndex=true", "diff", "--name-only", "--no-renames", MAIN, "--",
    ...LANDING_SCRIPTS);
  if (changed) {
    refuse(`${command} runs on the main checkout's copies of these scripts, which differ from main there, perhaps by another `
      + `session's edit: stop and ask the operator.\n${changed}`);
  }
}

async function land(ctx, repo, branch, { tests: named, unreviewed, noRed }) {
  const ticket = ticketBranch(repo, branch);
  requireClean(ticket);
  if (ticket.below) {
    const { key, commit } = ticket.below;
    const beneath = linesOf(git(repo.main, "log", "--format=%H %s", `${MAIN}..${commit}`)).map((line) => line.replace(/^\w+/, short));
    refuse(`${branch} is stacked on ${key}: beneath its own commits it holds these, which main lacks:\n${beneath.join("\n")}\n`
      + `If any of them is ${ticket.key}'s own work, name ${ticket.key} in its subject and run land again. Otherwise, once ${key} has `
      + `landed, run git rebase --onto main ${short(commit)} in ${ticket.worktree}: it drops every commit listed here.`);
  }
  const main = git(repo.main, "rev-parse", MAIN);
  if (ticket.base !== main) refuse(`${branch} is not rebased onto main: run git rebase main in ${ticket.worktree}.`);
  const mainIsFree = () => requireFreeMainCheckout(repository(repo.main), changedPaths(repo, ticket, []),
    changedPaths(repo, ticket, ["--diff-filter=A"]));
  mainIsFree();
  requireSigned(repo, ticket);
  const review = reviewFor(repo, ticket, unreviewed);
  const { criteria, ...comparison } = await evidenceFor(ctx, repo, ticket);
  const failingRun = redFor(repo, ticket, noRed);
  const requireUnmoved = (since) => {
    if (git(ticket.worktree, "rev-parse", "HEAD") !== ticket.tip) refuse(`${branch} moved while ${since}: land it again.`);
    if (git(repo.main, "rev-parse", MAIN) !== main) refuse(`main moved while ${since}: run git rebase main in ${ticket.worktree} and land again.`);
  };
  const stillWorthIt = () => requireUnmoved("this waited");
  // Last of the checks before the tests, as it takes minutes, and before the landing's turn, so it holds up no other.
  const { wanted, ...rules } = await rulesFor(ctx, repo, ticket, stillWorthIt);
  // What failed before the fix has to pass with it, or its failure showed something else.
  const showedTheBug = (failingRun.red?.tests ?? []).filter((t) => SHOWS_THE_BUG.includes(t.how)).map((t) => t.name);
  const selected = testsToRun(ticket, changedPaths(repo, ticket, ["--diff-filter=d"]),
    [...named, ...criteria.flatMap((c) => c.tests).map((reference) => testNamed(reference).name), ...showedTheBug]);

  await waitWhile(ctx, () => takeTurn(ctx, ticket.key, join(repo.records, "turn.json")), stillWorthIt);
  await waitForQuiet(ctx, stillWorthIt);
  const checks = ["check", "check-arch"];
  const check = (name) => {
    const step = runStep(ctx, ticket, name, ticket.worktree, "./jclaw.sh", [name]);
    if (!step.ok) refuse(`./jclaw.sh ${name} failed. Log: ${step.log}`);
  };
  check(checks[0]);
  const results = runTests(ctx, ticket, ticket.worktree, selected);
  requirePassed(results);
  const evidence = proven(criteria, results);
  const unshown = showedTheBug.filter((name) => count(results.find((r) => r.name === name), "passed") === 0);
  if (unshown.length > 0) refuse(`${unshown.join(", ")} failed before the fix and was skipped with it, so nothing shows the bug is gone.`);
  check(checks[1]);

  requireClean(ticket);
  requireUnmoved("the tests ran");
  // Another session may have switched the main checkout's branch since, and the fast-forward moves whichever is out.
  mainIsFree();
  // The turn at a ticket's review is no safeguard either, so another landing may have had it refused meanwhile.
  if (rules.ruleReview) requireNoRefusal(repo, ticket, wanted);
  const changedRules = (rules.ruleReview ?? rules.approval)?.changes;
  // Read before main moves: a record that cannot be read must stop the landing, not leave it without one of its own.
  const refusals = changedRules && refusalsOf(repo, ticket);
  const commits = linesOf(git(repo.main, "rev-list", `${main}..${ticket.tip}`));
  const merged = spawnSync("git", ["-C", repo.main, "merge", "--ff-only", ticket.tip], { encoding: "utf8", env: ctx.env });
  if (merged.status !== 0) refuse(`the fast-forward was refused: ${merged.stderr.trim()}`);
  if (git(repo.main, "rev-parse", MAIN) !== ticket.tip) fail(`main is not at ${ticket.tip} after the merge.`);

  const landing = { key: ticket.key, branch, base: main, tip: ticket.tip, commits, ...review, criteria: evidence,
    ...comparison, ...failingRun, ...rules, ...(refusals && { refusals }), checks, at: new Date().toISOString(),
    tests: results.map((r) => ({ name: r.name, passed: count(r, "passed"), skipped: count(r, "skipped") })) };
  writeJson(join(repo.records, "landed", `${ticket.key}-${ticket.tip.slice(0, 12)}.json`), landing);
  // Used up: a later branch of the same ticket needs records of its own.
  for (const kind of ["reviews", "evidence", "red", "approvals"]) rmSync(recordFile(repo, kind, ticket.key), { force: true });
  if (changedRules) useItems(repo, ticket.key, changedRules);
  // git reverts no merge commit without being told which side to keep, and either could be the wrong one here.
  const undo = git(repo.main, "rev-list", "--merges", `${main}..${ticket.tip}`)
    ? `git diff --binary ${short(ticket.tip)} ${short(main)} | git apply --3way && git commit -m "revert: ${ticket.key}"`
    : `git revert --no-edit ${short(main)}..${short(ticket.tip)}`;
  const later = askedLater(rules.ruleReview).length > 0 ? " Its ticket was changed to ask for that after work began." : "";
  const notice = changedRules && [`${ticket.key} changed the rules agents work under`,
    `${[...new Set(changedRules.map((c) => c.path))].join(", ")}.${later} To undo it: ${undo}`];
  const untold = notice ? [["on this Mac", tellOperator(ctx.env, ...notice)], ["through ntfy", await sendNotice(ctx.env, ...notice)]]
    .filter(([, why]) => why) : [];
  const idle = landing.tests.filter((t) => t.passed === 0).map((t) => t.name);
  return { code: 0, lines: [
    `${ticket.key}: main is at ${ticket.tip}.`,
    review.review ? reviewedLine(review.review) : `Unreviewed: ${unreviewed}`,
    ...(changedRules ? [`It changes the rules agents work under, ${letBy(rules)}.${later} To undo it: ${undo}`] : []),
    ...(rules.listed ?? []).map((l) => `On the operator's list, ${listedLine(l)}`),
    ...untold.map(([where, why]) => `The operator was not told of that ${where}: ${why}`),
    `Tests: ${landing.tests.map(testLine).join(", ") || "none changed and none named"}.`,
    ...(idle.length > 0 ? [`Every test was skipped in ${idle.join(", ")}: that proves nothing.`] : []),
    `Then: git worktree remove ${ticket.worktree} && git branch -d ${branch}, and move ${ticket.key} to Review with a `
      + `comment holding what node bin/land.mjs show ${ticket.key} prints.`,
  ] };
}

const testLine = ({ name, passed, skipped }) => `${name} (${passed} passed${skipped ? `, ${skipped} skipped` : ""})`;

/** The latest landing of a ticket in Jira's markup. */
function show(repo, key) {
  const landing = landings(repo).filter((l) => l.key === key).sort((a, b) => a.at.localeCompare(b.at)).at(-1);
  if (!landing) refuse(`${key} has no landing record.`);
  const { criteria = [], review, unreviewed, red: run, noRed, notCompared, noneInJira, approval, ruleReview, tests } = landing;
  const code = (text) => `{{${text}}}`;
  const proof = ({ tests: named, unverified }) => [...named.map((t) => `${code(t.reference)}, ${t.passed} passed`),
    ...(unverified ? [`*unverified*: ${unverified}`] : [])].join("; ");
  return { code: 0, lines: [
    `Landed on main at ${landing.tip}. ${review ? reviewedLine(review) : `Not reviewed: ${unreviewed}`}`,
    "", "h3. Acceptance criteria", ...criteria.map((c) => `# ${c.criterion} — ${proof(c)}`),
    ...(noneInJira ? ["", "The ticket lists no criteria: these are the ones its implementer wrote."] : []),
    ...(notCompared ? ["", `Not compared with the criteria in Jira: ${notCompared}.`] : []),
    ...(run || noRed ? ["", "h3. Failing run before the fix"] : []),
    ...(run ? run.tests.map((t) => `* ${code(t.name)} ${redLine({ ...t, name: "" }).trim()}`) : []),
    ...(noRed ? [`None: ${noRed}`] : []),
    ...(approval || ruleReview ? ["", `h3. Changes to the rules agents work under, ${letBy(landing)}`,
      ...(ruleReview ?? approval).changes.map(({ path, why }) => `* ${code(path)}: ${why}`)] : []),
    ...(landing.listed ?? []).map((l) => `* On the operator's list, approved by them ${approvedHow(l.approved)}: ${code(l.path)}: ${l.why}`),
    ...(overruled(landing).length > 0 ? ["", "The reviewer had refused it:",
      ...overruled(landing).flatMap((r) => r.objections).map((line) => `* ${line}`)] : []),
    ...(ruleReview ? ["", ruleReview.summary,
      ...ruleReview.loosenings.map((l) => `* Loosened in ${code(l.file)}: ${l.how} The ticket asks for it`
        + `${l.addedLater ? ", in words added after work began" : ""}: "${l.askedFor}"`),
      ...ruleReview.findings.map((f) => `* Found in ${code(f.file)}: ${f.problem}`)] : []),
    ...earlierRefusals(landing).map((line) => `* ${line}`),
    "", "h3. Run on the commit that landed", ...tests.map((t) => `* ${testLine({ ...t, name: code(t.name) })}`),
    ...landing.checks.map((check) => `* {noformat}./jclaw.sh ${check}{noformat}`),
  ] };
}

// ─── What landed without a record, or loosened a rule ───

const landings = (repo) => recordsIn(join(repo.records, "landed"));

/** A line for each rule a landing or a commit loosened, and for one on the operator's list how they approved it, if they did. */
function loosenedLines(repo, landing, from, to, who) {
  const changes = loosenedIn(repo, from, to);
  const left = [...(landing?.listed ?? [])];
  const onList = (approved, change) => `${who} loosened a rule on the operator's list`
    + (approved ? `, ${listedLine({ ...change, approved })}` : ` without their approval: ${changeLine(change)}`);
  const lines = changes.map((change) => {
    if (!change.approval) return `${who} loosened a rule, ${letBy(landing)}: ${changeLine(change)}`;
    // By the item where there is one, as the wording of a reason may change after the operator approved it.
    const i = left.findIndex((l) => !l.reviewer && l.path === change.path && (change.item === undefined ? l.why === change.why : l.item === change.item));
    // A landing recorded before JF-1555 lists none, and its approval at landing covered the whole change.
    const approved = i >= 0 ? left.splice(i, 1)[0].approved : landing?.approval && { as: "landing", at: landing.approval.at };
    return onList(approved, change);
  });
  // What is left of the list is its reviewer's, in enforcing files. One recorded before kept none, though it may have had some.
  const reviewers = landing?.listed ? left : atLanding([], landing?.ruleReview?.loosenings ?? [], []);
  return [...lines, ...reviewers.map((l) => onList(l.approved, l))];
}

function audit(repo, from) {
  const start = from ?? git(repo.main, "describe", "--tags", "--abbrev=0", "--match", "v*", MAIN);
  // Commits from before this script reached main could have no record.
  const since = git(repo.main, "log", "--diff-filter=A", "--format=%H", MAIN, "--", "bin/land.mjs").split("\n").at(-1);
  if (!since) return { code: 0, lines: ["bin/land.mjs is not on main yet, so there is nothing to compare."] };
  const byCommit = new Map(landings(repo).flatMap((landing) => landing.commits.map((commit) => [commit, landing])));
  const lines = new Set();
  const judged = new Set();
  for (const line of linesOf(git(repo.main, "log", "--reverse", "--first-parent", "--format=%H%x09%s",
    MAIN, `^${start}`, `^${since}`))) {
    const [commit, subject] = line.split("\t");
    const landing = byCommit.get(commit);
    // A landing is judged once, whole, as its reviewer or the operator judged it.
    if (!judged.has(landing)) {
      const [from, to] = landing ? [landing.base, landing.tip] : [`${commit}^`, commit];
      for (const line of loosenedLines(repo, landing, from, to, landing?.key ?? short(commit))) lines.add(line);
      if (landing) judged.add(landing);
    }
    // The factory's own merge, which .sandcastle/merge.ts checks.
    if (/^Merge branch 'agent\//.test(subject)) continue;
    if (!landing) {
      if (ticketKeys([subject]).length > 0) lines.add(`${short(commit)} landed without bin/land.mjs: ${subject}`);
    } else {
      const { key, review, unreviewed, noRed, notCompared, criteria = [] } = landing;
      if (unreviewed) lines.add(`${key} landed unreviewed: ${unreviewed}`);
      if (review?.replaced) {
        lines.add(`${key}'s review was recorded again over code the one before did not cover: `
          + [...review.replaced, review].map((r) => `${short(r.tip)} by ${r.by}`).join(", "));
      }
      for (const l of askedLater(landing.ruleReview)) lines.add(`${key} loosened a rule on words added to its ticket after work began: "${l.askedFor}"`);
      for (const line of earlierRefusals(landing)) lines.add(`${key} changed a rule. ${line}`);
      if (noRed) lines.add(`${key} landed with no failing run: ${noRed}`);
      if (notCompared) lines.add(`${key} landed with its criteria not compared with Jira's: ${notCompared}`);
      for (const { criterion, unverified } of criteria) {
        if (unverified) lines.add(`${key} landed with a criterion unverified: "${criterion}": ${unverified}`);
      }
    }
  }
  return lines.size > 0 ? { code: 1, lines: [...lines] }
    : { code: 0, lines: [`Every ticket's commit on main since ${start} landed through bin/land.mjs, reviewed and verified, and no rule was loosened.`] };
}

// ─── Command line ───

function parse(args) {
  const [command, ...rest] = args;
  const options = {};
  const names = [];
  for (let i = 0; i < rest.length; i++) {
    if (!rest[i].startsWith("--")) names.push(rest[i]);
    else if (rest[i + 1]?.trim() && !(rest[i] in options)) options[rest[i]] = rest[++i].trim();
    else return null;
  }
  const [takes, fewest, most] = { criteria: [[], 1, 1], evidence: [[], 2, 2], red: [["--tests"], 1, 1],
    reviewed: [["--by"], 1, 1], delta: [[], 1, 1], approve: [[], 1, 1], land: [["--tests", "--unreviewed", "--no-red"], 1, 1],
    show: [[], 1, 1], audit: [[], 0, 1] }[command] ?? [];
  if (!takes || Object.keys(options).some((o) => !takes.includes(o))) return null;
  if (names.length < fewest || names.length > most || (command === "reviewed" && !options["--by"])) return null;
  if (["criteria", "show"].includes(command) && !TICKET_KEY.test(names[0])) return null;
  return { command, names, options };
}

/**
 * 0 when done or nothing to list, 1 when refused or something listed, 2 when misused or a tool could not run. `ask` puts
 * a question to the person at the terminal; `self` is this script's own path.
 */
export async function run(args, { cwd, env = process.env, say = () => {}, ask, self = fileURLToPath(import.meta.url),
  pollMs = 10_000, waitMs = 30 * 60_000, reviewMs = 20 * 60_000 }) {
  const asked = parse(args);
  if (!asked) return { code: 2, lines: [USAGE] };
  const { command, names: [name, file], options } = asked;
  const ctx = { env, say, ask, pollMs, waitMs, reviewMs, turns: [] };
  const tests = (options["--tests"] ?? "").split(",").map((t) => t.trim()).filter(Boolean);
  try {
    if (command === "criteria") return await printCriteria(ctx, name);
    const repo = repository(cwd);
    const mains = join(repo.main, "bin", "land.mjs");
    if (["land", "approve"].includes(command) && self !== mains) {
      refuse(`${command} runs from the main checkout's copy, since a branch's own copy would judge the branch by the rules it changes:\n`
        + `node ${mains} ${command} ${name}`);
    }
    if (["land", "approve"].includes(command)) requireMainsScripts(repo, command);
    switch (command) {
      case "evidence": return recordEvidence(repo, name, file, cwd);
      case "red": return await red(ctx, repo, name, tests);
      case "reviewed": return recordReview(repo, name, options["--by"]);
      case "delta": return delta(repo, name);
      case "approve": return await (TICKET_KEY.test(name) ? approveItems(ctx, repo, name) : approve(ctx, repo, name));
      case "show": return show(repo, name);
      case "audit": return audit(repo, name);
      default: return await land(ctx, repo, name, { tests, unreviewed: options["--unreviewed"], noRed: options["--no-red"] });
    }
  } catch (error) {
    if (error instanceof Stop) return { code: error.code, lines: [error.message] };
    throw error;
  } finally {
    for (const file of ctx.turns) rmSync(file, { force: true });
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const ask = async (question) => {
    const terminal = createInterface({ input: process.stdin, output: process.stdout });
    try {
      return await terminal.question(question);
    } finally {
      terminal.close();
    }
  };
  const { code, lines } = await run(process.argv.slice(2), { cwd: process.cwd(), ...(process.stdin.isTTY ? { ask } : {}),
    say: (line) => process.stderr.write(`[land] ${line}\n`) });
  (code === 2 ? process.stderr : process.stdout).write(`${lines.join("\n")}\n`);
  process.exitCode = code;
}
