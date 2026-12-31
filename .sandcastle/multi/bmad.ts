// BMAD, for the stories it builds: the install in the operator's checkout, which git ignores there, so that no clone has
// it. A story's container gets a copy of it. README.md, "Stories that BMAD builds".
import { createHash } from "node:crypto";
import * as fs from "node:fs";
import * as path from "node:path";
import type { Repository } from "./contract.ts";
import { quote } from "./gate.ts";
import { bmadOverrides } from "./instructions.ts";

export const BMAD_MOUNT = "/opt/factory-bmad";
export const MANIFEST = "_bmad/_config/manifest.yaml";
const SKILLS = ".claude/skills";
export const SKILL = `${SKILLS}/bmad-build-auto`;

// The folder a container reads the checkout's BMAD from, or undefined when the checkout has none. One for each version
// installed, and never changed: a story that is starting reads it.
export const bmadCopy = ({ checkout, folders }: Repository): string | undefined => {
  const [manifest, skill] = [MANIFEST, SKILL].map((file) => path.join(checkout, file));
  if (!fs.existsSync(manifest) || !fs.existsSync(skill)) return undefined;
  const copy = path.join(folders.state, `bmad-${createHash("sha256").update(fs.readFileSync(manifest)).digest("hex").slice(0, 12)}`);
  if (fs.existsSync(copy)) return copy;
  const half = `${copy}.half`;
  fs.rmSync(half, { recursive: true, force: true });
  const bmad = path.join(checkout, "_bmad");
  // render/ holds texts that name the checkout's own path, and custom/ the operator's settings beside the committed ones,
  // which a worktree has.
  fs.cpSync(bmad, path.join(half, "_bmad"), { recursive: true, filter: (from) => !["render", "custom"].includes(path.relative(bmad, from)) });
  for (const name of fs.readdirSync(path.join(checkout, SKILLS)).filter((n) => n.startsWith("bmad-"))) {
    fs.cpSync(path.join(checkout, SKILLS, name), path.join(half, SKILLS, name), { recursive: true });
  }
  fs.renameSync(half, copy);
  return copy;
};

type Exec = (command: string) => Promise<{ exitCode: number; stdout: string; stderr: string }>;
// Puts BMAD in a story's worktree, with the factory's instructions where its skill reads them last. Returns its version.
export const installBmad = async (repository: Repository, exec: Exec): Promise<string> => {
  const { stdout, stderr, exitCode } = await exec([
    "mkdir -p _bmad/custom .claude",
    `cp -R ${BMAD_MOUNT}/. .`,
    `printf %s ${quote(bmadOverrides(repository))} > _bmad/custom/bmad-build-auto.user.toml`,
    // BMAD refuses to start on a worktree with changes.
    `changed=$(git status --porcelain) && if [ -n "$changed" ]; then echo "git does not ignore BMAD's files in this repository: $changed" >&2; exit 1; fi`,
    `sed -n 's/^  version: //p' ${MANIFEST}`,
  ].join(" && "));
  if (exitCode !== 0) throw new Error(`BMAD could not be installed in the container: ${stderr.trim()}`);
  return stdout.trim();
};
