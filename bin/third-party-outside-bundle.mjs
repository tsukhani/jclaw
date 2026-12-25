#!/usr/bin/env node
// Writes gradle/third-party-outside-bundle.json: what an install puts in place outside the release bundle, with each
// component's license — the sidecars' Python packages and the native binaries those packages bundle, the Docker
// image's OS packages, and what Playwright and sherpa-onnx download on first use — for THIRD-PARTY-NOTICES.md (JF-594).
// Contract and exit codes: bin/README.md.

import { spawnSync } from "node:child_process";
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { homedir, tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { constants, gunzipSync, inflateRawSync } from "node:zlib";

import { browsersPath, lockedDriverVersion, pinnedRevisions } from "./playwright-chromium.mjs";

const PROJECT_ROOT = resolve(fileURLToPath(import.meta.url), "..", "..");
export const INVENTORY = join("gradle", "third-party-outside-bundle.json");
export const KINDS = ["sidecar-package", "bundled-binary", "image-package", "first-use-download"];
const SHERPA_USES = ["JVM-native speech engine", "voice detector"];
// Each section owns the components it writes, so rewriting one keeps every other section's.
const SECTIONS = {
  sidecars: (c) => c.kind === "sidecar-package" || c.kind === "bundled-binary",
  image: (c) => c.kind === "image-package",
  playwright: (c) => c.kind === "first-use-download" && (c.usedBy ?? []).includes("browser tool"),
  sherpa: (c) => c.kind === "first-use-download" && (c.usedBy ?? []).some((u) => SHERPA_USES.includes(u)),
};
const DEFAULT_IMAGE = "ghcr.io/tsukhani/jclaw";
const IMAGE_PLATFORMS = ["linux/amd64", "linux/arm64"];
const TRIPLETS = { "linux/amd64": "x86_64-linux-gnu", "linux/arm64": "aarch64-linux-gnu" };
// PyPI asks automated clients to name themselves; this names the job and nothing about who runs it.
const USER_AGENT = "license-inventory";
// JF-594's cap: a binary inside a wheel this large is not read; the zip directory still is, through range requests.
const WHOLE_READ_CAP = 200 * 1024 * 1024;
const WHEEL_PLATFORMS = ["macos-arm64", "linux-x86_64"];
const PYPI_SIMPLE = "https://pypi.org/simple";
const PLAYWRIGHT_CDN = "https://cdn.playwright.dev/dbazure/download/playwright/builds/ffmpeg";
// linux-arm64 is the published image's second platform (IMAGE_PLATFORMS), which downloads its own build; macos-x86_64
// and windows-x86_64 are install.sh's Intel Mac and install.ps1's Windows, where Playwright gives ARM64 the win64 build.
const PLAYWRIGHT_ZIPS = {
  "macos-arm64": ["ffmpeg-mac-arm64.zip", "ffmpeg-mac"], "macos-x86_64": ["ffmpeg-mac.zip", "ffmpeg-mac"],
  "linux-x86_64": ["ffmpeg-linux.zip", "ffmpeg-linux"], "linux-arm64": ["ffmpeg-linux-arm64.zip", "ffmpeg-linux"],
  "windows-x86_64": ["ffmpeg-win64.zip", "ffmpeg-win64.exe"],
};
// macos-arm64, linux-x86_64 and linux-arm64, by sherpa-onnx's own names (services.voice.SherpaNative).
const SHERPA_PLATFORMS = ["osx-aarch64", "linux-x64", "linux-aarch64"];

const USAGE = `Usage: node bin/third-party-outside-bundle.mjs [--only <sections>] [--image <ref>]
       node bin/third-party-outside-bundle.mjs --check

  (none)            rewrite ${INVENTORY}: every section, reading uv, PyPI, the image, Playwright's builds and sherpa-onnx's
  --only <list>     rewrite only these comma-separated sections (sidecars, image, playwright, sherpa), keeping the others
  --image <ref>     the image to read (default ${DEFAULT_IMAGE}:v<the version in conf/application.conf>)
  --check           read nothing outside the clone; exit 1 when ${INVENTORY} is malformed, carries a reason, or
                    differs from what a sidecar declares or sets

Exit: 0 written or valid, 1 a component has no license, an unknown binary, or --check found a problem, 2 a tool or
network call failed.`;

// ── Licenses ─────────────────────────────────────────────────────────────────────────────────────────────────────────

/** GPL, LGPL or AGPL, any version, with or without an exception: the epic's GPL family (JF-519, 2026-12-03). */
export function isGplFamily(term) {
  const t = term.trim().replace(/^\(+|\)+$/g, "");
  return /^(?:GNU\s+)?(?:A|L)?GPL(?:\b|[-\dv+])/i.test(t) || /\b(?:Affero|Lesser|Library)? ?General Public License\b/i.test(t);
}

/** Splits an SPDX or Debian license expression into its alternatives, each the set of terms one must accept. */
export function alternatives(expression) {
  const tokens = expression.replace(/\(/g, " ( ").replace(/\)/g, " ) ").split(/\s+/).filter(Boolean);
  let at = 0;
  const parseOr = () => {
    let result = parseAnd();
    while (/^or$/i.test(tokens[at] ?? "")) {
      at++;
      result = [...result, ...parseAnd()];
    }
    return result;
  };
  const parseAnd = () => {
    let result = parseTerm();
    while (/^and$/i.test(tokens[at] ?? "")) {
      at++;
      const right = parseTerm();
      result = result.flatMap((a) => right.map((b) => [...a, ...b]));
    }
    return result;
  };
  const parseTerm = () => {
    if (tokens[at] === "(") {
      at++;
      const inner = parseOr();
      if (tokens[at] === ")") at++;
      return inner;
    }
    const words = [];
    while (at < tokens.length && !/^(?:and|or|\(|\))$/i.test(tokens[at])) words.push(tokens[at++]);
    return [[words.join(" ")]];
  };
  const result = parseOr();
  return at < tokens.length ? [[expression]] : result;
}

/** True when every way to take the license accepts a GPL-family one: the epic's copyleft-only. */
export function isCopyleftOnly(expression) {
  if (!expression) return false;
  return alternatives(expression).every((terms) => terms.some(isGplFamily));
}

const TEXT_LICENSES = [
  ["AGPL-3.0", /GNU AFFERO GENERAL PUBLIC LICENSE Version 3/i],
  ["LGPL-3.0", /GNU LESSER GENERAL PUBLIC LICENSE Version 3/i],
  ["LGPL-2.1", /GNU LESSER GENERAL PUBLIC LICENSE Version 2\.1/i],
  ["LGPL-2.0", /GNU LIBRARY GENERAL PUBLIC LICENSE Version 2/i],
  ["GPL-3.0", /GNU GENERAL PUBLIC LICENSE Version 3/i],
  ["GPL-2.0", /GNU GENERAL PUBLIC LICENSE Version 2/i],
  ["Apache-2.0", /Apache License,? Version 2\.0/i],
  ["MPL-2.0", /Mozilla Public License,? (?:Version|v\.?) ?2\.0/i],
  ["MIT", /Permission is hereby granted, free of charge, to any person obtaining a copy/i],
  ["ISC", /Permission to use, copy, modify, and\/or distribute this software for any purpose with or without fee/i],
  ["BSD-3-Clause", /Redistribution and use in source and binary forms, with or without modification, are permitted.{0,900}(?:Neither the name|may not be used to endorse|names of (?:its|the) contributors may)/i],
  ["BSD-2-Clause", /Redistribution and use in source and binary forms, with or without modification, are permitted/i],
  ["PSF-2.0", /PYTHON SOFTWARE FOUNDATION LICENSE VERSION 2/i],
  ["Unlicense", /This is free and unencumbered software released into the public domain/i],
  ["CC0-1.0", /CC0 1\.0 Universal/i],
  ["BSL-1.0", /Boost Software License - Version 1\.0/i],
  ["LicenseRef-NVIDIA-Proprietary", /LICENSE AGREEMENT FOR NVIDIA SOFTWARE DEVELOPMENT KITS|NVIDIA (?:CORPORATION )?SOFTWARE LICENSE AGREEMENT/i],
  ["Zlib", /This software is provided 'as-is', without any express or implied warranty.{0,600}must not be misrepresented/i],
];

/** The license a license file's text states first, as an SPDX id; null when it matches none this knows. */
export function identifyLicenseText(text) {
  const flat = text.replace(/[#*]+/g, " ").replace(/\s+/g, " ");
  let best = null;
  for (const [id, rx] of TEXT_LICENSES) {
    const m = rx.exec(flat);
    if (m && (best === null || m.index < best.index)) best = { id, index: m.index };
  }
  return best?.id ?? null;
}

const CLASSIFIERS = [
  [/:: MIT License$/, "MIT"], [/:: MIT No Attribution License/, "MIT-0"],
  [/:: Apache Software License$/, "Apache-2.0"], [/:: BSD License$/, "BSD"],
  [/:: ISC License/, "ISC"], [/:: Python Software Foundation License$/, "PSF-2.0"],
  [/:: Mozilla Public License 2\.0/, "MPL-2.0"], [/:: Mozilla Public License 1\.1/, "MPL-1.1"],
  [/:: The Unlicense/, "Unlicense"], [/:: Boost Software License 1\.0/, "BSL-1.0"],
  [/:: zlib\/libpng License/, "Zlib"], [/:: Historical Permission Notice and Disclaimer/, "HPND"],
  [/:: Eclipse Public License 2\.0/, "EPL-2.0"], [/:: Eclipse Public License 1\.0/, "EPL-1.0"],
  [/:: Academic Free License/, "AFL-3.0"], [/:: CC0 1\.0 Universal/, "CC0-1.0"], [/:: Public Domain$/, "LicenseRef-Public-Domain"],
  [/:: GNU Affero General Public License v3 or later/, "AGPL-3.0-or-later"], [/:: GNU Affero General Public License v3$/, "AGPL-3.0-only"],
  [/:: GNU Lesser General Public License v3 or later/, "LGPL-3.0-or-later"], [/:: GNU Lesser General Public License v3 /, "LGPL-3.0-only"],
  [/:: GNU Lesser General Public License v2 or later/, "LGPL-2.0-or-later"], [/:: GNU Lesser General Public License v2 /, "LGPL-2.0-only"],
  [/:: GNU Library or Lesser General Public License/, "LGPL"],
  [/:: GNU General Public License v3 or later/, "GPL-3.0-or-later"], [/:: GNU General Public License v3 /, "GPL-3.0-only"],
  [/:: GNU General Public License v2 or later/, "GPL-2.0-or-later"], [/:: GNU General Public License v2 /, "GPL-2.0-only"],
  [/:: GNU General Public License \(GPL\)/, "GPL"], [/:: Other\/Proprietary License/, "LicenseRef-Proprietary"],
];

/** The licenses Trove classifiers name, as SPDX ids where one fits, in their order. */
export function classifierLicenses(classifiers) {
  const out = [];
  for (const c of classifiers) {
    if (!c.startsWith("License ::")) continue;
    const hit = CLASSIFIERS.find(([rx]) => rx.test(c));
    const id = hit ? hit[1] : c.split("::").pop().trim();
    if (id !== "OSI Approved" && !out.includes(id)) out.push(id);
  }
  return out;
}

const SPDX_ID = /^(?:[A-Za-z][A-Za-z0-9.+]*-[A-Za-z0-9.+-]+|MIT|ISC|Zlib|Unlicense|0BSD|NOASSERTION|HPND|Libpng|libtiff|curl|X11)$/;

/** A short declared license name, or an expression of them, as SPDX where the mapping is clear; otherwise as declared. */
export function normalizeLicenseName(name) {
  const n = name.trim();
  if (/\s(?:AND|OR)\s/.test(n)) return n.split(/\s+(AND|OR)\s+/).map((part, i) => (i % 2 ? part : normalizeLicenseName(part))).join(" ");
  if (/\sWITH\s/.test(n) || SPDX_ID.test(n.replace(/[()]/g, ""))) return n;
  const l = n.toLowerCase().replace(/[\s,_-]+/g, " ").trim();
  const table = [
    [/^mit( license)?$|^expat$/, "MIT"],
    [/^apache( software)?( license)?( version)? ?2(\.0)?$|^apache 2\.0 license$|^asl 2(\.0)?$/, "Apache-2.0"],
    [/^apache( software)?( license)?$/, "Apache-2.0"],
    [/^(new |revised |modified )?bsd 3 clause( license)?$|^3 clause bsd( license)?$|^bsd 3$|^(new|revised|modified) bsd( license)?$/, "BSD-3-Clause"],
    [/^(simplified |freebsd )?bsd 2 clause( license)?$|^2 clause bsd( license)?$|^simplified bsd$/, "BSD-2-Clause"],
    [/^bsd( license)?$/, "BSD"],
    [/^isc( license)?$/, "ISC"],
    [/^psf( license)?$|^python software foundation( license)?$|^psf 2\.0$/, "PSF-2.0"],
    [/^mpl ?2(\.0)?$|^mozilla public license 2\.0$/, "MPL-2.0"],
    [/^unlicense$|^the unlicense$/, "Unlicense"],
    [/^nvidia proprietary( software)?( license)?$/, "LicenseRef-NVIDIA-Proprietary"],
    [/^lgpl ?v?3\+?$|^lgplv3$/, "LGPL-3.0"],
    [/^lgpl ?v?2\.1\+?$/, "LGPL-2.1"],
    [/^gpl ?v?3\+?$|^gplv3$|^gnu gpl v?3$/, "GPL-3.0"],
    [/^gpl ?v?2\+?$|^gplv2$/, "GPL-2.0"],
  ];
  const hit = table.find(([rx]) => rx.test(l));
  return hit ? hit[1] : n;
}

/** A package's license from its core metadata: PEP 639's License-Expression, then License, then classifiers. */
export function licenseFromMetadata(info) {
  const expression = (info.license_expression ?? "").trim();
  if (expression) return { license: expression, from: "License-Expression" };
  const declared = (info.license ?? "").trim();
  if (declared && !/^(unknown|none|n\/a|other|license|see license( file)?|dual license)$/i.test(declared)) {
    const long = declared.includes("\n") || declared.length > 100;
    const named = long ? identifyLicenseText(declared) : normalizeLicenseName(declared);
    if (named) return { license: named, from: "License" };
  }
  const classified = classifierLicenses(info.classifiers ?? []);
  if (classified.length) return { license: classified.join(" OR "), from: "classifiers" };
  return null;
}

const DEBIAN_NAMES = [
  [/^(L|A)?GPL-(\d(?:\.\d)?)\+$/i, (m) => `${m[1] ? m[1].toUpperCase() : ""}GPL-${m[2].includes(".") ? m[2] : `${m[2]}.0`}-or-later`],
  [/^(L|A)?GPL-(\d(?:\.\d)?)$/i, (m) => `${m[1] ? m[1].toUpperCase() : ""}GPL-${m[2].includes(".") ? m[2] : `${m[2]}.0`}-only`],
  [/^Expat$/i, () => "MIT"], [/^BSD-(\d)-clause$/i, (m) => `BSD-${m[1]}-Clause`],
  [/^public-domain$/i, () => "LicenseRef-Public-Domain"], [/^MPL-(\d\.\d)\+?$/i, (m) => `MPL-${m[1]}`],
];

function debianTerm(word) {
  if (/^(and|or)$/i.test(word)) return word.toUpperCase();
  const bare = word.replace(/[()]/g, "");
  for (const [rx, to] of DEBIAN_NAMES) {
    const m = rx.exec(bare);
    if (m) return word.replace(bare, to(m));
  }
  return word;
}

/**
 * A Debian copyright-format license line as an SPDX-style expression: names mapped where the mapping is one to one,
 * and a comma before "and" or "or" read as the format's lower-precedence separator, so "GPL-2+ or AFL-2.1, and MIT"
 * is (GPL-2.0-or-later OR AFL-2.1) AND MIT.
 */
export function debianLicense(expression) {
  const convert = (part) => part.trim().split(/\s+/).map(debianTerm).join(" ");
  const wrap = (text, inner) => (new RegExp(`\\s${inner}\\s`).test(text) ? `(${text})` : text);
  const ors = expression.trim().split(/,\s*or\s+/i);
  return ors.map((alternative) => {
    const ands = alternative.split(/,\s*and\s+/i).map(convert);
    const joined = ands.length > 1 ? ands.map((a) => wrap(a, "OR")).join(" AND ") : ands[0];
    return ors.length > 1 ? wrap(joined, "AND") : joined;
  }).join(" OR ");
}

/** The license an FFmpeg build reports, from its `-L` text, its configuration flags or its libavutil string. */
export function ffmpegLicense(text) {
  const avutil = /(nonfree and unredistributable|(?:L?GPL) version (?:3|2\.1|2) or later)/.exec(text);
  if (avutil) {
    return {
      "nonfree and unredistributable": "LicenseRef-FFmpeg-nonfree", "GPL version 3 or later": "GPL-3.0-or-later",
      "GPL version 2 or later": "GPL-2.0-or-later", "LGPL version 3 or later": "LGPL-3.0-or-later",
      "LGPL version 2.1 or later": "LGPL-2.1-or-later",
    }[avutil[1]];
  }
  const flat = text.replace(/\s+/g, " ");
  if (/This version of ffmpeg has nonfree parts compiled in/i.test(flat)) return "LicenseRef-FFmpeg-nonfree";
  const lesser = /GNU Lesser General Public License/i.test(flat);
  const general = /GNU General Public License/i.test(flat);
  if (lesser || general) {
    const v3 = /version 3 of the License/i.test(flat);
    if (lesser) return v3 ? "LGPL-3.0-or-later" : "LGPL-2.1-or-later";
    return v3 ? "GPL-3.0-or-later" : "GPL-2.0-or-later";
  }
  const config = /--prefix=[^\0\n]*/.exec(text)?.[0] ?? "";
  if (!config) return null;
  if (/--enable-nonfree\b/.test(config)) return "LicenseRef-FFmpeg-nonfree";
  const gpl = /--enable-gpl\b/.test(config);
  const v3 = /--enable-version3\b/.test(config);
  if (gpl) return v3 ? "GPL-3.0-or-later" : "GPL-2.0-or-later";
  return v3 ? "LGPL-3.0-or-later" : "LGPL-2.1-or-later";
}

// ── Sidecar declarations ─────────────────────────────────────────────────────────────────────────────────────────────

/** PEP 503's normalized form, which uv.lock and PyPI's JSON API both key packages by. */
export const normalizeName = (name) => name.toLowerCase().replace(/[-_.]+/g, "-");

function stripTomlComment(line) {
  let quote = null;
  for (let i = 0; i < line.length; i++) {
    const c = line[i];
    if (quote) {
      if (c === quote) quote = null;
    } else if (c === '"' || c === "'") {
      quote = c;
    } else if (c === "#") {
      return line.slice(0, i);
    }
  }
  return line;
}

/** The body of a PEP 723 `script` block, or null when the file has none. */
export function scriptBlock(text) {
  const m = /^# \/\/\/ script\s*$([\s\S]*?)^# \/\/\/\s*$/m.exec(text);
  if (!m) return null;
  return m[1].split("\n").map((l) => l.replace(/^# ?/, "")).join("\n");
}

/** The requirements a pyproject.toml's or a script block's `dependencies` array declares, each as written. */
export function declaredRequirements(toml) {
  const text = toml.split("\n").map(stripTomlComment).join("\n");
  const start = /^dependencies\s*=\s*\[/m.exec(text);
  if (!start) return [];
  const strings = [];
  let quote = null;
  let current = "";
  for (let i = start.index + start[0].length; i < text.length; i++) {
    const c = text[i];
    if (quote) {
      if (c === quote) {
        strings.push(current.trim());
        quote = null;
        current = "";
      } else {
        current += c;
      }
    } else if (c === '"' || c === "'") {
      quote = c;
    } else if (c === "]") {
      break;
    }
  }
  return strings;
}

const requirementName = (requirement) => /^\s*([A-Za-z0-9][A-Za-z0-9._-]*)/.exec(requirement)?.[1];

/** The package names a pyproject.toml's or a script block's `dependencies` array declares, normalized. */
export function declaredDependencies(toml) {
  return declaredRequirements(toml).map(requirementName).filter(Boolean).map(normalizeName);
}

/**
 * A requirement as the inventory's check compares it: PEP 503's name, the rest without whitespace, so only a change
 * to what is declared shows. gradle/third-party-notices.gradle.kts compares the same way.
 */
export function requirementKey(requirement) {
  const t = requirement.trim();
  const name = requirementName(t);
  return name ? `${normalizeName(name)}${t.slice(name.length).replace(/\s+/g, "")}` : t.replace(/\s+/g, "");
}

const RESOLUTION_TABLE = /^(?:tool\.uv(?:\.|$)|project\.optional-dependencies$|dependency-groups$)/;

/**
 * What else a pyproject.toml or a script block sets that steers what uv installs, beside its `dependencies`:
 * `requires-python`, and each line of its `[tool.uv]` tables (a git source among them), extras and dependency groups.
 * gradle/third-party-notices.gradle.kts reads them alike.
 */
export function resolutionSettings(toml) {
  let table = "";
  return toml.split("\n").map((l) => stripTomlComment(l).trim()).filter((line) => {
    const header = /^\[\[?\s*([^\]]+?)\s*\]\]?$/.exec(line);
    if (header) table = header[1].replace(/\s+/g, "");
    return line !== "" && (RESOLUTION_TABLE.test(table) || (line.startsWith("requires-python") && (table === "" || table === "project")));
  });
}

/** Every directory under sidecar/ with a pyproject.toml, as thirdPartyNotices finds them. */
export function sidecarNames(root = PROJECT_ROOT) {
  const dir = join(root, "sidecar");
  return readdirSync(dir, { withFileTypes: true }).filter((d) => d.isDirectory() && existsSync(join(dir, d.name, "pyproject.toml")))
    .map((d) => d.name).sort();
}

/** Every environment the sidecars resolve: each project, and each script carrying its own PEP 723 block. */
export function sidecarEnvironments(root = PROJECT_ROOT) {
  const out = [];
  const env = (sidecar, file, toml) => {
    const requirements = declaredRequirements(toml);
    return { sidecar, env: file === "pyproject.toml" ? sidecar : `${sidecar}/${file}`, file, requirements,
      declared: requirements.map(requirementName).filter(Boolean).map(normalizeName), settings: resolutionSettings(toml) };
  };
  for (const sidecar of sidecarNames(root)) {
    const dir = join(root, "sidecar", sidecar);
    out.push(env(sidecar, "pyproject.toml", readFileSync(join(dir, "pyproject.toml"), "utf8")));
    for (const file of readdirSync(dir).filter((f) => f.endsWith(".py")).sort()) {
      const block = scriptBlock(readFileSync(join(dir, file), "utf8"));
      if (block !== null) out.push(env(sidecar, file, block));
    }
  }
  return out;
}

// ── Wheels ───────────────────────────────────────────────────────────────────────────────────────────────────────────

/** Which of the two platforms the inventory covers a wheel installs on: "any" for a pure one, null for neither. */
export function wheelPlatform(file) {
  const tags = file.replace(/\.whl$/, "").split("-");
  const platform = tags[tags.length - 1];
  if (platform === "any") return "any";
  const parts = platform.split(".");
  if (parts.some((p) => /^macosx_\d+_\d+_(?:arm64|universal2)$/.test(p))) return "macos-arm64";
  if (parts.some((p) => /^(?:manylinux\w*|linux)_x86_64$/.test(p))) return "linux-x86_64";
  return null;
}

function pythonRank(file) {
  const tags = file.replace(/\.whl$/, "").split("-");
  const [python, abi] = tags.slice(-3);
  if (python.split(".").includes("cp312")) return 0;
  if (abi === "abi3") return 1;
  if (/\bpy3/.test(python)) return 2;
  return 3;
}

/**
 * The wheels each platform can install, by uv's likely pick: CPython 3.12, else abi3, else a pure one. Every wheel of
 * the best rank stays, since uv picks among them by the machine's OS release (numpy's macOS 11 wheel vendors OpenBLAS
 * and GCC's Fortran runtime, its macOS 14 one uses Accelerate).
 */
export function pickWheels(wheels) {
  const out = {};
  for (const w of wheels) {
    const file = decodeURIComponent(w.url.split("/").pop());
    const platform = wheelPlatform(file);
    if (!platform) continue;
    const rank = pythonRank(file) + (platform === "any" ? 10 : 0);
    for (const p of platform === "any" ? WHEEL_PLATFORMS : [platform]) {
      if (!out[p] || rank < out[p][0].rank) out[p] = [];
      if (out[p].length === 0 || rank === out[p][0].rank) out[p].push({ url: w.url, size: w.size ?? null, file, rank });
    }
  }
  return out;
}

/** An extension module Python imports, as opposed to a library or program the package carries. */
export function isExtensionModule(path) {
  return /\.(?:cpython-\d+\w*-[\w-]+|abi3|pypy\d+-[\w-]+)\.so$/.test(path);
}

export const isSharedLibrary = (base) => /\.(?:dylib|dll|exe)$/i.test(base) || /\.so(?:\.\d+)*$/.test(base) || /\.so\.\d/.test(base);

/**
 * The files of a wheel that may be native libraries or programs rather than Python: a shared library by name, or a
 * file marked executable that has no extension, which the caller confirms by its first bytes.
 */
export function nativeFiles(entries) {
  return entries.filter((e) => {
    const n = e.name;
    if (n.endsWith("/") || /\.dist-info\//.test(n) || /\.data\/scripts\//.test(n) || isExtensionModule(n)) return false;
    const base = n.split("/").pop();
    if (isSharedLibrary(base)) return true;
    return e.executable && !/\.[A-Za-z]\w*$/.test(base.replace(/[-.]\d[\d.]*$/, "")) && !/^(?:LICEN[CS]E|COPYING|NOTICE|README)/i.test(base);
  });
}

/** True when a file's first bytes are an ELF, Mach-O or PE header: a program or library, not a script or data. */
export function isNativeHeader(head) {
  if (head.length < 4) return false;
  const magic = head.readUInt32BE(0);
  return magic === 0x7f454c46 || [0xfeedface, 0xfeedfacf, 0xcefaedfe, 0xcffaedfe, 0xcafebabe].includes(magic)
    || (head[0] === 0x4d && head[1] === 0x5a);
}

// ── Zip and tar reading ──────────────────────────────────────────────────────────────────────────────────────────────

const HTTP_TRIES = 3;

async function request(url, headers = {}) {
  let last;
  for (let attempt = 0; attempt < HTTP_TRIES; attempt++) {
    try {
      const response = await fetch(url, { headers: { "User-Agent": USER_AGENT, ...headers }, signal: AbortSignal.timeout(120_000) });
      if (response.status === 404) return { status: 404, body: Buffer.alloc(0), headers: response.headers };
      if (response.ok) return { status: response.status, body: Buffer.from(await response.arrayBuffer()), headers: response.headers };
      last = new Error(`${url}: HTTP ${response.status}`);
    } catch (e) {
      last = e;
    }
    await new Promise((r) => setTimeout(r, 1000 * (attempt + 1)));
  }
  throw last;
}

/** Reads a zip's central directory through HTTP range requests, so a large wheel is never downloaded whole. */
export class RemoteZip {
  constructor(url, reader = (start, end) => request(url, { Range: `bytes=${start}-${end}` }), size = null) {
    this.url = url;
    this.reader = reader;
    this.size = size;
  }

  async range(start, end) {
    const r = await this.reader(start, end);
    if (r.status === 200 && r.body.length > end - start + 1) return r.body.subarray(start, end + 1);
    return r.body;
  }

  async entries() {
    if (this.size === null) {
      const r = await request(this.url, { Range: "bytes=0-0" });
      this.size = Number(/\/(\d+)$/.exec(r.headers.get("content-range") ?? "")?.[1] ?? r.body.length);
    }
    const tailStart = Math.max(0, this.size - 65_557);
    const tail = await this.range(tailStart, this.size - 1);
    const eocd = tail.lastIndexOf(Buffer.from([0x50, 0x4b, 0x05, 0x06]));
    if (eocd < 0) throw new Error(`${this.url}: no zip end record`);
    let count = tail.readUInt16LE(eocd + 10);
    let cdSize = tail.readUInt32LE(eocd + 12);
    let cdOffset = tail.readUInt32LE(eocd + 16);
    if (cdOffset === 0xffffffff || count === 0xffff || cdSize === 0xffffffff) {
      const locator = tail.lastIndexOf(Buffer.from([0x50, 0x4b, 0x06, 0x07]), eocd);
      const z64At = Number(tail.readBigUInt64LE(locator + 8));
      const z64 = await this.range(z64At, z64At + 55);
      count = Number(z64.readBigUInt64LE(32));
      cdSize = Number(z64.readBigUInt64LE(40));
      cdOffset = Number(z64.readBigUInt64LE(48));
    }
    const cd = cdOffset >= tailStart ? tail.subarray(cdOffset - tailStart, cdOffset - tailStart + cdSize)
      : await this.range(cdOffset, cdOffset + cdSize - 1);
    return parseCentralDirectory(cd, count);
  }

  /** The first bytes of a member, inflating only as much as those need. */
  async head(entry, bytes = 16) {
    const head = await this.range(entry.offset, entry.offset + 29);
    const dataStart = entry.offset + 30 + head.readUInt16LE(26) + head.readUInt16LE(28);
    const take = Math.min(entry.compressedSize, 4096);
    if (take === 0) return Buffer.alloc(0);
    const data = await this.range(dataStart, dataStart + take - 1);
    const out = entry.method === 8 ? inflateRawSync(data, { finishFlush: constants.Z_SYNC_FLUSH }) : data;
    return out.subarray(0, bytes);
  }

  async read(entry) {
    const head = await this.range(entry.offset, entry.offset + 29);
    const dataStart = entry.offset + 30 + head.readUInt16LE(26) + head.readUInt16LE(28);
    const data = entry.compressedSize ? await this.range(dataStart, dataStart + entry.compressedSize - 1) : Buffer.alloc(0);
    return entry.method === 8 ? inflateRawSync(data) : data;
  }
}

export function parseCentralDirectory(cd, count) {
  const out = [];
  let at = 0;
  for (let i = 0; i < count && at + 46 <= cd.length; i++) {
    if (cd.readUInt32LE(at) !== 0x02014b50) break;
    const madeBy = cd.readUInt16LE(at + 4);
    const method = cd.readUInt16LE(at + 10);
    let compressedSize = cd.readUInt32LE(at + 20);
    let size = cd.readUInt32LE(at + 24);
    const nameLength = cd.readUInt16LE(at + 28);
    const extraLength = cd.readUInt16LE(at + 30);
    const commentLength = cd.readUInt16LE(at + 32);
    const attributes = cd.readUInt32LE(at + 38);
    let offset = cd.readUInt32LE(at + 42);
    const name = cd.subarray(at + 46, at + 46 + nameLength).toString("utf8");
    const extra = cd.subarray(at + 46 + nameLength, at + 46 + nameLength + extraLength);
    for (let e = 0; e + 4 <= extra.length;) {
      const id = extra.readUInt16LE(e);
      const len = extra.readUInt16LE(e + 2);
      if (id === 0x0001) {
        let p = e + 4;
        if (size === 0xffffffff) { size = Number(extra.readBigUInt64LE(p)); p += 8; }
        if (compressedSize === 0xffffffff) { compressedSize = Number(extra.readBigUInt64LE(p)); p += 8; }
        if (offset === 0xffffffff) offset = Number(extra.readBigUInt64LE(p));
      }
      e += 4 + len;
    }
    const unixMode = (madeBy >> 8) === 3 ? attributes >>> 16 : 0;
    out.push({ name, method, compressedSize, size, offset, executable: (unixMode & 0o111) !== 0 && (unixMode & 0o170000) !== 0o040000 });
    at += 46 + nameLength + extraLength + commentLength;
  }
  return out;
}

/** The regular files of a tar stream, by path; GNU long names and pax paths included, symlinks into `links`. */
export function untar(buf, links = new Map()) {
  const out = new Map();
  let at = 0;
  let longName = null;
  while (at + 512 <= buf.length) {
    const header = buf.subarray(at, at + 512);
    if (header.every((b) => b === 0)) break;
    const str = (s, e) => header.subarray(s, e).toString("utf8").replace(/\0.*$/s, "");
    const size = parseInt(str(124, 136).trim() || "0", 8);
    const type = String.fromCharCode(header[156] || 48);
    const prefix = str(345, 500);
    const name = (longName ?? (prefix ? `${prefix}/${str(0, 100)}` : str(0, 100))).replace(/^\.\//, "").replace(/\/$/, "");
    longName = null;
    const body = buf.subarray(at + 512, at + 512 + size);
    if (type === "L") {
      longName = body.toString("utf8").replace(/\0.*$/s, "");
    } else if (type === "x") {
      const path = /\d+ path=([^\n]*)\n/.exec(body.toString("utf8"))?.[1];
      if (path) longName = path;
    } else if (type === "0" || type === "7") {
      out.set(name, body);
    } else if (type === "2") {
      links.set(name, str(157, 257));
    }
    at += 512 + Math.ceil(size / 512) * 512;
  }
  return out;
}

/** A path inside an unpacked tree with its symlinks followed, the way the image's own filesystem would. */
export function resolveIn(files, links, path) {
  let parts = path.split("/");
  for (let hops = 0; hops < 40; hops++) {
    const joined = parts.join("/");
    if (files.has(joined)) return files.get(joined);
    const i = parts.findIndex((_, n) => links.has(parts.slice(0, n + 1).join("/")));
    if (i < 0) return null;
    const target = links.get(parts.slice(0, i + 1).join("/"));
    const base = target.startsWith("/") ? [] : parts.slice(0, i);
    const next = [];
    for (const p of [...base, ...target.replace(/^\/+/, "").split("/"), ...parts.slice(i + 1)]) {
      if (p === "..") next.pop();
      else if (p && p !== ".") next.push(p);
    }
    parts = next;
  }
  return null;
}

// ── Runners ──────────────────────────────────────────────────────────────────────────────────────────────────────────

function run(cmd, args, opts = {}) {
  const r = spawnSync(cmd, args, { maxBuffer: 1 << 30, ...opts });
  if (r.error) throw new Error(`${cmd}: ${r.error.message}`);
  if (r.status !== 0 && !opts.allowFailure) {
    throw new Error(`${cmd} ${args.join(" ")}: exit ${r.status}: ${String(r.stderr ?? "").trim().slice(0, 600)}`);
  }
  return r;
}

async function pool(items, size, fn) {
  const results = new Array(items.length);
  let next = 0;
  await Promise.all(Array.from({ length: Math.min(size, items.length) }, async () => {
    while (next < items.length) {
      const i = next++;
      results[i] = await fn(items[i], i);
    }
  }));
  return results;
}

function tomlToJson(text) {
  const r = run("uv", ["run", "--no-project", "--quiet", "--python", ">=3.11", "python", "-I", "-c",
    "import json,sys,tomllib; json.dump(tomllib.loads(sys.stdin.read()), sys.stdout, default=str)"],
  { input: text, encoding: "utf8" });
  return JSON.parse(r.stdout);
}

// ── Sidecars ─────────────────────────────────────────────────────────────────────────────────────────────────────────

// Packages that state a license nowhere PyPI's metadata or their wheel and sdist show, read by hand.
const RECORDED_LICENSES = {
  "espeakng-loader": { license: "MIT", from: "LICENSE in its source repository, github.com/thewh1teagle/espeakng-loader (main, read 2026-12-03); its metadata and wheel state none" },
  "cuda-toolkit": { license: "NOASSERTION", from: "nothing states one: a metapackage whose wheel holds only metadata; the nvidia-* packages it pulls in are listed with their own" },
};

/** The lock's packages and, for each, the declared dependencies of its environment that pull it in. */
export function lockGraph(lock, declared) {
  const packages = new Map();
  for (const p of lock.package ?? []) packages.set(p.name, [...(packages.get(p.name) ?? []), p]);
  const edges = (name) => (packages.get(name) ?? [])
    .flatMap((p) => [...(p.dependencies ?? []), ...Object.values(p["optional-dependencies"] ?? {}).flat()])
    .map((d) => d.name).filter((n) => packages.has(n));
  const roots = new Set(declared);
  const via = new Map();
  for (const root of roots) {
    const seen = new Set([root]);
    const queue = [root];
    while (queue.length) {
      const name = queue.shift();
      if (!via.has(name)) via.set(name, new Set());
      if (name !== root) via.get(name).add(root);
      for (const next of edges(name)) {
        if (!seen.has(next)) {
          seen.add(next);
          queue.push(next);
        }
      }
    }
  }
  const out = [];
  for (const p of [...packages.values()].flat()) {
    const source = p.source ?? {};
    if (source.virtual || source.editable || source.directory) continue;
    out.push({ name: p.name, version: p.version, source, wheels: p.wheels ?? [], sdist: p.sdist ?? null,
      via: [...(via.get(p.name) ?? [])].sort(), direct: roots.has(p.name) });
  }
  return out;
}

function lockEnvironment(env, workdir) {
  const dir = join(workdir, env.env.replace(/\//g, "__"));
  mkdirSync(dir, { recursive: true });
  const from = join(PROJECT_ROOT, "sidecar", env.sidecar, env.file);
  copyFileSync(from, join(dir, env.file));
  const lockFile = env.file === "pyproject.toml" ? "uv.lock" : `${env.file}.lock`;
  const args = env.file === "pyproject.toml" ? ["lock", "--refresh", "--quiet"] : ["lock", "--refresh", "--quiet", "--script", env.file];
  run("uv", args, { cwd: dir, encoding: "utf8", env: { ...process.env, UV_NO_CONFIG: "1" } });
  return tomlToJson(readFileSync(join(dir, lockFile), "utf8"));
}

const pypiCache = new Map();
async function pypiInfo(name, version) {
  const key = `${name}@${version}`;
  if (!pypiCache.has(key)) {
    pypiCache.set(key, (async () => {
      const r = await request(`https://pypi.org/pypi/${name}/${version}/json`);
      if (r.status === 404) return null;
      return JSON.parse(r.body.toString("utf8")).info;
    })());
  }
  return pypiCache.get(key);
}

const LICENSE_FILE = /(?:^|\/)(?:LICEN[CS]E|COPYING|LICENSE[-_.]?\w*)(?:\.(?:txt|md|rst))?$/i;

/** The license a wheel or sdist states in the license file it ships, read when its metadata declares none. */
async function licenseFromFiles(pkg) {
  const wheels = [...pkg.wheels].sort((a, b) => (a.size ?? 0) - (b.size ?? 0));
  for (const w of wheels.slice(0, 1)) {
    const zip = new RemoteZip(w.url);
    const entries = await zip.entries();
    const files = entries.filter((e) => /\.dist-info\//.test(e.name) && LICENSE_FILE.test(e.name.split(".dist-info/")[1]))
      .sort((a, b) => a.name.length - b.name.length);
    for (const f of files) {
      const id = identifyLicenseText((await zip.read(f)).toString("utf8"));
      if (id) return { license: id, from: `${f.name} in ${decodeURIComponent(w.url.split("/").pop())}` };
    }
  }
  if (pkg.sdist?.url && (pkg.sdist.size ?? 0) < 50 * 1024 * 1024 && /\.tar\.gz$/.test(pkg.sdist.url)) {
    const files = untar(gunzipSync((await request(pkg.sdist.url)).body));
    const candidates = [...files.keys()].filter((n) => /^[^/]+\/[^/]+$/.test(n) && LICENSE_FILE.test(n.split("/")[1]))
      .sort((a, b) => a.length - b.length);
    for (const n of candidates) {
      const id = identifyLicenseText(files.get(n).toString("utf8"));
      if (id) return { license: id, from: `${n} in ${decodeURIComponent(pkg.sdist.url.split("/").pop())}` };
    }
  }
  return null;
}

/** A package uv builds from a git repository: its pyproject.toml's license, else the repository's license file. */
async function licenseFromGit(source) {
  const m = /^https:\/\/github\.com\/([^/]+)\/([^/?#]+?)(?:\.git)?(?:\?([^#]*))?#([0-9a-f]{40})$/.exec(source.git);
  if (!m) return null;
  const [, owner, repo, query, commit] = m;
  const subdir = new URLSearchParams(query ?? "").get("subdirectory") ?? "";
  const raw = (path) => `https://raw.githubusercontent.com/${owner}/${repo}/${commit}/${path}`;
  const pyprojectPath = [subdir, "pyproject.toml"].filter(Boolean).join("/");
  const pyproject = await request(raw(pyprojectPath));
  if (pyproject.status === 200) {
    const project = tomlToJson(pyproject.body.toString("utf8")).project ?? {};
    const declared = typeof project.license === "string" ? project.license : project.license?.text;
    if (declared) return { license: normalizeLicenseName(declared), from: `${pyprojectPath} at ${commit.slice(0, 12)}` };
  }
  for (const dir of [subdir, ""].filter((d, i, a) => a.indexOf(d) === i)) {
    for (const file of ["LICENSE", "LICENSE.md", "LICENSE.txt", "COPYING"]) {
      const path = [dir, file].filter(Boolean).join("/");
      const r = await request(raw(path));
      if (r.status !== 200) continue;
      const id = identifyLicenseText(r.body.toString("utf8"));
      if (id) return { license: id, from: `${path} at ${commit.slice(0, 12)}` };
    }
  }
  return null;
}

async function sidecarSection(log) {
  const environments = sidecarEnvironments();
  const workdir = mkdtempSync(join(tmpdir(), "outside-bundle-"));
  const byName = new Map();
  const uvVersion = run("uv", ["--version"], { encoding: "utf8" }).stdout.trim();
  try {
    for (const env of environments) {
      const packages = lockGraph(lockEnvironment(env, workdir), env.declared);
      env.count = new Set(packages.map((p) => p.name)).size;
      log(`${env.env}: ${env.count} packages`);
      for (const p of packages) {
        if (!byName.has(p.name)) byName.set(p.name, { name: p.name, versions: new Map(), sidecars: new Set(), envs: new Map() });
        const entry = byName.get(p.name);
        if (!entry.versions.has(p.version)) entry.versions.set(p.version, p);
        entry.sidecars.add(env.sidecar);
        const before = entry.envs.get(env.env) ?? { direct: false, via: [] };
        entry.envs.set(env.env, { direct: before.direct || p.direct, via: [...new Set([...before.via, ...p.via])].sort() });
      }
    }
  } finally {
    rmSync(workdir, { recursive: true, force: true });
  }

  const components = [];
  const problems = [];
  const binaries = new Map();
  await pool([...byName.keys()].sort(), 8, async (name) => {
    const entry = byName.get(name);
    const versions = [...entry.versions.keys()].sort(compareVersions);
    const fromPypi = versions.filter((v) => entry.versions.get(v).source.registry === PYPI_SIMPLE);
    const newest = entry.versions.get((fromPypi.length ? fromPypi : versions).at(-1));
    const otherIndexes = [...new Set(versions.map((v) => entry.versions.get(v).source.registry).filter((r) => r && r !== PYPI_SIMPLE))].sort();
    let found;
    let source;
    if (newest.source.git) {
      found = await licenseFromGit(newest.source);
      source = newest.source.git.replace(/#.*$/, "");
    } else {
      const info = newest.source.registry === PYPI_SIMPLE ? await pypiInfo(name, newest.version) : null;
      found = (info && licenseFromMetadata(info)) ?? await licenseFromFiles(newest);
      source = [newest.source.registry === PYPI_SIMPLE ? `https://pypi.org/project/${name}/` : newest.source.registry, ...otherIndexes]
        .filter((v, i, a) => a.indexOf(v) === i).join(" and ");
    }
    found ??= RECORDED_LICENSES[name] ?? null;
    if (!found) problems.push(`${name} ${newest.version}: no license in its metadata, and no license file this recognizes in its wheel or sdist`);
    const component = {
      kind: "sidecar-package", name, versions, license: found?.license ?? null, licenseFrom: found?.from ?? null, source,
      usedBy: [...entry.sidecars].sort(),
      install: newest.source.git
        ? "uv builds it from this git repository into the sidecar's Python environment when the sidecar first starts"
        : `uv installs it from ${otherIndexes.length ? "these package indexes" : "PyPI"} into the sidecar's Python environment when the sidecar first starts`,
      copyleftOnly: isCopyleftOnly(found?.license),
    };
    const via = [...new Set([...entry.envs.values()].flatMap((e) => e.via))].sort();
    if (via.length) component.dependencyOf = via;
    components.push(component);

    for (const version of versions) {
      for (const found of await vendoredFiles(name, entry.versions.get(version), problems)) {
        const { known, file, wheel, zip } = found;
        if (!binaries.has(known.component)) binaries.set(known.component, { known, packages: new Map(), files: new Set(), sidecars: new Set(), probes: [] });
        const b = binaries.get(known.component);
        b.packages.set(name, [...new Set([...(b.packages.get(name) ?? []), version])].sort(compareVersions));
        b.files.add(`${name} ${version}: ${file.name}`);
        for (const s of entry.sidecars) b.sidecars.add(s);
        if (!known.probe || (known.probeFile && !known.probeFile.test(file.name))) continue;
        if ((wheel.size ?? 0) > WHOLE_READ_CAP) {
          problems.push(`${name} ${version}: ${file.name} not read, its wheel is over 200 MB`);
          continue;
        }
        const text = (await zip.read(file)).toString("latin1");
        const license = ffmpegLicense(text);
        if (!license) problems.push(`${name} ${version}: ${file.name} states no FFmpeg license this recognizes`);
        b.probes.push({ file: `${name} ${version}: ${file.name}`, platform: wheelPlatform(wheel.file), license,
          release: /(?:FFmpeg|ffmpeg) version (n?\d[\w.~-]*)/.exec(text)?.[1] ?? null,
          gplCodecs: /--prefix=[^\0]*/.exec(text)?.[0]?.match(/--enable-lib(?:x264|x265)\b/g) ?? [] });
      }
    }
  });

  for (const [name, b] of binaries) components.push(...binaryComponents(name, b, problems));

  const source = {
    resolved: today(), resolver: uvVersion,
    method: "uv lock --refresh on a copy of each sidecar's pyproject.toml, and uv lock --script --refresh on a copy of "
      + "each script with a PEP 723 block: uv's universal resolution, which does not depend on the machine it runs on, "
      + "against PyPI on the day it runs. The sidecars commit no lock: each machine resolves its own on first start.",
    wheelsRead: "the macOS arm64 and Linux x86_64 wheels of each locked version, through HTTP range reads of their zip directory",
    environments: Object.fromEntries(environments.map((e) => [e.env, { declares: e.requirements, settings: e.settings, packages: e.count }])),
  };
  return { components, problems, source };
}

const PLATFORM_NAMES = { "macos-arm64": "macOS arm64", "linux-x86_64": "Linux x86_64", any: "every platform" };

/** One component per license a bundled binary's builds report; a library nobody probes takes its recorded license. */
function binaryComponents(name, b, problems) {
  const groups = new Map();
  for (const probe of b.probes.filter((p) => p.license)) groups.set(probe.license, [...(groups.get(probe.license) ?? []), probe]);
  if (groups.size === 0) groups.set(b.known.license ?? null, []);
  const sidecars = [...b.sidecars].sort();
  const pkgs = [...b.packages.keys()].sort();
  const bundledIn = [...b.packages].map(([n, v]) => `${n} ${v.join(", ")}`).sort();
  return [...groups].map(([license, probes]) => {
    if (!license) problems.push(`${name}: no license read`);
    const platforms = [...new Set(probes.map((p) => PLATFORM_NAMES[p.platform]))].sort();
    const releases = [...new Set(probes.map((p) => p.release).filter(Boolean))].sort(compareVersions);
    const component = {
      kind: "bundled-binary", name: groups.size > 1 ? `${name}, ${platforms.join(" and ")}` : name,
      versions: releases.length ? releases : bundledIn.map((p) => `as bundled in ${p}`),
      license, licenseFrom: probes.length ? `the build's own license string, read from ${probes.map((p) => p.file).sort().join("; ")}` : b.known.from,
      source: b.known.source, usedBy: sidecars, bundledIn,
      files: probes.length && groups.size > 1 ? probes.map((p) => p.file).sort() : [...b.files].sort(),
      install: `Inside the ${listing(pkgs)} ${pkgs.length > 1 ? "wheels" : "wheel"}, which uv installs into the sidecar's Python environment`,
      copyleftOnly: isCopyleftOnly(license),
    };
    if (b.known.note) component.note = b.known.note;
    const gpl = [...new Set(probes.flatMap((p) => p.gplCodecs))];
    if (gpl.length && /^LGPL/.test(license ?? "")) {
      component.note = `The build reports ${license}, yet its configuration also enables ${gpl.join(" and ")}, GPL libraries the wheel carries and this inventory lists apart.`;
    }
    return component;
  });
}

/** The native files a locked package's macOS arm64 and Linux x86_64 wheels carry that are not its own code. */
async function vendoredFiles(name, pkg, problems) {
  const picked = pickWheels(pkg.wheels);
  const out = [];
  const seen = new Set();
  for (const wheel of WHEEL_PLATFORMS.flatMap((p) => picked[p] ?? [])) {
    if (seen.has(wheel.url)) continue;
    seen.add(wheel.url);
    const zip = new RemoteZip(wheel.url, undefined, wheel.size);
    for (const file of nativeFiles(await zip.entries())) {
      if (!isSharedLibrary(file.name.split("/").pop()) && !isNativeHeader(await zip.head(file))) continue;
      const known = classifyBinary(name, file.name);
      if (!known) problems.push(`${name} ${pkg.version} (${wheel.file}): unknown native file ${file.name}`);
      else if (!known.own) out.push({ known, file, wheel, zip });
    }
  }
  return out;
}

const listing = (items) => (items.length <= 1 ? items.join("") : `${items.slice(0, -1).join(", ")} and ${items[items.length - 1]}`);

const LLVM = "Apache-2.0 WITH LLVM-exception";
const NVIDIA = "LicenseRef-NVIDIA-Proprietary";
const NUMPY_NOTICE = "numpy's wheel names this license for its copy in dist-info/licenses/LICENSE.txt";
const UPSTREAM = "the upstream project's license; the wheel carries the library without a license file of its own";

// What each native file the locked wheels carry is: a package's own code (own), or a library or program under a
// license of its own, which the inventory lists apart. Read 2026-12-03 from the macOS arm64 and Linux x86_64 wheels
// the locks named; a file that matches no entry fails the run until it is added here.
const BINARIES = [
  { packages: /^imageio-ffmpeg$/, path: /\/binaries\/ffmpeg-/, component: "FFmpeg (imageio-ffmpeg build)", probe: "ffmpeg",
    source: "https://ffmpeg.org" },
  { packages: /^av$/, path: /\/libav(?:util|codec|device|filter|format)|\/libsw(?:resample|scale)/, component: "FFmpeg libraries (PyAV build)",
    probe: "ffmpeg", probeFile: /\/libavutil/, source: "https://ffmpeg.org" },
  { packages: /^av$/, path: /\/libx264/, component: "x264", license: "GPL-2.0-or-later", from: UPSTREAM,
    source: "https://code.videolan.org/videolan/x264" },
  { packages: /^av$/, path: /\/libx265/, component: "x265", license: "GPL-2.0-or-later", from: UPSTREAM,
    source: "https://bitbucket.org/multicoreware/x265_git" },
  { packages: /^av$/, path: /\/libgnutls/, component: "GnuTLS", license: "LGPL-2.1-or-later", from: UPSTREAM,
    source: "https://gnutls.org" },
  { packages: /^av$/, path: /\/lib(?:nettle|hogweed)/, component: "Nettle", license: "LGPL-3.0-or-later OR GPL-2.0-or-later", from: UPSTREAM,
    source: "https://www.lysator.liu.se/~nisse/nettle/" },
  { packages: /^av$/, path: /\/libgmp/, component: "GNU MP", license: "LGPL-3.0-or-later OR GPL-2.0-or-later", from: UPSTREAM,
    source: "https://gmplib.org" },
  { packages: /^av$/, path: /\/libunistring/, component: "GNU libunistring", license: "LGPL-3.0-or-later OR GPL-2.0-or-later", from: UPSTREAM,
    source: "https://www.gnu.org/software/libunistring/" },
  { packages: /^av$/, path: /\/libasound/, component: "ALSA library", license: "LGPL-2.1-or-later", from: UPSTREAM,
    source: "https://www.alsa-project.org" },
  { packages: /^av$/, path: /\/libmp3lame/, component: "LAME", license: "LGPL-2.0-or-later", from: UPSTREAM,
    source: "https://lame.sourceforge.io" },
  { packages: /^av$/, path: /\/libfribidi/, component: "GNU FriBidi", license: "LGPL-2.1-or-later", from: UPSTREAM,
    source: "https://github.com/fribidi/fribidi" },
  { packages: /^av$/, path: /\/libtasn1/, component: "GNU Libtasn1", license: "LGPL-2.1-or-later", from: UPSTREAM,
    note: "the library's license; its tools, which the wheel does not carry, are GPL-3.0-or-later",
    source: "https://www.gnu.org/software/libtasn1/" },
  { packages: /^av$/, path: /\/libunibreak/, component: "libunibreak", license: "Zlib", from: UPSTREAM, source: "https://github.com/adah1972/libunibreak" },
  { packages: /^av$/, path: /\/libopencore-amr/, component: "OpenCORE AMR", license: "Apache-2.0", from: UPSTREAM, source: "https://sourceforge.net/projects/opencore-amr/" },
  { packages: /^av$/, path: /\/libdav1d/, component: "dav1d", license: "BSD-2-Clause", from: UPSTREAM, source: "https://code.videolan.org/videolan/dav1d" },
  { packages: /^av$/, path: /\/libopus/, component: "Opus", license: "BSD-3-Clause", from: UPSTREAM, source: "https://opus-codec.org" },
  { packages: /^av$/, path: /\/libvpx/, component: "libvpx", license: "BSD-3-Clause", from: UPSTREAM, source: "https://chromium.googlesource.com/webm/libvpx" },
  { packages: /^av$/, path: /\/libSvtAv1Enc/, component: "SVT-AV1", license: "BSD-3-Clause-Clear", from: UPSTREAM, source: "https://gitlab.com/AOMediaCodec/SVT-AV1" },
  { packages: /^av$/, path: /\/libvmaf/, component: "libvmaf", license: "BSD-2-Clause-Patent", from: UPSTREAM, source: "https://github.com/Netflix/vmaf" },
  { packages: /^av$/, path: /\/libdrm/, component: "libdrm", license: "MIT", from: UPSTREAM, source: "https://gitlab.freedesktop.org/mesa/drm" },
  { packages: /^av$/, path: /\/libvpl/, component: "Intel VPL", license: "MIT", from: UPSTREAM, source: "https://github.com/intel/libvpl" },
  { path: /\/lib(?:webp|webpmux|webpdemux|sharpyuv)[-.]/, component: "libwebp", license: "BSD-3-Clause", from: UPSTREAM, source: "https://chromium.googlesource.com/webm/libwebp" },
  { path: /\/lib(?:xcb|Xau)[-.]/, component: "libxcb and libXau", license: "MIT", from: UPSTREAM, source: "https://xcb.freedesktop.org" },
  { path: /\/lib(?:gomp|gfortran|gcc_s)[-.]/, component: "GCC runtime libraries", license: "GPL-3.0-or-later WITH GCC-exception-3.1", from: NUMPY_NOTICE,
    source: "https://gcc.gnu.org" },
  { path: /\/libquadmath[-.]/, component: "GCC libquadmath", license: "LGPL-2.1-or-later", from: NUMPY_NOTICE, source: "https://gcc.gnu.org" },
  { path: /\/lib(?:scipy_)?openblas/, component: "OpenBLAS", license: "BSD-3-Clause", from: NUMPY_NOTICE, source: "https://www.openmathlib.org/OpenBLAS/" },
  { path: /\/libomp\.dylib$/, component: "LLVM OpenMP runtime", license: LLVM, from: UPSTREAM, source: "https://openmp.llvm.org" },
  { path: /\/libc\+\+\.[\d.]*dylib$/, component: "LLVM libc++", license: LLVM, from: UPSTREAM, source: "https://libcxx.llvm.org" },
  { packages: /^triton$/, path: /\/FileCheck$/, component: "LLVM FileCheck", license: LLVM, from: UPSTREAM, source: "https://llvm.org" },
  { packages: /^torch$/, path: /\/bin\/protoc/, component: "Protocol Buffers compiler", license: "BSD-3-Clause", from: UPSTREAM, source: "https://github.com/protocolbuffers/protobuf" },
  { packages: /^patchright$/, path: /\/driver\/node$/, component: "Node.js", license: "MIT", from: UPSTREAM, source: "https://nodejs.org" },
  { packages: /^(?:triton|torchvision|torchcodec)$/, path: /\/(?:ptxas|cuobjdump|nvdisasm)|\/cupti|\/lib(?:cupti|checkpoint|nvperf|pcsamplingutil|cudart|nvjpeg)[-.]/,
    component: "NVIDIA CUDA libraries and tools", license: NVIDIA, from: "NVIDIA's CUDA license; the nvidia-* packages that ship the same libraries declare it", source: "https://developer.nvidia.com/cuda-toolkit" },
  { path: /\/libjpeg[-.]/, component: "libjpeg-turbo", license: "IJG AND BSD-3-Clause AND Zlib", from: UPSTREAM, source: "https://libjpeg-turbo.org" },
  { path: /\/libpng16[-.]/, component: "libpng", license: "libpng-2.0", from: UPSTREAM, source: "http://www.libpng.org/pub/png/libpng.html" },
  { path: /\/libz[-.]/, component: "zlib", license: "Zlib", from: UPSTREAM, source: "https://zlib.net" },
  { path: /\/libavif[-.]/, component: "libavif", license: "BSD-2-Clause", from: UPSTREAM, source: "https://github.com/AOMediaCodec/libavif" },
  { packages: /^pillow$/, path: /\/libbrotli/, component: "Brotli", license: "MIT", from: UPSTREAM, source: "https://github.com/google/brotli" },
  { packages: /^(?:pillow|av)$/, path: /\/libfreetype/, component: "FreeType", license: "FTL OR GPL-2.0-or-later", from: UPSTREAM, source: "https://freetype.org" },
  { packages: /^(?:pillow|av)$/, path: /\/libharfbuzz/, component: "HarfBuzz", license: "MIT-Modern-Variant", from: UPSTREAM, source: "https://harfbuzz.github.io" },
  { packages: /^pillow$/, path: /\/liblcms2/, component: "Little CMS", license: "MIT", from: UPSTREAM, source: "https://www.littlecms.com" },
  { packages: /^pillow$/, path: /\/liblzma/, component: "XZ Utils liblzma", license: "0BSD", from: UPSTREAM, source: "https://tukaani.org/xz/" },
  { packages: /^pillow$/, path: /\/libopenjp2/, component: "OpenJPEG", license: "BSD-2-Clause", from: UPSTREAM, source: "https://www.openjpeg.org" },
  { packages: /^pillow$/, path: /\/libtiff/, component: "LibTIFF", license: "libtiff", from: UPSTREAM, source: "https://libtiff.gitlab.io/libtiff/" },
  { packages: /^pillow$/, path: /\/libzstd/, component: "Zstandard", license: "BSD-3-Clause OR GPL-2.0-only", from: UPSTREAM, source: "https://facebook.github.io/zstd/" },
  { packages: /^sounddevice$/, path: /\/libportaudio/, component: "PortAudio", license: "MIT", from: UPSTREAM, source: "https://www.portaudio.com" },
  { packages: /^soundfile$/, path: /\/libsndfile/, component: "libsndfile", license: "LGPL-2.1-or-later", from: "_soundfile_data/COPYING in the soundfile wheel, the LGPL 2.1 text; or later is upstream's grant, not read here",
    note: "It carries libmp3lame (LGPL-2.0-or-later) and libmpg123 (LGPL-2.1) inside it, with BSD-licensed FLAC, Ogg, Opus and Vorbis, as the wheel's licensing/license_notes.md lists",
    source: "https://github.com/libsndfile/libsndfile" },
  { packages: /^espeakng-loader$/, path: /\/libespeak-ng/, component: "eSpeak NG", license: "GPL-3.0-or-later", from: UPSTREAM,
    source: "https://github.com/espeak-ng/espeak-ng" },
  { packages: /^ctranslate2$/, path: /\/libctranslate2/, own: true },
  { packages: /^mlx-metal$/, path: /\/lib(?:mlx|jaccl)\.dylib$/, own: true },
  { packages: /^nvidia-/, path: /./, own: true },
  { packages: /^onnxruntime$/, path: /\/capi\//, own: true },
  { packages: /^openimageio$/, path: /^OpenImageIO\/(?:bin|lib)\//, own: true },
  { packages: /^(?:setuptools|distlib)$/, path: /\.exe$/, own: true },
  { packages: /^torch$/, path: /\/lib(?:c10|torch|shm|caffe2_nvrtc)[\w]*\.(?:so|dylib)$|\/bin\/torch_shm_manager$/, own: true },
  { packages: /^torchaudio$/, path: /^(?:torchaudio|torio)\/lib\//, own: true },
  { packages: /^torchcodec$/, path: /^torchcodec\/libtorchcodec_/, own: true },
  { packages: /^torchvision$/, path: /^torchvision\/(?:_C|image)[\w]*\.so$/, own: true },
  { packages: /^triton$/, path: /^triton\/(?:_C|plugins|instrumentation|backends\/amd\/lib)\//, own: true },
  { packages: /^scipy$/, path: /\/libsf_error_state\./, own: true },
  { packages: /^llvmlite$/, path: /\/libllvmlite\./, own: true },
];

/** The entry for a native file one of the locked wheels carries, or null when it is new. */
export function classifyBinary(pkg, path) {
  return BINARIES.find((b) => (b.packages ? b.packages.test(pkg) : true) && b.path.test(path)) ?? null;
}

// ── Docker image ─────────────────────────────────────────────────────────────────────────────────────────────────────

/** dpkg's status file as one record per installed package. */
export function parseDpkgStatus(text) {
  const out = [];
  for (const stanza of text.split(/\n\s*\n/)) {
    const fields = {};
    let key = null;
    for (const line of stanza.split("\n")) {
      if (/^\s/.test(line) && key) {
        fields[key] += `\n${line.trim()}`;
      } else {
        const m = /^([\w-]+):\s?(.*)$/.exec(line);
        if (m) {
          key = m[1];
          fields[key] = m[2];
        }
      }
    }
    if (fields.Package && /install ok installed/.test(fields.Status ?? "")) out.push(fields);
  }
  return out;
}

/** The names a Depends or Pre-Depends field lists, each alternative group as an array. */
export function dependencyGroups(field) {
  if (!field) return [];
  return field.split(",").map((g) => g.split("|").map((a) => a.trim().replace(/\s*\(.*\)$/, "").replace(/:\w+$/, "")).filter(Boolean));
}

/** The licenses a Debian copyright file names: DEP-5's Files: * stanza first, or the text's when it is free-form. */
export function debianCopyright(text) {
  if (/^Format:\s*https?:\/\/(?:www\.)?debian\.org\/doc\/packaging-manuals\/copyright-format\/1\.0/m.test(text)) {
    const stanzas = text.split(/\n\s*\n/).map((s) => {
      const files = /^Files:\s*(.*(?:\n[ \t].*)*)/m.exec(s)?.[1]?.replace(/\s+/g, " ").trim();
      const license = /^License:[ \t]*(.*)$/m.exec(s)?.[1]?.trim();
      return { files, license };
    }).filter((s) => s.files && s.license);
    if (stanzas.length) {
      const main = stanzas.find((s) => s.files.split(" ").includes("*")) ?? stanzas[0];
      const others = [...new Set(stanzas.filter((s) => s !== main).map((s) => debianLicense(s.license)))]
        .filter((l) => l !== debianLicense(main.license)).sort();
      return { license: debianLicense(main.license), others, from: "machine-readable" };
    }
  }
  const flat = text.replace(/\s+/g, " ");
  const found = [];
  const add = (id, rx) => {
    const m = rx.exec(flat);
    if (m) found.push({ id, at: m.index });
  };
  add("GPL-3.0-or-later", /GNU General Public License.{0,120}version 3.{0,40}(?:or \(at your option\) any later|or later)/i);
  add("GPL-2.0-or-later", /GNU General Public License.{0,120}version 2.{0,40}(?:or \(at your option\) any later|or later)/i);
  add("LGPL-2.1-or-later", /GNU Lesser General Public License.{0,120}version 2\.1.{0,40}(?:or \(at your option\) any later|or later)/i);
  add("LGPL-2.0-or-later", /GNU Library General Public License.{0,120}version 2.{0,40}(?:or \(at your option\) any later|or later)/i);
  add("LGPL-3.0-or-later", /GNU Lesser General Public License.{0,120}version 3.{0,40}(?:or \(at your option\) any later|or later)/i);
  add("GPL", /\/usr\/share\/common-licenses\/GPL(?![-\w])/);
  add("GPL-2.0", /\/usr\/share\/common-licenses\/GPL-2/);
  add("GPL-3.0", /\/usr\/share\/common-licenses\/GPL-3/);
  add("LGPL-2.1", /\/usr\/share\/common-licenses\/LGPL-2\.1/);
  add("LGPL-2.0", /\/usr\/share\/common-licenses\/LGPL-2(?!\.)/);
  add("LGPL-3.0", /\/usr\/share\/common-licenses\/LGPL-3/);
  add("Apache-2.0", /\/usr\/share\/common-licenses\/Apache-2\.0|Apache License,? Version 2\.0/i);
  add("Artistic-1.0-Perl", /\/usr\/share\/common-licenses\/Artistic/);
  add("MPL-2.0", /\/usr\/share\/common-licenses\/MPL-2\.0|Mozilla Public License,? (?:Version|v\.?) ?2\.0/i);
  const textual = identifyLicenseText(text);
  if (textual && !found.some((f) => f.id.startsWith(textual))) found.push({ id: textual, at: flat.length });
  return { license: null, candidates: found.sort((a, b) => a.at - b.at).map((f) => f.id), from: "free-form" };
}

/** The packages the image's own build installs by name, read from its history's apt-get install commands. */
export function explicitPackages(history) {
  const out = new Set();
  for (const command of history) {
    const flat = command.replace(/\\\n/g, " ").replace(/\s+/g, " ");
    for (const m of flat.matchAll(/apt-get install((?: +(?:-[\w-]+|[a-z0-9][a-z0-9+.:-]*))+)/g)) {
      for (const token of m[1].trim().split(" ")) if (!token.startsWith("-")) out.add(token);
    }
  }
  return out;
}

// Files are copied out of a created, never started, container: the image runs nothing, so a platform this machine
// can only emulate reads the same way (Ubuntu 26.04's tar fails under amd64 emulation on Apple silicon).
function readImage(ref, platform) {
  const name = `outside-bundle-${process.pid}-${platform.replace(/\W/g, "")}`;
  run("docker", ["pull", "--quiet", "--platform", platform, ref], { encoding: "utf8" });
  run("docker", ["create", "--platform", platform, "--name", name, ref], { encoding: "utf8" });
  try {
    const copy = (path) => run("docker", ["cp", "-L", `${name}:${path}`, "-"]).stdout;
    const links = new Map();
    const docs = untar(copy("/usr/share/doc"), links);
    const status = untar(copy("/var/lib/dpkg/status")).get("status").toString("utf8");
    const states = untar(copy("/var/lib/apt/extended_states")).get("extended_states")?.toString("utf8") ?? "";
    const osRelease = untar(copy("/etc/os-release")).get("os-release")?.toString("utf8") ?? "";
    const history = run("docker", ["image", "history", "--platform", platform, "--no-trunc", "--format", "{{.CreatedBy}}", ref], { encoding: "utf8" })
      .stdout.split("\n");
    const digest = run("docker", ["image", "inspect", "--platform", platform, "--format", "{{.Id}}", ref], { encoding: "utf8" }).stdout.trim();
    const avutil = /^Package: libavutil(\d+)$/m.exec(status)?.[1];
    let ffmpegBuild = null;
    if (avutil) {
      const path = `/usr/lib/${TRIPLETS[platform]}/libavutil.so.${avutil}`;
      const [bytes] = untar(copy(path)).values();
      ffmpegBuild = { path, license: bytes ? ffmpegLicense(bytes.toString("latin1")) : null };
    }
    const copied = [];
    for (const program of IMAGE_COPIED_PROGRAMS) {
      const r = run("docker", ["run", "--rm", "--platform", platform, "--entrypoint", program.path, ref, "--version"],
        { encoding: "utf8", allowFailure: true });
      const version = r.status === 0 ? program.version(r.stdout) : null;
      if (version) copied.push({ name: program.name, version });
    }
    return { copyright: (pkg) => resolveIn(docs, links, `doc/${pkg}/copyright`), status, states, osRelease, history, digest, ffmpegBuild, copied };
  } finally {
    run("docker", ["rm", "-f", name], { allowFailure: true });
  }
}

/** Which packages each installed package is a dependency of, among the roots given; alternatives and Provides resolved. */
export function dependencyRoots(packages, roots) {
  const byName = new Map(packages.map((p) => [p.Package, p]));
  const provides = new Map();
  for (const p of packages) {
    for (const group of dependencyGroups(p.Provides)) for (const v of group) if (!provides.has(v)) provides.set(v, p.Package);
  }
  const resolve = (n) => (byName.has(n) ? n : provides.get(n));
  const reached = new Map();
  for (const root of roots) {
    if (!byName.has(root)) continue;
    const seen = new Set([root]);
    const queue = [root];
    while (queue.length) {
      const p = byName.get(queue.shift());
      for (const group of [...dependencyGroups(p.Depends), ...dependencyGroups(p["Pre-Depends"])]) {
        const hit = group.map(resolve).find(Boolean);
        if (hit && !seen.has(hit)) {
          seen.add(hit);
          queue.push(hit);
        }
      }
    }
    for (const name of seen) {
      if (!reached.has(name)) reached.set(name, new Set());
      reached.get(name).add(root);
    }
  }
  return reached;
}

// The image's build adds one apt repository besides Ubuntu's, Azul's, for Zulu; Launchpad carries none of its packages.
export const imageSource = (entry) => (/^zulu\d+(?:-ca)?$/.test(entry.sourcePackage)
  ? entry.homepage ?? "https://www.azul.com/downloads/" : `https://launchpad.net/ubuntu/+source/${entry.sourcePackage}`);

function imageSection(ref, log) {
  const byName = new Map();
  const problems = [];
  const platforms = {};
  const ffmpegBuilds = [];
  const copiedFound = new Map();
  let osName = null;
  for (const platform of IMAGE_PLATFORMS) {
    const { copyright: copyrightOf, status, states, osRelease, history, digest, ffmpegBuild, copied } = readImage(ref, platform);
    platforms[platform] = digest;
    for (const { name, version } of copied) {
      if (!copiedFound.has(name)) copiedFound.set(name, { versions: new Set(), platforms: new Set() });
      copiedFound.get(name).versions.add(version);
      copiedFound.get(name).platforms.add(platform);
    }
    if (ffmpegBuild) ffmpegBuilds.push(ffmpegBuild);
    osName = /^PRETTY_NAME="?([^"\n]*)"?$/m.exec(osRelease)?.[1] ?? osName;
    const packages = parseDpkgStatus(status);
    const auto = new Set([...states.split(/\n\s*\n/)]
      .filter((s) => /^Auto-Installed:\s*1/m.test(s)).map((s) => /^Package:\s*(\S+)/m.exec(s)?.[1]).filter(Boolean));
    const explicit = explicitPackages(history);
    const reached = dependencyRoots(packages, [...explicit]);
    log(`${ref} ${platform}: ${packages.length} packages, ${explicit.size} named by its build, ${auto.size} installed as dependencies`);
    for (const p of packages) {
      const name = p.Package;
      const group = explicit.has(name) ? "explicit" : auto.has(name) ? "dependency" : "base";
      const copyright = copyrightOf(name);
      const sourcePackage = (p.Source ?? name).split(" ")[0];
      if (!byName.has(name)) {
        byName.set(name, { name, versions: new Set(), platforms: new Set(), group, roots: new Set(), sourcePackage, homepage: p.Homepage, copyright, problems: [] });
      }
      const entry = byName.get(name);
      entry.versions.add(p.Version);
      entry.platforms.add(platform);
      for (const r of reached.get(name) ?? []) if (r !== name) entry.roots.add(r);
      if (!entry.copyright && copyright) entry.copyright = copyright;
    }
  }
  const components = [];
  for (const entry of [...byName.values()].sort((a, b) => a.name.localeCompare(b.name))) {
    let license = null;
    let licenseFrom = null;
    let others = [];
    if (!entry.copyright) {
      problems.push(`${entry.name}: the image holds no /usr/share/doc/${entry.name}/copyright`);
    } else {
      const parsed = debianCopyright(entry.copyright.toString("utf8"));
      if (parsed.license) {
        license = parsed.license;
        others = parsed.others;
        licenseFrom = `/usr/share/doc/${entry.name}/copyright (machine-readable, its Files: * stanza)`;
      } else {
        const recorded = IMAGE_LICENSES[entry.name];
        if (recorded) {
          license = recorded.license;
          licenseFrom = `/usr/share/doc/${entry.name}/copyright (free-form, read by hand: ${recorded.note})`;
        } else {
          problems.push(`${entry.name}: free-form copyright file, names ${parsed.candidates.join(", ") || "nothing this recognizes"}`);
          license = parsed.candidates.length ? parsed.candidates.join(" AND ") : null;
          licenseFrom = `/usr/share/doc/${entry.name}/copyright (free-form, not yet read by hand)`;
        }
      }
    }
    const built = [...new Set(ffmpegBuilds.map((b) => b.license))];
    if (entry.sourcePackage === "ffmpeg" && built.length === 1 && built[0] && built[0] !== license) {
      licenseFrom = `the build's own license string, read from ${ffmpegBuilds.map((b) => b.path).join(" and ")}; `
        + `its copyright file's Files: * stanza says ${license}`;
      license = built[0];
    }
    const roots = [...entry.roots].sort();
    const component = {
      kind: "image-package", name: entry.name, versions: [...entry.versions].sort(), license, licenseFrom,
      source: imageSource(entry), usedBy: ["Docker image"],
      install: `Installed in the Docker image (${entry.group === "base" ? "Ubuntu base system" : entry.group === "explicit" ? "named by the image's build" : `a dependency of ${roots.join(", ")}`})`,
      installedAs: entry.group === "explicit" ? "named" : entry.group,
    };
    if (entry.group === "dependency") component.dependencyOf = roots;
    if (others.length) component.otherLicenses = others;
    if (entry.platforms.size < IMAGE_PLATFORMS.length) component.platforms = [...entry.platforms].sort();
    component.copyleftOnly = isCopyleftOnly(license);
    components.push(component);
  }
  components.push(...copiedProgramComponents(copiedFound));
  return { components, problems, source: { read: today(), ref, os: osName, platforms } };
}

// Programs the image's build copies in from another image, outside apt (JF-1514): the license their own license files
// state, which the build copies to /usr/share/doc/<name>, and how to read the version from the program.
export const IMAGE_COPIED_PROGRAMS = [
  {
    name: "uv", path: "/usr/local/bin/uv", license: "MIT OR Apache-2.0",
    licenseFrom: "/usr/share/doc/uv/LICENSE-MIT and LICENSE-APACHE, copied from its repository's release tag (read by hand)",
    source: "https://github.com/astral-sh/uv",
    install: "Installed in the Docker image (copied in from the astral-sh/uv image; it runs the Python sidecars)",
    version: (out) => /^uv (\d+\.\d+\.\d+)\b/.exec(out.trim())?.[1] ?? null,
  },
];

/** One component per copied-in program readImage found, with the versions and platforms it was found on. */
export function copiedProgramComponents(found) {
  return IMAGE_COPIED_PROGRAMS.filter((p) => found.has(p.name)).map((p) => {
    const { versions, platforms } = found.get(p.name);
    const component = {
      kind: "image-package", name: p.name, versions: [...versions].sort(), license: p.license, licenseFrom: p.licenseFrom,
      source: p.source, usedBy: ["Docker image"], install: p.install, installedAs: "named",
    };
    if (platforms.size < IMAGE_PLATFORMS.length) component.platforms = [...platforms].sort();
    component.copyleftOnly = isCopyleftOnly(p.license);
    return component;
  });
}

// Free-form copyright files, read by hand 2026-12-03 in v1.0.36's linux/arm64 and linux/amd64 images: what each states
// for the package as a whole. A package whose file changes format, or a new free-form one, reports until it is here.
const X_MIT = { license: "MIT", note: "X.Org's MIT-style notices" };
const X_HPND = { license: "HPND-sell-variant", note: "X.Org's permission notices in the HPND form" };
const GCC = { license: "GPL-3.0-or-later WITH GCC-exception-3.1", note: "the GCC runtime libraries, under the GPL with the GCC Runtime Library Exception" };
const IMAGE_LICENSES = {
  fontconfig: X_HPND, "fontconfig-config": X_HPND, libfontconfig1: X_HPND,
  "gcc-16-base": GCC, libatomic1: GCC, "libgcc-s1": GCC, libgomp1: GCC, "libstdc++6": GCC,
  "libavahi-client3": { license: "LGPL-2.1-or-later", note: "Avahi's libraries; only its build and man-page tools are GPL" },
  "libavahi-common-data": { license: "LGPL-2.1-or-later", note: "Avahi's libraries; only its build and man-page tools are GPL" },
  "libavahi-common3": { license: "LGPL-2.1-or-later", note: "Avahi's libraries; only its build and man-page tools are GPL" },
  libcairo2: { license: "LGPL-2.1-only OR MPL-1.1", note: "cairo, under the LGPL 2.1 or the MPL 1.1 at the user's choice" },
  "libcairo-gobject2": { license: "LGPL-2.1-only OR MPL-1.1", note: "cairo, under the LGPL 2.1 or the MPL 1.1 at the user's choice" },
  libcrypt1: { license: "LGPL-2.1-or-later", note: "libxcrypt's overall license; some of its files are BSD or public domain" },
  libflite1: { license: "LicenseRef-Flite", note: "Carnegie Mellon's BSD-style license for its code; the GPL-2.0 covers only autoconf helper scripts, which the library does not ship" },
  libgcrypt20: { license: "LGPL-2.1-or-later", note: "the library's license; the manual and tools are GPL-2.0-or-later" },
  libgnutls30t64: { license: "LGPL-2.1-or-later", note: "the main library's license; the command-line tools are GPL-3.0-or-later" },
  "libgssapi-krb5-2": { license: "BSD-2-Clause", note: "MIT Kerberos's main notice; contributed files carry other permissive notices" },
  libk5crypto3: { license: "BSD-2-Clause", note: "MIT Kerberos's main notice; contributed files carry other permissive notices" },
  "libkrb5-3": { license: "BSD-2-Clause", note: "MIT Kerberos's main notice; contributed files carry other permissive notices" },
  libkrb5support0: { license: "BSD-2-Clause", note: "MIT Kerberos's main notice; contributed files carry other permissive notices" },
  libjpeg8: { license: "LGPL-2.0-or-later", note: "libjpeg8-empty, a transitional package with no library of its own" },
  libksba8: { license: "LGPL-3.0-or-later OR GPL-2.0-or-later", note: "the library, under the LGPL 3 or the GPL 2, either or later" },
  libleptonica6: { license: "BSD-2-Clause", note: "Leptonica's two-clause BSD license" },
  libnuma1: { license: "LGPL-2.1-only", note: "libnuma's license; numactl's tools are GPL-2.0" },
  libpciaccess0: { license: "MIT", note: "upstream's MIT-style notices; only the Debian packaging is GPL" },
  "libraw1394-11": { license: "LGPL-2.1-or-later", note: "the library's license; some tools are GPL-2.0-or-later" },
  "libtasn1-6": { license: "LGPL-2.1-or-later", note: "the library's license; its tools and test suite are GPL-3.0-or-later" },
  "libx11-6": X_MIT, "libx11-data": X_MIT, "libx11-xcb1": X_MIT, libxkbcommon0: X_MIT, libxss1: X_MIT, libxres1: X_MIT,
  "libxcb-dri3-0": X_MIT, "libxcb-present0": X_MIT, "libxcb-randr0": X_MIT, "libxcb-render0": X_MIT, "libxcb-shape0": X_MIT,
  "libxcb-shm0": X_MIT, "libxcb-sync1": X_MIT, "libxcb-xfixes0": X_MIT, libxcb1: X_MIT,
  libxcomposite1: X_HPND, libxcursor1: X_HPND, libxext6: X_HPND, libxfixes3: X_HPND, libxi6: X_HPND, libxrandr2: X_HPND,
  libxrender1: X_HPND, libxshmfence1: X_HPND,
  libxau6: { license: "MIT-open-group", note: "The Open Group's MIT-style notice" },
  "shared-mime-info": { license: "GPL-2.0-or-later", note: "the freedesktop.org MIME database and its update tool" },
  "ubuntu-keyring": { license: "GPL-2.0-or-later", note: "the archive keys carry no copyright; the support files are GPL-2.0-or-later" },
  "x11-common": { license: "MIT AND GPL-2.0-or-later", note: "Canonical's MIT-licensed files and Debian's GPL-2.0-or-later X session scripts" },
};

// ── Playwright ───────────────────────────────────────────────────────────────────────────────────────────────────────

function pinnedFfmpeg() {
  const version = lockedDriverVersion(readFileSync(join(PROJECT_ROOT, "gradle.lockfile"), "utf8"));
  if (!version) throw new Error("gradle.lockfile names no Playwright driver");
  const gradleHome = process.env.GRADLE_USER_HOME?.trim() ? process.env.GRADLE_USER_HOME : join(homedir(), ".gradle");
  const dir = join(gradleHome, "caches", "modules-2", "files-2.1", "com.microsoft.playwright", "driver", version);
  const jar = existsSync(dir) ? readdirSync(dir).map((h) => join(dir, h, `driver-${version}.jar`)).find((j) => existsSync(j)) : null;
  if (!jar) throw new Error(`Playwright ${version}'s driver jar is not in the Gradle cache`);
  const revision = pinnedRevisions(run("unzip", ["-p", jar, "driver/package/browsers.json"], { encoding: "utf8" }).stdout).ffmpeg;
  if (!revision) throw new Error(`Playwright ${version}'s browsers.json pins no ffmpeg`);
  return { driver: version, revision };
}

async function playwrightSection(log) {
  const { driver, revision } = pinnedFfmpeg();
  const problems = [];
  const licenses = {};
  const builds = new Set();
  for (const [platform, [zipName, binary]] of Object.entries(PLAYWRIGHT_ZIPS)) {
    const url = `${PLAYWRIGHT_CDN}/${revision}/${zipName}`;
    const zip = new RemoteZip(url);
    const entry = (await zip.entries()).find((e) => e.name === binary);
    if (!entry) {
      problems.push(`${url} holds no ${binary}`);
      continue;
    }
    const text = (await zip.read(entry)).toString("latin1");
    licenses[platform] = ffmpegLicense(text);
    const build = /(n[\d.]+-playwright-build-\d+)/.exec(text)?.[1];
    if (build) builds.add(build);
    log(`Playwright ffmpeg ${revision} ${platform}: ${licenses[platform]} (${build ?? "no version string"})`);
  }
  const cache = browsersPath(process.env, process.platform, homedir());
  const local = [];
  const thisMac = process.arch === "x64" ? "macos-x86_64" : "macos-arm64";
  if (cache && existsSync(cache)) {
    for (const dir of readdirSync(cache).filter((d) => /^ffmpeg-\d+$/.test(d)).sort()) {
      const bin = readdirSync(join(cache, dir)).find((f) => /^ffmpeg-(?:mac|linux)$/.test(f));
      if (!bin) continue;
      const r = run(join(cache, dir, bin), ["-hide_banner", "-L"], { encoding: "utf8", allowFailure: true });
      const license = ffmpegLicense(`${r.stdout}${r.stderr}`);
      local.push({ build: dir, license });
      if (dir === `ffmpeg-${revision}` && license !== licenses[thisMac] && process.platform === "darwin") {
        problems.push(`the cached ${dir} reports ${license}, the CDN's build ${licenses[thisMac]}`);
      }
    }
  }
  const license = [...new Set(Object.values(licenses).filter(Boolean))].join(" AND ") || null;
  if (!license) problems.push(`Playwright's ffmpeg ${revision}: no license read`);
  const component = {
    kind: "first-use-download", name: "FFmpeg (Playwright build)", versions: [...builds].sort(), license,
    licenseFrom: `the build's own license text, read from ${listing(Object.values(PLAYWRIGHT_ZIPS).map(([z]) => z))} for revision ${revision}`,
    source: "https://github.com/microsoft/playwright/tree/main/browser_patches/ffmpeg", usedBy: ["browser tool"],
    install: "Downloaded on first use beside Chromium, when the browser tool first runs: into Playwright's cache on a bundle install, onto the data volume in the Docker image",
  };
  component.copyleftOnly = isCopyleftOnly(license);
  return { components: [component], problems, source: { read: today(), driver, revision, cachedBuildsRead: local } };
}

// ── sherpa-onnx ──────────────────────────────────────────────────────────────────────────────────────────────────────

/** The sherpa-onnx release installs download (SherpaNative.VERSION, which SherpaNativeTest keeps equal to the classpath jar's). */
export function sherpaNativeVersion(javaSource) {
  return /\bString\s+VERSION\s*=\s*"([^"]+)"/.exec(javaSource ?? "")?.[1] ?? null;
}

/** The voice archives the JVM-native speech engine downloads (TtsJvmEngine.SPECS), by their extracted folder names. */
export function sherpaVoices(javaSource) {
  return [...(javaSource ?? "").matchAll(/new Spec\(RELEASE \+ "([^"/]+)\.tar\.bz2"/g)].map((m) => m[1]).sort();
}

/**
 * True when a JNI library has eSpeak NG compiled in: two of its internal functions beside the names of the data tables
 * its own code opens. A library linking a separate libespeak-ng would name only its public espeak_ API, which the
 * Linux builds of sherpa-onnx 1.13.4 do not even name as espeak_ng_Initialize.
 */
export function hasEspeakNg(binary) {
  return ["SelectTranslator", "LoadDictionary", "phontab", "phonindex", "intonations"].every((marker) => binary.includes(marker));
}

async function sherpaSection(log) {
  const version = sherpaNativeVersion(readFileSync(join(PROJECT_ROOT, "app", "services", "voice", "SherpaNative.java"), "utf8"));
  if (!version) throw new Error("app/services/voice/SherpaNative.java names no VERSION");
  const voices = sherpaVoices(readFileSync(join(PROJECT_ROOT, "app", "services", "tts", "TtsJvmEngine.java"), "utf8"));
  if (!voices.length) throw new Error("app/services/tts/TtsJvmEngine.java names no voice archive");
  const problems = [];
  const carrying = [];
  for (const classifier of SHERPA_PLATFORMS) {
    const url = `https://github.com/k2-fsa/sherpa-onnx/releases/download/v${version}/sherpa-onnx-native-lib-${classifier}-v${version}.jar`;
    const zip = new RemoteZip(url);
    const entry = (await zip.entries()).find((e) => /\/libsherpa-onnx-jni\.(?:so|dylib)$/.test(e.name));
    if (!entry) {
      problems.push(`${url} holds no libsherpa-onnx-jni`);
      continue;
    }
    const found = hasEspeakNg(await zip.read(entry));
    log(`sherpa-onnx ${version} ${classifier}: eSpeak NG ${found ? "compiled in" : "not found"}`);
    if (found) carrying.push(classifier);
    else problems.push(`${url}: no eSpeak NG in ${entry.name}; the jar's record in gradle/third-party-licenses.json names it`);
  }
  // The voices are too large to read through ranges; an extracted copy, where this clone holds one, must still carry the data.
  const extracted = voices.filter((v) => existsSync(join(PROJECT_ROOT, "data", "tts-models", "sherpa", v)));
  for (const v of extracted.filter((v) => !existsSync(join(PROJECT_ROOT, "data", "tts-models", "sherpa", v, "espeak-ng-data")))) {
    problems.push(`data/tts-models/sherpa/${v} holds no espeak-ng-data`);
  }
  const install = "Downloaded the first time the JVM-native speech engine or the voice detector runs: into the install's data folder, "
    + "onto the data volume in the Docker image";
  const espeak = "https://github.com/espeak-ng/espeak-ng";
  const components = [
    {
      kind: "first-use-download", name: "sherpa-onnx native library, with ONNX Runtime", versions: [version], license: "Apache-2.0 AND MIT",
      licenseFrom: "sherpa-onnx's LICENSE (Apache 2.0) and ONNX Runtime's (MIT); the jar's POM declares none",
      source: "https://github.com/k2-fsa/sherpa-onnx", usedBy: SHERPA_USES, install,
    },
    {
      kind: "first-use-download", name: "eSpeak NG data", versions: voices.map((v) => `as bundled in the ${v} voice`), license: "GPL-3.0-or-later",
      licenseFrom: `eSpeak NG's own license: the espeak-ng-data folder each voice archive holds is eSpeak NG's dictionaries and phoneme tables${
        extracted.length ? `, found in the extracted ${extracted.join(" and ")}` : ""}`,
      source: espeak, usedBy: ["JVM-native speech engine"],
      install: "Downloaded with its voice, when the operator downloads one under Settings > Speech: into the install's data folder, "
        + "onto the data volume in the Docker image",
    },
  ];
  if (carrying.length) {
    components.push({
      kind: "first-use-download", name: "eSpeak NG", versions: [`as compiled into sherpa-onnx native library ${version}`], license: "GPL-3.0-or-later",
      licenseFrom: `eSpeak NG's own license; found in libsherpa-onnx-jni by its internal functions and the data tables it opens, for ${carrying.join(", ")}`,
      source: espeak, usedBy: SHERPA_USES, install,
    });
  }
  for (const c of components) c.copyleftOnly = isCopyleftOnly(c.license);
  return { components, problems, source: { read: today(), version, platforms: carrying, voices, voicesExtracted: extracted } };
}

/** The inventory with [section]'s components replaced by [fresh], every other section's kept. */
export function replaceSection(components, section, fresh) {
  return [...components.filter((c) => !SECTIONS[section](c)), ...fresh];
}

// ── Inventory ────────────────────────────────────────────────────────────────────────────────────────────────────────

export function compareVersions(a, b) {
  const pa = String(a).split(/[.+-]/);
  const pb = String(b).split(/[.+-]/);
  for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
    const x = pa[i] ?? "";
    const y = pb[i] ?? "";
    if (x === y) continue;
    const nx = /^\d+$/.test(x);
    const ny = /^\d+$/.test(y);
    if (nx && ny) return Number(x) - Number(y);
    return x < y ? -1 : 1;
  }
  return 0;
}

const today = () => new Date().toISOString().slice(0, 10);

const HEADER = {
  comment: "Generated by bin/third-party-outside-bundle.mjs; do not edit by hand. What an install puts in place outside "
    + "the release bundle, which THIRD-PARTY-NOTICES.md lists apart: the sidecars' Python packages and the native "
    + "binaries those packages bundle, the Docker image's OS packages, and what Playwright and sherpa-onnx download on first use.",
  copyleftRule: "copyleftOnly is true when every way to take the component's license includes a GPL, LGPL or AGPL "
    + "license, any version, with or without an exception (JF-519). Why JClaw puts each such component in place is "
    + "written by hand under copyleftOutsideBundle in gradle/third-party-licenses.json, never here.",
};

export function render(sources, components) {
  const order = (c) => `${KINDS.indexOf(c.kind)}\0${c.name.toLowerCase()}`;
  const sorted = [...components].sort((a, b) => (order(a) < order(b) ? -1 : order(a) > order(b) ? 1 : 0));
  return `${JSON.stringify({ ...HEADER, sources, components: sorted }, null, 2)}\n`;
}

const sameKeys = (a, b) => JSON.stringify(a.map(requirementKey).sort()) === JSON.stringify(b.map(requirementKey).sort());
const sameLines = (a, b) => JSON.stringify(a.map((l) => l.replace(/\s+/g, ""))) === JSON.stringify(b.map((l) => l.replace(/\s+/g, "")));

/**
 * What is wrong with an inventory: a missing field, a wrong copyleftOnly, a reason (those are written by hand in
 * gradle/third-party-licenses.json), or a sidecar declaring other dependencies, or other settings, than it resolved.
 */
export function validate(inventory, environments) {
  const problems = [];
  const required = ["kind", "name", "versions", "license", "licenseFrom", "source", "usedBy", "install"];
  for (const c of inventory.components ?? []) {
    const id = `${c.kind ?? "?"} ${c.name ?? "?"}`;
    for (const field of required) {
      const v = c[field];
      if (v === undefined || v === null || v === "" || (Array.isArray(v) && v.length === 0)) problems.push(`${id}: no ${field}`);
    }
    if (!KINDS.includes(c.kind)) problems.push(`${id}: unknown kind`);
    if (c.license && c.copyleftOnly !== isCopyleftOnly(c.license)) problems.push(`${id}: copyleftOnly says ${c.copyleftOnly}, its license ${c.license}`);
    if ("reason" in c) problems.push(`${id}: a reason, which belongs under copyleftOutsideBundle in gradle/third-party-licenses.json`);
  }
  const resolved = inventory.sources?.sidecars?.environments ?? {};
  for (const env of Object.keys(resolved).filter((e) => !environments.some((x) => x.env === e))) {
    problems.push(`${env}: resolved, but no sidecar declares it any more; rerun the tool`);
  }
  const listed = new Map((inventory.components ?? []).filter((c) => c.kind === "sidecar-package").map((c) => [c.name, new Set(c.usedBy)]));
  for (const env of environments) {
    if (!resolved[env.env]) problems.push(`${env.env}: not resolved; rerun the tool`);
    else if (!sameKeys(resolved[env.env].declares ?? [], env.requirements)) {
      problems.push(`${env.env}: declares ${JSON.stringify(env.requirements)}, resolved ${JSON.stringify(resolved[env.env].declares ?? [])}; rerun the tool`);
    }
    if (resolved[env.env] && !sameLines(resolved[env.env].settings ?? [], env.settings)) {
      problems.push(`${env.env}: sets ${JSON.stringify(env.settings)}, resolved with ${JSON.stringify(resolved[env.env].settings ?? [])}; rerun the tool`);
    }
    for (const dep of env.declared) {
      if (!listed.get(dep)?.has(env.sidecar)) problems.push(`${env.env} declares ${dep}, which the inventory does not list for ${env.sidecar}`);
    }
  }
  for (const kind of KINDS) {
    if (!(inventory.components ?? []).some((c) => c.kind === kind)) problems.push(`no ${kind} component`);
  }
  return problems;
}

function defaultImage() {
  const conf = readFileSync(join(PROJECT_ROOT, "conf", "application.conf"), "utf8");
  const version = /^application\.version\s*=\s*(\S+)/m.exec(conf)?.[1];
  if (!version) throw new Error("conf/application.conf names no application.version; pass --image");
  return `${DEFAULT_IMAGE}:v${version}`;
}

export function parseArgs(argv) {
  const args = { only: Object.keys(SECTIONS), image: null, check: false, help: false, error: null };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--check") args.check = true;
    else if (a === "--help") args.help = true;
    else if (a === "--only" && argv[i + 1]) args.only = argv[++i].split(",");
    else if (a === "--image" && argv[i + 1]) args.image = argv[++i];
    else args.error = `unknown argument ${a}`;
  }
  const unknown = args.only.filter((s) => !SECTIONS[s]);
  if (unknown.length) args.error = `unknown section ${unknown.join(", ")}`;
  return args;
}

async function main(argv) {
  const args = parseArgs(argv);
  if (args.help || args.error) {
    if (args.error) console.error(args.error);
    console.log(USAGE);
    return args.help ? 0 : 2;
  }
  const target = join(PROJECT_ROOT, INVENTORY);
  const current = existsSync(target) ? JSON.parse(readFileSync(target, "utf8")) : { sources: {}, components: [] };
  if (args.check) {
    const problems = validate(current, sidecarEnvironments());
    for (const p of problems) console.error(p);
    return problems.length ? 1 : 0;
  }
  const log = (line) => console.error(line);
  const sources = { ...current.sources };
  let components = current.components ?? [];
  const problems = [];
  try {
    for (const section of args.only) {
      let result;
      if (section === "sidecars") result = await sidecarSection(log);
      else if (section === "image") result = imageSection(args.image ?? defaultImage(), log);
      else if (section === "playwright") result = await playwrightSection(log);
      else result = await sherpaSection(log);
      sources[section] = result.source;
      components = replaceSection(components, section, result.components);
      problems.push(...result.problems);
    }
  } catch (e) {
    console.error(`third-party-outside-bundle: ${e.message}`);
    return 2;
  }
  writeFileSync(target, render(sources, components));
  const copyleft = components.filter((c) => c.copyleftOnly).length;
  console.log(`${INVENTORY}: ${components.length} components, ${copyleft} copyleft-only`);
  for (const p of problems) console.error(`needs a look: ${p}`);
  return problems.length ? 1 : 0;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) process.exit(await main(process.argv.slice(2)));

