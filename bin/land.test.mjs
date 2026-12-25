// node --test bin/land.test.mjs
// Each test lands a signed branch of a scratch repository with worktrees of its own. git is real; gradlew, jclaw.sh,
// pnpm and pgrep are stand-ins that report what the branch's own test files tell them to.

import { deepStrictEqual, match, strictEqual } from "node:assert";
import { spawnSync } from "node:child_process";
import { chmodSync, cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, rmSync,
  writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { after, suite, test } from "node:test";

import { run, testCases, testOf } from "./land.mjs";

const REPORT = `report() { # <file> <name> <text that says how it ends>
  case "$3" in
    *NO_RESULT*) return 0 ;;
    *FAILS*) body='<failure message="no"/>'; failed=1 ;;
    *SKIPS*) body='<skipped/>' ;;
    *) body='' ;;
  esac
  printf '<testsuite name="%s"><testcase name="t">%s</testcase></testsuite>' "$2" "$body" >> "$1"
}
`;
const GRADLEW = `#!/bin/bash
echo "gradlew $*" >> "$CALLS"
mkdir -p build/test-results/test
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
      BUSY: join(scratch, "busy"), MAIN_CHECKOUT: main };
    // node --test in a test's child would otherwise report to this process instead of running its file.
    delete env.NODE_TEST_CONTEXT;
    const limits = { pollMs: 5, waitMs: 60_000 };
    const land = (...args) => run(args, { cwd: main, env, say: (line) => said.push(line), ...limits });
    await body({ scratch, main, tree, git, write, commit, land, limits, env, said,
      calls: () => (existsSync(calls) ? readFileSync(calls, "utf8").trim().split("\n") : []),
      head: () => git(main, "rev-parse", "main"),
      landed: () => {
        const dir = join(main, ".git", "landing", "landed");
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
  () => inRepo(async ({ main, tree, commit, land, calls, head, landed }) => {
    const base = head();
    const tip = commit(tree, "feat: x (JF-7)", { "test/NewTest.java": "class NewTest {}", "frontend/test/a.test.ts": "",
      "bin/x.test.mjs": 'import { test } from "node:test"; test("t", () => {});' });
    strictEqual((await land("reviewed", BRANCH, "--by", "a reviewer")).code, 0);

    const { code, lines } = await land("land", BRANCH, "--tests", "OtherTest");

    deepStrictEqual({ code, lines }, { code: 0, lines: [
      `JF-7: main is at ${tip}.`,
      "Reviewed by a reviewer.",
      "Tests: bin/x.test.mjs (1 passed), frontend/test/a.test.ts (1 passed), OtherTest (1 passed), NewTest (1 passed).",
      `Then: git worktree remove ${tree} && git branch -d ${BRANCH}, and move JF-7 to Review.`] });
    strictEqual(head(), tip);
    deepStrictEqual(calls(), ["jclaw.sh check", "pnpm exec vitest run test/a.test.ts",
      "gradlew test --rerun --tests OtherTest --tests NewTest", "jclaw.sh check-arch"]);
    const [{ at, review, ...record }] = landed();
    strictEqual(Number.isNaN(Date.parse(at)), false);
    deepStrictEqual({ by: review.by, tip: review.tip }, { by: "a reviewer", tip });
    deepStrictEqual(record, { key: "JF-7", branch: BRANCH, base, tip, commits: [tip], checks: ["check", "check-arch"],
      tests: ["bin/x.test.mjs", "frontend/test/a.test.ts", "OtherTest", "NewTest"].map((name) => (
        { name, passed: 1, failed: 0, skipped: 0 })) });
    strictEqual(existsSync(join(main, "test/NewTest.java")), true);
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

test("audit lists what landed past the script or unreviewed, and not what came before it or names no ticket",
  () => inRepo(async ({ main, tree, git, commit, land }) => {
    deepStrictEqual(await land("audit"), { code: 0,
      lines: ["Every ticket's commit on main since v1.0.0 landed through bin/land.mjs with a review."] });
    commit(tree, "feat: x (JF-7)", { "note.md": "x" });
    await land("reviewed", BRANCH, "--by", "a reviewer");
    await land("land", BRANCH);
    commit(main, "chore: no ticket", { "a.md": "" });
    strictEqual((await land("audit")).code, 0);

    git(tree, "rebase", "-q", "main");
    commit(tree, "fix: more (JF-7)", { "note.md": "y" });
    await land("land", BRANCH, "--unreviewed", "a typo");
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
      `${direct.slice(0, 9)} landed without bin/land.mjs: fix: straight on main (JF-8)`,
      `${past} landed without bin/land.mjs: Merge branch 'bug/JF-6'`] });
    strictEqual((await land("audit", "main")).code, 0);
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
    ["reviewed", "bug/JF-1", "--by"], ["audit", "a", "b"], ["delta", "bug/JF-1", "--tests", "A"]]) {
    const { code, lines } = await run(args, { cwd: "/" });
    strictEqual(code, 2);
    match(lines[0], /^usage: node bin\/land\.mjs/);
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

test("a report's outcomes are read past a raw > in a name and a testcase quoted in a log", () => {
  deepStrictEqual(testCases(`<testsuite name="A" tests="4">
    <testcase name="a > b &lt;c>" classname="A" time="0.1"/>
    <testcase name="fails()" failure="x > y"><failure message="1 &lt; 2">trace</failure></testcase>
    <testcase name="errors"><error/></testcase>
    <testcase name="skipped"><skipped/></testcase>
    <system-out><![CDATA[<testcase name="not one"/>]]></system-out></testsuite>`), ["passed", "failed", "failed", "skipped"]);
});
