// A Jira and a GitHub for the checks: each answers over HTTP from tickets held here, reads the JQL it is sent, and keeps
// what was written. Every request of the check goes to them, and one for any other host fails.
import * as fs from "node:fs";
import * as http from "node:http";
import * as path from "node:path";
import { HOME } from "./check-home.ts";

type Answer = { status?: number; body?: unknown };
const serve = async (answer: (method: string, url: URL, body: any) => Answer): Promise<string> => {
  const server = http.createServer((req, res) => {
    let text = "";
    req.on("data", (d) => (text += d));
    req.on("end", () => {
      const { status = 200, body } = answer(req.method!, new URL(req.url!, "http://stand-in"), text ? JSON.parse(text) : undefined);
      res.writeHead(status, { "Content-Type": "application/json" });
      res.end(body === undefined ? undefined : JSON.stringify(body));
    });
  });
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  server.unref();
  return `http://127.0.0.1:${(server.address() as { port: number }).port}`;
};

export const ME = "operator";
export type Ticket = {
  key: string;
  summary: string;
  type: string;
  status: string;
  labels: string[];
  sprint?: "active" | "future";
  epic?: string;
  assignee?: string;
  blockedBy: string[];
  comments: { author: { displayName: string }; body: string }[];
};
const CATEGORY: Record<string, string> = { "To Do": "new", "In Progress": "indeterminate", Review: "indeterminate", Done: "done" };

export class Jira {
  readonly tickets = new Map<string, Ticket>();
  // Each write in words, refused ones left out.
  readonly writes: string[] = [];
  // How many more writes are taken: the ones after them are refused, as if the factory had stopped there.
  writesLeft = Infinity;
  // Whether a write, in words, or a search, by its query, is refused.
  refuses = (_said: string): boolean => false;

  // `review` names the issue types whose workflow has a Review status.
  constructor(private readonly projects: Record<string, { review: ("Story" | "Bug")[]; board: "scrum" | "kanban" }>) {}

  // In rank order.
  add(key: string, over: Partial<Ticket> = {}): Ticket {
    const ticket: Ticket = { key, summary: `Summary of ${key}`, type: "Story", status: "To Do", labels: ["afk"], sprint: "active", blockedBy: [], comments: [], ...over };
    this.tickets.set(key, ticket);
    return ticket;
  }

  ticket(key: string): Ticket {
    return this.tickets.get(key)!;
  }

  // Whether `ticket` matches a query's text before ORDER BY. As in Jira, != and not in never match an empty field.
  private matches(jql: string, ticket: Ticket): boolean {
    const tokens = jql.match(/"[^"]*"|!=|[()=,]|[\w-]+/g)!.map((t) => t.replace(/^"(.*)"$/, "$1"));
    const values: Record<string, (string | undefined)[]> = {
      project: [ticket.key.split("-")[0]], issuetype: [ticket.type], status: [ticket.status], labels: ticket.labels, "Epic Link": [ticket.epic],
      assignee: [ticket.assignee], sprint: [ticket.sprint], statusCategory: [CATEGORY[ticket.status] === "done" ? "Done" : "Open"],
    };
    const value = (field: string): string => {
      const v = tokens.shift()!;
      if (v === "openSprints" || v === "currentUser") {
        tokens.splice(0, 2);
        return v === "openSprints" ? "active" : ME;
      }
      if (field === "project" && !this.projects[v]) throw new Error(`The value '${v}' does not exist for the field 'project'.`);
      return v;
    };
    const list = (field: string): string[] => {
      if (tokens[0] !== "(") return [value(field)];
      const all: string[] = [];
      while (tokens.shift() !== ")") all.push(value(field));
      return all;
    };
    const term = (): boolean => {
      const field = tokens.shift()!;
      if (field === "(") {
        const inside = any();
        tokens.shift();
        return inside;
      }
      const held = values[field].filter((v) => v !== undefined);
      const operator = tokens.shift()!;
      if (operator === "is") return tokens.shift() === "EMPTY" && held.length === 0;
      const negated = operator === "!=" || (operator === "not" && Boolean(tokens.shift()));
      const wanted = list(field);
      const found = held.some((v) => wanted.includes(v!));
      return negated ? held.length > 0 && !found : found;
    };
    const joined = (word: string, next: () => boolean, join: (a: boolean, b: boolean) => boolean) => (): boolean => {
      let result = next();
      while (tokens[0] === word) {
        tokens.shift();
        result = join(next(), result);
      }
      return result;
    };
    const any: () => boolean = joined("OR", joined("AND", term, (a, b) => a && b), (a, b) => a || b);
    return any();
  }

  private write(said: string, change: () => void): Answer {
    if (this.writesLeft <= 0 || this.refuses(said)) return { status: 503 };
    this.writesLeft--;
    change();
    this.writes.push(said);
    return { status: 204 };
  }

  private fields(t: Ticket) {
    const status = (name: string) => ({ name, statusCategory: { key: CATEGORY[name] } });
    return {
      summary: t.summary, description: `Text of ${t.key}`, labels: t.labels, updated: "2026-12-31", status: status(t.status),
      comment: { comments: t.comments }, assignee: t.assignee ? { name: t.assignee } : null, customfield_10002: t.epic ?? null,
      issuelinks: t.blockedBy.map((key) => ({ type: { name: "Blocks" }, inwardIssue: { key, fields: { status: status(this.ticket(key).status) } } })),
    };
  }

  answer = (method: string, url: URL, body: any): Answer => {
    const [, project] = url.pathname.match(/^\/rest\/api\/2\/project\/(\w+)\/statuses$/) ?? [];
    if (project) {
      if (!this.projects[project]) return { status: 404 };
      const statuses = (review: boolean) => ["To Do", "In Progress", ...(review ? ["Review"] : []), "Done"].map((name) => ({ name }));
      const { review } = this.projects[project];
      const types = (["Story", "Bug"] as const).map((name) => ({ name, subtask: false, statuses: statuses(review.includes(name)) }));
      return { body: [...types, { name: "Epic", subtask: false, statuses: statuses(false) }, { name: "Sub-task", subtask: true, statuses: statuses(false) }] };
    }
    if (url.pathname === "/rest/agile/1.0/board") {
      const { board } = this.projects[url.searchParams.get("projectKeyOrId")!];
      return { body: { values: board === url.searchParams.get("type") ? [{ id: 1, type: board }] : [] } };
    }
    if (url.pathname === "/rest/api/2/myself") return { body: { name: ME } };
    if (url.pathname === "/rest/api/2/search") {
      const [jql] = url.searchParams.get("jql")!.split(" ORDER BY ");
      if (this.refuses(jql)) return { status: 503 };
      try {
        const issues = [...this.tickets.values()].filter((t) => this.matches(jql, t)).map((t) => ({ key: t.key, fields: this.fields(t) }));
        return { body: { issues, total: issues.length } };
      } catch (error) {
        return { status: 400, body: { errorMessages: [(error as Error).message] } };
      }
    }
    if (url.pathname === "/rest/api/2/issue") {
      const key = `${body.fields.project.key}-${100 + this.tickets.size}`;
      this.write(`${key} filed: ${body.fields.summary}`, () => this.add(key, { summary: body.fields.summary, labels: body.fields.labels, sprint: undefined, epic: body.fields.customfield_10002 }));
      return { status: 201, body: { key } };
    }
    if (url.pathname === "/rest/api/2/issueLink") {
      const answer = this.write(`${body.inwardIssue.key} linked to ${body.outwardIssue.key}`, () => {});
      // Jira answers a link with a 201 that has no body.
      return answer.status === 204 ? { status: 201 } : answer;
    }
    const [, key, part] = url.pathname.match(/^\/rest\/api\/2\/issue\/([A-Z]+-\d+)(?:\/(\w+))?$/) ?? [];
    const ticket = this.tickets.get(key);
    if (!ticket) return { status: 404 };
    if (part === "transitions") {
      const names = Object.keys(CATEGORY).filter((name) => name !== "Review" || this.projects[key.split("-")[0]].review.some((type) => type === ticket.type));
      if (method === "GET") return { body: { transitions: names.map((name) => ({ id: name, to: { name } })) } };
      return this.write(`${key} to ${body.transition.id}`, () => (ticket.status = body.transition.id));
    }
    if (part === "assignee") return this.write(`${key} assigned`, () => (ticket.assignee = body.name));
    if (part === "comment") return this.write(`${key} comment: ${body.body}`, () => ticket.comments.push({ author: { displayName: "Factory" }, body: body.body }));
    if (method === "GET") return { body: { key, fields: this.fields(ticket) } };
    const changes: { add?: string; remove?: string }[] = body.update.labels;
    return this.write(`${key} ${changes.map((c) => (c.add ? `+${c.add}` : `-${c.remove}`)).join(" ")}`, () => {
      for (const { add, remove } of changes) {
        ticket.labels = ticket.labels.filter((l) => l !== add && l !== remove);
        if (add) ticket.labels.push(add);
      }
    });
  };
}

export type GithubIssue = { number: number; state: "open" | "closed"; labels: { name: string; by: string }[]; assignees: string[]; comments: string[]; editedBy?: string };

export class Github {
  readonly repositories = new Map<string, GithubIssue[]>();

  add(repository: string, number: number, over: Partial<GithubIssue> = {}): GithubIssue {
    const issue: GithubIssue = { number, state: "open", labels: [{ name: "afk", by: ME }], assignees: [], comments: [], ...over };
    this.repositories.set(repository, [...(this.repositories.get(repository) ?? []), issue]);
    return issue;
  }

  private rest(i: GithubIssue) {
    return { number: i.number, state: i.state, labels: i.labels.map(({ name }) => ({ name })), assignees: i.assignees.map((login) => ({ login })) };
  }

  answer = (method: string, url: URL, body: any): Answer => {
    if (url.pathname === "/user") return { body: { login: ME } };
    if (url.pathname === "/graphql") {
      const { owner, name, number } = body.variables;
      const i = this.repositories.get(`${owner}/${name}`)!.find((x) => x.number === number)!;
      const nodes = i.labels.map(({ name: label, by }) => ({ __typename: "LabeledEvent", createdAt: "2026-12-30T10:00:00Z", actor: { login: by }, label: { name: label } }));
      return { body: { data: { repository: { issue: {
        number, title: `Issue ${number} of ${owner}/${name}`, body: "Do it.", updatedAt: "2026-12-31", author: { login: ME }, lastEditedAt: i.editedBy ? "2026-12-31T10:00:00Z" : null, editor: i.editedBy ? { login: i.editedBy } : null,
        labels: { nodes: i.labels }, assignees: { nodes: i.assignees.map((login) => ({ login })) }, comments: { nodes: [] }, timelineItems: { nodes },
      } } } } };
    }
    const [, repository, number, part, label] = url.pathname.match(/^\/repos\/([^/]+\/[^/]+)\/issues(?:\/(\d+)(?:\/(\w+)(?:\/(.+))?)?)?$/) ?? [];
    const issues = this.repositories.get(repository);
    if (!issues) return { status: 404 };
    if (!number) return { body: issues.filter((i) => i.state === "open" && i.labels.some((l) => l.name === url.searchParams.get("labels"))).map((i) => this.rest(i)) };
    const issue = issues.find((i) => i.number === Number(number))!;
    if (part === "labels" && method === "POST") issue.labels.push(...body.labels.map((name: string) => ({ name, by: ME })));
    if (part === "labels" && method === "DELETE") issue.labels = issue.labels.filter((l) => l.name !== label);
    if (part === "assignees") issue.assignees = [...new Set([...issue.assignees, ...body.assignees])];
    if (part === "comments") issue.comments.push(body.body);
    return { body: this.rest(issue) };
  };
}

// Points the factory at the two, whose credentials go in the files the operator would write.
export const connect = async (jira: Jira, github: Github) => {
  const [jiraUrl, githubUrl] = [await serve(jira.answer), await serve(github.answer)];
  fs.writeFileSync(path.join(HOME, "jira.env"), `JIRA_URL=${jiraUrl}\nJIRA_PERSONAL_TOKEN=stand-in\n`);
  fs.writeFileSync(path.join(HOME, "github.env"), "GITHUB_TOKEN=stand-in\n");
  const real = globalThis.fetch;
  globalThis.fetch = async (input, init) => {
    const url = String(input).replace("https://api.github.com", githubUrl);
    if (!url.startsWith("http://127.0.0.1:")) throw new Error(`a check must not reach ${url}`);
    return real(url, init);
  };
};
