// node --test bin/transcription-smoke.test.mjs
// The worker is a stand-in: a Node script that plays transcribe.py --worker's side of the protocol, so no test runs uv,
// Python or a model.

import { deepStrictEqual, rejects, strictEqual } from "node:assert";
import { test } from "node:test";

import { KEY_WORDS, problem, run, transcribe, words } from "./transcription-smoke.mjs";

const SAID = "The lighthouse keeper counted seven fishing boats returning before sunrise.";

/** A stand-in worker: prints its ready line, then answers the first request with {@code answer} plus the request. */
function worker(answer) {
  const script = `
    process.stdout.write(JSON.stringify({ ready: true }) + "\\n");
    let buffer = "";
    process.stdin.on("data", (chunk) => {
      buffer += chunk;
      if (!buffer.includes("\\n")) return;
      const request = JSON.parse(buffer);
      process.stdout.write(JSON.stringify({ ...${JSON.stringify(answer)}, request }) + "\\n");
    });`;
  return [process.execPath, "-e", script];
}

/** A stand-in worker that runs {@code script} and nothing else. */
const only = (script) => [process.execPath, "-e", script];

test("words lowercases and drops punctuation", () => {
  deepStrictEqual(words("Seven fishing-boats, before sunrise."), ["seven", "fishing", "boats", "before", "sunrise"]);
});

test("a transcript with every key word has no problem", () => {
  strictEqual(problem({ segments: [{ text: "The lighthouse keeper counted seven" }, { text: "fishing boats before sunrise." }] }), null);
});

test("a transcript missing key words names them and quotes what was heard", () => {
  strictEqual(problem({ segments: [{ text: "The lighthouse keeper counted seven boats." }] }),
    'the transcript misses fishing, sunrise: "The lighthouse keeper counted seven boats."');
});

test("an error answer is the problem, word for word", () => {
  strictEqual(problem({ error: "open() got an unexpected keyword argument 'metadata_errors'" }),
    "the worker answered an error: open() got an unexpected keyword argument 'metadata_errors'");
});

test("an answer with no segments is a problem", () => {
  strictEqual(problem({ segments: [] }), "the worker returned no segments");
  strictEqual(problem({}), "the worker returned no segments");
});

test("the key words are the clip's distinctive ones", () => {
  deepStrictEqual(KEY_WORDS, ["lighthouse", "keeper", "seven", "fishing", "boats", "sunrise"]);
});

test("transcribe sends one request after the ready line and resolves with the answer", async () => {
  const answer = await transcribe({ worker: worker({ segments: [{ text: SAID }] }), cwd: process.cwd(), audio: "/clip.wav", model: "small" });
  deepStrictEqual(answer, { segments: [{ text: SAID }], request: { audio: "/clip.wav", model: "small", language: "en" } });
});

test("a worker that exits before its ready line is reported with its exit code", async () => {
  await rejects(transcribe({ worker: only("process.exit(3)"), cwd: process.cwd(), audio: "/clip.wav", model: "small" }),
    { message: "the worker exited (3) before it was ready" });
});

test("a worker whose first line is not its ready line is reported", async () => {
  await rejects(transcribe({ worker: only('console.log(JSON.stringify({ hello: 1 })); setInterval(() => {}, 1000)'), cwd: process.cwd(), audio: "/clip.wav", model: "small" }),
    { message: 'the worker\'s first line was not its ready line: {"hello":1}' });
});

test("a worker that prints something other than JSON is reported", async () => {
  await rejects(transcribe({ worker: only('console.log("Traceback (most recent call last):"); setInterval(() => {}, 1000)'), cwd: process.cwd(), audio: "/clip.wav", model: "small" }),
    { message: "the worker printed a line that is not JSON: Traceback (most recent call last):" });
});

test("a worker that never answers runs out its bound", async () => {
  await rejects(transcribe({ worker: only('console.log(JSON.stringify({ ready: true })); setInterval(() => {}, 1000)'), cwd: process.cwd(), audio: "/clip.wav", model: "small", answerMs: 200 }),
    { message: "the worker sent no answer within 0.2 s" });
});

test("a worker that cannot be started is reported", async () => {
  await rejects(transcribe({ worker: ["/nonexistent/jf1510-worker"], cwd: process.cwd(), audio: "/clip.wav", model: "small" }),
    { message: "the worker did not start: spawn /nonexistent/jf1510-worker ENOENT" });
});

test("run passes, quoting the transcript, when every key word is heard", async () => {
  deepStrictEqual(await run(["bin/fixtures/speech-smoke.wav", "--", ...worker({ segments: [{ text: SAID }] })]),
    { code: 0, message: `Transcription smoke passed (small): "${SAID}"` });
});

test("run fails, naming what is missing, when a key word is not heard", async () => {
  deepStrictEqual(await run(["clip.wav", "--model", "large-turbo", "--", ...worker({ segments: [{ text: "Seven boats before sunrise." }] })]),
    { code: 1, message: 'Transcription smoke failed (large-turbo): the transcript misses lighthouse, keeper, fishing: "Seven boats before sunrise."' });
});

test("run sends the path the worker sees when told one", async () => {
  // The stand-in echoes the request as its transcript, so the path it was sent is what run quotes.
  const echo = only(`
    console.log(JSON.stringify({ ready: true }));
    process.stdin.once("data", (d) => console.log(JSON.stringify({ segments: [{ text: JSON.parse(d).audio + " ${SAID}" }] })));`);
  deepStrictEqual(await run(["clip.wav", "--audio-as", "/tmp/clip.wav", "--", ...echo]),
    { code: 0, message: `Transcription smoke passed (small): "/tmp/clip.wav ${SAID}"` });
});

test("run with no clip prints its usage and exits 2", async () => {
  deepStrictEqual(await run([]), {
    code: 2,
    message: "Usage: node bin/transcription-smoke.mjs <wav> [--model <size>] [--audio-as <path>] [-- <worker command...>]",
  });
});
