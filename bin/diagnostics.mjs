#!/usr/bin/env node
// Emits compile errors, test failures and ArchUnit violations as one JSON array so an
// agent repair loop consumes facts instead of console output. Schema, kind vocabulary
// and exit codes: bin/README.md.

import { spawnSync } from "node:child_process";
import { existsSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from "node:fs";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const PROJECT_ROOT = resolve(fileURLToPath(import.meta.url), "..", "..");
const TEST_RESULT_DIR = join(PROJECT_ROOT, "build", "test-results", "test");
const WINDOWS = process.platform === "win32";

const USAGE = `Usage: node bin/diagnostics.mjs [--tests [--select BASE [--depth N]]] [--out FILE]

  --tests        also run './gradlew test' and report its failures
  --select BASE  with --tests, run only the classes bin/select-tests.mjs picks for BASE...HEAD
  --depth N      with --select, follow dependents N hops above a changed class (default: that script's own)
  --out FILE     write the JSON document there instead of stdout

Exit: 0 nothing to report, 1 diagnostics reported, 2 the harness itself failed.`;

// Gradle repeats every javac diagnostic inside its "* What went wrong:" block, indented
// by two spaces; the leading \S anchor is what keeps each error from being counted twice.
const JAVAC_HEADER = /^(\S.*?\.java):(\d+): (error|warning): (.*)$/;
const JAVAC_DETAIL = /^\s+(symbol|location|required|found|reason):\s*(.*)$/;
const JAVAC_SUGGESTION = /^\s*Did you mean (.+?)\?\s*$/;

// Warnings are dropped: a tree that compiles must produce an empty array, and that
// contract is only worth anything if a green build reliably satisfies it.
export function parseCompileDiagnostics(text) {
  const lines = text.split(/\r?\n/);
  const records = [];
  for (let i = 0; i < lines.length; i++) {
    const header = JAVAC_HEADER.exec(lines[i]);
    if (!header || header[3] !== "error") continue;

    const detail = [];
    let fix;
    for (let j = i + 1; j < lines.length && !JAVAC_HEADER.test(lines[j]); j++) {
      const part = JAVAC_DETAIL.exec(lines[j]);
      if (part) { detail.push(`${part[1]}: ${part[2].trim()}`); continue; }
      const suggestion = JAVAC_SUGGESTION.exec(lines[j]);
      if (suggestion) { fix = suggestion[1]; continue; }
      if (/^\d+ (error|warning)s?$/.test(lines[j])) break;
    }

    records.push({
      kind: "compile",
      file: repoRelative(header[1]),
      line: Number(header[2]),
      message: [header[4], ...detail].join(" — "),
      ...(fix === undefined ? {} : { fix }),
    });
  }
  return records;
}

// Gradle closes a passing testcase in its own tag: matched as an open one, it took in the next testcase's failure.
const TESTCASE = /<testcase\b([^>]*?)(?:\/>|>([\s\S]*?)<\/testcase>)/g;
const NAME = /\bname="([^"]*)"/;
const FAILURE = /<(failure|error)\b[^>]*\bmessage="([^"]*)"[^>]*>([\s\S]*?)<\/\1>/;
// Gradle's report leads the message with the exception's class, which says nothing a loop acts on; an exception
// with no message of its own keeps it, as it is then the whole message.
const EXCEPTION_TYPE = /^[\w$.]+(?:Error|Exception|Throwable): /;
const ARCH_RULE = /Rule '([\s\S]*?)' was violated/;
const ARCH_SITE = /\((\w[\w$]*\.java):(\d+)\)\s*$/;

// The stack frame in the suite's own source file: the line of the test that failed, not of the assertion library.
// A nested class's frames are in its outer class's file.
function suiteFrame(stack, suite) {
  const file = `${suite.split("$")[0]}.java`;
  const escaped = file.replace(/[.$]/g, "\\$&");
  const frame = new RegExp(`\\tat [^\\n(]*\\(${escaped}:(\\d+)\\)`).exec(stack);
  return { file, line: frame ? Number(frame[1]) : null };
}

// `locate` resolves a bare `Foo.java`, the suite's or one ArchUnit names, to a repo-relative path.
export function parseTestSuiteXml(xml, suite, locate = () => undefined) {
  const records = [];
  for (const [, attributes, body = ""] of xml.matchAll(TESTCASE)) {
    const failure = FAILURE.exec(body);
    if (!failure) continue;

    const name = NAME.exec(attributes)?.[1] ?? "";
    const message = decodeXml(failure[2]).replace(EXCEPTION_TYPE, "");
    const frame = suiteFrame(decodeXml(failure[3]), suite);
    const file = locate(frame.file) ?? `test/${frame.file}`;
    const line = frame.line;

    // One ArchUnit assertion names every offending site; reporting it as a single test
    // failure would hand the loop a rule to read instead of places to edit.
    if (ARCH_RULE.test(message)) {
      const sites = parseArchViolations(message, { file, line }, locate);
      // A rule-shaped message with no site lines (an assertion quoting a rule, a store
      // failure) is still one failure; dropping it would report a red suite as clean.
      if (sites.length > 0) {
        records.push(...sites);
        continue;
      }
    }
    records.push({ kind: "test", file, line, message: `${suite}.${decodeXml(name)}: ${message}` });
  }
  return records;
}

export function parseArchViolations(message, fallback, locate = () => undefined) {
  const rule = ARCH_RULE.exec(message);
  const violations = message.split("\n").slice(1).map((l) => l.trim()).filter(Boolean);
  return violations.map((violation) => {
    const site = ARCH_SITE.exec(violation);
    return {
      kind: "arch",
      file: site ? locate(site[1]) ?? site[1] : fallback.file,
      // ArchUnit writes :0 for a site it has no line for (a return type, a field
      // declaration) — that is absence, not line zero.
      line: site ? Number(site[2]) || null : fallback.line,
      message: rule ? `Rule '${rule[1]}' violated: ${violation}` : violation,
    };
  });
}

function readTestResults(locate) {
  if (!existsSync(TEST_RESULT_DIR)) return [];
  const records = [];
  for (const entry of readdirSync(TEST_RESULT_DIR).sort()) {
    const suite = /^TEST-(.+)\.xml$/.exec(entry);
    if (!suite) continue;
    const xml = readFileSync(join(TEST_RESULT_DIR, entry), "utf8");
    records.push(...parseTestSuiteXml(xml, suite[1], locate));
  }
  return records;
}

function decodeXml(text) {
  return text
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&#(\d+);/g, (_, code) => String.fromCharCode(Number(code)))
    .replace(/&amp;/g, "&");
}

function repoRelative(path) {
  const prefix = `${PROJECT_ROOT}/`;
  return path.startsWith(prefix) ? path.slice(prefix.length) : path;
}

// Indexes app/ and test/ by file name so ArchUnit's bare `Foo.java` becomes a path an
// editor can open. A name owned by two files resolves to nothing rather than to a guess.
function sourceLocator() {
  const index = new Map();
  const walk = (dir, prefix) => {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      const path = join(dir, entry.name);
      if (entry.isDirectory()) walk(path, `${prefix}/${entry.name}`);
      else if (entry.name.endsWith(".java")) {
        index.set(entry.name, index.has(entry.name) ? null : `${prefix}/${entry.name}`);
      }
    }
  };
  for (const root of ["app", "test"]) {
    const dir = join(PROJECT_ROOT, root);
    if (existsSync(dir) && statSync(dir).isDirectory()) walk(dir, root);
  }
  return (name) => index.get(name) ?? undefined;
}

/**
 * The backend run for a bin/select-tests.mjs answer: none, the whole suite, or the listed classes, on Gradle's test
 * task. Anything that is not a clean answer (an empty or failed selection) runs the whole suite. --rerun because
 * Gradle skips a test task whose inputs are unchanged, and the suite also reads files that are none of them.
 */
export function backendRun(selection, gradlew) {
  const answer = (selection ?? "").trim();
  if (answer === "NONE") return { skip: true, label: "no backend test reaches the change" };
  if (answer === "" || answer === "ALL" || /\s/.test(answer)) {
    return { command: gradlew, args: ["test", "--rerun"], label: "the whole suite" };
  }
  const classes = answer.split(",");
  return {
    command: gradlew,
    args: ["test", "--rerun", ...classes.flatMap((c) => ["--tests", c])],
    label: `${classes.length} classes the change reaches`,
  };
}

function fail(message) {
  process.stderr.write(`${message}\n`);
  return 2;
}

function main(argv) {
  let runTests = false;
  let selectBase;
  let depth;
  let out;
  for (let i = 0; i < argv.length; i++) {
    switch (argv[i]) {
      case "--tests": runTests = true; break;
      case "--select":
        selectBase = argv[++i];
        if (selectBase === undefined || selectBase.startsWith("-")) return fail("Error: --select needs a base ref");
        break;
      case "--depth":
        depth = argv[++i];
        if (!/^\d+$/.test(depth ?? "")) return fail("Error: --depth needs a whole number");
        break;
      case "--out":
        out = argv[++i];
        if (out === undefined || out.startsWith("-")) return fail("Error: --out needs a file path");
        break;
      case "--help": case "-h": process.stdout.write(`${USAGE}\n`); return 0;
      default: return fail(`Error: unknown option '${argv[i]}'\n${USAGE}`);
    }
  }

  if (depth !== undefined && selectBase === undefined) return fail("Error: --depth needs --select");

  process.stderr.write("==> Compiling (./gradlew compileTestJava)...\n");
  const gradlew = join(PROJECT_ROOT, WINDOWS ? "gradlew.bat" : "gradlew");
  const compile = spawnSync(gradlew, ["compileTestJava", "--console=plain"],
    { cwd: PROJECT_ROOT, encoding: "utf8" });
  if (compile.error) return fail(`Error: could not run ${gradlew} — ${compile.error.message}`);
  const records = parseCompileDiagnostics(`${compile.stdout}${compile.stderr}`);
  // A build that fails for a reason javac never printed (a Gradle configuration error, a
  // missing framework) would otherwise be reported as a clean tree.
  if (compile.status !== 0 && records.length === 0) {
    process.stderr.write(`${compile.stdout}${compile.stderr}`);
    return fail("Error: the compile failed but emitted no javac diagnostic — see above.");
  }

  if (runTests && records.length > 0) {
    process.stderr.write("==> Skipping tests — the tree does not compile.\n");
  } else if (runTests) {
    // A report left by an earlier run, of a class since deleted or outside this selection, would be read back as
    // this run's.
    rmSync(TEST_RESULT_DIR, { recursive: true, force: true });
    let selection;
    if (selectBase !== undefined) {
      const select = spawnSync(process.execPath, [join(PROJECT_ROOT, "bin", "select-tests.mjs"), "--base", selectBase, "--head", "HEAD",
        ...(depth === undefined ? [] : ["--depth", depth])],
        { cwd: PROJECT_ROOT, encoding: "utf8" });
      if (select.status === 0) selection = select.stdout;
      else process.stderr.write(`==> The selection failed, so the whole suite runs: ${(select.stderr || select.error?.message || "").trim()}\n`);
    }
    const run = backendRun(selectBase === undefined ? "ALL" : selection, gradlew);
    process.stderr.write(`==> Selection: ${run.label}\n`);
    if (!run.skip) {
      process.stderr.write(`==> Running backend tests (${run.command} ${run.args[0]})...\n`);
      const tests = spawnSync(run.command, run.args, { cwd: PROJECT_ROOT, stdio: ["ignore", 2, 2], shell: WINDOWS });
      if (tests.error) return fail(`Error: could not run '${run.command} ${run.args[0]}' — ${tests.error.message}`);
      records.push(...readTestResults(sourceLocator()));
      if (tests.status !== 0 && records.length === 0) {
        return fail(`Error: '${run.command} ${run.args[0]}' failed but no test report records a failure.`);
      }
    }
  }

  const json = `${JSON.stringify(records, null, 2)}\n`;
  if (out) {
    writeFileSync(out, json);
    process.stderr.write(`==> ${records.length} diagnostic(s) written to ${out}\n`);
  } else {
    process.stdout.write(json);
  }
  return records.length === 0 ? 0 : 1;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  // Not process.exit, which drops whatever a pipe has not taken yet (JF-1653).
  process.exitCode = main(process.argv.slice(2));
}
