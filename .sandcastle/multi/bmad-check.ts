// Live check that BMAD can build stories of a repository on the list: its container gets the checkout's BMAD, whose
// script renders the skill there with the factory's overrides, and git sees no change. Needs Docker. No model call.
// `pnpm exec tsx multi/bmad-check.ts leaveflow`
import assert from "node:assert/strict";
import { dropFolder } from "../merge.ts";
import { BMAD_MOUNT, SKILL, bmadCopy, installBmad } from "./bmad.ts";
import { openRepository } from "./folders.ts";
import { ensureImage } from "./image.ts";
import { ensureNetwork } from "./network.ts";
import { REPOSITORIES_FILE, loadRepositories } from "./repos.ts";
import { gitIn, openBox } from "./story.ts";

const [name] = process.argv.slice(2);
const listed = loadRepositories().served.find((r) => r.name === name);
if (!listed) throw new Error(`usage: pnpm exec tsx multi/bmad-check.ts <repository>, one that ${REPOSITORIES_FILE} lists and the factory serves`);
const ready = <T extends object>(it: T | { notReady: string }): T => {
  if ("notReady" in it) throw new Error(it.notReady);
  return it as T;
};
const repository = ready(openRepository(listed));
const bmad = bmadCopy(repository);
assert.ok(bmad, `${listed.checkout} has no BMAD`);
const image = ready(await ensureImage(repository));
const network = ready(await ensureNetwork(repository, false));

// Not a story's: no ticket has this key.
const branch = `agent/${name}-bmad-check`;
const { clone } = repository.folders;
gitIn(clone, "branch", "--force", "--no-track", branch, repository.settings.baseBranch);
try {
  await using box = await openBox(repository, image, network, branch, bmad);
  const run = async (command: string): Promise<string> => {
    const { exitCode, stdout, stderr } = await box.exec(command);
    assert.equal(exitCode, 0, `${command}: ${stderr || stdout}`);
    return stdout.trim();
  };
  assert.notEqual((await box.exec(`touch ${BMAD_MOUNT}/written`)).exitCode, 0, "the container can write to the copy that other stories read");
  console.log(`BMAD ${await installBmad(repository, (command) => box.exec(command))} is in the container`);
  const rendered = (await run(`uv run --no-cache _bmad/scripts/render_skill.py --project-root "$PWD" --skill "$PWD/${SKILL}"`)).match(/^read and follow (.+)$/m)?.[1];
  assert.ok(rendered, "the script names no file to follow");
  const text = await run(`cat '${rendered}'`);
  for (const ours of ["one phase of a software factory", "<promise>COMPLETE</promise>"]) assert.ok(text.includes(ours), `the skill lacks the factory's "${ours}"`);
  assert.equal(await run("git add --refresh -- . && git status --porcelain"), "", "git sees BMAD's files");
  console.log("Its skill has the factory's overrides, and git sees no change");
} finally {
  dropFolder(clone, branch);
  gitIn(clone, "branch", "--delete", "--force", branch);
}
