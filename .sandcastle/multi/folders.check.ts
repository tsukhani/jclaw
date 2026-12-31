import { HOME } from "./check-home.ts";
import { commit, gitIn, newRepo } from "./check-repo.ts";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import * as fs from "node:fs";
import * as path from "node:path";
import { test } from "node:test";
import type { ListedRepository, Repository } from "./contract.ts";
import { foldersOf, openRepository } from "./folders.ts";

const listed = (name: string, checkout: string, baseBranch = "main"): ListedRepository => ({
  name,
  checkout,
  settings: {
    baseBranch, container: ".devcontainer/devcontainer.json", setup: "true", check: "true", tests: [{ name: "tests", run: "true", reports: "junit.xml" }],
    sensitivePaths: [], hosts: [], limits: { memoryGb: 1, cpus: 1, commandMinutes: 1 }, tickets: { source: "jira", project: "LF" },
  },
});
// A checkout with one file that says whose it is, and its entry in the list.
const repository = (name: string): ListedRepository => {
  const checkout = newRepo(name);
  commit(checkout, "main", { "code.txt": name });
  return listed(name, checkout);
};
const open = (entry: ListedRepository): Repository => {
  const opened = openRepository(entry);
  assert.ok(!("notReady" in opened), JSON.stringify(opened));
  return opened;
};
const read = (repo: string, file: string) => fs.readFileSync(path.join(repo, file), "utf8");
const filesUnder = (folder: string) => fs.readdirSync(folder, { recursive: true, withFileTypes: true }).filter((f) => f.isFile()).map((f) => path.join(f.parentPath, f.name)).sort();

test("a repository's folders are its own, and hold its clone at the checkout's base branch", () => {
  const entry = repository("own");
  const { folders, ...rest } = open(entry);
  const own = path.join(HOME, "repositories/own");
  assert.deepEqual(rest, entry);
  assert.deepEqual(folders, { clone: fs.realpathSync(path.join(own, "clone")), logs: `${own}/logs`, state: `${own}/state`, caches: `${own}/caches`, board: `${own}/board.json` });
  assert.equal(read(folders.clone, "code.txt"), "own");
  assert.deepEqual([folders.logs, folders.state, folders.caches].map((folder) => fs.readdirSync(folder)), [[], [], []]);
});

test("a repository named like a folder of today's factory leaves that folder as it was", () => {
  const files = ["jclaw/code.txt", "logs/factory.log", "state/overloads.json", "gradle-seed/gradle.properties", "board.json"];
  for (const file of files) {
    fs.mkdirSync(path.dirname(path.join(HOME, file)), { recursive: true });
    fs.writeFileSync(path.join(HOME, file), "today's");
  }
  for (const name of ["jclaw", "logs", "state"]) open(repository(name));
  const top = (folder: string) => filesUnder(path.join(HOME, folder)).map((file) => path.relative(HOME, file));
  assert.deepEqual([...["jclaw", "logs", "state", "gradle-seed"].flatMap(top), "board.json"], files);
  for (const file of files) assert.equal(read(HOME, file), "today's");
});

test("the clone shares no file with the checkout, and commits as the factory's agent", () => {
  const { folders } = open(repository("apart"));
  const objects = filesUnder(path.join(folders.clone, ".git/objects"));
  assert.ok(objects.length > 0);
  assert.deepEqual(objects.filter((file) => fs.statSync(file).nlink > 1), []);
  assert.deepEqual(["user.name", "user.email"].map((key) => gitIn(folders.clone, "config", "--local", key).trim()), ["software-factory-agent", "software-factory-agent@localhost"]);
});

test("the clone of a checkout that borrows its commits from another repository has them itself, since a container sees only the clone", () => {
  const owner = repository("lender").checkout;
  const checkout = path.join(HOME, "borrower");
  execFileSync("git", ["clone", "--quiet", "--shared", owner, checkout]);
  const { clone } = open(listed("borrower", checkout)).folders;
  fs.renameSync(owner, `${owner}-moved`);
  assert.equal(gitIn(clone, "log", "-1", "--format=%s", "--", "code.txt"), gitIn(`${owner}-moved`, "log", "-1", "--format=%s", "--", "code.txt"));
});

test("the clone's base branch follows the checkout's, through an amend and to another branch", () => {
  const entry = repository("moves");
  const { clone } = open(entry).folders;
  commit(entry.checkout, "main", { "code.txt": "draft" });
  assert.equal(read(open(entry).folders.clone, "code.txt"), "draft");
  fs.writeFileSync(path.join(entry.checkout, "code.txt"), "final");
  gitIn(entry.checkout, "commit", "--quiet", "--amend", "--all", "--no-edit");
  open(entry);
  assert.deepEqual([read(clone, "code.txt"), gitIn(clone, "rev-parse", "main")], ["final", gitIn(entry.checkout, "rev-parse", "main")]);
  commit(entry.checkout, "develop", { "code.txt": "developed" });
  open(listed("moves", entry.checkout, "develop"));
  assert.deepEqual([read(clone, "code.txt"), gitIn(clone, "rev-parse", "develop")], ["developed", gitIn(entry.checkout, "rev-parse", "develop")]);
});

test("a clone that is missing, or was cut off halfway, is made again", () => {
  const entry = repository("missing");
  const { clone } = open(entry).folders;
  commit(entry.checkout, "main", { ".gitattributes": "code.txt filter=cut" });
  fs.rmSync(clone, { recursive: true });
  // git runs a filter as it writes the file out, and this one kills it there.
  const count = Number(process.env.GIT_CONFIG_COUNT);
  Object.assign(process.env, { GIT_CONFIG_COUNT: String(count + 1), [`GIT_CONFIG_KEY_${count}`]: "filter.cut.smudge", [`GIT_CONFIG_VALUE_${count}`]: "kill -9 $PPID" });
  const cut = openRepository(entry);
  process.env.GIT_CONFIG_COUNT = String(count);
  assert.ok("notReady" in cut && cut.notReady.startsWith("Command failed: /usr/bin/git clone "), JSON.stringify(cut));
  assert.equal(read(open(entry).folders.clone, "code.txt"), "missing");
  assert.deepEqual(fs.readdirSync(path.dirname(clone)).sort(), ["caches", "clone", "logs", "state"]);
});

test("a repository that cannot be made ready says why, and the next one opens", () => {
  const [gone, full, fine] = ["gone", "full", "fine"].map(repository);
  open(gone);
  fs.renameSync(gone.checkout, `${gone.checkout}-elsewhere`);
  const refused = openRepository(gone);
  assert.ok("notReady" in refused && refused.notReady.startsWith(`fatal: '${gone.checkout}' does not appear to be a git repository`), JSON.stringify(refused));

  const { logs } = open(full).folders;
  fs.chmodSync(logs, 0o500);
  assert.deepEqual(openRepository(full), { notReady: `cannot write in ${logs}: EACCES: permission denied, open '${logs}/.write-check'` });
  fs.chmodSync(logs, 0o700);
  open(full);

  assert.equal(read(open(fine).folders.clone, "code.txt"), "fine");
});

test("a clone of another checkout, or a broken one, is refused and left as it is", () => {
  const entry = repository("first");
  const { clone } = open(entry).folders;
  const other = repository("second").checkout;
  const own = path.dirname(foldersOf("first").clone);
  assert.deepEqual(openRepository(listed("first", other)), { notReady: `${clone} is not a clone of ${other}, but of ${entry.checkout}: move ${own} away, and the factory makes a new one` });
  assert.equal(read(clone, "code.txt"), "first");

  // Without its HEAD the clone is no repository, and git looks further up: a home folder can be one itself.
  gitIn(path.dirname(HOME), "clone", "--quiet", entry.checkout, path.join(HOME, "around"));
  fs.renameSync(path.join(HOME, "around/.git"), path.join(HOME, ".git"));
  fs.rmSync(path.join(clone, ".git/HEAD"));
  commit(entry.checkout, "main", { "code.txt": "newer" });
  const before = gitIn(HOME, "rev-parse", "main");
  assert.deepEqual(openRepository(entry), { notReady: `${clone} is not a clone of ${entry.checkout}: move ${own} away, and the factory makes a new one` });
  assert.equal(gitIn(HOME, "rev-parse", "main"), before);
  fs.rmSync(path.join(HOME, ".git"), { recursive: true });
});

test("git here runs no hook a container left in the clone", () => {
  const entry = repository("hooked");
  const { clone } = open(entry).folders;
  const ran = path.join(HOME, "hook-ran");
  fs.writeFileSync(path.join(clone, ".git/hooks/post-checkout"), `#!/bin/sh\ntouch '${ran}'\n`, { mode: 0o755 });
  commit(entry.checkout, "main", { "code.txt": "newer" });
  open(entry);
  assert.equal(fs.existsSync(ran), false);
  // The same command without what folders.ts puts in the environment runs it.
  execFileSync("/usr/bin/git", ["-C", clone, "checkout", "--quiet", "-B", "main", "origin/main"], { env: { PATH: process.env.PATH } });
  assert.equal(fs.existsSync(ran), true);
});
