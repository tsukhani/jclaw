// The factory that serves several repositories: at every poll, each one on the operator's list gets a pass of its own, from
// its folders and network to its tickets, its merges and the stories it may start. A pass waits for nothing of another
// repository's, so a fault or a long image build in one leaves the others' stories running. README.md, "Running it".
import * as fs from "node:fs";
import * as path from "node:path";
import { nextBlockers, outsideBlockers } from "../blockers.ts";
import { Board, aboutOf, blockedReason, waitingOn, writeAtomically, type Settings as BoardSettings } from "../board.ts";
import { repositoryOf } from "../github.ts";
import { PROJECT } from "../jira-intake.ts";
import { MainBuild, askForBuild } from "../main-build.ts";
import { MergeRefused, dropFolder, landBranch, landedAs, landedOn, type Landed } from "../merge.ts";
import { Overloads, overloadReason } from "../overload.ts";
import { ENV_FILE, FACTORY_HOME, GITHUB_ENV_FILE, REPO_ROOT, SETTINGS_FILE, STATE, readEnvFile } from "../paths.ts";
import { buildMode, heldFiles, parsePlan, pickNonOverlapping, type RunningStory, type StoryPlan } from "../plan.ts";
import { overruled, promptContext, rejectionFeedback, type Snapshot } from "../tracker.ts";
import { runningOf } from "../running.ts";
import * as sandcastle from "@ai-hero/sandcastle";
import { MANIFEST, SKILL, bmadCopy } from "./bmad.ts";
import type { EnsureImage, EnsureNetwork, Image, ListedRepository, Network, NotReady, RefusedRepository, Repository, ServedRepositories, Settings, TicketSource } from "./contract.ts";
import { foldersOf, openRepository } from "./folders.ts";
import { ensureImage } from "./image.ts";
import { openTicketSources, readEach, reason as errorText } from "./intake.ts";
import { prompt } from "./instructions.ts";
import { splitKey, storyKey } from "./keys.ts";
import { dockerMemoryGb, ensureNetwork } from "./network.ts";
import { REPOSITORIES_FILE, loadRepositories } from "./repos.ts";
import { mergeRefusal } from "./review.ts";
import { sensitiveFiles, sourcesOf } from "./settings.ts";
import { MODEL, failuresIn, fitting, gateOn, gitIn, mergesIn, openBox, readReport, readyBox, runStory, type OpenBox } from "./story.ts";

// What the loop does with Docker, which a check without it stands in for.
export type Parts = {
  ensureNetwork: EnsureNetwork;
  ensureImage: EnsureImage;
  openBox: OpenBox;
  dockerMemoryGb: () => number | undefined;
  // Of the factory's own code, as this checkout's main has it, and of its settings: both load once, at the start.
  version: () => string;
};
const version = (): string => `${gitIn(REPO_ROOT, "rev-parse", "refs/heads/main:.sandcastle")} ${JSON.stringify(readEnvFile(SETTINGS_FILE))}`;
export const PARTS: Parts = { ensureNetwork, ensureImage, openBox, dockerMemoryGb, version };

export type Options = {
  // Stories at once, all repositories together.
  limit: number;
  pollSeconds: number;
  // The keys of the only stories to run, each once, and then end.
  pinned?: string[];
  // Something starts the factory again when it ends, as launchd does.
  supervised?: boolean;
};
export const optionsFrom = (env: NodeJS.ProcessEnv): Options => {
  const limit = Number(env.FACTORY_MAX_PARALLEL || 2);
  if (!Number.isInteger(limit) || limit < 1) throw new Error(`FACTORY_MAX_PARALLEL must be a positive integer, got "${env.FACTORY_MAX_PARALLEL}"`);
  const pollSeconds = Number(env.FACTORY_POLL_SECONDS || 120);
  if (!(pollSeconds > 0)) throw new Error(`FACTORY_POLL_SECONDS must be a positive number, got "${env.FACTORY_POLL_SECONDS}"`);
  const pinned = env.FACTORY_TICKET?.split(",").map((key) => key.trim()).filter(Boolean);
  return { limit, pollSeconds, ...(pinned?.length ? { pinned } : {}), ...(env.FACTORY_SUPERVISED ? { supervised: true } : {}) };
};

// Two factories on one source would claim each other's stories.
const workedByToday = (settings: Settings): boolean =>
  runningOf(path.join(STATE, "factory.pid")) !== undefined && sourcesOf(settings).some((t) => (t.source === "jira" ? t.project === PROJECT : t.repository.toLowerCase() === repositoryOf(readEnvFile(GITHUB_ENV_FILE).GITHUB_REPO)?.toLowerCase()));

// What a story's container is started with.
type Ready = { network: Network; image: Image };

const PLAN_BRANCH = "factory/plan";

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

// `memoryGb` is what its container may take.
type Running = RunningStory & { memoryGb: number };

// One repository, across the polls.
class Served {
  // This process's stories and landings, with the files each holds.
  readonly running = new Map<string, Running>();
  // A pass still under way: no second one starts beside it.
  pass: Promise<void> | undefined;
  board: Board | undefined;
  private readonly boardSettings: BoardSettings;
  private readonly notes = notes();
  private readonly predicted = new Map<string, { updated: string; plan: StoryPlan }>();
  private opened: { from: string; sources: TicketSource[] } | undefined;
  // The names of the sources whose interrupted stories are back in the queue. Until then, nothing of theirs is started.
  private readonly recovered = new Set<string>();
  // The merged stories whose ticket this process has told so.
  private readonly told = new Set<string>();
  // The stories whose ticket it has told that the operator's check before a merge says no.
  private readonly held = new Set<string>();
  // The operator's command for after a merge, as the list has it now, and what is still due to it.
  private command: string | undefined;
  private afterMerge: MainBuild | undefined;

  constructor(private readonly factory: Factory, private readonly name: string, readonly options: Options) {
    this.boardSettings = { FACTORY_MAX_PARALLEL: options.limit, FACTORY_CPUS: 0, FACTORY_POLL_SECONDS: options.pollSeconds, FACTORY_MODEL: MODEL };
  }

  private note(topic: string, message: string) {
    this.notes.note(topic, `[factory] ${this.name}: ${message}`);
  }

  // What `ask` finds in `sources`, and those it could read. For a story of the others nothing is started and nothing
  // changes, and the rest go on.
  private async read<T>(what: string, ask: (source: TicketSource) => Promise<T[]>, sources = this.opened!.sources): Promise<{ found: T[]; read: TicketSource[] }> {
    const readings = await readEach(sources, ask);
    for (const reading of readings) {
      const topic = `${what} from ${reading.source.name}`;
      if ("found" in reading) this.notes.forget(topic);
      else this.note(topic, `could not read ${topic}: ${reading.unread}`);
    }
    const good = readings.filter((reading) => "found" in reading);
    return { found: good.flatMap((reading) => reading.found), read: good.map((reading) => reading.source) };
  }

  private get started(): TicketSource[] {
    return this.opened!.sources.filter((source) => this.recovered.has(source.name));
  }

  private sourceOf(key: string): TicketSource {
    const source = this.opened!.sources.find((s) => s.owns(key));
    if (!source) throw new Error(`no ticket source of ${this.name} has ${key}`);
    return source;
  }

  // Asks a project's workflow once, and again only when the list or a settings file changed.
  private openSources(repository: Repository, served: Repository[]) {
    const from = JSON.stringify(served.map(({ name, checkout, settings: { baseBranch, tickets } }) => [name, checkout, baseBranch, tickets]));
    if (this.opened?.from !== from) this.opened = { from, sources: openTicketSources(repository, served) };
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
    this.openSources(repository, served);
    await this.recover(board);

    if (!mine) await this.requeueUnblocked(board);
    // Before any landing, which may need it: a landing takes a slot that every repository waits for, and an image can take
    // hours to build.
    const ready = await this.ready(repository);
    if (!mine && !("notReady" in ready)) await this.landAll(repository, board, ready);
    // Each by itself, so that a key that is not there stops no other.
    const { found: candidates, read } = mine
      ? { found: (await Promise.all(mine.map((key) => this.read(key, async (s) => (this.sourceOf(key) === s ? [await s.snapshotToState(key)] : []), this.started)))).flatMap(({ found }) => found), read: [] }
      : await this.read("its stories", (s) => s.intake(), this.started);
    if (!mine) await this.reconcile(repository, board, candidates, read);
    if ("notReady" in ready) this.note("ready", `starts and merges no story: ${ready.notReady}`);
    else this.notes.forget("ready");
    await this.round(repository, board, candidates, ready);

    // The open stories the factory will not build that hold its candidates, for the board alone.
    const { blockers, failure } = await nextBlockers(board.blockers, !mine && read.length < this.opened!.sources.length, () => outsideBlockers(candidates, (key) => board.has(key), async (key) => this.opened!.sources.find((s) => s.blocker)?.blocker!(key)));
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
  // committed. A source that cannot say which they are is asked again at the next poll.
  private async recover(board: Board) {
    const due = this.opened!.sources.filter((source) => !this.recovered.has(source.name));
    const { found: orphans, read } = await this.read("the interrupted stories", (s) => s.orphaned(), due);
    for (const key of orphans) {
      const source = this.sourceOf(key);
      board.set(key, { state: "waiting", reason: "interrupted by the last stop" });
      await source.requeued(key);
      await source.comment(key, `${source.header} was interrupted\nThe factory stopped while working on this story. Its branch keeps what was committed, and the next round goes on with it.`);
      console.log(`[factory] ${key}: interrupted by the last stop, queued again`);
    }
    for (const { name } of read) this.recovered.add(name);
  }

  // `run` tells whether something is to be done at once now that it has ended. After one that failed or has to wait, the
  // next try is the next poll's: at once, it would only fail again.
  private track(key: string, story: Running, run: Promise<boolean>) {
    this.running.set(key, story);
    const ended = run.catch((error) => {
      console.log(`[${key}] failed: ${errorText(error)}`);
      return false;
    });
    this.factory.track(ended.finally(() => this.running.delete(key)));
  }

  // A story the operator cleared by removing `afk-blocked` goes back to the queue.
  private async requeueUnblocked(board: Board) {
    for (const key of board.keys("blocked")) {
      try {
        const source = this.sourceOf(key);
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
  private async reconcile({ checkout, settings: { baseBranch } }: Repository, board: Board, candidates: Snapshot[], read: TicketSource[]) {
    const unread = (key: string) => !read.some((source) => source.owns(key));
    for (const s of candidates) board.describe(s.key, aboutOf(s));
    for (const key of board.keys("waiting")) if (!this.running.has(key) && !unread(key) && !candidates.some((c) => c.key === key)) board.remove(key);
    for (const key of board.keys("review", "refused")) {
      if (this.running.has(key) || unread(key)) continue;
      try {
        const source = this.sourceOf(key);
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
  private async round(repository: Repository, board: Board, candidates: Snapshot[], ready: Ready | NotReady) {
    const { folders: { clone, state }, settings: { baseBranch } } = repository;
    const overloads = new Overloads(path.join(state, "overloads.json"));
    const wait = (stories: Snapshot[], reason: string) => {
      for (const s of stories) {
        board.set(s.key, waitingOn(reason, s.blockedBy), aboutOf(s));
        this.notes.note(s.key, `[plan] ${s.key} waits: ${reason}`);
      }
    };
    const bmad = bmadCopy(repository);
    const unblocked: Snapshot[] = [];
    const { ready: due, held } = overloads.split(candidates.filter((c) => !this.running.has(c.key)), new Date());
    for (const { story, until } of held) wait([story], overloadReason(until));
    for (const story of due) {
      const m = this.sourceOf(story.key).markup;
      const blocked = blockedReason(story.blockedBy);
      if (story.refused) {
        await this.refuse(board, story, story.refused, `${story.refused}, so the agent would read text you have not approved. To approve the issue as it now reads, remove the ${m.code("afk")} label and add it again, then remove ${m.code("afk-blocked")}.`);
      } else if (!bmad && buildMode(story.labels, undefined).bmad) {
        await this.refuse(board, story, "it is labelled bmad, and its repository has no BMAD", `It is labelled ${m.code("bmad")}, and this repository's checkout has no BMAD: the factory looks for ${m.code(MANIFEST)} and ${m.code(SKILL)} there. Install it, or label the story ${m.code("no-bmad")} to have it built plain. Then remove ${m.code("afk-blocked")}.`);
      } else if (blocked) wait([story], blocked);
      else unblocked.push(story);
    }
    if (unblocked.length === 0) return;
    if ("notReady" in ready) return wait(unblocked, ready.notReady);
    const busy = `all ${this.options.limit} slots are busy`;
    const { memoryGb } = repository.settings.limits;
    const full = () => (this.factory.free() <= 0 ? busy : this.factory.crowded(memoryGb));
    // Before the planner, which takes a container too.
    const already = full();
    if (already) return wait(unblocked, already);

    const changedOn = this.changedOn(repository);
    const { found, read } = await this.read("its stories in review", (s) => s.inReview());
    // Of a source that cannot be read, those the board knows of.
    const inReview = [...found, ...board.keys("review", "refused").filter((key) => !read.some((source) => source.owns(key)))];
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
    const declined = unblocked.filter((s) => {
      const { header } = this.sourceOf(s.key);
      return Boolean(planOf(s)?.wontDo) && !this.options.pinned && !overruled(s, header) && rejectionFeedback(s, header) === undefined && changedOn(s.key).length === 0;
    });
    for (const s of declined) await this.decline(board, s, planOf(s)!.wontDo!);
    const { picked, deferred } = pickNonOverlapping(unblocked.filter((s) => !declined.includes(s)), files, inFlight);
    for (const { key, reason } of deferred) wait(unblocked.filter((s) => s.key === key), reason);

    // Counted here, with nothing awaited until every one of them has its slot: another repository's pass counts too.
    for (const story of picked) {
      const now = full();
      if (now) {
        wait([story], now);
        continue;
      }
      const wanted = buildMode(story.labels, planOf(story));
      const mode = wanted.bmad && !bmad ? { bmad: false, why: `the planner would have used BMAD, which this repository does not have. ${wanted.why}` } : wanted;
      console.log(`[plan] starting ${story.key}; ${baseBranch} is at ${gitIn(clone, "rev-parse", "--short", baseBranch)}`);
      this.notes.forget(story.key);
      board.describe(story.key, aboutOf(story));
      const own: Running = { predicted: files.get(story.key), built: false, memoryGb };
      this.factory.begun.set(story.key, false);
      this.track(story.key, own, runStory({
        repository, source: this.sourceOf(story.key), board, overloads, picked: story, mode, pinned: this.options.pinned !== undefined,
        open: (branch) => readyBox(this.factory.parts.openBox, repository, ready.image, ready.network, branch, mode.bmad ? bmad : undefined),
        built: () => (own.built = true),
      }).then((had) => (this.factory.begun.set(story.key, had), had)));
    }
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
  private async refuse(board: Board, story: Snapshot, reason: string, explained: string) {
    const source = this.sourceOf(story.key);
    this.factory.begun.set(story.key, false);
    console.log(`[plan] ${story.key} refused: ${reason}`);
    board.set(story.key, { state: "blocked", reason }, aboutOf(story));
    await source.blocked(story.key);
    await source.comment(story.key, `${source.header} will not start this\n${explained}`);
  }

  // The planner judged the story not worth building. It is labelled and explained, never closed.
  private async decline(board: Board, story: Snapshot, reason: string) {
    const source = this.sourceOf(story.key);
    console.log(`[plan] ${story.key} declined: ${reason}`);
    board.set(story.key, { state: "blocked", reason: `won't do: ${reason}` }, aboutOf(story));
    await source.addLabel(story.key, "wont-do");
    await source.comment(story.key, fitting(`${source.header}: won't do\n${reason}\n\nNothing was built. Close it if you agree. If not, remove the ${source.markup.code("wont-do")} label, and the factory will build it as written without judging it again.`));
  }

  // Lands every `afk-merge` story in review that a free slot allows: one takes a slot, since it may run the gate again.
  private async landAll(repository: Repository, board: Board, ready: Ready) {
    for (const key of (await this.read("its stories to merge", (s) => s.mergeQueue(), this.started)).found) {
      const { memoryGb } = repository.settings.limits;
      if (this.running.has(key) || this.factory.free() <= 0 || this.factory.crowded(memoryGb)) continue;
      this.track(key, { predicted: undefined, built: true, memoryGb }, this.land(repository, board, ready, key));
    }
  }

  // Merges a story's branch into the checkout's base branch, or says on the ticket why not and hands it back.
  private async land(repository: Repository, board: Board, { network, image }: Ready, key: string): Promise<boolean> {
    const source = this.sourceOf(key);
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
      board.set(key, { state: "merged", sha, by: "factory" });
      if (!this.told.has(key)) {
        this.afterMerge!.merged(sha);
        await source.comment(key, `${source.header}: merged\n${said} ${source.afterMerge}`);
        this.told.add(key);
      }
      // Last, since it takes the story out of the queue that tries the rest again.
      await source.merged(key);
      console.log(`[${key} merge] merged as ${sha.slice(0, 8)}`);
      return true;
    };

    // The operator's check before a merge.
    const mayMerge = async () => {
      if (repository.beforeMerge === undefined) return;
      const { code, said } = await askForBuild(checkout, repository.beforeMerge);
      if (code === 0) return void this.held.delete(key);
      const no = `The check that runs before a merge into ${baseBranch} does not pass`;
      const why = said || `exit code ${code}`;
      if (!this.held.has(key)) {
        // The command can say anything, and others may read this ticket.
        const comment = `${source.header}: waits to be merged\n${no}: ${source.others ? "what it said is in the factory's log" : why}\n\nThe factory asks it again at each poll, and merges the story once it passes.`;
        // A ticket that cannot be told now is told at a later poll: its story waits, and is not handed back.
        await source.comment(key, fitting(comment)).then(() => this.held.add(key), (error) => this.note(`held ${key}`, `could not tell ${key} that it waits: ${errorText(error)}`));
      }
      throw new MergeRefused(`${no}: ${why}`, false);
    };

    // One that stopped between the merge and its bookkeeping.
    const earlier = landedAs(checkout, key, baseBranch);
    if (earlier && !gitIn(clone, "branch", "--list", branch)) {
      return merged(earlier, `Merged earlier as ${m.code(earlier.slice(0, 8))}, in your checkout, whose ${baseBranch} is not pushed; the factory could not finish its ticket then.`);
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
      await mayMerge();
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
          if (result.fresh.length > 0) return failuresIn(result);
          // The gate can take longer than the check needs to turn.
          await mayMerge();
          return undefined;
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

  // Why one more container may not start beside the running ones: when they take more than Docker has, it ends whichever
  // process it likes. One with nothing beside it starts whatever its limit, since no wait would make room for it.
  crowded(memoryGb: number): string | undefined {
    const running = [...this.repositories.values()].flatMap((served) => [...served.running.values()]);
    const total = running.length > 0 ? this.parts.dockerMemoryGb() : undefined;
    const taken = running.reduce((sum, story) => sum + story.memoryGb, 0);
    if (total === undefined || taken + memoryGb <= total) return undefined;
    const gb = (n: number) => Number(n.toFixed(1));
    return `its container may take ${gb(memoryGb)} GB, and those running may take ${gb(taken)} of Docker's ${gb(total)} GB`;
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
      const taken = served.filter((r) => workedByToday(r.settings));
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
      repositories: [...this.list.served.map(({ name, settings }) => ({
        name,
        board: path.relative(FACTORY_HOME, foldersOf(name).board),
        tickets: Object.assign({}, ...sourcesOf(settings).map(({ source: _, ...where }) => where)),
      })), ...this.list.refused],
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
    const other = runningOf(PID_FILE);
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
    const loaded = this.parts.version();
    const changed = () => {
      try {
        return this.parts.version() !== loaded;
      } catch (error) {
        this.notes.note("version", `[factory] could not read whether its code changed: ${errorText(error)}`);
        return false;
      }
    };
    const { supervised } = this.options;
    while (true) {
      const idle = this.runs.size === 0 && ![...this.repositories.values()].some((one) => one.pass);
      // Taking the list away is how the operator goes back to today's factory, so nothing more is started.
      if (supervised && !fs.existsSync(REPOSITORIES_FILE)) {
        this.notes.note("gone", `[factory] ${REPOSITORIES_FILE} is gone; it ends once nothing of it runs`);
        if (idle) return 0;
      } else {
        if (changed()) {
          const what = "[factory] its code or its settings changed";
          if (supervised && idle) {
            console.log(`${what}; it ends, and launchd starts it again with the change`);
            return 0;
          }
          if (!supervised) this.notes.note("version", `${what}; restart it to load the change`);
        }
        this.poll();
      }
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
