// node --test bin/third-party-outside-bundle.test.mjs
// The parsers and the license rule run on literals and on zips and tars built here; the inventory checks read the
// committed gradle/third-party-outside-bundle.json and the sidecars' declarations, so nothing here touches the network.
// thirdPartyNotices reads the same inventory and checks it again, with the reasons gradle/third-party-licenses.json gives.

import { deepStrictEqual, strictEqual } from "node:assert";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { deflateRawSync } from "node:zlib";

import {
  IMAGE_COPIED_PROGRAMS, INVENTORY, RemoteZip, alternatives, classifierLicenses, classifyBinary, copiedProgramComponents, debianCopyright, debianLicense,
  declaredDependencies, declaredRequirements, dependencyGroups, dependencyRoots, explicitPackages, ffmpegLicense, identifyLicenseText,
  hasEspeakNg, imageSource, isCopyleftOnly, isExtensionModule, isNativeHeader, licenseFromMetadata, lockGraph, nativeFiles, normalizeLicenseName,
  parseArgs, parseDpkgStatus, pickWheels, render, replaceSection, requirementKey, resolutionSettings, resolveIn, scriptBlock, sherpaNativeVersion,
  sherpaVoices, sidecarEnvironments, sidecarNames, untar, validate, wheelPlatform,
} from "./third-party-outside-bundle.mjs";

const SIDECARS = ["asr", "diarize", "fetch", "image", "stealth", "tts", "video"];

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const inventory = () => JSON.parse(readFileSync(join(ROOT, INVENTORY), "utf8"));

const MIT_TEXT = `MIT License\n\nCopyright (c) 2025 Someone\n\nPermission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal in the Software without restriction.`;
const BSD_HEAD = `Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:\n1. Redistributions of source code must retain the above copyright notice.`;

function zip(files) {
  const locals = [];
  const centrals = [];
  let offset = 0;
  for (const f of files) {
    const name = Buffer.from(f.name);
    const data = f.deflate ? deflateRawSync(f.data) : f.data;
    const local = Buffer.alloc(30);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(f.deflate ? 8 : 0, 8);
    local.writeUInt32LE(data.length, 18);
    local.writeUInt32LE(f.data.length, 22);
    local.writeUInt16LE(name.length, 26);
    const central = Buffer.alloc(46);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE((3 << 8) | 20, 4);
    central.writeUInt16LE(f.deflate ? 8 : 0, 10);
    central.writeUInt32LE(data.length, 20);
    central.writeUInt32LE(f.data.length, 24);
    central.writeUInt16LE(name.length, 28);
    central.writeUInt32LE(((f.mode ?? 0o100644) << 16) >>> 0, 38);
    central.writeUInt32LE(offset, 42);
    locals.push(local, name, data);
    centrals.push(central, name);
    offset += 30 + name.length + data.length;
  }
  const cd = Buffer.concat(centrals);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(files.length, 8);
  end.writeUInt16LE(files.length, 10);
  end.writeUInt32LE(cd.length, 12);
  end.writeUInt32LE(offset, 16);
  return Buffer.concat([...locals, cd, end]);
}

function tar(entries) {
  const blocks = [];
  for (const e of entries) {
    const header = Buffer.alloc(512);
    header.write(e.name, 0);
    header.write(`${(e.link ? 0 : e.data.length).toString(8).padStart(11, "0")}\0`, 124);
    header.write(e.link ? "2" : "0", 156);
    if (e.link) header.write(e.link, 157);
    header.write("ustar\0", 257);
    blocks.push(header);
    if (!e.link) blocks.push(e.data, Buffer.alloc((512 - (e.data.length % 512)) % 512));
  }
  blocks.push(Buffer.alloc(1024));
  return Buffer.concat(blocks);
}

test("copyleft-only means every way to take the license accepts the GPL, LGPL or AGPL, an exception or not", () => {
  const cases = {
    "GPL-3.0-only": true, "AGPL-3.0-or-later": true, "LGPL-2.1-only": true, "GPL-2.0-only WITH Classpath-exception-2.0": true,
    "GPL-3.0-or-later WITH GCC-exception-3.1": true, "LGPL-3.0-or-later OR GPL-2.0-or-later": true, "MIT AND GPL-2.0-or-later": true,
    "GPL-2.0-only with exceptions": true, "LGPL": true, "GNU General Public License v3 (GPLv3)": true, "GNU GPLv3": true, "GNU LGPL": true,
    "Apache-2.0 WITH LLVM-exception AND GPL-3.0-only": true, "Apache-2.0 WITH LLVM-exception": false, "GNU Free Documentation License": false,
    "LGPL-2.1-only OR Apache-2.0": false, "MPL-2.0 OR EPL-1.0": false, "MIT": false, "BSD-3-Clause OR GPL-2.0-only": false,
    "(GPL-2.0-or-later OR AFL-2.1) AND MIT": false, "EPL-2.0": false, "GFDL-1.3-or-later": false, "NOASSERTION": false,
  };
  deepStrictEqual(Object.fromEntries(Object.keys(cases).map((l) => [l, isCopyleftOnly(l)])), cases);
  strictEqual(isCopyleftOnly(null), false, "a license not yet read is no verdict");
});

test("an expression splits into the term sets each alternative needs, AND binding tighter than OR", () => {
  deepStrictEqual(alternatives("A OR B AND C"), [["A"], ["B", "C"]]);
  deepStrictEqual(alternatives("(A OR B) AND C"), [["A", "C"], ["B", "C"]]);
  deepStrictEqual(alternatives("GPL-2.0-only with exceptions"), [["GPL-2.0-only with exceptions"]]);
});

test("metadata is read in PEP 639's order: License-Expression, then License, then classifiers", () => {
  const classifiers = ["License :: OSI Approved :: BSD License", "Programming Language :: Python"];
  deepStrictEqual(licenseFromMetadata({ license_expression: "Apache-2.0", license: "MIT", classifiers }), { license: "Apache-2.0", from: "License-Expression" });
  deepStrictEqual(licenseFromMetadata({ license: "MIT License", classifiers }), { license: "MIT", from: "License" });
  deepStrictEqual(licenseFromMetadata({ license: "UNKNOWN", classifiers }), { license: "BSD", from: "classifiers" });
  deepStrictEqual(licenseFromMetadata({ license: MIT_TEXT, classifiers: [] }), { license: "MIT", from: "License" });
  strictEqual(licenseFromMetadata({ license: "", classifiers: ["Programming Language :: Python"] }), null);
});

test("a declared name maps to SPDX only where the mapping is clear", () => {
  deepStrictEqual(["Apache2.0", "BSD 3-Clause OR Apache-2.0", "NVIDIA Proprietary Software", "BSD", "MIT-CMU", "Dual License X"].map(normalizeLicenseName),
    ["Apache-2.0", "BSD-3-Clause OR Apache-2.0", "LicenseRef-NVIDIA-Proprietary", "BSD", "MIT-CMU", "Dual License X"]);
  deepStrictEqual(classifierLicenses(["License :: OSI Approved :: GNU General Public License v3 or later (GPLv3+)",
    "License :: OSI Approved :: MIT License", "License :: OSI Approved"]), ["GPL-3.0-or-later", "MIT"]);
});

test("a license file is named by the license its text states first", () => {
  strictEqual(identifyLicenseText(MIT_TEXT), "MIT");
  strictEqual(identifyLicenseText(`Copyright 2020\n${BSD_HEAD}\n3. Neither the name of the copyright holder nor the names`), "BSD-3-Clause");
  strictEqual(identifyLicenseText(`Copyright 2020\n${BSD_HEAD}\n2. Redistributions in binary form must reproduce it.`), "BSD-2-Clause");
  strictEqual(identifyLicenseText("  GNU LESSER GENERAL PUBLIC LICENSE\n  Version 2.1, February 1999\n ... GNU General Public License"), "LGPL-2.1");
  strictEqual(identifyLicenseText("Apache License\nVersion 2.0, January 2004\n\nthen an MIT notice: Permission is hereby granted, free of charge, to any person obtaining a copy"), "Apache-2.0");
  strictEqual(identifyLicenseText("LICENSE AGREEMENT FOR NVIDIA SOFTWARE DEVELOPMENT KITS"), "LicenseRef-NVIDIA-Proprietary");
  strictEqual(identifyLicenseText("All rights reserved."), null);
});

test("a Debian license line keeps its comma separators as the lower-precedence ones", () => {
  deepStrictEqual(["GPL-2+", "LGPL-2.1", "Expat", "BSD-3-clause", "LGPL-2.1+ or GPL-2+", "GPL-2+ or AFL-2.1, and MIT, and Tcl-BSDish",
    "BSD-3-clause, or GPL-2"].map(debianLicense), ["GPL-2.0-or-later", "LGPL-2.1-only", "MIT", "BSD-3-Clause",
    "LGPL-2.1-or-later OR GPL-2.0-or-later", "(GPL-2.0-or-later OR AFL-2.1) AND MIT AND Tcl-BSDish", "BSD-3-Clause OR GPL-2.0-only"]);
});

test("a machine-readable copyright file gives its Files: * license, the others apart; a free-form one only candidates", () => {
  const dep5 = `Format: https://www.debian.org/doc/packaging-manuals/copyright-format/1.0/\nUpstream-Name: x\n\nFiles: m4/*\n`
    + `Copyright: FSF\nLicense: GPL-2+\n\nFiles: *\nCopyright: someone\nLicense: Expat\n\nFiles: debian/*\nLicense: Expat\n\nLicense: GPL-2+\n text`;
  deepStrictEqual(debianCopyright(dep5), { license: "MIT", others: ["GPL-2.0-or-later"], from: "machine-readable" });
  deepStrictEqual(debianCopyright("This package was debianized by someone.\nSee /usr/share/common-licenses/GPL-2 for the text."),
    { license: null, candidates: ["GPL-2.0"], from: "free-form" });
});

test("an FFmpeg build's license comes from its own words: libavutil's string, the -L text, or its configure flags", () => {
  strictEqual(ffmpegLicense("\0libavutil license: GPL version 2 or later\0"), "GPL-2.0-or-later");
  strictEqual(ffmpegLicense("LGPL version 3 or later\0--prefix=/x --enable-libx264"), "LGPL-3.0-or-later");
  strictEqual(ffmpegLicense("ffmpeg is free software; you can redistribute it and/or\nmodify it under the terms of the GNU Lesser General Public\n"
    + "License as published by the Free Software Foundation; either\nversion 2.1 of the License, or (at your option) any later version."), "LGPL-2.1-or-later");
  strictEqual(ffmpegLicense("--prefix=/opt --enable-gpl --enable-version3 --enable-libx264\0"), "GPL-3.0-or-later");
  strictEqual(ffmpegLicense("--prefix=/opt --enable-gpl\0"), "GPL-2.0-or-later");
  strictEqual(ffmpegLicense("--prefix=/opt --disable-everything\0"), "LGPL-2.1-or-later");
  strictEqual(ffmpegLicense("--prefix=/opt --enable-gpl --enable-nonfree\0"), "LicenseRef-FFmpeg-nonfree");
  strictEqual(ffmpegLicense("no build information here"), null);
});

test("a declared dependency is its name, whatever extras, markers or commented quotes surround it", () => {
  const pyproject = `[project]\nname = "x"\ndependencies = [\n    "curl_cffi>=0.13",\n    # curl_cffi's store isn't 'enough'\n`
    + `    "imageio[ffmpeg]>=2.34",\n    "ltx-pipelines-mlx ; sys_platform == 'darwin'",\n    'Pillow',\n]\n\n[tool.ruff]\nextend = "../x.toml"\n`;
  deepStrictEqual(declaredDependencies(pyproject), ["curl-cffi", "imageio", "ltx-pipelines-mlx", "pillow"]);
  deepStrictEqual(declaredRequirements(pyproject), ["curl_cffi>=0.13", "imageio[ffmpeg]>=2.34", "ltx-pipelines-mlx ; sys_platform == 'darwin'", "Pillow"]);
  deepStrictEqual(declaredDependencies("[project]\ndependencies = []\n"), []);
  const script = "import sys\n# /// script\n# requires-python = \">=3.11\"\n# dependencies = [\n#   \"misaki[en]; sys_platform == 'darwin'\",\n"
    + "#   # preshed 3.0.14 breaks spaCy's tokenizer\n#   \"pyannote.audio>=4.0\",\n# ]\n# ///\nprint(1)\n";
  deepStrictEqual(declaredDependencies(scriptBlock(script)), ["misaki", "pyannote-audio"]);
  strictEqual(scriptBlock("print(1)\n"), null);
});

test("a requirement compares by its normalized name and what it says, not by spacing", () => {
  deepStrictEqual(["huggingface_hub>=0.26", "ltx-pipelines-mlx ; sys_platform == 'darwin'", "Pyannote.Audio >= 4.0", "imageio[ffmpeg]>=2.34"].map(requirementKey),
    ["huggingface-hub>=0.26", "ltx-pipelines-mlx;sys_platform=='darwin'", "pyannote-audio>=4.0", "imageio[ffmpeg]>=2.34"]);
});

test("every sidecar is read, with each script that carries its own PEP 723 block", () => {
  const envs = sidecarEnvironments(ROOT);
  deepStrictEqual(sidecarNames(ROOT), SIDECARS);
  deepStrictEqual([...new Set(envs.map((e) => e.sidecar))], SIDECARS);
  deepStrictEqual(envs.filter((e) => e.file !== "pyproject.toml").map((e) => e.env), ["asr/align.py", "asr/meralion.py",
    "asr/transcribe.py", "diarize/diarize.py", "diarize/hf_prefetch.py", "diarize/ser.py", "tts/synth.py"]);
});

test("a directory under sidecar/ with a pyproject.toml is a sidecar, as thirdPartyNotices finds them, and one without is not", () => {
  const root = mkdtempSync(join(tmpdir(), "sidecars-"));
  try {
    for (const [dir, toml] of [["newone", '[project]\ndependencies = ["pykakasi>=2.3"]\n'], ["asr", "[project]\ndependencies = []\n"], ["notes", null]]) {
      mkdirSync(join(root, "sidecar", dir), { recursive: true });
      if (toml) writeFileSync(join(root, "sidecar", dir, "pyproject.toml"), toml);
    }
    writeFileSync(join(root, "sidecar", "ruff-shared.toml"), "");
    deepStrictEqual(sidecarEnvironments(root).map((e) => [e.env, e.requirements]), [["asr", []], ["newone", ["pykakasi>=2.3"]]]);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("what else steers uv is requires-python and every line of the uv, extras and dependency-group tables, comments dropped", () => {
  const pyproject = '[project]\nname = "x"\nrequires-python = ">=3.11"  # floor\ndependencies = [\n    "a",\n]\n\n'
    + '[tool.uv.sources]\n# pull it from git\nltx = { git = "https://github.com/x/y.git", subdirectory = "p" }\n\n'
    + '[tool.ruff]\nline-length = 120\n\n[[tool.uv.index]]\nurl = "https://example.org/simple"\n\n[dependency-groups]\ndev = ["pytest"]\n';
  deepStrictEqual(resolutionSettings(pyproject), ['requires-python = ">=3.11"', "[tool.uv.sources]",
    'ltx = { git = "https://github.com/x/y.git", subdirectory = "p" }', "[[tool.uv.index]]", 'url = "https://example.org/simple"',
    "[dependency-groups]", 'dev = ["pytest"]']);
  deepStrictEqual(resolutionSettings(scriptBlock('# /// script\n# requires-python = ">=3.10,<3.13"\n# dependencies = ["numpy"]\n'
    + '# [tool.uv]\n# exclude-newer = "2026-01-01"\n# ///\n')), ['requires-python = ">=3.10,<3.13"', "[tool.uv]", 'exclude-newer = "2026-01-01"']);
  deepStrictEqual(resolutionSettings("[project]\ndependencies = []\n\n[tool.ruff]\nrequires-python = \">=3\"\n"), []);
});

test("a wheel counts for macOS arm64 or Linux x86_64, and each platform keeps every wheel of the best Python rank", () => {
  deepStrictEqual(["a-1-cp312-cp312-macosx_11_0_arm64.whl", "a-1-cp312-cp312-macosx_10_9_universal2.whl",
    "a-1-cp312-cp312-manylinux_2_17_x86_64.manylinux2014_x86_64.whl", "a-1-py3-none-any.whl", "a-1-cp312-cp312-win_amd64.whl",
    "a-1-cp312-cp312-manylinux_2_28_aarch64.whl", "a-1-cp312-cp312-musllinux_1_2_x86_64.whl"].map(wheelPlatform),
  ["macos-arm64", "macos-arm64", "linux-x86_64", "any", null, null, null]);
  const url = (f) => ({ url: `https://files.example/${f}`, size: 1 });
  const picked = pickWheels(["n-2-cp311-cp311-macosx_14_0_arm64.whl", "n-2-cp312-cp312-macosx_11_0_arm64.whl", "n-2-cp312-cp312-macosx_14_0_arm64.whl",
    "n-2-cp313-cp313-manylinux_2_28_x86_64.whl", "n-2-cp39-abi3-manylinux_2_28_x86_64.whl"].map(url));
  deepStrictEqual(Object.fromEntries(Object.entries(picked).map(([p, ws]) => [p, ws.map((w) => w.file)])), {
    "macos-arm64": ["n-2-cp312-cp312-macosx_11_0_arm64.whl", "n-2-cp312-cp312-macosx_14_0_arm64.whl"],
    "linux-x86_64": ["n-2-cp39-abi3-manylinux_2_28_x86_64.whl"],
  });
  deepStrictEqual(Object.keys(pickWheels([url("p-1-py3-none-any.whl")])), ["macos-arm64", "linux-x86_64"]);
});

test("native files are libraries and executables, not extension modules, scripts or data", () => {
  const entries = [
    "numpy/_core/_multiarray_umath.cpython-312-darwin.so", "tokenizers/tokenizers.abi3.so", "numpy.libs/libgfortran-a1b2c3d4.so.5.0.0",
    "PIL/.dylibs/libjpeg.62.4.0.dylib", "torch/lib/libtorch_cpu.so", "x/binaries/ffmpeg-linux-x86_64-v9.0.2", "x/assets/clip.wav",
    "x-1.dist-info/RECORD", "x-1.data/scripts/x", "x/resources/hook-tmpl", "setuptools/cli-64.exe",
  ].map((name) => ({ name, executable: !name.endsWith(".exe") }));
  deepStrictEqual(nativeFiles(entries).map((e) => e.name), ["numpy.libs/libgfortran-a1b2c3d4.so.5.0.0", "PIL/.dylibs/libjpeg.62.4.0.dylib",
    "torch/lib/libtorch_cpu.so", "x/binaries/ffmpeg-linux-x86_64-v9.0.2", "x/resources/hook-tmpl", "setuptools/cli-64.exe"]);
  deepStrictEqual(["a.cpython-312-x86_64-linux-gnu.so", "a.abi3.so", "liba.so", "a.so"].map(isExtensionModule), [true, true, false, false]);
  deepStrictEqual([[0x7f, 0x45, 0x4c, 0x46], [0xcf, 0xfa, 0xed, 0xfe], [0xca, 0xfe, 0xba, 0xbe], [0x23, 0x21, 0x2f, 0x62], [0x00, 0x61]]
    .map((b) => isNativeHeader(Buffer.from(b))), [true, true, true, false, false]);
});

test("a vendored file is the package's own, a library under a license of its own, or unknown until recorded", () => {
  strictEqual(classifyBinary("soundfile", "_soundfile_data/libsndfile_arm64.dylib").component, "libsndfile");
  strictEqual(classifyBinary("numpy", "numpy.libs/libgfortran-040039e1.so.5.0.0").component, "GCC runtime libraries");
  strictEqual(classifyBinary("imageio-ffmpeg", "imageio_ffmpeg/binaries/ffmpeg-macos-aarch64-v9.0").probe, "ffmpeg");
  strictEqual(classifyBinary("torch", "torch/lib/libtorch_cpu.dylib").own, true);
  strictEqual(classifyBinary("somepkg", "somepkg/.dylibs/libmystery.1.dylib"), null);
});

test("a zip's directory and members are read through ranges, whole-body replies and deflate included", async () => {
  const elf = Buffer.concat([Buffer.from([0x7f, 0x45, 0x4c, 0x46]), Buffer.alloc(5000, 7)]);
  const archive = zip([
    { name: "pkg/__init__.py", data: Buffer.from("x = 1\n") },
    { name: "pkg/bin/tool", data: elf, mode: 0o100755, deflate: true },
    { name: "pkg-1.dist-info/LICENSE", data: Buffer.from(MIT_TEXT), deflate: true },
  ]);
  const ranges = [];
  const partial = new RemoteZip("mem://a.whl", async (start, end) => {
    ranges.push(end - start + 1);
    return { status: 206, body: archive.subarray(start, end + 1) };
  }, archive.length);
  const entries = await partial.entries();
  deepStrictEqual(entries.map((e) => [e.name, e.size, e.executable]), [["pkg/__init__.py", 6, false], ["pkg/bin/tool", 5004, true],
    ["pkg-1.dist-info/LICENSE", MIT_TEXT.length, false]]);
  deepStrictEqual((await partial.head(entries[1], 4)), Buffer.from([0x7f, 0x45, 0x4c, 0x46]));
  strictEqual((await partial.read(entries[2])).toString("utf8"), MIT_TEXT);
  const whole = new RemoteZip("mem://b.whl", async () => ({ status: 200, body: archive }), archive.length);
  strictEqual((await whole.read((await whole.entries())[0])).toString("utf8"), "x = 1\n");
});

test("a tar's files are kept by path and its symlinks followed, relative and through a linked folder", () => {
  const links = new Map();
  const files = untar(tar([
    { name: "doc/gcc-16-base/copyright", data: Buffer.from("GCC") },
    { name: "doc/libgomp1", link: "gcc-16-base" },
    { name: "doc/libssl3t64/copyright", data: Buffer.from("OpenSSL") },
    { name: "doc/openssl/copyright", link: "../libssl3t64/copyright" },
  ]), links);
  deepStrictEqual([...files.keys()], ["doc/gcc-16-base/copyright", "doc/libssl3t64/copyright"]);
  deepStrictEqual(["doc/libgomp1/copyright", "doc/openssl/copyright", "doc/missing/copyright"]
    .map((p) => resolveIn(files, links, p)?.toString("utf8") ?? null), ["GCC", "OpenSSL", null]);
});

test("a lock's packages carry the declared dependencies that pull each in, every version and extra included", () => {
  const lock = { package: [
    { name: "jclaw-tts-sidecar", version: "0.1.0", source: { virtual: "." } },
    { name: "misaki", version: "0.9", source: { registry: "https://pypi.org/simple" }, dependencies: [{ name: "regex" }],
      "optional-dependencies": { en: [{ name: "phonemizer-fork" }] } },
    { name: "phonemizer-fork", version: "3.3", source: { registry: "https://pypi.org/simple" } },
    { name: "regex", version: "1", source: { registry: "https://pypi.org/simple" } },
    { name: "regex", version: "2", source: { registry: "https://pypi.org/simple" } },
    { name: "numpy", version: "2", source: { registry: "https://pypi.org/simple" }, dependencies: [{ name: "regex" }] },
  ] };
  deepStrictEqual(lockGraph(lock, ["misaki", "numpy"]).map((p) => [p.name, p.version, p.direct, p.via]), [
    ["misaki", "0.9", true, []], ["phonemizer-fork", "3.3", false, ["misaki"]], ["regex", "1", false, ["misaki", "numpy"]],
    ["regex", "2", false, ["misaki", "numpy"]], ["numpy", "2", true, []],
  ]);
});

test("dpkg's records give installed packages, and dependencies resolve through alternatives and Provides", () => {
  const status = "Package: ffmpeg\nStatus: install ok installed\nDepends: libavcodec62 (>= 7:8.0), libc6:any | libc6-alt\n"
    + "Description: tools\n more text\n\nPackage: libavcodec62\nStatus: install ok installed\nPre-Depends: libva-driver\n\n"
    + "Package: libc6\nStatus: install ok installed\n\nPackage: va-impl\nStatus: install ok installed\nProvides: libva-driver\n\n"
    + "Package: removed\nStatus: deinstall ok config-files\n";
  const packages = parseDpkgStatus(status);
  deepStrictEqual(packages.map((p) => p.Package), ["ffmpeg", "libavcodec62", "libc6", "va-impl"]);
  strictEqual(packages[0].Description, "tools\nmore text");
  deepStrictEqual(dependencyGroups("a (>= 1), b:any | c, d"), [["a"], ["b", "c"], ["d"]]);
  deepStrictEqual(Object.fromEntries([...dependencyRoots(packages, ["ffmpeg"])].map(([n, r]) => [n, [...r]])),
    { ffmpeg: ["ffmpeg"], libavcodec62: ["ffmpeg"], libc6: ["ffmpeg"], "va-impl": ["ffmpeg"] });
});

test("the packages an image's build names come from its history's apt-get install commands", () => {
  deepStrictEqual([...explicitPackages([
    "RUN /bin/sh -c apt-get update && apt-get install -y --no-install-recommends ca-certificates curl gnupg && curl -fsSL x # buildkit",
    "RUN /bin/sh -c apt-get install -y --no-install-recommends \\\n        zulu25-jre-headless \\\n        libatk1.0-0t64 && rm -rf /x",
    "COPY . /app",
  ])], ["ca-certificates", "curl", "gnupg", "zulu25-jre-headless", "libatk1.0-0t64"]);
});

test("the command line takes sections and an image, and refuses anything else", () => {
  deepStrictEqual(parseArgs([]), { only: ["sidecars", "image", "playwright", "sherpa"], image: null, check: false, help: false, error: null });
  deepStrictEqual(parseArgs(["--only", "sherpa"]).only, ["sherpa"]);
  deepStrictEqual(parseArgs(["--only", "image", "--image", "ghcr.io/x/y:v1"]).only, ["image"]);
  strictEqual(parseArgs(["--only", "sidecar"]).error, "unknown section sidecar");
  strictEqual(parseArgs(["--frobnicate"]).error, "unknown argument --frobnicate");
});

test("validation names a reason, a wrong flag, an absent field, an undeclared dependency and a declaration or setting out of step", () => {
  const base = { kind: "sidecar-package", name: "x", versions: ["1"], license: "GPL-3.0-only", licenseFrom: "License", source: "s",
    usedBy: ["fetch"], install: "i", copyleftOnly: true };
  const others = ["bundled-binary", "image-package", "first-use-download"].map((kind) => ({ ...base, kind, license: "MIT", copyleftOnly: false }));
  const env = [{ sidecar: "fetch", env: "fetch", declared: ["x"], requirements: ["x >= 1"], settings: ['requires-python = ">=3.10"'] }];
  const sources = { sidecars: { environments: { fetch: { declares: ["x>=1"], settings: ['requires-python=">=3.10"'] } } } };
  deepStrictEqual(validate({ sources, components: [base, ...others] }, env), []);
  deepStrictEqual(validate({ sources, components: [{ ...base, reason: "r" }, ...others] }, env),
    ["sidecar-package x: a reason, which belongs under copyleftOutsideBundle in gradle/third-party-licenses.json"]);
  deepStrictEqual(validate({ sources, components: [{ ...base, copyleftOnly: false }, ...others] }, env), ["sidecar-package x: copyleftOnly says false, its license GPL-3.0-only"]);
  deepStrictEqual(validate({ sources, components: [{ ...base, license: null, copyleftOnly: false }, ...others] }, env), ["sidecar-package x: no license"]);
  deepStrictEqual(validate({ sources: { sidecars: { environments: {} } }, components: [{ ...base, usedBy: ["video"] }, ...others] }, env),
    ["fetch: not resolved; rerun the tool", "fetch declares x, which the inventory does not list for fetch"]);
  deepStrictEqual(validate({ sources: { sidecars: { environments: { fetch: { declares: ["x>=2"], settings: ['requires-python = ">=3.10"'] }, gone: { declares: [] } } } },
    components: [base, ...others] }, env),
  ["gone: resolved, but no sidecar declares it any more; rerun the tool", 'fetch: declares ["x >= 1"], resolved ["x>=2"]; rerun the tool']);
  deepStrictEqual(validate({ sources: { sidecars: { environments: { fetch: { declares: ["x>=1"], settings: ['requires-python = ">=3.9"'] } } } }, components: [base, ...others] }, env),
    ['fetch: sets ["requires-python = \\">=3.10\\""], resolved with ["requires-python = \\">=3.9\\""]; rerun the tool']);
});

test("the committed inventory is valid and lists every dependency each sidecar declares", () => {
  deepStrictEqual(validate(inventory(), sidecarEnvironments(ROOT)), []);
  const usedBy = new Set(inventory().components.filter((c) => c.kind === "sidecar-package").flatMap((c) => c.usedBy));
  deepStrictEqual([...usedBy].sort(), SIDECARS);
});

test("the committed inventory renders as the tool writes it, so a hand edit shows", () => {
  const text = readFileSync(join(ROOT, INVENTORY), "utf8");
  const { sources, components } = JSON.parse(text);
  strictEqual(render(sources, components), text);
});

test("the ffmpeg imageio-ffmpeg bundles is copyleft-only GPL, for the video sidecar, inside the imageio-ffmpeg wheel and with no reason here", () => {
  const builds = inventory().components.filter((c) => c.kind === "bundled-binary" && c.name.startsWith("FFmpeg (imageio-ffmpeg build)"));
  deepStrictEqual(builds.map((b) => [b.name, b.license, b.copyleftOnly, b.usedBy, b.bundledIn.map((p) => p.split(" ")[0]), "reason" in b]), [
    ["FFmpeg (imageio-ffmpeg build), Linux x86_64", "GPL-3.0-or-later", true, ["video"], ["imageio-ffmpeg"], false],
    ["FFmpeg (imageio-ffmpeg build), macOS arm64", "GPL-2.0-or-later", true, ["video"], ["imageio-ffmpeg"], false],
  ]);
});

test("eSpeak NG counts as compiled into a library only by its internal functions beside the data tables it opens", () => {
  const all = "\0SelectTranslator\0LoadDictionary\0phontab\0phonindex\0intonations\0";
  strictEqual(hasEspeakNg(Buffer.from(all)), true);
  strictEqual(hasEspeakNg(Buffer.from("\0espeak_ng_Initialize\0espeak_Initialize\0")), false, "the public API alone, as a library linking libespeak-ng names it");
  strictEqual(hasEspeakNg(Buffer.from(all.replace("intonations", "x"))), false, "one table missing");
  strictEqual(hasEspeakNg(Buffer.from(all.replace("LoadDictionary", "x"))), false, "one internal function missing");
  strictEqual(hasEspeakNg(Buffer.alloc(0)), false);
});

test("the sherpa-onnx version and voices come from the code that downloads them", () => {
  strictEqual(sherpaNativeVersion('    public static final String VERSION = "1.13.4";'), "1.13.4");
  strictEqual(sherpaNativeVersion("no version here"), null);
  deepStrictEqual(sherpaVoices(`Map.of("b", new Spec(RELEASE + "voice-b.tar.bz2", "voice-b", Kind.VITS, "b.onnx"),
      "a", new Spec(RELEASE + "voice-a.tar.bz2", "voice-a", Kind.KOKORO, "model.onnx"));`), ["voice-a", "voice-b"]);
  deepStrictEqual(sherpaVoices(""), []);
});

test("rewriting the sherpa or the playwright section keeps the other's first-use downloads", () => {
  const ffmpeg = { kind: "first-use-download", name: "FFmpeg (Playwright build)", usedBy: ["browser tool"] };
  const sherpa = { kind: "first-use-download", name: "eSpeak NG", usedBy: ["JVM-native speech engine", "voice detector"] };
  const image = { kind: "image-package", name: "bash", usedBy: ["image"] };
  const fresh = { ...sherpa, versions: ["2"] };
  deepStrictEqual(replaceSection([ffmpeg, sherpa, image], "sherpa", [fresh]), [ffmpeg, image, fresh]);
  deepStrictEqual(replaceSection([ffmpeg, sherpa, image], "playwright", []), [sherpa, image]);
});

test("the committed inventory lists the sherpa-onnx release and voices the code downloads, eSpeak NG copyleft-only within them", () => {
  const read = (path) => readFileSync(join(ROOT, path), "utf8");
  const version = sherpaNativeVersion(read("app/services/voice/SherpaNative.java"));
  const voices = sherpaVoices(read("app/services/tts/TtsJvmEngine.java"));
  const sherpa = inventory().components.filter((c) => c.kind === "first-use-download" && !c.usedBy.includes("browser tool"));
  deepStrictEqual(sherpa.map((c) => [c.name, c.versions, c.license, c.copyleftOnly, c.usedBy]), [
    ["eSpeak NG", [`as compiled into sherpa-onnx native library ${version}`], "GPL-3.0-or-later", true, ["JVM-native speech engine", "voice detector"]],
    ["eSpeak NG data", voices.map((v) => `as bundled in the ${v} voice`), "GPL-3.0-or-later", true, ["JVM-native speech engine"]],
    ["sherpa-onnx native library, with ONNX Runtime", [version], "Apache-2.0 AND MIT", false, ["JVM-native speech engine", "voice detector"]],
  ]);
});

const UV = {
  kind: "image-package", name: "uv", versions: ["0.14.0"], license: "MIT OR Apache-2.0",
  licenseFrom: "/usr/share/doc/uv/LICENSE-MIT and LICENSE-APACHE, copied from its repository's release tag (read by hand)",
  source: "https://github.com/astral-sh/uv", usedBy: ["Docker image"],
  install: "Installed in the Docker image (copied in from the astral-sh/uv image; it runs the Python sidecars)",
  installedAs: "named", copyleftOnly: false,
};

test("a program the image's build copies in is listed as an image package named by the build (JF-1514)", () => {
  const both = new Map([["uv", { versions: new Set(["0.14.0"]), platforms: new Set(["linux/amd64", "linux/arm64"]) }]]);
  deepStrictEqual(copiedProgramComponents(both), [UV]);
  const one = new Map([["uv", { versions: new Set(["0.14.0"]), platforms: new Set(["linux/arm64"]) }]]);
  const { copyleftOnly, ...rest } = UV;
  deepStrictEqual(copiedProgramComponents(one), [{ ...rest, platforms: ["linux/arm64"], copyleftOnly }]);
  deepStrictEqual(copiedProgramComponents(new Map()), []);
});

test("uv's version is read from what the program prints", () => {
  const { version } = IMAGE_COPIED_PROGRAMS.find((p) => p.name === "uv");
  deepStrictEqual([version("uv 0.14.0 (a1b2c3d4e 2026-12-17)\n"), version("uvx 0.14.0"), version("")], ["0.14.0", null, null]);
});

test("the committed inventory lists the uv the Dockerfile pins, and the image carries its license files", () => {
  const dockerfile = readFileSync(join(ROOT, "Dockerfile"), "utf8");
  const pinned = /^COPY --from=ghcr\.io\/astral-sh\/uv:(\d+\.\d+\.\d+)@sha256:[0-9a-f]{64} \/uv \/uvx \/usr\/local\/bin\/$/m.exec(dockerfile)?.[1];
  deepStrictEqual(inventory().components.filter((c) => c.kind === "image-package" && c.name === "uv"), [{ ...UV, versions: [pinned] }]);
  strictEqual(/^COPY docker\/uv\/LICENSE-MIT docker\/uv\/LICENSE-APACHE \/usr\/share\/doc\/uv\/$/m.test(dockerfile), true);
  deepStrictEqual(["LICENSE-MIT", "LICENSE-APACHE"].map((f) => readFileSync(join(ROOT, "docker/uv", f), "utf8").split("\n")[0].trim()),
    ["MIT License", "Apache License"]);
});

test("an image package says how the image came by it, and a Zulu one points at Azul rather than Launchpad", () => {
  const byName = new Map(inventory().components.filter((c) => c.kind === "image-package").map((c) => [c.name, c]));
  deepStrictEqual(["bash", "ffmpeg", "libavcodec62"].map((n) => [byName.get(n).installedAs, byName.get(n).dependencyOf]),
    [["base", undefined], ["named", undefined], ["dependency", ["ffmpeg"]]]);
  deepStrictEqual([imageSource({ sourcePackage: "zulu25", homepage: "https://www.azul.com/products/core/" }), imageSource({ sourcePackage: "zulu25-ca" }),
    imageSource({ sourcePackage: "glibc", homepage: "https://www.gnu.org/software/libc/libc.html" })],
  ["https://www.azul.com/products/core/", "https://www.azul.com/downloads/", "https://launchpad.net/ubuntu/+source/glibc"]);
});

test("Playwright's ffmpeg is listed as copyleft-only, downloaded on first use and read for both Macs, Windows and both Linux platforms", () => {
  const [ffmpeg, ...more] = inventory().components.filter((c) => c.kind === "first-use-download" && c.usedBy.includes("browser tool"));
  deepStrictEqual([more.length, ffmpeg.name, ffmpeg.license, ffmpeg.copyleftOnly, ffmpeg.install.startsWith("Downloaded on first use"), ffmpeg.licenseFrom],
    [0, "FFmpeg (Playwright build)", "LGPL-2.1-or-later", true, true,
      "the build's own license text, read from ffmpeg-mac-arm64.zip, ffmpeg-mac.zip, ffmpeg-linux.zip, ffmpeg-linux-arm64.zip "
        + "and ffmpeg-win64.zip for revision 1013"]);
});

test("the packages whose metadata declared no license on 2026-11-19 carry one now", () => {
  const byName = new Map(inventory().components.filter((c) => c.kind === "sidecar-package").map((c) => [c.name, c.license]));
  const names = ["sentencepiece", "torchcodec", "pyannote-audio", "pyannote-core", "pyannote-database", "pyannote-metrics", "pyannote-pipeline"];
  deepStrictEqual(Object.fromEntries(names.map((n) => [n, byName.get(n)])), { sentencepiece: "Apache-2.0", torchcodec: "BSD-3-Clause",
    "pyannote-audio": "MIT", "pyannote-core": "MIT", "pyannote-database": "MIT", "pyannote-metrics": "MIT", "pyannote-pipeline": "MIT" });
});
