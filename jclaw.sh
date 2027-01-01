#!/usr/bin/env bash
set -euo pipefail

# A shell can sit in a directory that is gone, such as an install an older
# release's `upgrade` replaced — without this, every subshell prints getcwd
# errors before any output.
pwd -P >/dev/null 2>&1 || cd "${0%/*}" 2>/dev/null || cd / 2>/dev/null

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
# JClaw runs from the real folder and calls this script there, so no link to the install is followed while it runs (JF-1611).
REAL_DIR="$(cd "$SCRIPT_DIR" && pwd -P)"
# The install as the operator names it, which the JVM hands on when it calls this script by the real folder.
INSTALL_PATH="$SCRIPT_DIR"
if [[ "$SCRIPT_DIR" == "$REAL_DIR" && -n "${JCLAW_INSTALL_PATH:-}" \
    && "$(cd "$JCLAW_INSTALL_PATH" 2>/dev/null && pwd -P || true)" == "$REAL_DIR" ]]; then
    INSTALL_PATH="$JCLAW_INSTALL_PATH"
fi
export JCLAW_INSTALL_PATH="$INSTALL_PATH"
FRONTEND_PID_FILE="frontend.pid"

# Git Bash / MSYS2 / Cygwin drive NATIVE Windows binaries (the java.exe the
# Windows installer unpacks) from a POSIX shell. Those cannot resolve a /c/...
# path and split classpaths on ';', so anything handed to them needs translating
# — and where a relative path will do, it is the portable answer (JCLAW-1104).
case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) IS_WINDOWS=1; IS_LINUX=0; CP_SEP=';' ;;
    Linux)                IS_WINDOWS=0; IS_LINUX=1; CP_SEP=':' ;;
    *)                    IS_WINDOWS=0; IS_LINUX=0; CP_SEP=':' ;;
esac

# Absolute POSIX path -> native form. No-op off Windows.
native_path() {
    if [[ "$IS_WINDOWS" == 1 ]]; then cygpath -w "$1"; else printf '%s\n' "$1"; fi
}

# The compiled classes as a class path entry. A bundle or dist from play1 1.13.77 on carries them as
# precompiled/classes.jar, which wins over a precompiled/java left beside it, as it does for Play; a clone has the folder.
installed_classes() {
    if [[ -f "$SCRIPT_DIR/precompiled/classes.jar" ]]; then
        printf '%s\n' "$SCRIPT_DIR/precompiled/classes.jar"
    else
        printf '%s\n' "$SCRIPT_DIR/precompiled/java"
    fi
}

# True when netstat is present and shows no TCP socket on $1 ("listen": no
# listener). netstat reads the kernel table in milliseconds; macOS lsof first walks
# every descriptor of every process, 20-80 s beside a descriptor-heavy one (a
# Virtualization.framework VM held 47k, measured 2026-10-21), so it only runs once
# netstat has seen something. A failed or missing netstat is "not quiet".
_port_quiet() {
    local port="$1" mode="${2:-}"
    command -v netstat >/dev/null 2>&1 || return 1
    netstat -an 2>/dev/null | awk -v p="[.:]${port}\$" -v m="$mode" '
        $1 ~ /^tcp/ && ($4 ~ p || (m != "listen" && $5 ~ p)) && (m != "listen" || $6 == "LISTEN") { found = 1; exit }
        END { exit found ? 1 : 0 }'
}

# One pid per line for sockets on $1; pass "listen" to keep only LISTENing ones.
# lsof is absent from Git Bash, so Windows falls back to netstat. Exit 2 means
# NEITHER tool exists: callers must not read that as "the port is free", which is
# how the pre-start conflict check would quietly stop guarding (JCLAW-1105).
_port_pids() {
    local port="$1" mode="${2:-}"
    if command -v lsof >/dev/null 2>&1; then
        _port_quiet "$port" "$mode" && return 0
        if [[ "$mode" == listen ]]; then
            lsof -nP -ti :"$port" -sTCP:LISTEN 2>/dev/null || true
        else
            lsof -nP -ti :"$port" 2>/dev/null || true
        fi
        return 0
    fi
    if command -v netstat >/dev/null 2>&1; then
        # Windows: "TCP  0.0.0.0:9000  0.0.0.0:0  LISTENING  1234"
        netstat -ano 2>/dev/null | awk -v p="$port" -v m="$mode" '
            $1 == "TCP" && $2 ~ ":" p "$" { if (m != "listen" || $4 == "LISTENING") print $5 }' \
            | sort -u
        return 0
    fi
    return 2
}
port_pids()          { _port_pids "$1"; }
# True when something accepts a connection on 127.0.0.1:$1. bash's own /dev/tcp:
# loopback refuses at once when nothing listens, so no tool and no timeout. It is
# the only pre-start check because bind() would not fail in its place: Netty's
# SO_REUSEADDR binds *:PORT beside another process's 127.0.0.1:PORT, and loopback
# traffic then goes to that process while Play logs "Listening" (measured
# 2026-10-21).
port_answers() {
    ( exec 3<>"/dev/tcp/127.0.0.1/$1" ) 2>/dev/null
}

# How to refer to this script in help/usage text: the global `jclaw` shim when
# it's on PATH and resolves to THIS install (the shim `exec`s jclaw.sh, so $0
# can't tell a shim call from a direct ./jclaw.sh call — we detect the shim
# instead), otherwise ./jclaw.sh. Computed once; referenced as ${INVOKE} in every
# user-facing command example below.
INVOKE='./jclaw.sh'
_invoke_shim="$(command -v jclaw 2>/dev/null || true)"
if [[ -n "$_invoke_shim" ]] && grep -qF "$INSTALL_PATH/jclaw.sh" "$_invoke_shim" 2>/dev/null; then
    INVOKE='jclaw'
fi
unset _invoke_shim

# Bundle-mode play resolution. Runs unconditionally on every dispatch
# (including stop, secret, status, logs) so any code path that shells
# out to `play` finds the bundled launcher next to this script before
# the system one. Originally lived inside check_prereqs/check_play, but
# stop didn't call check_prereqs — so `./jclaw.sh stop` from a fresh
# bundle hit `play: command not found` even though ./play sat right
# next to jclaw.sh. Hoisting to top-level decouples binary resolution
# (always needed when any command shells out to play) from prerequisite
# validation (only needed for build/run paths).
if [[ -x "$SCRIPT_DIR/play" ]]; then
    export PATH="$REAL_DIR:$PATH"
fi

# Every bin/java under $1, one per line. Matches both `java` (Unix) and `java.exe`
# (Windows, run via Git Bash) and handles the macOS Contents/Home nesting.
jre_javas_in() {
    find "$1" -type f \( -name java -o -name java.exe \) 2>/dev/null | grep -E '/bin/java(\.exe)?$' || true
}

# The folder whose jre/ JClaw runs on: the install, which every agent's command finds read-only, however long it has run
# and whatever a start puts there since (JF-1641). Releases up to v1.1.22 kept it beside the install, where a command may
# write, so that folder counts only where .jclaw-java says "beside" (bring_jre_in, install.ps1). Nothing for a source
# checkout, which runs on the host's Java.
jre_parent() {
    local word=""
    if [[ -d "$REAL_DIR/app" || -e "$REAL_DIR/.git" ]]; then return 0; fi
    if [[ -f "$REAL_DIR/.jclaw-java" ]]; then read -r word < "$REAL_DIR/.jclaw-java" || true; fi
    if [[ "$word" == beside && ! -d "$REAL_DIR/jre" ]]; then
        (cd "$REAL_DIR/.." && pwd)
    else
        printf '%s\n' "$REAL_DIR"
    fi
}

# Says that a Java beside the install goes unused, and what the operator can do with it.
jre_beside_note() {
    local beside
    beside="$(cd "$REAL_DIR/.." && pwd)/jre"
    if [[ "$(jre_parent)" != "$REAL_DIR" || -z "$(jre_javas_in "$beside" | head -1)" ]]; then return 0; fi
    if [[ -d "$REAL_DIR/jre" ]]; then
        echo "    Java runtime: JClaw runs on the Java in $REAL_DIR/jre. It does not use $beside, so you can delete that folder."
    else
        echo "    Java runtime: JClaw does not use the Java in $beside, since an agent's command may have put it there."
        echo "                  If you trust it and want JClaw to use it, copy it to $REAL_DIR/jre and start JClaw again."
    fi
}

# JClaw's own Java. A fresh install by the one-line installers (install.sh / install.ps1)
# has a self-contained Zulu JRE 25 in its jre/, unless JCLAW_NO_JRE=1 or Azul has no build
# for the host, and Settings can switch an install on a host Java to one. Prefer it on PATH
# so `jclaw start/restart/...` run without a system-wide Java. No-op in a dev clone (no jre/)
# and whenever JCLAW_JRE_SKIP is set. apply_staged_jre runs it again after it swaps the folder.
use_bundled_jre() {
    local parent java_bin
    parent="$(jre_parent)"
    [[ -z "${JCLAW_JRE_SKIP:-}" && -n "$parent" && -d "$parent/jre" ]] || return 0
    java_bin=$(jre_javas_in "$parent/jre" | head -1)
    [[ -n "$java_bin" ]] || return 0
    JAVA_HOME="$(cd "$(dirname "$(dirname "$java_bin")")" && pwd)"
    export JAVA_HOME
    export PATH="$JAVA_HOME/bin:$PATH"
}
use_bundled_jre

# Audience detection: developers run from a `git clone`, end users run
# from an unzipped `play dist` tarball with no .git/ in tow. Used by
# both show_intro (bare invocation banner) and usage (--help / unknown
# arg) to render an appropriately-scoped command surface — no point
# offering `setup` to someone who can't run it. Anchored at SCRIPT_DIR
# so the classification follows where jclaw.sh lives, not where the
# user happened to cd. No git starts without a .git here: it would look for
# a repository in the folders above and read the home folder's settings,
# which agents may change in a container (JF-1747).
is_developer_clone() {
    [[ -e "$SCRIPT_DIR/.git" ]] || return 1
    /usr/bin/git -C "$SCRIPT_DIR" rev-parse --is-inside-work-tree >/dev/null 2>&1
}

usage() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} [options] <https|no-https|secret|setup|init-worktree|reset|start|stop|restart|status|logs|loadtest|scrapetest|grapheval|evals|diagnostics|check|check-arch|land|test|e2e|dist|bundle|backup|restore|repair|compact|db-clean|db-status|completion|shim|uninstall|help>

Commands:
  setup     One-time per-clone bootstrap: wires git hooks (.githooks/),
            installs frontend dependencies (so pre-commit's lint-staged works),
            generates certs/.env (with a fresh application secret) if missing,
            and checks 'origin', adding the 'github' remote when missing. Run once
            after every fresh clone. Idempotent — safe to re-run.
  init-worktree
            Slim per-worktree bootstrap: ensures certs/.env carries a fresh
            application secret (if missing). Invoked automatically by
            .githooks/post-checkout on \`git worktree add\`; run by hand to
            back-fill pre-hook worktrees.
  secret    Generate (or rotate) the application secret in certs/.env (delegates
            to 'play secret', which writes the variable named in
            application.conf's \${...} placeholder). Run after a suspected
            leak or as routine hygiene. Restart the app to pick up the new
            value.
  https     Generate a TLS PEM cert+key at certs/host.cert and host.key
            (mkcert preferred, openssl fallback). The next 'start' enables
            the 9443 HTTPS listener (HTTP/2 + HTTP/3 via ALPN) when those
            certs pass strict validation. conf/application.conf is never
            modified — the toggle is purely cert presence + validity.
  no-https  Disable HTTPS by deleting certs/host.cert and host.key. The
            next 'start' boots HTTP/1.1 only on port 9000.
  reset     Clear the admin password hash from the Config DB so the next
            launch routes through the in-app /setup-password flow. Use
            when the operator has forgotten the password and is locked
            out of the running instance. Safe to run while the app is
            up (db.url has AUTO_SERVER=TRUE).
  start     Start the Play backend and Nuxt frontend
  stop      Stop the running Play backend and Nuxt frontend
  restart   Stop and start (combines stop + start)
  status    Show whether backend and frontend are running
  logs      Tail the production application log
  loadtest  Drive chat turns through the in-process load-test harness
  scrapetest
            Run the scrape corpus against one rung of the fetch ladder and
            report access rates. Needs the backend running.
  grapheval Certify local Ollama decision models for graph extraction.
            Needs the backend running.
  evals     Validate the eval dataset in evals/suites, and score a
            recorded agent run against it. Offline — no backend, no model.
  diagnostics
            Compile (and optionally test) and print every compile error,
            test failure and ArchUnit violation as one JSON array — the
            machine-readable form of what 'test' prints for a human.
  check     Run what fails without running a test: wildcard imports,
            import order, the compile of app/ and test/ with NullAway and
            Error Prone, Ruff, ShellCheck, ESLint, Stylelint and the
            typecheck. --backend-only leaves the frontend out.
  check-arch
            Run the ArchUnit and conformance test classes alone.
  land      Land a branch on main: check, Sonar, check-arch, the tests it
            changes and, for a change to it, the software factory's checks on
            its tip in its worktree, then a fast-forward of the main checkout.
  test      Run backend tests (./gradlew test), frontend tests (pnpm test),
            and frontend quality gates (stylelint, lint, typecheck), and
            report a consolidated pass/fail summary. Exits non-zero on any
            failure.
  e2e       Run the Playwright end-to-end suite against an already-running
            server. Separate from 'test' by design — needs a live server and
            JCLAW_ADMIN_PASSWORD from certs/.env. Local UAT, not a gate.
  dist      Build the developer-distribution zip at dist/jclaw.zip and exit.
            Runs precompile + frontend build + \`play dist\`; operators
            unzipping the result need Java 25 + Gradle + Play 1 fork on
            their machine to launch it. For a self-contained tarball,
            see \`bundle\` (or the Dockerfile, which ships the same artifact).
  bundle    Build the self-contained bundle zip at dist/jclaw-bundle.zip and
            exit. Like \`dist\` but via \`play bundle\` — bakes in the framework,
            resolved deps, and a \`./play\` launcher, so the unzipped tree runs
            with only a Java 25 JRE (no Gradle/Play install). Same artifact the
            Dockerfile ships inside the container image.
  backup    Back up the database (online through the running instance, or from
            the closed file), into data/backups/. --list shows what is there.
  restore   Replace the database with a backup zip or a listed backup id. Stops
            and restarts a running instance; keeps the current file, its trace
            and the graph in data/ as <name>.pre-restore-<time> until the next
            backup.
  repair    Rebuild a damaged database from what H2's recovery tool can still
            read, verify it, and keep the damaged file aside. Stops and
            restarts a running instance.
  compact   Rewrite the database file with its live data alone, removing the
            old copies of the credentials it held before they were encrypted.
            Stops and restarts a running instance.
  db-clean  Delete the files a successful repair left behind.
  db-status Database size, free space, health, last backup and repair remnants.
  completion Print a shell completion script (completion <bash|zsh|install|uninstall>) so
            \`${INVOKE} <TAB>\` completes subcommands. The installer wires this up;
            run it by hand for dev clones or after an upgrade.
  shim      Rewrite the \`jclaw\` command so it points at this install.
  uninstall Remove an installed JClaw: undo completion wiring, drop the \`jclaw\`
            shim, and delete the install dir (~/.jclaw). Warns first, then
            confirms. Not applicable to a developer git clone.
  help      Print this usage reference and exit. Equivalent to --help / -h.

Options:
  --dev                   Run in development mode (play run + pnpm dev)
  --backend-port <port>   Play backend port (default: 9000)
  --frontend-port <port>  Nuxt dev server port, dev mode only (default: 3000)

Environment:
  JCLAW_JVM_HEAP          Symmetric heap override — sets both -Xms and -Xmx to
                          the same value. Default is asymmetric (Xms 128m, Xmx
                          2g) to avoid committing 2 GB at boot on idle deploys;
                          ZGC handles resize without pauses, so a fixed heap
                          isn't required for latency.
                          Example: JCLAW_JVM_HEAP=4g ${INVOKE} start
  JCLAW_JVM_XMS           Override -Xms only (default: 128m).
  JCLAW_JVM_XMX           Override -Xmx only (default: 2g).
  JCLAW_JVM_SOFTMAX       ZGC soft heap target (default: 1g) — the size ZGC
                          collects toward, exceeding it only up to -Xmx to
                          avoid allocation stalls. Not derived from the heap,
                          so raise it when you raise -Xmx or ZGC keeps
                          targeting 1g. Must stay above the live set.
                          Example: JCLAW_JVM_HEAP=8g JCLAW_JVM_SOFTMAX=4g ${INVOKE} start
  JCLAW_JVM_OPTS          Extra JVM flags appended after the built-in set.
                          Last-wins for value flags (e.g. MaxDirectMemorySize),
                          so this lets you override most hardcoded settings.
                          Example: JCLAW_JVM_OPTS='-XX:MaxDirectMemorySize=512m'
  MALLOC_ARENA_MAX        glibc malloc arenas on Linux (default: 2; macOS has
                          none). More arenas keep more freed native memory.
  JCLAW_FORCE_SPA_BUILD   Rebuild the SPA even when public/spa looks up to
                          date. The build is normally skipped unless a
                          frontend source changed since the last build;
                          set this when the change lies outside those
                          sources (e.g. a build-time env var) and the SPA
                          must be rebuilt.

Load-test options (only used with the 'loadtest' command):
  --path <turn|stream|compare>
                          How each turn is sent (default: turn). turn: as the
                          chat page does, POST /api/chat/turn read from the
                          conversation's stream, which each worker subscribes
                          to before its first turn. stream: POST
                          /api/chat/stream, with no subscriber. compare: one
                          run on each at the same settings, reporting what
                          delivering frames to a subscriber costs.
  --concurrency <n>       Parallel workers (default: 10). Each worker drives
                          a single conversation across <turns> sequential
                          chat requests, so total requests = concurrency * turns.
  --turns <n>             Sequential chat requests per worker, all within the
                          same conversation (default: 5). Each conversation
                          is created empty before the run; every turn uses
                          its conversationId, so growing-history behavior
                          (system-prompt assembly cost, provider prompt-cache
                          hits, model recall) gets exercised under load. To
                          simulate N independent fresh-conversation starts
                          instead, set --turns 1 and crank --concurrency.
  --ttft-ms <n>           Simulated time-to-first-token in ms (default: 100)
  --tokens-per-second <n> Simulated token throughput (default: 50)
  --response-tokens <n>   Tokens per simulated response (default: 40)
  --clean                 Delete leftover loadtest data (conversations, messages, events,
                          latency samples) without running a test. Every run already
                          cleans up on completion, so this is for recovery — a run the
                          server died partway through, or data from an older build.
  --compress              Send 'Accept-Encoding: br, gzip' on each loadtest request so the
                          server's HttpContentCompressor engages — measures the cost of the
                          encoding path. Default off.
  --provider <name>       Registered provider name to drive (e.g. ollama-local,
                          ollama-cloud, openrouter, together). Must be configured
                          (apiKey/baseUrl set). Pairs with --model: providing
                          one without the other is an error. Omitting both
                          falls back to the in-process mock harness.
  --model <name>          Model to drive on the chosen --provider. Must be
                          pullable/serveable by it. Pairs with --provider.
  --message <text>        Single user message replayed every turn within a
                          conversation. Defaults to a length-constrained
                          factual prompt so cross-model tokens/sec comparisons
                          are apples-to-apples. The same message every turn
                          surfaces in-context recall behavior (does the model
                          parrot, get terse, reference earlier turns?) and
                          provider prompt-cache hits. Mutually exclusive with
                          --prompts.
  --prompts <path>        Path to a UTF-8 file with one user prompt per line.
                          Activates varied-prompts mode: turn t sends line t
                          instead of replaying --message. The file must have
                          at least --turns non-blank lines. Use to drive a
                          topic flow (different question every turn) inside a
                          growing conversation. Mutually exclusive with
                          --message. The repo ships loadtest/prompts.txt with
                          50 fair-comparison prompts for convenience.
  --tool-agent            Drive the single-tool load-test agent, so a run
                          measures tool rounds. Needs --provider and --model.

Examples:
  ${INVOKE} setup                                    # One-time setup after fresh clone
  ${INVOKE} --dev start                              # Start in dev mode
  ${INVOKE} --dev --backend-port 8080 start          # Dev mode with custom backend port
  ${INVOKE} start                                    # Start production in current directory
  ${INVOKE} dist                                     # Build dist/jclaw.zip (then unzip wherever)
  ${INVOKE} --dev stop                               # Stop dev mode services
  ${INVOKE} stop                                     # Stop production in current directory
  ${INVOKE} loadtest                                 # Drive default 10 workers x 5-turn conversations against :9000
  ${INVOKE} --concurrency 50 --turns 1 loadtest      # 50 fresh single-turn conversations (cold-start at scale)
  ${INVOKE} --concurrency 5 --turns 50 loadtest      # 5 deep conversations of 50 turns each (history growth)
  ${INVOKE} --turns 10 --prompts loadtest/prompts.txt loadtest             # varied prompt per turn (mock)
  ${INVOKE} --provider openrouter --model amazon/nova-micro-v1 loadtest    # real provider
EOF
    else
        # User-facing reference: trimmed to the runtime commands and
        # operator knobs that actually apply to a dist install. Setup,
        # test, --dev, --frontend-port, and the loadtest
        # options are all developer-only and would either fail or
        # silently no-op against an unzipped distribution, so they're
        # omitted entirely. loadtest itself technically works against a
        # running prod backend, but it's an operator/dev tool and not
        # part of the "I just want to run JClaw" contract.
        cat <<EOF
Usage: ${INVOKE} [options] <https|no-https|secret|reset|start|stop|restart|status|logs|upgrade|backup|restore|repair|compact|db-clean|db-status|completion|shim|uninstall|help>

Commands:
  https     Generate a TLS PEM cert+key at certs/host.cert and host.key.
            The next 'start' enables HTTPS (HTTP/2 + HTTP/3 via ALPN) on
            port 9443 when the cert+key pass strict validation.
  no-https  Disable HTTPS by deleting certs/host.cert and host.key. The
            next 'start' boots HTTP/1.1 only on port 9000.
  secret    Generate (or rotate) the application secret in certs/.env.
            Restart the app to pick up the new value.
  reset     Clear the admin password hash from the Config DB so the next
            launch routes through the in-app /setup-password flow. Use
            when you've forgotten the password and are locked out of
            the running instance.
  start     Start JClaw (Play backend serving the bundled SPA)
  stop      Stop the running instance
  restart   Stop and start (combines stop + start)
  status    Show whether the backend is running
  logs      Tail the application log
  upgrade   Download the newest release and install it in place, then restart.
            Your data, workspace, credentials and installed apps are kept, the
            database is backed up first, and a release that fails to come up is
            rolled back automatically. Use --check to look without installing.
  backup    Back up the database (online through the running instance, or from
            the closed file), into data/backups/. --list shows what is there.
  restore   Replace the database with a backup zip or a listed backup id. Stops
            and restarts a running instance; keeps the current file, its trace
            and the graph in data/ as <name>.pre-restore-<time> until the next
            backup.
  repair    Rebuild a damaged database from what H2's recovery tool can still
            read, verify it, and keep the damaged file aside. Stops and
            restarts a running instance.
  compact   Rewrite the database file with its live data alone, removing the
            old copies of the credentials it held before they were encrypted.
            Stops and restarts a running instance.
  db-clean  Delete the files a successful repair left behind.
  db-status Database size, free space, health, last backup and repair remnants.
  completion Print a shell completion script (completion <bash|zsh|install|uninstall>) so
            \`${INVOKE} <TAB>\` completes subcommands. The installer wires this up.
  shim      Rewrite the \`jclaw\` command so it points at this install. Written
            by the installer and refreshed by \`upgrade\`; run it by hand only if
            the command went missing or points somewhere stale.
  uninstall Remove JClaw: undo completion wiring, drop the \`jclaw\` shim, and
            delete the install dir (~/.jclaw). Warns first, then confirms.
  help      Print this usage reference and exit. Equivalent to --help / -h.

Options:
  --backend-port <port>   Backend HTTP port (default: 9000)

Environment:
  JCLAW_JVM_HEAP          Symmetric heap override — sets both -Xms and -Xmx
                          to the same value. Default is asymmetric (Xms 128m,
                          Xmx 2g): JClaw commits ~128 MB at boot and grows
                          to 2 GB on demand. ZGC resizes without pauses.
                          Example: JCLAW_JVM_HEAP=4g ${INVOKE} start
  JCLAW_JVM_XMS           Override -Xms only (default: 128m).
  JCLAW_JVM_XMX           Override -Xmx only (default: 2g).
  JCLAW_JVM_SOFTMAX       ZGC soft heap target (default: 1g) — the size ZGC
                          collects toward, exceeding it only up to -Xmx to
                          avoid allocation stalls. Not derived from the heap,
                          so raise it when you raise -Xmx or ZGC keeps
                          targeting 1g. Must stay above the live set.
                          Example: JCLAW_JVM_HEAP=8g JCLAW_JVM_SOFTMAX=4g ${INVOKE} start
  JCLAW_JVM_OPTS          Extra JVM flags appended after the built-in set.
                          Last-wins for value flags (e.g. MaxDirectMemorySize),
                          so this lets you override most hardcoded settings.
                          Example: JCLAW_JVM_OPTS='-XX:MaxDirectMemorySize=512m'
  MALLOC_ARENA_MAX        glibc malloc arenas on Linux (default: 2; macOS has
                          none). More arenas keep more freed native memory.

Examples:
  ${INVOKE} start                              # Start on default port 9000
  ${INVOKE} --backend-port 8080 start          # Start on a custom port
  ${INVOKE} status                             # Check whether it's running
  ${INVOKE} logs                               # Tail the application log
  ${INVOKE} stop                               # Stop the running instance
  JCLAW_JVM_HEAP=4g ${INVOKE} start            # Start with a 4 GB heap
EOF
    fi
}

# True if the argument is a recognized subcommand. Used by the help-routing
# logic so that `./jclaw.sh help <cmd>` falls back to the top-level banner
# when <cmd> is unknown rather than blowing up — and so the parser can
# distinguish the per-command help path from the bare-help path. It names
# exactly the commands usage_for has an arm for (CommandHelpScriptTest).
is_known_command() {
    case "$1" in
        https|no-https|secret|setup|init-worktree|reset|start|stop|restart|status|logs|upgrade|backup|restore|repair|compact|db-clean|db-status|loadtest|scrapetest|grapheval|evals|diagnostics|check|check-arch|land|test|e2e|dist|bundle|completion|uninstall)
            return 0
            ;;
        *)
            return 1
            ;;
    esac
}

# Dispatch per-command help. Caller has already verified the argument
# names a real subcommand via is_known_command, so the wildcard arm is
# only reachable through programmer error and hands back the full banner.
usage_for() {
    case "$1" in
        https)    usage_https    ;;
        no-https) usage_no_https ;;
        secret)        usage_secret         ;;
        setup)         usage_setup          ;;
        init-worktree) usage_init_worktree  ;;
        reset)         usage_reset          ;;
        start)    usage_start    ;;
        stop)     usage_stop     ;;
        restart)  usage_restart  ;;
        status)   usage_status   ;;
        logs)     usage_logs     ;;
        upgrade)  usage_upgrade  ;;
        backup|restore|repair|compact|db-clean|db-status) usage_database ;;
        loadtest) usage_loadtest ;;
        scrapetest) usage_scrapetest ;;
        grapheval) usage_grapheval ;;
        evals)    usage_evals    ;;
        diagnostics) usage_diagnostics ;;
        check)    usage_check    ;;
        check-arch) usage_check_arch ;;
        land)     usage_land     ;;
        test)     usage_test     ;;
        e2e)      usage_e2e      ;;
        dist)     usage_dist     ;;
        bundle)   usage_bundle   ;;
        completion) usage_completion ;;
        uninstall)  usage_uninstall  ;;
        *)        usage          ;;
    esac
}

usage_uninstall() {
    cat <<EOF
Usage: ${INVOKE} uninstall [--yes]

Remove this installed JClaw: stop it if running, undo the shell-completion
wiring (the generated scripts and the managed block in your shell rc), remove
the \`jclaw\` command shim, and delete the install directory (e.g. ~/.jclaw,
including the managed JRE). The install directory is resolved from where this
script lives, never from your CWD.

Prompts for confirmation after printing exactly what it will remove. Pass --yes
(or -y) to skip the prompt for scripted removal. Not available on a developer
git clone — there's nothing installed to remove (use \`completion uninstall\` to
undo just the completion wiring).
EOF
}

usage_completion() {
    cat <<EOF
Usage: ${INVOKE} completion <bash|zsh|install|uninstall>

Generate shell completion for \`jclaw\`/\`jclaw.sh\` so \`${INVOKE} <TAB>\` completes
subcommands. The emitted command list reflects this install (a dist exposes
fewer commands than a developer clone).

  install  Write the bash + zsh scripts to your per-user completion dirs and
           wire your shell's rc file (idempotent; honors JCLAW_NO_RC_EDIT=1).
           This is what the one-line installer runs; also handy on a dev clone.
  uninstall
           Delete those scripts and remove the managed block from your shell rc.
  bash     Print a bash completion script to stdout. Enable for this shell:
             source <(${INVOKE} completion bash)
           or permanently where bash-completion looks:
             ${INVOKE} completion bash > ~/.local/share/bash-completion/completions/jclaw
  zsh      Print a zsh completion script to stdout. Enable by putting it on your
           \$fpath before compinit, e.g.:
             ${INVOKE} completion zsh > "\${fpath[1]}/_jclaw"   # then: compinit
EOF
}

usage_https() {
    cat <<EOF
Usage: ${INVOKE} https [--install-ca]

Generate a TLS PEM cert+key at certs/host.cert and certs/host.key,
overwriting any existing pair. After this completes, the next
'${INVOKE} start' enables the 9443 HTTPS listener (HTTP/2 + HTTP/3
via ALPN) at runtime via -Dhttps.port=9443, gated by a strict
validity check on the cert+key. conf/application.conf is NOT
modified — the toggle is purely a function of cert presence + validity.

Cert source preference:
  1. mkcert if installed. Produces a cert signed by the local CA that
     'mkcert -install' added to the system trust store, so Chrome's
     QUIC stack will negotiate HTTP/3 in the browser without warnings.
     Install once with: brew install mkcert (then 'mkcert -install',
     or pass --install-ca on the next https invocation — see below).
  2. openssl as a fallback. Produces a self-signed cert; serves
     correctly but browsers warn and Chrome refuses to upgrade to
     HTTP/3 (its QUIC stack only honors trusted certs).

Errors out if neither tool is on PATH.

Options:
  --install-ca   Run 'mkcert -install' before issuing the leaf cert,
                 adding the local CA to the system / NSS (Firefox) /
                 Java trust stores. Idempotent (mkcert skips stores
                 that already trust the CA) but may prompt for admin
                 auth / Touch ID on stores that need updating.
                 Requires mkcert; errors out with install instructions
                 when mkcert is absent (no openssl fallback for this
                 flag — only mkcert can install a reusable local CA).

After this command, restart the app to apply: '${INVOKE} restart'.
EOF
}

usage_no_https() {
    cat <<EOF
Usage: ${INVOKE} no-https

Disable HTTPS by deleting certs/host.cert and certs/host.key. The
next '${INVOKE} start' will see no valid pair (certs_valid → false)
and skip the -Dhttps.port=9443 override, so Play boots HTTP-1.1 only
on port 9000. Idempotent — no-op when the files are already absent.

To re-enable, run '${INVOKE} https' (regenerates a fresh cert+key).
conf/application.conf is NOT modified by either command.

After this command, restart the app to apply: '${INVOKE} restart'.
EOF
}

usage_secret() {
    cat <<EOF
Usage: ${INVOKE} secret

Generate or rotate the application secret. Delegates to 'play secret',
which writes the variable named in conf/application.conf's \${...}
placeholder (default: PLAY_SECRET) into a per-clone certs/.env file. The
file is created with mode 600 on first run and preserved across rotations
(only the secret line is rewritten).

The stored credentials are encrypted under a key derived from the secret,
so a rotation keeps the outgoing value as PLAY_SECRET_PREVIOUS. The next
start re-encrypts the credentials under the new secret and logs when that
line can be removed. A rotation is refused while an earlier one's
PLAY_SECRET_PREVIOUS is still there.

Restart the app to pick up the new value.

Examples:
  ${INVOKE} secret              # Generate or rotate
  ${INVOKE} restart             # Pick up the new value
EOF
}

usage_setup() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} setup

One-time per-clone bootstrap (developer flow). Wires git hooks
(.githooks/), installs frontend dependencies so pre-commit's
lint-staged is available, generates certs/.env with a fresh
application secret if missing, and checks 'origin', adding the
'github' remote when missing. Idempotent — safe to re-run after
every fresh clone.

Example:
  ${INVOKE} setup
EOF
    else
        cat <<EOF
Usage: ${INVOKE} setup

Not available in this distribution. The 'setup' command is part of
the developer flow (run after a fresh git clone — wires git hooks,
installs frontend deps, etc.). End-user 'play dist' installs don't
need it: start the app directly with ${INVOKE} start.

For the full list of commands in this distribution: ${INVOKE} help
EOF
    fi
}

usage_init_worktree() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} init-worktree

Slim per-worktree bootstrap (developer flow). Ensures certs/.env exists
with a fresh application secret (only if missing — never rotates).

Invoked automatically by .githooks/post-checkout when \`git worktree add\`
fires. Run by hand to back-fill a worktree created before the hook landed.

Idempotent — safe to re-run; leaves an existing certs/.env untouched.

Example:
  ${INVOKE} init-worktree
EOF
    else
        cat <<EOF
Usage: ${INVOKE} init-worktree

Not available in this distribution. The 'init-worktree' command is part
of the developer flow (used by the post-checkout hook to prep fresh git
worktrees).

For the full list of commands in this distribution: ${INVOKE} help
EOF
    fi
}

usage_reset() {
    cat <<EOF
Usage: ${INVOKE} reset

Clear the admin password hash from the Config DB so the next launch
routes through the in-app /setup-password flow. Use when the operator
has forgotten the password and is locked out of the running instance.
Safe to run while the app is up — db.url has AUTO_SERVER=TRUE so a
second JDBC connection joins the running H2 instance without
contention.

Prompts for confirmation before touching the DB. Set JCLAW_RESET_YES=1
to skip the prompt for scripted use.

Environment:
  JCLAW_RESET_YES=1       Skip the y/N confirmation prompt.

Examples:
  ${INVOKE} reset                       # Interactive
  JCLAW_RESET_YES=1 ${INVOKE} reset     # No prompt
EOF
}

usage_start() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} [options] start

Start JClaw in production mode (Play backend serving the bundled SPA),
or with --dev start the Play dev backend plus the Nuxt frontend on
separate ports. First run on a fresh checkout auto-generates certs/.env
with a random application secret if one isn't already present.

Options:
  --dev                   Run in development mode (play run + pnpm dev)
  --backend-port <port>   Play backend port (default: 9000)
  --frontend-port <port>  Nuxt dev server port, dev mode only (default: 3000)

Environment:
  JCLAW_JVM_HEAP          Symmetric heap — sets both -Xms and -Xmx to the
                          same value. Default is asymmetric (Xms 128m, Xmx 2g).
  JCLAW_JVM_XMS / XMX     Override -Xms / -Xmx independently
                          (defaults: 128m / 2g).
  JCLAW_JVM_SOFTMAX       ZGC soft heap target (default: 1g). Not derived from
                          the heap — raise it when you raise -Xmx.
  JCLAW_JVM_OPTS          Extra JVM flags appended last (last-wins for value
                          flags, e.g. -XX:MaxDirectMemorySize=512m).
  JCLAW_AOT=off           Start without the JDK's AOT cache. A production start
                          keeps one by default, training a new one (one extra
                          start and stop) when the JDK, the JVM options or the
                          libraries change. Needs JDK 25.0.4, 26.0.2 or 27.
                          Settings > Maintenance > Restart has the same switch.
  JCLAW_FORCE_SPA_BUILD   Rebuild the SPA even when public/spa looks up to
                          date. The build is normally skipped unless a
                          frontend source changed since the last build;
                          set this when the change lies outside those
                          sources (e.g. a build-time env var) and the SPA
                          must be rebuilt.

Examples:
  ${INVOKE} start                              # Production in current directory
  ${INVOKE} --dev start                        # Dev mode
  ${INVOKE} --dev --backend-port 8080 start    # Dev with custom backend port
  JCLAW_JVM_HEAP=4g ${INVOKE} start            # 4 GB heap
EOF
    else
        cat <<EOF
Usage: ${INVOKE} [options] start

Start JClaw on the bundled Play backend (which serves the SPA from
this distribution package). First run auto-generates certs/.env with
a random application secret if one isn't already present.

Options:
  --backend-port <port>   Backend HTTP port (default: 9000)

Environment:
  JCLAW_JVM_HEAP          Symmetric heap — sets both -Xms and -Xmx to the
                          same value. Default is asymmetric (Xms 128m, Xmx 2g).
  JCLAW_JVM_XMS / XMX     Override -Xms / -Xmx independently
                          (defaults: 128m / 2g).
  JCLAW_JVM_SOFTMAX       ZGC soft heap target (default: 1g). Not derived from
                          the heap — raise it when you raise -Xmx.
  JCLAW_JVM_OPTS          Extra JVM flags appended last (last-wins).
  JCLAW_AOT=off           Start without the JDK's AOT cache. A production start
                          keeps one by default, training a new one (one extra
                          start and stop) when the JDK, the JVM options or the
                          libraries change. Needs JDK 25.0.4, 26.0.2 or 27.
                          Settings > Maintenance > Restart has the same switch.

Examples:
  ${INVOKE} start                              # Default port 9000
  ${INVOKE} --backend-port 8080 start          # Custom port
  JCLAW_JVM_HEAP=4g ${INVOKE} start            # 4 GB heap
EOF
    fi
}

usage_stop() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} [options] stop

Stop the running JClaw instance. Reads the PID file the matching
start path wrote; in --dev mode also stops the Nuxt frontend.

Options:
  --dev                   Stop dev-mode services

Examples:
  ${INVOKE} stop                # Stop production in current directory
  ${INVOKE} --dev stop          # Stop dev mode
EOF
    else
        cat <<EOF
Usage: ${INVOKE} stop

Stop the running JClaw instance. Reads the PID file written by
the matching start path.

Example:
  ${INVOKE} stop
EOF
    fi
}

usage_restart() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} [options] restart

Stop and start as one operation. Accepts the same flags as 'start'.

Options:
  --dev                   Restart in dev mode
  --backend-only          Restart the Play backend only, leaving the Nuxt
                          dev server running (dev mode only; ignored in
                          prod, where one JVM serves both)
  --backend-port <port>   Play backend port (default: 9000)
  --frontend-port <port>  Nuxt dev server port, dev mode only (default: 3000)

Environment:
  JCLAW_JVM_HEAP, JCLAW_JVM_XMS, JCLAW_JVM_XMX, JCLAW_JVM_SOFTMAX,
  JCLAW_JVM_OPTS — see 'start --help'.

Examples:
  ${INVOKE} restart
  ${INVOKE} --dev restart
  ${INVOKE} --dev restart --backend-only
EOF
    else
        cat <<EOF
Usage: ${INVOKE} [options] restart

Stop and start as one operation. Accepts the same flags as 'start'.

Options:
  --backend-port <port>   Backend HTTP port (default: 9000)

Environment:
  JCLAW_JVM_HEAP, JCLAW_JVM_XMS, JCLAW_JVM_XMX, JCLAW_JVM_SOFTMAX,
  JCLAW_JVM_OPTS — see 'start --help'.

Example:
  ${INVOKE} restart
EOF
    fi
}

usage_status() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} [options] status

Show whether the Play backend (and, in --dev, the Nuxt frontend) is
running. Reports the PID when up; "stopped" otherwise.

Options:
  --dev                   Check dev-mode services

Example:
  ${INVOKE} status
EOF
    else
        cat <<EOF
Usage: ${INVOKE} status

Show whether the backend is running. Reports the PID when up;
"stopped" otherwise.

Example:
  ${INVOKE} status
EOF
    fi
}

usage_logs() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} [options] logs

Tail the production application log (logs/application.log) — equivalent
to 'tail -f' on that file. Ctrl+C to exit.

Options:
  --dev                   Tail the dev-mode backend and frontend logs instead

Example:
  ${INVOKE} logs
EOF
    else
        cat <<EOF
Usage: ${INVOKE} logs

Tail the application log (logs/application.log) — equivalent to
'tail -f' on that file. Ctrl+C to exit.

Example:
  ${INVOKE} logs
EOF
    fi
}

usage_upgrade() {
    cat <<EOF
Usage: ${INVOKE} upgrade [--check] [--version <tag>] [--yes]

Install the newest JClaw release over this one and restart. Only for
installs made by the one-line installer or an unzipped release archive —
a git clone is refused (use 'git pull'), as is a container (run
install-docker.sh again on the host, in the folder that holds
docker-compose.yml).

The release is downloaded, verified against its signature and checksum,
and unpacked while JClaw is still serving, so a network or disk failure
costs no downtime at all. Only then is the instance stopped and the tree
replaced.

Kept across the upgrade:
  data/ (database, attachments, search index), workspace/, logs/,
  certs/ (application secret and TLS pair), public/apps/, sidecar
  virtualenvs, and any file you added or changed that it does not ship. A
  conf/application.conf you have edited is kept too, with the release's
  copy left beside it as conf/application.conf.new-<version>.

Safety:
  The database is copied to data/backups/ before the swap, and a release
  that fails to answer /api/status within $((UPGRADE_START_BUDGET / 60)) minutes is rolled back
  automatically — tree and database together.

Options:
  --check                 Report the installed and latest versions, then exit
                          without changing anything.
  --version <tag>         Install a specific release (e.g. --version v0.17.48)
                          instead of the newest. Also permits re-installing or
                          going back to an earlier release.
  --yes, -y               Skip the confirmation prompt (for scripted upgrades).

Examples:
  ${INVOKE} upgrade --check
  ${INVOKE} upgrade
  ${INVOKE} upgrade --version v0.17.48 --yes
EOF
}

usage_database() {
    cat <<EOF
Usage: ${INVOKE} backup [--out <dir>] [--list]
       ${INVOKE} restore <zip | backup id> [--yes]
       ${INVOKE} repair [--yes] [--clean]
       ${INVOKE} compact [--yes]
       ${INVOKE} db-clean [--yes]
       ${INVOKE} db-status

backup     Write an H2 online backup (a zip of data/jclaw.mv.db) to data/backups/.
           With the instance running it goes through the API and the running
           JVM applies the retention count (db.backup.retention, default 7);
           stopped, the closed file is zipped directly. Each backup is then
           checked: a copy of it is written to, closed and reopened, and the
           write must still be there. An online backup that fails is taken
           again once; one that fails again is kept as <name>.check-failed.zip
           and the command exits 1. --out writes the zip elsewhere; --list
           shows the backups with date and size.
restore    Replace the database with a backup. The file is validated first —
           anything that is not an H2 backup is refused and nothing changes.
           The backup's database is rewritten into a fresh file, every table's
           row count is checked, and a copy must keep a test write across a
           reopen, before it replaces data/jclaw.mv.db; so a backup that
           failed its check restores whole too. A running instance is stopped
           and started again. The current file, its trace and the graph are
           kept in data/ as jclaw.mv.db.pre-restore-<time>,
           jclaw.trace.db.pre-restore-<time> and memory-graph.pre-restore-<time>
           until the next backup. Each restore keeps copies of its own.
repair     The recovery procedure, run for you: H2's Recover tool reads the
           damaged file into a script, the file and its trace are moved aside,
           a fresh database is rebuilt from the script (ENUM columns cast back
           from the ordinals Recover writes), every table's count is checked
           against the damaged file and the script, the result is compacted,
           and data/repair-<stamp>.json records what was created. Rows on
           pages that cannot be read are lost, and so are the rows that
           belong to them — back up first if you can.
           Ends by offering to delete the intermediates; --clean accepts.
compact    Rewrite data/jclaw.mv.db with its live data alone. Encrypting the
           stored credentials (JCLAW-1455) leaves their old plaintext in the
           file's free pages, and a rotation leaves their copies under the
           previous secret; this removes both. The rewrite goes to a copy that
           replaces the file only once every table's row count matches, so a
           compaction cut short leaves the file as it was. Also masks the
           values H2's trace file quotes. Stops and restarts a running instance.
db-clean   Delete exactly what the last successful repair's manifest lists,
           after checking each file's checksum. Refused while the repair was
           incomplete or the database is not healthy: the damaged file is the
           only route to another attempt.
db-status  Size of the data file and its remnants, free space, the health
           verdict with its reason, the last backup, and any repair remnants.

Options:
  --yes, -y   Skip the confirmation prompt (for scripted use).
  --out <dir> backup: write the zip here instead of data/backups/.
  --list      backup: list the backups and exit.
  --clean     repair: delete the intermediates after a successful repair
              without asking.

Examples:
  ${INVOKE} backup
  ${INVOKE} backup --list
  ${INVOKE} restore jclaw-20260909T221800Z.zip
  ${INVOKE} repair --yes --clean
EOF
}

usage_loadtest() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} [options] loadtest

Drive chat turns through the in-process load-test harness, by default
as the chat page sends them. The harness simulates LLM streaming with
controllable TTFT and throughput so you can measure serving overhead,
queueing, and latency percentiles without spinning up a real upstream.

Options:
  --path <turn|stream|compare>
                          How each turn is sent (default: turn). turn: as the
                          chat page does, POST /api/chat/turn read from the
                          conversation's stream, which each worker subscribes
                          to before its first turn; a turn that queues is read
                          when it drains. stream: POST /api/chat/stream, with
                          no subscriber. compare: one run on each at the same
                          settings, reporting per measure what delivering
                          frames to a subscriber costs. The order alternates
                          from one compare to the next, so run it twice and
                          read both.
  --concurrency <n>       Parallel workers (default: 10). Each worker drives
                          one conversation across <turns> sequential requests.
  --turns <n>             Sequential chat requests per worker, all within the
                          same conversation (default: 5). Each conversation
                          is created empty before the run. Use --turns 1 with
                          high --concurrency to simulate cold-start at scale.
  --ttft-ms <n>           Simulated time-to-first-token in ms (default: 100)
  --tokens-per-second <n> Simulated token throughput (default: 50)
  --response-tokens <n>   Tokens per simulated response (default: 40)
  --backend-port <port>   Target port (default: 9000)
  --clean                 Delete leftover loadtest data — conversations, messages,
                          events and latency samples — without running a test.
                          Every run now cleans up on completion, so reach for
                          this only to recover: a run the server died partway
                          through leaves data behind (stopping a run does not
                          clean either), as does a run on a build older than
                          the automatic sweep.
  --compress              Send 'Accept-Encoding: br, gzip' so the server's
                          HttpContentCompressor engages — measures the cost
                          of the encoding path.
  --provider <name>       Registered provider to drive (e.g. ollama-local,
                          ollama-cloud, openrouter, together, vllm, …).
                          Must be configured (apiKey/baseUrl set in
                          Settings). Pairs with --model: providing one
                          without the other is an error. Omitting both falls
                          back to the in-process mock harness — fine for
                          pipeline checks, but mock latency is stubbed so
                          end-to-end latency comparisons aren't meaningful.
  --model <name>          Model to drive on the chosen --provider. Must be
                          pullable/serveable by it. Pairs with --provider.
  --message <text>        Single user message replayed every turn within a
                          conversation. Default is a length-constrained
                          factual prompt ("Why is the sky blue? Answer in
                          exactly 50 words.") so cross-model tokens/sec
                          comparisons measure speed rather than how verbose
                          each model chose to be. Replaying the same message
                          surfaces in-context recall behavior (parroting,
                          terseness, "as I mentioned above") and provider
                          prompt-cache hits. Mutually exclusive with --prompts.
  --prompts <path>        Path to a UTF-8 file with one user prompt per line
                          (blank lines ignored). Activates varied-prompts
                          mode: turn t sends line t instead of replaying
                          --message. The file must have at least --turns
                          non-blank lines. Use to drive a topic flow rather
                          than a recall test. Mutually exclusive with
                          --message. The repo ships loadtest/prompts.txt
                          with 50 fair-comparison prompts.
  --tool-agent            Drive __loadtest_tools__, whose one tool is
                          loadtest_sleep, instead of __loadtest__, which has
                          none, so a run measures tool rounds. Needs
                          --provider and --model: a real model must choose to
                          call the tool.

A run with failed turns prints why its first failed turn failed, the warmup
turn included: the provider and its HTTP status or error, or the request the
server refused. Turns an open circuit breaker refused are counted apart.

Exit status: 0 once the run reports, even with some turns failed; 1 when the
server refused the run, or when every measured turn failed (in either run of
a compare), so the run measured nothing.

Examples:
  ${INVOKE} loadtest                                                                                # 10 workers x 5-turn conversations, mock
  ${INVOKE} --path compare loadtest                                                                 # what a stream subscriber costs, mock
  ${INVOKE} --concurrency 50 --turns 1 loadtest                                                     # 50 cold starts in parallel, mock
  ${INVOKE} --concurrency 5 --turns 50 loadtest                                                     # 5 deep conversations, mock
  ${INVOKE} --provider ollama-local --model gemma4:latest loadtest                                  # local real provider
  ${INVOKE} --provider ollama-cloud --model kimi-k3 loadtest                                        # cloud
  ${INVOKE} --provider openrouter --model google/gemini-3-flash-preview loadtest                    # alt cloud
  ${INVOKE} --turns 10 --prompts loadtest/prompts.txt loadtest                                      # varied prompts (mock)
  ${INVOKE} --turns 10 --prompts loadtest/prompts.txt --provider openrouter --model amazon/nova-micro-v1 loadtest  # varied prompts (real)
  ${INVOKE} --clean loadtest                                                                        # recover leftovers from an interrupted run
EOF
    else
        cat <<EOF
Usage: ${INVOKE} loadtest

Not available in this distribution. The 'loadtest' command is a
developer/operator tool that drives chat turns against a
synthetic LLM stream — it lives in the dev workflow, not the
end-user runtime.

For the full list of commands in this distribution: ${INVOKE} help
EOF
    fi
}

usage_scrapetest() {
    cat <<'USAGE'
Usage: ./jclaw.sh scrapetest [options]

Runs the scrape corpus (150 websites) against one rung of the scrape escalation ladder and
reports per-tier access rates (JCLAW-1081). Needs the backend running: the
thing being measured is the shipped fetch stack, so a curl-based harness would
measure curl instead.

Options:
  --rung ID          Rung to measure (default 1). 1 = shared fetch chain;
                     2 = TLS-impersonating fetch sidecar; 3 = stealth browser;
                     ladder = the escalation ladder end to end;
                     scrape = the web_scrape tool's own path (adds robots + pacing).
  --concurrency N    Outbound fan-out, 1-16 (default 8).
  --out FILE         Write the full JSON report to FILE.

Build or refresh the corpus first:
  python3 evals/scrape/build_corpus.py --sample 40000 --per-stratum 25
USAGE
}

usage_grapheval() {
    cat <<'USAGE'
Usage: ./jclaw.sh grapheval run --agent NAME --decision-model ID [options]
       ./jclaw.sh grapheval run --set sequences --decision-model ID [options]
       ./jclaw.sh grapheval run --split NAME --decision-model ID [--agent NAME] [options]
       ./jclaw.sh grapheval freeze-split --name NAME --set cases|heldout (--share S | --ids A,B) [options]
       ./jclaw.sh grapheval rescore --split NAME --decision-model ID [--check-share S]
       ./jclaw.sh grapheval blind-sheet
       ./jclaw.sh grapheval heldout-sample --agent NAME --count N [--seed S]
       ./jclaw.sh grapheval coverage [--out FILE]

Certifies local Ollama decision models for graph extraction (JCLAW-1356).
Needs the backend running. evals/graph/README.md is the contract.

run             Scores every stage and the end-to-end pipeline over
                evals/graph/cases.json, --runs times per model, and walks the
                certification thresholds. One run is spot-checked: every tenth
                case is asked again and must answer the same. Spends model calls.
                Each case is stored as a memory of the agent and deleted
                afterwards. With
                --set heldout it measures data/graph-eval/heldout.json instead,
                reading the memories in place; that report carries counts only.
                With --set sequences it replays evals/graph/sequences.json
                chain by chain, scoring the lineage class and the timeline
                probes; it needs no --agent and writes no memory.
                Prints a line as each model finishes a run, and every 30 s the
                runs under way.
                With --split it is a certification run (protocol v2): the
                split's set, then the sequence harness at the configuration
                reached, once per model version (Ollama digest). It stores the
                decisions, appends data/graph-eval/split-uses.jsonl, writes
                the blind sheet under data/graph-eval/sheets/ and, when
                certified, data/graph-eval/certificates/<model>.json. Without
                --split, every frozen split's ids are left out.
blind-sheet     Writes data/graph-eval/blind-sheet.json: the ids and text of the
                blind 15% a second labeller labels into
                evals/graph/second-labels.json.
freeze-split    Freezes a certification split under data/graph-eval/splits/:
                --share of the set drawn by --seed (the held-out set defaults to
                all of it), or the --ids given. Refuses an existing name.
rescore         Scores a stored certification run again under the current
                adjudications. Asks no model.
heldout-sample  Copies --count of the agent's memories, read-only, into
                data/graph-eval/heldout.json for labelling. Refuses to
                overwrite an existing file.
coverage        Model-free coverage report (JCLAW-1374): reads
                data/graph-eval/heldout.json and, when present,
                evals/graph/competency-questions.json, calls no model, reads
                no memory, and prints counts only: per question, the schema
                grid, not-representable kinds, numbers, back references,
                strata and the labelled cases counted. --out also writes it
                to FILE.

Options for run:
  --agent NAME             Agent whose memories hold the cases (required,
                           except for --set sequences).
  --decision-model ID      Ollama decision model (required); repeatable.
  --set cases|heldout|sequences
                           Which set to run (default cases).
  --configuration FILE     JSON thresholds the sequences end-to-end variant
                           writes at (default: terms and every relation at
                           0.85, status/time/negation provisional at 0.85).
  --runs N                 Runs per model, 1-3 (default 1; two when a
                           spot-check differs). For --set sequences a
                           differing spot-check marks lineage 'unconfirmed'
                           and adds no run.
  --recall-floor R         Recall every certified threshold must meet (default 0.50).
  --concurrency N          Parallel cases, 1-4 (default 1: a local Ollama
                           answers one request at a time).
  --timeout SECONDS        Per-decision timeout, 1-300 (default 30).
  --split NAME             Certify on this frozen split; its set follows from it.
  --agreed-share S         Share of agreed records drawn for adjudication (default 0.2).
  --seed S                 The agreed sample's seed (default the split's).
  --out FILE               Write the full JSON report to FILE (run, rescore,
                           coverage).

Options for freeze-split:
  --name NAME              The split's name (required).
  --set cases|heldout      The set it is drawn from (required).
  --share S | --ids A,B    Draw a share by seed, or name the ids.
  --seed S                 Shuffle seed (default 1356).
  --starting-threshold T   Where every walk starts (default 0.95).
  --relation-order A,B     Relation gate order (default: gold count outside
                           the split, most first).

Options for rescore:
  --split NAME             The split the stored run used (required).
  --decision-model ID      The model whose stored run to score (required).
  --check-share S          Share of model verdicts marked for an operator
                           check (default 0.2).

Examples:
  ./jclaw.sh grapheval freeze-split --name cert-2026-10 --set cases --share 0.3 --seed 1356 --starting-threshold 0.95
  ./jclaw.sh grapheval run --split cert-2026-10 --agent main --decision-model tev1
  ./jclaw.sh grapheval rescore --split cert-2026-10 --decision-model tev1
  ./jclaw.sh grapheval run --set sequences --decision-model tev1
  ./jclaw.sh grapheval run --set sequences --decision-model tev1 --configuration config.json --runs 2
USAGE
}

usage_evals() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} evals [--suites <dir>] [--responses <file>] [--baseline <file>] [--out <file>]
       ${INVOKE} evals --capture <file> --agent <name> --suite <id> [--local] [--concurrency <n>]

Work with the eval dataset in evals/suites (JCLAW-875, JCLAW-883).

Validating and scoring are entirely offline: they start no backend, call no
model, and touch no database, so running them costs nothing on the serving
path. Capturing is the exception and says so — see below.

With no --responses it validates the dataset — every suite parses, every
check kind is one the scorer implements, every JSON Schema keyword is one it
enforces — and prints the case/check counts. That is the same validation
the test suite runs, so a malformed suite fails the build, not the next
eval run.

With --responses it scores a recorded agent run: pass rate, per-case
latency, failed checks by name, and the LLM calls the run spent. Cases the
agent never answered are reported as errored and kept out of the pass rate,
so a provider outage does not read as a quality collapse.

With --capture it drives a live agent through a suite and writes the recorded
run. This one needs the backend running, and it spends real model calls. The
agent is required, never defaulted — a sweep that silently ran against your
working agent is the accident this guards against. Turns leave no
conversation, no message history and no memories behind, and their latency is
not recorded into the Chat Performance histograms.

Tools DO execute for real, so use __evaltest__ — the eval sibling of
__loadtest__, provisioned on first capture, for which every tool is opt-in.
Capture grants it exactly the suite's requiredTools; delete the agent to
clean up everything a sweep created.

Options:
  --suites <dir>     Suite directory (default: evals/suites)
  --responses <file> A recorded run: {"suite":…, "fingerprint":…, "responses":
                     {"<caseId>": {"output":…, "toolsCalled":[…], "llmCalls":N}}}
  --baseline <file>  An earlier --out report; exits non-zero if a case that
                     passed there fails now
  --out <file>       Write the report as JSON (feed it back as --baseline)
  --capture <file>   Drive a live agent and write the recorded run here
  --agent <name>     Which agent to drive (required with --capture)
  --suite <id>       Which suite to drive (required with --capture)
  --local            Read the suite from evals/local/suites instead of
                     evals/suites — for benchmark-derived suites, which
                     cannot be committed to a publicly mirrored repository
  --concurrency <n>  Cases in front of the model at once (default: 4, max 16)

Exit codes: 0 clean, 1 invalid dataset / failing case / regression / capture
failure, 2 usage.

Examples:
  ${INVOKE} evals                                              # validate the dataset
  ${INVOKE} evals --responses run.json --out report.json       # score a recorded run
  ${INVOKE} evals --responses run.json --baseline report.json  # catch regressions
  ${INVOKE} evals --capture run.json --agent __evaltest__ --suite tool-selection
EOF
    else
        cat <<EOF
Usage: ${INVOKE} evals

Not available in this distribution. The 'evals' command reads the
evals/ dataset and the compiled app classes from a developer checkout;
neither ships in a 'play dist' tarball.

For the full list of commands in this distribution: ${INVOKE} help
EOF
    fi
}

usage_diagnostics() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} diagnostics [--tests [--select <base> [--depth <n>]]] [--out <file>]

Report every compile error, test failure and ArchUnit violation as one JSON
array (JCLAW-1157). Same facts \`${INVOKE} test\` prints for a human, in the
form an agent repair loop can consume without scraping console output.

The command parses rather than builds: it runs \`./gradlew compileTestJava\`,
and with --tests \`./gradlew test --rerun\` as well, then reads javac's output
and the JUnit XML reports in build/test-results/test/. Nothing else is
compiled or started.

Without --tests, the reports are not read at all — they belong to
whenever the suite last ran, and reporting them as current findings is exactly
the plausible nonsense this command exists to avoid. A tree that does not
compile skips the suite: the reports would describe the previous build.

A clean tree prints \`[]\`, never nothing. Each record carries kind (compile,
test or arch), file, line, message, and fix when the compiler suggested one;
bin/README.md is the schema contract.

Options:
  --tests            Also run \`./gradlew test\` and report its failures
                     (~6 minutes; without it only the compile is checked)
  --select <base>    With --tests, run only the classes bin/select-tests.mjs
                     picks for <base>...HEAD
  --depth <n>        With --select, how many hops above a changed class to
                     follow (default 2)
  --out <file>       Write the JSON there; stdout stays empty

Exit codes: 0 nothing to report, 1 diagnostics reported, 2 the harness itself
failed (a build that broke without printing a diagnostic, a missing toolchain).

Examples:
  ${INVOKE} diagnostics                        # compile errors only, on stdout
  ${INVOKE} diagnostics --tests --out d.json   # full sweep, written to a file
EOF
    else
        cat <<EOF
Usage: ${INVOKE} diagnostics

Not available in this distribution. The 'diagnostics' command compiles from
source and reads the test reports of a developer checkout; neither ships in a
'play dist' tarball.

For the full list of commands in this distribution: ${INVOKE} help
EOF
    fi
}

usage_check() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} check [--backend-only]

Run what fails without running a test: the wildcard-import grep, spotlessCheck,
compileJava and compileTestJava (NullAway over app/, Error Prone's error-level
checks over app/ and test/), Ruff over the sidecars, ShellCheck over the shell
scripts, ESLint over bin/ and frontend/, Stylelint and the typecheck. Every
check runs, so one pass names everything to fix; one whose tool is not
installed (ruff, shellcheck) is reported as skipped. Logs at logs/check-*.log.
Exits non-zero if any check fails.

  --backend-only   Leave the frontend checks out

Example:
  ${INVOKE} check
EOF
    else
        cat <<EOF
Usage: ${INVOKE} check

Not available in this distribution. The 'check' command compiles from source
and lints the frontend of a developer checkout; neither ships in a 'play dist'
tarball.

For the full list of commands in this distribution: ${INVOKE} help
EOF
    fi
}

usage_check_arch() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} check-arch

Run the ArchUnit and conformance test classes alone, the rule checks every gate
runs (bin/select-tests.mjs --rules), and print the summary 'test' prints.

Example:
  ${INVOKE} check-arch
EOF
    else
        cat <<EOF
Usage: ${INVOKE} check-arch

Not available in this distribution. The 'check-arch' command runs test classes,
and the test/ directory does not ship in a 'play dist' tarball.

For the full list of commands in this distribution: ${INVOKE} help
EOF
    fi
}

usage_land() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} land <branch> [--sonar-accept <rule>[,<rule>]]

Land a ticket's branch, or a command's worktree branch, on main. In the branch's
worktree, on its tip, it runs '${INVOKE} check' (with --backend-only unless the
branch changes a frontend input, as the pre-push hook decides), Sonar on the
Java files the branch changes, and '${INVOKE} check-arch' with the test classes
the branch adds or changes; once all pass, it fast-forwards the main checkout to
that commit. When the branch changes a file the software factory's own checks
read, such as one in .sandcastle/, it runs those too, in two to four minutes
more. Each check's output is kept in logs/land-<check>.log there.

A Sonar issue main does not have refuses the landing. --sonar-accept lets one
rule's issues through when Sonar is wrong: mark each with /sonar once Jenkins
has analysed main, or main stays red. When Sonar cannot be asked, the landing
goes on and says so. Before the branch's own tests and the factory's checks it
waits, up to 15 minutes, for a full test suite or a pre-push hook running on
this machine to end.

Then, where bin/main-build.mjs can reach Jenkins, it prints the result of the
last build of main and starts one of the new commit, unless one or a release is
under way. It waits for no build, and the landing stands whatever that prints.

It refuses before any check when the branch has no worktree of its own, the
worktree has uncommitted changes, the main checkout is not on main, or main is
not an ancestor of the branch's tip: rebase onto main, rerun the tests the
change touches, and land again. Uncommitted edits in the main checkout that
block the fast-forward are left as they are.

Example:
  ${INVOKE} land epic/JF-198/story/JF-354
EOF
    else
        cat <<EOF
Usage: ${INVOKE} land <branch>

Not available in this distribution. The 'land' command checks and fast-forwards
a branch of a developer checkout; a 'play dist' tarball has no git history.

For the full list of commands in this distribution: ${INVOKE} help
EOF
    fi
}

usage_test() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} test

Run the full pre-push validation suite — backend tests (./gradlew test),
frontend tests (pnpm test), and frontend quality gates (stylelint, lint,
typecheck) — and print a consolidated pass/fail summary. Logs at
logs/test-*.log per check. Exits non-zero if any check fails, so it's
safe to wire into git hooks or CI.

Example:
  ${INVOKE} test
EOF
    else
        cat <<EOF
Usage: ${INVOKE} test

Not available in this distribution. The 'test' command runs the
backend + frontend suites against a developer checkout (it needs the
test/ directory and the frontend Vitest project, neither of which
ship with 'play dist' tarballs).

For the full list of commands in this distribution: ${INVOKE} help
EOF
    fi
}

usage_e2e() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} e2e

Run the Playwright end-to-end suite (frontend/tests/e2e) against an
already-running JClaw server. Deliberately NOT part of '${INVOKE} test' or
Jenkins CI — it needs a live server and a real admin credential, so it is a
local UAT safety net rather than a merge gate.

Handles the three prerequisites that otherwise fail the suite before any
spec runs:
  * Credential — reads JCLAW_ADMIN_PASSWORD from certs/.env (gitignored,
    alongside PLAY_SECRET). Never put it in conf/application.conf: that
    file is tracked and ships to both remotes, one of which is public.
  * Base URL — follows whichever mode is actually listening (:${FRONTEND_PORT}
    in dev, when JClaw's dev server holds it, else :${BACKEND_PORT} in
    production). Override with JCLAW_E2E_BASE_URL.
  * Browser build — Playwright pins a browser per package version, so a
    dependency bump silently outdates the cache and the suite cannot
    launch. Reconciled on every run.

Example:
  ${INVOKE} start
  ${INVOKE} e2e
EOF
    else
        cat <<EOF
Usage: ${INVOKE} e2e

Not available in this distribution. The 'e2e' command runs the Playwright
suite from a developer checkout (frontend/tests/e2e, which doesn't ship
with 'play dist' tarballs).

For the full list of commands in this distribution: ${INVOKE} help
EOF
    fi
}

usage_dist() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} dist

Build the developer-distribution zip at dist/jclaw.zip and exit.
Runs precompile + frontend build + \`play dist\`; the resulting zip
contains the source tree (filtered by .gitignore + .distignore) plus
precompiled/ and public/spa/. Operators unzip it wherever they want
to install JClaw, then run ${INVOKE} start inside the unzipped tree.

The resulting tarball is NOT self-contained: framework jar, framework
lib, and Gradle-resolved app deps are excluded. Operators need a local
Java 25 + Gradle + Play 1 fork install — the bundled \`${INVOKE} start\`
delegates to \`play start\`, which uses the host's Gradle to assemble the
runtime classpath. For a self-contained tarball that runs with only a
JRE, see the Dockerfile (\`play bundle\` instead of \`play dist\`).

Example:
  ${INVOKE} dist
  unzip -o dist/jclaw.zip -d /opt
  cd /opt/jclaw && ${INVOKE} start
EOF
    else
        cat <<EOF
Usage: ${INVOKE} dist

Not available in this distribution. The 'dist' command builds a
distribution artifact from a developer checkout — needs app/ sources
and frontend/ to (re)build, neither of which ship with 'play dist'
tarballs.

For the full list of commands in this distribution: ${INVOKE} help
EOF
    fi
}

usage_bundle() {
    if is_developer_clone; then
        cat <<EOF
Usage: ${INVOKE} bundle

Build the self-contained bundle zip at dist/jclaw-bundle.zip and exit.
Unlike 'dist', the bundle bakes in the framework jar + lib, the
Gradle-resolved app deps, precompiled classes, the prebuilt SPA, and a
\`./play\` launcher — so the unzipped tree runs with only a Java 25 JRE,
no Gradle or Play 1 fork install on the host. Same artifact the
Dockerfile ships inside the container image.

Example:
  ${INVOKE} bundle
EOF
    else
        cat <<EOF
Usage: ${INVOKE} bundle

Not available in this distribution. The 'bundle' command builds a
self-contained artifact from a developer checkout — needs app/ sources
and frontend/ to (re)build, neither of which ship with 'play dist'
tarballs.

For the full list of commands in this distribution: ${INVOKE} help
EOF
    fi
}

# Render the JClaw landing screen on bare invocation: ASCII-art logo in
# emerald, one-line product blurb, and pointers at the two commands every
# new contributor needs (setup for first-time wiring, --help for the full
# reference). Always runs when ./jclaw.sh is invoked with no command —
# the previous design suppressed it after the first setup, but that
# hid the intro from anyone who wanted to see it again.
#
# TTY-aware: ANSI colors only when stdout is an interactive terminal,
# so piping into less or redirecting into a logfile doesn't bury escape
# codes in the output. Modern terminals (iTerm2, macOS Terminal,
# Windows Terminal, VS Code/Cursor integrated, gnome-terminal) render
# 24-bit true color; older 256-color terminals fall back to nearest
# match, still readable.
show_intro() {
    local emerald='' cyan='' yellow='' dim='' bold='' reset=''
    if [[ -t 1 ]]; then
        # Tailwind emerald-400 (#34d399) matches the bg-emerald-* accents
        # used elsewhere in the project (Settings UI toggles, "active"
        # badges) — same color story everywhere reads as one product.
        emerald=$'\033[38;2;52;211;153m'
        cyan=$'\033[1;36m'
        yellow=$'\033[1;33m'
        dim=$'\033[2m'
        bold=$'\033[1m'
        reset=$'\033[0m'
    fi

    cat <<EOF

${emerald}  ▟█▙  ▟█▙        ██╗ ██████╗██╗      █████╗ ██╗    ██╗
  ███  ███        ██║██╔════╝██║     ██╔══██╗██║    ██║
   █▜▙▟▛█         ██║██║     ██║     ███████║██║ █╗ ██║
   ███████   ██   ██║██║     ██║     ██╔══██║██║███╗██║
    █████    ╚█████╔╝╚██████╗███████╗██║  ██║╚███╔███╔╝
     ███      ╚════╝  ╚═════╝╚══════╝╚═╝  ╚═╝ ╚══╝╚══╝ ${reset}

${dim}Java-first AI automation platform — Play 1.x backend, Nuxt 4 SPA,
LLM agents, OCR, web tools.${reset}

EOF

    # Audience split: a developer working from a `git clone` needs setup +
    # the full command surface; a user running an unzipped distribution
    # just needs to start/stop the app. Detection lives in
    # is_developer_clone — see the comment block above usage().
    if is_developer_clone; then
        # Developer view: cloned repo
        cat <<EOF
  ${cyan}${INVOKE} setup${reset}     One-time setup for a fresh clone
                       (validates prereqs, wires git hooks, installs deps,
                        adds github remote)
  ${cyan}${INVOKE} help${reset}      Full command reference

EOF

        # First-run hint footer (developer-only — users have no setup to
        # run, and the hooksPath signal doesn't apply outside a git work
        # tree). When core.hooksPath != .githooks, append a single
        # highlighted line nudging the user at the setup command. Once
        # setup runs, the hint disappears on its own. `|| true` keeps
        # the substitution safe under `set -e` if config lookup fails.
        local hooks_path
        hooks_path=$(/usr/bin/git -C "$SCRIPT_DIR" config --local core.hooksPath 2>/dev/null || true)
        if [[ "$hooks_path" != ".githooks" ]]; then
            echo "${yellow}${bold}→ Setup hasn't run on this clone yet. Run ${cyan}${INVOKE} setup${yellow} to wire things up.${reset}"
            echo ""
        fi
    else
        # User view: installed bundle / unzipped distribution. ${INVOKE} is the
        # command the user can actually type (jclaw or ./jclaw.sh — see the top
        # of this script). Description column aligns on command-name length
        # (longest is 'uninstall', 9) + a 2-space gap, independent of the prefix.
        _intro_cmd() { printf '  %s%s %s%s%*s%s\n' "$cyan" "$INVOKE" "$1" "$reset" "$(( 11 - ${#1} ))" '' "$2"; }
        _intro_cmd start     "Start JClaw (backend on :9000)"
        _intro_cmd stop      "Stop the running instance"
        _intro_cmd status    "Show whether the backend is running"
        _intro_cmd logs      "Tail the application log"
        _intro_cmd upgrade   "Install the newest release in place"
        _intro_cmd uninstall "Remove JClaw (deletes ~/.jclaw, undoes completion)"
        _intro_cmd help      "Full command reference"
        echo ""
    fi
}

# Parse arguments
DEV_MODE=false
# Restart/start/stop the Play backend only, leaving the Nuxt dev server up
# (dev mode only — prod serves the SPA as static files from the same JVM, so
# there is no second process to spare). Exists for the in-app restart button:
# bouncing Nuxt would tear down the very dev server that served the page
# issuing the request, so the browser could never observe the result.
BACKEND_ONLY=false
BACKEND_PORT="9000"
FRONTEND_PORT="3000"
COMMAND=""
COMPLETION_SHELL=""   # shell name for the `completion` subcommand (bash|zsh)
ASSUME_YES=""         # confirmation bypass for uninstall/upgrade (--yes / -y)
UPGRADE_VERSION=""    # `upgrade --version <tag>`; empty = newest release
UPGRADE_CHECK=false   # `upgrade --check`: report only, change nothing
UPGRADE_START_BUDGET=240   # seconds an upgraded release's first start has to answer before the rollback
# Set once the upgrade is committed to a target; read by upgrade_status, which
# can run before they are assigned on the resolve path.
UPGRADE_FROM=""
UPGRADE_TO=""
UPGRADE_STARTED=""
DB_BACKUP_OUT=""       # backup --out <dir>
DB_LIST=""             # backup --list
DB_CLEAN_AFTER=""      # repair --clean: accept the closing cleanup offer
DB_RESTORE_TARGET=""   # restore <zip | backup id>
LAND_BRANCH=""         # land <branch>
LAND_SONAR_ACCEPT=""   # land --sonar-accept <rule>[,<rule>]
DB_OP_STARTED=""       # ISO stamp written into logs/database-status.json
DB_OP_DONE=""          # set once a restore/repair wrote its final status
DB_OP_BACKUP=""        # the backup a restore is applying, for the EXIT trap
# The post-swap critical section: between replacing the tree and confirming the
# new version answers, a failure leaves an install with new code and no state.
# upgrade_abort / upgrade_cleanup read these to put it back.
UPGRADE_SWAPPED=false
UPGRADE_PREV=""
UPGRADE_DB_BACKUP=""
UPGRADE_STAGING=""
LT_PATH="turn"
LT_CONCURRENCY="10"
LT_TURNS="5"
LT_TTFT_MS="100"
LT_TOKENS_PER_SECOND="50"
LT_RESPONSE_TOKENS="40"
# Track mock-only knobs that were explicitly passed; warn if combined
# with a real-provider run (where they're silently ignored by the harness).
LT_MOCK_FLAGS_SET=()
LT_CLEAN=false
LT_COMPRESS=false
# Real-provider mode is implied by --provider AND --model both being set.
# Defaults are blank so the absence of either flag means mock mode; the
# pair is validated together after argument parsing (one without the
# other is rejected).
LT_PROVIDER=""
LT_MODEL=""
# Empty = let the backend apply LoadTestRunner.DEFAULT_USER_MESSAGE (a length-
# constrained factual prompt that is fair across providers). Operators who
# want to A/B a different prompt shape pass --message.
LT_MESSAGE=""
# Path to a UTF-8 text file with one prompt per line. When set, each turn
# sends a different prompt (turn t uses line t+1) instead of replaying
# --message. Mutually exclusive with --message. Validated below: file must
# exist and contain at least LT_TURNS non-blank lines.
LT_PROMPTS_FILE=""
# Drive __loadtest_tools__ (one tool, loadtest_sleep) instead of __loadtest__ (none).
LT_TOOL_AGENT=false
# JSON-encoded prompts array, populated from LT_PROMPTS_FILE in the
# validation block. Embedded in the loadtest body when non-empty.
LT_PROMPTS_JSON=""
# Opt-in: when true, `./jclaw.sh https` runs `mkcert -install` before
# issuing the leaf cert, adding the local CA to the system / NSS / Java
# trust stores. Default false because the install step touches stores
# outside this repo and can prompt for admin auth — running it should
# be a deliberate operator choice, not a side-effect of cert rotation.
HTTPS_INSTALL_CA=false
# Arguments forwarded verbatim to the eval CLI (services.evals.EvalRunner).
EVAL_ARGS=()
# Arguments forwarded verbatim to bin/diagnostics.mjs.
DIAGNOSTICS_ARGS=()
# Launch arguments for the internal aot-cache command.
AOT_ARGS=()

while [[ $# -gt 0 ]]; do
    case "$1" in
        --dev)
            DEV_MODE=true
            shift
            ;;
        --backend-only)
            BACKEND_ONLY=true
            shift
            ;;
        --backend-port)
            BACKEND_PORT="$2"
            shift 2
            ;;
        --frontend-port)
            FRONTEND_PORT="$2"
            shift 2
            ;;
        --path)
            LT_PATH="$2"
            shift 2
            ;;
        --concurrency)
            LT_CONCURRENCY="$2"
            shift 2
            ;;
        --turns)
            LT_TURNS="$2"
            shift 2
            ;;
        --ttft-ms)
            LT_TTFT_MS="$2"
            LT_MOCK_FLAGS_SET+=("--ttft-ms")
            shift 2
            ;;
        --tokens-per-second)
            LT_TOKENS_PER_SECOND="$2"
            LT_MOCK_FLAGS_SET+=("--tokens-per-second")
            shift 2
            ;;
        --response-tokens)
            LT_RESPONSE_TOKENS="$2"
            LT_MOCK_FLAGS_SET+=("--response-tokens")
            shift 2
            ;;
        --clean)
            # loadtest: delete leftover data; repair: accept the closing cleanup offer.
            LT_CLEAN=true
            DB_CLEAN_AFTER=true
            shift
            ;;
        --out)
            DB_BACKUP_OUT="$2"
            shift 2
            ;;
        --list)
            DB_LIST=true
            shift
            ;;
        --compress)
            LT_COMPRESS=true
            shift
            ;;
        --provider)
            LT_PROVIDER="$2"
            shift 2
            ;;
        --model)
            LT_MODEL="$2"
            shift 2
            ;;
        --message)
            LT_MESSAGE="$2"
            shift 2
            ;;
        --prompts)
            LT_PROMPTS_FILE="$2"
            shift 2
            ;;
        --tool-agent)
            LT_TOOL_AGENT=true
            shift
            ;;
        --install-ca)
            HTTPS_INSTALL_CA=true
            shift
            ;;
        https|no-https|secret|reset|start|stop|restart|status|logs|upgrade|shim|uninstall|backup|restore|repair|compact|db-clean|db-status)
            COMMAND="$1"
            shift
            ;;
        --yes|-y)
            # Skip the uninstall / upgrade confirmation prompt (for scripted use).
            ASSUME_YES=true
            shift
            ;;
        --version)
            UPGRADE_VERSION="$2"
            shift 2
            ;;
        --check)
            UPGRADE_CHECK=true
            shift
            ;;
        completion)
            # Universal (dev + dist): emit a shell completion script. Takes one
            # positional, the shell name (bash|zsh), consumed here so it doesn't
            # fall through to the unknown-argument arm. A leading-dash next token
            # (e.g. `completion --help`) is left for the --help arm to handle.
            COMMAND="$1"
            shift
            if [[ -n "${1:-}" && "${1:-}" != -* ]]; then
                COMPLETION_SHELL="$1"
                shift
            fi
            ;;
        scrapetest)
            # Developer-only, and its flags are forwarded verbatim rather than
            # re-declared here — same reasoning as `evals` below.
            if ! is_developer_clone; then
                echo "Error: 'scrapetest' is a developer-only command, not available in this distribution."
                exit 1
            fi
            COMMAND="$1"
            shift
            if [[ "${1:-}" == "--help" || "${1:-}" == "-h" ]]; then
                usage_scrapetest
                exit 0
            fi
            SCRAPETEST_ARGS=("$@")
            break
            ;;
        grapheval)
            # Developer-only; flags are forwarded verbatim, as for scrapetest.
            if ! is_developer_clone; then
                echo "Error: 'grapheval' is a developer-only command, not available in this distribution."
                exit 1
            fi
            COMMAND="$1"
            shift
            if [[ "${1:-}" == "--help" || "${1:-}" == "-h" ]]; then
                usage_grapheval
                exit 0
            fi
            GRAPHEVAL_ARGS=("$@")
            break
            ;;
        evals)
            # Developer-only, like the block below — but its flags are NOT
            # re-declared here. Everything after `evals` is forwarded verbatim
            # to the Java CLI, which owns the option vocabulary; duplicating it
            # in this parser would give the two sides a chance to disagree.
            if ! is_developer_clone; then
                echo "Error: 'evals' is a developer-only command, not available in this distribution."
                exit 1
            fi
            COMMAND="$1"
            shift
            if [[ "${1:-}" == "--help" || "${1:-}" == "-h" ]]; then
                usage_evals
                exit 0
            fi
            EVAL_ARGS=("$@")
            break
            ;;
        diagnostics)
            # Developer-only, flags forwarded verbatim — same reasoning as `evals` above.
            if ! is_developer_clone; then
                echo "Error: 'diagnostics' is a developer-only command, not available in this distribution." >&2
                exit 2
            fi
            COMMAND="$1"
            shift
            if [[ "${1:-}" == "--help" || "${1:-}" == "-h" ]]; then
                usage_diagnostics
                exit 0
            fi
            DIAGNOSTICS_ARGS=("$@")
            break
            ;;
        aot-cache)
            # Internal: the Docker image's CMD keeps the AOT cache current here before `./play run`.
            # Everything after it is that launch's arguments, which the cache must be trained with.
            COMMAND="$1"
            shift
            AOT_ARGS=("$@")
            break
            ;;
        setup|init-worktree|loadtest|check|check-arch|land|test|e2e|dist|bundle)
            # Developer-only commands. Available on a `git clone` because
            # they touch repo state (hooks, fixtures, frontend deps); not
            # available on a `play dist` install where there's no .git
            # and the frontend ships pre-built. The end-user banner
            # already advertises a narrower subcommand list — this gate
            # makes the runtime parse match that advertisement, so a
            # mistyped `./jclaw.sh setup` on a dist fails with a clear
            # "developer-only" message instead of silently running into
            # check_prereqs / git mid-execution.
            if ! is_developer_clone; then
                echo "Error: '$1' is a developer-only command, not available in this distribution."
                echo "       This install supports: https, no-https, secret, reset, start, stop, restart, status, logs, upgrade,"
                echo "       backup, restore, repair, compact, db-clean, db-status, completion, shim, uninstall, help."
                exit 1
            fi
            COMMAND="$1"
            shift
            ;;
        --help|-h)
            # Contextual when a subcommand has been parsed, top-level
            # otherwise — matches `git <cmd> --help` and friends.
            if [[ -n "$COMMAND" ]]; then
                usage_for "$COMMAND"
            else
                usage
            fi
            exit 0
            ;;
        help)
            # Bare `help` → top-level. `help <cmd>` → per-command. The
            # post-COMMAND form (`<cmd> help`) is intentionally NOT a
            # help signal — it falls through to the unknown-argument arm
            # so operators get steered toward the supported
            # `<cmd> --help` shape (per clig.dev / git / kubectl).
            if [[ -n "$COMMAND" ]]; then
                echo "Unknown argument: help"
                usage
                exit 1
            fi
            shift
            if [[ $# -gt 0 ]] && is_known_command "$1"; then
                usage_for "$1"
            else
                usage
            fi
            exit 0
            ;;
        *)
            # `restore <zip | backup id>` and `land <branch>` are the only positional arguments a command takes, and
            # --sonar-accept is land's alone.
            if [[ "$COMMAND" == restore && -z "$DB_RESTORE_TARGET" && "$1" != -* ]]; then
                DB_RESTORE_TARGET="$1"
                shift
                continue
            fi
            if [[ "$COMMAND" == land && -z "$LAND_BRANCH" && "$1" != -* ]]; then
                LAND_BRANCH="$1"
                shift
                continue
            fi
            if [[ "$COMMAND" == land && "$1" == --sonar-accept && -n "${2:-}" ]]; then
                LAND_SONAR_ACCEPT="$2"
                shift 2
                continue
            fi
            echo "Unknown argument: $1"
            usage
            exit 1
            ;;
    esac
done

# Bare invocation (no command given) is a deliberate landing screen, not
# an error — render the intro and exit cleanly. The --help flag above
# is the path to the full command reference; the intro just points at
# it. This frees `./jclaw.sh status` and friends from rendering a
# 30-line banner on every invocation.
if [[ -z "$COMMAND" ]]; then
    show_intro
    exit 0
fi

# Validate flag combinations

# Hard-reject --dev on dist installs. A dist tarball ships precompiled
# bytecode + the built SPA only — no app/, no frontend/ — so the dev
# workflow physically can't run (no Java sources to recompile on save,
# no Nuxt source to dev-serve). Without this guard the user would hit
# a confusing failure further down (npx nuxi dev: ENOENT on
# frontend/package.json) rather than a clear "this command isn't
# available in your install" message. is_developer_clone returns true
# inside any git checkout (the source-of-truth for whether we're on a
# developer machine with the full source tree).
if [[ "$DEV_MODE" == true ]] && ! is_developer_clone; then
    echo "Error: --dev is a developer-only flag, not available in this distribution."
    echo "       This install supports the production commands: start, stop, restart, status, logs, https, no-https, secret,"
    echo "       reset, upgrade, backup, restore, repair, compact, db-clean, db-status, completion, shim, uninstall."
    exit 1
fi

# Loadtest provider/model pairing: real-mode is implied by both being set.
# Reject the half-set state up front so operators don't get a surprising
# fall-through to mock mode (silent) or a server-side 400 (delayed).
if [[ -n "$LT_PROVIDER" && -z "$LT_MODEL" ]]; then
    echo "Error: --provider given without --model. Both are required to drive a real provider; omit both for the mock harness."
    exit 1
fi
if [[ -n "$LT_MODEL" && -z "$LT_PROVIDER" ]]; then
    echo "Error: --model given without --provider. Both are required to drive a real provider; omit both for the mock harness."
    exit 1
fi
# Derived: real-provider mode iff both are set. Used by the loadtest dispatch
# below to choose banner text, request shape, and curl timeout.
LT_REAL=false
if [[ -n "$LT_PROVIDER" && -n "$LT_MODEL" ]]; then
    LT_REAL=true
fi
if [[ "$LT_TOOL_AGENT" == true && "$LT_REAL" != true ]]; then
    echo "Error: --tool-agent needs --provider and --model: a real model must choose to call the tool."
    exit 1
fi
case "$LT_PATH" in
    turn|stream|compare) ;;
    *)
        echo "Error: --path must be turn, stream or compare (got '$LT_PATH')."
        exit 1
        ;;
esac

# --prompts validation. Resolve and read the file once here, so a missing
# file or short file fails fast before do_loadtest does anything (no
# backend round-trip wasted on a bad input). The resulting JSON array is
# stashed in LT_PROMPTS_JSON for the body builder; downstream code
# checks LT_PROMPTS_JSON, not the file path.
if [[ -n "$LT_PROMPTS_FILE" && -n "$LT_MESSAGE" ]]; then
    echo "Error: --prompts and --message are mutually exclusive (both set per-turn message strategy)."
    exit 1
fi
if [[ -n "$LT_PROMPTS_FILE" ]]; then
    if [[ ! -f "$LT_PROMPTS_FILE" ]]; then
        echo "Error: --prompts file not found: $LT_PROMPTS_FILE"
        exit 1
    fi
    # python3 handles JSON escaping (quotes, backslashes, non-ASCII) and
    # blank-line stripping in one pass. Pass the path via env var so spaces
    # / unusual chars in the path don't need shell-side escaping.
    LT_PROMPTS_JSON=$(LT_PROMPTS_FILE="$LT_PROMPTS_FILE" python3 -c "
import json, os
with open(os.environ['LT_PROMPTS_FILE'], encoding='utf-8') as f:
    lines = [line.rstrip('\n').rstrip('\r') for line in f]
    prompts = [line for line in lines if line.strip()]
print(json.dumps(prompts))
") || { echo "Error: failed to parse --prompts file"; exit 1; }
    prompt_count=$(echo "$LT_PROMPTS_JSON" | python3 -c "import json, sys; print(len(json.load(sys.stdin)))")
    if [[ "$prompt_count" -lt "$LT_TURNS" ]]; then
        echo "Error: --prompts file has $prompt_count non-blank line(s) but --turns is $LT_TURNS;" \
             "provide at least one prompt per turn."
        exit 1
    fi
fi

# No pnpm() shadow any more. pnpm 12 reads frontend/package.json's
# `packageManager` field itself and switches to the pinned version on first use
# (manage-package-manager-versions, on by default), so routing through corepack
# bought nothing and corepack cannot launch pnpm 12 at all: pnpm 12 ships a
# per-platform native binary and dropped the bin/pnpm.cjs entry corepack
# resolves. Presence is enforced upstream by check_prereqs.

# Read the packageManager pin from frontend/package.json. Echoes the raw
# value (e.g. "pnpm@10.33.1+sha512.abc...") on stdout, or empty when the
# field or file is absent. Used by validate_pnpm_pin.
read_pnpm_pin() {
    local frontend_dir="$SCRIPT_DIR/frontend"
    [[ -f "$frontend_dir/package.json" ]] || return 0
    sed -n 's/.*"packageManager": *"\([^"]*\)".*/\1/p' \
        "$frontend_dir/package.json" | head -1
}


# Start, dist and bundle: check the packageManager pin is intact and let pnpm resolve
# it. Read-only — never mutates package.json.
#
# Integrity moved rather than disappeared. Corepack verified the downloaded
# tarball against a +sha512 hash hand-written into the pin; pnpm 12 records its
# own per-platform binaries in frontend/pnpm-lock.yaml under
# packageManagerDependencies and refuses to run one whose bytes do not match a
# published, signed npm release (ERR_PNPM_PNPM_ENGINE_IDENTITY_MISMATCH,
# verified by tampering with a lockfile integrity line). That is a stronger
# check — provenance, not just consistency with a locally-edited string — and it
# is committed and reviewable, covering every platform rather than whichever one
# last ran `corepack use`.
validate_pnpm_pin() {
    local frontend_dir="$SCRIPT_DIR/frontend"
    [[ -d "$frontend_dir" && -f "$frontend_dir/package.json" ]] || return 0

    local current_pin
    current_pin=$(read_pnpm_pin)
    if [[ -z "$current_pin" ]]; then
        echo "Error: no packageManager pin in frontend/package.json."
        echo "       Without it pnpm runs at whatever version happens to be installed,"
        echo "       and the lockfile's package-manager integrity has nothing to check"
        echo "       against — refusing to launch."
        echo ""
        echo "       Fix with: play pnpm-sync"
        exit 1
    fi

    # `pnpm --version` resolves the pin, downloading and verifying the pinned
    # release if this machine has not run it before. Suppressed on success
    # because the switch is silent once cached.
    local resolve_log resolve_status
    resolve_log=$(cd "$frontend_dir" && pnpm --version 2>&1)
    resolve_status=$?
    if (( resolve_status != 0 )); then
        echo "Error: pnpm could not resolve the pinned version."
        echo "       frontend/package.json packageManager pin: $current_pin"
        echo "       pnpm output:"
        echo "$resolve_log" | sed 's/^/         /'
        exit 1
    fi
    echo "==> pnpm $resolve_log resolved from pin ($current_pin)"
}

# Make `pnpm` resolvable on PATH for grandchild processes — specifically the
# Gradle daemon spawned by `play dist`, whose PlayDistTask probes the frontend
# toolchain via execve. Only env vars and PATH cross that process boundary.
#
# Previously this wrote a corepack shim into tmp/corepack-shims/, because the
# in-script pnpm() shadow could not reach a grandchild. pnpm 12 is a real
# executable on PATH, so inheriting PATH is all it takes and there is no shim to
# generate or keep in sync.
ensure_pnpm_on_path_for_gradle() {
    if ! locate_pnpm; then
        echo "Error: pnpm not found on PATH."
        echo "       Gradle's :playDist task probes pnpm directly, and only PATH"
        echo "       crosses into the daemon, so we cannot proceed without it."
        echo "       Install with: curl -fsSL https://get.pnpm.io/install.sh | sh -"
        exit 1
    fi
}

# Resolve the env-var name that backs `application.secret` in conf.
# Mirrors the fork's Play1Plugin.kt readSecretVarName so jclaw.sh and
# `play secret` always agree on which variable to read/write — the
# operator can rename `${APP_SECRET}` to anything in conf and this
# helper picks it up automatically. Falls back to
# "PLAY_SECRET" when conf is missing or the line
# uses an unparseable form, matching the framework's behaviour.
secret_var_name() {
    local conf="$SCRIPT_DIR/conf/application.conf"
    if [[ ! -f "$conf" ]]; then
        echo "PLAY_SECRET"
        return
    fi
    # Match: application.secret=${VARNAME} (skip lines starting with # or !).
    # The framework's regex anchors on a single ${...} placeholder; anything
    # else (literal, missing braces, : default-value form) falls back below.
    local name
    name=$(grep -vE '^[[:space:]]*[#!]' "$conf" \
        | grep -E '^[[:space:]]*application\.secret[[:space:]]*=[[:space:]]*\$\{[^}:]+\}[[:space:]]*$' \
        | head -n1 \
        | sed -E 's/^[[:space:]]*application\.secret[[:space:]]*=[[:space:]]*\$\{([^}:]+)\}[[:space:]]*$/\1/')
    echo "${name:-PLAY_SECRET}"
}

# The value FILE gives NAME, read as the launcher reads certs/.env: KEY=VALUE, one
# surrounding pair of quotes removed, the last line winning. Empty when absent.
env_file_value() {
    local line value=""
    while IFS= read -r line || [[ -n "$line" ]]; do
        line="${line%$'\r'}"
        line="${line#"${line%%[![:space:]]*}"}"
        [[ "$line" == "$2="* ]] || continue
        value="${line#*=}"
        value="${value#"${value%%[![:space:]]*}"}"
        value="${value%"${value##*[![:space:]]}"}"
        case "$value" in \"*\") value="${value#\"}"; value="${value%\"}" ;; esac
        case "$value" in \'*\') value="${value#\'}"; value="${value%\'}" ;; esac
    done < "$1"
    printf '%s' "$value"
}

# Source $SCRIPT_DIR/certs/.env into the current shell with auto-export so
# the JVM started by `play` inherits the variables. Called from start
# paths (dev + prod). Silent no-op when certs/.env is absent — that path
# is reserved for failure handling at the validate step, not here.
load_env_file() {
    local env_file="$SCRIPT_DIR/certs/.env"
    if [[ -f "$env_file" ]]; then
        set -a
        # shellcheck disable=SC1090
        source "$env_file"
        set +a
    fi
}

# First-run helper for the start paths: if the conf-named secret variable
# is unset in the parent shell and certs/.env is absent, or holds no value
# for it while there is no database yet, generate one.
# This is what makes `./jclaw.sh start` work on a fresh jclaw.zip install
# with no developer setup step. We DON'T auto-create when the operator
# has already exported the variable externally — that'd overwrite their
# intent with a stored random value they didn't ask for. We DON'T
# auto-create from setup either; setup has its own explicit gate.
ensure_env_for_start() {
    local env_file="$SCRIPT_DIR/certs/.env"
    local var_name
    var_name=$(secret_var_name)
    # Bash indirect expansion: `${!var_name:-}` reads the variable whose
    # NAME is held in $var_name. Equivalent to `${APP_SECRET:-}` when
    # var_name="APP_SECRET", but follows whatever the conf line dictates.
    [[ -z "${!var_name:-}" ]] || return 0
    if [[ ! -f "$env_file" ]]; then
        echo "==> First run detected — no certs/.env and no $var_name in env."
        do_secret
    elif [[ -z "$(env_file_value "$env_file" "$var_name")" && ! -f "$SCRIPT_DIR/data/jclaw.mv.db" ]] \
            && ! uses_external_database; then
        # Stored credentials are encrypted under the secret (JCLAW-1455), so a lost one is
        # replaced only before a database exists; past that, require_application_secret stops.
        echo "==> First run detected — certs/.env holds no $var_name and there is no database yet."
        do_secret
    fi
}

# Whether conf/application.conf points JClaw at a database other than its H2 file. Such a
# database lives outside data/, so a missing data/jclaw.mv.db says nothing about whether it exists.
uses_external_database() {
    grep -E '^[[:space:]]*(%[A-Za-z0-9_-]+\.)?db\.url[[:space:]]*=' "$SCRIPT_DIR/conf/application.conf" 2>/dev/null \
        | grep -v -E '=[[:space:]]*jdbc:h2:' | grep -q .
}

# Hard-fail if the conf-named secret variable ends up unset by the time
# we're about to launch the JVM. application.conf has no dev fallback
# (intentional — the previous in-repo secret was an admin-session-forgery
# primitive), so an unresolved placeholder would yield an empty signing
# key. We detect early to give a clean diagnostic instead of a Play
# startup stacktrace from CookieSessionStore.
require_application_secret() {
    local var_name
    var_name=$(secret_var_name)
    if [[ -z "${!var_name:-}" ]]; then
        # Reachable only when certs/.env lacks (or empties) the key beside
        # an existing database: ensure_env_for_start generates the secret
        # before then, so this is operator-misconfiguration territory.
        echo "Error: $var_name resolved to empty after sourcing certs/.env."
        echo "       Check that certs/.env contains a non-empty value:"
        echo "         $var_name=<some-64-char-string>"
        echo "       Rotate or regenerate with: $0 secret"
        exit 1
    fi
}

# Generate or rotate the application secret in $SCRIPT_DIR/certs/.env.
# Delegates the actual generation + write to `play secret`, which since
# PF-71 defaults to certs/.env and auto-detects the env-var name from
# conf/application.conf's ${VARNAME} placeholder — so renaming the
# variable in conf flows through here without touching this script.
# The framework's writer preserves any other lines in the file;
# rotation rewrites only the secret line.
# Strict TLS cert+key validity check. Returns 0 only if every gate passes:
#   1. both certs/host.cert and certs/host.key exist;
#   2. openssl is on PATH (we fail closed when we can't validate — better
#      to leave HTTPS off than silently enable it without verification);
#   3. cert parses as X.509 and is not expired (`-checkend 0`);
#   4. cert's public key matches the key file's public key — catches a
#      half-rotated pair (cert regenerated, key stale, or vice versa).
# Algorithm-agnostic via `openssl pkey -pubout`: works for both mkcert's
# pair and the openssl-fallback RSA pair. Used by start
# to gate the runtime -Dhttps.port=9443 override; conf defaults https.port
# to -1, so a missing override = HTTPS off (HTTP-1.1 only on 9000).
certs_valid() {
    local cert_file="$SCRIPT_DIR/certs/host.cert"
    local key_file="$SCRIPT_DIR/certs/host.key"

    [[ -f "$cert_file" && -f "$key_file" ]] || return 1
    command -v openssl >/dev/null 2>&1 || return 1

    openssl x509 -in "$cert_file" -checkend 0 -noout >/dev/null 2>&1 || return 1

    local cert_pub key_pub
    cert_pub=$(openssl x509 -in "$cert_file" -pubkey -noout 2>/dev/null) || return 1
    key_pub=$(openssl pkey -in "$key_file" -pubout 2>/dev/null) || return 1
    [[ "$cert_pub" == "$key_pub" ]]
}

# Generate a TLS PEM cert+key at certs/host.{cert,key}. mkcert (when
# installed) produces a cert signed by its locally-trusted CA — Chrome's
# QUIC stack will negotiate HTTP/3 without warnings. openssl is the
# fallback; browsers warn and HTTP/3 won't upgrade against a self-signed
# cert. After this completes, the next `./jclaw.sh start` will pass
# -Dhttps.port=9443 (gated by certs_valid). conf/application.conf is
# never touched.
do_https() {
    local certs_dir="$SCRIPT_DIR/certs"
    local cert_file="$certs_dir/host.cert"
    local key_file="$certs_dir/host.key"

    mkdir -p "$certs_dir"

    # --install-ca: add the mkcert local CA to the system / NSS / Java
    # trust stores before issuing the leaf cert. mkcert -install is
    # itself idempotent (it inspects each store and only modifies the
    # ones missing the CA), so we don't pre-check — let it be the source
    # of truth. Hard-fail if mkcert is absent: the flag's intent is
    # specifically the CA install, which openssl can't do, so silently
    # falling through to the openssl fallback would be wrong.
    if [[ "$HTTPS_INSTALL_CA" == true ]]; then
        if ! command -v mkcert >/dev/null 2>&1; then
            cat >&2 <<EOF
ERROR: --install-ca requires mkcert, which is not on PATH.

Install it once:
  macOS:    brew install mkcert
  Linux:    follow https://github.com/FiloSottile/mkcert#linux
            (typically: apt install libnss3-tools, then install mkcert via
             your package manager or the GitHub release binary)
  Windows:  choco install mkcert  (or scoop install mkcert)
  Other:    https://github.com/FiloSottile/mkcert#installation

Then re-run: ${INVOKE} https --install-ca
EOF
            return 1
        fi
        echo "==> Installing mkcert local CA into system trust stores..."
        echo "    (idempotent — mkcert skips stores that already trust the CA;"
        echo "     may prompt for admin / Touch ID on stores that need updating.)"
        mkcert -install
    fi

    if command -v mkcert >/dev/null 2>&1; then
        mkcert -cert-file "$cert_file" -key-file "$key_file" \
               localhost 127.0.0.1 ::1 >/dev/null
        echo "Generated mkcert-signed PEM cert+key at $certs_dir."
        if [[ "$HTTPS_INSTALL_CA" == true ]]; then
            echo "(Local CA installed in system trust store — Chrome will accept HTTP/3.)"
        else
            echo "(Trusted by the system store after 'mkcert -install' — Chrome will accept HTTP/3.)"
            echo "Tip: run '${INVOKE} https --install-ca' once to install the CA automatically."
        fi
    elif command -v openssl >/dev/null 2>&1; then
        # 10-year lifetime (3650 days) — local-dev cert that's never reachable
        # from the public internet, so rotation hygiene matters less than
        # avoiding mid-development expiry. CN=localhost plus SANs for IPv4 +
        # IPv6 loopback covers what browsers actually validate; modern Chrome
        # rejects certs that lack a SAN even when CN matches, so the SAN is
        # non-optional.
        openssl req -x509 -newkey rsa:2048 -nodes \
            -keyout "$key_file" -out "$cert_file" \
            -days 3650 -subj "/CN=localhost" \
            -addext "subjectAltName=DNS:localhost,IP:127.0.0.1,IP:0:0:0:0:0:0:0:1" \
            >/dev/null 2>&1
        echo "Generated self-signed PEM cert+key at $certs_dir (openssl fallback)."
        echo "Hint: install mkcert (https://github.com/FiloSottile/mkcert) for browser-trusted local-dev TLS."
    else
        echo "ERROR: neither mkcert nor openssl found on PATH. Install one and re-run." >&2
        return 1
    fi

    chmod 600 "$key_file"
    chmod 644 "$cert_file"

    echo "Run '$0 restart' (or '$0 start') to apply."
}

# Disable HTTPS by deleting the cert+key on disk. certs_valid will then
# return false on the next start, so the -Dhttps.port=9443 override
# won't be passed and Play boots HTTP-1.1 only on 9000. Idempotent
# (no-op when the files are already absent). To re-enable, run
# `./jclaw.sh https` — the next cert is regenerated fresh.
do_no_https() {
    local certs_dir="$SCRIPT_DIR/certs"
    local cert_file="$certs_dir/host.cert"
    local key_file="$certs_dir/host.key"

    if [[ ! -f "$cert_file" && ! -f "$key_file" ]]; then
        echo "HTTPS already disabled — no cert+key at $certs_dir."
        return 0
    fi

    rm -f "$cert_file" "$key_file"
    echo "Deleted $cert_file and $key_file. HTTPS disabled."
    echo "Run '$0 restart' (or '$0 start') to apply."
}

do_secret() {
    local env_file="$SCRIPT_DIR/certs/.env"
    local var_name outgoing="" previous=""
    var_name=$(secret_var_name)

    # The stored credentials are encrypted under a key derived from the secret (JCLAW-1455), so
    # the outgoing value is kept as PLAY_SECRET_PREVIOUS for the next start to re-encrypt them.
    if [[ -f "$env_file" ]]; then
        outgoing=$(env_file_value "$env_file" "$var_name")
        previous=$(env_file_value "$env_file" PLAY_SECRET_PREVIOUS)
    fi
    if [[ -n "$outgoing" && -n "$previous" && "$previous" != "$outgoing" ]]; then
        echo "Error: certs/.env still holds PLAY_SECRET_PREVIOUS from an earlier rotation. Replacing it"
        echo "       would leave every credential still encrypted under it unreadable."
        echo "       Start JClaw once: it re-encrypts the stored credentials under the current secret"
        echo "       and logs that PLAY_SECRET_PREVIOUS can be removed. Then delete that line from"
        echo "       certs/.env and run '$0 secret' again."
        exit 1
    fi

    mkdir -p "$SCRIPT_DIR/certs"

    # Seed a brand-new certs/.env with our self-documenting header BEFORE
    # invoking `play secret`. The framework writer preserves existing
    # lines and only appends/replaces the secret variable, so dropping a
    # header here keeps those comments intact across future rotations.
    # umask 077 ensures the file is owner-only readable from creation,
    # before the secret lands.
    local created=false
    if [[ ! -f "$env_file" ]]; then
        created=true
        (
            umask 077
            printf '%s\n' \
                "# Per-clone environment overrides sourced by jclaw.sh." \
                "# Generated by '$0 secret' or '$0 setup' — do not commit." \
                "" \
                "# Admin password used by '$0 e2e' to sign in before the Playwright" \
                "# specs run. Belongs here rather than conf/application.conf, which is" \
                "# tracked and ships to both remotes. Uncomment and set to use it." \
                "#JCLAW_ADMIN_PASSWORD=" \
                > "$env_file"
        )
    fi

    # Written before the rotation, so a `play secret` that fails partway cannot lose it.
    if [[ -n "$outgoing" ]]; then
        local tmp="$env_file.tmp.$$"
        (
            umask 077
            grep -v -E '^[[:space:]]*PLAY_SECRET_PREVIOUS=|^# PLAY_SECRET_PREVIOUS: ' "$env_file" > "$tmp" || true
            printf '%s\n' \
                "# PLAY_SECRET_PREVIOUS: the secret before the last rotation. Remove it once JClaw logs that it can go." \
                "PLAY_SECRET_PREVIOUS=$outgoing" >> "$tmp"
        )
        mv "$tmp" "$env_file"
    fi

    # `play secret` reads ${VARNAME} from application.conf's
    # `application.secret=${VARNAME}` line, generates a fresh 64-char
    # alphanumeric value, and writes <VARNAME>=<value> to certs/.env
    # (PF-71 default). Run from $SCRIPT_DIR so it locates the right conf.
    # Removing the file this call made puts the install back in its first-run state for the next start.
    if ! (cd "$SCRIPT_DIR" && play secret) || [[ -z "$(env_file_value "$env_file" "$var_name")" ]]; then
        if [[ "$created" == true ]]; then
            rm -f "$env_file"
        fi
        echo "Error: 'play secret' did not write a new $var_name to certs/.env."
        exit 1
    fi

    # `play secret` doesn't tighten perms, so re-apply chmod 600 — the
    # secret is the admin-session-forgery primitive; non-owner reads
    # would defeat the point of having it in certs/.env at all.
    chmod 600 "$env_file"

    # DEV_MODE is "true"/"false" string — `${VAR:+...}` would print on
    # both because the string is always non-empty. Compare to "true"
    # explicitly to get the intended boolean behavior.
    local dev_flag=""
    [[ "$DEV_MODE" == true ]] && dev_flag="--dev "
    echo "    Restart the app to pick up the new value:"
    echo "      $0 ${dev_flag}restart"
}

# Shared by .githooks/post-checkout and do_setup, so the two cannot drift.
do_init_worktree() {
    cd "$SCRIPT_DIR"
    if [[ -f "$SCRIPT_DIR/certs/.env" ]]; then
        echo "    certs/.env already exists — leaving secret untouched."
        echo "    Rotate with: $0 secret"
    else
        do_secret
    fi
}

# Locate the H2 jar shipped with the Play framework, falling back to a
# bundled copy in the dist's framework/lib/. Used by do_reset to invoke
# the H2 Shell tool standalone — no JVM-side classpath assembly needed.
locate_h2_jar() {
    local jar
    # Dist/bundle layout: PlayBundleTask emits a two-tree lib hierarchy —
    # jclaw/lib/ for app deps (Gradle-resolved) and jclaw/framework/lib/
    # for framework deps (copied wholesale from the play install). H2 is
    # declared by Play (framework/dependencies.yml), not by jclaw, so it
    # lands under framework/lib/ — same path the developer-layout branch
    # below resolves to via the `play` CLI.
    jar=$(ls "$SCRIPT_DIR"/framework/lib/h2-*.jar 2>/dev/null | head -1)
    if [[ -n "$jar" ]]; then
        echo "$jar"
        return 0
    fi
    # Developer layout: framework/lib/ inside the play install. Resolve
    # the play CLI's real path (jenv shims aren't symlinks, but realpath
    # on a non-symlink is a no-op so it's safe to call unconditionally).
    if command -v play >/dev/null 2>&1; then
        local play_real play_home
        play_real=$(python3 -c "import os, shutil; print(os.path.realpath(shutil.which('play')))" 2>/dev/null || true)
        if [[ -n "$play_real" ]]; then
            play_home=$(dirname "$play_real")
            jar=$(ls "$play_home"/framework/lib/h2-*.jar 2>/dev/null | head -1)
            if [[ -n "$jar" ]]; then
                echo "$jar"
                return 0
            fi
        fi
    fi
    return 1
}

# Detect whether the dist's docker-compose.yml has a running `jclaw` service
# in the current $SCRIPT_DIR. Returns 0 when a running container exists, 1
# otherwise (no docker, no compose file, daemon down, parse error — all
# silent). Best-effort dispatcher hint for `do_reset`, not a hard gate; the
# caller falls through to direct-mode behavior on any failure path.
docker_jclaw_running() {
    command -v docker >/dev/null 2>&1 || return 1
    [[ -f "$SCRIPT_DIR/docker-compose.yml" ]] || return 1
    local services
    services=$(cd "$SCRIPT_DIR" && docker compose ps --status running --services 2>/dev/null) || return 1
    grep -q '^jclaw$' <<< "$services"
}

# Confirmation gate for do_reset. The reset wipes the credentials that gate
# access to the running instance — anyone who reaches the post-reset
# /setup-password page can claim the admin role. The operator must
# acknowledge that surface before we touch the DB. JCLAW_RESET_YES=1 in
# the environment skips the prompt for scripted use, and is also how the
# host-side reset propagates the operator's confirmation when it delegates
# into `docker compose exec` — the in-container script sees JCLAW_RESET_YES=1
# and skips its own prompt instead of blocking on a stdin nobody owns.
prompt_reset_confirmation() {
    local target_desc="$1"
    if [[ "${JCLAW_RESET_YES:-}" == "1" ]]; then
        return 0
    fi
    echo "About to clear the admin password hash from $target_desc."
    echo "After this, the next visit to the app will land on the"
    echo "/setup-password page and the first arriver claims the"
    echo "admin role."
    read -r -p "Proceed? [y/N] " reply
    case "$reply" in
        y|Y|yes|YES) return 0 ;;
        *) echo "Aborted."; exit 0 ;;
    esac
}

# Clear the admin password hash from the Config DB so the next launch
# routes through the in-app /setup-password flow. The recovery path for
# an operator who's locked themselves out — the in-app
# POST /api/auth/reset-password endpoint requires being signed in, which
# is impossible when you've forgotten the password.
#
# Two dispatch paths:
#
# 1. Docker mode — when the dist's docker-compose stack has a running
#    `jclaw` service, delegate via `docker compose exec`. The container's
#    H2 holds the database file lock and registers an AUTO_SERVER socket
#    on the container's loopback, which nothing on the host can reach, so
#    a host-side H2 Shell would fail to connect. The host-side prompt runs first,
#    then JCLAW_RESET_YES=1 propagates into the exec environment so the
#    in-container call doesn't re-prompt.
#
# 2. Direct mode — host-side H2 Shell against data/jclaw.mv.db. Safe to
#    run while a host-side `play run` is up because db.url is configured
#    with AUTO_SERVER=TRUE — H2 promotes the file lock to a TCP server
#    on first connect, so a second process (this one) can join the same
#    database without contention.
#
# Idempotent in both modes: re-running on a fresh install where no
# password has ever been set succeeds with 0 rows deleted.
do_reset() {
    if docker_jclaw_running; then
        prompt_reset_confirmation "the running jclaw container's database"
        echo "==> Detected jclaw container running; running reset inside the container..."
        cd "$SCRIPT_DIR"
        if ! docker compose exec -T -e JCLAW_RESET_YES=1 jclaw ./jclaw.sh reset; then
            echo "Error: in-container reset failed. The DB may or may not have been modified." >&2
            exit 1
        fi
        # The H2 Shell DELETE just modified the DB file directly, behind
        # the JVM's back. ConfigService caches each config key in-process
        # for 60s (Caffeine, expireAfterWrite); until the cache entry
        # TTLs out, /api/auth/status keeps returning passwordSet=true and
        # the frontend's checkPasswordSet() gate refuses to route to
        # /setup-password. Restarting the container drops the cache cold,
        # so the next page load sees the empty config row and surfaces
        # the setup flow as the operator expects from a "reset" command.
        echo "==> Restarting jclaw container so the JVM picks up the deletion..."
        if ! docker compose restart jclaw; then
            echo "Warning: container restart failed. The DB row is gone, but the JVM" >&2
            echo "         cache may still hold the stale hash for up to 60s. Either" >&2
            echo "         wait for the cache TTL or restart manually:" >&2
            echo "             docker compose restart jclaw" >&2
            exit 1
        fi
        echo "==> Done. Open the app — you'll land on /setup-password."
        exit 0
    fi

    local data_file="$SCRIPT_DIR/data/jclaw.mv.db"
    if [[ ! -f "$data_file" ]]; then
        echo "Error: No database found at $data_file."
        echo "       Nothing to reset — the app hasn't been started yet,"
        echo "       so there's no password hash to clear. Just start the"
        echo "       app and use the in-app /setup-password flow."
        exit 1
    fi

    check_java

    local h2_jar
    h2_jar=$(locate_h2_jar) || {
        echo "Error: Could not locate H2 jar. Looked in:"
        echo "  - $SCRIPT_DIR/framework/lib/h2-*.jar  (dist layout)"
        echo "  - <play-home>/framework/lib/h2-*.jar  (developer layout)"
        echo "       Without the H2 driver this script can't talk to the DB."
        exit 1
    }

    prompt_reset_confirmation "$data_file"

    # AUTO_SERVER=TRUE matches application.conf's db.url so a running
    # app's file lock doesn't block us. MODE=MYSQL is irrelevant for a
    # DELETE but kept for parity with the canonical URL — H2 caches
    # connection-time options per file, and a mismatch would cost a
    # short reconnect dance.
    #
    # IFEXISTS=TRUE: H2 otherwise auto-creates the database, parent directories and
    # all, so a URL that resolves anywhere unexpected deletes from an empty decoy
    # instead of failing.
    #
    # No -user / -password flags: the app is configured with neither
    # db.user nor db.pass set in conf, so Play opens the database with
    # null credentials. Subsequent connects MUST use the same null
    # pattern — passing -user sa -password "" lands a 28000 invalid-
    # auth error against the very database we created.
    #
    # file: names the same file the app opens through retry: (db.url); a running app is reached through AUTO_SERVER.
    # Relative and run from $SCRIPT_DIR, as db.url spells the path: under
    # Git Bash an absolute $SCRIPT_DIR is /c/Users/..., which the native java.exe reads
    # as the current drive's root (C:\c\Users\...) — same trap as the -Xlog paths in
    # do_start_prod (JCLAW-1104).
    local jdbc_url="jdbc:h2:file:./data/jclaw;MODE=MYSQL;AUTO_SERVER=TRUE;IFEXISTS=TRUE"
    local sql="DELETE FROM config WHERE config_key='auth.admin.passwordHash';"

    echo "==> Clearing auth.admin.passwordHash..."
    local shell_out
    if ! shell_out=$(cd "$SCRIPT_DIR" && java "$H2_BIND_LOOPBACK" -cp "$(native_path "$h2_jar")" \
            org.h2.tools.Shell -url "$jdbc_url" -sql "$sql" 2>&1); then
        echo "$shell_out" >&2
        echo "Error: could not open $data_file. Inspect the output above." >&2
        exit 1
    fi
    # org.h2.tools.Shell prints a failing statement's error and still exits 0, so the
    # status above catches a refused connect and nothing else. H2 emits one "Update
    # count" line per statement that ran; its absence is the only signal that the
    # DELETE never reached a table.
    if ! grep -q 'Update count:' <<< "$shell_out"; then
        echo "$shell_out" >&2
        echo "Error: the DELETE did not run — the password hash was NOT cleared." >&2
        exit 1
    fi

    # Suppress the trailing message when reached via host-side docker
    # compose exec (JCLAW_RESET_YES=1 is the unambiguous signal of that
    # path), since the host wraps the call with a container restart and
    # its own "Done" message — emitting both would print contradictory
    # advice ("no restart" then "restarting") in close succession.
    if [[ "${JCLAW_RESET_YES:-}" != "1" ]]; then
        echo "==> Done. Cleared the admin password hash."
        # ConfigService caches each key for 60s, and the DELETE above went in behind
        # the JVM's back, so a live instance keeps answering passwordSet=true until
        # the entry ages out.
        if port_answers "$BACKEND_PORT"; then
            echo "    Restart so the app stops serving the cached hash:"
            echo "        ${INVOKE} restart"
        else
            echo "    Start the app and it will open on /setup-password."
        fi
    fi
}

# The line of java -version carrying the version: "Picked up …" notices, JVM warnings and a -javaagent's log lines can precede it (JF-30).
java_version_line() {
    java -version 2>&1 | grep -m1 -E ' version "' || true
}

# Verify Java 25+ is available. Required for Play backend (compile, run, test).
check_java() {
    local line java_version
    if ! command -v java >/dev/null 2>&1; then
        echo "Error: Java not found. JDK 25+ is required."
        exit 1
    fi
    line=$(java_version_line)
    java_version=$(printf '%s\n' "$line" | grep -oE '"[0-9]+' | tr -d '"' || true)
    if [[ -z "$java_version" ]]; then
        line=$(java -version 2>&1 | grep -v -E '^(NOTE: )?Picked up ' | head -1 || true)
        echo "Error: $(command -v java) -version printed no version: $line"
        echo "       JDK 25+ is required."
        exit 1
    fi
    if [[ "$java_version" -lt 25 ]]; then
        echo "Error: Java $java_version found, but JDK 25+ is required."
        echo "       Set JAVA_HOME or use jenv to configure JDK 25."
        exit 1
    fi
}

# The --add-modules flags of jvm.memory, which the bundle launcher passes to java on every start (play1 PF-183),
# looked up as the launcher does: %prod.jvm.memory, then jvm.memory.
conf_jvm_modules() {
    local conf="$SCRIPT_DIR/conf/application.conf" key value="" flag mods=""
    [[ -f "$conf" ]] || return 0
    for key in "%prod.jvm.memory" "jvm.memory"; do
        value=$(awk -v k="$key" 'index($0, k) == 1 && substr($0, length(k) + 1) ~ /^[[:space:]]*=/ {
            v = substr($0, length(k) + 1); sub(/^[[:space:]]*=[[:space:]]*/, "", v); print v; exit }' "$conf" || true)
        [[ -n "$value" ]] && break
    done
    for flag in $value; do
        [[ "$flag" == --add-modules=* ]] && mods="$mods $flag"
    done
    printf '%s\n' "${mods# }"
}

# A Java without a module jvm.memory adds refuses to boot, with nothing saying why (JCLAW-1437).
check_java_modules() {
    local mods out missing
    mods=$(conf_jvm_modules)
    [[ -z "$mods" ]] && return 0
    # shellcheck disable=SC2086
    out=$(java $mods -version 2>&1) && return 0
    missing=$(printf '%s\n' "$out" | sed -n 's/.*Module \([^ ]*\) not found.*/\1/p' | head -1)
    echo "Error: the Java at $(command -v java) lacks the ${missing:-${mods//--add-modules=/}} module JClaw starts with (jvm.memory in conf/application.conf)."
    echo "       Install a full JRE or JDK 25+, or re-run the JClaw installer with JCLAW_INSTALL_JRE=1 so it brings its own."
    exit 1
}

# Verify Node.js is available. Required for the Nuxt dev server and the prod
# SPA build (npx nuxi generate). pnpm no longer needs it — pnpm 12 is a native
# binary — but Nuxt and vitest still run on Node.
#
# The accepted range mirrors Nuxt's `engines` (4.7.0: ^22.22.3 || ^24.15.0 ||
# >=26.0.0) intersected with AGENTS.md's 24+ floor — re-check it on a Nuxt
# bump. Node 25 is absent because Nuxt omits it.
check_node() {
    local requirement="Node.js 24.15+ or 26+"
    if ! command -v node >/dev/null 2>&1; then
        echo "Error: node not found. ${requirement} is required."
        echo "       Install from https://nodejs.org/ (or use nvm/fnm/asdf)."
        exit 1
    fi
    local node_version node_major node_minor
    node_version=$(node -v)
    node_major=$(echo "$node_version" | sed -E 's/^v([0-9]+)\.([0-9]+).*/\1/')
    node_minor=$(echo "$node_version" | sed -E 's/^v([0-9]+)\.([0-9]+).*/\2/')
    if [[ ! "$node_major" =~ ^[0-9]+$ || ! "$node_minor" =~ ^[0-9]+$ ]]; then
        echo "Error: could not read a version from 'node -v' output '${node_version}'."
        exit 1
    fi
    if [[ "$node_major" -eq 24 && "$node_minor" -ge 15 ]] || [[ "$node_major" -ge 26 ]]; then
        return 0
    fi
    echo "Error: Node ${node_version} found, but ${requirement} is required."
    echo "       Nuxt's engines field rejects every other version, Node 25 included."
    echo "       Install from https://nodejs.org/ (or use nvm/fnm/asdf)."
    exit 1
}

# Verify pnpm is on PATH. Since pnpm 12 it is a standalone per-platform binary
# installed on its own, not a corepack shim: corepack cannot launch it, and
# Node 25+ does not ship corepack anyway. pnpm resolves the pinned version from
# frontend/package.json itself and verifies it against the lockfile —
# without it, the security gate goes inert.
# Locate pnpm and put it on PATH for the rest of this run. Echoes nothing and
# returns 0 on success, 1 when pnpm is genuinely absent.
#
# The PATH search alone is not enough. pnpm's installer appends its export to a
# shell rc, so the shell that ran the install still has the old PATH until it is
# re-sourced — and the pnpm 12 migration moved the entry from $PNPM_HOME to
# $PNPM_HOME/bin, so even a shell that already had pnpm points at a directory
# with no binary in it. Failing there tells someone who just installed pnpm to
# install pnpm, so probe the install locations before giving up.
locate_pnpm() {
    command -v pnpm >/dev/null 2>&1 && return 0

    local candidate
    for candidate in \
        "${PNPM_HOME:-}/bin/pnpm" \
        "${PNPM_HOME:-}/pnpm" \
        "$HOME/Library/pnpm/bin/pnpm" \
        "$HOME/.local/share/pnpm/bin/pnpm" \
        "$HOME/.local/share/pnpm/pnpm"
    do
        [[ -n "$candidate" && -x "$candidate" ]] || continue
        PATH="$(dirname "$candidate"):$PATH"
        export PATH
        return 0
    done
    return 1
}

check_pnpm() {
    if ! locate_pnpm; then
        echo "Error: pnpm not found. It is a standalone binary since pnpm 12 —"
        echo "       corepack cannot launch it, and Node 25+ no longer ships"
        echo "       corepack at all. Install with:"
        echo "         curl -fsSL https://get.pnpm.io/install.sh | sh -"
        echo ""
        echo "       If you just installed it, its PATH export lands in your shell"
        echo "       rc — open a new shell or re-source that rc."
        exit 1
    fi
}

# Verify the Play 1.x command is on PATH. Backend builds, dev runs, prod
# starts, dependency syncs, and the test runner all shell out to play.
#
# Verify the play CLI is reachable. Bundle-mode resolution (prepending
# $SCRIPT_DIR to PATH when ./play sits next to this script) happens at
# top-level on every dispatch, so by the time we get here a bundled
# launcher would already be on PATH. This check just enforces "play
# must be findable somewhere" for the build/run paths that need it.
check_play() {
    if ! command -v play >/dev/null 2>&1; then
        echo "Error: play not found in $SCRIPT_DIR or on PATH."
        echo "       Install Abundent's fork: https://github.com/tsukhani/play1"
        echo "       and add play to your PATH, or extract a play bundle into $SCRIPT_DIR."
        exit 1
    fi
}

# Single entry point for prerequisite validation. Called from setup and
# from each runtime entry point (start/restart/test) so an environment
# missing a dependency fails at the dispatch level with a clean
# diagnostic, instead of cryptically halfway through play deps --sync or
# pnpm install. Cheap (4 fork-execs, ~50ms total on warm caches).
#
# Order matters — foundational toolchains first, derived tools after, so
# each successful check is unambiguous.
#
# Dependency graph:
#   java     — standalone
#   node     — standalone
#   play     — standalone (the 1.13.x `play` CLI is a /bin/sh Gradle wrapper)
#   pnpm     — standalone since pnpm 12 (its own native binary, not a Node script)

check_prereqs() {
    # Before the check: the host may have no Java but the one an earlier release kept.
    bring_jre_in
    # Foundational — no dependencies on other checks
    check_java
    check_java_modules

    # Derived — depends on the foundational checks above
    check_play       # the play CLI must be on PATH

    # Node + pnpm are only needed when there's frontend source to
    # build, which means we're in a developer clone. A dist install
    # ships the prebuilt SPA in public/spa/ and never invokes
    # node/pnpm at runtime — requiring them there would be a needless
    # regression.
    if [[ -d "$SCRIPT_DIR/frontend" ]]; then
        check_node
        check_pnpm
    fi
}

# SCRIPT_DIR is the canonical working directory — set at the top of the
# script from dirname of $0, it points at wherever this jclaw.sh lives,
# which is also where the install (or developer clone) sits. The
# working directory is always this script's own location.

# ─── First-time setup ───

# Idempotent — safe to re-run on a clone that's already configured. The
# things this fixes are all per-clone state that don't survive a fresh
# `git clone` or `rm -rf && git clone` cycle, because they live in
# `.git/config` (which git refuses to track) or under `frontend/node_modules/`
# (gitignored). Running this once after a fresh clone restores the wiring
# the rest of the workflow assumes.
do_setup() {
    cd "$SCRIPT_DIR"

    if [[ ! -f "conf/application.conf" ]]; then
        echo "Error: Not a JClaw directory (conf/application.conf not found)"
        echo "       Run from the jclaw directory."
        exit 1
    fi

    echo "==> Checking prerequisites..."
    check_prereqs
    # Print in the same dependency-graph order as check_prereqs runs them:
    # foundational toolchains first, then the wrappers/tools that ride them.
    echo "    Java:     $(java_version_line | sed -E 's/.*"([^"]+)".*/\1/')"
    echo "    Node:     $(node -v)"
    echo "    Play:     $(command -v play)"
    echo "    pnpm:     $(pnpm -v 2>/dev/null || echo 'present')"

    echo ""
    echo "==> Wiring git hooks (.githooks/)..."
    /usr/bin/git config --local core.hooksPath .githooks
    echo "    core.hooksPath = $(/usr/bin/git config --local core.hooksPath)"

    echo ""
    echo "==> Initializing worktree state (certs/.env)..."
    # Shared with .githooks/post-checkout — see do_init_worktree comment.
    do_init_worktree

    echo ""

    echo ""
    echo "==> Installing frontend dependencies (so pre-commit's lint-staged is available)..."
    if [[ ! -d "frontend" ]]; then
        echo "    Skipped: frontend/ directory not found."
    elif ! command -v pnpm &>/dev/null; then
        echo "    Warning: pnpm not on PATH. Install with: curl -fsSL https://get.pnpm.io/install.sh | sh -"
        echo "             Then re-run: ${INVOKE} setup"
    else
        (cd frontend && (pnpm install --frozen-lockfile 2>/dev/null || pnpm install))
    fi

    echo ""
    echo "==> Installing BMAD (slash commands → .claude/skills/)..."
    # _bmad/ and .claude/skills/ are both gitignored — they hold ~270 BMAD
    # install files and ~42 generated skill manifests respectively. Tracking
    # them caused massive diffs every time BMAD upgraded between minor
    # versions (e.g. 6.2.2 → 6.5.0 deleted/moved hundreds of files), so we
    # let setup regenerate them instead. Quick-update is the lightest action
    # that keeps existing module settings AND re-registers the IDE; -y skips
    # the prompts that would otherwise hang in non-interactive contexts;
    # --directory pins it to this clone (otherwise it asks).
    # BMAD offers quick-update only over a complete install; a fresh clone holds
    # just the tracked _bmad/custom/config.toml, and there only `update` is valid.
    local bmad_action=quick-update
    [[ -f "$SCRIPT_DIR/_bmad/_config/manifest.yaml" ]] || bmad_action=update
    if ! command -v npx &>/dev/null; then
        echo "    Warning: npx not on PATH. Install Node.js to enable BMAD."
        echo "             Then re-run: ${INVOKE} setup"
    else
        npx bmad-method install \
            --directory "$SCRIPT_DIR" \
            --action "$bmad_action" \
            --tools claude-code \
            -y 2>&1 | tail -5
    fi

    echo ""
    echo "==> Registering graphify PreToolUse hook (.claude/settings.json)..."
    # graphify's knowledge-graph hook lives in .claude/settings.json, which is
    # gitignored (.claude/*), so it doesn't survive a fresh clone — the same
    # reason BMAD is reinstalled above. graphify is an optional per-machine
    # tool, so a clone without it still completes setup.
    #
    # `graphify claude install --project` is the only supported way to register
    # the hook, but it also (a) appends an always-on block to the *tracked*
    # CLAUDE.md and (b) installs a project-scoped skill duplicating the global
    # one in ~/.claude/skills/. AGENTS.md is this repo's canonical agent guide
    # and CLAUDE.md only points there, so we snapshot CLAUDE.md, let the
    # installer run, then restore it and drop the duplicate skill. That keeps
    # graphify authoritative for the hook's shape (upgrades land automatically)
    # without letting it edit files git tracks.
    if ! command -v graphify &>/dev/null; then
        echo "    Skipped: graphify not on PATH (optional)."
        echo "             Install with: uv tool install graphifyy"
    else
        local claude_md_snapshot
        claude_md_snapshot="$(mktemp)"
        [[ -f CLAUDE.md ]] && cp CLAUDE.md "$claude_md_snapshot"

        graphify claude install --project >/dev/null 2>&1

        # Restore only on a real difference, so an unchanged CLAUDE.md keeps its mtime.
        if [[ -f "$claude_md_snapshot" ]] && ! cmp -s "$claude_md_snapshot" CLAUDE.md; then
            cp "$claude_md_snapshot" CLAUDE.md
        fi
        rm -f "$claude_md_snapshot"
        rm -rf .claude/skills/graphify .claude/CLAUDE.md

        # Verify by outcome, not exit code — the hook is the only thing we want.
        if grep -q "hook-guard" .claude/settings.json 2>/dev/null; then
            echo "    PreToolUse hooks registered (Bash|Grep + Read|Glob)"
            if [[ -f graphify-out/graph.json ]]; then
                echo "    Graph present at graphify-out/ — hook is active."
            else
                echo "    No graph yet — hook stays inert until you run: /graphify ."
            fi
        else
            echo "    Warning: hook registration did not take."
            echo "             Run manually: graphify claude install --project"
        fi
    fi

    echo ""
    echo "==> Checking git remotes..."
    if /usr/bin/git remote get-url origin >/dev/null 2>&1; then
        echo "    origin: $(/usr/bin/git remote get-url origin)"
    else
        echo "    Warning: 'origin' remote not configured (unusual for a fresh clone)."
    fi
    # JClaw is an internal Abundent project with one canonical GitHub mirror,
    # so we auto-add the remote rather than prompting. /deploy requires both
    # `origin` (Bitbucket) and `github` (GitHub) — without this auto-add, every
    # fresh clone would have to read the help text and re-run a manual command
    # before the first deploy. The default URL matches the badge in README.md
    # and the JCLAW_GITHUB_REMOTE env var is the override hatch for the rare
    # contributor working from a personal fork.
    local github_url="${JCLAW_GITHUB_REMOTE:-https://github.com/tsukhani/jclaw.git}"
    if /usr/bin/git remote get-url github >/dev/null 2>&1; then
        echo "    github: $(/usr/bin/git remote get-url github)"
    else
        /usr/bin/git remote add github "$github_url"
        echo "    github: $github_url (added)"
    fi

    echo ""
    echo "==> Setup complete."
    echo ""
    echo "Next steps:"
    echo "  Start dev:        ${INVOKE} --dev start"
    echo "  Start prod:       ${INVOKE} start"
    echo "  Run tests:        ${INVOKE} test"
}

# ─── Production deploy ───

# Build the developer-distribution zip:
# precompiled bytecode replaces the Java source tree, the built static
# SPA replaces the Nuxt source tree. Per Play 1.x's
# deployment.textile § "Deploying without source code", the runtime only
# needs precompiled/, conf/, lib/, public/ — app/ and frontend/ are
# excluded by .distignore on this side. The matching runtime invocation
# in do_start_prod uses `play start -Dprecompiled=true` which forces
# prod mode and skips both compile passes (and refuses to start if
# precompiled/ is missing).
#
# Pure builder: produces $SCRIPT_DIR/dist/jclaw.zip and exits.
# Operators unzip the resulting tarball wherever they want to install
# JClaw — `unzip -o dist/jclaw.zip -d /opt && cd /opt/jclaw && ./jclaw.sh start`.
do_dist() {
    cd "$SCRIPT_DIR"

    # Put pnpm on PATH so the play1 plugin's
    # playDist task (which probes `pnpm --version` via Gradle's
    # ExecOperations.exec) can find pnpm; only PATH crosses into Gradle.
    ensure_pnpm_on_path_for_gradle

    # Resolve and validate the pnpm pin (hard-fail on a missing pin) before
    # Gradle drives pnpm under the hood.
    validate_pnpm_pin

    # play dist (PlayDistTask) is self-contained: it runs playPrecompile
    # (via dependsOn — Gradle resolves deps natively in 1.13.x, PF-90) and
    # buildFrontendAndCopySpa (pnpm install + nuxi generate + copy to
    # public/spa/), then zips. We deliberately do NOT pre-run the backend
    # precompile or the SPA build here — playDist redoes both, so doing them
    # up front just built the whole thing twice.
    #
    # Disable the Gradle daemon for `play dist` only. The play1 plugin's
    # playDist task probes pnpm via ExecOperations.exec, which defaults to
    # the JVM's frozen-at-startup PATH — i.e. the daemon's environment. A
    # daemon started in an earlier shell (or in another concurrent Jenkins
    # job on the same agent) wouldn't have pnpm on PATH, so its pnpm
    # probe fails. -Dorg.gradle.daemon=false makes Gradle run in-process for
    # this single invocation; the in-process JVM inherits the calling shell's
    # PATH directly, so pnpm is visible.
    #
    # Why not `gradlew --stop`: --stop is global — it kills every daemon in
    # the user's daemon registry regardless of project or version, which on
    # a multi-executor Jenkins agent murders daemons used by concurrent
    # jobs. --no-daemon is targeted: it only affects this one invocation
    # and leaves other Gradle work untouched. Cost: ~5-10s extra cold-start
    # for play dist (acceptable; play dist isn't a hot-loop command).
    #
    # Why GRADLE_OPTS rather than `--no-daemon`: POSIX env-var
    # inheritance carries GRADLE_OPTS through cleanly. gradlew's launcher
    # appends GRADLE_OPTS to the JVM args (gradlew:242), so a -D system
    # property lands on Gradle's own properties parser.
    echo "==> Packaging application (play dist)..."
    GRADLE_OPTS="${GRADLE_OPTS:-} -Dorg.gradle.daemon=false" play dist

    # play dist (PlayDistTask) writes a developer-distribution zip to
    # dist/<rootProject.name>.zip = dist/jclaw.zip — stable name driven
    # by rootProject.name in settings.gradle.kts, inner prefix "jclaw/",
    # contents are the source tree filtered by .gitignore + .distignore
    # plus precompiled/ and public/spa/ (force-included even though
    # gitignored). Notably absent: framework jar, framework lib, Gradle-
    # resolved app deps, and the runtime `./play` launcher — operators
    # unzipping this artifact need a local Java 25 + Gradle + Play 1
    # fork install to assemble the runtime classpath. For self-contained
    # packaging without those external prereqs see the Dockerfile, which
    # uses `play bundle` (PlayBundleTask) to produce dist/jclaw-bundle.zip.
    local zip_file="$SCRIPT_DIR/dist/jclaw.zip"
    if [[ ! -f "$zip_file" ]]; then
        echo "Error: play dist did not create $zip_file"
        exit 1
    fi

    echo "==> Distribution ready at $zip_file"
}

do_bundle() {
    cd "$SCRIPT_DIR"

    # Same Gradle-needs-pnpm-on-PATH + pin plumbing as do_dist (see there
    # for the rationale). play bundle (PlayBundleTask) is self-contained too —
    # playPrecompile + buildFrontendAndCopySpa + dep/framework resolution + zip
    # in one task — so, like do_dist, we don't pre-run any of it here.
    ensure_pnpm_on_path_for_gradle
    validate_pnpm_pin

    # play bundle (PlayBundleTask) writes dist/<rootProject.name>-bundle.zip =
    # dist/jclaw-bundle.zip (inner prefix "jclaw/"). Unlike the dist zip it
    # bakes in the framework jar + lib, Gradle-resolved app deps, and a `./play`
    # launcher alongside precompiled/ + public/spa/, so the unzipped tree runs
    # on a Java 25 JRE alone — the same artifact the Dockerfile stages into its
    # image. Daemon disabled for the same pnpm-probe-PATH reason as do_dist.
    echo "==> Building self-contained bundle (play bundle)..."
    GRADLE_OPTS="${GRADLE_OPTS:-} -Dorg.gradle.daemon=false" play bundle

    local zip_file="$SCRIPT_DIR/dist/jclaw-bundle.zip"
    if [[ ! -f "$zip_file" ]]; then
        echo "Error: play bundle did not create $zip_file"
        exit 1
    fi

    echo "==> Bundle ready at $zip_file"
}

# ─── Production start/stop ───

# db.url's AUTO_SERVER makes the first JVM to open the database an H2 server, which H2 starts with -tcpAllowOthers:
# without a bind address it listens on every interface, the lock file's key its only gate. Every JVM this script
# starts on the database takes this flag, and the Dockerfile's CMD carries its own copy (JF-992).
H2_BIND_LOOPBACK="-Dh2.bindAddress=127.0.0.1"

# Repeats jvm.memory's flag: an upgrade keeps an edited conf, while this script is always replaced (JF-1095).
AWT_HEADLESS="-Djava.awt.headless=true"

# Repeats jvm.memory's flag for the same reason: Netty's native libraries go to data/native, which the fence hides from
# fenced commands, not to the temp folder the macOS fence leaves writable to them (JF-1474).
NETTY_NATIVE_DIR="-Dio.netty.native.workdir=data/native"
# brotli4j's own setting, which Netty's does not reach (JF-1475).
BROTLI_NATIVE_DIR="-Dcom.aayushatharva.brotli4j.native.workdir=data/native"
# Both look a library up by name before they extract it, so that lookup searches only the same folder (JF-1474).
NATIVE_LIBRARY_PATH="-Djava.library.path=data/native"
# Repeats jvm.memory's flags, which make Locale.ROOT the default locale, for the same reason (JF-1434).
ROOT_LOCALE=(-Duser.language= -Duser.script= -Duser.country= -Duser.variant=)

# Probe whether host:port accepts a TCP connection within ~2s. Returns 0
# when reachable, non-zero otherwise. Bash /dev/tcp + a watchdog kill is
# the most portable choice on the platforms we support — `timeout(1)` is
# missing from macOS base, and the `nc` flag set differs between BSD
# (macOS) and GNU (Linux).
probe_tcp_reachable() {
    local ip="$1" port="$2"
    ( exec 3<>"/dev/tcp/$ip/$port" ) 2>/dev/null &
    local pid=$!
    ( sleep 2 && kill -9 "$pid" 2>/dev/null ) >/dev/null 2>&1 &
    local watchdog=$!
    wait "$pid" 2>/dev/null
    local rc=$?
    kill "$watchdog" 2>/dev/null
    wait "$watchdog" 2>/dev/null
    return $rc
}

# Detect a stale H2 lock file from a prior crashed/abandoned run. H2's
# AUTO_SERVER=TRUE mode (set in db.url in conf/application.conf) writes
# the auto-server's IP and port into data/jclaw.lock.db. When the holder
# dies ungracefully (Docker container removed without a clean shutdown,
# host crash, JVM kill -9, OOM), the file persists with an unreachable
# address. Without this check, the next start hangs on the JDBC connect
# until OS-level timeout (often 60s+) before bailing without a useful
# diagnostic.
#
# Without this check, H2 itself probes the dead address: 16 connect retries
# inside a 2 s budget, twice, 3.4 s added to the boot check (JF-267).
#
# Behavior:
#   - No lock file                 → no-op (fresh start)
#   - Lock without a server= line  → no-op (nothing to probe; H2 judges it by age)
#   - server= reachable            → abort: a live holder owns the DB
#   - server= unreachable          → remove stale lock; continue starting
#
# The lock is a Java properties file: AUTO_SERVER writes method=file with a
# server= line, and the port is escaped as "host\:port", so the method is no
# guide and the backslash must go before the split.
check_stale_h2_lock_or_exit() {
    local lock_file="$SCRIPT_DIR/data/jclaw.lock.db"
    [[ -f "$lock_file" ]] || return 0

    local server
    # `|| true`: a lock without a server= line makes grep fail, and under set -e that would end the start.
    server=$(grep -iE "^server=" "$lock_file" 2>/dev/null | head -1 | cut -d= -f2- | tr -d '\r\\' || true)
    server="${server#tcp://}"
    if [[ -z "$server" || "$server" != *:* ]]; then
        return 0
    fi
    local ip="${server%:*}"
    local port="${server##*:}"

    if probe_tcp_reachable "$ip" "$port"; then
        echo "Error: another instance is already using this database at $ip:$port."
        echo "       Stop it before starting again ('$0 stop' or 'docker compose down')."
        echo "       (If you're sure no other instance exists, remove $lock_file manually.)"
        exit 1
    fi

    echo "==> Removed stale H2 lock pointing at $ip:$port"
    rm -f "$lock_file"
}

# Keep only the two newest OOM heap dumps under $1/data/heap-dumps: each is up to
# -Xmx, and an OOM that recurs after every restart would otherwise fill the disk.
# Names begin with the UTC start time, so glob order is age order. A dump holds
# every key and password JClaw had decrypted, and the main agent reads logs/, so
# one an earlier release left there moves to data/, which no agent reads
# (JF-1767). Twin of the function in docker-entrypoint.sh.
prune_heap_dumps() {
    local kept="$1/data/heap-dumps"
    mkdir -p "$kept" || true
    set -- "$1"/logs/heap-oom-*.hprof
    if [ -e "$1" ] && ! mv -f "$@" "$kept/"; then
        echo "Warning: could not move the memory dumps in logs/ to data/heap-dumps/. They hold JClaw's passwords and keys: move or delete them." >&2
    fi
    set -- "$kept"/heap-oom-*.hprof
    [ -e "$1" ] || return 0
    while [ "$#" -gt 2 ]; do
        rm -f "$1"
        shift
    done
}

# ─── The JDK's AOT cache (PF-185) ───
# `play start` and `play run` give the JVM the cache whenever its file exists, so keeping the cache
# on means training it when it is missing or no longer fits, and dropping one the JVM refused.

# A bundle's launcher keeps it in the bundle root; a start through Gradle keeps it under build/.
aot_cache_file() {
    if [[ "$(upgrade_install_kind)" == bundle ]]; then
        echo "$SCRIPT_DIR/app.aot"
    else
        echo "$SCRIPT_DIR/build/play/aot/app.aot"
    fi
}

# JCLAW_AOT_DIR keeps the cache elsewhere and links it into place: the Docker image puts it on the data volume.
aot_store_dir() {
    if [[ -n "${JCLAW_AOT_DIR:-}" ]]; then
        echo "$JCLAW_AOT_DIR"
    else
        dirname "$(aot_cache_file)"
    fi
}

aot_java_version() {
    java -XshowSettings:properties -version 2>&1 | awk -F' = ' '$1 ~ /java\.version$/ { print $2; exit }' || true
}

# JDK-8377932: before 25.0.4, 26.0.2 and 27 the JVM keeps serving classes from a cache whose jars changed.
aot_jdk_has_fix() {
    local version major minor patch rest
    version=$(aot_java_version)
    [[ -n "$version" ]] || return 1
    IFS=. read -r major minor patch rest <<< "$version"
    major=${major%%[!0-9]*}
    minor=${minor%%[!0-9]*}
    patch=${patch%%[!0-9]*}
    major=${major:-0}
    minor=${minor:-0}
    patch=${patch:-0}
    if (( major >= 27 )); then return 0; fi
    if (( major == 26 )) && (( minor > 0 || patch >= 2 )); then return 0; fi
    if (( major == 25 )) && (( minor > 0 || patch >= 4 )); then return 0; fi
    return 1
}

# What the JVM checks a cache against: its own build, the launch options and the jars it loads.
aot_fingerprint() {
    # A container's JVM echoes JAVA_TOOL_OPTIONS, per-start file names included; the options are counted below.
    java -version 2>&1 | grep -v '^Picked up ' || true
    # Per-start file names, logging and ports change nothing the cache holds.
    # shellcheck disable=SC2086
    printf '%s\n' "$@" ${JAVA_TOOL_OPTIONS:-} \
        | grep -v -E '^-XX:(HeapDumpPath|ErrorFile)=|^-Xlog:|^--https?\.port=|^-Dhttps?\.port=' || true
    grep -E '^jvm\.memory' "$SCRIPT_DIR/conf/application.conf" 2>/dev/null || true
    if [[ "$(upgrade_install_kind)" == bundle ]]; then
        find "$SCRIPT_DIR/lib" "$SCRIPT_DIR/framework" -name '*.jar' -exec ls -ln {} + 2>/dev/null \
            | awk '{ print $5, $NF }' | sed "s|$SCRIPT_DIR/||" | sort || true
    else
        (cd "$SCRIPT_DIR" && cksum build.gradle.kts settings.gradle.kts gradle.lockfile .play-version 2>/dev/null) || true
    fi
}

# The first port from $1 up that nothing answers on.
aot_spare_port() {
    local port=$1
    while port_answers "$port"; do
        port=$((port + 1))
    done
    echo "$port"
}

# Settings > Maintenance > Restart reads this line back as what the last start did with the cache.
aot_status() {
    mkdir -p "$SCRIPT_DIR/data" 2>/dev/null || true
    printf '%s\n' "$1" > "$SCRIPT_DIR/data/aot-cache.status" 2>/dev/null || true
    echo "    AOT cache: $1"
}

# Before a production start: train the cache when it is missing or no longer fits. A failed
# training run never stops the start, which then runs without a cache. The arguments are the start's.
aot_prepare() {
    local cache store stamp want reason
    cache=$(aot_cache_file)
    store=$(aot_store_dir)
    stamp="$store/app.aot.fingerprint"
    if [[ "${JCLAW_AOT:-on}" == off ]]; then
        rm -f "$cache" "$store/app.aot" "$stamp"
        aot_status "off (JCLAW_AOT=off)"
        return 0
    fi
    # The switch Settings > Maintenance > Restart writes.
    if [[ -f "$SCRIPT_DIR/data/aot-cache.off" ]]; then
        rm -f "$cache" "$store/app.aot" "$stamp"
        aot_status "off (switched off in Settings)"
        return 0
    fi
    # The JVM writes the cache as it exits normally, and a JVM on Windows can only be ended at once.
    if [[ "$IS_WINDOWS" == 1 ]]; then
        aot_status "off: not available on Windows"
        return 0
    fi
    if ! aot_jdk_has_fix; then
        rm -f "$cache" "$store/app.aot" "$stamp"
        aot_status "off: needs Java 25.0.4, 26.0.2 or 27, and this is $(aot_java_version) (JDK-8377932)"
        return 0
    fi
    # Only a checksum is kept: the options can carry an operator's credentials, an exporter header say.
    want=$(aot_fingerprint "$@" | cksum)
    if [[ -n "${JCLAW_AOT_DIR:-}" && -f "$store/app.aot" ]]; then
        ln -sf "$store/app.aot" "$cache"
    fi
    if [[ -f "$cache" && -f "$stamp" && "$(cat "$stamp" 2>/dev/null || true)" == "$want" ]]; then
        aot_status "up to date"
        return 0
    fi
    if [[ -f "$cache" ]]; then
        reason="the JDK, the JVM options or the libraries changed"
    else
        reason="there is none yet"
    fi
    rm -f "$stamp"
    mkdir -p "$SCRIPT_DIR/logs" "$store"
    # The training run answers on spare ports, so nothing that reaches JClaw's own ports (a browser,
    # the Restart page's reconnect poll, Funnel traffic, a health check) talks to a JVM about to stop.
    local http_spare https_spare arg named_http=false
    local train_args=()
    # Through variables: bash 3.2 keeps the backslash of an escaped / in a replacement.
    local server_gc_log="file=logs/gc.log" training_gc_log="file=logs/aot-gen-gc.log"
    http_spare=$(aot_spare_port $((BACKEND_PORT + 1000)))
    https_spare=$(aot_spare_port $((http_spare + 1)))
    for arg in "$@"; do
        case "$arg" in
            --http.port=*) train_args+=("--http.port=$http_spare"); named_http=true ;;
            --https.port=-1|-Dhttps.port=-1) train_args+=("$arg") ;;
            --https.port=*) train_args+=("--https.port=$https_spare") ;;
            -Dhttps.port=*) train_args+=("-Dhttps.port=$https_spare") ;;
            # Each JVM start rotates the GC log it writes, so a training run writing the server's
            # would spend one of its five files on a run of seconds (JF-1511).
            -Xlog:*file=logs/gc.log*) train_args+=("${arg/$server_gc_log/$training_gc_log}") ;;
            *) train_args+=("$arg") ;;
        esac
    done
    [[ "$named_http" == true ]] || train_args+=("--http.port=$http_spare")
    restart_phase aot "Rebuilding the startup cache" "rebuilding the startup cache failed"
    echo "==> Training the AOT cache (${reason}): one full start and stop on port ${http_spare}..."
    if play aot-gen --%prod "${train_args[@]}" > "$SCRIPT_DIR/logs/aot-gen.log" 2>&1; then
        if [[ -n "${JCLAW_AOT_DIR:-}" ]]; then
            mv -f "$cache" "$store/app.aot"
            ln -sf "$store/app.aot" "$cache"
        fi
        printf '%s\n' "$want" > "$stamp"
        aot_status "trained ($(du -h "$store/app.aot" 2>/dev/null | cut -f1 || true))"
    else
        rm -f "$cache" "$store/app.aot"
        aot_status "training failed, so this start runs without one (logs/aot-gen.log)"
        tail -5 "$SCRIPT_DIR/logs/aot-gen.log" 2>/dev/null | sed 's/^/      /' || true
    fi
    return 0
}

# Bytes in logs/system.out; empty when a fresh install has none yet. The stderr redirect comes first because
# the shell reports a failed `<` itself, past a `2>/dev/null` written after it, into the installer's output.
system_out_size() {
    wc -c 2>/dev/null < "$SCRIPT_DIR/logs/system.out" | tr -d ' ' || true
}

# What one start wrote to logs/system.out; $1 is the file's size before it. Play appends to the file at every
# start, so reading all of it let one old refusal drop every later start's freshly trained cache (JF-194).
system_out_since() {
    local from="${1:-0}" size
    size=$(system_out_size)
    # Shorter than the mark means rotated or truncated, so all of it is this start's.
    (( ${size:-0} >= from )) || from=0
    tail -c +"$((from + 1))" "$SCRIPT_DIR/logs/system.out" 2>/dev/null || true
}

# After a production start. A refused cache costs only time, but it would be refused at every start:
# drop it, so the next start trains a new one. The JVM reports a refusal at the error level. $1 is
# system.out's size before this start.
aot_check_used() {
    local cache store fresh
    cache=$(aot_cache_file)
    store=$(aot_store_dir)
    [[ -f "$cache" ]] || return 0
    fresh=$(system_out_since "${1:-0}")
    if grep -q -E '\[error *\]\[aot' <<<"$fresh"; then
        rm -f "$cache" "$store/app.aot" "$store/app.aot.fingerprint"
        aot_status "refused by the JVM (logs/system.out); the next start trains a new one"
    else
        aot_status "in use"
    fi
}

# Settings > Maintenance > Java runtime reads this line back as what the last start did with a staged runtime.
jre_status() {
    mkdir -p "$SCRIPT_DIR/data" 2>/dev/null || true
    printf '%s\n' "$1" > "$SCRIPT_DIR/data/java-runtime.status" 2>/dev/null || true
    echo "    Java runtime: $1"
}

# Adds vendor $1, once, to the vendors whose Java did not start on this system, as install.sh does: Settings
# offers no switch to one (JavaRuntimeService.UNRUNNABLE_FILE).
jre_record_unrunnable() {
    local file="$SCRIPT_DIR/data/java-runtime.unrunnable"
    mkdir -p "$SCRIPT_DIR/data" 2>/dev/null || true
    grep -qx "$1" "$file" 2>/dev/null || printf '%s\n' "$1" >> "$file" 2>/dev/null || true
}

# Drops trailing .0 parts, so the catalog's 25.0.0 matches the "25" that Java reports for it.
jre_version_norm() {
    local v="$1"
    while [[ "$v" == *.0 ]]; do v="${v%.0}"; done
    printf '%s\n' "$v"
}

# The version "$@" -version reports, normalised; empty when it does not run.
jre_reported_version() {
    local v
    v=$("$@" -version 2>&1 | sed -n 's/.*version "\([^"]*\)".*/\1/p' | head -1 || true)
    jre_version_norm "$v"
}

# The Zulu build "$@" -version reports, as Azul's catalog numbers it (Zulu25.38+107-CA is 25.38.107); empty for another vendor's Java.
jre_reported_build() {
    "$@" -version 2>&1 | sed -n 's/.* Zulu\([0-9][0-9.]*\)+\([0-9][0-9.]*\).*/\1.\2/p' | head -1 || true
}

# The vendor "$@" -version names, as a staged manifest's vendor line does: "OpenJDK Runtime Environment
# Zulu25.38+201-CA" or "... Temurin-25.0.5.1+2". Empty for a vendor JClaw never installs, or a Java that does not run.
jre_reported_vendor() {
    local out
    out=$("$@" -version 2>&1 || true)
    case "$out" in
        *"Runtime Environment Zulu"*) echo Zulu ;;
        *"Runtime Environment Temurin"*) echo Temurin ;;
    esac
    return 0
}

# What unpacks a zip here: unzip, else Windows' own tar.exe (bsdtar reads zip; the GNU tar Git Bash ships does not).
jre_zip_tool() {
    local tar_exe
    if command -v unzip >/dev/null 2>&1; then
        echo unzip
    elif [[ "$IS_WINDOWS" == 1 && -n "${SYSTEMROOT:-}" ]]; then
        tar_exe="$(cygpath -u "$SYSTEMROOT" 2>/dev/null || true)/System32/tar.exe"
        if [[ -x "$tar_exe" ]]; then echo "$tar_exe"; fi
    fi
    return 0
}

# The major of every built-in runtime: install.sh's MIN_JAVA, install.ps1's $MinJava, JavaRuntimeService.MANAGED_MAJOR.
JRE_MAJOR=25

# Installs data/jre.staged into $1/jre and prints what it did, or prints why not and returns 1 having
# touched nothing but $1/jre.new, or 2 when the staged Java cannot run on this system at all. Every check
# runs before the first rename. With no $1/jre yet, the start runs on the host's Java, and the staging is
# the switch from it that Settings offers.
jre_install_staged() {
    local home="$1" staged="$SCRIPT_DIR/data/jre.staged" version sha archive build vendor old_vendor="" old_java current was kept got tool javas new_java mods host=""
    local version_re='^[0-9]+(\.[0-9]+)*$' sha_re='^[0-9a-f]{64}$' archive_re='^[A-Za-z0-9][A-Za-z0-9._-]*\.(tar\.gz|zip)$'
    old_java=$(jre_javas_in "$home/jre" | head -1)
    current=""
    if [[ -n "$old_java" ]]; then current=$(jre_reported_version "$old_java"); fi
    kept="kept the current Java"
    if [[ -n "$current" ]]; then kept="kept Java ${current}"; fi
    # The java the launcher runs, as Play picks it: JAVA_HOME's, else the PATH's.
    if [[ -z "$old_java" ]]; then
        if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]]; then
            host=$(jre_reported_version "$JAVA_HOME/bin/java")
        elif command -v java >/dev/null 2>&1; then
            host=$(jre_reported_version java)
        fi
        kept="kept the host's Java${host:+ ${host}}"
    fi

    version=$(sed -n 's/^version=//p' "$staged/manifest" | head -1)
    sha=$(sed -n 's/^sha256=//p' "$staged/manifest" | head -1)
    archive=$(sed -n 's/^archive=//p' "$staged/manifest" | head -1)
    # A manifest an earlier release staged names no build or vendor, and installs on its version alone.
    build=$(sed -n 's/^build=//p' "$staged/manifest" | head -1)
    vendor=$(sed -n 's/^vendor=//p' "$staged/manifest" | head -1)
    if [[ ! "$version" =~ $version_re || ! "$sha" =~ $sha_re || ! "$archive" =~ $archive_re ]] \
        || [[ -n "$build" && ! "$build" =~ $version_re ]] \
        || [[ -n "$vendor" && "$vendor" != Zulu && "$vendor" != Temurin ]]; then
        echo "${kept}: the staged runtime's manifest is malformed"; return 1
    fi
    if [[ -z "$old_java" && -e "$home/jre" ]]; then
        echo "${kept}: $home/jre holds no Java; move it away to install Java ${version}"; return 1
    elif [[ -z "$old_java" ]]; then
        if [[ "${version%%.*}" != "$JRE_MAJOR" ]]; then
            echo "${kept}: Java ${version} is not the Java ${JRE_MAJOR} JClaw installs"; return 1
        fi
    elif [[ -z "$current" ]]; then
        echo "${kept}: $old_java does not report its version"; return 1
    elif [[ "${version%%.*}" != "${current%%.*}" ]]; then
        echo "${kept}: Java ${version} is not a patch of the Java it runs on"; return 1
    fi
    got=$(sha256_file "$staged/$archive" || true)
    if [[ -z "$got" ]]; then
        echo "${kept}: there is no shasum or sha256sum to verify Java ${version} with"; return 1
    fi
    if [[ "$got" != "$sha" ]]; then
        echo "${kept}: Java ${version} failed its SHA-256 check"; return 1
    fi

    rm -rf "$home/jre.new"
    if ! mkdir -p "$home/jre.new"; then
        echo "${kept}: could not create $home/jre.new"; return 1
    fi
    case "$archive" in
        *.zip)
            tool=$(jre_zip_tool)
            if [[ -z "$tool" ]]; then
                echo "${kept}: there is no unzip or tar.exe to unpack Java ${version} with"; return 1
            elif [[ "$tool" == unzip ]]; then
                unzip -q "$staged/$archive" -d "$home/jre.new" >/dev/null 2>&1 || tool=""
            else
                "$tool" -xf "$(native_path "$staged/$archive")" -C "$(native_path "$home/jre.new")" >/dev/null 2>&1 || tool=""
            fi
            ;;
        *)
            tool=tar
            tar -xzf "$staged/$archive" -C "$home/jre.new" >/dev/null 2>&1 || tool=""
            ;;
    esac
    if [[ -z "$tool" ]]; then
        echo "${kept}: Java ${version} could not be unpacked"; return 1
    fi
    # Exactly one: jre_javas_in's first match is the java every later start runs.
    javas=$(jre_javas_in "$home/jre.new")
    new_java=$(printf '%s\n' "$javas" | head -1)
    if [[ -z "$new_java" || "$(printf '%s\n' "$javas" | grep -c . || true)" != 1 ]]; then
        echo "${kept}: Java ${version} did not unpack to exactly one bin/java"; return 1
    fi
    # With the modules the start passes, as check_java_modules would.
    mods=$(conf_jvm_modules)
    # shellcheck disable=SC2086
    got=$(jre_reported_version "$new_java" $mods)
    if [[ "$got" != "$(jre_version_norm "$version")" ]]; then
        # Without the modules, so a Java that lacks one is not taken for one built for another C library or CPU.
        if [[ -z "$got" ]] && ! "$new_java" -version >/dev/null 2>&1; then
            echo "${kept}: ${vendor:-Java} ${version} cannot run on this system ($(uname -s) $(uname -m))"; return 2
        fi
        echo "${kept}: Java ${version} reported ${got:-no version} when it ran"; return 1
    fi
    if [[ -n "$vendor" ]]; then
        # shellcheck disable=SC2086
        got=$(jre_reported_vendor "$new_java" $mods)
        if [[ "$got" != "$vendor" ]]; then
            echo "${kept}: ${vendor} ${version} reported ${got:-another vendor} when it ran"; return 1
        fi
    fi
    if [[ -n "$build" ]]; then
        # shellcheck disable=SC2086
        got=$(jre_reported_build "$new_java" $mods)
        if [[ "$(jre_version_norm "$got")" != "$(jre_version_norm "$build")" ]]; then
            echo "${kept}: Zulu ${build} reported ${got:+Zulu }${got:-no Zulu build} when it ran"; return 1
        fi
    fi
    # A respin keeps the Java version, so only the builds tell the two apart.
    was=""
    if [[ -n "$build" && "$current" == "$(jre_version_norm "$version")" ]]; then was=$(jre_reported_build "$old_java"); fi
    if [[ -n "$old_java" && -n "$vendor" ]]; then old_vendor=$(jre_reported_vendor "$old_java"); fi

    if [[ -n "$old_java" ]]; then
        rm -rf "$home/jre.previous"
        # mv into an existing directory would nest the runtime inside it.
        if [[ -e "$home/jre.previous" ]] || ! mv "$home/jre" "$home/jre.previous"; then
            echo "${kept}: could not move $home/jre aside to jre.previous"; return 1
        fi
    fi
    if ! mv "$home/jre.new" "$home/jre"; then
        if [[ -n "$old_java" ]]; then mv "$home/jre.previous" "$home/jre" 2>/dev/null || true; fi
        echo "${kept}: could not move Java ${version} into $home/jre"; return 1
    fi
    if [[ -n "$old_vendor" && "$old_vendor" != "$vendor" ]]; then
        echo "switched ${old_vendor} ${current} → ${vendor} ${version}"
    elif [[ -n "$was" ]]; then
        echo "upgraded Zulu ${was} → Zulu ${build} (Java ${current})"
    elif [[ -n "$old_java" ]]; then
        echo "upgraded ${current} → ${version}"
    elif [[ -n "$host" ]]; then
        echo "switched from the host's Java ${host} to ${vendor:-Java} ${version} at $home/jre"
    else
        echo "switched to ${vendor:-Java} ${version} at $home/jre"
    fi
}

# Writes $1, "inside" or "beside", to .jclaw-java, and fails without a word where the install cannot be written.
jre_mark() {
    { printf '%s\n' "$1" > "$REAL_DIR/.jclaw-java"; } 2>/dev/null
}

# Whether an earlier release has run here, so the jre/ in $1, the folder above the install, can be the Java it kept there: it
# left a database, and this release has not run on it since (OwnFoldersJob writes that file), or its upgrade starts this
# release and runs on that Java already. A container's Java comes with its image, whose database is on a volume.
earlier_release_ran() {
    if is_container; then return 1; fi
    if [[ -f "$SCRIPT_DIR/data/jclaw.mv.db" && ! -e "$SCRIPT_DIR/data/java-runtime.started" ]]; then return 0; fi
    local jre home
    jre="$(cd "$1/jre" 2>/dev/null && pwd -P || true)"
    home="$(cd "${JAVA_HOME:-/}" 2>/dev/null && pwd -P || true)"
    [[ -n "$jre" && "$home" == "$jre"/* ]]
}

# Brings in the Java a release up to v1.1.22 kept beside the install, and a download it left waiting there, at the first
# start of a release that keeps both inside. No later start takes anything from there, unless this one could not copy the
# Java: the next then tries again, and until it does the fence keeps that Java read-only (JavaRuntimeService.besideInstall).
# So the file says "beside" only while JClaw runs from there.
bring_jre_in() {
    local staged="$SCRIPT_DIR/data/jre.staged" parent beside word=""
    parent="$(jre_parent)"
    if [[ -z "$parent" ]]; then return 0; fi
    beside="$(cd "$REAL_DIR/.." && pwd)"
    if [[ "$parent" == "$REAL_DIR" ]]; then
        if [[ -f "$REAL_DIR/.jclaw-java" ]]; then read -r word < "$REAL_DIR/.jclaw-java" || true; fi
        if [[ -f "$REAL_DIR/.jclaw-java" || -d "$REAL_DIR/jre" ]] || ! earlier_release_ran "$beside"; then
            [[ "$word" == inside ]] || jre_mark inside || true
            jre_beside_note
            return 0
        fi
        # Before anything is taken: a start that cannot say it was the first would leave the next to take what is there by then.
        if ! jre_mark beside; then
            jre_beside_note
            return 0
        fi
        # Copies: a command still running may hold the files open or by another name, and a rollback of the upgrade starts the
        # earlier release on them again. A link would leave the download where such a command can change it.
        if [[ ! -L "$beside/jre.staged" && -f "$beside/jre.staged/manifest" && ! -e "$staged" ]]; then
            mkdir -p "$SCRIPT_DIR/data" 2>/dev/null || true
            cp -Rp "$beside/jre.staged" "$staged" 2>/dev/null || rm -rf "$staged" || true
            rm -rf "$beside/jre.staged" 2>/dev/null || true
        fi
    fi
    if [[ -z "$(jre_javas_in "$beside/jre" | head -1)" ]]; then
        jre_mark inside || true
        return 0
    fi
    echo "==> Copying JClaw's Java from $beside/jre to $REAL_DIR/jre..."
    rm -rf "$REAL_DIR/jre.new" || true
    if { cp -Rp "$beside/jre" "$REAL_DIR/jre.new" && mv "$REAL_DIR/jre.new" "$REAL_DIR/jre"; } 2>/dev/null; then
        jre_mark inside || true
    else
        rm -rf "$REAL_DIR/jre.new" || true
        echo "    Java runtime: could not copy it, so JClaw runs on $beside/jre and tries again at the next start."
    fi
    use_bundled_jre
}

# The runtime Settings or the daily patch check staged in data/jre.staged/ replaces jre/,
# here because no JVM of this install runs yet. A staged runtime that fails is dropped and the start carries
# on with the current one; either way the outcome goes to data/java-runtime.status.
apply_staged_jre() {
    local home="$REAL_DIR" staged="$SCRIPT_DIR/data/jre.staged" outcome version vendor rc version_re='^[0-9]+(\.[0-9]+)*$'
    [[ -n "$(jre_parent)" ]] || return 0
    # The JVM writes the manifest last, so a download it never finished is never picked up. The status
    # line describes only the start that installed or refused a runtime, so a start with none clears it.
    if [[ ! -f "$staged/manifest" ]]; then
        rm -f "$SCRIPT_DIR/data/java-runtime.status" || true
        return 0
    fi
    echo "==> Installing the downloaded Java runtime..."
    version=$(sed -n 's/^version=//p' "$staged/manifest" | head -1)
    [[ "$version" =~ $version_re ]] || version=""
    restart_phase java "Installing Java${version:+ $version}" "installing Java failed"
    if outcome=$(jre_install_staged "$home"); then
        rm -rf "$staged" || true
        jre_mark inside || true
        jre_status "$outcome"
        use_bundled_jre
    else
        rc=$?
        if [[ "$rc" == 2 ]]; then
            # A manifest an earlier release staged names no vendor, so there is none to record.
            vendor=$(sed -n 's/^vendor=//p' "$staged/manifest" | head -1)
            if [[ -n "$vendor" ]]; then jre_record_unrunnable "$vendor"; fi
        fi
        rm -rf "$home/jre.new" "$staged" || true
        jre_status "$outcome"
    fi
    return 0
}

# ─── Restart progress (Settings > Maintenance) ───
# A production `restart` records its phases in logs/restart-status.json, and while no JVM serves the
# browser utils.RestartNarrator answers the panels' progress route from it on the instance's ports.
# Outside a restart RESTART_STATUS_FILE is empty and every function here does nothing.
RESTART_STATUS_FILE=""
RESTART_STARTED=0
RESTART_DONE=""
RESTART_PHASE_ID=""
RESTART_PHASE_LABEL=""
RESTART_PHASE_START=0
RESTART_PHASE_FAILS=""
RESTART_FAIL_REASON=""
NARRATOR_JOB=""
NARRATOR_PID_FILE="$SCRIPT_DIR/logs/restart-narrator.pid"
FUNNEL_RESET_NOTE=""
TAILSCALE_MAC_APP="/Applications/Tailscale.app/Contents/MacOS/Tailscale"

# Rewrites the status file whole through a temp file, as upgrade_status does, so a reader never sees half of one.
restart_status() {
    local state="$1" reason="${2:-}" finished=0 phases="${RESTART_DONE:-}" dq='"' sq="'" bs='\' sl='/'
    [[ -n "${RESTART_STATUS_FILE:-}" ]] || return 0
    [[ "$state" == running ]] || finished=$(date +%s)
    # Through variables: bash 3.2 keeps the backslash of an escaped replacement, which JSON refuses.
    reason="${reason//"$bs"/$sl}"
    reason="${reason//"$dq"/$sq}"
    if [[ -n "${RESTART_PHASE_ID:-}" ]]; then
        phases="${phases:+$phases,}{\"id\":\"$RESTART_PHASE_ID\",\"label\":\"$RESTART_PHASE_LABEL\",\"start\":$RESTART_PHASE_START,\"end\":0}"
    fi
    printf '{"startedAt":%s,"state":"%s","reason":"%s","finishedAt":%s,"phases":[%s]}\n' \
        "$RESTART_STARTED" "$state" "$reason" "$finished" "$phases" \
        >"$RESTART_STATUS_FILE.tmp" 2>/dev/null || return 0
    mv -f "$RESTART_STATUS_FILE.tmp" "$RESTART_STATUS_FILE" 2>/dev/null || true
}

# Ends the phase under way, at $1 (epoch seconds).
restart_phase_end() {
    [[ -n "${RESTART_PHASE_ID:-}" ]] || return 0
    RESTART_DONE="${RESTART_DONE:+$RESTART_DONE,}{\"id\":\"$RESTART_PHASE_ID\",\"label\":\"$RESTART_PHASE_LABEL\",\"start\":$RESTART_PHASE_START,\"end\":$1}"
    RESTART_PHASE_ID=""
}

# restart_phase ID LABEL FAILS: the panels show LABEL until the next phase begins, and FAILS completes
# "The restart failed: ..." should the restart stop inside it.
restart_phase() {
    local now
    [[ -n "${RESTART_STATUS_FILE:-}" ]] || return 0
    now=$(date +%s)
    restart_phase_end "$now"
    RESTART_PHASE_ID="$1"
    RESTART_PHASE_LABEL="$2"
    RESTART_PHASE_FAILS="$3"
    RESTART_PHASE_START="$now"
    restart_status running
}

# restart_skip ID LABEL: a build a source checkout did not need, so the report tells it from one that never ran.
restart_skip() {
    local now
    [[ -n "${RESTART_STATUS_FILE:-}" ]] || return 0
    now=$(date +%s)
    restart_phase_end "$now"
    RESTART_PHASE_FAILS="JClaw did not start"
    RESTART_DONE="${RESTART_DONE:+$RESTART_DONE,}{\"id\":\"$1\",\"label\":\"$2\",\"start\":$now,\"end\":$now,\"skipped\":true}"
    restart_status running
}

restart_begin() {
    mkdir -p "$SCRIPT_DIR/logs"
    RESTART_STATUS_FILE="$SCRIPT_DIR/logs/restart-status.json"
    RESTART_STARTED=$(date +%s)
    RESTART_DONE=""
    trap restart_on_exit EXIT
    narrator_reap_stale
    restart_phase stop "Stopping JClaw" "JClaw did not stop"
}

restart_finish() {
    restart_phase_end "$(date +%s)"
    restart_status "done"
}

# A restart that dies leaves its failure for the panels, with a narrator to serve it while no JVM does.
restart_on_exit() {
    local code=$? reason
    [[ -n "${RESTART_STATUS_FILE:-}" ]] || return 0
    if [[ "$code" != 0 ]]; then
        funnel_reset_kept
        reason="${RESTART_FAIL_REASON:-${RESTART_PHASE_FAILS:-the restart stopped early}}"
        restart_status failed "${reason}${FUNNEL_RESET_NOTE:+; $FUNNEL_RESET_NOTE}"
        narrator_start || true
    else
        narrator_stop || true
    fi
}

# The JVM a restart stops leaves the Tailscale Funnel on, forwarding to the narrator, and records that in
# data/ (JF-269, the path TailscaleFunnel.keptFile names) for the next boot to take over. With no JVM of this
# install left to do that, the funnel would keep publishing a stopped install, so it is reset here. Never while
# WireGuard is this install's public address (JF-800, the marker WireGuardAccess.markerFile names): a reset
# clears every funnel on the machine.
funnel_reset_kept() {
    local kept="$SCRIPT_DIR/data/tailscale-funnel.kept" pid bin
    FUNNEL_RESET_NOTE=""
    [[ -f "$kept" ]] || return 0
    if [[ -f "$SCRIPT_DIR/data/wireguard.on" ]]; then return 0; fi
    pid=$(cat "$SCRIPT_DIR/server.pid" 2>/dev/null || true)
    if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then return 0; fi
    bin=$(command -v tailscale 2>/dev/null || true)
    if [[ -z "$bin" && -x "$TAILSCALE_MAC_APP" ]]; then bin="$TAILSCALE_MAC_APP"; fi
    if [[ -n "$bin" ]] && "$bin" funnel reset >/dev/null 2>&1; then
        rm -f "$kept"
        FUNNEL_RESET_NOTE="the Tailscale Funnel was switched off"
        echo "==> Switched the Tailscale Funnel off, as JClaw is not running"
    else
        FUNNEL_RESET_NOTE="the Tailscale Funnel could not be switched off"
        echo "Warning: JClaw is not running, but the Tailscale Funnel could not be switched off."
        echo "         Run 'tailscale funnel reset' to stop publishing this machine."
    fi
}

narrator_running() {
    [[ -n "${NARRATOR_JOB:-}" ]] && kill -0 "$NARRATOR_JOB" 2>/dev/null
}

# True once the narrator holds the HTTP port: it writes "bound" under its pid when it does.
narrator_bound() {
    narrator_running && grep -qx bound "$NARRATOR_PID_FILE" 2>/dev/null
}

# What the narrator outlives only to serve a failure. Under Git Bash $$ is an MSYS pid, which a native java cannot see.
restart_shell_pid() {
    if [[ "$IS_WINDOWS" == 1 && -r "/proc/$$/winpid" ]]; then
        cat "/proc/$$/winpid"
    else
        echo "$$"
    fi
}

# Serves the panels' progress route while no JVM does. It never holds the restart up: with no java, no
# compiled narrator or no secret it does not start, and the panels count instead.
narrator_start() {
    local classes var secret
    local https_args=()
    [[ -n "${RESTART_STATUS_FILE:-}" ]] || return 0
    if narrator_running; then return 0; fi
    command -v java >/dev/null 2>&1 || return 0
    classes=$(installed_classes)
    if [[ ! -e "$classes" ]] || [[ -d "$classes" && ! -f "$classes/utils/RestartNarrator.class" ]]; then
        return 0
    fi
    var=$(secret_var_name)
    secret="${!var:-}"
    if [[ -z "$secret" && -f "$SCRIPT_DIR/certs/.env" ]]; then
        secret=$(env_file_value "$SCRIPT_DIR/certs/.env" "$var")
    fi
    [[ -n "$secret" ]] || return 0
    # The port and the PEM files do_start_prod gives the JVM.
    if certs_valid; then
        https_args=(--https 9443 --cert "$(native_path "$SCRIPT_DIR/certs/host.cert")" --key "$(native_path "$SCRIPT_DIR/certs/host.key")")
    fi
    rm -f "$NARRATOR_PID_FILE"
    # To the log rather than this shell's stdout: a narrator serving a failure outlives the shell, and would hold its pipe open.
    JCLAW_NARRATOR_SECRET="$secret" java -cp "$(native_path "$classes")" utils.RestartNarrator \
        --status "$(native_path "$RESTART_STATUS_FILE")" --pid-file "$(native_path "$NARRATOR_PID_FILE")" \
        --parent "$(restart_shell_pid)" --now "$(date +%s)" --http "$BACKEND_PORT" \
        ${https_args[@]+"${https_args[@]}"} </dev/null >>"$SCRIPT_DIR/logs/restart.log" 2>&1 &
    NARRATOR_JOB=$!
    # Out of the job table, so stopping it prints no "Terminated" line with the command that started it.
    disown "$NARRATOR_JOB" 2>/dev/null || true
}

# Before the JVM binds. A narrator that has exited holds no port, so this fails only when something else
# answers on the HTTP port.
narrator_stop() {
    local pid waited=0
    [[ -n "${NARRATOR_JOB:-}" ]] || return 0
    if kill -0 "$NARRATOR_JOB" 2>/dev/null; then
        # taskkill needs the Windows pid, which the narrator writes as it starts.
        while [[ "$IS_WINDOWS" == 1 && ! -s "$NARRATOR_PID_FILE" ]] && kill -0 "$NARRATOR_JOB" 2>/dev/null && (( waited < 50 )); do
            sleep 0.1
            waited=$((waited + 1))
        done
        waited=0
        pid=$(sed -n 1p "$NARRATOR_PID_FILE" 2>/dev/null || true)
        if [[ "$IS_WINDOWS" == 1 && -n "$pid" ]] && command -v taskkill >/dev/null 2>&1; then
            # At once, as the JVM is ended there. The doubled slashes stop MSYS rewriting /PID and /F into paths.
            taskkill //PID "$pid" //F >/dev/null 2>&1 || true
        else
            kill "$NARRATOR_JOB" 2>/dev/null || true
        fi
        while kill -0 "$NARRATOR_JOB" 2>/dev/null && (( waited < 50 )); do
            sleep 0.1
            waited=$((waited + 1))
        done
        if kill -0 "$NARRATOR_JOB" 2>/dev/null; then kill -9 "$NARRATOR_JOB" 2>/dev/null || true; fi
    fi
    NARRATOR_JOB=""
    rm -f "$NARRATOR_PID_FILE"
    wait_for_port_free "$BACKEND_PORT" 10
}

# True when pid $1 is a narrator, by its command line, so a reused pid is never killed.
narrator_is() {
    if [[ "$IS_WINDOWS" == 1 ]]; then
        powershell.exe -NoProfile -NonInteractive -Command \
            "(Get-CimInstance Win32_Process -Filter 'ProcessId=$1').CommandLine" 2>/dev/null | grep -q 'utils\.RestartNarrator'
    else
        ps -o command= -p "$1" 2>/dev/null | grep -q 'utils\.RestartNarrator'
    fi
}

# A failed restart leaves its narrator serving for a few minutes; a start that follows takes the port back.
narrator_reap_stale() {
    local pid waited=0
    [[ -z "${NARRATOR_JOB:-}" && -f "$NARRATOR_PID_FILE" ]] || return 0
    pid=$(sed -n 1p "$NARRATOR_PID_FILE" 2>/dev/null || true)
    if [[ -n "$pid" && -z "${pid//[0-9]/}" ]] && narrator_is "$pid"; then
        echo "==> Stopping the restart progress server a failed restart left running (pid: $pid)"
        if [[ "$IS_WINDOWS" == 1 ]]; then
            taskkill //PID "$pid" //F >/dev/null 2>&1 || true
            while narrator_is "$pid" && (( waited < 50 )); do
                sleep 0.1
                waited=$((waited + 1))
            done
        else
            kill "$pid" 2>/dev/null || true
            # By its pid, not narrator_is: Linux reads an exiting process's command line as empty before it has gone.
            while kill -0 "$pid" 2>/dev/null && (( waited < 50 )); do
                sleep 0.1
                waited=$((waited + 1))
            done
        fi
    fi
    rm -f "$NARRATOR_PID_FILE"
}

# Started before the old JVM stops, the narrator binds the moment that JVM lets go of the port. On Windows a
# staged Java holds it back until the Java is installed, since a running java.exe keeps jre/ from being renamed.
restart_narrate() {
    [[ -n "${RESTART_STATUS_FILE:-}" && -z "${NARRATOR_JOB:-}" ]] || return 0
    if [[ "$IS_WINDOWS" == 1 && -f "$SCRIPT_DIR/data/jre.staged/manifest" ]]; then return 0; fi
    narrator_start
}

do_restart_prod() {
    restart_begin
    restart_narrate
    # JCLAW-190: do_stop_prod waits for server.pid's JVM to exit, so the new one only boots once the old one has gone.
    do_stop_prod
    # The old JVM has gone: what fails from here, before the next phase, is the start.
    restart_phase_end "$(date +%s)"
    RESTART_PHASE_FAILS="JClaw did not start"
    restart_status running
    mkdir -p "$SCRIPT_DIR/logs"
    do_start_prod
    restart_finish
}

do_start_prod() {
    cd "$SCRIPT_DIR"

    if [[ ! -f "conf/application.conf" ]]; then
        echo "Error: Not a JClaw directory (conf/application.conf not found)"
        echo "       Run from the unzipped dist or developer clone root."
        exit 1
    fi

    # Refuse to start when our own instance is already running. Auto-stop
    # was the original behavior but it surprised users — they expected
    # `start` to be safe to run on a healthy instance and at worst
    # report "already up", not silently kill the JVM, drain its
    # connections, and rebuild on top. Mirror the dev path: error
    # cleanly and point at stop/restart, leaving the choice deliberate.
    if [[ -f "server.pid" ]] && kill -0 "$(cat server.pid)" 2>/dev/null; then
        echo "Error: JClaw is already running (pid: $(cat server.pid))."
        echo "       Run '$0 stop' to stop it,"
        echo "       or '$0 restart' to restart in place."
        exit 1
    fi

    # Refuse to start when something already answers on the port: a foreign
    # process, or a prior instance still inside its shutdown hooks. The pid-file
    # check above only catches OUR own server.pid. Nothing here names the holder:
    # that took lsof, which walks every descriptor of every process (20-80 s
    # beside a VM holding 47k), and the operator finds it faster than we can.
    narrator_reap_stale
    if port_answers "$BACKEND_PORT"; then
        # During a restart that is the narrator, which steps aside before the JVM binds.
        if ! narrator_bound; then
            echo "Error: something already answers on port $BACKEND_PORT."
            echo "       Stop it first ('$0 stop' if it is JClaw), then start again."
            RESTART_FAIL_REASON="something else answers on port $BACKEND_PORT"
            exit 1
        fi
    fi

    # After the two checks above, so no JVM of this install holds the runtime being replaced.
    apply_staged_jre
    retire_unlisted_release_files
    restart_narrate

    # Reap any stale H2 lock from a prior ungraceful shutdown (Docker rm
    # without compose down, JVM kill -9, host crash). Without this, the
    # JDBC connect below hangs ~60s following an AUTO_SERVER hint that
    # points nowhere before bailing.
    check_stale_h2_lock_or_exit

    # First-run guard for jclaw.zip distributions: if no certs/.env and
    # the conf-named secret variable isn't already set in the parent
    # shell, generate one on the fly so end-users who skip the developer-
    # only `setup` command don't get blocked. Then source certs/.env into
    # the JVM env and validate. TLS cert generation is opt-in via
    # `$0 https` — start happily on plain HTTP/1.1 (port 9000) without it.
    ensure_env_for_start
    load_env_file
    require_application_secret

    # No explicit dep-resolution step here — Gradle handles it natively
    # in 1.13.x. `play precompile` and `play start` below both trigger
    # Gradle's dependency resolution as a transitive step.

    # Wipe tmp/ on every start. It contains things that go stale across
    # restarts but that the selective-precompile check below can't see:
    #   - tmp/bytecode/<MODE>/   enhanced bytecode cache (BytecodeCache.java);
    #                            keyed by class hash, but a wipe also clears
    #                            entries for classes that were renamed/deleted.
    #   - tmp/classes/           dev-mode JIT compile output; orphan .class
    #                            files from refactors live here.
    #   - tmp/uploads/           Apache MultipartParser staging; should be
    #                            empty between requests, but a crashed app
    #                            can leave half-written upload temp files.
    # Cheap (≤10 MB typical) and the prod path doesn't read tmp/ at all
    # (it loads precompiled/), so wiping is purely defensive here. The
    # selective-precompile guard below still skips the compile step when
    # sources are unchanged.
    rm -rf tmp

    # Branch on whether the runtime tree carries sources. A developer-
    # clone start has app/ + frontend/ and rebuilds those on every start
    # to honour code changes. A dist install (the unzipped tarball
    # produced by do_dist + .distignore stripping) has neither — just
    # precompiled/ and public/spa/ — so the rebuild steps are
    # impossible AND unnecessary. The presence of app/ is the source-
    # of-truth signal for which side of that fence we're on.
    if [[ -d app ]]; then
        # Auto-precompile when the existing precompiled/ output is stale
        # or missing. The server below boots with -Dprecompiled=true, which
        # loads precompiled/ as-is and never recompiles — without this
        # check, restarts silently boot the prior binary and code changes
        # don't take effect. The inputs are everything precompile bakes in:
        # app/ (classes and views; directories too, so a deleted or renamed
        # file registers through its parent's mtime), conf/routes (Play
        # renders it from precompiled/templates/conf/routes, not the
        # source), .play-version (the fork's enhancers and framework
        # templates), and build.gradle.kts and gradle.lockfile (what the
        # classes compiled against: a lock rewrite for one transitive
        # changes the jars and leaves build.gradle.kts alone). The
        # threshold is when the last precompile that finished began,
        # kept as the mtime of precompiled/.finished, which only a
        # precompile that exits 0 writes: playPrecompile deletes
        # precompiled/ first, so one cut short leaves a partial tree
        # newer than every source (JF-1522), and a source edited while
        # it ran is newer than the record. -print -quit stops at the
        # first match so a clean tree costs milliseconds.
        local finished=precompiled/.finished
        local precompile_trigger=""
        if [[ ! -d precompiled/java ]]; then
            precompile_trigger="precompiled/ is missing"
        elif [[ ! -f "$finished" ]]; then
            precompile_trigger="precompiled/ has no record of a finished precompile"
        else
            precompile_trigger=$(find app conf/routes .play-version build.gradle.kts gradle.lockfile \
                -newer "$finished" -print -quit 2>/dev/null || true)
            if [[ -n "$precompile_trigger" ]]; then
                precompile_trigger="$precompile_trigger is newer than precompiled/"
            fi
        fi
        if [[ -n "$precompile_trigger" ]]; then
            restart_phase precompile "Precompiling" "precompiling failed"
            echo "==> Precompiling backend (${precompile_trigger})..."
            rm -f "$finished"
            mkdir -p build
            touch build/precompile-started
            # `gradle --stop` in any checkout stops every daemon on the
            # host, the one running this build included, and a restart
            # nobody watches then leaves JClaw down (JF-1522). Only that, or
            # a daemon that died, earns one more run: a build error fails now.
            if ! play precompile 2>&1 | tee build/precompile.log; then
                grep -q -e 'Gradle build daemon has been stopped' \
                    -e 'Gradle build daemon disappeared unexpectedly' build/precompile.log || exit 1
                echo "==> The Gradle daemon stopped during the precompile; precompiling again..."
                play precompile
            fi
            mv build/precompile-started "$finished"
        else
            restart_skip precompile "Precompiling"
            echo "==> Skipping precompile (precompiled/ is up to date)"
        fi

        # Rebuild the SPA only when it's actually stale, mirroring the
        # precompile guard above (JCLAW-887). Two reasons, the second the
        # important one:
        #
        #   - Cost. A warm `nuxi generate` is ~7 s (measured, twice) and was
        #     being paid on every restart, including backend-only ones.
        #     jclaw.sh never clears .nuxt or the Vite cache, so the restart
        #     case is always this warm figure, never a cold build.
        #   - Update detection. Nuxt's prod buildId is a per-build
        #     randomUUID() (@nuxt/schema 4.5.0), so an unconditional rebuild
        #     minted a fresh id even when every Vite content hash was
        #     byte-identical — verified by two back-to-back builds producing
        #     an identical chunk set under different ids. Nuxt's
        #     outdated-build poll ships live in the bundle, so open tabs read
        #     a backend-only restart as a new frontend version and hard-reload
        #     on next navigation. Gating the rebuild makes "new id" mean
        #     "frontend actually changed", which is the correct semantics.
        #
        # build/spa-inputs records a "<blob hash> <path>" line for each input of
        # the last build, and a start rebuilds when the current list differs.
        # Content, not mtimes: a file moved in keeps its older stamp, and a
        # directory's mtime also moves for an ignored entry such as .DS_Store.
        #
        # The inputs are the files under the two build roots that git does not
        # ignore, tracked or not yet added, asked of git rather than walked
        # with find (JCLAW-1179). Everything the build itself writes is
        # gitignored — node_modules, .nuxt, .output, .vite, and the four
        # test-output directories — so the listing excludes all of it by
        # construction. The predecessor pruned a list of names instead, and
        # the list was wrong: `pnpm test` and the e2e run left test-report/,
        # coverage/, test-results/ and playwright-report/ behind, so running
        # tests forced a rebuild and, with it, the hard reload this gate exists
        # to prevent.
        #
        # Both roots are probed, not just frontend/ (JCLAW-1178).
        # components/guide/sections.ts imports every docs/user-guide/*.md with
        # Vite's ?raw, so the guide text is compiled into the bundle from
        # outside frontend/ — probing only frontend/ skipped the rebuild after
        # a guide edit and served the previous text with no warning.
        #
        # frontend/test/ (vitest) and frontend/tests/ (Playwright) are left
        # out: their runners read them and the bundle imports nothing from
        # them, so counting them would rebuild the SPA, and reload every open
        # tab, for a test-only change (JF-1197).
        #
        # The record can't see a change outside the sources (a build-time env
        # var, say), and a missed input means shipping a frontend change that
        # never appears — strictly worse than a wasted rebuild. Same reasoning
        # makes an unreadable file list or a missing record rebuild rather
        # than skip. Hence those fallbacks and the escape hatch.
        spa_record="$SCRIPT_DIR/build/spa-inputs"
        spa_sources=$(/usr/bin/git -C "$SCRIPT_DIR" ls-files -z --cached --others --exclude-standard \
                -- frontend docs/user-guide ':(exclude)frontend/test' ':(exclude)frontend/tests' 2>/dev/null \
            | while IFS= read -r -d '' spa_src; do
                # --cached still lists a tracked file deleted from the tree.
                if [[ -e "$SCRIPT_DIR/$spa_src" ]]; then printf '%s\n' "$spa_src"; fi
            done || true)
        spa_inputs=""
        if [[ -n "$spa_sources" ]]; then
            spa_inputs=$(paste -d ' ' <(printf '%s\n' "$spa_sources" | /usr/bin/git -C "$SCRIPT_DIR" hash-object --stdin-paths 2>/dev/null) \
                <(printf '%s\n' "$spa_sources") || true)
        fi

        spa_rebuild_reason=""
        if [[ -n "${JCLAW_FORCE_SPA_BUILD:-}" ]]; then
            spa_rebuild_reason="forced by JCLAW_FORCE_SPA_BUILD"
        elif [[ ! -d "$SCRIPT_DIR/public/spa" ]]; then
            spa_rebuild_reason="public/spa is missing"
        elif [[ -z "$spa_inputs" ]]; then
            spa_rebuild_reason="could not list frontend sources"
        elif [[ ! -f "$spa_record" ]]; then
            spa_rebuild_reason="no record of the sources public/spa was built from"
        elif [[ "$spa_inputs" != "$(cat "$spa_record")" ]]; then
            # diff's second line is the first input that differs: "< <hash> <path>" or "> <hash> <path>".
            spa_changed=$(diff "$spa_record" <(printf '%s\n' "$spa_inputs") | sed -n '2s/^[<>] [0-9a-f]* //p' || true)
            spa_rebuild_reason="${spa_changed:-a frontend source} changed since public/spa was built"
        fi

        if [[ -n "$spa_rebuild_reason" ]]; then
            restart_phase spa "Building the web app" "building the web app failed"
            # Only the build needs pnpm (about 2 s to resolve the pin and check the install); the
            # staleness check above already covers package.json and the lockfile.
            validate_pnpm_pin

            echo "==> Installing frontend dependencies..."
            cd "$SCRIPT_DIR/frontend"
            pnpm install --frozen-lockfile 2>/dev/null || pnpm install

            echo "==> Generating static SPA ($spa_rebuild_reason)..."
            # Written only by the build's HTML check (frontend/tools/built-html-check.ts); a failure without it is the build's own.
            spa_check_report="$SCRIPT_DIR/frontend/node_modules/.cache/jclaw/built-html-check.txt"
            rm -f "$spa_check_report"
            if ! npx nuxi generate; then
                if [[ -s "$spa_check_report" ]]; then
                    RESTART_FAIL_REASON=$(head -n 1 "$spa_check_report" || true)
                    echo ""
                    echo "Error: ${RESTART_FAIL_REASON}."
                    echo "       JClaw was not started, and public/spa still holds the web app built before."
                    echo "       The check's findings, and how to fix them, are printed above."
                fi
                exit 1
            fi

            echo "==> Copying SPA build to public/spa/..."
            rm -rf "$SCRIPT_DIR/public/spa"
            cp -r .output/public "$SCRIPT_DIR/public/spa"
            # Listed before the build, so an edit made while it ran still differs next start.
            mkdir -p "$SCRIPT_DIR/build"
            if [[ -n "$spa_inputs" ]]; then printf '%s\n' "$spa_inputs" > "$spa_record"; else rm -f "$spa_record"; fi
        else
            restart_skip spa "Building the web app"
            echo "==> Skipping the SPA build and frontend dependencies (public/spa is up to date)"
        fi

        cd "$SCRIPT_DIR"
    else
        # Dist install: precompiled/ and public/spa/ are baked into the
        # tarball by do_dist. Refuse to start if either is missing —
        # that means the dist was assembled wrong (or someone hand-
        # edited it). The matching `play start -Dprecompiled=true` below
        # would otherwise produce Play's terse "Precompiled classes
        # are missing!!" with no hint at the operator-side cause.
        if [[ ! -f precompiled/classes.jar ]]; then
            echo "Error: dist install is missing precompiled/classes.jar."
            echo "       The tarball was built without a precompile pass — re-run \`${INVOKE} dist\` from a developer clone and re-unzip the resulting dist/jclaw.zip."
            exit 1
        fi
        # An upgrade starts the new release through here, so no older install's class files outlive it beside the jar.
        if [[ -d precompiled/java ]]; then
            echo "==> Removing precompiled/java, an older install's classes — this release runs from precompiled/classes.jar"
            rm -rf "${SCRIPT_DIR:?}/precompiled/java"
        fi
        if [[ ! -d public/spa ]]; then
            echo "Error: dist install is missing public/spa."
            echo "       The tarball was built without a frontend build — re-run \`${INVOKE} dist\` from a developer clone and re-unzip the resulting dist/jclaw.zip."
            exit 1
        fi
        echo "==> Dist install detected (no app/, no frontend/) — skipping precompile + SPA build"
    fi
    mkdir -p "$SCRIPT_DIR/logs"
    prune_heap_dumps "$SCRIPT_DIR"

    # JVM tuning for production. Rationale for each flag:
    #   - ZGC: sub-millisecond pause collector. Matters because SSE streams
    #     hold connections open for seconds/tens of seconds; a 100 ms G1
    #     pause would stutter token output to the client.
    #   - Asymmetric heap by default (-Xms 128m, -Xmx 2g): committing the
    #     full 2 GB at boot would waste resident memory on idle deployments,
    #     and ZGC resizes without stop-the-world pauses, so the
    #     resize-under-load argument for fixed heaps in G1/CMS doesn't apply.
    #     -Xms is also the floor ZGC never uncommits below: at 512m with the
    #     default 300 s ZUncommitDelay, a c=100 x 50-turn loadtest left
    #     1.1 GB committed six minutes later; 128m with a 60 s delay returned
    #     RSS from 1.66 GB to 852 MB at unchanged throughput. To force a
    #     fixed heap, set JCLAW_JVM_HEAP=2g — that pins -Xms == -Xmx == 2g.
    #     To split them independently, use JCLAW_JVM_XMS / JCLAW_JVM_XMX.
    #   - SoftMaxHeapSize 1g: ZGC's soft target, which ergonomics pin to -Xmx
    #     when -Xmx is explicit — leaving no cushion, so the collector only
    #     reacts near the ceiling and the heap ran to 92% under a c=50 x 20-turn
    #     loadtest. A 1g target against the ~280 MB live set held peak used to
    #     46% and peak RSS to 1.76 GB (from 2.5 GB) with zero allocation
    #     stalls, costing +75% GC cycles. Raising the heap does not raise this —
    #     set JCLAW_JVM_SOFTMAX too, or ZGC keeps targeting 1g.
    #   - UseCompactObjectHeaders: 8-byte object headers instead of 12 (JEP 519,
    #     a product flag since JDK 25). Cut the live heap 3% under a c=100 x
    #     50-turn loadtest — modest, since the heap is mostly byte[] — with boot
    #     time unchanged. JCLAW_JVM_OPTS='-XX:-UseCompactObjectHeaders' turns it off.
    #   - HeapDumpOnOutOfMemoryError + ExitOnOutOfMemoryError: dump for
    #     postmortem, then exit cleanly so a process manager can restart.
    #     The dump name carries the start time and the pid: the JVM never
    #     overwrites an existing dump, and in a container the pid repeats on
    #     every start (7 in the Docker image), so a name without the time left
    #     every OOM after the first with none. HeapDumpPath expands only %p,
    #     and the JVM does not create its folder: prune_heap_dumps does.
    #   - ErrorFile: a JVM crash log goes to logs/ with the rest, not the cwd,
    #     named the same way.
    #   - MaxDirectMemorySize: caps Netty off-heap buffer allocation so a
    #     leak here can't exhaust native memory unnoticed.
    #   - MaxMetaspaceSize 512m: metaspace is unbounded by default, and in a
    #     container an unbounded leak ends in the kernel's OOM kill, with no
    #     dump and no log line. Capped, it is an OutOfMemoryError, which
    #     HeapDumpOnOutOfMemoryError and ExitOnOutOfMemoryError dump and exit
    #     on. Measured 64 MB with the AOT cache and 130 MB in the training run,
    #     which has none (JF-1500).
    #   - io.netty.leakDetection.level=DISABLED: Netty defaults to SIMPLE,
    #     which allocates an Exception (with captured stack) per sampled
    #     ByteBuf (~1/128) to support leak diagnostics. Under sustained SSE
    #     traffic this is ~100+ Exception allocs/sec of pure overhead — dev
    #     mode keeps the default so handler authors catch forgotten
    #     releases, prod turns it off. Must be a -D (JVM property): Netty
    #     reads it once in ResourceLeakDetector's static initializer, so
    #     setting it via application.conf is too late.
    #   - GC log: rotated, time-stamped, very low overhead; invaluable for
    #     diagnosing GC-related latency spikes.
    # Play 1.x passes unrecognized args straight to the JVM (see
    # the fork's `play` forward_args), so these become the
    # actual java command line — no -J prefix needed.
    #
    # JCLAW_JVM_OPTS is appended last; the JVM uses last-wins for value
    # flags, so a user can override e.g. MaxDirectMemorySize without
    # editing the script. Boolean GC flags (UseZGC vs UseG1GC) conflict
    # rather than override — switching collectors still requires editing
    # the array below.
    # Resolution order (highest priority first):
    #   1. JCLAW_JVM_XMS / JCLAW_JVM_XMX — explicit per-flag override.
    #   2. JCLAW_JVM_HEAP — symmetric override (sets both flags to same value).
    #   3. Asymmetric default — Xms 128m, Xmx 2g.
    # The nested ${var:-${other:-default}} expansion encodes that order in one line.
    local heap="${JCLAW_JVM_HEAP:-}"
    local xms="${JCLAW_JVM_XMS:-${heap:-128m}}"
    local xmx="${JCLAW_JVM_XMX:-${heap:-2g}}"
    # Deliberately not derived from xmx: the soft target has to sit above the
    # live set, which scales with workload rather than with the ceiling, so a
    # fixed fraction of a raised -Xmx would be a guess. Raise it explicitly.
    local softmax="${JCLAW_JVM_SOFTMAX:-1g}"
    local started
    started=$(date -u +%Y%m%dT%H%M%SZ)
    local jvm_opts=(
        "-Xms${xms}"
        "-Xmx${xmx}"
        "-XX:+UseZGC"
        "-XX:SoftMaxHeapSize=${softmax}"
        "-XX:ZUncommitDelay=60"
        "-XX:+UseCompactObjectHeaders"
        "-XX:+HeapDumpOnOutOfMemoryError"
        # The file paths below are relative: do_start_prod cd's to $SCRIPT_DIR, so the JVM
        # inherits it. Absolute breaks Windows, where the bundle runs under Git Bash against a
        # native java.exe: /c/Users/... is unresolvable, and -Xlog splits its spec on ':', so a
        # translated C:/... path fails the parser instead of fixing it.
        "-XX:HeapDumpPath=data/heap-dumps/heap-oom-${started}-%p.hprof"
        "-XX:+ExitOnOutOfMemoryError"
        "-XX:ErrorFile=logs/hs_err-${started}-%p.log"
        "-XX:MaxDirectMemorySize=256m"
        "-XX:MaxMetaspaceSize=512m"
        "-Dio.netty.leakDetection.level=DISABLED"
        "$H2_BIND_LOOPBACK"
        "$AWT_HEADLESS"
        "$NETTY_NATIVE_DIR"
        "$BROTLI_NATIVE_DIR"
        "$NATIVE_LIBRARY_PATH"
        "${ROOT_LOCALE[@]}"
        "-Xlog:gc*:file=logs/gc.log:time,uptime,level,tags:filecount=5,filesize=10M"
    )

    # User-supplied extras go last so last-wins semantics let them override
    # value flags (e.g. -XX:MaxDirectMemorySize=512m). Word-splitting on the
    # env var is intentional: it lets the operator pass multiple flags.
    if [[ -n "${JCLAW_JVM_OPTS:-}" ]]; then
        # shellcheck disable=SC2206
        local extra_opts=( ${JCLAW_JVM_OPTS} )
        jvm_opts+=( "${extra_opts[@]}" )
    fi

    # glibc keeps freed native memory in an arena per core: on a 48-core host
    # the JVM held 1,109 MB of it five minutes after a load burst, 566 MB with
    # two arenas, at the same throughput (JF-1505). macOS's allocator has no
    # arenas. A value already set wins. The JVM's children inherit it.
    if [[ "${IS_LINUX:-0}" == 1 ]]; then
        export MALLOC_ARENA_MAX="${MALLOC_ARENA_MAX:-2}"
    fi

    # HTTPS toggle: enable the 9443 listener (HTTPS + h2 + h3) only when
    # certs/host.{cert,key} pass strict validation (certs_valid).
    # application.conf's `https.port=${https.port:-1}` means HTTPS is off
    # without this -D — so absence of the flag = HTTP-1.1 only on 9000.
    # Placed after JCLAW_JVM_OPTS so an operator can still override the
    # port (e.g. JCLAW_JVM_OPTS='-Dhttps.port=8443') without losing the
    # cert-gate — last-wins on value flags.
    if certs_valid; then
        jvm_opts+=( "-Dhttps.port=9443" )
        echo "    HTTPS: enabled on 9443 (certs valid)"
    else
        echo "    HTTPS: disabled — run '$0 https' to enable HTTPS/h2/h3"
    fi

    # -Dprecompiled=true so Play short-circuits the Java + template compile
    # passes and loads precompiled/ verbatim. Per Play 1.x's
    # deployment.textile § "Step 3 — start in precompiled mode": "The system
    # property forces prod mode and skips both the Java and template compile
    # passes. If precompiled/ is missing, the framework logs 'Precompiled
    # classes are missing!!' and refuses to start." A dist install ships
    # precompiled/; a developer clone refreshed it above when stale. Without
    # it, every boot re-ran the Java compile (ECJ when this was measured) and
    # Groovy inside the server: measured over
    # five boots, 7.97 s to listening versus 3.56 s, and 35 MB more live heap
    # left behind by the compilers. We keep --%prod alongside as
    # defense-in-depth in case a future Play release decouples the
    # implication.
    jvm_opts+=( "-Dprecompiled=true" )
    # Only a bundle's play passes an option on whole: a checkout's splits it at a space, and Gradle never starts it at a link.
    if [[ -x "$REAL_DIR/play" && "$INSTALL_PATH" != "$REAL_DIR" ]]; then
        jvm_opts+=( "-Djclaw.install.path=$INSTALL_PATH" )
    fi
    local mode_label="prod, precompiled"

    echo "==> Starting Play backend on port $BACKEND_PORT ($mode_label)..."
    if [[ "$xms" == "$xmx" ]]; then
        echo "    JVM: ${xms} heap (fixed), ZGC softmax ${softmax}, GC log → logs/gc.log"
    else
        echo "    JVM: -Xms${xms} -Xmx${xmx}, ZGC softmax ${softmax}, GC log → logs/gc.log"
    fi
    [[ -n "${JCLAW_JVM_OPTS:-}" ]] && echo "    Extra JVM opts: ${JCLAW_JVM_OPTS}"
    aot_prepare --http.port="$BACKEND_PORT" "${jvm_opts[@]}"
    restart_phase start "Starting JClaw (connecting channels)" "JClaw did not start"
    if ! narrator_stop; then
        echo "Error: something already answers on port $BACKEND_PORT."
        echo "       Stop it first ('$0 stop' if it is JClaw), then start again."
        RESTART_FAIL_REASON="something else answers on port $BACKEND_PORT"
        exit 1
    fi
    local system_out_from
    system_out_from=$(system_out_size)
    play start --%prod --http.port="$BACKEND_PORT" "${jvm_opts[@]}"

    # `play start` forks, so this banner used to announce a server that was not
    # reachable yet, and every "restart, then do X" sequence inherited the gap:
    # `${INVOKE} e2e` straight after a restart found no listener and refused.
    wait_for_backend_ready || return 1
    aot_check_used "${system_out_from:-0}"

    echo ""
    echo "JClaw is running (production):"
    echo "  App:  http://localhost:$BACKEND_PORT  (pid: $(cat "$SCRIPT_DIR/server.pid"))"
    echo "  Logs: logs/application.log"
    echo ""
    echo "Tail logs with: $0 logs"
    echo "Stop with:      $0 stop"
}

# JCLAW zombie-JVM sweep (2026-07-08 incident): a Play JVM whose server.pid
# was removed but whose shutdown wedged
# becomes invisible to the pidfile path AND to port checks once its HTTP
# listener dies — it survived 11.5h of restarts, leaking a db-scheduler
# generation per dev reload. Sweep by process signature instead: every Play
# server carries -Dapplication.path=<project dir> and the main class
# play.server.Server on its command line.
kill_orphan_jvms() {
    # Git Bash ships no pgrep and Windows offers no cheap command-line match, so
    # the signature sweep is skipped there rather than reporting "no orphans".
    command -v pgrep >/dev/null 2>&1 || return 0
    local candidates pid cmd orphans=""
    candidates=$(pgrep -f "application.path=" 2>/dev/null || true)
    for pid in $candidates; do
        cmd=$(ps -o command= -p "$pid" 2>/dev/null || true)
        # The whole argument, as a string: a substring or pattern match on .../jclaw also takes .../jclaw-old (JCLAW-1436).
        # The install's name too: a link the operator has set elsewhere since still names the JVM it started.
        [[ " $cmd " == *" -Dapplication.path=$REAL_DIR "* || " $cmd " == *" -Dapplication.path=$INSTALL_PATH "* \
            || " $cmd " == *" -Djclaw.install.path=$INSTALL_PATH "* ]] || continue
        # The fork puts that path on every JVM it starts, test JVMs and playEvolutions among them: killing one fails that run.
        [[ " $cmd " == *" play.server.Server "* ]] || continue
        # A test server (`play test`) carries the same path but is live: killing it fails the run.
        case "$cmd" in
            *-Dplay.id=test*) continue ;;
        esac
        orphans="${orphans:+$orphans }$pid"
    done
    [[ -z "$orphans" ]] && return 0
    local polls=0 left
    for pid in $orphans; do
        echo "Warning: orphan JClaw JVM (pid $pid) found by process signature — terminating."
        kill "$pid" 2>/dev/null || true
    done
    while [[ $polls -lt 30 ]]; do   # 3 s
        left=""
        for pid in $orphans; do
            if kill -0 "$pid" 2>/dev/null; then left=1; fi
        done
        [[ -z "$left" ]] && return 0
        sleep 0.1
        polls=$((polls + 1))
    done
    for pid in $orphans; do
        if kill -0 "$pid" 2>/dev/null; then
            echo "         pid $pid ignored SIGTERM — escalating to kill -9."
            kill -9 "$pid" 2>/dev/null || true
        fi
    done
}

do_stop_prod() {
    cd "$SCRIPT_DIR"
    narrator_reap_stale

    if [[ ! -f "server.pid" ]]; then
        # No pidfile — but sweep for signature-matched orphans before
        # declaring victory (the pidfile-less wedged-JVM incident).
        kill_orphan_jvms
        echo "Nothing to stop — JClaw does not appear to be running in $SCRIPT_DIR"
        return
    fi

    local pid
    pid=$(cat server.pid 2>/dev/null)
    if [[ -z "$pid" ]]; then
        echo "Warning: server.pid is empty — cannot wait for JVM exit."
        play stop || true
        return
    fi
    echo "==> Stopping Play backend (pid: $pid)..."
    # `play stop` shells out to the gradle :playStop task, which waits up
    # to 35 s for the JVM to exit, then returns either way
    # — e.g. when the shutdown hook deadlocks (the Play.stop
    # ↔ ApplicationClassloader circular wait, triggered by an in-flight
    # Groovy 404 render holding the classloader monitor onApplicationStop
    # needs). Under `set -e` a non-zero exit would abort this function before
    # the wait-and-escalate loop below ever runs, leaving a half-dead JVM
    # and surfacing only a bare gradle stack trace. Swallow it: the SIGTERM
    # is delivered regardless, and the kill -0 loop below is our real exit
    # signal.
    play stop || true

    # JCLAW-190: `play stop` (the fork's PlayStopTask) sends SIGTERM and
    # waits at most 35 s, so a slow shutdown can outlive it. The shutdown hook
    # (ShutdownJob + Play plugins + Hikari close) keeps running for up
    # to Play's 30s scheduler-shutdown budget. If we return now, a
    # follow-up `play start` boots a new JVM that overlaps the old one
    # — both polling Telegram with the same bot token, 409 Conflict on
    # the new JVM's first getUpdates.
    #
    # Polling on `[[ -f server.pid ]]` is therefore wrong. The only reliable
    # liveness signal is `kill -0 $pid` — sends signal 0, which probes
    # the process without delivering a signal.
    #
    # Bound the wait at 60s so a wedged JVM doesn't hang the shell
    # forever; at that point an operator can investigate manually.
    local elapsed_ds=0
    local max_ds=120   # 60 seconds, polling every 0.5s = 120 deciseconds
    while [[ $elapsed_ds -lt $max_ds ]]; do
        if ! kill -0 "$pid" 2>/dev/null; then
            break
        fi
        sleep 0.5
        elapsed_ds=$((elapsed_ds + 1))
    done

    if kill -0 "$pid" 2>/dev/null; then
        # SIGTERM didn't bring it down within the budget — almost always the
        # Play.stop ↔ ApplicationClassloader shutdown deadlock, which no
        # further SIGTERM can clear (the process is already inside its own
        # SIGTERM handler running shutdown hooks). Escalate to SIGKILL so
        # `stop` actually stops and a follow-up `start`/`restart` finds
        # released ports and a reapable H2 lock instead of a wedged zombie.
        echo "Warning: pid $pid still alive after $((max_ds / 2))s (likely the Play"
        echo "         shutdown deadlock) — escalating to kill -9."
        kill -9 "$pid" 2>/dev/null || true
        sleep 1   # let the OS release the ports / H2 file lock the JVM held
    fi
    # Clean up the pid file regardless of graceful vs forced exit.
    [[ -f server.pid ]] && rm -f server.pid
    # Belt-and-braces: reap any signature-matched orphan from a prior
    # generation the pidfile path couldn't see.
    kill_orphan_jvms
    echo ""
    echo "JClaw stopped."
}

# ─── Dev mode start/stop ───

do_start_dev() {
    cd "$SCRIPT_DIR"

    if [[ ! -f "conf/application.conf" ]]; then
        echo "Error: Not a JClaw directory (conf/application.conf not found)"
        exit 1
    fi

    # Check if already running
    if [[ -f "server.pid" ]] && kill -0 "$(cat server.pid)" 2>/dev/null; then
        echo "Error: Play backend is already running (pid: $(cat server.pid))"
        exit 1
    fi

    # Refuse to start when something already answers on the port: a foreign
    # process, or a prior instance still inside its shutdown hooks. The pid-file
    # check above only catches OUR own server.pid. Nothing here names the holder:
    # that took lsof, which walks every descriptor of every process (20-80 s
    # beside a VM holding 47k), and the operator finds it faster than we can.
    narrator_reap_stale
    if port_answers "$BACKEND_PORT"; then
        echo "Error: something already answers on port $BACKEND_PORT."
        echo "       Stop it first ('$0 --dev stop' if it is JClaw), then start again."
        exit 1
    fi

    # Reap any stale H2 lock from a prior ungraceful shutdown. See the
    # prod-path counterpart for the rationale.
    check_stale_h2_lock_or_exit

    # Source certs/.env (the conf-named secret variable, plus any other
    # overrides) into the JVM environment. See the prod-mode counterpart
    # for the rationale.
    ensure_env_for_start
    load_env_file
    require_application_secret

    # Ensure dependencies are installed. Skipped under --backend-only: the
    # Nuxt dev server is staying up on the deps it already resolved, so this
    # is pure added latency on the in-app restart path.
    if [[ "$BACKEND_ONLY" != true ]]; then
        validate_pnpm_pin

        echo "==> Checking frontend dependencies..."
        cd "$SCRIPT_DIR/frontend"
        pnpm install --frozen-lockfile 2>/dev/null || pnpm install
        cd "$SCRIPT_DIR"
    fi

    # Backend dep resolution is implicit — Gradle runs it as a transitive
    # step of `play run` below (1.13.x; PF-90). No more `play deps --sync`.

    # Wipe tmp/ on every start. See the prod-path counterpart for the full
    # rationale — same staleness concerns apply here. In dev the trade-off
    # is that the first request after restart re-enhances every accessed
    # class (a few seconds of latency on the first hit), which is the cost
    # of a guaranteed-clean enhancer cache and bytecode store.
    rm -rf tmp

    # HTTPS toggle: same cert-gated rule as prod (see do_start_prod).
    # Branched invocation rather than an empty-array expansion, since
    # `set -u` plus older bash (3.2 on macOS default) treats "${arr[@]}"
    # on an empty array as an unbound expansion error.
    echo "==> Starting Play backend on port $BACKEND_PORT (dev)..."
    if certs_valid; then
        echo "    HTTPS: enabled on 9443 (certs valid)"
        nohup play run --http.port="$BACKEND_PORT" "$H2_BIND_LOOPBACK" "$AWT_HEADLESS" "$NETTY_NATIVE_DIR" "$BROTLI_NATIVE_DIR" "$NATIVE_LIBRARY_PATH" "${ROOT_LOCALE[@]}" -Dhttps.port=9443 > "$SCRIPT_DIR/logs/backend-dev.out" 2>&1 &
    else
        echo "    HTTPS: disabled — run '$0 https' to enable HTTPS/h2/h3"
        nohup play run --http.port="$BACKEND_PORT" "$H2_BIND_LOOPBACK" "$AWT_HEADLESS" "$NETTY_NATIVE_DIR" "$BROTLI_NATIVE_DIR" "$NATIVE_LIBRARY_PATH" "${ROOT_LOCALE[@]}" > "$SCRIPT_DIR/logs/backend-dev.out" 2>&1 &
    fi
    local play_pid=$!
    # play run doesn't create server.pid — store the wrapper pid ourselves
    echo "$play_pid" > "$SCRIPT_DIR/server.pid"

    # Wait for backend to be ready. Three exit conditions, in priority
    # order: (1) wrapper died → fail with log tail; (2) port responds →
    # success; (3) timeout → fail. The original loop conflated (1) and
    # (3) and treated any listener on the port as our process — letting
    # a still-shutting-down prior instance mask a fresh bind failure.
    echo "    Waiting for backend to start..."
    local waited=0
    while true; do
        if ! kill -0 "$play_pid" 2>/dev/null; then
            echo "Error: Play backend exited during startup (pid $play_pid no longer alive)."
            explain_database_damage "$(cat "$SCRIPT_DIR/logs/backend-dev.out" 2>/dev/null || true)" || true
            echo "       Last lines of logs/backend-dev.out:"
            tail -20 "$SCRIPT_DIR/logs/backend-dev.out" 2>/dev/null | sed 's/^/         /'
            rm -f "$SCRIPT_DIR/server.pid"
            exit 1
        fi
        if curl -s -o /dev/null "http://localhost:$BACKEND_PORT" 2>/dev/null; then
            break
        fi
        sleep 1
        waited=$((waited + 1))
        if [[ $waited -ge 60 ]]; then
            echo "Error: Backend did not start within 60 seconds."
            explain_database_damage "$(cat "$SCRIPT_DIR/logs/backend-dev.out" 2>/dev/null || true)" || true
            echo "       Check logs/backend-dev.out for details."
            kill_tree "$play_pid"
            rm -f "$SCRIPT_DIR/server.pid"
            exit 1
        fi
    done

    if [[ "$BACKEND_ONLY" == true ]]; then
        echo ""
        echo "JClaw backend restarted (dev):"
        echo "  Backend:  http://localhost:$BACKEND_PORT  (pid: $play_pid)"
        echo "  Frontend: untouched (--backend-only)"
        echo "  Logs:     logs/backend-dev.out"
        return
    fi

    echo "==> Starting Nuxt dev server on port $FRONTEND_PORT..."
    cd "$SCRIPT_DIR/frontend"
    PORT="$FRONTEND_PORT" JCLAW_BACKEND_PORT="$BACKEND_PORT" nohup pnpm dev > "$SCRIPT_DIR/logs/frontend-dev.out" 2>&1 &
    echo $! > "$SCRIPT_DIR/$FRONTEND_PID_FILE"

    echo ""
    echo "JClaw is running (dev):"
    echo "  Backend:  http://localhost:$BACKEND_PORT  (pid: $play_pid)"
    echo "  Frontend: http://localhost:$FRONTEND_PORT  (pid: $(cat "$SCRIPT_DIR/$FRONTEND_PID_FILE"))"
    echo "  Logs:     logs/backend-dev.out, logs/frontend-dev.out"
    echo ""
    echo "Tail logs with: $0 --dev logs"
    echo "Stop with:      $0 --dev stop"
}

kill_tree() {
    local pid=$1
    # No pgrep under Git Bash, so the descent below cannot enumerate children;
    # taskkill /T does the same job natively. The doubled slashes stop MSYS
    # rewriting /PID and /T into paths (JCLAW-1105).
    if [[ "$IS_WINDOWS" == 1 ]] && command -v taskkill >/dev/null 2>&1; then
        taskkill //PID "$pid" //T >/dev/null 2>&1 || true
        return 0
    fi
    local children
    children=$(pgrep -P "$pid" 2>/dev/null) || true
    for child in $children; do
        kill_tree "$child"
    done
    kill "$pid" 2>/dev/null || true
}

# Block until $port has no listener, or $timeout seconds elapse.
# Returns 0 when freed, 1 on timeout. We rely on this during restart
# because Play's shutdown hooks (telegram cooldown, DB pool, etc.) hold
# the socket for several seconds after SIGTERM — without waiting, the
# next `play run` races the dying JVM and silently fails to bind 9000.
wait_for_port_free() {
    local port=$1
    local timeout=${2:-30}
    local waited=0
    while port_answers "$port"; do
        sleep 1
        waited=$((waited + 1))
        (( waited >= timeout )) && return 1
    done
    return 0
}

do_stop_dev() {
    cd "$SCRIPT_DIR"

    local stopped=0

    # Stop frontend (pnpm dev)
    if [[ "$BACKEND_ONLY" == true ]]; then
        echo "    Leaving Nuxt dev server running (--backend-only)"
    elif [[ -f "$FRONTEND_PID_FILE" ]]; then
        local fpid
        fpid=$(cat "$FRONTEND_PID_FILE")
        if kill -0 "$fpid" 2>/dev/null; then
            echo "==> Stopping Nuxt dev server (pid: $fpid)..."
            kill_tree "$fpid"
            rm -f "$FRONTEND_PID_FILE"
            stopped=1
        else
            echo "    Frontend not running (stale pid file)"
            rm -f "$FRONTEND_PID_FILE"
        fi
    else
        echo "    No frontend pid file found"
    fi

    # Clean up any orphan still holding the frontend port. Skipped under
    # --backend-only, where the live Nuxt we are deliberately sparing is
    # itself the process holding that port — sweeping it here would kill
    # exactly what the flag exists to preserve.
    if [[ "$BACKEND_ONLY" != true ]]; then
        local orphan
        orphan=$(port_pids "$FRONTEND_PORT") || true
        if [[ -n "$orphan" ]]; then
            echo "    Cleaning up orphan process on port $FRONTEND_PORT (pid: $orphan)..."
            kill $orphan 2>/dev/null || true
        fi
    fi

    # Stop backend (play run — we manage the pid file, not Play). The
    # wrapper may have grandchildren (sh `play` → Gradle/JVM → forked workers),
    # so kill_tree's recursive descent is necessary; pkill -P only catches
    # direct children. We then BLOCK until port 9000 is actually free so a
    # subsequent restart can't race the dying JVM's shutdown hooks.
    if [[ -f "server.pid" ]]; then
        local bpid
        bpid=$(cat "server.pid")
        if kill -0 "$bpid" 2>/dev/null; then
            echo "==> Stopping Play backend (pid: $bpid)..."
            kill_tree "$bpid"

            if ! wait_for_port_free "$BACKEND_PORT" 30; then
                local stragglers
                stragglers=$(port_pids "$BACKEND_PORT") || true
                if [[ -n "$stragglers" ]]; then
                    echo "    Port $BACKEND_PORT still bound after 30s; SIGKILL on residual pids: $stragglers"
                    kill -9 $stragglers 2>/dev/null || true
                    wait_for_port_free "$BACKEND_PORT" 5 || true
                fi
            fi

            rm -f "server.pid"
            stopped=1
        else
            echo "    Backend not running (stale pid file)"
            rm -f "server.pid"
        fi
    else
        echo "    No backend pid file found"
    fi

    if [[ $stopped -eq 1 ]]; then
        echo ""
        echo "JClaw stopped."
    else
        echo ""
        echo "Nothing to stop — JClaw does not appear to be running in $SCRIPT_DIR"
    fi
    # Same zombie-JVM sweep as prod stop.
    kill_orphan_jvms
}

# ─── Status ───

# pid_runs <pid> — kill -0, or the owner of its /proc folder where the kernel refuses that signal: behind the Main
# Agent's fence, Landlock's signal scope does (JF-793). The owner tells a stale pid another user's process now has.
pid_runs() {
    [[ -n "$1" ]] || return 1
    kill -0 "$1" 2>/dev/null || [[ -O "/proc/$1" ]]
}

do_status() {
    cd "$SCRIPT_DIR"

    local mode="production"
    [[ "$DEV_MODE" == true ]] && mode="dev"

    echo "JClaw status ($SCRIPT_DIR, $mode):"
    echo ""

    # Backend
    if [[ -f "server.pid" ]] && pid_runs "$(cat server.pid)"; then
        echo "  Backend:  running (pid: $(cat server.pid))"
    else
        echo "  Backend:  stopped"
    fi

    # Frontend (dev mode only — production serves SPA from Play)
    if [[ "$DEV_MODE" == true ]]; then
        if [[ -f "$FRONTEND_PID_FILE" ]] && pid_runs "$(cat "$FRONTEND_PID_FILE")"; then
            echo "  Frontend: running (pid: $(cat "$FRONTEND_PID_FILE"))"
        else
            echo "  Frontend: stopped"
        fi
    else
        if [[ -f "$SCRIPT_DIR/public/spa/index.html" ]]; then
            echo "  Frontend: built (served from public/spa/)"
        else
            echo "  Frontend: not built (run ${INVOKE} dist or nuxi generate)"
        fi
    fi
}

# ─── Logs ───

do_logs() {
    cd "$SCRIPT_DIR"

    if [[ "$DEV_MODE" == true ]]; then
        local files=()
        [[ -f "logs/backend-dev.out" ]]  && files+=("logs/backend-dev.out")
        [[ -f "logs/frontend-dev.out" ]] && files+=("logs/frontend-dev.out")
        if [[ ${#files[@]} -eq 0 ]]; then
            echo "No dev log files found in $SCRIPT_DIR/logs/"
            exit 1
        fi
        tail -f "${files[@]}"
    else
        if [[ ! -f "logs/application.log" ]]; then
            echo "No log file found at $SCRIPT_DIR/logs/application.log"
            exit 1
        fi
        tail -f "logs/application.log"
    fi
}

# ─── Load test ───

# Drive the in-process mock-provider load test against the running backend.
# Auth: sends the application secret in the X-Loadtest-Auth header; the
# matching server-side guard on /api/metrics/loadtest checks both the header
# AND that the request comes from a loopback address. The secret lives in
# certs/.env (gitignored) under whatever variable name application.conf's
# `application.secret=${VARNAME}` declares, and is the same value Play uses
# to sign session cookies — reusing it here avoids introducing a separate
# operator-managed credential. JCLAW-181: the previous flow read
# jclaw.admin.password from application.conf and POSTed /api/auth/login,
# but commit caf9422 moved the admin password to a PBKDF2 hash in the
# Config DB, leaving the script with no plaintext to log in with.
do_loadtest() {
    cd "$SCRIPT_DIR"

    if [[ ! -f "conf/application.conf" ]]; then
        echo "Error: Not a JClaw directory (conf/application.conf not found)"
        exit 1
    fi

    # Source certs/.env so the secret variable is available, then resolve
    # its name the same way the start paths do (read from conf — operator-
    # renameable).
    load_env_file
    local var_name secret
    var_name=$(secret_var_name)
    secret=${!var_name:-}
    if [[ -z "$secret" ]]; then
        echo "Error: $var_name is not set."
        echo "       Loadtest auth uses $var_name (the same secret"
        echo "       Play signs session cookies with), sent in the"
        echo "       X-Loadtest-Auth header. It must be present in"
        echo "       $SCRIPT_DIR/certs/.env or exported in the parent shell."
        echo "       Generate or rotate via: $0 secret"
        exit 1
    fi

    # Verify the backend is reachable before doing anything else
    if ! curl -s -o /dev/null -w '%{http_code}' "http://localhost:$BACKEND_PORT/" | grep -q '^[23]'; then
        echo "Error: Backend is not responding on port $BACKEND_PORT."
        echo "       Start it first: $0 ${DEV_MODE:+--dev }start"
        exit 1
    fi

    # --clean: delete loadtest data and exit
    if [[ "$LT_CLEAN" == true ]]; then
        echo "==> Cleaning loadtest data..."
        local clean_status
        clean_status=$(curl -s -o /dev/null -w '%{http_code}' \
            -H "X-Loadtest-Auth: $secret" \
            -X DELETE "http://localhost:$BACKEND_PORT/api/metrics/loadtest/data")
        if [[ "$clean_status" == "200" ]]; then
            echo "==> Loadtest conversations, messages, events and latency samples deleted."
        else
            echo "Error: Cleanup failed (HTTP $clean_status)"
            exit 1
        fi
        return
    fi

    local lt_extra=""
    if [[ "$LT_REAL" == true ]]; then
        lt_extra=" provider=$LT_PROVIDER model=$LT_MODEL"
        # Warn when mock-shape knobs were passed alongside a real-provider
        # run. They'd be accepted by the JSON body silently and then ignored
        # by LoadTestRunner which routes through the real provider; print
        # the warning here so operators don't waste time tweaking a knob
        # that has no effect.
        if [[ ${#LT_MOCK_FLAGS_SET[@]} -gt 0 ]]; then
            echo "Warning: ${LT_MOCK_FLAGS_SET[*]} ignored when --provider/--model are set" \
                 "(only the in-process mock harness reads them)."
        fi
    fi
    echo "==> Running load test: path=$LT_PATH concurrency=$LT_CONCURRENCY turns=$LT_TURNS$lt_extra"
    # Mock-only knobs: ttft / tokens-per-second / response-tokens drive the
    # in-process LoadTestHarness scenario and have no effect when routing
    # through an external provider. Hide them in real-provider mode so the
    # banner doesn't misleadingly imply they shape the run.
    if [[ "$LT_REAL" != true ]]; then
        echo "    ttft=${LT_TTFT_MS}ms tokens/s=$LT_TOKENS_PER_SECOND response=${LT_RESPONSE_TOKENS} tokens compress=$LT_COMPRESS"
    else
        echo "    compress=$LT_COMPRESS tool-agent=$LT_TOOL_AGENT"
    fi
    # Show what the workers will actually send. Three modes:
    #  --prompts    → show file path + prompt count (varied prompt per turn)
    #  --message    → show the operator-supplied single message
    #  (neither)    → show the backend default DEFAULT_USER_MESSAGE explicitly
    if [[ -n "$LT_PROMPTS_FILE" ]]; then
        local lt_prompt_count
        lt_prompt_count=$(echo "$LT_PROMPTS_JSON" | python3 -c "import json, sys; print(len(json.load(sys.stdin)))" || true)
        echo "    prompts=$LT_PROMPTS_FILE ($lt_prompt_count available, first $LT_TURNS will be used)"
    else
        local lt_msg_display="${LT_MESSAGE:-Why is the sky blue? Answer in exactly 50 words.}"
        if [[ ${#lt_msg_display} -gt 100 ]]; then
            lt_msg_display="${lt_msg_display:0:97}..."
        fi
        echo "    message=\"$lt_msg_display\""
    fi
    echo ""

    # Build the JSON body. Include provider / model only when both are set
    # — their joint presence is the wire-side signal for real-provider mode
    # (the controller derives it the same way the CLI did above). JSON-quote
    # $LT_MODEL because Ollama tags carry a colon (`gemma4:latest`) which
    # would otherwise look like a JSON struct.
    local body
    body=$(printf '{"path":"%s","concurrency":%s,"turns":%s,"ttftMs":%s,"tokensPerSecond":%s,"responseTokens":%s,"compress":%s' \
        "$LT_PATH" "$LT_CONCURRENCY" "$LT_TURNS" "$LT_TTFT_MS" "$LT_TOKENS_PER_SECOND" "$LT_RESPONSE_TOKENS" "$LT_COMPRESS")
    if [[ "$LT_REAL" == true ]]; then
        body="$body,\"provider\":\"$LT_PROVIDER\",\"model\":\"$LT_MODEL\""
    fi
    if [[ -n "$LT_MESSAGE" ]]; then
        # JSON-escape via python3 so the operator can pass quotes/backslashes/
        # non-ASCII through --message without breaking the wire format.
        local msg_json
        msg_json=$(MSG="$LT_MESSAGE" python3 -c 'import json, os; print(json.dumps(os.environ["MSG"]))')
        body="$body,\"userMessage\":$msg_json"
    fi
    # --prompts mode: embed the pre-built JSON array. LT_PROMPTS_JSON was
    # produced by the global validation block above, so it's guaranteed
    # well-formed and long enough by the time we get here.
    if [[ -n "$LT_PROMPTS_JSON" ]]; then
        body="$body,\"prompts\":$LT_PROMPTS_JSON"
    fi
    if [[ "$LT_TOOL_AGENT" == true ]]; then
        body="$body,\"toolAgent\":true"
    fi
    body="$body}"

    # The okhttp/real path can take much longer than the default mock run
    # (each turn waits on a real model), so raise the curl wall-clock cap
    # accordingly. Default 300s stays for the existing mock path.
    local lt_max_time=300
    if [[ "$LT_REAL" == true ]]; then lt_max_time=1800; fi
    # compare makes two runs in one request.
    if [[ "$LT_PATH" == compare ]]; then lt_max_time=$((lt_max_time * 2)); fi

    local response http_code
    response=$(curl -s \
        -H "X-Loadtest-Auth: $secret" \
        -H 'Content-Type: application/json' \
        -X POST "http://localhost:$BACKEND_PORT/api/metrics/loadtest" \
        -d "$body" \
        -w '\n%{http_code}' \
        --max-time "$lt_max_time")
    http_code=$(echo "$response" | tail -1)
    local json
    json=$(echo "$response" | sed '$d')

    if [[ "$http_code" != "200" ]]; then
        echo "Error: Load test failed (HTTP $http_code)"
        echo "$json"
        exit 1
    fi

    # Each measured turn counts as a success or an error, so a run that reports no success had every one fail and
    # measured nothing; a compare fails when either of its runs did (JF-1450). A run with some turns failed still
    # exits 0, since its figures describe the turns that succeeded.
    local none_succeeded='"successCount":[[:space:]]*0[^0-9]'
    local every_turn_failed=false
    if [[ "$json" =~ $none_succeeded ]]; then every_turn_failed=true; fi

    # Pretty-print with python if available, otherwise raw JSON. When the
    # response carries a turnBuckets array (turns > 1), render an additional
    # tabular per-turn breakdown below the JSON — TTFT and duration mean/p50/
    # p95 per turn position. Reveals provider prompt-cache cliffs (turn 1 ttft
    # dropping sharply at turn 2) and growing-history TTFT creep that flat
    # aggregates hide.
    if command -v python3 >/dev/null 2>&1; then
        echo "$json" | python3 -c '
import json, sys
data = json.load(sys.stdin)
print(json.dumps(data, indent=2))
# Reported here because teardown deletes the rows this is computed from, so a
# run never reaches the Chat Cost dashboard (JCLAW-942). costUsd is the
# figure reported by the provider; absent for the mock and unpriced providers.
# A compare pays for both of its runs, the stream run being its baseline.
runs = [data] + ([data["baseline"]] if data.get("baseline") else [])
# JF-1397: a run whose turns failed says why, or a refused password reads as a slow provider. The warmup turn,
# which no figure counts, is the first to fail against a provider failing from the start (JF-1450).
for r in runs:
    failed = r.get("errorCount") or 0
    if not failed and not r.get("firstFailure"):
        continue
    where = r.get("firstFailureIn")
    print()
    print("%s of %s measured turns failed%s. The first failure%s: %s"
          % (failed, r.get("totalRequests"), (" (%s run)" % r.get("path")) if len(runs) > 1 else "",
             (", in %s" % where) if where else "", r.get("firstFailure") or "no reason reported"))
    # A refused turn reports only that earlier calls failed, so the first failure above is the one to read.
    if r.get("breakerRefusedCount"):
        print("%d of them ended on a refusal by an open circuit breaker, not on an answer from the provider."
              % r["breakerRefusedCount"])
spent = [(r.get("costUsd") or 0, r.get("promptTokens") or 0, r.get("completionTokens") or 0) for r in runs]
if len(runs) > 1:
    spent.append(tuple(sum(s[i] for s in spent) for i in range(3)))
labels = ["%s run" % r.get("path") for r in runs] + ["both runs"]
if any(any(s) for s in spent):
    print()
    for label, (cost, pt, ct) in zip(labels, spent):
        print("Run cost%s: %s  (prompt %s tok, completion %s tok)"
              % ((" (%s)" % label) if len(runs) > 1 else "",
                 ("$%.4f" % cost) if cost else "not reported by provider",
                 format(pt, ","), format(ct, ",")))
buckets = data.get("turnBuckets") or []
if buckets:
    print()
    print("Per-turn breakdown (TTFT and duration are client-measured, ms):")
    # The first token of a queued turn is timed from a start that waited in line, so TTFT counts only the turns
    # that started at once.
    headers = ("Turn", "N", "TTFT N", "TTFT mean", "TTFT p50", "TTFT p95",
               "Dur mean", "Dur p50", "Dur p95")
    fmt = "  {:>4}  {:>3}  {:>6}  {:>9}  {:>8}  {:>8}  {:>8}  {:>7}  {:>7}"
    print(fmt.format(*headers))
    print(fmt.format(*("-" * len(h) for h in headers)))
    for b in buckets:
        print(fmt.format(
            b["turn"], b["count"], b.get("ttftCount", b["count"]),
            b["ttftMeanMs"], b["ttftP50Ms"], b["ttftP95Ms"],
            b["durationMeanMs"], b["durationP50Ms"], b["durationP95Ms"]))
segs = data.get("serverSegments") or []
segs = [s for s in segs if s["count"] > 0]
if segs:
    print()
    print("Server-side latency segments (this run only, mean across all requests):")
    headers = ("Segment", "N", "Mean (ms)", "Sum (ms)")
    fmt = "  {:>16}  {:>5}  {:>10}  {:>10}"
    print(fmt.format(*headers))
    print(fmt.format(*("-" * len(h) for h in headers)))
    for s in segs:
        print(fmt.format(s["segment"], s["count"], s["meanMs"], s["sumMs"]))
for run in (data, data.get("baseline") or {}):
    if run.get("queuedCount"):
        print()
        print("%s run: %d turn(s) queued behind the turn before them: their durations include the wait, and the client"
              " TTFT leaves them out; the server TTFT and segments count them from their own prologue."
              % (run["path"], run["queuedCount"]))
costs = data.get("subscriberCost") or []
if costs:
    print()
    print("Subscriber cost (mean ms; the stream run has no subscriber, the turn run one per client; ran %s):"
          % ", then ".join(data.get("compareOrder") or []))
    headers = ("Measure", "Stream", "Turn", "Cost")
    fmt = "  {:>24}  {:>8}  {:>8}  {:>6}"
    print(fmt.format(*headers))
    print(fmt.format(*("-" * len(h) for h in headers)))
    for c in costs:
        print(fmt.format(c["measure"], c["withoutSubscriberMs"], c["withSubscriberMs"], "%+d" % c["costMs"]))
'
    else
        echo "$json"
    fi

    echo ""
    echo "==> Tip: GET /api/metrics/latency for per-segment histograms"
    if [[ "$every_turn_failed" == true ]]; then
        echo "Error: every measured turn failed, so the run measured nothing."
        exit 1
    fi
}

# ─── Eval dataset (JCLAW-875) ───

do_scrapetest() {
    local rung="1" concurrency="" out=""
    while [[ $# -gt 0 ]]; do
        case "$1" in
            --rung)        rung="${2:-}";        shift 2 ;;
            --concurrency) concurrency="${2:-}"; shift 2 ;;
            --out)         out="${2:-}";         shift 2 ;;
            --help|-h)     usage_scrapetest; exit 0 ;;
            *) echo "Error: unknown option for scrapetest: $1"; usage_scrapetest; exit 2 ;;
        esac
    done

    cd "$SCRIPT_DIR"
    if [[ ! -f evals/scrape/corpus.json ]]; then
        echo "Error: no corpus at evals/scrape/corpus.json."
        echo "       Build it: python3 evals/scrape/build_corpus.py --sample 40000 --per-stratum 25"
        exit 1
    fi

    load_env_file
    local var_name secret
    var_name=$(secret_var_name)
    secret=${!var_name:-}
    if [[ -z "$secret" ]]; then
        echo "Error: $var_name is not set - scrapetest authenticates with it via the"
        echo "       X-Loadtest-Auth header. Generate or rotate via: $0 secret"
        exit 1
    fi

    if ! curl -s -o /dev/null -w '%{http_code}' "http://localhost:$BACKEND_PORT/" | grep -q '^[23]'; then
        echo "Error: Backend is not responding on port $BACKEND_PORT."
        echo "       Start it first: $0 ${DEV_MODE:+--dev }start"
        exit 1
    fi

    local body
    body=$(printf '{"rung":"%s"' "$rung")
    [[ -n "$concurrency" ]] && body+=$(printf ',"concurrency":%s' "$concurrency")
    body+='}'

    echo "==> Running corpus against rung $rung"
    local tmp status
    tmp=$(mktemp)
    status=$(curl -s -o "$tmp" -w '%{http_code}' \
        -H "X-Loadtest-Auth: $secret" \
        -H "Content-Type: application/json" \
        -X POST --data "$body" \
        "http://localhost:$BACKEND_PORT/api/scrape/harness")

    if [[ "$status" != "200" ]]; then
        echo "Error: scrapetest failed (HTTP $status)"
        cat "$tmp"; echo; rm -f "$tmp"
        exit 1
    fi

    python3 - "$tmp" <<'PYSUM'
import json, sys
r = json.load(open(sys.argv[1]))
def table(title, d, order=None):
    keys = [k for k in (order or []) if k in d] + [k for k in d if not order or k not in order]
    print("  %-20s %6s %6s %8s" % (title, "ok", "total", "rate"))
    for k in keys:
        sc = d[k]
        print("  %-20s %6d %6d %7.1f%%" % (k, sc["ok"], sc["total"], sc["rate"]))
    print()
STRATA = ["unprotected-ssr", "unprotected-spa", "edge-served",
          "denied", "challenge", "interactive"]
print()
print("  %-22s %s" % ("rung", r["rung"]))
print("  %-22s %d/%d = %.1f%%" % ("access rate", r["ok"], r["attempted"], r["rate"]))
print()
table("stratum", r["byStratum"], STRATA)
table("edge vendor", r["byVendor"])
table("rendering", r["byRendering"])
print("  reasons:")
for reason, n in sorted(r["byReason"].items(), key=lambda kv: -kv[1]):
    print("    %-16s %4d" % (reason, n))
print()
if r.get("byNextRung"):
    # What the aggregate cannot say: which rung would have to exist for these
    # failures to become successes.
    print("  failures by rung that would address them:")
    for rung, n in sorted(r["byNextRung"].items(), key=lambda kv: -kv[1]):
        print("    %-16s %4d" % (rung, n))
    print()
pc = r.get("prerenderCapable", 0)
if pc:
    print("  %d failed origin(s) carry prerendering markers \u2014 they would serve a" % pc)
    print("  declared crawler more than they served us (evidence for JCLAW-1091).")
    print()
PYSUM

    if [[ -n "$out" ]]; then
        mkdir -p "$(dirname "$out")"
        mv "$tmp" "$out"
        echo "==> Full report written to $out"
    else
        rm -f "$tmp"
    fi
}

# Same loopback + X-Loadtest-Auth boundary as scrapetest.
do_grapheval() {
    local sub="${1:-}"
    case "$sub" in
        run|blind-sheet|heldout-sample|freeze-split|rescore|coverage) shift ;;
        --help|-h) usage_grapheval; exit 0 ;;
        *) echo "Error: grapheval needs a subcommand: run, freeze-split, rescore, blind-sheet, heldout-sample or coverage."; usage_grapheval; exit 2 ;;
    esac
    local agent="" set="" runs="" floor="" concurrency="" timeout="" out="" count="" seed="" configuration=""
    local name="" share="" ids="" starting="" order="" split="" agreed_share="" check_share=""
    local -a models=()
    while [[ $# -gt 0 ]]; do
        case "$1" in
            --agent)          agent="${2:-}";       shift 2 ;;
            --decision-model) models+=("${2:-}");   shift 2 ;;
            --set)            set="${2:-}";         shift 2 ;;
            --configuration)  configuration="${2:-}"; shift 2 ;;
            --runs)           runs="${2:-}";        shift 2 ;;
            --recall-floor)   floor="${2:-}";       shift 2 ;;
            --concurrency)    concurrency="${2:-}"; shift 2 ;;
            --timeout)        timeout="${2:-}";     shift 2 ;;
            --out)            out="${2:-}";         shift 2 ;;
            --count)          count="${2:-}";       shift 2 ;;
            --seed)           seed="${2:-}";        shift 2 ;;
            --name)           name="${2:-}";        shift 2 ;;
            --share)          share="${2:-}";       shift 2 ;;
            --ids)            ids="${2:-}";         shift 2 ;;
            --starting-threshold) starting="${2:-}"; shift 2 ;;
            --relation-order) order="${2:-}";       shift 2 ;;
            --split)          split="${2:-}";       shift 2 ;;
            --agreed-share)   agreed_share="${2:-}"; shift 2 ;;
            --check-share)    check_share="${2:-}"; shift 2 ;;
            --help|-h)        usage_grapheval; exit 0 ;;
            *) echo "Error: unknown option for grapheval $sub: $1"; usage_grapheval; exit 2 ;;
        esac
    done
    if [[ "$sub" == "freeze-split" && ( -z "$name" || -z "$set" ) ]]; then
        echo "Error: grapheval freeze-split needs --name and --set."
        usage_grapheval
        exit 2
    fi
    if [[ "$sub" == "rescore" && ( -z "$split" || ${#models[@]} -ne 1 ) ]]; then
        echo "Error: grapheval rescore needs --split and one --decision-model."
        usage_grapheval
        exit 2
    fi
    if [[ -n "$split" && -n "$set" ]]; then
        echo "Error: --split fixes the set; leave --set out."
        exit 2
    fi
    # A run with --split leaves the agent check to the server: only a split over the cases set needs one.
    if [[ -z "$agent" && ( "$sub" == "heldout-sample" \
            || ( "$sub" == "run" && -z "$split" && "$set" != "sequences" ) ) ]]; then
        echo "Error: grapheval $sub needs --agent."
        usage_grapheval
        exit 2
    fi
    if [[ -n "$configuration" && ! ( "$sub" == "run" && "$set" == "sequences" ) ]]; then
        echo "Error: --configuration applies only to grapheval run --set sequences."
        exit 2
    fi
    if [[ -n "$configuration" && ! -r "$configuration" ]]; then
        echo "Error: --configuration file '$configuration' is missing or unreadable."
        exit 2
    fi
    if [[ "$sub" == "heldout-sample" && -z "$count" ]]; then
        echo "Error: grapheval heldout-sample needs --count."
        usage_grapheval
        exit 2
    fi

    cd "$SCRIPT_DIR"
    load_env_file
    local var_name secret
    var_name=$(secret_var_name)
    secret=${!var_name:-}
    if [[ -z "$secret" ]]; then
        echo "Error: $var_name is not set - grapheval authenticates with it via the"
        echo "       X-Loadtest-Auth header. Generate or rotate via: $0 secret"
        exit 1
    fi

    if ! curl -s -o /dev/null -w '%{http_code}' "http://localhost:$BACKEND_PORT/" | grep -q '^[23]'; then
        echo "Error: Backend is not responding on port $BACKEND_PORT."
        echo "       Start it first: $0 ${DEV_MODE:+--dev }start"
        exit 1
    fi

    local body path
    case "$sub" in
        run)            path="/api/graph/eval" ;;
        blind-sheet)    path="/api/graph/eval/blind-sheet" ;;
        heldout-sample) path="/api/graph/eval/heldout/sample" ;;
        freeze-split)   path="/api/graph/eval/split" ;;
        rescore)        path="/api/graph/eval/rescore" ;;
        coverage)       path="/api/graph/eval/heldout/coverage" ;;
    esac
    body=$(python3 - "$sub" "$agent" "$set" "$runs" "$floor" "$concurrency" "$timeout" "$count" "$seed" \
        "$configuration" "$name" "$share" "$ids" "$starting" "$order" "$split" "$agreed_share" "$check_share" \
        ${models[@]+"${models[@]}"} <<'PYBODY'
import json, sys
sub, agent, set_, runs, floor, concurrency, timeout, count, seed, configuration = sys.argv[1:11]
name, share, ids, starting, order, split, agreed_share, check_share = sys.argv[11:19]
models = sys.argv[19:]
def csv(v):
    return [x.strip() for x in v.split(",") if x.strip()]
body = {}
if agent:
    body["agent"] = agent
if sub == "freeze-split":
    body["name"] = name
    body["set"] = set_
    if share:
        body["share"] = float(share)
    if ids:
        body["ids"] = csv(ids)
    if seed:
        body["seed"] = int(seed)
    if starting:
        body["startingThreshold"] = float(starting)
    if order:
        body["relationOrder"] = csv(order)
elif sub == "rescore":
    body["split"] = split
    body["decisionModel"] = models[0]
    if check_share:
        body["checkShare"] = float(check_share)
elif sub == "run":
    if models:
        body["decisionModels"] = models
    if set_:
        body["set"] = set_
    if split:
        body["split"] = split
    if agreed_share:
        body["agreedShare"] = float(agreed_share)
    if seed:
        body["agreedSeed"] = int(seed)
    if runs:
        body["runs"] = int(runs)
    if floor:
        body["recallFloor"] = float(floor)
    if concurrency:
        body["concurrency"] = int(concurrency)
    if timeout:
        body["timeoutSeconds"] = int(timeout)
    if configuration:
        try:
            with open(configuration) as f:
                body["configuration"] = json.load(f)
        except (OSError, ValueError) as e:
            sys.stderr.write("Error: --configuration %s does not parse as JSON: %s\n" % (configuration, e))
            sys.exit(2)
elif sub == "heldout-sample":
    body["count"] = int(count)
    if seed:
        body["seed"] = int(seed)
print(json.dumps(body))
PYBODY
) || {
        # Exit 2 is the configuration file's own error, already printed.
        [[ $? -eq 2 ]] || echo "Error: --recall-floor, --share, --starting-threshold, --agreed-share and --check-share must be numbers; --runs, --concurrency, --timeout, --count and --seed integers."
        exit 2
    }

    echo "==> grapheval $sub${agent:+ for agent $agent}"
    local tmp status
    tmp=$(mktemp)
    if [[ "$sub" == "run" ]]; then
        # An accepted run streams one JSON line per progress event and the report last (JCLAW-1359). The reader
        # prints the events, writes every other line - the report, or a refusal's body - to $tmp, and exits
        # 3 on an error event or 4 on a stream that ends without a report.
        local reader headers streamed=0
        read -r -d '' reader <<'PYSTREAM' || true
import json, sys
out = open(sys.argv[1], "w")
failure = None
report = False
for line in iter(sys.stdin.readline, ""):
    try:
        event = json.loads(line)
    except ValueError:
        event = None
    kind = event.get("event") if isinstance(event, dict) else None
    if kind == "pass":
        s = int(event["seconds"])
        print("  %s run %d/%d: %d/%d cases, %d failed decisions, %dm%02ds" % (event["model"], event["run"],
              event["runs"], event["done"], event["cases"], event["failed"], s // 60, s % 60), flush=True)
    elif kind == "heartbeat":
        print("  ... %s run %d/%d: %d/%d cases so far" % (event["model"], event["run"], event["runs"],
              event["done"], event["cases"]), flush=True)
    elif kind == "error":
        failure = event.get("message")
    else:
        out.write(line)
        report = report or bool(line.strip())
out.close()
if failure is not None:
    print("Error: grapheval run failed: %s" % failure)
    sys.exit(3)
if not report:
    sys.exit(4)
PYSTREAM
        headers=$(mktemp)
        curl -sN -D "$headers" \
            -H "X-Loadtest-Auth: $secret" \
            -H "Content-Type: application/json" \
            -X POST --data "$body" \
            "http://localhost:$BACKEND_PORT$path" | python3 -u -c "$reader" "$tmp" || streamed=$?
        status=$(awk '/^HTTP/ {s = $2} END {print (s == "" ? "000" : s)}' "$headers")
        rm -f "$headers"
        if [[ "$status" == "200" && "$streamed" != "0" ]]; then
            # 3 is the reader's error event, already printed; 4 is its empty stream; anything else is curl's.
            case "$streamed" in
                3) ;;
                4) echo "Error: grapheval run ended without a report" ;;
                *) echo "Error: grapheval run stream broke (curl exit $streamed)" ;;
            esac
            rm -f "$tmp"
            exit 1
        fi
    else
        status=$(curl -s -o "$tmp" -w '%{http_code}' \
            -H "X-Loadtest-Auth: $secret" \
            -H "Content-Type: application/json" \
            -X POST --data "$body" \
            "http://localhost:$BACKEND_PORT$path")
    fi

    if [[ "$status" != "200" ]]; then
        echo "Error: grapheval $sub failed (HTTP $status)"
        cat "$tmp"; echo; rm -f "$tmp"
        exit 1
    fi

    if [[ "$sub" == "coverage" ]]; then
        python3 -c 'import json,sys; print(json.dumps(json.load(open(sys.argv[1])), indent=2))' "$tmp"
        if [[ -n "$out" ]]; then
            mkdir -p "$(dirname "$out")"
            cp "$tmp" "$out"
            echo "==> Coverage report written to $out"
        fi
        rm -f "$tmp"
        return 0
    fi

    if [[ "$sub" != "run" && "$sub" != "rescore" ]]; then
        # A held-out split's ids and hashes name memories, which stay off the console: print how many, not which.
        python3 -c 'import json,sys; [print("  %s: %s" % (k, "%d entries" % len(v) if k in ("ids", "hashes") else v)) for k, v in json.load(open(sys.argv[1])).items()]' "$tmp"
        rm -f "$tmp"
        return 0
    fi

    # Saved before the summary runs, so a printing error cannot lose a report the model calls paid for.
    if [[ -n "$out" ]]; then
        mkdir -p "$(dirname "$out")"
        cp "$tmp" "$out"
        echo "==> Full report written to $out"
    fi

    local summary=0
    python3 - "$tmp" <<'PYSUM' || summary=$?
import json, sys
r = json.load(open(sys.argv[1]))
def pct(v):
    return "-" if v is None else "%.1f%%" % (100 * v)
def ratio(x):
    return "%d/%d %s" % (x["hit"], x["total"], pct(x.get("rate")))
print()
if r.get("kind") == "certification":
    print("  certification on split %s (%s set, %d memories), start %.2f, %s, %s, %s"
          % (r["split"], r["set"], r["memories"], r["startingThreshold"], r["cases"], r["guide"], r["schema"]))
    a = r["agreement"]
    print("  agreement: %d/%d blind cases labelled%s" % (a["covered"], a["selected"],
          "" if a["complete"] else " (incomplete)"))
    def power(p):
        return "power 1%%/2%%/3%%: %.3f/%.3f/%.3f" % (p["at1"], p["at2"], p["at3"])
    for m in r["models"]:
        print()
        print("  == %s (%s), %d run(s), %d failed decisions" % (m["model"], m["digest"], m["runs"],
              m["failedDecisions"]))
        t = m["tallies"]
        print("  questions per memory %s; failed-decision share %s" % (
              "-" if t["questionsPerMemory"] is None else "%.1f" % t["questionsPerMemory"], pct(t["failedShare"])))
        for b in t["byQuestions"]:
            print("    %-6s questions: %d memories, %d with a failed decision (%s)" % (b["questions"], b["memories"],
                  b["failed"], pct(b["share"])))
        for tag, x in sorted(t["falsePositiveByTag"].items()):
            print("    false-positive rate %-20s %s" % (tag, ratio(x)))
        print("  rule-written records left out: %d" % t["ruleWrittenLeftOut"])
        s = m.get("sequencing")
        if s:
            for g in [s["terms"]] + s["relations"]:
                th = "-" if g["threshold"] is None else "%.2f" % g["threshold"]
                rl = "-" if g["recallLower"] is None else "%.3f" % g["recallLower"]
                print("    %-16s %-3s at %-4s n %4d k %3d bound %s recall>= %s %s" % (g["name"], g["state"], th,
                      g["n"], g["k"], pct(g["bound"]), rl, power(g["power"])))
            for c in s["classes"]:
                th = "-" if c["threshold"] is None else "%.2f" % c["threshold"]
                print("    class %-10s %-12s at %-4s n %4d k %3d bound %s %s" % (c["name"], c["state"], th, c["n"],
                      c["k"], pct(c["bound"]), power(c["power"])))
            for p in (s.get("written"), s.get("trap")):
                if p:
                    print("    %-16s %s n %4d k %3d bound %s %s" % (p["name"], "pass" if p["passes"] else "FAIL",
                          p["n"], p["k"], pct(p["bound"]), power(p["power"])))
            for b in s["backOff"]:
                print("    back-off %d: %s off (%s %d wrong of %d)" % (b["step"], b["relation"], b["gate"], b["k"],
                      b["n"]))
        sq = m.get("sequences")
        if sq:
            print("  sequences: lineage %s, timeline %s" % (sq["lineageState"], sq["timeline"]))
        ag = m["agreedSample"]
        ch = m["checks"]
        print("  agreed sample: seed %d, share %.2f, %d drawn at %.2f; checks at %.2f: %d marked, %d checked, "
              "disagreement %s" % (ag["seed"], ag["share"], ag["drawn"], ag["drawnAt"], ch["checkShare"],
              ch["marked"], ch["checked"], pct(ch["disagreementRate"])))
        for gate, n in sorted(m["unjudgedByGate"].items()):
            print("    unjudged %-16s %d" % (gate, n))
        v = m["verdict"]
        print("  verdict: %s%s" % (v["status"], "" if not m.get("certificate") else " (%s)" % m["certificate"]))
        for reason in v["reasons"]:
            print("    - %s" % reason)
    print()
    print("  note: %s" % r["sequencesNote"])
    print()
    sys.exit(0)
if r["set"] == "sequences":
    print("  set sequences: %d chains, %d probes, %d runs, configuration %s, %s, schema %s"
          % (r["chains"], r["probes"], r["runs"], r["configurationSource"], r["sequences"], r["schema"]))
    for m in r["models"]:
        print()
        print("  == %s" % m["model"])
        for run in m["runs"]:
            print("  run %d: %d failed decisions, lineage %s, timeline %s" % (run["run"], run["failedDecisions"],
                  run["lineage"]["state"], run["timeline"]))
            for name in ("endToEnd", "goldClaimsModelLineage", "goldClaimsGoldLineage"):
                t = run[name]
                print("        %-22s %d/%d definite wrong (bound %s), %d incomplete, %d probes"
                      % (name, t["definiteWrong"], t["definiteGold"], pct(t["bound"]), t["incomplete"], t["probes"]))
        sc = m.get("spotCheck")
        if sc:
            print("  spot-check: %d chains asked again, %d of %d decisions differ"
                  % (sc["chains"], sc["differing"], sc["decisions"]))
        t = m["lineage"].get("threshold")
        print("  lineage: %s%s; timeline: %s" % (m["lineageState"], "" if t is None else " at %.2f" % t, m["timeline"]))
    print()
    sys.exit(0)
print("  set %s: %d cases, %d runs, recall floor %.2f, schema %s"
      % (r["set"], r["cases"], r["runs"], r["recallFloor"], r["schema"]))
if r.get("unlabelled"):
    print("  unlabelled (skipped): %d" % r["unlabelled"])
for m in r["models"]:
    print()
    print("  == %s" % m["model"])
    for run in m["runs"]:
        s = run["stages"]
        res = s["resolution"]
        print("  run %d stages: candidates %s | overlap %s | typing %s | rejection %s | relation %s | no-relation %s | failures %d"
              % (run["run"], ratio(s["candidateRecall"]), ratio(s["overlap"]), ratio(s["typing"]), ratio(s["rejection"]),
                 ratio(s["relation"]), ratio(s["noRelation"]), s["failures"]))
        print("        resolution: %d mentions -> %d clusters (%d gold), %d false merges of %d attachments (%s, bound %s), B3 P/R %s/%s, pairwise P/R %s/%s"
              % (res["mentions"], res["clusters"], res["goldEntities"], res["falseMerges"], res["attachments"],
                 pct(res.get("falseMergeRate")), pct(res.get("falseMergeBound")),
                 pct(res.get("bcubedPrecision")), pct(res.get("bcubedRecall")),
                 pct(res.get("pairwisePrecision")), pct(res.get("pairwiseRecall"))))
        print("        %5s %7s %6s %5s %5s %5s %5s %5s %7s %7s %8s %s" % ("t", "written", "wrong", "match", "type",
              "dup", "rel", "noise", "recall", "wrong%", "bound", "pass"))
        steps = {st["threshold"]: st for st in run["walk"]["steps"]}
        for p in run["grid"]:
            st = steps.get(p["threshold"], {})
            print("        %5.2f %7d %6d %5d %5d %5d %5d %5d %7s %7s %8s %s" % (p["threshold"], p["written"],
                  p["wrong"], p["wrongMatch"], p["wrongType"], p["wrongDuplicate"], p["wrongRelation"], p["noise"],
                  pct(p.get("recall")), pct(p.get("wrongShare")), pct(st.get("upperBound")),
                  "yes" if st.get("passes") else "no"))
        if run["grid"]:
            print("        rule-written operator terms left out: %d" % run["grid"][0]["ruleWritten"])
        w = run["walk"]
        print("        walk: %s" % ("certified at %.2f" % w["threshold"] if w.get("threshold") is not None
                                    else w.get("failure") or "nothing certified"))
    if "certification" in m:
        sc = m.get("spotCheck")
        if sc:
            print("  spot-check: %d cases asked again, %d of %d decisions differ"
                  % (sc["cases"], sc["differing"], sc["decisions"]))
        c = m["certification"]
        t = c.get("threshold")
        print("  certification: %s%s" % (c["status"], "" if t is None else " at %.2f" % t))
        for reason in c["reasons"]:
            print("    - %s" % reason)
        if c.get("noiseRate") is not None:
            print("    noise rate at threshold: %s" % pct(c["noiseRate"]))
        wrong = m.get("wrongRecords") or []
        print("  wrong records at %.2f (%d), for evals/graph/adjudications.json:" % (m["wrongRecordsAt"], len(wrong)))
        for w in wrong:
            print("    %-6s %-10s %s" % (w["caseId"], w["kind"], w["record"]))
    else:
        c = m["walk"]
        t = c.get("threshold")
        print("  combined walk (information only): %s" % ("%.2f" % t if t is not None else "none"))
        for reason in c["reasons"]:
            print("    - %s" % reason)
a = r.get("agreement")
if a:
    print()
    print("  agreement: %d/%d blind cases labelled%s; entity F1 %s, type kappa %s, relation F1 %s" % (
          a["covered"], a["selected"], "" if a["complete"] else " (incomplete)", pct(a.get("entityF1")),
          "-" if a.get("typeKappa") is None else "%.3f" % a["typeKappa"], pct(a.get("relationF1"))))
mi = r["memoryIntegrity"]
print()
if "present" in mi:
    print("  memoryIntegrity: %d/%d unchanged, %d/%d present" % (mi["unchanged"], mi["checked"], mi["present"],
          mi["checked"]))
else:
    print("  memoryIntegrity: %d/%d unchanged, %d/%d deleted" % (mi["unchanged"], mi["checked"], mi["deleted"],
          mi["checked"]))
    if mi["changed"]:
        print("    CHANGED: " + ", ".join(mi["changed"]))
print()
PYSUM
    rm -f "$tmp"
    return "$summary"
}

# Runs services.evals.EvalRunner over the suites in evals/.  Offline:
# no backend, no model, no DB — so it can run on a laptop mid-edit and costs
# nothing on the serving path.
#
# Invoked as a plain `java -cp`, not through `play`, because the eval classes
# deliberately depend on nothing from the Play runtime; booting the framework
# just to read JSON files would trade a 200 ms command for a multi-second one.
# Drives a suite against a live agent via POST /api/evals/capture and writes the
# recorded run to a file (JCLAW-883). Unlike the offline path below this needs the
# running backend: capturing means real agent turns, which need JPA, a configured
# provider and the tool registry. Scoring what it writes stays offline.
#
# Auth mirrors loadtest — loopback plus the X-Loadtest-Auth header carrying the
# application secret — because it is the same trust boundary: an operator-run
# harness on the local host with no plaintext admin credential to log in with.
do_evals_capture() {
    local out="" agent="" suite="" concurrency="" local_suites=""
    local -a rest=()
    while [[ $# -gt 0 ]]; do
        case "$1" in
            --capture)     out="${2:-}";         shift 2 ;;
            --agent)       agent="${2:-}";       shift 2 ;;
            --suite)       suite="${2:-}";       shift 2 ;;
            --concurrency) concurrency="${2:-}"; shift 2 ;;
            --local)       local_suites=1;       shift   ;;
            *)             rest+=("$1");         shift   ;;
        esac
    done

    if [[ ${#rest[@]} -gt 0 ]]; then
        echo "Error: unknown option(s) for capture: ${rest[*]}"
        usage_evals
        exit 2
    fi
    # The agent is required rather than defaulted: a sweep that silently ran
    # against the operator's working agent is the accident worth designing out.
    if [[ -z "$out" || -z "$agent" || -z "$suite" ]]; then
        echo "Error: --capture needs --agent <name> and --suite <id>."
        usage_evals
        exit 2
    fi

    load_env_file
    local var_name secret
    var_name=$(secret_var_name)
    secret=${!var_name:-}
    if [[ -z "$secret" ]]; then
        echo "Error: $var_name is not set — capture authenticates with it via the"
        echo "       X-Loadtest-Auth header. Generate or rotate via: $0 secret"
        exit 1
    fi

    if ! curl -s -o /dev/null -w '%{http_code}' "http://localhost:$BACKEND_PORT/" | grep -q '^[23]'; then
        echo "Error: Backend is not responding on port $BACKEND_PORT."
        echo "       Start it first: $0 ${DEV_MODE:+--dev }start"
        exit 1
    fi

    local body
    body=$(printf '{"suite":"%s","agent":"%s"' "$suite" "$agent")
    [[ -n "$concurrency" ]] && body+=$(printf ',"concurrency":%s' "$concurrency")
    # Benchmark-derived suites cannot be committed, so they live untracked under
    # evals/local/suites and the backend only reads that directory when asked.
    [[ -n "$local_suites" ]] && body+=',"local":true'
    body+='}'

    echo "==> Capturing suite '$suite' against agent '$agent'..."
    local tmp status
    tmp=$(mktemp)
    status=$(curl -s -o "$tmp" -w '%{http_code}' \
        -H "X-Loadtest-Auth: $secret" \
        -H "Content-Type: application/json" \
        -X POST --data "$body" \
        "http://localhost:$BACKEND_PORT/api/evals/capture")

    if [[ "$status" != "200" ]]; then
        echo "Error: capture failed (HTTP $status)"
        cat "$tmp"
        echo
        rm -f "$tmp"
        exit 1
    fi

    mkdir -p "$(dirname "$out")"
    mv "$tmp" "$out"
    echo "==> Recorded run written to $out"
    echo "    Score it: $0 evals --responses $out --out reports/\$(date +%Y%m%d-%H%M).json"
}

do_evals() {
    cd "$SCRIPT_DIR"

    # --capture drives a live agent, so it goes over HTTP to the running backend
    # rather than through the offline java path below.
    local arg
    for arg in ${EVAL_ARGS[@]+"${EVAL_ARGS[@]}"}; do
        if [[ "$arg" == "--capture" ]]; then
            do_evals_capture ${EVAL_ARGS[@]+"${EVAL_ARGS[@]}"}
            return
        fi
    done

    # The CLI runs from Gradle's compile output, never from precompiled/: a production start
    # runs from precompiled/, and rebuilding it here wiped the classes a running instance
    # still loads on first use (JF-301). compileJava runs every time because a build older
    # than its sources reported on the previous code, confidently (JCLAW-889); up to date
    # it takes about a second, and Jenkins has run it already for precompile.
    local classes="$SCRIPT_DIR/build/classes/java/main"
    if ! ./gradlew --quiet compileJava; then
        echo "Error: compileJava failed, so the eval CLI has no classes to run; see the output above."
        exit 1
    fi

    # Gson ships in the framework's lib/, which is exactly where the H2 jar the
    # reset path needs lives — reuse that resolver rather than re-deriving the
    # play install location (it already handles dist, bundle, and jenv-shim
    # layouts).
    local h2_jar lib_dir
    h2_jar=$(locate_h2_jar || true)
    if [[ -z "$h2_jar" ]]; then
        echo "Error: cannot locate the Play framework lib/ directory (needed for Gson)."
        echo "       Ensure 'play' is on PATH: https://github.com/tsukhani/play1"
        exit 1
    fi
    lib_dir=$(dirname "$h2_jar")

    java -cp "$(native_path "$classes")${CP_SEP}$(native_path "$lib_dir")/*" services.evals.EvalRunner ${EVAL_ARGS[@]+"${EVAL_ARGS[@]}"}
}

# Machine-readable build state: compile errors, test failures and ArchUnit violations as
# one JSON array on stdout (JCLAW-1157). The script owns the option vocabulary — this
# wrapper only checks the toolchains it will reach for. Its exit status is the command's,
# carried out by `set -e`: 1 means diagnostics were reported, not that the wrapper broke.
do_diagnostics() {
    cd "$SCRIPT_DIR"
    # check_node/check_play report on stdout and exit 1; this command reserves stdout for the
    # JSON document and exit 1 for "diagnostics reported", so a missing toolchain is exit 2.
    ( check_node ) >&2 || exit 2
    local arg
    for arg in ${DIAGNOSTICS_ARGS[@]+"${DIAGNOSTICS_ARGS[@]}"}; do
        if [[ "$arg" == "--tests" ]]; then
            ( check_play ) >&2 || exit 2
            break
        fi
    done
    node "$SCRIPT_DIR/bin/diagnostics.mjs" ${DIAGNOSTICS_ARGS[@]+"${DIAGNOSTICS_ARGS[@]}"}
}

# Names the way back when $1, a failed start's log, says H2 could not read the database file, and fails when it
# does not. A file H2 cannot open at all gets the backup first: with one page at a time zeroed in a made-up
# database, a repair got nothing back from 8 of 11 such files, against 3 of 252 with a page damaged further in.
explain_database_damage() {
    if grep -q 'File corrupted while reading record' <<<"$1"; then
        RESTART_FAIL_REASON="the database is damaged and cannot be opened; in a terminal, put back a backup with ${INVOKE} restore, or run ${INVOKE} repair"
        cat >&2 <<EOF
       The database file is damaged, and JClaw cannot open it at all.
       If you have a backup, put it back. Everything newer than the backup is lost:
         ${INVOKE} backup --list
         ${INVOKE} restore <backup id>
         ${INVOKE} start
       Without one, run '${INVOKE} repair' before the start. With this damage a repair often gets nothing back,
       and JClaw then starts empty. It keeps the damaged file in data/ for another attempt.
EOF
    elif grep -q 'File corrupted in chunk' <<<"$1"; then
        RESTART_FAIL_REASON="the database is damaged; run ${INVOKE} repair in a terminal"
        cat >&2 <<EOF
       The database file is damaged. To get JClaw running again:
         ${INVOKE} repair
         ${INVOKE} start
       The repair rebuilds the database from what can still be read, and keeps the damaged file in data/
       until you clean it up. Or put back a backup, which loses everything newer: '${INVOKE} backup --list'
       names them, and '${INVOKE} restore <backup id>' takes the place of the repair.
EOF
    else
        return 1
    fi
}

# A boot failure JClaw explains prints a "What broke:" block (utils.StartupErrorTemplates), and the
# stack traces Play logs after it push that block out of the 20-line tail below. $1 is this start's log.
print_startup_error_block() {
    local block
    block=$(awk '
        index($0, "What broke: ") { $0 = substr($0, index($0, "What broke: ")); buf = ""; lines = 0; capturing = 1 }
        capturing { buf = buf $0 "\n"; lines++ }
        capturing && index($0, "How to retry: ") { last = buf; capturing = 0 }
        capturing && lines > 12 { capturing = 0 }
        END { printf "%s", last }
    ' <<<"$1" 2>/dev/null || true)
    [[ -n "$block" ]] || return 0
    echo "       What JClaw reported:" >&2
    printf '%s\n' "$block" | sed 's/^/         /' >&2
}

# Whether this start is the first of the release an upgrade just installed. Read from the upgrade's status file, not
# passed by it as a flag: the jclaw.sh that runs the upgrade is the release being replaced (JF-977). The version has to
# match too, since a file an upgrade left when it was killed can name a release that was never kept.
upgrade_start_pending() {
    local to
    to=$(LC_ALL=C sed -n 's/^{"phase":"starting",.*"toVersion":"\([^"]*\)".*/\1/p' \
        "$SCRIPT_DIR/logs/upgrade-status.json" 2>/dev/null || true)
    [[ -n "$to" && "$to" == "$(upgrade_current_version || true)" ]]
}

# Ends the first start's longer limit. The upgrade writes its outcome over this, unless it was killed meanwhile, and then
# "starting" would lengthen every later start.
upgrade_start_answered() {
    local file="$SCRIPT_DIR/logs/upgrade-status.json"
    if LC_ALL=C sed 's/^{"phase":"starting"/{"phase":"started"/' "$file" >"$file.tmp" 2>/dev/null; then
        mv -f "$file.tmp" "$file" 2>/dev/null || true
    fi
}

# Block until the backend answers /api/status, so a caller can treat a returned
# start/restart as "reachable" rather than "process launched". Same shape as the
# dev-mode loop in do_start_dev: a JVM that dies during startup fails now, not
# after the full timeout, and a timeout leaves nothing running that `start`
# would then refuse to replace as "already running". The caller's system_out_from
# is system.out's size before the start.
wait_for_backend_ready() {
    if ! command -v curl >/dev/null 2>&1; then
        echo "    (curl not found — not waiting for the backend to answer)"
        return 0
    fi
    echo "==> Waiting for the backend to answer on port ${BACKEND_PORT}..."
    local budget=120 upgraded=false deadline pid log
    if upgrade_start_pending; then
        budget=$UPGRADE_START_BUDGET
        upgraded=true
    fi
    deadline=$((SECONDS + budget))
    while true; do
        pid=$(cat "$SCRIPT_DIR/server.pid" 2>/dev/null || true)
        if [[ -n "$pid" ]] && ! kill -0 "$pid" 2>/dev/null; then
            echo "Error: Play backend exited during startup (pid $pid no longer alive)." >&2
            RESTART_FAIL_REASON="JClaw exited while it was starting"
            log=$(system_out_since "${system_out_from:-0}")
            explain_database_damage "$log" || print_startup_error_block "$log"
            echo "       Last lines of logs/system.out:" >&2
            tail -20 "$SCRIPT_DIR/logs/system.out" 2>/dev/null | sed 's/^/         /' >&2
            rm -f "$SCRIPT_DIR/server.pid"
            return 1
        fi
        if curl -fs -m 5 -o /dev/null "http://localhost:${BACKEND_PORT}/api/status" 2>/dev/null; then
            if [[ "$upgraded" == true ]]; then upgrade_start_answered; fi
            return 0
        fi
        # A short poll, because the first answer is when start returns; a 1 s sleep added up to a second.
        sleep 0.2
        if (( SECONDS >= deadline )); then
            echo "Error: backend did not answer on port ${BACKEND_PORT} within $budget seconds." >&2
            RESTART_FAIL_REASON="JClaw did not answer within $budget seconds"
            explain_database_damage "$(system_out_since "${system_out_from:-0}")" || true
            echo "       Check logs/system.out for details." >&2
            [[ -n "$pid" ]] && kill_tree "$pid"
            rm -f "$SCRIPT_DIR/server.pid"
            return 1
        fi
    done
}

# Whether :$FRONTEND_PORT is JClaw's dev server: one this script started (a live frontend.pid), or one
# started by hand that answers /api/status with JClaw's payload. Any other project's dev server can hold
# the port, and taking it for JClaw fails the run before a single spec.
frontend_is_jclaw() {
    if [[ -f "$SCRIPT_DIR/$FRONTEND_PID_FILE" ]] && kill -0 "$(cat "$SCRIPT_DIR/$FRONTEND_PID_FILE")" 2>/dev/null; then
        return 0
    fi
    curl -fs -m 5 "http://localhost:$FRONTEND_PORT/api/status" 2>/dev/null | grep -q '"applicationVersion"'
}

# Confirm the resolved target answers before handing the suite a base URL.
#
# Separate from wait_for_backend_ready because this one follows whichever base
# URL was detected, including the dev server on :3000, and because holding the
# port is not the same as answering on it (JCLAW-1139).
wait_for_e2e_target() {
    local base="$1"
    echo "==> Waiting for $base to answer..."
    if ! curl -fs -m 120 --retry 40 --retry-delay 3 --retry-all-errors \
              --retry-connrefused -o /dev/null "$base/api/status"; then
        echo "Error: $base holds the port but never answered /api/status." >&2
        echo "       Refusing to run — a booting server fails every spec the same way," >&2
        echo "       which is indistinguishable from a real regression." >&2
        return 1
    fi
}

# Run the Playwright e2e suite against an already-running server. Kept out of
# `test` and out of Jenkins deliberately (see frontend/playwright.config.ts):
# it needs a live server and a real admin credential, so it is a local UAT
# safety net rather than a merge gate. This wrapper exists because all three
# of those prerequisites failed silently when the suite went unrun for months.
do_e2e() {
    cd "$SCRIPT_DIR"
    load_env_file

    local base="${JCLAW_E2E_BASE_URL:-}"
    if [[ -z "$base" ]]; then
        if port_answers "$FRONTEND_PORT" && frontend_is_jclaw; then
            base="http://localhost:$FRONTEND_PORT"
        elif port_answers "$BACKEND_PORT"; then
            if port_answers "$FRONTEND_PORT"; then
                echo "==> :$FRONTEND_PORT is held by something other than JClaw; using :$BACKEND_PORT."
            fi
            base="http://localhost:$BACKEND_PORT"
        else
            echo "Error: no JClaw server is listening on :$FRONTEND_PORT or :$BACKEND_PORT." >&2
            echo "       The e2e specs connect to a running server rather than starting one." >&2
            echo "         ${INVOKE} start          # production, SPA served on :$BACKEND_PORT" >&2
            echo "         ${INVOKE} --dev start    # dev, Nuxt on :$FRONTEND_PORT" >&2
            return 1
        fi
    fi

    if [[ -z "${JCLAW_ADMIN_PASSWORD:-}" ]]; then
        echo "Error: JCLAW_ADMIN_PASSWORD is not set — the suite signs in as admin" >&2
        echo "       before any spec runs, and the built-in default fails the" >&2
        echo "       password policy on a real install." >&2
        echo "       Set it in certs/.env (gitignored, alongside PLAY_SECRET):" >&2
        echo "         JCLAW_ADMIN_PASSWORD=your-admin-password" >&2
        echo "       Not in conf/application.conf — that file is tracked and ships" >&2
        echo "       to both remotes, one of which is public." >&2
        return 1
    fi

    # Playwright pins a browser build per package version, so an unattended
    # dependency bump leaves the cache behind and the suite cannot launch at
    # all. Idempotent and near-instant once the matching build is present.
    # Same probe start/test run: pnpm 12 lives in $PNPM_HOME/bin, which a shell
    # whose rc was never re-sourced cannot see.
    check_pnpm
    echo "==> Reconciling the Playwright browser build..."
    # An install deletes every browser build no live .links entry names, and the Java Playwright's entry
    # points at a driver it unpacked to a temp directory, so this removed the build its tests pin (JF-463).
    (cd "$SCRIPT_DIR/frontend" && PLAYWRIGHT_SKIP_BROWSER_GC=1 pnpm exec playwright install chromium) || return 1

    wait_for_e2e_target "$base" || return 1

    echo ""
    echo "==> Running e2e against $base"
    (cd "$SCRIPT_DIR/frontend" && JCLAW_E2E_BASE_URL="$base" pnpm test:e2e)
}

# ─── Consolidated test runner ───

# Over the JUnit XML reports Gradle's test task writes to $1, one per class, prints "<classes passed> <classes
# failed> <tests>": a class whose testsuite counts a failure or an error has failed. No reports count zero.
junit_counts() {
    local reports=() f
    for f in "$1"/TEST-*.xml; do
        if [[ -f "$f" ]]; then reports+=("$f"); fi
    done
    if [[ ${#reports[@]} -eq 0 ]]; then
        echo "0 0 0"
        return 0
    fi
    awk '
        function attr(name) {
            if (match($0, " " name "=\"[0-9]+\"")) return substr($0, RSTART + length(name) + 3, RLENGTH - length(name) - 4) + 0
            return 0
        }
        FNR == 1 { seen = 0 }
        !seen && /<testsuite / {
            seen = 1
            tests += attr("tests")
            if (attr("failures") + attr("errors") > 0) failed++; else passed++
        }
        END { printf "%d %d %d\n", passed, failed, tests }
    ' "${reports[@]}"
}

# Runs the pre-push validation suite: backend tests (Gradle's test task,
# the fork's JUnit Platform runner), frontend tests (pnpm test), and
# frontend quality gates (stylelint, lint, typecheck). Streams each check's
# output and prints a consolidated summary at the end. Continues past
# failures so the user sees every result in one round-trip — the whole
# point of this subcommand. Exits non-zero if any check failed so CI/git
# hooks can depend on it.
do_test() {
    cd "$SCRIPT_DIR"
    mkdir -p "$SCRIPT_DIR/logs"
    local backend_log="$SCRIPT_DIR/logs/test-backend.log"
    local frontend_log="$SCRIPT_DIR/logs/test-frontend.log"
    local stylelint_log="$SCRIPT_DIR/logs/test-stylelint.log"
    local lint_log="$SCRIPT_DIR/logs/test-lint.log"
    local typecheck_log="$SCRIPT_DIR/logs/test-typecheck.log"
    local backend_rc=0 frontend_rc=0 stylelint_rc=0 lint_rc=0 typecheck_rc=0
    local t0 backend_elapsed frontend_elapsed stylelint_elapsed lint_elapsed typecheck_elapsed
    local backend_passed=0 backend_failed=0 backend_tests=0 frontend_summary

    # Sub-second timing. Bash 3.2 (Apple's frozen build) lacks $EPOCHREALTIME,
    # but BSD `date +%s.%N` gives microsecond resolution on Darwin 25, and awk
    # handles the float subtraction. Without this, integer $SECONDS arithmetic
    # collapses sub-2s steps to 0s and drifts ±1s on everything else.
    _now() { date +%s.%N; }
    _elapsed() { awk -v a="$1" -v b="$(date +%s.%N)" 'BEGIN { printf "%.1f", b - a }'; }

    # JCLAW-1277: the live-browser tests run wherever Playwright's headless Chromium is installed, so this
    # gate and the pre-push hook that calls it run the same tests. An explicit JCLAW_PLAYWRIGHT_TEST=0 opts out.
    # Only the build the Java Playwright pins launches, so another cached revision does not count (JF-452).
    if [[ -z "${JCLAW_PLAYWRIGHT_TEST:-}" ]]; then
        local pw_state pw_rc=0
        pw_state=$(node "$SCRIPT_DIR/bin/playwright-chromium.mjs" 2>&1) || pw_rc=$?
        case "$pw_rc" in
            0) export JCLAW_PLAYWRIGHT_TEST=1
               echo "==> ${pw_state}: running the live-browser tests too." ;;
            1) echo "==> ${pw_state}: the live-browser tests stay skipped. ./gradlew playwrightInstall installs it." ;;
            *) echo "==> Cannot tell whether Playwright's Chromium is installed (${pw_state}): the live-browser tests stay skipped." ;;
        esac
    fi

    # The pre-push hook narrows the run (bin/select-tests.mjs): JCLAW_TEST_BACKEND is "none" or a comma-separated
    # class list, and JCLAW_TEST_FRONTEND=0 skips the four frontend checks. Unset, both run in full.
    local backend_scope="${JCLAW_TEST_BACKEND:-all}"
    local run_frontend="${JCLAW_TEST_FRONTEND:-1}"
    local backend_skipped=0 frontend_skipped=0
    [[ "$backend_scope" == "none" ]] && backend_skipped=1
    [[ "$run_frontend" == "0" ]] && frontend_skipped=1

    t0=$(_now)
    if [[ "$backend_skipped" == 1 ]]; then
        echo "==> Backend tests skipped: the change reaches none."
        backend_elapsed=0
    else
    # A report an earlier run left, of a class since deleted or outside this selection, would count as this run's.
    rm -rf "$SCRIPT_DIR/build/test-results/test"
    # --rerun: Gradle skips a test task whose inputs are unchanged, and the suite also reads files that are none of
    # them (jclaw.sh, bin/, the docs).
    local -a gradle_args=(test --rerun)
    local -a classes=()
    local cls
    if [[ "$backend_scope" == "all" ]]; then
        echo "==> Running backend tests (./gradlew test)..."
    else
        IFS=',' read -r -a classes <<< "$backend_scope"
        for cls in "${classes[@]}"; do
            gradle_args+=(--tests "$cls")
        done
        echo "==> Running the ${#classes[@]} selected backend test classes..."
    fi
    set +e
    ./gradlew "${gradle_args[@]}" 2>&1 | tee "$backend_log"
    backend_rc=${PIPESTATUS[0]}
    set -e
    read -r backend_passed backend_failed backend_tests <<< "$(junit_counts "$SCRIPT_DIR/build/test-results/test")"
    # Gradle's exit status is the verdict; a failed report, or a run that left none, overrules a 0 all the same.
    if [[ "$backend_failed" -gt 0 || "$backend_passed" -eq 0 ]]; then
        backend_rc=1
    fi
    backend_elapsed=$(_elapsed "$t0")
    fi

    if [[ "$frontend_skipped" == 1 ]]; then
        echo ""
        echo "==> Frontend checks skipped: the change touches nothing they build from."
        frontend_elapsed=0; stylelint_elapsed=0; lint_elapsed=0; typecheck_elapsed=0
    else
    echo ""
    echo "==> Running frontend tests (pnpm test)..."
    t0=$(_now)
    set +e
    # JCLAW-680: clean-prepare before vitest so the suite can't false-green
    # against a stale .nuxt / vite transform cache — the class of failure that
    # slipped a broken settings.vue past the local pre-push but failed the clean
    # CI build. Regenerating codegen makes the local gate match Jenkins (~15s).
    # `pnpm exec`, not `npx`: npx resolves nuxi from its own cache when the tree has
    # no node_modules (a fresh worktree), and that copy cannot resolve @nuxt/kit from
    # the project — prepare then fails and && skips the suite, leaving .nuxt deleted
    # so the later lint leg fails too. pnpm exec installs first, then runs the
    # project's own nuxi.
    (cd "$SCRIPT_DIR/frontend" && rm -rf .nuxt node_modules/.vite && pnpm exec nuxi prepare && pnpm test) 2>&1 | tee "$frontend_log"
    frontend_rc=${PIPESTATUS[0]}
    set -e
    frontend_elapsed=$(_elapsed "$t0")

    echo ""
    echo "==> Running frontend stylelint..."
    t0=$(_now)
    set +e
    (cd "$SCRIPT_DIR/frontend" && pnpm stylelint) 2>&1 | tee "$stylelint_log"
    stylelint_rc=${PIPESTATUS[0]}
    set -e
    stylelint_elapsed=$(_elapsed "$t0")

    echo ""
    echo "==> Running frontend lint (eslint)..."
    t0=$(_now)
    set +e
    (cd "$SCRIPT_DIR/frontend" && pnpm lint) 2>&1 | tee "$lint_log"
    lint_rc=${PIPESTATUS[0]}
    set -e
    lint_elapsed=$(_elapsed "$t0")

    echo ""
    echo "==> Running frontend typecheck (vue-tsc)..."
    t0=$(_now)
    set +e
    (cd "$SCRIPT_DIR/frontend" && pnpm typecheck) 2>&1 | tee "$typecheck_log"
    typecheck_rc=${PIPESTATUS[0]}
    set -e
    typecheck_elapsed=$(_elapsed "$t0")
    fi

    # Extract human-readable counts for the summary. Each grep is shielded
    # with `|| true` so a missing match under `set -e` + `pipefail` doesn't
    # tank the whole function before we get to print the verdict.
    # Vitest emits ANSI color escapes even when teed to a file, so strip them
    # once before line-anchored matching. Pull files count, tests count, and
    # Vitest's self-reported Duration so the summary tracks what the user saw
    # live — the script's own elapsed includes pnpm/node startup (≈2s) which
    # makes a 3.89s test run look like 6s.
    frontend_clean=$(sed $'s/\x1b\\[[0-9;]*m//g' "$frontend_log" 2>/dev/null || true)
    frontend_files=$(printf '%s\n' "$frontend_clean" | grep -E "^[[:space:]]+Test Files[[:space:]]" | tail -1 | grep -oE '\([0-9]+\)$' | tr -d '()' || true)
    frontend_tests=$(printf '%s\n' "$frontend_clean" | grep -E "^[[:space:]]+Tests[[:space:]]" | tail -1 | grep -oE '\([0-9]+\)$' | tr -d '()' || true)
    frontend_duration=$(printf '%s\n' "$frontend_clean" | grep -E "^[[:space:]]+Duration[[:space:]]" | tail -1 | sed -E 's/.*Duration[[:space:]]+([0-9.]+s).*/\1/' || true)
    if [[ -n "$frontend_files" && -n "$frontend_tests" && -n "$frontend_duration" ]]; then
        frontend_summary="(${frontend_files} files, ${frontend_tests} tests, ${frontend_duration})"
    else
        frontend_summary="(summary unavailable, ${frontend_elapsed}s)"
    fi

    echo ""
    echo "────────────────────────────────────────────────────────────"
    echo " jclaw test summary"
    echo "────────────────────────────────────────────────────────────"
    if [[ "$backend_skipped" == 1 ]]; then
        printf " backend  : SKIPPED (the change reaches no backend test)\n"
    elif [[ "$backend_rc" -eq 0 ]]; then
        printf " backend  : PASSED  (%s classes, %s tests, %ss)\n" "$backend_passed" "$backend_tests" "$backend_elapsed"
    else
        printf " backend  : FAILED  (%s classes passed / %s failed, %ss)\n" \
            "$backend_passed" "$backend_failed" "$backend_elapsed"
        echo "            log: $backend_log"
        echo "            report: $SCRIPT_DIR/build/reports/tests/test/index.html"
    fi
    if [[ "$frontend_skipped" == 1 ]]; then
        printf " frontend : SKIPPED (stylelint, lint and typecheck too: no frontend input changed)\n"
    elif [[ "$frontend_rc" -eq 0 ]]; then
        printf " frontend : PASSED  %s\n" "$frontend_summary"
    else
        printf " frontend : FAILED  %s\n" "$frontend_summary"
        echo "            log: $frontend_log"
    fi
    if [[ "$frontend_skipped" == 0 ]]; then
    if [[ "$stylelint_rc" -eq 0 ]]; then
        printf " stylelint: PASSED  (%ss)\n" "$stylelint_elapsed"
    else
        printf " stylelint: FAILED  (%ss)\n" "$stylelint_elapsed"
        echo "            log: $stylelint_log"
    fi
    if [[ "$lint_rc" -eq 0 ]]; then
        printf " lint     : PASSED  (%ss)\n" "$lint_elapsed"
    else
        printf " lint     : FAILED  (%ss)\n" "$lint_elapsed"
        echo "            log: $lint_log"
    fi
    if [[ "$typecheck_rc" -eq 0 ]]; then
        printf " typecheck: PASSED  (%ss)\n" "$typecheck_elapsed"
    else
        printf " typecheck: FAILED  (%ss)\n" "$typecheck_elapsed"
        echo "            log: $typecheck_log"
    fi
    fi
    echo "────────────────────────────────────────────────────────────"

    if [[ "$backend_rc" -ne 0 || "$frontend_rc" -ne 0 || "$stylelint_rc" -ne 0 || "$lint_rc" -ne 0 || "$typecheck_rc" -ne 0 ]]; then
        exit 1
    fi
}

# What a failed do_check step should send the reader to.
check_hint() {
    case "$1" in
        spotless)
            # spotlessCheck exits non-zero for anything that stops the build, including failures during
            # Gradle *configuration* that run no Spotless task at all: the .play-version/fork-mismatch
            # guard in build.gradle.kts is one. Reporting every such exit as import drift sent the
            # v0.17.8 release chasing a spotlessApply that could not have fixed it.
            if grep -q 'format violations' "$2"; then
                echo "    Import drift in app/ or test/: run ./gradlew spotlessApply, then commit again." >&2
            else
                echo "    spotlessCheck failed without reporting format violations." >&2
                echo "    See the Gradle output above for the real cause; spotlessApply will not fix it." >&2
            fi
            ;;
        compile)
            if grep -q '\[NullAway\]' "$2"; then
                echo "    Annotate the nullable contract (@Nullable / @NullMarked), then commit again." >&2
            fi
            ;;
        wildcards)
            echo "    Replace them with explicit imports, then commit again." >&2
            ;;
    esac
}

# One do_check step: its output goes to logs/check-<name>.log, and to stderr when it fails.
check_step() {
    local name="$1" log="$SCRIPT_DIR/logs/check-$1.log" t0 elapsed rc=0
    shift
    t0=$(date +%s.%N)
    "$@" > "$log" 2>&1 || rc=$?
    elapsed=$(awk -v a="$t0" -v b="$(date +%s.%N)" 'BEGIN { printf "%.1f", b - a }')
    if [[ "$rc" -eq 0 ]]; then
        printf ' %-10s: PASSED  (%ss)\n' "$name" "$elapsed"
    elif [[ "$rc" -eq "$CHECK_SKIPPED" ]]; then
        printf ' %-10s: SKIPPED (%s)\n' "$name" "$(head -1 "$log")"
    else
        printf ' %-10s: FAILED  (%ss)\n' "$name" "$elapsed"
        cat "$log" >&2
        check_hint "$name" "$log"
        CHECK_FAILED=1
    fi
}

# A step whose tool is not installed exits with this, outside any code the tools themselves use, and is reported as
# skipped: the Mac /release-check runs on has them all, and a clone or sandbox without one still gets the rest (JF-446).
CHECK_SKIPPED=99

check_ruff() {
    command -v ruff >/dev/null 2>&1 || { echo "ruff is not installed"; return "$CHECK_SKIPPED"; }
    local dir rc=0
    # Each sidecar's own pyproject.toml extends sidecar/ruff-shared.toml.
    for dir in "$SCRIPT_DIR"/sidecar/*/; do
        [[ -f "$dir/pyproject.toml" ]] || continue
        (cd "$dir" && ruff check --quiet . && ruff format --check --quiet .) || rc=1
    done
    return "$rc"
}

# Every tracked shell script: the *.sh files, jclaw.sh, and the git hooks, which carry no extension.
shell_scripts() {
    local f
    for f in $(git -C "$SCRIPT_DIR" ls-files '*.sh' jclaw.sh .githooks); do
        case "$f" in
            *.sh) echo "$f" ;;
            *) head -1 "$SCRIPT_DIR/$f" | grep -q -E '^#!.*(ba)?sh' && echo "$f" ;;
        esac
    done
}

check_shellcheck() {
    command -v shellcheck >/dev/null 2>&1 || { echo "shellcheck is not installed"; return "$CHECK_SKIPPED"; }
    # Warnings and errors fail; info and style notes do not. Each script's shebang picks its dialect.
    shell_scripts | sort -u | (cd "$SCRIPT_DIR" && xargs shellcheck --severity=warning)
}

check_eslint_bin() {
    local eslint="$SCRIPT_DIR/frontend/node_modules/.bin/eslint"
    [[ -x "$eslint" ]] || { echo "frontend/node_modules is not installed"; return "$CHECK_SKIPPED"; }
    (cd "$SCRIPT_DIR" && "$eslint" --config bin/eslint.config.mjs bin)
}

check_wildcard_imports() {
    local found
    # A module import (Java 25, JEP 511) brings in every package the module exports: a wildcard under another name.
    found=$(grep -rlE -e '^import (static )?[a-z][[:alnum:]_.]*\.\*;' -e '^import module ' app/ test/ 2>/dev/null || true)
    [[ -z "$found" ]] && return 0
    echo "Wildcard imports are banned in app/ and test/, module imports included. Found in:"
    echo "$found"
    return 1
}

frontend_script() {
    (cd "$SCRIPT_DIR/frontend" && pnpm "$@")
}

# The fast tier: what fails without running a test. Every step runs, so one pass names everything to fix. The
# pre-push hook and the factory's gate call it with --backend-only, since a frontend check belongs to their own gates.
do_check() {
    cd "$SCRIPT_DIR"
    mkdir -p "$SCRIPT_DIR/logs"
    CHECK_FAILED=0
    check_step wildcards check_wildcard_imports
    check_step spotless ./gradlew --quiet spotlessCheck
    # JCLAW-1149: Play's own javac compile loads no javac plugin (-proc:none), so the Gradle compileJava is the only place NullAway runs.
    # compileTestJava carries test/'s gates (JF-1320's idiom checks, MustBeClosed, doclint): without it they fail only in a test run.
    check_step compile ./gradlew --quiet compileJava compileTestJava
    check_step ruff check_ruff
    check_step shellcheck check_shellcheck
    check_step eslint-bin check_eslint_bin
    if [[ "$BACKEND_ONLY" != true ]]; then
        # The typecheck reads the generated .nuxt, which a fresh tree does not have.
        [[ -d "$SCRIPT_DIR/frontend/.nuxt" ]] || check_step prepare frontend_script exec nuxi prepare
        check_step eslint frontend_script lint
        check_step stylelint frontend_script stylelint
        check_step typecheck frontend_script typecheck
    fi
    [[ "$CHECK_FAILED" -eq 0 ]] || exit 1
}

do_check_arch() {
    local rules
    rules=$(node "$SCRIPT_DIR/bin/select-tests.mjs" --rules)
    # land adds the branch's own test classes, for one Gradle start.
    JCLAW_TEST_BACKEND="$rules${JCLAW_TEST_ALSO:+,$JCLAW_TEST_ALSO}" JCLAW_TEST_FRONTEND=0 do_test
}

land_refuse() {
    echo "Not landed: $1" >&2
    exit 1
}

# Whether the branch in worktree $1 changes a frontend input, by its own list. An answer that cannot be had counts as
# yes, so the frontend checks run.
land_touches_frontend() {
    [[ "$(cd "$1" && node bin/frontend-inputs.mjs refs/heads/main 2>/dev/null || true)" != NONE ]]
}

# One check, run by the branch's own jclaw.sh in its worktree, so its tip is what is checked.
land_step() {
    local wt="$1" log="$1/logs/land-$2.log" rc=0 logs failed=""
    shift
    mkdir -p "$wt/logs"
    echo "==> ${INVOKE} $* in $wt"
    (cd "$wt" && ./jclaw.sh "$@") 2>&1 | tee "$log" || rc=$?
    [[ "$rc" -eq 0 ]] && return 0
    if [[ "$1" == check ]]; then
        logs=$(awk -v dir="$wt/logs" '/^ [a-z-]+ *: FAILED/ { sub(/ *:.*/, ""); print "  " dir "/check-" substr($0, 2) ".log" }' "$log")
    else
        logs="  $wt/logs/test-backend.log"
        # Gradle names a failed test hundreds of lines above the end of its output.
        failed=$(sed -n 's/^\([^ ]* > .*\) FAILED$/  \1/p' "$log")
    fi
    [[ -n "$logs" ]] || logs="  $log"
    land_refuse "${INVOKE} $1 failed on $LAND_BRANCH, and main has not moved. The failing step's log:"$'\n'"$logs${failed:+$'\n'Its failed tests:$'\n'$failed}"
}

# Sonar on the Java files the branch in worktree $1 changes (JF-1810). Exit 3 is Sonar out of reach: Jenkins runs it.
land_sonar() {
    local rc=0
    (cd "$1" && node bin/land-checks.mjs sonar ${LAND_SONAR_ACCEPT:+--accept "$LAND_SONAR_ACCEPT"}) || rc=$?
    [[ "$rc" -eq 0 || "$rc" -eq 3 ]] && return 0
    land_refuse "Sonar's check failed on $LAND_BRANCH, for the reason above, and main has not moved. Fix each issue it names. For one where Sonar is wrong, land with --sonar-accept <rule>, then mark it with /sonar once Jenkins has analysed main."
}

# Lands a ticket's branch, or a command's worktree branch, on main (JF-1580). The fast-forward takes the commit the
# checks ran on, so one made on the branch meanwhile is not landed unchecked.
do_land() {
    local branch="$LAND_BRANCH" list main_root wt tip dirty tests started="$SECONDS"
    local -a check=(check --backend-only)
    [[ -n "$branch" ]] || { usage_land >&2; exit 1; }
    [[ -z "$LAND_SONAR_ACCEPT" || "$LAND_SONAR_ACCEPT" =~ ^java:S[0-9]+(,java:S[0-9]+)*$ ]] \
        || land_refuse "--sonar-accept takes Sonar's rule keys, such as java:S2160, with commas between them."
    tip=$(/usr/bin/git -C "$SCRIPT_DIR" rev-parse --verify --quiet "refs/heads/$branch^{commit}" || true)
    [[ -n "$tip" ]] || land_refuse "there is no branch $branch."
    if /usr/bin/git -C "$SCRIPT_DIR" merge-base --is-ancestor "$tip" refs/heads/main; then
        echo "$branch is already on main: nothing to land."
        return 0
    fi
    list=$(/usr/bin/git -C "$SCRIPT_DIR" worktree list --porcelain) || land_refuse "git cannot list the worktrees."
    main_root=$(awk '/^worktree / { print substr($0, 10); exit }' <<< "$list")
    wt=$(awk -v ref="branch refs/heads/$branch" '/^worktree / { w = substr($0, 10) } $0 == ref { print w; exit }' <<< "$list")
    [[ -n "$wt" && "$wt" != "$main_root" ]] || land_refuse "$branch has no worktree of its own to check it in."
    [[ "$(/usr/bin/git -C "$main_root" symbolic-ref --quiet --short HEAD || true)" == main ]] \
        || land_refuse "the main checkout $main_root is not on main."
    dirty=$(/usr/bin/git -C "$wt" status --porcelain) || land_refuse "git cannot read the status of $wt."
    [[ -z "$dirty" ]] || land_refuse "$wt has uncommitted changes: commit them first."$'\n'"$dirty"
    /usr/bin/git -C "$main_root" merge-base --is-ancestor refs/heads/main "$tip" \
        || land_refuse "main is not an ancestor of $branch: rebase it onto main, rerun the tests it touches, and land again."
    if land_touches_frontend "$wt"; then check=(check); fi
    land_step "$wt" "${check[@]}"
    land_sonar "$wt"
    tests=$(cd "$wt" && node bin/land-checks.mjs tests) || land_refuse "the tests $branch changes cannot be listed."
    if [[ -n "$tests" ]]; then
        echo "==> With check-arch, the tests the branch changes: ${tests//,/, }"
        (cd "$wt" && node bin/land-checks.mjs wait) || land_refuse "another test run on this machine has not ended: land again once it has."
    fi
    JCLAW_TEST_ALSO="$tests" land_step "$wt" check-arch
    (cd "$wt" && node bin/land-checks.mjs factory) \
        || land_refuse "the software factory's own checks did not pass on $branch, for the reason above, and main has not moved."
    [[ "$(/usr/bin/git -C "$main_root" rev-parse "refs/heads/$branch" || true)" == "$tip" ]] \
        || land_refuse "$branch moved during the checks: land it again."
    /usr/bin/git -C "$main_root" merge-base --is-ancestor refs/heads/main "$tip" \
        || land_refuse "main moved during the checks: rebase $branch onto main, rerun the tests it touches, and land again."
    /usr/bin/git -C "$main_root" merge --ff-only "$tip" \
        || land_refuse "the fast-forward failed, for the reason git gave above. If uncommitted edits in $main_root block it, they are another session's: stop and ask, and never stash, commit or discard them."
    echo "Landed $branch: main is at $tip, after $((SECONDS - started)) s."
    echo "Once you are done with it: /usr/bin/git worktree remove $wt && /usr/bin/git branch -d $branch"
    # Jenkins tests main between releases (JF-1620). The branch has landed whatever this says.
    if [[ -f "$main_root/bin/main-build.mjs" ]]; then
        (cd "$main_root" && node bin/main-build.mjs landed) || true
    fi
}

# Emit a shell completion script for `jclaw` (the installed shim) and `jclaw.sh`.
# The completable command + option lists track this install's audience, so a
# dist exposes the end-user surface and a developer clone the full one — driven
# by is_developer_clone, the same gate the parser and usage banners use.
do_completion() {
    # (name description) pairs — names feed bash, name:desc feed zsh. Order is
    # most-used first so the menu reads sensibly.
    local -a pairs=(
        start    "Start JClaw"
        stop     "Stop the running instance"
        restart  "Stop and start (restart)"
        status   "Show whether it is running"
        logs     "Tail the application log"
        upgrade  "Install the newest release in place"
        https    "Enable HTTPS (generate cert+key)"
        no-https "Disable HTTPS"
        secret   "Generate or rotate the application secret"
        reset    "Clear the admin password hash"
        backup   "Back up the database"
        restore  "Replace the database with a backup"
        repair   "Rebuild a damaged database"
        compact  "Remove old credential copies from the database file"
        db-clean "Delete the files a repair left behind"
        db-status "Database size, health and backups"
    )
    if is_developer_clone; then
        pairs+=(
            setup         "One-time per-clone bootstrap"
            init-worktree "Per-worktree bootstrap"
            loadtest      "Run the load-test harness"
            scrapetest    "Run the scrape corpus against one rung"
            grapheval     "Certify graph-extraction decision models"
            evals         "Validate or score the eval dataset"
            diagnostics   "Report build and test failures as JSON"
            check         "Run what fails without running a test"
            check-arch    "Run the ArchUnit and conformance tests"
            land          "Check a branch and fast-forward main to it"
            test          "Run backend + frontend tests"
            e2e           "Run the Playwright end-to-end suite"
            dist          "Build the developer-distribution zip"
            bundle        "Build the self-contained bundle zip"
        )
    fi
    pairs+=(
        completion "Print a shell completion script"
        shim       "Relink the jclaw command to this install"
        uninstall  "Remove JClaw and undo completion"
        help       "Show usage"
    )

    local names="" i
    for ((i=0; i<${#pairs[@]}; i+=2)); do names+="${pairs[i]} "; done
    names="${names% }"
    local opts="--backend-port --check --version --yes --help"
    is_developer_clone && opts="--dev --backend-port --frontend-port --help"

    case "$COMPLETION_SHELL" in
        bash)      _completion_bash "$names" "$opts" ;;
        zsh)       _completion_zsh "${pairs[@]}" ;;
        install)   _completion_install "$names" "$opts" "${pairs[@]}" ;;
        uninstall) _completion_uninstall ;;
        "")        echo "Usage: ${INVOKE} completion <bash|zsh|install|uninstall>" >&2; exit 1 ;;
        *)         echo "Error: unknown target '$COMPLETION_SHELL' (expected bash, zsh, install, or uninstall)." >&2; exit 1 ;;
    esac
}

# Bash completer. $1 = space-separated command names, $2 = option list. Registers
# for both `jclaw` and `jclaw.sh`. Resolves the already-typed subcommand by scan
# (so `jclaw --backend-port 8080 <TAB>` still offers commands), then: bash/zsh
# after `completion`, commands after `help`, options for a leading dash, else
# the command list. No dependency on the bash-completion package.
_completion_bash() {
    cat <<EOF
# jclaw(1) bash completion — generated by \`jclaw completion bash\`.
_jclaw() {
    local cur prev cmd="" i
    cur="\${COMP_WORDS[COMP_CWORD]}"
    prev="\${COMP_WORDS[COMP_CWORD-1]}"
    local commands="$1"
    local options="$2"
    for ((i=1; i<COMP_CWORD; i++)); do
        case " \$commands " in *" \${COMP_WORDS[i]} "*) cmd="\${COMP_WORDS[i]}"; break ;; esac
    done
    if [[ "\$cmd" == completion && "\$prev" == completion ]]; then
        COMPREPLY=( \$(compgen -W "bash zsh" -- "\$cur") ); return
    fi
    if [[ "\$cmd" == help ]]; then
        COMPREPLY=( \$(compgen -W "\$commands" -- "\$cur") ); return
    fi
    if [[ "\$cur" == -* ]]; then
        COMPREPLY=( \$(compgen -W "\$options" -- "\$cur") ); return
    fi
    if [[ -z "\$cmd" ]]; then
        COMPREPLY=( \$(compgen -W "\$commands" -- "\$cur") ); return
    fi
}
complete -F _jclaw jclaw jclaw.sh
EOF
}

# Zsh completer. Args are the (name desc) pairs. Works both as an fpath autoload
# file (#compdef) and via \`source <(jclaw completion zsh)\` — the funcstack guard
# picks the right registration path (the docker/podman idiom).
_completion_zsh() {
    local entries="" name desc
    while [[ $# -gt 0 ]]; do
        name="$1"; desc="$2"; shift 2
        entries="${entries}        '${name}:${desc}'"$'\n'
    done
    cat <<EOF
#compdef jclaw jclaw.sh
# jclaw(1) zsh completion — generated by \`jclaw completion zsh\`.
_jclaw() {
    local curcontext="\$curcontext" state line
    typeset -A opt_args
    local -a _jclaw_cmds
    _jclaw_cmds=(
$entries    )
    _arguments -C '1: :->cmd' '*:: :->args'
    case "\$state" in
        cmd) _describe -t commands 'jclaw command' _jclaw_cmds ;;
        args)
            case "\$line[1]" in
                completion) _values 'shell' bash zsh ;;
                help)       _describe -t commands 'jclaw command' _jclaw_cmds ;;
            esac
            ;;
    esac
}
if [ "\$funcstack[1]" = "_jclaw" ]; then
    _jclaw "\$@"
else
    compdef _jclaw jclaw jclaw.sh
fi
EOF
}

# Generate completion scripts to standard per-user dirs and wire the active
# shell's rc file (idempotent, sentinel-guarded, existing-rc-only). Best-effort:
# never aborts (always returns 0) so the one-line installer can't fail on it.
# Honors JCLAW_NO_RC_EDIT=1. Args: names opts pair...  (forwarded from do_completion)
_completion_install() {
    local names="$1" opts="$2"; shift 2   # remaining args = (name desc) pairs
    local data_dir="${XDG_DATA_HOME:-$HOME/.local/share}"
    local bash_file="$data_dir/bash-completion/completions/jclaw"
    local zsh_dir="$data_dir/zsh/site-functions"

    if mkdir -p "${bash_file%/*}" 2>/dev/null && _completion_bash "$names" "$opts" >"$bash_file" 2>/dev/null; then
        echo "    bash completion → $bash_file"
    fi
    if mkdir -p "$zsh_dir" 2>/dev/null && _completion_zsh "$@" >"$zsh_dir/_jclaw" 2>/dev/null; then
        echo "    zsh completion → $zsh_dir/_jclaw"
    fi

    if [[ -n "${JCLAW_NO_RC_EDIT:-}" ]]; then
        echo "    (skipped shell-rc wiring: JCLAW_NO_RC_EDIT is set)"
        return 0
    fi
    local shell_name="${SHELL:-}"; shell_name="${shell_name##*/}"
    case "$shell_name" in
        bash) _rc_wire "$HOME/.bashrc" "[ -f \"$bash_file\" ] && . \"$bash_file\"" ;;
        zsh)  _rc_wire "$HOME/.zshrc" "fpath=(\"$zsh_dir\" \$fpath); autoload -Uz compinit; compinit" ;;
        *)    echo "    shell '${shell_name:-unknown}' not auto-wired — source the generated script to enable completion" ;;
    esac
    return 0
}

# Append a sentinel-guarded line to an existing rc file, once. Always returns 0.
_rc_wire() {
    local rc="$1" line="$2"
    if [[ ! -f "$rc" ]]; then
        echo "    no $rc yet — add this line to enable completion: $line"
        return 0
    fi
    if grep -q 'jclaw completion (managed)' "$rc" 2>/dev/null; then
        echo "    shell completion already enabled in $rc"
        return 0
    fi
    if {
        printf '\n# >>> jclaw completion (managed) >>>\n'
        printf '%s\n' "$line"
        printf '# <<< jclaw completion (managed) <<<\n'
    } >>"$rc" 2>/dev/null; then
        echo "    enabled tab-completion in $rc (restart your shell to load it)"
    else
        echo "    could not write $rc — add this line yourself: $line"
    fi
    return 0
}

# Reverse of `completion install`: delete the generated scripts and strip the
# managed block from both shell rc files. Best-effort; always returns 0.
_completion_uninstall() {
    local data_dir="${XDG_DATA_HOME:-$HOME/.local/share}" f
    for f in "$data_dir/bash-completion/completions/jclaw" "$data_dir/zsh/site-functions/_jclaw"; do
        [[ -e "$f" ]] && rm -f "$f" && echo "    removed $f"
    done
    _rc_unwire "$HOME/.bashrc" completion
    _rc_unwire "$HOME/.zshrc" completion
    return 0
}

# Strip a sentinel-bounded managed block (by label, e.g. "completion" or "PATH")
# from an rc file, if present. Rewrites in place (preserving inode/permissions).
# Always returns 0.
_rc_unwire() {
    local rc="$1" label="$2" tmp
    [[ -f "$rc" ]] || return 0
    grep -q "jclaw $label (managed)" "$rc" 2>/dev/null || return 0
    tmp="$(mktemp 2>/dev/null)" || return 0
    if sed "/# >>> jclaw $label (managed) >>>/,/# <<< jclaw $label (managed) <<</d" "$rc" >"$tmp" 2>/dev/null; then
        cat "$tmp" >"$rc" && echo "    removed jclaw $label block from $rc"
    fi
    rm -f "$tmp"
    return 0
}

# Write the `jclaw` shim that puts this install on PATH. Single-sourced here
# rather than in install.sh so the installer and `upgrade` cannot write two
# different shims — the same reason install.sh delegates completion here.
#
# Unconditional: a fresh install claims the `jclaw` command. Callers that must
# NOT claim it — `upgrade`, which refreshes a shim rather than taking one over —
# check ownership before calling.
write_shim() {
    local bin_dir="${JCLAW_BIN_DIR:-$HOME/.local/bin}"
    mkdir -p "$bin_dir" || return 1
    # bash and dash print a getcwd error while starting in a deleted directory,
    # before the shim's first line can recover; zsh starts silently there.
    local interpreter=/bin/sh
    if [[ -x /bin/zsh ]]; then
        interpreter="/bin/zsh -f"
    elif [[ -x /usr/bin/zsh ]]; then
        interpreter="/usr/bin/zsh -f"
    fi
    cat > "$bin_dir/jclaw" <<EOF
#!$interpreter
# A shell can sit in a directory that is gone, such as an install an older
# release's upgrade replaced; recover before exec so jclaw.sh starts clean
# instead of behind a getcwd error. An external pwd, since zsh's builtin
# answers "." there and succeeds.
env pwd -P >/dev/null 2>&1 || cd / 2>/dev/null
exec "$INSTALL_PATH/jclaw.sh" "\$@"
EOF
    chmod +x "$bin_dir/jclaw"

    # PowerShell and cmd.exe cannot run the extensionless POSIX shim above, so
    # Windows needs a .cmd alongside it — .cmd rather than .ps1 because it works
    # from both shells and needs no execution-policy change. Emitted here rather
    # than by install.ps1 for the reason this function exists: `upgrade` refreshes
    # whatever write_shim produces, and an installer-written shim would go stale.
    #
    # `bash -l <script> %*` rather than `bash -lc "... $@"`: passing the script
    # directly sidesteps a second round of quote parsing, so `jclaw restore
    # "a b.zip"` survives cmd -> bash intact. -l is required for play/java to be on
    # PATH. install.ps1 owns the one part bash cannot do — the Windows PATH entry.
    #
    # Written to the install root as well as the PATH directory. Same generator,
    # so the two cannot drift — and the root copy is the fallback when the PATH
    # entry does not take (locked-down profile, policy-blocked registry write):
    # `cd` to the folder the installer names and run `.\jclaw.cmd start`. It is a
    # degraded fallback, not a replacement — no file in the install folder can
    # give you `jclaw` from anywhere — but it beats the alternative, which is
    # knowing to invoke bash.exe against jclaw.sh by hand.
    if [[ "$IS_WINDOWS" == 1 ]]; then
        local bash_win cmd_body
        bash_win="$(native_path "$(command -v bash)")" || return 1
        cmd_body="$(printf '@echo off\n"%s" -l "%s/jclaw.sh" %%*\n' "$bash_win" "$INSTALL_PATH")"
        printf '%s' "$cmd_body" > "$bin_dir/jclaw.cmd"
        printf '%s' "$cmd_body" > "$SCRIPT_DIR/jclaw.cmd"
    fi
}

# True when writing the shim would not take one over from a different install:
# either there is no `jclaw` on PATH yet, or the one there already points here.
# Mirrors the ownership test do_uninstall applies before it removes anything.
shim_is_free() {
    local shim
    shim="$(command -v jclaw 2>/dev/null || true)"
    [[ -z "$shim" && -f "${JCLAW_BIN_DIR:-$HOME/.local/bin}/jclaw" ]] \
        && shim="${JCLAW_BIN_DIR:-$HOME/.local/bin}/jclaw"
    [[ -z "$shim" ]] && return 0
    grep -qF "$INSTALL_PATH/jclaw.sh" "$shim" 2>/dev/null
}

# Remove an installed JClaw entirely. Refuses on a dev clone. Resolves the
# install root from SCRIPT_DIR (never CWD), guards against unsafe targets, prints
# exactly what it will do, confirms (unless --yes; no-TTY without --yes refuses),
# then: stop → undo completion → remove shim → delete the install dir LAST (so
# this running script's already-open fd keeps it readable to EOF).
do_uninstall() {
    if is_developer_clone; then
        echo "Refusing to uninstall: this is a developer git clone, not an installed copy." >&2
        echo "Delete the clone manually; to undo completion wiring run: ${INVOKE} completion uninstall" >&2
        exit 1
    fi

    local root shim
    root="$(cd "$SCRIPT_DIR/.." && pwd)"
    case "$root" in
        ""|"/"|"$HOME") echo "Refusing: install root resolved to '${root:-empty}' (unsafe)." >&2; exit 1 ;;
    esac
    if [[ ! -f "$root/jclaw/jclaw.sh" ]]; then
        echo "Refusing: '$root' does not look like a JClaw install (no jclaw/jclaw.sh)." >&2
        exit 1
    fi

    # The shell shim, only if it points at THIS install (don't touch a stranger's `jclaw`).
    shim="$(command -v jclaw 2>/dev/null || true)"
    [[ -z "$shim" && -f "$HOME/.local/bin/jclaw" ]] && shim="$HOME/.local/bin/jclaw"
    if [[ -n "$shim" ]] && ! grep -qF "$root/jclaw/jclaw.sh" "$shim" 2>/dev/null; then
        shim=""
    fi

    echo "This will permanently:"
    echo "  • stop JClaw if it is running"
    echo "  • remove the jclaw completion and PATH entries from ~/.bashrc and ~/.zshrc"
    [[ -n "$shim" ]] && echo "  • remove the jclaw command:  $shim"
    echo "  • delete the install directory (including the bundled JRE):"
    echo "        $root"
    echo

    if [[ -z "$ASSUME_YES" ]]; then
        # Try to actually open the terminal — a bare `[ -r /dev/tty ]` passes on the
        # device node even when there's no controlling tty (CI, `docker run` without -t).
        if { : >/dev/tty; } 2>/dev/null; then
            printf 'Proceed with uninstall? [y/N] ' >/dev/tty
            local ans=''
            read -r ans </dev/tty 2>/dev/null || ans=''
            case "$ans" in
                [Yy]|[Yy][Ee][Ss]) ;;
                *) echo "Aborted — nothing was removed."; exit 0 ;;
            esac
        else
            echo "Refusing to uninstall without confirmation (no terminal). Re-run with --yes." >&2
            exit 1
        fi
    fi

    echo
    echo "Stopping JClaw (if running)…"
    do_stop_prod || true

    echo "Removing shell completion and PATH entries…"
    _completion_uninstall
    _rc_unwire "$HOME/.bashrc" PATH
    _rc_unwire "$HOME/.zshrc" PATH

    if [[ -n "$shim" ]]; then
        rm -f "$shim" && echo "    removed $shim"
        # The Windows sibling write_shim emits; harmless to attempt elsewhere.
        if [[ -f "${shim%/*}/jclaw.cmd" ]]; then
            rm -f "${shim%/*}/jclaw.cmd" && echo "    removed ${shim%/*}/jclaw.cmd"
            echo "    NOTE: the Windows PATH entry is not removed here — drop"
            echo "          ${shim%/*} from your User PATH if nothing else uses it."
        fi
    fi

    cd / 2>/dev/null || true   # step out of the tree before deleting it
    if rm -rf "$root"; then
        echo "    removed $root"
    else
        echo "    WARNING: could not fully remove $root — delete it by hand." >&2
    fi
    echo
    echo "JClaw has been uninstalled."
}

# ─── Upgrade ───

UPGRADE_REPO="${JCLAW_UPGRADE_REPO:-tsukhani/jclaw}"
UPGRADE_API="${JCLAW_UPGRADE_API:-https://api.github.com}"
UPGRADE_DL="${JCLAW_UPGRADE_DOWNLOAD:-https://github.com}"

# Releases after this one carry SHA256SUMS.sig; at or below it they are unsigned.
UPGRADE_LAST_UNSIGNED="0.19.25"

# Releases after this one also carry SHA256SUMS.p384.sig, and for them only that one counts (JF-1634): whoever breaks
# P-256 can forge SHA256SUMS.sig, which stays only for installs that know no other key.
UPGRADE_LAST_P256_ONLY="1.1.21"

# Public half of the Jenkins credential jclaw-release-signing-key (ECDSA P-256).
# install.sh pins the same keys; ReleaseSigningConformanceTest holds the copies equal.
UPGRADE_RELEASE_PUBKEY='-----BEGIN PUBLIC KEY-----
MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEESTRoh6FNrJfdmlUEwT+7VTYneMd
IZGsQ3joF/NEpzn/jTMzI+UT4r/btJ+LTsXpI+pHG+7Rl2VV2mI4dadqSg==
-----END PUBLIC KEY-----'

# Public half of the Jenkins credential jclaw-release-signing-key-p384 (ECDSA P-384).
UPGRADE_RELEASE_PUBKEY_P384='-----BEGIN PUBLIC KEY-----
MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAEh69bdR6ls0k0tDEE6XzHOS/fhv4HwTjE
+VTCp80REvj5BJ7utdFTnyqb1sEtILTtbSknXQ7F1o/xLxFFd0gkHvLeMQLdO0u1
OfsgUOwzmyM5qLSrs84iYWLGtWmIf4no
-----END PUBLIC KEY-----'

# Build outputs that must come from the new release verbatim. Everything else
# the operator owns that the release doesn't ship is carried over (see
# merge_absent) — an inverted allowlist, so a runtime directory added in a
# later version is preserved without anyone remembering to list it here.
# These are the inverse case: merging them would leave a deleted class on
# the classpath, two versions of a jar in lib/, or orphaned SPA chunks.
UPGRADE_NO_MERGE="precompiled lib framework modules .classpath public/spa server.pid"

# Where an upgrade unpacks the new release and keeps the old one until the new one answers: inside the install, which every
# agent's command finds read-only (JF-1641).
UPGRADE_DIR=".jclaw-upgrade"

# What an upgrade leaves where it is: its own folder, the Java it runs on, and the folders whose files the sandboxes hide
# (utils.SandboxHiddenRoots.secrets), which macOS hides by their paths, so another path would show them.
UPGRADE_STAYS="$UPGRADE_DIR .jclaw-java jre jre.previous jre.new data certs logs workspace"

sha256_file() {
    if command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "$1" 2>/dev/null | awk '{print $1}'
    elif command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" 2>/dev/null | awk '{print $1}'
    fi
}

# True inside a container. The image is the upgrade unit there — rewriting the
# tree in place is discarded by the next `docker compose up`, so upgrade
# refuses. JCLAW_CONTAINER is set by the Dockerfile; /.dockerenv covers images
# built elsewhere.
is_container() {
    [[ -n "${JCLAW_CONTAINER:-}" || -f /.dockerenv ]]
}

# bundle = self-contained (framework/ + ./play); dist = jclaw.zip against a
# system play. Drives which release asset we fetch, so the upgrade never swaps
# a bundle install for a dist tree (which would leave it with no launcher).
upgrade_install_kind() {
    if [[ -d "$SCRIPT_DIR/framework" && -x "$SCRIPT_DIR/play" ]]; then
        echo bundle
    else
        echo dist
    fi
}

upgrade_asset_name() {
    [[ "$(upgrade_install_kind)" == bundle ]] && echo "jclaw-bundle.zip" || echo "jclaw.zip"
}

# Why this install can't be upgraded, or empty when it can. Single source for
# the CLI guard and the API preflight, so the UI never offers a button the
# helper would refuse.
upgrade_unavailable_reason() {
    if is_developer_clone || [[ -d "$SCRIPT_DIR/app" ]]; then
        echo "this is a source checkout; update it with 'git pull'."
        return
    fi
    if is_container; then
        # install-docker.sh pins the image's digest in .env, so a bare `docker compose pull` re-fetches the same one.
        echo "this instance runs in a container; upgrade it by running install-docker.sh again on the host, in the folder that holds docker-compose.yml: curl -fsSL https://github.com/${UPGRADE_REPO}/releases/latest/download/install-docker.sh | sh"
        return
    fi
    if [[ ! -f "$SCRIPT_DIR/conf/application.conf" ]]; then
        echo "$SCRIPT_DIR does not look like a JClaw install (no conf/application.conf)."
        return
    fi
    if [[ ! -w "$SCRIPT_DIR" ]]; then
        echo "$SCRIPT_DIR is not writable — upgrade needs to replace it in place."
        return
    fi
    if ! command -v curl >/dev/null 2>&1 && ! command -v wget >/dev/null 2>&1; then
        echo "neither curl nor wget is available to download the release."
        return
    fi
    if ! command -v unzip >/dev/null 2>&1 && ! command -v jar >/dev/null 2>&1 \
        && ! { command -v powershell.exe >/dev/null 2>&1 && command -v cygpath >/dev/null 2>&1; }; then
        echo "no unzip, JDK 'jar' or PowerShell is available to extract the release."
        return
    fi
}

upgrade_current_version() {
    sed -n 's/^application\.version=\(.*\)/\1/p' "$SCRIPT_DIR/conf/application.conf" 2>/dev/null | head -1 | tr -d '\r'
}

# Newest published release tag (e.g. "v0.17.49"). Only tag_name is parsed —
# the asset URLs follow GitHub's stable releases/download/<tag>/<asset> form,
# and release-note bodies carry arbitrary quotes that naive JSON parsing trips
# on. grep -o + head -1 takes the first occurrence, which is the release's own
# tag regardless of field order.
upgrade_latest_tag() {
    local json
    json=$(http_get_text "$UPGRADE_API/repos/$UPGRADE_REPO/releases/latest") || return 1
    printf '%s' "$json" | tr -d '\n' \
        | grep -o '"tag_name"[[:space:]]*:[[:space:]]*"[^"]*"' \
        | head -1 | sed 's/.*"\([^"]*\)"$/\1/'
}

http_get_text() {
    if command -v curl >/dev/null 2>&1; then curl -fsSL "$1"
    elif command -v wget >/dev/null 2>&1; then wget -qO- "$1"
    else return 1; fi
}

# Content-Length of a release asset, following redirects to the CDN. Used for
# the free-space gate and the download percentage. Empty when unavailable —
# both callers degrade rather than fail.
upgrade_remote_size() {
    command -v curl >/dev/null 2>&1 || return 0
    curl -fsIL "$1" 2>/dev/null \
        | tr -d '\r' | awk 'BEGIN{IGNORECASE=1} /^content-length:/ {n=$2} END{if (n) print n}'
}

# 0 when $1 is a strictly newer version than $2. Leading "v" optional on
# either side; missing components read as 0, so 0.18 > 0.17.49.
version_gt() {
    local a="${1#v}" b="${2#v}" i x y
    [[ "$a" == "$b" ]] && return 1
    local -a A B
    IFS='.' read -r -a A <<<"$a"
    IFS='.' read -r -a B <<<"$b"
    for ((i = 0; i < 3; i++)); do
        x="${A[i]:-0}"; y="${B[i]:-0}"
        x="${x//[!0-9]/}"; y="${y//[!0-9]/}"
        x=$((10#${x:-0})); y=$((10#${y:-0}))
        ((x > y)) && return 0
        ((x < y)) && return 1
    done
    return 1
}

# Progress/outcome for the in-app panel, at $SCRIPT_DIR/logs/upgrade-status.json.
# The swap leaves logs/ in place, so this path stays valid on both the success
# and rollback paths — and the file the new JVM serves is the one this wrote.
upgrade_status() {
    local phase="$1" pct="$2" message="$3"
    local dir="$SCRIPT_DIR/logs"
    [[ -d "$dir" ]] || return 0
    printf '{"phase":"%s","pct":%s,"message":"%s","fromVersion":"%s","toVersion":"%s","startedAt":"%s"}\n' \
        "$phase" "${pct:-0}" "${message//\"/\'}" "$UPGRADE_FROM" "$UPGRADE_TO" "$UPGRADE_STARTED" \
        >"$dir/upgrade-status.json.tmp" 2>/dev/null || return 0
    mv -f "$dir/upgrade-status.json.tmp" "$dir/upgrade-status.json" 2>/dev/null || true
}

# Where a release zip lists every file it ships with its sha256, path<TAB>sha256,
# and the frozen table of what releases up to v1.0.23, which listed nothing,
# shipped at paths later ones dropped (bin/retired-release-files.mjs).
RELEASE_FILES="release-files.tsv"
RETIRED_RELEASE_FILES="conf/retired-release-files.tsv"

# The operator's, whatever a release once put there: early releases seeded
# workspace/main's persona files, and a skill's credentials/ holds its secrets.
# bin/retired-release-files.mjs skips the same paths.
release_path_is_yours() {
    case "$1" in
        workspace|workspace/*|workspace-test|workspace-test/*|data|data/*|logs|logs/*|certs|certs/*|tmp|tmp/*) return 0 ;;
        skills/*/credentials|skills/*/credentials/*) return 0 ;;
    esac
    return 1
}

# The sha256 the list $1 records for path $2, or nothing when it lists none.
listed_sha() {
    awk -F'\t' -v p="$2" '$1 == p { print $2; exit }' "$1"
}

# Whether the list $1 records any file under directory $2.
listed_under() {
    awk -F'\t' -v p="$2/" 'index($1, p) == 1 { found = 1; exit } END { exit !found }' "$1"
}

# Move everything under $1 that $2 doesn't already have into $2. A whole
# subtree absent from the release moves in one mv (so a sidecar .venv with
# 30k files costs one rename, not 30k); a directory present in both recurses;
# a file present in both is left behind, because the release owns it.
#
# A file $2 lacks stays behind too when $1's own release shipped it, as its
# release-files.tsv records, and it still matches: the newer release dropped it
# (JF-522). A copy the operator changed moves, and is named in MERGE_KEPT; a
# file the list does not name is the operator's and moves as before. A tree
# from a release with no list carries everything, as it always did.
#
# The glob options are set once here rather than inside the recursion: an
# inner call's `shopt -u` on return would switch dotglob off for the rest of
# the *outer* loop, silently skipping every remaining dotfile.
MERGE_SHIPPED=""
MERGE_KEPT=""
MERGE_LEFT=0
merge_absent() {
    local saved
    # `|| true` is load-bearing, and it has to be INSIDE the substitution:
    # `shopt -p` reports whether the options are SET via its exit status, so it
    # returns 1 whenever either is off. Outside, that failure escapes the
    # subshell and aborts the upgrade at the exact point the tree has been
    # swapped but no state carried across.
    saved=$(shopt -p nullglob dotglob || true)
    shopt -s nullglob dotglob
    MERGE_SHIPPED="" MERGE_KEPT="" MERGE_LEFT=0
    [[ -f "$1/$RELEASE_FILES" ]] && MERGE_SHIPPED="$1/$RELEASE_FILES"
    _merge_absent "$1" "$2" "${3:-}"
    eval "$saved"
}

# $3 is the path relative to the app root, for UPGRADE_NO_MERGE matching.
_merge_absent() {
    local old="$1" new="$2" rel="$3"
    [[ -d "$old" ]] || return 0
    local entry base childrel shipped
    for entry in "$old"/*; do
        base="${entry##*/}"
        childrel="${rel:+$rel/}$base"
        case " $UPGRADE_NO_MERGE " in
            *" $childrel "*) continue ;;
        esac
        # Release metadata, and the list this merge is reading.
        [[ "$childrel" == "$RELEASE_FILES" ]] && continue
        if [[ -e "$new/$base" || -L "$new/$base" ]]; then
            if [[ -d "$entry" && -d "$new/$base" ]]; then
                _merge_absent "$entry" "$new/$base" "$childrel"
            fi
        elif [[ -z "$MERGE_SHIPPED" ]] || release_path_is_yours "$childrel"; then
            mv "$entry" "$new/$base"
        elif [[ -d "$entry" && ! -L "$entry" ]]; then
            if listed_under "$MERGE_SHIPPED" "$childrel" && mkdir "$new/$base"; then
                _merge_absent "$entry" "$new/$base" "$childrel"
                # Nothing of the operator's was in it, so it goes with the release that shipped it.
                rmdir "$new/$base" 2>/dev/null || true
            else
                mv "$entry" "$new/$base"
            fi
        else
            shipped=$(listed_sha "$MERGE_SHIPPED" "$childrel")
            if [[ -z "$shipped" ]]; then
                mv "$entry" "$new/$base"
            elif [[ ! -L "$entry" && "$(sha256_file "$entry")" == "$shipped" ]]; then
                MERGE_LEFT=$((MERGE_LEFT + 1))
            else
                mv "$entry" "$new/$base"
                MERGE_KEPT="${MERGE_KEPT}${childrel}"$'\n'
            fi
        fi
    done
}

# After an upgrade from a release up to v1.0.23, whose own upgrader carried
# every file it found, remove each copy of a file such a release shipped where
# this release ships none and the copy still matches (JF-522); a changed copy
# stays and is named. The upgrade is run by the old release's jclaw.sh, so the
# merge above cannot do it: this release's first start does. Once per version,
# and only in an install unpacked from a release zip, the one tree that holds
# release-files.tsv.
retire_unlisted_release_files() {
    local table="$SCRIPT_DIR/$RETIRED_RELEASE_FILES" listed="$SCRIPT_DIR/$RELEASE_FILES"
    local marker="$SCRIPT_DIR/.jclaw-retired" version rel file sha dir removed=0 kept=""
    [[ -f "$table" && -f "$listed" ]] || return 0
    if is_developer_clone || [[ -d "$SCRIPT_DIR/app" ]] || is_container; then
        return 0
    fi
    version=$(upgrade_current_version || true)
    [[ -n "$version" && "$(cat "$marker" 2>/dev/null || true)" != "$version" ]] || return 0
    while IFS= read -r rel; do
        file="$SCRIPT_DIR/$rel"
        [[ -f "$file" && ! -L "$file" ]] || continue
        release_path_is_yours "$rel" && continue
        [[ -n "$(listed_sha "$listed" "$rel")" ]] && continue
        sha=$(sha256_file "$file" || true)
        if [[ -n "$sha" ]] && grep -qxF "$rel"$'\t'"$sha" "$table"; then
            rm -f "$file" && removed=$((removed + 1))
            dir="$rel"
            while [[ "$dir" == */* ]]; do
                dir="${dir%/*}"
                rmdir "$SCRIPT_DIR/$dir" 2>/dev/null || break
            done
        else
            kept="${kept}${rel}"$'\n'
        fi
    done < <(awk -F'\t' '!/^#/ && NF == 2 && !seen[$1]++ { print $1 }' "$table")
    printf '%s\n' "$version" >"$marker" 2>/dev/null || true
    if [[ "$removed" -gt 0 ]]; then
        echo "==> Removed $removed file(s) an earlier release shipped and $version does not."
    fi
    if [[ -n "$kept" ]]; then
        echo "    Kept these, which $version does not ship either, because they differ from what any release shipped:"
        printf '%s' "$kept" | sed 's/^/      /'
    fi
}

# Download with a coarse percentage. curl's own progress bar can't be read
# without parsing a carriage-return stream, so poll the output file against the
# Content-Length we already fetched for the disk gate.
upgrade_download() {
    local url="$1" out="$2" total="${3:-}"
    if ! command -v curl >/dev/null 2>&1; then
        wget -qO "$out" "$url"
        return
    fi
    curl -fL --silent --show-error -o "$out" "$url" &
    local dl=$! got
    while kill -0 "$dl" 2>/dev/null; do
        if [[ -n "$total" && "$total" -gt 0 && -f "$out" ]]; then
            got=$(wc -c <"$out" 2>/dev/null || echo 0)
            upgrade_status downloading $((got * 100 / total)) "Downloading $(basename "$url")…"
        fi
        sleep 2
    done
    wait "$dl"
}

# Proves $3/$2 is the asset the Release stage built for tag $1: SHA256SUMS must
# verify under the pinned key its version calls for and list the asset's hash. Every
# failure refuses the install — a missing signature is what a swapped release looks like.
upgrade_verify_release() {
    local target="$1" asset="$2" dir="$3" want got
    local key="$UPGRADE_RELEASE_PUBKEY_P384" sig=SHA256SUMS.p384.sig
    if ! version_gt "$target" "$UPGRADE_LAST_P256_ONLY"; then key="$UPGRADE_RELEASE_PUBKEY" sig=SHA256SUMS.sig; fi
    local base="$UPGRADE_DL/$UPGRADE_REPO/releases/download/$target"
    if ! http_get_text "$base/SHA256SUMS" >"$dir/SHA256SUMS" 2>/dev/null \
        || ! http_get_text "$base/$sig" >"$dir/$sig" 2>/dev/null; then
        echo "Error: could not fetch SHA256SUMS and its signature for $target." >&2
        return 1
    fi
    printf '%s\n' "$key" >"$dir/release.pub"
    # The installed tree's own verifier, not openssl: Java is the one tool every
    # install has, and minimal Fedora, Alpine and UBI images ship no openssl.
    if ! java -cp "$(native_path "$(installed_classes)")" utils.ReleaseSignature \
            "$(native_path "$dir/release.pub")" "$(native_path "$dir/$sig")" \
            "$(native_path "$dir/SHA256SUMS")"; then
        echo "Error: the signature on SHA256SUMS for $target does not verify." >&2
        return 1
    fi
    want=$(awk -v a="$asset" '($2 == a || $2 == "*" a) {print $1; exit}' "$dir/SHA256SUMS")
    got=$(sha256_file "$dir/$asset")
    if [[ -z "$want" || -z "$got" || "$want" != "$got" ]]; then
        echo "Error: $asset does not match the signed checksum (wanted ${want:-none}, got ${got:-none})." >&2
        return 1
    fi
}

do_upgrade() {
    cd "$SCRIPT_DIR"

    local reason
    reason=$(upgrade_unavailable_reason)
    if [[ -n "$reason" ]]; then
        echo "Error: cannot upgrade — $reason" >&2
        exit 1
    fi

    local kind asset current
    kind=$(upgrade_install_kind)
    asset=$(upgrade_asset_name)
    current=$(upgrade_current_version)
    [[ -n "$current" ]] || { echo "Error: could not read application.version from conf/application.conf." >&2; exit 1; }

    local target="$UPGRADE_VERSION"
    if [[ -z "$target" ]]; then
        echo "==> Checking for a newer release…"
        target=$(upgrade_latest_tag) \
            || { echo "Error: could not reach $UPGRADE_API to resolve the latest release." >&2; exit 1; }
        [[ -n "$target" ]] || { echo "Error: no release tag found for $UPGRADE_REPO." >&2; exit 1; }
    fi
    case "$target" in v*) ;; *) target="v$target" ;; esac

    # $target is interpolated straight into the release URL below, and both ways in are
    # untrusted: --version comes from the caller, and upgrade_latest_tag echoes whatever
    # the API returned. A release tag is structurally incapable of carrying a dot-segment,
    # so anything that is not one is refused here rather than hardened downstream —
    # --path-as-is does NOT help, because GitHub collapses ../ server-side either way
    # (measured: with and without the flag both return the traversed resource).
    if ! [[ "$target" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
        echo "Error: '$target' is not a release tag (expected vMAJOR.MINOR.PATCH)." >&2
        exit 1
    fi

    echo "    Installed: $current  ($kind install)"
    echo "    Latest:    ${target#v}"

    if [[ "$UPGRADE_CHECK" == true ]]; then
        if version_gt "$target" "$current"; then
            echo ""
            echo "An upgrade is available. Install it with: ${INVOKE} upgrade"
        else
            echo ""
            echo "JClaw is up to date."
        fi
        return 0
    fi

    if [[ -z "$UPGRADE_VERSION" ]] && ! version_gt "$target" "$current"; then
        echo ""
        echo "Already up to date — nothing to do."
        echo "(Pass --version <tag> to install a specific release anyway.)"
        return 0
    fi

    if [[ -z "$ASSUME_YES" ]]; then
        if { : >/dev/tty; } 2>/dev/null; then
            echo ""
            echo "This will replace $SCRIPT_DIR with ${target#v} and restart JClaw."
            echo "Your data, workspace, credentials and installed apps are preserved."
            printf 'Proceed? [y/N] ' >/dev/tty
            local ans=''
            read -r ans </dev/tty 2>/dev/null || ans=''
            case "$ans" in
                [Yy]|[Yy][Ee][Ss]) ;;
                *) echo "Aborted — nothing was changed."; return 0 ;;
            esac
        else
            echo "Refusing to upgrade without confirmation (no terminal). Re-run with --yes." >&2
            exit 1
        fi
    fi

    UPGRADE_FROM="$current"
    UPGRADE_TO="${target#v}"
    UPGRADE_STARTED="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

    local staging url
    staging="$SCRIPT_DIR/$UPGRADE_DIR/release.$$"
    url="$UPGRADE_DL/$UPGRADE_REPO/releases/download/$target/$asset"
    [[ -n "${JCLAW_UPGRADE_ASSET_URL:-}" ]] && url="$JCLAW_UPGRADE_ASSET_URL"

    # Everything from here to the stop happens with the app still serving, so a
    # network failure, a bad checksum or a full disk costs no downtime at all.
    mkdir -p "$SCRIPT_DIR/logs"
    upgrade_status resolving 0 "Preparing to upgrade to ${target#v}…"

    local size free_kb need_kb
    size=$(upgrade_remote_size "$url" || true)
    if [[ -n "$size" && "$size" -gt 0 ]]; then
        free_kb=$(df -Pk "$SCRIPT_DIR" 2>/dev/null | awk 'NR==2{print $4}')
        # zip + extracted tree + the old tree we keep until the health gate passes.
        need_kb=$(( size / 1024 * 4 ))
        if [[ -n "$free_kb" && "$free_kb" -lt "$need_kb" ]]; then
            upgrade_status failed 0 "Not enough free disk space."
            echo "Error: need ~$((need_kb / 1024)) MB free under $SCRIPT_DIR, but only $((free_kb / 1024)) MB available." >&2
            exit 1
        fi
    fi

    rm -rf "$staging"
    mkdir -p "$staging"
    UPGRADE_STAGING="$staging"
    trap upgrade_cleanup EXIT

    echo "==> Downloading $asset (${target#v})…"
    upgrade_status downloading 0 "Downloading ${asset}…"
    if ! upgrade_download "$url" "$staging/$asset" "$size"; then
        upgrade_status failed 0 "Download failed."
        echo "Error: could not download $url" >&2
        exit 1
    fi

    upgrade_status verifying 100 "Verifying download…"
    local sums want got signed=false
    if [[ -n "${JCLAW_UPGRADE_ASSET_URL:-}" ]]; then
        # The operator chose the source (air-gapped mirror, fork build, or the
        # archive install.sh already fetched). Checking it against the published
        # release's SHA256SUMS would reject exactly the artifacts this override
        # exists to install.
        echo "    asset source overridden — skipping checksum verification"
    elif version_gt "$target" "$UPGRADE_LAST_UNSIGNED"; then
        if ! upgrade_verify_release "$target" "$asset" "$staging"; then
            upgrade_status failed 0 "Release verification failed — refusing to install."
            exit 1
        fi
        signed=true
        echo "    release signature verified"
    # Below here are the unsigned releases. SHA256SUMS is itself newer than the
    # oldest of them, so its absence warns rather than blocks.
    elif sums=$(http_get_text "$UPGRADE_DL/$UPGRADE_REPO/releases/download/$target/SHA256SUMS" 2>/dev/null) && [[ -n "$sums" ]]; then
        want=$(printf '%s\n' "$sums" | awk -v a="$asset" '$2 == a || $2 == "*" a {print $1}' | head -1)
        got=$(sha256_file "$staging/$asset")
        if [[ -n "$want" && -n "$got" && "$want" != "$got" ]]; then
            upgrade_status failed 0 "Checksum mismatch — refusing to install."
            echo "Error: checksum mismatch for $asset (wanted $want, got $got)." >&2
            exit 1
        fi
        [[ -n "$want" && -n "$got" ]] && echo "    checksum verified (sha256)"
    else
        echo "    no SHA256SUMS published for $target — skipping checksum verification"
    fi

    echo "==> Extracting…"
    upgrade_status extracting 0 "Extracting ${target#v}…"
    extract_zip "$staging/$asset" "$staging"
    local new_tree="$staging/jclaw"
    [[ -d "$new_tree" && -f "$new_tree/conf/application.conf" ]] \
        || { upgrade_status failed 0 "The downloaded archive has an unexpected layout."
             echo "Error: $asset did not extract to a jclaw/ tree with conf/application.conf." >&2; exit 1; }
    chmod +x "$new_tree/jclaw.sh" "$new_tree/play" "$new_tree/gradlew" 2>/dev/null || true

    # Hash the conf as shipped, before the merge can replace it with the
    # operator's copy — this is what the next upgrade compares against to tell
    # "never touched" from "edited".
    local new_conf_sha installed
    new_conf_sha=$(sha256_file "$new_tree/conf/application.conf")

    # Take the version from the archive rather than the tag we resolved: with
    # --version, or an overridden asset URL, the two can legitimately differ,
    # and the manifest has to describe what is actually on disk.
    installed=$(sed -n 's/^application\.version=\(.*\)/\1/p' "$new_tree/conf/application.conf" | head -1 | tr -d '\r')
    [[ -n "$installed" ]] || installed="${target#v}"
    # The signature proves Jenkins built the archive, not which release it is:
    # an older signed pair re-published under this tag would verify.
    if [[ "$signed" == true && "$installed" != "${target#v}" ]]; then
        upgrade_status failed 0 "The release is not the version it claims — refusing to install."
        echo "Error: the archive published as $target is version $installed." >&2
        exit 1
    fi
    UPGRADE_TO="$installed"

    # ─── Downtime starts here ───
    echo "==> Stopping JClaw…"
    upgrade_status stopping 0 "Stopping JClaw…"
    do_stop_prod || true

    # The tree swap is reversible; the schema migration the new version runs on
    # first boot is not (jpa.ddl=update). Without this copy, "roll back" would
    # mean old code against a newer schema.
    local db="$SCRIPT_DIR/data/jclaw.mv.db" db_backup=""
    if [[ -f "$db" ]]; then
        mkdir -p "$SCRIPT_DIR/data/backups"
        db_backup="$SCRIPT_DIR/data/backups/jclaw-$current-$(date -u +%Y%m%dT%H%M%SZ).mv.db"
        echo "==> Backing up the database…"
        cp "$db" "$db_backup"
        # Keep the three most recent; older ones are dead weight at DB size.
        # shellcheck disable=SC2012
        ls -1t "$SCRIPT_DIR/data/backups"/jclaw-*.mv.db 2>/dev/null | tail -n +4 | while read -r stale; do
            rm -f "$stale"
        done
    fi

    # Read the conf fingerprints while the old tree is still whole. They cannot
    # be read after the merge: the release ships no .jclaw-manifest, so the
    # merge is precisely what moves the old one out of $prev — leaving the
    # comparison below with nothing to compare against and every conf looking
    # edited.
    # `|| true` on both: pipefail turns a missing .jclaw-manifest (every install
    # predating it) into a failed pipeline, and an absent conf into a failed
    # hash. Both are legitimate, and both correctly read as "assume edited".
    # tr -d '\r': install.ps1 writes this file on Windows, where a stray CR
    # would ride into the hash and make every conf look edited.
    local recorded old_conf_sha
    recorded=$(sed -n 's/^conf_sha256=//p' "$SCRIPT_DIR/.jclaw-manifest" 2>/dev/null | head -1 | tr -d '\r' || true)
    old_conf_sha=$(sha256_file "$SCRIPT_DIR/conf/application.conf" || true)

    jre_for_older_release "$new_tree"

    local prev="$SCRIPT_DIR/$UPGRADE_DIR/previous" cut_short
    if [[ -e "$prev" ]]; then
        # Cut short between the swap and the merge, an upgrade left the only copy of the operator's skills and settings here.
        cut_short="$prev.$(date -u +%Y%m%dT%H%M%SZ)"
        if mv "$prev" "$cut_short" 2>/dev/null; then
            echo "    An earlier upgrade was cut short. What it had moved aside is now in $cut_short."
            echo "    Delete that folder once you have checked that nothing of yours is missing."
        fi
    fi

    # Arm the safety net before touching the tree. From here until the new
    # version is started, ANY failure — not just "it didn't come up" — has to
    # put the old install back. Every step below is therefore guarded
    # explicitly, with the EXIT trap as the backstop for anything unforeseen.
    UPGRADE_PREV="$prev"
    UPGRADE_DB_BACKUP="$db_backup"

    echo "==> Installing ${target#v}…"
    # Moving the old contents aside is the point of no return; a failure there
    # is undone in place, so it exits rather than rolling back.
    local swap=0
    upgrade_swap_in "$new_tree" "$prev" || swap=$?
    if [[ "$swap" == 1 || "$swap" == 3 ]]; then
        if [[ "$swap" == 1 ]]; then
            echo "Error: could not move the current install aside — nothing was changed." >&2
        else
            echo "Error: could not move the current install aside, nor put back what had moved; the rest of it is in $prev." >&2
        fi
        upgrade_status failed 0 "Could not replace the install directory."
        exit 1
    fi
    UPGRADE_SWAPPED=true
    [[ "$swap" == 0 ]] || upgrade_abort "could not move the new release into place"
    cd "$SCRIPT_DIR" || upgrade_abort "could not enter the new install directory"
    hash -r
    upgrade_status swapping 0 "Installing ${target#v}…"

    # Carry state forward.
    merge_absent "$prev" "$SCRIPT_DIR" "" || upgrade_abort "could not carry your data across"
    if [[ "$MERGE_LEFT" -gt 0 ]]; then
        echo "    left out $MERGE_LEFT file(s) $current shipped and $installed does not"
    fi
    if [[ -n "$MERGE_KEPT" ]]; then
        echo "    kept these, which $installed does not ship, because you changed them:"
        printf '%s' "$MERGE_KEPT" | sed 's/^/      /'
    fi

    local conf_preserved=false
    if [[ -z "$recorded" || "$recorded" != "$old_conf_sha" ]]; then
        # Edited by the operator (or predates the manifest, where assuming
        # "edited" is the side that can't lose their work). Keep theirs and
        # leave the release's copy beside it so new keys are discoverable.
        cp "$SCRIPT_DIR/conf/application.conf" "$SCRIPT_DIR/conf/application.conf.new-$installed" \
            || upgrade_abort "could not stage the new conf/application.conf"
        cp "$prev/conf/application.conf" "$SCRIPT_DIR/conf/application.conf" \
            || upgrade_abort "could not restore your conf/application.conf"

        # application.version is release metadata that happens to live in the
        # operator's file. Carrying their copy over verbatim would leave the new
        # install reporting the old version — and since the update check reads
        # that line, offering this same upgrade forever.
        local conf_tmp="$SCRIPT_DIR/conf/.application.conf.upgrade.$$"
        sed "s/^application\.version=.*/application.version=$installed/" \
            "$SCRIPT_DIR/conf/application.conf" >"$conf_tmp" \
            && mv "$conf_tmp" "$SCRIPT_DIR/conf/application.conf" \
            || upgrade_abort "could not set application.version in your conf/application.conf"
        conf_preserved=true
    fi

    printf 'version=%s\nconf_sha256=%s\ninstalled_at=%s\n' \
        "$installed" "$new_conf_sha" "$UPGRADE_STARTED" >"$SCRIPT_DIR/.jclaw-manifest" \
        || upgrade_abort "could not write .jclaw-manifest"

    # Refresh the `jclaw` command from the release just installed, so a shim
    # written by an older installer picks up changes to it. Runs the NEW
    # jclaw.sh: this script is the old one, and its copy of the shim is exactly
    # the stale text we are replacing. Best-effort and skipped when `jclaw`
    # belongs to a different install — a shim is worth refreshing, never worth
    # failing a good upgrade or taking over.
    if shim_is_free; then
        "$SCRIPT_DIR/jclaw.sh" shim >/dev/null 2>&1 || true
    fi

    echo "==> Starting ${installed}…"
    upgrade_status starting 0 "Starting ${installed}…"
    # Past the filesystem work: from here a failure is "the new version doesn't
    # run", which the health gate below handles with the same rollback. Clearing
    # the flag keeps the EXIT backstop from rolling back a second time.
    UPGRADE_SWAPPED=false
    local started=true
    "$SCRIPT_DIR/jclaw.sh" start --backend-port "$BACKEND_PORT" || started=false

    if [[ "$started" == true ]] && upgrade_health_ok; then
        echo ""
        echo "==> Upgraded $current → $installed"
        [[ "$conf_preserved" == true ]] \
            && echo "    Your edited conf/application.conf was kept; the new one is at conf/application.conf.new-$installed"
        [[ -n "$db_backup" ]] && echo "    Database backup: ${db_backup#"$SCRIPT_DIR"/}"
        rm -rf "$prev"
        jre_after_older_release
        UPGRADE_SWAPPED=false
        upgrade_status "done" 100 "Upgraded to $installed."
        return 0
    fi

    echo ""
    echo "Error: $installed did not come up — rolling back to $current." >&2
    upgrade_status rolling-back 0 "Upgrade failed — rolling back to ${current}…"
    upgrade_rollback "$prev" "$db_backup"
    upgrade_status rolled-back 0 "Upgrade to $installed failed; rolled back to $current."
    echo "Rolled back to $current. See logs/upgrade.log for what failed." >&2
    exit 1
}

# Roll back and stop. Called explicitly by every step in the window between
# replacing the tree and starting the new version, and as a backstop from the
# EXIT trap — because a failure in there leaves an install carrying new code and
# none of its state, beside a folder of the old one the operator has no reason to
# know about.
#
# Deliberately NOT an ERR trap: that needs `set -E` to reach inside functions,
# and an inherited ERR trap also fires inside command substitutions, where the
# handler's own output lands in the variable being assigned and its `exit` only
# leaves the subshell. EXIT traps are not inherited by `$( )`, so the backstop
# uses one of those.
upgrade_abort() {
    UPGRADE_SWAPPED=false
    echo "" >&2
    echo "Error: $1 — rolling back to $UPGRADE_FROM." >&2
    upgrade_rollback "$UPGRADE_PREV" "$UPGRADE_DB_BACKUP"
    upgrade_status rolled-back 0 "Upgrade to $UPGRADE_TO failed; rolled back to $UPGRADE_FROM."
    echo "Rolled back to $UPGRADE_FROM. See logs/upgrade.log for what failed." >&2
    exit 1
}

# Single EXIT handler for the upgrade: drop the staging tree, and if we died
# with the swap half-applied, put the old install back.
upgrade_cleanup() {
    local rc=$?
    if [[ -n "$UPGRADE_STAGING" ]]; then
        rm -rf "$UPGRADE_STAGING"
        rmdir "$SCRIPT_DIR/$UPGRADE_DIR" 2>/dev/null || true
    fi
    if [[ "$UPGRADE_SWAPPED" == true ]]; then
        UPGRADE_SWAPPED=false
        echo "" >&2
        echo "Error: the upgrade stopped unexpectedly after the tree was replaced." >&2
        upgrade_rollback "$UPGRADE_PREV" "$UPGRADE_DB_BACKUP"
        upgrade_status rolled-back 0 "Upgrade to $UPGRADE_TO failed; rolled back to $UPGRADE_FROM."
        echo "Rolled back to $UPGRADE_FROM. See logs/upgrade.log for what failed." >&2
        exit 1
    fi
    exit "$rc"
}

# Poll until the new instance answers, or give up. Two consecutive successes,
# for the same reason SettingsRestartPanel requires them: a half-initialised
# Play can answer one request mid-boot.
upgrade_health_ok() {
    local deadline=$((SECONDS + UPGRADE_START_BUDGET)) ok=0 url="http://127.0.0.1:$BACKEND_PORT/api/status"
    while ((SECONDS < deadline)); do
        if upgrade_probe "$url"; then
            ((ok++))
            ((ok >= 2)) && return 0
        else
            ok=0
        fi
        sleep 2
    done
    return 1
}

upgrade_probe() {
    if command -v curl >/dev/null 2>&1; then
        curl -fsS --max-time 4 "$1" >/dev/null 2>&1
    else
        # Unless told otherwise, GNU wget tries 20 times, so a server that hangs would hold one probe for minutes.
        wget -q --tries=1 --timeout=4 -O /dev/null "$1" >/dev/null 2>&1
    fi
}

# Whether an upgrade leaves the install's entry $1 where it is.
stays_in_place() {
    case " $UPGRADE_STAYS " in *" $1 "*) return 0 ;; esac
    return 1
}

# Move every entry of directory $1 but those that stay in place, dotfiles
# included, into directory $2, stopping at the first that fails. A name $2
# already holds counts as a failure: mv would put the entry inside a directory
# of that name.
move_entries() {
    local saved entry rc=0
    # `|| true` inside the substitution, for the reason merge_absent gives.
    saved=$(shopt -p nullglob dotglob || true)
    shopt -s nullglob dotglob
    for entry in "$1"/*; do
        if stays_in_place "${entry##*/}"; then continue; fi
        if [[ -e "$2/${entry##*/}" || -L "$2/${entry##*/}" ]] || ! mv "$entry" "$2/"; then
            rc=1
            break
        fi
    done
    eval "$saved"
    return "$rc"
}

# Replace the install's contents with the release in $1, moving the old ones
# but UPGRADE_STAYS into $2. The folder itself stays, so a shell sitting in it is
# left in the new release rather than in a deleted directory. Returns 1, with nothing changed,
# when the old contents cannot be moved aside; 2 when the release cannot be
# moved in after them, the old contents then waiting in $2 for upgrade_unswap;
# 3 when the old contents could neither be moved aside nor all put back.
upgrade_swap_in() {
    local name
    mkdir "$2" || return 1
    if ! move_entries "$SCRIPT_DIR" "$2"; then
        move_entries "$2" "$SCRIPT_DIR" && rmdir "$2" && return 1
        return 3
    fi
    if ! move_entries "$1" "$SCRIPT_DIR"; then
        move_entries "$SCRIPT_DIR" "$1" || true
        return 2
    fi
    # What the release ships in a folder that stayed, such as certs/.env.example. Not in workspace: no release ships a file
    # there, and an agent's link could lead the copy out of it.
    for name in $UPGRADE_STAYS; do
        [[ "$name" != workspace && -d "$1/$name" ]] || continue
        mkdir -p "$SCRIPT_DIR/$name" && cp -Rp "$1/$name/." "$SCRIPT_DIR/$name/" || return 2
    done
}

# Undo upgrade_swap_in: what the new release's run left that the old tree
# lacks moves back into $1, the rest of the new release goes, and the old
# contents return to the install folder.
upgrade_unswap() {
    local prev="$1" saved entry
    UPGRADE_NO_MERGE="$UPGRADE_NO_MERGE $UPGRADE_STAYS" merge_absent "$SCRIPT_DIR" "$prev" ""
    saved=$(shopt -p nullglob dotglob || true)
    shopt -s nullglob dotglob
    for entry in "${SCRIPT_DIR:?}"/*; do
        stays_in_place "${entry##*/}" || rm -rf "$entry"
    done
    eval "$saved"
    move_entries "$prev" "$SCRIPT_DIR" && rmdir "$prev"
}

# Undo the swap: state moves back out of the new tree, the old tree returns,
# and the pre-upgrade database is restored over whatever schema migration the
# new version applied on its way up.
upgrade_rollback() {
    local prev="$1" db_backup="$2"
    "$SCRIPT_DIR/jclaw.sh" stop --backend-port "$BACKEND_PORT" >/dev/null 2>&1 || true

    rm -f "$SCRIPT_DIR"/conf/application.conf.new-* 2>/dev/null || true
    upgrade_unswap "$prev" || echo "Error: could not put all of the old install back; the rest of it is in $prev." >&2
    cd "$SCRIPT_DIR"
    hash -r

    if [[ -n "$db_backup" ]]; then
        local restored="$SCRIPT_DIR/data/backups/${db_backup##*/}"
        [[ -f "$restored" ]] && cp "$restored" "$SCRIPT_DIR/data/jclaw.mv.db"
    fi

    "$SCRIPT_DIR/jclaw.sh" start --backend-port "$BACKEND_PORT" || true
}

# Whether the release in $1 is one up to v1.1.22, which --version may ask for and which looks for JClaw's Java beside the
# install alone.
keeps_jre_beside() {
    ! grep -q '^jre_parent()' "$1/jclaw.sh"
}

jre_for_older_release() {
    local beside aside
    [[ -d "$REAL_DIR/jre" ]] && keeps_jre_beside "$1" || return 0
    beside="$(cd "$REAL_DIR/.." && pwd)"
    if [[ -e "$beside/jre" || -L "$beside/jre" ]]; then
        # The folder above the install is the operator's, and so may this one be.
        aside="$beside/jre.$(date -u +%Y%m%dT%H%M%SZ)"
        if ! mv "$beside/jre" "$aside" 2>/dev/null; then
            echo "    Java runtime: could not move $beside/jre out of the way, so that release runs on the Java there or on the host's."
            return 0
        fi
        echo "    Moved $beside/jre to $aside, since that release keeps JClaw's Java there."
    fi
    echo "==> Copying JClaw's Java to $beside/jre, where that release looks for it..."
    if ! cp -Rp "$REAL_DIR/jre" "$beside/jre" 2>/dev/null; then
        rm -rf "$beside/jre" || true
        echo "    Java runtime: could not copy it, so that release needs a Java 25 of the host's."
    fi
}

# Once such a release answers, it patches the Java beside the install alone, so the one inside goes: the next upgrade's first
# start copies that one in again instead of going back to this one.
jre_after_older_release() {
    local beside
    keeps_jre_beside "$SCRIPT_DIR" || return 0
    beside="$(cd "$REAL_DIR/.." && pwd)"
    rm -rf "$REAL_DIR/.jclaw-java" "$REAL_DIR/jre.previous" "$REAL_DIR/jre.new" "$SCRIPT_DIR/data/jre.staged" \
        "$SCRIPT_DIR/data/java-runtime.started" || true
    if [[ -n "$(jre_javas_in "$beside/jre" | head -1)" ]]; then rm -rf "$REAL_DIR/jre" || true; fi
}

extract_zip() {
    local zip="$1" dest="$2"
    if command -v unzip >/dev/null 2>&1; then
        unzip -q -o "$zip" -d "$dest"
    elif command -v jar >/dev/null 2>&1; then
        ( cd "$dest" && jar xf "$zip" )
    else
        # Git Bash ships neither unzip nor jar, and the Windows installer lays down
        # a JRE, so PowerShell is the only extractor a stock Windows install has —
        # which is why install.ps1 unpacks the first release with it too.
        local zip_win dest_win
        # Doubled, not backslash-escaped: '' is how a literal quote goes into a
        # PowerShell single-quoted string, and C:\Users\O'Brien is a real home.
        zip_win=$(cygpath -w "$zip"); zip_win=${zip_win//\'/\'\'}
        dest_win=$(cygpath -w "$dest"); dest_win=${dest_win//\'/\'\'}
        powershell.exe -NoProfile -NonInteractive -Command \
            "Expand-Archive -LiteralPath '$zip_win' -DestinationPath '$dest_win' -Force"
    fi
}

# ─── Database backup, restore, repair (JCLAW-1165) ───
#
# One engine, two doors. The work is services.database.H2Maintenance, compiled with
# the app; the Settings panel calls it in the JVM, and these subcommands run its
# main() on the H2 and Gson jars from the framework lib plus the compiled classes —
# the whole classpath it needs — so restore and repair can run with the app stopped.
# Backup and status prefer the API when the instance is up, so the CLI and the
# button take exactly the same code path and the running JVM applies retention.

DB_STATUS_FILE="$SCRIPT_DIR/logs/database-status.json"
DB_LOG="$SCRIPT_DIR/logs/database.log"

db_engine_classpath() {
    local h2 gson classes sep=':'
    [[ "$IS_WINDOWS" == 1 ]] && sep=';'
    h2=$(locate_h2_jar) || {
        echo "Error: Could not locate the H2 jar (looked in framework/lib/ and the play install)." >&2
        return 1
    }
    gson=$(ls "$(dirname "$h2")"/gson-*.jar 2>/dev/null | head -1)
    if [[ -z "$gson" ]]; then
        echo "Error: Could not locate the Gson jar beside $h2." >&2
        return 1
    fi
    # A dist has precompiled/classes.jar only; a source checkout may have both trees, and either
    # can be the stale one, so take the tree that actually carries the engine.
    classes=""
    local candidate
    if [[ -f "$SCRIPT_DIR/precompiled/classes.jar" ]]; then
        classes="$SCRIPT_DIR/precompiled/classes.jar"
    else
        for candidate in "$SCRIPT_DIR/precompiled/java" "$SCRIPT_DIR/build/classes/java/main"; do
            if [[ -f "$candidate/services/database/H2Maintenance.class" ]]; then
                classes="$candidate"
                break
            fi
        done
    fi
    if [[ -z "$classes" ]]; then
        echo "Error: no compiled classes carry the database tools (looked in precompiled/classes.jar, precompiled/java and build/classes/java/main)." >&2
        echo "       Run '${INVOKE} restart' once so they are compiled, or './gradlew compileJava' on a source checkout." >&2
        return 1
    fi
    printf '%s\n' "$(native_path "$h2")$sep$(native_path "$gson")$sep$(native_path "$classes")"
}

# db_engine <command> [args…] — the engine's main() on its own classpath.
db_engine() {
    local cp
    cp=$(db_engine_classpath) || return 1
    check_java
    (cd "$SCRIPT_DIR" && java -cp "$cp" services.database.H2Maintenance "$@")
}

db_backend_running() {
    [[ -f "$SCRIPT_DIR/server.pid" ]] && kill -0 "$(cat "$SCRIPT_DIR/server.pid")" 2>/dev/null
}

# The application secret, for the loopback gate the API shares with loadtest.
db_api_secret() {
    load_env_file
    local var_name
    var_name=$(secret_var_name)
    printf '%s' "${!var_name:-}"
}

# db_api <method> <path> — body then a final line with the HTTP status.
db_api() {
    local secret
    secret=$(db_api_secret)
    if [[ -z "$secret" ]]; then
        echo "Error: the application secret is not set (certs/.env); it is needed to call the running instance." >&2
        return 1
    fi
    curl -s -w '\n%{http_code}' -H "X-Loadtest-Auth: $secret" -X "$1" "http://localhost:$BACKEND_PORT$2"
}

db_human() {
    awk -v b="${1:-0}" 'BEGIN { if (b < 1024) printf "%d B", b; else if (b < 1048576) printf "%.1f KB", b/1024; else if (b < 1073741824) printf "%.1f MB", b/1048576; else printf "%.2f GB", b/1073741824 }'
}

db_mtime() {
    stat -c '%y' "$1" 2>/dev/null | cut -d. -f1 || stat -f '%Sm' -t '%Y-%m-%d %H:%M:%S' "$1"
}

# db_status_json <op> <phase> <message> [backup] — what the panel reads back after the restart.
db_status_json() {
    local op="$1" phase="$2" message="$3" backup="${4:-}"
    mkdir -p "$SCRIPT_DIR/logs"
    printf '{"op":"%s","phase":"%s","message":"%s","startedAt":"%s","backup":"%s"}\n' \
        "$op" "$phase" "${message//\"/\'}" "$DB_OP_STARTED" "$backup" \
        >"$DB_STATUS_FILE.tmp" 2>/dev/null || return 0
    mv -f "$DB_STATUS_FILE.tmp" "$DB_STATUS_FILE" 2>/dev/null || true
}

# A restore or repair that dies mid-way must not leave "restoring…" as the last word.
db_op_trap() {
    if [[ -z "$DB_OP_DONE" ]]; then
        db_status_json "$1" failed "Interrupted — see logs/database.log and logs/system.out" "${2:-}"
    fi
}

db_confirm() {
    [[ -n "$ASSUME_YES" ]] && return 0
    if { : >/dev/tty; } 2>/dev/null; then
        echo ""
        echo "$1"
        printf 'Proceed? [y/N] ' >/dev/tty
        local ans=''
        read -r ans </dev/tty 2>/dev/null || ans=''
        case "$ans" in
            [Yy]|[Yy][Ee][Ss]) return 0 ;;
            *) echo "Aborted — nothing was changed."; return 1 ;;
        esac
    fi
    echo "Error: no terminal to confirm on; pass --yes to proceed." >&2
    return 1
}

db_stop_instance() {
    if [[ "$DEV_MODE" == true ]]; then do_stop_dev; else do_stop_prod; fi
}

db_start_instance() {
    mkdir -p "$SCRIPT_DIR/logs"
    if [[ "$DEV_MODE" == true ]]; then do_start_dev; else do_start_prod; fi
}

do_db_backup() {
    cd "$SCRIPT_DIR"
    local backups_dir="${DB_BACKUP_OUT:-$SCRIPT_DIR/data/backups}"
    if [[ -n "$DB_LIST" ]]; then
        db_engine list "$backups_dir" "$SCRIPT_DIR/data"
        return
    fi
    mkdir -p "$backups_dir"
    if db_backend_running; then
        echo "==> Backing up through the running instance..."
        local out status body
        out=$(db_api POST /api/system/database/backups) || exit 1
        status="${out##*$'\n'}"
        body="${out%$'\n'*}"
        if [[ "$status" != "201" ]]; then
            echo "Error: backup failed (HTTP $status): $body"
            exit 1
        fi
        local id bytes dir check detail
        id=$(printf '%s' "$body" | sed -n 's/.*"id":"\([^"]*\)".*/\1/p')
        bytes=$(printf '%s' "$body" | sed -n 's/.*"bytes":\([0-9]*\).*/\1/p')
        check=$(printf '%s' "$body" | sed -n 's/.*"check":"\([A-Z_]*\)".*/\1/p')
        detail=$(printf '%s' "$body" | sed -n 's/.*"checkDetail":"\([^"]*\)".*/\1/p')
        out=$(db_api GET /api/system/database) || exit 1
        dir=$(printf '%s' "${out%$'\n'*}" | sed -n 's/.*"backupsDir":"\([^"]*\)".*/\1/p')
        echo "==> $dir/$id ($(db_human "$bytes"))"
        if [[ -n "$DB_BACKUP_OUT" && "$DB_BACKUP_OUT" != "$dir" ]]; then
            cp "$dir/$id" "$DB_BACKUP_OUT/$id"
            echo "==> Copied to $DB_BACKUP_OUT/$id"
        fi
        case "$check" in
            PASSED) echo "==> Checked: $detail" ;;
            FAILED)
                echo "Warning: the backup failed its check: $detail."
                echo "         Restoring it with '${INVOKE} restore' still works, because a restore rewrites the"
                echo "         database first; opened directly with H2's tools, it drops new writes."
                exit 1
                ;;
            *) echo "Warning: the backup was written but not checked: ${detail:-the instance did not say why}." ;;
        esac
    else
        echo "==> Backing up the closed database file..."
        db_engine backup "$SCRIPT_DIR/data" "$backups_dir/jclaw-$(date -u +%Y%m%dT%H%M%SZ).zip"
    fi
}

do_db_restore() {
    cd "$SCRIPT_DIR"
    if [[ -z "$DB_RESTORE_TARGET" ]]; then
        echo "Error: restore needs a backup zip path or a backup id (see '${INVOKE} backup --list')."
        exit 1
    fi
    local zip="$DB_RESTORE_TARGET"
    [[ -f "$zip" ]] || zip="$SCRIPT_DIR/data/backups/$DB_RESTORE_TARGET"
    if [[ ! -f "$zip" ]]; then
        echo "Error: no such backup: $DB_RESTORE_TARGET"
        exit 1
    fi
    echo "==> Validating $zip..."
    db_engine validate "$zip" || exit 1
    local was_running=""
    db_backend_running && was_running=1
    # The start after the swap needs what `restart` resolves up front — java, play,
    # and pnpm on PATH for the SPA gate — so resolve it before anything is stopped.
    [[ -n "$was_running" ]] && check_prereqs
    local note=""
    [[ -n "$was_running" ]] && note=" JClaw will be stopped and started again."
    db_confirm "This replaces the database with the backup from $(db_mtime "$zip").
Everything written since then is lost. The current file and graph are kept in
data/ as jclaw.mv.db.pre-restore-<time> and memory-graph.pre-restore-<time>
until the next successful backup.${note}" || exit 0

    local backup_name
    backup_name=$(basename "$zip")
    DB_OP_BACKUP="$backup_name"
    DB_OP_STARTED=$(date -u +%Y-%m-%dT%H:%M:%SZ)
    # The trap runs after this function's locals are gone, so it reads the global.
    trap 'db_op_trap restore "$DB_OP_BACKUP"' EXIT
    if [[ -n "$was_running" ]]; then
        db_status_json restore stopping "Stopping JClaw…" "$backup_name"
        db_stop_instance
    fi
    db_status_json restore restoring "Restoring ${backup_name}…" "$backup_name"
    echo "==> Restoring..."
    if ! db_engine restore "$SCRIPT_DIR/data" "$zip" "$(date -u +%Y%m%dT%H%M%SZ)" 2>&1 | tee -a "$DB_LOG"; then
        db_status_json restore failed "Restore failed — see logs/database.log" "$backup_name"
        DB_OP_DONE=1
        exit 1
    fi
    if [[ -n "$was_running" ]]; then
        db_status_json restore starting "Starting JClaw…" "$backup_name"
        db_start_instance
    fi
    db_status_json restore "done" "Restored from $backup_name" "$backup_name"
    DB_OP_DONE=1
    echo "==> Done. The database is the backup from $(db_mtime "$zip")."
}

do_db_repair() {
    cd "$SCRIPT_DIR"
    if [[ ! -f "$SCRIPT_DIR/data/jclaw.mv.db" ]]; then
        echo "Error: no database at data/jclaw.mv.db"
        exit 1
    fi
    local was_running=""
    db_backend_running && was_running=1
    [[ -n "$was_running" ]] && check_prereqs
    local note=""
    [[ -n "$was_running" ]] && note=" JClaw will be stopped and started again."
    db_confirm "This rebuilds data/jclaw.mv.db from whatever H2's recovery tool can still read.
Rows on pages it cannot read are lost. The damaged file and everything the
repair creates are kept in data/ until you clean them up.${note}" || exit 0

    local stamp
    stamp=$(date -u +%Y%m%dT%H%M%SZ)
    DB_OP_STARTED=$(date -u +%Y-%m-%dT%H:%M:%SZ)
    trap 'db_op_trap repair' EXIT
    if [[ -n "$was_running" ]]; then
        db_status_json repair stopping "Stopping JClaw…"
        db_stop_instance
    fi
    db_status_json repair repairing "Recovering and rebuilding the database…"
    echo "==> Repairing (this reads the whole file twice; a few minutes on a large database)..."
    local rc=0
    db_engine repair "$SCRIPT_DIR/data" "$stamp" 2>&1 | tee -a "$DB_LOG" || rc=$?
    if [[ $rc -ge 2 ]]; then
        db_status_json repair failed "Repair could not run — see logs/database.log"
        DB_OP_DONE=1
        exit 2
    fi
    if [[ -n "$was_running" ]]; then
        db_status_json repair starting "Starting JClaw…"
        db_start_instance
    fi
    if [[ $rc -eq 0 ]]; then
        db_status_json repair "done" "Repair complete"
    else
        db_status_json repair "done" "Repair incomplete — the damaged file is kept for another attempt"
    fi
    DB_OP_DONE=1
    echo ""
    if [[ $rc -ne 0 ]]; then
        echo "The repair did not recover everything. The files listed above are kept in data/"
        echo "for another attempt. 'db-clean' never deletes them, even after a later repair"
        echo "succeeds, because they can hold the only copy of the missing rows: delete them"
        echo "by hand once you no longer need them."
        return
    fi
    if [[ -n "$DB_CLEAN_AFTER" ]]; then
        ASSUME_YES=true do_db_clean
    elif [[ -z "$ASSUME_YES" ]]; then
        echo "The files the repair created are listed above and kept in data/."
        do_db_clean
    else
        echo "The files the repair created are kept in data/. Once the rebuilt database"
        echo "has proven healthy, remove them with: ${INVOKE} db-clean"
    fi
}

# Out of process rather than at shutdown: do_stop_prod kills a JVM still stopping after 60s,
# which would cut a shutdown-time compaction short.
do_db_compact() {
    cd "$SCRIPT_DIR"
    if [[ ! -f "$SCRIPT_DIR/data/jclaw.mv.db" ]]; then
        echo "Error: no database at data/jclaw.mv.db"
        exit 1
    fi
    local was_running=""
    db_backend_running && was_running=1
    [[ -n "$was_running" ]] && check_prereqs
    local note=""
    [[ -n "$was_running" ]] && note=" JClaw will be stopped and started again."
    db_confirm "This rewrites data/jclaw.mv.db with its live data alone, removing the old copies
of the credentials. The file is replaced only once the rewrite matches it row for row.${note}" || exit 0

    local stamp
    stamp=$(date -u +%Y%m%dT%H%M%SZ)
    DB_OP_STARTED=$(date -u +%Y-%m-%dT%H:%M:%SZ)
    trap 'db_op_trap compact' EXIT
    if [[ -n "$was_running" ]]; then
        db_status_json compact stopping "Stopping JClaw…"
        db_stop_instance
    fi
    db_status_json compact compacting "Compacting the database…"
    echo "==> Compacting..."
    local rc=0
    db_engine compact "$SCRIPT_DIR/data" "$stamp" 2>&1 | tee -a "$DB_LOG" || rc=$?
    if [[ -n "$was_running" ]]; then
        db_status_json compact starting "Starting JClaw…"
        db_start_instance
    fi
    if [[ $rc -ne 0 ]]; then
        db_status_json compact failed "Compaction failed; the database file is unchanged — see logs/database.log"
        DB_OP_DONE=1
        exit 1
    fi
    db_status_json compact "done" "Compaction complete"
    DB_OP_DONE=1
    echo "==> Done. Backups taken before now may still hold the old copies: '${INVOKE} backup --list' marks them."
}

do_db_clean() {
    cd "$SCRIPT_DIR"
    if db_backend_running; then
        # The running instance applies the full gate: repair succeeded, verdict Healthy,
        # nothing corrupt logged since, every restored table readable.
        local out status body
        out=$(db_api POST /api/system/database/repair/clean) || exit 1
        status="${out##*$'\n'}"
        body="${out%$'\n'*}"
        if [[ "$status" != "200" ]]; then
            echo "Refused: $(printf '%s' "$body" | sed -n 's/.*"message":"\([^"]*\)".*/\1/p')"
            exit 1
        fi
        local reclaimed
        reclaimed=$(printf '%s' "$body" | sed -n 's/.*"reclaimedBytes":\([0-9]*\).*/\1/p')
        echo "==> Removed the repair files; $(db_human "$reclaimed") reclaimed."
        return
    fi
    db_engine clean "$SCRIPT_DIR/data" --dry-run || exit 1
    db_confirm "Delete these files? The damaged file goes with them." || exit 0
    db_engine clean "$SCRIPT_DIR/data"
}

do_db_status() {
    cd "$SCRIPT_DIR"
    if db_backend_running; then
        local out status body
        out=$(db_api GET /api/system/database) || exit 1
        status="${out##*$'\n'}"
        body="${out%$'\n'*}"
        if [[ "$status" != "200" ]]; then
            echo "Error: HTTP $status: $body"
            exit 1
        fi
        if command -v python3 >/dev/null 2>&1; then
            DB_STATUS_JSON="$body" python3 - <<'PY'
import json, os
s = json.loads(os.environ["DB_STATUS_JSON"])
def human(b):
    b = b or 0
    for unit in ("B", "KB", "MB"):
        if b < 1024:
            return f"{b:.0f} {unit}" if unit == "B" else f"{b:.1f} {unit}"
        b /= 1024
    return f"{b:.2f} GB"
print(f"Verdict:      {s['verdict']} — {s['reason']}")
print(f"Data file:    {human(s['dataFileBytes'])}  (trace {human(s['traceFileBytes'])}, H2 {s['h2Version']})")
if s.get("preRestoreBytes"):
    print(f"Pre-restore:  {human(s['preRestoreBytes'])} (kept until the next backup)")
print(f"Free space:   {human(s['freeBytes'])}")
age = s.get("lastBackupAgeSeconds")
print("Last backup:  " + (f"{s['lastBackupAt']} ({age // 3600}h {age % 3600 // 60}m ago)" if age is not None else "none"))
print(f"Backups:      {len(s['backups'])} in {s['backupsDir']} (retention {s['retention']}, schedule {s.get('schedule') or 'none'})")
due = (s.get("credentials") or {}).get("due")
if due:
    print("Credentials:  the data file still holds " + ("their old plaintext" if due == "PLAINTEXT" else "copies under the previous secret") + " (remove it with 'compact')")
unencrypted = [b["id"] for b in s["backups"] + (s.get("upgradeCopies") or []) if b.get("unencrypted")]
if unencrypted:
    print(f"Unencrypted:  {len(unencrypted)} backup(s) hold the credentials in plaintext: {', '.join(unencrypted)}")
r = s.get("repair")
if r:
    remnants = sum(f["bytes"] for f in r["files"])
    print(f"Repair {r['stamp']}: {r['summary']}; remnants {human(remnants)} in {len(r['files'])} files")
    print("Cleanup:      " + ("available (db-clean)" if s["cleanupAvailable"] else "not available — " + (s.get("cleanupUnavailableReason") or "")))
else:
    print("Repair remnants: none")
op = s.get("lastOperation")
if op and op.get("phase"):
    print(f"Last {op['op']}: {op['phase']} — {op.get('message') or ''}")
PY
        else
            printf '%s\n' "$body"
        fi
        return
    fi
    echo "Backend: stopped (health needs a running instance)"
    db_engine status "$SCRIPT_DIR/data"
    echo "Free space: $(df -k "$SCRIPT_DIR/data" 2>/dev/null | awk 'NR==2 { printf "%.1f GB", $4/1048576 }')"
    db_engine list "$SCRIPT_DIR/data/backups" "$SCRIPT_DIR/data"
}


# ─── Execute ───

case "$COMMAND" in
    https)
        do_https
        ;;
    no-https)
        do_no_https
        ;;
    secret)
        do_secret
        ;;
    setup)
        do_setup
        ;;
    init-worktree)
        do_init_worktree
        ;;
    reset)
        do_reset
        ;;
    start)
        check_prereqs
        if [[ "$DEV_MODE" == true ]]; then
            mkdir -p "$SCRIPT_DIR/logs"
            do_start_dev
        else
            mkdir -p "$SCRIPT_DIR/logs"
            do_start_prod
        fi
        ;;
    stop)
        if [[ "$DEV_MODE" == true ]]; then
            do_stop_dev
        else
            do_stop_prod
        fi
        # A restart killed outright leaves the funnel it kept with no JVM to take it over.
        funnel_reset_kept
        ;;
    restart)
        check_prereqs
        if [[ "$DEV_MODE" == true ]]; then
            do_stop_dev
            sleep 1
            mkdir -p "$SCRIPT_DIR/logs"
            do_start_dev
        else
            do_restart_prod
        fi
        ;;
    status)
        do_status
        ;;
    logs)
        do_logs
        ;;
    upgrade)
        do_upgrade
        ;;
    backup)
        do_db_backup
        ;;
    restore)
        do_db_restore
        ;;
    repair)
        do_db_repair
        ;;
    compact)
        do_db_compact
        ;;
    db-clean)
        do_db_clean
        ;;
    db-status)
        do_db_status
        ;;
    completion)
        do_completion
        ;;
    shim)
        write_shim && echo "Linked jclaw → ${JCLAW_BIN_DIR:-$HOME/.local/bin}/jclaw"
        ;;
    uninstall)
        do_uninstall
        ;;
    loadtest)
        do_loadtest
        ;;
    scrapetest)
        do_scrapetest ${SCRAPETEST_ARGS[@]+"${SCRAPETEST_ARGS[@]}"}
        ;;
    grapheval)
        do_grapheval ${GRAPHEVAL_ARGS[@]+"${GRAPHEVAL_ARGS[@]}"}
        ;;
    evals)
        do_evals
        ;;
    aot-cache)
        aot_prepare ${AOT_ARGS[@]+"${AOT_ARGS[@]}"}
        ;;
    diagnostics)
        do_diagnostics
        ;;
    check)
        check_prereqs
        do_check
        ;;
    check-arch)
        check_prereqs
        do_check_arch
        ;;
    land)
        do_land
        ;;
    test)
        check_prereqs
        do_test
        ;;
    e2e)
        do_e2e
        ;;
    dist)
        check_prereqs
        do_dist
        ;;
    bundle)
        check_prereqs
        do_bundle
        ;;
esac
