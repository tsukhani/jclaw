// Offline checks on synthetic tickets: review feedback, planning, build mode, the GitHub trust rule, Jira's intake and
// merge queries, the board and the blockers it lists, model-API overloads, Jenkins' builds of main, the frontend gate against a scripted shell,
// and auto-merge, which lands branches between throwaway repos with real signing. `pnpm run check`.
import * as fs from "node:fs";
import * as http from "node:http";
import * as os from "node:os";
import * as path from "node:path";
import { execFileSync, spawn, spawnSync } from "node:child_process";
import { Board, RETENTION_MS, autoMerges, blockedReason, expired, transition, waitingOn as waitingFor, writeAtomically, type BoardBlocker, type Entry, type State, type Story } from "./board.ts";
import { BLOCKER_LIMIT, nextBlockers, outsideBlockers } from "./blockers.ts";
import { Brief, fileFindings, findingLocation, findingSummary, preExistingSection, type Finding, type FindingsTracker } from "./brief.ts";
import { checkFirst, checkGate } from "./check-gate.ts";
import { FRONTEND_INPUTS, STATIC_CHECKS, frontendGate, vitestFailures, type Diagnostic } from "./frontend-gate.ts";
import { issueLanded, ownerApplied, vetIssue, type Issue } from "./github.ts";
import { blockersOf, inReviewJql, intakeJql, mergeJql, notCandidate, openBlockersOf, ownsKey, unblocked } from "./jira-intake.ts";
import { MainBuild, askForBuild, type Asked } from "./main-build.ts";
import { MergeRefused, followMain, landBranch, landedAs, landedOn, landingCommands, leftoverChanges, mergeVerdict, restartEmptyBranch, type Report } from "./merge.ts";
import { BACKOFF_MS, Overloads, afterFailure, overloadReason, resetsOverloads, transientApiFailure } from "./overload.ts";
import { HERE, REPO_ROOT } from "./paths.ts";
import { TRUST_BOUNDARY, bmadOutcome, buildHaltReason, buildMode, buildsTheDiff, heldFiles, parsePlan, pickNonOverlapping, sensitivePaths, trustBoundaryPaths } from "./plan.ts";
import { testGate } from "./test-gate.ts";
import { overruled, rejectionFeedback, settleLabels, type Blocker, type Snapshot } from "./tracker.ts";

const ticket = (...bodies: string[]): Snapshot => ({
  key: "T-1", summary: "", description: "", labels: [], blockedBy: [], updated: "", fetchedAt: "",
  comments: bodies.map((body) => ({ author: body.startsWith("h3.") ? "factory" : "Reviewer", body })),
});
const OFFER = "h3. AFK factory: ready for review\nbrief", GAVE_UP = "h3. AFK factory gave up\nboom";
const feedbackOf = (t: Snapshot) => rejectionFeedback(t, "h3. AFK factory");
const check = (name: string, got: unknown, want: unknown) => {
  const ok = JSON.stringify(got) === JSON.stringify(want);
  if (!ok) process.exitCode = 1;
  console.log(`${ok ? "ok  " : "FAIL"} ${name}: ${JSON.stringify(got)}`);
};

check("never offered", feedbackOf(ticket("a human note")), undefined);
check("failed before any offer", feedbackOf(ticket(GAVE_UP)), undefined);
check("sent back without a comment", feedbackOf(ticket(OFFER)), "");
check("sent back with feedback", feedbackOf(ticket("old note", OFFER, "rename the helper")), "Reviewer: rename the helper");
check("feedback survives a later gave-up", feedbackOf(ticket(OFFER, GAVE_UP, "rename the helper")), "Reviewer: rename the helper");
check("second rejection reads only the newest round", feedbackOf(ticket(OFFER, "first round", OFFER, "second round")), "Reviewer: second round");

// The frontend gate against a scripted sandbox shell. The report has the shape vitest writes with --reporter=json.
const vitestReport = (failed: string[]) =>
  JSON.stringify({ testResults: failed.map((f) => ({ name: `/home/agent/workspace/frontend/${f}`, status: "failed", message: "", assertionResults: [{ status: "failed", fullName: "page renders", failureMessages: ["AssertionError: expected 2 to be 3\n    at x.ts:1"] }] })) });
type Scripted = {
  touched?: boolean;
  installs?: (main: boolean) => boolean;
  tests?: (files: string[], main: boolean) => string[] | "crash";
  red?: (name: string, main: boolean) => boolean;
  onMain?: string[];
};
const frontend = async (o: Scripted) => {
  let main = false;
  let report = "";
  const ran: string[] = [];
  const where = () => (main ? "main:" : "");
  const exec = async (cmd: string) => {
    const done = (exitCode: number, stdout = "") => ({ stdout, exitCode });
    if (cmd.startsWith("git diff")) return done(0, o.touched === false ? "" : "frontend/pages/x.vue\n");
    if (cmd.startsWith("tail")) return done(0, "the log's tail");
    if (cmd.startsWith("cat")) return done(0, report);
    if (cmd.startsWith("test -f")) return done((o.onMain ?? ["test/a.test.ts", "test/b.test.ts"]).some((f) => cmd.includes(f)) ? 0 : 1);
    if (cmd.includes("pnpm install")) {
      ran.push(`${where()}prepare`);
      return done((o.installs?.(main) ?? true) ? 0 : 1);
    }
    if (cmd.includes("vitest run")) {
      const files = [...cmd.matchAll(/'([^']+)'/g)].map((m) => m[1]);
      ran.push(`${where()}test${files.length ? `(${files.join(",")})` : ""}`);
      const failed = o.tests?.(files, main) ?? [];
      report = failed === "crash" ? "" : vitestReport(failed);
      return done(failed === "crash" || failed.length > 0 ? 1 : 0);
    }
    const name = STATIC_CHECKS.find((c) => cmd.includes(`pnpm ${c}`));
    if (!name) throw new Error(`unscripted command: ${cmd}`);
    ran.push(`${where()}${name}`);
    return done(o.red?.(name, main) ? 1 : 0);
  };
  const onMain = async <T>(body: () => Promise<T>) => {
    main = true;
    try {
      return await body();
    } finally {
      main = false;
    }
  };
  try {
    const r = await frontendGate(exec, onMain);
    return { fresh: r.fresh.map((d) => `${d.file ?? "-"}: ${d.message.split("\n")[0]}`), environment: r.environment, flakes: r.flakes, summary: r.summary, ran };
  } catch (error) {
    return { threw: (error as Error).message.split("\n")[0], ran };
  }
};
const fileA = "test/a.test.ts", fileB = "test/b.test.ts", added = "test/new.test.ts";
const GREEN = "frontend tests, stylelint, lint and typecheck: no new failures";
check("vitest's report gives each failed file, relative to frontend/, with its first failed test",
  vitestFailures(vitestReport([fileA])), [{ file: fileA, message: "page renders: AssertionError: expected 2 to be 3" }]);
check("a file that fails to import has no assertions, so its own message is the reason",
  vitestFailures(JSON.stringify({ testResults: [{ name: `/w/frontend/${fileA}`, status: "failed", message: "Failed to resolve import \"./gone\"\n  at y", assertionResults: [] }, { name: `/w/frontend/${fileB}`, status: "passed", message: "", assertionResults: [] }] })),
  [{ file: fileA, message: 'Failed to resolve import "./gone"' }]);
check("no report, or one that is not a report, is not an empty list of failures", [vitestFailures(""), vitestFailures("{}"), vitestFailures("[]")], [undefined, undefined, undefined]);
check("a branch that changes nothing the SPA is built from runs no frontend check", await frontend({ touched: false }),
  { fresh: [], environment: [], flakes: [], summary: "frontend checks not run: the branch changes nothing under frontend/, docs/user-guide/ or chrome-extension/, nor bin/llms-full.mjs", ran: [] });
check("the gate asks git about the user guide and the llms-full builder as well as frontend/, since the SPA and its tests read them",
  await (async () => {
    const asked: string[] = [];
    await frontendGate(async (cmd) => (asked.push(cmd), { stdout: "", exitCode: 0 }), (body) => body());
    return asked;
  })(), ["git diff --name-only main...HEAD -- frontend docs/user-guide bin/llms-full.mjs chrome-extension | head -1"]);
// A new import that reaches outside frontend/ has to be added to FRONTEND_INPUTS, or its edits skip the frontend gate.
const spaRoot = path.resolve(import.meta.dirname, "../frontend");
const readsOutside = new Set<string>();
const scanSpa = (dir: string) => {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    // tests/e2e is the Playwright suite, which the gate does not run.
    if (entry.isDirectory()) {
      if (!["node_modules", ".nuxt", ".output", "dist", "coverage", "e2e"].includes(entry.name)) scanSpa(full);
    } else if (/\.(ts|mts|vue)$/.test(entry.name)) {
      for (const m of fs.readFileSync(full, "utf8").matchAll(/['"`]((?:\.\.\/)+[^'"`\s?]+)/g)) {
        const target = path.resolve(dir, m[1]);
        const fromRepo = path.relative(path.resolve(spaRoot, ".."), target);
        if (!target.startsWith(spaRoot + path.sep) && target !== spaRoot && !fromRepo.startsWith("..")) readsOutside.add(fromRepo);
      }
    }
  }
};
scanSpa(spaRoot);
check("the SPA reads the user guide from outside frontend/, so the scan below is looking at real imports",
  [...readsOutside].some((p) => p.startsWith("docs/user-guide/")), true);
check("every repo path the SPA and its unit tests read from outside frontend/ triggers the frontend gate",
  [...readsOutside].filter((p) => !FRONTEND_INPUTS.some((input) => p === input || p.startsWith(`${input}/`))), []);
check("a green frontend installs, then runs the tests and the three static checks, and never visits main", await frontend({}),
  { fresh: [], environment: [], flakes: [], summary: GREEN, ran: ["prepare", "test", "stylelint", "lint", "typecheck"] });
check("a test file that fails in the full run and passes alone is a flake", await frontend({ tests: (files) => (files.length === 0 ? [fileA] : []) }),
  { fresh: [], environment: [], flakes: [`pnpm test ${fileA}: page renders: AssertionError: expected 2 to be 3`], summary: GREEN, ran: ["prepare", "test", `test(${fileA})`, "stylelint", "lint", "typecheck"] });
check("a test file that also fails on main is the environment; one that passes there is new, and the branch is prepared again",
  await frontend({ tests: (files, main) => (main ? [fileA] : [fileA, fileB]) }),
  { fresh: [`frontend/${fileB}: pnpm test: ${fileB}: page renders: AssertionError: expected 2 to be 3`], environment: [`frontend/${fileA}`], flakes: [], summary: "frontend: 1 new failure",
    ran: ["prepare", "test", `test(${fileA},${fileB})`, "stylelint", "lint", "typecheck", "main:prepare", `main:test(${fileA},${fileB})`, "prepare"] });
check("a failing test file the branch added is new without being run on main, where it does not exist",
  (await frontend({ tests: () => [added] })).ran.filter((r) => r.startsWith("main:")), ["main:prepare"]);
check("a static check that is red on main as well is the environment",
  await frontend({ red: (name) => name !== "stylelint" }).then((r) => [r.fresh, r.environment]), [[], ["pnpm lint", "pnpm typecheck"]]);
check("a static check that passes on main is handed back with its output",
  await frontend({ red: (name, main) => name === "typecheck" && !main }).then((r) => [r.fresh, r.environment, r.summary]),
  [["-: pnpm typecheck fails on this branch and passes on main:"], [], "frontend: 1 new failure"]);
check("vitest dying without a report is new when main's run writes one, even a red one",
  await frontend({ tests: (_files, main) => (main ? [fileA] : "crash") }).then((r) => [r.fresh, r.environment]),
  [["-: pnpm test failed without a report on this branch and runs on main:"], []]);
check("vitest dying on main as well stops the gate: tests nothing could run have verified nothing", (await frontend({ tests: () => "crash" })).threw,
  "the frontend tests do not run in the sandbox, on main either:");
check("the tests are run through vitest itself, because pnpm takes a leading --reporter as its own",
  await (async () => {
    const seen: string[] = [];
    await frontendGate(async (cmd) => (seen.push(cmd), { stdout: cmd.startsWith("git diff") ? "frontend/x\n" : "", exitCode: 0 }), (body) => body());
    return seen.filter((c) => c.includes("--reporter=json")).map((c) => c.includes("pnpm exec vitest run") && !c.includes("pnpm test"));
  })(), [true]);
check("dependencies that install on main but not on the branch are the branch's failure",
  await frontend({ installs: (main) => main }).then((r) => [r.fresh, r.ran]),
  [["frontend/package.json: pnpm install or nuxi prepare fails on this branch and works on main:"], ["prepare", "main:prepare"]]);
check("dependencies that install nowhere stop the gate instead of blaming the branch", (await frontend({ installs: () => false })).threw,
  "frontend dependencies do not install in the sandbox, on main either:");

const s = (key: string) => ({ key });
const keys = (r: ReturnType<typeof pickNonOverlapping>) => ({ picked: r.picked.map((x) => x.key), deferred: r.deferred.map((d) => d.key) });
const files = (o: Record<string, string[]>) => new Map(Object.entries(o).map(([k, v]) => [k, new Set(v)]));
const inFlight = new Map([["test/SsrfGuardTest.java", "JCLAW-1324 (in review)"]]);
check("disjoint stories both run", keys(pickNonOverlapping([s("A"), s("B")], files({ A: ["a"], B: ["b"] }), new Map())), { picked: ["A", "B"], deferred: [] });
check("second of two sharing a file waits", keys(pickNonOverlapping([s("A"), s("B")], files({ A: ["x", "a"], B: ["x"] }), new Map())), { picked: ["A"], deferred: ["B"] });
check("a file awaiting review blocks", keys(pickNonOverlapping([s("A"), s("B")], files({ A: ["test/SsrfGuardTest.java"], B: ["b"] }), inFlight)), { picked: ["B"], deferred: ["A"] });
check("unknown files wait while anything is in flight", keys(pickNonOverlapping([s("A")], new Map(), inFlight)), { picked: [], deferred: ["A"] });
check("unknown files run alone when nothing is", keys(pickNonOverlapping([s("A"), s("B")], files({ B: ["b"] }), new Map())), { picked: ["A"], deferred: ["B"] });
console.log(pickNonOverlapping([s("A")], files({ A: ["test/SsrfGuardTest.java"] }), inFlight).deferred[0].reason);

// JCLAW-1402 predicted AGENTS.md, but its implement phase changed only ConfigService and a test.
const diffs: Record<string, string[]> = { R: ["app/services/ConfigService.java", "test/ConfigServiceTest.java"], E: [] };
const diffOf = (k: string) => diffs[k] ?? [];
const predictedR = new Set(["AGENTS.md", "app/services/ConfigService.java"]);
const heldBy = (k: string, run: { predicted: Set<string> | undefined; built: boolean }) => {
  const held = heldFiles(k, run, diffOf);
  return held && [...held];
};
const runningAs = (held: string[] | undefined) => new Map((held ?? []).map((f) => [f, "R (in progress)"]));
check("a running story holds its prediction during the build phase", heldBy("R", { predicted: predictedR, built: false }), ["AGENTS.md", "app/services/ConfigService.java"]);
check("its real diff replaces the prediction once built", heldBy("R", { predicted: predictedR, built: true }), ["app/services/ConfigService.java", "test/ConfigServiceTest.java"]);
check("a predicted file blocks another story during the build",
  keys(pickNonOverlapping([s("B")], files({ B: ["AGENTS.md"] }), runningAs(heldBy("R", { predicted: predictedR, built: false })))), { picked: [], deferred: ["B"] });
check("a file only predicted no longer blocks once built",
  keys(pickNonOverlapping([s("B")], files({ B: ["AGENTS.md"] }), runningAs(heldBy("R", { predicted: predictedR, built: true })))), { picked: ["B"], deferred: [] });
check("a file in the real diff still blocks once built",
  keys(pickNonOverlapping([s("B")], files({ B: ["test/ConfigServiceTest.java"] }), runningAs(heldBy("R", { predicted: predictedR, built: true })))), { picked: [], deferred: ["B"] });
check("an unknown prediction holds everything until built", heldBy("R", { predicted: undefined, built: false }), undefined);
check("an unknown prediction holds the real diff once built", heldBy("R", { predicted: undefined, built: true }), ["app/services/ConfigService.java", "test/ConfigServiceTest.java"]);
check("a build that changed nothing holds no files", heldBy("E", { predicted: new Set(["a"]), built: true }), []);
check("implement, build and rework complete the build phase; spec, gates, repairs, review and brief do not",
  ["implement", "build", "rework", "spec", "gate-1", "repair-1", "review", "gate-review", "brief", "merge"].filter(buildsTheDiff), ["implement", "build", "rework"]);

// The scripted sandbox behind checkGate: the check's exit code on the branch and on main, and whether jclaw.sh has it.
const scriptedCheck = (onBranch: number, main: number, hasCommand = true) => {
  const ran: string[] = [];
  let baseline = false;
  const exec = async (command: string) => {
    if (command.startsWith("grep -q")) return { stdout: "", exitCode: hasCommand ? 0 : 1 };
    if (command.startsWith("tail")) return { stdout: "Wildcard imports are banned", exitCode: 0 };
    ran.push(baseline ? "main" : "branch");
    return { stdout: "", exitCode: baseline ? main : onBranch };
  };
  const onMain = async <T>(body: () => Promise<T>): Promise<T> => {
    baseline = true;
    try { return await body(); } finally { baseline = false; }
  };
  return { exec, onMain, ran };
};
const runCheck = async (onBranch: number, main: number, hasCommand = true) => {
  const s = scriptedCheck(onBranch, main, hasCommand);
  const result = await checkGate(s.exec, s.onMain);
  return { ...result, fresh: result.fresh.map((d) => `${d.kind}: ${d.message}`), ran: s.ran };
};
check("a branch that passes the check runs it once and has nothing to report", await runCheck(0, 0),
  { fresh: [], environment: [], summary: "check passed", ran: ["branch"] });
check("a failure new to the branch reports the check's own output", await runCheck(1, 0),
  { fresh: ["check: ./jclaw.sh check --backend-only failed:\nWildcard imports are banned"], environment: [],
    summary: "check failed, so the tests did not run", ran: ["branch", "main"] });
check("a check that also fails on main is the environment, and is not handed to the agent", await runCheck(1, 1),
  { fresh: [], environment: ["jclaw.sh check"], summary: "check also fails on main, so it is not counted", ran: ["branch", "main"] });
check("a branch that predates the command does not run it", await runCheck(0, 0, false),
  { fresh: [], environment: [], summary: "check not run: this branch predates it", ran: [] });
const withCheck = async (outcome: Awaited<ReturnType<typeof checkGate>>) => {
  const seen: string[] = [];
  const failures = await checkFirst(async () => outcome, (r) => seen.push(r.summary),
    async () => (seen.push("tests ran"), [{ kind: "test", file: null, line: null, message: "red" }]));
  return { seen, failures: failures.map((f) => f.kind) };
};
const failedCheck = { fresh: [{ kind: "check", file: null, line: null, message: "x" }], environment: [], summary: "check failed" };
check("a failed check goes to repair without starting the tests", await withCheck(failedCheck),
  { seen: ["check failed"], failures: ["check"] });
check("a clean check runs the tests", await withCheck({ fresh: [], environment: [], summary: "check passed" }),
  { seen: ["check passed", "tests ran"], failures: ["test"] });
check("a check that fails on main too still runs the tests",
  await withCheck({ fresh: [], environment: ["jclaw.sh check"], summary: "also on main" }),
  { seen: ["also on main", "tests ran"], failures: ["test"] });

// The backend test gate in a real shell: two folders stand for the branch and main, and each one's gradlew writes the
// canned report of every class it is asked for, in the XML Gradle writes. A class with no canned report died before one.
const { parseTestSuiteXml } = await import(new URL("../bin/diagnostics.mjs", import.meta.url).href);
type Cases = [name: string, failed?: "failed"][];
type Tree = Record<string, Cases | "dies">;
const junitXml = (suite: string, cases: Cases) => [
  `<?xml version="1.0" encoding="UTF-8"?>`, `<testsuite name="${suite}" tests="${cases.length}" skipped="0" failures="${cases.filter(([, f]) => f).length}" errors="0" time="0.2">`, "  <properties/>",
  ...cases.map(([name, failed]) => `  <testcase name="${name}" classname="${suite}" time="0.1"${failed ? `>\n    <failure message="org.opentest4j.AssertionFailedError: wrong ==&gt; &#10;expected" type="x">at y\n</failure>\n  </testcase>` : "/>"}`),
  "  <system-out><![CDATA[]]></system-out>", "</testsuite>", ""].join("\n");
const backend = async (gate: Tree, trees: { alone?: Tree; main?: Tree }, more: Diagnostic[] = []) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "test-gate-"));
  try {
    for (const [name, tree] of Object.entries({ branch: trees.alone ?? gate, main: trees.main ?? {} })) {
      for (const d of ["test", "canned"]) fs.mkdirSync(path.join(root, name, d), { recursive: true });
      fs.writeFileSync(path.join(root, name, "gradlew"), "#!/bin/sh\necho \"$*\" >> asked\nmkdir -p build/test-results/test\nfor a in \"$@\"; do [ -f \"canned/TEST-$a.xml\" ] && cp \"canned/TEST-$a.xml\" build/test-results/test/; done\nexit 1\n", { mode: 0o755 });
      for (const [suite, cases] of Object.entries(tree)) {
        fs.writeFileSync(path.join(root, name, "test", `${suite.split("$")[0]}.java`), "");
        if (cases !== "dies") fs.writeFileSync(path.join(root, name, "canned", `TEST-${suite}.xml`), junitXml(suite, cases));
      }
    }
    let cwd = path.join(root, "branch");
    const exec = async (command: string) => {
      const r = spawnSync("/bin/sh", ["-c", command], { cwd, encoding: "utf8" });
      return { stdout: r.stdout, exitCode: r.status ?? 1 };
    };
    const onMain = async <T>(body: () => Promise<T>): Promise<T> => {
      cwd = path.join(root, "main");
      try { return await body(); } finally { cwd = path.join(root, "branch"); }
    };
    const records = Object.entries(gate).flatMap(([suite, cases]) => (cases === "dies" ? [] : parseTestSuiteXml(junitXml(suite, cases), suite)));
    const r = await testGate([...more, ...records], exec, onMain);
    const asked = (name: string) => (fs.existsSync(path.join(root, name, "asked")) ? fs.readFileSync(path.join(root, name, "asked"), "utf8").trim() : "nothing");
    return { fresh: r.fresh.map((d) => d.message.split(": ")[0]), environment: r.environment, flakes: r.flakes.map((f) => f.split(": ")[0]), main: asked("main") };
  } catch (error) {
    return { threw: (error as Error).message };
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
};
const oldFailure: Cases[number] = ["cannotRunHere()", "failed"];
check("a new failure is reported beside one its class also has on main",
  await backend({ ChatTest: [oldFailure, ["replies()", "failed"], ["stops()"]] }, { main: { ChatTest: [oldFailure, ["replies()"], ["stops()"]] } }),
  { fresh: ["ChatTest.replies()"], environment: ["ChatTest (1 test)"], flakes: [], main: "test --rerun --tests ChatTest" });
check("failures main has too are not counted, and each class says how many",
  await backend({ ChatTest: [oldFailure, ["alsoNot()", "failed"]], QueueTest: [oldFailure] }, { main: { ChatTest: [oldFailure, ["alsoNot()", "failed"]], QueueTest: [oldFailure] } }),
  { fresh: [], environment: ["ChatTest (2 tests)", "QueueTest (1 test)"], flakes: [], main: "test --rerun --tests ChatTest --tests QueueTest" });
check("a class the branch added has nothing on main to excuse it, beside one that has",
  await backend({ NewTest: [["works()", "failed"]], ChatTest: [oldFailure] }, { main: { ChatTest: [oldFailure] } }),
  { fresh: ["NewTest.works()"], environment: ["ChatTest (1 test)"], flakes: [], main: "test --rerun --tests ChatTest" });
check("a branch whose only failing class is new runs nothing on main",
  await backend({ NewTest: [["works()", "failed"]] }, {}), { fresh: ["NewTest.works()"], environment: [], flakes: [], main: "nothing" });
check("a test that passes alone was a flake, while another of its class still fails",
  await backend({ ChatTest: [["races()", "failed"], ["replies()", "failed"]] }, { alone: { ChatTest: [["races()"], ["replies()", "failed"]] }, main: { ChatTest: [["races()"], ["replies()"]] } }),
  { fresh: ["ChatTest.replies()"], environment: [], flakes: ["ChatTest.races()"], main: "test --rerun --tests ChatTest" });
check("when every test passes alone, main is not asked",
  await backend({ ChatTest: [["races()", "failed"]] }, { alone: { ChatTest: [["races()"]] }, main: { ChatTest: [["races()"]] } }),
  { fresh: [], environment: [], flakes: ["ChatTest.races()"], main: "nothing" });
check("a class that leaves no report alone is cleared by nothing, and one that runs on main reports it",
  await backend({ ChatTest: [["replies()", "failed"]] }, { alone: { ChatTest: "dies" }, main: { ChatTest: [["replies()"]] } }),
  { fresh: ["ChatTest.replies()"], environment: [], flakes: [], main: "test --rerun --tests ChatTest" });
check("a class that dies on the branch and on main is one the sandbox cannot run",
  await backend({ ChatTest: [["replies()", "failed"]] }, { alone: { ChatTest: "dies" }, main: { ChatTest: "dies" } }),
  { fresh: [], environment: ["ChatTest (1 test)"], flakes: [], main: "test --rerun --tests ChatTest" });
check("a class that dies on main alone excuses nothing",
  await backend({ ChatTest: [["replies()", "failed"]] }, { main: { ChatTest: "dies" } }),
  { fresh: ["ChatTest.replies()"], environment: [], flakes: [], main: "test --rerun --tests ChatTest" });
check("a second parameterized test failing under a name main fails once is new",
  await backend({ LinkTest: [["[1] link = true", "failed"], ["[1] link = true", "failed"]] }, { main: { LinkTest: [["[1] link = true", "failed"], ["[1] link = true"]] } }),
  { fresh: ["LinkTest.[1] link = true", "LinkTest.[1] link = true"], environment: [], flakes: [], main: "test --rerun --tests LinkTest" });
check("a name XML escapes, and one that starts another's, match their own test",
  await backend({ NameTest: [["[1] &quot;a&quot; &lt;b&gt;", "failed"], ["[1] a", "failed"], ["[1] a: b", "failed"]] }, { main: { NameTest: [["[1] &quot;a&quot; &lt;b&gt;", "failed"], ["[1] a", "failed"], ["[1] a: b"]] } }),
  { fresh: ["NameTest.[1] a"], environment: ["NameTest (2 tests)"], flakes: [], main: "test --rerun --tests NameTest" });
check("a nested class is asked for by its whole name and looked up in its outer class's file",
  await backend({ OuterTest$Inner: [oldFailure] }, { main: { OuterTest$Inner: [oldFailure] } }),
  { fresh: [], environment: ["OuterTest$Inner (1 test)"], flakes: [], main: "test --rerun --tests OuterTest$Inner" });
const archRecord: Diagnostic = { kind: "arch", file: "app/A.java", line: 3, message: "Rule 'x' violated: here" };
check("a rule violation is always new, and main still excuses the tests beside it",
  await backend({ ChatTest: [oldFailure] }, { main: { ChatTest: [oldFailure] } }, [archRecord]),
  { fresh: ["Rule 'x' violated"], environment: ["ChatTest (1 test)"], flakes: [], main: "test --rerun --tests ChatTest" });
check("a run JUnit itself broke off passes nothing, since the classes after it never ran",
  await backend({ "JUnit Jupiter": [["executionError", "failed"]], ChatTest: [oldFailure] }, { main: { ChatTest: [oldFailure] } }),
  { threw: "the test run broke off, so the classes after it are untested: JUnit Jupiter.executionError: wrong ==> " });

check("sensitive paths are flagged, ordinary ones are not",
  sensitivePaths([".githooks/pre-push", "app/utils/Filenames.java", "frontend/package.json", "gradle/wrapper/gradle-wrapper.properties", "AGENTS.md", "test/FooTest.java", ".sandcastle/main.ts", "docs/AGENTS.md", "docs/agents/capabilities.md", ".codex/hooks.json", "bin/policy-guard.mjs", "bin/select-tests.test.mjs"]),
  [".githooks/pre-push", "frontend/package.json", "gradle/wrapper/gradle-wrapper.properties", "AGENTS.md", ".sandcastle/main.ts", "docs/agents/capabilities.md", ".codex/hooks.json", "bin/policy-guard.mjs"]);
// The factory runs this script on the Mac right after a merge, so a story that changed any file it loads waits for a human.
const loadedBy = (file: string, seen = new Set<string>()): string[] => {
  if (seen.has(file)) return [];
  seen.add(file);
  const imports = [...fs.readFileSync(path.join(REPO_ROOT, file), "utf8").matchAll(/(?:from|import)\s*\(?\s*"(\.[^"]+)"/g)];
  return [file, ...imports.flatMap(([, to]) => loadedBy(path.join(path.dirname(file), to), seen))];
};
const landingScript = loadedBy("bin/main-build.mjs");
check("the landing script loads files of its own, and every one of them is sensitive",
  [landingScript.length > 1, landingScript.filter((f) => sensitivePaths([f]).length === 0)], [true, []]);
check("trust-boundary files and the ordinary files holding permission rules are flagged; other files, a guard's own test and its callers are not",
  trustBoundaryPaths(["app/controllers/RequestPrincipal.java", "app/controllers/AgentAccessGate.java", "app/agents/DangerousActionGate.java",
    "app/channels/SlackAccessPolicy.java", "app/channels/TelegramApprovalCallback.java", "app/channels/TelegramInboundTurn.java",
    "app/controllers/WebhookWhatsAppController.java", "app/utils/CredentialCipher.java", "app/tools/HarnessSandbox.java",
    "app/utils/SsrfGuard.java", "bin/sign-release.sh", "install.ps1", "test/JClawApiToolTest.java", "archunit_store/shell-process-spawners",
    "app/utils/Filenames.java", "app/services/ConfigService.java", "test/SsrfGuardTest.java", "app/channels/TelegramInboundParser.java",
    "app/controllers/ApiSkillsController.java", "archunit_store/wall-clock-interval-baselines", "docs/agents/trust.md",
    "app/agents/ToolRegistry.java", "app/controllers/ApiAgentsController.java", "app/services/ConversationService.java"]),
  ["app/controllers/RequestPrincipal.java", "app/controllers/AgentAccessGate.java", "app/agents/DangerousActionGate.java",
    "app/channels/SlackAccessPolicy.java", "app/channels/TelegramApprovalCallback.java", "app/channels/TelegramInboundTurn.java",
    "app/controllers/WebhookWhatsAppController.java", "app/utils/CredentialCipher.java", "app/tools/HarnessSandbox.java",
    "app/utils/SsrfGuard.java", "bin/sign-release.sh", "install.ps1", "test/JClawApiToolTest.java", "archunit_store/shell-process-spawners",
    "app/agents/ToolRegistry.java", "app/controllers/ApiAgentsController.java", "app/services/ConversationService.java"]);
const tracked = execFileSync("/usr/bin/git", ["-C", REPO_ROOT, "ls-files"], { encoding: "utf8" }).split("\n");
const matchingNothing = (patterns: RegExp[]) => patterns.filter((r) => !tracked.some((f) => r.test(f))).map(String);
check("a pattern no tracked path matches is reported, so the check below can fail", matchingNothing([/^app\/NoSuchGuard\.java$/]), ["/^app\\/NoSuchGuard\\.java$/"]);
check("every trust-boundary entry still matches a tracked path, so renaming a guarded class cannot drop it silently", matchingNothing(TRUST_BOUNDARY), []);

const plan = parsePlan('{"A": {"files": ["./app/X.java", "test/XTest.java"], "bmad": true, "why": " open choice "}, "B": {"files": [], "bmad": false, "why": "precise"}}');
check("a plan parses, with ./ stripped and the reason trimmed",
  plan && [...plan].map(([k, p]) => [k, [...p.files], p.bmad, p.why]),
  [["A", ["app/X.java", "test/XTest.java"], true, "open choice"], ["B", [], false, "precise"]]);
check("a plan that is not JSON is refused", parsePlan("{not json"), undefined);
check("the old files-only answer is refused", parsePlan('{"A": ["app/X.java"]}'), undefined);
check("a plan missing its verdict is refused", parsePlan('{"A": {"files": [], "why": "x"}}'), undefined);
const verdict = { files: new Set<string>(), bmad: true, why: "a spike decides the scope" };
check("the planner decides an unlabelled story", buildMode(["afk"], verdict), { bmad: true, why: "a spike decides the scope" });
check("a bmad label forces BMAD", buildMode(["afk", "bmad"], { ...verdict, bmad: false }), { bmad: true, why: "labelled bmad" });
check("a no-bmad label forbids it", buildMode(["afk", "no-bmad"], verdict), { bmad: false, why: "labelled no-bmad" });
check("no-bmad wins over a bmad the harness wrote", buildMode(["afk", "bmad", "no-bmad"], verdict), { bmad: false, why: "labelled no-bmad" });
check("no verdict runs plain", buildMode(["afk"], undefined), { bmad: false, why: "the planner gave no verdict" });

// BMAD's two halt shapes, as bmad-build-auto's workflow.md writes them.
check("a halt in a spec reads its Auto Run Result",
  bmadOutcome("---\nstatus: blocked\n---\n\n# Story 7\n\n## Auto Run Result\n\nStatus: blocked\nBlocking condition: no epic spec found\n"),
  { status: "blocked", result: "Status: blocked\nBlocking condition: no epic spec found" });
check("a halt before any spec reads its result file, so the ticket gets the reason",
  bmadOutcome("---\nstatus: blocked\n---\n\n# BMad Build Auto Result\n\nStatus: blocked\nBlocking condition: unresolved review decisions\n"),
  { status: "blocked", result: "Status: blocked\nBlocking condition: unresolved review decisions" });
const specPhaseResult = "Status: ready-for-dev\nBlocking condition: none — halted after planning as instructed.";
check("a build that finished gives the reason it wrote",
  buildHaltReason("Status: blocked\nBlocking condition: tests red", true), "Status: blocked\nBlocking condition: tests red");
check("a build cut off before its completion signal says so, not the spec phase's stale result",
  buildHaltReason(specPhaseResult, false).includes("ready-for-dev"), false);

const OWNER = "tsukhani";
const BEFORE = "2026-10-01T09:00:00Z", LABELLED = "2026-10-01T10:00:00Z", LATER = "2026-10-01T11:00:00Z";
const labelled = (createdAt: string, login = OWNER) => ({ __typename: "LabeledEvent", createdAt, actor: { login }, label: { name: "afk" } });
const remark = (login: string, createdAt: string, edited?: { at: string; by: string }) => ({
  author: { login }, body: `${login} at ${createdAt}`, createdAt, lastEditedAt: edited?.at ?? null, editor: edited ? { login: edited.by } : null,
});
const issue = (over: Partial<Issue> = {}): Issue => ({
  number: 12, title: "Add a thing", body: "Do the thing.", updatedAt: LATER, author: { login: "stranger" },
  lastEditedAt: null, editor: null, labels: { nodes: [{ name: "afk" }] }, assignees: { nodes: [] },
  comments: { nodes: [] }, timelineItems: { nodes: [labelled(LABELLED)] }, ...over,
});
const vet = (i: Issue) => vetIssue(i, OWNER, "now");
check("a stranger's issue the owner labelled is story GH-12", vet(issue())?.key, "GH-12");
check("an issue someone else labelled afk is no story", vet(issue({ timelineItems: { nodes: [labelled(LABELLED, "collaborator")] } })), undefined);
check("comments from before the label, and the owner's from after it",
  vet(issue({ comments: { nodes: [remark("stranger", BEFORE), remark(OWNER, LATER), remark("stranger", LATER)] } }))?.comments.map((c) => c.body),
  [`stranger at ${BEFORE}`, `${OWNER} at ${LATER}`]);
check("a comment a stranger edited after the label is left out",
  vet(issue({ comments: { nodes: [remark("stranger", BEFORE, { at: LATER, by: "stranger" })] } }))?.comments.length, 0);
check("a body a stranger edited after the label is refused",
  vet(issue({ lastEditedAt: LATER, editor: { login: "stranger" } }))?.refused, "stranger edited the issue after you labelled it afk");
check("the owner's own later edit stands", vet(issue({ lastEditedAt: LATER, editor: { login: OWNER } }))?.refused, undefined);
check("an edit from before the label stands", vet(issue({ lastEditedAt: BEFORE, editor: { login: "stranger" } }))?.refused, undefined);
check("a title a stranger renamed after the label is refused",
  vet(issue({ timelineItems: { nodes: [labelled(LABELLED), { __typename: "RenamedTitleEvent", createdAt: LATER, actor: { login: "stranger" } }] } }))?.refused,
  "stranger renamed the issue after you labelled it afk");
check("labelling it again approves the issue as it now reads",
  vet(issue({ lastEditedAt: LATER, editor: { login: "stranger" }, timelineItems: { nodes: [labelled(LABELLED), labelled("2026-10-01T12:00:00Z")] } }))?.refused,
  undefined);

const declined = parsePlan('{"A": {"files": [], "bmad": false, "why": "x", "wontDo": " not this repository "}, "B": {"files": ["b"], "bmad": false, "why": "y", "wontDo": null}, "C": {"files": ["c"], "bmad": true, "why": "z"}}');
check("a declined story carries its reason, trimmed; null or absent means build",
  declined && [...declined].map(([k, p]) => [k, p.wontDo ?? "build"]), [["A", "not this repository"], ["B", "build"], ["C", "build"]]);
const JIRA = "h3. AFK factory";
check("a story the factory never declined is not overruled", overruled(ticket("a human note", OFFER), JIRA), false);
check("a story back in intake after the factory's won't-do was overruled",
  overruled(ticket(`${JIRA}: won't do\nIt is about another product.`, "it is not, build it"), JIRA), true);
check("GitHub's header counts the same way",
  overruled({ ...ticket(), comments: [{ author: OWNER, body: "### AFK factory: won't do\nGibberish." }] }, "### AFK factory"), true);

const gaveUp = (status: string, labels: string[]) => unblocked({ status: { name: status }, labels });
check("a story the factory gave up on is requeued once afk-blocked is gone, and not before",
  [gaveUp("In Progress", ["afk", "afk-blocked"]), gaveUp("In Progress", ["afk"]), gaveUp("In Progress", [])], [false, true, true]);
check("only an In Progress story is requeued: To Do is already in intake, Review and Done are not the factory's to move",
  [gaveUp("To Do", ["afk"]), gaveUp("Review", ["afk"]), gaveUp("Done", ["afk"])], [false, false, false]);

check("the factory owns JF keys and refuses JCLAW ones and another tracker's",
  ["JF-1", "JF-191", "JCLAW-1594", "GH-15", "JF-", "xJF-1", "JF-1a"].map(ownsKey), [true, true, false, false, false, false, false]);

const SPRINT = "project = JF AND sprint in openSprints() AND issuetype not in (Epic, Sub-task)";
const HOLD = '(labels is EMPTY OR labels not in (afk-blocked, wont-do, no-afk)) AND status = "To Do" AND (assignee is EMPTY OR assignee = currentUser()) ORDER BY rank';
check("with no afk epic, a story is taken by its own label alone", intakeJql([]), `${SPRINT} AND labels = afk AND ${HOLD}`);
check("an afk epic's stories are taken with the labelled ones", intakeJql(["JCLAW-538", "JCLAW-902"]),
  `${SPRINT} AND (labels = afk OR "Epic Link" in (JCLAW-538, JCLAW-902)) AND ${HOLD}`);

// Why a blocker is no candidate, with a fake epic read that counts its calls.
const epicReads: string[][] = [];
const why = (labels: string[], status: string, epic: string[] = []) =>
  notCandidate({ labels, status }, async () => (epicReads.push(labels), epic));
check("why an open blocker is no candidate: a label that holds it, then no afk, then its status, else intake",
  await Promise.all([why(["no-afk"], "To Do"), why(["afk", "wont-do"], "To Do"), why(["afk-blocked"], "To Do"), why(["bmad"], "To Do"),
    why(["afk"], "In Progress"), why([], "Review", ["afk"]), why(["afk"], "To Do"), why([], "To Do", ["afk"])]),
  ["labelled no-afk", "labelled wont-do", "labelled afk-blocked", "not labelled afk", "In Progress", "Review", "outside intake", "outside intake"]);
check("…reading the epic only for a story whose own labels neither hold it nor carry afk", epicReads, [["bmad"], [], []]);
epicReads.length = 0;
check("a label that holds a story wins over its epic's afk and its status, and its epic is not read",
  [await why(["no-afk"], "In Progress", ["afk"]), epicReads], ["labelled no-afk", []]);
check("an epic without afk does not make its story one", await why([], "To Do", ["afk-merge"]), "not labelled afk");
const link = (type: string, side: "inwardIssue" | "outwardIssue", key: string, status: string, category: string) =>
  ({ type: { name: type }, [side]: { key, fields: { status: { name: status, statusCategory: { key: category } } } } });
const links = [link("Blocks", "outwardIssue", "JCLAW-1346", "To Do", "new"), link("Blocks", "inwardIssue", "JCLAW-1377", "To Do", "new"),
  link("Blocks", "inwardIssue", "JCLAW-1365", "Done", "done"), link("Relates", "inwardIssue", "JCLAW-9", "To Do", "new"),
  link("Blocks", "inwardIssue", "JF-170", "In Progress", "indeterminate")];
const nothingLanded = () => false;
check("a Blocks link with an inward issue is a blocker, Done or not; an outward one or another link type is not", blockersOf(links, nothingLanded),
  [{ key: "JCLAW-1377", status: "To Do", done: false }, { key: "JCLAW-1365", status: "Done", done: true }, { key: "JF-170", status: "In Progress", done: false }]);
check("…and a blocker's own blockers are the open ones, another project's included",
  [openBlockersOf(links, nothingLanded), openBlockersOf(undefined, nothingLanded)], [["JCLAW-1377", "JF-170"], []]);
// Done waits for a release (JF-504), so a blocker in Review whose work is on main clears (JF-505); one still In
// Progress holds even when a first commit naming it has landed, since its work may not all be there yet.
const inReview = [link("Blocks", "inwardIssue", "JF-501", "Review", "indeterminate"),
  link("Blocks", "inwardIssue", "JF-502", "Review", "indeterminate"), link("Blocks", "inwardIssue", "JF-503", "Done", "done"),
  link("Blocks", "inwardIssue", "JF-504", "In Progress", "indeterminate")];
const lookedUp: string[] = [];
const onMain = (key: string) => {
  lookedUp.push(key);
  return key === "JF-501" || key === "JF-504";
};
check("a blocker in Review whose work landed on main clears, one that has not holds, one In Progress holds though its work "
  + "landed, and only those in Review are looked up",
  [blockersOf(inReview, onMain).map((b) => [b.key, b.done]), openBlockersOf(inReview, onMain), blockedReason(blockersOf(inReview, onMain)),
    [...new Set(lookedUp)]],
  [[["JF-501", true], ["JF-502", false], ["JF-503", true], ["JF-504", false]], ["JF-502", "JF-504"],
    "blocked by JF-502 (Review), JF-504 (In Progress)", ["JF-501", "JF-502"]]);

const MERGE = "project = JF AND labels in (afk) AND status = Review";
check("with no afk-merge epic, a story merges by its own label, and one already merged never again", mergeJql([]),
  `${MERGE} AND labels = afk-merge AND labels not in (no-afk-merge, afk-merged) ORDER BY rank`);
check("an afk-merge epic's stories merge with the labelled ones", mergeJql(["JCLAW-538"]),
  `${MERGE} AND (labels = afk-merge OR "Epic Link" in (JCLAW-538)) AND labels not in (no-afk-merge, afk-merged) ORDER BY rank`);
check("a story in review is one whose branch waits for the operator, not one merged and waiting for a release", inReviewJql,
  "project = JF AND labels in (afk, afk-review) AND status = Review AND labels not in (afk-merged)");
const merged = (who: string, at: string) => ({ __typename: "LabeledEvent", createdAt: at, actor: { login: who }, label: { name: "afk-merge" } });
check("afk-merge counts when the owner applied it last", ownerApplied(issue({ timelineItems: { nodes: [merged("stranger", BEFORE), merged(OWNER, LATER)] } }), OWNER, "afk-merge"), true);
check("afk-merge from anyone else does not", ownerApplied(issue({ timelineItems: { nodes: [merged(OWNER, BEFORE), merged("stranger", LATER)] } }), OWNER, "afk-merge"), false);
check("a closed issue has landed", issueLanded({ state: "closed", labels: [] }), true);
check("an open issue labelled afk-merged has landed", issueLanded({ state: "open", labels: [{ name: "afk" }, { name: "afk-merged" }] }), true);
check("an open issue still in review has not", issueLanded({ state: "open", labels: [{ name: "afk" }, { name: "afk-review" }] }), false);
check("a story finished by hand that landed drops its in-flight labels and is marked merged", settleLabels(true),
  { remove: ["afk-running", "afk-review"], add: ["afk-merged"] });
check("one closed without landing drops them and is not marked merged", settleLabels(false),
  { remove: ["afk-running", "afk-review"], add: [] });

const brief = (met: boolean[]) => ({ brief: { acceptanceCriteria: met.map((m, i) => ({ criterion: `AC ${i + 1}`, met: m })) } });
check("a clean report with ordinary files may merge", mergeVerdict(brief([true, true]), [], []), undefined);
check("no report: another harness built it", mergeVerdict(undefined, [], []), "this harness has no report for it, so another developer's factory built it");
check("an unvalidated brief is refused", mergeVerdict({}, [], []), "the agent's brief did not validate, so its acceptance criteria are unconfirmed");
check("an unmet criterion is refused", mergeVerdict(brief([true, false]), [], []), "acceptance criteria not met: AC 2");
check("files that run on the Mac need a human", mergeVerdict(brief([true]), [".githooks/pre-push"], []),
  "it changes files that run on your Mac once merged, which a human must read first: .githooks/pre-push");
check("trust-boundary code needs a human, whatever the label says",
  mergeVerdict(brief([true]), [], ["app/agents/DangerousActionGate.java", "app/utils/SsrfGuard.java"]),
  "it changes trust-boundary code, which a human must review first: app/agents/DangerousActionGate.java, app/utils/SsrfGuard.java");
check("a branch with both kinds is refused for the files that run on the Mac first",
  mergeVerdict(brief([true]), ["jclaw.sh"], ["install.sh"]),
  "it changes files that run on your Mac once merged, which a human must read first: jclaw.sh");

// The brief's pre-existing defects: the schema accepts the older shape, each location is filed once, and the comment
// section renders exactly.
const markup = { code: (t: string) => `{{${t}}}`, heading: (t: string) => `h3. ${t}`, bullet: (t: string) => `* ${t}`, met: "(/)", unmet: "(x)" };
const briefJson = { summary: "s", acceptanceCriteria: [{ criterion: "AC 1", met: true, evidence: "XTest.proves" }], decisions: [], risks: [], testsRun: [] };
const oneOld = [{ location: "app/utils/X.java:12", defect: "the guard reads the raw path" }];
check("a brief without preExisting still validates, as an empty list", Brief.safeParse(briefJson).data?.preExisting, []);
check("a brief keeps the pre-existing defects it lists", Brief.safeParse({ ...briefJson, preExisting: oneOld }).data?.preExisting, oneOld);
check("a pre-existing defect without its location does not validate", Brief.safeParse({ ...briefJson, preExisting: [{ defect: "d" }] }).success, false);
const TRAILER = "The branch did not introduce these, so they do not block it. Each is filed as a story labelled {{factory-found}}, outside any sprint, so the factory builds none until you plan it into one.";
check("no pre-existing defects add no section", preExistingSection([], markup), []);
check("a filed and an already-filed defect render under their own heading, each with its location and key",
  preExistingSection([{ ...oneOld[0], filed: "JF-9" }, { location: "app/Y.java:3", defect: "d", filed: "JF-4", already: true }], markup),
  ["", "h3. Pre-existing, left unchanged", "* {{app/utils/X.java:12}}: the guard reads the raw path (filed as JF-9)",
    "* {{app/Y.java:3}}: d (already filed as JF-4)", TRAILER]);
check("an unfiled defect names why and asks for it by hand", preExistingSection([{ ...oneOld[0], error: "Jira POST: 503" }], markup),
  ["", "h3. Pre-existing, left unchanged", "* {{app/utils/X.java:12}}: the guard reads the raw path (not filed: Jira POST: 503)", TRAILER,
    "File the ones marked not filed by hand."]);

check("a finding's summary gives back its location", findingLocation(findingSummary(oneOld[0])), "app/utils/X.java:12");
check("a summary the factory did not write has no location", [findingLocation("Fix the login page: it 500s"), findingLocation("Pre-existing defect at nowhere")], [undefined, undefined]);
const longSummary = findingSummary({ location: "app/Z.java:1", defect: "x".repeat(300) });
check("a long defect is cut to Jira's 255-character summary and keeps its location", [longSummary.length, longSummary.endsWith("…"), findingLocation(longSummary)], [255, true, "app/Z.java:1"]);

const source = { key: "JF-7", summary: "Do it", description: "", labels: [], blockedBy: [], updated: "", fetchedAt: "", comments: [] };
const fakeTracker = (known: Record<string, string>, failOn?: string, listing?: Error) => {
  const filedNow: string[] = [];
  const t: FindingsTracker = {
    filedFindings: async () => { if (listing) throw listing; return new Map(Object.entries(known)); },
    fileFinding: async (_s, f: Finding) => { if (f.location === failOn) throw new Error("Jira POST /rest/api/2/issue: 400 bad\nmore"); filedNow.push(f.location); return `JF-${100 + filedNow.length}`; },
  };
  return { t, filedNow };
};
const findA = { location: "app/A.java:1", defect: "a" }, findB = { location: "app/B.java:2", defect: "b" };
{
  const { t, filedNow } = fakeTracker({});
  check("nothing found files nothing and asks nothing", [await fileFindings(t, source, []), filedNow], [[], []]);
}
{
  const { t, filedNow } = fakeTracker({ "app/A.java:1": "JF-50" });
  check("a location filed before is not filed again; a new one is", [await fileFindings(t, source, [findA, findB]), filedNow],
    [[{ ...findA, filed: "JF-50", already: true }, { ...findB, filed: "JF-101" }], ["app/B.java:2"]]);
}
{
  const { t, filedNow } = fakeTracker({});
  check("the same location twice in one brief is filed once", [await fileFindings(t, source, [findA, { ...findA, defect: "again" }]), filedNow],
    [[{ ...findA, filed: "JF-101" }, { ...findA, defect: "again", filed: "JF-101", already: true }], ["app/A.java:1"]]);
}
{
  const { t, filedNow } = fakeTracker({}, "app/A.java:1");
  check("one filing that fails leaves the others filed, with the first line of its error", [await fileFindings(t, source, [findA, findB]), filedNow],
    [[{ ...findA, error: "Jira POST /rest/api/2/issue: 400 bad" }, { ...findB, filed: "JF-101" }], ["app/B.java:2"]]);
}
{
  const { t, filedNow } = fakeTracker({}, undefined, new Error("Jira GET /rest/api/2/search: 401"));
  check("when the filed ones cannot be listed, nothing is filed, so nothing is filed twice", [await fileFindings(t, source, [findA]), filedNow],
    [[{ ...findA, error: "Jira GET /rest/api/2/search: 401" }], []]);
}
const withOld: Report = { brief: { ...briefJson, preExisting: oneOld } as Report["brief"] };
check("pre-existing defects do not refuse auto-merge", mergeVerdict(withOld, [], []), undefined);

// The board: one transition per state, what moves `since`, retention at its boundary, and the document's shape.
const T0 = new Date("2026-10-01T10:00:00.000Z"), T1 = new Date("2026-10-01T11:00:00.000Z"), T2 = new Date("2026-10-01T12:00:00.000Z");
const entering = (next: State) => transition(undefined, "JCLAW-7", next, T0, { summary: "Do it", autoMerge: true });
check("waiting carries its reason", entering({ state: "waiting", reason: "all 2 slots are busy" }),
  { key: "JCLAW-7", summary: "Do it", source: "jira", autoMerge: true, state: "waiting", reason: "all 2 slots are busy", since: T0.toISOString() });
const blockedWait = entering({ state: "waiting", reason: "blocked by JCLAW-6 (To Do), JCLAW-5 (In Progress)", blockedBy: ["JCLAW-6", "JCLAW-5"] })!;
check("waiting on blockers names their keys beside the reason", blockedWait,
  { key: "JCLAW-7", summary: "Do it", source: "jira", autoMerge: true, state: "waiting", reason: "blocked by JCLAW-6 (To Do), JCLAW-5 (In Progress)", blockedBy: ["JCLAW-6", "JCLAW-5"], since: T0.toISOString() });
check("…and drops them when it waits for another reason, keeping since",
  transition(blockedWait, "JCLAW-7", { state: "waiting", reason: "all 2 slots are busy" }, T1),
  { key: "JCLAW-7", summary: "Do it", source: "jira", autoMerge: true, state: "waiting", reason: "all 2 slots are busy", since: T0.toISOString() });
check("…and when one blocker turns Done, the other stays",
  transition(blockedWait, "JCLAW-7", { state: "waiting", reason: "blocked by JCLAW-6 (To Do)", blockedBy: ["JCLAW-6"] }, T1),
  { key: "JCLAW-7", summary: "Do it", source: "jira", autoMerge: true, state: "waiting", reason: "blocked by JCLAW-6 (To Do)", blockedBy: ["JCLAW-6"], since: T0.toISOString() });
check("running carries its phase and when it started", entering({ state: "running", phase: "gate-1" }),
  { key: "JCLAW-7", summary: "Do it", source: "jira", autoMerge: true, state: "running", phase: "gate-1", phaseStartedAt: T0.toISOString(), since: T0.toISOString() });
check("review carries nothing more", entering({ state: "review" }),
  { key: "JCLAW-7", summary: "Do it", source: "jira", autoMerge: true, state: "review", since: T0.toISOString() });
check("blocked carries why the factory gave up", entering({ state: "blocked", reason: "the implementer made no commits" }),
  { key: "JCLAW-7", summary: "Do it", source: "jira", autoMerge: true, state: "blocked", reason: "the implementer made no commits", since: T0.toISOString() });
check("refused carries the auto-merge refusal", entering({ state: "refused", reason: "acceptance criteria not met: AC 2" }),
  { key: "JCLAW-7", summary: "Do it", source: "jira", autoMerge: true, state: "refused", reason: "acceptance criteria not met: AC 2", since: T0.toISOString() });
check("merged by the factory carries its merge commit", entering({ state: "merged", sha: "abc123", by: "factory" }),
  { key: "JCLAW-7", summary: "Do it", source: "jira", autoMerge: true, state: "merged", sha: "abc123", by: "factory", since: T0.toISOString() });
check("merged by hand names the operator", entering({ state: "merged", sha: null, by: "operator" }),
  { key: "JCLAW-7", summary: "Do it", source: "jira", autoMerge: true, state: "merged", sha: null, by: "operator", since: T0.toISOString() });
check("a GitHub issue's source is github", transition(undefined, "GH-12", { state: "review" }, T0)?.source, "github");

const gate1 = entering({ state: "running", phase: "gate-1" })!;
const repair = transition(gate1, "JCLAW-7", { state: "running", phase: "repair-1" }, T1)!;
check("a new phase moves phaseStartedAt, not since", [repair.since, repair.state === "running" && repair.phaseStartedAt], [T0.toISOString(), T1.toISOString()]);
check("the same phase again changes nothing", transition(repair, "JCLAW-7", { state: "running", phase: "repair-1" }, T2), undefined);
const reviewed = transition(repair, "JCLAW-7", { state: "review" }, T2)!;
check("leaving running moves since and drops the phase", reviewed, { key: "JCLAW-7", summary: "Do it", source: "jira", autoMerge: true, state: "review", since: T2.toISOString() });
const waited = entering({ state: "waiting", reason: "all 2 slots are busy" })!;
const rewaited = transition(waited, "JCLAW-7", { state: "waiting", reason: "app/X.java is changed by JCLAW-5 (in review)" }, T1)!;
check("a new reason for the same state keeps since", [rewaited.since, rewaited.state === "waiting" && rewaited.reason], [T0.toISOString(), "app/X.java is changed by JCLAW-5 (in review)"]);
check("a state without its description keeps the old one", [transition(waited, "JCLAW-7", { state: "review" }, T1)?.summary], ["Do it"]);

const at = (ms: number) => new Date(T0.getTime() + ms);
const blockedAt = entering({ state: "blocked", reason: "x" })!, mergedAt = entering({ state: "merged", sha: "abc", by: "factory" })!;
check("merged and blocked stay until 14 days, and leave at 14 days",
  [expired(blockedAt, at(RETENTION_MS - 1)), expired(blockedAt, at(RETENTION_MS)), expired(mergedAt, at(RETENTION_MS - 1)), expired(mergedAt, at(RETENTION_MS))],
  [false, true, false, true]);
check("review, refused and waiting never age out",
  (["review", "refused", "waiting"] as const).map((state) => expired({ ...blockedAt, state, reason: "x" } as Entry, at(10 * RETENTION_MS))), [false, false, false]);

check("auto-merge from the story's label, its epic's, and not when exempted",
  [autoMerges({ labels: ["afk", "afk-merge"] }), autoMerges({ labels: ["afk"], parent: { labels: ["afk", "afk-merge"] } }),
    autoMerges({ labels: ["afk", "no-afk-merge"], parent: { labels: ["afk-merge"] } }), autoMerges({ labels: ["afk-merge", "no-afk-merge"] }),
    autoMerges({ labels: ["afk"], parent: { labels: ["afk"] } })],
  [true, true, false, false, false]);

const home = fs.mkdtempSync(path.join(os.tmpdir(), "jclaw-board-check-"));
const boardLogs = path.join(home, "logs"), boardFile = path.join(home, "board.json");
fs.mkdirSync(boardLogs);
for (const f of ["JCLAW-1-build.log", "JCLAW-1-report.json", "JCLAW-10-build.log", "factory.log", "plan.log"]) fs.writeFileSync(path.join(boardLogs, f), "");
const settings = { FACTORY_MAX_PARALLEL: 2, FACTORY_CPUS: 6, FACTORY_POLL_SECONDS: 120, FACTORY_MODEL: "claude-opus-5-5" };
const newBoard = () => new Board({ file: boardFile, logs: boardLogs, pid: 4242, startedAt: T0, settings, enabled: true });
const board = newBoard();
board.main = "f".repeat(40);
board.set("JCLAW-1", { state: "running", phase: "picked-up" }, { summary: "One", autoMerge: false }, T0);
board.set("JCLAW-10", { state: "waiting", reason: "blocked by JCLAW-1 (In Progress)", blockedBy: ["JCLAW-1"] }, { summary: "Ten", autoMerge: true }, T1);
board.set("JCLAW-1", { state: "running", phase: "build" }, undefined, T2);
const written = JSON.parse(fs.readFileSync(boardFile, "utf8"));
check("the document carries exactly its fields, with no blockers before a walk", [Object.keys(written), written.blockers],
  [["schema", "updatedAt", "harness", "settings", "stories", "blockers"], []]);
check("…with the harness and its effective settings", [written.schema, written.updatedAt, written.harness, written.settings],
  [1, T2.toISOString(), { pid: 4242, startedAt: T0.toISOString(), main: "f".repeat(40) }, settings]);
check("stories by most recent change, each with only its own logs",
  written.stories.map((s: Story) => [s.key, s.state, s.logs]), [["JCLAW-1", "running", ["JCLAW-1-build.log", "JCLAW-1-report.json"]], ["JCLAW-10", "waiting", ["JCLAW-10-build.log"]]]);
check("a story entry carries exactly its fields", Object.keys(written.stories[0]).sort(),
  ["autoMerge", "key", "logs", "phase", "phaseStartedAt", "since", "source", "state", "summary"]);
check("a waiting story blocked by another names it", Object.keys(written.stories[1]).sort(),
  ["autoMerge", "blockedBy", "key", "logs", "reason", "since", "source", "state", "summary"]);
board.blockers = [
  { key: "JCLAW-40", summary: "Forty", status: "In Progress", reason: "labelled no-afk", blockedBy: ["JCLAW-41"] },
  { key: "JCLAW-10", summary: "Ten", status: "To Do", reason: "outside intake", blockedBy: [] },
];
board.write(T2);
check("a blocker carries exactly its fields, and one the board holds as a story is left out, so each appears once",
  JSON.parse(fs.readFileSync(boardFile, "utf8")).blockers,
  [{ key: "JCLAW-40", summary: "Forty", status: "In Progress", reason: "labelled no-afk", blockedBy: ["JCLAW-41"] }]);
board.set("JCLAW-2", { state: "blocked", reason: "x" }, { summary: "Two" }, T0);
check("a blocked story leaves the next write after 14 days", board.document(at(RETENTION_MS)).stories.map((s) => s.key), ["JCLAW-1", "JCLAW-10"]);
board.set("JCLAW-3", { state: "running", phase: "gate-merge" }, { summary: "Three" }, T2);
board.write(T2);
const restarted = newBoard();
restarted.load();
check("a restart keeps the last blockers until a walk replaces them", restarted.document(T2).blockers,
  [{ key: "JCLAW-40", summary: "Forty", status: "In Progress", reason: "labelled no-afk", blockedBy: ["JCLAW-41"] }]);
check("a restart keeps the order; a story left running waits, and one left landing is back in review",
  restarted.document(T2).stories.map((s) => [s.key, s.state]), [["JCLAW-3", "review"], ["JCLAW-1", "waiting"], ["JCLAW-10", "waiting"]]);
restarted.set("JCLAW-4", { state: "running", phase: "implement" }, { summary: "Four" }, T2);
restarted.abandoned("JCLAW-4", "its last run stopped before it finished", T2);
restarted.abandoned("JCLAW-3", "not running, so not touched", T2);
restarted.set("JCLAW-5", { state: "running", phase: "merge" }, { summary: "Five" }, T2);
restarted.abandoned("JCLAW-5", "a landing goes back to review", T2);
check("a run that ended without reporting waits, or is back in review from a landing; anything else is left alone",
  restarted.document(T2).stories.filter((s) => ["JCLAW-3", "JCLAW-4", "JCLAW-5"].includes(s.key)).map((s) => [s.key, s.state, "reason" in s ? s.reason : undefined]),
  [["JCLAW-5", "review", undefined], ["JCLAW-4", "waiting", "its last run stopped before it finished"], ["JCLAW-3", "review", undefined]]);
check("a disabled board writes nothing", (() => {
  const other = path.join(home, "plan-only.json");
  new Board({ file: other, logs: boardLogs, pid: 1, startedAt: T0, settings, enabled: false }).set("JCLAW-1", { state: "review" });
  return fs.existsSync(other);
})(), false);

// A reader in another process, racing a writer that replaces a large board as fast as it can, must never see a partial one.
const race = path.join(home, "race.json");
const big = (n: number) => JSON.stringify({ schema: 1, n, stories: Array.from({ length: 4000 }, (_, i) => ({ key: `JCLAW-${i}`, summary: "x".repeat(40) })) });
writeAtomically(race, big(0));
const reader = spawn(process.execPath, ["-e", `
  const fs = require("node:fs");
  let reads = 0, torn = 0;
  process.stdout.write("ready\\n");
  const until = Date.now() + 1500;
  while (Date.now() < until) {
    try { JSON.parse(fs.readFileSync(${JSON.stringify(race)}, "utf8")); } catch { torn++; }
    reads++;
  }
  process.stdout.write(JSON.stringify({ reads, torn }));
`]);
let out = "";
reader.stdout.on("data", (d) => (out += d));
await new Promise<void>((resolve) => reader.stdout.once("data", () => resolve()));
let writes = 0;
for (const until = Date.now() + 1500; Date.now() < until; ) writeAtomically(race, big(++writes));
await new Promise((resolve) => reader.on("exit", resolve));
const raced = JSON.parse(out.slice(out.indexOf("{")));
check("a reader racing the writer always parses a complete board", [writes > 50, raced.reads > 50, raced.torn], [true, true, 0]);
check("the temporary file does not outlive the write", fs.readdirSync(home).filter((f) => f.endsWith(".tmp")), []);
fs.rmSync(home, { recursive: true, force: true });

// The walk over the open stories the factory will not build, against a fake fetch that records what it was asked.
const outsideStory = (key: string, reason: string, blockedBy: string[] = [], done = false): Blocker =>
  ({ key, summary: `Summary of ${key}`, status: done ? "Done" : "To Do", done, reason, blockedBy });
const waitingOn = (key: string, ...blockers: (string | [string, "done"])[]) =>
  ({ key, blockedBy: blockers.map((b) => (typeof b === "string" ? { key: b, done: false } : { key: b[0], done: true })) });
const walk = async (stories: Blocker[], candidates: ReturnType<typeof waitingOn>[], known: string[] = [], limit?: number) => {
  const byKey = new Map(stories.map((b) => [b.key, b]));
  const fetched: string[] = [];
  const found = await outsideBlockers(candidates, (k) => known.includes(k), async (k) => (fetched.push(k), byKey.get(k)), limit);
  return { found: found.map((b) => [b.key, b.reason, b.blockedBy]), fetched };
};
const NO_AFK = "labelled no-afk";
const today = [outsideStory("JCLAW-1380", NO_AFK, ["JCLAW-1377", "JCLAW-1378"]), outsideStory("JCLAW-1377", NO_AFK), outsideStory("JCLAW-1378", NO_AFK)];
const chain = [waitingOn("JCLAW-1346", "JCLAW-1380", ["JCLAW-1365", "done"]), waitingOn("JCLAW-1347", "JCLAW-1346"), waitingOn("JCLAW-1351", "JCLAW-1347"),
  waitingOn("JCLAW-1381", "JCLAW-1346"), waitingOn("JCLAW-1382", "JCLAW-1381")];
check("the chain behind JCLAW-1380 lists it and the two stories behind it, each read once; candidates and Done links are not read",
  await walk(today, chain), {
    found: [["JCLAW-1380", NO_AFK, ["JCLAW-1377", "JCLAW-1378"]], ["JCLAW-1377", NO_AFK, []], ["JCLAW-1378", NO_AFK, []]],
    fetched: ["JCLAW-1380", "JCLAW-1377", "JCLAW-1378"],
  });
check("a blocker that turned Done since the candidate was read is left out, and what blocks it is not read",
  await walk([outsideStory("JCLAW-1380", NO_AFK, ["JCLAW-1377"], true), ...today.slice(1)], chain), { found: [], fetched: ["JCLAW-1380"] });
check("a blocker the board already holds is not read; a story with no source is left out",
  await walk([outsideStory("X-2", "outside intake")], [waitingOn("A", "B", "X-2", "GH-9")], ["B"]), { found: [["X-2", "outside intake", []]], fetched: ["X-2", "GH-9"] });
check("a cycle among blockers reads each once and ends",
  await walk([outsideStory("X", "not labelled afk", ["Y"]), outsideStory("Y", "In Progress", ["X", "A"])], [waitingOn("A", "X")]),
  { found: [["X", "not labelled afk", ["Y"]], ["Y", "In Progress", ["X", "A"]]], fetched: ["X", "Y"] });
const long = Array.from({ length: BLOCKER_LIMIT + 10 }, (_, i) => outsideStory(`O-${i}`, NO_AFK, [`O-${i + 1}`]));
check("a chain longer than the limit stops after the limit's reads", (await walk(long, [waitingOn("A", "O-0")])).fetched.length, BLOCKER_LIMIT);
check("…and so does one wide level", (await walk(long, [waitingOn("A", ...long.map((b) => b.key))])).found.length, BLOCKER_LIMIT);
const three = [outsideStory("O-0", NO_AFK, ["O-1"]), outsideStory("O-1", NO_AFK, ["O-2"]), outsideStory("O-2", NO_AFK)];
check("the limit is exact: a chain of exactly the limit is read in full", await walk(three, [waitingOn("A", "O-0")], [], 3),
  { found: [["O-0", NO_AFK, ["O-1"]], ["O-1", NO_AFK, ["O-2"]], ["O-2", NO_AFK, []]], fetched: ["O-0", "O-1", "O-2"] });
check("a read that fails rejects the walk, for the caller to keep its last list",
  await outsideBlockers([waitingOn("A", "X")], () => false, async () => { throw new Error("Jira GET /rest/api/2/issue/X: 503"); }).then(() => "resolved", (e: Error) => e.message),
  "Jira GET /rest/api/2/issue/X: 503");

// What a poll leaves on the board: the walk's list, or the last one when the walk failed or a source went unread.
const lastList: BoardBlocker[] = [{ key: "JCLAW-1380", summary: "s", status: "To Do", reason: NO_AFK, blockedBy: [] }];
const walked: BoardBlocker[] = [{ key: "JCLAW-1377", summary: "t", status: "To Do", reason: NO_AFK, blockedBy: [] }];
let walks = 0;
const counted = (result: () => Promise<BoardBlocker[]>) => () => (walks++, result());
check("a walk that succeeds replaces the list, even with nothing", [await nextBlockers(lastList, false, counted(async () => walked)), await nextBlockers(lastList, false, counted(async () => []))],
  [{ blockers: walked }, { blockers: [] }]);
const failedWalk = await nextBlockers(lastList, false, counted(async () => { throw new Error("Jira GET /rest/api/2/issue/JF-170: 404"); }));
check("a walk that fails keeps the last list and says why", [failedWalk.blockers, (failedWalk.failure as Error).message], [lastList, "Jira GET /rest/api/2/issue/JF-170: 404"]);
check("a source that went unread keeps the last list without walking", [await nextBlockers(lastList, true, counted(async () => walked)), walks],
  [{ blockers: lastList }, 3]);

// The waiting state round() gives a candidate: its open blockers named, whatever it waits for.
const links2 = [{ key: "JCLAW-1380", status: "To Do", done: false }, { key: "JCLAW-1365", status: "Done", done: true }];
check("one open and one Done blocker: the reason and blockedBy name only the open one",
  [blockedReason(links2), waitingFor(blockedReason(links2)!, links2)],
  ["blocked by JCLAW-1380 (To Do)", { state: "waiting", reason: "blocked by JCLAW-1380 (To Do)", blockedBy: ["JCLAW-1380"] }]);
check("a candidate held for an overload still names its open blockers",
  waitingFor("the model API was overloaded; eligible again at 2026-10-05T20:50:00.000Z", links2),
  { state: "waiting", reason: "the model API was overloaded; eligible again at 2026-10-05T20:50:00.000Z", blockedBy: ["JCLAW-1380"] });
check("every blocker Done: no blocked reason, and a wait names none", [blockedReason([links2[1]!]), waitingFor("all 2 slots are busy", [links2[1]!])],
  [undefined, { state: "waiting", reason: "all 2 slots are busy" }]);

// Model-API overloads: which phase logs count, the backoff, the third strike, the reset, and a restart in between.
const run = (...lines: string[]) => `\n--- Run started: 2026-10-05T20:30:00.000Z ---\n${lines.join("\n")}\n`;
const OVERLOADED = "API Error: Repeated 529 Overloaded errors. The API is at capacity — this is usually temporary.";
check("Claude Code's 529 line is an overload", transientApiFailure(run("Bash(ls)", "working on it", OVERLOADED)), OVERLOADED);
check("a 500, 502, 503 or 504, an overloaded_error and a rate limit count, cut before their JSON body",
  ["API Error: 500 {\"type\":\"error\"}", "API Error: 502 Bad Gateway", "API Error: 503", "API Error: 504 Gateway Timeout",
    "API Error: 529 {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\"}}", "API Error: Request rejected (429) · rate_limit_error"]
    .map((l) => transientApiFailure(run(l))),
  ["API Error: 500", "API Error: 502 Bad Gateway", "API Error: 503", "API Error: 504 Gateway Timeout", "API Error: 529", "API Error: Request rejected (429) · rate_limit_error"]);
check("a 400, a 401 and an ordinary failure are not",
  ["API Error: 400 {\"type\":\"invalid_request_error\"}", "API Error: 401 authentication_error", "Error: the implementer made no commits", "the agent wrote about a 503"]
    .map((l) => transientApiFailure(run(l))), [undefined, undefined, undefined, undefined]);
check("only the last run counts: an earlier run's overload does not", transientApiFailure(run(OVERLOADED) + run("Edit(app/X.java)", "Error: boom")), undefined);
check("an overload Claude Code recovered from early in the run does not",
  transientApiFailure(run(OVERLOADED, ...Array.from({ length: 12 }, (_, i) => `step ${i}`))), undefined);

const overloadHome = fs.mkdtempSync(path.join(os.tmpdir(), "jclaw-overload-check-"));
const overloadFile = path.join(overloadHome, "overloads.json");
const O0 = new Date("2026-10-05T20:40:00.000Z"), MIN = 60 * 1000;
const later = (ms: number) => new Date(O0.getTime() + ms);
const overloads = new Overloads(overloadFile);
const first = afterFailure(overloads, "JCLAW-1", run("working", OVERLOADED), O0);
check("an overload failure requeues the story for 10 minutes", first && [first.verdict, first.line],
  [{ requeue: true, count: 1, until: later(BACKOFF_MS) }, OVERLOADED]);
check("a non-overload failure blocks, and is not counted", [afterFailure(overloads, "JCLAW-2", run("Error: boom"), O0), afterFailure(overloads, "JCLAW-2", undefined, O0)],
  [undefined, undefined]);
check("…so the story it blocked is not held", overloads.holding("JCLAW-2", O0), undefined);
const story1 = { key: "JCLAW-1" }, other = { key: "JCLAW-3" };
const roundAt = (ms: number) => { const r = overloads.split([story1, other], later(ms)); return [r.ready.map((x) => x.key), r.held.map((h) => [h.story.key, h.until.toISOString()])]; };
check("the backoff keeps the requeued story out of a round 1 ms too soon; others still start",
  roundAt(BACKOFF_MS - 1), [["JCLAW-3"], [["JCLAW-1", later(BACKOFF_MS).toISOString()]]]);
check("…and lets it in at 10 minutes, and after", [roundAt(BACKOFF_MS)[0], roundAt(BACKOFF_MS + MIN)[0]], [["JCLAW-1", "JCLAW-3"], ["JCLAW-1", "JCLAW-3"]]);
check("the board's reason names the overload and when it is eligible again", overloadReason(later(BACKOFF_MS)),
  "the model API was overloaded; eligible again at 2026-10-05T20:50:00.000Z");
const restartedOverloads = new Overloads(overloadFile);
check("a restart keeps the count: the second overload backs off 20 minutes",
  afterFailure(restartedOverloads, "JCLAW-1", run(OVERLOADED), later(BACKOFF_MS))?.verdict, { requeue: true, count: 2, until: later(3 * BACKOFF_MS) });
check("the third consecutive overload blocks", afterFailure(restartedOverloads, "JCLAW-1", run(OVERLOADED), later(3 * BACKOFF_MS))?.verdict, { requeue: false, count: 3 });
check("…and forgets the count, so an operator's retry starts afresh",
  [overloads.holding("JCLAW-1", later(3 * BACKOFF_MS)), overloads.failed("JCLAW-1", O0)], [undefined, { requeue: true, count: 1, until: later(BACKOFF_MS) }]);
overloads.failed("JCLAW-1", O0);
overloads.completed("JCLAW-1");
check("a completed phase resets the count: two overloads, a completion, then one more requeues as the first",
  overloads.failed("JCLAW-1", O0), { requeue: true, count: 1, until: later(BACKOFF_MS) });
check("…and clears the backoff along with the count", (overloads.completed("JCLAW-1"), overloads.holding("JCLAW-1", O0)), undefined);
check("every agent phase resets the count; no gate does, or a passing gate-1 would reset a review's overloads forever",
  ["spec", "build", "implement", "rework", "repair-1", "review", "brief", "gate-1", "gate-2", "gate-review", "gate-merge"].map(resetsOverloads),
  [true, true, true, true, true, true, true, false, false, false, false]);
check("completing a story that never overloaded writes nothing", (overloads.completed("JCLAW-9"), JSON.parse(fs.readFileSync(overloadFile, "utf8"))), {});
check("a missing state file means no overloads", new Overloads(path.join(overloadHome, "absent.json")).holding("JCLAW-1", O0), undefined);
fs.rmSync(overloadHome, { recursive: true, force: true });

// Jenkins' build of main after the factory's merges, against a scripted Jenkins that runs one build at a time.
const buildHome = fs.mkdtempSync(path.join(os.tmpdir(), "jclaw-main-build-check-"));
const dueFile = path.join(buildHome, "main-build-due");
const jenkins = { main: "", running: undefined as string | undefined, built: [] as string[], asked: 0 };
const scripted = async (): Promise<Asked> => {
  jenkins.asked++;
  if (jenkins.built.at(-1) === jenkins.main) return { code: 0, said: "green" };
  if (jenkins.running) return { code: 3, said: "busy" };
  jenkins.running = jenkins.main;
  return { code: 0, said: `started ${jenkins.main}` };
};
const finishes = () => {
  if (jenkins.running) jenkins.built.push(jenkins.running);
  jenkins.running = undefined;
};
const mainBuild = new MainBuild(dueFile, scripted);
const merges = (sha: string) => {
  jenkins.main = sha;
  mainBuild.merged(sha);
};
check("with nothing merged, Jenkins is never asked", [await mainBuild.poll(), jenkins.asked], [undefined, 0]);
merges("a");
check("a merge starts a build of main", [await mainBuild.poll(), await mainBuild.poll(), jenkins.asked], ["started a", undefined, 1]);
merges("b");
check("a merge while that build runs waits for it", [await mainBuild.poll(), await mainBuild.poll()], ["busy", "busy"]);
merges("c");
finishes();
check("…and shares one build of the newest main with a merge that came after it", [await mainBuild.poll(), await mainBuild.poll()], ["started c", undefined]);
finishes();
check("three merges close together took two builds, the last holding all of them", jenkins.built, ["a", "c"]);

merges("d");
jenkins.running = "someone else's";
await mainBuild.poll();
jenkins.running = undefined;
check("a merge still waiting when the harness stops is built after its restart", await new MainBuild(dueFile, scripted).poll(), "started d");
finishes();
merges("e");
const during = new MainBuild(dueFile, async () => {
  const answer = await scripted();
  merges("f");
  return answer;
});
await during.poll();
finishes();
check("a merge landing while Jenkins is being asked is not lost", [await mainBuild.poll(), jenkins.running], ["started f", "f"]);
finishes();
merges("g");
let release = () => {};
const slow = new MainBuild(dueFile, () => new Promise((resolve) => { release = () => resolve({ code: 0, said: "slow" }); }));
const firstAsk = slow.poll();
check("one ask at a time, however long it takes", await slow.poll(), undefined);
release();
await firstAsk;
const answering = async (code: number) => {
  mainBuild.merged("h");
  await new MainBuild(dueFile, async () => ({ code, said: "" })).poll();
  return fs.existsSync(dueFile);
};
check("Jenkins out of reach is asked again, a credential that stopped the push is not: main has to change first",
  [await answering(2), await answering(1)], [true, false]);

// The real call, against a stand-in script that says what it was given.
fs.mkdirSync(path.join(buildHome, "bin"));
fs.writeFileSync(path.join(buildHome, "bin/main-build.mjs"), `
const git = Object.keys(process.env).filter((k) => k.startsWith("GIT_CONFIG_"));
console.log([process.argv[2], process.cwd() === ${JSON.stringify(fs.realpathSync(buildHome))}, git.length].join(" "));
process.exit(3);
`);
process.env.GIT_CONFIG_COUNT ??= "0";
check("the landing command runs in the checkout with its git hooks on, though the harness turns them off, and its exit code comes back",
  await askForBuild(buildHome), { code: 3, said: "landed true 0" });
fs.rmSync(buildHome, { recursive: true, force: true });

// landBranch between a throwaway checkout and its clone, signing with the operator's own git configuration.
const sandbox = fs.mkdtempSync(path.join(os.tmpdir(), "jclaw-land-check-"));
const g = (repo: string, ...args: string[]) => execFileSync("/usr/bin/git", ["-C", repo, ...args], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();
const write = (repo: string, file: string, text: string) => fs.writeFileSync(path.join(repo, file), text);
const commit = (repo: string, file: string, text: string) => {
  write(repo, file, text);
  g(repo, "add", file);
  g(repo, "commit", "--quiet", "-m", `change ${file}`);
};
const checkout = path.join(sandbox, "checkout"), clone = path.join(sandbox, "clone");
fs.mkdirSync(checkout);
g(checkout, "init", "--quiet", "--initial-branch=main");
commit(checkout, "base.txt", "base\n");
g(sandbox, "clone", "--quiet", checkout, clone);
// The factory's clone commits as its own identity.
g(clone, "config", "user.name", "jclaw-factory-agent");
g(clone, "config", "user.email", "jclaw-factory-agent@localhost");
const operatorEmail = g(checkout, "config", "user.email");
// A finished story, as processStory leaves it: built in the clone, copied into the checkout, its tip recorded.
const story = (key: string, file: string, text: string) => {
  g(clone, "fetch", "--quiet", "origin", "main");
  g(clone, "branch", "--quiet", "-f", `agent/${key}`, "origin/main");
  g(clone, "checkout", "--quiet", `agent/${key}`);
  commit(clone, file, text);
  g(clone, "checkout", "--quiet", "--detach");
  g(checkout, "fetch", "--quiet", clone, `agent/${key}:agent/${key}`);
  return g(clone, "rev-parse", `agent/${key}`);
};
const regates: string[] = [];
type Regate = (branch: string) => Promise<string | undefined>;
const green: Regate = async (branch) => {
  regates.push(branch);
  return undefined;
};
const attempt = async (key: string, head: string, regate: Regate = green) => {
  try {
    return await landBranch({ checkout, clone, key, head, messages: [], regate });
  } catch (e) {
    return e instanceof MergeRefused ? `${e.permanent ? "refused" : "waiting"}: ${e.message}` : `error: ${e}`;
  }
};
const has = (repo: string, ref: string) => g(repo, "for-each-ref", "--format=%(refname)", ref) !== "";

const a = await attempt("T-1", story("T-1", "one.txt", "one\n"));
const main1 = g(checkout, "rev-parse", "main");
check("an unmoved main lands without a re-gate", typeof a === "object" && !a.regated && regates.length === 0 && main1 === a.merge, true);
// Named, not `-2`: log orders by commit date, so a base made in the same second takes the rebased commit's row.
const mergeAndRebased = (format: string) => g(checkout, "log", "--no-walk=unsorted", `--format=${format}`, "main", "main^2").split("\n");
check("the merge commit and the rebased commit are signed", mergeAndRebased("%G?"), ["G", "G"]);
check("the operator commits the merge and the rebased commit, so GitHub can verify them; the agent stays the author",
  mergeAndRebased("%ae %ce"), [`${operatorEmail} ${operatorEmail}`, `jclaw-factory-agent@localhost ${operatorEmail}`]);
check("the merge has two parents and names the branch", [g(checkout, "rev-list", "--parents", "-n1", "main").split(" ").length, g(checkout, "log", "-1", "--format=%s", "main")], [3, "Merge branch 'agent/T-1'"]);
check("the checkout fast-forwarded its working tree", fs.readFileSync(path.join(checkout, "one.txt"), "utf8"), "one\n");
check("a landed story is recognised by its merge commit; an unlanded one is not", [typeof a === "object" && landedAs(checkout, "T-1") === a.merge, landedAs(checkout, "T-9")], [true, undefined]);
check("both copies of the branch and the landing refs are gone",
  [has(checkout, "refs/heads/agent/T-1"), has(clone, "refs/heads/agent/T-1"), has(clone, "refs/heads/factory"), has(clone, "refs/factory")], [false, false, false, false]);

const head2 = story("T-2", "two.txt", "two\n");
commit(checkout, "elsewhere.txt", "moved\n");
const b = await attempt("T-2", head2);
check("a moved main re-gates the rebased branch, then lands", typeof b === "object" && b.regated && regates.at(-1) === "factory/land-T-2", true);
check("…and the result holds both the branch and the newer main", ["two.txt", "elsewhere.txt"].every((f) => fs.existsSync(path.join(checkout, f))), true);

const head3 = story("T-3", "base.txt", "theirs\n");
commit(checkout, "base.txt", "ours\n");
const before3 = g(checkout, "rev-parse", "main");
check("a conflict is refused and leaves main alone", [await attempt("T-3", head3), g(checkout, "rev-parse", "main") === before3, has(clone, "refs/heads/factory")],
  ["refused: agent/T-3 conflicts with main in base.txt", true, false]);

const head4 = story("T-4", "four.txt", "four\n");
write(checkout, "four.txt", "local work\n");
const c = await attempt("T-4", head4, async () => undefined);
check("an untracked local file the merge would overwrite waits, untouched", [typeof c === "string" && c.startsWith("waiting:"), fs.readFileSync(path.join(checkout, "four.txt"), "utf8")], [true, "local work\n"]);
fs.rmSync(path.join(checkout, "four.txt"));

g(checkout, "checkout", "--quiet", "-b", "elsewhere");
const d = await attempt("T-4", head4, async () => undefined);
check("with main not checked out, the ref moves and HEAD stays put",
  [typeof d === "object" && g(checkout, "rev-parse", "main") === d.merge, g(checkout, "symbolic-ref", "--short", "HEAD")], [true, "elsewhere"]);
g(checkout, "checkout", "--quiet", "main");

const head5 = story("T-5", "five.txt", "five\n");
commit(checkout, "other.txt", "moved again\n");
check("a red re-gate is refused", await attempt("T-5", head5, async () => "FooTest failed"),
  "refused: main had moved since the branch was built, and the suite is red on the rebased branch: FooTest failed");
check("a branch that moved since the offer is refused", await attempt("T-5", "0".repeat(40)),
  "refused: agent/T-5 has moved since the factory offered it for review; merge it by hand");

const head6 = story("T-6", "six.txt", "six\n");
commit(checkout, "seven.txt", "moved once more\n");
const resetTo = g(checkout, "rev-parse", "main~1");
const resetDuringGate: Regate = async () => {
  g(checkout, "reset", "--quiet", "--hard", resetTo);
  return undefined;
};
check("main reset back during the re-gate waits, and keeps the reset", [await attempt("T-6", head6, resetDuringGate), g(checkout, "rev-parse", "main") === resetTo],
  ["waiting: your checkout's main moved while the branch was landing", true]);

// The clone took a commit the checkout then amended, so the two mains have diverged.
const mirror = path.join(sandbox, "mirror");
g(sandbox, "clone", "--quiet", checkout, mirror);
commit(checkout, "amended.txt", "draft\n");
followMain(mirror);
write(checkout, "amended.txt", "final\n");
g(checkout, "commit", "--quiet", "--amend", "--all", "--no-edit");
followMain(mirror);
check("the clone's main follows an amend in the checkout",
  [g(mirror, "rev-parse", "main") === g(checkout, "rev-parse", "main"), fs.readFileSync(path.join(mirror, "amended.txt"), "utf8")], [true, "final\n"]);

// Branches an earlier run left as main then moved on: one empty, one a worktree holds, one with a commit of its own.
const stale = g(mirror, "rev-parse", "main");
g(mirror, "branch", "agent/T-7", stale);
g(mirror, "branch", "agent/T-8", stale);
g(mirror, "worktree", "add", "--quiet", path.join(sandbox, "held"), "agent/T-8");
g(mirror, "branch", "agent/T-9", g(mirror, "commit-tree", "-p", stale, "-m", "work", `${stale}^{tree}`));
const worked = g(mirror, "rev-parse", "agent/T-9");
commit(checkout, "later.txt", "later\n");
followMain(mirror);
check("a retried story's empty branch restarts from main; a held one and one with commits stay",
  [restartEmptyBranch(mirror, "agent/T-7"), g(mirror, "rev-parse", "agent/T-7") === g(mirror, "rev-parse", "main"),
    restartEmptyBranch(mirror, "agent/T-8"), g(mirror, "rev-parse", "agent/T-8") === stale,
    restartEmptyBranch(mirror, "agent/T-9"), g(mirror, "rev-parse", "agent/T-9") === worked],
  [0, true, 0, true, 1, true]);

// A worktree an earlier run left: clean, it resumes; with an edit to a tracked file, it is named for a human.
const cleanHeld = leftoverChanges(mirror, "agent/T-8");
write(path.join(sandbox, "held"), "base.txt", "if (true) return text;\n");
const dirtyHeld = leftoverChanges(mirror, "agent/T-8");
check("a clean or absent worktree leaves nothing; an edited one names its files",
  [cleanHeld, leftoverChanges(mirror, "agent/T-7"), dirtyHeld?.files, dirtyHeld?.path.endsWith("held")], [undefined, undefined, ["base.txt"], true]);

// Whether a story's work is on the checkout's main, which Done no longer says (JF-505). A story's commits name its key,
// as the agent writes them; `story` above names only the file, as a branch whose commits name nothing would.
const named = (repo: string, ...messages: string[]) => g(repo, "commit", "--quiet", "--allow-empty", ...messages.flatMap((m) => ["-m", m]));
const keyedStory = (key: string, file: string) => {
  g(clone, "fetch", "--quiet", "origin", "main");
  g(clone, "branch", "--quiet", "-f", `agent/${key}`, "origin/main");
  g(clone, "checkout", "--quiet", `agent/${key}`);
  write(clone, file, `${key}\n`);
  g(clone, "add", file);
  g(clone, "commit", "--quiet", "-m", `${key}: add ${file}`);
  g(clone, "checkout", "--quiet", "--detach");
  g(checkout, "fetch", "--quiet", clone, `agent/${key}:agent/${key}`);
};
keyedStory("T-20", "twenty.txt");
named(checkout, "T-21: an earlier attempt");
keyedStory("T-21", "twentyone.txt");
check("a story whose branch waits for review has not landed, even when an earlier commit on main names it",
  [landedOn(checkout, "T-20"), landedOn(checkout, "T-21")], [false, false]);
check("the factory's own landing has landed", landedOn(checkout, "T-1"), true);
keyedStory("T-22", "twentytwo.txt");
g(checkout, "merge", "--quiet", "--ff-only", "agent/T-22");
const ffWhileBranched = landedOn(checkout, "T-22");
g(checkout, "branch", "--quiet", "-D", "agent/T-22");
check("an operator's fast-forward has landed, with its branch still there and after it is deleted, by the subjects naming the key",
  [ffWhileBranched, landedOn(checkout, "T-22")], [true, true]);
keyedStory("T-23", "twentythree.txt");
g(checkout, "merge", "--quiet", "--no-ff", "--no-edit", "agent/T-23");
g(checkout, "branch", "--quiet", "-D", "agent/T-23");
story("T-24", "twentyfour.txt", "twentyfour\n");
g(checkout, "branch", "--quiet", "-D", "agent/T-24");
check("an operator's merge commit has landed; a branch deleted unmerged, whose commits name nothing on main, has not",
  [landedOn(checkout, "T-23"), landedOn(checkout, "T-24")], [true, false]);
named(checkout, "fix: a change made by hand (T-270)");
named(checkout, "chore: unrelated", "The body names T-26, which is not this commit's ticket.");
check("with no branch, a subject on main naming the key lands it, but not a longer key or a body that names it",
  [landedOn(checkout, "T-270"), landedOn(checkout, "T-27"), landedOn(checkout, "T-26")], [true, false, false]);
// The commands a review comment gives, run as written up to the last, `./jclaw.sh land`, whose own terms are then checked:
// the branch in a clean worktree of its own, ahead of main, with every commit signed by the operator.
const byHand = (key: string, message?: string) => {
  keyedStory(key, `${key}.txt`);
  named(checkout, `chore: main moved while ${key} waited`);
  const commands = landingCommands(key, message);
  for (const command of commands.slice(0, -1)) execFileSync("/bin/bash", ["-c", command], { cwd: checkout, stdio: "ignore" });
  const branch = `agent/${key}`, worktree = path.join(checkout, ".claude/worktrees", branch);
  const signed = new Set(g(checkout, "log", "--format=%G? %ce", `main..${branch}`).split("\n"));
  const before = [g(worktree, "branch", "--show-current"), g(worktree, "status", "--porcelain"), [...signed], landedOn(checkout, key)];
  g(checkout, "merge", "--quiet", "--ff-only", branch);
  return [commands.at(-1), ...before, landedOn(checkout, key)];
};
const landable = (key: string) => [`./jclaw.sh land agent/${key}`, `agent/${key}`, "", [`G ${operatorEmail}`], false, true];
check("a review comment's commands leave the branch as `land` wants it, though main moved, and land it", byHand("T-31"), landable("T-31"));
check("…and for a GitHub issue put the line that closes it on main as well",
  [byHand("GH-32", "Closes #32"), g(checkout, "log", "-1", "--format=%s|%b"), landedAs(checkout, "GH-32") === g(checkout, "rev-parse", "main")],
  [landable("GH-32"), "Merge branch 'agent/GH-32'|Closes #32", true]);
fs.rmSync(sandbox, { recursive: true, force: true });

// The Jira tracker itself, in a child whose FACTORY_HOME holds a jira.env for a local stub, so no check reaches Jira. Its
// checkout is this repository, where the subjects on main name JF-504 and no agent/JF-504 branch exists.
const jiraHome = fs.mkdtempSync(path.join(os.tmpdir(), "jclaw-jira-check-"));
const asked: string[] = [];
const stub = http.createServer((req, res) => {
  let body = "";
  req.on("data", (d) => (body += d));
  req.on("end", () => {
    asked.push(`${req.method} ${req.url}${body ? ` ${body}` : ""}`);
    const transitions = { transitions: [{ id: "21", to: { name: "In Progress" } }, { id: "41", to: { name: "Review" } }] };
    res.writeHead(200, { "Content-Type": "application/json" });
    res.end(JSON.stringify(req.method === "GET" && req.url?.endsWith("/transitions") ? transitions
      : { fields: { status: { name: "Review", statusCategory: { key: "indeterminate" } } } }));
  });
});
await new Promise<void>((resolve) => stub.listen(0, "127.0.0.1", resolve));
fs.writeFileSync(path.join(jiraHome, "jira.env"), `JIRA_URL=http://127.0.0.1:${(stub.address() as { port: number }).port}\nJIRA_PERSONAL_TOKEN=stand-in\n`);
const tracker = spawn(process.execPath, ["--import", "tsx", "--input-type=module", "-e", `
  const { jira } = await import(${JSON.stringify(path.join(HERE, "jira.ts"))});
  await jira.started("JF-5");
  await jira.reviewing("JF-2");
  await jira.merged("JF-1");
  await jira.settled("JF-3", true);
  await jira.settled("JF-4", false);
  process.stdout.write(JSON.stringify({ afterMerge: jira.afterMerge, landed: await jira.done("JF-504"), open: await jira.done("JF-999999") }));
`], { cwd: HERE, env: { ...process.env, FACTORY_HOME: jiraHome } });
let trackerOut = "";
tracker.stdout.on("data", (d) => (trackerOut += d));
tracker.stderr.on("data", (d) => (trackerOut += d));
await new Promise((resolve) => tracker.on("exit", resolve));
await new Promise((resolve) => stub.close(resolve));
const said = (() => {
  try {
    return JSON.parse(trackerOut);
  } catch {
    return trackerOut;
  }
})();
check("one landed on main is done without asking Jira, and one that has not landed is asked about", said,
  { afterMerge: "The story stays in Review: /deploy ships it and moves it to Done when a release carries it.", landed: true, open: false });
const label = (key: string, op: "add" | "remove", name: string) => `PUT /rest/api/2/issue/${key} {"update":{"labels":[{"${op}":"${name}"}]}}`;
const moveTo = (key: string, id: string) =>
  [`GET /rest/api/2/issue/${key}/transitions`, `POST /rest/api/2/issue/${key}/transitions {"transition":{"id":"${id}"}}`];
check("a claimed story sheds afk-review, an offered one gains it, a merged one stays in Review and swaps it for afk-merged, "
  + "and one finished by hand is marked merged only if it landed", asked, [
  ...moveTo("JF-5", "21"), label("JF-5", "add", "afk-running"), label("JF-5", "remove", "afk-review"),
  ...moveTo("JF-2", "41"), label("JF-2", "add", "afk-review"), label("JF-2", "remove", "afk-running"),
  'PUT /rest/api/2/issue/JF-1 {"update":{"labels":[{"add":"afk-merged"},{"remove":"afk-review"}]}}',
  label("JF-3", "add", "afk-merged"), label("JF-3", "remove", "afk-running"), label("JF-3", "remove", "afk-review"),
  label("JF-4", "remove", "afk-running"), label("JF-4", "remove", "afk-review"),
  "GET /rest/api/2/issue/JF-999999?fields=status",
]);
fs.rmSync(jiraHome, { recursive: true, force: true });
