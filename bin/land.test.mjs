// node --test bin/land.test.mjs
// Each test lands a signed branch of a scratch repository with worktrees of its own. git is real; gradlew, jclaw.sh,
// pnpm and pgrep are stand-ins that report what the branch's own test files tell them to.

import { deepStrictEqual, match, strictEqual } from "node:assert";
import { spawnSync } from "node:child_process";
import { chmodSync, cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, rmSync,
  utimesSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { dirname, join, posix } from "node:path";
import { after, suite, test } from "node:test";
import { fileURLToPath } from "node:url";

import { LANDING_SCRIPTS, criteriaIn, run, testCases, testOf } from "./land.mjs";

const REPORT = `report() { # <file> <name> <text that says how it ends>
  more='<testcase name="[1] x = 1"/>'
  case "$3" in
    *NO_RESULT*) return 0 ;;
    *FAILS*) body='<failure message="no&#10;at line 3"/>'; failed=1 ;;
    *SKIPPED_WITH_FIX*) if grep -q fixed "$APP"; then body='<skipped/>'; more=''; else body='<failure message="the bug"/>'; failed=1; fi ;;
    *SKIPS*) body='<skipped/>'; more='' ;;
    *NEEDS_FIX*) grep -q fixed "$APP" && body='' || { body='<failure message="the bug"/>'; failed=1; } ;;
    *) body='' ;;
  esac
  printf '<testsuite name="%s"><testcase name="t()">%s</testcase>%s</testsuite>' "$2" "$body" "$more" >> "$1"
}
`;
const GRADLEW = `#!/bin/bash
echo "gradlew $*" >> "$CALLS"
mkdir -p build/test-results/test
APP=app.txt
if grep -qs NEEDS_API test/*.java && ! grep -q api app.txt; then
  echo "$PWD/test/ATest.java:3: error: cannot find symbol"; echo "> Task :compileTestJava FAILED"; exit 1
fi
if grep -qs NO_NETWORK test/*.java; then echo "Could not resolve a:b:1"; echo "> Task :compileTestJava FAILED"; exit 1; fi
${REPORT}
while [ $# -gt 0 ]; do
  if [ "$1" = --tests ]; then
    shift
    text=$(cat "test/$1.java" 2>/dev/null)
    report "build/test-results/test/TEST-$1.xml" "$1" "$text"
    case "$text" in *MOVES_MAIN*) git -C "$MAIN_CHECKOUT" commit -q --allow-empty -m "chore: another session" ;; esac
    case "$text" in *LEAVES_MAIN*) git -C "$MAIN_CHECKOUT" checkout -q -b aside ;; esac
    case "$text" in *EDITS_TREE*) echo changed >> app.txt ;; esac
  fi
  shift
done
exit \${failed:-0}
`;
const JCLAW = `#!/bin/bash
echo "jclaw.sh $*" >> "$CALLS"
[ ! -e "breaks-$1" ]
`;
const PNPM = `#!/bin/bash
echo "pnpm $*" >> "$CALLS"
mkdir -p test-report
APP=../app.txt
${REPORT}
for f in "$@"; do case "$f" in *.test.ts) report test-report/junit.xml "$f" "$(cat "$f")" ;; esac; done
exit \${failed:-0}
`;
const PGREP = `#!/bin/bash
[ -s "$BUSY" ] || exit 1
line=$(head -1 "$BUSY")
if printf '%s' "$line" | grep -qE -- "$2"; then
  [ -n "$STAYS_BUSY" ] || sed '1d' "$BUSY" > "$BUSY.next" && [ -n "$STAYS_BUSY" ] || mv "$BUSY.next" "$BUSY"
  echo "$line"; exit 0
fi
exit 1
`;
const BRANCH = "epic/JF-1/story/JF-7";
const BUG = "bug/JF-9";

// One Jira for the whole file: each ticket's description, or a status to answer with.
const TICKETS = { "JF-7": "h2. Acceptance criteria\n\n# It works.", "JF-9": "h2. Fix direction\n* Fix it." };
const jira = createServer((req, res) => {
  const key = /issue\/([A-Z]+-\d+)\?/.exec(req.url)?.[1];
  // The tests block this process for seconds, long enough for a kept connection to time out as a request reuses it.
  res.writeHead(key in TICKETS ? 200 : 404, { "Content-Type": "application/json", Connection: "close" });
  res.end(JSON.stringify({ fields: { summary: `summary of ${key}`, description: TICKETS[key] } }));
});
await new Promise((ready) => jira.listen(0, "127.0.0.1", ready));
after(() => jira.close());

const git = (cwd, ...args) => {
  const r = spawnSync("git", args, { cwd, encoding: "utf8" });
  strictEqual(r.status, 0, `git ${args.join(" ")}: ${r.stderr}`);
  return r.stdout.trim();
};
const write = (root, path, text, mode) => {
  mkdirSync(dirname(join(root, path)), { recursive: true });
  writeFileSync(join(root, path), text);
  if (mode) chmodSync(join(root, path), mode);
};
const commit = (root, message, files = {}) => {
  for (const [path, text] of Object.entries(files)) write(root, path, text);
  git(root, "add", "-A");
  git(root, "commit", "-q", "-m", message);
  return git(root, "rev-parse", "HEAD");
};

// Made once and copied for each test: the key, the signed commits and the stand-ins are the slow part of a scratch.
const TEMPLATE = realpathSync(mkdtempSync(join(tmpdir(), "land-template-")));
after(() => rmSync(TEMPLATE, { recursive: true, force: true }));
{
  const main = join(TEMPLATE, "main");
  const key = join(TEMPLATE, "key");
  spawnSync("ssh-keygen", ["-q", "-t", "ed25519", "-N", "", "-f", key]);
  write(TEMPLATE, "claude.json", JSON.stringify({ mcpServers: { "jira-confluence": { env: {
    JIRA_URL: `http://127.0.0.1:${jira.address().port}`, JIRA_PERSONAL_TOKEN: "stand-in" } } } }));
  write(TEMPLATE, "signers", `t@example.invalid ${readFileSync(`${key}.pub`, "utf8")}`);
  git(TEMPLATE, "init", "-q", "-b", "main", main);
  for (const [k, v] of Object.entries({ "user.name": "t", "user.email": "t@example.invalid", "commit.gpgsign": "true",
    "gpg.format": "ssh", "user.signingkey": key, "gpg.ssh.allowedSignersFile": join(TEMPLATE, "signers"),
    "core.hooksPath": "/dev/null" })) git(main, "config", k, v);
  write(main, "gradlew", GRADLEW, 0o755);
  write(main, "jclaw.sh", JCLAW, 0o755);
  write(TEMPLATE, "path/pnpm", PNPM, 0o755);
  write(TEMPLATE, "path/pgrep", PGREP, 0o755);
  commit(main, "feat: start", { ".gitignore": "logs/\nbuild/\ntest-report/\n", "app.txt": "a\nb\nc\nd\ne\n",
    "frontend/x": "", "util.py": "if x:\n    a()\nb()\n" });
  git(main, "tag", "-m", "v1.0.0", "v1.0.0");
  commit(main, "chore: the landing script", { "bin/land.mjs": "" });
}

async function inRepo(body) {
  const scratch = realpathSync(mkdtempSync(join(tmpdir(), "land-")));
  try {
    const main = join(scratch, "main");
    const tree = join(scratch, "tree");
    cpSync(join(TEMPLATE, "main"), main, { recursive: true });
    git(main, "worktree", "add", "-q", "-b", BRANCH, tree);

    const calls = join(scratch, "calls");
    const said = [];
    const env = { ...process.env, PATH: `${join(TEMPLATE, "path")}:${process.env.PATH}`, CALLS: calls,
      BUSY: join(scratch, "busy"), MAIN_CHECKOUT: main,
      JCLAW_CLAUDE_JSON: join(TEMPLATE, "claude.json") };
    // node --test in a test's child would otherwise report to this process instead of running its file.
    delete env.NODE_TEST_CONTEXT;
    const limits = { pollMs: 5, waitMs: 60_000 };
    const options = () => ({ cwd: main, env, self: join(main, "bin", "land.mjs"), say: (line) => said.push(line), ...limits });
    const land = (...args) => run(args, options());
    land.with = (more, ...args) => run(args, { ...options(), ...more });
    const records = join(main, ".git", "landing");
    const evidence = (key, criteria = [{ criterion: "It works.", tests: [], unverified: "a test" }]) => {
      write(records, `evidence/${key}.json`, JSON.stringify({ key, criteria }));
    };
    evidence("JF-7");
    await body({ scratch, records, evidence, main, tree, git, write, commit, land, limits, env, said,
      calls: () => (existsSync(calls) ? readFileSync(calls, "utf8").trim().split("\n") : []),
      head: () => git(main, "rev-parse", "main"),
      landed: () => {
        const dir = join(records, "landed");
        return existsSync(dir) ? readdirSync(dir).map((f) => JSON.parse(readFileSync(join(dir, f), "utf8"))) : [];
      } });
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
}

const refusal = ({ code, lines }) => {
  strictEqual(code, 1, lines.join("\n"));
  return lines.join("\n");
};

// Most of a test is git and process starts, so four run at a time.
suite("landing", { concurrency: 4 }, () => {
test("a reviewed branch lands: its changed and named tests and both checks run, main moves to it, a record stays",
  () => inRepo(async ({ tree, commit, land, calls, head, landed }) => {
    const base = head();
    const tip = commit(tree, "feat: x (JF-7)", { "test/NewTest.java": "class NewTest {}", "frontend/test/a.test.ts": "",
      "bin/x.test.mjs": 'import { test } from "node:test"; test("t", () => {});' });
    strictEqual((await land("reviewed", BRANCH, "--by", "a reviewer")).code, 0);

    const { code, lines } = await land("land", BRANCH, "--tests", "OtherTest");

    deepStrictEqual({ code, lines }, { code: 0, lines: [
      `JF-7: main is at ${tip}.`,
      "Reviewed by a reviewer.",
      "Tests: bin/x.test.mjs (1 passed), frontend/test/a.test.ts (2 passed), OtherTest (2 passed), NewTest (2 passed).",
      `Then: git worktree remove ${tree} && git branch -d ${BRANCH}, and move JF-7 to Review with a comment holding what `
        + "node bin/land.mjs show JF-7 prints."] });
    strictEqual(head(), tip);
    deepStrictEqual(calls(), ["jclaw.sh check", "pnpm exec vitest run test/a.test.ts",
      "gradlew test --rerun --tests OtherTest --tests NewTest", "jclaw.sh check-arch"]);
    const [{ at, review, ...record }] = landed();
    strictEqual(Number.isNaN(Date.parse(at)), false);
    deepStrictEqual({ by: review.by, tip: review.tip }, { by: "a reviewer", tip });
    deepStrictEqual(record, { key: "JF-7", branch: BRANCH, base, tip, commits: [tip], checks: ["check", "check-arch"],
      criteria: [{ criterion: "It works.", tests: [], unverified: "a test" }],
      tests: [["bin/x.test.mjs", 1], ["frontend/test/a.test.ts", 2], ["OtherTest", 2], ["NewTest", 2]].map(
        ([name, passed]) => ({ name, passed, skipped: 0 })) });
  }));

test("code changed after the review is refused, a whitespace-only change included, and delta shows it",
  () => inRepo(async ({ tree, commit, land, calls, head }) => {
    const base = head();
    commit(tree, "feat: x (JF-7)", { "app.txt": "a\nB\nc\nd\ne\n" });
    await land("reviewed", BRANCH, "--by", "a reviewer");
    commit(tree, "fix: tidy (JF-7)", { "util.py": "if x:\n    a()\n    b()\n" });

    const text = refusal(await land("land", BRANCH));
    match(text, /changed after the review by a reviewer: node bin\/land\.mjs delta epic\/JF-1\/story\/JF-7 shows how/);
    match(refusal(await land("land", BRANCH, "--unreviewed", "in a hurry")), /changed after the review/);
    const shown = refusal(await land("delta", BRANCH));
    match(shown, /^-b\(\)$/m);
    match(shown, /^\+ {4}b\(\)$/m);
    strictEqual(shown.includes("app.txt"), false);
    strictEqual(head(), base);
    deepStrictEqual(calls(), []);

    await land("reviewed", BRANCH, "--by", "a second look");
    strictEqual((await land("land", BRANCH)).code, 0);
  }));

test("a clean rebase keeps the review, and one that resolved a conflict does not",
  () => inRepo(async ({ main, tree, git, commit, land }) => {
    commit(tree, "feat: x (JF-7)", { "app.txt": "a\nB\nc\nd\ne\n" });
    await land("reviewed", BRANCH, "--by", "a reviewer");
    commit(main, "feat: elsewhere", { "app.txt": "a\nb\nc\nd\nE\n" });
    match(refusal(await land("land", BRANCH)), /is not rebased onto main: run git rebase main in /);
    git(tree, "rebase", "-q", "main");
    deepStrictEqual(await land("delta", BRANCH),
      { code: 0, lines: ["JF-7: nothing changed since the review by a reviewer."] });

    commit(main, "feat: same line", { "app.txt": "a\nother\nc\nd\nE\n" });
    spawnSync("git", ["rebase", "main"], { cwd: tree });
    writeFileSync(join(tree, "app.txt"), "a\nresolved\nc\nd\nE\n");
    git(tree, "add", "app.txt");
    git(tree, "-c", "core.editor=true", "rebase", "--continue");
    match(refusal(await land("land", BRANCH)), /changed after the review/);
    match(refusal(await land("delta", BRANCH)), /^\+resolved$/m);
  }));

test("a ticket no review covers lands only with a stated reason, which its record keeps",
  () => inRepo(async ({ tree, commit, land, head, landed }) => {
    const tip = commit(tree, "docs: x (JF-7)", { "note.md": "x" });
    match(refusal(await land("land", BRANCH)), /has no recorded review/);
    strictEqual((await land("land", BRANCH, "--unreviewed", "")).code, 2);
    const { code, lines } = await land("land", BRANCH, "--unreviewed", "a typo in a note");
    strictEqual(code, 0);
    deepStrictEqual(lines.slice(1, 3), ["Unreviewed: a typo in a note", "Tests: none changed and none named."]);
    strictEqual(head(), tip);
    strictEqual(landed()[0].unreviewed, "a typo in a note");
    strictEqual("review" in landed()[0], false);
  }));

test("a failing test, one that produced no result, or a failing check leaves main where it was", async (t) => {
  for (const [name, files, args, expected] of [
    ["a changed test that fails", { "test/ATest.java": "FAILS" }, [], /^tests failed: ATest\. Log: .*land-gradle\.log$/],
    ["a named test with no result", { "note.md": "x" }, ["--tests", "GoneTest"], null],
    ["a changed test with no result", { "test/ATest.java": "NO_RESULT" }, [], /^ATest produced no result/],
    ["a frontend test that fails", { "frontend/test/a.test.ts": "FAILS" }, [], /^tests failed: frontend\/test\/a\.test\.ts\./],
    ["a frontend test with no result", { "frontend/test/a.test.ts": "NO_RESULT" }, [], /^frontend\/test\/a\.test\.ts produced no/],
    ["a node file with no test", { "bin/x.test.mjs": "" }, [], /^bin\/x\.test\.mjs produced no result/],
    ["a node test that fails", { "bin/x.test.mjs": 'import { test } from "node:test"; test("t", () => { throw 1; });' }, [],
      /^tests failed: bin\/x\.test\.mjs\./],
    ["check", { "breaks-check": "" }, [], /^\.\/jclaw\.sh check failed\. Log: .*land-check\.log$/],
    ["check-arch", { "breaks-check-arch": "" }, [], /^\.\/jclaw\.sh check-arch failed\. Log: .*land-check-arch\.log$/],
  ]) {
    await t.test(name, () => inRepo(async ({ tree, commit, land, head, landed, write }) => {
      const base = head();
      if (!expected) write(tree, "test/GoneTest.java", "NO_RESULT");
      commit(tree, "feat: x (JF-7)", files);
      match(refusal(await land("land", BRANCH, "--unreviewed", "a test", ...args)), expected ?? /^GoneTest produced no result/);
      strictEqual(head(), base);
      deepStrictEqual(landed(), []);
    }));
  }
});

test("a report an earlier run left is not taken for this run's result",
  () => inRepo(async ({ tree, commit, land, write }) => {
    commit(tree, "feat: x (JF-7)", { "test/ATest.java": "NO_RESULT" });
    write(tree, "build/test-results/test/TEST-ATest.xml", '<testsuite name="ATest"><testcase name="t"/></testsuite>');
    match(refusal(await land("land", BRANCH, "--unreviewed", "a test")), /^ATest produced no result/);
  }));

test("a class whose tests were all skipped lands and is named as proving nothing; an abstract base is not run",
  () => inRepo(async ({ tree, commit, land, calls }) => {
    commit(tree, "feat: x (JF-7)", { "test/LiveTest.java": "class LiveTest { abstract class Part {} } // SKIPS",
      "test/BaseUnitTest.java": "public abstract class BaseUnitTest {}" });
    const { code, lines } = await land("land", BRANCH, "--unreviewed", "a test");
    strictEqual(code, 0);
    strictEqual(lines[2], "Tests: LiveTest (0 passed, 1 skipped).");
    strictEqual(lines[3], "Every test was skipped in LiveTest: that proves nothing.");
    strictEqual(calls().includes("gradlew test --rerun --tests LiveTest"), true);
  }));

test("a dirty worktree, an unsigned commit and another committer's are refused before anything runs", async (t) => {
  await t.test("dirty", () => inRepo(async ({ tree, commit, land, write, calls }) => {
    commit(tree, "feat: x (JF-7)", { "note.md": "x" });
    write(tree, "left.txt", "");
    match(refusal(await land("land", BRANCH, "--unreviewed", "a test")), /holds uncommitted changes:\n\?\? left\.txt$/);
    match(refusal(await land("reviewed", BRANCH, "--by", "a reviewer")), /holds uncommitted changes/);
    deepStrictEqual(calls(), []);
  }));
  await t.test("unsigned", () => inRepo(async ({ tree, git, land, calls }) => {
    git(tree, "commit", "-q", "--allow-empty", "--no-gpg-sign", "-m", "feat: unsigned (JF-7)");
    match(refusal(await land("land", BRANCH, "--unreviewed", "a test")), /not signed by .*\n[0-9a-f]+ feat: unsigned \(JF-7\)$/);
    deepStrictEqual(calls(), []);
  }));
  await t.test("another committer", () => inRepo(async ({ tree, git, land, calls }) => {
    git(tree, "-c", "user.email=other@example.invalid", "commit", "-q", "--allow-empty", "-m", "feat: other (JF-7)");
    match(refusal(await land("land", BRANCH, "--unreviewed", "a test")), /not signed by .*\n[0-9a-f]+ feat: other \(JF-7\)$/);
    deepStrictEqual(calls(), []);
  }));
});

test("a main that moved, or a worktree that changed, while the tests ran is refused", async (t) => {
  for (const [directive, expected] of [["MOVES_MAIN", /^main moved while the tests ran/],
    ["LEAVES_MAIN", /^the main checkout is on aside, not main\.$/],
    ["EDITS_TREE", /holds uncommitted changes:\n M app\.txt$/]]) {
    await t.test(directive, () => inRepo(async ({ main, tree, commit, land }) => {
      commit(tree, "feat: x (JF-7)", { "test/ATest.java": directive });
      match(refusal(await land("land", BRANCH, "--unreviewed", "a test")), expected);
      strictEqual(existsSync(join(main, "test/ATest.java")), false);
    }));
  }
});

test("another session's uncommitted edit stops only a branch that changes the same file",
  () => inRepo(async ({ main, tree, commit, land, write, calls }) => {
    commit(tree, "feat: x (JF-7)", { "app.txt": "z\n" });
    write(main, "app.txt", "theirs\n");
    match(refusal(await land("land", BRANCH, "--unreviewed", "a test")), /stop and ask the operator\.\napp\.txt$/);
    deepStrictEqual(calls(), []);
    write(main, "app.txt", "a\nb\nc\nd\ne\n");
    commit(tree, "feat: y (JF-7)", { "certs.env": "ours\n", ".gitignore": "logs/\nbuild/\ntest-report/\n#\n" });
    write(main, "certs.env", "theirs, ignored\n");
    write(main, ".git/info/exclude", "certs.env\n");
    match(refusal(await land("land", BRANCH, "--unreviewed", "a test")), /stop and ask the operator\.\ncerts\.env$/);
    rmSync(join(main, "certs.env"));
    write(main, "util.py", "theirs\n");
    strictEqual((await land("land", BRANCH, "--unreviewed", "a test")).code, 0);
    strictEqual(readFileSync(join(main, "util.py"), "utf8"), "theirs\n");
  }));

test("the tests wait for a full suite and for the pre-push hook, not for a narrowed run, and give up on one that stays",
  () => inRepo(async ({ scratch, tree, commit, land, limits, said, env, calls }) => {
    commit(tree, "feat: x (JF-7)", { "note.md": "x" });
    const wrapper = "1 java -jar /r/gradle/wrapper/gradle-wrapper.jar test --rerun";
    writeFileSync(join(scratch, "busy"), `${wrapper}\n2 bash .githooks/pre-push origin\n`);
    env.STAYS_BUSY = "1";
    limits.waitMs = 20;
    const { code, lines } = await land("land", BRANCH, "--unreviewed", "a test");
    limits.waitMs = 60_000;
    deepStrictEqual({ code, lines }, { code: 2,
      lines: ["a full test suite is still running, so the tests were not started. Try again once it ends."] });
    deepStrictEqual(calls(), []);

    env.STAYS_BUSY = "";
    said.length = 0;
    strictEqual((await land("land", BRANCH, "--unreviewed", "a test")).code, 0);
    deepStrictEqual(said.slice(0, 2), ["waiting for a full test suite to end", "waiting for /deploy's pre-push hook to end"]);
  }));

test("a narrowed run in another checkout holds nothing up", () => inRepo(async ({ scratch, tree, commit, land, said, env }) => {
  commit(tree, "feat: x (JF-7)", { "note.md": "x" });
  writeFileSync(join(scratch, "busy"), "1 java -jar /r/gradle/wrapper/gradle-wrapper.jar test --rerun --tests ATest\n");
  env.STAYS_BUSY = "1";
  strictEqual((await land("land", BRANCH, "--unreviewed", "a test")).code, 0);
  strictEqual(said[0], "check: ./jclaw.sh check");
}));

test("audit lists what landed past the script, unreviewed or unverified, and not what came before it or names no ticket",
  () => inRepo(async ({ main, tree, git, commit, land, evidence }) => {
    deepStrictEqual(await land("audit"), { code: 0,
      lines: ["Every ticket's commit on main since v1.0.0 landed through bin/land.mjs, reviewed and verified, "
        + "and no rule was loosened."] });
    commit(tree, "feat: x (JF-7)", { "test/ATest.java": "" });
    evidence("JF-7", [{ criterion: "It works.", tests: ["ATest"] }]);
    await land("reviewed", BRANCH, "--by", "a reviewer");
    strictEqual((await land("land", BRANCH)).code, 0);
    commit(main, "chore: no ticket", { "a.md": "" });
    strictEqual((await land("audit")).code, 0);

    git(tree, "rebase", "-q", "main");
    commit(tree, "fix: more (JF-7)", { "note.md": "y" });
    evidence("JF-7");
    strictEqual((await land("land", BRANCH, "--unreviewed", "a typo")).code, 0);
    const direct = commit(main, "fix: straight on main (JF-8)", { "b.md": "" });
    const merged = (branch) => {
      git(tree, "checkout", "-q", "--detach", "main");
      git(tree, "commit", "-q", "--allow-empty", "-m", "feat: aside");
      git(main, "merge", "-q", "--no-ff", "-m", `Merge branch '${branch}'`, git(tree, "rev-parse", "HEAD"));
      return git(main, "rev-parse", "--short=9", "HEAD");
    };
    merged("agent/JF-5");
    const past = merged("bug/JF-6");
    deepStrictEqual(await land("audit"), { code: 1, lines: ["JF-7 landed unreviewed: a typo",
      'JF-7 landed with a criterion unverified: "It works.": a test',
      `${direct.slice(0, 9)} landed without bin/land.mjs: fix: straight on main (JF-8)`,
      `${past} landed without bin/land.mjs: Merge branch 'bug/JF-6'`] });
    strictEqual((await land("audit", "main")).code, 0);
  }));

test("criteria prints the ticket's own, or its summary when it lists none", () => inRepo(async ({ land, said, env }) => {
  const printed = async (key) => JSON.parse((await land("criteria", key)).lines.join("\n"));
  deepStrictEqual(await printed("JF-7"), { key: "JF-7", criteria: [{ criterion: "It works.", tests: [], unverified: "" }] });
  deepStrictEqual(said, []);
  deepStrictEqual(await printed("JF-9"),
    { key: "JF-9", criteria: [{ criterion: "summary of JF-9", tests: [], unverified: "" }] });
  deepStrictEqual(said, ["JF-9 lists no criteria in Jira: its summary stands for them, or write your own."]);
  deepStrictEqual(await land("criteria", "JF-404"), { code: 2, lines: ["Jira answered 404 for JF-404."] });
  env.JCLAW_CLAUDE_JSON = "/nowhere.json";
  deepStrictEqual(await land("criteria", "JF-7"), { code: 2, lines: ["no Jira address and token in /nowhere.json."] });
}));

test("evidence is refused with every fault it holds, and recorded once it has none",
  () => inRepo(async ({ scratch, records, tree, commit, write, land }) => {
    commit(tree, "feat: x (JF-7)", { "note.md": "x" });
    rmSync(join(records, "evidence"), { recursive: true });
    const record = (content) => {
      write(scratch, "evidence.json", typeof content === "string" ? content : JSON.stringify(content));
      return land("evidence", BRANCH, join(scratch, "evidence.json"));
    };
    strictEqual((await record("{")).code, 2);
    match(refusal(await record({ key: "JF-8", criteria: [] })), /is evidence for JF-8, not for JF-7\.$/);
    strictEqual(refusal(await record({ key: "JF-7", criteria: [] })), "it lists no criteria.");
    strictEqual(refusal(await record({ key: "JF-7", criteria: [null, { criterion: "A" }, { criterion: "B", tests: ["the docs"] },
      { criterion: "C", tests: "ATest" }, { criterion: "D", unverified: " " }, { criterion: "E", unverified: true }] })), [
      "entry 1 has no criterion.",
      '"A" names no test and no reason it is unverified.',
      '"B": the docs is no Java test class, frontend/test/ file or *.test.mjs file.',
      '"C": tests is not a list.',
      '"D" names no test and no reason it is unverified.',
      '"E": unverified is not a text.'].join("\n"));
    strictEqual(existsSync(join(records, "evidence")), false);

    deepStrictEqual(await record({ key: "JF-7", criteria: [{ criterion: "It  works.", tests: ["ATest#t", "bin/x.test.mjs"] },
      { criterion: "It looks right.", tests: [], unverified: "needs a live channel" }] }),
      { code: 0, lines: ["JF-7: evidence for 2 criteria recorded, 1 of them unverified."] });
    const { at, ...recorded } = JSON.parse(readFileSync(join(records, "evidence", "JF-7.json"), "utf8"));
    strictEqual(Number.isNaN(Date.parse(at)), false);
    deepStrictEqual(recorded, { key: "JF-7", criteria: [{ criterion: "It works.", tests: ["ATest#t", "bin/x.test.mjs"] },
      { criterion: "It looks right.", tests: [], unverified: "needs a live channel" }] });
  }));

test("a landing without evidence, or whose evidence leaves out one of the ticket's criteria, is refused before anything runs",
  () => inRepo(async ({ records, tree, commit, land, evidence, calls }) => {
    commit(tree, "feat: x (JF-7)", { "note.md": "x" });
    evidence("JF-7", [{ criterion: "Something else.", tests: [], unverified: "a test" }]);
    strictEqual(refusal(await land("land", BRANCH, "--unreviewed", "a test")),
      "the evidence leaves out criteria JF-7 lists in Jira:\nIt works.");
    rmSync(join(records, "evidence"), { recursive: true });
    match(refusal(await land("land", BRANCH, "--unreviewed", "a test")),
      /^JF-7 has no recorded evidence: node bin\/land\.mjs criteria JF-7 > <file\.json> lists its criteria\./);
    deepStrictEqual(calls(), []);
  }));

test("when Jira cannot be read the landing goes on, and its record says the criteria were not compared",
  () => inRepo(async ({ tree, commit, land, evidence, landed, env, said }) => {
    commit(tree, "feat: x (JF-7)", { "note.md": "x" });
    evidence("JF-7", [{ criterion: "Something else.", tests: [], unverified: "a test" }]);
    env.JCLAW_CLAUDE_JSON = "/nowhere.json";
    strictEqual((await land("land", BRANCH, "--unreviewed", "a test")).code, 0);
    strictEqual(landed()[0].notCompared, "no Jira address and token in /nowhere.json");
    strictEqual(said[0], "the criteria were not compared with the ticket's: no Jira address and token in /nowhere.json");
    strictEqual((await land("audit")).lines.includes(
      "JF-7 landed with its criteria not compared with Jira's: no Jira address and token in /nowhere.json"), true);
  }));

test("a test the evidence names runs unasked, and its criterion stands only on a case of it that passed", async (t) => {
  const proof = (...tests) => [{ criterion: "It works.", tests }];
  await t.test("passed", () => inRepo(async ({ tree, commit, land, evidence, landed, calls }) => {
    commit(tree, "feat: x (JF-7)", { "bin/x.test.mjs": 'import { test } from "node:test"; test("a > b", () => {});' });
    evidence("JF-7", proof("ATest#t", "ATest", "bin/x.test.mjs#a > b"));
    strictEqual((await land("land", BRANCH, "--unreviewed", "a test")).code, 0);
    deepStrictEqual(landed()[0].criteria, [{ criterion: "It works.", tests: [{ reference: "ATest#t", passed: 1 },
      { reference: "ATest", passed: 2 }, { reference: "bin/x.test.mjs#a > b", passed: 1 }] }]);
    strictEqual(calls().includes("gradlew test --rerun --tests ATest"), true);
  }));
  for (const [name, text, reference, expected] of [
    ["a case that does not exist", "", "ATest#gone", /\nATest#gone: ATest ran no such case\. A parameterized test reports /],
    ["a skipped case", "SKIPS", "ATest#t", /\nATest#t: every case was skipped, so it proves nothing\.$/],
    ["a failed test", "FAILS", "ATest#t", /^tests failed: ATest\./],
    ["a test that did not run", "NO_RESULT", "ATest", /^ATest produced no result/],
  ]) {
    await t.test(name, () => inRepo(async ({ tree, commit, land, evidence, head, landed }) => {
      const base = head();
      commit(tree, "feat: x (JF-7)", { "test/ATest.java": text });
      evidence("JF-7", proof(reference));
      match(refusal(await land("land", BRANCH, "--unreviewed", "a test")), expected);
      strictEqual(head(), base);
      deepStrictEqual(landed(), []);
    }));
  }
});

const inBug = (body) => inRepo(async (repo) => {
  const tree = join(repo.scratch, "bug");
  git(repo.main, "worktree", "add", "-q", "-b", BUG, tree);
  repo.evidence("JF-9");
  await body({ ...repo, tree });
});

test("a bug's failing run is its own tests over the code from before the fix, in a worktree that is gone afterwards",
  () => inBug(async ({ main, records, tree, commit, git, land, calls, head }) => {
    commit(main, "test: old", { "test/OldTest.java": "", "test/Helper.java": "old",
      "test/GoneTest.java": "NEEDS_API, so it breaks the compile if it is left there" });
    git(tree, "rebase", "-q", "main");
    const base = head();
    git(tree, "rm", "-q", "test/GoneTest.java");
    const tip = commit(tree, "fix: x (JF-9)", { "app.txt": "fixed\n", "test/ATest.java": "NEEDS_FIX", "test/Helper.java": "new",
      "test/OldTest.java": "still passes", "frontend/test/a.test.ts": "NEEDS_FIX",
      "bin/x.mjs": "export const x = 1;", "bin/x.test.mjs": 'import { x } from "./x.mjs"; import { test } from "node:test"; test("x", () => x);' });

    deepStrictEqual(await land("red", BUG), { code: 0, lines: [
      `JF-9: failing run recorded over ${base.slice(0, 9)}, the code from before the fix.`,
      "bin/x.test.mjs did not load: test failed", "frontend/test/a.test.ts failed: t(): the bug",
      "ATest failed: t(): the bug", "OldTest passed"] });
    const { at, ...run } = JSON.parse(readFileSync(join(records, "red", "JF-9.json"), "utf8"));
    strictEqual(Number.isNaN(Date.parse(at)), false);
    const shown = [{ name: "t()", message: "the bug" }];
    strictEqual(run.tests[0].cases.length, 1);
    run.tests[0].cases = [];
    deepStrictEqual(run, { key: "JF-9", branch: BUG, tip, base, tests: [
      { name: "bin/x.test.mjs", how: "did not load", cases: [] },
      { name: "frontend/test/a.test.ts", how: "failed", cases: shown },
      { name: "ATest", how: "failed", cases: shown }, { name: "OldTest", how: "passed", cases: [] }] });
    deepStrictEqual(calls(), ["pnpm install --frozen-lockfile", "pnpm exec vitest run test/a.test.ts",
      "gradlew test --rerun --tests ATest --tests OldTest"]);
    strictEqual(git(main, "worktree", "list").includes("red-JF-9"), false);
    strictEqual(existsSync(join(main, ".claude", "worktrees", "red-JF-9")), false);
    strictEqual(head(), base);
  }));

test("a test that does not compile over the old code is recorded as that", () => inBug(async ({ tree, commit, land }) => {
  commit(tree, "fix: x (JF-9)", { "app.txt": "api\n", "test/ATest.java": "NEEDS_API" });
  deepStrictEqual((await land("red", BUG)).lines.slice(1), ["ATest did not compile: ATest.java:3: cannot find symbol"]);
}));

test("two runs for one ticket at once: the second is refused and leaves the first one's worktree alone",
  () => inBug(async ({ main, tree, commit, land, git }) => {
    commit(tree, "fix: x (JF-9)", { "app.txt": "fixed\n", "test/ATest.java": "NEEDS_FIX" });
    const first = join(main, ".claude", "worktrees", "red-JF-9");
    git(main, "worktree", "add", "-q", "--detach", first, "main");
    match(refusal(await land("red", BUG)), /red-JF-9 belongs to a run still going or to an interrupted one/);
    strictEqual(existsSync(join(first, "app.txt")), true);
  }));

test("a run in which every test passes, none ran or the branch changes none is no failing run", async (t) => {
  for (const [name, files, expected] of [
    ["all pass", { "test/ATest.java": "" }, /^no test fails over the code from before the fix, .*: ATest passed\.$/],
    ["all skipped", { "test/ATest.java": "SKIPS" }, /^no test fails over .*: ATest was skipped\.$/],
    ["the build broke elsewhere", { "test/ATest.java": "NO_NETWORK" }, /^ATest did not run over the code from before the fix/],
    ["none ran", { "test/ATest.java": "NO_RESULT" }, /^ATest did not run over the code from before the fix: .*land-red-gradle\.log$/],
    ["no test", { "app.txt": "fixed\n" }, /^bug\/JF-9 changes no test this can run: name one with --tests/],
  ]) {
    await t.test(name, () => inBug(async ({ main, records, tree, commit, git, land }) => {
      commit(tree, "fix: x (JF-9)", files);
      match(refusal(await land("red", BUG)), expected);
      strictEqual(existsSync(join(records, "red")), false);
      strictEqual(git(main, "worktree", "list").includes("red-JF-9"), false);
    }));
  }
});

test("a bug lands on a failing run of the tests it lands with, or on a stated reason; other tickets need neither",
  () => inBug(async ({ main, tree, commit, git, land, evidence, landed, calls }) => {
    commit(tree, "fix: x (JF-9)", { "app.txt": "fixed\n", "test/ATest.java": "NEEDS_FIX" });
    const go = (...args) => land("land", BUG, "--unreviewed", "a test", ...args);
    match(refusal(await go()), /^JF-9 is a bug with no recorded failing run: node bin\/land\.mjs red bug\/JF-9 runs its tests/);
    deepStrictEqual(calls(), []);
    strictEqual((await land("red", BUG)).code, 0);
    commit(tree, "test: more (JF-9)", { "test/ATest.java": "NEEDS_FIX and more" });
    match(refusal(await go()), /^JF-9 is a bug whose tests changed after its failing run: node bin\/land\.mjs red bug\/JF-9 runs/);
    strictEqual((await land("red", BUG)).code, 0);

    commit(tree, "fix: the app alone (JF-9)", { "app.txt": "fixed again\n" });
    commit(main, "chore: elsewhere", { "z.md": "" });
    git(tree, "rebase", "-q", "main");
    strictEqual((await go()).code, 0);
    deepStrictEqual(landed()[0].red.tests, [{ name: "ATest", how: "failed", cases: [{ name: "t()", message: "the bug" }] }]);

    commit(tree, "fix: a second try (JF-9)", { "app.txt": "fixed once more\n" });
    evidence("JF-9");
    match(refusal(await go()), /no recorded failing run/);
    strictEqual((await go("--no-red", "only on a real phone")).code, 0);
    strictEqual(landed().find((l) => l.noRed)?.noRed, "only on a real phone");
    strictEqual((await land("audit")).lines.includes("JF-9 landed with no failing run: only on a real phone"), true);
  }));

test("a test that failed before the fix has to pass with it, one the branch does not change included",
  () => inBug(async ({ main, tree, commit, git, land, head }) => {
    commit(main, "test: always red", { "test/OldTest.java": "FAILS" });
    git(tree, "rebase", "-q", "main");
    const base = head();
    commit(tree, "fix: x (JF-9)", { "app.txt": "fixed\n" });
    deepStrictEqual((await land("red", BUG, "--tests", "OldTest")).lines.slice(1), ["OldTest failed: t(): no"]);
    match(refusal(await land("land", BUG, "--unreviewed", "a test")), /^tests failed: OldTest\. Log: /);
    strictEqual(head(), base);

    const other = commit(tree, "fix: y (JF-9)", { "test/ATest.java": "SKIPPED_WITH_FIX" });
    deepStrictEqual((await land("red", BUG)).lines.slice(1), ["ATest failed: t(): the bug"]);
    strictEqual(refusal(await land("land", BUG, "--unreviewed", "a test")),
      "ATest failed before the fix and was skipped with it, so nothing shows the bug is gone.");
    strictEqual(git(tree, "rev-parse", "HEAD"), other);
    strictEqual(head(), base);
  }));

test("a bug whose rewritten test no longer shows it lands on a stated reason", () => inBug(async ({ tree, commit, land, landed }) => {
  commit(tree, "fix: x (JF-9)", { "app.txt": "fixed\n", "test/ATest.java": "NEEDS_FIX" });
  await land("red", BUG);
  commit(tree, "test: rewritten (JF-9)", { "test/ATest.java": "" });
  match(refusal(await land("red", BUG)), /^no test fails/);
  strictEqual((await land("land", BUG, "--unreviewed", "a test", "--no-red", "only on a real phone")).code, 0);
  deepStrictEqual({ noRed: landed()[0].noRed, red: landed()[0].red }, { noRed: "only on a real phone", red: undefined });
}));

test("a configuration that is not JSON is named without the text around the fault, which may be a token",
  () => inRepo(async ({ scratch, land, env }) => {
    env.JCLAW_CLAUDE_JSON = join(scratch, "claude.json");
    writeFileSync(env.JCLAW_CLAUDE_JSON, '{"JIRA_PERSONAL_TOKEN": "stand-in" oops}');
    deepStrictEqual(await land("criteria", "JF-7"),
      { code: 2, lines: [`${env.JCLAW_CLAUDE_JSON} could not be read as JSON.`] });
  }));

test("a node test is named by its own name, whether or not it has subtests", () => inRepo(async ({ tree, commit, land, evidence, landed }) => {
  commit(tree, "feat: x (JF-7)", { "bin/x.test.mjs": `import { suite, test } from "node:test";
    suite("all", () => { test("whole", async (t) => { await t.test("one", () => {}); await t.test("two", () => {}); }); test("plain", () => {}); });` });
  evidence("JF-7", [{ criterion: "It works.", tests: ["bin/x.test.mjs#whole", "bin/x.test.mjs#one", "bin/x.test.mjs#plain"] }]);
  strictEqual((await land("land", BRANCH, "--unreviewed", "a test")).code, 0);
  deepStrictEqual(landed()[0].criteria[0].tests.map((t) => t.passed), [2, 1, 1]);
}));

test("a landing uses up its review and evidence, so the ticket's next branch needs its own",
  () => inRepo(async ({ tree, commit, land, evidence }) => {
    commit(tree, "feat: x (JF-7)", { "note.md": "x" });
    await land("reviewed", BRANCH, "--by", "a reviewer");
    strictEqual((await land("land", BRANCH)).code, 0);
    commit(tree, "feat: y (JF-7)", { "note.md": "y" });
    match(refusal(await land("land", BRANCH)), /^JF-7 has no recorded review/);
    match(refusal(await land("land", BRANCH, "--unreviewed", "a test")), /^JF-7 has no recorded evidence/);
    evidence("JF-7");
    strictEqual((await land("land", BRANCH, "--unreviewed", "a test")).code, 0);
  }));

test("show prints the latest landing as a Jira comment", () => inBug(async ({ tree, commit, land, evidence }) => {
  strictEqual(refusal(await land("show", "JF-9")), "JF-9 has no landing record.");
  const tip = commit(tree, "fix: x (JF-9)", { "app.txt": "fixed\n", "test/ATest.java": "NEEDS_FIX" });
  evidence("JF-9", [{ criterion: "It is fixed.", tests: ["ATest#t", "BTest"] },
    { criterion: "It looks right.", tests: ["ATest"], unverified: "on a phone" }]);
  await land("red", BUG);
  await land("reviewed", BUG, "--by", "a reviewer");
  strictEqual((await land("land", BUG)).code, 0);
  deepStrictEqual(await land("show", "JF-9"), { code: 0, lines: [
    `Landed on main at ${tip}. Reviewed by a reviewer.`, "",
    "h3. Acceptance criteria",
    "# It is fixed. — {{ATest#t}}, 1 passed; {{BTest}}, 2 passed",
    "# It looks right. — {{ATest}}, 2 passed; *unverified*: on a phone", "",
    "The ticket lists no criteria: these are the ones its implementer wrote.", "",
    "h3. Failing run before the fix", "* {{ATest}} failed: t(): the bug", "",
    "h3. Run on the commit that landed", "* {{ATest}} (2 passed)", "* {{BTest}} (2 passed)",
    "* {noformat}./jclaw.sh check{noformat}", "* {noformat}./jclaw.sh check-arch{noformat}"] });
}));

const GUARD = { "bin/policy-guard.mjs": "looser\u001b[2K\u202e\tend" };
const answering = (...answers) => {
  const asked = [];
  return { asked, ask: async (question) => { asked.push(question); return answers.shift(); } };
};

test("a branch that changes the rules agents work under lands only once the operator approves it, which its record keeps",
  () => inRepo(async ({ main, tree, git, commit, land, calls, head, landed, records }) => {
    commit(main, "chore: a store", { "archunit_store/spawners": "" });
    git(tree, "rebase", "-q", "main");
    const base = head();
    const tip = commit(tree, "feat: x (JF-7)", { ...GUARD, "archunit_store/spawners": "One\nTwo\n" });
    const go = () => land("land", BRANCH, "--unreviewed", "a test");
    strictEqual(refusal(await go()), `${BRANCH} changes the rules agents work under, so it waits for the operator, who runs `
      + `node bin/land.mjs approve ${BRANCH} in their own terminal:\narchunit_store/spawners: freezes another exception: One\n`
      + "archunit_store/spawners: freezes another exception: Two\nbin/policy-guard.mjs: the policy guard");
    deepStrictEqual(calls(), []);
    match(refusal(await land("approve", BRANCH)), /^approve asks its question in a terminal/);

    const { asked, ask } = answering("yes", "JF-7");
    strictEqual(refusal(await land.with({ ask }, "approve", BRANCH)), "JF-7 is not approved.");
    strictEqual(existsSync(join(records, "approvals")), false);
    match(asked[0], /^\+looser\\u\{1b\}\[2K\\u\{202e\}\tend$/m);
    match(asked[0], /bin\/policy-guard\.mjs: the policy guard\n\nType JF-7 to approve it: $/);
    match(refusal(await go()), /waits for the operator/);
    strictEqual((await land.with({ ask }, "approve", BRANCH)).code, 0);
    strictEqual(head(), base);

    strictEqual((await go()).code, 0);
    strictEqual(head(), tip);
    const [{ approval }] = landed();
    strictEqual(Number.isNaN(Date.parse(approval.at)), false);
    deepStrictEqual(approval.changes.at(-1), { path: "bin/policy-guard.mjs", why: "the policy guard" });
    const day = approval.at.slice(0, 10);
    strictEqual((await land("show", "JF-7")).lines.includes(`h3. Changes to the rules agents work under, approved by the operator on ${day}`), true);
    deepStrictEqual((await land("audit")).lines.filter((l) => /rule/.test(l)), [
      `JF-7 loosened a rule, approved by the operator on ${day}: archunit_store/spawners: freezes another exception: One`,
      `JF-7 loosened a rule, approved by the operator on ${day}: archunit_store/spawners: freezes another exception: Two`,
      `JF-7 loosened a rule, approved by the operator on ${day}: bin/policy-guard.mjs: the policy guard`]);
    strictEqual(existsSync(join(records, "approvals", "JF-7.json")), false);
  }));

test("an approval survives a clean rebase and no later change to the branch", () => inRepo(async ({ main, tree, git, commit, land }) => {
  const { ask } = answering("JF-7", "JF-7");
  const go = () => land("land", BRANCH, "--unreviewed", "a test");
  commit(tree, "feat: x (JF-7)", GUARD);
  await land.with({ ask }, "approve", BRANCH);
  commit(tree, "feat: y (JF-7)", { "app.txt": "another file\n" });
  match(refusal(await go()), /^epic\/JF-1\/story\/JF-7 changed after the operator approved it, so it waits/);
  await land.with({ ask }, "approve", BRANCH);
  commit(main, "chore: elsewhere", { "z.md": "" });
  git(tree, "rebase", "-q", "main");
  strictEqual((await go()).code, 0);
}));

test("a branch that loosens nothing needs no approval, and removing an exception loosens nothing",
  () => inRepo(async ({ main, tree, git, commit, land, landed }) => {
    commit(main, "chore: a store", { "archunit_store/spawners": "One\nTwo\n" });
    git(tree, "rebase", "-q", "main");
    commit(tree, "feat: x (JF-7)", { "archunit_store/spawners": "One\n" });
    deepStrictEqual(await land("approve", BRANCH), { code: 0, lines: ["JF-7 loosens no rule, so it needs no approval."] });
    strictEqual((await land("land", BRANCH, "--unreviewed", "a test")).code, 0);
    strictEqual("approval" in landed()[0], false);
  }));

test("audit names a rule loosened past the script, by a ticket or not, and by a merge", () => inRepo(async ({ main, git, commit, land }) => {
  const one = commit(main, "chore: no ticket", GUARD).slice(0, 9);
  git(main, "checkout", "-q", "-b", "agent/JF-8");
  commit(main, "feat: z (JF-8)", { Jenkinsfile: "x" });
  git(main, "checkout", "-q", "main");
  git(main, "merge", "-q", "--no-ff", "-m", "Merge branch 'agent/JF-8'", "agent/JF-8");
  const two = git(main, "rev-parse", "HEAD").slice(0, 9);
  deepStrictEqual(await land("audit"), { code: 1, lines: [
    `${one} loosened a rule, without an approval: bin/policy-guard.mjs: the policy guard`,
    `${two} loosened a rule, without an approval: Jenkinsfile: the release pipeline`] });
}));

test("neither a landing nor an approval runs on a landing script that differs from main in the main checkout",
  () => inRepo(async ({ main, tree, git, write, commit, land, calls, head, landed, records }) => {
    commit(main, "chore: the scripts", Object.fromEntries(LANDING_SCRIPTS.map((path) => [path, "as main has it\n"])));
    git(tree, "rebase", "-q", "main");
    commit(tree, "feat: x (JF-7)", GUARD);
    const base = head();
    const attempts = { land: () => land("land", BRANCH, "--unreviewed", "a test"),
      approve: () => land.with({ ask: async () => "JF-7" }, "approve", BRANCH) };
    const refusals = async (paths) => {
      for (const [command, attempt] of Object.entries(attempts)) {
        strictEqual(refusal(await attempt()), `${command} runs on the main checkout's copies of these scripts, which differ from `
          + `main there, perhaps by another session's edit: stop and ask the operator.\n${paths.join("\n")}`);
      }
    };
    for (const path of LANDING_SCRIPTS) {
      write(main, path, "edited\n");
      await refusals([path]);
      git(main, "add", path);
      await refusals([path]);
      git(main, "rm", "-q", "--cached", path);
      rmSync(join(main, path));
      await refusals([path]);
      git(main, "reset", "-q", "--hard");
    }
    for (const path of ["bin/land.mjs", "bin/control-plane.mjs"]) write(main, path, "edited\n");
    await refusals(["bin/control-plane.mjs", "bin/land.mjs"]);
    deepStrictEqual({ calls: calls(), landed: landed(), head: head(), approved: existsSync(join(records, "approvals")) },
      { calls: [], landed: [], head: base, approved: false });

    git(main, "checkout", "-q", "--", "bin");
    // A copy only touched since git last looked is no edit, whatever this setting says of git's index.
    git(main, "config", "diff.autoRefreshIndex", "false");
    utimesSync(join(main, "bin/land.mjs"), 1, 1);
    write(main, "app.txt", "another session's edit\n");
    write(main, "bin/another-script.mjs", "untracked\n");
    strictEqual((await attempts.approve()).code, 0);
    strictEqual((await attempts.land()).code, 0);
  }));

test("every script of ours that a landing loads is compared with main, and read-only for a sandboxed coding run", () => {
  const root = join(dirname(fileURLToPath(import.meta.url)), "..");
  const loaded = ["bin/land.mjs"];
  for (const path of loaded) {
    for (const [, target] of readFileSync(join(root, path), "utf8").matchAll(/\b(?:from|import)\s*\(?\s*["'](\.[^"']+)["']/g)) {
      const script = posix.join(posix.dirname(path), target);
      if (!loaded.includes(script)) loaded.push(script);
    }
  }
  deepStrictEqual(loaded.sort(), LANDING_SCRIPTS.toSorted());
  const sandbox = readFileSync(join(root, "app/tools/HarnessSandbox.java"), "utf8");
  const readOnly = [.../ READ_ONLY = List\.of\(([^;]*)\);/.exec(sandbox)[1].matchAll(/"([^"]+)"/g)].map(([, path]) => path);
  deepStrictEqual(loaded.filter((path) => !readOnly.includes(path)), []);
});

test("a branch is judged by the main checkout's copy of the script, not by its own", () => inRepo(async ({ main, tree, commit, land, calls }) => {
  commit(tree, "feat: x (JF-7)", { "note.md": "x" });
  const self = join(tree, "bin", "land.mjs");
  for (const command of ["land", "approve"]) {
    strictEqual(refusal(await land.with({ self }, command, BRANCH)), `${command} runs from the main checkout's copy, since a `
      + `branch's own copy would judge the branch by the rules it changes:\nnode ${main}/bin/land.mjs ${command} ${BRANCH}`);
  }
  deepStrictEqual(calls(), []);
  strictEqual((await land.with({ self }, "reviewed", BRANCH, "--by", "a reviewer")).code, 0);
}));

test("a branch that is no ticket's, has nothing to land or does not exist is refused", () => inRepo(async ({ land, git, main }) => {
  git(main, "branch", "quality");
  for (const branch of ["quality", "main", "agent/JF-7", "epic/JF-1"]) strictEqual((await land("land", branch)).code, 2, branch);
  deepStrictEqual(await land("land", "bug/JF-9"), { code: 2, lines: ["no branch bug/JF-9."] });
  strictEqual(refusal(await land("land", BRANCH)), `${BRANCH} holds nothing main lacks.`);
}));
});

test("a malformed call prints the usage", async () => {
  for (const args of [[], ["land"], ["land", "a", "b"], ["land", "bug/JF-1", "--force", "x"], ["reviewed", "bug/JF-1"],
    ["reviewed", "bug/JF-1", "--by"], ["audit", "a", "b"], ["delta", "bug/JF-1", "--tests", "A"], ["criteria", "bug/JF-1"], ["evidence", "bug/JF-1"],
    ["show"], ["red", "bug/JF-1", "--no-red", "x"]]) {
    const { code, lines } = await run(args, { cwd: "/" });
    strictEqual(code, 2);
    match(lines[0], /^usage: node bin\/land\.mjs/, args.join(" "));
  }
});

test("a test's runner follows from its name", () => {
  deepStrictEqual(testOf("test/AgentServiceTest.java"), { kind: "java", name: "AgentServiceTest" });
  deepStrictEqual(testOf("AgentServiceTest"), { kind: "java", name: "AgentServiceTest" });
  deepStrictEqual(testOf("frontend/test/a.test.ts"), { kind: "vitest", name: "frontend/test/a.test.ts" });
  deepStrictEqual(testOf("frontend/test/schemas.spec.ts"), { kind: "vitest", name: "frontend/test/schemas.spec.ts" });
  deepStrictEqual(testOf("bin/land.test.mjs"), { kind: "node", name: "bin/land.test.mjs" });
  for (const name of ["test/AwaitFixture.java", "frontend/tests/e2e/login.spec.ts", "app/agents/Tool.java", "note.md"]) {
    strictEqual(testOf(name), null, name);
  }
});

test("a report's cases are read past a raw > in a name and a testcase quoted in a log", () => {
  deepStrictEqual(testCases(`<testsuite name="A" tests="4">
    <testcase name="a > b &lt;c> &quot;&#x1f31e;&#10;&amp;lt;" classname="A" time="0.1"/>
    <testcase name="fails()" failure="x > y"><failure message="1 &lt; 2">trace</failure></testcase>
    <testcase name="errors"><error/></testcase>
    <testcase name="skipped"><skipped/></testcase>
    <system-out><![CDATA[<testcase name="not one"/>]]></system-out></testsuite>`), [
    { name: 'a > b <c> "\u{1f31e}\n&lt;', within: "A", outcome: "passed" }, { name: "fails()", within: "", outcome: "failed", message: "1 < 2" },
    { name: "errors", within: "", outcome: "failed", message: "" }, { name: "skipped", within: "", outcome: "skipped" }]);
});

test("a ticket's criteria are the list, or the prose, under each heading that announces them", () => {
  deepStrictEqual(criteriaIn(["h2. Problem", "* not this", "h2. Acceptance criteria", "All of these:", "", "# First, over",
    "two lines", "## with a part", "# Second", "", "A note on them.", "", "h2. Notes", "* nor this"].join("\r\n")),
    ["First, over two lines with a part", "Second"]);
  deepStrictEqual(criteriaIn("h2. Done when\n* {{x}} is *gone*\n- and y too"), ["{{x}} is *gone*", "and y too"]);
  deepStrictEqual(criteriaIn("h3. Part 1 - Acceptance\n# a\nh3. Part 2\n* x\nh3. Part 2 - Acceptance criteria\n# b"), ["a", "b"]);
  deepStrictEqual(criteriaIn("h2. Done when\nEach item is accepted\nor has a ticket.\n"), ["Each item is accepted or has a ticket."]);
  deepStrictEqual(criteriaIn("h2. Acceptance criteria\nh3. Backend\n# a\n\n*Tests*\n# b\nh3. Frontend\n# c\nh2. Notes\n# x"), ["a", "b", "c"]);
  deepStrictEqual(criteriaIn("*Acceptance criteria*\n* a\n* b\n\n*Notes*\n* x"), ["a", "b"]);
  deepStrictEqual(criteriaIn("h2. Acceptance\n# run:\n{noformat}\n# not an item\n\nh2. nor a heading\n{noformat}\n# next"),
    ["run: {noformat} # not an item h2. nor a heading {noformat}", "next"]);
  deepStrictEqual(criteriaIn("h2. Acceptance\n# a\n\na note\nover two lines"), ["a"]);
  deepStrictEqual(criteriaIn("h2. Acceptance\n* It deletes logs/*\n* b"), ["It deletes logs/*", "b"]);
  deepStrictEqual(criteriaIn("h2. Acceptance\n** logs/*\n** b"), ["logs/*", "b"]);
  deepStrictEqual(criteriaIn("h2. Problem\n{{code}} is lost\nh2. Acceptance\n* {{code}} a\n* {{code}} b\n* {code:java}\n* x\n{code}"),
    ["{{code}} a", "{{code}} b", "{code:java} * x {code}"]);
  deepStrictEqual(criteriaIn("h2. Acceptance\n** a\n** b\n*** its part\n\n* C\n\n** c1\n** c2"), ["a", "b its part", "C", "c1", "c2"]);
  deepStrictEqual(criteriaIn("h2. Acceptance\n1. a\n2. b\n\nAC3: c"), ["a", "b", "c"]);
  deepStrictEqual(criteriaIn("h2. Acceptance\n||Case||Result||\n|x|y|\n|z|w|"), ["|x|y|", "|z|w|"]);
  for (const none of ["", "h2. Fix direction\n* Fix it.", "Acceptance criteria\n* no heading", "h2. Done when\n"]) {
    deepStrictEqual(criteriaIn(none), [], none);
  }
});
