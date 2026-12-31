// What the factory needs from a story source: Jira, or the repository's GitHub issues. Each maps the factory's states
// (claimed, running, in review, blocked) onto what it has, Jira statuses or GitHub labels, and writes its own markup.
import * as fs from "node:fs";
import type { BoardBlocker } from "./board.ts";
import type { FindingsTracker } from "./brief.ts";

export type Snapshot = {
  key: string;
  summary: string;
  description: string;
  labels: string[];
  comments: { author: string; body: string }[];
  parent?: { key: string; summary: string; description: string; labels: string[] };
  // done: the blocker no longer holds the story, being Done or, for Jira, in Review with its work on main.
  blockedBy: { key: string; status: string; done: boolean }[];
  updated: string;
  fetchedAt: string;
  // Why the source will not let this story run as it stands; the harness blocks it with this reason.
  refused?: string;
};

// An open story that blocks a candidate, read for the board only: never written to state/, never shown to an agent.
// `blockedBy` holds its own open blockers' keys; `reason` is why the factory will not build it.
export type Blocker = BoardBlocker & { done: boolean };

export type Markup = {
  code: (text: string) => string;
  heading: (text: string) => string;
  bullet: (text: string) => string;
  met: string;
  unmet: string;
};

export interface Tracker {
  readonly name: string;
  // Every factory comment starts with this; the reviewer's own comments never do.
  readonly header: string;
  readonly markup: Markup;
  owns(key: string): boolean;
  intake(): Promise<Snapshot[]>;
  inReview(): Promise<string[]>;
  // Stories in review the operator labelled `afk-merge`.
  mergeQueue(): Promise<string[]>;
  orphaned(): Promise<string[]>;
  snapshotToState(key: string): Promise<Snapshot>;
  // A source without dependencies (GitHub) has no blockers to read.
  blocker?(key: string): Promise<Blocker>;
  claim(key: string): Promise<boolean>;
  started(key: string): Promise<void>;
  reviewing(key: string): Promise<void>;
  blocked(key: string): Promise<void>;
  requeued(key: string): Promise<void>;
  // A story the factory gave up on that the operator has since cleared for another try. A source whose intake already
  // reads the labels (GitHub) has no status to reset and omits it.
  unblocked?(key: string): Promise<boolean>;
  // The factory merged the story's branch into the checkout's main.
  merged(key: string): Promise<void>;
  // The sentence the merge comment ends with: what becomes of the story now.
  readonly afterMerge: string;
  // The story's work is finished, by whoever finished it: for Jira, Done or landed on the checkout's main, since Done
  // waits for a release (JF-505); for GitHub, closed or labelled afk-merged.
  done(key: string): Promise<boolean>;
  // The operator finished the story outside the factory; landed is whether its branch reached main.
  settled(key: string, landed: boolean): Promise<void>;
  comment(key: string, body: string): Promise<void>;
  addLabel(key: string, label: string): Promise<void>;
  removeLabel(key: string, label: string): Promise<void>;
  // Extra lines for the merge commit, such as GitHub's "Closes #12".
  mergeMessage(key: string): string | undefined;
  // Files the defects a review found outside its story. GitHub has none: an issue would publish one nobody has read yet.
  readonly findings?: FindingsTracker;
}

// Writes each story's snapshot to `folder`, which is never in git: it holds ticket text.
export const saveTo = (folder: string) => (snap: Snapshot) => {
  fs.mkdirSync(folder, { recursive: true });
  fs.writeFileSync(`${folder}/${snap.key}.json`, JSON.stringify(snap, null, 2));
};

// A story finished outside the factory keeps no in-flight label, and is marked merged only if it landed. Both sources
// label it so: GitHub has no statuses, and Jira's Review holds a story both before and after it is merged (JF-505).
export const settleLabels = (landed: boolean): { remove: string[]; add: string[] } =>
  ({ remove: ["afk-running", "afk-review"], add: landed ? ["afk-merged"] : [] });

// A story back in the queue after the factory offered it for review was sent back: the reviewer's comments since the
// last offer are the feedback ("" when there are none), skipping the factory's own. undefined means it was never offered.
export const rejectionFeedback = (s: Snapshot, header: string): string | undefined => {
  let offer = -1;
  s.comments.forEach((c, i) => {
    if (c.body.startsWith(`${header}: ready for review`)) offer = i;
  });
  if (offer < 0) return undefined;
  return s.comments
    .slice(offer + 1)
    .filter((c) => !c.body.startsWith(header))
    .map((c) => `${c.author}: ${c.body}`)
    .join("\n\n");
};

// The factory declined this story earlier and it is back in intake, so the reviewer removed `wont-do`: build it as written.
export const overruled = (s: Snapshot, header: string): boolean => s.comments.some((c) => c.body.startsWith(`${header}: won't do`));

// Everything the agent should read, as one block for the prompt's {{DESCRIPTION}}.
export const promptContext = (s: Snapshot): string =>
  [
    s.description,
    s.comments.length ? `\n### Comments on the ticket\n${s.comments.map((c) => `- ${c.author}: ${c.body}`).join("\n")}` : "",
    s.parent ? `\n### Parent epic ${s.parent.key}: ${s.parent.summary}\n${s.parent.description}` : "",
  ].join("\n");
