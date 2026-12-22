#!/usr/bin/env node
// Reports where a Claude Code session's tokens went, read from its transcript: the context every API call re-reads,
// and the records that put avoidable text there (JF-1372). It prints counts and sizes, never a transcript's text.
// Contract: bin/README.md.

import { execFileSync } from "node:child_process";
import { existsSync, readFileSync, readdirSync, statSync } from "node:fs";
import { homedir } from "node:os";
import { basename, dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const USAGE = "Usage: node bin/session-tokens.mjs [--last <n>] [<transcript.jsonl> ...]";
// What an injected record or a tool result adds to the context, in tokens, is estimated at 4 characters a token.
const CHARS_PER_TOKEN = 4;

const tokens = (chars) => Math.round(chars / CHARS_PER_TOKEN);
const textLength = (value) => (typeof value === "string" ? value.length : JSON.stringify(value ?? "").length);

/** Claude Code keeps a project's transcripts in a folder named for the project's path, each non-alphanumeric a dash. */
export function projectDir(projectRoot, home = homedir()) {
  return join(home, ".claude", "projects", projectRoot.replace(/[^A-Za-z0-9]/g, "-"));
}

function bump(map, key, chars = 0) {
  const entry = map.get(key) ?? { count: 0, chars: 0 };
  entry.count += 1;
  entry.chars += chars;
  map.set(key, entry);
}

function resultSize(content) {
  if (!Array.isArray(content)) return { chars: textLength(content), images: 0 };
  let chars = 0;
  let images = 0;
  for (const block of content) {
    if (block?.type === "image") images += 1;
    else chars += textLength(block?.text ?? block);
  }
  return { chars, images };
}

/** The token report for one transcript, given its lines. */
export function summarize(lines) {
  const usage = new Map();
  const toolNames = new Map();
  const toolResults = new Map();
  const reads = new Map();
  const hooks = new Map();
  const memory = new Map();
  const listings = new Map();
  let images = 0;
  for (const line of lines) {
    let record;
    try {
      record = JSON.parse(line);
    } catch {
      continue;
    }
    const message = record.message && typeof record.message === "object" ? record.message : {};
    const blocks = Array.isArray(message.content) ? message.content : [];
    if (record.type === "assistant") {
      // A streamed reply is written as one record per content block, each carrying the same message's usage.
      if (message.usage) usage.set(message.id ?? record.uuid, message.usage);
      for (const block of blocks) {
        if (block?.type !== "tool_use") continue;
        toolNames.set(block.id, block.name);
        const input = block.input ?? {};
        if (block.name === "Read" && input.file_path) {
          const key = `${input.file_path}|${input.offset ?? ""}|${input.limit ?? ""}`;
          reads.set(key, (reads.get(key) ?? 0) + 1);
        }
      }
    } else if (record.type === "user") {
      for (const block of blocks) {
        if (block?.type !== "tool_result") continue;
        const size = resultSize(block.content);
        images += size.images;
        bump(toolResults, toolNames.get(block.tool_use_id) ?? "(unknown)", size.chars);
      }
    } else if (record.type === "attachment") {
      const a = record.attachment ?? {};
      if (a.type === "nested_memory") bump(memory, basename(String(a.path ?? "?")), textLength(a.content));
      else if (a.type === "hook_additional_context") {
        const text = typeof a.content === "string" ? a.content : JSON.stringify(a.content ?? "");
        bump(hooks, `${a.hookName ?? "?"}${/graphify/i.test(text) ? " (graphify)" : ""}`, text.length);
      } else if (a.type === "skill_listing") bump(listings, "skill listing", textLength(a.content));
      else if (a.type === "deferred_tools_record") bump(listings, "deferred-tool record (bookkeeping)", textLength(a.entries));
    }
  }
  const totals = { calls: usage.size, cacheRead: 0, cacheWrite: 0, input: 0, output: 0 };
  for (const u of usage.values()) {
    totals.cacheRead += u.cache_read_input_tokens ?? 0;
    totals.cacheWrite += u.cache_creation_input_tokens ?? 0;
    totals.input += u.input_tokens ?? 0;
    totals.output += u.output_tokens ?? 0;
  }
  const asTokens = (map) => [...map].map(([name, e]) => ({ name, count: e.count, tokens: tokens(e.chars) }))
    .sort((x, y) => y.tokens - x.tokens);
  const repeated = [...reads.values()].filter((n) => n > 1);
  return {
    ...totals,
    contextPerCall: totals.calls ? Math.round((totals.cacheRead + totals.cacheWrite + totals.input) / totals.calls) : 0,
    memory: asTokens(memory),
    hooks: asTokens(hooks),
    listings: asTokens(listings),
    toolResults: asTokens(toolResults),
    images,
    repeatedReads: { extra: repeated.reduce((sum, n) => sum + n - 1, 0), files: repeated.length },
  };
}

const human = (n) => (n >= 1e6 ? `${(n / 1e6).toFixed(2)}M` : n >= 1e3 ? `${Math.round(n / 1e3)}K` : String(n));
const rows = (entries) => entries.map((e) => `${e.name} ${e.count} ≈${human(e.tokens)}`).join("; ") || "none";

/** The report's lines for one session: counts and sizes only. */
export function format(name, s) {
  return [
    `${name}  calls=${s.calls}  context re-read per call ≈${human(s.contextPerCall)}`,
    `  tokens: cache read ${human(s.cacheRead)}, cache write ${human(s.cacheWrite)}, input ${human(s.input)},`
      + ` output ${human(s.output)}`,
    `  instruction files loaded on entering a folder: ${rows(s.memory)}`,
    `  hook text: ${rows(s.hooks)}`,
    `  listings: ${rows(s.listings)}`,
    `  tool results (top 8): ${rows(s.toolResults.slice(0, 8))}`,
    `  images in tool results: ${s.images}`,
    `  Read of a file and range already read: ${s.repeatedReads.extra} extra over ${s.repeatedReads.files} files`,
  ];
}

function mainCheckout() {
  try {
    const common = execFileSync("git", ["rev-parse", "--path-format=absolute", "--git-common-dir"],
      { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] }).trim();
    return dirname(common);
  } catch {
    return process.cwd();
  }
}

function run(args) {
  let last = 3;
  const files = [];
  for (let i = 0; i < args.length; i++) {
    if (args[i] === "--last" && /^[1-9]\d*$/.test(args[i + 1] ?? "")) last = Number(args[++i]);
    else if (args[i].startsWith("-")) return { code: 2, lines: [USAGE] };
    else files.push(args[i]);
  }
  if (files.length === 0) {
    const dir = projectDir(mainCheckout());
    if (!existsSync(dir)) return { code: 1, lines: [`No transcripts at ${dir}. ${USAGE}`] };
    files.push(...readdirSync(dir).filter((f) => f.endsWith(".jsonl")).map((f) => join(dir, f))
      .sort((a, b) => statSync(b).mtimeMs - statSync(a).mtimeMs).slice(0, last));
  }
  const lines = files.flatMap((file) => format(basename(file, ".jsonl").slice(0, 8),
    summarize(readFileSync(file, "utf8").split("\n"))));
  return { code: 0, lines };
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  const { code, lines } = run(process.argv.slice(2));
  (code === 0 ? process.stdout : process.stderr).write(`${lines.join("\n")}\n`);
  process.exitCode = code;
}
