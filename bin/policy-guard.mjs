#!/usr/bin/env node
// Enforces AGENTS.md's Policy block: Claude Code's PreToolUse hook hands it a tool call, and .githooks/pre-push the
// refs a push carries. Contract and exit codes: bin/README.md.

import { execFileSync } from "node:child_process";
import { existsSync, readFileSync, realpathSync } from "node:fs";
import { constants, homedir } from "node:os";
import { basename, dirname, isAbsolute, join, relative, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";

const USAGE = `Usage: node bin/policy-guard.mjs hook        (a PreToolUse event on stdin; prints a deny decision or nothing)
       node bin/policy-guard.mjs pre-push REMOTE (git's pre-push ref lines on stdin; exit 1 refuses the push)`;

const REMOTES = new Set(["origin", "github"]);
const RELEASE = /^Release v\d+\.\d+\.\d+$/;
const VERSION_TAG = /^refs\/tags\/v\d+\.\d+\.\d+$/;
const NAMED_COMMIT = /^([0-9a-f]{40}):refs\/heads\/main$/;
// /release-check names a candidate branch for the version its release commit carries and the attempt (JF-441, JF-448,
// JF-471). Branches named for their commit, as before JF-471, may still be deleted.
const CANDIDATE_PUSH = /^([0-9a-f]{40}):refs\/heads\/candidate\/v(\d+\.\d+\.\d+)-rc\.[1-9]\d*$/;
const CANDIDATE_NAME = String.raw`candidate\/(?:v\d+\.\d+\.\d+-rc\.[1-9]\d*|[0-9a-f]{7,40})`;
const CANDIDATE_BRANCH = new RegExp(String.raw`^(?:refs\/heads\/)?${CANDIDATE_NAME}$`);
const CANDIDATE_DELETE_REF = new RegExp(String.raw`^refs\/heads\/${CANDIDATE_NAME}$`);
const CANDIDATE_REF = /^refs\/heads\/candidate\/v(\d+\.\d+\.\d+)-rc\.[1-9]\d*$/;
const STOPS = new Set(["restart", "stop", "restore", "repair", "compact", "reset", "upgrade", "uninstall"]);
const APPROVAL = "JCLAW_OPERATOR_APPROVED";
const SHELLS = new Set(["bash", "sh", "zsh", "dash", "ksh"]);
const GRADLE = /^gradlew?(?:\.bat)?$/;
// The class every Gradle daemon runs, by which the live context finds the daemons' command lines.
const GRADLE_DAEMON_CLASS = "org.gradle.launcher.daemon.bootstrap.GradleDaemon";
// Anywhere on a line that runs Gradle: a variable, a substitution or an xargs input can carry it to the program.
const MENTIONS_STOP = /(?<![\w-])--stop\b/;
const RESERVED = new Set(["if", "then", "else", "elif", "fi", "do", "done", "while", "until", "for", "case", "esac",
  "function", "select", "{", "}", "!", "time", "coproc"]);
// What a crash still refuses: a parser bug must not open the push path, nor block every other command. The `jclaw`
// shim counts only before a stopping subcommand in the same command, since paths such as ~/.jclaw/jclaw appear in
// ordinary ones. The hook reads JSON, so a newline or tab may arrive as a \n or \t escape, a quote as \", and a bare "
// ends the command string.
const SPACE = String.raw`(?:[ \t]|\\t)+`;
const WORD = String.raw`(?:[^\s|;&\\"]|\\[^nt])+`;
const TRIGGER = new RegExp(String.raw`push|no-v|stash|\badd\b|\bcommit\b|play1|hookspath|JCLAW_SKIP_TESTS|jclaw\.sh|jclaw\.cmd|kill|--stop|jira_transition_issue`
  + String.raw`|\b(?:merge|rebase|cherry-pick)\b(?!-)|(?:(?<![\w.-])|(?<=\\[nt]))jclaw(?:\\?["'])?(?:${SPACE}${WORD})*?${SPACE}(?:\\?["'])?`
  + `(?:${[...STOPS].join("|")})\\b`, "i");

export const REASONS = {
  push: "Pushing is /deploy's job (AGENTS.md Policy): stop at the local commit and report its hash. The guard passes only "
    + "a \"Release vX.Y.Z\" commit on main pushed to origin or github as HEAD or by its full sha, its vX.Y.Z tag pushed "
    + "alone, /release-check's candidate/v<version>-rc.<N> branch on origin for a release commit over main that carries "
    + "that version, and the deletion of "
    + "renovate/* and candidate/* branches.",
  noVerify: "Skipping git hooks is refused (AGENTS.md Policy): fix what the hook reports, then commit again.",
  hooksPath: "Changing core.hooksPath skips the repository's hooks (AGENTS.md Policy): leave it at .githooks.",
  skipTests: "JCLAW_SKIP_TESTS is a human's bypass, never an agent's (AGENTS.md Policy): let the pre-push tests run.",
  stash: "git stash with untracked files round-trips other sessions' work through the stash (AGENTS.md Policy): verify "
    + "in a detached worktree holding HEAD plus your diff instead.",
  fork: "A JClaw session does no work in the play1 fork (AGENTS.md Policy): its code, commits and releases belong to a "
    + "fork session, and a change there reaches the jars every running instance loads. Reading it is fine: the Read and "
    + "Grep tools; in the shell cat, head, tail, grep, rg, ls, wc, diff, stat, find without -exec or -delete, unzip -l "
    + "or -p, jar tf and javap; and git log, show, diff, status, rev-parse, ls-files, for-each-ref (refs/tags for its "
    + "tags), log -g refs/stash and status --ignored. Any other shell command that names a path in the fork, runs "
    + "there or writes into it is refused, a mention in its text included, except in a git message: edit a JClaw "
    + "file that names the fork with the Edit tool. File a PF ticket for the defect and hand it to a fork session, or "
    + "tell the operator it is ready.",
  stageAll: "Other sessions share the main checkout, so an add or a commit of the whole tree takes in their uncommitted "
    + "work and the commit ships it (AGENTS.md Policy): stage the files you changed by name. In a worktree of your own, "
    + "the whole tree is yours.",
  landing: "A ticket's branch lands only through bin/land.mjs (AGENTS.md Policy), which reruns its tests on the commit that "
    + "lands: node bin/land.mjs land <branch> [--tests <class or file>,...], run from the main checkout. For a ticket no recorded review covers, add "
    + "--unreviewed \"<why>\". Rebase, reset, cherry-pick and pull are no way around it. Given anything else here, each "
    + "names its commit itself, not through a shell variable or xargs; a path to reset goes after --.",
  approve: "Only the operator approves a loosening of the rules agents work under, or overrules the reviewer of a change to "
    + "them (AGENTS.md Policy), in a terminal of their own. Ask them to run the approve command the refusal printed, or fix "
    + "what the reviewer refused and land again; if you think it is wrong, show them what it said.",
  enforcing: "This file enforces the rules agents work under, and every session runs this checkout's copy at once "
    + "(AGENTS.md Policy): change it on a ticket's branch in that ticket's worktree. land.mjs has it reviewed before it lands.",
  stop: "This stops the JClaw instance, which may be serving live work (AGENTS.md Policy): ask the operator in chat, and "
    + `once they approve, rerun the same command prefixed with ${APPROVAL}=1.`,
  gradleStop: "gradle --stop, or a kill that reaches a Gradle daemon, is not scoped to this checkout: the daemons serve "
    + "every checkout on the host, and --stop stops all of them, a live restart's precompile and other sessions' builds "
    + "and test runs among them (AGENTS.md Policy, JF-1534). Nothing a session does needs it: removing a worktree does "
    + "not, and an idle daemon exits by itself. A one-off build that must leave no daemon behind runs with --no-daemon. "
    + "A line that runs Gradle and holds --stop anywhere is refused: if --stop is only text there, split the line. A "
    + "pkill or killall of java reaches the daemons too: stop JClaw with ./jclaw.sh or its pid. If the operator wants "
    + "the daemons stopped, they run it in their own terminal.",
  stopMatch: "This pkill -f also reaches the live JClaw server through its command line, which lists every library it "
    + "loads, so it would stop JClaw along with whatever it targets (AGENTS.md Policy). To clean up other processes, "
    + "list them with pgrep -fl and kill those by pid or with a narrower pattern. Only to stop JClaw itself, ask the "
    + `operator in chat, and once they approve, rerun the same command prefixed with ${APPROVAL}=1.`,
  done: "A JF ticket reaches Done only through bin/jira-release.mjs (AGENTS.md Policy): /deploy's done moves each "
    + "ticket a release ships. For one no commit names, node bin/jira-release.mjs close <key> \"<reason>\" closes work "
    + "done without a commit, such as a spike or a verification task, and drop <key> \"<reason>\" closes one that "
    + "delivered nothing, such as a duplicate or a won't-do, and takes it out of its sprint's count. Through this tool "
    + "a JF ticket moves only to To Do, In Progress or Review.",
};

const deny = (rule, reason = REASONS[rule]) => ({ rule, reason });

/** A ticket's branch as AGENTS.md's Policy names it, its key captured; the factory's agent/<KEY> has a merge of its own. */
export const TICKET_BRANCH = /^(?:epic\/[A-Z]+-\d+\/)?(?!agent\/|epic\/)[a-z-]+\/([A-Z]+-\d+)$/;

// JF's workflow ids for To Do, In Progress and Review. Done, and any id this does not know, is refused, so a renumbered
// workflow fails closed.
const JF_MOVES = new Set(["11", "21", "41"]);
const JIRA_TRANSITION = /jira_transition_issue$/;

function transitionVerdict(input) {
  if (!/^JF-\d+$/i.test(String(input.issue_key ?? "").trim())) return null;
  return JF_MOVES.has(String(input.transition_id ?? "").trim()) ? null : deny("done");
}

// ─── Shell parsing ───

/** Index of the `)` closing the `(` at `open`, skipping quotes; the end of `src` when unbalanced. */
function closeParen(src, open) {
  let depth = 0;
  for (let i = open; i < src.length; i++) {
    const c = src[i];
    if (c === "\\") i++;
    else if (c === "'") i = src.indexOf("'", i + 1) < 0 ? src.length : src.indexOf("'", i + 1);
    else if (c === '"') {
      for (i++; i < src.length && src[i] !== '"'; i++) if (src[i] === "\\") i++;
    } else if (c === "(") depth++;
    else if (c === ")" && --depth === 0) return i;
  }
  return src.length;
}

function closeBacktick(src, open) {
  for (let i = open + 1; i < src.length; i++) {
    if (src[i] === "\\") i++;
    else if (src[i] === "`") return i;
  }
  return src.length;
}

/**
 * Words and control operators of one command line. Quotes are removed from a word's value; command substitutions,
 * backticks and process substitutions are returned as nested command lines. Redirection targets and heredoc bodies
 * never count as a command's arguments: an output redirect's target comes back as a `write` token, and a heredoc's or
 * here-string's text as an `input` token, whose body fills in once the lines after the command are read.
 */
function lex(src) {
  const tokens = [];
  const nested = [];
  const heredocs = [];
  let word = null;
  let raw = "";
  let target = null;
  let doc = null;
  let i = 0;
  const start = () => { if (word === null) { word = ""; raw = ""; } };
  const end = () => {
    if (word === null) return;
    if (target === "drop") target = null;
    else if (target === "write") { tokens.push({ write: word }); target = null; }
    else if (target === "herestring") { tokens.push({ input: { body: word } }); target = null; }
    else if (target) { doc.delim = word; heredocs.push(doc); target = null; }
    else tokens.push({ v: word, raw });
    word = null;
  };
  const substitute = (from, to, body) => {
    start();
    nested.push(body);
    word += "\u0000";
    raw += src.slice(from, to + 1);
    i = to + 1;
  };
  const skipHeredocs = () => {
    for (const h of heredocs.splice(0)) {
      while (i < src.length) {
        const nl = src.indexOf("\n", i);
        let line = src.slice(i, nl < 0 ? src.length : nl);
        i = nl < 0 ? src.length : nl + 1;
        if (h.strip) line = line.replace(/^\t+/, "");
        if (line === h.delim) break;
        h.body += `${line}\n`;
      }
    }
  };
  while (i < src.length) {
    const c = src[i];
    const n = src[i + 1];
    if (c === "\n") { end(); tokens.push({ op: "\n" }); i++; skipHeredocs(); continue; }
    if (c === " " || c === "\t" || c === "\r") { end(); i++; continue; }
    if (c === "#" && word === null) { while (i < src.length && src[i] !== "\n") i++; continue; }
    if (c === "\\") {
      if (n !== "\n") { start(); word += n ?? ""; raw += src.slice(i, i + 2); }
      i += 2;
      continue;
    }
    if (c === "'") {
      start();
      const j = src.indexOf("'", i + 1) < 0 ? src.length : src.indexOf("'", i + 1);
      word += src.slice(i + 1, j);
      raw += src.slice(i, j + 1);
      i = j + 1;
      continue;
    }
    if (c === "$" && n === "'") {
      start();
      let j = i + 2;
      for (; j < src.length && src[j] !== "'"; j++) word += src[j] === "\\" ? src[++j] ?? "" : src[j];
      raw += src.slice(i, j + 1);
      i = j + 1;
      continue;
    }
    if (c === '"') {
      start();
      raw += c;
      for (i++; i < src.length && src[i] !== '"';) {
        if (src[i] === "\\" && '"\\$`\n'.includes(src[i + 1])) { word += src[i + 1]; raw += src.slice(i, i + 2); i += 2; }
        else if (src[i] === "$" && src[i + 1] === "(") { const j = closeParen(src, i + 1); nested.push(src.slice(i + 2, j)); word += "\u0000"; raw += src.slice(i, j + 1); i = j + 1; }
        else if (src[i] === "`") { const j = closeBacktick(src, i); nested.push(src.slice(i + 1, j)); word += "\u0000"; raw += src.slice(i, j + 1); i = j + 1; }
        else { word += src[i]; raw += src[i]; i++; }
      }
      raw += '"';
      i++;
      continue;
    }
    if (c === "$" && n === "(") {
      if (src[i + 2] === "(") { start(); const j = closeParen(src, i + 1); word += "\u0000"; raw += src.slice(i, j + 1); i = j + 1; continue; }
      const j = closeParen(src, i + 1);
      substitute(i, j, src.slice(i + 2, j));
      continue;
    }
    if (c === "$" && n === "{") {
      start();
      const j = src.indexOf("}", i) < 0 ? src.length : src.indexOf("}", i);
      word += src.slice(i, j + 1);
      raw += src.slice(i, j + 1);
      i = j + 1;
      continue;
    }
    if (c === "`") { const j = closeBacktick(src, i); substitute(i, j, src.slice(i + 1, j)); continue; }
    if ((c === "<" || c === ">") && n === "(") { const j = closeParen(src, i + 1); substitute(i, j, src.slice(i + 2, j)); continue; }
    if (c === "<" || c === ">" || (c === "&" && n === ">")) {
      if (word !== null && /^\d+$/.test(word)) word = null;
      else end();
      if (src.startsWith("<<<", i)) { i += 3; target = "herestring"; continue; }
      const strip = src.startsWith("<<-", i);
      if (src.startsWith("<<", i)) {
        i += strip ? 3 : 2;
        doc = { delim: "", strip, body: "" };
        tokens.push({ input: doc });
        target = "heredoc";
        continue;
      }
      // > >> >| &> &>> >& and <> open their target for writing; a lone < only reads it.
      const writes = c !== "<" || n === ">";
      let j = i;
      if (src[j] === "&") j++;
      while (src[j] === "<" || src[j] === ">") j++;
      if (src[j] === "|") j++;
      else if (src[j] === "&") {
        j++;
        if (/[\d-]/.test(src[j] ?? "")) { while (/[\d-]/.test(src[j] ?? "")) j++; i = j; continue; }
      }
      i = j;
      target = writes ? "write" : "drop";
      continue;
    }
    if (c === "|" || c === "&" || c === ";" || ((c === "(" || c === ")") && word === null)) {
      end();
      const op = (c === "|" || c === "&" || c === ";") && n === c ? c + c : c === "|" && n === "&" ? "|&" : c;
      tokens.push({ op });
      i += op.length;
      continue;
    }
    start();
    word += c;
    raw += c;
    i++;
  }
  end();
  return { tokens, nested };
}

/**
 * The simple commands a command line runs, wrappers unwrapped, including those inside substitutions and -c strings.
 * Each carries the heredoc and here-string text it reads; the targets of every output redirect go into `sink.writes`.
 */
export function simpleCommands(line, depth = 0, sink = { writes: [] }) {
  if (depth > 8) return [];
  const { tokens, nested } = lex(line);
  const out = [];
  let words = [];
  let inputs = [];
  const flush = () => {
    if (words.length) out.push(...unwrap(words, depth, sink, inputs));
    words = [];
    inputs = [];
  };
  for (const t of tokens) {
    if (t.op) flush();
    else if (t.write !== undefined) sink.writes.push(t.write);
    else if (t.input) inputs.push(t.input);
    else words.push(t);
  }
  flush();
  for (const n of nested) out.push(...simpleCommands(n, depth + 1, sink));
  return out;
}

// script's options that take a value, short and long: macOS's -t and -T, and util-linux's -c and the rest.
const SCRIPT_VALUES = "cEIOBTmot";
const SCRIPT_LONG_VALUES = new Set(["--command", "--echo", "--log-in", "--log-out", "--log-io", "--log-timing", "--logging-format",
  "--output-limit"]);

/**
 * How many words script's own options take, and the command its -c names, or null. They end at its file, so a -c in the
 * command it runs, as in git -c, is no option of script's. A short option that takes a value takes the rest of its
 * group, as -t0 and -tt do, or else the next word, as -qt 0 does.
 */
function scriptOptions(args) {
  let k = 0;
  while (k < args.length && args[k].startsWith("-") && args[k] !== "-") {
    const flag = args[k++];
    if (flag === "--") break;
    if (flag.startsWith("--")) {
      const [name, attached] = flag.split(/=(.*)/s);
      const value = attached ?? (SCRIPT_LONG_VALUES.has(name) ? args[k++] ?? "" : undefined);
      if (name === "--command") return { command: value ?? "", options: k };
      continue;
    }
    const at = [...flag.slice(1)].findIndex((letter) => SCRIPT_VALUES.includes(letter)) + 1;
    if (at === 0) continue;
    const value = flag.slice(at + 1) || (args[k++] ?? "");
    if (flag[at] === "c") return { command: value, options: k };
  }
  return { command: null, options: k };
}

function unwrap(tokens, depth, sink, inputs) {
  let words = tokens.map((t) => t.v);
  let raws = tokens.map((t) => t.raw);
  const assigns = new Map();
  let viaXargs = false;
  let chdir = null;
  const shift = (k = 1) => { words = words.slice(k); raws = raws.slice(k); };
  const takeAssigns = () => {
    while (words.length && /^[A-Za-z_]\w*=/.test(words[0])) {
      const eq = words[0].indexOf("=");
      assigns.set(words[0].slice(0, eq), words[0].slice(eq + 1));
      shift();
    }
  };
  const skipOptions = (withValue = new Set()) => {
    while (words.length && words[0].startsWith("-") && words[0] !== "-") {
      if (words[0] === "--") { shift(); return; }
      shift(withValue.has(words[0]) ? 2 : 1);
    }
  };
  // A wrapper that is a command of its own, judged beside the one it runs, with the assignments and the folder before it.
  const kept = [];
  const keep = () => kept.push({ assigns: new Map(assigns), words: [...words], raws: [...raws], viaXargs, inputs, chdir });
  const inner = (text) => simpleCommands(`${chdir === null ? "" : `cd ${JSON.stringify(chdir)}; `}${text}`, depth + 1, sink);
  for (;;) {
    while (words.length && RESERVED.has(words[0])) shift();
    takeAssigns();
    const name = basename(words[0] ?? "");
    if (name === "env") {
      shift();
      while (words.length && words[0].startsWith("-") && words[0] !== "-") {
        const w = words[0];
        if (w === "--") { shift(); break; }
        if (w === "-C" || w === "--chdir") { chdir = words[1] ?? ""; shift(2); }
        else if (w.startsWith("--chdir=") || /^-C./.test(w)) { chdir = w.slice(w.startsWith("-C") ? 2 : 8); shift(); }
        else if (w === "-S" || w === "--split-string" || w.startsWith("--split-string=") || /^-S./.test(w)) {
          // -S splits its string into the command and its first arguments, as a shell's -c runs one.
          const whole = w === "-S" || w === "--split-string";
          const split = whole ? words[1] ?? "" : w.slice(w.startsWith("-S") ? 2 : 15);
          shift(whole ? 2 : 1);
          return [...kept, ...inner([split, ...raws].join(" "))];
        }
        else shift(w === "-u" ? 2 : 1);
      }
      continue;
    }
    if (["command", "exec", "nohup", "builtin", "noglob", "caffeinate"].includes(name)) { shift(); skipOptions(new Set(["-t", "-w"])); continue; }
    if (name === "sudo") { shift(); skipOptions(new Set(["-u", "-g", "-C", "-D", "-h", "-p", "-U"])); continue; }
    if (name === "nice") { shift(); skipOptions(new Set(["-n"])); continue; }
    if (name === "timeout" || name === "gtimeout") { shift(); skipOptions(new Set(["-s", "-k"])); shift(); continue; }
    if (name === "xargs") {
      shift();
      skipOptions(new Set(["-I", "-L", "-n", "-P", "-s", "-E", "-d", "-a", "-J", "-R", "-S"]));
      viaXargs = true;
      continue;
    }
    if (name === "rtk") { shift(); if (words[0] === "proxy") shift(); continue; }
    // These run a command on a terminal of their own, which is what land.mjs approve asks for.
    if (name === "unbuffer") { keep(); shift(); skipOptions(); continue; }
    if (name === "spawn") { shift(); skipOptions(); continue; }
    if (name === "script") {
      const { command, options } = scriptOptions(words.slice(1));
      const after = words.slice(1 + options);
      // The file it writes the session to, a write as a redirect's target is.
      const file = command === null ? after[0] : after.find((w) => !w.startsWith("-"));
      if (file !== undefined) sink.writes.push(file);
      keep();
      if (command !== null) return [...kept, ...inner(command)];
      if (after.length > 1) { shift(1 + options + 1); continue; }
      kept.pop();
    }
    if (name === "expect") {
      // Its spawn line sits in the -c text or in a heredoc, read as commands so that spawn unwraps like the others.
      const c = words.findIndex((w, k) => k > 0 && w === "-c");
      const texts = [...(c > 0 && words[c + 1] !== undefined ? [words[c + 1]] : []), ...inputs.map((input) => input.body ?? "")];
      return [...kept, { assigns, words, raws, viaXargs, inputs, chdir }, ...texts.flatMap((text) => simpleCommands(text, depth + 1, sink))];
    }
    if (SHELLS.has(name)) {
      const k = words.findIndex((w, idx) => idx > 0 && /^-[a-z]*c[a-z]*$/.test(w));
      if (k > 0 && words[k + 1] !== undefined) return [...kept, ...simpleCommands(words[k + 1], depth + 1, sink)];
    }
    if (name === "eval") return [...kept, ...simpleCommands(words.slice(1).join(" "), depth + 1, sink)];
    return [...kept, { assigns, words, raws, viaXargs, inputs, chdir }];
  }
}

// ─── Rules ───

function gitArgs(args) {
  const config = [];
  let dir = null;
  let i = 0;
  while (i < args.length && args[i].startsWith("-")) {
    const a = args[i];
    if (a === "-C") { dir = args[i + 1]; i += 2; }
    else if (a === "-c" || a === "--config-env") { config.push(args[i + 1] ?? ""); i += 2; }
    else if (a.startsWith("--config-env=") || /^-c./.test(a)) { config.push(a.slice(a.startsWith("-c") ? 2 : 13)); i++; }
    else if (["--git-dir", "--work-tree", "--namespace", "--exec-path", "--super-prefix"].includes(a)) i += 2;
    else i++;
  }
  return { dir, config, sub: args[i], rest: args.slice(i + 1) };
}

// Options whose value is the next word, so a message such as "-n" or "--no-verify" is never read as a flag.
const VALUE_OPTS = {
  commit: new Set(["--message", "--file", "--author", "--date", "--template", "--reuse-message", "--reedit-message",
    "--fixup", "--squash", "--cleanup", "--trailer", "--pathspec-from-file"]),
  merge: new Set(["-m", "-F", "-s", "-X", "--message", "--file", "--strategy", "--strategy-option", "--into-name"]),
  "cherry-pick": new Set(["-m", "-X", "--mainline", "--strategy", "--strategy-option", "--cleanup"]),
  reset: new Set(["--pathspec-from-file"]),
  rebase: new Set(["-s", "-X", "-x", "-C", "--onto", "--exec", "--strategy", "--strategy-option"]),
  pull: new Set(["-s", "-X", "--strategy", "--strategy-option", "--depth", "--upload-pack"]),
  am: new Set([]),
  push: new Set(["-o", "--push-option", "--receive-pack", "--repo", "--exec"]),
};

// git takes a long option's unique prefix as the option (`--no-verif` skipped a failing pre-commit hook, git 2.54) and
// stops on an ambiguous one (`--no-ver`: --no-verbose or --no-verify), so refusing every prefix from `shortest` on
// costs no command git would run as something else (JF-1357).
const abbreviates = (arg, option, shortest) => arg.length >= shortest.length && option.startsWith(arg);

function skipsHooks(sub, rest) {
  for (let i = 0; i < rest.length; i++) {
    const a = rest[i];
    if (a === "--") break;
    if (abbreviates(a, "--no-verify", "--no-v")) return true;
    if (VALUE_OPTS[sub].has(a)) { i++; continue; }
    // In a commit's short-flag cluster, -n is --no-verify; the first value-taking letter ends the flags.
    if (sub === "commit" && /^-[A-Za-z]+$/.test(a)) {
      for (let k = 1; k < a.length; k++) {
        if (a[k] === "n") return true;
        if ("mFCct".includes(a[k])) { if (k === a.length - 1) i++; break; }
        if ("uS".includes(a[k])) break;
      }
    }
  }
  return false;
}

function pushAllowed(rest, state) {
  if (rest.length === 2 && REMOTES.has(rest[0])) {
    if (VERSION_TAG.test(rest[1])) return releaseTag(state(`${rest[1]}^{commit}`), rest[1]);
    // /deploy names its release commit, so a commit another session lands between the two pushes goes out in neither.
    const rev = rest[1] === "HEAD" ? "HEAD" : rest[1].match(NAMED_COMMIT)?.[1];
    if (rev) {
      const s = state(rev);
      return s.branch === "main" && s.mainCheckout && s.onMain && RELEASE.test(s.subject);
    }
    const candidate = rest[0] === "origin" ? rest[1].match(CANDIDATE_PUSH) : null;
    if (candidate) return releaseCandidate(state(candidate[1]), candidate[2]);
  }
  // The names usually arrive through xargs, where only the ref layer sees them.
  return rest[0] === "origin" && rest[1] === "--delete"
    && rest.slice(2).every((r) => r.startsWith("renovate/") || r.startsWith("refs/heads/renovate/") || CANDIDATE_BRANCH.test(r));
}

// /release-check's release commit, made over main's HEAD and not yet on main: the push of main that follows a green
// candidate fast-forwards main to this very commit, so nothing else may ride on it (JF-448). Its branch names the
// version the commit carries, which its build takes as its name (JF-471).
function releaseCandidate(s, version) {
  return s.branch === "main" && s.mainCheckout && RELEASE.test(s.subject) && s.releaseOverMain && s.version === version;
}

// A tag carries its commit's history to the remote, so only the release commit /deploy tags, already on main, may go
// out under its own version's tag (JF-503). The commit is peeled from the tag, which an annotated tag's ref line names.
function releaseTag(s, tagRef) {
  return s.onMain && s.subject === `Release ${tagRef.slice("refs/tags/".length)}`;
}

function stashesUntracked(rest) {
  let args = rest;
  if (args[0] === "push" || args[0] === "save") args = args.slice(1);
  else if (args.length && !args[0].startsWith("-")) return false;
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (a === "--") break;
    if (abbreviates(a, "--include-untracked", "--inc") || abbreviates(a, "--all", "--a")) return true;
    if (a === "-m" || a === "--message" || a === "--pathspec-from-file") { i++; continue; }
    if (/^-[A-Za-z]+$/.test(a)) {
      for (let k = 1; k < a.length; k++) {
        if (a[k] === "u" || a[k] === "a") return true;
        if (a[k] === "m") { if (k === a.length - 1) i++; break; }
      }
    }
  }
  return false;
}

const WHOLE_TREE = new Set([".", "./", ":/", ":/*", "*"]);

function addsWholeTree(rest) {
  let all = false;
  const paths = [];
  for (let i = 0; i < rest.length; i++) {
    const a = rest[i];
    if (a === "--") { paths.push(...rest.slice(i + 1)); break; }
    if (a === "--chmod") { i++; continue; }
    if (a.startsWith("--pathspec-from-file")) { if (a === "--pathspec-from-file") i++; paths.push(a); continue; }
    if (abbreviates(a, "--all", "--a") || abbreviates(a, "--update", "--u") || a === "--no-ignore-removal") all = true;
    else if (/^-[A-Za-z]+$/.test(a)) all ||= /[Au]/.test(a);
    else if (!a.startsWith("-")) paths.push(a);
  }
  return paths.some((p) => WHOLE_TREE.has(p)) || (all && paths.length === 0);
}

function commitsWholeTree(rest) {
  for (let i = 0; i < rest.length; i++) {
    const a = rest[i];
    if (a === "--") return rest.slice(i + 1).some((p) => WHOLE_TREE.has(p));
    if (VALUE_OPTS.commit.has(a)) { i++; continue; }
    if (a === "--all") return true;
    if (/^-[A-Za-z]+$/.test(a)) {
      for (let k = 1; k < a.length; k++) {
        if (a[k] === "a") return true;
        if ("mFCct".includes(a[k])) { if (k === a.length - 1) i++; break; }
        if ("uS".includes(a[k])) break;
      }
    } else if (WHOLE_TREE.has(a)) return true;
  }
  return false;
}

function setsHooksPath(rest) {
  const k = rest.findIndex((a) => /^core\.hookspath$/i.test(a));
  if (k < 0) return false;
  const before = rest.slice(0, k);
  if (before.some((o) => o === "get" || o.startsWith("--get") || o === "--list" || o === "-l")) return false;
  if (before.some((o) => o === "unset" || o.startsWith("--unset") || o === "--remove-section")) return true;
  return rest[k + 1] !== undefined && rest[k + 1] !== ".githooks";
}


// The files that enforce a rule agents work under, by what each is. A name that ends in / or - stands for every file
// it begins. bin/control-plane.mjs reads the list from here and never the reverse: a confined coding run may write any
// script in bin/ but this one (HarnessSandbox.READ_ONLY), so whatever this one imported would run outside its sandbox.
export const ENFORCING = {
  "the policy guard": ["bin/policy-guard.mjs"],
  "the policy guard's registration": [".claude/settings.json", ".codex/"],
  "a git hook": [".githooks/"],
  "the landing check": ["bin/land.mjs", "bin/control-plane.mjs", "bin/rule-review.mjs"],
  "the factory's merge check": [".sandcastle/main.ts", ".sandcastle/merge.ts", ".sandcastle/plan.ts"],
  "the release pipeline": ["Jenkinsfile"],
  "the license check": ["gradle/third-party-notices.gradle.kts"],
  "a release check": ["bin/candidate-", "bin/jira-release.mjs", "bin/secret-scan-range.mjs", "bin/select-tests.mjs",
    "bin/sign-release.sh", "bin/upgrade-rehearsal.sh", "bin/verify-debug-stripped.sh"],
  "a release command": [".claude/commands/deploy.md", ".claude/commands/release-check.md", ".claude/commands/secret-scan.md"],
};

/** Which kind of rule-enforcing file a repository path is, or undefined. */
export function enforces(path) {
  if (path.endsWith(".test.mjs")) return undefined;
  const names = (entry) => path === entry || (/[/-]$/.test(entry) && path.startsWith(entry));
  return Object.keys(ENFORCING).find((kind) => ENFORCING[kind].some(names));
}

const inHome = (path) => path.replace(/^~(?=$|\/)/, homedir());

function enforcesHere(path, dir, ctx) {
  const target = landing(resolve(dir, inHome(path)));
  // By name first: finding the shared checkout asks git, some 30 ms on every edit and redirect.
  if (!target.split(sep).some((_, i, parts) => enforces(parts.slice(i).join("/")))) return false;
  const root = ctx.sharedRoot();
  return root !== "" && enforces(relative(landing(root), target)) !== undefined;
}

// How each program that edits a file in place is told to. perl's -M and -I take a module or a folder, not an i.
const IN_PLACE = { tee: /^/, sed: /^-[a-zA-Z]*[iI]|^--in-place/, perl: /^-(?![MmI])[a-zA-Z0-9]*i/ };

// A path with its symlinks resolved as far as it exists, so a link into the fork or a file not yet written there is
// judged by where it lands.
function landing(path) {
  let head = path;
  const tail = [];
  while (!existsSync(head)) {
    const parent = dirname(head);
    if (parent === head) return path;
    tail.unshift(basename(head));
    head = parent;
  }
  return join(realpathSync(head), ...tail);
}

function inFork(path, ctx) {
  if (!ctx.forkDir) return false;
  const fork = landing(resolve(ctx.forkDir));
  const target = landing(resolve(ctx.cwd ?? "/", path));
  return target === fork || target.startsWith(fork + sep);
}

// In the fork, git runs only the subcommands that read. Telling a read from a write inside tag, stash or clean meant
// copying git's option parsing, and four copies leaked a write (JF-1358), so the fork fails closed: a subcommand this
// list does not name is refused, bar `worktree list`, as is any -c, an --exec-path, or an --output that writes a
// diff to a file.
const FORK_GIT_READS = new Set(["blame", "cat-file", "cherry", "describe", "diff", "for-each-ref", "log", "ls-files",
  "ls-tree", "merge-base", "name-rev", "rev-list", "rev-parse", "shortlog", "show", "show-ref", "status"]);

// Environment that makes git's reads run a program or write a file: configuration, an external diff or pager, ssh, the
// helper path, a trace file. Named anywhere in the line, an earlier export included.
const GIT_ENV_RUNS = /\b(?:GIT_CONFIG\w*|GIT_EXTERNAL_DIFF|GIT_PAGER|PAGER|GIT_SSH\w*|GIT_EXEC_PATH|GIT_ASKPASS|SSH_ASKPASS|GIT_TRACE\w*)\b/;

function gitReadsOnly(args, line) {
  const { config, sub, rest } = gitArgs(args);
  if (config.length || args.some((a) => a.startsWith("--exec-path")) || rest.some((a) => a.startsWith("--out"))) {
    return false;
  }
  if (GIT_ENV_RUNS.test(line)) return false;
  return FORK_GIT_READS.has(sub) || (sub === "worktree" && rest[0] === "list");
}

// The subcommands that put another branch's commits on the one checked out.
const TAKES_COMMITS = new Set(["merge", "rebase", "reset", "cherry-pick", "pull"]);

function landsTicket(sub, words, viaXargs, state) {
  // Only reset takes paths, after a --; to the others it is no more than the end of the options.
  const paths = sub === "reset" ? words.indexOf("--") : -1;
  if (viaXargs && paths < 0) return true;
  const rest = paths < 0 ? words : words.slice(0, paths);
  const revs = [];
  for (let i = 0; i < rest.length; i++) {
    // A bare dash is the branch checked out before this one.
    if (rest[i] === "-") rest[i] = "@{-1}";
    if (rest[i] === "--onto") revs.push(rest[++i] ?? "");
    else if (VALUE_OPTS[sub].has(rest[i])) i++;
    else if (!rest[i].startsWith("-")) revs.push(rest[i]);
  }
  // A variable's value is unknown until the shell runs it; under a remote's name it cannot be a local ticket branch.
  return revs.some((rev) => (/[$\0]/.test(rev) && !/^(?:origin|github)\//.test(rev))
    // Each end of a range, and a pull's source without its destination.
    || rev.replace(/^[+^]/, "").replace(/:.*$/, "").split(/\.{2,3}/).some((end) => end && state(end).ticketBranch));
}

function gitRule(cmd, ctx, line) {
  const { dir, config, sub, rest } = gitArgs(cmd.words.slice(1));
  if (config.some((c) => /^core\.hookspath=/i.test(c))) return deny("hooksPath");
  const where = dir ? resolve(ctx.dir, dir) : ctx.dir;
  if (inFork(where, ctx) && !gitReadsOnly(cmd.words.slice(1), line)) return deny("fork");
  if (Object.hasOwn(VALUE_OPTS, sub) && skipsHooks(sub, rest)) return deny("noVerify");
  if (sub === "push" && !pushAllowed(rest, (rev) => ctx.state(where, rev))) return deny("push");
  if (sub === "stash" && stashesUntracked(rest)) return deny("stash");
  if (sub === "config" && setsHooksPath(rest)) return deny("hooksPath");
  const wholeTree = (sub === "add" && addsWholeTree(rest)) || (sub === "commit" && commitsWholeTree(rest));
  if (wholeTree && ctx.state(where).sharedCheckout) return deny("stageAll");
  if (TAKES_COMMITS.has(sub) && ctx.state(where).sharedCheckout
    && landsTicket(sub, rest, cmd.viaXargs, (rev) => ctx.state(where, rev))) return deny("landing");
  // `git -C "$MAIN" merge <ticket>` names its directory only when the shell runs it, so the ticket is looked up from here.
  // The other subcommands are ordinary in a worktree a variable names.
  if (sub === "merge" && (!ctx.dirKnown || EXPANSION.test(dir ?? ""))
    && rest.some((rev) => !rev.startsWith("-") && ctx.state(ctx.cwd, rev).ticketBranch)) return deny("landing");
  return null;
}

function namesServer(cmd, line) {
  const text = cmd.viaXargs ? line : cmd.raws.join(" ");
  return /server\.pid|:(9000|9443)\b/.test(text);
}

function killsServer(cmd, ctx, line) {
  const args = cmd.words.slice(1);
  if (args.includes("-0")) return false;
  const pid = ctx.serverPid();
  if (pid && args.includes(pid)) return true;
  return namesServer(cmd, line);
}

const SIGNALS = new Set(Object.keys(constants.signals).map((s) => s.slice(3)));
const isSignal = (a) => /^-\d+$/.test(a) || SIGNALS.has(a.slice(1).toUpperCase().replace(/^SIG/, ""));
// pkill's options that take a value, as the next word or the rest of a cluster such as -Fserver.pid.
const PKILL_VALUES = "FGgPstUu";
// Linux procps spells the matching flags long too.
const PKILL_LONG = new Map([["--full", "f"], ["--inverse", "v"], ["--exact", "x"], ["--ignore-case", "i"]]);
// A shell expansion or substitution the lexer left in a word hides the pattern pkill really gets. The NUL is the mark
// the lexer writes where it took out a command substitution.
// eslint-disable-next-line no-control-regex
const EXPANSION = /\$[\w{@*#?$!]|\u0000/;
// ERE bracket classes such as [[:alpha:]] compile in JS as a plain character set and match something else.
const POSIX_CLASS = /\[([:=.])[^\]]*\1\]/;

/** BSD getopt: a signal only as the first argument, options until the first operand, and every operand a pattern. */
function pkillArgs(args) {
  const flags = new Set();
  let i = args.length && isSignal(args[0]) ? 1 : 0;
  for (; i < args.length && args[i].startsWith("-") && args[i] !== "-"; i++) {
    const a = args[i];
    if (a === "--") { i++; break; }
    if (a.startsWith("--")) {
      if (PKILL_LONG.has(a)) flags.add(PKILL_LONG.get(a));
      continue;
    }
    for (let k = 1; k < a.length; k++) {
      flags.add(a[k]);
      if (PKILL_VALUES.includes(a[k])) { if (k === a.length - 1) i++; break; }
    }
  }
  return { flags, patterns: args.slice(i), selected: [..."GgPstUu"].some((f) => flags.has(f)) };
}

/**
 * killall's options: a signal anywhere, and -u, -t and -c taking the rest of their cluster or the next word. -c narrows
 * the match to one procname; it is judged here as though that procname were named.
 */
function killallArgs(args) {
  const flags = new Set();
  const names = [];
  let i = 0;
  for (; i < args.length && args[i].startsWith("-") && args[i] !== "-"; i++) {
    const a = args[i];
    if (a === "--") { i++; break; }
    if (isSignal(a)) continue;
    for (let k = 1; k < a.length; k++) {
      flags.add(a[k]);
      if ("utc".includes(a[k])) {
        const value = k < a.length - 1 ? a.slice(k + 1) : args[++i] ?? "";
        if (a[k] === "c") names.push(value);
        break;
      }
    }
  }
  return { flags, patterns: [...names, ...args.slice(i)], selected: flags.has("u") || flags.has("t") };
}

/**
 * The rule a pkill or killall breaks by being able to signal the server JVM, or null. Its process name is `java`;
 * pkill -f matches the full command line, so its patterns also meet the server's real one, read only when the name
 * has not settled it. That match gets its own rule: the command line names every library, so a cleanup such as
 * pkill -f playwright reaches JClaw by accident, and approving it as asked would stop the instance.
 */
function pkillsServer(cmd, ctx, line) {
  if (cmd.words[1] === "-0") return null;
  if (namesServer(cmd, line)) return "stop";
  const pkill = basename(cmd.words[0]) === "pkill";
  const { flags, patterns, selected } = (pkill ? pkillArgs : killallArgs)(cmd.words.slice(1));
  // killall -s and -d only print what they would signal.
  if (!pkill && (flags.has("s") || flags.has("d"))) return null;
  // With no pattern, a user, group, parent or tty selects every process it covers; -F alone selects only the file's pid.
  if (!patterns.length) return selected && !(pkill && flags.has("F")) ? "stop" : null;
  if (patterns.some((p) => EXPANSION.test(p))) return "stop";
  if (!pkill && !flags.has("m")) return patterns.includes("java") ? "stop" : null;
  if (patterns.some((p) => POSIX_CLASS.test(p))) return "stop";
  const exact = pkill && flags.has("x");
  let regexes;
  try {
    regexes = patterns.map((p) => new RegExp(exact ? `^(?:${p})$` : p, pkill && flags.has("i") ? "i" : ""));
  } catch {
    return "stop";
  }
  const hits = (text) => regexes.some((r) => r.test(text));
  // -v signals what matches no pattern, so it reaches the server when the name or the command line escapes them all.
  const inverse = pkill && flags.has("v");
  if (hits("java") !== inverse) return "stop";
  const argv = pkill && flags.has("f") ? ctx.serverArgv() : "";
  return argv !== "" && hits(argv) !== inverse ? "stopMatch" : null;
}

// ─── The fork, from the shell (JF-1382) ───

// Shell commands that only read. One that reaches the fork passes only when it is one of these, or find, rg, unzip,
// jar or git in a reading form: the operator chose to fail closed, as the git verbs do, since a list of writing
// commands misses whatever it does not name.
const FORK_READS = new Set(["[", "basename", "cat", "cmp", "diff", "dirname", "du", "echo", "egrep", "false", "fgrep",
  "grep", "head", "javap", "ls", "md5", "md5sum", "printf", "pwd", "readlink", "realpath", "sha1sum", "sha256sum",
  "shasum", "stat", "strings", "tail", "test", "true", "wc"]);
const FIND_WRITES = new Set(["-delete", "-exec", "-execdir", "-ok", "-okdir", "-fls", "-fprint", "-fprint0", "-fprintf"]);
// unzip lists (-l, -v, -Z) or writes to standard output (-p); any other option, -d and -o among them, extracts.
const UNZIP_READ = /^-(?:l|v|lv|p|q|qq|Z[1lv]*)$/;

function readsOnly(cmd, line) {
  if (!cmd.words.length) return true;
  const [first, ...args] = cmd.words;
  const name = basename(first);
  if (name === "git") return gitReadsOnly(args, line);
  if (FORK_READS.has(name)) return true;
  if (name === "find") return !args.some((a) => FIND_WRITES.has(a));
  if (name === "rg") return !args.some((a) => a.startsWith("--pre"));
  if (name === "unzip") {
    const opts = args.filter((a) => a.startsWith("-"));
    return opts.every((o) => UNZIP_READ.test(o)) && opts.some((o) => /^-(?:l|v|p|Z)/.test(o));
  }
  if (name === "jar") return /^-?t[vf]*$/.test(args[0] ?? "") || args[0] === "--list";
  return false;
}

/** The directories and repository paths a git command is pointed at, by its options and its environment. */
function gitPaths(cmd) {
  const args = cmd.words.slice(1);
  const paths = [];
  for (let i = 0; i < args.length && args[i].startsWith("-"); i++) {
    const a = args[i];
    if (a === "-C" || a === "--git-dir" || a === "--work-tree") paths.push(args[++i] ?? "");
    else if (/^--(?:git-dir|work-tree)=/.test(a)) paths.push(a.slice(a.indexOf("=") + 1));
    else if (["-c", "--config-env", "--namespace", "--exec-path", "--super-prefix"].includes(a)) i++;
  }
  for (const k of ["GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR"]) {
    if (cmd.assigns.has(k)) paths.push(cmd.assigns.get(k));
  }
  return paths;
}

const escapeRegExp = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");

// A shell or interpreter given no program as an argument, or its input as a file, reads its program from that input,
// which the guard cannot see. A version suffix names the same interpreter: python3.12, perl5.34, lua5.4.
const INTERPRETERS = new Set([...SHELLS, "python", "node", "perl", "ruby", "php", "deno", "bun", "lua", "osascript",
  "jshell", "groovy"]);
const INPUT_FILE = /^(?:\/dev\/stdin|\/dev\/fd\/\d+|\/proc\/self\/fd\/\d+)$/;
const readsProgramFromInput = (cmd) => INTERPRETERS.has(basename(cmd.words[0] ?? "").replace(/[\d.]+$/, ""))
  && (cmd.words.slice(1).every((w) => w.startsWith("-")) || cmd.words.slice(1).some((w) => INPUT_FILE.test(w)));

/** What reaches the fork: its path written in a word, a path landing in it, or a parent or a glob that may reach it. */
function forkProbe(ctx) {
  const roots = [...new Set([resolve(ctx.forkDir), landing(resolve(ctx.forkDir))])];
  const literal = new RegExp(`(?:${roots.map(escapeRegExp).join("|")})(?![\\w.-])`);
  const memo = new Map();
  const lands = (path) => {
    if (!memo.has(path)) {
      const target = landing(path);
      memo.set(path, roots.some((r) => target === r || target.startsWith(r + sep)));
    }
    return memo.get(path);
  };
  const reaches = (part, dir, whole) => {
    // A brace expands as a glob does: /opt/play{1,} names the fork.
    const glob = part.search(/[*?[{]/);
    const stem = glob < 0 ? part : part.slice(0, glob);
    const abs = resolve(dir, inHome(stem));
    if (lands(abs)) return true;
    // rm -rf /opt, rm /opt/pla* and rm -rf /* reach the fork too. A bare / is left out, as a word in tr / _ and the
    // like.
    if (!whole || (abs === sep && glob < 0)) return false;
    const open = glob >= 0 && stem !== "" && !stem.endsWith("/") ? abs : (abs === sep ? "" : abs) + sep;
    return roots.some((r) => r.startsWith(open));
  };
  return {
    literal,
    inside: (dir) => lands(resolve(dir)),
    names(word, dir) {
      if (literal.test(word)) return true;
      if (EXPANSION.test(word)) return false;
      const eq = word.indexOf("=");
      if (reaches(word, dir, true) || (eq > 0 && reaches(word.slice(eq + 1), dir, true))) return true;
      return /^-[A-Za-z]./.test(word) && reaches(word.slice(2), dir, false);
    },
  };
}

/**
 * The refusal for a command line that reaches the fork and does more than read it, or null. A line reaches the fork when
 * it runs there, names a path there or redirects into it; in such a line, a command whose words are not all known before
 * it runs (an expansion, the arguments xargs reads, a directory a cd cannot name) is taken to reach it as well. git is
 * judged by where it runs and the repository it names, never by a message that mentions the fork.
 */
function forkVerdict(line, steps, writes, dirs, ctx) {
  if (!ctx.forkDir) return null;
  const fork = forkProbe(ctx);
  const isGit = (cmd) => basename(cmd.words[0] ?? "") === "git";
  const reaches = steps.map(({ cmd, dir }) => (isGit(cmd)
    ? fork.inside(dir) || gitPaths(cmd).some((p) => fork.names(p, dir))
    : fork.inside(dir) || [...cmd.assigns.values(), ...cmd.words.slice(1)].some((w) => fork.names(w, dir))
      || cmd.inputs.some((doc) => fork.literal.test(doc.body))));
  const writesInto = writes.some((w) => dirs.some((d) => fork.names(w, d)));
  if (!writesInto && !reaches.some(Boolean) && !fork.literal.test(line) && !dirs.some((d) => fork.inside(d))) return null;
  const known = steps.every((s) => s.dirKnown);
  if (writesInto || writes.some((w) => EXPANSION.test(w) || (!known && !isAbsolute(w)))) return deny("fork");
  for (const [k, { cmd, dirKnown }] of steps.entries()) {
    const unknown = !dirKnown || cmd.viaXargs || readsProgramFromInput(cmd)
      || (isGit(cmd) ? gitPaths(cmd) : cmd.words.slice(1)).some((w) => EXPANSION.test(w));
    if ((reaches[k] || unknown) && !readsOnly(cmd, line)) return deny("fork");
  }
  return null;
}

/** The words after the first one past a shell's name that `isTarget` names, its options and theirs left unread. */
function after(words, isTarget) {
  const i = words.findIndex((w, k) => k > 0 && isTarget(basename(w)));
  return i > 0 ? words.slice(i + 1) : null;
}

/** Whether a command runs Gradle: gradle or its wrapper, directly or as a shell's script, or the wrapper jar under java. */
function runsGradle(name, words) {
  if (GRADLE.test(name)) return true;
  if (SHELLS.has(name)) return after(words, (w) => GRADLE.test(w)) !== null;
  return name === "java" && words.some((w) => /GradleWrapperMain$|gradle-wrapper\.jar$/.test(w));
}

/** pkill's or pgrep's arguments read as Linux also takes them, options after operands included; -d is pgrep's. */
function patternArgs(args) {
  const flags = new Set();
  const patterns = [];
  for (let i = args.length && isSignal(args[0]) ? 1 : 0; i < args.length; i++) {
    const a = args[i];
    if (a === "--") { patterns.push(...args.slice(i + 1)); break; }
    if (PKILL_LONG.has(a)) flags.add(PKILL_LONG.get(a));
    else if (a.startsWith("--")) continue;
    else if (!a.startsWith("-") || a === "-") patterns.push(a);
    else {
      for (let k = 1; k < a.length; k++) {
        flags.add(a[k]);
        if (`${PKILL_VALUES}d`.includes(a[k])) { if (k === a.length - 1) i++; break; }
      }
    }
  }
  return { flags, patterns, selected: [..."GgPstUu"].some((f) => flags.has(f)) };
}

/** Whether pkill's or pgrep's patterns select one of these daemons ({pid, argv}), by -f over argv or else by name. */
function selectsDaemon({ flags, patterns, selected }, daemons) {
  if (!patterns.length) return selected;
  if (patterns.some((p) => EXPANSION.test(p) || POSIX_CLASS.test(p))) return true;
  let regexes;
  try {
    regexes = patterns.map((p) => new RegExp(flags.has("x") ? `^(?:${p})$` : p, flags.has("i") ? "i" : ""));
  } catch {
    return true;
  }
  return daemons.some(({ argv }) => regexes.some((r) => r.test(flags.has("f") ? argv : "java")) !== flags.has("v"));
}

/**
 * Whether a pkill or killall signals a Gradle daemon running now. killall matches names, and a daemon's is java; -m on
 * macOS and -r on Linux make its names regular expressions.
 */
function signalsGradleDaemon(cmd, ctx) {
  const daemons = ctx.gradleDaemons();
  if (!daemons.length) return false;
  const args = cmd.words.slice(1);
  if (basename(cmd.words[0]) === "pkill") return selectsDaemon(patternArgs(args), daemons);
  const { flags, patterns, selected } = killallArgs(args);
  if (!patterns.length) return selected;
  if (!flags.has("m") && !flags.has("r")) return patterns.includes("java");
  return selectsDaemon({ flags: new Set(), patterns, selected }, daemons);
}

/**
 * Whether a kill names a Gradle daemon's pid, finds its pids with a pgrep that selects a daemon running now, or takes them
 * from xargs or a substitution on a line that names gradle, java, jps, jcmd or pidof, as ps | grep | awk does.
 */
function killsGradleDaemon(cmd, ctx, line) {
  const args = cmd.words.slice(1);
  if (args.includes("-0")) return false;
  const daemons = ctx.gradleDaemons();
  if (!daemons.length) return false;
  if (daemons.some(({ pid }) => args.includes(pid))) return true;
  if ((cmd.viaXargs || args.some((a) => EXPANSION.test(a))) && /gradle|\b(?:jps|jcmd|pidof|java)\b/i.test(line)) return true;
  const pgreps = simpleCommands(line).filter((c) => basename(c.words[0] ?? "") === "pgrep");
  return pgreps.some((c) => selectsDaemon(patternArgs(c.words.slice(1)), daemons));
}

function commandRule(cmd, ctx, line) {
  const { assigns, words } = cmd;
  if (assigns.get("JCLAW_SKIP_TESTS") || (words[0] === "export" && words.some((w) => /^JCLAW_SKIP_TESTS=./.test(w)))) {
    return deny("skipTests");
  }
  if ([...assigns.values()].some((v) => /core\.hookspath/i.test(v))) return deny("hooksPath");
  const name = basename(words[0] ?? "");
  if (name === "git") return gitRule(cmd, ctx, line);
  const lander = words.findIndex((w) => basename(w) === "land.mjs");
  if ((lander === 0 || (lander > 0 && /^node/.test(name))) && words[lander + 1] === "approve") return deny("approve");
  if (Object.hasOwn(IN_PLACE, name) && words.some((w) => IN_PLACE[name].test(w)) && words.slice(1).some((w) => enforcesHere(w, ctx.dir, ctx))) return deny("enforcing");
  const approved = assigns.get(APPROVAL) === "1";
  // The `jclaw` shim, and jclaw.cmd on Windows, run an install's jclaw.sh with the same arguments.
  const isScript = (w) => /^jclaw(\.sh|\.cmd)?$/.test(w);
  const script = isScript(name) ? words.slice(1) : SHELLS.has(name) ? after(words, isScript) : null;
  if (script && !approved && script.some((a) => STOPS.has(a))) return deny("stop");
  // A shell reading its program from a pipe or a here-string runs whatever Gradle command the line holds.
  const gradle = runsGradle(name, words) || (SHELLS.has(name) && readsProgramFromInput(cmd) && /gradle/.test(line));
  // The words, as the shell dequotes them ("--st"op), and the line, for a variable, a substitution or xargs.
  if (gradle && (words.includes("--stop") || MENTIONS_STOP.test(line))) return deny("gradleStop");
  if (name === "kill" && killsGradleDaemon(cmd, ctx, line)) return deny("gradleStop");
  if (name === "kill" && !approved && killsServer(cmd, ctx, line)) return deny("stop");
  if ((name === "pkill" || name === "killall") && !approved) {
    const rule = pkillsServer(cmd, ctx, line);
    if (rule) return deny(rule);
  }
  if ((name === "pkill" || name === "killall") && signalsGradleDaemon(cmd, ctx)) return deny("gradleStop");
  return null;
}

/**
 * The refusal for a Bash command line, or null. `ctx`: {cwd, forkDir, cdpath, sharedRoot(), state(dir, rev),
 * serverPid(), serverArgv(), gradleDaemons()}.
 */
export function commandVerdict(line, ctx) {
  const sink = { writes: [] };
  const steps = [];
  const dirs = [ctx.cwd];
  let dir = ctx.cwd;
  let dirKnown = true;
  for (const cmd of simpleCommands(line, 0, sink)) {
    const name = cmd.words[0];
    if (name === "cd" || name === "pushd" || name === "popd") {
      const args = cmd.words.slice(1);
      let k = 0;
      while (k < args.length && /^-[LPe@]+$/.test(args[k])) k++;
      if (args[k] === "--") k++;
      // A bare pushd swaps to the directory under the top of its stack, as popd returns to one.
      const target = name === "popd" || (name === "pushd" && args[k] === undefined) ? "-" : args[k];
      // CDPATH can send a bare name anywhere, and pushd +N or -N to a directory on its stack.
      const searched = /^[^/.~]/.test(target ?? "") && (Boolean(ctx.cdpath) || /\bCDPATH\b/.test(line));
      if (target === undefined) dir = homedir();
      else {
        // A target that names no directory still moves the rules below to a path that holds no repository, so a push
        // after it fails closed; the fork's rule hears it is unknown.
        if (target === "-" || /^[+-]\d+$/.test(target) || EXPANSION.test(target) || searched) dirKnown = false;
        dir = resolve(dir, inHome(target));
      }
      dirs.push(dir);
      continue;
    }
    let cmdDir = dir;
    let cmdDirKnown = dirKnown;
    if (cmd.chdir !== null) {
      if (EXPANSION.test(cmd.chdir)) cmdDirKnown = false;
      else cmdDir = resolve(dir, cmd.chdir);
      dirs.push(cmdDir);
    }
    const v = commandRule(cmd, { ...ctx, dir: cmdDir, dirKnown: cmdDirKnown }, line);
    if (v) return v;
    steps.push({ cmd, dir: cmdDir, dirKnown: cmdDirKnown });
  }
  // A redirect's target carries no directory of its own: the last one is right for a line that changes it first, once.
  if (sink.writes.some((path) => enforcesHere(path, dir, ctx))) return deny("enforcing");
  return forkVerdict(line, steps, sink.writes, dirs, ctx);
}

/**
 * The refusal for git's pre-push ref lines, or null. `state(sha, remoteSha)` → {branch, subject, mainCheckout, onMain,
 * releaseOverMain, version, fastForward}.
 */
export function refsVerdict(text, remote, state) {
  for (const line of text.split("\n")) {
    if (!line.trim()) continue;
    const [localRef, localSha, remoteRef, remoteSha] = line.split(" ");
    if (!refAllowed(localRef, localSha, remoteRef, remoteSha, remote, state)) return { ...deny("push"), ref: remoteRef };
  }
  return null;
}

function refAllowed(localRef, localSha, remoteRef, remoteSha, remote, state) {
  if (/^0+$/.test(localSha)) {
    return remote === "origin" && (remoteRef.startsWith("refs/heads/renovate/") || CANDIDATE_DELETE_REF.test(remoteRef));
  }
  const candidate = remoteRef.match(CANDIDATE_REF);
  if (candidate) {
    // Created once and never moved, so its build tests the commit it was made for, and its number is never reused.
    if (remote !== "origin" || localRef !== localSha) return false;
    if (!/^0+$/.test(remoteSha) && remoteSha !== localSha) return false;
    return releaseCandidate(state(localSha, remoteSha), candidate[1]);
  }
  if (!REMOTES.has(remote)) return false;
  if (VERSION_TAG.test(remoteRef)) {
    return localRef === remoteRef && releaseTag(state(`${localSha}^{commit}`, remoteSha), remoteRef);
  }
  if (remoteRef !== "refs/heads/main") return false;
  const s = state(localSha, remoteSha);
  // git names the local ref as the refspec spelled it: `git push origin HEAD` arrives as HEAD, a named commit as its sha.
  const fromMain = localRef === "refs/heads/main"
    || (s.branch === "main" && (localRef === "HEAD" || localRef === localSha));
  // A release commit is on main however old it is, so only this keeps a forced push from rolling the remote back.
  return fromMain && s.mainCheckout && s.onMain && s.fastForward && RELEASE.test(s.subject);
}

// ─── Live context ───

function git(dir, ...args) {
  return execFileSync("git", ["-C", dir, ...args], { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] }).trim();
}

function isAncestor(dir, rev, of) {
  try {
    git(dir, "merge-base", "--is-ancestor", rev, of);
    return true;
  } catch {
    return false;
  }
}

// The shape of the commit /release-check makes: one parent, on main, changing conf/application.conf and, when the release
// ships other components than the committed copy lists, the regenerated THIRD-PARTY-NOTICES.md (JF-502), and nothing else.
const RELEASE_COMMIT_FILES = new Set(["conf/application.conf", "THIRD-PARTY-NOTICES.md"]);

function releaseOverMain(dir, rev) {
  try {
    const [commit, parent, ...more] = git(dir, "rev-list", "--parents", "-n", "1", rev).split(" ");
    if (parent === undefined || more.length !== 0 || !isAncestor(dir, parent, "refs/heads/main")) return false;
    const changed = git(dir, "diff", "--name-only", parent, commit).split("\n");
    return changed.includes("conf/application.conf") && changed.every((path) => RELEASE_COMMIT_FILES.has(path));
  } catch {
    return false;
  }
}

function releaseVersion(dir, rev) {
  try {
    return git(dir, "show", `${rev}:conf/application.conf`).match(/^application\.version=(\S+)$/m)?.[1] ?? "";
  } catch {
    return "";
  }
}

// A ticket branch holding rev, unless main holds it already; an earlier commit of the branch counts, as part of it.
function ticketBranchOf(dir, rev) {
  if (isAncestor(dir, rev, "refs/heads/main")) return "";
  try {
    return git(dir, "for-each-ref", `--contains=${git(dir, "rev-parse", "--verify", `${rev}^{commit}`)}`,
      "--format=%(refname:lstrip=2)", "refs/heads").split("\n").find((branch) => TICKET_BRANCH.test(branch)) ?? "";
  } catch {
    // A path, as in `git reset <file>`, or a name git will refuse itself.
    return "";
  }
}

function gitState(dir, rev = "HEAD") {
  try {
    const gitDir = git(dir, "rev-parse", "--path-format=absolute", "--git-dir");
    const common = git(dir, "rev-parse", "--path-format=absolute", "--git-common-dir");
    // Getters, so the PreToolUse layer runs the diff and reads the version only for a candidate push.
    return { branch: git(dir, "rev-parse", "--abbrev-ref", "HEAD"), subject: git(dir, "log", "-1", "--format=%s", rev),
      mainCheckout: gitDir === common, onMain: isAncestor(dir, rev, "refs/heads/main"), common,
      get sharedCheckout() { return gitDir === common && common === guardCommon(); },
      get ticketBranch() { return ticketBranchOf(dir, rev); },
      get releaseOverMain() { return releaseOverMain(dir, rev); }, get version() { return releaseVersion(dir, rev); } };
  } catch {
    return { branch: "", subject: "", mainCheckout: false, sharedCheckout: false, onMain: false, ticketBranch: "",
      releaseOverMain: false, version: "", common: "" };
  }
}

// The checkout sessions share is the main checkout of the repository this guard belongs to; a scratch repository's
// main working tree is no one else's (JF-1359).
let guardCommonDir;
function guardCommon() {
  if (guardCommonDir === undefined) {
    try {
      guardCommonDir = git(dirname(fileURLToPath(import.meta.url)), "rev-parse", "--path-format=absolute",
        "--git-common-dir");
    } catch {
      guardCommonDir = "";
    }
  }
  return guardCommonDir;
}

function liveContext(cwd) {
  // The live instance runs from the main checkout, which a worktree reaches through the common git dir.
  const serverPid = () => {
    const { common } = gitState(cwd);
    const file = common && join(dirname(common), "server.pid");
    return file && existsSync(file) ? readFileSync(file, "utf8").trim() : "";
  };
  return {
    cwd,
    forkDir: "/opt/play1",
    cdpath: process.env.CDPATH ?? "",
    sharedRoot: () => guardCommon() && dirname(guardCommon()),
    state: (dir, rev) => gitState(dir, rev),
    serverPid,
    gradleDaemons: () => {
      const run = (cmd, args) => {
        try {
          return execFileSync(cmd, args, { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"], timeout: 2000 });
        } catch {
          // pgrep exits 1 when no daemon runs, and ps when the daemon it reads has just exited.
          return "";
        }
      };
      return run("pgrep", ["-f", GRADLE_DAEMON_CLASS]).split("\n").filter((pid) => /^\d+$/.test(pid))
        .map((pid) => ({ pid, argv: run("ps", ["-ww", "-o", "command=", "-p", pid]).trim() })).filter(({ argv }) => argv);
    },
    serverArgv: () => {
      try {
        const pid = serverPid();
        return /^\d+$/.test(pid) ? execFileSync("ps", ["-ww", "-o", "command=", "-p", pid],
          { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"], timeout: 2000 }).trim() : "";
      } catch {
        return "";
      }
    },
  };
}

const EDIT_TOOLS = new Set(["Edit", "Write", "MultiEdit", "NotebookEdit"]);

/** The refusal for a PreToolUse event, or null. */
export function hookVerdict(event, ctx = liveContext(event.cwd ?? process.cwd())) {
  const input = event.tool_input ?? {};
  if (event.tool_name === "Bash") return commandVerdict(input.command ?? "", ctx);
  if (EDIT_TOOLS.has(event.tool_name)) {
    const path = input.file_path ?? input.notebook_path;
    if (typeof path !== "string") return null;
    if (inFork(path, ctx)) return deny("fork");
    return enforcesHere(path, ctx.cwd, ctx) ? deny("enforcing") : null;
  }
  return JIRA_TRANSITION.test(event.tool_name ?? "") ? transitionVerdict(input) : null;
}

function main(argv) {
  const input = readFileSync(0, "utf8");
  if (argv[0] === "hook") {
    let v;
    try {
      v = hookVerdict(JSON.parse(input));
    } catch (e) {
      v = TRIGGER.test(input) ? deny("crash", `The policy guard failed on this call (${e.message}), so it refuses `
        + "anything touching what it guards until bin/policy-guard.mjs is fixed.") : null;
    }
    if (v) {
      process.stdout.write(`${JSON.stringify({ hookSpecificOutput: { hookEventName: "PreToolUse",
        permissionDecision: "deny", permissionDecisionReason: v.reason } })}\n`);
    }
    return;
  }
  if (argv[0] === "pre-push") {
    let v;
    try {
      const dir = process.cwd();
      v = refsVerdict(input, argv[1] ?? "", (sha, remoteSha) => ({ ...gitState(dir, sha),
        fastForward: /^0+$/.test(remoteSha) || isAncestor(dir, remoteSha, sha) }));
    } catch (e) {
      v = { ref: "", reason: `the policy guard failed (${e.message}), so it refuses the push.` };
    }
    if (v) {
      process.stderr.write(`[jclaw pre-push] Refused ${v.ref}: ${v.reason}\n`);
      process.exit(1);
    }
    return;
  }
  process.stderr.write(`${USAGE}\n`);
  process.exit(2);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) main(process.argv.slice(2));
