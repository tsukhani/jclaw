// The repositories the factory serves: the operator's list in the factory's own folder. It holds what a repository must
// not decide for itself, which checkouts are served and what runs on the operator's machine. README.md, "The
// repository list".
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import { z } from "zod";
import { FACTORY_HOME } from "../paths.ts";
import type { ListedRepository, RefusedRepository } from "./contract.ts";
import { SETTINGS_PATH, parseJson, problems, readSettings, sourcesOf } from "./settings.ts";

export const REPOSITORIES_FILE = path.join(FACTORY_HOME, "repositories.json");

const UNKNOWN_KEY = "is not a key the list can hold";
const List = z.strictObject({ repositories: z.array(z.unknown()) });
const Entry = z.strictObject({
  // It names folders, Docker networks and story keys, which is what the length is for.
  name: z.string().regex(/^[a-z][a-z0-9-]{0,31}$/, "must be up to 32 lowercase letters, digits and dashes, starting with a letter"),
  checkout: z.string().transform((p) => p.replace(/^~(?=\/)/, os.homedir())).refine(path.isAbsolute, "must be an absolute path, or one that starts with ~/"),
  baseBranch: z.string().min(1).default("main"),
  beforeMerge: z.string().trim().min(1, "must be a command").optional(),
  afterMerge: z.string().trim().min(1, "must be a command").optional(),
  // The operator runs these: the factory only puts them in a story's comment.
  landing: z.array(z.string().trim().min(1, "must be a command")).refine((commands) => commands.some((c) => c.includes("{branch}")), { error: "must hold {branch}, where the story's branch goes", when: () => true }).optional(),
});

// A repository whose entry or settings file is wrong is refused with the reason, and the others are served. Throws only
// when the list itself cannot be read.
export const loadRepositories = (file = REPOSITORIES_FILE): { served: ListedRepository[]; refused: RefusedRepository[] } => {
  if (!fs.existsSync(file)) throw new Error(`${file} is missing: it lists the repositories the factory serves, and install-agent.sh writes one`);
  const { repositories } = parseJson(List, fs.readFileSync(file, "utf8"), file, UNKNOWN_KEY);
  const served: ListedRepository[] = [];
  const refused: RefusedRepository[] = [];
  repositories.forEach((value, i) => {
    const entry = Entry.safeParse(value, { error: (issue) => (issue.input === undefined ? "is missing" : undefined) });
    if (!entry.success) {
      const name = (value as { name?: unknown } | null)?.name;
      refused.push({ name: typeof name === "string" ? name : `repositories[${i}]`, refused: `${file}, repositories[${i}]: ${problems(entry.error, UNKNOWN_KEY)}` });
      return;
    }
    const { name, checkout, baseBranch, beforeMerge, afterMerge, landing } = entry.data;
    try {
      if (served.some((r) => r.name === name)) throw new Error(`${file}, repositories[${i}]: name ${name} is already another repository's`);
      const settings = readSettings(checkout, baseBranch);
      // Two repositories on one source would each build every story of it.
      const named = ({ settings }: Pick<ListedRepository, "settings">) => sourcesOf(settings).map((t) => JSON.stringify(t).toLowerCase());
      const owner = served.find((r) => named(r).some((source) => named({ settings }).includes(source)));
      if (owner) throw new Error(`${SETTINGS_PATH} on ${baseBranch}: tickets names the ticket source of ${owner.name}`);
      served.push({ name, checkout, ...(beforeMerge ? { beforeMerge } : {}), ...(afterMerge ? { afterMerge } : {}), ...(landing ? { landing } : {}), settings });
    } catch (error) {
      refused.push({ name, refused: (error as Error).message });
    }
  });
  return { served, refused };
};
