// Today's factory's Jira source: the JF project, whose stories land on the main of the checkout the factory lives in.
import { PROJECT } from "./jira-intake.ts";
import { jiraTracker } from "./jira-tracker.ts";
import { JIRA_ENV_FILE, REPO_ROOT, STATE, readEnvFile } from "./paths.ts";
import { landedOn } from "./merge.ts";
import { saveTo } from "./tracker.ts";

// Only from FACTORY_HOME/jira.env, never .env, which the gateway mounts: no container ever holds the Jira token.
const env = readEnvFile(JIRA_ENV_FILE);
if (!env.JIRA_URL || !env.JIRA_PERSONAL_TOKEN) throw new Error(`no Jira credentials: put JIRA_URL and JIRA_PERSONAL_TOKEN in ${JIRA_ENV_FILE}`);

export const jira = jiraTracker({
  project: PROJECT,
  connect: () => ({ url: env.JIRA_URL, token: env.JIRA_PERSONAL_TOKEN }),
  // The checkout the factory merges into, which main.ts calls CHECKOUT.
  landed: (key) => landedOn(REPO_ROOT, key),
  save: saveTo(STATE),
  afterMerge: "The story stays in Review: /deploy ships it and moves it to Done when a release carries it.",
  workflow: { review: true, sprints: true },
});
export const { fileFinding, filedFindings } = jira.findings!;
