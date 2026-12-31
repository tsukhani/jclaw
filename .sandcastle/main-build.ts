// Jenkins tests main, Sonar included, after the factory merges a story, as `./jclaw.sh land` has it do after a landing.
import * as fs from "node:fs";
import * as path from "node:path";
import { execFile } from "node:child_process";

// The exit code of `bin/main-build.mjs landed` (bin/README.md) and what it printed.
export type Asked = { code: number; said: string };
const CREDENTIAL = 1;

// The script pushes main's commit to a branch Jenkins builds, and that push must pass the checkout's hooks, which
// factory.ts turns off for the git it runs on the clone. `command` runs in its place for another repository (multi/).
export const askForBuild = (checkout: string, command?: string) =>
  new Promise<Asked>((resolve) => {
    const [file, args] = command === undefined ? [process.execPath, [path.join(checkout, "bin/main-build.mjs"), "landed"]] : ["/bin/sh", ["-c", command]];
    const env = Object.fromEntries(Object.entries(process.env).filter(([k]) => !k.startsWith("GIT_CONFIG_")));
    execFile(file, args, { cwd: checkout, env, timeout: 600_000 }, (error, stdout, stderr) =>
      resolve({ code: error ? (typeof error.code === "number" ? error.code : 2) : 0, said: `${stdout}${stderr}`.trim() }));
  });

// Jenkins runs one build of main at a time and is asked for none while one runs, so a merge stays due until a build of
// it, or of a later main, has started: merges close together share that build. `file` holds the last merge not yet in
// one, and outlives a restart.
export class MainBuild {
  private asking = false;
  constructor(private readonly file: string, private readonly ask: () => Promise<Asked>) {}

  merged(sha: string) {
    fs.writeFileSync(this.file, sha);
  }

  // What Jenkins was asked said; undefined when nothing is due or the last ask has not answered.
  async poll(): Promise<string | undefined> {
    const due = this.due();
    if (this.asking || due === undefined) return undefined;
    this.asking = true;
    try {
      const { code, said } = await this.ask();
      // A merge made during the ask may have missed the build it started, so it stays due.
      if ((code === 0 || code === CREDENTIAL) && this.due() === due) fs.rmSync(this.file, { force: true });
      return said;
    } finally {
      this.asking = false;
    }
  }

  private due(): string | undefined {
    return fs.existsSync(this.file) ? fs.readFileSync(this.file, "utf8") : undefined;
  }
}
