#!/usr/bin/env node
// Records a release in Jira for /deploy: the tickets a range of commits ships, the release as their Fix Version, and
// Done for those still in Review (JF-462). Closes a ticket no commit names, with its reason, drops one that delivered
// nothing out of what Jira counts as delivered (JF-555), audits which tickets are out of step with main (JF-504),
// gives tickets their story points (JF-1415), moves a ticket to To Do, In Progress or Review (JF-1582), and lists the
// checks the shipped tickets' landing comments leave unverified (JF-1583).
// Contract and exit codes: bin/README.md.

import { spawnSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const PROJECT = "JF";
const BOARD = 31;
const POINTS = "customfield_10006";
const TIMEOUT_MS = 30_000;
const VERSION = /^v\d+\.\d+\.\d+$/;
const DATE = /^\d{4}-\d{2}-\d{2}$/;
const KEY = /^JF-\d+$/;
const ESTIMATE = /^(JF-\d+)=(\d+)$/;
/** The scale the project's estimates use, as /backlog-grooming sizes a story. */
const SCALE = new Set([1, 2, 3, 5, 8, 13]);
/** The statuses move takes a ticket to, by name in any case or by JF's transition id. */
const MOVES = new Map([["to do", "To Do"], ["11", "To Do"], ["in progress", "In Progress"], ["21", "In Progress"],
  ["review", "Review"], ["41", "Review"]]);
const DONE = new Set(["done", "31"]);
const USAGE = "give tickets <from> <to>, record <vX.Y.Z> <YYYY-MM-DD> <description> [<key>…], done <vX.Y.Z> <key>…, "
  + "close <key> <reason>, drop <key> <reason>, move <key> <To Do|In Progress|Review>, audit [<from>], "
  + "unverified <from> [<to>], "
  + "or estimate <key>=<points>… on 1, 2, 3, 5, 8 or 13";
const PAGE = 100;

/**
 * Jira's address and token, from the env of the jira-confluence MCP server Claude Code is configured with, so this
 * holds no secret of its own. Null when it has neither.
 */
export function jiraFrom(claudeJson) {
  const env = claudeJson?.mcpServers?.["jira-confluence"]?.env;
  if (typeof env?.JIRA_URL !== "string" || !/^https?:\/\//.test(env.JIRA_URL)) return null;
  if (typeof env.JIRA_PERSONAL_TOKEN !== "string" || !env.JIRA_PERSONAL_TOKEN) return null;
  return { base: env.JIRA_URL.replace(/\/+$/, ""), token: env.JIRA_PERSONAL_TOKEN };
}

/** The JF keys the commit subjects name, each once, in number order: a ticket's commits put its key in the subject. */
export function ticketKeys(subjects) {
  const numbers = new Set();
  for (const subject of subjects) {
    for (const match of subject.matchAll(/\bJF-(\d+)\b/g)) numbers.add(Number(match[1]));
  }
  return [...numbers].sort((a, b) => a - b).map((n) => `${PROJECT}-${n}`);
}

function client(jira) {
  const headers = { Authorization: `Bearer ${jira.token}`, Accept: "application/json", "Content-Type": "application/json" };
  return async (method, path, body) => {
    const response = await fetch(jira.base + path, {
      method, headers, body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(TIMEOUT_MS),
    });
    const text = await response.text();
    return { status: response.status, json: () => JSON.parse(text) };
  };
}

/** Creates the release's version if Jira has none by that name, then adds it to each ticket's Fix Versions. */
async function record(call, [version, date, description, ...keys]) {
  const lines = [];
  const listed = await call("GET", `/rest/api/2/project/${PROJECT}/versions`);
  if (listed.status !== 200) return { code: 2, lines: [`Jira answered ${listed.status} for ${PROJECT}'s versions`] };
  if (listed.json().some((v) => v.name === version)) {
    lines.push(`Version ${version} exists.`);
  } else {
    const created = await call("POST", "/rest/api/2/version",
      { name: version, project: PROJECT, released: true, releaseDate: date, description });
    if (created.status !== 201) return { code: 2, lines: [`Jira answered ${created.status} to creating ${version}`] };
    lines.push(`Created version ${version}, released ${date}.`);
  }
  for (const key of keys) {
    // An add, not a set: a ticket a later release also touches keeps the version it first shipped in.
    const added = await call("PUT", `/rest/api/2/issue/${key}`, { update: { fixVersions: [{ add: { name: version } }] } });
    if (added.status !== 204) {
      lines.push(`Jira answered ${added.status} to adding ${version} to ${key}`);
      return { code: 2, lines };
    }
    lines.push(`${key}: Fix Version ${version}.`);
  }
  return { code: 0, lines };
}

/**
 * Moves each ticket in Review that carries the release as a Fix Version to Done, by the transition that leads there,
 * and leaves every other one alone: a key passed by mistake, of a ticket this release did not record, stays put.
 */
async function done(call, [version, ...keys]) {
  const lines = [];
  for (const key of keys) {
    const issue = await call("GET", `/rest/api/2/issue/${key}?fields=status,fixVersions`);
    if (issue.status !== 200) {
      lines.push(`Jira answered ${issue.status} for ${key}`);
      return { code: 2, lines };
    }
    const fields = issue.json().fields ?? {};
    const status = fields.status?.name;
    if (status !== "Review") {
      lines.push(`${key}: left as ${status}.`);
      continue;
    }
    if (!(fields.fixVersions ?? []).some((v) => v.name === version)) {
      lines.push(`${key}: left in Review, since it carries no Fix Version ${version}.`);
      continue;
    }
    const failed = await moveTo(call, key, "Done");
    if (failed) {
      lines.push(failed);
      return { code: 2, lines };
    }
    lines.push(`${key}: Review to Done.`);
  }
  return { code: 0, lines };
}

/** Moves the ticket by the transition that leads to the status named: null when it moved, else what Jira answered. */
async function moveTo(call, key, target) {
  const offered = await call("GET", `/rest/api/2/issue/${key}/transitions`);
  const leading = offered.status === 200 ? offered.json().transitions?.find((t) => t.to?.name === target) : undefined;
  if (!leading) return `Jira offers ${key} no transition to ${target} (answered ${offered.status})`;
  const moved = await call("POST", `/rest/api/2/issue/${key}/transitions`, { transition: { id: leading.id } });
  return moved.status === 204 ? null : `Jira answered ${moved.status} to moving ${key} to ${target}`;
}

/**
 * Moves a ticket to To Do, In Progress or Review in one line of output, where the Jira MCP's transition echoes the
 * whole issue (JF-1582), and leaves one already there.
 */
async function move(call, key, target) {
  const issue = await call("GET", `/rest/api/2/issue/${key}?fields=status`);
  if (issue.status !== 200) return { code: 2, lines: [`Jira answered ${issue.status} for ${key}`] };
  const status = issue.json().fields?.status?.name;
  if (status === target) return { code: 0, lines: [`${key}: already ${target}.`] };
  const failed = await moveTo(call, key, target);
  return failed ? { code: 2, lines: [failed] } : { code: 0, lines: [`${key}: ${status} to ${target}.`] };
}

/**
 * Whether an epic's Epic Status is still not done, false for any other issue type. Jira keeps that field apart from
 * the workflow status, and the backlog's Epics panel lists every epic it leaves open, so Done alone keeps an epic there.
 */
async function epicLeftOpen(call, key, fields) {
  if (fields.issuetype?.name !== "Epic") return { open: false };
  const epic = await call("GET", `/rest/agile/1.0/epic/${key}`);
  if (epic.status !== 200) return { error: `Jira answered ${epic.status} for the epic ${key}` };
  return { open: epic.json().done !== true };
}

/**
 * Closes a ticket whose work was done with no commit to name it (a spike, a verification task, an epic whose stories
 * shipped): the reason goes on it as a comment first, since a transition drops the comment it is given, then it moves
 * to Done, and an epic's Epic Status is marked done. Its sprint, points and Fix Version stay, since that work was
 * delivered. An epic already Done gets only the mark, which repairs one closed before close set it. The caller has
 * checked git.
 */
async function close(call, [key, reason]) {
  const issue = await call("GET", `/rest/api/2/issue/${key}?fields=status,issuetype`);
  if (issue.status !== 200) return { code: 2, lines: [`Jira answered ${issue.status} for ${key}`] };
  const fields = issue.json().fields ?? {};
  const epic = await epicLeftOpen(call, key, fields);
  if (epic.error) return { code: 2, lines: [epic.error] };
  const status = fields.status?.name;
  if (status === "Done" && !epic.open) return { code: 0, lines: [`${key}: left as Done.`] };
  let head = `${key}: already Done.`;
  if (status !== "Done") {
    const posted = await call("POST", `/rest/api/2/issue/${key}/comment`,
      { body: `Closed without a release, since no commit names ${key}: ${reason}` });
    if (posted.status !== 201) return { code: 2, lines: [`Jira answered ${posted.status} to posting the reason on ${key}`] };
    const failed = await moveTo(call, key, "Done");
    if (failed) return { code: 2, lines: [failed] };
    head = `${key}: ${status} to Done, with the reason posted.`;
  }
  if (!epic.open) return { code: 0, lines: [head] };
  const marked = await call("POST", `/rest/agile/1.0/epic/${key}`, { done: true });
  return marked.status === 200 ? { code: 0, lines: [`${head} Epic marked done.`] }
    : { code: 2, lines: [head, `Jira answered ${marked.status} to marking the epic ${key} done`] };
}

const sentence = (text) => text.charAt(0).toUpperCase() + text.slice(1);

/**
 * Closes a ticket that delivered nothing (a won't-do, a duplicate, a superseded story) as close does, and takes away
 * what would count it as delivered. Jira counts the points of a Done ticket in a sprint as completed when that sprint
 * closes, and /backlog-grooming sizes later sprints from those counts; a Fix Version says a release shipped it; and an
 * epic whose Epic Status is not done stays in the backlog's Epics panel. A ticket already Done gets the same clearing,
 * which repairs one closed before drop existed. The caller has checked git.
 */
async function drop(call, [key, reason]) {
  // The agile read lists the sprint only while it is open: a closed sprint has already counted the ticket.
  const issue = await call("GET", `/rest/agile/1.0/issue/${key}?fields=status,issuetype,fixVersions,${POINTS},sprint`);
  if (issue.status !== 200) return { code: 2, lines: [`Jira answered ${issue.status} for ${key}`] };
  const fields = issue.json().fields ?? {};
  const epic = await epicLeftOpen(call, key, fields);
  if (epic.error) return { code: 2, lines: [epic.error] };
  const sprint = fields.sprint?.name;
  const points = fields[POINTS];
  const versions = (fields.fixVersions ?? []).map((v) => v.name);
  const fixVersion = `Fix Version${versions.length > 1 ? "s" : ""}`;
  const clearings = [
    typeof points === "number" && { done: `${points} point${points === 1 ? "" : "s"} cleared`, ok: 200,
      doing: `clearing the points of ${key}`,
      send: () => call("PUT", `/rest/agile/1.0/issue/${key}/estimation?boardId=${BOARD}`, { value: null }) },
    versions.length > 0 && { done: `${fixVersion} ${versions.join(", ")} cleared`, ok: 204,
      doing: `clearing the ${fixVersion} of ${key}`,
      send: () => call("PUT", `/rest/api/2/issue/${key}`, { fields: { fixVersions: [] } }) },
    epic.open && { done: "epic marked done", ok: 200, doing: `marking the epic ${key} done`,
      send: () => call("POST", `/rest/agile/1.0/epic/${key}`, { done: true }) },
  ].filter(Boolean);
  const status = fields.status?.name;
  if (status === "Done" && !sprint && clearings.length === 0) {
    return { code: 0, lines: [`${key}: left as Done, with nothing to clear.`] };
  }
  const posted = await call("POST", `/rest/api/2/issue/${key}/comment`, { body: `Closed without being built, since no `
    + `commit names ${key}: no code was delivered, and Done closes it out rather than recording a shipped change. ${reason}` });
  if (posted.status !== 201) return { code: 2, lines: [`Jira answered ${posted.status} to posting the reason on ${key}`] };
  const cleared = [];
  // Out of the sprint before Done, as /backlog-grooming has always closed a story, so no sprint report sees the ticket
  // finished inside the sprint.
  if (sprint) {
    const moved = await call("POST", "/rest/agile/1.0/backlog/issue", { issues: [key] });
    if (moved.status !== 204) return { code: 2, lines: [`Jira answered ${moved.status} to taking ${key} out of sprint ${sprint}`] };
    cleared.push(`out of sprint ${sprint}`);
  }
  if (status !== "Done") {
    const failed = await moveTo(call, key, "Done");
    if (failed) return { code: 2, lines: sprint ? [`${key}: out of sprint ${sprint}, with the reason posted.`, failed] : [failed] };
  }
  const head = status === "Done" ? `${key}: already Done, with the reason posted.` : `${key}: ${status} to Done, with the reason posted.`;
  const report = () => (cleared.length > 0 ? `${head} ${sentence(cleared.join(", "))}.` : head);
  for (const clearing of clearings) {
    const answered = await clearing.send();
    if (answered.status !== clearing.ok) return { code: 2, lines: [report(), `Jira answered ${answered.status} to ${clearing.doing}`] };
    cleared.push(clearing.done);
  }
  return { code: 0, lines: [cleared.length > 0 ? report() : `${head} Nothing to clear.`] };
}

const pointsOf = (n) => `${n} point${n === 1 ? "" : "s"}`;

/** Jira's own words for a refusal, after a colon, or nothing when its body names none. */
function refusalOf(answer) {
  try {
    const { errorMessages = [], errors = {} } = answer.json() ?? {};
    const said = [...errorMessages, ...Object.values(errors)].filter((m) => typeof m === "string" && m.trim() !== "");
    return said.length > 0 ? `: ${said.join("; ")}` : "";
  } catch {
    return "";
  }
}

/**
 * Gives each ticket its story points through the board's estimation endpoint, the one write of a field on no edit
 * screen. It leaves an estimate already there, since re-estimating is the operator's call, and an epic, whose stories
 * carry its points and would count them twice in a sprint's sum.
 */
async function estimate(call, pairs) {
  const lines = [];
  let left = false;
  for (const [key, points] of pairs) {
    const issue = await call("GET", `/rest/agile/1.0/issue/${key}?fields=issuetype,${POINTS}`);
    if (issue.status !== 200) return { code: 2, lines: [...lines, `Jira answered ${issue.status} for ${key}`] };
    const fields = issue.json().fields ?? {};
    if (fields.issuetype?.name === "Epic") {
      lines.push(`${key}: an epic, left without points, since its stories carry them.`);
      left = true;
    } else if (typeof fields[POINTS] === "number") {
      lines.push(`${key}: left at ${pointsOf(fields[POINTS])}, since it is already estimated.`);
      left = true;
    } else {
      const put = await call("PUT", `/rest/agile/1.0/issue/${key}/estimation?boardId=${BOARD}`, { value: points });
      if (put.status !== 200) return { code: 2, lines: [...lines, `Jira answered ${put.status} to estimating ${key}${refusalOf(put)}`] };
      lines.push(`${key}: ${pointsOf(points)}.`);
    }
  }
  return { code: left ? 1 : 0, lines };
}

const releasedIn = (fields) => (fields?.fixVersions ?? []).filter((v) => v.released).map((v) => v.name);

/**
 * Lists each ticket out of step with main and changes nothing: one the range's subjects name belongs in Review until
 * a release carries it, and one in Review belongs to the range. A Done ticket a release already carries may be named
 * again by a follow-up commit.
 */
async function audit(call, { from, keys }) {
  const lines = [];
  for (const key of keys) {
    const issue = await call("GET", `/rest/api/2/issue/${key}?fields=status,fixVersions`);
    if (issue.status === 404) {
      lines.push(`${key}: named by a commit since ${from}, but Jira has no such ticket.`);
      continue;
    }
    if (issue.status !== 200) return { code: 2, lines: [`Jira answered ${issue.status} for ${key}`] };
    const fields = issue.json().fields ?? {};
    const status = fields.status?.name;
    if (status === "Done") {
      if (releasedIn(fields).length === 0) lines.push(`${key}: Done, though no release carries the commit since ${from} that names it.`);
    } else if (status !== "Review") {
      lines.push(`${key}: ${status}, though a commit since ${from} names it.`);
    }
  }
  const named = new Set(keys);
  const jql = encodeURIComponent(`project = ${PROJECT} AND status = Review ORDER BY key ASC`);
  for (let startAt = 0, total = 1; startAt < total;) {
    const page = await call("GET", `/rest/api/2/search?jql=${jql}&fields=fixVersions&startAt=${startAt}&maxResults=${PAGE}`);
    if (page.status !== 200) return { code: 2, lines: [`Jira answered ${page.status} for the tickets in Review`] };
    const { issues = [], total: all = 0 } = page.json();
    for (const { key, fields } of issues) {
      if (named.has(key)) continue;
      const released = releasedIn(fields);
      lines.push(released.length > 0 ? `${key}: in Review, though ${released.join(", ")} released it.`
        : `${key}: in Review, though no commit since ${from} names it.`);
    }
    if (issues.length === 0) break;
    startAt += issues.length;
    total = all;
  }
  if (lines.length > 0) return { code: 1, lines };
  return { code: 0, lines: [`Every ticket named since ${from} is in Review, and every ticket in Review is named since then.`] };
}

/** The headings the landing form in docs/agents/worktrees.md fixes, to the list each one's bullets go to. */
const SECTIONS = new Map([["unverified", "checks"], ["settled", "settled"]]);
const NONE = /^(?:none|nothing|n\/a)\.?$/i;
const MENTION = /\bunverified\b|\bnot (?:yet |been )?(?:verified|run|tested|checked|confirmed)\b|\bstill open\b|\bto be confirmed\b/i;
const plain = (text) => text.replace(/[*_+{}]/g, "").trim();

/** A heading's rank and words: h1. to h6., or a line that is bold and nothing else, which ranks below them. */
function headingOf(line) {
  const h = /^\s*h([1-6])\.\s*(.*)$/i.exec(line);
  const text = h ? h[2] : /^\s*\*(?!\s)([^*]+)\*\s*:?\s*$/.exec(line)?.[1];
  return text === undefined ? null : { rank: h ? Number(h[1]) : 7, text, name: plain(text).replace(/[\s:.]+$/, "").toLowerCase() };
}

/**
 * What a comment in wiki markup leaves unverified. checks and settled hold the items under those headings, each an
 * array of its own text and its nested bullets'. A line there that is no bullet is an item too, so nothing written
 * under the heading is dropped but a bare "None.". outside holds the lines elsewhere that say something was not
 * verified. answered is whether the Unverified heading had anything under it, "None." included.
 */
export function unverifiedIn(body) {
  const found = { checks: [], settled: [], outside: [], answered: false };
  let section = null;
  let rank = 0;
  let item = null;
  let fenced = false;
  for (const line of body.split(/\r?\n/)) {
    // A quoted block may show the form itself, so nothing in one is a heading or a bullet.
    const quoted = fenced;
    if ((line.match(/\{(?:noformat|code)(?::[^}]*)?\}/g)?.length ?? 0) % 2 === 1) fenced = !fenced;
    const heading = quoted ? null : headingOf(line);
    if (heading && (!section || heading.rank <= rank || SECTIONS.has(heading.name))) {
      section = SECTIONS.get(heading.name) ?? null;
      rank = heading.rank;
      item = null;
      if (section) continue;
    }
    if (!section) {
      if (MENTION.test(line)) found.outside.push(line.trim());
      continue;
    }
    const text = (heading?.text ?? line).trim();
    if (text === "") {
      if (!quoted) item = null;
      continue;
    }
    const bullet = quoted ? null : /^([*#-]+)\s+(\S.*)$/.exec(text);
    if (bullet && item && bullet[1].length > item.depth) {
      item.lines.push(bullet[2]);
    } else if (item && !bullet && !heading) {
      item.lines[item.lines.length - 1] += ` ${text}`;
    } else {
      item = { depth: bullet ? bullet[1].length : 0, lines: [bullet ? bullet[2] : text] };
      found[section].push(item);
    }
  }
  found.answered = found.checks.length > 0;
  for (const list of SECTIONS.values()) {
    found[list] = found[list].map((i) => i.lines).filter((lines) => lines.length > 1 || !NONE.test(plain(lines[0])));
  }
  return found;
}

/** Up to 200 characters of a line, around its words that say something was not verified. */
function aroundMention(line) {
  const start = Math.max(0, line.search(MENTION) - 100);
  const end = start + 200;
  return `${start > 0 ? "…" : ""}${line.slice(start, end)}${end < line.length ? "…" : ""}`;
}

/**
 * Lists what the range's tickets leave unverified, for /deploy's checklist, and changes nothing. It never judges a
 * check settled, only prints the comment that says so, since that names the evidence to read and is not it (JF-462).
 * A ticket whose comments carry no Unverified heading is named for an agent to read, so none passes unseen.
 */
async function unverified(call, { from, to, keys }) {
  const open = [];
  const clear = [];
  const unread = [];
  for (const key of keys) {
    const issue = await call("GET", `/rest/api/2/issue/${key}?fields=status,issuelinks,comment`);
    if (issue.status !== 200) return { code: 2, lines: [`Jira answered ${issue.status} for ${key}`] };
    const { status, issuelinks = [], comment: { comments = [], total = 0 } = {} } = issue.json().fields ?? {};
    const read = comments.map(({ id, body }) => ({ id, ...unverifiedIn(body) }));
    const marks = status?.name === "Review" ? [] : [status?.name];
    if (total > comments.length) marks.push(`Jira gave ${comments.length} of its ${total} comments`);
    else if (comments.length === 0) marks.push("no comments");
    const named = marks.length > 0 ? `${key} (${marks.join(", ")})` : key;
    if (total > comments.length || !read.some((c) => c.answered)) {
      unread.push(named);
      continue;
    }
    // A later landing comment may repeat what is still open, word for word.
    const checks = new Map(read.flatMap((c) => c.checks).map((lines) => [lines.join("\n"), lines]));
    const notes = [
      ...read.flatMap((c) => c.settled.map((lines) => `  Comment ${c.id} calls settled: ${lines.join(" ")}`)),
      ...read.flatMap((c) => c.outside.map((line) => `  Comment ${c.id} says elsewhere: ${aroundMention(line)}`)),
    ];
    if (checks.size === 0 && notes.length === 0) {
      clear.push(named);
      continue;
    }
    const linked = issuelinks.map((l) => l.outwardIssue ?? l.inwardIssue).filter((i) => i && i.fields?.status?.name !== "Done");
    open.push(named, ...[...checks.values()].flatMap(([head, ...nested]) => [`  * ${head}`, ...nested.map((n) => `    ** ${n}`)]),
      ...notes, ...linked.map((i) => `  Open linked ticket: ${i.key} ${i.fields?.summary}`));
  }
  const lines = [`Read ${keys.length} ticket${keys.length === 1 ? "" : "s"} of ${from}..${to}.`, ...open];
  if (clear.length > 0) lines.push(`Nothing left unverified: ${clear.join(", ")}`);
  if (unread.length > 0) lines.push(`No Unverified heading, so read these yourself: ${unread.join(", ")}`);
  return { code: 0, lines };
}

function subjectsOf(cwd, revisions) {
  const log = spawnSync("git", ["log", "--format=%s", ...revisions], { cwd, encoding: "utf8" });
  return log.status === 0 ? { subjects: log.stdout.split("\n") }
    : { error: `git log ${revisions.join(" ")} failed: ${log.stderr.trim()}` };
}

// What close, drop, audit and unverified read from git before Jira is asked: a refusal or a failure as a result, else what they need.
function fromGit(command, rest, cwd) {
  if (command === "close" || command === "drop") {
    // Branches and their remote copies, not the stash or other refs: a commit on a branch is work that ships.
    const log = subjectsOf(cwd, ["--branches", "--remotes"]);
    if (log.error) return { result: { code: 2, lines: [log.error] } };
    const naming = log.subjects.find((s) => ticketKeys([s]).includes(rest[0]));
    if (naming === undefined) return {};
    return { result: { code: 1, lines: [`${rest[0]}: not ${command === "close" ? "closed" : "dropped"}, since "${naming}" `
      + "names it: /deploy moves it to Done when a release ships it."] } };
  }
  let from = rest[0];
  if (from === undefined) {
    const tag = spawnSync("git", ["describe", "--tags", "--abbrev=0", "--match", "v*", "HEAD"], { cwd, encoding: "utf8" });
    if (tag.status !== 0) return { result: { code: 2, lines: [`no version tag to start from: ${tag.stderr.trim()}`] } };
    from = tag.stdout.trim();
  }
  const to = rest[1] ?? "HEAD";
  const log = subjectsOf(cwd, [`${from}..${to}`]);
  if (log.error) return { result: { code: 2, lines: [log.error] } };
  return { range: { from, to, keys: ticketKeys(log.subjects) } };
}

/**
 * 0 when everything asked was done or read, or audit found everything in step, 1 when close or drop refused, audit listed a
 * ticket or estimate left one as it was, 2 when an argument was malformed, move was asked for Done, or git or Jira
 * refused or could not be asked.
 */
export async function run(args, { configPath, cwd }) {
  const [command, ...rest] = args;
  if (command === "tickets") {
    if (rest.length !== 2) return { code: 2, lines: [USAGE] };
    const log = subjectsOf(cwd, [`${rest[0]}..${rest[1]}`]);
    return log.error ? { code: 2, lines: [log.error] } : { code: 0, lines: [ticketKeys(log.subjects).join(" ")] };
  }
  const recordArgs = command === "record" && rest.length >= 3 && VERSION.test(rest[0]) && DATE.test(rest[1])
    && rest[2].trim() !== "" && rest.slice(3).every((k) => KEY.test(k));
  const doneArgs = command === "done" && rest.length >= 2 && VERSION.test(rest[0]) && rest.slice(1).every((k) => KEY.test(k));
  const keyAndReason = rest.length === 2 && KEY.test(rest[0]) && rest[1].trim() !== "";
  const closeArgs = command === "close" && keyAndReason;
  const dropArgs = command === "drop" && keyAndReason;
  const auditArgs = command === "audit" && rest.length <= 1;
  const unverifiedArgs = command === "unverified" && (rest.length === 1 || rest.length === 2);
  const pairs = rest.map((arg) => ESTIMATE.exec(arg)).map((m) => m && [m[1], Number(m[2])]);
  const estimateArgs = command === "estimate" && pairs.length > 0 && pairs.every((p) => p && SCALE.has(p[1]));
  // The words after the key are one status, so an unquoted In Progress reads as the quoted one.
  const asked = command === "move" && rest.length >= 2 && KEY.test(rest[0])
    ? rest.slice(1).join(" ").trim().replace(/\s+/g, " ").toLowerCase() : undefined;
  if (DONE.has(asked)) {
    return { code: 2, lines: [`${rest[0]}: not moved, since move never takes a ticket to Done. done <vX.Y.Z> <key> moves `
      + "it there once a release ships it, close <key> <reason> when its work was done with no commit to name it, and "
      + "drop <key> <reason> when it delivered nothing."] };
  }
  const target = MOVES.get(asked);
  if (!recordArgs && !doneArgs && !closeArgs && !dropArgs && !auditArgs && !unverifiedArgs && !estimateArgs && !target) {
    return { code: 2, lines: [USAGE] };
  }
  const { result, range } = closeArgs || dropArgs || auditArgs || unverifiedArgs ? fromGit(command, rest, cwd) : {};
  if (result) return result;
  let jira;
  try {
    jira = jiraFrom(JSON.parse(readFileSync(configPath, "utf8")));
  } catch {
    jira = null;
  }
  if (!jira) return { code: 2, lines: [`no jira-confluence MCP server with JIRA_URL and JIRA_PERSONAL_TOKEN in ${configPath}`] };
  const call = client(jira);
  try {
    if (recordArgs) return await record(call, rest);
    if (doneArgs) return await done(call, rest);
    if (closeArgs) return await close(call, rest);
    if (estimateArgs) return await estimate(call, pairs);
    if (target) return await move(call, rest[0], target);
    if (unverifiedArgs) return await unverified(call, range);
    return await (dropArgs ? drop(call, rest) : audit(call, range));
  } catch (error) {
    return { code: 2, lines: [`Jira could not be asked: ${error.message}`] };
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const configPath = process.env.JCLAW_CLAUDE_JSON ?? join(homedir(), ".claude.json");
  const { code, lines } = await run(process.argv.slice(2), { configPath, cwd: process.cwd() });
  (code === 2 ? process.stderr : process.stdout).write(`${lines.join("\n")}\n`);
  // Not process.exit, which drops whatever a pipe has not taken yet (JF-1653).
  process.exitCode = code;
}
