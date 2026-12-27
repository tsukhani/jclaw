import { deepStrictEqual, match, notStrictEqual, strictEqual } from "node:assert";
import { execFileSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { after, test } from "node:test";
import { fileURLToPath } from "node:url";

import { describe, licensesOf, missingJars, run, sbom } from "./sbom.mjs";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "..");

const BUILD = { version: "1.2.3", commit: "a".repeat(40), time: "2026-12-28T00:00:00+08:00", node: "26.15.0" };
const jar = (file, group, artifact, version, more = {}) => ({ file, sha256: "0".repeat(64), framework: false, group, artifact, version,
  name: artifact ? `${group}:${artifact}` : file, licenses: ["Apache-2.0"], source: "https://example.org", ...more });
const SHIPPED = {
  jars: [
    jar("alpha-1.0.jar", "org.a", "alpha", "1.0"),
    jar("beta-2.0.jar", "org.b", "beta", "2.0"),
    jar("beta-2.0-linux-x86_64.jar", "org.b", "beta", "2.0"),
    jar("play-1.13.1.jar", null, null, "1.13.1", { framework: true, name: "Play" }),
    jar("gson-9.jar", "com.g", "gson", "9", { framework: true }),
  ],
  packages: [{ name: "@nuxt/ui", version: "4.0.0", licenses: ["MIT"], source: "https://ui.nuxt.com" }],
  skills: [{ name: "humanizer", version: "-", licenses: ["MIT"], source: null }],
  files: [{ name: "Gradle Wrapper", version: "-", licenses: ["Apache-2.0"], source: null, path: "gradle/wrapper/gradle-wrapper.jar", sha256: "1".repeat(64) }],
  graph: { "": ["org.a:alpha:1.0"], "org.a:alpha:1.0": ["org.b:beta:2.0", "org.x:left-out:1"], "org.b:beta:2.0": [] },
  browsers: { browsers: [
    { name: "chromium", title: "Chrome for Testing", revision: "7", browserVersion: "160.0", installByDefault: true },
    { name: "firefox", revision: "8", browserVersion: "162.0", installByDefault: true }] },
};
const entry = (kind, name, versions, usedBy, more = {}) => ({ kind, name, versions, usedBy, license: "MIT", source: `https://pypi.org/project/${name}/`,
  install: "uv installs it", ...more });
const INVENTORY = {
  sources: { sidecars: { resolved: "2026-12-25" } },
  components: [
    entry("sidecar-package", "numpy", ["2.0"], ["asr", "tts"]),
    entry("sidecar-package", "torch", ["2.6.0", "2.16.0+cu132"], ["asr", "video"]),
    entry("sidecar-package", "av", ["17.1.0", "18.1.1"], ["video"]),
    entry("bundled-binary", "ALSA library", ["as bundled in av 17.1.0"], ["video"], { bundledIn: ["av 17.1.0"], license: "LGPL-2.1-or-later" }),
    entry("first-use-download", "FFmpeg", ["n7"], ["browser tool"]),
    entry("image-package", "adduser", ["3"], ["Docker image"]),
  ],
};
const BOM = sbom(SHIPPED, INVENTORY, BUILD);
const named = (name, version) => BOM.components.find((c) => c.name === name && (!version || c.version === version));
const about = (c, key) => c.properties.find((p) => p.name === key)?.value;
const on = (ref) => BOM.dependencies.find((d) => d.ref === ref)?.dependsOn;

test("a jar is listed with its coordinates, hash, license and file, and a classified one apart from its module's other jar", () => {
  const { purl, group, version, hashes, licenses, scope } = named("alpha");
  deepStrictEqual({ purl, group, version, hashes, licenses, scope }, { purl: "pkg:maven/org.a/alpha@1.0?type=jar", group: "org.a", version: "1.0",
    hashes: [{ alg: "SHA-256", content: "0".repeat(64) }], licenses: [{ expression: "Apache-2.0" }], scope: "required" });
  strictEqual(about(named("alpha"), "jclaw:file"), "alpha-1.0.jar");
  deepStrictEqual(BOM.components.filter((c) => c.name === "beta").map((c) => c.purl),
    ["pkg:maven/org.b/beta@2.0?type=jar", "pkg:maven/org.b/beta@2.0?classifier=linux-x86_64&type=jar"]);
});

test("the web interface's packages, the skills, the files and the bundled Node.js are listed", () => {
  strictEqual(named("@nuxt/ui").purl, "pkg:npm/%40nuxt/ui@4.0.0");
  strictEqual(named("humanizer").type, "data");
  strictEqual("version" in named("humanizer"), false, "one that states no version claims none");
  strictEqual(about(named("Gradle Wrapper"), "jclaw:file"), "gradle/wrapper/gradle-wrapper.jar");
  strictEqual(named("Node.js").version, "26.15.0");
});

test("what an install adds is optional: each resolved version of a Python package, the browser it uses and the Java runtime", () => {
  deepStrictEqual(BOM.components.filter((c) => c.name === "torch").map((c) => [c.purl, c.scope, about(c, "jclaw:usedBy")]),
    [["pkg:pypi/torch@2.6.0", "optional", "asr, video"], ["pkg:pypi/torch@2.16.0%2Bcu132", "optional", "asr, video"]]);
  deepStrictEqual([named("Chrome for Testing").version, named("Chrome for Testing").scope], ["160.0", "optional"]);
  deepStrictEqual([named("Azul Zulu JRE").version, named("Azul Zulu JRE").scope], ["25", "optional"]);
  strictEqual(named("firefox"), undefined);
});

test("the Docker image's packages are left out", () => strictEqual(named("adduser"), undefined));

test("the graph follows Gradle's, gives the framework its libraries, and links only what is listed", () => {
  deepStrictEqual(on("pkg:maven/org.a/alpha@1.0?type=jar"),
    ["pkg:maven/org.b/beta@2.0?classifier=linux-x86_64&type=jar", "pkg:maven/org.b/beta@2.0?type=jar"]);
  deepStrictEqual(on("pkg:maven/org.b/beta@2.0?type=jar"), []);
  deepStrictEqual(on("jar:play-1.13.1.jar"), ["pkg:maven/com.g/gson@9?type=jar"]);
  for (const ref of ["pkg:maven/org.a/alpha@1.0?type=jar", "jar:play-1.13.1.jar", "pkg:npm/%40nuxt/ui@4.0.0", "sidecar:asr", "first-use-download:FFmpeg@n7"]) {
    strictEqual(on("jclaw").includes(ref), true, ref);
  }
  const refs = BOM.components.map((c) => c["bom-ref"]);
  strictEqual(new Set(refs).size, refs.length);
  deepStrictEqual(BOM.dependencies.flatMap((d) => [d.ref, ...d.dependsOn]).filter((ref) => ref !== "jclaw" && !refs.includes(ref)), []);
});

test("a package several sidecars take in several versions is linked to none of them, and a binary to the wheel it is in", () => {
  deepStrictEqual(on("sidecar:asr"), ["pkg:pypi/numpy@2.0"]);
  deepStrictEqual(on("sidecar:video"), ["pkg:pypi/av@17.1.0", "pkg:pypi/av@18.1.1"]);
  deepStrictEqual(on("pkg:pypi/av@17.1.0"), ["bundled-binary:ALSA library@as bundled in av 17.1.0"]);
  const unknown = BOM.compositions.find((c) => c.aggregate === "unknown").dependencies;
  deepStrictEqual([unknown.includes("pkg:pypi/torch@2.6.0"), unknown.includes("sidecar:asr")], [true, false]);
});

test("alternatives become one SPDX expression, and a license SPDX has no id for stays a name", () => {
  deepStrictEqual(licensesOf(["MIT"]), [{ expression: "MIT" }]);
  deepStrictEqual(licensesOf(["EPL-2.0", "GPL-2.0-only WITH Classpath-exception-2.0"]),
    [{ expression: "EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0" }]);
  deepStrictEqual(licensesOf(["MIT AND ISC", "Apache-2.0"]), [{ expression: "(MIT AND ISC) OR Apache-2.0" }]);
  deepStrictEqual(licensesOf(["Public Domain", "MIT"]), [{ license: { name: "Public Domain" } }, { license: { name: "MIT" } }]);
  deepStrictEqual(licensesOf(["MIT AND BSD"]), [{ license: { name: "MIT AND BSD" } }]);
  strictEqual(licensesOf([]), undefined);
});

test("one commit always gives the same serial number, and another gives another", () => {
  match(BOM.serialNumber, /^urn:uuid:[0-9a-f]{8}-[0-9a-f]{4}-5[0-9a-f]{3}-a[0-9a-f]{3}-[0-9a-f]{12}$/);
  strictEqual(sbom(SHIPPED, INVENTORY, BUILD).serialNumber, BOM.serialNumber);
  notStrictEqual(sbom(SHIPPED, INVENTORY, { ...BUILD, commit: "b".repeat(40) }).serialNumber, BOM.serialNumber);
});

test("a jar the list lacks is named by its path, and JClaw's own classes are not", () => {
  deepStrictEqual(missingJars(BOM, ["jclaw/lib/alpha-1.0.jar", "jclaw/gradle/wrapper/gradle-wrapper.jar", "jclaw/precompiled/classes.jar",
    "jclaw/conf/application.conf", "jclaw/lib/stray-3.jar"]), ["jclaw/lib/stray-3.jar"]);
});

const root = mkdtempSync(join(tmpdir(), "sbom-"));
after(() => rmSync(root, { recursive: true, force: true }));
const put = (path, text) => {
  mkdirSync(join(root, path, ".."), { recursive: true });
  writeFileSync(join(root, path), text);
};

test("write takes the version, the commit and Node.js from the checkout, and check judges the zips against the file", () => {
  put("build/shipped-components.json", JSON.stringify(SHIPPED));
  put("gradle/third-party-outside-bundle.json", JSON.stringify(INVENTORY));
  put("conf/application.conf", "application.name=JClaw\napplication.version=9.8.7\n");
  put("app/services/browser/PlaywrightNode.java", 'public static final String VERSION = "30.1.2";\n');
  for (const args of [["init", "-q"], ["-c", "user.name=t", "-c", "user.email=t@example.org", "-c", "commit.gpgsign=false", "commit", "-q", "--allow-empty", "-m", "x"]]) {
    execFileSync("git", args, { cwd: root });
  }
  strictEqual(run(["write", "sbom.json"], root).code, 0);
  const bom = JSON.parse(readFileSync(join(root, "sbom.json"), "utf8"));
  const head = execFileSync("git", ["rev-parse", "HEAD"], { cwd: root, encoding: "utf8" }).trim();
  deepStrictEqual([bom.metadata.component.version, bom.metadata.properties[0].value, bom.components.find((c) => c.name === "Node.js").version],
    ["9.8.7", head, "30.1.2"]);

  put("jclaw/lib/alpha-1.0.jar", "a");
  execFileSync("zip", ["-qr", "good.zip", "jclaw"], { cwd: root });
  put("jclaw/lib/stray-3.jar", "s");
  execFileSync("zip", ["-qr", "bad.zip", "jclaw"], { cwd: root });
  deepStrictEqual(run(["check", "sbom.json", "good.zip"], root), { code: 0, lines: ["The SBOM lists every jar of good.zip"] });
  deepStrictEqual(run(["check", "sbom.json", "good.zip", "bad.zip"], root), { code: 1, lines: ["SBOM lacks jclaw/lib/stray-3.jar of bad.zip"] });
});

// A build of main packages nothing (JF-1620), so without this a moved input would first fail a release's candidate.
test("this checkout's own inventory, version and Node.js pin still make a list", () => {
  const inventory = JSON.parse(readFileSync(join(ROOT, "gradle/third-party-outside-bundle.json"), "utf8"));
  const build = describe(ROOT);
  const refs = sbom(SHIPPED, inventory, build).components.map((c) => c["bom-ref"]);
  strictEqual(new Set(refs).size, refs.length);
  const expected = inventory.components.filter((c) => c.kind !== "image-package").flatMap((c) => c.versions).length;
  strictEqual(refs.filter((ref) => /^(pkg:pypi\/|bundled-binary:|first-use-download:)/.test(ref)).length, expected);
  match(build.version, /^\d+\.\d+\.\d+$/);
  match(build.node, /^\d+\.\d+\.\d+$/);
});

test("Package writes the list before it sums the files, and a jar it lacks fails nothing", () => {
  const jenkinsfile = readFileSync(join(ROOT, "Jenkinsfile"), "utf8");
  const stage = jenkinsfile.slice(jenkinsfile.indexOf("stage('Package')"), jenkinsfile.indexOf("stage('Candidate Artifacts')"));
  const at = (text) => {
    const found = stage.indexOf(text);
    notStrictEqual(found, -1, text);
    return found;
  };
  const write = at("sh 'node bin/sbom.mjs write dist/jclaw-sbom.cdx.json'");
  const check = at("sh 'node bin/sbom.mjs check dist/jclaw-sbom.cdx.json dist/jclaw-bundle.zip dist/jclaw.zip || true'");
  const html = at("sh 'node bin/bom-page.mjs dist/jclaw-sbom.cdx.json dist/jclaw-sbom.html'");
  const sums = at("shasum -a 256 jclaw.zip jclaw-bundle.zip jclaw-?bom.* > PACKAGE_SUMS");
  deepStrictEqual([write, check, html, sums].toSorted((a, b) => a - b), [write, check, html, sums]);
  match(stage, /archiveArtifacts artifacts: '[^']*dist\/jclaw-\?bom\.\*/);
});

test("anything else is a usage error", () => {
  for (const args of [[], ["write"], ["check", "sbom.json"], ["write", "a", "b"], ["list", "a"]]) strictEqual(run(args, root).code, 2, args.join(" "));
});
