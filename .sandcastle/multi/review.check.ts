import "./check-home.ts";
import assert from "node:assert/strict";
import { test } from "node:test";
import type { ReviewPoint, ReviewResult } from "./contract.ts";
import { firstReview, mergeRefusal, pointsToRule, reviewSection, secondReview, type Run } from "./review.ts";

// The points JF-1751's own review left: 15 of its 24 dismissed, 8 of those because of the spec its agent had written,
// and 3 deferred. The log it kept does not say where a reason comes from, so `from` is read out of each reason here.
const row = (outcome: ReviewPoint["outcome"], rating: ReviewPoint["rating"], from: ReviewPoint["from"], point: string, reason: string): ReviewPoint => ({ point, outcome, rating, reason, from });
const JF_1751: ReviewPoint[] = [
  { ...row("deferred", "medium", "code", "A chat that starts while the restart waits is cut off", "the fix has to decide what becomes of a restart already accepted"), where: "app/services/RestartService.java:307" },
  row("dismissed", "none", "spec", "The refusal shows the operator the names of API fields", "the spec fixes the message word for word"),
  row("dismissed", "low", "code", "The panel ignores the chats a refusal lists", "the next press reads them again"),
  row("dismissed", "low", "code", "A body that is not a JSON object confirms nothing", "any live chat still refuses the restart"),
  row("dismissed", "none", "spec", "An upgrade still cuts chats off", "the spec's intent excludes the upgrade"),
  row("dismissed", "none", "spec", "The dialog leaves out how long a chat has run", "the spec fixes the sentence"),
  row("dismissed", "none", "spec", "A chat's preview is shown as its title", "the spec names that field"),
  row("dismissed", "none", "spec", "The conversation's id goes into every agent's prompt", "the spec asks for the line"),
  row("dismissed", "none", "spec", "The skill's version skips a number", "the spec's design notes say so"),
  row("dismissed", "low", "code", "Two test files import one helper differently", "nothing reads the difference"),
  row("deferred", "medium", "code", "A chat goes live between the check and the restart", "the same cause as the first point"),
  row("dismissed", "low", "code", "Invalid JSON is taken for no confirmation", "any live chat still refuses the restart"),
  row("dismissed", "none", "spec", "The chats are checked before a restart that is already pending", "the spec sets the order"),
  row("dismissed", "low", "code", "A chat that ends during the read is still listed", "one stale row for less than a millisecond"),
  row("deferred", "medium", "code", "The check does not run again after the wait", "the same cause as the first point"),
  row("dismissed", "none", "spec", "The asking chat is reported even when it is idle", "it matches the spec"),
  row("dismissed", "low", "code", "Other malformed bodies have no test", "any live chat still refuses the restart"),
  row("dismissed", "none", "rules", "The panel's tests make the refusal up", "AGENTS.md puts a page's handling in a vitest file and the server's in a backend test"),
];
const ON_THE_SPEC = JF_1751.filter((p) => p.from === "spec");

const run = (tag: string, answer: unknown, commits: unknown[] = []): Run => ({ stdout: `Done.\n<${tag}>${typeof answer === "string" ? answer : JSON.stringify(answer)}</${tag}>\n<promise>COMPLETE</promise>`, commits });
const review = (points: unknown[], commits: unknown[] = [], own: unknown[] = []) => run("review", { points, own }, commits);
// An agent that answers each further message with the next of `answers`, and what it was told.
const agent = (...answers: Run[]) => {
  const told: string[] = [];
  const again = async (message: string) => {
    told.push(message);
    const next = answers.shift();
    if (!next) throw new Error(`asked once too often: ${message}`);
    return next;
  };
  return { told, again };
};
const never = agent().again;
// A second reviewer that lets every point it is asked about stand, for the builder's own reason.
const agrees = (points: ReviewPoint[]) => review(points.map(({ outcome, rating, reason, from }, i) => ({ id: `P${i + 1}`, ruling: "stands", outcome, rating, reason, from })));
const one = (over: Partial<ReviewPoint> = {}): ReviewPoint => ({ ...row("dismissed", "low", "code", "A", "a"), ...over });
const stands = (over: object = {}) => ({ id: "P1", ruling: "stands", outcome: "dismissed", rating: "low", reason: "I read it", from: "code", ...over });

test("JF-1751: the 8 dismissals that cite the agent's spec are reopened, though the second reviewer agrees with each", async () => {
  assert.equal(JF_1751.length, 18);
  assert.equal(ON_THE_SPEC.length, 8);
  const { told, again } = agent(agrees(ON_THE_SPEC));
  const result = await secondReview(JF_1751, agrees(JF_1751), again);
  assert.deepEqual(result.reopened, ON_THE_SPEC);
  assert.deepEqual(result.standing, JF_1751.filter((p) => p.from !== "spec"));
  assert.equal(told.length, 1);
  assert.equal(told[0].endsWith(`\n\n${pointsToRule(ON_THE_SPEC)}`), true);
});

test("JF-1751: the second reviewer reads all 18 points, and the 8 that rest on the spec come open and without their excuse", () => {
  const read = pointsToRule(JF_1751).split("\n").map((l) => JSON.parse(l));
  assert.deepEqual(read, JF_1751.map(({ point, where, outcome, rating, reason, from }, i) => ({
    id: `P${i + 1}`,
    point,
    ...(where ? { where } : {}),
    ...(from === "spec" ? { open: "the only reason given was the builder's own spec" } : { outcome, rating, reason, from }),
  })));
  assert.equal(pointsToRule([]), "None.");
});

test("JF-1751: an open point ends fixed, or stands for the reason the second reviewer found itself", async () => {
  const [, upgrade, ...rest] = ON_THE_SPEC;
  const inTheTicket = { outcome: "dismissed", rating: "none", reason: "the ticket is about the restart alone", from: "ticket" };
  const { again } = agent(review([{ id: "P1", ruling: "fixed" }, { id: "P2", ruling: "stands", ...inTheTicket }, ...rest.map((_, i) => ({ id: `P${i + 3}`, ruling: "fixed" }))], ["c1"]));
  assert.deepEqual(await secondReview(JF_1751, agrees(JF_1751), again), {
    standing: [...JF_1751.filter((p) => p.from !== "spec"), { point: upgrade.point, ...inTheTicket }],
    reopened: [],
  });
});

test("a point the second reviewer rules on in one go needs no second message", async () => {
  assert.deepEqual(await secondReview([one(), one({ from: "spec" })], review([{ id: "P1", ruling: "fixed" }, { ...stands(), id: "P2", from: "rules" }], ["c1"]), never), {
    standing: [one({ reason: "I read it", from: "rules" })],
    reopened: [],
  });
  assert.deepEqual(await secondReview([], review([]), never), { standing: [], reopened: [] });
});

test("a point is still open when it has no ruling, is called fixed without a commit, or was reopened", async () => {
  const points = [one({ point: "A" }), one({ point: "B" }), one({ point: "C", from: "spec" })];
  // C's reason is the second reviewer's now, no longer the spec.
  const said = [{ id: "P2", ruling: "fixed" }, { id: "P3", ruling: "reopened", reason: "it needs a decision" }];
  const expected: ReviewPoint[] = [points[0], points[1], { ...points[2], reason: "it needs a decision", from: "code" }];
  const { told, again } = agent(review(said));
  assert.deepEqual(await secondReview(points, review(said), again), { standing: [], reopened: expected });
  assert.equal(told[0].endsWith(`\n\n${pointsToRule(expected)}`), true);
  // The same answers after a commit leave B fixed, whichever of the reviewer's runs made it.
  assert.deepEqual((await secondReview(points, review(said, ["c1"]), agent(review([], [])).again)).reopened, [expected[0], expected[2]]);
  assert.deepEqual((await secondReview([points[1]], review([]), agent(review([{ id: "P1", ruling: "fixed" }], ["c1"])).again)).reopened, []);
});

test("the second reviewer can make a point count for more, never for less", async () => {
  const after = async (was: Partial<ReviewPoint>, now: object) => {
    const { standing: [{ outcome, rating }] } = await secondReview([one(was)], review([stands(now)]), never);
    return `${outcome} ${rating}`;
  };
  assert.equal(await after({ outcome: "deferred", rating: "medium" }, { outcome: "dismissed", rating: "none" }), "deferred medium");
  assert.equal(await after({ outcome: "dismissed", rating: "low" }, { outcome: "deferred", rating: "high" }), "deferred high");
  assert.equal(await after({ outcome: "dismissed", rating: "none" }, { outcome: "dismissed", rating: "low" }), "dismissed low");
});

test("a point the second reviewer raises itself is listed too, and is open when only the builder's words excuse it", async () => {
  const own = [one({ point: "mine", where: "a.ts:1", outcome: "deferred", rating: "high" }), one({ point: "theirs", from: "spec" })];
  assert.deepEqual(await secondReview([], review([], [], own), agent(review([])).again), { standing: [own[0]], reopened: [own[1]] });
});

test("the first review's points come back as the agent listed them, each on one line", async () => {
  const listed = [{ ...one({ point: " A\n  chat  is cut off ", where: "a.ts:1" }), note: "extra" }, one({ outcome: "deferred", rating: "medium" })];
  assert.deepEqual(await firstReview(run("points", listed), never), [one({ point: "A chat is cut off", where: "a.ts:1" }), listed[1]]);
  assert.deepEqual(await firstReview(run("points", "[]"), never), []);
  // The last block counts: an agent may quote the format first.
  assert.deepEqual(await firstReview({ stdout: `<points>[]</points>${run("points", [one()]).stdout}`, commits: [] }, never), [one()]);
});

test("an answer that cannot be read goes back once with the reason, and is never taken for no points", async () => {
  const refusal = async (first: Run) => {
    const { told, again } = agent(run("points", "[]"));
    assert.deepEqual(await firstReview(first, again), []);
    return told[0].match(/^Your answer was not accepted: (.*)\. Output the whole corrected <points> block, then <promise>COMPLETE<\/promise>\.$/)?.[1];
  };
  const { reason: _, ...unexplained } = one();
  assert.equal(await refusal({ stdout: "All done.", commits: [] }), "there is no <points> block");
  assert.equal(await refusal(run("points", [unexplained])), "<points>: [0].reason is missing");
  assert.equal(await refusal(run("points", [one({ reason: " " })])), "<points>: [0].reason must say something");
  assert.equal(await refusal(run("points", [{ ...one(), from: "plan" }])), '<points>: [0].from Invalid option: expected one of "ticket"|"rules"|"code"|"spec"');
  assert.match((await refusal(run("points", "none")))!, /^<points> is not valid JSON: /);
  await assert.rejects(firstReview(run("points", "none"), agent({ stdout: "Sorry.", commits: [] }).again), { message: "there is no <points> block" });
  await assert.rejects(secondReview([], run("review", "{}"), agent(run("review", "{}")).again), { message: "<review>: points is missing; own is missing" });
});

test("a point of medium or high harm cannot be dismissed, by either review", async () => {
  const misfit = "is dismissed at medium or high harm: such a point is fixed or deferred";
  for (const rating of ["none", "low"] as const) assert.deepEqual(await firstReview(run("points", [one({ rating })]), never), [one({ rating })]);
  for (const rating of ["medium", "high"] as const) {
    const wrong = run("points", [one({ rating })]);
    await assert.rejects(firstReview(wrong, agent(wrong).again), { message: `<points>: [0] ${misfit}` });
    assert.deepEqual(await firstReview(run("points", [one({ rating, outcome: "deferred" })]), never), [one({ rating, outcome: "deferred" })]);
    const ruling = review([stands({ rating })]);
    await assert.rejects(secondReview([one()], ruling, agent(ruling).again), { message: `<review>: points[0] ${misfit}` });
  }
});

test("a story BMAD built must list each finding its triage log leaves, in the last review pass", async () => {
  const logged = (p: ReviewPoint) => `  - \`[${p.rating === "none" ? "false" : p.rating}]\` \`[${p.outcome === "deferred" ? "defer" : "reject"}]\` (blind) ${p.point} — ${p.reason}`;
  const spec = [
    "## Review Triage Log", "", "### 2026-12-29 — Review pass", "- findings:", logged(JF_1751[0]), "",
    "### 2026-12-30 — Review pass", "- verdicts: 19 findings", "- findings:", ...JF_1751.map(logged), "  - `[low]` `[patch]` (edge) A comment claims too much — reworded", "", "## Auto Run Result", "", "Status: done",
  ].join("\n");
  assert.deepEqual(await firstReview(run("points", JF_1751), never, spec), JF_1751);
  const { told, again } = agent(run("points", JF_1751));
  assert.deepEqual(await firstReview(run("points", JF_1751.slice(1)), again, spec), JF_1751);
  assert.equal(told[0], "Your answer was not accepted: <points> holds 17 of the 18 findings the review triage log rejects or defers. Output the whole corrected <points> block, then <promise>COMPLETE</promise>.");
});

const markup = { code: (t: string) => `{{${t}}}`, heading: (t: string) => `h4. ${t}`, bullet: (t: string) => `* ${t}`, met: "(/)", unmet: "(x)" };

test("the ticket comment lists each point that stays, worst first, with its reason, or says there is none", () => {
  const result: ReviewResult = {
    standing: [one({ point: "A.", rating: "none" }), one({ point: "B", from: "rules" }), one({ point: "C", outcome: "deferred", rating: "low" }), one({ point: "D", where: "d.ts:4", outcome: "deferred", rating: "medium", from: "ticket" })],
    reopened: [one({ point: "E", from: "spec" })],
  };
  assert.deepEqual(reviewSection(result, markup), [
    "",
    "h4. Review points left unfixed",
    "* Still open: E. The builder's own spec: a",
    "* Deferred, medium harm: D (d.ts:4). The ticket: a",
    "* Deferred, low harm: C. The code: a",
    "* Dismissed, low harm: B. The rules: a",
    "* Dismissed, no harm: A. The code: a",
  ]);
  assert.deepEqual(reviewSection({ standing: [], reopened: [] }, markup), ["", "h4. Review points left unfixed", "None: no review point was dismissed or deferred."]);
});

test("a story with a deferred point of medium harm is not merged by the factory, whatever its label", () => {
  const brief = { acceptanceCriteria: [{ criterion: "AC 1", met: true }] };
  const refusal = (standing: ReviewPoint[], reopened: ReviewPoint[] = []) => mergeRefusal({ brief, review: { standing, reopened } }, []);
  const held = (names: string) => `it defers review points of medium or high harm, which you must settle first: ${names}`;
  assert.equal(refusal([]), undefined);
  assert.equal(refusal([one({ outcome: "deferred", rating: "none" }), one({ outcome: "deferred", rating: "low" }), one({ rating: "low" })]), undefined);
  assert.equal(refusal([one({ outcome: "deferred", rating: "medium", where: "a.ts:1" }), one()]), held("A (a.ts:1)"));
  assert.equal(refusal([one({ outcome: "deferred", rating: "high" })]), held("A"));
  assert.equal(refusal(JF_1751.filter((p) => p.from !== "spec")), held(
    "A chat that starts while the restart waits is cut off (app/services/RestartService.java:307); A chat goes live between the check and the restart; The check does not run again after the wait"));
  assert.equal(refusal([], [one()]), "review points are still open: A");
  assert.equal(mergeRefusal({ brief }, []), "its report does not say which review points were left unfixed");
  assert.equal(mergeRefusal({ brief, review: { standing: [], reopened: [] } }, ["package.json"]), "it changes files that run on your Mac once merged, which a human must read first: package.json");
  assert.equal(mergeRefusal(undefined, []), "this harness has no report for it, so another developer's factory built it");
});
