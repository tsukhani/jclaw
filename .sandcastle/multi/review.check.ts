import "./check-home.ts";
import assert from "node:assert/strict";
import { test } from "node:test";
import type { ReviewPoint, ReviewResult } from "./contract.ts";
import { UNLISTED, firstReview, mergeRefusal, pointsToRule, reviewSection, secondReview, type Run } from "./review.ts";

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

const C1 = "c1f0a96b1d3e5f708192a3b4c5d6e7f801234567";
const C2 = "c2f0a96b1d3e5f708192a3b4c5d6e7f801234567";
const run = (tag: string, answer: unknown, commits: string[] = []): Run => ({ stdout: `Done.\n<${tag}>${typeof answer === "string" ? answer : JSON.stringify(answer)}</${tag}>\n<promise>COMPLETE</promise>`, commits: commits.map((sha) => ({ sha })) });
const review = (points: unknown[], commits: string[] = [], own: unknown[] = []) => run("review", { points, own }, commits);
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
const fixed = (id: string, commit = C1) => ({ id, ruling: "fixed", commit });
const ids = (message: string) => message.split("\n\n").at(-1)!.split("\n").map((l) => JSON.parse(l)).map(({ id, point }) => `${id} ${point}`);
const brief = { acceptanceCriteria: [{ criterion: "AC 1", met: true }] };

test("JF-1751: the 8 dismissals that cite the agent's spec are reopened, though the second reviewer agrees with each", async () => {
  assert.equal(JF_1751.length, 18);
  assert.equal(ON_THE_SPEC.length, 8);
  const { told, again } = agent(agrees(JF_1751));
  const result = await secondReview(JF_1751, agrees(JF_1751), again);
  assert.deepEqual(result, { standing: JF_1751.filter((p) => p.from !== "spec"), reopened: ON_THE_SPEC, fixed: [] });
  assert.equal(told.length, 1);
  // Under the ids the reviewer knows them by.
  const open = pointsToRule(JF_1751).split("\n").filter((l) => JSON.parse(l).open);
  assert.equal(open.length, 8);
  assert.equal(told[0].endsWith(`\n\n${open.join("\n")}`), true);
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
  const [names, upgrade, ...rest] = ON_THE_SPEC;
  const idOf = (p: ReviewPoint) => `P${JF_1751.indexOf(p) + 1}`;
  const inTheTicket = { outcome: "dismissed", rating: "none", reason: "the ticket is about the restart alone", from: "ticket" };
  const { again } = agent(review([fixed(idOf(names)), { id: idOf(upgrade), ruling: "stands", ...inTheTicket }, ...rest.map((p) => fixed(idOf(p)))], [C1]));
  assert.deepEqual(await secondReview(JF_1751, agrees(JF_1751), again), {
    standing: [...JF_1751.filter((p) => p.from !== "spec"), { point: upgrade.point, ...inTheTicket }],
    reopened: [],
    fixed: [names, ...rest].map((p) => ({ ...p, commit: C1 })),
  });
});

test("a point the second reviewer rules on in one go needs no second message", async () => {
  assert.deepEqual(await secondReview([one(), one({ from: "spec" })], review([fixed("P1"), { ...stands(), id: "P2", from: "rules" }], [C1]), never), {
    standing: [one({ reason: "I read it", from: "rules" })],
    reopened: [],
    fixed: [{ ...one(), commit: C1 }],
  });
  assert.deepEqual(await secondReview([], review([]), never), { standing: [], reopened: [], fixed: [] });
});

test("a point is still open when it has no ruling, or was reopened", async () => {
  const points = [one({ point: "A" }), one({ point: "B", from: "spec" })];
  const said = [{ id: "P2", ruling: "reopened", reason: "it needs a decision" }];
  // B's reason is the second reviewer's now, no longer the spec.
  const expected: ReviewPoint[] = [points[0], { ...points[1], reason: "it needs a decision", from: "code" }];
  const { told, again } = agent(review(said));
  assert.deepEqual(await secondReview(points, review(said), again), { standing: [], reopened: expected, fixed: [] });
  assert.equal(told[0].endsWith(`\n\n${pointsToRule(expected)}`), true);
});

test("a point is fixed only by a commit the review made, which the ruling names", async () => {
  const after = async (commit: string, commits: string[]) => {
    const ruling = review([fixed("P1", commit)], commits);
    const result = await secondReview([one()], ruling, agent(ruling).again);
    assert.equal(result.reopened.length + result.fixed.length, 1);
    return result.fixed[0]?.commit;
  };
  assert.equal(await after(C2, [C1, C2]), C2);
  assert.equal(await after(C1.slice(0, 7), [C1]), C1);
  assert.equal(await after(C1.slice(0, 6), [C1]), undefined);
  assert.equal(await after("", [C1]), undefined);
  assert.equal(await after(`${C1}0`, [C1]), undefined);
  assert.equal(await after(C2, [C1]), undefined);
  assert.equal(await after(C1, []), undefined);
  // Whichever of the reviewer's runs made it, one that only corrects an answer included.
  assert.deepEqual((await secondReview([one()], review([]), agent(review([fixed("P1")], [C1])).again)).fixed, [{ ...one(), commit: C1 }]);
  assert.deepEqual((await secondReview([one()], { stdout: "Done.", commits: [{ sha: C2 }] }, agent(review([fixed("P1", C2)])).again)).fixed, [{ ...one(), commit: C2 }]);
});

test("a commit for one point does not settle another that is called fixed", async () => {
  const points = [one({ point: "small" }), one({ point: "harmful", outcome: "deferred", rating: "medium" })];
  const said = review([fixed("P1"), fixed("P2", C2)], [C1]);
  const result = await secondReview(points, said, agent(said).again);
  assert.deepEqual(result, { standing: [], reopened: [points[1]], fixed: [{ ...points[0], commit: C1 }] });
  assert.equal(mergeRefusal({ brief, review: result, repairedTests: [] }, []), "review points are still open: harmful");
});

test("a point the reviewer reopened is not fixed by its word alone in the second round", async () => {
  const points = [one({ point: "small" }), one({ point: "harmful", outcome: "deferred", rating: "medium" })];
  const first = review([fixed("P1"), { id: "P2", ruling: "reopened", reason: "needs a decision" }], [C1]);
  const result = await secondReview(points, first, agent(review([fixed("P2", C2)])).again);
  assert.deepEqual(result.reopened, [{ ...points[1], reason: "needs a decision", from: "code" }]);
  assert.equal(mergeRefusal({ brief, review: result, repairedTests: [] }, []), "review points are still open: harmful");
});

test("an open point keeps its id in the second round, and one the reviewer raised gets the next free one", async () => {
  const points = [one({ point: "one" }), one({ point: "two" }), one({ point: "three" })];
  const { told, again } = agent(review([stands({ id: "P2", reason: "about two" }), stands({ id: "P3", reason: "about three" }), stands({ id: "P4", reason: "about mine" })]));
  const { standing, reopened } = await secondReview(points, review([stands()], [], [one({ point: "mine", from: "spec" })]), again);
  assert.deepEqual(ids(told[0]), ["P2 two", "P3 three", "P4 mine"]);
  assert.deepEqual(standing.map((p) => `${p.point}: ${p.reason}`), ["one: I read it", "two: about two", "three: about three", "mine: about mine"]);
  assert.deepEqual(reopened, []);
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
  assert.deepEqual(await secondReview([], review([], [], own), agent(review([])).again), { standing: [own[0]], reopened: [own[1]], fixed: [] });
});

test("a point of its own that the reviewer repeats is listed once, unless it now counts for more", async () => {
  const mine = one({ point: "mine", where: "a.ts:1" });
  const theirs = one({ point: "theirs", from: "spec" });
  const elsewhere = one({ point: "mine", where: "b.ts:1" });
  const worse = one({ point: "mine", where: "a.ts:1", outcome: "deferred", rating: "medium" });
  const after = (again: ReviewPoint[]) => secondReview([], review([], [], [mine, theirs]), agent(review([fixed("P1")], [C1], again)).again);
  assert.deepEqual(await after([mine, theirs]), { standing: [mine], reopened: [], fixed: [{ ...theirs, commit: C1 }] });
  assert.deepEqual((await after([elsewhere, worse])).standing, [mine, elsewhere, worse]);
});

test("a rework answers for the points its earlier submission left, which its own commits may have fixed", async () => {
  const earlier: ReviewResult = { standing: [one({ point: "D", outcome: "deferred", rating: "medium" })], reopened: [one({ point: "E" })], fixed: [] };
  const points = [...earlier.reopened, ...earlier.standing, one({ point: "new" })];
  const said = review([fixed("P1", C1), stands({ id: "P3" })], [C1]);
  assert.deepEqual(await secondReview(points, said, agent(review([])).again), {
    standing: [one({ point: "new", reason: "I read it" })],
    reopened: earlier.standing,
    fixed: [{ ...earlier.reopened[0], commit: C1 }],
  });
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
    const { told, again } = agent(run("points", [one()]));
    assert.deepEqual(await firstReview(first, again), [one()]);
    return told[0].match(/^Your answer was not accepted: (.*)\. Output the whole corrected <points> block, with every point it held and none at a lower rating, then <promise>COMPLETE<\/promise>\.$/)?.[1];
  };
  const { reason: _, ...unexplained } = one();
  assert.equal(await refusal({ stdout: "All done.", commits: [] }), "there is no <points> block");
  assert.equal(await refusal(run("points", [unexplained])), "<points>: [0].reason is missing");
  assert.equal(await refusal(run("points", [one({ reason: " " })])), "<points>: [0].reason must say something");
  assert.equal(await refusal(run("points", [{ ...one(), from: "plan" }])), '<points>: [0].from Invalid option: expected one of "ticket"|"rules"|"code"|"spec"');
  assert.match((await refusal(run("points", "none")))!, /^<points> is not valid JSON: /);
  await assert.rejects(firstReview(run("points", "none"), agent({ stdout: "Sorry.", commits: [] }).again), { message: "there is no <points> block" });
  await assert.rejects(secondReview([], run("review", "{}"), agent(run("review", "{}")).again), { message: "<review>: points is missing; own is missing" });
  const { commit: _c, ...unproven } = fixed("P1");
  await assert.rejects(secondReview([one()], review([unproven]), agent(review([unproven])).again), { message: "<review>: points[0].commit is missing" });
});

test("a point dismissed at medium or high harm is read as deferred, by either review, and is not asked for again", async () => {
  for (const rating of ["none", "low"] as const) {
    assert.deepEqual(await firstReview(run("points", [one({ rating })]), never), [one({ rating })]);
    assert.deepEqual((await secondReview([], review([], [], [one({ rating })]), never)).standing, [one({ rating })]);
  }
  for (const rating of ["medium", "high"] as const) {
    const deferred = one({ rating, outcome: "deferred" });
    assert.deepEqual(await firstReview(run("points", [one({ rating })]), never), [deferred]);
    const own = await secondReview([], review([], [], [one({ rating })]), never);
    assert.deepEqual(own.standing, [deferred]);
    assert.equal(mergeRefusal({ brief, review: own, repairedTests: [] }, []), "it defers review points of medium or high harm, which you must settle first: A");
    assert.deepEqual((await secondReview([one()], review([stands({ rating })]), never)).standing, [{ ...deferred, reason: "I read it" }]);
  }
});

test("a corrected answer can neither drop a point the refused one held nor lower its harm", async () => {
  const { reason: _, ...unexplained } = one({ point: "harmful", outcome: "deferred", rating: "medium" });
  const lost = (tag: string) => ({ message: `the corrected <${tag}> block drops a point the refused one held, or rates it lower` });
  const whole = one({ point: "harmful", outcome: "deferred", rating: "medium" });
  const notJson = `[${JSON.stringify(whole)}, ${JSON.stringify(one())},]`;
  const ways: [string, (points: unknown) => Run, (first: Run, second: Run) => Promise<ReviewPoint[]>][] = [
    ["points", (points) => run("points", points), (first, second) => firstReview(first, agent(second).again)],
    ["review", (own) => run("review", typeof own === "string" ? `{ "points": [], "own": ${own} }` : { points: [], own }), async (first, second) => (await secondReview([], first, agent(second).again)).standing],
  ];
  for (const [tag, say, read] of ways) {
    assert.deepEqual(await read(say([one(), unexplained]), say([one(), whole])), [one(), whole]);
    await assert.rejects(read(say([one(), unexplained]), say([one()])), lost(tag));
    await assert.rejects(read(say([one(), { ...whole, from: "plan" }]), say([one(), { ...whole, rating: "low" }])), lost(tag));
    // One that names no point, one that is not in a list, and one in a block that is no JSON count too.
    const { point: _p, ...unnamed } = one();
    await assert.rejects(read(say([unnamed]), say([])), lost(tag));
    await assert.rejects(read(say(one()), say([])), lost(tag));
    assert.deepEqual(await read(say(notJson), say([whole, one()])), [whole, one()]);
    await assert.rejects(read(say(notJson), say([whole])), lost(tag));
    await assert.rejects(read(say(notJson), say([{ ...whole, rating: "low" }, one()])), lost(tag));
  }
  // A ruling is no point of its own: one that leaves `own` out has dropped nothing when it adds an empty one.
  const bare = run("review", { points: [stands({ rating: "high" })] });
  assert.deepEqual((await secondReview([one()], bare, agent(review([stands({ rating: "high" })])).again)).standing, [one({ outcome: "deferred", rating: "high", reason: "I read it" })]);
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
  assert.equal(told[0], "Your answer was not accepted: <points>: holds 17 of the 18 findings the review triage log rejects or defers. Output the whole corrected <points> block, with every point it held and none at a lower rating, then <promise>COMPLETE</promise>.");
});

const markup = { code: (t: string) => `{{${t}}}`, heading: (t: string) => `h4. ${t}`, bullet: (t: string) => `* ${t}`, met: "(/)", unmet: "(x)" };

test("the ticket comment lists each point that stays, worst first, with its reason, or says there is none", () => {
  const result: ReviewResult = {
    standing: [one({ point: "A.", rating: "none" }), one({ point: "B", from: "rules" }), one({ point: "C", outcome: "deferred", rating: "low" }), one({ point: "D", where: "d.ts:4", outcome: "deferred", rating: "medium", from: "ticket" })],
    reopened: [one({ point: "E", from: "spec" })],
    fixed: [],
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
  assert.deepEqual(reviewSection({ standing: [], reopened: [], fixed: [] }, markup), ["", "h4. Review points left unfixed", "None: no review point was dismissed or deferred."]);
});

test("the ticket comment names the commit of each harmful point the second reviewer calls fixed, and the merge does not wait for it", () => {
  const settled = (over: Partial<ReviewPoint>, commit: string) => ({ ...one({ outcome: "deferred", ...over }), commit });
  const result: ReviewResult = { standing: [], reopened: [], fixed: [settled({ point: "A", rating: "low" }, C1), settled({ point: "B.", where: "b.ts:2", rating: "medium" }, C1), settled({ point: "C", rating: "high" }, C2)] };
  assert.deepEqual(reviewSection(result, markup), [
    "",
    "h4. Review points left unfixed",
    "None: no review point was dismissed or deferred.",
    "",
    "h4. Points of medium or high harm that the second reviewer calls fixed",
    "* B (b.ts:2), by {{c1f0a96b1d}}",
    "* C, by {{c2f0a96b1d}}",
  ]);
  assert.equal(mergeRefusal({ brief, review: result, repairedTests: [] }, []), undefined);
});

test("a story whose builder never gave a list says so, and waits for the operator", () => {
  const result: ReviewResult = { standing: [], reopened: [UNLISTED], fixed: [] };
  assert.equal(reviewSection(result, markup)[2], "* Still open: The builder was cut off before it listed the points it leaves. The code: only the diff can show what they are");
  assert.equal(mergeRefusal({ brief, review: result, repairedTests: [] }, []), "review points are still open: The builder was cut off before it listed the points it leaves");
});

test("a story whose repair rounds changed existing tests is not merged by the factory, nor one whose report does not say", () => {
  const review: ReviewResult = { standing: [], reopened: [], fixed: [] };
  assert.equal(mergeRefusal({ brief, review, repairedTests: [] }, []), undefined);
  assert.equal(mergeRefusal({ brief, review, repairedTests: ["test/a.ts", "test/b.ts"] }, []), "the agent changed existing tests after the factory's checks failed, which a human must read first: test/a.ts, test/b.ts");
  assert.equal(mergeRefusal({ brief, review }, []), "its report does not say whether a repair round changed a test");
});

test("a story with a deferred point of medium harm is not merged by the factory, whatever its label", () => {
  const refusal = (standing: ReviewPoint[], reopened: ReviewPoint[] = []) => mergeRefusal({ brief, review: { standing, reopened, fixed: [] }, repairedTests: [] }, []);
  const held = (names: string) => `it defers review points of medium or high harm, which you must settle first: ${names}`;
  assert.equal(refusal([]), undefined);
  assert.equal(refusal([one({ outcome: "deferred", rating: "none" }), one({ outcome: "deferred", rating: "low" }), one({ rating: "low" })]), undefined);
  assert.equal(refusal([one({ outcome: "deferred", rating: "medium", where: "a.ts:1" }), one()]), held("A (a.ts:1)"));
  assert.equal(refusal([one({ outcome: "deferred", rating: "high" })]), held("A"));
  assert.equal(refusal(JF_1751.filter((p) => p.from !== "spec")), held(
    "A chat that starts while the restart waits is cut off (app/services/RestartService.java:307); A chat goes live between the check and the restart; The check does not run again after the wait"));
  assert.equal(refusal([], [one()]), "review points are still open: A");
  assert.equal(mergeRefusal({ brief }, []), "its report does not say which review points were left unfixed");
  assert.equal(mergeRefusal({ brief, review: { standing: [], reopened: [], fixed: [] } }, ["package.json"]), "it changes files that run on your Mac once merged, which a human must read first: package.json");
  assert.equal(mergeRefusal(undefined, []), "this harness has no report for it, so another developer's factory built it");
});
