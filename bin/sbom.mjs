#!/usr/bin/env node
// The release's component list, a CycloneDX SBOM (JF-1199): `write` makes it from what thirdPartyNotices gathered and
// the outside-bundle inventory, and `check` names each jar a built zip carries that it lacks. Contract and exit codes:
// bin/README.md.

import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { readFileSync, writeFileSync } from "node:fs";
import { basename, join } from "node:path";
import { fileURLToPath } from "node:url";

const USAGE = "usage: sbom.mjs write <sbom> | check <sbom> <zip>...";
const JCLAW = "https://github.com/tsukhani/jclaw";
const BUNDLE = "in the release bundle";
const FILE = "jclaw:file";
// The inventory's image packages belong to the Docker image, which is not a file of the release.
const OUTSIDE = { "sidecar-package": "library", "bundled-binary": "library", "first-use-download": "application" };

// Single words the inventory records where a component states no more, and which SPDX knows as no license.
const FAMILIES = new Set(["BSD", "GPL", "LGPL", "AGPL", "NOASSERTION"]);

/** isSpdxExpression's rule in gradle/third-party-notices.gradle.kts, less an expression naming only a license family. */
const isExpression = (text) => {
  const tokens = text.match(/[^\s()]+/g) ?? [];
  return tokens.length % 2 === 1 && tokens.every((t, i) => (i % 2 === 1) === ["AND", "OR", "WITH"].includes(t) && !FAMILIES.has(t));
};

/** `alternatives`, any one of which may be chosen, as CycloneDX takes them: one SPDX expression, or else plain names. */
export function licensesOf(alternatives) {
  if (alternatives.length === 0) return undefined;
  if (!alternatives.every(isExpression)) return alternatives.map((name) => ({ license: { name } }));
  const grouped = (a) => (alternatives.length > 1 && / (AND|OR) /.test(a) ? `(${a})` : a);
  return [{ expression: alternatives.map(grouped).join(" OR ") }];
}

const purl = (type, path, version, qualifiers = "") =>
  `pkg:${type}/${path.map(encodeURIComponent).join("/")}@${encodeURIComponent(version)}${qualifiers}`;

function component(type, name, version, { group, ref, url, licenses = [], sha256, source, scope = "required", about }) {
  return {
    type,
    "bom-ref": ref ?? url ?? `${name}@${version}`,
    ...(group && { group }),
    name,
    // The notices write "-" where a component states no version.
    ...(version !== "-" && { version }),
    scope,
    ...(sha256 && { hashes: [{ alg: "SHA-256", content: sha256 }] }),
    licenses: licensesOf(licenses),
    ...(url && { purl: url }),
    ...(source && { externalReferences: [{ type: "website", url: source }] }),
    properties: Object.entries(about).filter(([, value]) => value).map(([key, value]) => ({ name: key, value })),
  };
}

function jarComponent(jar) {
  const about = { "jclaw:delivery": BUNDLE, [FILE]: jar.file };
  const common = { licenses: jar.licenses, sha256: jar.sha256, source: jar.source, about };
  if (!jar.artifact) return component("library", jar.name, jar.version, { ...common, ref: `jar:${jar.file}` });
  const stem = `${jar.artifact}-${jar.version}-`;
  const classifier = jar.file.startsWith(stem) ? `classifier=${encodeURIComponent(jar.file.slice(stem.length, -4))}&` : "";
  const url = purl("maven", [jar.group, jar.artifact], jar.version, `?${classifier}type=jar`);
  return component("library", jar.artifact, jar.version, { ...common, group: jar.group, url });
}

function npmComponent(pkg) {
  return component("library", pkg.name, pkg.version, { licenses: pkg.licenses, source: pkg.source,
    url: purl("npm", pkg.name.split("/"), pkg.version), about: { "jclaw:delivery": `${BUNDLE}, compiled into the web interface` } });
}

/** One component for each version of an inventory entry, optional since an install adds it outside the bundle. */
function outsideComponents(entry) {
  return entry.versions.map((version) => component(OUTSIDE[entry.kind], entry.name, version, {
    licenses: [entry.license], source: entry.source?.split(" and ")[0], scope: "optional",
    ...(entry.kind === "sidecar-package" ? { url: purl("pypi", [entry.name], version) } : { ref: `${entry.kind}:${entry.name}@${version}` }),
    about: { "jclaw:delivery": entry.install, "jclaw:usedBy": entry.usedBy.join(", "), "jclaw:bundledIn": entry.bundledIn?.join(", ") },
  }));
}

/** What an install downloads that neither the notices nor the inventory lists: the browser and the Java runtime. */
function downloads(shipped) {
  const browsers = (shipped.browsers?.browsers ?? []).filter((b) => b.name.startsWith("chromium") && b.installByDefault);
  return [
    ...browsers.map((b) => component("application", b.title ?? b.name, b.browserVersion, { scope: "optional",
      licenses: ["BSD-3-Clause"], source: "https://www.chromium.org",
      about: { "jclaw:delivery": `Downloaded by Playwright when the browser tool first runs (revision ${b.revision})` } })),
    component("platform", "Azul Zulu JRE", "25", { scope: "optional", licenses: ["GPL-2.0-only WITH Classpath-exception-2.0"],
      source: "https://www.azul.com/downloads/", about: { "jclaw:delivery":
        "Downloaded by the installer, which takes the newest 25 release of that day unless told to use the host's Java" } }),
  ];
}

/** What opens a list of the release `build` describes, `kind` telling its serial number from another list's. */
export function head(build, kind) {
  const id = createHash("sha256").update(`${kind} ${build.version} ${build.commit}`).digest("hex");
  return {
    $schema: "http://cyclonedx.org/schema/bom-1.6.schema.json",
    bomFormat: "CycloneDX",
    specVersion: "1.6",
    serialNumber: `urn:uuid:${id.slice(0, 8)}-${id.slice(8, 12)}-5${id.slice(13, 16)}-a${id.slice(17, 20)}-${id.slice(20, 32)}`,
    version: 1,
    metadata: {
      timestamp: build.time,
      tools: { components: [{ type: "application", name: `jclaw bin/${kind}.mjs` }] },
      component: { type: "application", "bom-ref": "jclaw", name: "JClaw", version: build.version,
        purl: `pkg:github/tsukhani/jclaw@v${build.version}`, licenses: licensesOf(["MIT"]),
        externalReferences: [{ type: "vcs", url: JCLAW }] },
      properties: [{ name: "jclaw:commit", value: build.commit }],
    },
  };
}

/** The SBOM of the release `build` describes: its version, commit, commit time and the Node.js Playwright's driver carries. */
export function sbom(shipped, inventory, build) {
  const jars = shipped.jars.map(jarComponent);
  const packages = shipped.packages.map(npmComponent);
  const own = [
    ...shipped.skills.map((s) => component("data", s.name, s.version, { ref: `skill:${s.name}`, licenses: s.licenses,
      source: s.source, about: { "jclaw:delivery": `${BUNDLE}, as a skill` } })),
    ...shipped.files.map((f) => component("file", f.name, f.version, { ref: `file:${f.path}`, licenses: f.licenses,
      sha256: f.sha256, source: f.source, about: { "jclaw:delivery": BUNDLE, [FILE]: f.path } })),
    component("application", "Node.js", build.node, { licenses: ["MIT"], source: "https://nodejs.org",
      url: purl("generic", ["node"], build.node), about: { "jclaw:delivery": `${BUNDLE}, inside Playwright's driver-bundle jar` } }),
  ];
  const entries = inventory.components.filter((e) => e.kind in OUTSIDE);
  const outside = entries.map((entry) => ({ entry, components: outsideComponents(entry) }));
  const fetched = downloads(shipped);
  const sidecars = [...new Set(entries.filter((e) => e.kind === "sidecar-package").flatMap((e) => e.usedBy))].sort()
    .map((name) => component("application", `jclaw-sidecar-${name}`, build.version, { ref: `sidecar:${name}`, licenses: ["MIT"],
      about: { "jclaw:delivery": `${BUNDLE}; its Python packages are resolved when it first starts` } }));

  const edges = new Map();
  const link = (from, to) => edges.set(from, new Set([...(edges.get(from) ?? []), ...to]));
  const refs = (list) => list.map((c) => c["bom-ref"]);
  const ofModule = Map.groupBy(shipped.jars.map((jar, i) => ({ jar, ref: jars[i]["bom-ref"] })).filter(({ jar }) => jar.artifact),
    ({ jar }) => `${jar.group}:${jar.artifact}:${jar.version}`);
  const known = (modules) => modules.flatMap((m) => ofModule.get(m)?.map((x) => x.ref) ?? []);
  for (const [module, brought] of Object.entries(shipped.graph)) {
    for (const from of module ? known([module]) : ["jclaw"]) link(from, known(brought).filter((ref) => ref !== from));
  }
  const framework = shipped.jars.flatMap((jar, i) => (jar.framework ? [jars[i]["bom-ref"]] : []));
  const play = shipped.jars.flatMap((jar, i) => (/^play-[\d.]+\.jar$/.test(jar.file) ? [jars[i]["bom-ref"]] : []));
  for (const ref of play) link(ref, framework.filter((other) => other !== ref));
  link("jclaw", [...play, ...refs(packages), ...refs(own), ...refs(fetched), ...refs(sidecars),
    ...outside.filter(({ entry }) => entry.kind === "first-use-download").flatMap(({ components }) => refs(components))]);
  // Several versions and several sidecars leave open which takes which, so such a package names its sidecars and is
  // linked to none.
  for (const { entry, components } of outside.filter((o) => o.entry.kind === "sidecar-package")) {
    if (components.length > 1 && entry.usedBy.length > 1) continue;
    for (const name of entry.usedBy) link(`sidecar:${name}`, refs(components));
  }

  const components = [...jars, ...packages, ...own, ...fetched, ...sidecars, ...outside.flatMap((o) => o.components)];
  const listed = new Set(refs(components));
  for (const { entry, components: binaries } of outside.filter((o) => o.entry.kind === "bundled-binary" && o.components.length === 1)) {
    for (const wheel of entry.bundledIn ?? []) {
      const [, name, versions] = /^(\S+) (.+)$/.exec(wheel) ?? [];
      for (const ref of (versions ?? "").split(", ").map((v) => purl("pypi", [name ?? ""], v))) if (listed.has(ref)) link(ref, refs(binaries));
    }
  }
  const front = head(build, "sbom");
  front.metadata.properties.push({ name: "jclaw:sidecarPackagesResolved", value: inventory.sources.sidecars.resolved });
  return {
    ...front,
    components,
    dependencies: [...edges].map(([ref, on]) => ({ ref, dependsOn: [...on].sort() })),
    compositions: [{ aggregate: "incomplete", dependencies: ["jclaw"] },
      { aggregate: "unknown", dependencies: components.map((c) => c["bom-ref"]).filter((ref) => !edges.has(ref)) }],
  };
}

/** The jars in `entries`, a zip's paths, that `bom` lists no file of that name for; JClaw's own classes are no component. */
export function missingJars(bom, entries) {
  const listed = new Set(bom.components.flatMap((c) => c.properties.filter((p) => p.name === FILE).map((p) => basename(p.value))));
  return entries.filter((path) => path.endsWith(".jar") && !/^[^/]+\/precompiled\//.test(path) && !listed.has(basename(path)));
}

const only = (text, pattern, what) => {
  const found = pattern.exec(text)?.[1];
  if (!found) throw new Error(`no ${what} found`);
  return found;
};

/** What `sbom` needs to know of the checkout at `root`. */
export function describe(root) {
  const read = (path) => readFileSync(join(root, path), "utf8");
  const [commit, time] = execFileSync("git", ["log", "-1", "--format=%H %cI"], { cwd: root, encoding: "utf8" }).trim().split(" ");
  return {
    version: only(read("conf/application.conf"), /^application\.version=(\S+)/m, "application.version"),
    node: only(read("app/services/browser/PlaywrightNode.java"), /\bVERSION = "([\d.]+)"/, "PlaywrightNode.VERSION"),
    commit,
    time,
  };
}

export function run([command, file, ...zips], root = process.cwd()) {
  if (command === "write" && file && zips.length === 0) {
    const json = (path) => JSON.parse(readFileSync(join(root, path), "utf8"));
    const bom = sbom(json("build/shipped-components.json"), json("gradle/third-party-outside-bundle.json"), describe(root));
    writeFileSync(join(root, file), `${JSON.stringify(bom, null, 1)}\n`);
    return { code: 0, lines: [`Wrote ${file}: ${bom.components.length} components of JClaw ${bom.metadata.component.version}`] };
  }
  if (command === "check" && file && zips.length > 0) {
    const bom = JSON.parse(readFileSync(join(root, file), "utf8"));
    const lines = zips.flatMap((zip) => {
      const paths = execFileSync("unzip", ["-Z1", join(root, zip)], { encoding: "utf8", maxBuffer: 1 << 28 }).split("\n");
      return missingJars(bom, paths).map((path) => `SBOM lacks ${path} of ${basename(zip)}`);
    });
    return lines.length > 0 ? { code: 1, lines } : { code: 0, lines: [`The SBOM lists every jar of ${zips.map((z) => basename(z)).join(" and ")}`] };
  }
  return { code: 2, lines: [USAGE] };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const { code, lines } = run(process.argv.slice(2));
  (code === 2 ? console.error : console.log)(lines.join("\n"));
  process.exitCode = code;
}
