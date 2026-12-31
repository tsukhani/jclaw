// The factory that serves several repositories: at every poll, each one on the operator's list gets a pass of its own, from
// its folders and network to its tickets, its merges and the stories it may start. A pass waits for nothing of another
// repository's, so a fault or a long image build in one leaves the others' stories running. README.md, "Running it".
import * as fs from "node:fs";
import * as path from "node:path";
import { nextBlockers, outsideBlockers } from "../blockers.ts";
import { Board, autoMerges, blockedReason, waitingOn, writeAtomically, type About, type Settings as BoardSettings } from "../board.ts";
import { repositoryOf } from "../github.ts";
import { PROJECT } from "../jira-intake.ts";
import { MainBuild, askForBuild } from "../main-build.ts";
import { MergeRefused, dropFolder, landBranch, landedAs, landedOn, type Landed } from "../merge.ts";
import { Overloads, overloadReason } from "../overload.ts";
import { ENV_FILE, FACTORY_HOME, GITHUB_ENV_FILE, readEnvFile } from "../paths.ts";
import { buildMode, heldFiles, parsePlan, pickNonOverlapping, type RunningStory, type StoryPlan } from "../plan.ts";
import { overruled, promptContext, rejectionFeedback, type Snapshot } from "../tracker.ts";
import * as sandcastle from "@ai-hero/sandcastle";
import type { EnsureImage, EnsureNetwork, Image, ListedRepository, Network, NotReady, RefusedRepository, Repository, ServedRepositories, TicketSettings, TicketSource } from "./contract.ts";
import { foldersOf, openRepository } from "./folders.ts";
import { ensureImage } from "./image.ts";
import { openTicketSource, readEach, reason as errorText } from "./intake.ts";
import { prompt } from "./instructions.ts";
import { splitKey, storyKey } from "./keys.ts";
import { ensureNetwork } from "./network.ts";
import { REPOSITORIES_FILE, loadRepositories } from "./repos.ts";
import { mergeRefusal } from "./review.ts";
import { sensitiveFiles } from "./settings.ts";
import { MODEL, failuresIn, fitting, gateOn, gitIn, mergesIn, openBox, readReport, readyBox, runStory, type OpenBox } from "./story.ts";

// What the loop does with Docker, which a check without it stands in for.
export type Parts = { ensureNetwork: EnsureNetwork; ensureImage: EnsureImage; openBox: OpenBox };
export const PARTS: Parts = { ensureNetwork, ensureImage, openBox };

export type Options = {
  // Stories at once, all repositories together.
  limit: number;
  pollSeconds: number;
  // The keys of the only stories to run, each once, and then end.
  pinned?: string[];
};
export const optionsFrom = (env: NodeJS.ProcessEnv): Options => {
  const limit = Number(env.FACTORY_MAX_PARALLEL || 2);
  if (!Number.isInteger(limit) || limit < 1) throw new Error(`FACTORY_MAX_PARALLEL must be a positive integer, got "${env.FACTORY_MAX_PARALLEL}"`);
  const pollSeconds = Number(env.FACTORY_POLL_SECONDS || 120);
  if (!(pollSeconds > 0)) throw new Error(`FACTORY_POLL_SECONDS must be a positive number, got "${env.FACTORY_POLL_SECONDS}"`);
  const pinned = env.FACTORY_TICKET?.split(",").map((key) => key.trim()).filter(Boolean);
  return { limit, pollSeconds, ...(pinned?.length ? { pinned } : {}) };
};

// Two factories on one source would claim each other's stories.
const workedByToday = (tickets: TicketSettings): boolean =>
  tickets.source === "jira" ? tickets.project === PROJECT : tickets.repository.toLowerCase() === repositoryOf(readEnvFile(GITHUB_ENV_FILE).GITHUB_REPO)?.toLowerCase();

// What a story's container is started with.
type Ready = { network: Network; image: Image };

const PLAN_BRANCH = "factory/plan";
const about = (s: Snapshot): About => ({ summary: s.summary, autoMerge: autoMerges(s) });

// Says a repeated state once, not at every poll.
const notes = () => {
  const said = new Map<string, string>();
  return {
    note: (topic: string, message: string) => {
      if (said.get(topic) !== message) console.log(message);
      said.set(topic, message);
    },
    forget: (topic: string) => void said.delete(topic),
  };
};

// One repository, across the polls.
class Served {
  // This process's stories and landings, with the files each holds.
  readonly running = new Map<string, RunningStory>();
  // A pass still under way: no second one starts beside it.
  pass: Promise<void> | undefined;
  board: Board | undefined;
  private readonly boardSettings: BoardSettings;
  private readonly notes = notes();
  private readonly predicted = new Map<string, { updated: string; plan: StoryPlan }>();
  private opened: { from: string; source: TicketSource } | undefined;
  private recovered = false;
  // The operator's command for after a merge, as the list has it now, and what is still due to it.
  private command: string | undefined;
  private afterMerge: MainBuild | undefined;

  constructor(private readonly factory: Factory, private readonly name: string, readonly options: Options) {
    this.boardSettings = { FACTORY_MAX_PARALLEL: options.limit, FACTORY_CPUS: 0, FACTORY_POLL_SECONDS: options.pollSeconds, FACTORY_MODEL: MODEL };
  }

  private note(topic: string, message: string) {
    this.notes.note(topic, `[factory] ${this.name}: ${message}`);
  }

  // What `ask` finds in the source, or undefined when it cannot be read, which starts nothing and changes nothing.
  private async read<T>(source: TicketSource, what: string, ask: (source: TicketSource) => Promise<T[]>): Promise<T[] | undefined> {
    const [reading] = await readEach([source], ask);
    if ("found" in reading) {
      this.notes.forget(what);
      return reading.found;
    }
    this.note(what, `could not read ${what} from ${source.name}: ${reading.unread}`);
    return undefined;
  }

  // Asks a project's workflow once, and again only when the list or a settings file changed.
  private sourceOf(repository: Repository, served: Repository[]): TicketSource {
    const from = JSON.stringify(served.map(({ name, checkout, settings: { baseBranch, tickets } }) => [name, checkout, baseBranch, tickets]));
    if (this.opened?.from !== from) this.opened = { from, source: openTicketSource(repository, served) };
    return this.opened.source;
  }

  private async ready(repository: Repository): Promise<Ready | NotReady> {
    const { ensureNetwork, ensureImage } = this.factory.parts;
    const network = await ensureNetwork(repository, this.running.size === 0);
    if ("notReady" in network) return network;
    const image = await ensureImage(repository);
    return "notReady" in image ? image : { network, image };
  }

  // `mine` are the named stories of this repository, when the factory runs those alone.
  async look(listed: ListedRepository, served: Repository[], mine: string[] | undefined): Promise<void> {
    const repository = openRepository(listed);
    if ("notReady" in repository) return this.note("ready", `starts no story: ${repository.notReady}`);
    const { folders, settings, checkout } = repository;
    this.command = repository.afterMerge;
    this.afterMerge ??= new MainBuild(path.join(folders.state, "after-merge-due"), async () => (this.command === undefined ? { code: 0, said: "" } : askForBuild(checkout, this.command)));
    if (!this.board) {
      this.board = new Board({ file: folders.board, logs: folders.logs, pid: process.pid, startedAt: new Date(), settings: this.boardSettings, enabled: true, repository: this.name });
      this.board.load();
    }
    const board = this.board;
    this.boardSettings.FACTORY_CPUS = settings.limits.cpus;
    board.main = gitIn(folders.clone, "rev-parse", settings.baseBranch);
    board.write();
    const source = this.sourceOf(repository, served);
    if (!this.recovered && !(await this.recover(source, board))) return;

    if (!mine) await this.requeueUnblocked(source, board);
    // Before any landing, which may need it: a landing takes a slot that every repository waits for, and an image can take
    // hours to build.
    const ready = await this.ready(repository);
    if (!mine && !("notReady" in ready)) await this.landAll(repository, source, board, ready);
    // Each by itself, so that a key that is not there stops no other.
    const candidates = mine
      ? (await Promise.all(mine.map((key) => this.read(source, key, async (s) => [await s.snapshotToState(key)])))).flatMap((found) => found ?? [])
      : await this.read(source, "its stories", (s) => s.intake());
    if (!candidates) return;
    if (!mine) await this.reconcile(repository, source, board, candidates);
    if ("notReady" in ready) this.note("ready", `starts and merges no story: ${ready.notReady}`);
    else this.notes.forget("ready");
    await this.round(repository, source, board, candidates, ready);

    // The open stories the factory will not build that hold its candidates, for the board alone.
    const { blockers, failure } = await nextBlockers(board.blockers, false, () => outsideBlockers(candidates, (key) => board.has(key), async (key) => source.blocker?.(key)));
    board.blockers = blockers;
    if (failure === undefined) this.notes.forget("blockers");
    else this.note("blockers", `could not read the stories that block its candidates, so the board keeps the last list: ${errorText(failure)}`);
    if (!mine) {
      void this.afterMerge.poll()
        .then((said) => said && this.note("after merge", `afterMerge said: ${said}`))
        .catch((error) => this.note("after merge", `afterMerge did not run: ${errorText(error)}`));
    }
    board.write();
  }

  // The stories a stop, a crash or a restart of the machine cut off go back to the queue, and their branches keep what was
  // committed. False when the source cannot say which they are.
  private async recover(source: TicketSource, board: Board): Promise<boolean> {
    const orphans = await this.read(source, "the interrupted stories", (s) => s.orphaned());
    if (!orphans) return false;
    for (const key of orphans) {
      board.set(key, { state: "waiting", reason: "interrupted by the last stop" });
      await source.requeued(key);
      await source.comment(key, `${source.header} was interrupted\nThe factory stopped while working on this story. Its branch keeps what was committed, and the next round goes on with it.`);
      console.log(`[factory] ${key}: interrupted by the last stop, queued again`);
    }
    return (this.recovered = true);
  }

  // `run` tells whether something is to be done at once now that it has ended. After one that failed or has to wait, the
  // next try is the next poll's: at once, it would only fail again.
  private track(key: string, story: RunningStory, run: Promise<boolean>) {
    this.running.set(key, story);
    const ended = run.catch((error) => {
      console.log(`[${key}] failed: ${errorText(error)}`);
      return false;
    });
    this.factory.track(ended.finally(() => this.running.delete(key)));
  }

  // A story the operator cleared by removing `afk-blocked` goes back to the queue.
  private async requeueUnblocked(source: TicketSource, board: Board) {
    for (const key of board.keys("blocked")) {
      try {
        if (!(await source.unblocked?.(key))) continue;
        await source.requeued(key);
        board.set(key, { state: "waiting", reason: "afk-blocked was removed; queued again" });
        console.log(`[${key} requeued] afk-blocked was removed`);
      } catch (error) {
        this.note("unblock", `could not check whether ${key} was unblocked: ${errorText(error)}`);
      }
    }
  }

  // What no transition here reports: a waiting story that left intake is no longer the factory's, and one in review that
  // is done was merged by hand.
  private async reconcile({ checkout, settings: { baseBranch } }: Repository, source: TicketSource, board: Board, candidates: Snapshot[]) {
    for (const s of candidates) board.describe(s.key, about(s));
    for (const key of board.keys("waiting")) if (!this.running.has(key) && !candidates.some((c) => c.key === key)) board.remove(key);
    for (const key of board.keys("review", "refused")) {
      if (this.running.has(key)) continue;
      try {
        if (await source.done(key)) {
          const sha = landedAs(checkout, key, baseBranch) ?? null;
          await source.settled(key, sha !== null || landedOn(checkout, key, baseBranch, [key, splitKey(key)!.ticket]));
          board.set(key, { state: "merged", sha, by: "operator" });
        }
        this.notes.forget(`done ${key}`);
      } catch (error) {
        this.note(`done ${key}`, `could not read whether ${key} is Done: ${errorText(error)}`);
      }
    }
  }

  private changedOn({ folders: { clone }, settings: { baseBranch } }: Repository) {
    return (key: string): string[] => {
      if (!gitIn(clone, "branch", "--list", `agent/${key}`)) return [];
      return gitIn(clone, "diff", "--name-only", "--no-renames", "-z", `${baseBranch}...agent/${key}`).split("\0").filter(Boolean);
    };
  }

  // Starts as many of the candidates as there are free slots.
  private async round(repository: Repository, source: TicketSource, board: Board, candidates: Snapshot[], ready: Ready | NotReady) {
    const { folders: { clone, state }, settings: { baseBranch } } = repository;
    const overloads = new Overloads(path.join(state, "overloads.json"));
    const wait = (stories: Snapshot[], reason: string) => {
      for (const s of stories) {
        board.set(s.key, waitingOn(reason, s.blockedBy), about(s));
        this.notes.note(s.key, `[plan] ${s.key} waits: ${reason}`);
      }
    };
    const unblocked: Snapshot[] = [];
    const { ready: due, held } = overloads.split(candidates.filter((c) => !this.running.has(c.key)), new Date());
    for (const { story, until } of held) wait([story], overloadReason(until));
    for (const story of due) {
      const m = source.markup;
      const blocked = blockedReason(story.blockedBy);
      if (story.refused) {
        await this.refuse(source, board, story, story.refused, `${story.refused}, so the agent would read text you have not approved. To approve the issue as it now reads, remove the ${m.code("afk")} label and add it again, then remove ${m.code("afk-blocked")}.`);
      } else if (story.labels.includes("bmad") && !story.labels.includes("no-bmad")) {
        await this.refuse(source, board, story, "it is labelled bmad, and this factory builds every story plain", `It is labelled ${m.code("bmad")}, and this factory cannot build with BMAD yet. To have it built plain, label it ${m.code("no-bmad")} and remove ${m.code("afk-blocked")}.`);
      } else if (blocked) wait([story], blocked);
      else unblocked.push(story);
    }
    if (unblocked.length === 0) return;
    if ("notReady" in ready) return wait(unblocked, ready.notReady);
    const busy = `all ${this.options.limit} slots are busy`;
    if (this.factory.free() <= 0) return wait(unblocked, busy);

    const changedOn = this.changedOn(repository);
    const inReview = await this.read(source, "its stories in review", (s) => s.inReview());
    if (!inReview) return;
    const inFlight = new Map<string, string>();
    // A story pinned while it is in review holds its own files.
    for (const key of inReview) if (!unblocked.some((s) => s.key === key)) for (const f of changedOn(key)) inFlight.set(f, `${key} (in review)`);
    const holding = [...this.running].map(([key, story]) => [key, heldFiles(key, story, changedOn)] as const);
    for (const [key, files] of holding) for (const f of files ?? []) inFlight.set(f, `${key} (in progress)`);
    if (holding.some(([, files]) => files === undefined)) return wait(unblocked, "a running story's files are unknown, so nothing else of this repository starts until it finishes");

    const stale = unblocked.filter((s) => this.predicted.get(s.key)?.updated !== s.updated);
    if (stale.length > 0) {
      const plans = await this.plan(repository, ready, stale, changedOn);
      for (const s of stale) {
        const plan = plans.get(s.key);
        if (plan) this.predicted.set(s.key, { updated: s.updated, plan });
      }
    }
    const planOf = (s: Snapshot) => this.predicted.get(s.key)?.plan;
    const files = new Map(unblocked.flatMap((s) => (planOf(s) ? [[s.key, planOf(s)!.files] as const] : [])));
    // Only a fresh story is judged: one the reviewer overruled, already built or offered, or pinned by the operator is built.
    const declined = unblocked.filter((s) => Boolean(planOf(s)?.wontDo) && !this.options.pinned && !overruled(s, source.header) && rejectionFeedback(s, source.header) === undefined && changedOn(s.key).length === 0);
    for (const s of declined) await this.decline(source, board, s, planOf(s)!.wontDo!);
    const { picked, deferred } = pickNonOverlapping(unblocked.filter((s) => !declined.includes(s)), files, inFlight);
    for (const { key, reason } of deferred) wait(unblocked.filter((s) => s.key === key), reason);

    // Counted here, with nothing awaited until every one of them has its slot: another repository's pass counts too.
    const free = Math.max(0, this.factory.free());
    for (const story of picked.slice(0, free)) {
      const mode = buildMode(story.labels, planOf(story));
      console.log(`[plan] starting ${story.key}; ${baseBranch} is at ${gitIn(clone, "rev-parse", "--short", baseBranch)}`);
      this.notes.forget(story.key);
      board.describe(story.key, about(story));
      const own: RunningStory = { predicted: files.get(story.key), built: false };
      this.factory.begun.set(story.key, false);
      this.track(story.key, own, runStory({
        repository, source, board, overloads, picked: story, mode, pinned: this.options.pinned !== undefined,
        open: (branch) => readyBox(this.factory.parts.openBox, repository, ready.image, ready.network, branch),
        built: () => (own.built = true),
      }).then((had) => (this.factory.begun.set(story.key, had), had)));
    }
    wait(picked.slice(free), busy);
  }

  // An agent reads each ticket and the code it points at, and predicts the files the story will change.
  private async plan(repository: Repository, { network, image }: Ready, stories: Snapshot[], changedOn: (key: string) => string[]): Promise<Map<string, StoryPlan>> {
    const { clone, logs } = repository.folders;
    // One left by a cut-off run holds the branch, and nothing in it is worth keeping.
    dropFolder(clone, PLAN_BRANCH);
    gitIn(clone, "branch", "--force", "--no-track", PLAN_BRANCH, repository.settings.baseBranch);
    try {
      await using box = await this.factory.parts.openBox(repository, image, network, PLAN_BRANCH);
      const STORIES = stories.map((s) => {
        const own = changedOn(s.key);
        return [`## ${s.key}: ${s.summary}`, promptContext(s), own.length > 0 ? `Its branch already changes: ${own.join(", ")}` : ""].join("\n\n");
      }).join("\n\n");
      const { stdout } = await box.run({ name: `plan ${this.name}`, agent: sandcastle.claudeCode(MODEL, { captureSessions: false }), ...prompt("plan", repository, { STORIES }), logging: { type: "file", path: path.join(logs, "plan.log") } });
      const plans = parsePlan([...stdout.matchAll(/<plan>([\s\S]*?)<\/plan>/g)].at(-1)?.[1]);
      if (!plans) {
        console.log(`[plan] ${this.name}: the planner's answer did not parse, so its stories' files are unknown`);
        return new Map();
      }
      for (const [key, plan] of plans) for (const f of changedOn(key)) plan.files.add(f);
      return plans;
    } finally {
      dropFolder(clone, PLAN_BRANCH);
    }
  }

  // Blocked, so that it leaves the next intake and the comment is posted once.
  private async refuse(source: TicketSource, board: Board, story: Snapshot, reason: string, explained: string) {
    this.factory.begun.set(story.key, false);
    console.log(`[plan] ${story.key} refused: ${reason}`);
    board.set(story.key, { state: "blocked", reason }, about(story));
    await source.blocked(story.key);
    await source.comment(story.key, `${source.header} will not start this\n${explained}`);
  }

  // The planner judged the story not worth building. It is labelled and explained, never closed.
  private async decline(source: TicketSource, board: Board, story: Snapshot, reason: string) {
    console.log(`[plan] ${story.key} declined: ${reason}`);
    board.set(story.key, { state: "blocked", reason: `won't do: ${reason}` }, about(story));
    await source.addLabel(story.key, "wont-do");
    await source.comment(story.key, fitting(`${source.header}: won't do\n${reason}\n\nNothing was built. Close it if you agree. If not, remove the ${source.markup.code("wont-do")} label, and the factory will build it as written without judging it again.`));
  }

  // Lands every `afk-merge` story in review that a free slot allows: one takes a slot, since it may run the gate again.
  private async landAll(repository: Repository, source: TicketSource, board: Board, ready: Ready) {
    for (const key of (await this.read(source, "its stories to merge", (s) => s.mergeQueue())) ?? []) {
      if (this.running.has(key) || this.factory.free() <= 0) continue;
      this.track(key, { predicted: undefined, built: true }, this.land(repository, source, board, ready, key));
    }
  }

  // Merges a story's branch into the checkout's base branch, or says on the ticket why not and hands it back.
  private async land(repository: Repository, source: TicketSource, board: Board, { network, image }: Ready, key: string): Promise<boolean> {
    const { checkout, folders: { clone }, settings, settings: { baseBranch } } = repository;
    const m = source.markup;
    const branch = `agent/${key}`;
    // The label comes off the story, or it opts out of its epic's, so nothing tries again until the operator says so.
    const refuse = async (reason: string) => {
      console.log(`[${key} merge] not merged: ${reason}`);
      board.set(key, { state: "refused", reason });
      const own = (await source.snapshotToState(key)).labels.includes("afk-merge");
      if (own) await source.removeLabel(key, "afk-merge");
      else await source.addLabel(key, "no-afk-merge");
      await source.comment(key, fitting(`${source.header}: not merged\n${reason}.\n\nThe branch still waits for your review in your checkout. ${own ? `Label it ${m.code("afk-merge")} again` : `Remove ${m.code("no-afk-merge")}`} to let the factory try again.`));
      return true;
    };
    const merged = async (sha: string, said: string) => {
      this.afterMerge!.merged(sha);
      board.set(key, { state: "merged", sha, by: "factory" });
      await source.merged(key);
      await source.comment(key, `${source.header}: merged\n${said} ${source.afterMerge}`);
      console.log(`[${key} merge] merged as ${sha.slice(0, 8)}`);
      return true;
    };

    // One that stopped between the merge and its bookkeeping.
    const earlier = landedAs(checkout, key, baseBranch);
    if (earlier && !gitIn(clone, "branch", "--list", branch)) {
      return merged(earlier, `Merged earlier as ${m.code(earlier.slice(0, 8))}, in your checkout, whose ${baseBranch} is not pushed; the factory could not say so then.`);
    }
    const report = readReport(repository, key);
    const wait = (why: string) => {
      this.note(`merge ${key}`, `${key} ${why}`);
      return false;
    };
    if (!report) return wait(`is not merged: ${mergeRefusal(report, [])}`);
    // What was reviewed, and not what the branch's name says now, which the containers of other stories can move too.
    const head = report.head!;
    let regate = "";
    let landed: Landed;
    try {
      const refusal = mergeRefusal(report, sensitiveFiles(clone, head, settings)) ?? mergesIn(repository, head);
      if (refusal) throw new MergeRefused(refusal, true);
      board.set(key, { state: "running", phase: "merge" }, { autoMerge: true });
      // It can hold a new file its tests left, and its branch goes with the merge.
      dropFolder(clone, branch);
      landed = await landBranch({
        checkout, clone, key, base: baseBranch, head,
        messages: [source.mergeMessage(key)].filter((line) => line !== undefined),
        regate: async (landing) => {
          // A commit the base branch has by now is left out, and what is left can change more than the whole did.
          const unread = mergeRefusal(report, sensitiveFiles(clone, `refs/heads/${landing}`, settings, `refs/remotes/origin/${baseBranch}`));
          if (unread) throw new MergeRefused(unread, true);
          board.set(key, { state: "running", phase: "gate-merge" });
          await using box = await readyBox(this.factory.parts.openBox, repository, image, network, landing);
          const result = await gateOn(repository, box, landing);
          regate = result.summary;
          return result.fresh.length === 0 ? undefined : failuresIn(result);
        },
      });
    } catch (error) {
      if (error instanceof MergeRefused && !error.permanent) {
        board.set(key, { state: "review" });
        return wait(`waits to be merged: ${error.message}`);
      }
      return refuse(error instanceof MergeRefused ? error.message : `landing failed: ${errorText(error)}`);
    }
    // Not in the try: when the ticket cannot be written, the story is merged all the same, and the next poll says so.
    return merged(landed.merge, `Rebased onto ${baseBranch} with every commit signed again, then merged as ${m.code(landed.merge.slice(0, 8))}, in your checkout, whose ${baseBranch} is not pushed. ${landed.regated
      ? `${baseBranch} had moved since the branch was built, so the gate ran again on the rebased branch: ${regate}.`
      : `${baseBranch} had not moved since the branch was built, so the gate in the review comment covers this exact tree.`} Its branches are deleted.`);
  }
}

// One factory at a time in a home: a second would take the first one's running stories for interrupted ones. Today's
// factory has a lock of its own.
const PID_FILE = path.join(FACTORY_HOME, "repositories", "factory.pid");
const otherFactory = (): number | undefined => {
  try {
    const pid = Number(fs.readFileSync(PID_FILE, "utf8"));
    process.kill(pid, 0);
    return pid;
  } catch {
    // No file, or that process is gone.
    return undefined;
  }
};

export class Factory {
  private readonly repositories = new Map<string, Served>();
  private readonly runs = new Set<Promise<boolean>>();
  // Each story this process has set out to build or refused, and whether it was to be had.
  readonly begun = new Map<string, boolean>();
  private readonly notes = notes();
  private list: { served: ListedRepository[]; refused: RefusedRepository[] } | undefined;
  private wake = () => {};

  constructor(readonly options: Options, readonly parts: Parts = PARTS) {}

  // How many more stories may start, whichever repository they are of.
  free(): number {
    return this.options.limit - [...this.repositories.values()].reduce((sum, { running }) => sum + running.size, 0);
  }

  // A story that ends frees a slot, so the loop looks again at once.
  track(run: Promise<boolean>) {
    const tracked = run.then((again) => {
      this.runs.delete(tracked);
      if (again) this.wake();
      return again;
    });
    this.runs.add(tracked);
  }

  // The operator's list, for each poll. One that cannot be read leaves the last one standing.
  private readList() {
    try {
      const { served, refused } = loadRepositories();
      const taken = served.filter((r) => workedByToday(r.settings.tickets));
      const why = "today's factory works its ticket source, and a story has one factory";
      this.list = { served: served.filter((r) => !taken.includes(r)), refused: [...refused, ...taken.map(({ name }) => ({ name, refused: why }))] };
      this.notes.forget("list");
    } catch (error) {
      if (!this.list) throw error;
      this.notes.note("list", `[factory] keeps the repositories it has: ${(error as Error).message}`);
    }
    for (const { name, refused } of this.list.refused) this.notes.note(`refused ${name}`, `[factory] ${name} is not served: ${refused}`);
    for (const { name } of this.list.served) this.notes.forget(`refused ${name}`);
    const document: ServedRepositories = {
      schema: 1,
      updatedAt: new Date().toISOString(),
      repositories: [...this.list.served.map(({ name, settings: { tickets } }) => ({ name, board: path.relative(FACTORY_HOME, foldersOf(name).board), tickets })), ...this.list.refused],
    };
    // As with a board, one that cannot be written never stops the factory.
    try {
      writeAtomically(path.join(FACTORY_HOME, "served.json"), `${JSON.stringify(document, null, 2)}\n`);
      this.notes.forget("served");
    } catch (error) {
      this.notes.note("served", `[factory] could not write served.json: ${(error as Error).message}`);
    }
    return this.list;
  }

  // The named stories whose turn has not come, or undefined when the factory runs whatever its sources hold.
  private get left(): string[] | undefined {
    return this.options.pinned?.filter((key) => !this.begun.has(key));
  }

  // A pass for every repository whose last one has ended.
  poll() {
    const { served } = this.readList();
    const all: Repository[] = served.map((listed) => ({ ...listed, folders: foldersOf(listed.name) }));
    for (const listed of served) {
      const { name } = listed;
      const mine = this.left?.filter((key) => splitKey(key)?.repository === name);
      if (mine?.length === 0) continue;
      const one = this.repositories.get(name) ?? new Served(this, name, this.options);
      this.repositories.set(name, one);
      one.board?.write();
      one.pass ??= one.look(listed, all, mine)
        .then(() => this.notes.forget(`pass ${name}`), (error) => this.notes.note(`pass ${name}`, `[factory] ${name}: its round failed, and is tried again at the next poll: ${errorText(error)}`))
        .finally(() => (one.pass = undefined));
    }
  }

  // Every pass and story there is, to their end.
  async settled() {
    while (this.runs.size > 0 || [...this.repositories.values()].some((one) => one.pass)) {
      await Promise.all([...[...this.repositories.values()].map((one) => one.pass), ...this.runs]);
    }
  }

  // The exit code. It ends by itself only when stories were pinned.
  async run(): Promise<number> {
    const stop = (why: string) => {
      console.log(`[factory] ${why}`);
      return 1;
    };
    const { limit, pollSeconds, pinned } = this.options;
    if (!fs.existsSync(ENV_FILE)) return stop(`${ENV_FILE} is missing: it holds the model credential the gateways add (see .sandcastle/README.md)`);
    const other = otherFactory();
    if (other !== undefined) return stop(`another factory for several repositories (pid ${other}) is running; stop it first`);
    fs.mkdirSync(path.dirname(PID_FILE), { recursive: true });
    fs.writeFileSync(PID_FILE, String(process.pid));
    process.on("exit", () => fs.rmSync(PID_FILE, { force: true }));

    let list: { served: ListedRepository[]; refused: RefusedRepository[] };
    try {
      list = this.readList();
    } catch (error) {
      return stop((error as Error).message);
    }
    if (pinned) {
      for (const key of pinned) {
        const name = splitKey(key)?.repository;
        if (name === undefined) return stop(`FACTORY_TICKET: ${key} is not a story's key, which is its repository's name and its ticket's key, such as ${storyKey("leaveflow", "LF-26")}`);
        if (!list.served.some((r) => r.name === name)) return stop(`FACTORY_TICKET: ${key} is of ${name}, which ${list.refused.some((r) => r.name === name) ? "is not served" : `${REPOSITORIES_FILE} does not list`}`);
      }
    }
    console.log(`[factory] ${pinned ? `only ${pinned.join(", ")}` : `watching ${list.served.map((r) => r.name).join(", ") || "no repository"} every ${pollSeconds}s`}; ${limit} at a time, ${MODEL}`);
    if (pinned) {
      // A story that ends can free the slot or the files that another one waits for, and a pass under way misses it.
      this.wake = () => this.poll();
      let begun: number;
      do {
        begun = this.begun.size;
        this.poll();
        await this.settled();
      } while (this.left!.length > 0 && this.begun.size > begun);
      const not = pinned.filter((key) => !this.begun.get(key));
      if (not.length > 0) return stop(`did not build ${not.join(", ")}: the lines above say why`);
      console.log("[factory] done");
      return 0;
    }
    while (true) {
      this.poll();
      await new Promise<void>((resolve) => {
        const timer = setTimeout(resolve, pollSeconds * 1000);
        this.wake = () => {
          clearTimeout(timer);
          resolve();
        };
      });
    }
  }
}
