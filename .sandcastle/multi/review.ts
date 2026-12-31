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

// The ticket comment gives each point one line.
const line = z.string().transform((text) => text.replace(/\s+/g, " ").trim()).pipe(z.string().min(1, "must say something"));
const left = {
  outcome: z.enum(["dismissed", "deferred"]),
  rating: z.enum(RATINGS),
  reason: line,
  from: z.enum(["ticket", "rules", "code", "spec"]),
};
// Without this, calling a harmful point dismissed would take it past the hold on a deferred one.
const fits = (p: { outcome: string; rating: Rating }) => p.outcome === "deferred" || !harmful(p);
const MISFIT = "is dismissed at medium or high harm: such a point is fixed or deferred";

const Point = z.object({ point: line, where: line.optional(), ...left }).refine(fits, MISFIT);
const Review = z.object({
  points: z.array(
    z.discriminatedUnion("ruling", [
      z.object({ id: z.string(), ruling: z.literal("fixed") }),
      z.object({ id: z.string(), ruling: z.literal("stands"), ...left }).refine(fits, MISFIT),
      z.object({ id: z.string(), ruling: z.literal("reopened"), reason: line }),
    ]),
  ),
  own: z.array(Point),
});

// An agent's run, and the way to go on with it: Sandcastle's result and its resume().
export type Run = { stdout: string; commits: readonly unknown[] };
export type Again = (message: string) => Promise<Run>;

// What `read` makes of the last <tag> block of `run`. An answer it throws on goes back to the agent once, with why.
const answer = async <T, U>(run: Run, again: Again, tag: string, schema: z.ZodType<T>, read: (block: T) => U): Promise<U> => {
  const parse = ({ stdout }: Run) => {
    const text = [...stdout.matchAll(new RegExp(`<${tag}>([\\s\\S]*?)</${tag}>`, "g"))].at(-1)?.[1];
    if (text === undefined) throw new Error(`there is no <${tag}> block`);
    return read(parseJson(schema, text, `<${tag}>`, "is not a key it can hold"));
  };
  try {
    return parse(run);
  } catch (error) {
    return parse(await again(`Your answer was not accepted: ${(error as Error).message}. Output the whole corrected <${tag}> block, then <promise>COMPLETE</promise>.`));
  }
};

// The findings that BMAD's triage log, in the spec of a story it built, rejects or defers in its last review pass.
const leftInLog = (spec: string) => spec.split(/^### .*Review pass.*$/m).at(-1)!.match(/^\s*- `\[[^\]]*\]` `\[(reject|defer)\]`/gm)?.length ?? 0;

// The points the builder left, from the end of its own run. Throws when it does not say, which is never "none". Keep the
// list with the story's state: a story resumed from its branch has no builder left to ask.
export const firstReview = (run: Run, again: Again, bmadSpec = ""): Promise<ReviewPoint[]> =>
  answer(run, again, "points", z.array(Point), (points) => {
    const logged = leftInLog(bmadSpec);
    if (points.length < logged) throw new Error(`<points> holds ${points.length} of the ${logged} findings the review triage log rejects or defers`);
    return points;
  });

const idOf = (index: number) => `P${index + 1}`;

// The points as the second reviewer reads them. One the builder excused with its own spec is open again, and that excuse
// is left out, so that it persuades nobody.
export const pointsToRule = (points: ReviewPoint[]): string =>
  points
    .map(({ point, where, ...excuse }, i) => JSON.stringify({ id: idOf(i), point, where, ...(excuse.from === "spec" ? { open: "the only reason given was the builder's own spec" } : excuse) }))
    .join("\n") || "None.";

const ruled = (points: ReviewPoint[], { points: rulings, own }: z.infer<typeof Review>, committed: boolean): ReviewResult => {
  const standing = own.filter((p) => p.from !== "spec");
  const reopened = own.filter((p) => p.from === "spec");
  points.forEach((was, i) => {
    const now = rulings.find((r) => r.id === idOf(i));
    if (now?.ruling === "fixed" && committed) return;
    if (now?.ruling !== "stands" || now.from === "spec") {
      reopened.push(now?.ruling === "reopened" ? { ...was, reason: now.reason, from: "code" } : was);
      return;
    }
    // The second reviewer can make a point count for more, never for less: a harmful deferred one is the operator's.
    standing.push({
      ...was,
      outcome: was.outcome === "deferred" ? "deferred" : now.outcome,
      rating: weight(was.rating) > weight(now.rating) ? was.rating : now.rating,
      reason: now.reason,
      from: now.from,
    });
  });
  return { standing, reopened };
};

// The second reviewer's ruling on `points`, which its prompt listed with pointsToRule. What is still open goes back to
// it once, to be fixed or to be given a reason that holds; what is open after that is the operator's.
export const secondReview = async (points: ReviewPoint[], run: Run, again: Again): Promise<ReviewResult> => {
  let committed = run.commits.length > 0;
  const next: Again = async (message) => {
    const result = await again(message);
    committed ||= result.commits.length > 0;
    return result;
  };
  const rule = (asked: ReviewPoint[], from: Run) => answer(from, next, "review", Review, (review) => ruled(asked, review, committed));
  const first = await rule(points, run);
  if (first.reopened.length === 0) return first;
  const second = await rule(first.reopened, await next(
    `These points are still open: each has no ruling, is called fixed on a branch you committed nothing to, was reopened by you, or has only the builder's own words for a reason. Fix each one and commit, or rule that it stands for a reason in the ticket, in the repository's rules or in the code. Then output a <review> block for these alone, under the ids they have here, and <promise>COMPLETE</promise>.\n\n${pointsToRule(first.reopened)}`,
  ));
  return { standing: [...first.standing, ...second.standing], reopened: second.reopened };
};

const name = (p: ReviewPoint) => p.point.replace(/\.$/, "") + (p.where ? ` (${p.where})` : "");

// The ticket comment's section on what the branch leaves unfixed, worst first.
export const reviewSection = ({ standing, reopened }: ReviewResult, m: Markup): string[] => {
  const say = (state: string, p: ReviewPoint) => m.bullet(`${state}: ${name(p)}. ${p.from === "spec" ? "The builder's own spec" : `The ${p.from}`}: ${p.reason}`);
  const harm = (p: ReviewPoint) => (p.rating === "none" ? "no harm" : `${p.rating} harm`);
  const order = (p: ReviewPoint) => weight(p.rating) + (p.outcome === "deferred" ? RATINGS.length : 0);
  const lines = [
    ...reopened.map((p) => say("Still open", p)),
    ...standing.toSorted((a, b) => order(b) - order(a)).map((p) => say(`${p.outcome === "deferred" ? "Deferred" : "Dismissed"}, ${harm(p)}`, p)),
  ];
  return ["", m.heading("Review points left unfixed"), ...(lines.length > 0 ? lines : ["None: no review point was dismissed or deferred."])];
};

// Why a story labelled `afk-merge` is not merged by the factory: mergeVerdict's reasons, and what its reviews left.
export type StoryReport = Report & { review?: ReviewResult };
export const mergeRefusal = (report: StoryReport | undefined, sensitive: string[]): string | undefined => {
  const other = mergeVerdict(report, sensitive, []);
  if (other) return other;
  if (!report?.review) return "its report does not say which review points were left unfixed";
  const { standing, reopened } = report.review;
  if (reopened.length > 0) return `review points are still open: ${reopened.map(name).join("; ")}`;
  const held = standing.filter((p) => p.outcome === "deferred" && harmful(p));
  return held.length > 0 ? `it defers review points of medium or high harm, which you must settle first: ${held.map(name).join("; ")}` : undefined;
};
