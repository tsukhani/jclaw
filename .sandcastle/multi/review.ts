// The review an agent cannot excuse its own choices in: which points its first review left unfixed, how the second
// reviewer rules on each, and what the ticket and an automatic merge make of what stays. A reason that rests on
// something the builder wrote itself never keeps a point closed, whoever gives it.
import { z } from "zod";
import { mergeVerdict, type Report } from "../merge.ts";
import type { Markup } from "../tracker.ts";
import type { Rating, ReviewPoint, ReviewResult } from "./contract.ts";
import { parseJson } from "./settings.ts";

const RATINGS = ["none", "low", "medium", "high"] as const satisfies Rating[];
const weight = (rating: Rating) => RATINGS.indexOf(rating);
const harmful = (p: { rating: Rating }) => weight(p.rating) >= weight("medium");
// How much a point counts for: any deferred one before any dismissed one, then by harm.
const order = (p: ReviewPoint) => weight(p.rating) + (p.outcome === "deferred" ? RATINGS.length : 0);
// Deferred, whatever the agent calls it: dismissed, a harmful point would get past the hold on a merge.
const held = <P extends Pick<ReviewPoint, "outcome" | "rating">>(p: P): P => (harmful(p) ? { ...p, outcome: "deferred" } : p);

// The ticket comment gives each point one line.
const line = z.string().transform((text) => text.replace(/\s+/g, " ").trim()).pipe(z.string().min(1, "must say something"));
const left = {
  outcome: z.enum(["dismissed", "deferred"]),
  rating: z.enum(RATINGS),
  reason: line,
  from: z.enum(["ticket", "rules", "code", "spec"]),
};
const Point = z.object({ point: line, where: line.optional(), ...left }).transform(held);
const Review = z.object({
  points: z.array(
    z.discriminatedUnion("ruling", [
      z.object({ id: z.string(), ruling: z.literal("fixed"), commit: z.string() }),
      z.object({ id: z.string(), ruling: z.literal("stands"), ...left }),
      z.object({ id: z.string(), ruling: z.literal("reopened"), reason: line }),
    ]),
  ),
  own: z.array(Point),
});

// An agent's run, and the way to go on with it: Sandcastle's result and its resume().
export type Run = { stdout: string; commits: readonly { sha: string }[] };
export type Again = (message: string) => Promise<Run>;

// How many points of the agent's own a block holds, and how many of those do medium or high harm, in one the schema
// refused too. One that is no JSON is read by its text, where only such a point has a "point".
const tally = (tag: string, block = ""): [number, number] => {
  try {
    const json = JSON.parse(block);
    const points = [tag === "points" ? json : (json?.own ?? [])].flat();
    return [points.length, points.filter((p) => harmful(p ?? {})).length];
  } catch {
    const points = block.split(/"point"\s*:/).slice(1);
    return [points.length, points.filter((p) => /"rating"\s*:\s*"(medium|high)"/.test(p)).length];
  }
};

// The last <tag> block of `run`. One the schema refuses goes back to the agent once, with why, and may not come back
// with a point gone or made light of.
const answer = async <T>(run: Run, again: Again, tag: "points" | "review", schema: z.ZodType<T>): Promise<T> => {
  const blockOf = ({ stdout }: Run) => [...stdout.matchAll(new RegExp(`<${tag}>([\\s\\S]*?)</${tag}>`, "g"))].at(-1)?.[1];
  const parse = (block: string | undefined): T => {
    if (block === undefined) throw new Error(`there is no <${tag}> block`);
    return parseJson(schema, block, `<${tag}>`, "is not a key it can hold");
  };
  const refused = blockOf(run);
  try {
    return parse(refused);
  } catch (error) {
    const corrected = blockOf(await again(`Your answer was not accepted: ${(error as Error).message}. Output the whole corrected <${tag}> block, with every point it held and none at a lower rating, then <promise>COMPLETE</promise>.`));
    const parsed = parse(corrected);
    const [points, harm] = tally(tag, corrected);
    const [pointsBefore, harmBefore] = tally(tag, refused);
    if (points < pointsBefore || harm < harmBefore) throw new Error(`the corrected <${tag}> block drops a point the refused one held, or rates it lower`);
    return parsed;
  }
};

// The findings that BMAD's triage log, in the spec of a story it built, rejects or defers in its last review pass.
const leftInLog = (spec: string) => spec.split(/^### .*Review pass.*$/m).at(-1)!.match(/^\s*- `\[[^\]]*\]` `\[(reject|defer)\]`/gm)?.length ?? 0;

// The points the builder left, from the end of its own run. Throws when it does not say, which is never "none". Keep the
// list with the story's state: a story resumed from its branch has no builder left to ask. When the builder was cut off
// before it gave one, UNLISTED goes into the result's `reopened`.
export const firstReview = (run: Run, again: Again, bmadSpec = ""): Promise<ReviewPoint[]> => {
  const logged = leftInLog(bmadSpec);
  const error = ({ input }: { input?: unknown }) => `holds ${(input as unknown[]).length} of the ${logged} findings the review triage log rejects or defers`;
  return answer(run, again, "points", z.array(Point).refine((points) => points.length >= logged, { error }));
};
export const UNLISTED: ReviewPoint = {
  point: "The builder was cut off before it listed the points it leaves",
  outcome: "deferred",
  rating: "medium",
  reason: "only the diff can show what they are",
  from: "code",
};

const numbered = (points: ReviewPoint[]) => new Map(points.map((p, i) => [`P${i + 1}`, p]));
// One the builder excused with its own spec is open again, and that excuse is left out, so that it persuades nobody.
const listed = (points: Map<string, ReviewPoint>): string =>
  [...points]
    .map(([id, { point, where, ...excuse }]) => JSON.stringify({ id, point, where, ...(excuse.from === "spec" ? { open: "the only reason given was the builder's own spec" } : excuse) }))
    .join("\n");
// The points as the second reviewer reads them.
export const pointsToRule = (points: ReviewPoint[]): string => listed(numbered(points)) || "None.";

// The second reviewer's ruling on `points`, which its prompt listed with pointsToRule. What is still open goes back to
// it once, to be fixed or to be given a reason that holds; what is open after that is the operator's.
// A rework's `points` start with what its earlier submission left, `reopened` and `standing`. `run.commits` then holds
// every commit made since those were listed, as with a review that was cut off: any of them can be what fixed a point.
export const secondReview = async (points: ReviewPoint[], run: Run, again: Again): Promise<ReviewResult> => {
  const result: Omit<ReviewResult, "reopened"> = { standing: [], fixed: [] };
  const raised: ReviewPoint[] = [];
  let open = numbered(points);
  let ids = points.length;

  const commits = [...run.commits];
  const next: Again = async (message) => {
    const went = await again(message);
    commits.push(...went.commits);
    return went;
  };
  // Git abbreviates an id to 7 characters or more.
  const made = (id: string) => (id.length >= 7 ? commits.find(({ sha }) => sha.startsWith(id))?.sha : undefined);

  const rule = async (from: Run) => {
    const { points: rulings, own } = await answer(from, next, "review", Review);
    const asked = open;
    open = new Map();
    for (const [id, was] of asked) {
      const now = rulings.find((r) => r.id === id);
      const commit = now?.ruling === "fixed" ? made(now.commit) : undefined;
      if (commit) {
        result.fixed.push({ ...was, commit });
      } else if (now?.ruling === "stands" && now.from !== "spec") {
        // The second reviewer can make a point count for more, never for less: a harmful deferred one is the operator's.
        result.standing.push(held({
          ...was,
          outcome: was.outcome === "deferred" ? "deferred" : now.outcome,
          rating: weight(was.rating) > weight(now.rating) ? was.rating : now.rating,
          reason: now.reason,
          from: now.from,
        }));
      } else {
        open.set(id, now?.ruling === "reopened" ? { ...was, reason: now.reason, from: "code" } : was);
      }
    }
    for (const p of own) {
      if ([...result.standing, ...raised].some((q) => name(q) === name(p) && order(q) >= order(p))) continue;
      raised.push(p);
      if (p.from === "spec") open.set(`P${++ids}`, p);
      else result.standing.push(p);
    }
  };

  await rule(run);
  if (open.size > 0) {
    await rule(await next(
      `These points are still open: each has no ruling, is called fixed by no commit made since it was listed, was reopened by you, or has only the builder's own words for a reason. Fix each one and commit, or rule that it stands for a reason in the ticket, in the repository's rules or in the code. Then output a <review> block whose \`points\` rules on these alone, under the ids they have here, and whose \`own\` holds only points you have not listed yet, \`[]\` if none, and <promise>COMPLETE</promise>.\n\n${listed(open)}`,
    ));
  }
  return { ...result, reopened: [...open.values()] };
};

const name = (p: ReviewPoint) => p.point.replace(/\.$/, "") + (p.where ? ` (${p.where})` : "");

// The ticket comment's section on what the branch leaves unfixed, worst first. The code can tell that a commit was made,
// not that it fixes the point, so a harmful one called fixed is named for the operator to check.
export const reviewSection = ({ standing, reopened, fixed }: ReviewResult, m: Markup): string[] => {
  const say = (state: string, p: ReviewPoint) => m.bullet(`${state}: ${name(p)}. ${p.from === "spec" ? "The builder's own spec" : `The ${p.from}`}: ${p.reason}`);
  const harm = (p: ReviewPoint) => (p.rating === "none" ? "no harm" : `${p.rating} harm`);
  const lines = [
    ...reopened.map((p) => say("Still open", p)),
    ...standing.toSorted((a, b) => order(b) - order(a)).map((p) => say(`${p.outcome === "deferred" ? "Deferred" : "Dismissed"}, ${harm(p)}`, p)),
  ];
  const settled = fixed.filter(harmful).map((p) => m.bullet(`${name(p)}, by ${m.code(p.commit.slice(0, 10))}`));
  return [
    "", m.heading("Review points left unfixed"), ...(lines.length > 0 ? lines : ["None: no review point was dismissed or deferred."]),
    ...(settled.length > 0 ? ["", m.heading("Points of medium or high harm that the second reviewer calls fixed"), ...settled] : []),
  ];
};

// The ticket comment's section on the tests of `base` that a repair round changed.
export const repairedSection = (tests: string[], base: string, m: Markup): string[] =>
  tests.length === 0 ? [] : [
    "", m.heading("(!) Tests changed after the factory's checks failed"), ...tests.map((test) => m.bullet(m.code(test))),
    `${m.code(base)} already had these tests, and the agent changed them to fix a failed check. Look at whether each still fails when it should. The factory does not merge this branch.`,
  ];

// Why a story labelled `afk-merge` is not merged by the factory: mergeVerdict's reasons, the tests its repair rounds
// changed, and what its reviews left.
export type StoryReport = Report & { review?: ReviewResult; repairedTests?: string[] };
export const mergeRefusal = (report: StoryReport | undefined, sensitive: string[]): string | undefined => {
  const other = mergeVerdict(report, sensitive, []);
  if (other) return other;
  if (!report?.review) return "its report does not say which review points were left unfixed";
  if (!report.repairedTests) return "its report does not say whether a repair round changed a test";
  if (report.repairedTests.length > 0) return `the agent changed existing tests after the factory's checks failed, which a human must read first: ${report.repairedTests.join(", ")}`;
  const { standing, reopened } = report.review;
  if (reopened.length > 0) return `review points are still open: ${reopened.map(name).join("; ")}`;
  const held = standing.filter((p) => p.outcome === "deferred" && harmful(p));
  return held.length > 0 ? `it defers review points of medium or high harm, which you must settle first: ${held.map(name).join("; ")}` : undefined;
};
