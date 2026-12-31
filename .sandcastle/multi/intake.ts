// A repository's ticket sources: the Jira project and the GitHub repository its settings file names, their stories under
// the factory's own keys. README.md, "Tickets and story keys".
import { githubIssues } from "../github.ts";
import { ownedBy } from "../jira-intake.ts";
import { jiraTracker } from "../jira-tracker.ts";
import { landedOn } from "../merge.ts";
import { GITHUB_ENV_FILE, JIRA_ENV_FILE, readEnvFile } from "../paths.ts";
import { saveTo, type Snapshot, type Tracker } from "../tracker.ts";
import type { OpenTicketSources, Repository, TicketSettings, TicketSource } from "./contract.ts";
import { splitKey, storyKey } from "./keys.ts";
import { sourcesOf } from "./settings.ts";

// Read again at every request, so a token put right is used at the next poll.
const credential = (file: string, name: string): string => {
  const value = readEnvFile(file)[name];
  if (!value) throw new Error(`${file} holds no ${name}`);
  return value;
};

// The repositories share one Jira, so a link can lead from one's story to another's.
const holderOf = (ticket: string, served: Repository[]): Repository | undefined =>
  served.find(({ settings }) => sourcesOf(settings).some((t) => t.source === "jira" && ownedBy(t.project)(ticket)));

export const openTicketSources: OpenTicketSources = (repository, served) => {
  const { name, folders } = repository;
  const story = (ticket: string): string => storyKey(name, ticket);
  const blocker = (ticket: string): string => {
    const holder = holderOf(ticket, served);
    return holder ? storyKey(holder.name, ticket) : ticket;
  };
  const named = (s: Snapshot): Snapshot => ({ ...s, key: story(s.key), blockedBy: s.blockedBy.map((b) => ({ ...b, key: blocker(b.key) })) });
  const save = (s: Snapshot) => saveTo(folders.state)(named(s));

  const trackerOf = (tickets: TicketSettings): Tracker => tickets.source === "jira" ? jiraTracker({
    project: tickets.project,
    connect: () => ({ url: credential(JIRA_ENV_FILE, "JIRA_URL"), token: credential(JIRA_ENV_FILE, "JIRA_PERSONAL_TOKEN") }),
    landed: (ticket) => {
      const holder = holderOf(ticket, served);
      if (!holder) return false;
      const key = storyKey(holder.name, ticket);
      return landedOn(holder.checkout, key, holder.settings.baseBranch, [key, ticket]);
    },
    save,
    afterMerge: "The story stays in Review until a release carries it, or is Done if its project has no Review status.",
  }) : githubIssues({
    repository: tickets.repository,
    token: () => credential(GITHUB_ENV_FILE, "GITHUB_TOKEN"),
    save,
    afterMerge: "The issue closes once the merge is pushed to GitHub.",
  });

  const trackers = sourcesOf(repository.settings).map((tickets) => ({ tracker: trackerOf(tickets), others: tickets.source === "github" }));
  // A defect found outside a story is filed in Jira, whichever source the story is of: an issue would publish it.
  const findings = trackers.find(({ tracker }) => tracker.findings)?.tracker.findings;
  return trackers.map(({ tracker, others }) => {
    const owns = (key: string): boolean => {
      const parts = splitKey(key);
      return parts?.repository === name && tracker.owns(parts.ticket);
    };
    // Every write goes through here, so none reaches a ticket of another repository or of a project nobody serves.
    const ticketOf = (key: string): string => {
      if (!owns(key)) throw new Error(`${key} is not a story of ${name}`);
      return splitKey(key)!.ticket;
    };
    const on = <A extends unknown[], R>(call: (ticket: string, ...rest: A) => R) => (key: string, ...rest: A): R => call(ticketOf(key), ...rest);
    const stories = (read: () => Promise<string[]>) => async () => (await read()).map(story);

    return {
      repository: name,
      others,
      name: tracker.name,
      header: tracker.header,
      markup: tracker.markup,
      afterMerge: tracker.afterMerge,
      owns,
      intake: async () => (await tracker.intake()).map(named),
      inReview: stories(tracker.inReview),
      mergeQueue: stories(tracker.mergeQueue),
      orphaned: stories(tracker.orphaned),
      snapshotToState: async (key) => named(await tracker.snapshotToState(ticketOf(key))),
      // Any key a blocker can have, since it is only read: another served repository's, or the bare one of a project
      // nobody serves.
      blocker: tracker.blocker && (async (key) => {
        const read = await tracker.blocker!(splitKey(key)?.ticket ?? key);
        return { ...read, key, blockedBy: read.blockedBy.map(blocker) };
      }),
      claim: on(tracker.claim),
      started: on(tracker.started),
      reviewing: on(tracker.reviewing),
      blocked: on(tracker.blocked),
      requeued: on(tracker.requeued),
      unblocked: tracker.unblocked && on(tracker.unblocked),
      merged: on(tracker.merged),
      done: on(tracker.done),
      settled: on(tracker.settled),
      comment: on(tracker.comment),
      addLabel: on(tracker.addLabel),
      removeLabel: on(tracker.removeLabel),
      mergeMessage: on(tracker.mergeMessage),
      findings: findings && {
        filedFindings: findings.filedFindings,
        fileFinding: (source, finding) => findings.fileFinding({ ...source, key: ticketOf(source.key) }, finding),
      },
    };
  });
};

// fetch rejects with a bare "fetch failed", and what failed is on its cause.
export const reason = (error: unknown): string => {
  if (!(error instanceof Error)) return String(error);
  const said = error.message || (error as { code?: string }).code || error.name;
  return error.cause === undefined ? said : `${said}: ${reason(error.cause)}`;
};

export type Reading<T> = { source: TicketSource; found: T[] } | { source: TicketSource; unread: string };

// What `read` finds in every source, all asked at once. One that fails, or has not answered after `seconds`, comes back
// unread with the reason, so it stops nothing but its own repository.
export const readEach = <T>(sources: TicketSource[], read: (source: TicketSource) => Promise<T[]>, seconds = 60): Promise<Reading<T>[]> =>
  Promise.all(
    sources.map(async (source) => {
      let timer: NodeJS.Timeout | undefined;
      const late = new Promise<never>((_, reject) => {
        timer = setTimeout(() => reject(new Error(`no answer after ${seconds} seconds`)), seconds * 1000);
      });
      try {
        return { source, found: await Promise.race([read(source), late]) };
      } catch (error) {
        return { source, unread: reason(error) };
      } finally {
        clearTimeout(timer);
      }
    }),
  );
