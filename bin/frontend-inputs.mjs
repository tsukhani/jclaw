#!/usr/bin/env node
// The paths the frontend checks depend on, for the pre-push hook, `./jclaw.sh land` and the software factory, which each
// run those checks only when a change touches one. bin/README.md has the command's contract.
import { spawnSync } from "node:child_process";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";

// The SPA's own tree, the user guide (sections.ts imports each page raw, and guide.page.test.ts pins its anchors), the
// llms-full.txt builder llms-txt.test.ts imports, and the extension the chrome-extension tests load.
export const FRONTEND_INPUTS = ["frontend", "docs/user-guide", "bin/llms-full.mjs", "chrome-extension"];

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const base = process.argv[2];
  if (!base) {
    process.stderr.write("Usage: node bin/frontend-inputs.mjs <base> | --list\n");
    process.exit(2);
  }
  if (base === "--list") {
    process.stdout.write(`${FRONTEND_INPUTS.join(" ")}\n`);
    process.exit(0);
  }
  const { status } = spawnSync("git", ["diff", "--quiet", `${base}...HEAD`, "--", ...FRONTEND_INPUTS], { stdio: "inherit" });
  if (status !== 0 && status !== 1) process.exit(2);
  process.stdout.write(status === 1 ? "ALL\n" : "NONE\n");
}
