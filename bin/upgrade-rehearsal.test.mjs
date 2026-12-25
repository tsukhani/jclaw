// node --test bin/upgrade-rehearsal.test.mjs
// The rehearsal runs against stub releases, a stub gh and a stub Java, up to the old release's first start, where the
// release's stub jclaw.sh copies the scratch directory the rehearsal laid down and refuses to start. Nothing boots.
// Each stub release ships this tree's install.sh, which v1.1.3 and v1.1.8 published byte for byte.

import { deepStrictEqual, strictEqual } from "node:assert";
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { chmodSync, copyFileSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const SCRIPT = join(ROOT, "bin", "upgrade-rehearsal.sh");

const sha256 = (data) => createHash("sha256").update(data).digest("hex");
const executable = (path, text) => {
  writeFileSync(path, text);
  chmodSync(path, 0o755);
};
const zip = (tree, out) => {
  const run = spawnSync("zip", ["-q", "-r", out, "jclaw"], { cwd: tree, encoding: "utf8" });
  strictEqual(run.status, 0, `zip failed: ${run.stderr}`);
};
const readIfThere = (path) => (existsSync(path) ? readFileSync(path, "utf8") : null);

// `shim` and `completion install` write where the real ones do, so a write outside the scratch directory shows.
const JCLAW_SH = `#!/usr/bin/env bash
set -euo pipefail
dir=$(cd "$(dirname "$0")" && pwd)
[[ "$1" != --backend-port ]] || shift 2
case "$1" in
    shim)
        mkdir -p "\${JCLAW_BIN_DIR:-$HOME/.local/bin}"
        echo "exec $dir/jclaw.sh" > "\${JCLAW_BIN_DIR:-$HOME/.local/bin}/jclaw" ;;
    completion)
        mkdir -p "\${XDG_DATA_HOME:-$HOME/.local/share}/bash-completion/completions"
        echo "complete jclaw" > "\${XDG_DATA_HOME:-$HOME/.local/share}/bash-completion/completions/jclaw" ;;
    start)
        cp -R "$dir/.." "$REPORT"
        echo "$dir" > "$REPORT/install-dir"
        exit 1 ;;
    stop) ;;
esac
`;

// gh release view (the latest release's tag), gh release list (the $LISTING JSON through the caller's --jq) and gh
// release download, from $RELEASES/<tag>/.
const GH = `#!/bin/sh
case "$1 $2" in
    "release view") echo v1.1.8 ;;
    "release list")
        [ -z "\${GH_LIST_FAILS:-}" ] || { echo "HTTP 502" >&2; exit 1; }
        while [ $# -gt 0 ]; do
            case "$1" in
                --jq) expr=$2; shift 2 ;;
                *) shift ;;
            esac
        done
        printf '%s' "$LISTING" | jq -r "$expr" ;;
    "release download")
        tag=$3
        shift 3
        while [ $# -gt 0 ]; do
            case "$1" in
                -p) files="\${files:-} $2"; shift 2 ;;
                -D) dir=$2; shift 2 ;;
                *) shift ;;
            esac
        done
        for f in $files; do cp "$RELEASES/$tag/$f" "$dir/" || exit 1; done ;;
    *) exit 1 ;;
esac
`;

// What GitHub lists today, newest first: the cleanup keeps the five newest, so v1.0.37 is gone.
const PUBLISHED = [["v1.1.8", "2026-12-11T04:36:37Z"], ["v1.1.6", "2026-12-09T18:39:57Z"], ["v1.1.5", "2026-12-09T14:01:35Z"],
  ["v1.1.4", "2026-12-09T07:24:05Z"], ["v1.1.3", "2026-12-08T10:18:50Z"]]
  .map(([tagName, createdAt]) => ({ tagName, createdAt, isDraft: false, isPrerelease: false }));

const confOf = (version) => `application.name=jclaw\napplication.version=${version}\ndb.url=jdbc:h2:file:data/jclaw\n`;

// A scratch home holding the releases the two legs take, v1.1.3 as the oldest listed and v1.1.8 as the latest, and a
// candidate.
const rehearse = (args, { javaVersion = "25.0.1", installSum, linux = false, listing = PUBLISHED, env = {} } = {}) => {
  const home = mkdtempSync(join(tmpdir(), "upgrade-rehearsal-"));
  try {
    const releases = join(home, "releases");
    for (const version of ["1.1.3", "1.1.8"]) {
      const tree = join(home, "bundles", version);
      mkdirSync(join(tree, "jclaw", "conf"), { recursive: true });
      writeFileSync(join(tree, "jclaw", "conf", "application.conf"), confOf(version));
      executable(join(tree, "jclaw", "jclaw.sh"), JCLAW_SH);
      const release = join(releases, `v${version}`);
      mkdirSync(release, { recursive: true });
      zip(tree, join(release, "jclaw-bundle.zip"));
      copyFileSync(join(ROOT, "install.sh"), join(release, "install.sh"));
      writeFileSync(join(release, "SHA256SUMS"), `${sha256(readFileSync(join(release, "jclaw-bundle.zip")))}  jclaw-bundle.zip\n`
        + `${installSum ?? sha256(readFileSync(join(release, "install.sh")))}  install.sh\n`);
    }
    const candidate = join(home, "bundles", "candidate");
    mkdirSync(join(candidate, "jclaw", "conf"), { recursive: true });
    writeFileSync(join(candidate, "jclaw", "conf", "application.conf"), confOf("9.9.9"));
    zip(candidate, join(home, "candidate.zip"));
    const stubs = join(home, "stub-bin");
    mkdirSync(stubs);
    executable(join(stubs, "gh"), GH);
    // A Linux host with apt-get and no bubblewrap, whose sudo only records what it was asked to run.
    if (linux) {
      executable(join(stubs, "uname"), `#!/bin/sh\ncase "$1" in -m) echo x86_64 ;; *) echo Linux ;; esac\n`);
      executable(join(stubs, "apt-get"), "#!/bin/sh\nexit 0\n");
      executable(join(stubs, "sudo"), `#!/bin/sh\necho "$*" >> "${join(home, "sudo-calls")}"\n`);
    }
    // jclaw.sh starts on JAVA_HOME's Java, ahead of the PATH's, so that is the one install.sh must accept.
    const javaHome = join(home, "java");
    mkdirSync(join(javaHome, "bin"), { recursive: true });
    executable(join(javaHome, "bin", "java"), `#!/bin/sh\necho 'openjdk version "${javaVersion}" 2025-10-21 LTS' >&2\n`);
    const user = join(home, "user");
    const tmp = join(home, "tmp");
    mkdirSync(user);
    mkdirSync(tmp);
    const report = join(home, "report");
    const run = spawnSync("bash", [SCRIPT, ...args, join(home, "candidate.zip")], { encoding: "utf8", env: {
      PATH: `${stubs}:${process.env.PATH}`, HOME: user, TMPDIR: tmp, JAVA_HOME: javaHome, RELEASES: releases, REPORT: report,
      LISTING: JSON.stringify(listing), ...env } });
    return { code: run.status, stdout: run.stdout, stderr: run.stderr,
      installDir: readIfThere(join(report, "install-dir"))?.trim(),
      manifest: readIfThere(join(report, "jclaw", ".jclaw-manifest")),
      conf: readIfThere(join(report, "jclaw", "conf", "application.conf")),
      shim: readIfThere(join(report, "bin", "jclaw")),
      completion: readIfThere(join(report, "share", "bash-completion", "completions", "jclaw")),
      home: readdirSync(user), tmp: readdirSync(tmp), sudo: readIfThere(join(home, "sudo-calls")) };
  } finally {
    rmSync(home, { recursive: true, force: true });
  }
};

for (const [leg, args, version] of [["the large leg", ["--large"], "1.1.3"], ["the small leg", [], "1.1.8"]]) {
  test(`${leg} installs v${version} by its own install.sh, so the upgrade reads its unedited conf as unedited`, () => {
    const run = rehearse(args);
    deepStrictEqual({ code: run.code, stdout: run.stdout, stderr: run.stderr }, { code: 1,
      stdout: `[rehearsal] Upgrading v${version}, as users install it, to the candidate's 9.9.9.\n`,
      stderr: `[rehearsal] FAILED while booting v${version}: jclaw.sh start exited non-zero\n` });
    strictEqual(run.conf, confOf(version), "the install boots on the conf its release shipped");
    // jclaw.sh upgrade installs the new release's conf only when the live one's hash is the manifest's conf_sha256.
    strictEqual(run.manifest?.replace(/^installed_at=\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$/m, "installed_at=<time>"),
      `version=${version}\nconf_sha256=${sha256(run.conf)}\ninstalled_at=<time>\n`);
    strictEqual(run.shim, `exec ${run.installDir}/jclaw.sh\n`, "the jclaw command install.sh writes stays in the scratch directory");
    strictEqual(run.completion, "complete jclaw\n", "so does the shell completion");
    deepStrictEqual(run.home, [], "nothing the install writes lands in the home directory");
    deepStrictEqual(run.tmp, [], "the scratch directory and install.sh's download go when the script exits");
  });
}

test("install.sh checks JAVA_HOME's Java, the one jclaw.sh starts on, and a Java older than 25 stops the rehearsal there", () => {
  const run = rehearse(["--large"], { javaVersion: "24.0.2" });
  strictEqual(run.code, 1);
  const lines = run.stderr.split("\n");
  strictEqual(lines[0], "[rehearsal] FAILED while installing v1.1.3: v1.1.3's install.sh exited non-zero");
  strictEqual(lines.includes("error: Found Java 24, but JClaw needs Java 25 or newer."), true, run.stderr);
  strictEqual(run.manifest, null, "nothing was booted");
  deepStrictEqual(run.tmp, []);
});

test("an install.sh that does not match the release's SHA256SUMS is never run", () => {
  const run = rehearse(["--large"], { installSum: "0".repeat(64) });
  deepStrictEqual({ code: run.code, stdout: run.stdout, stderr: run.stderr, installDir: run.installDir }, { code: 1,
    stdout: "[rehearsal] Upgrading v1.1.3, as users install it, to the candidate's 9.9.9.\n",
    stderr: "[rehearsal] FAILED while downloading v1.1.3: v1.1.3's install.sh does not match its published SHA256SUMS\n",
    installDir: undefined });
});

test("on Linux install.sh's offer to install bubblewrap with sudo is declined, even with JCLAW_ASSUME_YES=1 set", () => {
  const run = rehearse(["--large"], { linux: true, env: { JCLAW_ASSUME_YES: "1" } });
  deepStrictEqual({ code: run.code, stderr: run.stderr, sudo: run.sudo }, { code: 1,
    stderr: "[rehearsal] FAILED while booting v1.1.3: jclaw.sh start exited non-zero\n", sudo: null });
  strictEqual(run.manifest?.split("\n")[0], "version=1.1.3", "the install went on without bubblewrap");
});

test("the large leg upgrades the oldest published release GitHub lists, the last one the cleanup would delete", () => {
  const draft = { tagName: "v1.1.0", createdAt: "2026-12-01T00:00:00Z", isDraft: true, isPrerelease: false };
  const candidate = { tagName: "v1.1.1-rc.1", createdAt: "2026-12-02T00:00:00Z", isDraft: false, isPrerelease: true };
  const run = rehearse(["--large"], { listing: [...PUBLISHED, candidate, draft] });
  deepStrictEqual({ code: run.code, stdout: run.stdout, stderr: run.stderr }, { code: 1,
    stdout: "[rehearsal] Upgrading v1.1.3, as users install it, to the candidate's 9.9.9.\n",
    stderr: "[rehearsal] FAILED while booting v1.1.3: jclaw.sh start exited non-zero\n" });
});

test("JCLAW_REHEARSAL_LARGE_BASE names the large leg's release, and GitHub's list is not read", () => {
  const run = rehearse(["--large"], { env: { JCLAW_REHEARSAL_LARGE_BASE: "v1.1.8", GH_LIST_FAILS: "1" } });
  deepStrictEqual({ code: run.code, stdout: run.stdout, stderr: run.stderr }, { code: 1,
    stdout: "[rehearsal] Upgrading v1.1.8, as users install it, to the candidate's 9.9.9.\n",
    stderr: "[rehearsal] FAILED while booting v1.1.8: jclaw.sh start exited non-zero\n" });
});

test("the large leg stops, naming the repository, when gh cannot list its releases", () => {
  const run = rehearse(["--large"], { env: { GH_LIST_FAILS: "1" } });
  deepStrictEqual({ code: run.code, stdout: run.stdout, stderr: run.stderr, installDir: run.installDir }, { code: 1, stdout: "",
    stderr: "HTTP 502\n[rehearsal] FAILED while finding the oldest release: gh could not list the releases of tsukhani/jclaw\n",
    installDir: undefined });
});

// search_rebuild runs after a real boot, which no stub has, so it runs here on its own, over a boot's log.
const searchRebuild = (log) => {
  const dir = mkdtempSync(join(tmpdir(), "search-rebuild-"));
  try {
    mkdirSync(join(dir, "logs"));
    writeFileSync(join(dir, "logs", "application.log"), log.map((line) => `${line}\n`).join(""));
    const source = readFileSync(SCRIPT, "utf8");
    const functions = ["say", "fail", "boot_log", "search_rebuild"]
      .map((name) => source.match(new RegExp(`^${name}\\(\\) \\{(?: .*\\}$|\\n[\\s\\S]*?^\\}$)`, "m"))[0]);
    const run = spawnSync("bash", ["-c", `set -euo pipefail\napp=$1 log_lines=1 step=waiting\nsleep() { :; }\n${functions.join("\n")}\nsearch_rebuild`,
      "search-rebuild", dir], { encoding: "utf8" });
    return { code: run.status, stdout: run.stdout, stderr: run.stderr };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
};
const FINISHED = "14:02:41.120 [jclaw-search-rebuild] INFO  play - [search/INFO] Search index rebuild finished: rows=433500 in 13 s";

test("the large leg says what the start took beside what one that waits for the search rebuild takes", () => {
  deepStrictEqual(searchRebuild(["14:00:00.000 [main] INFO  play - Started in 9999 ms: the old release",
    "14:01:50.000 [main] INFO  play - Started in 25100 ms: the training run",
    "14:02:28.000 [main] INFO  play - Started in 2210 ms: the real start", FINISHED]), { code: 0, stderr: "",
    stdout: "[rehearsal] The start took 2210 ms and the search index's rebuild 13 s after it (rows=433500 in 13 s): "
      + "a start that waits for the rebuild takes about 15210 ms.\n" });
});

for (const [what, log, reason] of [
  ["failed", ["old", "x INFO  play - Started in 2210 ms", "x Search index rebuild failed in TASK; searches can miss matches"],
    "the search index was not rebuilt: x Search index rebuild failed in TASK; searches can miss matches"],
  ["never ended", ["old", "x INFO  play - Started in 2210 ms"], "the search index was not rebuilt within 10 min of the start"],
  ["finished only in the old release's log", [FINISHED], "the search index was not rebuilt within 10 min of the start"],
]) {
  test(`the large leg fails when the search rebuild ${what}`, () => {
    deepStrictEqual(searchRebuild(log), { code: 1, stdout: "", stderr: `[rehearsal] FAILED while waiting: ${reason}\n` });
  });
}

for (const [what, listing] of [["no release", []], ["only a draft and a prerelease", [
  { tagName: "v1.2.0", createdAt: "2026-12-12T00:00:00Z", isDraft: true, isPrerelease: false },
  { tagName: "v1.2.0-rc.1", createdAt: "2026-12-13T00:00:00Z", isDraft: false, isPrerelease: true }]]]) {
  test(`the large leg stops when GitHub lists ${what} to upgrade`, () => {
    const run = rehearse(["--large"], { listing });
    deepStrictEqual({ code: run.code, stdout: run.stdout, stderr: run.stderr, installDir: run.installDir }, { code: 1, stdout: "",
      stderr: "[rehearsal] FAILED while finding the oldest release: tsukhani/jclaw lists no published release to upgrade\n",
      installDir: undefined });
  });
}
