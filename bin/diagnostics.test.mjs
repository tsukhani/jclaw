// node --test bin/diagnostics.test.mjs
// Fixtures are verbatim captures of javac-through-Gradle output and of the JUnit XML
// report Gradle's test task writes, so a change in either format fails here rather than
// silently emptying the feed.

import { deepStrictEqual, strictEqual } from "node:assert";
import { spawnSync } from "node:child_process";
import { copyFileSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { backendRun, parseArchViolations, parseCompileDiagnostics, parseTestSuiteXml } from "./diagnostics.mjs";

const COMPILE_OUTPUT = `> Task :compileJava FAILED
/repo/app/utils/ScratchProbe.java:7: error: cannot find symbol
        return missingSymbol();
               ^
  symbol:   method missingSymbol()
  location: class ScratchProbe
1 error

FAILURE: Build failed with an exception.

* What went wrong:
Execution failed for task ':compileJava'.
> Compilation failed; see the compiler output below.
  /repo/app/utils/ScratchProbe.java:7: error: cannot find symbol
          return missingSymbol();
                 ^
    symbol:   method missingSymbol()
    location: class ScratchProbe
  1 error
`;

test("a javac error is reported once, with its symbol/location detail", () => {
  deepStrictEqual(parseCompileDiagnostics(COMPILE_OUTPUT), [{
    kind: "compile",
    file: "/repo/app/utils/ScratchProbe.java",
    line: 7,
    message: "cannot find symbol — symbol: method missingSymbol() — location: class ScratchProbe",
  }]);
});

test("a suggested fix becomes the fix field", () => {
  const output = "/repo/app/A.java:3: error: [NullAway] dereferenced expression is @Nullable\n"
    + "        return name.length();\n"
    + "  Did you mean 'return name == null ? 0 : name.length();'?\n";
  const [record] = parseCompileDiagnostics(output);
  strictEqual(record.fix, "'return name == null ? 0 : name.length();'");
});

test("warnings are not diagnostics", () => {
  deepStrictEqual(parseCompileDiagnostics("/repo/app/A.java:3: warning: unchecked cast\n"), []);
});

test("a clean compile yields no records", () => {
  deepStrictEqual(parseCompileDiagnostics("BUILD SUCCESSFUL in 6s\n"), []);
});

// ./gradlew test --tests ScratchFailProbeTest, a scratch class whose addsUp() asserts 3 == 2 + 2, whose archShaped()
// throws an ArchUnit-shaped AssertionError and whose passes() passes.
const GRADLE_REPORT = `<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="ScratchFailProbeTest" tests="3" skipped="0" failures="2" errors="0" timestamp="2026-12-02T07:06:59.265Z" hostname="test-host.local" time="0.025">
  <properties/>
  <testcase name="addsUp()" classname="ScratchFailProbeTest" time="0.01">
    <failure message="org.opentest4j.AssertionFailedError: expected: &lt;3&gt; but was: &lt;4&gt;" type="org.opentest4j.AssertionFailedError">org.opentest4j.AssertionFailedError: expected: &lt;3&gt; but was: &lt;4&gt;
	at org.junit.jupiter.api.Assertions.assertEquals(Assertions.java:569)
	at ScratchFailProbeTest.addsUp(ScratchFailProbeTest.java:7)
</failure>
  </testcase>
  <testcase name="passes()" classname="ScratchFailProbeTest" time="0.0"/>
  <testcase name="archShaped()" classname="ScratchFailProbeTest" time="0.002">
    <failure message="java.lang.AssertionError: Architecture Violation [Priority: MEDIUM] - Rule 'no classes should depend on classes that reside in any package ['java.net.http..']' was violated (2 times):&#10;Method &lt;utils.ScratchProbe.probe()&gt; calls method &lt;java.net.http.HttpClient.newHttpClient()&gt; in (ScratchProbe.java:9)&#10;Method &lt;utils.ScratchProbe.probe()&gt; has return type &lt;java.net.http.HttpClient&gt; in (ScratchProbe.java:0)" type="java.lang.AssertionError">java.lang.AssertionError: Architecture Violation [Priority: MEDIUM] - Rule 'no classes should depend on classes that reside in any package ['java.net.http..']' was violated (2 times):
Method &lt;utils.ScratchProbe.probe()&gt; calls method &lt;java.net.http.HttpClient.newHttpClient()&gt; in (ScratchProbe.java:9)
Method &lt;utils.ScratchProbe.probe()&gt; has return type &lt;java.net.http.HttpClient&gt; in (ScratchProbe.java:0)
	at ScratchFailProbeTest.archShaped(ScratchFailProbeTest.java:12)
</failure>
  </testcase>
  <system-out><![CDATA[]]></system-out>
  <system-err><![CDATA[]]></system-err>
</testsuite>
`;

test("a failing assertion points at the test's own line, not the assertion library's", () => {
  const failing = GRADLE_REPORT.replace(/<testcase name="archShaped\(\)"[\s\S]*?<\/testcase>/, "");
  deepStrictEqual(parseTestSuiteXml(failing, "ScratchFailProbeTest"), [{
    kind: "test",
    file: "test/ScratchFailProbeTest.java",
    line: 7,
    message: "ScratchFailProbeTest.addsUp(): expected: <3> but was: <4>",
  }]);
});

test("a passing testcase Gradle closes in its own tag takes no failure of the next one's", () => {
  const xml = `<testsuite name="S" tests="2" skipped="0" failures="1" errors="0">
  <testcase name="passes()" classname="S" time="0.0"/>
  <testcase name="fails()" classname="S" time="0.0">
    <failure message="org.opentest4j.AssertionFailedError: no" type="org.opentest4j.AssertionFailedError">org.opentest4j.AssertionFailedError: no
\tat S.fails(S.java:9)
</failure>
  </testcase>
</testsuite>`;
  deepStrictEqual(parseTestSuiteXml(xml, "S"), [{ kind: "test", file: "test/S.java", line: 9, message: "S.fails(): no" }]);
});

test("a passing suite yields no records", () => {
  const xml = `<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="ScratchPlainProbe" tests="1" skipped="0" failures="0" errors="0" timestamp="2026-12-02T07:07:00.486Z" hostname="test-host.local" time="0.011">
  <properties/>
  <testcase name="plainJUnitRuns()" classname="ScratchPlainProbe" time="0.007"/>
  <system-out><![CDATA[]]></system-out>
  <system-err><![CDATA[]]></system-err>
</testsuite>`;
  deepStrictEqual(parseTestSuiteXml(xml, "ScratchPlainProbe"), []);
});

test("a skipped test is not a failure", () => {
  const xml = `<testsuite name="S" tests="1" skipped="1" failures="0" errors="0">
  <testcase name="t()" classname="S" time="0.0">
    <skipped/>
  </testcase>
</testsuite>`;
  deepStrictEqual(parseTestSuiteXml(xml, "S"), []);
});

test("an exception with no message keeps its class as the message", () => {
  const xml = `<testsuite name="S" tests="1" skipped="0" failures="0" errors="1">
  <testcase name="t()" classname="S" time="0.0">
    <error message="java.lang.NullPointerException" type="java.lang.NullPointerException">java.lang.NullPointerException
\tat S.t(S.java:4)
</error>
  </testcase>
</testsuite>`;
  deepStrictEqual(parseTestSuiteXml(xml, "S"),
    [{ kind: "test", file: "test/S.java", line: 4, message: "S.t(): java.lang.NullPointerException" }]);
});

test("a nested class's failure points into its outer class's file", () => {
  const xml = `<testsuite name="Outer$Inner" tests="1" skipped="0" failures="1" errors="0">
  <testcase name="t()" classname="Outer$Inner" time="0.0">
    <failure message="org.opentest4j.AssertionFailedError: no" type="org.opentest4j.AssertionFailedError">org.opentest4j.AssertionFailedError: no
\tat Outer$Inner.t(Outer.java:21)
</failure>
  </testcase>
</testsuite>`;
  deepStrictEqual(parseTestSuiteXml(xml, "Outer$Inner"),
    [{ kind: "test", file: "test/Outer.java", line: 21, message: "Outer$Inner.t(): no" }]);
});

const ARCH_MESSAGE = "Architecture Violation [Priority: MEDIUM] - Rule 'no classes should depend on"
  + " classes that reside in any package ['java.net.http..'], because outbound HTTP is OkHttp-only"
  + " in app/' was violated (2 times):\n"
  + "Method <utils.ScratchProbe.probe()> calls method <java.net.http.HttpClient.newHttpClient()>"
  + " in (ScratchProbe.java:9)\n"
  + "Method <utils.ScratchProbe.probe()> has return type <java.net.http.HttpClient>"
  + " in (ScratchProbe.java:0)";

test("each ArchUnit site becomes its own record, resolved to a path", () => {
  const locate = (name) => (name === "ScratchProbe.java" ? "app/utils/ScratchProbe.java" : undefined);
  const records = parseArchViolations(ARCH_MESSAGE, { file: "test/ArchitectureTest.java", line: 122 }, locate);
  strictEqual(records.length, 2);
  strictEqual(records[0].kind, "arch");
  strictEqual(records[0].file, "app/utils/ScratchProbe.java");
  strictEqual(records[0].line, 9);
  // ArchUnit's :0 means it had no line for the site.
  strictEqual(records[1].line, null);
  strictEqual(records[0].message.startsWith("Rule 'no classes should depend on"), true);
  strictEqual(records[0].message.endsWith("in (ScratchProbe.java:9)"), true);
});

test("an unresolvable site keeps ArchUnit's bare file name", () => {
  const [record] = parseArchViolations("Rule 'r' was violated (1 times):\nX in (Gone.java:4)", {});
  strictEqual(record.file, "Gone.java");
});

test("a rule-shaped failure with no site lines is still one test record", () => {
  const xml = `<testsuite name="CapabilityRulesTest" tests="1" skipped="0" failures="1" errors="0">
  <testcase name="frozenStoreIsReadable()" classname="CapabilityRulesTest" time="0.1">
    <failure message="org.opentest4j.AssertionFailedError: expected message to contain Rule &apos;x&apos; was violated but it did not" type="org.opentest4j.AssertionFailedError">org.opentest4j.AssertionFailedError: expected message to contain Rule &apos;x&apos; was violated but it did not
\tat CapabilityRulesTest.frozenStoreIsReadable(CapabilityRulesTest.java:9)
</failure>
  </testcase>
</testsuite>`;
  deepStrictEqual(parseTestSuiteXml(xml, "CapabilityRulesTest"), [{
    kind: "test",
    file: "test/CapabilityRulesTest.java",
    line: 9,
    message: "CapabilityRulesTest.frozenStoreIsReadable(): expected message to contain Rule 'x' was violated but it did not",
  }]);
});

test("an ArchUnit failure reports its sites, not one test failure", () => {
  const locate = (name) => (name === "ScratchProbe.java" ? "app/utils/ScratchProbe.java" : undefined);
  const arch = parseTestSuiteXml(GRADLE_REPORT, "ScratchFailProbeTest", locate).filter((r) => r.kind === "arch");
  deepStrictEqual(arch.map(({ file, line }) => ({ file, line })),
    [{ file: "app/utils/ScratchProbe.java", line: 9 }, { file: "app/utils/ScratchProbe.java", line: null }]);
  strictEqual(arch[0].message, "Rule 'no classes should depend on classes that reside in any package ['java.net.http..']'"
    + " violated: Method <utils.ScratchProbe.probe()> calls method <java.net.http.HttpClient.newHttpClient()> in (ScratchProbe.java:9)");
});

test("a selection of NONE skips the backend run", () => {
  deepStrictEqual(backendRun("NONE\n", "./gradlew"), { skip: true, label: "no backend test reaches the change" });
});

test("a class list runs those classes on Gradle's test task", () => {
  deepStrictEqual(backendRun("ArchitectureTest,TestPortsTest\n", "./gradlew"), {
    command: "./gradlew",
    args: ["test", "--rerun", "--tests", "ArchitectureTest", "--tests", "TestPortsTest"],
    label: "2 classes the change reaches",
  });
});

test("one class is a list of one", () => {
  deepStrictEqual(backendRun("ArchitectureTest", "./gradlew"),
    { command: "./gradlew", args: ["test", "--rerun", "--tests", "ArchitectureTest"], label: "1 classes the change reaches" });
});

test("ALL, an empty or failed selection, or one that is not a class list runs the whole suite", () => {
  for (const answer of ["ALL\n", "", undefined, "not a list of classes"]) {
    deepStrictEqual(backendRun(answer, "./gradlew"),
      { command: "./gradlew", args: ["test", "--rerun"], label: "the whole suite" }, String(answer));
  }
});

test("--depth reaches the selection, and is refused without --select or a whole number", () => {
  const root = realpathSync(mkdtempSync(join(tmpdir(), "diagnostics-")));
  try {
    mkdirSync(join(root, "bin"));
    copyFileSync(fileURLToPath(new URL("./diagnostics.mjs", import.meta.url)), join(root, "bin", "diagnostics.mjs"));
    writeFileSync(join(root, "bin", "select-tests.mjs"),
      'import { writeFileSync } from "node:fs";\nwriteFileSync("asked.json", JSON.stringify(process.argv.slice(2)));\nconsole.log("NONE");\n');
    writeFileSync(join(root, "gradlew"), "#!/bin/sh\nexit 0\n", { mode: 0o755 });
    const run = (...args) => spawnSync(process.execPath, [join(root, "bin", "diagnostics.mjs"), "--tests", ...args], { cwd: root, encoding: "utf8" });
    const asked = () => JSON.parse(readFileSync(join(root, "asked.json"), "utf8"));

    strictEqual(run("--select", "main", "--depth", "1").status, 0);
    deepStrictEqual(asked(), ["--base", "main", "--head", "HEAD", "--depth", "1"]);
    strictEqual(run("--select", "main").status, 0);
    deepStrictEqual(asked(), ["--base", "main", "--head", "HEAD"]);
    for (const refused of [["--depth", "1"], ["--select", "main", "--depth"], ["--select", "main", "--depth", "one"]]) {
      strictEqual(run(...refused).status, 2, refused.join(" "));
    }
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("a reader that falls behind still gets the whole JSON, past the 64 KB a pipe holds", () => {
  // The real path: under macOS's symlinked temporary folder the script would not see that it is the one being run.
  const root = realpathSync(mkdtempSync(join(tmpdir(), "diagnostics-")));
  try {
    mkdirSync(join(root, "bin"));
    copyFileSync(fileURLToPath(new URL("./diagnostics.mjs", import.meta.url)), join(root, "bin", "diagnostics.mjs"));
    const files = Array.from({ length: 1000 }, (_, i) => `/repo/app/Probe${i}.java`);
    writeFileSync(join(root, "javac.txt"), files.map((f) => `${f}:7: error: cannot find symbol\n`).join(""));
    writeFileSync(join(root, "gradlew"), '#!/bin/sh\ncat javac.txt >&2\nexit 1\n', { mode: 0o755 });
    // One byte once the script has written, then a pause: a script that calls process.exit is gone by then (JF-1653).
    const late = spawnSync("/bin/bash", ["-c", 'set -o pipefail; "$@" | { dd bs=1 count=1 2>/dev/null; sleep 0.5; cat; }', "bash",
      process.execPath, join(root, "bin", "diagnostics.mjs")], { encoding: "utf8", maxBuffer: 1 << 24 });
    strictEqual(late.stdout, `${JSON.stringify(files.map((file) => ({ kind: "compile", file, line: 7, message: "cannot find symbol" })), null, 2)}\n`);
    strictEqual(late.status, 1);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
