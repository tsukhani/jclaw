#!/usr/bin/env node
// What `./jclaw.sh land` asks of a branch besides check and check-arch, so that a failing test of its own, a Sonar issue
// it brings or a fault in the software factory stops the landing rather than turning main red (JF-1810). Contract and
// exit codes: bin/README.md.

import { spawnSync } from "node:child_process";
import { existsSync, mkdirSync, openSync, readFileSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { basename, join } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import { fileURLToPath } from "node:url";

import { FACTORY_INPUTS } from "./factory-inputs.mjs";
import { otherRuns } from "./other-test-runs.mjs";
import { changedFiles, isRuleCheck } from "./select-tests.mjs";
import { sonarFrom } from "./sonar-java-rules.mjs";

const USAGE = "usage: land-checks.mjs tests | wait | factory | sonar [--accept <rule>[,<rule>]]";
const RANGE = "refs/heads/main...HEAD";
const MAIN = "abundent:jclaw";
const PROFILE = "JClaw Java";
// Each landing's project carries its start time and process id, so two at once share none, and one that was cut off is
// told by its age.
const PREFIX = "abundent:jclaw-land-";
const LEFT_AFTER_MS = 60 * 60_000;
const REQUEST_MS = 30_000;
const ANALYSIS_MS = 5 * 60_000;
const SERVER_MS = 2 * 60_000;
const PAGE = 500;
// A full suite takes about six minutes.
const SUITE_MS = 15 * 60_000;
const FACTORY = ".sandcastle/";
const FACTORY_SETTINGS = ".software-factory.json";

/** The Java files under app/ and test/ that the branch adds or changes. */
export const javaFiles = (changes) =>
  changes.filter(({ status, path }) => status !== "D" && /^(?:app|test)\/.*\.java$/.test(path)).map(({ path }) => path);

/** The test classes among them, without the rule checks, which check-arch runs whatever the change. */
export const ownTests = (changes) =>
  javaFiles(changes).map((path) => /^test\/([^/]*Test)\.java$/.exec(path)?.[1]).filter((name) => name && !isRuleCheck(name));

const fileOf = ({ component }) => component.slice(component.lastIndexOf(":") + 1);

/**
 * The issues of {@code found}, in the files the branch changes, that {@code known}, main's, does not hold. A line's hash
 * ignores its number and its spaces, so an accepted issue that moved is still main's, and so is one whose line the
 * branch edits, told by its file and message. One in another file is main's only when main's own has left its place: a
 * file not among {@code changed} still has it, and one that is has given it to the two checks by file. Each of main's
 * answers for one, so a second copy of an accepted fault is new.
 */
export function newIssues(found, known, changed) {
  const left = [...known];
  const take = (matches) => (issue) => {
    const at = left.findIndex((was) => was.rule === issue.rule && matches(was, issue));
    if (at >= 0) left.splice(at, 1);
    return at < 0;
  };
  const touched = new Set(changed);
  return found
    .filter(take((was, now) => was.hash && was.hash === now.hash && fileOf(was) === fileOf(now)))
    .filter(take((was, now) => fileOf(was) === fileOf(now) && was.message === now.message))
    .filter(take((was, now) => was.hash && was.hash === now.hash && touched.has(fileOf(was))));
}

/** Sonar's web API, as far as a landing needs it. */
function client({ base, token }) {
  const call = async (method, path, query) => {
    const params = new URLSearchParams(query);
    const response = await fetch(method === "GET" ? `${base}${path}?${params}` : `${base}${path}`,
      { method, body: method === "GET" ? undefined : params, headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(REQUEST_MS) });
    if (!response.ok) throw new Error(`it answered ${response.status} to ${path}`);
    const text = await response.text();
    return text ? JSON.parse(text) : {};
  };
  const get = (path, query) => call("GET", path, query);
  return {
    get,
    post: (path, query) => call("POST", path, query),
    all: async (path, list, query) => {
      const all = [];
      for (let page = 1, total = 1; all.length < total; page++) {
        const answer = await get(path, { ps: PAGE, p: page, ...query });
        if (answer[list].length === 0) break;
        all.push(...answer[list]);
        total = answer.paging.total;
      }
      return all;
    },
  };
}

async function analyse(sonar, files, changed, root) {
  const { get, post, all } = client(sonar);
  const { components } = await get("/api/projects/search", { q: PREFIX, ps: PAGE });
  for (const { key } of components.filter((c) => c.key.startsWith(PREFIX))) {
    if (Date.now() - Number(key.slice(PREFIX.length).split("-")[0]) > LEFT_AFTER_MS) await post("/api/projects/delete", { project: key });
  }
  const project = `${PREFIX}${Date.now()}-${process.pid}`;
  await post("/api/projects/create", { project, name: "JClaw landing (temporary)", visibility: "private" });
  try {
    await post("/api/qualityprofiles/add_project", { language: "java", qualityProfile: PROFILE, project });
    const logs = join(root, "logs");
    mkdirSync(logs, { recursive: true });
    const noTests = join(logs, "land-sonar-no-tests.xml");
    writeFileSync(noTests, '<testExecutions version="1"></testExecutions>');
    const of = (folder) => files.filter((file) => file.startsWith(folder)).join(",") || "none";
    const output = join(logs, "land-sonar.log");
    const log = openSync(output, "w");
    // check has compiled the branch's tip just before.
    const { status, signal } = spawnSync("./gradlew", ["sonar", "--no-configuration-cache", "-x", "compileJava", "-x", "compileTestJava",
      `-Dsonar.projectKey=${project}`, "-Dsonar.projectName=JClaw landing (temporary)", "-Dsonar.sources=app", "-Dsonar.tests=test",
      `-Dsonar.inclusions=${of("app/")}`, `-Dsonar.test.inclusions=${of("test/")}`, "-Dsonar.scm.disabled=true",
      "-Dsonar.cpd.exclusions=**/*", "-Dsonar.java.binaries=build/classes/java/main", `-Dsonar.testExecutionReportPaths=${noTests}`],
    { cwd: root, stdio: ["ignore", log, log], timeout: ANALYSIS_MS, env: { ...process.env, SONAR_HOST_URL: sonar.base, SONAR_TOKEN: sonar.token } });
    if (status !== 0) throw new Error(`the analysis ${signal ? "took too long" : "failed"}: ${output}`);
    for (const until = Date.now() + SERVER_MS; ; await sleep(1000)) {
      const { queue, current } = await get("/api/ce/component", { component: project });
      if (queue.length === 0 && current?.status === "SUCCESS") break;
      if (queue.length === 0 && current) throw new Error(`Sonar's own part of the analysis ended ${current.status}`);
      if (Date.now() > until) throw new Error("Sonar had not taken in the analysis after two minutes");
    }
    const found = await all("/api/issues/search", "issues", { components: project, issueStatuses: "OPEN,CONFIRMED" });
    if (found.length === 0) return [];
    const rules = [...new Set(found.map(({ rule }) => rule))].join(",");
    const known = await all("/api/issues/search", "issues", { components: MAIN, rules, issueStatuses: "OPEN,CONFIRMED,ACCEPTED,FALSE_POSITIVE" });
    // main keeps as a reviewed hotspot what a new project reports as an issue, java:S2077 among them.
    const reviewed = await all("/api/hotspots/search", "hotspots", { project: MAIN, status: "REVIEWED" });
    return newIssues(found, [...known, ...reviewed.map(({ ruleKey, component, message }) => ({ rule: ruleKey, component, message }))], changed);
  } finally {
    // One it cannot delete goes with a later landing, and must not hide what this one found.
    await post("/api/projects/delete", { project }).catch(() => {});
  }
}

/** Waits while a full suite or a pre-push hook runs elsewhere on this machine, beside which a test's timeout can fail. */
async function waitForSuites(root, next) {
  const running = () => otherRuns(spawnSync("ps", ["-axww", "-o", "pid=,ppid=,command="], { encoding: "utf8", maxBuffer: 1 << 26 }).stdout ?? "", root);
  const until = Date.now() + SUITE_MS;
  let said = "";
  for (let runs = running(); runs.length > 0; runs = running()) {
    if (Date.now() > until) {
      process.stdout.write(`Still running after 15 minutes: ${runs.join(" and ")}.\n`);
      return 1;
    }
    const now = `Waiting for ${runs.join(" and ")} to end before ${next} start.\n`;
    if (now !== said) process.stdout.write(now);
    said = now;
    await sleep(5000);
  }
  return 0;
}

/**
 * Whether the branch can turn a check of the factory's own: it changes a file they read, or deletes one they need to be
 * there. Those are the files that the checks, the settings file or the image's Dockerfile name, a class by its name
 * alone, and the last one that a sensitive path of the settings file matched.
 */
function touchesFactory(root) {
  const git = (...args) => {
    const { status, stdout, stderr } = spawnSync("/usr/bin/git", args, { cwd: root, encoding: "utf8", maxBuffer: 1 << 26, env: { ...process.env, LC_ALL: "C" } });
    // 1 is grep's for nothing found and ls-files' for a path that matches none.
    if (status !== 0 && status !== 1) throw new Error(`git ${args[0]} failed: ${stderr}`);
    return { stdout, stderr };
  };
  const changed = (...args) => git("diff", "-z", "--name-only", "--no-renames", RANGE, ...args).stdout.split("\0").filter(Boolean);
  if (changed("--", ...FACTORY_INPUTS).length > 0) return true;
  const gone = changed("--diff-filter=D");
  if (gone.length === 0) return false;
  const names = gone.flatMap((path) => ["-e", path.endsWith(".java") ? basename(path, ".java") : path]);
  if (git("grep", "-lwF", ...names, "HEAD", "--", `${FACTORY}check.ts`, `${FACTORY}multi/*.check.ts`, FACTORY_SETTINGS, ".devcontainer/Dockerfile").stdout) return true;
  const settings = join(root, FACTORY_SETTINGS);
  const { sensitivePaths = [] } = existsSync(settings) ? JSON.parse(readFileSync(settings, "utf8")) : {};
  // git's globs take in what the factory's own matcher does: 119 of its patterns over 3,924 files, 2027-01-01.
  const { stderr } = git("ls-files", "--error-unmatch", "--", ...sensitivePaths.map((pattern) => `:(glob,icase)${pattern}`));
  const empty = [...stderr.matchAll(/pathspec '(.+)' did not match/g)].map(([, pattern]) => pattern);
  return empty.length > 0 && changed("--diff-filter=D", "--", ...empty).length > 0;
}

/** The factory's own checks, in a normal environment: some of them sign commits with the operator's git settings. */
async function factoryChecks(root) {
  if (!touchesFactory(root)) return 0;
  if (await waitForSuites(root, "the factory's checks") !== 0) return 1;
  process.stdout.write("==> The software factory's own checks, which take two to four minutes\n");
  mkdirSync(join(root, "logs"), { recursive: true });
  const output = join(root, "logs/land-factory.log");
  const log = openSync(output, "w");
  const passes = (command, ...args) => spawnSync(command, args, { cwd: join(root, FACTORY), stdio: ["ignore", log, log] }).status === 0;
  if (passes("./run.sh", "--install-only") && passes("pnpm", "run", "check")) {
    process.stdout.write("They passed.\n");
    return 0;
  }
  const named = readFileSync(output, "utf8").split("\n").filter((line) => /^(?:FAIL |\s*✖ (?!failing tests:))|: error TS\d+: /.test(line)).map((line) => `  ${line.trim()}`);
  process.stdout.write(`${[`They failed: ${output}`, ...new Set(named)].join("\n")}\n`);
  return 1;
}

async function sonarCheck(changes, accepted, root) {
  const files = javaFiles(changes);
  if (files.length === 0) return { code: 0, lines: [] };
  const skipped = (why) => ({ code: 3, lines: [`Sonar did not check this branch: ${why}. Jenkins runs it once main has moved.`] });
  let sonar;
  try {
    sonar = sonarFrom(JSON.parse(readFileSync(process.env.JCLAW_CLAUDE_JSON ?? join(homedir(), ".claude.json"), "utf8")));
  } catch (error) {
    return skipped(`Claude Code's config cannot be read (${error.code ?? error.name})`);
  }
  if (!sonar) return skipped("Claude Code's config names no sonarqube MCP server with an address and a token");
  process.stdout.write(`==> Sonar on the ${files.length} Java file${files.length === 1 ? "" : "s"} the branch changes\n`);
  let fresh;
  try {
    fresh = await analyse(sonar, files, changes.map(({ path }) => path), root);
  } catch (error) {
    return skipped(error.cause?.code ? `it could not be reached (${error.cause.code})` : error.message);
  }
  const line = (issue) => `  ${issue.rule} ${fileOf(issue)}${issue.line ? `:${issue.line}` : ""} ${issue.message}`;
  const [passed, held] = [fresh.filter(({ rule }) => accepted.includes(rule)), fresh.filter(({ rule }) => !accepted.includes(rule))];
  const through = passed.length === 0 ? [] : ["Sonar issues let through, to mark with /sonar once Jenkins has analysed main:", ...passed.map(line)];
  if (held.length === 0) return { code: 0, lines: [...through, `Sonar found no ${passed.length ? "other " : ""}new issue.`] };
  return { code: 1, lines: [...through, "Sonar issues main does not have:", ...held.map(line)] };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const [command, option, rules, ...rest] = process.argv.slice(2);
  const root = process.cwd();
  if (command === "tests" && option === undefined) {
    process.stdout.write(`${ownTests(changedFiles(RANGE, root)).join(",")}\n`);
  } else if (command === "wait" && option === undefined) {
    process.exitCode = await waitForSuites(root, "the branch's tests");
  } else if (command === "factory" && option === undefined) {
    process.exitCode = await factoryChecks(root);
  } else if (command === "sonar" && (option === undefined || (option === "--accept" && /^java:S\d+(?:,java:S\d+)*$/.test(rules ?? "") && rest.length === 0))) {
    const { code, lines } = await sonarCheck(changedFiles(RANGE, root), rules?.split(",") ?? [], root);
    if (lines.length > 0) process.stdout.write(`${lines.join("\n")}\n`);
    process.exitCode = code;
  } else {
    process.stderr.write(`${USAGE}\n`);
    process.exitCode = 2;
  }
}
