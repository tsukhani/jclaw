// The types the parts of the several-repository factory meet at (JF-1753), with no behavior. Each part implements its
// own, named above it here, and main.ts joins them.
import type { BindMountSandboxProvider } from "@ai-hero/sandcastle";
import type { Document } from "../board.ts";
import type { Tracker } from "../tracker.ts";

// settings.ts: a repository's settings file, read from its base branch. README.md, "The settings file", says what each
// key means. Every command runs in a story's container, in the root of its worktree.
export type TestCommand = {
  name: string;
  run: string;
  // The JUnit XML files `run` and `rerun.run` write. `*` matches within one folder.
  reports: string;
  // `each`, filled in for every test to rerun, takes the place of {tests} in `run`. Without it, a rerun is `run` again.
  rerun?: { run: string; each: string };
  // Prints NONE, ALL, or what goes in place of {tests}: the tests that the branch's change can reach. It runs on the
  // branch, with the commit the branch was cut from in FACTORY_BASE.
  select?: string;
};
export type TicketSettings = { source: "jira"; project: string } | { source: "github"; repository: string };
export type Settings = {
  baseBranch: string;
  container: string;
  setup: string;
  check: string;
  tests: TestCommand[];
  // The settings file and the container's files are too, though this list need not name them: ask sensitiveFiles instead.
  sensitivePaths: string[];
  hosts: string[];
  limits: { memoryGb: number; cpus: number; commandMinutes: number };
  // One of each kind at most. settings.ts's sourcesOf gives them as a list.
  tickets: TicketSettings | TicketSettings[];
};

// repos.ts: an entry of the operator's repository list whose settings file passed. `checkout` is an absolute path,
// `beforeMerge` and `afterMerge` the only commands that run on the operator's machine, and `landing` the commands that
// they run there to merge a story themselves.
export type ListedRepository = { name: string; checkout: string; beforeMerge?: string; afterMerge?: string; landing?: string[]; settings: Settings };
export type RefusedRepository = { name: string; refused: string };

// folders.ts: absolute paths of this repository's own. `board` is a file, `caches` the folder its containers share.
export type Folders = { clone: string; logs: string; state: string; caches: string; board: string };
export type Repository = ListedRepository & { folders: Folders };

// keys.ts: `<repository>-<ticket>`, such as leaveflow-LF-5 or smolvm-GH-15, for branches, file names and the board. A
// repository's name has no capital letter and a ticket's key starts with one, so a key splits in only one way.
export type StoryKey = `${string}-${string}-${number}`;

export type Exec = (command: string) => Promise<{ stdout: string; exitCode: number }>;
// Why a repository starts no story at this poll, in words for the log and the board: an image that did not build, or a
// gateway the operator stopped.
export type NotReady = { notReady: string };

// image.ts: the image built from the base branch's container file. Only what is listed here reaches a container; any
// other right the container file asks for does not.
export type Image = { name: string; user: { uid: number; gid: number; home: string }; env: Record<string, string> };
export type EnsureImage = (repository: Repository) => Promise<Image | NotReady>;
// Runs `setup` in a started container, and throws with the end of its output when it fails.
export type SetUp = (repository: Repository, exec: Exec) => Promise<void>;

// network.ts: the Docker network of this repository's containers, and the variables that point them at its gateway.
export type Network = { name: string; env: Record<string, string> };
// A gateway whose configuration changed is replaced only while `idle`, since running stories talk through it.
export type EnsureNetwork = (repository: Repository, idle: boolean) => Promise<Network | NotReady>;
// network.ts too: the one way a story's container starts, so every limit is set in one place. It mounts
// `folders.caches` and names the mount in FACTORY_CACHE, and `bmad`, which no container can write to, when there is one.
export type SandboxFor = (repository: Repository, image: Image, network: Network, bmad?: string) => BindMountSandboxProvider;

// gate.ts: a test as JUnit XML names it. `suite` is the name of its TestCommand; not every runner writes `file`.
export type TestId = { suite: string; classname: string; name: string; file?: string };
// `command` is "setup", "check" or a TestCommand's name. A run with no report, an empty one or a cut-off one names no test.
export type Failure = { command: string; test?: TestId; message: string };
export type GateResult = {
  // The branch's own: any holds the story back.
  fresh: Failure[];
  // The base branch has them too, so they do not count.
  onBaseToo: Failure[];
  // Failed in the run and passed in the rerun.
  flakes: Failure[];
  // Tests the base branch runs and the branch does not, for the ticket comment.
  deleted: TestId[];
  skipped: TestId[];
  // One line for the ticket comment.
  summary: string;
};
// Runs `body` with the base branch checked out in the same worktree, and the story's branch back afterwards. The gate
// itself runs `setup` on each side.
export type OnBase = <T>(body: () => Promise<T>) => Promise<T>;
// Throws when the gate could judge nothing, such as a run that breaks off on the base branch too.
export type Gate = (settings: Settings, exec: Exec, onBase: OnBase) => Promise<GateResult>;

// review.ts: a point the first review raised and the branch does not fix. `rating` is the harm if the point is right,
// "none" for one found false. `from` is where the reason comes from: "spec" is the agent's own, and never enough.
export type Rating = "none" | "low" | "medium" | "high";
export type ReviewPoint = {
  point: string;
  // path:line, when the point has one place.
  where?: string;
  outcome: "dismissed" | "deferred";
  rating: Rating;
  reason: string;
  from: "ticket" | "rules" | "code" | "spec";
};
// After the second reviewer has ruled on every such point. The ticket comment lists `standing`, or says there is none; a
// deferred one rated medium or higher keeps the story from an automatic merge. A `reopened` one is still to be fixed, and
// a `fixed` one is so by the second reviewer's word, in the commit it names.
export type ReviewResult = { standing: ReviewPoint[]; reopened: ReviewPoint[]; fixed: (ReviewPoint & { commit: string })[] };

// intake.ts: today's Tracker for one of a repository's ticket sources. Every key it takes or gives is a StoryKey, a blocker's
// included when a served repository's source owns it. An epic, and a story `findings` filed, keep the ticket's own key.
// `others` says that people besides the operator may read its tickets.
export type TicketSource = Tracker & { readonly repository: string; readonly others: boolean };
// One source for each that the settings file names. `served` is every repository served, this one included: a blocker can
// be another's story.
export type OpenTicketSources = (repository: Repository, served: Repository[]) => TicketSource[];

// What the Software Factory page reads. `folders.board` holds a RepositoryBoard: board.json's fields (README.md,
// "Board") and the repository, with a StoryKey for each story's `key`.
export type RepositoryBoard = Document & { repository: string };
// FACTORY_HOME/served.json: each entry of the repository list. `board` is the board's path from FACTORY_HOME, and
// `tickets` lets a reader link a story to its ticket.
export type ServedRepositories = {
  schema: 1;
  updatedAt: string;
  repositories: ({ name: string; board: string; tickets: { project?: string; repository?: string } } | RefusedRepository)[];
};
