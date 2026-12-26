// Which changes loosen the rules agents work under (JF-1494): any change to a file that enforces one, and only a
// loosening of a rule kept as data. bin/land.mjs lands such a change only once a reviewer it starts itself passes it
// (JF-1541), and a loosening of a data rule on the operator's list only once they approve it (JF-1555); the factory
// (.sandcastle/merge.ts) leaves it to a human.
import { enforces } from "./policy-guard.mjs";

// At any line break, as Java's Properties, Kotlin and ArchUnit's stores each end a line, a lone CR included.
const linesOf = (text) => text.split(/\r\n|[\r\n]/).filter((line) => line.trim() && !/^\s*(?:#|\/\/)/.test(line));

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

const blank = (part) => part.replace(/[^\n]/g, " ");

/**
 * Java source with its Unicode escapes translated, which javac does before it reads a comment or a literal (JLS 3.3), so
 * "// x \u000a" ends its comment there. A backslash after an odd number of others starts none, and what one gives starts
 * no other.
 */
const unicodeEscapes = (text) => text.replace(/(\\+)u+([\da-fA-F]{4})/g, (whole, slashes, hex) =>
  (slashes.length % 2 === 1 ? `${slashes.slice(1)}${String.fromCharCode(parseInt(hex, 16))}` : whole));

/**
 * Java source as `code`, its comments and text blocks blanked, and as `masked`, its string and character literals
 * blanked too. A line comment ends at a CR or an LF (JLS 3.4). Both keep every position, so what is found in the one is read from the other. A comment or a text block
 * can then stand for no annotation, rule or declaration, and a "/*" in a string hides nothing.
 */
function java(source) {
  const text = unicodeEscapes(source);
  const code = [];
  const masked = [];
  const NEXT = /[/"']/g;
  const LINE_END = /[\r\n]/g;
  for (let i = 0; i < text.length;) {
    const start = i;
    const quote = text[i];
    if (text.startsWith("//", i)) {
      LINE_END.lastIndex = i;
      i = LINE_END.exec(text)?.index ?? text.length;
    } else if (text.startsWith("/*", i)) {
      const close = text.indexOf("*/", i + 2);
      i = close < 0 ? text.length : close + 2;
    } else if (text.startsWith('"""', i)) {
      for (i += 3; i < text.length && !text.startsWith('"""', i); i += text[i] === "\\" ? 2 : 1);
      i = Math.min(text.length, i + 3);
    } else if (quote === '"' || quote === "'") {
      for (i++; i < text.length && text[i] !== quote && !/[\r\n]/.test(text[i]); i += text[i] === "\\" ? 2 : 1);
      if (text[i] === quote) i++;
      const literal = text.slice(start, i);
      code.push(literal);
      masked.push(blank(literal));
      continue;
    } else {
      NEXT.lastIndex = i + 1;
      i = NEXT.exec(text)?.index ?? text.length;
      code.push(text.slice(start, i));
      masked.push(text.slice(start, i));
      continue;
    }
    // A comment or a text block.
    code.push(blank(text.slice(start, i)));
    masked.push(blank(text.slice(start, i)));
  }
  return { code: code.join(""), masked: masked.join("") };
}

// null when it is gone, declared other than once outside comments, or no longer written as names in quotes: no way to
// tell what it exempts.
function ungated(text) {
  const { code, masked } = java(text);
  const declarations = [...masked.matchAll(/(?<![\w$])INTENTIONALLY_UNGATED\s*=(?!=)/g)];
  if (declarations.length !== 1) return null;
  const names = /^INTENTIONALLY_UNGATED\s*=\s*Set\.of\(([\s\w".,]*)\);/.exec(code.slice(declarations[0].index))?.[1];
  return names === undefined || /[^\s,"]/.test(names.replace(/"[^"]*"/g, "")) ? null : [...names.matchAll(/"([^"]+)"/g)].map(([, n]) => n);
}

const ESCAPES = { b: "\b", f: "\f", n: "\n", r: "\r", t: "\t", v: "\v", 0: "\0" };

/** The value of a JSON5 text, which takes in JSON and JSONC too, as Renovate reads its files. Throws when it is none. */
function json5(text) {
  let i = 0;
  const fail = () => { throw new SyntaxError(`no JSON5 at ${i}`); };
  const take = (pattern) => {
    pattern.lastIndex = i;
    const found = pattern.exec(text);
    if (found) i = pattern.lastIndex;
    return found?.[0];
  };
  // A line comment ends at any of JSON5's line terminators.
  const space = () => take(/(?:\s|\/\/[^\n\r\u2028\u2029]*|\/\*[\s\S]*?\*\/)*/y);
  const string = () => {
    const quote = text[i++];
    let out = "";
    while (text[i] !== quote) {
      if (i >= text.length || text[i] === "\n") fail();
      if (text[i] !== "\\") {
        out += text[i++];
      } else if (/[\r\n\u2028\u2029]/.test(text[++i])) {
        i += text.startsWith("\r\n", i) ? 2 : 1;
      } else if (text[i] === "x" || text[i] === "u") {
        const digits = text.slice(i + 1, i + (text[i] === "x" ? 3 : 5));
        if (!/^[\da-f]+$/i.test(digits)) fail();
        out += String.fromCharCode(parseInt(digits, 16));
        i += digits.length + 1;
      } else {
        out += ESCAPES[text[i]] ?? text[i];
        i++;
      }
    }
    i++;
    return out;
  };
  const value = () => {
    space();
    const open = text[i];
    if (open === "{" || open === "[") {
      const close = open === "{" ? "}" : "]";
      // No prototype, so a key such as __proto__ is one more key.
      const out = open === "{" ? Object.create(null) : [];
      for (i++, space(); text[i] !== close; space()) {
        if (open === "[") {
          out.push(value());
        } else {
          const key = /["']/.test(text[i]) ? string() : take(/[$A-Za-z_][$\w]*/y) ?? fail();
          space();
          if (text[i++] !== ":") fail();
          out[key] = value();
        }
        space();
        if (text[i] === ",") i++;
        else if (text[i] !== close) fail();
      }
      i++;
      return out;
    }
    if (open === '"' || open === "'") return string();
    const word = take(/(?:true|false|null)(?![$\w])|[+-]?(?:Infinity|NaN|0x[\da-f]+|(?:\d+\.?\d*|\.\d+)(?:e[+-]?\d+)?)/iy) ?? fail();
    return { true: true, false: false, null: null }[word] ?? Number(word);
  };
  const out = value();
  space();
  return i < text.length ? fail() : out;
}

// Renovate reads the first of these it finds, and package.json only for its "renovate" section (its configuration
// options, "Locations for configuration filenames").
const RENOVATE = /^(?:(?:\.github|\.gitlab)\/)?renovate\.json[c5]?$|^\.renovaterc(?:\.json[c5]?)?$|^package\.json$/;
// Set outright, or by one of Renovate's presets such as ":automergeMinor".
const AUTOMERGE_PRESET = /:automerge(?!Disabled)\w/i;
const LEGACY_AUTOMERGE = ["any", "minor", "patch"];

/** What a package rule matches, which is how far its automerge reaches. */
const matching = (rule) => JSON.stringify(Object.fromEntries(Object.entries(rule).filter(([key]) => /^(?:match|exclude)/.test(key))
  .sort(([a], [b]) => a.localeCompare(b))));

/**
 * Each place a Renovate configuration turns automerge on, with where it sits: top level, an object such as
 * lockFileMaintenance, or a package rule by what it matches. null when the file is gone or not JSON5, either of which
 * could hand the configuration to another file.
 */
function automerges(text, path) {
  if (!text && path === "package.json") return [];
  let config;
  try {
    config = json5(text);
  } catch {
    return null;
  }
  if (path === "package.json") config = config?.renovate;
  const found = [];
  const walk = (node, where) => {
    for (const [key, value] of Object.entries(node)) {
      const inner = where === "top level" ? key : `${where} > ${key}`;
      if (/automerge$/i.test(key) && value === true) found.push(`${where}: ${key}: true`);
      // Renovate's configuration migration turns these legacy values into automerge on.
      else if (key === "automerge" && LEGACY_AUTOMERGE.includes(value)) found.push(`${where}: ${key}: ${JSON.stringify(value)}`);
      (Array.isArray(value) ? value : [value]).forEach((entry, n) => {
        if (typeof entry === "string" && AUTOMERGE_PRESET.test(entry)) found.push(`${where}: ${key}: ${entry}`);
        else if (entry && typeof entry === "object" && !Array.isArray(entry)) {
          walk(entry, !Array.isArray(value) ? inner : key === "packageRules" ? `${inner} ${matching(entry)}` : `${inner}[${n}]`);
        }
      });
    }
  };
  if (config && typeof config === "object") walk(config, "top level");
  return found;
}
const RULE_TESTS = /^test\/(?:ArchitectureTest|CapabilityRulesTest|\w+ConformanceTest)\.java$/;

/** Where the parenthesis that opens `text` closes. */
function closing(text) {
  let depth = 0;
  for (let i = 0; i < text.length; i++) {
    if (text[i] === "(") depth++;
    else if (text[i] === ")" && --depth === 0) return i;
  }
  return text.length;
}

// An annotation by its last name, as @org.junit.jupiter.api.Disabled or "@ Disabled" is one too. Read in the masked
// code, where an @ can only begin one, even straight after another, as in @Test@Disabled.
const ANNOTATION = String.raw`@\s*(?:[\w$]+\s*\.\s*)*`;

/**
 * The name of the class, method or field that the annotations opening `text` stand on, past more annotations among its
 * modifiers and its type, or "" when none can be read.
 */
function declared(text) {
  let rest = text;
  for (let step = 0; step < 64; step++) {
    const mark = /^\s*@\s*[\w$]+(?:\s*\.\s*[\w$]+)*\s*/.exec(rest);
    if (mark) {
      rest = rest.slice(mark[0].length);
      if (rest.startsWith("(")) rest = rest.slice(closing(rest) + 1);
      continue;
    }
    const name = /^\s*(?:class|interface|record|enum)\s+([\w$]+)/.exec(rest) ?? /^\s*([\w$]+)\s*[(=]/.exec(rest);
    if (name) return name[1];
    const word = /^\s*[\w$.<>?,[\]]+/.exec(rest);
    if (!word) return "";
    rest = rest.slice(word[0].length);
  }
  return "";
}

/** Each mark in the code, as its line, then the name of what it stands on, a NUL between. */
function marked(text, marks) {
  const { code, masked } = java(text);
  return [...masked.matchAll(marks)].map(({ index }) => {
    const end = code.indexOf("\n", index);
    const line = code.slice(code.lastIndexOf("\n", index) + 1, end < 0 ? undefined : end).replace(/\s+/g, " ").trim();
    return `${line}\0${declared(masked.slice(index))}`;
  });
}
const nameOf = (entry) => entry.slice(entry.indexOf("\0") + 1);
// By name, not by count, so a rule dropped beside one added still counts. A rule renamed counts as dropped.
const ruleNames = (text) => marked(text, new RegExp(`${ANNOTATION}(?:Arch|Parameterized)?Test(?![\\w$])`, "g")).map(nameOf);
// JUnit's conditions switch a rule off as @Disabled does. By its line too, so another such annotation, or another reason,
// on a rule already switched off counts.
const disabledNames = (text) => marked(text, new RegExp(`${ANNOTATION}(?:(?:Disabled|Enabled)[\\w$]*|ArchIgnore(?![\\w$]))`, "g"));
const policy = (text) => [/^## Policy\n[\s\S]*?(?=^## |(?![\s\S]))/m.exec(text)?.[0] ?? ""];

// The fields of an entry that thirdPartyNotices judges by, in each section; the rest is prose it only prints: a note, a
// reason, a source, evidence, a jar's license or notice file. A jar's or a file's name is the one a permissiveLicenses
// record goes by, notBundled keeps a jar's record from counting as stale, a file's licenseFile excuses that license file
// from the check for one no record covers, and open lets a LicenseRef- license count as open. A section not here is
// judged by the whole of each entry.
const RULE_FIELDS = { jars: ["name", "license", "notBundled"], modules: ["license"], js: ["license"], jsAlsoShipped: [],
  files: ["name", "license", "licenseFile"], skills: ["license"], copyleftOutsideBundle: ["names", "usedBy"], permissiveLicenses: ["open"] };

/**
 * Each entry of the license lists, as "section: name", to what the rule judges it by and to its prose, each as JSON; a
 * list's entry has neither. null when the file is gone or no JSON, so that one broken commit is listed and does not stop
 * the audit.
 */
function licenseEntries(text) {
  if (!text) return null;
  let lists;
  try {
    lists = JSON.parse(text);
  } catch {
    return null;
  }
  return new Map(Object.entries(lists ?? {}).flatMap(([section, entries]) => {
    if (Array.isArray(entries)) return entries.map((entry) => [`${section}: ${entry}`, ["", ""]]);
    if (!entries || typeof entries !== "object") return [];
    return Object.entries(entries).map(([name, value]) => {
      if (!(section in RULE_FIELDS)) return [`${section}: ${name}`, [JSON.stringify(value) ?? "", ""]];
      const record = value && typeof value === "object" && !Array.isArray(value) ? value : {};
      const fields = RULE_FIELDS[section];
      const judged = Object.fromEntries(fields.filter((field) => field in record).map((field) => [field, record[field]]));
      const prose = record === value ? Object.fromEntries(Object.entries(record).filter(([field]) => !fields.includes(field))) : value;
      return [`${section}: ${name}`, [Object.keys(judged).length > 0 ? JSON.stringify(judged) : "", JSON.stringify(prose) ?? ""]];
    });
  }));
}
const licenses = (text) => {
  const entries = licenseEntries(text);
  return entries && new Map([...entries].map(([entry, [judged]]) => [entry, judged]));
};
const licenseProse = (text) => licenseEntries(text) ?? new Map();

const changed = (before, after) => [...after].filter(([k, v]) => before.get(k) !== v);
const licensesOpened = (text) => linesOf(text).filter((line) => /\bfile\(\s*"[^"]*third-party-licenses\.json"\s*\)/.test(line)).map((line) => line.trim());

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
 * reason, or `{why, item}` with the exact item it loosens. `approval: "item"` puts a rule on the operator's list
 * (JF-1555): they approve its loosening before the work, as the item the ticket names, since it acts as soon as it
 * lands or crosses a trust or license line.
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
    loosens: (before, after) => (after ? changed(before ?? new Map(), after).map(([k, v]) => ({ why: `adds or changes ${k}`, item: v ? `${k} = ${v}` : k }))
      : ["can no longer be read, as it is gone or is not JSON"]) },
  // Prose alone, in an entry the rule judges as before: no item for the operator, though the reviewer reads it.
  { file: /^gradle\/third-party-licenses\.json$/, read: licenseProse,
    loosens: (before, after) => [...after].filter(([k, [judged, prose]]) => before.has(k) && before.get(k)[0] === judged && before.get(k)[1] !== prose)
      .map(([k]) => `rewords ${k}`) },
  // The license lists as thirdPartyNotices opens them: a line that opens them no more could leave them unread.
  { file: /^gradle\/third-party-notices\.gradle\.kts$/, read: licensesOpened, approval: "item",
    loosens: (before, after) => added(after, before).map((line) => ({ why: `no longer opens the license lists by this line: ${line}`, item: line })) },
  ...ruleTest(/^test\/CapabilityRulesTest\.java$/, "item"),
  ...ruleTest(/^test\/(?:ArchitectureTest|\w+ConformanceTest)\.java$/),
  { file: RENOVATE, read: automerges, approval: "item",
    loosens: (before, after) => (after ? added(before ?? [], after).map((place) => ({ why: `turns automerge on, past every check a landing makes: ${place}`, item: place }))
      : ["is gone or is no JSON5, so whether Renovate now automerges cannot be told"]) },
  { file: /^AGENTS\.md$/, read: policy,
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
      .flatMap(({ read, loosens, approval }) => loosens(read(before, path), read(after, path)).map((found) => (
        { path, ...(typeof found === "string" ? { why: found } : found), ...(approval && { approval }) }))),
  ].flat());
}
