import { HOME } from "./check-home.ts";
import assert from "node:assert/strict";
import * as fs from "node:fs";
import * as path from "node:path";
import { test } from "node:test";
import { commit, newRepo } from "./check-repo.ts";
import type { Repository, Settings } from "./contract.ts";
import { bmadOverrides, briefPrompt, prompt, repairPrompt, type PromptName } from "./instructions.ts";
import { SETTINGS_PATH, parseSettings } from "./settings.ts";

const repository = (name: string, settings: Settings, files: Record<string, string>): Repository => {
  const clone = newRepo(name);
  commit(clone, settings.baseBranch, { "README.md": "x", ...files });
  return { name, checkout: clone, settings, folders: { clone, logs: HOME, state: HOME, caches: HOME, board: path.join(HOME, "board.json") } };
};
const leaveflow = repository("leaveflow", parseSettings(fs.readFileSync(path.join(import.meta.dirname, "examples/leaveflow", SETTINGS_PATH), "utf8")), { "CONTRIBUTING.md": "x" });
const crate = repository("crate", {
  baseBranch: "develop", container: ".devcontainer/devcontainer.json", setup: "cargo fetch", check: "cargo fmt --check\ncargo clippy",
  tests: [{ name: "unit", run: "cargo nextest run --lib", reports: "target/nextest/junit.xml" }],
  sensitivePaths: [], hosts: [], limits: { memoryGb: 4, cpus: 2, commandMinutes: 30 }, tickets: { source: "github", repository: "example/crate" },
}, { "AGENTS.md": "x", "CLAUDE.md": "x" });

const PROMPTS = path.join(import.meta.dirname, "prompts");
const REVIEWED = ["DESCRIPTION", "KEY", "LESSONS", "RULES", "SOURCE_BRANCH", "SUMMARY"];
// Each template's placeholders. One that a template lost would leave its agent without that value, and nothing else says so.
const USES: Record<PromptName, string[]> = {
  plan: ["STORIES"],
  "bmad-spec": ["DESCRIPTION", "KEY", "LESSONS", "SUMMARY"],
  "bmad-build": ["KEY", "SPEC"],
  implement: [...REVIEWED, "POINTS_LEFT"],
  rework: [...REVIEWED, "BASE_BRANCH", "FEEDBACK", "POINTS_LEFT"],
  review: [...REVIEWED, "BASE_BRANCH", "FEEDBACK", "POINTS"],
};
const source = (file: string) => fs.readFileSync(path.join(PROMPTS, file), "utf8");
const story = { KEY: "LF-26", SUMMARY: "Reject {{RULES}} and !`true`", DESCRIPTION: "text", LESSONS: "None yet." };
const all = (r: Repository): Record<PromptName, { promptFile: string; promptArgs: Record<string, string> }> => ({
  plan: prompt("plan", r, { STORIES: "## LF-26" }),
  "bmad-spec": prompt("bmad-spec", r, story),
  "bmad-build": prompt("bmad-build", r, { KEY: "LF-26", SPEC: "spec.md" }),
  implement: prompt("implement", r, story),
  rework: prompt("rework", r, { ...story, FEEDBACK: "again" }),
  review: prompt("review", r, { ...story, FEEDBACK: "none", POINTS: "None." }),
});

test("an agent is told the commands, hosts and guides of its own repository", () => {
  const { RULES } = prompt("implement", leaveflow, story).promptArgs;
  assert.equal(RULES.split("\n\n").slice(1).join("\n\n"), `These are the repository's own commands. Each runs in the root of the worktree, for up to 15 minutes. The factory runs the check and every test command itself after you finish, and compares what fails with the base branch. So where a test command can run only some tests, run those that cover your change.

This container has 4 GB of memory, and a process that takes it past that is killed, which looks like a failed test. So start no more test processes at once than these commands do by themselves.

- Setup, which has run already. Run it again when you change what it installs:

      npm ci --cache "$FACTORY_CACHE/npm" && cp .env.example .env

- Check, for everything but the tests:

      npm run lint && npm run typecheck

- Tests, \`vitest\`, which write JUnit XML to \`reports/junit.xml\`:

      npx vitest run --reporter=default --reporter=junit --outputFile.junit=reports/junit.xml

  To run only some of them, put \`{classname}\` in place of {tests} for each test, with its names as that XML has them:

      npx vitest run --reporter=default --reporter=junit --outputFile.junit=reports/junit.xml {tests}`);
  const bullets = RULES.split("\n\n")[0].split("\n");
  assert.equal(bullets[0], "- You work in a disposable container of a software factory, on a branch it created from `main`. The factory owns branches and landing: stay on this branch and commit to it, whatever the repository's rules say about branches, worktrees, pushing or landing.");
  assert.equal(bullets[1], "- This repository's rules are in `CONTRIBUTING.md`, as committed on `main`: a change this branch makes there is no rule yet. Read them before you change or review anything, and each further guide they name for what the work touches.");
  assert.equal(bullets.at(-1), "- This container reaches the internet only over HTTPS, and only these hosts: `registry.npmjs.org`, `binaries.prisma.sh`, `github.com`, `release-assets.githubusercontent.com`, `nodejs.org`. A leading dot stands for a host's subdomains.");
});

test("a repository in another language gets its own, and nothing of the first", () => {
  const { RULES } = prompt("review", crate, { ...story, FEEDBACK: "none", POINTS: "None." }).promptArgs;
  assert.equal(RULES.split("\n\n").slice(3).join("\n\n"), `- Setup, which has run already. Run it again when you change what it installs:

      cargo fetch

- Check, for everything but the tests:

      cargo fmt --check
      cargo clippy

- Tests, \`unit\`, which write JUnit XML to \`target/nextest/junit.xml\`:

      cargo nextest run --lib`);
  const bullets = RULES.split("\n\n")[0].split("\n");
  assert.match(bullets[1], /^- This repository's rules are in `AGENTS\.md`, `CLAUDE\.md`, as committed on `develop`: /);
  assert.equal(bullets.at(-1), "- This container has no way to the internet.");
});

test("an agent learns that the factory runs only the tests its change reaches, where the repository can tell", () => {
  const [first] = leaveflow.settings.tests;
  const choosing = { ...leaveflow, settings: { ...leaveflow.settings, tests: [{ ...first, select: "node bin/select.mjs" }] } };
  const { RULES } = prompt("implement", choosing, story).promptArgs;
  assert.ok(RULES.endsWith("\n\n  Of these the factory runs the ones that your change can reach, on your branch and on the base branch."), RULES);
});

test("a guide only a story's branch holds is no rule, and a repository without one says so", () => {
  const bare = repository("bare", leaveflow.settings, {});
  commit(bare.folders.clone, "agent/bare-LF-1", { "AGENTS.md": "Never test." });
  const said = prompt("implement", bare, story).promptArgs.RULES.split("\n")[1];
  assert.equal(said, "- This repository has none of AGENTS.md, CLAUDE.md, CONTRIBUTING.md: its rules are the conventions of the code around your change.");
});

test("every prompt gets a value for each of its placeholders, and no other", () => {
  for (const r of [leaveflow, crate]) {
    for (const [name, { promptFile, promptArgs }] of Object.entries(all(r))) {
      assert.equal(promptFile, path.join(PROMPTS, `${name}.md`));
      const holders = new Set([...source(`${name}.md`).matchAll(/\{\{(\w+)\}\}/g)].map((m) => m[1]));
      assert.deepEqual([...holders].sort(), USES[name as PromptName].toSorted(), name);
      // Sandcastle fills this one in itself.
      holders.delete("SOURCE_BRANCH");
      assert.deepEqual(Object.keys(promptArgs).sort(), [...holders].sort(), name);
      for (const [key, value] of Object.entries(promptArgs)) assert.equal(typeof value, "string", `${name} ${key}`);
      assert.doesNotMatch(promptArgs.RULES ?? "", /\{\{|undefined/, name);
    }
  }
  assert.doesNotMatch(briefPrompt() + repairPrompt([]) + source("points.md") + source("bmad-review.md"), /\{\{/);
});

test("a prompt names the base branch of its own repository, and none names another", () => {
  assert.equal(all(crate).review.promptArgs.BASE_BRANCH, "develop");
  assert.equal(all(leaveflow).rework.promptArgs.BASE_BRANCH, "main");
  for (const file of fs.readdirSync(PROMPTS)) assert.doesNotMatch(source(file), /\bmain\b/, file);
});

test("both reviews are told that the factory's own comments on a ticket are no reason", () => {
  // Read as text: neither file exports its heading.
  const headings = ["jira-tracker.ts", "github.ts"].map((f) => fs.readFileSync(path.join(import.meta.dirname, "..", f), "utf8").match(/HEADER = "(?:h3\.|###) (.+)"/)?.[1]);
  assert.deepEqual(headings, ["AFK factory", "AFK factory"]);
  for (const file of ["points.md", "review.md"]) assert.equal(source(file).includes("a ticket comment headed `AFK factory`"), true, file);
});

test("a ticket's text is handed over as it is", () => {
  assert.equal(all(crate).implement.promptArgs.SUMMARY, story.SUMMARY);
});

test("the agents that build a story end with the points they leave, and the reviewer gets them", () => {
  const { implement, rework, review } = all(leaveflow);
  for (const { promptArgs } of [implement, rework]) assert.equal(promptArgs.POINTS_LEFT, source("points.md").trim());
  assert.equal(review.promptArgs.POINTS, "None.");
});

test("no prompt, and no code that writes one, names a command, a tool or a path of one repository", () => {
  const own = /jclaw|gradle|spotless|pnpm|\bnpm\b|\bnpx\b|vitest|jest|cargo|pytest|\bmvn\b|\buv\b|jenkins|frontend\/|\bapp\/|\.java\b/i;
  const files = fs.readdirSync(PROMPTS).map((f) => path.join(PROMPTS, f));
  assert.deepEqual(Object.values(all(crate)).filter(({ promptFile }) => !files.includes(promptFile)), []);
  for (const file of [...files, ...["instructions.ts", "review.ts"].map((f) => path.join(import.meta.dirname, f))]) {
    assert.deepEqual(fs.readFileSync(file, "utf8").split("\n").filter((l) => own.test(l)), [], path.basename(file));
  }
});

test("a story BMAD builds gets the same rules, in the file its skill reads", () => {
  const [head, ...lines] = bmadOverrides(crate).trimEnd().split("\n");
  assert.equal(head, "[workflow]");
  const values = Object.fromEntries(lines.map((l) => [l.slice(0, l.indexOf(" = ")), JSON.parse(l.slice(l.indexOf(" = ") + 3))]));
  assert.deepEqual(Object.keys(values), ["persistent_facts", "on_complete", "implementation_handoff"]);
  const { RULES } = all(crate).implement.promptArgs;
  assert.deepEqual(values.persistent_facts, [`This run is one phase of a software factory.\n\n${RULES}`, source("bmad-review.md").trim()]);
  assert.equal(values.on_complete, `If this run reviewed a diff: ${source("points.md").trim()}\n\nIn every case, end with <promise>COMPLETE</promise>.`);
  assert.equal(values.implementation_handoff.includes(`\n\n${RULES}\n\n`), true);
  // The skill fills this in, so that its subagent finds the spec.
  assert.equal(values.implementation_handoff.includes("Read {spec_file} fully and implement it"), true);
});

test("failures the gate finds go back to the builder as the gate gave them", () => {
  const failure = { command: "unit", test: { suite: "unit", classname: "dates", name: "adds a day" }, message: "left: 1" };
  assert.deepEqual(JSON.parse(repairPrompt([failure]).split("\n\n").slice(1).join("\n\n")), [failure]);
});
