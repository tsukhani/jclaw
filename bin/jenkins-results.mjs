// The builds of a Jenkins job and the test results they published, for every bin/ script that judges those results, so
// all of them tie a build to the same commit (JF-966). Contract: bin/README.md.

import { readFileSync } from "node:fs";

import { jenkinsFrom, testedCommit } from "./candidate-vouch.mjs";

const TIMEOUT_MS = 30_000;
// Test sources are the default package, so a backend class is a bare name; the frontend's are file names.
const BACKEND_CLASS = /^[A-Za-z_$][\w$]*$/;

/** Jenkins' address and Authorization header from the config file at {@code configPath}, or null when it gives none. */
export function jenkinsAt(configPath) {
  try {
    return jenkinsFrom(JSON.parse(readFileSync(configPath, "utf8")));
  } catch {
    return null;
  }
}

/** What Jenkins answers for {@code path}, or null when it has no such thing. */
export async function jenkinsJson(jenkins, path) {
  const response = await fetch(`${jenkins.base}${path}`, {
    headers: { Authorization: jenkins.authorization },
    signal: AbortSignal.timeout(TIMEOUT_MS),
  });
  if (response.status === 404) return null;
  if (!response.ok) throw new Error(`Jenkins answered ${response.status} for ${path.split("?")[0]}`);
  return response.json();
}

/**
 * The commit a build ran on: the one its success recorded, or for a build that failed, which records none, the
 * revision its SCM checked out. Null for a build that ended before its checkout.
 */
export function builtCommit(build, job) {
  return testedCommit(build, job) ?? build.actions?.find((a) => a?.lastBuiltRevision)?.lastBuiltRevision.SHA1 ?? null;
}

/**
 * The newest {@code count} builds of {@code job}, newest first, each with the {@code commit} it ran on and
 * {@code failedTests}, how many of its tests failed: null when it published no test results.
 */
export async function listBuilds(jenkins, job, count) {
  const tree = `builds[number,result,building,displayName,description,actions[lastBuiltRevision[SHA1],failCount]]{0,${count}}`;
  const builds = (await jenkinsJson(jenkins, `/job/${job}/api/json?tree=${tree}`))?.builds ?? [];
  return builds.map((build) => {
    const { actions, ...rest } = build;
    return { ...rest, commit: builtCommit(build, job), failedTests: actions?.find((a) => a?.failCount !== undefined)?.failCount ?? null };
  });
}

/**
 * A build's test report, its suites by class or test file with their seconds, and with {@code cases} each test's
 * seconds, status and failure too, some 5 MB a build. Null when Jenkins holds none.
 */
export function testReport(jenkins, job, number, { cases = false } = {}) {
  const wanted = cases ? ",cases[className,name,duration,status,errorDetails,errorStackTrace]" : "";
  return jenkinsJson(jenkins, `/job/${job}/${number}/testReport/api/json?tree=suites[name,duration${wanted}]`);
}

/** Whether a suite or a case's class is the backend's, not a frontend test file. */
export function isBackendClass(name) {
  return BACKEND_CLASS.test(name ?? "");
}
