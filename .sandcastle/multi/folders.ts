// One repository's folders in the factory's home, and the clone its stories are built in. README.md, "Folders and
// network".
import { execFileSync } from "node:child_process";
import * as fs from "node:fs";
import * as path from "node:path";
import { FACTORY_HOME } from "../paths.ts";
import type { Folders, ListedRepository, NotReady, Repository } from "./contract.ts";

// Every git the factory and Sandcastle run on this machine inherits this: no hooks and no fsmonitor, whatever a clone's
// config says. A story's container writes into the clone's .git, and git here would run what it left there.
const HOST_GIT = [["core.hooksPath", "/dev/null"], ["core.fsmonitor", "false"]];
const already = Number(process.env.GIT_CONFIG_COUNT ?? 0);
HOST_GIT.forEach(([key, value], i) => {
  process.env[`GIT_CONFIG_KEY_${already + i}`] = key;
  process.env[`GIT_CONFIG_VALUE_${already + i}`] = value;
});
process.env.GIT_CONFIG_COUNT = String(already + HOST_GIT.length);

// In a folder of their own, since a repository can be named jclaw or logs, which are folders of the factory JF-1762
// replaces.
export const foldersOf = (name: string): Folders => {
  const own = path.join(FACTORY_HOME, "repositories", name);
  return { clone: path.join(own, "clone"), logs: path.join(own, "logs"), state: path.join(own, "state"), caches: path.join(own, "caches"), board: path.join(own, "board.json") };
};

// What a failed command wrote to stderr, or the error's own message, in one line.
export const reasonOf = (error: unknown): string => {
  const { stderr, message } = error as { stderr?: string; message?: string };
  return (stderr || message || String(error)).trim().split("\n").slice(0, 4).join(" ");
};

const git = (...args: string[]) => execFileSync("/usr/bin/git", args, { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();

// A full disk refuses this now, rather than a story's report once its agent has done the work.
const mustTakeFiles = (folder: string) => {
  const probe = path.join(folder, ".write-check");
  try {
    fs.mkdirSync(folder, { recursive: true });
    fs.writeFileSync(probe, Buffer.alloc(64 * 1024));
  } catch (error) {
    throw new Error(`cannot write in ${folder}: ${reasonOf(error)}`);
  } finally {
    fs.rmSync(probe, { force: true });
  }
};

const makeClone = ({ checkout, settings }: ListedRepository, clone: string) => {
  // Cut off halfway, it would pass for the clone, so it gets its name once it is whole.
  const partial = `${clone}.partial`;
  fs.rmSync(partial, { recursive: true, force: true });
  // Without --no-hardlinks the clone's objects are the checkout's own files, and a container can write to them. The
  // identity is the one Sandcastle gives a container's git, which would otherwise commit as the operator.
  git("clone", "--quiet", "--no-hardlinks", "--branch", settings.baseBranch, "--config", "user.name=software-factory-agent", "--config", "user.email=software-factory-agent@localhost", checkout, partial);
  fs.renameSync(partial, clone);
};

// `listed` with its folders made and its clone's base branch where the checkout's is. For every poll: it makes what is
// missing, and a repository it cannot make ready is refused by itself, so the others' stories go on.
export const openRepository = (listed: ListedRepository): Repository | NotReady => {
  const folders = foldersOf(listed.name);
  try {
    mustTakeFiles(folders.logs);
    mustTakeFiles(folders.state);
    // Never written to from here: containers can, and could leave a link where the factory would write.
    fs.mkdirSync(folders.caches, { recursive: true });
    if (!fs.existsSync(folders.clone)) makeClone(listed, folders.clone);
    // A worktree's .git names its clone by the real path, and Sandcastle mounts the clone by the one it is given.
    const clone = fs.realpathSync(folders.clone);
    // Named outright, or git would take a repository further up for a clone whose .git is broken.
    const inClone = (...args: string[]) => git("--git-dir", path.join(clone, ".git"), "--work-tree", clone, ...args);
    let origin = "";
    try {
      origin = inClone("config", "--local", "--get", "remote.origin.url");
    } catch {
      // Not a repository, or one nobody cloned.
    }
    if (origin === "" || path.resolve(origin) !== path.resolve(listed.checkout)) {
      throw new Error(`${clone} is not a clone of ${listed.checkout}${origin && `, but of ${origin}`}: move ${path.dirname(folders.clone)} away, and the factory makes a new one`);
    }
    // Nothing commits to the clone's base branch, so it follows the checkout's through an amend or a rebase.
    const base = listed.settings.baseBranch;
    inClone("fetch", "--quiet", "origin", base);
    inClone("checkout", "--quiet", "--no-track", "-B", base, `origin/${base}`);
    return { ...listed, folders: { ...folders, clone } };
  } catch (error) {
    return { notReady: reasonOf(error) };
  }
};
