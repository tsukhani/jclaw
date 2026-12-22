// node --test bin/session-tokens.test.mjs
import { deepStrictEqual, strictEqual } from "node:assert";
import { spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { format, projectDir, summarize } from "./session-tokens.mjs";

const SCRIPT = join(resolve(dirname(fileURLToPath(import.meta.url))), "session-tokens.mjs");
const PRIVATE = "TRANSCRIPT-TEXT-THAT-MUST-NOT-BE-PRINTED";
const GRAPHIFY = "MANDATORY: graphify-out/graph.json exists. Run graphify query first.";

const assistant = (id, blocks, usage) => ({ type: "assistant", message: { id, content: blocks, usage } });
const toolUse = (id, name, input) => ({ type: "tool_use", id, name, input });
const result = (id, content) => ({ type: "user", message: { content: [{ type: "tool_result", tool_use_id: id, content }] } });
const attachment = (a) => ({ type: "attachment", attachment: a });

const TRANSCRIPT = [
  assistant("m1", [toolUse("t1", "Read", { file_path: "/repo/app/A.java" })],
    { cache_read_input_tokens: 1000, cache_creation_input_tokens: 100, input_tokens: 1, output_tokens: 50 }),
  // A streamed reply's second block repeats its message's usage, which must count once.
  assistant("m1", [{ type: "text", text: PRIVATE }],
    { cache_read_input_tokens: 1000, cache_creation_input_tokens: 100, input_tokens: 1, output_tokens: 50 }),
  result("t1", PRIVATE.padEnd(400, "x")),
  assistant("m2", [toolUse("t2", "Read", { file_path: "/repo/app/A.java" })],
    { cache_read_input_tokens: 2000, cache_creation_input_tokens: 0, input_tokens: 0, output_tokens: 20 }),
  result("t2", [{ type: "text", text: "y".repeat(80) }, { type: "image", source: { data: "z".repeat(9000) } }]),
  attachment({ type: "nested_memory", path: "/repo/.claude/worktrees/story/JF-1/AGENTS.md", content: "a".repeat(4000) }),
  attachment({ type: "hook_additional_context", hookName: "PreToolUse:Bash", content: GRAPHIFY }),
  attachment({ type: "skill_listing", content: "b".repeat(800) }),
  attachment({ type: "deferred_tools_record", entries: ["c".repeat(398)] }),
].map((r) => JSON.stringify(r)).concat(["not json"]);

test("a transcript's calls, cached context and the records that grew it are counted once each", () => {
  deepStrictEqual(summarize(TRANSCRIPT), {
    calls: 2, cacheRead: 3000, cacheWrite: 100, input: 1, output: 70, contextPerCall: 1551,
    memory: [{ name: "AGENTS.md", count: 1, tokens: 1000 }],
    hooks: [{ name: "PreToolUse:Bash (graphify)", count: 1, tokens: Math.round(GRAPHIFY.length / 4) }],
    listings: [{ name: "skill listing", count: 1, tokens: 200 }, { name: "deferred-tool record (bookkeeping)", count: 1, tokens: 101 }],
    toolResults: [{ name: "Read", count: 2, tokens: 120 }],
    images: 1,
    repeatedReads: { extra: 1, files: 1 },
  });
});

test("an empty transcript reports no calls and no context, not a division by zero", () => {
  strictEqual(summarize([]).contextPerCall, 0);
  strictEqual(summarize([]).calls, 0);
});

test("the report prints counts and sizes, never a transcript's text or a file it read", () => {
  const report = format("abcd1234", summarize(TRANSCRIPT)).join("\n");
  strictEqual(report.includes(PRIVATE), false);
  strictEqual(report.includes("/repo/app/A.java"), false);
  strictEqual(report.includes("graphify-out"), false);
  strictEqual(report.split("\n")[0], "abcd1234  calls=2  context re-read per call ≈2K");
});

test("a project's transcripts are found in the folder Claude Code names after its path", () => {
  strictEqual(projectDir("/Users/op/Programming/jclaw", "/h"), "/h/.claude/projects/-Users-op-Programming-jclaw");
  strictEqual(projectDir("/srv/my_repo.v2", "/h"), "/h/.claude/projects/-srv-my-repo-v2");
});

test("the command reports a named transcript, and refuses an option it does not know", () => {
  const dir = mkdtempSync(join(tmpdir(), "session-tokens-"));
  try {
    const file = join(dir, "0123456789abcdef.jsonl");
    writeFileSync(file, `${TRANSCRIPT.join("\n")}\n`);
    const ok = spawnSync("node", [SCRIPT, file], { encoding: "utf8" });
    strictEqual(ok.status, 0);
    strictEqual(ok.stdout.split("\n")[0], "01234567  calls=2  context re-read per call ≈2K");
    const refused = spawnSync("node", [SCRIPT, "--bogus"], { encoding: "utf8" });
    strictEqual(refused.status, 2);
    strictEqual(refused.stderr.trim(), "Usage: node bin/session-tokens.mjs [--last <n>] [<transcript.jsonl> ...]");
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
