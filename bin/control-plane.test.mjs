// node --test bin/control-plane.test.mjs
import { deepStrictEqual, strictEqual } from "node:assert";
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { DATA_RULES, approvedAsItems, loosened } from "./control-plane.mjs";
import { ENFORCING, enforces } from "./policy-guard.mjs";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "..");
const TRACKED = execFileSync("git", ["-C", ROOT, "ls-files", "-z"], { encoding: "utf8" }).split("\0").filter(Boolean);

/** What loosens a rule when each path goes from one text to another; null stands for no such file. */
function betweenAll(files) {
  const status = ([before, after]) => (before === null ? "A" : after === null ? "D" : "M");
  const git = (command, revision) => {
    if (command === "diff") return Object.entries(files).map(([path, texts]) => `${status(texts)}\0${path}\0`).join("");
    const [, side, path] = /^(old|new):(.*)$/.exec(revision);
    const text = files[path][side === "old" ? 0 : 1];
    if (typeof text !== "string") throw new Error(`git show ${revision} has no such file`);
    return text;
  };
  return loosened(git, "old", "new");
}
const between = (path, before, after) => betweenAll({ [path]: [before, after] });
/** The same, read by the line check alone, the readers switched off. */
function byLinesAlone(path, before, after) {
  const git = (command, revision) => (command === "diff" ? `${before === null ? "A" : after === null ? "D" : "M"}\0${path}\0`
    : revision.startsWith("old:") ? before : after);
  return loosened(git, "old", "new", { readers: false });
}
const whys = (...args) => between(...args).map(({ why }) => why);

const matchingNothing = (entries, matches) => entries.filter((entry) => !TRACKED.some((path) => matches(entry, path)));

test("every listed file is tracked, so a renamed one cannot drop out unnoticed", () => {
  const names = (entry, path) => path === entry || (/[/-]$/.test(entry) && path.startsWith(entry));
  deepStrictEqual(matchingNothing(["bin/no-such-guard.mjs"], names), ["bin/no-such-guard.mjs"]);
  deepStrictEqual(matchingNothing(Object.values(ENFORCING).flat(), names), []);
  for (const entry of Object.values(ENFORCING).flat().filter((e) => !/[/-]$/.test(e))) strictEqual(typeof enforces(entry), "string", entry);
  deepStrictEqual(matchingNothing(DATA_RULES.map(({ file }) => file), (file, path) => file.test(path)), []);
});

test("each rule kept as data still reads something of its file as it stands, so a renamed list cannot empty it", () => {
  for (const { file, read } of DATA_RULES) {
    // These watch for what no file holds today: automerge turned on, and a disabled rule.
    if (["automerges", "disabledNames"].includes(read.name)) continue;
    const held = TRACKED.filter((path) => file.test(path)).map((path) => read(readFileSync(join(ROOT, path), "utf8"), path));
    strictEqual(held.some((all) => (typeof all === "number" ? all > 0 : [...all].some((entry) => entry !== ""))), true, String(file));
  }
  // It turns automerge on nowhere, and that it can be read at all is what keeps each edit of it off the operator's list.
  const renovate = DATA_RULES.find(({ read }) => read.name === "automerges");
  deepStrictEqual(TRACKED.filter((path) => renovate.file.test(path)).map((path) => [path, renovate.read(readFileSync(join(ROOT, path), "utf8"), path)]),
    [["renovate.json5", []]]);
});

test("any change to a file that enforces a rule counts, its removal included, and its test's does not", () => {
  deepStrictEqual(between("bin/policy-guard.mjs", "a", "b"), [{ path: "bin/policy-guard.mjs", why: "the policy guard" }]);
  deepStrictEqual(whys(".githooks/pre-push", "a", null), ["a git hook"]);
  deepStrictEqual(whys("bin/candidate-new.mjs", null, "a"), ["a release check"]);
  const notices = "gradle/third-party-notices.gradle.kts";
  deepStrictEqual(between(notices, "val a = 1\n", "val a = 2\n"), [{ path: notices, why: "the license check" }]);
  // Its line that opens the license lists is matched by the data rule as well, as an item on the operator's list.
  const opens = 'val overridesIn = layout.projectDirectory.file("gradle/third-party-licenses.json").asFile';
  deepStrictEqual(between(notices, `${opens}\n`, "val overridesIn = file(path)\n"), [{ path: notices, why: "the license check" },
    { path: notices, why: `no longer opens the license lists by this line: ${opens}`, item: opens, approval: "item" }]);
  for (const path of ["bin/policy-guard.test.mjs", "bin/candidate-vouch.test.mjs", "app/models/Agent.java", "Jenkinsfile.renovate"]) {
    deepStrictEqual(whys(path, "a", "b"), [], path);
  }
});

test("a frozen allowlist: another line counts; a removed, moved or renumbered one does not", () => {
  const store = "archunit_store/shell-process-spawners";
  const one = "Method <a.A.x()> calls <B> in (A.java:10)";
  const lambda = "Method <a.A.lambda$x$3()> calls <B> in (A.java:10)";
  const two = "Method <c.C.y()> calls <B> in (C.java:4)";
  deepStrictEqual(whys(store, one, `${one}\n${two}\n`), ["freezes another exception: Method <c.C.y()> calls <B> in (C.java)"]);
  deepStrictEqual(whys(store, one, `${one}\n${one}\n`), ["freezes another exception: Method <a.A.x()> calls <B> in (A.java)"]);
  deepStrictEqual(whys(store, `${one}\n${two}`, two), []);
  deepStrictEqual(whys(store, `${one}\n${lambda}`, `${lambda.replace("$3", "$4")}\n${one.replace(":10", ":99")}`), []);
  deepStrictEqual(whys(store, one, null), []);
  deepStrictEqual(whys(store, "", one).length, 1);
});

test("a frozen allowlist: a listed method's new parameters are no new exception, and an overload beside it is one", () => {
  const store = "archunit_store/shell-process-spawners";
  for (const [before, after] of [["Method <a.A.x()>", "Method <a.A.x(java.util.List, long)>"], ["Constructor <a.A.<init>(int)>", "Constructor <a.A.<init>()>"]]) {
    const line = (origin) => `${origin} calls method <b.B.of([Ljava.lang.String;)> in (A.java:10)`;
    deepStrictEqual(whys(store, line(before), line(after)), []);
    strictEqual(whys(store, line(before), `${line(before)}\n${line(after)}`).length, 1);
    strictEqual(whys(store, line(before), line(after).replace("b.B.of(", "b.B.other(")).length, 1);
    strictEqual(whys(store, line(before), line(after).replace("[Ljava.lang.String;", "int")).length, 1);
  }
});

test("a new frozen allowlist loosens nothing only when a new rule comes with it", () => {
  const list = "archunit_store/new-rule";
  const one = "Method <a.A.x()> calls <B> in (A.java:10)";
  const added = [{ path: list, why: "freezes another exception: Method <a.A.x()> calls <B> in (A.java)" }];
  const rule = (body) => `@Test\nvoid rule() { ${body} }\n`;
  const [strict, frozen] = [rule("rule.check(app)"), rule('frozen(rule, "new-rule").check(app)')];
  const path = "test/ArchitectureTest.java";
  // With the access gate's list, as ArchitectureTest holds it, so that only the rules differ.
  const gate = 'Set<String> INTENTIONALLY_UNGATED = Set.of("A.a");\n';
  deepStrictEqual(betweenAll({ [list]: [null, one], [path]: [gate + strict, gate + strict + frozen] }), []);
  deepStrictEqual(betweenAll({ [list]: [null, one], "test/NewConformanceTest.java": [null, frozen] }), []);

  deepStrictEqual(betweenAll({ [list]: [null, one] }), added);
  deepStrictEqual(betweenAll({ [list]: [null, one], [path]: [gate + strict, gate + frozen] }), added);
  deepStrictEqual(betweenAll({ [list]: [null, one], "test/AgentServiceTest.java": [null, strict] }), added);
  deepStrictEqual(betweenAll({ [list]: [null, one], "test/AConformanceTest.java": [strict, null], "test/BConformanceTest.java": [null, frozen] })
    .filter((change) => change.path === list), added);
});

test("the frozen rules: one dropped or reworded counts, and another one frozen does not", () => {
  const path = "archunit_store/stored.rules";
  deepStrictEqual(whys(path, "#a\nx=y", "#b\nx=y\nz=w"), []);
  deepStrictEqual(whys(path, "x=y\nz=w", "x=y"), ["drops or rewords a frozen rule: z=w"]);
  deepStrictEqual(whys(path, "x=y", "x\\ too=y"), ["drops or rewords a frozen rule: x=y"]);
});

test("the access gate's exemptions: another action counts; a removed one and any other edit do not", () => {
  const set = (...actions) => `int x = 1;\nSet<String> INTENTIONALLY_UNGATED = Set.of(${actions.map((a) => `"${a}"`).join(",\n")});\nString y = "z";`;
  const path = "test/ArchitectureTest.java";
  deepStrictEqual(between(path, set("A.a"), set("A.a", "B.b")), [{ path, why: "exempts B.b from the access gate", item: "B.b", approval: "item" }]);
  deepStrictEqual(whys(path, set("A.a", "B.b"), set("A.a")), []);
  deepStrictEqual(whys(path, set("A.a"), `${set("A.a")}\nString more = "text";`), []);
  const unreadable = ["its list of exemptions from the access gate can no longer be read"];
  for (const after of [null, "class ArchitectureTest {}", set("A.a").replace('"A.a"', '"A.a", OTHERS'), set("A.a").replace("Set.of", "names")]) {
    deepStrictEqual(whys(path, set("A.a"), after), unreadable, String(after));
  }
  deepStrictEqual(between(path, set("A.a"), null), [{ path, why: unreadable[0], approval: "item" }]);
  deepStrictEqual(whys(path, set("A.a"), set()), []);
});

test("ArchUnit's switches: one turned on, or a false one dropped, counts; one turned off does not", () => {
  const path = "conf/archunit.properties";
  const store = "freeze.store.default.allowStoreUpdate";
  deepStrictEqual(whys(path, `${store}=false`, `# why\n${store}=true`), [`sets ${store}=true`, `drops ${store}=false`]);
  deepStrictEqual(whys(path, `${store}=false`, ""), [`drops ${store}=false`]);
  deepStrictEqual(whys(path, "", "freeze.refreeze = true"), ["sets freeze.refreeze = true"]);
  for (const line of ["freeze.refreeze:true", "freeze.refreeze true", "freeze.refreeze"]) {
    deepStrictEqual(whys(path, "", line), [`sets ${line}`]);
  }
  deepStrictEqual(whys(path, `${store}=true`, `${store}=false`), []);
  // At false this one lets a rule that matches nothing pass.
  deepStrictEqual(whys(path, "", "archRule.failOnEmptyShould=false"), ["sets archRule.failOnEmptyShould=false"]);
  deepStrictEqual(whys(path, "archRule.failOnEmptyShould=false", ""), []);
});

test("the license lists: an added or changed entry counts; a removed one and the comment do not", () => {
  const path = "gradle/third-party-licenses.json";
  const lists = (value) => JSON.stringify({ comment: "x", ...value });
  deepStrictEqual(between(path, lists({ jars: { a: { license: "MIT" } } }), lists({ jars: { a: { license: "GPL" }, b: {} }, ownSkillAuthors: ["main"] })),
    [["jars: a", 'jars: a = {"license":"GPL"}'], ["jars: b", "jars: b"], ["ownSkillAuthors: main", "ownSkillAuthors: main"]]
      .map(([entry, item]) => ({ path, why: `adds or changes ${entry}`, item, approval: "item" })));
  deepStrictEqual(whys(path, lists({ jars: { a: {} } }), JSON.stringify({ comment: "y", jars: {} })), []);
  deepStrictEqual(whys(path, lists({ jars: { a: {} } }), lists({ jars: null })), []);
  deepStrictEqual(between(path, lists({}), "{"), [{ path, why: "can no longer be read, as it is gone or is not JSON", approval: "item" }]);
  // Where the file could not be read before the change, each of its entries is new.
  // Main's line check could not compare them, which the operator answers for at landing.
  deepStrictEqual(whys(path, "{", lists({ jars: { a: {} } })), ["adds or changes jars: a",
    "by the line check alone, cannot be compared, as one side of the change is not JSON"]);
  deepStrictEqual(whys(path, null, lists({ jars: { a: {} } })), ["adds or changes jars: a"]);
});

const LICENSES = "gradle/third-party-licenses.json";
const licenseItems = (before, after) => between(LICENSES, before === null ? null : JSON.stringify(before), JSON.stringify(after))
  .map(({ item, why, approval }) => (approval ? item : `not listed: ${why}`));

test("a new license entry's item holds only the fields the rule judges it by, in each section", () => {
  const prose = { source: "https://example.com", note: "n", licenseFile: "LICENSE", noticeFile: "NOTICE", copyright: ["c"], licenseEntry: "e" };
  deepStrictEqual(licenseItems({}, {
    jars: { "a-*.jar": { name: "A", license: "MIT", notBundled: true, ...prose } },
    modules: { "g:a": { license: ["MIT", "Apache-2.0"], ...prose } },
    js: { pkg: { license: "ISC", ...prose } },
    jsAlsoShipped: { tailwindcss: "A dev dependency, compiled into the stylesheet." },
    files: { "x/y.js": { name: "Y", license: "BSD-3-Clause", ...prose } },
    skills: { s: { license: "MIT-0", ...prose } },
    copyleftOutsideBundle: { c: { names: ["FFmpeg*"], usedBy: ["the video sidecar"], reason: "It runs as a process of its own." } },
    permissiveLicenses: { "Vendor SDK": "Its license grants use and shipping.", "Open SDK": { evidence: "e", open: true } },
    ownSkillAuthors: ["main"],
    newSection: { k: "a value it may come to judge by" },
  }), ['jars: a-*.jar = {"name":"A","license":"MIT","notBundled":true}', 'modules: g:a = {"license":["MIT","Apache-2.0"]}',
    'js: pkg = {"license":"ISC"}', "jsAlsoShipped: tailwindcss", 'files: x/y.js = {"name":"Y","license":"BSD-3-Clause","licenseFile":"LICENSE"}',
    'skills: s = {"license":"MIT-0"}', 'copyleftOutsideBundle: c = {"names":["FFmpeg*"],"usedBy":["the video sidecar"]}',
    "permissiveLicenses: Vendor SDK", 'permissiveLicenses: Open SDK = {"open":true}', "ownSkillAuthors: main",
    'newSection: k = "a value it may come to judge by"']);
});

test("prose added to or changed in a license entry the rule judges as before is no item, though the reviewer still reads it", () => {
  const lists = (modules, more = {}) => ({ comment: "x", modules: { "g:a": { license: "MIT", ...modules } }, ...more });
  deepStrictEqual(licenseItems(lists({}), lists({ note: "added", source: "https://example.com" })), ["not listed: rewords modules: g:a"]);
  deepStrictEqual(licenseItems(lists({ note: "a" }), lists({ note: "b" })), ["not listed: rewords modules: g:a"]);
  deepStrictEqual(licenseItems(lists({}, { jsAlsoShipped: { t: "one note" } }), lists({}, { jsAlsoShipped: { t: "another" } })),
    ["not listed: rewords jsAlsoShipped: t"]);
  deepStrictEqual(licenseItems(lists({}, { copyleftOutsideBundle: { c: { names: ["x"], reason: "a" } } }),
    lists({}, { copyleftOutsideBundle: { c: { names: ["x"], reason: "b" } } })), ["not listed: rewords copyleftOutsideBundle: c"]);
  deepStrictEqual(licenseItems(lists({}, { permissiveLicenses: { p: "evidence" } }), lists({}, { permissiveLicenses: { p: "other evidence" } })),
    ["not listed: rewords permissiveLicenses: p"]);
  deepStrictEqual(licenseItems(lists({}), { ...lists({}), comment: "y" }), []);
});

test("a files entry's licenseFile, which excuses that license file from the check for one no record covers, is in its item", () => {
  const wrapper = (more) => ({ files: { "gradle/wrapper/gradle-wrapper.jar": { name: "Gradle Wrapper", license: "Apache-2.0", source: "s", ...more } } });
  const item = (file) => 'files: gradle/wrapper/gradle-wrapper.jar = {"name":"Gradle Wrapper","license":"Apache-2.0","licenseFile":"' + file + '"}';
  deepStrictEqual(between(LICENSES, JSON.stringify(wrapper({})), JSON.stringify(wrapper({ licenseFile: "vendor/gpl-thing/COPYING" }))),
    [{ path: LICENSES, why: "adds or changes files: gradle/wrapper/gradle-wrapper.jar", item: item("vendor/gpl-thing/COPYING"), approval: "item" }]);
  deepStrictEqual(licenseItems(wrapper({ licenseFile: "LICENSE" }), wrapper({ licenseFile: "vendor/other/COPYING" })), [item("vendor/other/COPYING")]);
  // A jar's license file is only printed, so it stays prose.
  deepStrictEqual(licenseItems({ jars: { j: { license: "MIT" } } }, { jars: { j: { license: "MIT", licenseFile: "LICENSE" } } }), ["not listed: rewords jars: j"]);
});

test("a changed license id, a name or a use added, open set, or a jar taken out of the bundle is a new item", () => {
  const entry = (section, value) => ({ [section]: { k: value } });
  for (const [section, before, after, item] of [
    ["modules", { license: "MIT", note: "a" }, { license: "LicenseRef-x", note: "b" }, 'modules: k = {"license":"LicenseRef-x"}'],
    ["copyleftOutsideBundle", { names: ["x"], usedBy: ["a"], reason: "r" }, { names: ["x", "y"], usedBy: ["a"], reason: "r" },
      'copyleftOutsideBundle: k = {"names":["x","y"],"usedBy":["a"]}'],
    ["copyleftOutsideBundle", { names: ["x"], usedBy: ["a"], reason: "r" }, { names: ["x"], usedBy: ["a", "b"], reason: "r" },
      'copyleftOutsideBundle: k = {"names":["x"],"usedBy":["a","b"]}'],
    ["permissiveLicenses", { evidence: "e" }, { evidence: "e", open: true }, 'permissiveLicenses: k = {"open":true}'],
    ["jars", { name: "A", license: "MIT" }, { name: "A", license: "MIT", notBundled: true }, 'jars: k = {"name":"A","license":"MIT","notBundled":true}'],
    ["jars", { name: "A", license: "MIT" }, { name: "Vendor SDK", license: "MIT" }, 'jars: k = {"name":"Vendor SDK","license":"MIT"}']]) {
    deepStrictEqual(licenseItems(entry(section, before), entry(section, after)), [item], `${section} ${JSON.stringify(after)}`);
  }
});

test("the license lists gone or moved can no longer be read, and nor can a file that is no JSON", () => {
  const path = "gradle/third-party-licenses.json";
  const lists = JSON.stringify({ modules: { a: { license: "MIT" } } });
  const gone = { path, why: "can no longer be read, as it is gone or is not JSON", approval: "item" };
  deepStrictEqual(between(path, lists, null), [gone]);
  deepStrictEqual(betweenAll({ [path]: [lists, null], "gradle/licenses.json": [null, lists] }), [gone]);
});

test("the notices script: any change is the license check's, and a line that opens the license lists, dropped or changed, is an item too", () => {
  const path = "gradle/third-party-notices.gradle.kts";
  const opens = 'val overridesIn = layout.projectDirectory.file("gradle/third-party-licenses.json").asFile';
  const script = (line, message = "x") => `// What gradle/third-party-licenses.json records.\n${line}\nthrow GradleException("gradle/third-party-licenses.json: ${message}")\n`;
  const check = { path, why: "the license check" };
  const found = { path, why: `no longer opens the license lists by this line: ${opens}`, item: opens, approval: "item" };
  deepStrictEqual(between(path, script(opens), script(opens.replace("third-party-licenses", "other-licenses"))), [check, found]);
  deepStrictEqual(between(path, script(opens), script("val overridesIn = layout.projectDirectory.file(path).asFile")), [check, found]);
  deepStrictEqual(between(path, script(opens), null), [check, found]);
  deepStrictEqual(between(path, script(opens), script(`  ${opens}`, "y").replace("What", "Which")), [check]);
});

test("a rule's test removed counts by its name, its whole file's included, and one added or moved within it does not", () => {
  const path = "test/WallClockConformanceTest.java";
  const [one, two] = ["  @Test\n  void one() {}\n", "  @ParameterizedTest\n  void two() {}\n"];
  deepStrictEqual(between(path, one + two, one), [{ path, why: "drops its rule two", item: "two" }]);
  deepStrictEqual(whys(path, one + two, null), ["drops its rule one", "drops its rule two"]);
  deepStrictEqual(whys(path, one, one + two), []);
  deepStrictEqual(whys(path, one + two, two + one), []);
  deepStrictEqual(whys("test/AgentServiceTest.java", one, null), []);
});

test("a rule's test dropped beside one added, or renamed, counts as dropped", () => {
  const path = "test/WallClockConformanceTest.java";
  const rule = (name) => `  @Test\n  void ${name}() {}\n`;
  deepStrictEqual(whys(path, rule("one") + rule("two"), rule("one") + rule("three")), ["drops its rule two"]);
  deepStrictEqual(whys(path, rule("one"), rule("first")), ["drops its rule one"]);
  deepStrictEqual(whys(path, rule("one") + rule("one"), rule("one")), ["drops its rule one"]);
});

test("a rule's name is read past the annotations above it, whatever their arguments, and one that cannot be read still counts", () => {
  const path = "test/CapabilityRulesTest.java";
  for (const [rule, name] of [["@Test void inline() {}", "inline"], ['@ParameterizedTest(name = "{0} (a")\n@MethodSource("x")\npublic void each(String s) {}', "each"],
    ["@ArchTest\nstatic final ArchRule frozen = noClasses();", "frozen"], ["@Test\n@Timeout(\n  value = 5)\nList<String> listed() {}", "listed"],
    ["@Test\n// void notThis() {}\nvoid this_() {}", "this_"]]) {
    deepStrictEqual(between(path, rule, ""), [{ path, why: `drops its rule ${name}`, item: name, approval: "item" }], rule);
  }
  deepStrictEqual(between(path, "@Test\n", ""), [{ path, why: "drops a rule whose name cannot be read", approval: "item" }]);
});

test("a rule disabled counts by its name, and one enabled again does not", () => {
  const rule = "@Test\nvoid rule() {}";
  for (const path of ["test/ArchitectureTest.java", "test/CapabilityRulesTest.java", "test/WallClockConformanceTest.java"]) {
    strictEqual(whys(path, rule, `@Disabled("later")\n${rule}`).includes("disables its rule rule"), true, path);
    strictEqual(whys(path, `@Disabled\n${rule}`, rule).includes("disables its rule rule"), false, path);
    for (const other of ["@DisabledOnOs(OS.MAC)", "@DisabledIfEnvironmentVariable(\n  named = \"CI\")", "@ArchIgnore"]) {
      strictEqual(whys(path, rule, `${other}\n${rule}`).includes("disables its rule rule"), true, other);
    }
  }
  // A rule already switched off, given another reason or another annotation, counts.
  deepStrictEqual(whys("test/WallClockConformanceTest.java", `@Disabled("a")\n${rule}`, `@Disabled("b")\n${rule}`), ["disables its rule rule"]);
  deepStrictEqual(whys("test/WallClockConformanceTest.java", `@Disabled\n${rule}`, `@Disabled\n@ArchIgnore\n${rule}`), ["disables its rule rule"]);
  const other = "@Test\nvoid other() {}";
  // The same annotation line on another rule is another rule disabled.
  deepStrictEqual(whys("test/WallClockConformanceTest.java", `@Disabled\n${rule}\n${other}`, `${rule}\n@Disabled\n${other}`), ["disables its rule other"]);
  deepStrictEqual(whys("test/WallClockConformanceTest.java", rule, `@Disabled\nclass WallClockConformanceTest {\n${rule}\n}`),
    ["disables its rule WallClockConformanceTest"]);
  deepStrictEqual(whys("test/AgentServiceTest.java", rule, `@Disabled\n${rule}`), []);
});

test("a rule switched off by any of JUnit's conditions or ArchUnit's ignore counts, its annotation named in full or spaced", () => {
  const path = "test/CapabilityRulesTest.java";
  const rule = (off) => `class CapabilityRulesTest {\n  ${off}\n  @Test\n  void x() { check(); }\n}\n`;
  for (const off of ["@org.junit.jupiter.api.Disabled", "@ Disabled", "@org . junit . jupiter . api . Disabled", "@EnabledOnOs(OS.LINUX)",
    '@EnabledIf("never")', '@DisabledIfSystemProperty(named = "a", matches = "b")', "@org.junit.jupiter.api.condition.EnabledOnJre(JRE.JAVA_8)",
    "@ArchIgnore", "@com.tngtech.archunit.junit.ArchIgnore(reason = \"(later\")"]) {
    deepStrictEqual(between(path, rule(""), rule(off)), [{ path, why: "disables its rule x", item: "x", approval: "item" }], off);
  }
  deepStrictEqual(whys(path, "@Test\nvoid x() {}", "@Test\npublic @Disabled void x() {}"), ["disables its rule x"]);
  // The line check reads @ArchIgnored and a block comment's @Disabled as a rule switched off, for the operator to answer.
  for (const [other, line] of [['@DisplayName("x")'], ['@Tag("Enabled")'], ["@ArchIgnored", "@ArchIgnored"], ["// @Disabled"],
    ["/* @Disabled */", "/* @Disabled */"]]) {
    deepStrictEqual(whys(path, rule(""), rule(other)), line ? [`by the line check alone, disables a rule: ${line}`] : [], other);
  }
});

test("a rule written in a comment or a text block stands for none, and a comment's mark in a string hides none", () => {
  const path = "test/CapabilityRulesTest.java";
  const rule = (name) => `  @Test\n  void ${name}() { check(); }\n`;
  const file = (...parts) => `class CapabilityRulesTest {\n${parts.join("")}}\n`;
  for (const decoy of [`  /*\n${rule("x")}  */\n`, `  /** ${rule("x")} */\n`, `  String text = """\n${rule("x")}  """;\n`, `  // @Test void x() {}\n`]) {
    deepStrictEqual(whys(path, file(rule("x"), rule("y")), file(decoy, rule("y"))), ["drops its rule x"], decoy);
  }
  // Had "/*" opened a comment, it would have hidden x on both sides.
  deepStrictEqual(whys(path, file('  String a = "/api/*";\n', rule("x"), '  String b = "*/";\n', rule("y")),
    file('  String a = "/api/*";\n', '  String b = "*/";\n', rule("y"))), ["drops its rule x"]);
  deepStrictEqual(whys(path, file("  char c = '\"';\n", rule("x")), file("  char c = '\"';\n")), ["drops its rule x"]);
});

test("the access gate's exemptions are read from their one declaration outside comments, or not at all", () => {
  const path = "test/ArchitectureTest.java";
  const gate = (names, before = "", after = "") => `class ArchitectureTest {\n${before}  private static final Set<String> INTENTIONALLY_UNGATED = Set.of(${names});\n${after}}\n`;
  const added = [{ path, why: "exempts B.b from the access gate", item: "B.b", approval: "item" }];
  for (const decoy of ['  // INTENTIONALLY_UNGATED = Set.of("A.a");\n', '  /* INTENTIONALLY_UNGATED = Set.of("A.a"); */\n',
    '  String s = """\n  INTENTIONALLY_UNGATED = Set.of("A.a");\n  """;\n', '  String s = "INTENTIONALLY_UNGATED = Set.of(\\"A.a\\");";\n']) {
    deepStrictEqual(between(path, gate('"A.a"'), gate('"A.a", "B.b"', decoy)), added, decoy);
  }
  const unreadByLines = { path, why: "by the line check alone, its list of exemptions from the access gate can no longer be read", approval: "item" };
  deepStrictEqual(between(path, gate('"A.a"'), gate('"A.a", /* "C.c" */ "B.b"')), [...added, unreadByLines]);
  deepStrictEqual(between(path, gate('"A.a"'), gate('"A.a", "B.b"', "", "  boolean none = INTENTIONALLY_UNGATED == null;\n")), added);
  const unread = [{ path, why: "its list of exemptions from the access gate can no longer be read", approval: "item" }];
  // The line check reads the first declaration, here the static block's, which the list found unreadable accounts for.
  deepStrictEqual(between(path, gate('"A.a"'), gate('"A.a"', '  static { INTENTIONALLY_UNGATED = Set.of("B.b"); }\n')), unread);
});

test("Java is read as javac reads it: Unicode escapes first, and a line comment ended by a CR as by an LF", () => {
  const path = "test/ArchitectureTest.java";
  const gate = (names) => `class ArchitectureTest {\n  private static final Set<String> INTENTIONALLY_UNGATED = Set.of(${names}\n  );\n}\n`;
  const added = [{ path, why: "exempts B.b from the access gate", item: "B.b", approval: "item" }];
  // Main's line check reads none of these lists, which the operator answers for at landing.
  const unreadByLines = { path, why: "by the line check alone, its list of exemptions from the access gate can no longer be read", approval: "item" };
  for (const [form, names] of [["an escaped line feed", '"A.a", // x \\u000a "B.b"'], ["an escaped line feed with more u's", '"A.a", // x \\uuu000A "B.b"'],
    ["a lone CR", '"A.a", // x\r"B.b"'], ["a CRLF", '"A.a", // x\r\n"B.b"'], ["an escaped quote and name", '"A.a", \\u0022B.b\\u0022']]) {
    deepStrictEqual(between(path, gate('"A.a"'), gate(names)), [...added, unreadByLines], form);
  }
  // After an odd number of backslashes one starts no escape: the line feed stays words in the comment, and the list,
  // ending in a comma, is no Java.
  deepStrictEqual(between(path, gate('"A.a"'), gate('"A.a", // x \\\\u000a "B.b"')),
    [{ path, why: "its list of exemptions from the access gate can no longer be read", approval: "item" }]);
  const rule = (before) => `class CapabilityRulesTest {\n  ${before}\n  @Test\n  void x() { check(); }\n}\n`;
  // The line check reads the comment into the line, so it accounts for the rule switched off only where none is.
  for (const [before, line] of [["int a; // note\r@Disabled", "int a; // note @Disabled"], ["int a; // note \\u000d @Disabled",
    "int a; // note \\u000d @Disabled"], ["String s = \"a\r@Disabled"]]) {
    deepStrictEqual(whys("test/CapabilityRulesTest.java", rule("int a;"), rule(before)),
      ["disables its rule x", ...(line ? [`by the line check alone, disables a rule: ${line}`] : [])], JSON.stringify(before));
  }
});

test("an annotation straight after another counts, so @Test@Disabled switches a rule off and @Disabled@Test drops none", () => {
  const path = "test/CapabilityRulesTest.java";
  const rule = (annotations) => `class CapabilityRulesTest {\n  ${annotations}\n  void x() { check(); }\n}\n`;
  const off = { path, why: "disables its rule x", item: "x", approval: "item" };
  for (const annotations of ["@Test@Disabled", "@Test@org.junit.jupiter.api.Disabled", "@Test\\u0040Disabled", "@Test @Timeout(5)@Disabled"]) {
    deepStrictEqual(between(path, rule("@Test"), rule(annotations)), [off], annotations);
  }
  // The line check counts a rule only on a line that begins with @Test, so it finds one dropped, for the operator to answer.
  for (const annotations of ["@Disabled@Test", "@ArchIgnore@Test"]) {
    deepStrictEqual(between(path, rule("@Test"), rule(annotations)),
      [off, { path, why: "by the line check alone, drops 1 of its rules", approval: "item" }], annotations);
  }
});

test("a comment never closed reads as running to the end of the file, which hides what comes after it, and the read ends", () => {
  const cases = [["test/CapabilityRulesTest.java", "class CapabilityRulesTest {\n  @Test\n  void x() {}\n}\n",
    "class CapabilityRulesTest {\n  /* never closed\n  @Test\n  void x() {}\n}\n"],
  ["test/ArchitectureTest.java", 'class A {\n  Set<String> INTENTIONALLY_UNGATED = Set.of("A.a");\n}\n',
    'class A {\n  /* never closed\n  Set<String> INTENTIONALLY_UNGATED = Set.of("A.a");\n}\n'],
  ["renovate.json5", "{}", "{ /* never closed\n  automerge: false }"]];
  // In a process of its own and on a clock, since a reader that never ends blocks this one, where no test timeout reaches.
  const read = `import { loosened } from ${JSON.stringify(new URL("control-plane.mjs", import.meta.url).href)};
    const [path, before, after] = JSON.parse(process.argv[1]);
    const git = (command, revision) => (command === "diff" ? \`M\\0\${path}\\0\` : revision.startsWith("old:") ? before : after);
    process.stdout.write(JSON.stringify(loosened(git, "old", "new").map(({ why }) => why)));`;
  const whysOf = (pair) => JSON.parse(execFileSync(process.execPath, ["--input-type=module", "-e", read, JSON.stringify(pair)],
    { encoding: "utf8", timeout: 20_000 }));
  deepStrictEqual(cases.map(whysOf), [["drops its rule x"], ["its list of exemptions from the access gate can no longer be read"],
    ["is gone or is no JSON5, so whether Renovate now automerges cannot be told"]]);
});

test("a text block among the access gate's exemptions makes the list unreadable, as its name is live in Java", () => {
  const path = "test/ArchitectureTest.java";
  const gate = (names) => `class ArchitectureTest {\n  private static final Set<String> INTENTIONALLY_UNGATED = Set.of(${names});\n}\n`;
  const blocked = gate('"controllers.ApiController.status", """\n    controllers.X.y"""');
  // The line check reads the block's text as a name, which the list found unreadable accounts for.
  deepStrictEqual(between(path, gate('"controllers.ApiController.status"'), blocked),
    [{ path, why: "its list of exemptions from the access gate can no longer be read", approval: "item" }]);
});

test("the access gate's names are read between Set.of's own parentheses, so a name holding ); hides none after it", () => {
  const path = "test/ArchitectureTest.java";
  const gate = (names) => `import java.util.Set;\nclass ArchitectureTest {\n  private static final Set<String> INTENTIONALLY_UNGATED = Set.of(${names});\n}\n`;
  const exempts = (...actions) => actions.map((item) => ({ path, why: `exempts ${item} from the access gate`, item, approval: "item" }));
  deepStrictEqual(between(path, gate('"A.a"'), gate('"A.a", ");", "controllers.Evil.action"')), exempts(");", "controllers.Evil.action"));
  // Main's line check cannot read a list that holds a ) or a ; or a backslash, which the operator answers for at landing.
  const unreadByLines = { path, why: "by the line check alone, its list of exemptions from the access gate can no longer be read", approval: "item" };
  for (const [names, actions, lines] of [['")"', [")"], true], ['";"', [";"], true], ['"a,b"', ["a,b"], false], ['"a\\"b"', ['a"b'], true],
    ['"a\\tb\\101\\s"', ["a\tbA "], true], ['"x" /* ")" */, "y"', ["x", "y"], true]]) {
    deepStrictEqual(between(path, gate('"A.a"'), gate(`"A.a", ${names}`)), [...exempts(...actions), ...(lines ? [unreadByLines] : [])], names);
  }
  const unread = { path, why: "its list of exemptions from the access gate can no longer be read", approval: "item" };
  for (const names of ['"A.a", "a\\qb"', '"A.a", NAME', '"A.a",', '"A.a", \'x\'', '"A.a") + Set.of("B.b"']) {
    deepStrictEqual(between(path, gate('"A.a"'), gate(names)).filter((f) => !f.why.startsWith("by the line check")), [unread], names);
  }
  deepStrictEqual(between(path, gate('"A.a"'), gate('"A.a"').replace(");", ") ;")).filter((f) => !f.why.startsWith("by the line check")), [unread]);
});

test("an exemption the line check finds is accounted for only by the same exemption, never by a rule of the same name", () => {
  const path = "test/ArchitectureTest.java";
  // The line check reads the commented decoy, the readers the real list, and the rule x goes: both name "x".
  const file = (decoy, rule) => `class ArchitectureTest {\n${decoy}  Set<String> INTENTIONALLY_UNGATED = Set.of("A.a");\n${rule}}\n`;
  deepStrictEqual(between(path, file("", "  @Test\n  void x() {}\n"), file('  // INTENTIONALLY_UNGATED = Set.of("x");\n', "")), [
    { path, why: "drops its rule x", item: "x" },
    { path, why: "by the line check alone, exempts x from the access gate", approval: "item" }]);
});

// The cases a reader of the format missed in review: each is still found, by the line check, with the readers switched off.
const MISSED = [
  ["test/ArchitectureTest.java", 'class A {\n  Set<String> INTENTIONALLY_UNGATED = Set.of("A.a");\n}\n',
    'class A {\n  Set<String> INTENTIONALLY_UNGATED = Set.of("A.a", """\n    B.b""");\n}\n'],
  ["test/ArchitectureTest.java", 'class A {\n  Set<String> INTENTIONALLY_UNGATED = Set.of("A.a");\n}\n',
    'class A {\n  Set<String> INTENTIONALLY_UNGATED = Set.of("A.a", // x \\u000a "B.b"\n  );\n}\n'],
  ["test/ArchitectureTest.java", 'class A {\n  Set<String> INTENTIONALLY_UNGATED = Set.of("A.a");\n}\n',
    'class A {\n  Set<String> INTENTIONALLY_UNGATED = Set.of("A.a", // x\r"B.b"\n  );\n}\n'],
  ["test/CapabilityRulesTest.java", "class C {\n  int a;\n  @Test\n  void x() {}\n}\n", "class C {\n  int a; // note\r@Disabled\n  @Test\n  void x() {}\n}\n"],
  ["test/CapabilityRulesTest.java", "class C {\n  @Test\n  void x() {}\n}\n", "class C {\n  @Test@Disabled\n  void x() {}\n}\n"],
  ...["\r", "\u2028", "\u2029"].map((end) => ["renovate.json5", "{ prHourlyLimit: 10 }", `{ prHourlyLimit: 10, // note${end}automerge: true, }`]),
];

test("with the readers switched off, the line check alone still finds each loosening a reader missed, for the operator to approve", () => {
  for (const [path, before, after] of MISSED) {
    const found = byLinesAlone(path, before, after);
    strictEqual(found.length > 0 && found.every((f) => f.approval === "item" && f.item === undefined && f.why.startsWith("by the line check alone, ")),
      true, `${JSON.stringify(after)}: ${JSON.stringify(found)}`);
  }
});

test("over the review's fuzzed cases, the check finds something wherever the line check alone does, on the operator's list where it is", () => {
  // The review's generator, from the same seed: a run of awkward tokens put where a loosening could hide.
  let seed = 12345;
  const rnd = (n) => {
    seed = (seed + 0x6D2B79F5) | 0;
    let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) % n;
  };
  const seq = (tokens, most) => Array.from({ length: 1 + rnd(most) }, () => tokens[rnd(tokens.length)]).join("");
  const JAVA = ["@Disabled", "@Disabled ", "@Test", " void y() {}", "//", "/*", "*/", '"', "'", '"""', "\\", "\\\\", "\\u000a", "\\u000d", "\\u002f",
    "\\u002a", "\\u0022", "\\u005c", "\\uu000a", "\r", "\n", "\r\n", " ", "int a;", "x", "\u2028", "\t"];
  const JSON5 = ["automerge: true,", "'automerge': true,", "\"automerge\": true,", "extends: [':automergeAll'],", "//", "/*", "*/", '"', "'", "\\",
    "\r", "\n", "\r\n", "\u2028", "\u2029", " ", "a: 1,", "b: 'x',", "#"];
  const PROPS = ["freeze.refreeze=true", "freeze.store.default.allowStoreUpdate=false", "#", "!", "\\", "\r", "\n", "\r\n", " ", "x=1",
    "archRule.failOnEmptyShould=false"];
  const kinds = [
    ["test/CapabilityRulesTest.java", true, () => {
      const base = "class CapabilityRulesTest {\n  int a;\n  @Test\n  void x() {}\n}\n";
      return [base, base.replace("  int a;\n", `  int a; ${seq(JAVA, 6)}\n`)];
    }],
    ["test/ArchitectureTest.java", true, () => {
      const base = 'class ArchitectureTest {\n  private static final Set<String> INTENTIONALLY_UNGATED = Set.of("A.a");\n}\n';
      return [base, base.replace('Set.of("A.a")', `Set.of("A.a", ${seq(JAVA, 4)} "B.b")`)];
    }],
    ["renovate.json5", true, () => ["{\n  automerge: false,\n}\n", `{\n  automerge: false,\n  ${seq(JSON5, 5)}\n}\n`]],
    ["conf/archunit.properties", false, () => ["freeze.store.default.allowStoreUpdate=false\n", `freeze.store.default.allowStoreUpdate=false\n${seq(PROPS, 5)}\n`]],
  ];
  const data = (found) => found.filter((f) => !/^(?:the |a )/.test(f.why));
  for (const [path, onTheList, make] of kinds) {
    let seen = 0;
    for (let k = 0; k < 2_000; k++) {
      const [before, after] = make();
      const alone = data(byLinesAlone(path, before, after));
      if (alone.length === 0) continue;
      seen++;
      const found = data(between(path, before, after));
      strictEqual(found.length > 0 && (!onTheList || found.some((f) => f.approval === "item")), true, `${path} ${JSON.stringify(after)}`);
    }
    strictEqual(seen > 100, true, `${path}: only ${seen} cases the line check finds anything in`);
  }
});

test("a list unreadable after a change is reported whatever it was before, and one made readable again gives only its names", () => {
  const path = "test/ArchitectureTest.java";
  const unread = { path, why: "its list of exemptions from the access gate can no longer be read", approval: "item" };
  // Each a refactor javac takes, which these readers do not read as the list.
  for (const [then, now] of [["Set.<String>of(\"A.a\")", "Set.<String>of(\"A.a\", \"B.b\")"], ["java.util.Set.of(\"A.a\")", "java.util.Set.of(\"A.a\", \"B.b\")"],
    ["Set.of(\"A.a\") ", "Set.of(\"A.a\", \"B.b\") "]]) {
    const gate = (list) => `class ArchitectureTest {\n  Set<String> INTENTIONALLY_UNGATED = ${list};\n}\n`;
    deepStrictEqual(between(path, gate(then), gate(now)), [unread], now);
  }
  const renamed = (names) => `class ArchitectureTest {\n  Set<String> UNGATED = Set.of(${names});\n}\n`;
  deepStrictEqual(between(path, renamed('"A.a"'), renamed('"A.a", "B.b"')), [unread]);
  // Unreadable before, so each name it holds now is one the reader has not seen exempted.
  const gate = (list) => `class ArchitectureTest {\n  Set<String> INTENTIONALLY_UNGATED = ${list};\n}\n`;
  deepStrictEqual(between(path, gate('Set.<String>of("A.a")'), gate('Set.of("A.a")')),
    [{ path, why: "exempts A.a from the access gate", item: "A.a", approval: "item" }]);
});

test("a line of a properties file or a store that a lone CR ends is read as a line of its own", () => {
  deepStrictEqual(whys("conf/archunit.properties", "freeze.store.default.allowStoreUpdate=false\n",
    "freeze.store.default.allowStoreUpdate=false\n# a note\rfreeze.refreeze=true\n"), ["sets freeze.refreeze=true"]);
  deepStrictEqual(whys("archunit_store/shell-process-spawners", "Method <a.A.x()> calls <B> in (A.java:1)\n",
    "Method <a.A.x()> calls <B> in (A.java:1)\n# a note\rMethod <c.C.y()> calls <B> in (C.java:2)\n"),
  ["freezes another exception: Method <c.C.y()> calls <B> in (C.java)"]);
});

test("only CapabilityRulesTest's rules are on the operator's list, each by its name", () => {
  const rule = "@Test\nvoid rule() {}";
  deepStrictEqual(between("test/CapabilityRulesTest.java", rule, `@Disabled\n${rule}`),
    [{ path: "test/CapabilityRulesTest.java", why: "disables its rule rule", item: "rule", approval: "item" }]);
  const gate = 'Set<String> INTENTIONALLY_UNGATED = Set.of("A.a");\n';
  for (const path of ["test/ArchitectureTest.java", "test/WallClockConformanceTest.java"]) {
    deepStrictEqual(between(path, gate + rule, `${gate}@Disabled\n${rule}`), [{ path, why: "disables its rule rule", item: "rule" }], path);
  }
});

test("the operator approves the access gate, CapabilityRulesTest, the license lists and Renovate as items, and nothing else", () => {
  for (const path of ["test/ArchitectureTest.java", "test/CapabilityRulesTest.java", "gradle/third-party-licenses.json",
    "gradle/third-party-notices.gradle.kts", "renovate.json5", "renovate.json", ".renovaterc", "package.json"]) {
    strictEqual(approvedAsItems(path), true, path);
  }
  for (const path of ["test/WallClockConformanceTest.java", "archunit_store/shell-process-spawners", "archunit_store/stored.rules",
    "conf/archunit.properties", "AGENTS.md", "bin/policy-guard.mjs", "frontend/package.json"]) strictEqual(approvedAsItems(path), false, path);
  const store = "archunit_store/shell-process-spawners";
  deepStrictEqual(between(store, "", "Method <a.A.x()> calls <B> in (A.java:10)"),
    [{ path: store, why: "freezes another exception: Method <a.A.x()> calls <B> in (A.java)" }]);
});

const itemsOf = (path, before, after) => between(path, before, after).map(({ item, why }) => item ?? why);

test("Renovate: automerge turned on counts, set or by a preset; turned off, or named in a comment, it does not", () => {
  const path = "renovate.json5";
  deepStrictEqual(between(path, "{ automerge: false }", "{\n  automerge: true,\n}"),
    [{ path, why: "turns automerge on, past every check a landing makes: top level: automerge: true", item: "top level: automerge: true", approval: "item" }]);
  deepStrictEqual(itemsOf(path, "{}", '{ "platformAutomerge": true }'), ['top level {"platformAutomerge":true}: platformAutomerge: true']);
  deepStrictEqual(itemsOf(path, '{ extends: ["config:recommended"] }', '{ extends: ["config:recommended", ":automergeMinor"] }'),
    ["top level: extends: :automergeMinor"]);
  deepStrictEqual(itemsOf(path, "{}", '{ extends: [":automergeDisabled"] }'), []);
  deepStrictEqual(itemsOf(path, "{ automerge: true }", "{\n  // automerge: true\n  automerge: false,\n}"), []);
  // What Renovate reads the same is no item; the line check, which reads a line moved as one added, holds it for the operator.
  deepStrictEqual(between(path, "{ automerge: true }", "{\n\n    'automerge': true, // still\n}"), [{ path,
    why: "by the line check alone, turns automerge on, past every check a landing makes: 'automerge': true, // still", approval: "item" }]);
});

test("Renovate's legacy automerge values that its migration turns on count, each by its value; none and another key's do not", () => {
  const path = "renovate.json5";
  for (const value of ["any", "minor", "patch"]) {
    deepStrictEqual(itemsOf(path, "{}", `{ automerge: "${value}" }`), [`top level: automerge: "${value}"`], value);
    deepStrictEqual(itemsOf(path, "{}", `{ packageRules: [{ matchPackageNames: ["x"], automerge: '${value}' }] }`),
      [`packageRules {"automerge":"${value}","matchPackageNames":["x"]}: automerge: "${value}"`], value);
  }
  deepStrictEqual(itemsOf(path, '{ automerge: "minor" }', '{ automerge: "patch" }'), ['top level: automerge: "patch"']);
  for (const after of ['{ automerge: "none" }', '{ automerge: "ANY" }', '{ automergeType: "branch" }', '{ platformAutomerge: "any" }']) {
    deepStrictEqual(itemsOf(path, "{}", after), [], after);
  }
});

test("an automerge's item says where it sits, so one moved to the top level or a package rule matching more is another item", () => {
  const path = "renovate.json5";
  const config = (top, match) => `{\n  automerge: ${top},\n  packageRules: [{ matchUpdateTypes: ['patch'], matchPackageNames: ${JSON.stringify(match)},\n    automerge: true }],\n}`;
  const narrow = 'packageRules {"automerge":true,"matchPackageNames":["x"],"matchUpdateTypes":["patch"]}: automerge: true';
  deepStrictEqual(itemsOf(path, "{}", config(false, ["x"])), [narrow]);
  deepStrictEqual(itemsOf(path, config(false, ["x"]), config(true, ["x"])), ["top level: automerge: true"]);
  deepStrictEqual(itemsOf(path, config(false, ["x"]), config(false, ["x", "y"])), [narrow.replace('["x"]', '["x","y"]')]);
  deepStrictEqual(itemsOf(path, config(false, ["x"]), config(false, ["x"]).replace("  automerge: false,\n", "")), []);
  deepStrictEqual(itemsOf(path, "{}", "{ lockFileMaintenance: { enabled: true, automerge: true }, hostRules: [{ automerge: true }] }"),
    ['lockFileMaintenance {"automerge":true,"enabled":true}: automerge: true', 'hostRules[0] {"automerge":true}: automerge: true']);
});

test("an automerge's item holds the whole object it sits in, and the top level's settings that decide it, so any edit of them is another item", () => {
  const path = "renovate.json5";
  const config = (rule, top = "") => `{\n${top}  packageRules: [{\n    matchPackageNames: ["x"],\n${rule}    automerge: true,\n  }],\n}`;
  const wait = '    minimumReleaseAge: "3 days",\n';
  deepStrictEqual(itemsOf(path, config(wait), config("")), ['packageRules {"automerge":true,"matchPackageNames":["x"]}: automerge: true']);
  deepStrictEqual(itemsOf(path, config(""), config("    ignoreTests: true,\n")),
    ['packageRules {"automerge":true,"ignoreTests":true,"matchPackageNames":["x"]}: automerge: true']);
  deepStrictEqual(itemsOf(path, config(""), config("", "  ignoreTests: true,\n")),
    ['top level {"ignoreTests":true} > packageRules {"automerge":true,"matchPackageNames":["x"]}: automerge: true']);
  deepStrictEqual(itemsOf(path, "{ automerge: true }", '{ automerge: true, automergeType: "branch", automergeSchedule: ["at any time"] }'),
    ['top level {"automergeSchedule":["at any time"],"automergeType":"branch"}: automerge: true']);
  // A setting that decides no automerge, or one in a rule that turns none on, is no item.
  deepStrictEqual(itemsOf(path, config(""), config("", '  labels: ["deps"],\n')), []);
  deepStrictEqual(itemsOf(path, '{ packageRules: [{ matchPackageNames: ["y"] }] }', '{ packageRules: [{ matchPackageNames: ["y"], ignoreTests: true }] }'), []);
});

test("Renovate's files are read as JSON5, and one gone or not JSON5 could hand the configuration to another, so it counts", () => {
  const path = "renovate.json5";
  const json5 = `{
    /* a block comment */ unquoted: 'single', "double": "a \\"b\\" \\
c", hex: 0x1F, half: .5, more: +1e3, list: [1, 2,], nested: { $key_1: null, },
    automerge: true,
  }`;
  deepStrictEqual(itemsOf(path, "{}", json5), ["top level: automerge: true"]);
  // A line comment ends at each of JSON5's line terminators.
  for (const end of ["\r", "\n", "\u2028", "\u2029"]) {
    deepStrictEqual(itemsOf(path, "{}", `{ prHourlyLimit: 10, // note${end}automerge: true, }`), ["top level: automerge: true"], JSON.stringify(end));
  }
  // A backslash before either Unicode line separator continues the string, as before a line break.
  for (const separator of ["\u2028", "\u2029", "\r\n"]) {
    deepStrictEqual(itemsOf(path, "{}", `{ "auto\\${separator}merge": true }`), ["top level: automerge: true"], JSON.stringify(separator));
  }
  const unread = "is gone or is no JSON5, so whether Renovate now automerges cannot be told";
  for (const after of [null, "{ automerge: true", "{ automerge: yes }", "{ a: 1 } trailing", "{ a: 'unterminated }", "[1 2]", "{ a: '\\x4' }"]) {
    deepStrictEqual(itemsOf(path, "{}", after), [unread], String(after));
  }
  deepStrictEqual(itemsOf(path, "{ a: ", "{ automerge: true }"), ["top level: automerge: true"]);
});

test("every file Renovate takes its configuration from is watched, package.json for its renovate section alone", () => {
  for (const path of ["renovate.json", "renovate.jsonc", "renovate.json5", ".github/renovate.json", ".github/renovate.jsonc", ".github/renovate.json5",
    ".gitlab/renovate.json", ".gitlab/renovate.jsonc", ".gitlab/renovate.json5", ".renovaterc", ".renovaterc.json", ".renovaterc.jsonc", ".renovaterc.json5"]) {
    deepStrictEqual(itemsOf(path, null, '{\n  "automerge": true\n}\n'), ["top level: automerge: true"], path);
  }
  deepStrictEqual(itemsOf("package.json", null, '{ "name": "x", "renovate": { "automerge": true } }'), ["top level: automerge: true"]);
  deepStrictEqual(itemsOf("package.json", null, '{ "name": "x", "automerge": true }'), []);
  deepStrictEqual(itemsOf("package.json", '{ "name": "x" }', null), []);
  for (const path of ["frontend/package.json", "docs/renovate.json", "renovate.json.bak"]) deepStrictEqual(itemsOf(path, null, '{ "automerge": true }'), [], path);
});

test("AGENTS.md: a change to the Policy section counts, and one elsewhere does not", () => {
  const guide = (policy, rest) => `# A\n\n## Policy\n\n- ${policy}\n### Sub\nx\n\n## Where\n\n${rest}\n`;
  // Not on the operator's list: only a loosening its reviewer names there waits for them.
  deepStrictEqual(between("AGENTS.md", guide("Never push.", "a"), guide("Push.", "a")), [{ path: "AGENTS.md", why: "changes the Policy section" }]);
  deepStrictEqual(whys("AGENTS.md", guide("Never push.", "a"), guide("Never push.", "b")), []);
  deepStrictEqual(whys("AGENTS.md", guide("Never push.", "a"), "# A\n"), ["changes the Policy section"]);
});
