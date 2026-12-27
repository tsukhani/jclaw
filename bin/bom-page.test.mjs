import { deepStrictEqual, match, strictEqual } from "node:assert";
import { test } from "node:test";

import { page } from "./bom-page.mjs";

const metadata = { timestamp: "2026-12-28T00:00:00Z", component: { name: "JClaw", version: "1.2.3" },
  properties: [{ name: "jclaw:commit", value: "abcdef0123456789" }, { name: "jclaw:sidecarPackagesResolved", value: "2026-12-25" }] };
const part = (ref, name, scope, more = {}) => ({ type: "library", "bom-ref": ref, name, version: "1.0", scope, licenses: [{ expression: "MIT" }],
  properties: [{ name: "jclaw:delivery", value: `via ${name}` }], ...more });
const SBOM = page({ metadata, dependencies: [{ ref: "a", dependsOn: ["b"] }], components: [
  part("a", "alpha", "required", { group: "org.a", externalReferences: [{ type: "website", url: "https://a.example" }] }),
  part("b", "<script>alert(1)</script>", "required", { version: undefined, licenses: [{ license: { name: "A & B" } }],
    externalReferences: [{ type: "website", url: "javascript:alert(1)" }] }),
  part("c", "gamma", "optional")] });
const asset = (name, vulnerable, algorithmProperties, places) => ({ type: "cryptographic-asset", "bom-ref": name, name,
  evidence: { occurrences: places.map(([location, line]) => ({ location, line })) }, cryptoProperties: { assetType: "algorithm", algorithmProperties },
  properties: [{ name: "jclaw:quantumVulnerable", value: vulnerable }, { name: "jclaw:quantumReason", value: `why ${name}` }] });
const CBOM = page({ metadata, dependencies: [], components: [
  asset("AES-256-GCM", "no", { primitive: "ae", cryptoFunctions: ["encrypt", "decrypt"], nistQuantumSecurityLevel: 5 }, [["app/A.java", 3]]),
  asset("EC-secp256r1", "yes", { primitive: "pke", curve: "secp256r1", cryptoFunctions: ["keygen"], nistQuantumSecurityLevel: 0 }, [["app/B.java", 1], ["app/B.java", 2]]),
  { ...part("l", "bc", undefined), properties: [{ name: "jclaw:cryptographyUsed", value: "TLS, MAC" }] }] });
const text = (html) => html.replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim();
const rows = (html) => [...html.matchAll(/<tr><th scope="row">(.*?)<\/tr>/g)].map((m) => text(m[1]));

test("the component page lists what ships apart from what an install adds, with each one's relations", () => {
  deepStrictEqual(rows(SBOM), [
    "&lt;script&gt;alert(1)&lt;/script&gt; not stated A &amp; B via &lt;script&gt;alert(1)&lt;/script&gt; Used by 1 org.a:alpha 1.0",
    "org.a:alpha 1.0 MIT via alpha Uses 1 &lt;script&gt;alert(1)&lt;/script&gt;",
    "gamma 1.0 MIT via gamma"]);
  match(SBOM, /<h1>Components of JClaw 1\.2\.3<\/h1><p>Commit abcdef012345, 2026-12-28\./);
  match(SBOM, /<h2>In the release bundle <span class="n">2<\/span>/);
  match(SBOM, /<h2>Added on the machine <span class="n">1<\/span>/);
  match(SBOM, /resolved on 2026-12-25/);
});

test("the cryptography page puts what a quantum computer breaks first and says where each asset is used", () => {
  deepStrictEqual(rows(CBOM), ["EC-secp256r1 public key, secp256r1 make keys Vulnerable why EC-secp256r1 0 2 places app/B.java:1 app/B.java:2",
    "AES-256-GCM authenticated encryption encrypt, decrypt Not vulnerable why AES-256-GCM 5 1 place app/A.java:3", "bc 1.0 MIT TLS, MAC"]);
  match(CBOM, /<p>1 asset of 2 could be broken by a large quantum computer\.<\/p>/);
  match(CBOM, /advice, not a compliance decision/);
});

test("a page loads nothing, and a name or address from the list runs nothing", () => {
  for (const html of [SBOM, CBOM]) {
    strictEqual(/<(link|img|iframe|object|embed)\b|\bsrc=|@import|url\(/i.test(html), false);
    match(html, /content="default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'"/);
    strictEqual(html.split("<script>").length, 2, "its own script alone");
  }
  deepStrictEqual([...SBOM.matchAll(/href="([^"]*)"/g)].map((m) => m[1]), ["https://a.example"]);
});
