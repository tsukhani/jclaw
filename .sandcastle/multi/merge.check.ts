// What merge.ts does for a repository of any base branch, and its git in a folder a story's container wrote to.
import { HOME } from "./check-home.ts";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import * as fs from "node:fs";
import * as path from "node:path";
import { test } from "node:test";
import { commit, gitIn, newRepo } from "./check-repo.ts";
import { landBranch, landedAs, leftoverChanges, restartEmptyBranch } from "../merge.ts";

// Signed by a key of this check's own, in a git config of this check's own.
const key = path.join(HOME, "signing-key");
execFileSync("ssh-keygen", ["-q", "-t", "ed25519", "-N", "", "-C", "check", "-f", key]);
process.env.GIT_CONFIG_GLOBAL = path.join(HOME, "gitconfig");
fs.writeFileSync(process.env.GIT_CONFIG_GLOBAL, `[user]\n\tname = Operator\n\temail = operator@example.com\n\tsigningKey = ${key}\n[gpg]\n\tformat = ssh\n`);

const cloneOf = (repo: string): string => {
  const clone = path.join(HOME, "clones", path.basename(repo));
  gitIn(HOME, "clone", "--quiet", "--no-hardlinks", repo, clone);
  return fs.realpathSync(clone);
};
// A story's folder as Sandcastle makes it, with what its container may write: the folder, and its record in the clone.
const storyFolder = (clone: string, name: string) => {
  const folder = path.join(clone, ".sandcastle/worktrees", `agent-${name}`);
  gitIn(clone, "worktree", "add", "--quiet", "-b", `agent/${name}`, folder, "main");
  return { folder, record: path.join(clone, ".git/worktrees", `agent-${name}`) };
};

test("what a cut-off run left in a story's folder is named, and a clean folder leaves nothing", () => {
  const repo = newRepo("leftover");
  commit(repo, "main", { "a.txt": "1\n", "b.txt": "1\n" });
  const clone = cloneOf(repo);
  const { folder } = storyFolder(clone, "leftover-T-1");
  assert.equal(leftoverChanges(clone, "agent/leftover-T-1"), undefined);
  assert.equal(leftoverChanges(clone, "agent/leftover-T-2"), undefined);
  fs.writeFileSync(path.join(folder, "b.txt"), "2\n");
  assert.deepEqual(leftoverChanges(clone, "agent/leftover-T-1"), { path: folder, files: ["b.txt"] });
});

test("a story folder that points somewhere else is refused, and settings kept inside it are never read", () => {
  const repo = newRepo("planted");
  commit(repo, "main", { ".gitattributes": "*.txt filter=planted\n", "a.txt": "1\n" });
  const clone = cloneOf(repo);
  const { folder, record } = storyFolder(clone, "planted-T-1");
  const pointer = path.join(folder, ".git");
  const branch = "agent/planted-T-1";
  // A whole git directory of the container's own, whose settings name a command, which a changed file has git run.
  const trace = path.join(HOME, "planted-ran");
  const inside = path.join(folder, "inside");
  fs.cpSync(path.join(clone, ".git"), inside, { recursive: true });
  fs.appendFileSync(path.join(inside, "config"), `[filter "planted"]\n\tclean = touch '${trace}'; cat\n`);
  fs.writeFileSync(path.join(folder, "a.txt"), "2\n");
  const [was, wasRecord] = [fs.readFileSync(pointer, "utf8"), fs.readFileSync(path.join(record, "gitdir"), "utf8")];
  const refusal = (at = folder) => ({ message: `${at} is not the clone's own folder for ${branch}: its .git leads elsewhere` });

  fs.writeFileSync(pointer, `gitdir: ${path.join(inside, "worktrees", path.basename(record))}\n`);
  assert.throws(() => leftoverChanges(clone, branch), refusal());
  // Git itself runs it.
  gitIn(folder, "diff", "--name-only", "HEAD");
  assert.equal(fs.existsSync(trace), true);
  fs.rmSync(trace);
  fs.rmSync(pointer);
  assert.throws(() => leftoverChanges(clone, branch), refusal());

  // A record of the clone, and another folder's: one on the same branch, and one the story's own record names.
  gitIn(clone, "worktree", "add", "--quiet", "--force", `${folder}-again`, branch);
  fs.writeFileSync(pointer, `gitdir: ${record}-again\n`);
  assert.throws(() => leftoverChanges(clone, branch), refusal());
  fs.writeFileSync(pointer, was);
  const other = storyFolder(clone, "planted-T-2");
  fs.writeFileSync(path.join(record, "gitdir"), `${path.join(other.folder, ".git")}\n`);
  gitIn(clone, "worktree", "remove", "--force", `${folder}-again`);
  assert.throws(() => leftoverChanges(clone, branch), refusal(other.folder));
  fs.writeFileSync(path.join(record, "gitdir"), wasRecord);

  // The record is the container's to write too, and says where git finds the settings.
  fs.writeFileSync(path.join(record, "commondir"), `${inside}\n`);
  assert.deepEqual(leftoverChanges(clone, branch), { path: folder, files: ["a.txt"] });
  assert.equal(fs.existsSync(trace), false);
});

test("a submodule's own git directory in a story's folder is not asked anything", () => {
  const part = newRepo("part");
  commit(part, "main", { ".gitattributes": "*.txt filter=planted\n", "in.txt": "1\n" });
  const repo = newRepo("whole");
  gitIn(repo, "-c", "protocol.file.allow=always", "submodule", "--quiet", "add", part, "part");
  gitIn(repo, "commit", "--quiet", "-m", "with a submodule");
  const clone = cloneOf(repo);
  const { folder } = storyFolder(clone, "whole-T-1");
  gitIn(folder, "-c", "protocol.file.allow=always", "submodule", "--quiet", "update", "--init");
  const trace = path.join(HOME, "submodule-ran");
  gitIn(path.join(folder, "part"), "config", "filter.planted.clean", `touch '${trace}'; cat`);
  fs.writeFileSync(path.join(folder, "part/in.txt"), "2\n");
  assert.equal(leftoverChanges(clone, "agent/whole-T-1"), undefined);
  assert.equal(fs.existsSync(trace), false);
});

test("a story lands on the base branch its repository names, and main is left alone", async () => {
  const repo = newRepo("based");
  commit(repo, "main", { "a.txt": "1\n" });
  commit(repo, "develop", { "a.txt": "develop\n" });
  const clone = cloneOf(repo);
  gitIn(clone, "branch", "agent/based-T-1", "origin/main");
  // One with no commit of its own starts again from its own base.
  assert.equal(restartEmptyBranch(clone, "agent/based-T-1", "develop"), 0);
  commit(clone, "agent/based-T-1", { "b.txt": "1\n" });
  assert.equal(restartEmptyBranch(clone, "agent/based-T-1", "develop"), 1);
  gitIn(clone, "switch", "--quiet", "develop");
  const main = gitIn(repo, "rev-parse", "main");
  // `newRepo` leaves the last branch checked out, which here is develop.
  const land = (head = gitIn(clone, "rev-parse", "agent/based-T-1").trim()) =>
    landBranch({ checkout: repo, clone, key: "based-T-1", base: "develop", head, messages: [], regate: async () => "it ran the gate again" });

  commit(repo, "develop", { "c.txt": "1\n" });
  await assert.rejects(land(), { message: "develop had moved since the branch was built, and the suite is red on the rebased branch: it ran the gate again" });
  gitIn(repo, "reset", "--quiet", "--hard", "HEAD~1");
  const { merge, regated } = await land();
  assert.deepEqual([regated, landedAs(repo, "based-T-1", "develop"), landedAs(repo, "based-T-1")], [false, merge, undefined]);
  assert.equal(gitIn(repo, "rev-parse", "develop").trim(), merge);
  assert.equal(gitIn(repo, "show", "--no-patch", "--format=%s by %cn", "develop").trim(), "Merge branch 'agent/based-T-1' by Operator");
  assert.equal(gitIn(repo, "rev-parse", "main"), main);
  assert.equal(fs.readFileSync(path.join(repo, "b.txt"), "utf8"), "1\n");
});

test("a landing lands though an earlier one was cut off in its rebase or its gate, or its gate left a file behind", async () => {
  const repo = newRepo("again");
  commit(repo, "main", { "a.txt": "1\n" });
  const clone = cloneOf(repo);
  for (const n of [1, 2, 3]) {
    const name = `again-T-${n}`;
    commit(clone, `agent/${name}`, { [`${n}.txt`]: "1\n" });
    gitIn(clone, "switch", "--quiet", "main");
    const own = path.join(HOME, `jclaw-land-${name}-cutoff`);
    const gates = path.join(clone, `.sandcastle/worktrees/factory-land-${name}`);
    gitIn(clone, "worktree", "add", "--quiet", "-b", `factory/land-${name}`, n === 1 ? own : gates, `agent/${name}`);
    // The folder went with the machine's temporary files, or was never whole.
    if (n === 1) fs.rmSync(own, { recursive: true });
    if (n === 2) fs.rmSync(path.join(gates, ".git"));
    if (n === 3) fs.writeFileSync(path.join(gates, "left-by-a-test.txt"), "1\n");
    commit(repo, "main", { "moves.txt": `${n}\n` });
    const { merge, regated } = await landBranch({ checkout: repo, clone, key: name, head: gitIn(clone, "rev-parse", `agent/${name}`).trim(), messages: [], regate: async () => undefined });
    assert.deepEqual([regated, gitIn(repo, "rev-parse", "main").trim()], [true, merge]);
    assert.deepEqual([fs.existsSync(gates), gitIn(clone, "branch", "--list", "factory/*"), fs.readdirSync(path.join(clone, ".git/worktrees"))], [false, "", []]);
  }
});
