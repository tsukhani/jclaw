// Which changes loosen the rules agents work under (JF-1494): any change to a file that enforces one, and only a
// loosening of a rule kept as data. bin/land.mjs lands such a change only once a reviewer it starts itself passes it
// (JF-1541), and a loosening on the operator's list only once they approve it (JF-1555); the factory
// (.sandcastle/merge.ts) leaves it to a human.
import { enforces } from "./policy-guard.mjs";

const linesOf = (text) => text.split("\n").filter((line) => line.trim() && !/^\s*(?:#|\/\/)/.test(line));

/** The lines of `after` that `before` lacks, a repeat counting as one more. */
function added(before, after) {
  const left = new Map();
  for (const line of before) left.set(line, (left.get(line) ?? 0) + 1);
  return after.filter((line) => {
    const n = left.get(line) ?? 0;
    if (n > 0) left.set(line, n - 1);
    return n === 0;
  });
}

// ArchUnit compares frozen lines without these numbers, so a moved line or a renumbered lambda is no new exception. Nor is
// a listed method whose own parameters changed, which half of a month's new lines were.
const violations = (text) => linesOf(text).map((line) => line.replace(/:\d+\)/g, ")").replace(/\$\d+/g, "$")
  .replace(/^(\w+ <[^(\s]*)\([^)]*\)/, "$1()"));
// null when the list is gone or no longer written as names in quotes, which is no way to tell what it exempts.
function ungated(text) {
  const names = /INTENTIONALLY_UNGATED\s*=\s*Set\.of\(([\s\w".,]*)\);/.exec(text)?.[1];
  return names === undefined || /[^\s,"]/.test(names.replace(/"[^"]*"/g, "")) ? null : [...names.matchAll(/"([^"]+)"/g)].map(([, n]) => n);
}
// Set outright, or by one of Renovate's presets such as ":automergeMinor".
const automerges = (text) => linesOf(text).filter((line) => /automerge["']?\s*:\s*true|:automerge(?!Disabled)\w/i.test(line));
const RULE_TESTS = /^test\/(?:ArchitectureTest|CapabilityRulesTest|\w+ConformanceTest)\.java$/;

/** Where the parenthesis that opens `text` closes, past any in a string. */
function closing(text) {
  let depth = 0;
  for (let i = 0; i < text.length; i++) {
    if (text[i] === '"') {
      while (++i < text.length && text[i] !== '"') if (text[i] === "\\") i++;
    } else if (text[i] === "(") {
      depth++;
    } else if (text[i] === ")" && --depth === 0) {
      return i;
    }
  }
  return text.length;
}

/** The name of the class, method or field that the annotations opening `text` stand on, or "" when none can be read. */
function declared(text) {
  let rest = text;
  for (let mark; (mark = /^\s*@[\w.]+\s*/.exec(rest));) {
    rest = rest.slice(mark[0].length);
    if (rest.startsWith("(")) rest = rest.slice(closing(rest) + 1);
  }
  const kept = /^\s*(?:[\w$.<>?,[\]]+\s+)*?(?:class|interface|record|enum)\s+(\w+)|^\s*(?:[\w$.<>?,[\]]+\s+)*?(\w+)\s*[(=]/.exec(rest);
  return kept?.[1] ?? kept?.[2] ?? "";
}

/** Each mark's line, then the name of what it stands on, a NUL between. */
function marked(text, marks) {
  const code = linesOf(text).join("\n");
  return [...code.matchAll(marks)].map(({ index }) => {
    const end = code.indexOf("\n", index);
    return `${code.slice(code.lastIndexOf("\n", index) + 1, end < 0 ? undefined : end)}\0${declared(code.slice(index))}`;
  });
}
const nameOf = (entry) => entry.slice(entry.indexOf("\0") + 1);
// By name, not by count, so a rule dropped beside one added still counts. A rule renamed counts as dropped.
const ruleNames = (text) => marked(text, /^\s*@(?:Arch|Parameterized)?Test\b/gm).map(nameOf);
// By its line too, so another annotation, or another reason given, still counts as it did before names were read.
const disabledNames = (text) => marked(text, /@(?:Disabled|ArchIgnore)/g);
const policy = (text) => [/^## Policy\n[\s\S]*?(?=^## |(?![\s\S]))/m.exec(text)?.[0] ?? ""];

// null when it is no JSON, so that one broken commit is listed and does not stop the audit.
function licenses(text) {
  if (!text) return new Map();
  let lists;
  try {
    lists = JSON.parse(text);
  } catch {
    return null;
  }
  return new Map(Object.entries(lists ?? {}).flatMap(([section, entries]) => {
    if (Array.isArray(entries)) return entries.map((entry) => [`${section}: ${entry}`, ""]);
    return entries && typeof entries === "object" ? Object.entries(entries).map(([k, v]) => [`${section}: ${k}`, JSON.stringify(v)]) : [];
  }));
}

const changed = (before, after) => [...after].filter(([k, v]) => before.get(k) !== v);

const FREEZE_OFF = /^freeze\.[\w.]+=false$/;

const ruleOf = (name) => (name ? { why: `drops its rule ${name}`, item: name } : "drops a rule whose name cannot be read");
const disabling = (name) => (name ? { why: `disables its rule ${name}`, item: name } : "disables a rule whose name cannot be read");
/** A rule test's two ways to lose a rule. */
const ruleTest = (file, approval) => [
  { file, read: ruleNames, approval, loosens: (before, after) => added(after, before).map(ruleOf) },
  { file, read: disabledNames, approval, loosens: (before, after) => added(before, after).map((entry) => disabling(nameOf(entry))) },
];

/**
 * The rules kept as data: which files, how to read one, and what in a change to it loosens the rule. A loosening is its
 * reason, or `{why, item}` with the exact item it loosens. `approval` puts a rule on the operator's list (JF-1555):
 * "item" for one they approve before the work, as the item the ticket names, since it acts as soon as it lands or
 * crosses a trust or license line; "change" for one they approve at landing, having seen the change.
 */
export const DATA_RULES = [
  { file: /^archunit_store\/(?!stored\.rules$)/, read: violations, newWithRule: true,
    loosens: (before, after) => added(before, after).map((line) => `freezes another exception: ${line}`) },
  { file: /^test\/ArchitectureTest\.java$/, read: ungated, approval: "item",
    loosens: (before, after) => (after ? added(before ?? [], after).map((action) => ({ why: `exempts ${action} from the access gate`, item: action }))
      : before ? ["its list of exemptions from the access gate can no longer be read"] : []) },
  { file: /^archunit_store\/stored\.rules$/, read: linesOf,
    loosens: (before, after) => added(after, before).map((line) => `drops or rewords a frozen rule: ${line.slice(0, 120)}`) },
  // Whole lines, since a properties file has more ways to write a pair than key=value. Only a freeze switch is known to be
  // tight at false: archRule.failOnEmptyShould=false passes a rule that matches nothing. Dropping one counts too, as
  // ArchUnit takes a missing allowStoreUpdate as true.
  { file: /^conf\/archunit\.properties$/, read: linesOf,
    loosens: (before, after) => [
      ...added(before, after).filter((line) => !FREEZE_OFF.test(line)).map((line) => `sets ${line}`),
      ...added(after, before).filter((line) => FREEZE_OFF.test(line)).map((line) => `drops ${line}`)] },
  { file: /^gradle\/third-party-licenses\.json$/, read: licenses, approval: "item",
    loosens: (before, after) => (before && after ? changed(before, after).map(([k]) => ({ why: `adds or changes ${k}`, item: k }))
      : ["cannot be compared, as one side of the change is not JSON"]) },
  ...ruleTest(/^test\/CapabilityRulesTest\.java$/, "item"),
  ...ruleTest(/^test\/(?:ArchitectureTest|\w+ConformanceTest)\.java$/),
  { file: /^renovate\.json5$/, read: automerges, approval: "item",
    loosens: (before, after) => added(before, after).map((line) => line.trim())
      .map((line) => ({ why: `turns automerge on, past every check a landing makes: ${line}`, item: line })) },
  { file: /^AGENTS\.md$/, read: policy, approval: "change",
    loosens: (before, after) => added(before, after).map(() => "changes the Policy section") },
];

/** Whether the operator approves a loosening of this file's rule before the work, as the exact item a ticket names. */
export const approvedAsItems = (path) => DATA_RULES.some(({ file, approval }) => approval === "item" && file.test(path));

/**
 * What loosens a rule between two commits, as {path, why}, with the exact `item` where its rule gives one and the
 * `approval` of a rule on the operator's list. `git` runs git in the repository and returns its output.
 */
export function loosened(git, from, to) {
  // Without renames a file moved away counts as deleted, so it is still judged by its old name.
  const entries = git("diff", "--name-status", "--no-renames", "-z", from, to).split("\0");
  const files = [];
  for (let i = 0; i + 1 < entries.length; i += 2) {
    const [status, path] = [entries[i], entries[i + 1]];
    const rules = DATA_RULES.filter(({ file }) => file.test(path));
    const text = (commit, missing) => (rules.length === 0 || status === missing ? "" : git("show", `${commit}:${path}`));
    files.push({ status, path, rules, before: text(from, "A"), after: text(to, "D") });
  }
  // A new list may belong to a new rule, or to a strict one that this change freezes: only another rule test tells.
  const addsRule = files.filter(({ path }) => RULE_TESTS.test(path))
    .reduce((n, { before, after }) => n + ruleNames(after).length - ruleNames(before).length, 0) > 0;
  return files.flatMap(({ status, path, rules, before, after }) => [
    [enforces(path) ?? []].flat().map((why) => ({ path, why })),
    rules.filter(({ newWithRule }) => !(newWithRule && status === "A" && addsRule))
      .flatMap(({ read, loosens, approval }) => loosens(read(before), read(after)).map((found) => (
        { path, ...(typeof found === "string" ? { why: found } : found), ...(approval && { approval }) }))),
  ].flat());
}
