// Jira's intake rules and the reading of its Blocks links, apart from jira.ts so the offline checks load them without
// credentials. A rule's project defaults to today's, JF, which has sprints and a Review status.
import type { Snapshot } from "./tracker.ts";

// This repo's backlog. JCLAW is JClaw Pro's, whose repo reverts this, so a factory here never builds Pro's work.
export const PROJECT = "JF";

export const ownedBy = (project: string) => (key: string): boolean => new RegExp(`^${project}-\\d+$`).test(key);
// Only this project's keys are Jira's; another tracker's keys (GH-15) and JCLAW's are not.
export const ownsKey = ownedBy(PROJECT);

// Labels that hold a story out of intake. `no-afk` exempts one story of an epic labelled `afk`.
const HELD = ["afk-blocked", "wont-do", "no-afk"];

// A story is a candidate through its own `afk` label or its epic's. A story with no labels fails a bare `labels != x`,
// and `"Epic Link" in ()` is a JQL error, so both are spelled out.
export const intakeJql = (afkEpics: string[], project = PROJECT, sprints = true): string =>
  `project = ${project} AND ${sprints ? "sprint in openSprints() AND " : ""}issuetype not in (Epic, Sub-task) ` +
  `AND ${afkEpics.length > 0 ? `(labels = afk OR "Epic Link" in (${afkEpics.join(", ")}))` : "labels = afk"} ` +
  `AND (labels is EMPTY OR labels not in (${HELD.join(", ")})) AND status = "To Do" AND (assignee is EMPTY OR assignee = currentUser()) ` +
  'ORDER BY rank';

// Why an open story is no candidate, for the board's list of blockers the factory will not build. The light fetch
// carries no sprint or assignee, so what passes every rule here is outside intake on one of those. `epicLabels` is a
// read of the story's epic, called only when the story's own labels neither hold it nor carry `afk`.
export const notCandidate = async (s: { labels: string[]; status: string }, epicLabels: () => Promise<string[]>): Promise<string> => {
  const held = HELD.find((label) => s.labels.includes(label));
  if (held) return `labelled ${held}`;
  if (!s.labels.includes("afk") && !(await epicLabels()).includes("afk")) return "not labelled afk";
  if (s.status !== "To Do") return s.status;
  return "outside intake";
};

// The factory leaves a story it gave up on In Progress, labelled `afk-blocked`; once the operator removes the label, it
// is queued again. To Do is already in intake, and Review and Done are not the factory's to move, nor is a story
// offered for review or merged in a project that has no Review status.
export const unblocked = (fields: { status: { name: string }; labels: string[] }, review = true): boolean =>
  fields.status.name === "In Progress" && !fields.labels.includes("afk-blocked") && (review || !fields.labels.some((l) => l === "afk-review" || l === "afk-merged"));

// Whether a blocker no longer holds a story: Done, or in Review with `landed` finding its work on main. Done waits for a
// release (JF-505), while the story it blocks needs only the blocker's code on main. Review, not In Progress, says
// that code is all there: a story built over several commits is named by its first long before its last.
export const cleared = (key: string, status: { name: string; statusCategory: { key: string } }, landed: (key: string) => boolean): boolean =>
  status.statusCategory.key === "done" || (status.name === "Review" && landed(key));

// On issue A, a Blocks link carrying an inwardIssue B reads "A is blocked by B". Jira's payload is read field by field.
export const blockersOf = (links: any[] | undefined, landed: (key: string) => boolean): Snapshot["blockedBy"] =>
  (links ?? [])
    .filter((l: any) => l.type.name === "Blocks" && l.inwardIssue)
    .map((l: any) => ({
      key: l.inwardIssue.key,
      status: l.inwardIssue.fields.status.name,
      done: cleared(l.inwardIssue.key, l.inwardIssue.fields.status, landed),
    }));

// The keys of the stories that block issue A and are not done.
export const openBlockersOf = (links: any[] | undefined, landed: (key: string) => boolean): string[] =>
  blockersOf(links, landed).filter((b) => !b.done).map((b) => b.key);

// Stories offered for review. In a project without a Review status they stay In Progress, and the label tells them from
// the ones being built.
const offered = (project: string, review: boolean, labels = "afk"): string =>
  `project = ${project} AND labels in (${labels}) AND ${review ? "status = Review" : 'status = "In Progress" AND labels = afk-review'}`;

// Stories in review the factory may merge: labelled `afk-merge` themselves or through their epic, unless `no-afk-merge`.
export const mergeJql = (mergeEpics: string[], project = PROJECT, review = true): string =>
  `${offered(project, review)} ` +
  `AND ${mergeEpics.length > 0 ? `(labels = afk-merge OR "Epic Link" in (${mergeEpics.join(", ")}))` : "labels = afk-merge"} ` +
  'AND labels not in (no-afk-merge, afk-merged) ORDER BY rank';

// Stories whose branch waits for the operator's review, one started by name without the afk label among them. A merged
// story also stays in Review until a release (JF-505),
// labelled afk-merged.
export const inReviewJqlOf = (project = PROJECT, review = true): string => `${offered(project, review, "afk, afk-review")} AND labels not in (afk-merged)`;
export const inReviewJql = inReviewJqlOf();
