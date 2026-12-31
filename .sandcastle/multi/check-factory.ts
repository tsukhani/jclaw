// A factory for the checks of the loop, with everything real but the containers, the agent and the tickets' servers: a box
// here is a worktree and a shell on this machine, and its agent a function that says and commits what a test asks of it.
import { HOME } from "./check-home.ts";
import assert from "node:assert/strict";
import { execFile, execFileSync } from "node:child_process";
import * as fs from "node:fs";
import * as path from "node:path";
import { ENV_FILE } from "../paths.ts";
import { commit, gitIn, newRepo } from "./check-repo.ts";
import { Github, Jira, connect, type Ticket } from "./check-tickets.ts";
import { BMAD_MOUNT } from "./bmad.ts";
import type { Image, ReviewPoint, Settings } from "./contract.ts";
import { Factory, type Options, type Parts } from "./loop.ts";
import { REPOSITORIES_FILE } from "./repos.ts";
import type { StoryReport } from "./review.ts";
import type { Box } from "./story.ts";

const key = path.join(HOME, "signing-key");
execFileSync("ssh-keygen", ["-q", "-t", "ed25519", "-N", "", "-C", "check", "-f", key]);
process.env.GIT_CONFIG_GLOBAL = path.join(HOME, "gitconfig");
fs.writeFileSync(`${key}.signers`, `operator@example.com ${fs.readFileSync(`${key}.pub`, "utf8")}`);
fs.writeFileSync(process.env.GIT_CONFIG_GLOBAL, `[user]\n\tname = Operator\n\temail = operator@example.com\n\tsigningKey = ${key}\n[gpg]\n\tformat = ssh\n[gpg "ssh"]\n\tallowedSignersFile = ${key}.signers\n`);
fs.writeFileSync(ENV_FILE, "ANTHROPIC_API_KEY=made-up\n");
// A landing that a test stops halfway leaves its folder there.
process.env.TMPDIR = HOME;

// A claim waits two seconds for a rival, and no test here has one.
export const later = globalThis.setTimeout;
// Nor does a test wait for a factory's next poll, which would keep this process up.
export const POLL_SECONDS = 3600;
globalThis.setTimeout = ((run: () => void, ms?: number, ...rest: []) => {
  const timer = later(run, ms === 2000 ? 1 : ms, ...rest);
  return ms === POLL_SECONDS * 1000 ? timer.unref() : timer;
}) as typeof setTimeout;
export const lines: string[] = [];
console.log = (...said: unknown[]) => void lines.push(said.join(" "));

// Any two letters are a project.
const letters = [..."ABCDEFGHIJKLMNOPQRSTUVWXYZ"];
const projects = Object.fromEntries(letters.flatMap((a) => letters.map((b) => [a + b, { review: ["Story", "Bug"] as ("Story" | "Bug")[], board: "scrum" as const }])));
export const jira = new Jira(projects);
export const github = new Github();
await connect(jira, github);

// One test, which fails when there is a file called broken.
export const TESTS = `failure=
[ -e broken ] && failure="<failure message='broken is there'/>"
echo "<testsuites><testsuite name='all'><testcase classname='all' name='works'>$failure</testcase></testsuite></testsuites>" > junit.xml
[ -z "$failure" ]
`;
export type Listed = { name: string; checkout: string; baseBranch?: string; beforeMerge?: string; afterMerge?: string; landing?: string[] };
// Its stories are in the Jira project of its own name.
export const repository = (name: string, over: Partial<Settings> = {}, listed: Partial<Listed> = {}): Listed => {
  const checkout = newRepo(name);
  const settings: Settings = {
    baseBranch: "main", container: ".devcontainer/devcontainer.json", setup: "true", check: "true", tests: [{ name: "tests", run: "sh tests.sh", reports: "junit.xml" }],
    sensitivePaths: [], hosts: [], limits: { memoryGb: 4, cpus: 2, commandMinutes: 1 }, tickets: { source: "jira", project: name.toUpperCase() }, ...over,
  };
  const files = { ".software-factory.json": JSON.stringify(settings), [settings.container]: '{ "image": "stand-in" }', "tests.sh": TESTS, ".gitignore": "junit.xml\n", "notes.txt": "one\n" };
  commit(checkout, settings.baseBranch, files);
  return { name, checkout, baseBranch: settings.baseBranch, ...listed };
};
export const list = (...repositories: Listed[]) => fs.writeFileSync(REPOSITORIES_FILE, JSON.stringify({ repositories }));

// What the agent is asked in one run, or in one message that goes on with it, and how long it may say nothing.
export type Turn = { phase: string; story: string; folder: string; asked: string; values: Record<string, string>; idle: number; commit: (files: Record<string, string | null>) => string };
export type Agent = (turn: Turn) => string | Promise<string>;
export const points = (...left: ReviewPoint[]) => `<points>${JSON.stringify(left)}</points>`;
export const ruling = (rulings: object[] = [], own: ReviewPoint[] = []) => `<review>${JSON.stringify({ points: rulings, own })}</review>`;
export const brief = { summary: "It does it.", acceptanceCriteria: [{ criterion: "It is done", met: true, evidence: "all > works" }], decisions: [], risks: [], preExisting: [], testsRun: [] };
export const POINT: ReviewPoint = { point: "A name is unclear", where: "notes.txt:1", outcome: "dismissed", rating: "low", reason: "The code names it so everywhere", from: "code" };
export const stands = (id: string, p = POINT) => ({ id, ruling: "stands", outcome: p.outcome, rating: p.rating, reason: p.reason, from: p.from });
// A story that goes well: each change is a file named after its story.
export const well: Agent = ({ phase, story, asked, values, commit }) => {
  if (phase === "plan") {
    const keys = [...values.STORIES.matchAll(/^## (\S+): /gm)].map((m) => m[1]);
    return `<plan>${JSON.stringify(Object.fromEntries(keys.map((k) => [k, { files: [`${k}.txt`], bmad: false, why: "The ticket says it all." }])))}</plan>`;
  }
  if (phase === "implement") commit({ [`${story}.txt`]: "done\n" });
  if (phase === "rework") commit({ [`${story}.txt`]: "done again\n" });
  if (phase === "implement" || phase === "rework") return points();
  if (phase === "review") return ruling([...values.POINTS?.matchAll(/"id":"(P\d+)"/g) ?? []].map((m) => stands(m[1])));
  return phase === "brief" ? `<brief>${JSON.stringify(brief)}</brief>` : asked;
};
export const but = (over: Record<string, Agent>): Agent => (turn) => (over[turn.phase] ?? well)(turn);

// As in a container, no command there can move a branch other than a story's.
const HOOKS = path.join(HOME, "hooks");
fs.mkdirSync(HOOKS);
fs.writeFileSync(path.join(HOOKS, "reference-transaction"), "#!/bin/sh\n[ \"$1\" = prepared ] || exit 0\n! grep -v ' refs/heads/agent/' | grep -q ' refs/heads/'\n", { mode: 0o755 });
const locked = () => ({ ...process.env, GIT_CONFIG_COUNT: "1", GIT_CONFIG_KEY_0: "core.hooksPath", GIT_CONFIG_VALUE_0: HOOKS });

export const boxes: string[] = [];
export const seen: Turn[] = [];
// Sandcastle's own ways with a branch's folder: it takes one that is there as it is, and keeps one that has changes.
export const openBox = (agent: Agent): Parts["openBox"] => async (repository, _image, _network, branch, bmad = "/nowhere") => {
  const { clone } = repository.folders;
  const folder = path.join(clone, ".sandcastle/worktrees", branch.replaceAll("/", "-"));
  if (!fs.existsSync(folder)) gitIn(clone, "worktree", "add", "--quiet", folder, branch);
  boxes.push(`${branch} opened`);
  const temporary = fs.mkdtempSync(path.join(HOME, "box-"));
  const turn = async (name: string, asked: string, values: Record<string, string>, idle: number) => {
    const [phase, story] = name.split(" ");
    const ref = `refs/heads/${branch}`;
    const before = gitIn(clone, "rev-parse", ref).trim();
    const said: Turn = {
      phase, story, folder, asked, values, idle,
      commit: (files) => {
        for (const [file, text] of Object.entries(files)) {
          fs.mkdirSync(path.dirname(path.join(folder, file)), { recursive: true });
          if (text === null) fs.rmSync(path.join(folder, file));
          else fs.writeFileSync(path.join(folder, file), text);
        }
        gitIn(folder, "add", "--all");
        gitIn(folder, "commit", "--quiet", "-m", `${phase} of ${story}`);
        return gitIn(folder, "rev-parse", "HEAD").trim();
      },
    };
    seen.push(said);
    const stdout = await agent(said);
    const commits = gitIn(clone, "rev-list", `${before}..${ref}`).split("\n").filter(Boolean).map((sha) => ({ sha }));
    return { stdout, commits, completionSignal: stdout.match(/<promise>COMPLETE<\/promise>/)?.[0], resume: (message: string, options: { idleTimeoutSeconds: number; logging: { path: string } }) => turn(`${path.basename(options.logging.path, ".log").replace(`${story}-`, "")} ${story}`, message, {}, options.idleTimeoutSeconds) };
  };
  return {
    exec: (command: string) => new Promise((resolve) => {
      execFile("/bin/sh", ["-c", command.replaceAll("/tmp/", `${temporary}/`).replaceAll(BMAD_MOUNT, bmad)], { cwd: folder, env: locked() }, (error, stdout, stderr) => resolve({ stdout, stderr, exitCode: error ? Number(error.code) : 0 }));
    }),
    // Never the real one, which would end what else runs on this machine.
    endLeftovers: async () => fs.appendFileSync(path.join(HOME, `ran-${repository.name}`), "ended what was left\n"),
    run: ({ name, prompt, promptFile, promptArgs, idleTimeoutSeconds }: { name: string; prompt?: string; promptFile?: string; promptArgs?: Record<string, string>; idleTimeoutSeconds: number }) =>
      turn(name, prompt ?? fs.readFileSync(promptFile!, "utf8"), promptArgs ?? {}, idleTimeoutSeconds),
    [Symbol.asyncDispose]: async () => {
      boxes.push(`${branch} closed`);
      if (gitIn(folder, "status", "--porcelain") === "") gitIn(clone, "worktree", "remove", "--force", folder);
    },
  } as unknown as Box;
};

// A box that a factory stops in: `at` picks the command after which nothing more happens.
export const stopping = (agent: Agent, at: (command: string, branch: string, folder: string) => boolean) => {
  const stop = { stopped: false, openBox: (async (...asked) => {
    const box = await openBox(agent)(...asked);
    const folder = path.join(asked[0].folders.clone, ".sandcastle/worktrees", asked[3].replaceAll("/", "-"));
    const exec: Box["exec"] = async (command, options) => {
      const last = at(command, asked[3], folder);
      const done = await box.exec(command, options);
      if (!last) return done;
      stop.stopped = true;
      return killed();
    };
    return { ...box, exec };
  }) as Parts["openBox"] };
  return stop;
};

export const image: Image = { name: "stand-in", user: { uid: 1000, gid: 1000, home: "/home/agent" }, env: {} };
export const factory = (agent: Agent = well, parts: Partial<Parts> = {}, options: Partial<Options> = {}) =>
  new Factory({ limit: 2, pollSeconds: POLL_SECONDS, ...options }, { ensureNetwork: async ({ name }) => ({ name, env: {} }), ensureImage: async () => image, openBox: openBox(agent), dockerMemoryGb: () => 64, version: () => "1", ...parts });
export const once = async (one: Factory) => {
  one.poll();
  await one.settled();
};
// Its lock, which this process would find to be its own.
export const LOCK = path.join(HOME, "repositories/factory.pid");
// The exit code of a factory started for `pinned` alone.
export const named = (pinned: string[], agent?: Agent, parts?: Partial<Parts>, options: Partial<Options> = {}): Promise<number> => {
  fs.rmSync(LOCK, { force: true });
  return factory(agent, parts, { ...options, pinned }).run();
};
export const fileOf = (name: string, file: string) => path.join(HOME, "repositories", name, file);
export const report = (story: string): StoryReport => JSON.parse(fs.readFileSync(fileOf(story.split("-")[0], `logs/${story}-report.json`), "utf8"));
export const boardOf = (name: string) => JSON.parse(fs.readFileSync(fileOf(name, "board.json"), "utf8"));
export const entryOf = (story: string) => boardOf(story.split("-")[0]).stories.find((s: { key: string }) => s.key === story);
export const stateOf = (story: string) => entryOf(story)?.state;
export const lastComment = (ticket: Ticket) => ticket.comments.at(-1)!.body;
export const phases = (story: string) => seen.filter((t) => t.story === story).map((t) => t.phase);
// The factory stops as when it is killed: what it was doing never ends, and the next one finds what is there.
export const killed = () => new Promise<never>(() => {});
export const until = async (what: () => boolean) => {
  for (let i = 0; i < 2000 && !what(); i++) await new Promise((resolve) => later(resolve, 5));
  assert.ok(what(), "it did not happen");
};
// A poll does nothing for a repository whose last pass has not ended, so one alone could be lost.
export const pollUntil = (one: Factory, what: () => boolean) => until(() => (one.poll(), what()));

