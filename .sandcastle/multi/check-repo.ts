// A throwaway git repository for the checks: each call commits `files` on `branch`, which it creates when it is new.
import * as fs from "node:fs";
import * as path from "node:path";
import { execFileSync } from "node:child_process";
import { HOME } from "./check-home.ts";

export const gitIn = (repo: string, ...args: string[]) =>
  execFileSync("/usr/bin/git", ["-C", repo, "-c", "user.name=Check", "-c", "user.email=check@example.com", "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null", ...args], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] });

export const newRepo = (name: string): string => {
  const repo = path.join(HOME, "checkouts", name);
  fs.mkdirSync(repo, { recursive: true });
  gitIn(repo, "init", "--quiet", "--initial-branch=main");
  gitIn(repo, "commit", "--quiet", "--allow-empty", "-m", "start");
  return repo;
};

export const commit = (repo: string, branch: string, files: Record<string, string>) => {
  if (!gitIn(repo, "branch", "--list", branch).trim()) gitIn(repo, "branch", branch);
  gitIn(repo, "switch", "--quiet", "--discard-changes", branch);
  for (const [file, text] of Object.entries(files)) {
    fs.mkdirSync(path.dirname(path.join(repo, file)), { recursive: true });
    fs.writeFileSync(path.join(repo, file), text);
  }
  gitIn(repo, "add", "--all");
  gitIn(repo, "commit", "--quiet", "-m", `change ${Object.keys(files).join(", ")}`);
};
