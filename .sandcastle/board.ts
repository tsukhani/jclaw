// FACTORY_HOME/board.json: the factory's state for readers outside the harness, such as JClaw's Software Factory panel.
// README.md's "Board" section is the contract. It names stories and states only, never ticket text or a credential.
import * as fs from "node:fs";
import * as path from "node:path";

export const BOARD_SCHEMA = 1;
// A merged or blocked story stays this long, so the file stays small.
export const RETENTION_MS = 14 * 24 * 60 * 60 * 1000;

// A waiting story's `blockedBy` holds the keys of its open blockers, so a reader can draw the chain.
export type State =
  | { state: "waiting"; reason: string; blockedBy?: string[] }
  | { state: "running"; phase: string }
  | { state: "review" }
  | { state: "blocked"; reason: string }
  | { state: "refused"; reason: string }
  | { state: "merged"; sha: string | null; by: "factory" | "operator" };

type Shown = Exclude<State, { state: "running" }> | { state: "running"; phase: string; phaseStartedAt: string };
export type About = { summary: string; autoMerge: boolean };
export type Entry = { key: string; summary: string; source: "jira" | "github"; autoMerge: boolean; since: string } & Shown;
export type Story = Entry & { logs: string[] };

// An open story the factory will not build that keeps a candidate waiting, directly or through another such story.
export type BoardBlocker = { key: string; summary: string; status: string; reason: string; blockedBy: string[] };

export type Settings = { FACTORY_MAX_PARALLEL: number; FACTORY_CPUS: number; FACTORY_POLL_SECONDS: number; FACTORY_MODEL: string };
export type Document = {
  schema: number;
  updatedAt: string;
  harness: { pid: number; startedAt: string; main: string | null };
  settings: Settings;
  stories: Story[];
  blockers: BoardBlocker[];
};

// Why a candidate waits on its blockers, or undefined once every one is done.
export const blockedReason = (blockedBy: { key: string; status: string; done: boolean }[]): string | undefined => {
  const open = blockedBy.filter((b) => !b.done);
  return open.length > 0 ? `blocked by ${open.map((b) => `${b.key} (${b.status})`).join(", ")}` : undefined;
};

// A candidate waiting for `reason`, naming its open blockers whatever the reason, so a reader draws it in its chain.
export const waitingOn = (reason: string, blockedBy: { key: string; done: boolean }[]): Extract<State, { state: "waiting" }> => {
  const open = blockedBy.filter((b) => !b.done).map((b) => b.key);
  return open.length > 0 ? { state: "waiting", reason, blockedBy: open } : { state: "waiting", reason };
};

// The story or its epic carries `afk-merge`, and `no-afk-merge` does not exempt it.
export const autoMerges = (s: { labels: string[]; parent?: { labels: string[] } }): boolean =>
  !s.labels.includes("no-afk-merge") && (s.labels.includes("afk-merge") || Boolean(s.parent?.labels.includes("afk-merge")));

export const aboutOf = (s: { summary: string; labels: string[]; parent?: { labels: string[] } }): About => ({ summary: s.summary, autoMerge: autoMerges(s) });

// A key may start with its repository's name (multi/keys.ts).
const sourceOf = (key: string): Entry["source"] => (/(^|-)GH-\d+$/.test(key) ? "github" : "jira");

// The entry after `next`, or undefined when nothing a reader sees has changed. `since` moves only with the state, and
// `phaseStartedAt` only with the phase.
export const transition = (entry: Entry | undefined, key: string, next: State, now: Date, about?: Partial<About>): Entry | undefined => {
  const at = now.toISOString();
  const shown: Shown = next.state === "running"
    ? { ...next, phaseStartedAt: entry?.state === "running" && entry.phase === next.phase ? entry.phaseStartedAt : at }
    : next;
  const since = entry?.state === next.state ? entry.since : at;
  const after: Entry = {
    key,
    summary: about?.summary ?? entry?.summary ?? "",
    source: sourceOf(key),
    autoMerge: about?.autoMerge ?? entry?.autoMerge ?? false,
    ...shown,
    since,
  };
  return entry && JSON.stringify(entry) === JSON.stringify(after) ? undefined : after;
};

// Merged and blocked are the factory's last word on a story; past retention it leaves the board.
export const expired = (entry: Entry, now: Date): boolean =>
  (entry.state === "merged" || entry.state === "blocked") && now.getTime() - Date.parse(entry.since) >= RETENTION_MS;

// The temporary file sits beside the target, so the rename is atomic and a reader sees the old file or the new one.
export const writeAtomically = (file: string, text: string) => {
  const temporary = path.join(path.dirname(file), `.${path.basename(file)}.${process.pid}.tmp`);
  fs.writeFileSync(temporary, text);
  fs.renameSync(temporary, file);
};

// Where a story left running stands once nothing runs it: a landing is back in review, and anything else waits.
const unattended = (phase: string, reason: string): Exclude<State, { state: "running" }> =>
  phase === "merge" || phase === "gate-merge" ? { state: "review" } : { state: "waiting", reason };

export class Board {
  // Oldest change first: a change re-inserts its story at the end.
  private readonly entries = new Map<string, Entry>();
  main: string | undefined;
  // Each poll's walk replaces it. The document leaves out a key the board holds as a story, so each appears once.
  blockers: BoardBlocker[] = [];

  constructor(
    // `repository` is for a board of the several-repository factory (multi/contract.ts, RepositoryBoard).
    private readonly opts: { file: string; logs: string; pid: number; startedAt: Date; settings: Settings; enabled: boolean; repository?: string },
  ) {}

  // The previous run's board, so merged and blocked stories keep their retention across restarts, and its blockers
  // until a walk replaces them. A story it left running was interrupted: a landing is back in review, and anything else
  // waits to be resumed.
  load() {
    let previous: Document;
    try {
      previous = JSON.parse(fs.readFileSync(this.opts.file, "utf8"));
    } catch {
      return;
    }
    if (previous.schema !== BOARD_SCHEMA || !Array.isArray(previous.stories)) return;
    if (Array.isArray(previous.blockers)) this.blockers = previous.blockers;
    const since = new Date().toISOString();
    for (const { logs: _, ...entry } of [...previous.stories].reverse()) {
      if (entry.state !== "running") this.entries.set(entry.key, entry);
      else {
        const { phase: _phase, phaseStartedAt: _started, ...rest } = entry;
        this.entries.set(entry.key, { ...rest, since, ...unattended(entry.phase, "interrupted by the last stop") });
      }
    }
  }

  // A story the board shows running whose run has ended without reporting where it got to.
  abandoned(key: string, reason: string, now = new Date()) {
    const entry = this.entries.get(key);
    if (entry?.state === "running") this.set(key, unattended(entry.phase, reason), undefined, now);
  }

  has(key: string) {
    return this.entries.has(key);
  }

  keys(...states: State["state"][]): string[] {
    return [...this.entries.values()].filter((e) => states.includes(e.state)).map((e) => e.key);
  }

  set(key: string, next: State, about?: Partial<About>, now = new Date()) {
    const after = transition(this.entries.get(key), key, next, now, about);
    if (!after) return;
    this.entries.delete(key);
    this.entries.set(key, after);
    this.write(now);
  }

  // The story's description changed, not its state: it keeps its place.
  describe(key: string, about: Partial<About>) {
    const entry = this.entries.get(key);
    if (entry) this.entries.set(key, { ...entry, ...about });
  }

  remove(key: string) {
    if (this.entries.delete(key)) this.write();
  }

  document(now = new Date()): Document & { repository?: string } {
    for (const entry of this.entries.values()) if (expired(entry, now)) this.entries.delete(entry.key);
    let files: string[] = [];
    try {
      files = fs.readdirSync(this.opts.logs).sort();
    } catch {
      // No logs directory yet: no story has logs.
    }
    return {
      schema: BOARD_SCHEMA,
      ...(this.opts.repository ? { repository: this.opts.repository } : {}),
      updatedAt: now.toISOString(),
      harness: { pid: this.opts.pid, startedAt: this.opts.startedAt.toISOString(), main: this.main ?? null },
      settings: this.opts.settings,
      stories: [...this.entries.values()].reverse().map((e) => ({ ...e, logs: files.filter((f) => f.startsWith(`${e.key}-`)) })),
      blockers: this.blockers.filter((b) => !this.entries.has(b.key)),
    };
  }

  // A board that cannot be written never stops the factory.
  write(now = new Date()) {
    if (!this.opts.enabled) return;
    try {
      writeAtomically(this.opts.file, `${JSON.stringify(this.document(now), null, 2)}\n`);
    } catch (error) {
      console.log(`[factory] could not write ${this.opts.file}: ${error instanceof Error ? error.message : String(error)}`);
    }
  }
}
