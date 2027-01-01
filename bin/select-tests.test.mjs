// node --test bin/select-tests.test.mjs
// The jdeps fixture is the verbatim -verbose:class shape, so a change in that format fails here rather than
// silently selecting nothing.

import { deepStrictEqual, strictEqual } from "node:assert";
import { spawnSync } from "node:child_process";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { asGradle, classOfPath, dependents, isRuleCheck, macSelect, namesFile, outerClass, parseJdeps, readAppSources, readsOsName, readTestSources,
  routesOf, select } from "./select-tests.mjs";

const JDEPS = `build/classes/java/test -> build/classes/java/main
   MemoryToolTest                                     -> tools.MemoryTool                                   main
   MemoryToolTest                                     -> tools.MemoryTool$Action                            main
   PlainTest                                          -> utils.Strings                                      main
   tools.MemoryTool                                   -> memory.MemoryAutoCapture                           main
   tools.MemoryTool$Action                            -> tools.MemoryTool                                   main
   memory.MemoryAutoCapture                           -> java.lang.String                                   java.base
`;

const ROUTES = `GET     /api/memories                           ApiMemoryController.list
DELETE  /api/memories/{memoryId}                ApiMemoryController.delete
GET     /api/status                             ApiController.status
`;

const graph = (sources = {}) => ({
  edges: parseJdeps(JDEPS),
  tests: ["MemoryToolTest", "PlainTest", "ApiMemoryControllerTest", "ArchitectureTest", "SpaBuildInputsConformanceTest"],
  testSources: new Map(Object.entries({
    MemoryToolTest: "", PlainTest: "", ApiMemoryControllerTest: 'GET("/api/memories?agent=main")', ArchitectureTest: "",
    SpaBuildInputsConformanceTest: "", ...sources,
  })),
  routes: ROUTES,
});

test("an inner or anonymous class counts as its outer class", () => {
  strictEqual(outerClass("tools.MemoryTool$Action"), "tools.MemoryTool");
  strictEqual(outerClass("tools.MemoryTool$1"), "tools.MemoryTool");
  strictEqual(outerClass("tools.MemoryTool"), "tools.MemoryTool");
});

test("jdeps edges keep outer classes and drop a class's edges to itself", () => {
  const edges = parseJdeps(JDEPS);
  deepStrictEqual([...edges.get("MemoryToolTest")], ["tools.MemoryTool"]);
  deepStrictEqual([...edges.get("tools.MemoryTool")], ["memory.MemoryAutoCapture"]);
  strictEqual(edges.has("build/classes/java/test"), false);
});

test("dependents follow the graph upward through every hop, and include the changed class", () => {
  deepStrictEqual([...dependents(parseJdeps(JDEPS), ["memory.MemoryAutoCapture"])].sort(),
    ["MemoryToolTest", "memory.MemoryAutoCapture", "tools.MemoryTool"]);
  deepStrictEqual([...dependents(parseJdeps(JDEPS), ["utils.Unused"])], ["utils.Unused"]);
});

test("a Java path under app/ or test/ names its class; anything else names none", () => {
  strictEqual(classOfPath("app/memory/MemoryAutoCapture.java"), "memory.MemoryAutoCapture");
  strictEqual(classOfPath("test/Fixtures.java"), "Fixtures");
  strictEqual(classOfPath("app/views/main.html"), undefined);
  strictEqual(classOfPath("jclaw.sh"), undefined);
});

test("routes bind a controller to its paths, cut before the first parameter", () => {
  deepStrictEqual(routesOf(ROUTES, "ApiMemoryController"), ["/api/memories"]);
  deepStrictEqual(routesOf(ROUTES, "ApiController"), ["/api/status"]);
  deepStrictEqual(routesOf(ROUTES, "NoSuchController"), []);
});

test("a changed class selects the tests that reach it, plus the rule checks", () => {
  const r = select([{ status: "M", path: "app/memory/MemoryAutoCapture.java" }], graph(), false);
  strictEqual(r.mode, "some");
  deepStrictEqual(r.tests, ["ArchitectureTest", "MemoryToolTest", "SpaBuildInputsConformanceTest"]);
  strictEqual(r.reasons.MemoryToolTest, "depends on a changed class");
});

test("a changed controller also selects the tests that call its routes over HTTP", () => {
  const g = graph();
  g.edges.set("controllers.ApiMemoryController", new Set(["memory.MemoryAutoCapture"]));
  const r = select([{ status: "M", path: "app/controllers/ApiMemoryController.java" }], g, false);
  strictEqual(r.reasons.ApiMemoryControllerTest, "calls /api/memories");
});

test("a shared file runs the whole suite", () => {
  for (const path of ["conf/routes", "build.gradle.kts", "gradle.lockfile", ".play-version", "app/views/main.html"]) {
    deepStrictEqual(select([{ status: "M", path }], graph(), false), { mode: "all", tests: [], fullBecause: [path], reasons: {} }, path);
  }
});

test("application.conf runs the whole suite unless only its version line changed", () => {
  const change = [{ status: "M", path: "conf/application.conf" }];
  strictEqual(select(change, graph(), false).mode, "all");
  strictEqual(select(change, graph(), true).mode, "none");
});

const READS_DECISION_MODELS = 'Files.readString(Path.of(root, "frontend/utils/decision-models.ts"))';

test("a frontend file selects the backend tests that name it, plus the rule checks", () => {
  const g = graph({ BasetenDecisionTest: READS_DECISION_MODELS, LayaDecisionTest: READS_DECISION_MODELS });
  deepStrictEqual(select([{ status: "M", path: "frontend/utils/decision-models.ts" }], g, false), {
    mode: "some",
    tests: ["ArchitectureTest", "BasetenDecisionTest", "LayaDecisionTest", "SpaBuildInputsConformanceTest"],
    fullBecause: [],
    reasons: {
      ArchitectureTest: "rule check",
      BasetenDecisionTest: "names frontend/utils/decision-models.ts",
      LayaDecisionTest: "names frontend/utils/decision-models.ts",
      SpaBuildInputsConformanceTest: "rule check",
    },
  });
});

test("frontend, docs and harness files no test names need no backend test", () => {
  const r = select([{ status: "M", path: "frontend/pages/chat.vue" }, { status: "M", path: "docs/user-guide/memory.md" },
    { status: "M", path: ".sandcastle/multi/main.ts" }, { status: "M", path: "README.md" }],
  graph({ BasetenDecisionTest: READS_DECISION_MODELS }), false);
  deepStrictEqual(r, { mode: "none", tests: [], fullBecause: [], reasons: {} });
});

test("a docs Markdown file selects the tests that name its path, not those naming only its file name", () => {
  const g = graph({ PlainTest: 'Path.of(root, "docs/user-guide/agents.md")', MemoryToolTest: 'workspace.resolve("agents.md")' });
  deepStrictEqual(select([{ status: "M", path: "docs/user-guide/agents.md" }], g, false).reasons, {
    ArchitectureTest: "rule check",
    PlainTest: "names docs/user-guide/agents.md",
    SpaBuildInputsConformanceTest: "rule check",
  });
});

test("a .sandcastle script selects the tests that name its path or its distinctive file name", () => {
  const g = graph({ PlainTest: 'new File(root, ".sandcastle/install-agent.sh")', MemoryToolTest: 'command.endsWith("install-agent.sh")' });
  deepStrictEqual(select([{ status: "M", path: ".sandcastle/install-agent.sh" }], g, false).reasons, {
    ArchitectureTest: "rule check",
    MemoryToolTest: "names .sandcastle/install-agent.sh",
    PlainTest: "names .sandcastle/install-agent.sh",
    SpaBuildInputsConformanceTest: "rule check",
  });
});

test("in this tree, a change to a frontend, docs or .sandcastle file selects the backend tests that read it", () => {
  const sources = readTestSources();
  const g = { edges: new Map(), tests: [...sources.keys()], testSources: sources, routes: "" };
  for (const [path, reader] of [
    ["frontend/utils/decision-models.ts", "BasetenDecisionTest"],
    ["frontend/utils/decision-models.ts", "LayaDecisionTest"],
    ["docs/user-guide/agents.md", "JclawApiPermissionMatrixTest"],
    [".sandcastle/install-agent.sh", "ApiFactoryControllerTest"],
  ]) {
    strictEqual(select([{ status: "M", path }], g, false).reasons[reader], `names ${path}`, `${path} selects ${reader}`);
  }
});

test("another file selects the tests that name it", () => {
  const r = select([{ status: "M", path: "jclaw.sh" }], graph({ PlainTest: 'run("./jclaw.sh", "restart")' }), false);
  strictEqual(r.reasons.PlainTest, "names jclaw.sh");
});

test("a Markdown file selects only the tests that name its path, not every test naming a README.md", () => {
  const g = graph({ PlainTest: 'read("skills/demo/README.md")', MemoryToolTest: 'read("bin/README.md")' });
  const reasons = select([{ status: "M", path: "bin/README.md" }], g, false).reasons;
  strictEqual(reasons.MemoryToolTest, "names bin/README.md");
  strictEqual(reasons.PlainTest, undefined);
});

test("a deleted class selects nothing by itself: the compile catches what still referred to it", () => {
  strictEqual(select([{ status: "D", path: "app/utils/Gone.java" }], graph(), false).mode, "none");
});

test("as Gradle arguments, a selection also names the test classes the change deletes, which still run without it", () => {
  const gradle = (...changes) => asGradle(select(changes, graph(), false), changes, graph().tests);
  const rules = ["--tests ArchitectureTest", "--tests SpaBuildInputsConformanceTest"];
  strictEqual(gradle({ status: "M", path: "docs/user-guide/memory.md" }), "NONE");
  strictEqual(gradle({ status: "M", path: "conf/routes" }, { status: "D", path: "test/GoneTest.java" }), "ALL");
  strictEqual(gradle({ status: "M", path: "app/memory/MemoryAutoCapture.java" }), [rules[0], "--tests MemoryToolTest", rules[1]].join("\n"));
  strictEqual(gradle({ status: "D", path: "test/GoneTest.java" }, { status: "D", path: "test/GoneFixture.java" }, { status: "D", path: "app/memory/Gone.java" }),
    [rules[0], "--tests GoneTest", rules[1]].join("\n"));
});

test("the rule checks are the three named classes and every conformance class", () => {
  const tests = ["ArchitectureTest", "CapabilityRulesTest", "WallClockDisciplineTest", "SpaBuildInputsConformanceTest",
    "MemoryToolTest", "ConformanceHelperTest"];
  deepStrictEqual(tests.filter(isRuleCheck),
    ["ArchitectureTest", "CapabilityRulesTest", "WallClockDisciplineTest", "SpaBuildInputsConformanceTest"]);
});

test("a test names a file by its path, or by a bare name distinctive enough to mean that file alone", () => {
  strictEqual(namesFile('join(ROOT, "docs/agents/testing.md")', "docs/agents/testing.md"), true);
  strictEqual(namesFile('read("policy-guard.mjs")', "bin/policy-guard.mjs"), true);
  strictEqual(namesFile('read("testing.md")', "docs/agents/testing.md"), false);
  strictEqual(namesFile('read("play.key")', "conf/play.key"), false);
  strictEqual(namesFile('run("jclaw")', "bin/jclaw"), false);
  strictEqual(namesFile("", "bin/policy-guard.mjs"), false);
});

const MAC_JDEPS = `build/classes/java/test -> build/classes/java/main
   BrowserGateTest                                    -> tools.Browser                                      main
   OsBranchTest                                       -> utils.Strings                                      main
   SandboxTest                                        -> tools.Sandbox                                      main
   PromptTest                                         -> agents.Prompt                                      main
   ShellToolTest                                      -> tools.ShellTool                                    main
   PlainTest                                          -> utils.Strings                                      main
   tools.ShellTool                                    -> tools.Sandbox                                      main
`;

const MAC_APP = new Map(Object.entries({
  "tools.Sandbox": 'private static final boolean MAC = System.getProperty("os.name", "").startsWith("Mac");',
  "agents.Prompt": 'sb.append("- Platform: %s\\n".formatted(\n        System.getProperty("os.name", UNKNOWN).toLowerCase()));',
  "tools.ShellTool": "", "tools.Browser": "", "utils.Strings": "",
}));

const macGraph = (sources) => ({
  edges: parseJdeps(MAC_JDEPS),
  tests: Object.keys(sources),
  testSources: new Map(Object.entries(sources)),
  routes: "",
});

const MAC_TESTS = {
  BrowserGateTest: 'var v = System.getenv("JCLAW_PLAYWRIGHT_TEST");',
  OsBranchTest: "@Test @EnabledOnOs(OS.MAC) void seatbeltDeniesTheHomeFolder() {}",
  SandboxTest: "", PromptTest: "", ShellToolTest: "", PlainTest: "", ArchitectureTest: "",
};

test("the Mac set is the live-browser classes, the OS-branching ones and the tests of an app class that reads the OS", () => {
  deepStrictEqual(macSelect(macGraph(MAC_TESTS), MAC_APP), {
    mode: "some",
    tests: ["BrowserGateTest", "OsBranchTest", "SandboxTest"],
    fullBecause: [],
    reasons: {
      BrowserGateTest: "reads JCLAW_PLAYWRIGHT_TEST",
      OsBranchTest: "branches on the OS",
      SandboxTest: "depends on tools.Sandbox, which reads the OS",
    },
  });
});

test("the Mac set leaves out a test two hops above an OS reader, and one of a class that only prints the OS", () => {
  const { tests } = macSelect(macGraph(MAC_TESTS), MAC_APP);
  strictEqual(tests.includes("ShellToolTest"), false, "ShellToolTest reaches tools.Sandbox through tools.ShellTool");
  strictEqual(tests.includes("PromptTest"), false, "agents.Prompt prints os.name and decides nothing on it");
});

test("with no live-browser, OS-branching or OS-reading class, the Mac set is NONE", () => {
  deepStrictEqual(macSelect(macGraph({ PlainTest: "", ArchitectureTest: "" }), MAC_APP),
    { mode: "none", tests: [], fullBecause: [], reasons: {} });
});

test("each way a test branches on the OS puts it in the Mac set; an OS it only names or prints does not", () => {
  for (const [source, why] of [
    ["@EnabledOnOs({OS.MAC, OS.LINUX})", "branches on the OS"],
    ['@DisabledOnOs(value = OS.LINUX, disabledReason = "JF-832")', "branches on the OS"],
    ["if (OS.MAC.isCurrentOs()) assertEquals(1, n);", "branches on the OS"],
    ["assumeTrue(OS.current() == OS.MAC);", "branches on the OS"],
    ['assumeTrue(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux"), "bwrap runs on Linux");', "branches on the OS"],
    ['assertEquals("brew install tesseract", OcrInstallHint.forOs("Mac OS X"));', undefined],
    ['new Refused("no build for this platform (%s %s)".formatted(System.getProperty("os.name"), System.getProperty("os.arch")))', undefined],
    ["/** Runs in the default suite rather than only behind {@code JCLAW_PLAYWRIGHT_TEST}. */", undefined],
  ]) {
    strictEqual(macSelect(macGraph({ OneTest: source }), MAC_APP).reasons.OneTest, why, source);
  }
});

test("a test that asks whether the disk ignores letter case is in the Mac set, and so is one that skips itself over that or over macOS", () => {
  const letterCase = "depends on the disk ignoring letter case";
  for (const [source, why] of [
    ['assertEquals(ignoresLetterCase() ? List.of(kept, "INFO Agent deleted") : List.of("INFO Agent deleted"), logged);', letterCase],
    ['@Test @EnabledIf("ignoresLetterCase") void oneFolderHasBothNames() {}', letterCase],
    ['assumeTrue(Files.exists(shouted), "this disk tells letter cases apart");', letterCase],
    ['Assumptions.assumeTrue(Files.exists(dir.resolve("PROBE/a.json")),\n                "needs a case-insensitive file system");', letterCase],
    ['assumeFalse(Files.exists(shouted), "needs a case-sensitive disk");', letterCase],
    ['assumeTrue(Files.exists(DATA_VOLUME), "only macOS shows a folder at a second path");', "branches on the OS"],
    ['assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");\n/** Found in any letter case, on macOS too. */', undefined],
    ["void parseIsCaseInsensitive() { assertEquals(WEB, parse(\"Web\"), \"case-insensitive\"); }", undefined],
  ]) {
    strictEqual(macSelect(macGraph({ OneTest: source }), MAC_APP).reasons.OneTest, why, source);
  }
});

test("a read of os.name acts on the OS unless it is only an argument of .formatted or String.format", () => {
  strictEqual(readsOsName('var os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);'), true);
  strictEqual(readsOsName('return tesseractCommand(System.getProperty("os.name", ""), Play.configuration);'), true);
  strictEqual(readsOsName('"%s".formatted(classifier(System.getProperty("os.name")))'), true);
  strictEqual(readsOsName('"Platform: %s (%s)".formatted(\n    System.getProperty("os.name", UNKNOWN).toLowerCase(),\n    arch)'), false);
  strictEqual(readsOsName('String.format("no sandbox for %s", System.getProperty("os.name"))'), false);
  strictEqual(readsOsName('log("x".formatted(1)); boolean mac = System.getProperty("os.name").startsWith("Mac");'), true);
  strictEqual(readsOsName('System.setProperty("os.name", "Linux");'), false);
  strictEqual(readsOsName(""), false);
});

test("in this tree, the live-browser classes of the Mac set are the six docs/agents/browser-runtime.md names", () => {
  const sources = readTestSources();
  const { reasons } = macSelect({ edges: new Map(), tests: [...sources.keys()], testSources: sources, routes: "" }, new Map());
  deepStrictEqual(Object.keys(reasons).filter((t) => reasons[t] === "reads JCLAW_PLAYWRIGHT_TEST"),
    ["DatabaseCardReadoutBrowserTest", "JevRunTest", "LocalNetworkToolsTest", "PlaywrightToolTest", "StealthFingerprintTest", "StealthNetworkScreenTest"]);
});

test("in this tree, the classes that skip a test on Linux over letter case, and name no OS, are in the Mac set", () => {
  const sources = readTestSources();
  const { reasons } = macSelect({ edges: new Map(), tests: [...sources.keys()], testSources: sources, routes: "" }, new Map());
  for (const test of ["AgentLetterCaseTwinsTest", "ApiSkillsControllerTest", "LinkedWorkspaceDeleteRenameTest", "SkillNameIsOneFolderTest"]) {
    strictEqual(reasons[test], "depends on the disk ignoring letter case", test);
  }
});

test("in this tree, the sandbox reads the OS to act on it, and the system prompt only prints it", () => {
  const app = readAppSources();
  strictEqual(readsOsName(app.get("tools.HarnessSandbox")), true);
  strictEqual(readsOsName(app.get("agents.SystemPromptAssembler")), false);
});

test("the CLI exits 2 and says why when git cannot read the base", () => {
  const cli = spawnSync(process.execPath, [fileURLToPath(new URL("select-tests.mjs", import.meta.url)), "--base", "no-such-ref"], { encoding: "utf8" });
  deepStrictEqual([cli.status, cli.stdout, cli.stderr.split("\n")[0].replace(/failed: .*/, "failed")],
    [2, "", "select-tests: git diff --name-status --no-renames no-such-ref...HEAD failed"]);
});
