import { test } from "node:test";
import { deepStrictEqual, strictEqual } from "node:assert";
import { spawn, spawnSync } from "node:child_process";
import { once } from "node:events";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { otherRuns, warning } from "./other-test-runs.mjs";

const SCRIPT = fileURLToPath(new URL("./other-test-runs.mjs", import.meta.url));
const wrapper = (root, args) => `/jdk/bin/java -Xmx64m -Dorg.gradle.appname=gradlew -jar ${root}/gradle/wrapper/gradle-wrapper.jar ${args}`;
const ps = (...rows) => rows.map(([pid, parent, command]) => `${String(pid).padStart(6)} ${String(parent).padStart(6)} ${command}`).join("\n");

test("a full suite in another checkout is named by its path and process id, in either form the wrapper starts in", () => {
  deepStrictEqual(otherRuns(ps(
    [10, 1, wrapper("/w/mine", "test --rerun --tests FooTest")],
    [20, 1, wrapper("/w/other one", "test --rerun")],
    [30, 1, "java -classpath /w/old/gradle/wrapper/gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain playAutotest"],
  ), "/w/mine"), ["a full test suite in /w/other one (pid 20)", "a full test suite in /w/old (pid 30)"]);
});

test("a run alone, a narrowed run elsewhere, a build that runs no test and this checkout's own suite are not named", () => {
  deepStrictEqual(otherRuns(ps([10, 1, wrapper("/w/mine", "test --rerun")]), "/w/mine"), []);
  deepStrictEqual(otherRuns(ps(
    [20, 1, wrapper("/w/a", "test --rerun -PtestJvms=1 --tests FooTest")],
    [30, 1, wrapper("/w/b", "playAutotest -Ptests=FooTest")],
    [40, 1, wrapper("/w/c", "compileTestJava")],
    [50, 1, "/bin/zsh -c pgrep -fl 'gradle-wrapper[.]jar.* (test|playAutotest)( |$)'"],
  ), "/w/mine"), []);
});

test("a checkout inside another one is its own checkout", () => {
  deepStrictEqual(otherRuns(ps([20, 1, wrapper("/w/main", "test")]), "/w/main/.claude/worktrees/story/JF-1"),
    ["a full test suite in /w/main (pid 20)"]);
});

test("a pre-push hook is named, but not the one this run belongs to, nor a command that only mentions it", () => {
  const rows = [
    [10, 1, "bash .githooks/pre-push origin ssh://git.example.com/jclaw.git"],
    [11, 10, "bash ./jclaw.sh test"],
    [12, 11, wrapper("/w/mine", "test --rerun --tests FooTest")],
    [20, 1, "shellcheck jclaw.sh .githooks/pre-push"],
  ];
  deepStrictEqual(otherRuns(ps(...rows), "/w/mine"), []);
  deepStrictEqual(otherRuns(ps(...rows), "/w/other"), ["a pre-push hook (pid 10)"]);
});

test("the warning names every run and says this one goes on; no run gives no text", () => {
  strictEqual(warning([]), "");
  strictEqual(warning(["a full test suite in /w/a (pid 1)", "a pre-push hook (pid 2)"]),
    "WARNING: this test run started beside a full test suite in /w/a (pid 1) and a pre-push hook (pid 2). They compete for the CPU, "
    + "so a test with a timeout can fail in either through no fault in the change. This run goes on.");
});

test("run as a command, it finds a live process and exits 0", async () => {
  const root = mkdtempSync(join(tmpdir(), "other-test-runs-"));
  const stand = spawn("sleep", ["30"], { argv0: wrapper(root, "test --rerun"), stdio: "ignore" });
  await once(stand, "spawn");
  try {
    const run = spawnSync(process.execPath, [SCRIPT, "/w/mine"], { encoding: "utf8" });
    strictEqual(run.status, 0);
    strictEqual(run.stdout.includes(`a full test suite in ${root} (pid ${stand.pid})`), true, run.stdout);
    const own = spawnSync(process.execPath, [SCRIPT, root], { encoding: "utf8" });
    strictEqual(own.status, 0);
    strictEqual(own.stdout.includes(root), false, own.stdout);
  } finally {
    stand.kill();
    rmSync(root, { recursive: true, force: true });
  }
});
