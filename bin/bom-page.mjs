#!/usr/bin/env node
// A release's component or cryptography list as one web page that loads nothing (JF-1623). Contract: bin/README.md.

import { readFileSync, writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

const USAGE = "usage: bom-page.mjs <sbom or cbom> <html>";
const ENTITIES = { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" };
const esc = (text) => String(text ?? "").replace(/[&<>"']/g, (c) => ENTITIES[c]);
const about = (c, key) => c.properties?.find((p) => p.name === `jclaw:${key}`)?.value;
const labelOf = (c) => `${c.group ? `${c.group}:` : ""}${c.name}${c.version ? ` ${c.version}` : ""}`;
const licenses = (c) => (c.licenses ?? []).map((l) => l.expression ?? l.license.id ?? l.license.name).join(" or ");

const list = (summary, items) => (items.length === 0 ? "" : `<details><summary>${esc(summary)}</summary><ul>${items.map((i) => `<li>${esc(i)}</li>`).join("")}</ul></details>`);
const count = (n, one, many = `${one}s`) => `${n.toLocaleString("en-US")} ${n === 1 ? one : many}`;

function nameCell(c) {
  const site = c.externalReferences?.find((r) => r.type === "website" && r.url.startsWith("https://"))?.url;
  const label = esc(`${c.group ? `${c.group}:` : ""}${c.name}`);
  return site ? `<a href="${esc(site)}" rel="noreferrer">${label}</a>` : label;
}

/** `rows` of cells, which are HTML, under `heads`; the first cell of a row is its header. */
function table(title, heads, rows) {
  const body = rows.map(([first, ...rest]) => `<tr><th scope="row">${first}</th>${rest.map((cell) => `<td>${cell}</td>`).join("")}</tr>`).join("\n");
  return `<section><h2>${esc(title)} <span class="n">${rows.length.toLocaleString("en-US")}</span></h2><div class="wide"><table>
<thead><tr>${heads.map((h) => `<th scope="col">${esc(h)}</th>`).join("")}</tr></thead>
<tbody>${body}</tbody></table></div></section>`;
}

const PLAIN = { ae: "authenticated encryption", drbg: "random numbers", kdf: "key derivation", mac: "message authentication", pke: "public key",
  "related-crypto-material": "key material", digest: "hash", keyderive: "derive keys", keygen: "make keys", tag: "authenticate" };
const plain = (term) => PLAIN[term] ?? term;

const byName = (a, b) => labelOf(a).localeCompare(labelOf(b), "en", { numeric: true });

function components(bom) {
  const labels = new Map(bom.components.map((c) => [c["bom-ref"], labelOf(c)]));
  const brings = new Map(bom.dependencies.map((d) => [d.ref, d.dependsOn]));
  const neededBy = Map.groupBy(bom.dependencies.flatMap((d) => d.dependsOn.map((on) => ({ on, by: d.ref }))), (e) => e.on);
  const named = (refs) => refs.flatMap((ref) => labels.get(ref) ?? []).sort((a, b) => a.localeCompare(b, "en"));
  const rows = (scope) => bom.components.filter((c) => c.scope === scope).sort(byName).map((c) => {
    const on = named(brings.get(c["bom-ref"]) ?? []);
    const by = named((neededBy.get(c["bom-ref"]) ?? []).map((e) => e.by));
    return [nameCell(c), esc(c.version ?? "not stated"), esc(licenses(c)), esc(about(c, "delivery")),
      list(`Uses ${on.length}`, on) + list(`Used by ${by.length}`, by)];
  });
  const heads = ["Component", "Version", "License", "How it arrives", "Relations"];
  const resolved = bom.metadata.properties.find((p) => p.name === "jclaw:sidecarPackagesResolved")?.value;
  return {
    title: "Components",
    intro: ["Every component in the release bundle, and what an install adds to it on the machine.",
      ...(resolved ? [`Python package versions are those resolved on ${resolved}. A machine resolves its own when it first needs them.`] : [])],
    sections: [table("In the release bundle", heads, rows("required")), table("Added on the machine", heads, rows("optional"))],
  };
}

function cryptography(bom) {
  const assets = bom.components.filter((c) => c.cryptoProperties);
  const vulnerable = (c) => about(c, "quantumVulnerable") === "yes";
  const rows = assets.sort((a, b) => vulnerable(b) - vulnerable(a) || byName(a, b)).map((c) => {
    const { assetType, algorithmProperties: algorithm } = c.cryptoProperties;
    const places = c.evidence.occurrences.map((o) => `${o.location}:${o.line}`);
    return [esc(c.name), esc([plain(algorithm?.primitive ?? assetType), algorithm?.curve].filter(Boolean).join(", ")), esc((algorithm?.cryptoFunctions ?? []).map(plain).join(", ")),
      `<strong class="${vulnerable(c) ? "bad" : "ok"}">${vulnerable(c) ? "Vulnerable" : "Not vulnerable"}</strong><br>${esc(about(c, "quantumReason"))}`,
      esc(algorithm?.nistQuantumSecurityLevel ?? "not known"), list(count(places.length, "place"), places)];
  });
  const libraries = bom.components.filter((c) => !c.cryptoProperties).sort(byName)
    .map((c) => [nameCell(c), esc(c.version ?? "not stated"), esc(licenses(c)), esc(about(c, "cryptographyUsed"))]);
  return {
    title: "Cryptography",
    intro: [`${count(assets.filter(vulnerable).length, "asset")} of ${assets.length} could be broken by a large quantum computer.`,
      "These labels are advice, not a compliance decision. A NIST category runs from 1 to 5, and 0 is below all of them."],
    sections: [table("What JClaw's own code and configuration use", ["Asset", "Kind", "Used to", "Quantum computer", "NIST category", "Where"], rows),
      table("Bundled libraries that do cryptography", ["Library", "Version", "License", "Kinds"], libraries)],
  };
}

const STYLE = `:root{color-scheme:light dark;--page:#fff;--text:#1f2328;--line:#d0d7de;--soft:#f6f8fa;--bad:#a40e26;--ok:#116329;--link:#0550ae}
@media(prefers-color-scheme:dark){:root{--page:#121212;--text:#f0f6fc;--line:#3d444d;--soft:#1c2128;--bad:#ff9492;--ok:#6fdd8b;--link:#79c0ff}}
body{background:var(--page);color:var(--text);font:16px/1.5 system-ui,sans-serif;max-width:84rem;margin:0 auto;padding:1.5rem}
h1{margin:0}h2{font-size:1.2rem;margin:2rem 0 .5rem}.n{font-weight:400;opacity:.8}a{color:var(--link)}
input{font:inherit;padding:.4rem .6rem;width:min(24rem,100%);box-sizing:border-box;border:1px solid #768390;border-radius:6px}
.wide{overflow-x:auto}table{border-collapse:collapse;width:100%;font-size:.9rem}
th,td{text-align:left;vertical-align:top;padding:.45rem .6rem;border-bottom:1px solid var(--line);overflow-wrap:anywhere;min-width:6rem}
thead th{background:var(--soft)}tbody th{font-weight:600}.bad{color:var(--bad)}.ok{color:var(--ok)}summary{padding:.2rem 0}ul{margin:.3rem 0;padding-left:1.1rem}`;
const SCRIPT = `const box=document.getElementById("q"),shown=document.getElementById("shown"),rows=[...document.querySelectorAll("tbody tr")].map(r=>[r,r.textContent.toLowerCase()]);
box.addEventListener("input",()=>{const q=box.value.trim().toLowerCase();let n=0;for(const[r,t]of rows)if(!(r.hidden=!t.includes(q)))n++;shown.textContent=n+" of "+rows.length+" rows shown"});`;

/** The page of `bom`: a cryptography list when it holds a cryptographic asset, else a component list. */
export function page(bom) {
  const { title, intro, sections } = bom.components.some((c) => c.cryptoProperties) ? cryptography(bom) : components(bom);
  const { component, timestamp, properties } = bom.metadata;
  const name = `${title} of ${component.name} ${component.version}`;
  const commit = properties.find((p) => p.name === "jclaw:commit")?.value ?? "";
  return `<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'">
<title>${esc(name)}</title><style>${STYLE}</style></head><body>
<header><h1>${esc(name)}</h1><p>Commit ${esc(commit.slice(0, 12))}, ${esc(timestamp.slice(0, 10))}. This page loads nothing from the network.</p>
${intro.map((text) => `<p>${esc(text)}</p>`).join("\n")}</header>
<main><p><label for="q">Find a row</label><br><input id="q" type="search" autocomplete="off"></p><p id="shown" role="status"></p>
${sections.join("\n")}</main><script>${SCRIPT}</script></body></html>
`;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const [bom, html, ...rest] = process.argv.slice(2);
  if (!html || rest.length > 0) {
    console.error(USAGE);
    process.exitCode = 2;
  } else {
    writeFileSync(html, page(JSON.parse(readFileSync(bom, "utf8"))));
    console.log(`Wrote ${html}`);
  }
}
