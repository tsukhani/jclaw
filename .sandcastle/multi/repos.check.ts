import { HOME } from "./check-home.ts";
import assert from "node:assert/strict";
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import { test } from "node:test";
import { commit, newRepo } from "./check-repo.ts";
import { REPOSITORIES_FILE, loadRepositories } from "./repos.ts";
import { SETTINGS_PATH } from "./settings.ts";

const example = JSON.parse(fs.readFileSync(path.join(import.meta.dirname, "examples/leaveflow", SETTINGS_PATH), "utf8"));
const repoWith = (name: string, settings: unknown, branch = "main"): string => {
  const repo = newRepo(name);
  commit(repo, branch, { [SETTINGS_PATH]: JSON.stringify(settings) });
  return repo;
};
const jira = (project: string) => ({ ...example, tickets: { source: "jira", project } });
const github = (repository: string) => ({ ...example, tickets: { source: "github", repository } });
const load = (...repositories: unknown[]) => {
  fs.writeFileSync(REPOSITORIES_FILE, JSON.stringify({ repositories }));
  return loadRepositories();
};
const entry = (i: number) => `${REPOSITORIES_FILE}, repositories[${i}]:`;

const one = repoWith("one", jira("ONE"));
const two = repoWith("two", { ...github("example/two"), baseBranch: "develop" }, "develop");

test("the list is in the factory's own folder", () => {
  assert.equal(REPOSITORIES_FILE, path.join(HOME, "repositories.json"));
});

test("each repository is served with its settings, and a command for the operator's machine only where the list has one", () => {
  assert.deepEqual(load({ name: "one", checkout: one }, { name: "two", checkout: two, baseBranch: "develop", beforeMerge: "node bin/green.mjs", afterMerge: "node bin/build.mjs" }), {
    served: [
      { name: "one", checkout: one, settings: jira("ONE") },
      { name: "two", checkout: two, beforeMerge: "node bin/green.mjs", afterMerge: "node bin/build.mjs", settings: { ...github("example/two"), baseBranch: "develop" } },
    ],
    refused: [],
  });
});

test("a repository whose settings are refused is skipped, and those around it still run", () => {
  const { check: _, ...unchecked } = jira("BAD");
  const bad = repoWith("bad", unchecked);
  const { served, refused } = load({ name: "bad", checkout: bad }, { name: "one", checkout: one }, { name: "gone", checkout: "/nowhere/gone" }, { name: "two", checkout: two, baseBranch: "develop" });
  assert.deepEqual(served.map((r) => r.name), ["one", "two"]);
  assert.deepEqual(refused, [
    { name: "bad", refused: `${SETTINGS_PATH} on main: check is missing` },
    { name: "gone", refused: "repositories.json: checkout /nowhere/gone is not a git repository" },
  ]);
});

test("an entry that is wrong is refused by file, key and reason, and the others still run", () => {
  const { served, refused } = load("one", { checkout: one }, { name: "one", checkout: one }, { name: "two", checkout: "two", branch: "develop" }, { name: "three", checkout: one, beforeMerge: "", afterMerge: " " });
  assert.deepEqual(served.map((r) => r.name), ["one"]);
  assert.deepEqual(refused, [
    { name: "repositories[0]", refused: `${entry(0)} Invalid input: expected object, received string` },
    { name: "repositories[1]", refused: `${entry(1)} name is missing` },
    { name: "two", refused: `${entry(3)} checkout must be an absolute path, or one that starts with ~/; branch is not a key the list can hold` },
    { name: "three", refused: `${entry(4)} beforeMerge must be a command; afterMerge must be a command` },
  ]);
});

test("a name is one a folder and a Docker network can have", () => {
  const nameOf = (name: string) => load({ name, checkout: one }).served.map((r) => r.name);
  for (const name of ["a", "a-1", "a".repeat(32)]) assert.deepEqual(nameOf(name), [name]);
  for (const name of ["", "One", "1a", "-a", "a/b", "a.b", "..", "a".repeat(33)]) assert.deepEqual(nameOf(name), [], name);
});

test("two repositories cannot share a name or a ticket source", () => {
  const copy = repoWith("copy", jira("ONE"));
  assert.deepEqual(load({ name: "one", checkout: one }, { name: "one", checkout: two }, { name: "copy", checkout: copy }).refused, [
    { name: "one", refused: `${entry(1)} name one is already another repository's` },
    { name: "copy", refused: `${SETTINGS_PATH} on main: tickets names the ticket source of one` },
  ]);
});

test("two repositories cannot share one of the sources that either lists", () => {
  const either = (project: string, repository: string) => ({ ...example, tickets: [{ source: "jira", project }, { source: "github", repository }] });
  const [both, other] = [repoWith("both", either("BOTH", "example/both")), repoWith("other", either("OTHER", "Example/Both"))];
  const { served, refused } = load({ name: "both", checkout: both }, { name: "other", checkout: other });
  assert.deepEqual([served.map((r) => r.settings), refused], [[either("BOTH", "example/both")], [{ name: "other", refused: `${SETTINGS_PATH} on main: tickets names the ticket source of both` }]]);
});

test("an entry can hold the commands that merge a story by hand in its own way, and each story's branch is in them", () => {
  const landing = ["git worktree add ../{branch} {branch}", "git -C ../{branch} commit --allow-empty -m \"{message}\"", "./land {branch}"];
  assert.deepEqual(load({ name: "one", checkout: one, landing }).served.map((r) => r.landing), [landing]);
  assert.deepEqual(load({ name: "one", checkout: one, landing: [] }, { name: "one", checkout: one, landing: ["./land", " "] }).refused.map((r) => r.refused), [
    `${entry(0)} landing must hold {branch}, where the story's branch goes`,
    `${entry(1)} landing[1] must be a command; landing must hold {branch}, where the story's branch goes`,
  ]);
});

test("a checkout may start with ~/", () => {
  assert.deepEqual(load({ name: "home", checkout: "~/no-such-checkout" }).refused, [
    { name: "home", refused: `repositories.json: checkout ${os.homedir()}/no-such-checkout is not a git repository` },
  ]);
});

test("a list that cannot be read stops the load, rather than serving nothing in silence", () => {
  fs.writeFileSync(REPOSITORIES_FILE, "{");
  assert.throws(() => loadRepositories(), { message: /repositories\.json is not valid JSON: / });
  fs.writeFileSync(REPOSITORIES_FILE, JSON.stringify([{ name: "one", checkout: one }]));
  assert.throws(() => loadRepositories(), { message: `${REPOSITORIES_FILE}: Invalid input: expected object, received array` });
  fs.rmSync(REPOSITORIES_FILE);
  assert.throws(() => loadRepositories(), { message: `${REPOSITORIES_FILE} is missing: it lists the repositories the factory serves, and install-agent.sh writes one` });
});
