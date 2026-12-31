// Host-side Jira access for one project's stories: intake of `afk` stories and the write-backs. The agent never touches
// Jira; it only sees the snapshot saved here. jira.ts opens it for today's factory, multi/intake.ts for each repository.
import { blockersOf, cleared, inReviewJqlOf, intakeJql, mergeJql, notCandidate, openBlockersOf, ownedBy, unblocked } from "./jira-intake.ts";
import { FOUND_LABEL, findingLocation, findingSummary, type Finding } from "./brief.ts";
import { settleLabels, type Blocker, type Snapshot, type Tracker } from "./tracker.ts";

const EPIC_LINK = "customfield_10002";

// Every comment the factory posts starts with this; the reviewer's own comments never do.
const FACTORY_HEADER = "h3. AFK factory";

// What a project may lack. Without a Review status, an offered story stays In Progress labelled afk-review, and a merged
// one goes to Done, having nowhere to wait for a release. Without sprints, every To Do story may be a candidate.
export type Workflow = { review: boolean; sprints: boolean };

export type JiraProject = {
  project: string;
  // Asked at every request, so a source without credentials fails its own reads and nothing else.
  connect: () => { url: string; token: string };
  // Whether the work of a story, of this project or of another, is on the main of the checkout that holds it.
  landed: (key: string) => boolean;
  // Keeps each snapshot the factory takes of a story.
  save: (snapshot: Snapshot) => void;
  afterMerge: string;
  // Read from Jira when it is left out.
  workflow?: Workflow;
};

export const jiraTracker = ({ project, connect, landed, save, afterMerge, workflow: given }: JiraProject): Tracker => {
  // Jira's REST shapes are read field by field below, so the payload stays untyped.
  const api = async (path: string, init: { method?: string; body?: unknown } = {}): Promise<any> => {
    const { url, token } = connect();
    const res = await fetch(url.replace(/\/$/, "") + path, {
      method: init.method ?? "GET",
      headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
      body: init.body === undefined ? undefined : JSON.stringify(init.body),
    });
    if (!res.ok) throw new Error(`Jira ${init.method ?? "GET"} ${path}: ${res.status} ${(await res.text()).slice(0, 300)}`);
    // A link is answered 201 with no body, and most other writes 204.
    const text = await res.text();
    return text ? JSON.parse(text) : undefined;
  };

  const search = async (jql: string, maxResults = 100): Promise<string[]> => {
    const found = await api(`/rest/api/2/search?jql=${encodeURIComponent(jql)}&fields=summary&maxResults=${maxResults}`);
    return found.issues.map((issue: { key: string }) => issue.key);
  };

  // An issue type can have a workflow of its own, so the project has a Review status only when every type a story can be
  // has one.
  const readWorkflow = async (): Promise<Workflow> => {
    const types: any[] = await api(`/rest/api/2/project/${project}/statuses`);
    const boards = await api(`/rest/agile/1.0/board?projectKeyOrId=${project}&type=scrum&maxResults=1`);
    return {
      review: types.filter((t) => !t.subtask && t.name !== "Epic").every((t) => t.statuses.some((s: any) => s.name === "Review")),
      sprints: boards.values.length > 0,
    };
  };
  let reading: Promise<Workflow> | undefined = given && Promise.resolve(given);
  const workflow = (): Promise<Workflow> =>
    (reading ??= readWorkflow().catch((error) => {
      reading = undefined;
      throw error;
    }));

  const snapshot = async (key: string): Promise<Snapshot> => {
    const f = (await api(`/rest/api/2/issue/${key}?fields=summary,description,labels,comment,issuelinks,updated,${EPIC_LINK}`)).fields;
    const epicKey: string | null = f[EPIC_LINK];
    const epic = epicKey ? (await api(`/rest/api/2/issue/${epicKey}?fields=summary,description,labels`)).fields : null;
    return {
      key,
      summary: f.summary,
      description: f.description ?? "",
      labels: f.labels ?? [],
      comments: (f.comment?.comments ?? []).map((c: any) => ({ author: c.author?.displayName ?? "unknown", body: c.body })),
      parent: epic ? { key: epicKey!, summary: epic.summary, description: epic.description ?? "", labels: epic.labels ?? [] } : undefined,
      blockedBy: blockersOf(f.issuelinks, landed),
      updated: f.updated,
      fetchedAt: new Date().toISOString(),
    };
  };

  // A story that blocks a candidate, without its description or comments.
  const blocker = async (key: string): Promise<Blocker> => {
    const f = (await api(`/rest/api/2/issue/${key}?fields=summary,status,labels,issuelinks,${EPIC_LINK}`)).fields;
    const epicKey: string | null = f[EPIC_LINK];
    const epicLabels = async (): Promise<string[]> => (epicKey ? ((await api(`/rest/api/2/issue/${epicKey}?fields=labels`)).fields.labels ?? []) : []);
    return {
      key,
      summary: f.summary,
      status: f.status.name,
      done: cleared(key, f.status, landed),
      reason: await notCandidate({ labels: f.labels ?? [], status: f.status.name }, epicLabels),
      blockedBy: openBlockersOf(f.issuelinks, landed),
    };
  };

  // Open epics carrying `label`: each of their stories carries it without a label of its own.
  const epicsLabelled = (label: string): Promise<string[]> =>
    search(`project = ${project} AND issuetype = Epic AND labels = ${label} AND statusCategory != Done`);

  const snapshotToState = async (key: string): Promise<Snapshot> => {
    const snap = await snapshot(key);
    save(snap);
    return snap;
  };

  const transitionTo = async (key: string, status: string) => {
    const { transitions } = await api(`/rest/api/2/issue/${key}/transitions`);
    const t = transitions.find((x: any) => x.to.name === status);
    if (!t) throw new Error(`${key} has no transition to ${status}`);
    await api(`/rest/api/2/issue/${key}/transitions`, { method: "POST", body: { transition: { id: t.id } } });
  };

  const relabel = async (key: string, ...labels: ({ add: string } | { remove: string })[]) => {
    await api(`/rest/api/2/issue/${key}`, { method: "PUT", body: { update: { labels } } });
  };
  const addLabel = (key: string, label: string) => relabel(key, { add: label });
  const removeLabel = (key: string, label: string) => relabel(key, { remove: label });

  // A merged story of a project without a Review status. One the operator has moved since stays where they put it.
  const finish = async (key: string) => {
    if ((await workflow()).review) return;
    if ((await api(`/rest/api/2/issue/${key}?fields=status`)).fields.status.name === "In Progress") await transitionTo(key, "Done");
  };

  // Every story the factory filed for a pre-existing defect, by its location, Done ones included.
  const filedFindings = async (): Promise<Map<string, string>> => {
    const known = new Map<string, string>();
    const jql = encodeURIComponent(`project = ${project} AND labels = ${FOUND_LABEL}`);
    for (let startAt = 0; ; ) {
      const page = await api(`/rest/api/2/search?jql=${jql}&fields=summary&maxResults=200&startAt=${startAt}`);
      for (const issue of page.issues) {
        const location = findingLocation(issue.fields.summary);
        if (location && !known.has(location)) known.set(location, issue.key);
      }
      startAt += page.issues.length;
      if (page.issues.length === 0 || startAt >= page.total) return known;
    }
  };

  const owns = ownedBy(project);

  // Findings go to Jira whichever tracker the story came from: a GitHub issue on the public mirror would publish a defect,
  // security ones included, before anyone has read it.
  const fileFinding = async (source: Snapshot, f: Finding): Promise<string> => {
    const fromJira = owns(source.key);
    const description = [
      f.defect,
      "",
      `Found at {{${f.location}}} by the AFK factory's review of ${source.key} (${source.summary}). That story did not change these lines, so the factory left them as they were and filed this instead.`,
      "The finding is the review agent's and unverified: confirm it before building.",
    ].join("\n");
    const fields: Record<string, unknown> = {
      project: { key: project }, issuetype: { name: "Story" }, summary: findingSummary(f), description, labels: [FOUND_LABEL],
    };
    if (fromJira && source.parent) fields[EPIC_LINK] = source.parent.key;
    const created = await api("/rest/api/2/issue", { method: "POST", body: { fields } });
    if (fromJira) {
      await api("/rest/api/2/issueLink", { method: "POST", body: { type: { name: "Relates" }, inwardIssue: { key: created.key }, outwardIssue: { key: source.key } } });
    }
    return created.key;
  };

  let myName: string | undefined;

  return {
    name: "Jira",
    header: FACTORY_HEADER,
    markup: { code: (t) => `{{${t}}}`, heading: (t) => `h4. ${t}`, bullet: (t) => `* ${t}`, met: "(/)", unmet: "(x)" },
    owns,
    // Every `afk` candidate in board order, each snapshot saved (not in git: it holds ticket text).
    // Which of them may run, and in what order, is the caller's plan.
    intake: async () => {
      const { sprints } = await workflow();
      return Promise.all((await search(intakeJql(await epicsLabelled("afk"), project, sprints), 50)).map(snapshotToState));
    },
    // afk stories awaiting human review: their branches are unmerged, so no new story may change the same files yet.
    inReview: async () => search(inReviewJqlOf(project, (await workflow()).review)),
    // Stories in review the operator has told the factory to merge.
    mergeQueue: async () => search(mergeJql(await epicsLabelled("afk-merge"), project, (await workflow()).review)),
    // Stories this user's factory was working on when it stopped: it labels what it runs, so a story a human moved to
    // In Progress is never mistaken for one, and it assigns what it runs, so another developer's harness keeps its own.
    orphaned: () => search(`project = ${project} AND labels = afk-running AND status = "In Progress" AND assignee = currentUser()`),
    snapshotToState,
    blocker,
    // Several developers' harnesses may watch one sprint, and every Jira transition is global, so moving a story is no
    // lock. A harness assigns the story to its user and reads it back after a pause longer than its own
    // claim-to-transition step: a rival that assigned first is seen here, and one that assigns later finds the story
    // already In Progress.
    claim: async (key) => {
      myName ??= (await api("/rest/api/2/myself")).name as string;
      const holder = async () => (await api(`/rest/api/2/issue/${key}?fields=status,assignee`)).fields;
      const before = await holder();
      if (before.status.name !== "To Do" || (before.assignee && before.assignee.name !== myName)) return false;
      await api(`/rest/api/2/issue/${key}/assignee`, { method: "PUT", body: { name: myName } });
      await new Promise((resolve) => setTimeout(resolve, 2000));
      const after = await holder();
      return after.status.name === "To Do" && after.assignee?.name === myName;
    },
    started: async (key) => {
      if ((await workflow()).review) {
        await transitionTo(key, "In Progress");
        await addLabel(key, "afk-running");
        // Set by an earlier offer the operator sent back.
        return removeLabel(key, "afk-review");
      }
      // Without Review the labels alone say whether an In Progress story runs or waits for its review, so they change in
      // one request, while a stop would still leave it To Do.
      await relabel(key, { add: "afk-running" }, { remove: "afk-review" });
      await transitionTo(key, "In Progress");
    },
    // Review also holds a story merged and waiting for a release (JF-505), so afk-review names the operator's queue.
    reviewing: async (key) => {
      // In one request: a stop between two would leave the story offered and running, and it would be built again.
      if (!(await workflow()).review) return relabel(key, { add: "afk-review" }, { remove: "afk-running" });
      await transitionTo(key, "Review");
      await addLabel(key, "afk-review");
      await removeLabel(key, "afk-running");
    },
    blocked: async (key) => {
      await addLabel(key, "afk-blocked");
      await removeLabel(key, "afk-running");
    },
    unblocked: async (key) => {
      const { status, labels } = (await api(`/rest/api/2/issue/${key}?fields=status,labels`)).fields;
      return unblocked({ status, labels }, (await workflow()).review);
    },
    requeued: async (key) => {
      await transitionTo(key, "To Do");
      await removeLabel(key, "afk-running");
    },
    // Done waits for the release that ships it (JF-504): /deploy's bin/jira-release.mjs moves it there. afk-merged keeps
    // the story, still in Review, out of the merge queue. Without Review the move to Done comes first: a stop after the
    // label would leave the story In Progress and out of the queue that retries it, holding back what it blocks.
    merged: async (key) => {
      await finish(key);
      await relabel(key, { add: "afk-merged" }, { remove: "afk-review" });
    },
    afterMerge,
    done: async (key) => landed(key) || (await api(`/rest/api/2/issue/${key}?fields=status`)).fields.status.statusCategory.key === "done",
    settled: async (key, landed) => {
      const { remove, add } = settleLabels(landed);
      for (const label of add) await addLabel(key, label);
      for (const label of remove) await removeLabel(key, label);
      if (landed) await finish(key);
    },
    comment: async (key, body) => {
      await api(`/rest/api/2/issue/${key}/comment`, { method: "POST", body: { body } });
    },
    addLabel,
    removeLabel,
    mergeMessage: () => undefined,
    findings: { filedFindings, fileFinding },
  };
};
