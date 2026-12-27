import { deepStrictEqual, match, strictEqual } from "node:assert";
import { execFileSync, spawnSync } from "node:child_process";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { after, test } from "node:test";
import { fileURLToPath } from "node:url";

import { apisIn, callsIn, cbom, quantum, run } from "./cbom.mjs";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "..");
const BUILD = { version: "1.2.3", commit: "a".repeat(40), time: "2026-12-28T00:00:00+08:00", node: "26.15.0" };
const found = (name, primitive, cryptoFunctions, places, more = {}) => ({ type: "cryptographic-asset", "bom-ref": `random-${name}`, name,
  evidence: { occurrences: places.map(([file, line]) => ({ location: `work/repo/src/app/${file}`, line, offset: 3 })) },
  cryptoProperties: { assetType: "algorithm", algorithmProperties: { primitive, cryptoFunctions, ...more } } });
const SCANNED = { components: [
  found("AES-128-GCM", "ae", ["encrypt"], [["Box.java", 3], ["Bare.java", 1]], { parameterSetIdentifier: "128" }),
  found("ECDSA-SHA-256", "signature", ["verify"], [["Sig.java", 1]]),
  { ...found("secret-key@1", "other", [], [["Sig.java", 1]]), cryptoProperties: { assetType: "related-crypto-material", relatedCryptoMaterialProperties: { type: "secret-key", size: 72 } } },
] };
const SOURCES = {
  "app/Bare.java": 'Cipher.getInstance(TRANSFORMATION);',
  "app/Box.java": 'int KEY_BYTES = 32;\n// Cipher.getInstance("DES")\nCipher.getInstance(TRANSFORMATION);\nKDF.getInstance("HKDF-SHA256");',
  "app/Sig.java": 'Signature.getInstance("SHA256withECDSA");\nnew JcaContentSignerBuilder("SHA256withECDSA").build(k);\nMessageDigest.getInstance("MD5");',
};
const INPUT = { scanned: SCANNED, sources: SOURCES, nginx: "server {\n    ssl_protocols TLSv1.2 TLSv1.3;\n}", conf: "a=b\napplication.secret=${X}\n",
  libraries: [{ component: { type: "library", "bom-ref": "pkg:maven/b/bc@1", group: "b", name: "bc", version: "1", licenses: [], purl: "pkg:maven/b/bc@1" }, apis: ["TLS", "MAC"] }] };
const { bom: BOM, lacks: LACKS } = cbom(INPUT, BUILD);
const named = (name) => BOM.components.find((c) => c.name === name);
const about = (c, key) => c.properties.find((p) => p.name === `jclaw:${key}`)?.value;
const places = (c) => c.evidence.occurrences.map((o) => `${o.location}:${o.line}`);

test("the key size of an AES cipher is its class's own, and unstated where the class states none", () => {
  deepStrictEqual(places(named("AES-256-GCM")), ["app/Box.java:3"]);
  strictEqual(named("AES-256-GCM").cryptoProperties.algorithmProperties.parameterSetIdentifier, "256");
  deepStrictEqual(places(named("AES-GCM")), ["app/Bare.java:1"]);
  strictEqual("parameterSetIdentifier" in named("AES-GCM").cryptoProperties.algorithmProperties, false);
  strictEqual(named("AES-128-GCM"), undefined);
});

test("a call the scanner misses is added from the code, joined to the scanner's asset of that name", () => {
  deepStrictEqual(places(named("HKDF-SHA-256")), ["app/Box.java:4"]);
  strictEqual(about(named("HKDF-SHA-256"), "foundBy"), "bin/cbom.mjs");
  deepStrictEqual(places(named("ECDSA-SHA-256")), ["app/Sig.java:1", "app/Sig.java:2"]);
  deepStrictEqual(named("ECDSA-SHA-256").cryptoProperties.algorithmProperties.cryptoFunctions, ["verify", "sign"]);
  strictEqual(about(named("ECDSA-SHA-256"), "foundBy"), "bin/cbom.mjs, cbomkit");
});

test("a call neither knows is named with its place, and a comment is no call", () => {
  deepStrictEqual(LACKS, ['app/Sig.java:3 MessageDigest("MD5")']);
  deepStrictEqual(callsIn('  * Mac.getInstance("x")\n// Mac.getInstance("x")\nMac.getInstance("x"); KeyStore.getInstance(pick(1));'),
    [{ line: 3, call: 'Mac("x")' }, { line: 3, call: "KeyStore(pick)" }]);
});

test("the session cookie's signature and nginx's TLS versions come from the configuration", () => {
  deepStrictEqual(places(named("HMAC-SHA-256")), ["conf/application.conf:2"]);
  deepStrictEqual([named("TLS 1.2"), named("TLS 1.3")].map((c) => [c.cryptoProperties.protocolProperties, places(c)]),
    ["1.2", "1.3"].map((version) => [{ type: "tls", version }, ["conf/nginx.example.conf:2"]]));
});

test("the scanner's keys and salts are left out, and the bundled libraries are listed with what they do", () => {
  strictEqual(BOM.components.some((c) => c.name.startsWith("secret-key")), false);
  strictEqual(about(named("bc"), "cryptographyUsed"), "TLS, MAC");
  deepStrictEqual(BOM.dependencies, [{ ref: "jclaw", dependsOn: BOM.components.map((c) => c["bom-ref"]).sort() }]);
});

test("each asset says whether a quantum computer breaks it, with its NIST category where one is known", () => {
  const verdict = (name, primitive, assetType = "algorithm") => {
    const { vulnerable, level } = quantum({ name, cryptoProperties: { assetType, algorithmProperties: { primitive } } });
    return [vulnerable, level];
  };
  for (const name of ["RSA-2048", "ECDSA-SHA-256", "EC", "EC-secp256r1", "Ed25519", "DH"]) deepStrictEqual(verdict(name, "other"), [true, 0], name);
  deepStrictEqual(verdict("something", "signature"), [true, 0]);
  deepStrictEqual([verdict("TLS", undefined, "protocol"), verdict("X.509 certificate", undefined, "certificate")], [[true, undefined], [true, undefined]]);
  deepStrictEqual(["AES-128-GCM", "AES-192-GCM", "AES-256-GCM", "SHA-256", "SHA-384", "SHA-1", "HMAC-SHA-256", "ECB-thing"].map((n) => verdict(n, "hash")),
    [[false, 1], [false, 3], [false, 5], [false, 2], [false, 4], [false, 0], [false, undefined], [false, undefined]]);
  strictEqual(BOM.components.filter((c) => c.cryptoProperties).every((c) => ["yes", "no"].includes(about(c, "quantumVulnerable"))), true);
  strictEqual(named("AES-256-GCM").cryptoProperties.algorithmProperties.nistQuantumSecurityLevel, 5);
});

test("one commit always gives the same list, whatever ids the scanner makes up", () => {
  const renamed = { components: SCANNED.components.map((c) => ({ ...c, "bom-ref": "other" })).toReversed() };
  strictEqual(JSON.stringify(cbom({ ...INPUT, scanned: renamed }, BUILD).bom), JSON.stringify(BOM));
  match(BOM.serialNumber, /^urn:uuid:/);
});

test("a library's classes tell which cryptography it does", () => {
  deepStrictEqual(apisIn(Buffer.from("..javax/crypto/Mac..javax/net/ssl/SSLEngine..")), ["MAC", "TLS"]);
  deepStrictEqual(apisIn(Buffer.from("java/security/MessageDigest")), []);
});

const root = mkdtempSync(join(tmpdir(), "cbom-"));
after(() => rmSync(root, { recursive: true, force: true }));
const put = (path, text) => {
  mkdirSync(dirname(join(root, path)), { recursive: true });
  writeFileSync(join(root, path), text);
};
put("app/Box.java", `import javax.crypto.Cipher;\n${SOURCES["app/Box.java"]}`);
put("app/Plain.java", "class Plain {}");
put("app/services/browser/PlaywrightNode.java", 'static final String VERSION = "30.1.2";');
put("conf/application.conf", "application.version=9.8.7\napplication.secret=${X}\n");
put("conf/nginx.example.conf", "ssl_protocols TLSv1.3;\n");
put("jclaw/lib/readme.txt", "no jar");
put("lib/x/A.class", "javax/crypto/Cipher");
execFileSync("zip", ["-qr", "../jclaw/lib/x.jar", "x"], { cwd: join(root, "lib") });
execFileSync("zip", ["-qr", "bundle.zip", "jclaw"], { cwd: root });
put("sbom.json", JSON.stringify({ components: [{ type: "library", "bom-ref": "jar:x.jar", name: "x", licenses: [], properties: [{ name: "jclaw:file", value: "x.jar" }] }] }));
for (const args of [["init", "-q"], ["-c", "user.name=t", "-c", "user.email=t@example.org", "-c", "commit.gpgsign=false", "commit", "-q", "--allow-empty", "-m", "x"]]) {
  execFileSync("git", args, { cwd: root });
}
const write = (scanner) => run(["write", "bundle.zip", "sbom.json", "cbom.json"], root, scanner);

test("write hands the scanner only the files that use cryptography, and leaves no work folder", () => {
  let given;
  const result = write((work, at, sources) => {
    given = [Object.keys(sources), existsSync(join(work, "bundle/jclaw/lib/x.jar"))];
    return { components: [found("AES-128-GCM", "ae", ["encrypt"], [["Box.java", 4]])] };
  });
  deepStrictEqual(given, [["app/Box.java"], true]);
  deepStrictEqual(result, { code: 0, lines: ["Wrote cbom.json: 4 cryptographic assets and 1 libraries"] });
  deepStrictEqual(JSON.parse(readFileSync(join(root, "cbom.json"), "utf8")).components.map((c) => c.name).sort(),
    ["AES-256-GCM", "HKDF-SHA-256", "HMAC-SHA-256", "TLS 1.3", "x"]);
  deepStrictEqual(readdirSync(join(root, "build")), []);
});

test("a scanner that fails or finds nothing makes no list and says why", () => {
  rmSync(join(root, "cbom.json"), { force: true });
  deepStrictEqual(write(() => ({ components: [] })), { code: 1, lines: ["CBOM not made: the scanner found nothing"] });
  deepStrictEqual(write(() => {
    throw Object.assign(new Error("x"), { stderr: Buffer.from("SLF4J(W): none\nno such image\n at A\n") });
  }), { code: 1, lines: ["CBOM not made: no such image at A"] });
  strictEqual(existsSync(join(root, "cbom.json")), false);
  deepStrictEqual(readdirSync(join(root, "build")), []);
});

test("anything else is a usage error", () => {
  for (const args of [[], ["write"], ["write", "a", "b"], ["read", "a", "b", "c"]]) strictEqual(run(args, root).code, 2, args.join(" "));
});

test("every cryptography call in this checkout is one the scanner reads or the script knows", () => {
  // The scanner's own rules cover these, measured on 2026-12-28; a new kind of call belongs here or in UNSCANNED.
  const scannerReads = ['MessageDigest("SHA-256")', 'MessageDigest("SHA-1")', 'Mac("HmacSHA256")', "Cipher(TRANSFORMATION)", "SecretKeyFactory(ALGORITHM)",
    'Signature("SHA256withECDSA")', 'KeyFactory("EC")', 'KeyPairGenerator("EC")', 'SSLContext("TLS")'];
  const files = readdirSync(join(ROOT, "app"), { recursive: true }).filter((f) => f.endsWith(".java"));
  const sources = Object.fromEntries(files.map((f) => [`app/${f}`, readFileSync(join(ROOT, "app", f), "utf8")]));
  const { lacks } = cbom({ ...INPUT, scanned: { components: [] }, sources }, BUILD);
  strictEqual(lacks.length > 30, true, "the calls were read");
  deepStrictEqual(lacks.filter((line) => !scannerReads.includes(line.slice(line.indexOf(" ") + 1))), []);
});

// The Package stage's block, run as Jenkins runs it (sh -xe), with a stand-in node that makes the list or fails.
const packageStep = (made) => {
  const jenkinsfile = readFileSync(join(ROOT, "Jenkinsfile"), "utf8");
  const at = jenkinsfile.indexOf("if node bin/cbom.mjs write dist/jclaw-bundle.zip dist/jclaw-sbom.cdx.json dist/jclaw-cbom.cdx.json; then");
  const block = jenkinsfile.slice(jenkinsfile.lastIndexOf("sh '''", at) + 6, jenkinsfile.indexOf("'''", at));
  const home = mkdtempSync(join(tmpdir(), "cbom-step-"));
  try {
    mkdirSync(join(home, "dist"));
    mkdirSync(join(home, "stub"));
    for (const f of ["jclaw-cbom.cdx.json", "jclaw-cbom.html", "jclaw-sbom.html"]) writeFileSync(join(home, "dist", f), "earlier build");
    writeFileSync(join(home, "stub/node"), `#!/bin/sh\n${made ? 'for last; do :; done; echo new > "$last"' : "exit 1"}\n`);
    chmodSync(join(home, "stub/node"), 0o755);
    const { status } = spawnSync("/bin/sh", ["-xe", "-c", block], { cwd: home, env: { PATH: `${join(home, "stub")}:/usr/bin:/bin` } });
    return [status, Object.fromEntries(readdirSync(join(home, "dist")).sort().map((f) => [f, readFileSync(join(home, "dist", f), "utf8").trim()]))];
  } finally {
    rmSync(home, { recursive: true, force: true });
  }
};

test("a build that cannot make the list still packages, and never ships an earlier build's", () => {
  deepStrictEqual(packageStep(true), [0, { "jclaw-cbom.cdx.json": "new", "jclaw-cbom.html": "new", "jclaw-sbom.html": "earlier build" }]);
  deepStrictEqual(packageStep(false), [0, { "jclaw-sbom.html": "earlier build" }]);
});
