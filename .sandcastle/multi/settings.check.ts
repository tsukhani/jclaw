import "./check-home.ts";
import assert from "node:assert/strict";
import * as fs from "node:fs";
import * as path from "node:path";
import { test } from "node:test";
import { commit, gitIn, newRepo } from "./check-repo.ts";
import { SETTINGS_PATH, matching, parseSettings, readSettings, sensitiveFiles } from "./settings.ts";

const example = fs.readFileSync(path.join(import.meta.dirname, "examples/leaveflow", SETTINGS_PATH), "utf8");
const FILE = SETTINGS_PATH;
const HOST_COMMAND =
  "is not a key it can hold: every command in it runs in the story's container, and one for the operator's machine goes in the factory's repository list, repositories.json";

// The example's JSON with the value at `at` replaced, or removed when `value` is undefined.
const edited = (at: string, value: unknown): string => {
  const json = JSON.parse(example);
  const keys = at.split(".");
  const last = keys.pop()!;
  const holder = keys.reduce((o, k) => o[k], json);
  if (value === undefined) delete holder[last];
  else holder[last] = value;
  return JSON.stringify(json);
};
const refusal = (text: string): string => {
  try {
    parseSettings(text);
  } catch (error) {
    return (error as Error).message;
  }
  return "accepted";
};

test("leaveflow's file passes, as it is written", () => {
  assert.deepEqual(parseSettings(example), JSON.parse(example));
});

test("the settings file of the repository this factory is kept in passes, and each path and script it names is there", () => {
  const root = path.join(import.meta.dirname, "../..");
  const { sensitivePaths, setup, tests } = parseSettings(fs.readFileSync(path.join(root, FILE), "utf8"));
  const tracked = gitIn(root, "ls-files", "-z").split("\0");
  // Not there yet: a story that adds it would have an agent on your machine start what it names.
  assert.deepEqual(sensitivePaths.filter((p) => !tracked.some((file) => matching(p).test(file))), [".mcp.json"]);
  const scripts = [setup, ...tests.map((t) => t.select ?? "")].flatMap((text) => text.match(/\bbin\/[\w.-]+/g) ?? []);
  assert.deepEqual([scripts.length, scripts.filter((file) => !sensitivePaths.some((p) => matching(p).test(file)) || !fs.existsSync(path.join(root, file)))], [3, []]);
});

test("a missing value is refused by file, key and reason, whatever the key", () => {
  const required = [
    "baseBranch", "container", "setup", "check", "tests", "sensitivePaths", "hosts", "limits", "tickets",
    "tests.0.name", "tests.0.run", "tests.0.reports", "tests.0.rerun.run", "tests.0.rerun.each",
    "limits.memoryGb", "limits.cpus", "limits.commandMinutes", "tickets.project",
  ];
  for (const key of required) assert.equal(refusal(edited(key, undefined)), `${FILE}: ${key.replace(".0.", "[0].")} is missing`);
  assert.equal(refusal(edited("tests.0.rerun", undefined)), "accepted");
});

test("several problems come in one message", () => {
  const json = JSON.parse(edited("check", undefined));
  json.limits.cpus = 0;
  json.lint = "npm run lint";
  assert.equal(refusal(JSON.stringify(json)), `${FILE}: check is missing; limits.cpus Too small: expected number to be >0; lint ${HOST_COMMAND}`);
});

test("a key for a command on the operator's machine is refused, and the message names the repository list", () => {
  assert.equal(refusal(edited("afterMerge", "node bin/build.mjs")), `${FILE}: afterMerge ${HOST_COMMAND}`);
  assert.equal(refusal(edited("tests.0.host", "node bin/build.mjs")), `${FILE}: tests[0].host ${HOST_COMMAND}`);
  assert.equal(refusal(edited("limits.initializeCommand", "true")), `${FILE}: limits.initializeCommand ${HOST_COMMAND}`);
});

test("text that is not a JSON object is refused", () => {
  assert.match(refusal("{ \"check\": "), /^\.software-factory\.json is not valid JSON: /);
  assert.equal(refusal("[]"), `${FILE}: Invalid input: expected object, received array`);
});

const accepts = (at: string, ...values: unknown[]) => {
  for (const value of values) assert.equal(refusal(edited(at, value)), "accepted", `${at} = ${JSON.stringify(value)}`);
};
const refuses = (at: string, reason: string, ...values: unknown[]) => {
  const key = at.replace(/\.(\d+)/g, "[$1]");
  for (const value of values) assert.equal(refusal(edited(at, value)), `${FILE}: ${key} ${reason}`, `${at} = ${JSON.stringify(value)}`);
};

test("a command must say something", () => {
  for (const key of ["setup", "check", "tests.0.run"]) {
    accepts(key, "true");
    refuses(key, "must be a command", "", " \n");
  }
  refuses("check", "Invalid input: expected string, received array", ["npm", "test"]);
});

test("the container and the reports are files of the repository", () => {
  accepts("container", ".devcontainer.json", ".devcontainer/factory/devcontainer.json");
  refuses("container", "must be the path of a devcontainer.json in this repository",
    "/etc/devcontainer.json", "../devcontainer.json", "a/../../devcontainer.json", "~/devcontainer.json", ".devcontainer/Dockerfile", "mydevcontainer.json");
  accepts("tests.0.reports", "build/test-results/test/TEST-*.xml", "*/target/surefire-reports/TEST-*.xml");
  refuses("tests.0.reports", "must be the path of XML files in this repository, with * for any part of one name",
    "/tmp/junit.xml", "../junit.xml", "reports", "build/**/TEST-*.xml", "reports/$(id).xml", "reports/a b.xml");
});

test("the tests are at least one, each with its own name", () => {
  const [first] = JSON.parse(example).tests;
  accepts("tests", [first, { ...first, name: "backend" }]);
  refuses("tests", "must hold at least one test command", []);
  refuses("tests", "must each have a name of their own", [first, first]);
  refuses("tests.0.name", "must be lowercase letters, digits and dashes", "", "Unit", "-unit", "unit tests");
});

test("a rerun says where the tests go and how each is named", () => {
  accepts("tests.0.rerun", { run: "./gradlew test {tests}", each: "--tests {classname}" }, { run: "cargo nextest run {tests}", each: "{name}" }, { run: "pytest {tests}", each: "{file}" });
  refuses("tests.0.rerun.run", "must hold {tests}, where the tests to rerun go", "npx vitest run", "npx vitest run {test}");
  refuses("tests.0.rerun.each", "must hold {classname}, {name} or {file}", "", "{class}");
});

test("a select says which tests a change reaches, and needs the rerun that runs those alone", () => {
  accepts("tests.0.select", "node bin/select.mjs");
  refuses("tests.0.select", "must be a command", "");
  const [{ rerun, ...first }] = JSON.parse(example).tests;
  assert.ok(rerun);
  refuses("tests.0", "select needs rerun, which runs the tests it names", { ...first, select: "node bin/select.mjs" });
});

test("a sensitive path uses no wildcard the factory would not follow", () => {
  accepts("sensitivePaths", [], [".github/**", "**/package.json", "scripts/", "src/app/[id]/route.ts"]);
  refuses("sensitivePaths.0", "must be a path from the repository's root, with * and ** as its only wildcards",
    "", "/", "/scripts", "./scripts", "../scripts", "a//b", "{a,b}.json", "?.json", "!scripts", "a\\b");
});

test("a host is public, and never the model's", () => {
  accepts("hosts", [], ["registry.npmjs.org", ".githubusercontent.com", "static.crates.io"]);
  refuses("hosts.0", "must be a public host name in lowercase, with a leading dot for its subdomains, and not api.anthropic.com",
    "", "localhost", "host.docker.internal", "printer.local", "127.0.0.1", "[::1]", "registry.npmjs.org:443", "https://registry.npmjs.org", "*.npmjs.org", "Registry.npmjs.org",
    ".com", "api.anthropic.com", ".anthropic.com");
});

test("a limit is a number above zero", () => {
  for (const key of ["limits.memoryGb", "limits.cpus", "limits.commandMinutes"]) {
    accepts(key, 0.5, 6);
    refuses(key, "Too small: expected number to be >0", 0, -1);
    refuses(key, "Invalid input: expected number, received string", "6g");
  }
});

test("the ticket source is a Jira project or a GitHub repository", () => {
  accepts("tickets", { source: "jira", project: "JF" }, { source: "github", repository: "example/tool.rs" });
  refuses("tickets.project", "must be a Jira project's key, such as LF", "", "lf", "LF-5", "L");
  assert.equal(refusal(edited("tickets", { source: "github", repository: "tool" })), `${FILE}: tickets.repository must be a GitHub repository, such as owner/name`);
  assert.equal(refusal(edited("tickets", { source: "github", project: "LF" })), `${FILE}: tickets.repository is missing; tickets.project ${HOST_COMMAND}`);
  assert.equal(refusal(edited("tickets", { source: "gitlab" })), `${FILE}: tickets.source Invalid discriminator value. Expected 'jira' | 'github'`);
});

test("the stories may come from a Jira project and a GitHub repository, which is a list of the two", () => {
  const [jira, github] = [{ source: "jira", project: "JF" }, { source: "github", repository: "example/tool" }];
  accepts("tickets", [jira, github], [github]);
  refuses("tickets", "must be one source, or a list of one Jira project and one GitHub repository", [], [jira, { ...jira, project: "LF" }], [github, github]);
  assert.equal(refusal(edited("tickets", [jira, { source: "github", repository: "tool" }])), `${FILE}: tickets[1].repository must be a GitHub repository, such as owner/name`);
  assert.equal(refusal(edited("tickets", "JF")), `${FILE}: tickets Invalid input: expected object, received string`);
});

test("a story's branch that edits the settings is judged by the base branch's copy", () => {
  const repo = newRepo("judged");
  commit(repo, "main", { [FILE]: example });
  commit(repo, "agent/judged-LF-5", { [FILE]: edited("check", "true") });
  // The story's branch is what the checkout holds now, with a further edit that is not committed.
  fs.writeFileSync(path.join(repo, FILE), edited("check", "echo skipped"));
  assert.equal(readSettings(repo, "main").check, JSON.parse(example).check);
  commit(repo, "main", { [FILE]: edited("check", "make lint") });
  assert.equal(readSettings(repo, "main").check, "make lint");
});

test("a tag named as the base branch does not stand in for it", () => {
  const repo = newRepo("tagged");
  commit(repo, "main", { [FILE]: example });
  commit(repo, "agent/tagged-LF-5", { [FILE]: edited("check", "true") });
  gitIn(repo, "tag", "--no-sign", "main", "agent/tagged-LF-5");
  assert.equal(readSettings(repo, "main").check, JSON.parse(example).check);
});

const readRefusal = (repo: string, base = "main"): string => {
  try {
    readSettings(repo, base);
  } catch (error) {
    return (error as Error).message;
  }
  return "accepted";
};

test("what cannot be read from the base branch is refused with the reason", () => {
  const repo = newRepo("unread");
  assert.equal(readRefusal(`${repo}-gone`), `repositories.json: checkout ${repo}-gone is not a git repository`);
  assert.equal(readRefusal(repo, "develop"), `repositories.json: baseBranch develop is not a branch of ${repo}`);
  commit(repo, "agent/unread-LF-5", { [FILE]: example });
  assert.equal(readRefusal(repo), `${FILE} is not committed on main`);
  commit(repo, "main", { [FILE]: edited("limits.cpus", "two") });
  assert.equal(readRefusal(repo), `${FILE} on main: limits.cpus Invalid input: expected number, received string`);
  commit(repo, "main", { [FILE]: edited("baseBranch", "agent/unread-LF-5") });
  assert.equal(readRefusal(repo), `${FILE} on main: baseBranch is agent/unread-LF-5, and repositories.json says main`);
});

const CONTAINER = ".devcontainer/devcontainer.json";
test("the settings file is a sensitive path although it does not list itself", () => {
  const repo = newRepo("own-file");
  const settings = { ...parseSettings(example), sensitivePaths: [] };
  commit(repo, "main", { [FILE]: example, [CONTAINER]: "{}", "src/a.ts": "1" });
  commit(repo, "agent/edits", { [FILE]: edited("check", "true"), "src/a.ts": "2" });
  assert.deepEqual(sensitiveFiles(repo, "agent/edits", settings), [FILE]);
  gitIn(repo, "switch", "--quiet", "-c", "agent/moves", "main");
  gitIn(repo, "mv", FILE, "old-settings.json");
  gitIn(repo, "commit", "--quiet", "-m", "move the settings away");
  assert.deepEqual(sensitiveFiles(repo, "agent/moves", settings), [FILE]);
});

test("the container's files are sensitive paths whatever the list says, and so are .devcontainer and .sandcastle", () => {
  const repo = newRepo("container-files");
  commit(repo, "main", Object.fromEntries([CONTAINER, "docker/dev/devcontainer.json", ".devcontainer.json", "a?{b}/devcontainer.json"].map((file) => [file, "{}"])));
  let stories = 0;
  const changed = (container: string, files: string[]) => {
    const branch = `agent/container-files-T-${++stories}`;
    commit(repo, branch, Object.fromEntries(files.map((f) => [f, "x"])));
    const settings = { ...parseSettings(example), container, sensitivePaths: [] };
    const found = sensitiveFiles(repo, branch, settings).sort();
    gitIn(repo, "switch", "--quiet", "main");
    return found;
  };
  assert.deepEqual(changed(".devcontainer/devcontainer.json", [".devcontainer/Dockerfile", ".devcontainer/devcontainer.json", ".devcontainer/hello/install.sh", "src/a.ts"]),
    [".devcontainer/Dockerfile", ".devcontainer/devcontainer.json", ".devcontainer/hello/install.sh"]);
  assert.deepEqual(changed(CONTAINER, [".sandcastle/.env", "sandcastle/a.ts"]), [".sandcastle/.env"]);
  // A Feature installs from .devcontainer/ wherever the file is.
  assert.deepEqual(changed("docker/dev/devcontainer.json", [".devcontainer/a.sh", "docker/base.sh", "docker/dev/Dockerfile", "docker/dev/devcontainer.json", "src/a.ts"]),
    [".devcontainer/a.sh", "docker/dev/Dockerfile", "docker/dev/devcontainer.json"]);
  // The folder of one in the root is the whole repository.
  assert.deepEqual(changed(".devcontainer.json", [".devcontainer.json", "Dockerfile", "src/a.ts"]), [".devcontainer.json"]);
  assert.deepEqual(changed("a?{b}/devcontainer.json", ["a?{b}/Dockerfile", "ab/Dockerfile"]), ["a?{b}/Dockerfile"]);
});

test("the Dockerfile that the base branch's devcontainer.json names is a sensitive path wherever it is", () => {
  const repo = newRepo("dockerfile");
  const settings = { ...parseSettings(example), sensitivePaths: [] };
  commit(repo, "main", { Dockerfile: "FROM a", "docker/Dockerfile": "FROM a", "src/a.ts": "1" });
  commit(repo, "agent/dockerfile-T-1", { Dockerfile: "FROM b", "docker/Dockerfile": "FROM b", "src/a.ts": "2" });
  const heldFor = (container: string) => {
    commit(repo, "main", { [CONTAINER]: container });
    return sensitiveFiles(repo, "agent/dockerfile-T-1", settings);
  };
  assert.deepEqual(heldFor('{ /* as the format lets it */ "build": { "dockerfile": "../Dockerfile", "context": ".." }, }'), ["Dockerfile"]);
  assert.deepEqual(heldFor('{ "dockerFile": "../docker/Dockerfile", "context": ".." }'), ["docker/Dockerfile"]);
  assert.deepEqual(heldFor('{ "image": "debian" }'), []);
  // One that cannot be told holds every story.
  const unknown = [`the Dockerfile of ${CONTAINER}, which cannot be read on main`];
  for (const container of ['{ "build": { "dockerfile": "${localEnv:HOME}/Dockerfile" } }', '{ "build": { "dockerfile": 1 } }', "{"]) assert.deepEqual(heldFor(container), unknown, container);
  gitIn(repo, "rm", "--quiet", CONTAINER);
  gitIn(repo, "commit", "--quiet", "-m", "no container");
  assert.deepEqual(sensitiveFiles(repo, "agent/dockerfile-T-1", settings), unknown);
  // Judged against another base than the branch's own, that one's file counts.
  commit(repo, "moved", { [CONTAINER]: '{ "build": { "dockerfile": "../Dockerfile" } }' });
  assert.deepEqual(sensitiveFiles(repo, "agent/dockerfile-T-1", settings, "moved"), ["Dockerfile"]);
});

test("a sensitive path is found in folders, dot folders and names that are not plain ASCII, and nothing else is", () => {
  const repo = newRepo("patterns");
  const files = [
    ".devcontainer/Dockerfile", ".github/workflows/é.yml", "Scripts/deep/run.sh", "docker/base/Dockerfile", "package.json", "src/app/[id]/route.ts",
    "tools/gen.sh", "Dockerfile.md", "packages/a/package.json", "scripts-old/run.sh", "src/app/i/route.ts", "tools/lib/gen.sh",
  ];
  commit(repo, "main", { [CONTAINER]: "{}" });
  commit(repo, "agent/many", Object.fromEntries(files.map((f) => [f, "x"])));
  const settings = { ...parseSettings(example), sensitivePaths: [".github/**", "**/Dockerfile", "scripts/", "package.json", "src/app/[id]/route.ts", "tools/*.sh"] };
  assert.deepEqual(sensitiveFiles(repo, "agent/many", settings).sort(), files.slice(0, 7).sort());
});
