// Which changes loosen the rules agents work under (JF-1494): any change to a file that enforces one, and only a
// loosening of a rule kept as data. bin/land.mjs lands such a change only once a reviewer it starts itself passes it
// (JF-1541), and the factory (.sandcastle/merge.ts) leaves it to a human.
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
const ruleTests = (text) => linesOf(text).filter((line) => /^\s*@(?:Arch|Parameterized)?Test\b/.test(line)).length;
const disabled = (text) => linesOf(text).filter((line) => /@(?:Disabled|ArchIgnore)/.test(line));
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

/** The rules kept as data: which files, how to read one, and what in a change to it loosens the rule. */
export const DATA_RULES = [
  { file: /^archunit_store\/(?!stored\.rules$)/, read: violations, newWithRule: true,
    loosens: (before, after) => added(before, after).map((line) => `freezes another exception: ${line}`) },
  { file: /^test\/ArchitectureTest\.java$/, read: ungated,
    loosens: (before, after) => (after ? added(before ?? [], after).map((action) => `exempts ${action} from the access gate`)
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
  { file: /^gradle\/third-party-licenses\.json$/, read: licenses,
    loosens: (before, after) => (before && after ? changed(before, after).map(([k]) => `adds or changes ${k}`)
      : ["cannot be compared, as one side of the change is not JSON"]) },
  { file: RULE_TESTS, read: ruleTests,
    loosens: (before, after) => (after < before ? [`drops ${before - after} of its ${before} rules`] : []) },
  { file: RULE_TESTS, read: disabled,
    loosens: (before, after) => added(before, after).map(() => "disables a rule") },
  { file: /^renovate\.json5$/, read: automerges,
    loosens: (before, after) => added(before, after).map(() => "turns automerge on, past every check a landing makes") },
  { file: /^AGENTS\.md$/, read: policy,
    loosens: (before, after) => added(before, after).map(() => "changes the Policy section") },
];

/** What loosens a rule between two commits, as {path, why}. `git` runs git in the repository and returns its output. */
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
    .reduce((n, { before, after }) => n + ruleTests(after) - ruleTests(before), 0) > 0;
  return files.flatMap(({ status, path, rules, before, after }) => [
    enforces(path) ?? [],
    rules.filter(({ newWithRule }) => !(newWithRule && status === "A" && addsRule))
      .flatMap(({ read, loosens }) => loosens(read(before), read(after))),
  ].flat(2).map((why) => ({ path, why })));
}
