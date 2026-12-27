#!/usr/bin/env node
// Compares Sonar's own Java rules that are off in JClaw's quality profile, and those Sonar has removed, with the list
// that answers for each (JF-1436). The profile is a copy with no parent, so a rule a Sonar upgrade brings stays off until
// someone decides, and one an upgrade removes leaves the profile without a word: 18 did on 2026-11-19.
// Contract and exit codes: bin/README.md.

import { readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const PROFILE = "JClaw Java";
const LIST = fileURLToPath(new URL("../.claude/audit/sonar-java-rules-off.txt", import.meta.url));
const TIMEOUT_MS = 30_000;
const PAGE = 500;

/** Sonar's address and token, from the env of the sonarqube MCP server Claude Code is configured with, or null. */
export function sonarFrom(claudeJson) {
  const env = claudeJson?.mcpServers?.sonarqube?.env;
  if (typeof env?.SONARQUBE_URL !== "string" || !/^https?:\/\//.test(env.SONARQUBE_URL)) return null;
  if (typeof env.SONARQUBE_TOKEN !== "string" || !env.SONARQUBE_TOKEN) return null;
  return { base: env.SONARQUBE_URL.replace(/\/+$/, ""), token: env.SONARQUBE_TOKEN };
}

/** Each rule key the list names, with its reason. Throws on a line without a reason, or a key named twice. */
export function listedRules(text) {
  const reasons = new Map();
  for (const line of text.split("\n")) {
    if (!line.trim() || line.startsWith("#")) continue;
    const [names, reason] = line.split(" | ");
    if (!reason?.trim()) throw new Error(`no reason on the line "${line}"`);
    for (const key of names.split(" ")) {
      if (reasons.has(key)) throw new Error(`${key} is listed twice`);
      reasons.set(key, reason.trim());
    }
  }
  return reasons;
}

async function run(configPath, listPath) {
  let sonar;
  let listed;
  try {
    listed = listedRules(readFileSync(listPath, "utf8"));
    sonar = sonarFrom(JSON.parse(readFileSync(configPath, "utf8")));
  } catch (error) {
    return { code: 2, lines: [`Could not read the list or Claude Code's config: ${error.message}`] };
  }
  if (!sonar) return { code: 2, lines: ["Claude Code's config names no sonarqube MCP server with an address and a token"] };
  const get = async (path, query) => {
    const response = await fetch(`${sonar.base}${path}?${new URLSearchParams(query)}`,
      { headers: { Authorization: `Bearer ${sonar.token}` }, signal: AbortSignal.timeout(TIMEOUT_MS) });
    if (!response.ok) throw new Error(`it answered ${response.status} to ${path}`);
    return response.json();
  };
  try {
    const { profiles } = await get("/api/qualityprofiles/search", { language: "java" });
    const profile = profiles.find((p) => p.name === PROFILE);
    if (!profile) return { code: 2, lines: [`Sonar has no Java profile named ${PROFILE}`] };
    const rules = async (which) => {
      const names = new Map();
      for (let page = 1, total = 1; (page - 1) * PAGE < total; page++) {
        const found = await get("/api/rules/search",
          { ...which, repositories: "java", is_template: "false", f: "name", ps: PAGE, p: page });
        total = found.total ?? found.paging.total;
        for (const rule of found.rules) names.set(rule.key.replace("java:", ""), rule.name);
      }
      return names;
    };
    const off = await rules({ qprofile: profile.key, activation: "false", statuses: "READY,BETA" });
    const removed = await rules({ statuses: "REMOVED" });
    const listedAsRemoved = (key) => listed.get(key)?.startsWith("removed") ?? false;
    const lines = [
      ...[...off].filter(([key]) => !listed.has(key) || listedAsRemoved(key)).map(([key, name]) => `undecided: ${key} ${name}`),
      ...[...removed].filter(([key]) => !listedAsRemoved(key)).map(([key, name]) => `removed by Sonar: ${key} ${name}`),
      ...[...listed.keys()].filter((key) => !off.has(key) && !removed.has(key)).map((key) => `listed, but on or gone: ${key}`),
    ];
    return lines.length ? { code: 1, lines }
      : { code: 0, lines: [`All ${off.size} Java rules that are off have a reason, and the ${removed.size} Sonar removed.`] };
  } catch (error) {
    return { code: 2, lines: [`Sonar could not be asked: ${error.message}`] };
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const { code, lines } = await run(process.env.JCLAW_CLAUDE_JSON ?? join(homedir(), ".claude.json"), process.argv[2] ?? LIST);
  (code === 2 ? process.stderr : process.stdout).write(`${lines.join("\n")}\n`);
  process.exit(code);
}
