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
    const held = TRACKED.filter((path) => file.test(path)).map((path) => read(readFileSync(join(ROOT, path), "utf8")));
    strictEqual(held.some((all) => (typeof all === "number" ? all > 0 : [...all].some((entry) => entry !== ""))), true, String(file));
  }
});

test("any change to a file that enforces a rule counts, its removal included, and its test's does not", () => {
  deepStrictEqual(between("bin/policy-guard.mjs", "a", "b"), [{ path: "bin/policy-guard.mjs", why: "the policy guard" }]);
  deepStrictEqual(whys(".githooks/pre-push", "a", null), ["a git hook"]);
  deepStrictEqual(whys("bin/candidate-new.mjs", null, "a"), ["a release check"]);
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
  deepStrictEqual(betweenAll({ [list]: [null, one], [path]: [strict, strict + frozen] }), []);
  deepStrictEqual(betweenAll({ [list]: [null, one], "test/NewConformanceTest.java": [null, frozen] }), []);

  deepStrictEqual(betweenAll({ [list]: [null, one] }), added);
  deepStrictEqual(betweenAll({ [list]: [null, one], [path]: [strict, frozen] }), added);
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
    [["jars: a"], ["jars: b"], ["ownSkillAuthors: main"]].map(([item]) => ({ path, why: `adds or changes ${item}`, item, approval: "item" })));
  deepStrictEqual(whys(path, lists({ jars: { a: {} } }), JSON.stringify({ comment: "y", jars: {} })), []);
  deepStrictEqual(whys(path, lists({ jars: { a: {} } }), lists({ jars: null })), []);
  const broken = ["cannot be compared, as one side of the change is not JSON"];
  deepStrictEqual(between(path, lists({}), "{"), [{ path, why: broken[0], approval: "item" }]);
  deepStrictEqual(whys(path, "{", lists({})), broken);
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
  // A rule already disabled, given another reason or another annotation, counts as it did before rules were read by name.
  deepStrictEqual(whys("test/WallClockConformanceTest.java", `@Disabled("a")\n${rule}`, `@Disabled("b")\n${rule}`), ["disables its rule rule"]);
  deepStrictEqual(whys("test/WallClockConformanceTest.java", `@Disabled\n${rule}`, `@Disabled\n@ArchIgnore\n${rule}`), ["disables its rule rule"]);
  const other = "@Test\nvoid other() {}";
  // The same annotation line on another rule is another rule disabled.
  deepStrictEqual(whys("test/WallClockConformanceTest.java", `@Disabled\n${rule}\n${other}`, `${rule}\n@Disabled\n${other}`), ["disables its rule other"]);
  deepStrictEqual(whys("test/WallClockConformanceTest.java", rule, `@Disabled\nclass WallClockConformanceTest {\n${rule}\n}`),
    ["disables its rule WallClockConformanceTest"]);
  deepStrictEqual(whys("test/AgentServiceTest.java", rule, `@Disabled\n${rule}`), []);
});

test("only CapabilityRulesTest's rules are on the operator's list, each by its name", () => {
  const rule = "@Test\nvoid rule() {}";
  deepStrictEqual(between("test/CapabilityRulesTest.java", rule, `@Disabled\n${rule}`),
    [{ path: "test/CapabilityRulesTest.java", why: "disables its rule rule", item: "rule", approval: "item" }]);
  for (const path of ["test/ArchitectureTest.java", "test/WallClockConformanceTest.java"]) {
    deepStrictEqual(between(path, rule, `@Disabled\n${rule}`), [{ path, why: "disables its rule rule", item: "rule" }], path);
  }
});

test("the operator approves the access gate, CapabilityRulesTest, the license lists and Renovate as items, and nothing else", () => {
  for (const path of ["test/ArchitectureTest.java", "test/CapabilityRulesTest.java", "gradle/third-party-licenses.json", "renovate.json5"]) {
    strictEqual(approvedAsItems(path), true, path);
  }
  for (const path of ["test/WallClockConformanceTest.java", "archunit_store/shell-process-spawners", "archunit_store/stored.rules",
    "conf/archunit.properties", "AGENTS.md", "bin/policy-guard.mjs", "renovate.json"]) strictEqual(approvedAsItems(path), false, path);
  const store = "archunit_store/shell-process-spawners";
  deepStrictEqual(between(store, "", "Method <a.A.x()> calls <B> in (A.java:10)"),
    [{ path: store, why: "freezes another exception: Method <a.A.x()> calls <B> in (A.java)" }]);
});

test("Renovate: automerge turned on counts; turned off, or named in a comment, it does not", () => {
  const path = "renovate.json5";
  deepStrictEqual(between(path, "automerge: false,", "  automerge: true,"),
    [{ path, why: "turns automerge on, past every check a landing makes: automerge: true,", item: "automerge: true,", approval: "item" }]);
  // As before items were read: a line moved in or out counts again, its item the same.
  deepStrictEqual(between(path, "automerge: true,", "    automerge: true,").map(({ item }) => item), ["automerge: true,"]);
  deepStrictEqual(whys(path, "", '"platformAutomerge": true').length, 1);
  deepStrictEqual(whys(path, 'extends: ["config:recommended"],', 'extends: ["config:recommended", ":automergeMinor"],').length, 1);
  deepStrictEqual(whys(path, "", 'extends: [":automergeDisabled"],'), []);
  deepStrictEqual(whys(path, "automerge: true,", "// automerge: true\nautomerge: false,"), []);
});

test("AGENTS.md: a change to the Policy section counts, and one elsewhere does not", () => {
  const guide = (policy, rest) => `# A\n\n## Policy\n\n- ${policy}\n### Sub\nx\n\n## Where\n\n${rest}\n`;
  // Not on the operator's list: only a loosening its reviewer names there waits for them.
  deepStrictEqual(between("AGENTS.md", guide("Never push.", "a"), guide("Push.", "a")), [{ path: "AGENTS.md", why: "changes the Policy section" }]);
  deepStrictEqual(whys("AGENTS.md", guide("Never push.", "a"), guide("Never push.", "b")), []);
  deepStrictEqual(whys("AGENTS.md", guide("Never push.", "a"), "# A\n"), ["changes the Policy section"]);
});
