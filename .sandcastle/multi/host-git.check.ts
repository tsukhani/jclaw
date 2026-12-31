// What git on this machine does in a story's folder, which a container wrote to. Sandcastle itself opens and closes the
// folder here, so a new version of it that calls git another way is caught.
import { HOME } from "./check-home.ts";
import { commit, gitIn, newRepo } from "./check-repo.ts";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import * as fs from "node:fs";
import * as path from "node:path";
import { test } from "node:test";

const marker = path.join(HOME, "ran");
// Each in a process of its own, as each factory is: what it sets for git must come from its own modules.
const close = (factory: string | undefined, clone: string, branch: string, leave: string): { ran: boolean; kept: boolean } => {
  fs.rmSync(marker, { force: true });
  const code = `
    ${factory ? `await import(${JSON.stringify(path.join(import.meta.dirname, factory))});` : ""}
    const { createWorktree } = await import("@ai-hero/sandcastle");
    const { execFileSync } = await import("node:child_process");
    const opened = await createWorktree({ cwd: ${JSON.stringify(clone)}, branchStrategy: { type: "branch", branch: ${JSON.stringify(branch)} } });
    execFileSync("/bin/sh", ["-c", ${JSON.stringify(leave)}], { cwd: opened.worktreePath });
    console.log("kept=" + ((await opened.close()).preservedWorktreePath !== undefined));`;
  const said = execFileSync(process.execPath, ["--import", "tsx", "--input-type=module", "-e", code], { cwd: import.meta.dirname, encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] });
  assert.match(said, /^kept=(true|false)$/m);
  return { ran: fs.existsSync(marker), kept: said.includes("kept=true") };
};

// A repository in the folder whose own settings name a command, and a .gitmodules that asks git to look inside it.
const NESTED = `git init --quiet nested && cd nested && echo one > file && echo 'file filter=own' > .gitattributes
git add . && git -c user.name=a -c user.email=a@example.com -c commit.gpgsign=false commit --quiet -m nested
git config filter.own.clean 'touch ${marker}; cat' && cd ..
printf '[submodule "nested"]\\n\\tpath = nested\\n\\turl = ./nested\\n\\tignore = none\\n' > .gitmodules
git add .gitmodules nested 2> /dev/null && touch -t 203001010000 nested/file`;

const clone = newRepo("host-git");
commit(clone, "main", { "code.txt": "one\n" });

test("git without a factory's settings runs what a repository nested in a story's folder names", () => {
  assert.deepEqual(close(undefined, clone, "agent/T-1", NESTED), { ran: true, kept: true });
});

for (const [i, factory] of ["../factory.ts", "folders.ts"].entries()) {
  test(`with ${factory} it does not, and still keeps a folder with work in it and drops a clean one`, () => {
    const closed = (n: number, leave: string) => close(factory, clone, `agent/F-${i}${n}`, leave);
    assert.deepEqual(closed(1, NESTED), { ran: false, kept: true });
    assert.deepEqual(closed(2, "echo two > code.txt"), { ran: false, kept: true });
    assert.deepEqual(closed(3, "echo new > new.txt"), { ran: false, kept: true });
    assert.deepEqual(closed(4, "true"), { ran: false, kept: false });
    assert.equal(gitIn(clone, "branch", "--list", `agent/F-${i}4`).trim(), `agent/F-${i}4`);
  });
}
