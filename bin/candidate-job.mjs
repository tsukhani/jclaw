#!/usr/bin/env node
// Creates or updates the JClaw-candidate Jenkins job, or with --main the JClaw-main one, from the JClaw job's own
// config (JF-453, JF-1620). Contract and exit codes: bin/README.md.

import { readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

import { jenkinsFrom, postHeaders } from "./candidate-vouch.mjs";
import { MAIN_JOB } from "./main-build.mjs";

export const SOURCE_JOB = "JClaw";
export const CANDIDATE_JOB = "JClaw-candidate";
const TIMEOUT_MS = 30_000;
const parameter = (name, description) => `
        <hudson.model.StringParameterDefinition>
          <name>${name}</name>
          <description>${escape(description)}</description>
          <trim>false</trim>
        </hudson.model.StringParameterDefinition>`;
// Each job made from JClaw's: the branch it checks out, by the parameter that names it, and its own description.
const CANDIDATE = {
  job: CANDIDATE_JOB,
  branch: "refs/heads/${CANDIDATE_BRANCH}",
  parameter: "CANDIDATE_BRANCH",
  parameterDescription: "candidate/v<version>-rc.<N>: the branch this job checks out and names its build after, which "
    + "/release-check sets with CANDIDATE (JF-453, JF-471)",
  description: "Release candidates (JF-453). /release-check starts each build with CANDIDATE and CANDIDATE_BRANCH; "
    + "it checks out that branch and runs the release commit's own Jenkinsfile, and its Bitbucket status lands on that "
    + "commit. No webhook starts it, so the JClaw job's polling never sees a candidate. Made from the JClaw job by "
    + "bin/candidate-job.mjs.",
};
const MAIN = {
  job: MAIN_JOB,
  branch: "refs/heads/main-build/${MAIN_BUILD}",
  parameter: "MAIN_BUILD",
  parameterDescription: "The commit on main this job tests and analyses, from its branch main-build/<sha>, which "
    + "bin/main-build.mjs pushes (JF-1620)",
  description: "main between releases (JF-1620). ./jclaw.sh land and /release-check start each build with MAIN_BUILD; "
    + "it runs the tests and Sonar on that commit, and packages and releases nothing. No webhook starts it. Made from "
    + "the JClaw job by bin/candidate-job.mjs --main.",
};

const escape = (text) => text.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");

/**
 * A job's config.xml, made from the JClaw job's: the same pipeline from the same repository, with no trigger, a
 * checkout of the branch the build names instead of main, and the parameter that branch spec expands, which must exist
 * before the job's first build runs the Jenkinsfile that declares it. Throws when the config is not the shape this was
 * written against, rather than guess.
 */
function madeFrom(xml, made) {
  const triggers = /\n\s*<org\.jenkinsci\.plugins\.workflow\.job\.properties\.PipelineTriggersJobProperty>[\s\S]*?<\/org\.jenkinsci\.plugins\.workflow\.job\.properties\.PipelineTriggersJobProperty>/g;
  let config = xml.replace(triggers, "");
  const mainBranch = /<name>refs\/heads\/main<\/name>/g;
  if ((xml.match(mainBranch) ?? []).length !== 1) throw new Error(`${SOURCE_JOB}'s config does not check out refs/heads/main once`);
  config = config.replace(mainBranch, () => `<name>${made.branch}</name>`);
  // The job's own description is the root's child, two spaces in; its parameters' descriptions sit deeper.
  const description = /^ {2}<description>[\s\S]*?<\/description>$/m;
  if (!description.test(config)) throw new Error(`${SOURCE_JOB}'s config has no description`);
  config = config.replace(description, () => `  <description>${escape(made.description)}</description>`);
  if (!config.includes(`<name>${made.parameter}</name>`)) {
    if (!/<parameterDefinitions>/.test(config)) throw new Error(`${SOURCE_JOB}'s config declares no parameters`);
    config = config.replace(/<parameterDefinitions>/, () => `<parameterDefinitions>${parameter(made.parameter, made.parameterDescription)}`);
  }
  if (/PipelineTriggersJobProperty|BitbucketWebhookTriggerImpl/.test(config)) throw new Error("a trigger is left in the config");
  return config;
}

export const candidateJobConfig = (xml) => madeFrom(xml, CANDIDATE);
export const mainJobConfig = (xml) => madeFrom(xml, MAIN);

/** 0 when the job is (or, without --apply, would be) created or updated, 2 when it is not. */
async function run(args, configPath) {
  const made = args[0] === "--main" ? MAIN : CANDIDATE;
  const rest = made === MAIN ? args.slice(1) : args;
  const apply = rest[0] === "--apply";
  if (rest.length > 1 || (rest.length === 1 && !apply)) return { code: 2, lines: ["give no argument to see the change, or --apply to make it, after --main for the job that builds main"] };
  let jenkins;
  try {
    jenkins = jenkinsFrom(JSON.parse(readFileSync(configPath, "utf8")));
  } catch {
    jenkins = null;
  }
  if (!jenkins) return { code: 2, lines: ["no jenkins MCP server with an Authorization header in " + configPath] };
  const call = (url, init = {}) => fetch(url, { ...init, redirect: "manual", signal: AbortSignal.timeout(TIMEOUT_MS) });
  const auth = { Authorization: jenkins.authorization };
  try {
    const source = await call(`${jenkins.base}/job/${SOURCE_JOB}/config.xml`, { headers: auth });
    if (!source.ok) return { code: 2, lines: [`Jenkins answered ${source.status} for ${SOURCE_JOB}'s config`] };
    let config;
    try {
      config = madeFrom(await source.text(), made);
    } catch (error) {
      return { code: 2, lines: [error.message] };
    }
    const exists = (await call(`${jenkins.base}/job/${made.job}/api/json?tree=name`, { headers: auth })).ok;
    const verb = exists ? "update" : "create";
    if (!apply) return { code: 0, lines: [`Would ${verb} ${made.job} from ${SOURCE_JOB}: no trigger, ${made.branch} checked out, the ${made.parameter} parameter. --apply makes it.`] };
    const headers = await postHeaders(jenkins, "application/xml");
    const url = exists ? `${jenkins.base}/job/${made.job}/config.xml` : `${jenkins.base}/createItem?name=${made.job}`;
    const written = await call(url, { method: "POST", headers, body: config });
    if (!written.ok) return { code: 2, lines: [`Jenkins answered ${written.status} to the ${verb} of ${made.job}`] };
    return { code: 0, lines: [`${exists ? "Updated" : "Created"} ${made.job} from ${SOURCE_JOB}.`] };
  } catch (error) {
    return { code: 2, lines: [`Jenkins could not be asked: ${error.message}`] };
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const configPath = process.env.JCLAW_CLAUDE_JSON ?? join(homedir(), ".claude.json");
  const { code, lines } = await run(process.argv.slice(2), configPath);
  (code === 0 ? process.stdout : process.stderr).write(`${lines.join("\n")}\n`);
  process.exit(code);
}
