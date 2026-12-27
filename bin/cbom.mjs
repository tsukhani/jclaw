#!/usr/bin/env node
// The release's cryptography list, a CycloneDX CBOM (JF-1623): what cbomkit's scanner finds in app/, what it misses
// there, and the bundled libraries that do cryptography. Contract and exit codes: bin/README.md.

import { execFileSync } from "node:child_process";
import { cpSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { basename, dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { describe, head } from "./sbom.mjs";

const USAGE = "usage: cbom.mjs write <bundle zip> <sbom> <cbom>";
// v2.4.0, pinned by digest: what a release publishes must not change with a tag.
const SCANNER = "ghcr.io/cbomkit/cbomkit-action@sha256:e8a8cfbfbfe47c9e277bd7ab689f645314b838325216b1bc110f83f9cadcb38d";
const SCAN_MS = 5 * 60_000;
// The scanner takes 14 s over the files these name and 157 s over all of app/, for the same findings (2026-12-28).
const USES_CRYPTO = /\b(java\.security|javax\.crypto|javax\.net\.ssl|org\.bouncycastle|play\.libs\.Crypto)\b/;
const CALL = /\b(AlgorithmParameters|CertificateFactory|Cipher|KDF|KEM|KeyAgreement|KeyFactory|KeyGenerator|KeyManagerFactory|KeyPairGenerator|KeyStore|Mac|MessageDigest|SSLContext|SecretKeyFactory|Signature|TrustManagerFactory)\.getInstance\(("[^"]*"|[\w.]+)?|\bnew (JcaContentSignerBuilder)\(("[^"]*"|[\w.]+)?|\b(Crypto\.sign)\(/g;

const algorithm = (primitive, cryptoFunctions, more = {}) => ({ assetType: "algorithm", algorithmProperties: { primitive, ...more, cryptoFunctions } });
const TLS = ["TLS", { assetType: "protocol", protocolProperties: { type: "tls" } }];
const HMAC = ["HMAC-SHA-256", algorithm("mac", ["tag"])];
/** The calls the scanner has no rule for, by their text: each one's asset. */
const UNSCANNED = {
  'KDF("HKDF-SHA256")': ["HKDF-SHA-256", algorithm("kdf", ["keyderive"])],
  'JcaContentSignerBuilder("SHA256withECDSA")': ["ECDSA-SHA-256", algorithm("signature", ["sign"])],
  'CertificateFactory("X.509")': ["X.509 certificate", { assetType: "certificate", certificateProperties: { certificateFormat: "X.509" } }],
  'KeyStore("PKCS12")': ["PKCS #12 key store", { assetType: "related-crypto-material", relatedCryptoMaterialProperties: { type: "other", format: "PKCS12" } }],
  "KeyFactory(algorithm)": ["TLS private key", { assetType: "related-crypto-material", relatedCryptoMaterialProperties: { type: "private-key", format: "PKCS#8" } }],
  "KeyManagerFactory(KeyManagerFactory.getDefaultAlgorithm)": TLS,
  "TrustManagerFactory(TrustManagerFactory.getDefaultAlgorithm)": TLS,
  "Crypto.sign": HMAC,
};

const SHOR = "A quantum computer running Shor's algorithm breaks it.";
const GROVER = "Grover's algorithm at most halves its strength.";
// FIPS 203's categories compare with a key search on AES or a collision search on SHA-2; 0 is below every one.
const NIST_LEVEL = [[/^AES-128/, 1], [/^SHA-256$/, 2], [/^AES-192/, 3], [/^SHA-384$/, 4], [/^AES-256/, 5], [/^(SHA-1|MD5)$/, 0]];
const PUBLIC_KEY = /^(RSA|DSA|DH|EC|ECDSA|ECDH|EdDSA|Ed25519|Ed448|X25519|X448)(?![A-Za-z])/;

/** Whether a quantum computer breaks the asset, why, and its NIST security category where one is known. */
export function quantum({ name, cryptoProperties: { assetType, algorithmProperties: { primitive } = {} } }) {
  if (assetType === "protocol") return { vulnerable: true, why: "Shor's algorithm breaks its certificates and classical key exchange." };
  if (assetType === "certificate" || name === "TLS private key") return { vulnerable: true, why: "Its key is RSA or elliptic-curve, which Shor's algorithm breaks." };
  if (PUBLIC_KEY.test(name) || ["signature", "pke", "key-agree"].includes(primitive)) return { vulnerable: true, why: SHOR, level: 0 };
  const level = NIST_LEVEL.find(([pattern]) => pattern.test(name))?.[1];
  const why = level === 0 ? "Weak even without a quantum computer, so fit only where no attacker gains from a collision." : GROVER;
  return { vulnerable: false, why, level };
}

/** Each cryptography call in `text`, a Java source, as `{ line, call }`; one in a comment line is none. */
export function callsIn(text) {
  return text.split("\n").flatMap((source, i) => (/^\s*(\*|\/[/*])/.test(source) ? [] : [...source.matchAll(CALL)].map((m) =>
    ({ line: i + 1, call: m[5] ?? `${m[1] ?? m[3]}(${m[2] ?? m[4] ?? ""})` }))));
}

/**
 * The CBOM of the release `build` describes, and the calls it lacks as `path:line call`. `scanned` is the scanner's
 * own, `sources` the text of each file it read, by path, and `libraries` the SBOM components that do cryptography.
 */
export function cbom({ scanned, sources, nginx, conf, libraries }, build) {
  const assets = new Map();
  const add = (name, cryptoProperties, foundBy, occurrences) => {
    const key = cryptoProperties.algorithmProperties?.curve ? `${name}:${cryptoProperties.algorithmProperties.curve}` : name;
    const asset = assets.get(key) ?? { name, cryptoProperties: structuredClone(cryptoProperties), foundBy: new Set(), at: new Map() };
    const functions = asset.cryptoProperties.algorithmProperties?.cryptoFunctions;
    for (const f of cryptoProperties.algorithmProperties?.cryptoFunctions ?? []) if (!functions.includes(f)) functions.push(f);
    asset.foundBy.add(foundBy);
    for (const o of occurrences) asset.at.set(`${o.location}:${o.line}`, o);
    assets.set(key, asset);
  };

  // Its keys, salts and IVs are left out: it called an EC key pair a secret key and gave an app secret a size of 72.
  for (const c of (scanned.components ?? []).filter((x) => x.cryptoProperties.assetType !== "related-crypto-material")) {
    const occurrences = c.evidence.occurrences.map(({ location, line }) => ({ location: location.replace(/^.*?\bsrc\/app\//, "app/"), line }));
    if (!c.name.startsWith("AES-128-")) {
      add(c.name, c.cryptoProperties, "cbomkit", occurrences);
      continue;
    }
    // "AES/GCM/NoPadding" names no key size, for which the scanner assumes 128: the class's own KEY_BYTES says.
    for (const o of occurrences) {
      const bits = 8 * Number(/\bKEY_BYTES = (\d+);/.exec(sources[o.location] ?? "")?.[1] ?? 0);
      const properties = structuredClone(c.cryptoProperties);
      delete properties.oid;
      delete properties.algorithmProperties.parameterSetIdentifier;
      if (bits) properties.algorithmProperties.parameterSetIdentifier = String(bits);
      add(c.name.replace("-128", bits ? `-${bits}` : ""), properties, "cbomkit", [o]);
    }
  }
  const seen = new Set([...assets.values()].flatMap((a) => [...a.at.keys()]));
  const lacks = [];
  for (const [location, text] of Object.entries(sources)) {
    for (const { line, call } of callsIn(text)) {
      if (seen.has(`${location}:${line}`)) continue;
      const known = UNSCANNED[call];
      if (known) add(...known, "bin/cbom.mjs", [{ location, line }]);
      else lacks.push(`${location}:${line} ${call}`);
    }
  }
  const at = (text, pattern) => text.split("\n").findIndex((line) => pattern.test(line)) + 1;
  const secret = at(conf, /^application\.secret=/);
  if (secret) add(...HMAC, "bin/cbom.mjs", [{ location: "conf/application.conf", line: secret }]);
  const protocols = at(nginx, /^\s*ssl_protocols /);
  for (const [, version] of (nginx.split("\n")[protocols - 1] ?? "").matchAll(/TLSv([\d.]+)/g)) {
    add(`TLS ${version}`, { assetType: "protocol", protocolProperties: { type: "tls", version } }, "bin/cbom.mjs",
      [{ location: "conf/nginx.example.conf", line: protocols }]);
  }

  const components = [...assets].sort(([a], [b]) => (a < b ? -1 : 1)).map(([key, asset]) => {
    const { vulnerable, why, level } = quantum(asset);
    const properties = asset.cryptoProperties;
    if (level !== undefined && properties.algorithmProperties) properties.algorithmProperties.nistQuantumSecurityLevel = level;
    return {
      type: "cryptographic-asset",
      "bom-ref": `crypto:${key}`,
      name: asset.name,
      evidence: { occurrences: [...asset.at.values()].sort((a, b) => a.location.localeCompare(b.location) || a.line - b.line) },
      cryptoProperties: properties,
      properties: [{ name: "jclaw:quantumVulnerable", value: vulnerable ? "yes" : "no" }, { name: "jclaw:quantumReason", value: why },
        { name: "jclaw:foundBy", value: [...asset.foundBy].sort().join(", ") }],
    };
  });
  const libs = libraries.map(({ component: c, apis }) => ({ type: c.type, "bom-ref": c["bom-ref"], ...(c.group && { group: c.group }), name: c.name,
    ...(c.version && { version: c.version }), licenses: c.licenses, ...(c.purl && { purl: c.purl }),
    properties: [{ name: "jclaw:cryptographyUsed", value: apis.join(", ") }] }));
  const all = [...components, ...libs];
  return {
    lacks,
    bom: {
      ...head(build, "cbom"),
      components: all,
      dependencies: [{ ref: "jclaw", dependsOn: all.map((c) => c["bom-ref"]).sort() }],
      compositions: [{ aggregate: "incomplete", assemblies: ["jclaw"] }],
    },
  };
}

const APIS = {
  encryption: ["javax/crypto/Cipher", "org/bouncycastle/crypto/"],
  "key derivation": ["javax/crypto/SecretKeyFactory", "javax/crypto/KDF"],
  MAC: ["javax/crypto/Mac"],
  signatures: ["java/security/Signature", "java/security/KeyPairGenerator"],
  TLS: ["javax/net/ssl/SSLContext", "javax/net/ssl/SSLEngine", "javax/net/ssl/SSLSocket"],
};

/** The kinds of cryptography `classes`, a jar's class files end to end, name the JDK's or Bouncy Castle's types for. */
export const apisIn = (classes) => Object.entries(APIS).filter(([, types]) => types.some((type) => classes.includes(type))).map(([api]) => api);

const unzip = (...args) => {
  try {
    return execFileSync("unzip", args, { maxBuffer: 1 << 30, stdio: ["ignore", "pipe", "pipe"] });
  } catch (error) {
    // 11 is "no file matched", a jar that holds no class.
    if (error.status === 11) return Buffer.alloc(0);
    throw error;
  }
};

const filesUnder = (dir, suffix) => readdirSync(dir, { recursive: true }).filter((path) => path.endsWith(suffix)).sort();

function librariesOf(jars, sbom) {
  const byFile = new Map(sbom.components.flatMap((c) => c.properties.filter((p) => p.name === "jclaw:file").map((p) => [basename(p.value), c])));
  return filesUnder(jars, ".jar").flatMap((path) => {
    const component = byFile.get(basename(path));
    const apis = component ? apisIn(unzip("-p", join(jars, path), "*.class")) : [];
    return apis.length > 0 ? [{ component, apis }] : [];
  });
}

/** Runs the scanner, with no network, over `sources`; it reads a folder as a project only when it holds `src`. */
function scan(work, root, sources) {
  const repo = join(work, "repo");
  for (const path of Object.keys(sources)) cpSync(join(root, path), join(repo, "src", path));
  writeFileSync(join(repo, "build.gradle.kts"), "");
  mkdirSync(join(repo, "build/classes"), { recursive: true });
  unzip("-q", join(work, "bundle/jclaw/precompiled/classes.jar"), "-d", join(repo, "build/classes"));
  mkdirSync(join(work, "out"));
  const env = { GITHUB_WORKSPACE: "/work/repo", CBOMKIT_OUTPUT_DIR: "/work/out", CBOMKIT_LANGUAGES: "java",
    CBOMKIT_JAVA_JAR_DIR: "/work/bundle", CBOMKIT_GENERATE_MODULE_CBOMS: "false" };
  execFileSync("docker", ["run", "--rm", "--network", "none", "--user", `${process.getuid()}:${process.getgid()}`, "-v", `${work}:/work`,
    ...Object.entries(env).flatMap(([name, value]) => ["-e", `${name}=${value}`]), "--entrypoint", "java", SCANNER,
    // A user the image does not know has the home "?", which the scanner reads as a wildcard and fails on.
    "-Duser.home=/work/home", "-Xmx4g", "-jar", "/cbomkit-action/CBOMkit-action.jar"], { stdio: ["ignore", "ignore", "pipe"], timeout: SCAN_MS });
  return JSON.parse(readFileSync(join(work, "out/cbom.json"), "utf8"));
}

function write(root, [zip, sbom, out], scanner) {
  const read = (path) => readFileSync(join(root, path), "utf8");
  const sources = Object.fromEntries(filesUnder(join(root, "app"), ".java").map((path) => [`app/${path}`, read(`app/${path}`)])
    .filter(([, text]) => USES_CRYPTO.test(text)));
  mkdirSync(join(root, "build"), { recursive: true });
  const work = mkdtempSync(join(root, "build/cbom-"));
  try {
    unzip("-q", join(root, zip), "*.jar", "-d", join(work, "bundle"));
    const scanned = scanner(work, root, sources);
    // It exits 0 having read nothing, as it does for a folder layout it does not know.
    if (!scanned.components?.length) throw new Error("the scanner found nothing");
    const { bom, lacks } = cbom({ scanned, sources, nginx: read("conf/nginx.example.conf"), conf: read("conf/application.conf"),
      libraries: librariesOf(join(work, "bundle"), JSON.parse(read(sbom))) }, describe(root));
    writeFileSync(join(root, out), `${JSON.stringify(bom, null, 1)}\n`);
    const assets = bom.components.filter((c) => c.cryptoProperties).length;
    return { code: 0, lines: [`Wrote ${out}: ${assets} cryptographic assets and ${bom.components.length - assets} libraries`,
      ...lacks.map((call) => `CBOM lacks ${call}`)] };
  } finally {
    rmSync(work, { recursive: true, force: true });
  }
}

export function run([command, ...files], root = join(dirname(fileURLToPath(import.meta.url)), ".."), scanner = scan) {
  if (command !== "write" || files.length !== 3) return { code: 2, lines: [USAGE] };
  try {
    return write(root, files, scanner);
  } catch (error) {
    return { code: 1, lines: [`CBOM not made: ${(error.stderr?.toString().replace(/^SLF4J.*$/gm, "").trim() || error.message).replace(/\s+/g, " ").slice(0, 300)}`] };
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const { code, lines } = run(process.argv.slice(2));
  (code === 2 ? console.error : console.log)(lines.join("\n"));
  process.exitCode = code;
}
