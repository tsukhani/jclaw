// A repository's settings file: its schema, and the read from the base branch. README.md, "The settings file", is the
// contract with the people who write one.
import { execFileSync } from "node:child_process";
import { posix } from "node:path";
import { z } from "zod";
import type { Settings, TicketSettings } from "./contract.ts";

export const SETTINGS_PATH = ".software-factory.json";

const isCommand = (text: string) => text.trim() !== "";
const command = z.string().refine(isCommand, "must be a command");
const fromRoot = (path: string) => !path.startsWith("~") && !path.split("/").some((part) => ["", ".", ".."].includes(part));

// A model call through an allowed host would leave by a way that is not the gateway's own route.
const MODEL_HOST = "api.anthropic.com";
const publicHost = (host: string) =>
  /^\.?([a-z0-9-]+\.)+[a-z]{2,}$/.test(host) && !/\.(internal|local|localhost)$/.test(host) && !(host === MODEL_HOST || (host.startsWith(".") && MODEL_HOST.endsWith(host)));

const TicketSource = z.discriminatedUnion("source", [
  z.strictObject({ source: z.literal("jira"), project: z.string().regex(/^[A-Z][A-Z0-9_]+$/, "must be a Jira project's key, such as LF") }),
  z.strictObject({ source: z.literal("github"), repository: z.string().regex(/^[\w-]+\/[\w.-]+$/, "must be a GitHub repository, such as owner/name") }),
]);

const Schema: z.ZodType<Settings> = z.strictObject({
  baseBranch: z.string(),
  container: z.string().refine((p) => fromRoot(p) && /(^|\/)\.?devcontainer\.json$/.test(p), "must be the path of a devcontainer.json in this repository"),
  setup: command,
  check: command,
  tests: z
    .array(
      z.strictObject({
        name: z.string().regex(/^[a-z0-9][a-z0-9-]*$/, "must be lowercase letters, digits and dashes"),
        run: command,
        reports: z.string().refine((p) => fromRoot(p) && /^[\w./*-]+\.xml$/.test(p) && !p.includes("**"), "must be the path of XML files in this repository, with * for any part of one name"),
        rerun: z
          .strictObject({
            run: z.string().includes("{tests}", "must hold {tests}, where the tests to rerun go"),
            each: z.string().regex(/\{(classname|name|file)\}/, "must hold {classname}, {name} or {file}"),
          })
          .optional(),
        select: command.optional(),
      }).refine((test) => !test.select || test.rerun, "select needs rerun, which runs the tests it names"),
    )
    .min(1, "must hold at least one test command")
    .refine((tests) => new Set(tests.map((t) => t.name)).size === tests.length, "must each have a name of their own"),
  // Another tool's syntax would match nothing here, and the file it meant would merge unread.
  sensitivePaths: z.array(z.string().refine((p) => fromRoot(p.replace(/\/$/, "")) && !/[{}?\\]|^!/.test(p), "must be a path from the repository's root, with * and ** as its only wildcards")),
  hosts: z.array(z.string().refine(publicHost, `must be a public host name in lowercase, with a leading dot for its subdomains, and not ${MODEL_HOST}`)),
  limits: z.strictObject({ memoryGb: z.number().positive(), cpus: z.number().positive(), commandMinutes: z.number().positive() }),
  // Two of a kind could each hold a story of the same key.
  tickets: z.union([TicketSource, z.array(TicketSource).refine((list) => list.length > 0 && new Set(list.map((t) => t.source)).size === list.length, "must be one source, or a list of one Jira project and one GitHub repository")]),
});
export const sourcesOf = ({ tickets }: Settings): TicketSettings[] => [tickets].flat();

// Of a value that can be one thing or a list of them, the problems of the one it is.
const issuesIn = (issues: z.core.$ZodIssue[]): z.core.$ZodIssue[] =>
  issues.flatMap((issue) => {
    if (issue.code !== "invalid_union" || issue.errors.length === 0) return [issue];
    const own = issue.errors.find((tried) => !tried.some((e) => e.code === "invalid_type" && e.path.length === 0)) ?? issue.errors[0];
    return issuesIn(own.map((e) => ({ ...e, path: [...issue.path, ...e.path] })));
  });

// Every problem in one line, each with its key; `unknownKey` says why a key the schema does not have is refused.
export const problems = (error: z.ZodError, unknownKey: string): string => {
  const at = (path: PropertyKey[]) => path.map((p) => (typeof p === "number" ? `[${p}]` : `.${String(p)}`)).join("").replace(/^\./, "");
  return issuesIn(error.issues)
    .flatMap((issue) =>
      issue.code === "unrecognized_keys"
        ? issue.keys.map((key) => `${at([...issue.path, key])} ${unknownKey}`)
        : [`${at(issue.path)} ${issue.message}`.trim()],
    )
    .join("; ");
};

// A devcontainer.json may hold comments and trailing commas. Each pattern skips strings, so a URL keeps its slashes.
export const plainJson = (text: string) =>
  text.replace(/("(?:\\.|[^"\\])*")|\/\/.*|\/\*[^]*?\*\//g, "$1").replace(/("(?:\\.|[^"\\])*")|,(?=\s*[}\]])/g, "$1");

// `schema`'s value from JSON text, or an Error naming `file`, each key at fault and why.
export const parseJson = <T>(schema: z.ZodType<T>, text: string, file: string, unknownKey: string): T => {
  let json: unknown;
  try {
    json = JSON.parse(text);
  } catch (error) {
    throw new Error(`${file} is not valid JSON: ${(error as Error).message}`);
  }
  const parsed = schema.safeParse(json, { error: (issue) => (issue.input === undefined ? "is missing" : undefined) });
  if (!parsed.success) throw new Error(`${file}: ${problems(parsed.error, unknownKey)}`);
  return parsed.data;
};

export const parseSettings = (text: string, file = SETTINGS_PATH): Settings =>
  parseJson(Schema, text, file,
    "is not a key it can hold: every command in it runs in the story's container, and one for the operator's machine goes in the factory's repository list, repositories.json");

export const git = (repo: string, ...args: string[]) => execFileSync("/usr/bin/git", ["-C", repo, ...args], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] });
export const reads = (repo: string, ...args: string[]): boolean => {
  try {
    git(repo, ...args);
    return true;
  } catch {
    return false;
  }
};

// The settings `checkout` has committed on `baseBranch`, or an Error saying what is wrong with them. A story's branch
// and the checkout's own files are never read: whoever writes the branch could loosen the gate that judges it.
export const readSettings = (checkout: string, baseBranch: string): Settings => {
  if (!reads(checkout, "rev-parse", "--git-dir")) throw new Error(`repositories.json: checkout ${checkout} is not a git repository`);
  const base = `refs/heads/${baseBranch}`;
  if (!reads(checkout, "rev-parse", "--verify", `${base}^{commit}`)) throw new Error(`repositories.json: baseBranch ${baseBranch} is not a branch of ${checkout}`);
  if (!reads(checkout, "cat-file", "-e", `${base}:${SETTINGS_PATH}`)) throw new Error(`${SETTINGS_PATH} is not committed on ${baseBranch}`);
  const file = `${SETTINGS_PATH} on ${baseBranch}`;
  const settings = parseSettings(git(checkout, "cat-file", "blob", `${base}:${SETTINGS_PATH}`), file);
  if (settings.baseBranch !== baseBranch) {
    throw new Error(`${file}: baseBranch is ${settings.baseBranch}, and repositories.json says ${baseBranch}`);
  }
  return settings;
};

// `*` stays within one name and `**` crosses folders. A pattern that names a folder takes in all of it, and case does
// not count, since a Mac's disk ignores it. Not path.matchesGlob, whose `**/Dockerfile` misses .devcontainer/Dockerfile.
export const matching = (pattern: string) => {
  const wildcards: Record<string, string> = { "**/": "(.*/)?", "**": ".*", "*": "[^/]*" };
  const source = pattern.replace(/\/$/, "").replace(/\*\*\/|\*\*|\*|[.+?^${}()|[\]\\]/g, (token) => wildcards[token] ?? `\\${token}`);
  return new RegExp(`^${source}(/.*)?$`, "is");
};

// The Dockerfile that `container` names at `commit`, as image.ts finds it. Throws when that cannot be told.
const dockerfileOf = (clone: string, commit: string, container: string): string | undefined => {
  const { dockerFile, build } = JSON.parse(plainJson(git(clone, "cat-file", "blob", `${commit}:${container}`)));
  const named: string | undefined = dockerFile ?? build?.dockerfile;
  if (named?.includes("${")) throw new Error(`${named} holds a variable`);
  return named && posix.join(posix.dirname(container), named);
};

// The files `commit` changes in `clone` that a human must read before they are merged. By default git leaves out the old
// name of a renamed file and puts a name that is not plain ASCII in quotes, and either would hide one. The container's
// files always count, since whoever changes them on the base branch chooses what the next image build runs on this
// machine, and so does .sandcastle/, where Sandcastle looks for settings of its own.
export const sensitiveFiles = (clone: string, commit: string, settings: Settings, base = `refs/heads/${settings.baseBranch}`): string[] => {
  const folder = posix.dirname(settings.container);
  const always = [SETTINGS_PATH, settings.container, ...(folder === "." ? [] : [folder]), ".devcontainer", ".sandcastle"];
  const unknown: string[] = [];
  try {
    always.push(dockerfileOf(clone, base, settings.container) ?? settings.container);
  } catch {
    unknown.push(`the Dockerfile of ${settings.container}, which cannot be read on ${settings.baseBranch}`);
  }
  const patterns = [...always, ...settings.sensitivePaths].map(matching);
  const changed = git(clone, "diff", "--name-only", "--no-renames", "-z", `${base}...${commit}`).split("\0");
  return [...unknown, ...changed.filter((file) => file !== "" && patterns.some((p) => p.test(file)))];
};
