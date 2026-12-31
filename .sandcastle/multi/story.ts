// One story of one repository, from its claim to a branch that waits for your review: the agent's runs, the gate between
// them, the two reviews, and what the ticket is told. loop.ts decides which story starts, and when. README.md,
// "Running it".
import { execFileSync } from "node:child_process";
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import * as sandcastle from "@ai-hero/sandcastle";
import type { Board } from "../board.ts";
import { Brief, fileFindings, preExistingSection, type Filed } from "../brief.ts";
import { leftoverChanges, restartEmptyBranch } from "../merge.ts";
import { MAX_OVERLOADS, afterFailure, overloadReason, resetsOverloads, type Overloads } from "../overload.ts";
import { buildsTheDiff, type BuildMode } from "../plan.ts";
import { promptContext, rejectionFeedback, type Snapshot } from "../tracker.ts";
import type { GateResult, Image, Network, Repository, ReviewPoint, ReviewResult, TicketSource } from "./contract.ts";
import { gate, gateLines, quote } from "./gate.ts";
import { setUp } from "./image.ts";
import { reason as errorText } from "./intake.ts";
import { briefPrompt, prompt, repairPrompt, type PromptName } from "./instructions.ts";
import { splitKey } from "./keys.ts";
import { sandboxFor } from "./network.ts";
import { UNLISTED, firstReview, pointsToRule, reviewSection, secondReview, type Again, type StoryReport } from "./review.ts";
import { parseJson, sensitiveFiles } from "./settings.ts";

export const MODEL = process.env.FACTORY_MODEL ?? "claude-opus-5-5";
const MAX_REPAIRS = 2;

export const gitIn = (repo: string, ...args: string[]): string =>
  execFileSync("/usr/bin/git", ["-C", repo, ...args], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();

// A container with a branch's worktree in it: Sandcastle's, or a check's stand-in.
export type Box = Pick<sandcastle.Sandbox, "run" | "exec"> & AsyncDisposable;
export type OpenBox = (repository: Repository, image: Image, network: Network, branch: string) => Promise<Box>;
export const openBox: OpenBox = (repository, image, network, branch) =>
  sandcastle.createSandbox({ cwd: repository.folders.clone, branch, sandbox: sandboxFor(repository, image, network) });

const run = async (box: Box, command: string): Promise<string> => {
  const { stdout, stderr, exitCode } = await box.exec(command);
  if (exitCode !== 0) throw new Error(`${command} failed: ${stderr.trim()}`);
  return stdout.trim();
};

// A box ready for work on `branch`.
export const readyBox = async (open: OpenBox, repository: Repository, image: Image, network: Network, branch: string): Promise<Box> => {
  const box = await open(repository, image, network, branch);
  try {
    // A stop while the gate had the base branch's commit checked out leaves the folder there, and Sandcastle takes it up
    // as it is: the gate would then judge that commit in place of the story. What it holds beside it is what the
    // repository's own commands wrote.
    const base = quote(repository.settings.baseBranch);
    await run(box, `test "$(git symbolic-ref --short HEAD)" = ${branch} || { git merge-base --is-ancestor HEAD ${base} && git switch --quiet --discard-changes ${branch}; }`);
    await setUp(repository, (command) => box.exec(command));
    return box;
  } catch (error) {
    await box[Symbol.asyncDispose]();
    throw error;
  }
};

// gate.ts on the box's branch, which is checked out before and after.
export const gateOn = async (repository: Repository, box: Box, branch: string): Promise<GateResult> => {
  // The gate would judge them too, and the branch does not have them.
  const uncommitted = await run(box, "git status --porcelain --untracked-files=no");
  if (uncommitted) {
    const message = `these tracked files have changes that are in no commit, so commit or discard them:\n${uncommitted}`;
    return { fresh: [{ command: "git status", message }], onBaseToo: [], flakes: [], deleted: [], skipped: [], summary: "the branch has changes that are in no commit, so nothing ran" };
  }
  try {
    return await gate(repository.settings, (command) => box.exec(command), async (body) => {
      await run(box, `git switch --quiet --discard-changes --detach ${quote(repository.settings.baseBranch)}`);
      try {
        return await body();
      } finally {
        await run(box, `git switch --quiet --discard-changes ${branch}`);
      }
    });
  } finally {
    // Everything was committed, so what changed since is what the repository's own commands wrote.
    await box.exec("git reset --quiet --hard").catch(() => undefined);
  }
};

export const failuresIn = ({ fresh }: GateResult): string => {
  const names = fresh.map(({ command, test, message }) => (test ? `${command}: ${[test.classname, test.name].filter(Boolean).join(" > ")}: ` : "") + message.split("\n")[0]);
  return names.slice(0, 20).join("; ") + (names.length > 20 ? ` and ${names.length - 20} more` : "");
};

// What is kept in state/ of a story whose build is done, so that a run cut off after it does not build it again. `points`
// are the ones the build leaves, `since` the commit after which a fix of one counts, and `unlisted` says that the list is
// not whole. It is of the submission that follows `offers` earlier ones, and of no other.
type Built = { offers: number; since: string; points: ReviewPoint[]; unlisted: boolean };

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

export const runStory = async ({ repository, source, board, overloads, picked, mode, pinned, open, built }: Story): Promise<void> => {
  const { checkout, folders, settings } = repository;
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

  const work = async (box: Box, ahead: number): Promise<{ brief: Brief | undefined; review: ReviewResult; offered: string }> => {
    let last: sandcastle.SandboxRunResult | undefined;
    const start = async <N extends PromptName>(phase: string, name: N, values: Parameters<typeof prompt<N>>[2]) =>
      (last = await box.run({ name: `${phase} ${key}`, agent, ...prompt(name, repository, values), ...optionsOf(phase) }));
    const again = (phase: string): Again => async (message) => {
      if (!last?.resume) throw new Error("the agent's run left no session to go on with");
      return (last = await last.resume(message, optionsOf(phase)));
    };
    const gated = async (label: string): Promise<GateResult> => {
      const result = await timed(label, () => gateOn(repository, box, branch));
      gates.push({ label, result });
      return result;
    };

    const builtFile = path.join(state, `${key}-built.json`);
    const save = (was: Built): Built => {
      fs.writeFileSync(builtFile, JSON.stringify(was, null, 2));
      return was;
    };
    const implement = () => timed("implement", async (): Promise<Built> => {
      const { commits } = await start("implement", "implement", texts);
      if (commits.length === 0) throw new Error("the implementer made no commits");
      const points = await firstReview(last!, again("implement"));
      return save({ offers, since: head(), points, unlisted: false });
    });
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
      return save({ offers, since, points: [...left, ...points], unlisted: before?.review === undefined });
    });
    const earlier = (): Built | undefined => {
      if (ahead === 0) fs.rmSync(builtFile, { force: true });
      const was = fs.existsSync(builtFile) ? (JSON.parse(fs.readFileSync(builtFile, "utf8")) as Built) : undefined;
      return was?.offers === offers ? was : undefined;
    };
    let submission = earlier();
    if (submission || (feedback === undefined && ahead > 0)) {
      console.log(`[${key}] goes on with its branch, which is ${ahead} commit(s) ahead of ${base}`);
      built();
      // Its builder was cut off, and only it could have said what it left.
      submission ??= save({ offers, since: head(), points: [], unlisted: true });
    } else {
      submission = feedback === undefined ? await implement() : await rework();
    }
    const { since, points, unlisted } = submission;

    let result = await gated("gate-1");
    for (let round = 1; result.fresh.length > 0 && round <= MAX_REPAIRS; round++) {
      const message = repairPrompt(result.fresh);
      const phase = `repair-${round}`;
      await timed(phase, () => (last?.resume ? again(phase)(message) : box.run({ name: `${phase} ${key}`, agent, prompt: message, ...optionsOf(phase) }).then((went) => (last = went))));
      result = await gated(`gate-${round + 1}`);
    }
    if (result.fresh.length > 0) throw new Error(`the gate is still red after ${MAX_REPAIRS} repair rounds: ${failuresIn(result)}`);

    let judged = head();
    const review = await timed("review", async () => {
      const { stdout } = await start("review", "review", { ...texts, POINTS: pointsToRule(points) });
      // The rework's commits too, and those of a review that was cut off: any can be what fixed a point.
      return secondReview(points, { stdout, commits: madeSince(since).map((sha) => ({ sha })) }, again("review"));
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
    return { brief, review, offered: judged };
  };

  const build = async () => {
    if (!git("branch", "--list", branch)) {
      if (feedback !== undefined) throw new Error(`${branch} is not in the factory's clone, so another developer's factory built it: assign the story to them`);
      git("branch", "--no-track", branch, base);
    }
    const ahead = restartEmptyBranch(clone, branch, base);
    const leftover = leftoverChanges(clone, branch);
    if (leftover) throw new Error(`an earlier run left uncommitted changes to ${leftover.files.join(", ")} in ${leftover.path}: commit or discard them, then try again`);
    await using box = await open(branch);
    try {
      return await work(box, ahead);
    } finally {
      const peak = await box.exec("cat /sys/fs/cgroup/memory.peak").catch(() => undefined);
      if (Number(peak?.stdout) > 0) peakMemoryGb = Number((Number(peak!.stdout) / 1024 ** 3).toFixed(1));
    }
  };

  // The comment carries the factory's own facts beside the agent's brief: the agent cannot see the gate.
  const reviewComment = (brief: Brief | undefined, review: ReviewResult, sensitive: string[], findings: Filed[]): string => {
    const merge = [`Merge branch '${branch}'`, source.mergeMessage(key)].filter(Boolean).map((line) => `-m "${line}"`).join(" ");
    const lines = [
      `${source.header}: ready for review`,
      `Local branch ${m.code(branch)} in the checkout of this comment's author, not pushed. It waits there until you land it. The rebase makes its commits yours:`,
      ...[`git rebase --force-rebase ${base} ${branch}`, `git switch ${base}`, `git merge --no-ff ${merge} ${branch}`].map((command) => m.bullet(m.code(command))),
      `Or label it ${m.code("afk-merge")}, and the factory merges it. Model: ${MODEL}.`,
      mode.bmad ? `Built plain, as this factory builds every story. The planner would have used BMAD because: ${mode.why}` : `Built plain because: ${mode.why}`,
    ];
    if (feedback !== undefined) lines.push("Reworked after your review.");
    if (sensitive.length > 0) {
      lines.push("", m.heading("(!) Read these before you merge"), ...sensitive.map((f) => m.bullet(m.code(f))),
        "They run on your machine once merged, or instruct later agents: read them line by line. The factory does not merge this branch.");
    }
    lines.push("");
    if (brief) {
      lines.push(brief.summary, "", m.heading("Acceptance criteria"), ...brief.acceptanceCriteria.map((c) => m.bullet(`${c.met ? m.met : m.unmet} ${c.criterion}: ${c.evidence}`)));
      if (brief.decisions.length > 0) lines.push("", m.heading("Decisions"), ...brief.decisions.map(m.bullet));
      if (brief.risks.length > 0) lines.push("", m.heading("For the reviewer"), ...brief.risks.map(m.bullet));
    } else {
      lines.push("The agent's brief did not validate; see the run log.");
    }
    lines.push(...reviewSection(review, m));
    if (source.findings) lines.push(...preExistingSection(findings, m));
    else if (brief?.preExisting.length) {
      lines.push("", m.heading("Pre-existing, left unchanged"), `${brief.preExisting.length} found, and not listed here, where others may read them: they are in the story's report, ${m.code(path.basename(reportFile(repository, key)))}, among the repository's logs.`);
    }
    if (lesson) lines.push("", m.heading("Lesson recorded"), lesson, `Every later story of this repository is told it, from ${m.code("lessons.md")} in its state folder: move it into the repository's rules, or delete it there.`);
    lines.push("", m.heading("Factory gates"), ...gates.slice(0, -1).map(({ label, result }) => m.bullet(`${label}: ${result.summary}`)), ...gateLines(gates.at(-1)!.result, m), m.bullet(measured()));
    return lines.join("\n");
  };

  if (!(await source.claim(key))) {
    console.log(`[${key}] not taken: it is not To Do, or someone else has it`);
    board.remove(key);
    return;
  }
  board.set(key, { state: "running", phase: "picked-up" });
  await source.started(key);
  // A story taken through its epic's label gets its own, which the queries for stories in review read.
  if (!pinned && !picked.labels.includes("afk")) await source.addLabel(key, "afk");
  try {
    if (feedback === "") throw new Error("it came back from review without a comment: say in a comment what to change, then send it back");
    const { brief, review, offered } = await build();
    // A local branch in the operator's checkout, for them to review and merge.
    gitIn(checkout, "fetch", "--quiet", clone, `${branch}:${branch}`);
    const sensitive = sensitiveFiles(clone, branch, settings);
    if (sensitive.length > 0) console.log(`[${key}] changes files a human must read: ${sensitive.join(", ")}`);
    const findings = brief && source.findings ? await fileFindings(source.findings, picked, brief.preExisting) : [];
    for (const f of findings) console.log(`[${key}] pre-existing ${f.location}: ${f.error ? `not filed: ${f.error}` : `${f.already ? "already filed as" : "filed as"} ${f.filed}`}`);
    // Before the ticket says so: a merge reads it, and the next rework.
    fs.writeFileSync(reportFile(repository, key), JSON.stringify({ key, branch, head: offered, model: MODEL, mode, timings, peakMemoryGb, gates, brief, review, findings }, null, 2));
    await source.reviewing(key);
    await source.comment(key, fitting(reviewComment(brief, review, sensitive, findings)));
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
        return;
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
};
