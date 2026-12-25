#!/usr/bin/env node
// Transcribes a speech clip with the transcription worker, provisioned as a sidecar provisions it, and fails unless the
// transcript holds the clip's key words (JF-1510). Contract and exit codes: bin/README.md.

import { spawn } from "node:child_process";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const REPO = resolve(dirname(fileURLToPath(import.meta.url)), "..");

/** The words bin/fixtures/speech-smoke.wav says that no transcription should miss or spell another way. */
export const KEY_WORDS = ["lighthouse", "keeper", "seven", "fishing", "boats", "sunrise"];

/** What LocalSidecarDaemon's speech sidecar runs for a transcription, from the checkout's sidecar/asr. */
export const DEFAULT_WORKER = ["uv", "run", "-q", "--script", "sidecar/asr/transcribe.py", "--worker"];

// A first run provisions the worker's environment before its ready line and downloads the model before its answer.
const READY_MS = 15 * 60_000;
const ANSWER_MS = 15 * 60_000;

const USAGE = "Usage: node bin/transcription-smoke.mjs <wav> [--model <size>] [--audio-as <path>] [-- <worker command...>]";

/** A transcript's words, lowercased, without punctuation. */
export function words(text) {
  return text.toLowerCase().match(/[a-z0-9']+/g) ?? [];
}

/** Null when {@code answer} carries every one of {@code keyWords}, else what is wrong with it. */
export function problem(answer, keyWords = KEY_WORDS) {
  if (answer.error) return `the worker answered an error: ${answer.error}`;
  const segments = answer.segments ?? [];
  if (segments.length === 0) return "the worker returned no segments";
  const text = segments.map((s) => s.text).join(" ").trim();
  const heard = new Set(words(text));
  const missing = keyWords.filter((w) => !heard.has(w));
  return missing.length > 0 ? `the transcript misses ${missing.join(", ")}: "${text}"` : null;
}

/**
 * Starts {@code worker}, waits for its {"ready": true} line, sends one transcription request and resolves with the
 * answer it prints. Rejects, naming the cause, when the worker does not start, exits early, prints anything else
 * first, or runs past a bound.
 */
export function transcribe({ worker, cwd, audio, model, readyMs = READY_MS, answerMs = ANSWER_MS }) {
  return new Promise((resolveAnswer, reject) => {
    const child = spawn(worker[0], worker.slice(1), { cwd, stdio: ["pipe", "pipe", "inherit"] });
    let buffer = "";
    let ready = false;
    let settled = false;
    let timer;
    const finish = (error, answer) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      child.stdin.end();
      child.kill();
      if (error) reject(error);
      else resolveAnswer(answer);
    };
    const bound = (ms, what) => {
      clearTimeout(timer);
      timer = setTimeout(() => finish(new Error(`the worker sent no ${what} within ${ms / 1000} s`)), ms);
    };
    bound(readyMs, "ready line");
    child.on("error", (e) => finish(new Error(`the worker did not start: ${e.message}`)));
    child.on("exit", (code) => finish(new Error(`the worker exited (${code}) before it ${ready ? "answered" : "was ready"}`)));
    child.stdin.on("error", () => {});
    child.stdout.setEncoding("utf8");
    child.stdout.on("data", (chunk) => {
      buffer += chunk;
      let end;
      while ((end = buffer.indexOf("\n")) >= 0) {
        const line = buffer.slice(0, end).trim();
        buffer = buffer.slice(end + 1);
        if (line === "") continue;
        let message;
        try {
          message = JSON.parse(line);
        } catch {
          finish(new Error(`the worker printed a line that is not JSON: ${line.slice(0, 200)}`));
          return;
        }
        if (ready) {
          finish(null, message);
          return;
        }
        if (message.ready !== true) {
          finish(new Error(`the worker's first line was not its ready line: ${line.slice(0, 200)}`));
          return;
        }
        ready = true;
        bound(answerMs, "answer");
        child.stdin.write(`${JSON.stringify({ audio, model, language: "en" })}\n`);
      }
    });
  });
}

/** Parses {@code argv}, runs the smoke and returns the exit code and the line to print. */
export async function run(argv, { cwd = REPO, readyMs, answerMs } = {}) {
  const split = argv.indexOf("--");
  const args = split >= 0 ? argv.slice(0, split) : argv;
  const worker = split >= 0 ? argv.slice(split + 1) : DEFAULT_WORKER;
  let model = "small";
  let audioAs = null;
  const positional = [];
  for (let i = 0; i < args.length; i++) {
    if (args[i] === "--model") model = args[++i];
    else if (args[i] === "--audio-as") audioAs = args[++i];
    else positional.push(args[i]);
  }
  if (positional.length !== 1 || !model || audioAs === undefined || worker.length === 0) return { code: 2, message: USAGE };
  try {
    const answer = await transcribe({ worker, cwd, audio: audioAs ?? resolve(positional[0]), model, readyMs, answerMs });
    const why = problem(answer);
    if (why) return { code: 1, message: `Transcription smoke failed (${model}): ${why}` };
    return { code: 0, message: `Transcription smoke passed (${model}): "${answer.segments.map((s) => s.text).join(" ").trim()}"` };
  } catch (e) {
    return { code: 1, message: `Transcription smoke failed (${model}): ${e.message}` };
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const { code, message } = await run(process.argv.slice(2));
  (code === 0 ? process.stdout : process.stderr).write(`${message}\n`);
  process.exit(code);
}
