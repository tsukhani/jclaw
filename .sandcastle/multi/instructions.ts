// What the agents are told: the templates in prompts/, filled in from a repository's settings file and the guides it
// keeps for its contributors, so that no template names a command or a rule of one repository.
import * as fs from "node:fs";
import * as path from "node:path";
import { execFileSync } from "node:child_process";
import type { Failure, Repository } from "./contract.ts";

const PROMPTS = path.join(import.meta.dirname, "prompts");
const fileOf = (name: string) => path.join(PROMPTS, `${name}.md`);
const read = (name: string) => fs.readFileSync(fileOf(name), "utf8").trim();

// What the caller knows and this file does not. KEY is the ticket's own key, such as LF-26, since commits name it.
const STORY = ["KEY", "SUMMARY", "DESCRIPTION", "LESSONS"] as const;
const FROM_CALLER = {
  plan: ["STORIES"],
  "bmad-spec": STORY,
  "bmad-build": ["KEY", "SPEC"],
  implement: STORY,
  rework: [...STORY, "FEEDBACK"],
  // POINTS is review.ts's pointsToRule.
  review: [...STORY, "FEEDBACK", "POINTS"],
} as const;
export type PromptName = keyof typeof FROM_CALLER;

const GUIDES = ["AGENTS.md", "CLAUDE.md", "CONTRIBUTING.md"];
// The guides are those of the base branch: one a story writes or edits would let its agent make the rules it is held to.
const guides = ({ settings: { baseBranch }, folders: { clone } }: Repository): string => {
  const found = execFileSync("/usr/bin/git", ["-C", clone, "ls-tree", "--name-only", `refs/heads/${baseBranch}`, "--", ...GUIDES], { encoding: "utf8" }).split("\n").filter(Boolean);
  if (found.length === 0) return `This repository has none of ${GUIDES.join(", ")}: its rules are the conventions of the code around your change.`;
  return `This repository's rules are in ${found.map((f) => `\`${f}\``).join(", ")}, as committed on \`${baseBranch}\`: a change this branch makes there is no rule yet. Read them before you change or review anything, and each further guide they name for what the work touches.`;
};

const commands = ({ settings: { setup, check, tests, limits } }: Repository): string => {
  const block = (command: string) => ["", ...command.split("\n").map((l) => `      ${l}`), ""];
  return [
    `These are the repository's own commands. Each runs in the root of the worktree, for up to ${limits.commandMinutes} minutes. The factory runs the check and every test command itself after you finish, and compares what fails with the base branch. So where a test command can run only some tests, run those that cover your change.`,
    "",
    // JF-1291's reviewer started three test JVMs where the setup sets one, and they took 7.3 GB.
    `This container has ${limits.memoryGb} GB of memory, and a process that takes it past that is killed, which looks like a failed test. So start no more test processes at once than these commands do by themselves.`,
    "",
    "- Setup, which has run already. Run it again when you change what it installs:",
    ...block(setup),
    "- Check, for everything but the tests:",
    ...block(check),
    ...tests.flatMap(({ name, run, reports, rerun, select }) => [
      `- Tests, \`${name}\`, which write JUnit XML to \`${reports}\`:`,
      ...block(run),
      ...(rerun ? [`  To run only some of them, put \`${rerun.each}\` in place of {tests} for each test, with its names as that XML has them:`, ...block(rerun.run)] : []),
      ...(select ? ["  Of these the factory runs the ones that your change can reach, on your branch and on the base branch."] : []),
    ]),
  ].join("\n").trimEnd();
};

const hosts = ({ settings }: Repository): string =>
  settings.hosts.length === 0
    ? "This container has no way to the internet."
    : `This container reaches the internet only over HTTPS, and only these hosts: ${settings.hosts.map((h) => `\`${h}\``).join(", ")}. A leading dot stands for a host's subdomains.`;

const PLACEHOLDER = /\{\{([A-Z_]+)\}\}/g;
const rules = (repository: Repository): string => {
  const values: Record<string, string> = { BASE_BRANCH: repository.settings.baseBranch, GUIDES: guides(repository), HOSTS: hosts(repository), COMMANDS: commands(repository) };
  return read("rules").replace(PLACEHOLDER, (_, key: string) => values[key]);
};

// The template and values of one agent run, for Sandcastle's run(), which puts each value in once and as it is: text a
// ticket holds is never read as a placeholder or a shell expression. It fills in SOURCE_BRANCH itself.
export const prompt = <N extends PromptName>(name: N, repository: Repository, values: Record<(typeof FROM_CALLER)[N][number], string>) => {
  const all: Record<string, string> = { ...values, BASE_BRANCH: repository.settings.baseBranch, RULES: rules(repository), POINTS_LEFT: read("points") };
  const used = new Set([...read(name).matchAll(PLACEHOLDER)].map((m) => m[1]).filter((key) => key !== "SOURCE_BRANCH"));
  return { promptFile: fileOf(name), promptArgs: Object.fromEntries([...used].map((key) => [key, all[key]])) };
};

// The two messages that go on with a finished run, which Sandcastle takes as they are, with nothing to fill in.
export const briefPrompt = (): string => read("brief");
export const repairPrompt = (failures: Failure[]): string =>
  `The factory ran the repository's check and test commands on your branch and found these failures, which the base branch does not have. Fix them, run what failed again, commit, then output <promise>COMPLETE</promise>.\n\n${JSON.stringify(failures, null, 2)}`;

// _bmad/custom/bmad-build-auto.toml for a story BMAD builds: its lists add to the skill's own, and its strings replace
// them. JSON's strings and lists are TOML's too.
export const bmadOverrides = (repository: Repository): string => {
  const facts = [`This run is one phase of a software factory.\n\n${rules(repository)}`, read("bmad-review")];
  const complete = `If this run reviewed a diff: ${read("points")}\n\nIn every case, end with <promise>COMPLETE</promise>.`;
  // The skill's own handoff, plus the rules its subagent would never see otherwise.
  const handoff = `Launch a subagent with no prior conversation context, with this prompt:

Read {spec_file} fully and implement it — the spec is the sole source of truth. Load every file listed in its frontmatter \`context:\` before you start.

${rules(repository)}

When done, report what you changed, how you verified it, and anything left incomplete or risky.`;
  return `[workflow]\npersistent_facts = ${JSON.stringify(facts)}\non_complete = ${JSON.stringify(complete)}\nimplementation_handoff = ${JSON.stringify(handoff)}\n`;
};
