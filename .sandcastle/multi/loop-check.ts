// Live check of the whole factory, which it starts and stops as the operator does: two repositories, one TypeScript with
// Vitest and one Python with pytest, in real containers behind real gateways, each built from its own dev container. The
// tickets are check-tickets.ts's, and a program stands in for the agent: no model call. Needs Docker and the internet,
// and takes about two minutes. `pnpm exec tsx multi/loop-check.ts`
import { HOME } from "./check-home.ts";
import assert from "node:assert/strict";
import { execFileSync, spawn, type ChildProcess } from "node:child_process";
import { once } from "node:events";
import * as fs from "node:fs";
import * as path from "node:path";
import { after, test } from "node:test";
import { setTimeout as sleep } from "node:timers/promises";
import { commit, gitIn, newRepo } from "./check-repo.ts";
import { Github, Jira, connect } from "./check-tickets.ts";
import type { Settings } from "./contract.ts";

// Docker's names start with the home folder's, and these are the same at every run: one that was cut off leaves nothing
// the next does not clear.
const PREFIX = "jf1753-jf1760-check";
process.env.FACTORY_HOME = path.join(HOME, PREFIX);
fs.mkdirSync(process.env.FACTORY_HOME);
const { EGRESS_NETWORK, gatewayOf, networkOf } = await import("./network.ts");
const { ENV_FILE, FACTORY_HOME, HERE } = await import("../paths.ts");
const { REPOSITORIES_FILE } = await import("./repos.ts");

const NAMES = ["web", "py"];
const sh = (file: string, ...args: string[]) => execFileSync(file, args, { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();
const boxesOf = (name: string) => sh("docker", "ps", "--all", "--filter", `network=${networkOf(name)}`, "--format", "{{.Names}}").split("\n").filter((c) => c && c !== gatewayOf(name));
const clear = () => {
  const removals = [["rm", "-f", ...NAMES.flatMap((name) => [...boxesOf(name), gatewayOf(name)])], ["network", "rm", ...NAMES.map(networkOf), EGRESS_NETWORK], ...NAMES.map((name) => ["image", "rm", `${PREFIX}-${name}-image`])];
  for (const args of removals) {
    try {
      sh("docker", ...args);
    } catch {
      // Not there.
    }
  }
};
clear();

const key = path.join(HOME, "signing-key");
sh("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-C", "check", "-f", key);
process.env.GIT_CONFIG_GLOBAL = path.join(HOME, "gitconfig");
fs.writeFileSync(process.env.GIT_CONFIG_GLOBAL, `[user]\n\tname = Operator\n\temail = operator@example.com\n\tsigningKey = ${key}\n[gpg]\n\tformat = ssh\n`);
const jira = new Jira({ WEB: { review: ["Story", "Bug"], board: "scrum" }, PY: { review: ["Story", "Bug"], board: "scrum" } });
await connect(jira, new Github());
fs.copyFileSync(path.join(HOME, "jira.env"), path.join(FACTORY_HOME, "jira.env"));
fs.writeFileSync(ENV_FILE, "ANTHROPIC_API_KEY=made-up\n");

// Stands in the image's PATH before Claude Code, which it answers for. A repository's first story, and its third, goes well
// once the check lets it go on, and its second breaks the code and never repairs it.
const AGENT = `#!/usr/bin/env python3
import json, os, pathlib, re, subprocess, sys, time, uuid

asked = sys.stdin.read()
resumed = [a.split("=", 1)[1] for a in sys.argv if a.startswith("--resume=")]
session = resumed[0] if resumed else str(uuid.uuid4())
cache = pathlib.Path(os.environ["FACTORY_CACHE"])

def git(*args):
    return subprocess.run(["git", *args], check=True, capture_output=True, text=True).stdout.strip()

def change(files):
    for name, text in files.items():
        pathlib.Path(name).write_text(text)
    git("add", "--all")
    git("commit", "--quiet", "--allow-empty", "-m", "A change")

story = git("branch", "--show-current").split("/")[-1]
changes = json.loads(pathlib.Path("/opt/agent/changes.json").read_text())
number = story.split("-")[-1]
if "predict which files it will change" in asked:
    stories = re.findall(r"^## (\\S+): ", asked, re.M)
    said = "<plan>" + json.dumps({s: {"files": list(changes[s.split("-")[-1]]), "bmad": False, "why": "The ticket says it all."} for s in stories}) + "</plan>"
elif asked.startswith("# TASK\\n\\nImplement ticket"):
    if number in ("1", "3"):
        (cache / "agent.held").touch()
        while not (cache / "agent.go").exists():
            time.sleep(0.2)
    change(changes[number])
    left = [{"point": "The name is short", "where": "README.md:1", "outcome": "dismissed", "rating": "low", "reason": "Every name here is", "from": "code"}]
    said = "<points>" + json.dumps(left if number == "1" else []) + "</points>"
elif asked.startswith("The factory ran the repository's check"):
    change({})
    said = "I could not repair it."
elif asked.startswith("# TASK\\n\\nReview branch"):
    ids = re.findall(r'"id":"(P\\d+)"', asked)
    stands = {"ruling": "stands", "outcome": "dismissed", "rating": "low", "reason": "Every name here is", "from": "code"}
    said = "<review>" + json.dumps({"points": [{"id": i, **stands} for i in ids], "own": []}) + "</review>"
elif asked.startswith("Write the brief"):
    met = [{"criterion": "It is done", "met": True, "evidence": "its test"}]
    said = "<brief>" + json.dumps({"summary": "It does it.", "acceptanceCriteria": met, "decisions": [], "risks": [], "preExisting": [], "testsRun": []}) + "</brief>"
else:
    sys.exit("no answer to: " + asked[:200])

log = pathlib.Path.home() / ".claude/projects" / re.sub(r"[^A-Za-z0-9]", "-", os.getcwd()) / (session + ".jsonl")
log.parent.mkdir(parents=True, exist_ok=True)
with log.open("a") as out:
    out.write(json.dumps({"type": "user", "sessionId": session, "cwd": os.getcwd()}) + "\\n")
print(json.dumps({"type": "system", "subtype": "init", "session_id": session}))
print(json.dumps({"type": "assistant", "message": {"content": [{"type": "text", "text": said}]}}))
print(json.dumps({"type": "result", "subtype": "success", "result": said + "\\n<promise>COMPLETE</promise>"}))
`;

type Files = Record<string, string>;
const repository = (name: string, baseBranch: string, from: string, settings: Partial<Settings>, files: Files, changes: Record<string, Files>) => {
  const checkout = newRepo(name);
  if (baseBranch !== "main") gitIn(checkout, "branch", "--move", "main", baseBranch);
  const whole = {
    baseBranch, container: ".devcontainer/devcontainer.json", sensitivePaths: [], limits: { memoryGb: 2, cpus: 1, commandMinutes: 5 },
    tickets: { source: "jira", project: name.toUpperCase() }, ...settings,
  };
  commit(checkout, baseBranch, {
    ...files,
    "README.md": `# ${name}\n`,
    ".software-factory.json": JSON.stringify(whole, null, 2),
    ".devcontainer/devcontainer.json": JSON.stringify({ build: { dockerfile: "Dockerfile" }, containerEnv: { PATH: "/opt/agent:${containerEnv:PATH}" } }),
    ".devcontainer/Dockerfile": `FROM ${from}\nCOPY --chmod=755 claude changes.json /opt/agent/\n`,
    ".devcontainer/claude": AGENT,
    ".devcontainer/changes.json": JSON.stringify(changes),
  });
  return { name, checkout, baseBranch };
};

// Each has a test that is red on the base branch too, and notes what each run of its tests was asked for.
const vitest = "npx vitest run --reporter=default --reporter=junit --outputFile.junit=reports/junit.xml";
const web = repository("web", "main", "mcr.microsoft.com/devcontainers/typescript-node:24-trixie", {
  setup: 'npm install --no-package-lock --no-audit --no-fund --cache "$FACTORY_CACHE/npm"', check: "npx tsc --noEmit", hosts: ["registry.npmjs.org"],
  tests: [{ name: "vitest", run: vitest, reports: "reports/junit.xml", rerun: { run: `${vitest} {tests}`, each: "{classname}" } }],
}, {
  ".gitignore": "node_modules/\nreports/\n",
  "package.json": JSON.stringify({ name: "web", private: true, type: "module", devDependencies: { "@types/node": "26.0.0", typescript: "5.9.3", vitest: "5.1.2" } }),
  "tsconfig.json": JSON.stringify({ compilerOptions: { strict: true, module: "preserve", target: "es2023", skipLibCheck: true, types: ["node"] }, include: ["src", "test"] }),
  "vitest.config.ts": 'import { appendFileSync } from "node:fs";\n\nif (process.env.FACTORY_CACHE) appendFileSync(`${process.env.FACTORY_CACHE}/runs`, `${process.argv.slice(2).filter((a) => a.endsWith(".ts")).join(" ") || "all"}\\n`);\nexport default {};\n',
  "src/days.ts": "export const days = (from: number, to: number): number => to - from + 1;\n",
  "test/days.test.ts": 'import { expect, test } from "vitest";\nimport { days } from "../src/days";\n\ntest("counts both ends", () => expect(days(1, 3)).toBe(3));\n',
  "test/known.test.ts": 'import { expect, test } from "vitest";\nimport { days } from "../src/days";\n\ntest("leaves out a holiday", () => expect(days(24, 26)).toBe(2));\n',
}, {
  1: { "src/half.ts": "export const half = (days: number): number => days / 2;\n", "test/half.test.ts": 'import { expect, test } from "vitest";\nimport { half } from "../src/half";\n\ntest("halves a day", () => expect(half(1)).toBe(0.5));\n' },
  2: { "src/days.ts": "export const days = (from: number, to: number): number => to - from;\n" },
  3: { "src/third.ts": "export {};\n" },
});
// pytest names a test's file only in the older form of its report.
const pytest = '"$HOME/venv/bin/python" -m pytest -o junit_family=xunit1 --junitxml=reports/junit.xml';
const py = repository("py", "master", "mcr.microsoft.com/devcontainers/python:3.12-trixie", {
  setup: 'test -x "$HOME/venv/bin/python" || python3 -m venv "$HOME/venv"; "$HOME/venv/bin/pip" install -q --cache-dir "$FACTORY_CACHE/pip" -r requirements.txt',
  check: '"$HOME/venv/bin/python" -m compileall -q src tests', hosts: ["pypi.org", "files.pythonhosted.org"],
  tests: [{ name: "pytest", run: `${pytest} tests`, reports: "reports/junit.xml", rerun: { run: `${pytest} {tests}`, each: "{file}" } }],
}, {
  ".gitignore": "__pycache__/\nreports/\n",
  "requirements.txt": "pytest==9.0.2\n",
  "pytest.ini": "[pytest]\npythonpath = src\n",
  "src/days.py": "def days(first, last):\n    return last - first + 1\n",
  "tests/conftest.py": 'import os\nimport pathlib\n\n\ndef pytest_sessionstart(session):\n    if "FACTORY_CACHE" in os.environ:\n        with (pathlib.Path(os.environ["FACTORY_CACHE"]) / "runs").open("a") as runs:\n            runs.write(" ".join(session.config.args) + "\\n")\n',
  "tests/test_days.py": "from days import days\n\n\ndef test_counts_both_ends():\n    assert days(1, 3) == 3\n",
  // Held, once, where the gate has master's commit checked out.
  "tests/test_known.py": 'import os\nimport pathlib\nimport subprocess\nimport time\n\nfrom days import days\n\n\ndef test_leaves_out_a_holiday():\n    cache = pathlib.Path(os.environ["FACTORY_CACHE"])\n    if subprocess.run(["git", "symbolic-ref", "--quiet", "HEAD"]).returncode != 0 and not (cache / "base.go").exists():\n        (cache / "base.held").touch()\n        while True:\n            time.sleep(1)\n    assert days(24, 26) == 2\n',
}, {
  1: { "src/half.py": "def half(days):\n    return days / 2\n", "tests/test_half.py": "from half import half\n\n\ndef test_halves_a_day():\n    assert half(1) == 0.5\n" },
  2: { "src/days.py": "def days(first, last):\n    return last - first\n" },
});
fs.writeFileSync(REPOSITORIES_FILE, JSON.stringify({ repositories: [web, py] }));

const own = (name: string, file: string) => path.join(FACTORY_HOME, "repositories", name, file);
const json = (file: string) => JSON.parse(fs.readFileSync(file, "utf8"));
const stateOf = (name: string, story: string) => (fs.existsSync(own(name, "board.json")) ? json(own(name, "board.json")).stories.find((s: { key: string }) => s.key === story) : undefined);
const runsOf = (name: string) => fs.readFileSync(own(name, "caches/runs"), "utf8").trim().split("\n");
const until = async (what: string, minutes: number, happened: () => boolean) => {
  const end = Date.now() + minutes * 60_000;
  while (!happened()) {
    assert.ok(!factory || factory.exitCode === null, `the factory ended before ${what}`);
    assert.ok(Date.now() < end, `${what}: not within ${minutes} minutes`);
    await sleep(200);
  }
};

let factory: ChildProcess | undefined;
const start = () => {
  factory = spawn(process.execPath, ["--import", "tsx", "multi/main.ts"], { cwd: HERE, env: { ...process.env, FACTORY_POLL_SECONDS: "5" }, stdio: ["ignore", "inherit", "inherit"] });
};
const stop = async (signal: NodeJS.Signals) => {
  const ended = once(factory!, "exit");
  factory!.kill(signal);
  await ended;
};
after(async () => {
  if (factory && factory.exitCode === null && factory.signalCode === null) await stop("SIGKILL");
  clear();
});

// Each goes on from the one before it.
let failed = false;
const step = (name: string, body: () => Promise<void>) =>
  test(name, async () => {
    assert.ok(!failed, "an earlier step failed");
    failed = true;
    await body();
    failed = false;
  });

step("a story of each repository is built at the same time, each in its own container and network", async () => {
  jira.add("WEB-1");
  jira.add("PY-1");
  start();
  await until("both agents work", 15, () => NAMES.every((name) => fs.existsSync(own(name, "caches/agent.held"))));
  const states = [stateOf("web", "web-WEB-1"), stateOf("py", "py-PY-1")];
  assert.deepEqual(states.map(({ state, phase }) => [state, phase]), [["running", "implement"], ["running", "implement"]]);
  for (const name of NAMES) {
    const [box, ...others] = boxesOf(name);
    assert.deepEqual(others, []);
    const { Config, HostConfig, NetworkSettings } = JSON.parse(sh("docker", "inspect", box))[0];
    assert.deepEqual([Config.Image, HostConfig.Memory, HostConfig.NanoCpus, Object.keys(NetworkSettings.Networks)], [`${PREFIX}-${name}-image`, 2 * 1024 ** 3, 1e9, [networkOf(name)]]);
  }
  for (const name of NAMES) fs.writeFileSync(own(name, "caches/agent.go"), "");
});

step("the TypeScript story reaches a branch that waits for review, its tests compared with the base branch's", async () => {
  await until("web-WEB-1 is in review", 5, () => jira.ticket("WEB-1").status === "Review" && stateOf("web", "web-WEB-1")?.state === "review");
  const { head, gates, review, peakMemoryGb } = json(own("web", "logs/web-WEB-1-report.json"));
  assert.equal(gitIn(web.checkout, "rev-parse", "agent/web-WEB-1").trim(), head);
  assert.equal(gitIn(web.checkout, "diff", "--name-only", "main...agent/web-WEB-1"), "src/half.ts\ntest/half.test.ts\n");
  assert.deepEqual(gates.map((g: { result: { summary: string } }) => g.result.summary), ["check passed; vitest: 2 passed, no new failures, 1 that main has too"]);
  assert.deepEqual([review.standing.length, review.reopened, peakMemoryGb > 0], [1, [], true]);
  // The branch, its red test again, and the same two on main.
  assert.deepEqual(runsOf("web"), ["all", "test/known.test.ts", "all", "test/known.test.ts"]);
});

step("a factory killed while the gate had the base branch checked out leaves no container, and a broken settings file stops its repository alone", async () => {
  await until("py-PY-1 is held on master", 5, () => fs.existsSync(own("py", "caches/base.held")));
  assert.equal(boxesOf("py").length, 1);
  assert.notDeepEqual(fs.readdirSync(own("py", "state/py-PY-1-sessions")), []);
  await stop("SIGKILL");
  // Sandcastle has a process beside the factory for this. The next one would share the story's folder with what is left.
  factory = undefined;
  await until("the container is gone", 1, () => boxesOf("py").length === 0);
  assert.equal(gitIn(own("py", "clone/.sandcastle/worktrees/agent-py-PY-1"), "branch", "--show-current"), "");
  const settings = gitIn(py.checkout, "show", "master:.software-factory.json");
  commit(py.checkout, "master", { ".software-factory.json": settings.replace('"hosts"', '"host"') });

  jira.add("WEB-2");
  start();
  await until("web-WEB-2 is blocked", 10, () => jira.ticket("WEB-2").labels.includes("afk-blocked") && jira.ticket("WEB-2").comments.length > 0);
  assert.match(json(path.join(FACTORY_HOME, "served.json")).repositories.find((r: { name: string }) => r.name === "py").refused, /host/);
  assert.deepEqual([jira.ticket("PY-1").status, jira.ticket("PY-1").labels], ["In Progress", ["afk", "afk-running"]]);
  fs.writeFileSync(own("py", "caches/base.go"), "");
  commit(py.checkout, "master", { ".software-factory.json": settings });
});

step("the gate catches the fault planted in the TypeScript story, and its ticket names the test", async () => {
  assert.match(jira.ticket("WEB-2").comments.at(-1)!.body, /the gate is still red after 2 repair rounds: vitest: test\/days\.test\.ts > counts both ends: .*expected 2 to be 3/);
  assert.equal(stateOf("web", "web-WEB-2").state, "blocked");
});

step("the Python story goes on where it was stopped, and is judged on its own branch", async () => {
  await until("py-PY-1 is in review", 10, () => jira.ticket("PY-1").status === "Review" && stateOf("py", "py-PY-1")?.state === "review");
  const { head, gates, timings, review } = json(own("py", "logs/py-PY-1-report.json"));
  assert.deepEqual(Object.keys(timings), ["gate-1", "review", "brief"]);
  assert.equal(gitIn(py.checkout, "rev-parse", "agent/py-PY-1").trim(), head);
  assert.equal(gitIn(py.checkout, "diff", "--name-only", "master...agent/py-PY-1"), "src/half.py\ntests/test_half.py\n");
  assert.deepEqual(gates.map((g: { result: { summary: string } }) => g.result.summary), ["check passed; pytest: 2 passed, no new failures, 1 that master has too"]);
  // What the builder left is of the run that was killed.
  assert.deepEqual([review.standing.map((p: { point: string }) => p.point), review.reopened], [["The name is short"], []]);
  assert.equal(fs.existsSync(own("py", "state/py-PY-1-sessions")), false);
  assert.match(jira.ticket("PY-1").comments[0].body, /was interrupted/);
  const [branch, base] = [["tests", "tests/test_known.py"], ["tests", "tests/test_known.py"]];
  assert.deepEqual(runsOf("py"), [...branch, "tests", ...branch, ...base]);
});

step("the gate catches the fault planted in the Python story, and its ticket names the test", async () => {
  jira.add("PY-2");
  await until("py-PY-2 is blocked", 10, () => jira.ticket("PY-2").labels.includes("afk-blocked") && jira.ticket("PY-2").comments.length > 0);
  assert.match(jira.ticket("PY-2").comments.at(-1)!.body, /the gate is still red after 2 repair rounds: pytest: tests\.test_days > test_counts_both_ends: assert 2 == 3/);
});

step("a story labelled afk-merge lands signed on a base branch that moved, main or not, after its gate ran again in a container", async () => {
  for (const [{ name, checkout, baseBranch }, runner] of [[web, "vitest"], [py, "pytest"]] as const) {
    const key = `${name.toUpperCase()}-1`;
    commit(checkout, baseBranch, { "NOTES.md": "Since then.\n" });
    jira.ticket(key).labels.push("afk-merge");
    await until(`${name}-${key} is merged`, 5, () => jira.ticket(key).comments.at(-1)!.body.includes(": merged\n"));
    assert.equal(gitIn(checkout, "log", "-1", "--format=%s", baseBranch), `Merge branch 'agent/${name}-${key}'\n`);
    assert.match(gitIn(checkout, "cat-file", "commit", baseBranch), /^gpgsig /m);
    assert.ok(jira.ticket(key).comments.at(-1)!.body.includes(`the gate ran again on the rebased branch: check passed; ${runner}: 2 passed, no new failures, 1 that ${baseBranch} has too.`), jira.ticket(key).comments.at(-1)!.body);
  }
});

step("Ctrl-C stops the factory in the middle of a story, and leaves no story's container behind", async () => {
  for (const signal of ["agent.go", "agent.held"]) fs.rmSync(own("web", `caches/${signal}`));
  jira.add("WEB-3");
  await until("web-WEB-3's agent works", 5, () => fs.existsSync(own("web", "caches/agent.held")));
  assert.equal(boxesOf("web").length, 1);
  await stop("SIGINT");
  assert.deepEqual([...NAMES.flatMap(boxesOf), fs.existsSync(path.join(FACTORY_HOME, "repositories/factory.pid"))], [false]);
});
