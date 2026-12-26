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
 * Java source as `text`, its Unicode escapes translated, as `code`, its comments and text blocks blanked, and as
 * `masked`, its string and character literals blanked too. A line comment ends at a CR or an LF (JLS 3.4). All three keep
 * every position, so what is found in one is read from another. A comment or a text block can then stand for no
 * annotation, rule or declaration, and a "/*" in a string hides nothing.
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
  return { text, code: code.join(""), masked: masked.join("") };
}

const JAVA_ESCAPES = { b: "\b", s: " ", t: "\t", n: "\n", f: "\f", r: "\r", '"': '"', "'": "'", "\\": "\\" };

/** A Java string literal's value (JLS 3.10.7), or null where it holds an escape Java refuses. */
function javaString(literal) {
  let out = "";
  for (let i = 1; i < literal.length - 1; i++) {
    if (literal[i] !== "\\") {
      out += literal[i];
      continue;
    }
    const escape = literal[++i];
    const octal = /^(?:[0-3][0-7]{0,2}|[4-7][0-7]?)/.exec(literal.slice(i, literal.length - 1))?.[0];
    if (octal) {
      out += String.fromCharCode(parseInt(octal, 8));
      i += octal.length - 1;
    } else if (escape in JAVA_ESCAPES) {
      out += JAVA_ESCAPES[escape];
    } else {
      return null;
    }
  }
  return out;
}

const JAVA_LITERAL = String.raw`"(?:[^"\\\r\n]|\\.)*"`;

/**
 * The names the access gate exempts, each a string's value as Java reads it. null when the list is gone, declared other
 * than once outside comments, or anything but string literals, commas and comments stands between the parentheses of
 * its Set.of, with a ; straight after: no way to tell what it exempts. The parentheses are matched where no string or
 * comment can hold one, so a name such as ");" ends nothing, and a text block, live though blanked here, is unreadable.
 */
function ungated(source) {
  const { text, code, masked } = java(source);
  const declarations = [...masked.matchAll(/(?<![\w$])INTENTIONALLY_UNGATED\s*=(?!=)/g)];
  if (declarations.length !== 1) return null;
  const start = /^INTENTIONALLY_UNGATED\s*=\s*Set\s*\.\s*of\s*\(/.exec(masked.slice(declarations[0].index));
  if (!start) return null;
  const open = declarations[0].index + start[0].length - 1;
  const close = open + closing(masked.slice(open));
  if (masked[close] !== ")" || masked[close + 1] !== ";" || text.slice(open, close).includes('"""')) return null;
  const inside = code.slice(open + 1, close);
  if (!new RegExp(String.raw`^\s*(?:${JAVA_LITERAL}(?:\s*,\s*${JAVA_LITERAL})*)?\s*$`).test(inside)) return null;
  const names = [...inside.matchAll(new RegExp(JAVA_LITERAL, "g"))].map(([literal]) => javaString(literal));
  return names.includes(null) ? null : names;
}

const ESCAPES = { b: "\b", f: "\f", n: "\n", r: "\r", t: "\t", v: "\v", 0: "\0" };

/**
 * The value of a JSON5 text, which takes in JSON and JSONC too, as Renovate reads its files. Throws when it is none.
 * `positions`, if given, gets where each object's keys and each array's elements begin.
 */
function json5(text, positions) {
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
      const at = open === "{" ? new Map() : [];
      positions?.set(out, at);
      for (i++, space(); text[i] !== close; space()) {
        if (open === "[") {
          at.push(i);
          out.push(value());
        } else {
          const start = i;
          const key = /["']/.test(text[i]) ? string() : take(/[$A-Za-z_][$\w]*/y) ?? fail();
          at.set(key, start);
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

// What decides whether, how or when an automerge happens, by Renovate's configuration options: its type, strategy,
// schedule and comment, platform automerge, the status checks it waits for or ignores, the release age it waits out
// (stabilityDays its older name) and the internal checks that hold a branch back, and when its pull request is raised.
const AUTOMERGE_SETTINGS = ["automergeType", "automergeStrategy", "automergeSchedule", "automergeComment", "platformAutomerge",
  "ignoreTests", "requiredStatusChecks", "minimumReleaseAge", "stabilityDays", "internalChecksFilter", "internalChecksAsSuccess",
  "prCreation", "prNotPendingHours", "dependencyDashboardApproval"];

/** JSON with its keys sorted, at every depth, so the same object always reads the same. */
const canonical = (value) => JSON.stringify(value, (_, v) => (v && typeof v === "object" && !Array.isArray(v)
  ? Object.fromEntries(Object.keys(v).sort().map((key) => [key, v[key]])) : v));

/**
 * Each place a Renovate configuration turns automerge on, as `place`, with `at`, where in the text it is written. A place
 * says where it sits: the top level, or the whole object that holds it, such as a package rule, as canonical JSON, so any
 * change to that object is another place. The top level's own settings that decide an automerge go before each, as
 * every package rule takes them in. null when the file is gone or not JSON5, either of which could hand the configuration
 * to another file.
 */
function automergeSites(text, path) {
  if (!text && path === "package.json") return [];
  const positions = new WeakMap();
  let config;
  try {
    config = json5(text, positions);
  } catch {
    return null;
  }
  if (path === "package.json") config = config?.renovate;
  if (!config || typeof config !== "object" || Array.isArray(config)) return [];
  const settings = Object.fromEntries(AUTOMERGE_SETTINGS.filter((key) => key in config).map((key) => [key, config[key]]));
  const top = Object.keys(settings).length > 0 ? `top level ${canonical(settings)}` : "top level";
  const found = [];
  const walk = (node, label) => {
    const where = label === null ? top : `${top === "top level" ? "" : `${top} > `}${label} ${canonical(node)}`;
    for (const [key, value] of Object.entries(node)) {
      const at = positions.get(node)?.get(key);
      if (/automerge$/i.test(key) && value === true) found.push({ place: `${where}: ${key}: true`, at });
      // Renovate's configuration migration turns these legacy values into automerge on.
      else if (key === "automerge" && LEGACY_AUTOMERGE.includes(value)) found.push({ place: `${where}: ${key}: ${JSON.stringify(value)}`, at });
      const listed = Array.isArray(value);
      (listed ? value : [value]).forEach((entry, n) => {
        if (typeof entry === "string" && AUTOMERGE_PRESET.test(entry)) {
          found.push({ place: `${where}: ${key}: ${entry}`, at: listed ? positions.get(value)?.[n] : at });
        } else if (entry && typeof entry === "object" && !Array.isArray(entry)) {
          const inner = !listed || key === "packageRules" ? key : `${key}[${n}]`;
          walk(entry, label === null ? inner : `${label} > ${inner}`);
        }
      });
    }
  };
  walk(config, null);
  return found;
}
const automerges = (text, path) => automergeSites(text, path)?.map(({ place }) => place) ?? null;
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
const lineOf = (entry) => entry.slice(0, entry.indexOf("\0"));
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
const UNGATED_UNREAD = "its list of exemptions from the access gate can no longer be read";
const LICENSES_UNREAD = "can no longer be read, as it is gone or is not JSON";
const RENOVATE_UNREAD = "is gone or is no JSON5, so whether Renovate now automerges cannot be told";
const LICENSES = "gradle/third-party-licenses.json";

const ruleOf = (name) => (name ? { why: `drops its rule ${name}`, item: name } : "drops a rule whose name cannot be read");
const disabling = (entry) => ({ ...(nameOf(entry) ? { why: `disables its rule ${nameOf(entry)}`, item: nameOf(entry) }
  : { why: "disables a rule whose name cannot be read" }), seen: { line: lineOf(entry) } });
/** A rule test's two ways to lose a rule. */
const ruleTest = (file, approval) => [
  { file, read: ruleNames, approval, loosens: (before, after) => added(after, before).map(ruleOf) },
  { file, read: disabledNames, approval, loosens: (before, after) => added(before, after).map(disabling) },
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
      : before ? [UNGATED_UNREAD] : []) },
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
    loosens: (before, after) => (after ? changed(before ?? new Map(), after).map(([k, v]) => ({ why: `adds or changes ${k}`, item: v ? `${k} = ${v}` : k,
      seen: { entry: k } })) : [LICENSES_UNREAD]) },
  // Prose alone, in an entry the rule judges as before: no item for the operator, though the reviewer reads it.
  { file: /^gradle\/third-party-licenses\.json$/, read: licenseProse,
    loosens: (before, after) => [...after].filter(([k, [judged, prose]]) => before.has(k) && before.get(k)[0] === judged && before.get(k)[1] !== prose)
      .map(([k]) => ({ why: `rewords ${k}`, seen: { entry: k } })) },
  // The license lists as thirdPartyNotices opens them: a line that opens them no more could leave them unread.
  { file: /^gradle\/third-party-notices\.gradle\.kts$/, read: licensesOpened, approval: "item",
    loosens: (before, after) => added(after, before).map((line) => ({ why: `no longer opens the license lists by this line: ${line}`, item: line })) },
  ...ruleTest(/^test\/CapabilityRulesTest\.java$/, "item"),
  ...ruleTest(/^test\/(?:ArchitectureTest|\w+ConformanceTest)\.java$/),
  { file: RENOVATE, read: automerges, approval: "item",
    loosens: (before, after) => (after ? added(before ?? [], after).map((place) => ({ why: `turns automerge on, past every check a landing makes: ${place}`, item: place }))
      : [RENOVATE_UNREAD]) },
  { file: /^AGENTS\.md$/, read: policy,
    loosens: (before, after) => added(before, after).map(() => "changes the Policy section") },
];

/** Whether the operator approves a loosening of this file's rule before the work, as the exact item a ticket names. */
export const approvedAsItems = (path) => DATA_RULES.some(({ file, approval }) => approval === "item" && file.test(path));

// ─── Main's line check, kept as a second pass ───

// 714a6de95's readers, by whole lines split at a line feed. The readers above read each file as its own tool does; this
// pass is there so that none of them ever finds less than these did, whatever gap a reader of the format may have.
const mainLines = (text) => text.split("\n").filter((line) => line.trim() && !/^\s*(?:#|\/\/)/.test(line));
const LINE = {
  violations: (text) => mainLines(text).map((line) => line.replace(/:\d+\)/g, ")").replace(/\$\d+/g, "$").replace(/^(\w+ <[^(\s]*)\([^)]*\)/, "$1()")),
  ungated(text) {
    const names = /INTENTIONALLY_UNGATED\s*=\s*Set\.of\(([\s\w".,]*)\);/.exec(text)?.[1];
    return names === undefined || /[^\s,"]/.test(names.replace(/"[^"]*"/g, "")) ? null : [...names.matchAll(/"([^"]+)"/g)].map(([, n]) => n);
  },
  automerges: (text) => mainLines(text).filter((line) => /automerge["']?\s*:\s*true|:automerge(?!Disabled)\w/i.test(line)),
  ruleTests: (text) => mainLines(text).filter((line) => /^\s*@(?:Arch|Parameterized)?Test\b/.test(line)).length,
  disabled: (text) => mainLines(text).filter((line) => /@(?:Disabled|ArchIgnore)/.test(line)),
  licenses(text) {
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
  },
};

/** What 714a6de95's check finds in the changed files: each with its kind, by which the readers' findings account for it. */
function lineFindings(files) {
  const addsRule = files.filter(({ path }) => RULE_TESTS.test(path))
    .reduce((n, { before, after }) => n + LINE.ruleTests(after) - LINE.ruleTests(before), 0) > 0;
  return files.flatMap(({ status, path, before, after }) => {
    const found = [];
    const finding = (kind, why, more = {}) => found.push({ path, kind, why, ...more });
    if (/^archunit_store\/(?!stored\.rules$)/.test(path) && !(status === "A" && addsRule)) {
      for (const line of added(LINE.violations(before), LINE.violations(after))) finding("why", `freezes another exception: ${line}`);
    }
    if (path === "archunit_store/stored.rules") {
      for (const line of added(mainLines(after), mainLines(before))) finding("why", `drops or rewords a frozen rule: ${line.slice(0, 120)}`);
    }
    if (path === "conf/archunit.properties") {
      for (const line of added(mainLines(before), mainLines(after)).filter((l) => !FREEZE_OFF.test(l))) finding("why", `sets ${line}`);
      for (const line of added(mainLines(after), mainLines(before)).filter((l) => FREEZE_OFF.test(l))) finding("why", `drops ${line}`);
    }
    if (path === "test/ArchitectureTest.java") {
      const [then, now] = [LINE.ungated(before), LINE.ungated(after)];
      if (now) for (const action of added(then ?? [], now)) finding("item", `exempts ${action} from the access gate`, { item: action });
      else if (then) finding("unread", UNGATED_UNREAD);
    }
    if (path === LICENSES) {
      const [then, now] = [LINE.licenses(before), LINE.licenses(after)];
      if (then && now) for (const [k] of changed(then, now)) finding("entry", `adds or changes ${k}`, { entry: k });
      else finding("unread", "cannot be compared, as one side of the change is not JSON");
    }
    if (RULE_TESTS.test(path)) {
      const [then, now] = [LINE.ruleTests(before), LINE.ruleTests(after)];
      if (now < then) finding("drops", `drops ${then - now} of its ${then} rules`, { count: then - now });
      for (const line of added(LINE.disabled(before), LINE.disabled(after))) finding("disables", "disables a rule", { line });
    }
    // Main read renovate.json5 alone; package.json's other sections are no configuration, so only its reader reads it.
    if (RENOVATE.test(path) && path !== "package.json") {
      for (const line of added(LINE.automerges(before), LINE.automerges(after))) finding("automerge", "turns automerge on, past every check a landing makes", { line });
    }
    return found;
  });
}

const squeezed = (line) => line.replace(/\s+/g, " ").trim();
const atLine = (text, at) => text.slice(text.lastIndexOf("\n", at) + 1, text.indexOf("\n", at) < 0 ? undefined : text.indexOf("\n", at));

/**
 * The line check's findings that the readers' do not account for, each as a finding of its own: on the operator's list
 * with no item where its rule is on the list, so that only an approval at landing covers it. Each of the readers'
 * findings accounts for one at most, and only for the same thing: an exemption by its action, a license entry by its
 * name, a disabled rule by its line, an automerge by the line its place is written on, dropped rules by their number, and
 * any other by its reason. A file that cannot be read at all accounts for each of its own.
 */
function unaccounted(lineFound, readFound, files) {
  const left = [...readFound];
  const take = (test) => {
    const i = left.findIndex(test);
    return i >= 0 && Boolean(left.splice(i, 1));
  };
  // On the operator's list where the reader of the same rule in that file is.
  const listed = (path, kind) => {
    const reader = { item: "ungated", unread: path === LICENSES ? "licenses" : "ungated", entry: "licenses", drops: "ruleNames",
      disables: "disabledNames", automerge: "automerges" }[kind];
    return DATA_RULES.some(({ file, read, approval }) => approval && read.name === reader && file.test(path));
  };
  const sites = new Map();
  const linesOfPlaces = (path) => {
    if (!sites.has(path)) {
      const { after } = files.find((f) => f.path === path);
      sites.set(path, (automergeSites(after, path) ?? []).map(({ place, at }) => ({ place, line: at === undefined ? undefined : atLine(after, at) })));
    }
    return sites.get(path);
  };
  return lineFound.flatMap((line) => {
    const { path, kind } = line;
    const mine = (f) => f.path === path;
    let short = 0;
    if (kind === "why") short = take((f) => mine(f) && f.why === line.why) ? 0 : 1;
    // An exemption only by the same exemption, or by the list found unreadable, which waits for the operator as it is.
    else if (kind === "item") {
      short = readFound.some((f) => mine(f) && f.why === UNGATED_UNREAD)
        || take((f) => mine(f) && f.item === line.item && f.why.startsWith("exempts ")) ? 0 : 1;
    } else if (kind === "unread") short = take((f) => mine(f) && f.why === (path === LICENSES ? LICENSES_UNREAD : UNGATED_UNREAD)) ? 0 : 1;
    else if (kind === "entry") short = take((f) => mine(f) && f.seen?.entry === line.entry) ? 0 : 1;
    else if (kind === "disables") short = take((f) => mine(f) && f.seen?.line !== undefined && squeezed(f.seen.line) === squeezed(line.line)) ? 0 : 1;
    else if (kind === "drops") short = line.count - [...Array(line.count)].filter(() => take((f) => mine(f) && /^drops (?:its rule|a rule)/.test(f.why))).length;
    else if (kind === "automerge") {
      const unread = readFound.some((f) => mine(f) && f.why === RENOVATE_UNREAD);
      const places = linesOfPlaces(path).filter((site) => site.line === line.line).map((site) => site.place);
      short = unread || take((f) => mine(f) && places.includes(f.item)) ? 0 : 1;
    }
    if (short === 0) return [];
    const what = kind === "drops" ? `drops ${short} of its rules` : line.why;
    return [{ path, why: `by the line check alone, ${what}${line.line ? `: ${squeezed(line.line).slice(0, 160)}` : ""}`,
      ...(listed(path, kind) && { approval: "item" }) }];
  });
}

/**
 * What loosens a rule between two commits, as {path, why}, with the exact `item` where its rule gives one and the
 * `approval` of a rule on the operator's list. `git` runs git in the repository and returns its output. With `readers`
 * false the data rules are read by the line check alone, as a test of that pass.
 */
export function loosened(git, from, to, { readers = true } = {}) {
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
  const read = files.flatMap(({ status, path, rules, before, after }) => [
    [enforces(path) ?? []].flat().map((why) => ({ path, why })),
    (readers ? rules : []).filter(({ newWithRule }) => !(newWithRule && status === "A" && addsRule))
      .flatMap(({ read: reader, loosens, approval }) => loosens(reader(before, path), reader(after, path)).map((found) => (
        { path, ...(typeof found === "string" ? { why: found } : found), ...(approval && { approval }) }))),
  ].flat());
  return [...read, ...unaccounted(lineFindings(files), read, files)].map(({ seen, ...finding }) => finding);
}
