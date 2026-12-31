// Auto-merge for stories labelled `afk-merge`: whether a branch in review may land unattended, and landing it.
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import { execFileSync } from "node:child_process";

// Not merged. A permanent refusal waits for a human; anything else is retried on the next poll.
export class MergeRefused extends Error {
  constructor(message: string, readonly permanent: boolean) {
    super(message);
  }
}

export type Report = {
  brief?: { acceptanceCriteria: { criterion: string; met: boolean }[] };
  // The branch tip the factory offered; reports written before auto-merge existed have none.
  head?: string;
};

// The checks that need no git: the factory's own report, the files a human must read before they run on the Mac, and
// the trust-boundary files a human must review whatever the label says.
export const mergeVerdict = (report: Report | undefined, sensitive: string[], trust: string[]): string | undefined => {
  if (!report) return "this harness has no report for it, so another developer's factory built it";
  if (!report.brief) return "the agent's brief did not validate, so its acceptance criteria are unconfirmed";
  const unmet = report.brief.acceptanceCriteria.filter((c) => !c.met);
  if (unmet.length > 0) return `acceptance criteria not met: ${unmet.map((c) => c.criterion).join("; ")}`;
  if (sensitive.length > 0) return `it changes files that run on your Mac once merged, which a human must read first: ${sensitive.join(", ")}`;
  if (trust.length > 0) return `it changes trust-boundary code, which a human must review first: ${trust.join(", ")}`;
  return undefined;
};

const git = (repo: string, ...args: string[]) =>
  execFileSync("/usr/bin/git", ["-C", repo, ...args], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();
const gitOrUndefined = (repo: string, ...args: string[]) => {
  try {
    return git(repo, ...args);
  } catch {
    return undefined;
  }
};
const stderrOf = (error: unknown) => {
  const e = error as { stderr?: string; message?: string };
  return (e.stderr || e.message || String(error)).trim().split("\n").slice(0, 4).join(" ");
};

// The checkout is mid-merge, mid-rebase or mid-cherry-pick, so its refs are not the operator's settled state.
const busy = (checkout: string) =>
  ["MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "rebase-merge", "rebase-apply"].find((p) =>
    fs.existsSync(path.resolve(checkout, git(checkout, "rev-parse", "--git-path", p))),
  );

// Nothing commits to the clone's main, so it follows the checkout's through an amend or rebase rather than refusing.
export const followMain = (clone: string) => {
  git(clone, "fetch", "--quiet", "origin", "main");
  git(clone, "reset", "--keep", "--quiet", "origin/main");
};

// A story's branch with no commits of its own, left by a run that stopped early, restarts from `base` rather than from
// the commit it was cut from; one a worktree holds is left for Sandcastle to reuse. Returns the commits ahead of `base`.
export const restartEmptyBranch = (clone: string, branch: string, base = "main"): number => {
  const ahead = Number(git(clone, "rev-list", "--count", `${base}..${branch}`));
  if (ahead === 0 && !worktreeHolding(clone, branch)) git(clone, "branch", "--force", branch, base);
  return ahead;
};

const worktreeHolding = (clone: string, branch: string): string | undefined =>
  git(clone, "worktree", "list", "--porcelain")
    .split("\n\n")
    .find((block) => block.split("\n").includes(`branch refs/heads/${branch}`))
    ?.split("\n")[0]
    .replace(/^worktree /, "");

// Runs git in a worktree of `clone` that a story's container has written to. The container can write the folder's .git
// file and the folder's record in the clone, and those tell git where its data and settings are. So both have to lead to
// the clone and to each other, and git takes the settings from the clone, whatever they say.
const gitInStory = (clone: string, folder: string, branch: string, ...args: string[]): string => {
  const common = path.join(fs.realpathSync(clone), ".git");
  const pointer = path.join(folder, ".git");
  // A relative path starts at the file that holds it.
  const leadsTo = (file: string) => fs.realpathSync(path.resolve(path.dirname(file), fs.readFileSync(file, "utf8").trim().replace(/^gitdir: /, "")));
  let record = "", own = false;
  try {
    record = leadsTo(pointer);
    own = path.dirname(record) === path.join(common, "worktrees") && leadsTo(path.join(record, "gitdir")) === fs.realpathSync(pointer) &&
      fs.readFileSync(path.join(record, "HEAD"), "utf8").trim() === `ref: refs/heads/${branch}`;
  } catch {
    // Something is not there.
  }
  if (!own) throw new Error(`${folder} is not the clone's own folder for ${branch}: its .git leads elsewhere`);
  const env = { ...process.env, GIT_DIR: record, GIT_COMMON_DIR: common, GIT_WORK_TREE: folder };
  return execFileSync("/usr/bin/git", ["-C", folder, ...args], { encoding: "utf8", env, stdio: ["ignore", "pipe", "pipe"] }).trim();
};

// Uncommitted changes in a worktree an earlier run left holding the branch. Sandcastle would resume it as it is, but a
// run cut off mid-edit can leave anything there, a fault injected to test a test included, so a human decides first.
export const leftoverChanges = (clone: string, branch: string): { path: string; files: string[] } | undefined => {
  const holder = worktreeHolding(clone, branch);
  // To look for changes inside a submodule, git would run in it with the settings the container left there.
  const files = holder ? gitInStory(clone, holder, branch, "diff", "--name-only", "--ignore-submodules=dirty", "HEAD").split("\n").filter(Boolean) : [];
  return holder && files.length > 0 ? { path: holder, files } : undefined;
};

// The folder Sandcastle keeps `branch` in, and git's record of it, both by the names those two give them. A container can
// write to either, so neither is asked where the other is, and `git worktree remove` refuses one that is damaged.
export const dropFolder = (clone: string, branch: string) => {
  for (const parent of [".sandcastle/worktrees", ".git/worktrees"]) fs.rmSync(path.join(clone, parent, branch.replaceAll("/", "-")), { recursive: true, force: true });
};

export type Landed = { merge: string; regated: boolean };

// What the operator runs, in the checkout, to land a story the factory does not merge. The sandbox holds no key, so its
// commits are re-signed for GitHub's main; `land` runs the checks, moves main and starts Jenkins' build of it. It only
// fast-forwards, so a line the tracker wants on main goes into an empty commit, under the subject landedAs reads.
export const landingCommands = (key: string, message?: string): string[] => {
  const branch = `agent/${key}`;
  const worktree = `.claude/worktrees/${branch}`;
  return [
    `git worktree add ${worktree} ${branch}`,
    `git -C ${worktree} rebase --force-rebase --gpg-sign main`,
    ...(message ? [`git -C ${worktree} commit --allow-empty --gpg-sign -m "Merge branch '${branch}'" -m "${message}"`] : []),
    `./jclaw.sh land ${branch}`,
  ];
};

// The merge commit an earlier landing of `key` left on the checkout's main, or the branch `base` names, if one did.
export const landedAs = (checkout: string, key: string, base = "main"): string | undefined =>
  gitOrUndefined(checkout, "log", "-1", "--format=%H", `--grep=^Merge branch 'agent/${key}'$`, `refs/heads/${base}`) || undefined;

// Whether `key`'s work is on the checkout's main, which Done no longer says, since Done waits for the release that ships
// it (JF-504, JF-505). While the story's branch exists it alone decides, so a commit an earlier attempt left on main
// does not land a branch still in review; once it is gone, a subject on main naming the key does, as an agent's do.
// `names` is every key a subject may give the story.
export const landedOn = (checkout: string, key: string, base = "main", names = [key]): boolean => {
  if (landedAs(checkout, key, base)) return true;
  const branch = `refs/heads/agent/${key}`;
  if (gitOrUndefined(checkout, "rev-parse", "--verify", "--quiet", branch) !== undefined) {
    return gitOrUndefined(checkout, "merge-base", "--is-ancestor", branch, `refs/heads/${base}`) !== undefined;
  }
  const naming = new RegExp(`(?<![A-Za-z0-9-])(${names.map((n) => n.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")).join("|")})(?![0-9])`);
  const subjects = gitOrUndefined(checkout, "log", "--format=%s", "--fixed-strings", ...names.map((n) => `--grep=${n}`), `refs/heads/${base}`) ?? "";
  return subjects.split("\n").some((s) => naming.test(s));
};

// Rebases the story's branch onto the checkout's base branch with every commit re-signed, runs `regate` on the result
// when the base has moved since the branch was built, and merges it with a signed merge commit, all in a throwaway
// worktree of the clone. The checkout only ever fast-forwards: its base branch moves to the merge commit, and git refuses
// rather than overwrite a local change. Nothing is pushed.
export const landBranch = async (opts: {
  checkout: string;
  clone: string;
  key: string;
  // main when left out.
  base?: string;
  head: string | undefined;
  messages: string[];
  // The gate on the named branch of the clone: undefined when green, else why it is red.
  regate: (branch: string) => Promise<string | undefined>;
}): Promise<Landed> => {
  const { checkout, clone, key, base: onto = "main", head } = opts;
  const branch = `agent/${key}`;
  const land = `factory/land-${key}`;
  const landed = `refs/factory/landed/${key}`;

  const built = gitOrUndefined(clone, "rev-parse", "--verify", "--quiet", `refs/heads/${branch}`);
  if (!built) throw new MergeRefused(`${branch} is not in the factory's clone`, true);
  if (head && built !== head) throw new MergeRefused(`${branch} has moved since the factory offered it for review; merge it by hand`, true);
  const offered = gitOrUndefined(checkout, "rev-parse", "--verify", "--quiet", `refs/heads/${branch}`);
  if (offered && offered !== built) throw new MergeRefused(`${branch} in your checkout differs from what the factory built; merge it by hand`, true);

  git(clone, "fetch", "--quiet", "origin", onto);
  const base = git(clone, "rev-parse", `origin/${onto}`);
  const regated = git(clone, "merge-base", base, built) !== base;

  // GitHub verifies a signature only when the committer is the key's own account, never the clone's factory identity.
  const operator = ["user.name", "user.email"].flatMap((k) => ["-c", `${k}=${git(checkout, "config", k)}`]);
  // The folder the gate ran in stays when it holds a new file, and one that was cut off leaves both. Either holds `land`,
  // and git moves no branch that a folder holds.
  const own = `jclaw-land-${key}-`;
  const clear = () => {
    dropFolder(clone, land);
    const records = path.join(clone, ".git/worktrees");
    for (const name of fs.existsSync(records) ? fs.readdirSync(records) : []) if (name.startsWith(own)) fs.rmSync(path.join(records, name), { recursive: true, force: true });
  };
  clear();
  const worktree = fs.mkdtempSync(path.join(os.tmpdir(), own));
  try {
    git(clone, "worktree", "add", "--quiet", "-B", land, worktree, built);
    try {
      git(worktree, ...operator, "rebase", "--quiet", "--force-rebase", "--gpg-sign", base);
    } catch (error) {
      const conflicted = gitOrUndefined(worktree, "diff", "--name-only", "--diff-filter=U")?.split("\n").filter(Boolean) ?? [];
      gitOrUndefined(worktree, "rebase", "--abort");
      throw new MergeRefused(
        conflicted.length > 0 ? `${branch} conflicts with ${onto} in ${conflicted.join(", ")}` : `rebasing ${branch} onto ${onto} failed: ${stderrOf(error)}`,
        true,
      );
    }
    if (regated) {
      // The sandbox takes the branch into a worktree of its own, so this one lets go of it first.
      git(worktree, "checkout", "--quiet", "--detach");
      const red = await opts.regate(land);
      if (red) throw new MergeRefused(`${onto} had moved since the branch was built, and the suite is red on the rebased branch: ${red}`, true);
    }
    git(worktree, "checkout", "--quiet", "--detach", base);
    git(worktree, ...operator, "merge", "--quiet", "--no-ff", "--gpg-sign", "-m", `Merge branch '${branch}'`, ...opts.messages.flatMap((m) => ["-m", m]), land);
    const merge = git(worktree, "rev-parse", "HEAD");

    const operation = busy(checkout);
    if (operation) throw new MergeRefused(`your checkout has a ${operation} in progress`, false);
    git(clone, "update-ref", landed, merge);
    git(checkout, "fetch", "--quiet", clone, landed);
    const holder = git(checkout, "worktree", "list", "--porcelain")
      .split("\n\n")
      .find((block) => block.split("\n").includes(`branch refs/heads/${onto}`));
    const holderPath = holder?.split("\n")[0].replace(/^worktree /, "");
    if (holderPath && fs.realpathSync(holderPath) !== fs.realpathSync(checkout)) {
      throw new MergeRefused(`${onto} is checked out in another worktree (${holderPath})`, false);
    }
    if (git(checkout, "rev-parse", `refs/heads/${onto}`) !== base) throw new MergeRefused(`your checkout's ${onto} moved while the branch was landing`, false);
    try {
      if (holderPath) git(checkout, "merge", "--ff-only", "--quiet", merge);
      else git(checkout, "update-ref", `refs/heads/${onto}`, merge, base);
    } catch (error) {
      // The base moved since the fetch, or a local change sits on a file the merge touches: try again next poll.
      throw new MergeRefused(`your checkout's ${onto} could not fast-forward: ${stderrOf(error)}`, false);
    }
    for (const repo of [checkout, clone]) gitOrUndefined(repo, "branch", "-D", branch);
    return { merge, regated };
  } finally {
    fs.rmSync(worktree, { recursive: true, force: true });
    clear();
    gitOrUndefined(clone, "branch", "-D", land);
    gitOrUndefined(clone, "update-ref", "-d", landed);
  }
};
