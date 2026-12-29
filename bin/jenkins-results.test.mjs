// node --test bin/jenkins-results.test.mjs

import { deepStrictEqual, rejects, strictEqual } from "node:assert";
import { test } from "node:test";

import { builtCommit, isBackendClass, jenkinsAt, listBuilds, testReport } from "./jenkins-results.mjs";
import { withJenkins } from "./jenkins-stub.mjs";

const TESTED = "a".repeat(40);
const CHECKED_OUT = "b".repeat(40);
const scm = (sha) => [{}, null, { lastBuiltRevision: { SHA1: sha } }];

test("a build's commit is the one its success recorded, or the revision its checkout took when it failed", () => {
  strictEqual(builtCommit({ description: `tested ${TESTED}`, actions: scm(CHECKED_OUT) }, "JClaw-candidate"), TESTED);
  strictEqual(builtCommit({ description: null, actions: scm(CHECKED_OUT) }, "JClaw-candidate"), CHECKED_OUT);
  strictEqual(builtCommit({ description: null, actions: [{}] }, "JClaw-candidate"), null);
  strictEqual(builtCommit({ description: null }, "JClaw-candidate"), null);
  // A push build of the JClaw job writes the record too, possibly without having run a test.
  strictEqual(builtCommit({ description: `tested ${TESTED}`, displayName: "#7", actions: scm(CHECKED_OUT) }, "JClaw"), CHECKED_OUT);
});

test("a job's builds come with their commit and how many tests failed, none failed apart from none published", async () => {
  const build = (number, result, actions) => ({ number, result, building: false, displayName: `#${number}`, description: null, actions });
  const builds = [build(4, "SUCCESS", [...scm(TESTED), { failCount: 0 }]), build(3, "FAILURE", [...scm(CHECKED_OUT), { failCount: 2 }]),
    build(2, "FAILURE", scm(CHECKED_OUT)), build(1, "SUCCESS", [])];
  await withJenkins({ "/job/Any-job/api/json": { builds } }, async ({ config, seen }) => {
    const listed = await listBuilds(jenkinsAt(config), "Any-job", 3);
    deepStrictEqual(listed, [
      { number: 4, result: "SUCCESS", building: false, displayName: "#4", description: null, commit: TESTED, failedTests: 0 },
      { number: 3, result: "FAILURE", building: false, displayName: "#3", description: null, commit: CHECKED_OUT, failedTests: 2 },
      { number: 2, result: "FAILURE", building: false, displayName: "#2", description: null, commit: CHECKED_OUT, failedTests: null },
    ]);
    deepStrictEqual(seen, ["/job/Any-job/api/json?tree=builds[number,result,building,displayName,description,actions[lastBuiltRevision[SHA1],failCount]]{0,3}"]);
    deepStrictEqual(await listBuilds(jenkinsAt(config), "No-such-job", 3), []);
  });
});

test("a build's report is asked for with its cases only when they are wanted, and is null when Jenkins holds none", async () => {
  const report = { suites: [{ name: "ATest", duration: 1 }] };
  await withJenkins({ "/job/J/7/testReport/api/json": report, "/job/J/9/testReport/api/json": 500 }, async ({ config, seen }) => {
    const jenkins = jenkinsAt(config);
    deepStrictEqual(await testReport(jenkins, "J", 7), report);
    deepStrictEqual(await testReport(jenkins, "J", 7, { cases: true }), report);
    strictEqual(await testReport(jenkins, "J", 8), null);
    await rejects(testReport(jenkins, "J", 9), { message: "Jenkins answered 500 for /job/J/9/testReport/api/json" });
    deepStrictEqual(seen.slice(0, 2), [
      "/job/J/7/testReport/api/json?tree=suites[name,duration]",
      "/job/J/7/testReport/api/json?tree=suites[name,duration,cases[className,name,duration,status,errorDetails,errorStackTrace]]",
    ]);
  });
});

test("a config that is missing or names no Jenkins gives none", () => {
  strictEqual(jenkinsAt("/nonexistent"), null);
  strictEqual(jenkinsAt(new URL("flaky-report.fixture.json", import.meta.url)), null);
});

test("a backend class is a bare name, nested or not, and a frontend suite is a file", () => {
  deepStrictEqual(["ApiChatControllerTest", "ATest$Nested", "test/a.test.ts", "test_a.test.ts", "", undefined].map(isBackendClass),
    [true, true, false, false, false, false]);
});
