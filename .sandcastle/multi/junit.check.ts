import "./check-home.ts";
import assert from "node:assert/strict";
import * as fs from "node:fs";
import * as path from "node:path";
import { test } from "node:test";
import { parseJUnit, type Case } from "./junit.ts";

const report = (file: string) => fs.readFileSync(path.join(import.meta.dirname, "fixtures", file), "utf8");
const outcomes = (cases: Case[]) => cases.map((c) => [c.classname, c.name, c.outcome]);
const refused = (xml: string): string => {
  try {
    parseJUnit(xml);
  } catch (error) {
    return (error as Error).message;
  }
  return "read";
};

test("Vitest's own report is read: each test by file and name, its outcome, and why it failed", () => {
  const cases = parseJUnit(report("vitest/branch.xml"));
  const file = "tests/booking.test.ts";
  assert.deepEqual(outcomes(cases), [
    [file, "booking > counts the nights", "passed"],
    [file, "booking > prints on the shop's printer", "failed"],
    [file, 'booking > quotes <b>"two" & more</b> für 2 Gäste', "failed"],
    [file, "booking > holds a room for an hour", "skipped"],
    [file, "booking > answers in time", "failed"],
    [file, "booking > rounds up", "passed"],
    [file, "booking > rounds up", "passed"],
    ["tests/guests.test.ts", "tests/guests.test.ts", "failed"],
    ["tests/rooms.test.ts", "has three rooms", "passed"],
  ]);
  assert.equal(cases[2].message, [
    "expected '€ 220' to be '€ 200' // Object.is equality",
    "",
    "AssertionError: expected '€ 220' to be '€ 200' // Object.is equality",
    "",
    'Expected: "€ 200"',
    'Received: "€ 220"',
    "",
    " ❯ tests/booking.test.ts:8:73",
  ].join("\n"));
});

test("cargo-nextest's own report is read by the same code, and a test's output is not taken for its failure", () => {
  const cases = parseJUnit(report("nextest/branch.xml"));
  assert.deepEqual(outcomes(cases), [
    ["booking", "tests::counts_the_nights", "passed"],
    ["booking", "tests::answers_in_time", "failed"],
    ["booking", "tests::quotes_two_nights", "failed"],
    ["booking", "tests::prints_on_the_shops_printer", "failed"],
    ["booking::guests", "counts_the_guests", "failed"],
    ["booking::rooms", "has_three_rooms", "passed"],
  ]);
  assert.equal(cases[2].message, [
    "thread 'tests::quotes_two_nights' (926) panicked at src/lib.rs:22:9",
    "thread 'tests::quotes_two_nights' (926) panicked at src/lib.rs:22:9:",
    "assertion `left == right` failed",
    "  left: 220",
    " right: 200",
    "note: run with `RUST_BACKTRACE=1` environment variable to display a backtrace",
  ].join("\n"));
});

test("a report cut off anywhere is refused, whichever runner wrote it", () => {
  for (const file of ["vitest/branch.xml", "nextest/branch.xml"]) {
    const xml = report(file).trimEnd();
    const read = Array.from({ length: xml.length }, (_, length) => length).filter((length) => refused(xml.slice(0, length)) !== "it is empty, cut off or not XML");
    assert.deepEqual(read, [], file);
    assert.equal(refused(xml), "read", file);
  }
});

test("text that is no report at all is refused, and so are tags that do not match", () => {
  for (const xml of ["", "\n", "No tests found", '<?xml version="1.0"?>', "<testsuite><testcase></testsuite></testcase>", "<testsuite/></testsuite>", "<testsuite/><testsuite>"]) {
    assert.equal(refused(xml), "it is empty, cut off or not XML", xml);
  }
  assert.deepEqual(parseJUnit("<testsuites/>"), []);
});

test("what other runners write differently", () => {
  // Jenkins' schema lets a testcase leave its classname to the suite, and Node's runner tells its files apart only by `file`.
  assert.deepEqual(parseJUnit('<testsuite name="Suite" file="a.py"><testcase name="t"/><testcase name="u" classname="C" file="b.py"/></testsuite>'), [
    { classname: "Suite", name: "t", file: "a.py", outcome: "passed", message: "" },
    { classname: "C", name: "u", file: "b.py", outcome: "passed", message: "" },
  ]);
  const [failed] = parseJUnit("<testsuite><testcase name='it&#39;s &#x3e; 1'><skipped/><error message='m'/><failure><![CDATA[a < b && c]]></failure></testcase></testsuite>");
  assert.deepEqual([failed.name, failed.outcome, failed.message], ["it's > 1", "failed", "m\na < b && c"]);
  assert.equal(parseJUnit('<testsuite><testcase name="t"><failure/><skipped/></testcase></testsuite>')[0].outcome, "failed");
  // A runner that retries by itself reports the tries a test recovered from under names of their own.
  assert.equal(parseJUnit('<testsuite><testcase name="t"><flakyFailure message="m"/></testcase></testsuite>')[0].outcome, "passed");
});

test("a failure's message is cut at 2,000 characters, its attribute and its text together", () => {
  const message = (length: number, attribute = "") =>
    parseJUnit(`<testsuite><testcase name="t"><failure message="${attribute}">${"x".repeat(length)}</failure></testcase></testsuite>`)[0].message.length;
  assert.deepEqual([message(1999), message(2000), message(2001), message(20_000_000)], [1999, 2000, 2000, 2000]);
  assert.deepEqual([message(998, "y".repeat(1000)), message(1000, "y".repeat(1000))], [1999, 2000]);
});
