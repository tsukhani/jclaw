// One story of one repository, from its claim to a branch that waits for your review: the agent's runs, the gate between
// them, the two reviews, and what the ticket is told. loop.ts decides which story starts, and when. README.md,
// "Running it".
import { execFileSync } from "node:child_process";
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import * as sandcastle from "@ai-hero/sandcastle";
import { aboutOf, autoMerges, type Board } from "../board.ts";
import { Brief, fileFindings, preExistingSection, type Filed } from "../brief.ts";
import { leftoverChanges, restartEmptyBranch } from "../merge.ts";
import { MAX_OVERLOADS, afterFailure, overloadReason, resetsOverloads, type Overloads } from "../overload.ts";
import { bmadOutcome, buildHaltReason, buildsTheDiff, type BuildMode } from "../plan.ts";
import { promptContext, rejectionFeedback, type Snapshot } from "../tracker.ts";
import { installBmad } from "./bmad.ts";
import { repairedTests, type Repair } from "./changed-tests.ts";
import type { GateResult, Image, Network, Repository, ReviewPoint, ReviewResult, TicketSource } from "./contract.ts";
import { gate, gateLines, quote } from "./gate.ts";
import { setUp } from "./image.ts";
import { reason as errorText } from "./intake.ts";
import { briefPrompt, prompt, repairPrompt, type PromptName } from "./instructions.ts";
import { splitKey } from "./keys.ts";
import { END_LEFTOVERS, sandboxFor } from "./network.ts";
import { UNLISTED, firstReview, pointsToRule, repairedSection, reviewSection, secondReview, type Again, type StoryReport } from "./review.ts";
import { parseJson, reads, sensitiveFiles } from "./settings.ts";

export const MODEL = process.env.FACTORY_MODEL ?? "claude-opus-5-5";
const MAX_REPAIRS = 2;

export const gitIn = (repo: string, ...args: string[]): string =>
  execFileSync("/usr/bin/git", ["-C", repo, ...args], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();

// The folder of `checkout` that holds `branch`, which git then replaces for nobody. Asked of a fetch, since one in the
// middle of a rebase holds the branch too, and no list of worktrees says so.
const folderHolding = (checkout: string, clone: string, base: string, branch: string): string | undefined => {
  try {
    gitIn(checkout, "fetch", "--quiet", "--dry-run", "--force", clone, `refs/heads/${base}:refs/heads/${branch}`);
  } catch (error) {
    return /checked out at '(.+)'/.exec(String((error as { stderr?: string }).stderr))?.[1];
  }
};

// A container with a branch's worktree in it: Sandcastle's, or a check's stand-in.
export type Box = Pick<sandcastle.Sandbox, "run" | "exec"> & AsyncDisposable & { endLeftovers: () => Promise<unknown> };
// `bmad` is bmad.ts's folder, for a story that BMAD is to build.
export type OpenBox = (repository: Repository, image: Image, network: Network, branch: string, bmad?: string) => Promise<Box>;
export const openBox: OpenBox = async (repository, image, network, branch, bmad) => {
  const box = await sandcastle.createSandbox({ cwd: repository.folders.clone, branch, sandbox: sandboxFor(repository, image, network, bmad) });
  return Object.assign(box, { endLeftovers: () => box.exec(END_LEFTOVERS) });
};

const run = async (box: Box, command: string): Promise<string> => {
  const { stdout, stderr, exitCode } = await box.exec(command);
  if (exitCode !== 0) throw new Error(`${command} failed: ${stderr.trim()}`);
  return stdout.trim();
};

// Takes back every change to a tracked file. `git reset --hard` writes to the branch too, and the one of a landing is
// read-only in its container.
const DISCARD = "git checkout --quiet --force";

// Runs commands of the repository's own in the folder of `branch`, where all the agent did is committed: what they change
// in its files is not the agent's. A note of it stays when the factory stops halfway, for the next start.
const noteOf = ({ folders }: Repository, branch: string) => path.join(folders.state, `${branch.replaceAll("/", "-")}-commands`);
const ownCommands = async <T>(repository: Repository, box: Box, branch: string, body: () => Promise<T>): Promise<T> => {
  const note = noteOf(repository, branch);
  fs.writeFileSync(note, "");
  try {
    return await body();
  } finally {
    if (await run(box, DISCARD).then(() => true, () => false)) fs.rmSync(note);
  }
};

// A box ready for work on `branch`.
export const readyBox = async (open: OpenBox, repository: Repository, image: Image, network: Network, branch: string, bmad?: string): Promise<Box> => {
  const box = await open(repository, image, network, branch, bmad);
  try {
    // A stop while the gate had the base branch's commit checked out leaves the folder there, and Sandcastle takes it up
    // as it is: the gate would then judge that commit in place of the story. Any change is from the repository's own
    // commands, since build() refuses one of the agent's.
    const base = quote(repository.settings.baseBranch);
    await run(box, `test "$(git symbolic-ref --short HEAD)" = ${branch} || { git merge-base --is-ancestor HEAD ${base} && git switch --quiet --discard-changes ${branch}; } && ${DISCARD}`);
    await ownCommands(repository, box, branch, () => setUp(repository, (command) => box.exec(command)));
    return box;
  } catch (error) {
    await box[Symbol.asyncDispose]();
    throw error;
  }
};

// What the agent left in no commit. The gate would judge it, and the branch does not have it.
const uncommitted = async (box: Box): Promise<string | undefined> => {
  const files = await run(box, "git diff --name-only HEAD");
  return files ? `these tracked files have changes that are in no commit, so commit or discard them: ${files.replaceAll("\n", ", ")}` : undefined;
};

// Why the branch cannot be merged as it was judged.
export const mergesIn = ({ folders: { clone }, settings: { baseBranch } }: Repository, commit: string): string | undefined => {
  const merges = gitIn(clone, "log", "--merges", "--format=%h", `refs/heads/${baseBranch}..${commit}`).replaceAll("\n", ", ");
  return merges ? `the branch holds merge commits (${merges}), and the rebase before a merge leaves those out with every change made in them: rebase it onto ${baseBranch}, so that each change is in an ordinary commit` : undefined;
};

// A gate that ran nothing, for the reason `message` gives.
const held = (command: string, message: string): GateResult =>
  ({ fresh: [{ command, message }], onBaseToo: [], flakes: [], deleted: [], skipped: [], summary: `nothing ran, since ${message}` });

// gate.ts on the box's branch, which is checked out before and after.
export const gateOn = async (repository: Repository, box: Box, branch: string): Promise<GateResult> => {
  await box.endLeftovers();
  const left = await uncommitted(box);
  if (left) return held("git diff", left);
  return ownCommands(repository, box, branch, () =>
    gate(repository.settings, (command) => box.exec(command), async (body) => {
      await run(box, `git switch --quiet --discard-changes --detach ${quote(repository.settings.baseBranch)}`);
      try {
        return await body();
      } finally {
        await run(box, `git switch --quiet --discard-changes ${branch}`);
      }
    }));
};

export const failuresIn = ({ fresh }: GateResult): string => {
  const names = fresh.map(({ command, test, message }) => (test ? `${command}: ${[test.classname, test.name].filter(Boolean).join(" > ")}: ` : "") + message.split("\n")[0]);
  return names.slice(0, 20).join("; ") + (names.length > 20 ? ` and ${names.length - 20} more` : "");
};

// What is kept in state/ of a story whose build is done, so that a run cut off after it does not build it again. `points`
// are the ones the build leaves, `since` the commit after which a fix of one counts, and `unlisted` says that the list is
// not whole. All that is of the submission that follows `offers` earlier ones and answers `feedback`, and of no other;
// `repairs` are the branch's, whichever submission each round was of.
type Built = { offers: number; feedback?: string; since: string; points: ReviewPoint[]; unlisted: boolean; repairs: Repair[] };

export type Story = {
  repository: Repository;
  source: TicketSource;
  board: Board;
  overloads: Overloads;
  picked: Snapshot;
  mode: BuildMode;
  pinned: boolean;
  open: (branch: string) => Promise<Box>;
  // The branch holds the story's real diff from now on.
  built: () => void;
};

const specFile = ({ folders }: Repository, key: string): string => path.join(folders.logs, `${key}-spec.md`);
export const reportFile = ({ folders }: Repository, key: string): string => path.join(folders.logs, `${key}-report.json`);
export const readReport = (repository: Repository, key: string): StoryReport | undefined => {
  const file = reportFile(repository, key);
  return fs.existsSync(file) ? (JSON.parse(fs.readFileSync(file, "utf8")) as StoryReport) : undefined;
};

// A comment as a ticket takes it: Jira refuses one of more than 32,767 characters, and an issue can be public, where a
// path would name you.
export const fitting = (comment: string): string => {
  const text = comment.replaceAll(os.homedir(), "~");
  return text.length <= 32_000 ? text : `${text.slice(0, 32_000)}\n\nCut here, since a ticket takes no longer comment.`;
};

// False when the story was not to be had.
export const runStory = async ({ repository, source, board, overloads, picked, mode, pinned, open, built }: Story): Promise<boolean> => {
  const { checkout, landing, folders, settings } = repository;
  const { clone, logs, state } = folders;
  const base = settings.baseBranch;
  const key = picked.key;
  const ticket = splitKey(key)!.ticket;
  const branch = `agent/${key}`;
  const m = source.markup;
  const git = (...args: string[]) => gitIn(clone, ...args);
  const head = () => git("rev-parse", `refs/heads/${branch}`);
  const madeSince = (commit: string) => git("rev-list", `${commit}..refs/heads/${branch}`).split("\n").filter(Boolean);

  const offers = picked.comments.filter((c) => c.body.startsWith(`${source.header}: ready for review`)).length;
  const feedback = rejectionFeedback(picked, source.header);
  const lessonsFile = path.join(state, "lessons.md");
  const lessons = fs.existsSync(lessonsFile) ? fs.readFileSync(lessonsFile, "utf8").trim() : "";
  const texts = { KEY: ticket, SUMMARY: picked.summary, DESCRIPTION: promptContext(picked), LESSONS: lessons || "None yet.", FEEDBACK: feedback || "None: this is the first submission." };
  let lesson: string | undefined;
  // The version, once this run has built with it.
  let bmad: string | undefined;

  const timings: Record<string, number> = {};
  const gates: { label: string; result: GateResult }[] = [];
  let peakMemoryGb: number | undefined;
  const measured = () => {
    const spent = Object.entries(timings).map(([phase, seconds]) => `${phase} ${seconds}s`).join(", ") || "none";
    return `Timings: ${spent}. ${peakMemoryGb === undefined ? "Peak memory not known." : `Peak memory: ${peakMemoryGb} GB of ${settings.limits.memoryGb}, what files take in memory included.`}`;
  };
  // The phase whose run threw, whose log says whether the model API was overloaded.
  let failedIn: string | undefined;
  const timed = async <T>(phase: string, body: () => Promise<T>): Promise<T> => {
    board.set(key, { state: "running", phase });
    const started = Date.now();
    try {
      const result = await body();
      if (resetsOverloads(phase)) overloads.completed(key);
      if (buildsTheDiff(phase)) built();
      return result;
    } catch (error) {
      failedIn ??= phase;
      throw error;
    } finally {
      timings[phase] = Math.round((Date.now() - started) / 1000);
      console.log(`[${key} ${phase}] ${timings[phase]}s`);
    }
  };
  const logOf = (phase: string) => path.join(logs, `${key}-${phase}.log`);

  // The agent's sessions, which only this run goes on with.
  const sessions = path.join(state, `${key}-sessions`);
  const agent = sandcastle.claudeCode(MODEL, { sessionStorage: { hostProjectsDir: sessions } });
  // An agent that runs one of the repository's commands says nothing until it ends.
  const idleTimeoutSeconds = Math.max(20, settings.limits.commandMinutes + 5) * 60;
  const optionsOf = (phase: string) => ({ idleTimeoutSeconds, logging: { type: "file" as const, path: logOf(phase) } });

  const work = async (box: Box, ahead: number): Promise<{ brief: Brief | undefined; review: ReviewResult; offered: string; repairs: Repair[] }> => {
    let last: sandcastle.SandboxRunResult | undefined;
    const start = async <N extends PromptName>(phase: string, name: N, values: Parameters<typeof prompt<N>>[2]) =>
      (last = await box.run({ name: `${phase} ${key}`, agent, ...prompt(name, repository, values), ...optionsOf(phase) }));
    const again = (phase: string): Again => async (message) => {
      if (!last?.resume) throw new Error("the agent's run left no session to go on with");
      return (last = await last.resume(message, optionsOf(phase)));
    };
    const gated = async (label: string): Promise<GateResult> => {
      const merges = mergesIn(repository, `refs/heads/${branch}`);
      const result = await timed(label, async () => (merges ? held("git log", merges) : gateOn(repository, box, branch)));
      gates.push({ label, result });
      return result;
    };

    const builtFile = path.join(state, `${key}-built.json`);
    // A file an earlier version of the factory wrote has no `repairs`.
    const kept = (): Built | undefined => (fs.existsSync(builtFile) ? { repairs: [], ...JSON.parse(fs.readFileSync(builtFile, "utf8")) } : undefined);
    const save = (was: Omit<Built, "offers" | "feedback" | "repairs">): Built => {
      const whole = { offers, feedback, repairs: kept()?.repairs ?? [], ...was };
      fs.writeFileSync(builtFile, JSON.stringify(whole, null, 2));
      return whole;
    };
    const implement = () => timed("implement", async (): Promise<Built> => {
      const { commits } = await start("implement", "implement", texts);
      if (commits.length === 0) throw new Error("the implementer made no commits");
      const points = await firstReview(last!, again("implement"));
      return save({ since: head(), points, unlisted: false });
    });
    // In two runs, so that a ticket which can be read in more than one way goes back with its questions before any code is
    // written. A stop is in the spec's frontmatter, or in a file in its place when there is no spec yet.
    const buildWithBmad = async (): Promise<Built> => {
      bmad = await installBmad(repository, (command) => box.exec(command));
      if (!picked.labels.includes("bmad")) await source.addLabel(key, "bmad");
      const specText = async (file: string): Promise<string> => {
        const text = await run(box, `cat ${quote(file)}`);
        fs.writeFileSync(specFile(repository, key), `${text}\n`);
        return text;
      };
      const spec = await timed("spec", async () => {
        await start("spec", "bmad-spec", texts);
        const { stdout: file } = await box.exec("ls -t _bmad-output/implementation-artifacts/*.md 2>/dev/null | head -1");
        if (!file.trim()) throw new Error("BMAD wrote no spec");
        const { status, result } = bmadOutcome(await specText(file.trim()));
        if (status !== "ready-for-dev") throw new Error(`BMAD stopped at the spec (${status}):\n${result}`);
        return file.trim();
      });
      return timed("build", async () => {
        const { commits, completionSignal } = await start("build", "bmad-build", { KEY: ticket, SPEC: spec });
        const text = await specText(spec);
        const { status, result } = bmadOutcome(text);
        if (status !== "done") throw new Error(`BMAD stopped building (${status}):\n${buildHaltReason(result, completionSignal !== undefined)}`);
        if (commits.length === 0) throw new Error("the BMAD build made no commits");
        const points = await firstReview(last!, again("build"), text);
        return save({ since: head(), points, unlisted: false });
      });
    };
    const rework = () => timed("rework", async (): Promise<Built> => {
      const before = readReport(repository, key);
      const since = before?.head ?? head();
      const { stdout } = await start("rework", "rework", texts);
      // Not this run's alone: one cut off after its commits has none left to make.
      if (madeSince(since).length === 0) throw new Error("the rework made no commits");
      const said = [...stdout.matchAll(/<lesson>([\s\S]*?)<\/lesson>/g)].at(-1)?.[1].trim();
      const points = await firstReview(last!, again("rework"));
      if (said && said.toLowerCase() !== "none") {
        lesson = said;
        fs.appendFileSync(lessonsFile, `- ${said} (${key} review, ${new Date().toISOString().slice(0, 10)})\n`);
      }
      // The new submission answers for what the one before it left, too.
      const left = before?.review ? [...before.review.reopened, ...before.review.standing] : [];
      return save({ since, points: [...left, ...points], unlisted: before?.review === undefined });
    });
    const earlier = (): Built | undefined => {
      if (ahead === 0) fs.rmSync(builtFile, { force: true });
      const was = kept();
      return was?.offers === offers && was.feedback === feedback ? was : undefined;
    };
    let submission = earlier();
    if (submission || (feedback === undefined && ahead > 0)) {
      console.log(`[${key}] goes on with its branch, which is ${ahead} commit(s) ahead of ${base}`);
      built();
      // Its builder was cut off, and only it could have said what it left.
      submission ??= save({ since: head(), points: [], unlisted: true });
    } else {
      submission = feedback !== undefined ? await rework() : mode.bmad ? await buildWithBmad() : await implement();
    }
    const { since, points, unlisted, repairs } = submission;
    // A round cut off before its end was noted, after which nothing else has run.
    const cutOff = repairs.find((r) => r.to === undefined);
    if (cutOff) {
      cutOff.to = head();
      save(submission);
    }

    let result = await gated("gate-1");
    for (let round = 1; result.fresh.length > 0 && round <= MAX_REPAIRS; round++) {
      const message = repairPrompt(result.fresh);
      const phase = `repair-${round}`;
      const repair: Repair = { from: head() };
      repairs.push(repair);
      save(submission);
      await timed(phase, () => (last?.resume ? again(phase)(message) : box.run({ name: `${phase} ${key}`, agent, prompt: message, ...optionsOf(phase) }).then((went) => (last = went))));
      repair.to = head();
      save(submission);
      result = await gated(`gate-${round + 1}`);
    }
    if (result.fresh.length > 0) throw new Error(`the gate is still red after ${MAX_REPAIRS} repair rounds: ${failuresIn(result)}`);

    let judged = head();
    const review = await timed("review", async () => {
      const { stdout } = await start("review", "review", { ...texts, POINTS: pointsToRule(points) });
      // The rework's commits too, and those of a review that was cut off: any can be what fixed a point.
      const ruled = await secondReview(points, { stdout, commits: madeSince(since).map((sha) => ({ sha })) }, again("review"));
      const left = await uncommitted(box);
      if (left) await again("review")(`On your branch ${left}. Then output <promise>COMPLETE</promise>.`);
      return ruled;
    });
    if (unlisted) review.reopened.push(UNLISTED);
    if (head() !== judged) {
      judged = head();
      const after = await gated("gate-review");
      if (after.fresh.length > 0) throw new Error(`the review left the gate red: ${failuresIn(after)}`);
    }

    const brief = await timed("brief", async () => {
      const briefIn = (stdout: string): Brief => {
        const block = [...stdout.matchAll(/<brief>([\s\S]*?)<\/brief>/g)].at(-1)?.[1];
        if (block === undefined) throw new Error("no <brief> block found");
        return parseJson(Brief, block, "<brief>", "is not a key it can hold");
      };
      const first = await again("brief")(briefPrompt());
      try {
        return briefIn(first.stdout);
      } catch (error) {
        const second = await again("brief")(`Your <brief> did not validate: ${(error as Error).message}. Output only the corrected <brief> block.`);
        try {
          return briefIn(second.stdout);
        } catch {
          return undefined;
        }
      }
    });
    if (head() !== judged) throw new Error("the agent committed to the branch while it wrote the brief, after the last gate");
    // Sandcastle keeps a folder that has changes, and the story's next run would refuse it.
    await run(box, DISCARD);
    return { brief, review, offered: judged, repairs };
  };

  const build = async () => {
    if (!git("branch", "--list", branch)) {
      if (feedback !== undefined) throw new Error(`${branch} is not in the factory's clone, so another developer's factory built it: assign the story to them`);
      git("branch", "--no-track", branch, base);
    }
    const ahead = restartEmptyBranch(clone, branch, base);
    const leftover = leftoverChanges(clone, branch);
    if (leftover && !fs.existsSync(noteOf(repository, branch))) throw new Error(`an earlier run left uncommitted changes to ${leftover.files.join(", ")} in ${leftover.path}: commit or discard them, then try again`);
    await using box = await open(branch);
    try {
      return await work(box, ahead);
    } finally {
      const peak = await box.exec("cat /sys/fs/cgroup/memory.peak").catch(() => undefined);
      if (Number(peak?.stdout) > 0) peakMemoryGb = Number((Number(peak!.stdout) / 1024 ** 3).toFixed(1));
    }
  };

  // The comment carries the factory's own facts beside the agent's brief: the agent cannot see the gate.
  const reviewComment = (brief: Brief | undefined, review: ReviewResult, sensitive: string[], repaired: string[], findings: Filed[]): string => {
    const message = source.mergeMessage(key);
    const merge = [`Merge branch '${branch}'`, message].filter(Boolean).map((line) => `-m "${line}"`).join(" ");
    const commands = landing
      ? landing.filter((command) => message !== undefined || !command.includes("{message}")).map((command) => command.replaceAll("{branch}", branch).replaceAll("{message}", message ?? ""))
      : [`git rebase --force-rebase ${base} ${branch}`, `git switch ${base}`, `git merge --no-ff ${merge} ${branch}`];
    const lines = [
      `${source.header}: ready for review`,
      // Above the commands, since one of the operator's own can run the branch's code before it merges it.
      ...(sensitive.length === 0 ? [] : [
        "", m.heading("(!) Read these first"), ...sensitive.map((f) => m.bullet(m.code(f))),
        "A file listed here can run on your machine, instruct later agents or decide what an agent may do. Read each one line by line before you run the commands below. The factory does not merge this branch.", "",
      ]),
      `Local branch ${m.code(branch)} in the checkout of this comment's author, not pushed. It waits there until you land it. ${landing ? "In your checkout, run:" : "The rebase makes its commits yours:"}`,
      ...commands.map((command) => m.bullet(m.code(command))),
      `${sensitive.length > 0 || repaired.length > 0 ? "" : `${autoMerges(picked) && !pinned
        ? `It has ${m.code("afk-merge")}: the factory merges it, or says here why not.`
        : `Or label it ${picked.labels.includes("afk") || !pinned ? "" : `${m.code("afk")} and `}${m.code("afk-merge")}, and the factory merges it.`} `}Model: ${MODEL}.`,
      ...(mode.bmad && fs.existsSync(specFile(repository, key))
        ? [bmad ? `Built by BMAD ${bmad} because: ${mode.why}` : "Built by BMAD.", `Its spec, with what its own review found, is ${m.code(path.basename(specFile(repository, key)))} among the repository's logs.`]
        : [mode.bmad ? "Built plain." : `Built plain because: ${mode.why}`]),
    ];
    if (feedback !== undefined) lines.push("Reworked after your review.");
    lines.push(...repairedSection(repaired, base, m));
    lines.push("");
    if (brief) {
      lines.push(brief.summary, "", m.heading("Acceptance criteria"), ...brief.acceptanceCriteria.map((c) => m.bullet(`${c.met ? m.met : m.unmet} ${c.criterion}: ${c.evidence}`)));
      if (brief.decisions.length > 0) lines.push("", m.heading("Decisions"), ...brief.decisions.map(m.bullet));
      if (brief.risks.length > 0) lines.push("", m.heading("For the reviewer"), ...brief.risks.map(m.bullet));
    } else {
      lines.push("The agent's brief did not validate; see the run log.");
    }
    lines.push(...reviewSection(review, m));
    if (!source.others) lines.push(...preExistingSection(findings, m));
    else if (brief?.preExisting.length) {
      const filed = findings.flatMap((f) => f.filed ?? []);
      lines.push("", m.heading("Pre-existing, left unchanged"), `${brief.preExisting.length} found, and not described here, where others may read them. ${filed.length > 0 ? `Filed as ${filed.join(", ")}. ` : ""}They are in the story's report, ${m.code(path.basename(reportFile(repository, key)))}, among the repository's logs.`);
    }
    if (lesson) lines.push("", m.heading("Lesson recorded"), lesson, `Every later story of this repository is told it, from ${m.code("lessons.md")} in its state folder: move it into the repository's rules, or delete it there.`);
    lines.push("", m.heading("Factory gates"), ...gates.slice(0, -1).map(({ label, result }) => m.bullet(`${label}: ${result.summary}`)), ...gateLines(gates.at(-1)!.result, m), m.bullet(measured()));
    return lines.join("\n");
  };

  // Whether `commit` replaces commits on the branch in the operator's checkout, or an error saying why it may not. An
  // agent that rebased has replaced its own, and only those the factory put there last are the factory's to replace.
  const replaces = (commit: string): boolean => {
    const there = gitIn(checkout, "for-each-ref", "--format=%(objectname)", `refs/heads/${branch}`);
    const folder = folderHolding(checkout, clone, base, branch);
    if (folder) throw new Error(`${branch} is checked out in ${folder}, and git replaces no branch that is: switch to another branch there, then send the story back`);
    if (!there || reads(clone, "merge-base", "--is-ancestor", there, commit)) return false;
    if (there === readReport(repository, key)?.head) return true;
    throw new Error(`${branch} in your checkout holds commits that are not the factory's, and it would replace them: merge the branch yourself, or delete it there and send the story back`);
  };

  if (!(await source.claim(key))) {
    console.log(`[${key}] not taken: it is not To Do, or someone else has it`);
    board.remove(key);
    return false;
  }
  board.set(key, { state: "running", phase: "picked-up" }, aboutOf(picked));
  try {
    await source.started(key);
    // A story taken through its epic's label gets its own, which the queries for stories in review read.
    if (!pinned && !picked.labels.includes("afk")) await source.addLabel(key, "afk");
    if (feedback === "") throw new Error("it came back from review without a comment: say in a comment what to change, then send it back");
    // Asked before anything is built too, since a build that has nowhere to go is lost.
    replaces(branch);
    const { brief, review, offered, repairs } = await build();
    // A local branch in the operator's checkout, for them to review and merge.
    gitIn(checkout, "fetch", "--quiet", ...(replaces(offered) ? ["--force"] : []), clone, `${offered}:refs/heads/${branch}`);
    const sensitive = sensitiveFiles(clone, offered, settings);
    if (sensitive.length > 0) console.log(`[${key}] changes files a human must read: ${sensitive.join(", ")}`);
    const repaired = repairedTests(clone, base, offered, repairs);
    if (repaired.length > 0) console.log(`[${key}] changed tests of ${base} in a repair round: ${repaired.join(", ")}`);
    const findings = brief && source.findings ? await fileFindings(source.findings, picked, brief.preExisting) : [];
    for (const f of findings) console.log(`[${key}] pre-existing ${f.location}: ${f.error ? `not filed: ${f.error}` : `${f.already ? "already filed as" : "filed as"} ${f.filed}`}`);
    // Before the ticket says so: a merge reads it, and the next rework.
    fs.writeFileSync(reportFile(repository, key), JSON.stringify({ key, branch, head: offered, model: MODEL, mode, timings, peakMemoryGb, gates, brief, review, repairedTests: repaired, findings }, null, 2));
    await source.reviewing(key);
    await source.comment(key, fitting(reviewComment(brief, review, sensitive, repaired, findings)));
    board.set(key, { state: "review" });
    console.log(`[${key} done] waits for review\n${gitIn(clone, "log", "--shortstat", "--format=%h %an %s", `${base}..${branch}`)}`);
  } catch (error) {
    let reason = errorText(error);
    const overload = afterFailure(overloads, key, failedIn && fs.existsSync(logOf(failedIn)) ? fs.readFileSync(logOf(failedIn), "utf8") : undefined, new Date());
    if (overload) {
      const { line, verdict } = overload;
      if (verdict.requeue) {
        console.log(`[${key} requeued] ${failedIn}: ${line} (overload ${verdict.count} of ${MAX_OVERLOADS}); eligible again at ${verdict.until.toISOString()}`);
        board.set(key, { state: "waiting", reason: overloadReason(verdict.until) });
        await source.requeued(key);
        await source.comment(key, `${source.header}: model API overloaded\nThe ${failedIn} phase ended on ${m.code(line)}, so the model API was overloaded rather than the story at fault. Branch ${m.code(branch)} (local) keeps every commit, and the factory will try again after ${verdict.until.toISOString().slice(0, 16).replace("T", " ")} UTC.`);
        return true;
      }
      reason = `the model API was overloaded on ${verdict.count} consecutive tries, the last in the ${failedIn} phase: ${line}`;
    }
    console.log(`[${key} blocked] ${reason}`);
    board.set(key, { state: "blocked", reason: reason.split("\n")[0] });
    await source.blocked(key);
    await source.comment(key, fitting(`${source.header} gave up\nBranch ${m.code(branch)}, in the factory's clone. ${reason}\n\n${measured()}\n\nRemove the ${m.code("afk-blocked")} label, and at its next poll the factory moves the story back to To Do and tries again. A run for this story alone does not poll: move it back yourself, then start it again.`));
  } finally {
    fs.rmSync(sessions, { recursive: true, force: true });
  }
  return true;
};
