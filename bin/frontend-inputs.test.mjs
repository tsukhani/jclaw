import { test } from "node:test";
import { deepStrictEqual, strictEqual } from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, posix } from "node:path";
import { fileURLToPath } from "node:url";
import { FRONTEND_INPUTS } from "./frontend-inputs.mjs";

const SCRIPT = fileURLToPath(new URL("frontend-inputs.mjs", import.meta.url));

test("a change is one of the frontend's when it touches an input of its checks, whatever main has gained since", (t) => {
  const repo = mkdtempSync(join(tmpdir(), "frontend-inputs-"));
  t.after(() => rmSync(repo, { recursive: true, force: true }));
  const git = (...args) => execFileSync("git", ["-C", repo, "-c", "user.name=Check", "-c", "user.email=check@example.com", "-c", "commit.gpgsign=false", ...args], { encoding: "utf8" });
  const commit = (file) => {
    mkdirSync(dirname(join(repo, file)), { recursive: true });
    writeFileSync(join(repo, file), `${file}\n`);
    git("add", "--all");
    git("commit", "--quiet", "-m", file);
  };
  const said = (base) => {
    const { status, stdout } = spawnSync(process.execPath, [SCRIPT, ...base], { cwd: repo, encoding: "utf8" });
    return `${status} ${stdout.trim()}`;
  };
  git("init", "--quiet", "--initial-branch=main");
  commit("README.md");
  git("switch", "--quiet", "-c", "story");
  commit("app/A.java");
  strictEqual(said(["main"]), "0 NONE");
  git("switch", "--quiet", "main");
  commit("frontend/pages/chat.vue");
  git("switch", "--quiet", "story");
  strictEqual(said(["main"]), "0 NONE");
  commit("docs/user-guide/memory.md");
  strictEqual(said(["main"]), "0 ALL");
  strictEqual(said(["no-such-ref"]), "2 ");
  strictEqual(said([]), "2 ");
  strictEqual(said(["--list"]), `0 ${FRONTEND_INPUTS.join(" ")}`);
});

// tests/e2e is the Playwright suite, which none of those checks runs.
test("every file the web interface and its tests import from outside frontend/ is an input of its checks", () => {
  const root = fileURLToPath(new URL("..", import.meta.url));
  const sources = execFileSync("git", ["-C", root, "ls-files", "--", "frontend/*.ts", "frontend/*.mts", "frontend/*.vue", ":!frontend/tests/e2e"], { encoding: "utf8" }).split("\n").filter(Boolean);
  const outside = sources.flatMap((file) =>
    [...readFileSync(join(root, file), "utf8").matchAll(/['"`]((?:\.\.\/)+[^'"`\s?]+)/g)]
      .map((m) => posix.join(posix.dirname(file), m[1]))
      .filter((path) => path !== "frontend" && !path.startsWith("frontend/") && !path.startsWith("..")));
  strictEqual(outside.some((path) => path.startsWith("docs/user-guide/")), true);
  deepStrictEqual(outside.filter((path) => !FRONTEND_INPUTS.some((input) => path === input || path.startsWith(`${input}/`))), []);
});
