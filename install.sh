#!/bin/sh
# JClaw one-line installer (macOS + Linux)
#
#   curl -fsSL https://github.com/tsukhani/jclaw/releases/latest/download/install.sh | sh
#
# Downloads the self-contained jclaw-bundle.zip from GitHub Releases, installs the
# Java runtime it needs — a self-contained Zulu JRE 25 in ~/.jclaw/jclaw/jre, which JClaw
# keeps patched, unless you ask for your own Java 25+ — extracts the bundle to ~/.jclaw,
# installs a `jclaw` command with bash/zsh tab-completion, and starts JClaw on
# http://localhost:9000.
#
# The bundle bakes in the Play framework, app deps, precompiled classes, the
# prebuilt SPA, and a ./play launcher — so a Java 25 JRE is all the host needs.
#
# Configuration (all optional, via environment variables):
#   JCLAW_HOME      install directory          (default: $HOME/.jclaw)
#   JCLAW_VERSION   release tag, or "latest"    (default: latest)
#   JCLAW_PORT      port to report on launch    (default: 9000)
#   JCLAW_BIN_DIR   where the `jclaw` shim goes (default: $HOME/.local/bin)
#   JCLAW_NO_START  set to 1 to install only, not start
#   JCLAW_ASSUME_YES  set to 1 to answer yes to every question (bubblewrap, the AppArmor profile)
#   JCLAW_NO_JRE    set to 1 to use my own Java 25+ instead of the Zulu JRE
#   JCLAW_INSTALL_JRE  set to 1 to install the Zulu JRE without prompting
#   JCLAW_NO_RC_EDIT   set to 1 to generate completion scripts but not edit your shell rc
#   JCLAW_BUNDLE_URL   override the bundle source (any URL, incl. file://) for
#                      air-gapped / mirror / fork / test installs
#   JCLAW_FORCE_REINSTALL  replace an existing install from scratch, DISCARDING
#                      its database, workspace and credentials. Without it, an
#                      existing install is upgraded in place instead.
#   NO_COLOR        set to disable ANSI color
#
# POSIX sh — no bashisms; runnable under dash/ash via `| sh`.
set -eu

# Only escape the CWD if it's actually broken. A deleted/unreadable working
# directory makes every subshell spew "shell-init: getcwd: ... Operation not
# permitted", which can pollute command output (e.g. the java -version parse).
# But cd'ing away unconditionally breaks per-directory toolchains — jenv / asdf /
# sdkman / a .java-version file pin Java by directory, so leaving the dir would
# resolve a different (often older) java and misreport the version. `pwd -P` runs
# getcwd, so it fails exactly when the CWD is unusable; only then move to $HOME.
if ! pwd -P >/dev/null 2>&1; then
    cd "${HOME:-/}" 2>/dev/null || cd / 2>/dev/null || true
fi

# ─── Configuration ───────────────────────────────────────────────────────────
JCLAW_REPO="tsukhani/jclaw"
JCLAW_HOME="${JCLAW_HOME:-$HOME/.jclaw}"
JCLAW_VERSION="${JCLAW_VERSION:-latest}"
JCLAW_PORT="${JCLAW_PORT:-9000}"
JCLAW_BIN_DIR="${JCLAW_BIN_DIR:-$HOME/.local/bin}"
JCLAW_NO_START="${JCLAW_NO_START:-}"
JCLAW_NO_JRE="${JCLAW_NO_JRE:-}"            # run on the host's Java instead of the Zulu JRE
JCLAW_INSTALL_JRE="${JCLAW_INSTALL_JRE:-}"  # auto-install the JRE without prompting
JCLAW_NO_RC_EDIT="${JCLAW_NO_RC_EDIT:-}"    # don't touch shell rc files (PATH + completion wiring)
JCLAW_BUNDLE_URL="${JCLAW_BUNDLE_URL:-}"    # override bundle source (URL or file://) — air-gap/mirror/test
JCLAW_FORCE_REINSTALL="${JCLAW_FORCE_REINSTALL:-}"  # wipe and reinstall instead of upgrading in place

APP_DIR="$JCLAW_HOME/jclaw"     # bundle zip extracts under a jclaw/ prefix
# Holds what this run downloads and unpacks, and an install it replaces. Inside the install, since no agent's command can
# write there, one that runs on across this installer included (JF-1641).
WORK_DIR="$APP_DIR/.jclaw-install.$$"
JRE_DIR="$WORK_DIR/jre"         # the self-contained Zulu JRE; place_jre says where an upgrade's is, settle_jre where a new install's goes
ASSET="jclaw-bundle.zip"
MIN_JAVA=25
# The module JClaw starts java with: jvm.memory in the bundle's conf/application.conf, not here yet when Java is checked.
JAVA_MODULE=jdk.incubator.vector
AZUL_API="https://api.azul.com/metadata/v1/zulu/packages/"

# Releases after this one carry SHA256SUMS.sig; at or below it they are unsigned.
LAST_UNSIGNED_RELEASE="0.19.25"

# Releases after this one also carry SHA256SUMS.p384.sig, and for them only that one counts (JF-1634): whoever breaks
# P-256 can forge SHA256SUMS.sig, which stays only for installs that know no other key.
LAST_P256_ONLY_RELEASE="1.1.21"

# Public half of the Jenkins credential jclaw-release-signing-key (ECDSA P-256).
# jclaw.sh pins the same keys; ReleaseSigningConformanceTest holds the copies equal.
RELEASE_PUBKEY='-----BEGIN PUBLIC KEY-----
MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEESTRoh6FNrJfdmlUEwT+7VTYneMd
IZGsQ3joF/NEpzn/jTMzI+UT4r/btJ+LTsXpI+pHG+7Rl2VV2mI4dadqSg==
-----END PUBLIC KEY-----'

# Public half of the Jenkins credential jclaw-release-signing-key-p384 (ECDSA P-384).
RELEASE_PUBKEY_P384='-----BEGIN PUBLIC KEY-----
MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAEh69bdR6ls0k0tDEE6XzHOS/fhv4HwTjE
+VTCp80REvj5BJ7utdFTnyqb1sEtILTtbSknXQ7F1o/xLxFFd0gkHvLeMQLdO0u1
OfsgUOwzmyM5qLSrs84iYWLGtWmIf4no
-----END PUBLIC KEY-----'

# ─── Output helpers (TTY + NO_COLOR aware) ───────────────────────────────────
if [ -t 1 ] && [ -z "${NO_COLOR:-}" ]; then
    EMERALD=$(printf '\033[38;2;52;211;153m')
    CYAN=$(printf '\033[1;36m')
    YELLOW=$(printf '\033[1;33m')
    RED=$(printf '\033[1;31m')
    DIM=$(printf '\033[2m')
    BOLD=$(printf '\033[1m')
    RESET=$(printf '\033[0m')
else
    EMERALD=''; CYAN=''; YELLOW=''; RED=''; DIM=''; BOLD=''; RESET=''
fi

step()    { printf '%s==>%s %s\n'    "$EMERALD" "$RESET" "$1"; }
substep() { printf '    %s\n' "$1"; }
warn()    { printf '%swarning:%s %s\n' "$YELLOW" "$RESET" "$1" >&2; }
die()     { printf '%serror:%s %s\n'   "$RED"    "$RESET" "$1" >&2; exit 1; }

banner() {
    printf '\n'
    printf '%s   ▟█▙  ▟█▙     ██╗ ██████╗██╗      █████╗ ██╗    ██╗%s\n' "$EMERALD" "$RESET"
    printf '%s   ███  ███     ██║██╔════╝██║     ██╔══██╗██║    ██║%s\n' "$EMERALD" "$RESET"
    printf '%s    █▜▙▟▛█  ██  ██║██║     ██║     ███████║██║ █╗ ██║%s\n' "$EMERALD" "$RESET"
    printf '%s    █████  ╚████╔╝╚██████╗███████╗██║  ██║╚███╔███╔╝%s\n' "$EMERALD" "$RESET"
    printf '%s     ███    ╚═══╝  ╚═════╝╚══════╝╚═╝  ╚═╝ ╚══╝╚══╝ %s\n' "$EMERALD" "$RESET"
    printf '\n'
    printf '%sJava-first AI automation platform — one-line installer%s\n\n' "$DIM" "$RESET"
}

# ─── Cleanup / rollback ──────────────────────────────────────────────────────
# Removes the download temp dir and the work folder on every exit. On a *failed* exit, restores a
# prior install we moved aside so a botched upgrade never leaves you worse off.
TMP_DL=''
ROLLBACK=''
MOVED_ASIDE=''
cleanup() {
    rc=$?
    [ -n "$TMP_DL" ] && rm -rf "$TMP_DL" 2>/dev/null || true
    if [ "$rc" -ne 0 ] && [ -n "$ROLLBACK" ]; then
        if ! restore_previous 2>/dev/null; then
            warn "install failed — could not put all of the previous install back; the rest of it is in $ROLLBACK"
            return 0
        fi
        warn "install failed — restored the previous install at $APP_DIR"
    fi
    rm -rf "$WORK_DIR" 2>/dev/null || true
    rmdir "$APP_DIR" 2>/dev/null || true    # empty only where this run made it
}
trap cleanup EXIT
# dash runs no EXIT trap when a signal ends it.
trap 'exit 1' HUP INT TERM

# Moves every entry of folder $1 but $WORK_DIR into folder $2, stopping at the first that fails.
move_entries() {
    for _entry in "$1"/* "$1"/.[!.]* "$1"/..?*; do
        if [ "$_entry" = "$WORK_DIR" ] || { [ ! -e "$_entry" ] && [ ! -L "$_entry" ]; }; then continue; fi
        mv "$_entry" "$2/" || return 1
    done
}

# Empties $APP_DIR for the new release. The folder itself stays: on Linux the read-only mount of a command that runs on
# across this installer goes with it.
set_previous_aside() {
    ROLLBACK="$WORK_DIR/previous"
    mkdir -p "$ROLLBACK"
    move_entries "$APP_DIR" "$ROLLBACK" || die "couldn't move the previous install aside."
    MOVED_ASIDE=1
    if rmdir "$ROLLBACK" 2>/dev/null; then ROLLBACK=''; return 0; fi
    substep "moved the previous install aside (restored automatically on failure)"
}

restore_previous() {
    [ -d "$ROLLBACK" ] || return 1
    if [ -n "$MOVED_ASIDE" ]; then
        mkdir "$WORK_DIR/failed" && move_entries "$APP_DIR" "$WORK_DIR/failed" || return 1
    fi
    move_entries "$ROLLBACK" "$APP_DIR"
}

# Past this a failure shouldn't roll back a good extract.
settle_install() {
    if [ -n "$ROLLBACK" ]; then
        mv "$ROLLBACK" "$APP_DIR.rollback.$$" || die "couldn't move the previous install to $APP_DIR.rollback.$$."
        ROLLBACK=''
        substep "the previous install's files are in $APP_DIR.rollback.$$"
    fi
    rm -rf "$WORK_DIR"
}

# ─── The agent sandbox (Linux) ───────────────────────────────────────────────
# >>> agent sandbox (JF-413) — definitions only. install.sh and install-docker.sh carry this block
# word for word; SandboxSetupScriptsTest runs it and holds the profile equal to INSTALL.md's.
# Ubuntu 23.10+ lets a program make the user namespace bwrap needs only under an AppArmor profile granting one.
BWRAP_PROFILE='abi <abi/4.0>,
include <tunables/global>
profile bwrap /usr/bin/bwrap flags=(unconfined) {
  userns,
  include if exists <local/bwrap>
}'
# The JCLAW_* names below are test seams; an operator never needs them.
USERNS_RESTRICT="${JCLAW_USERNS_RESTRICT:-/proc/sys/kernel/apparmor_restrict_unprivileged_userns}"
BWRAP_PROFILE_PATH="${JCLAW_BWRAP_PROFILE_PATH:-/etc/apparmor.d/bwrap}"
TTY="${JCLAW_TTY:-/dev/tty}"
if [ "$(id -u)" = 0 ]; then SUDO=''; else SUDO='sudo'; fi
SUDO="${JCLAW_SUDO-$SUDO}"

# A yes or no from the terminal, since through `| sh` stdin is this script. With no terminal the answer is
# no, so nothing changes unasked; an empty answer takes the default, $2.
ask() {
    [ "${JCLAW_ASSUME_YES:-}" = 1 ] && return 0
    ( true <"$TTY" ) 2>/dev/null || return 1
    printf '    %s ' "$1" >>"$TTY"
    read -r reply <"$TTY" || reply=''
    case "${reply:-$2}" in [Yy]*) return 0 ;; *) return 1 ;; esac
}

needs_bwrap_profile() {
    [ "$(cat "$USERNS_RESTRICT" 2>/dev/null)" = 1 ] && [ ! -e "$BWRAP_PROFILE_PATH" ]
}

ensure_bwrap_profile() {
    needs_bwrap_profile || return 0
    substep "this host restricts user namespaces (Ubuntu 23.10 or later), so bwrap needs an AppArmor profile"
    if ask "Add $BWRAP_PROFILE_PATH with sudo? [y/N]" n \
        && printf '%s\n' "$BWRAP_PROFILE" | $SUDO tee "$BWRAP_PROFILE_PATH" >/dev/null \
        && $SUDO "${JCLAW_APPARMOR_PARSER:-apparmor_parser}" -r "$BWRAP_PROFILE_PATH"; then
        substep "added $BWRAP_PROFILE_PATH"
        return 0
    fi
    substep "not added. INSTALL.md (Ubuntu 23.10 and later) gives the two commands that add it."
    return 1
}
# <<< agent sandbox

# >>> native sandbox (JF-413) — definitions only.
# HarnessSandbox.BWRAP_PROBE, after `bwrap`.
PROBE='--ro-bind / / --dev /dev --proc /proc --tmpfs /tmp true'

# Agents' shell commands run inside bwrap on Linux, and are refused where it cannot start. Never fails the install.
setup_sandbox() {
    [ "$OS" = linux ] || return 0
    step "Checking the agent sandbox"
    if ! command -v bwrap >/dev/null 2>&1; then
        install=''
        for pm in apt-get dnf zypper pacman apk; do
            command -v "$pm" >/dev/null 2>&1 || continue
            case "$pm" in
                pacman) install="pacman -S --noconfirm bubblewrap" ;;
                apk) install="apk add bubblewrap" ;;
                *) install="$pm install -y bubblewrap" ;;
            esac
            break
        done
        # shellcheck disable=SC2086 # the command's words split on purpose
        if [ -n "$install" ] && ask "Agents run shell commands inside bubblewrap. Install it (${SUDO:+$SUDO }$install)? [Y/n]" y \
            && $SUDO $install; then
            substep "installed bubblewrap"
        else
            warn "bubblewrap is not installed, so every agent's shell command will be refused. Install it, then see INSTALL.md (The agent sandbox on Linux)."
            return 0
        fi
    fi
    ensure_bwrap_profile || true
    # shellcheck disable=SC2086 # the probe's words split on purpose
    if out=$(bwrap $PROBE 2>&1); then
        substep "sandbox ok"
        return 0
    fi
    first=$(printf '%s\n' "$out" | head -n 1)
    warn "the agent sandbox cannot start, so every agent's shell command will be refused: $first"
    case "$first" in
        *'uid map'*) substep "this host restricts user namespaces: add the bwrap AppArmor profile (INSTALL.md, Ubuntu 23.10 and later)" ;;
    esac
    return 0
}
# <<< native sandbox

# ─── Platform guard ──────────────────────────────────────────────────────────
# A musl system (Alpine) cannot run a glibc JRE. ldd names the C library; without ldd, the musl loader's presence does.
is_musl() {
    if command -v ldd >/dev/null 2>&1; then
        ldd --version 2>&1 | grep -qi musl
    else
        ls /lib/ld-musl-*.so.1 >/dev/null 2>&1
    fi
}

detect_os() {
    case "$(uname -s)" in
        Linux)
            OS=linux; AZUL_OS=linux
            # Azul's catalog lists musl builds under their own OS name.
            if is_musl; then AZUL_OS=linux-musl; fi ;;
        Darwin) OS=macos;  AZUL_OS=macos  ;;
        MINGW*|MSYS*|CYGWIN*)
            die "this is the Unix installer. On Windows run the PowerShell one:
       irm https://github.com/$JCLAW_REPO/releases/latest/download/install.ps1 | iex" ;;
        *) die "unsupported OS: $(uname -s)" ;;
    esac
    # CPU arch for the Zulu JRE download. Empty ⇒ unrecognized ⇒ no auto-install.
    case "$(uname -m)" in
        x86_64|amd64)  ARCH=x64 ;;
        aarch64|arm64) ARCH=aarch64 ;;
        *)             ARCH='' ;;
    esac
}

# ─── Dependency: a Java 25 runtime ───────────────────────────────────────────
# A fresh install downloads a self-contained Zulu JRE 25 into $JRE_DIR and puts it
# on PATH for this run, even when the host has a usable Java: the bundle's jclaw.sh
# finds it where settle_jre puts it on every later `jclaw` call, and Settings keeps it patched, which it
# cannot do for a Java it did not install. The host's Java 25+ is used only with
# JCLAW_NO_JRE=1, or where Azul has no JRE for this system. An upgrade keeps the Java
# the install runs on: switching it is the operator's choice, in Settings. No sudo, no
# system change — uninstall is just `rm -rf "$JCLAW_HOME"`.
check_java() {
    HOST_JAVA=''
    JRE_UNRUNNABLE=''
    JRE_PROVISIONED=''
    _host_java_home=${JAVA_HOME:-}
    # jclaw.sh starts on that JRE whatever PATH holds, so an upgrade keeps it: replacing it would delete
    # files the running JClaw has open, and on Windows stops at its locked jvm.dll (JF-559).
    if upgrading; then
        place_jre
        _jbin=$(managed_java)
        if [ -n "$_jbin" ] && java_ok "$_jbin"; then
            use_jre "$_jbin"
            substep "Java $JV detected ${DIM}($(command -v java))${RESET}"
            return
        fi
    fi
    if java_ok; then
        if upgrading || [ -n "$JCLAW_NO_JRE" ] || [ -z "$ARCH" ]; then
            substep "Java $JV detected ${DIM}($(command -v java))${RESET}"
            return
        fi
        HOST_JAVA="Java $JV at $(command -v java)"
        REASON="Found $HOST_JAVA, but JClaw runs on a Zulu JRE $MIN_JAVA of its own, which it keeps patched."
    elif [ -n "$JAVA_LACKS_MODULE" ]; then
        REASON="Found Java $JV at $(command -v java), but it lacks the $JAVA_MODULE module JClaw starts with."
    elif command -v java >/dev/null 2>&1; then
        REASON="Found Java ${JV:-?}, but JClaw needs Java $MIN_JAVA or newer."
    else
        REASON="Java was not found on your PATH."
    fi
    if [ -z "$JCLAW_NO_JRE" ] && [ -n "$ARCH" ] && want_jre; then
        if ! find_jre; then
            [ -n "$HOST_JAVA" ] || die "$NO_JRE_WHY — install Java $MIN_JAVA yourself and re-run."
            warn "$NO_JRE_WHY, so JClaw runs on $HOST_JAVA."
            return
        fi
        _host_path=$PATH
        # Called outside any condition, where `set -e` still stops the install on a failed step.
        provision_jre
        if ! java_ok "$JAVA_HOME/bin/java"; then
            if ! "$JAVA_HOME/bin/java" -version >/dev/null 2>&1; then
                # A java that does not run at all was built for another C library or CPU.
                _why="the Zulu JRE in $JAVA_HOME cannot run on this system ($AZUL_OS, $(uname -m))"
                JRE_UNRUNNABLE=Zulu
            elif [ -n "$JAVA_LACKS_MODULE" ]; then
                _why="the Zulu JRE in $JAVA_HOME lacks the $JAVA_MODULE module"
            else
                _why="installed a Zulu JRE but \`java\` still isn't $MIN_JAVA+"
            fi
            [ -n "$HOST_JAVA" ] || die "$_why — please report this."
            # jclaw.sh starts on any Java where it looks for its own, so a broken one cannot stay there.
            rm -rf "$JRE_DIR"
            JRE_PROVISIONED=''
            PATH=$_host_path
            if [ -n "${_host_java_home:-}" ]; then JAVA_HOME=$_host_java_home; else unset JAVA_HOME; fi
            warn "$_why, so JClaw runs on $HOST_JAVA. Please report this."
            return
        fi
        substep "Java $JV ready ${DIM}(managed JRE)${RESET}"
        return
    fi
    if [ -n "$HOST_JAVA" ]; then
        substep "Java $JV detected ${DIM}($(command -v java))${RESET}"
        return
    fi
    java_missing "$REASON"
}

# Once the bundle is in $APP_DIR: Settings offers no switch to a vendor this file lists, one whose Java
# check_java found cannot run here. jclaw.sh adds to it when a start finds the same of a downloaded Java.
record_unrunnable_jre() {
    [ -n "${JRE_UNRUNNABLE:-}" ] || return 0
    { mkdir -p "$APP_DIR/data" && printf '%s\n' "$JRE_UNRUNNABLE" >"$APP_DIR/data/java-runtime.unrunnable"; } 2>/dev/null \
        || warn "couldn't write $APP_DIR/data/java-runtime.unrunnable, so Settings may offer a switch to $JRE_UNRUNNABLE."
}

# Whether the installed jclaw.sh starts on the Java inside the install, which no agent's command can change (JF-1641).
# Releases up to v1.1.22 start on the one beside it.
java_goes_inside() {
    grep -q '^jre_parent()' "$APP_DIR/jclaw.sh" 2>/dev/null
}

# Points $JRE_DIR at the Java of the install being upgraded.
place_jre() {
    JRE_DIR="$JCLAW_HOME/jre"
    if java_goes_inside; then
        # "beside" where a start could not copy in the one an earlier release left there, and runs on it still.
        [ ! -d "$APP_DIR/jre" ] && [ "$(cat "$APP_DIR/.jclaw-java" 2>/dev/null)" = beside ] || JRE_DIR="$APP_DIR/jre"
    elif [ "$JCLAW_VERSION" = latest ] && [ ! -e "$JCLAW_HOME/jre" ]; then
        # JClaw may be running, so inside at once: this run's PATH serves the earlier release's upgrade, and the new one
        # finds it there.
        JRE_DIR="$APP_DIR/jre"
    fi
}

# Once a new install's bundle is in $APP_DIR: puts the JRE this run downloaded where that release looks for it, and has the
# first start take in none from beside the install.
settle_jre() {
    if java_goes_inside; then
        _to="$APP_DIR/jre"
        printf 'inside\n' >"$APP_DIR/.jclaw-java"
    else
        _to="$JCLAW_HOME/jre"
    fi
    [ -n "$JRE_PROVISIONED" ] || return 0
    rm -rf "$_to"
    mv "$JRE_DIR" "$_to" || die "couldn't move the Zulu JRE to $_to."
    JRE_DIR=$_to
    PATH=$_host_path
    use_jre "$(managed_java)"
    substep "Java runtime → ${DIM}$JAVA_HOME${RESET}"
}

# An existing install is upgraded in place, by its own jclaw.sh, rather than replaced.
upgrading() {
    [ -x "$APP_DIR/jclaw.sh" ] && [ -z "$JCLAW_FORCE_REINSTALL" ]
}

# True when a Java >= MIN_JAVA is on PATH, or is $1 when given. Sets JV to the major version.
#   openjdk version "25.0.1" 2025-...  →  25
#   java version "1.8.0_412"           →  1  (correctly rejected)
java_ok() {
    JAVA_LACKS_MODULE=''
    # By its path for the downloaded JRE: dash runs the next java on PATH when one fails to exec.
    _java=${1:-java}
    command -v "$_java" >/dev/null 2>&1 || return 1
    # Pull the version from whichever line carries `version "…"` — never blindly
    # head -n1, since stderr noise (a broken-CWD `getcwd` warning, a
    # `Picked up JAVA_TOOL_OPTIONS` line) can precede it and break the parse.
    JV=$("$_java" -version 2>&1 | sed -n 's/.*version "\([0-9][0-9]*\).*/\1/p' | head -n1)
    [ -n "$JV" ] && [ "$JV" -ge "$MIN_JAVA" ] || return 1
    # A Java without the module refuses to boot JClaw, with nothing saying why.
    "$_java" --add-modules="$JAVA_MODULE" -version >/dev/null 2>&1 || { JAVA_LACKS_MODULE=1; return 1; }
}

# Decide whether to auto-install the JRE. Forced by JCLAW_INSTALL_JRE; else prompt
# on a TTY (default yes); a piped run (the curl|sh case) proceeds — pulling the
# runtime is the point of a one-liner — unless JCLAW_NO_JRE is set.
want_jre() {
    [ -n "$JCLAW_INSTALL_JRE" ] && return 0
    # Try to actually open the terminal — `[ -r /dev/tty ]` passes on the device
    # node even with no controlling tty (CI, `docker run` without -t), which would
    # then make the prompt's redirect fail under `set -e`. In a subshell, because dash
    # exits outright when a redirection fails on `:`, a special builtin.
    if ( : >>"$TTY" ) 2>/dev/null; then
        if upgrading; then _into=$JRE_DIR; else _into="$APP_DIR/jre"; fi
        printf '\n%s%s%s\n' "$YELLOW" "$REASON" "$RESET" >>"$TTY"
        printf 'Download a self-contained Zulu JRE %s (~50 MB) into %s? [Y/n] ' \
            "$MIN_JAVA" "$_into" >>"$TTY"
        ans=''
        read ans <"$TTY" 2>/dev/null || ans=''
        case "$ans" in [Nn]*) return 1 ;; *) return 0 ;; esac
    fi
    substep "${YELLOW}$REASON${RESET} Auto-installing Zulu JRE $MIN_JAVA ${DIM}(set JCLAW_NO_JRE=1 to use your own Java)${RESET}"
    return 0
}

# Find the newest GA plain Zulu JRE for this os/arch in Azul's catalog, setting JRE_URL and
# JRE_SHA. Returns 1, with NO_JRE_WHY saying why, when the catalog cannot be reached or
# offers no JRE.
find_jre() {
    step "Installing Zulu JRE $MIN_JAVA ${DIM}($AZUL_OS/$ARCH)${RESET}"
    _api="${AZUL_API}?java_version=${MIN_JAVA}&os=${AZUL_OS}&arch=${ARCH}&archive_type=tar.gz&java_package_type=jre&release_status=ga&include_fields=sha256_hash&page_size=20"
    if ! _json=$(http_get "$_api"); then
        NO_JRE_WHY="couldn't reach the Azul JRE catalog"
        return 1
    fi
    # Collapse to one object per line, then take the first plain JRE — skip the
    # JavaFX-bundled (fx) and CRaC variants, and on glibc the musl builds the catalog lists beside them.
    _skip='fx|crac|musl'
    if [ "$AZUL_OS" = linux-musl ]; then _skip='fx|crac'; fi
    _obj=$(printf '%s' "$_json" | tr -d '\n' | sed 's/},[[:space:]]*{/}\
{/g' | grep '"download_url"' | grep -viE "$_skip" | head -n1)
    JRE_URL=$(printf '%s' "$_obj" | sed -n 's/.*"download_url":"\([^"]*\)".*/\1/p')
    JRE_SHA=$(printf '%s' "$_obj" | sed -n 's/.*"sha256_hash":"\([0-9a-f]*\)".*/\1/p')
    if [ -z "$JRE_URL" ]; then
        NO_JRE_WHY="no Zulu JRE $MIN_JAVA found for $AZUL_OS/$ARCH in the Azul catalog"
        return 1
    fi
}

# Download, checksum-verify, and unpack the JRE find_jre chose into $JRE_DIR, then put it
# on PATH for the rest of this run. Every failure is fatal.
provision_jre() {
    substep "$(basename "$JRE_URL")"

    mkdir -p "$WORK_DIR"
    _tb="$WORK_DIR/jre.tar.gz"
    download "$JRE_URL" "$_tb" || die "couldn't download the Zulu JRE from $JRE_URL."
    verify_sha256 "$_tb" "$JRE_SHA"

    rm -rf "$JRE_DIR"
    mkdir -p "$JRE_DIR"
    tar -xzf "$_tb" -C "$JRE_DIR" || die "failed to unpack the JRE archive."
    rm -f "$_tb"
    # An upgrade hands over with exec, which runs no EXIT trap.
    if upgrading; then rmdir "$WORK_DIR"; fi

    _jbin=$(managed_java)
    [ -n "$_jbin" ] || die "unpacked the JRE but found no bin/java under $JRE_DIR."
    use_jre "$_jbin"
    JRE_PROVISIONED=1
    if upgrading; then substep "installed → ${DIM}$JAVA_HOME${RESET}"; fi
}

# The bin/java under $JRE_DIR, empty when there is none: the macOS zulu-25.jre/Contents/Home nesting or Linux flat.
managed_java() {
    find "$JRE_DIR" -type f -name java -path '*/bin/java' 2>/dev/null | head -n1
}

# Put the JRE whose bin/java is $1 first on PATH, as JAVA_HOME, for the rest of this run.
use_jre() {
    JAVA_HOME=$(CDPATH='' cd -- "$(dirname "$(dirname "$1")")" && pwd)
    export JAVA_HOME
    PATH="$JAVA_HOME/bin:$PATH"
    export PATH
}

# Verify a download against an expected sha256. Fatal on mismatch; warns (but
# proceeds) only when no checksum or no hashing tool is available.
verify_sha256() {
    _f="$1"; _want="$2"
    if [ -z "$_want" ]; then warn "Azul returned no checksum — skipping JRE verification."; return 0; fi
    if command -v shasum >/dev/null 2>&1; then
        _got=$(shasum -a 256 "$_f" 2>/dev/null | awk '{print $1}')
    elif command -v sha256sum >/dev/null 2>&1; then
        _got=$(sha256sum "$_f" 2>/dev/null | awk '{print $1}')
    else
        warn "no shasum/sha256sum tool — skipping JRE checksum verification."; return 0
    fi
    [ "$_got" = "$_want" ] || die "JRE checksum mismatch (wanted $_want, got ${_got:-none}) — aborting."
    substep "checksum verified ${DIM}(sha256)${RESET}"
}

# GET a URL to stdout (for the Azul catalog API).
http_get() {
    if command -v curl >/dev/null 2>&1; then curl -fsSL "$1"
    elif command -v wget >/dev/null 2>&1; then wget -qO- "$1"
    else die "need curl or wget to query the Azul JRE catalog."; fi
}

java_missing() {
    printf '%serror:%s %s\n\n' "$RED" "$RESET" "$1" >&2
    printf 'JClaw needs a Java %s+ runtime.\n' "$MIN_JAVA" >&2
    [ -n "${ARCH:-}" ] && printf '  Auto-install it:  re-run with %sJCLAW_INSTALL_JRE=1%s (downloads a Zulu JRE %s).\n' "$CYAN" "$RESET" "$MIN_JAVA" >&2
    case "${OS:-}" in
        macos) printf '  Or with Homebrew: %sbrew install --cask zulu@%s%s\n' "$CYAN" "$MIN_JAVA" "$RESET" >&2 ;;
        linux) printf '  Or your package manager (after adding the Azul repo): %ssudo apt install zulu%s-jdk%s\n' "$CYAN" "$MIN_JAVA" "$RESET" >&2 ;;
    esac
    printf '  Or download:      %shttps://www.azul.com/downloads/?package=jre%s\n' "$CYAN" "$RESET" >&2
    exit 1
}

# ─── Download helper (curl or wget) ──────────────────────────────────────────
download() {
    url="$1"; out="$2"
    if command -v curl >/dev/null 2>&1; then
        curl -fL --progress-bar -o "$out" "$url"
    elif command -v wget >/dev/null 2>&1; then
        wget --show-progress -qO "$out" "$url"
    else
        die "need curl or wget to download the bundle."
    fi
}

resolve_url() {
    # Explicit override: a full URL (incl. file://) to the bundle zip. For
    # air-gapped/mirror/fork installs and end-to-end testing.
    if [ -n "$JCLAW_BUNDLE_URL" ]; then
        echo "$JCLAW_BUNDLE_URL"
        return
    fi
    if [ "$JCLAW_VERSION" = "latest" ]; then
        # GitHub redirects this to the newest release's asset.
        echo "https://github.com/$JCLAW_REPO/releases/latest/download/$ASSET"
    else
        tag="$JCLAW_VERSION"
        case "$tag" in v*) ;; *) tag="v$tag" ;; esac   # tolerate "0.13.40" or "v0.13.40"
        echo "https://github.com/$JCLAW_REPO/releases/download/$tag/$ASSET"
    fi
}

sha256_of() {
    if command -v shasum >/dev/null 2>&1; then shasum -a 256 "$1" 2>/dev/null | awk '{print $1}'
    elif command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" 2>/dev/null | awk '{print $1}'
    fi
}

# 0 when version $1 is no later than release $2. "latest" never is: a latest with no signature, or with only the
# P-256 one, is what a swapped release looks like.
no_later_than() {
    case "${1#v}" in ''|*[!0-9.]*) return 1 ;; esac
    printf '%s %s\n' "${1#v}" "$2" | awk '{
        split($1, a, "."); split($2, b, ".")
        for (i = 1; i <= 3; i++) {
            if (a[i] + 0 < b[i] + 0) exit 0
            if (a[i] + 0 > b[i] + 0) exit 1
        }
        exit 0
    }'
}

# Proves bundle $1 is the one the Release stage built: SHA256SUMS must verify
# under the pinned key its version calls for and list the bundle's hash. Scratch files go in $2.
# A machine with no openssl is warned and installs unverified; a signature
# that is missing or wrong is fatal, since that part an attacker controls.
verify_bundle() {
    _zip="$1"; _dir="$2"
    if [ -n "$JCLAW_BUNDLE_URL" ]; then
        substep "bundle source overridden — skipping signature verification"
        return 0
    fi
    if no_later_than "$JCLAW_VERSION" "$LAST_UNSIGNED_RELEASE"; then
        warn "release $JCLAW_VERSION predates signed releases — installing it unverified."
        return 0
    fi
    if ! command -v openssl >/dev/null 2>&1; then
        warn "openssl is not installed, so the release signature cannot be checked — installing the bundle unverified."
        return 0
    fi
    if no_later_than "$JCLAW_VERSION" "$LAST_P256_ONLY_RELEASE"; then
        _key="$RELEASE_PUBKEY"; _sig=SHA256SUMS.sig
    else
        _key="$RELEASE_PUBKEY_P384"; _sig=SHA256SUMS.p384.sig
    fi
    _base="${URL%/*}"
    { http_get "$_base/SHA256SUMS" >"$_dir/SHA256SUMS" \
        && http_get "$_base/$_sig" >"$_dir/$_sig"; } 2>/dev/null \
        || die "could not fetch SHA256SUMS and its signature — refusing to install an unverified bundle."
    printf '%s\n' "$_key" >"$_dir/release.pub"
    # Exit status, not output: LibreSSL and OpenSSL word a failed verify differently.
    openssl dgst -sha256 -verify "$_dir/release.pub" \
        -signature "$_dir/$_sig" "$_dir/SHA256SUMS" >/dev/null 2>&1 \
        || die "the signature on SHA256SUMS is not valid — refusing to install."
    _want=$(awk -v a="$ASSET" '($2 == a || $2 == "*" a) {print $1; exit}' "$_dir/SHA256SUMS")
    # openssl rather than sha256_of: it is known present here, shasum is not.
    _got=$(openssl dgst -sha256 "$_zip" 2>/dev/null | awk '{print $NF}')
    if [ -z "$_want" ] || [ "$_got" != "$_want" ]; then
        die "$ASSET does not match the signed checksum (wanted ${_want:-none}, got ${_got:-none}) — refusing to install."
    fi
    substep "release signature verified"
}

# Record the version installed and the checksum of conf/application.conf *as
# shipped*. `jclaw.sh upgrade` compares the live conf against this to tell an
# operator's edits from an untouched default: matching means it can safely
# install the new release's conf, differing means it must keep theirs.
# Absent (installs predating this) is read as "edited", which is the side that
# cannot lose someone's work.
write_manifest() {
    _ver=$(sed -n 's/^application\.version=\(.*\)/\1/p' "$APP_DIR/conf/application.conf" 2>/dev/null | head -1)
    printf 'version=%s\nconf_sha256=%s\ninstalled_at=%s\n' \
        "$_ver" "$(sha256_of "$APP_DIR/conf/application.conf")" \
        "$(date -u +%Y-%m-%dT%H:%M:%SZ)" >"$APP_DIR/.jclaw-manifest" 2>/dev/null || true
}

extract() {
    zip="$1"; dest="$2"
    if command -v unzip >/dev/null 2>&1; then
        unzip -q -o "$zip" -d "$dest"
    elif command -v jar >/dev/null 2>&1; then
        # `jar` is a JDK tool — present only when the host already had a full JDK
        # (an auto-installed JRE has none), so unzip is the primary path.
        ( cd "$dest" && jar xf "$zip" )
    else
        die "need 'unzip' (or a JDK's 'jar' tool) to extract the bundle."
    fi
}

# Make the `jclaw` shim reachable from future shells by ensuring $JCLAW_BIN_DIR is
# on PATH. Sentinel-guarded, idempotent, existing-rc-only, honors JCLAW_NO_RC_EDIT.
# The appended line re-checks PATH at every shell start, so it never stacks dupes.
wire_path() {
    case ":$PATH:" in
        *":$JCLAW_BIN_DIR:"*) substep "${DIM}$JCLAW_BIN_DIR already on PATH${RESET}"; return 0 ;;
    esac

    _hint="export PATH=\"$JCLAW_BIN_DIR:\$PATH\""
    if [ -n "$JCLAW_NO_RC_EDIT" ]; then
        substep "skipped PATH wiring (JCLAW_NO_RC_EDIT set) — add it yourself: ${CYAN}$_hint${RESET}"
        return 0
    fi

    _sh="${SHELL:-}"; _sh="${_sh##*/}"
    case "$_sh" in
        bash) _rc="$HOME/.bashrc" ;;
        zsh)  _rc="$HOME/.zshrc" ;;
        *)    substep "shell '${_sh:-unknown}' — add to your shell rc: ${CYAN}$_hint${RESET}"; return 0 ;;
    esac

    if [ ! -f "$_rc" ]; then
        substep "no $_rc yet — add this to it: ${CYAN}$_hint${RESET}"
        return 0
    fi
    if grep -q 'jclaw PATH (managed)' "$_rc" 2>/dev/null; then
        substep "PATH already wired in ${DIM}$_rc${RESET} ${DIM}(restart your shell)${RESET}"
        return 0
    fi
    if {
        printf '\n# >>> jclaw PATH (managed) >>>\n'
        printf 'case ":$PATH:" in *":%s:"*) ;; *) export PATH="%s:$PATH" ;; esac\n' "$JCLAW_BIN_DIR" "$JCLAW_BIN_DIR"
        printf '# <<< jclaw PATH (managed) <<<\n'
    } >>"$_rc" 2>/dev/null; then
        substep "added ${CYAN}$JCLAW_BIN_DIR${RESET} to PATH in ${DIM}$_rc${RESET} ${DIM}(restart your shell or: source $_rc)${RESET}"
    else
        substep "could not write $_rc — add this line yourself: ${CYAN}$_hint${RESET}"
    fi
}

# ─── Main ────────────────────────────────────────────────────────────────────
banner
detect_os

step "Checking prerequisites"
# jclaw.sh, which manages the install from here on, is a bash script; Alpine and other minimal systems ship without bash.
command -v bash >/dev/null 2>&1 || die "JClaw needs bash, which this system lacks — install it (on Alpine: apk add bash) and re-run."
# Before the Java, whose download makes $APP_DIR.
if [ -d "$APP_DIR" ] && [ -n "$JCLAW_FORCE_REINSTALL" ]; then
    warn "JCLAW_FORCE_REINSTALL is set — $APP_DIR will be replaced from scratch."
    warn "Its database, workspace, credentials and installed apps will be lost."
fi
check_java
# Before the upgrade handoff below, which execs jclaw.sh: an install made before the sandbox needed bwrap gets it too.
setup_sandbox

# Re-running the installer over an existing install is the obvious way to
# update, so it has to be the safe one. The install path below replaces $APP_DIR
# wholesale and the release archive ships no data/, workspace/, logs/,
# public/apps/ or certs/.env — so without this handoff, "update" would mean
# "delete the database, the agent workspace and the session-signing secret".
# `jclaw.sh upgrade` carries all of that across, backs the database up first,
# and rolls back a release that fails to start.
if upgrading; then
    upgrade_args="upgrade --yes"
    [ "$JCLAW_VERSION" != "latest" ] && upgrade_args="$upgrade_args --version $JCLAW_VERSION"

    if grep -q '^do_upgrade()' "$APP_DIR/jclaw.sh" 2>/dev/null; then
        step "Existing install detected at $APP_DIR — upgrading in place"
        if [ -n "$JCLAW_BUNDLE_URL" ]; then
            JCLAW_UPGRADE_ASSET_URL="$JCLAW_BUNDLE_URL"
            export JCLAW_UPGRADE_ASSET_URL
        fi
        # shellcheck disable=SC2086
        exec "$APP_DIR/jclaw.sh" $upgrade_args
    fi

    # The install predates `jclaw.sh upgrade` — which is every install made
    # before this feature shipped, so this is the one-time migration path, not
    # an edge case. Seed the newer helper into the existing tree and let it do
    # the work: it already knows how to carry state, back up the database and
    # roll back, and reimplementing any of that here would give the two copies
    # a chance to disagree. Hands it the archive we just fetched (file://) so
    # the ~190 MB is downloaded once, not twice.
    step "Existing install detected at $APP_DIR — fetching the upgrade helper"
    URL="${JCLAW_BUNDLE_URL:-$(resolve_url)}"
    TMP_DL=$(mktemp -d "${TMPDIR:-/tmp}/jclaw-install.XXXXXX")
    ZIP="$TMP_DL/$ASSET"
    substep "$JCLAW_VERSION → ${DIM}$URL${RESET}"
    download "$URL" "$ZIP"
    verify_bundle "$ZIP" "$TMP_DL"
    extract "$ZIP" "$TMP_DL/staged"
    [ -f "$TMP_DL/staged/jclaw/jclaw.sh" ] \
        || die "the downloaded archive has no jclaw/jclaw.sh — the layout may have changed."
    # Pinning an old release with JCLAW_VERSION lands here with a helper that
    # predates upgrade too. Say so, rather than copying it in and letting the
    # handoff below fail with an unknown-argument usage dump.
    grep -q '^do_upgrade()' "$TMP_DL/staged/jclaw/jclaw.sh" 2>/dev/null || die \
"the requested release ($JCLAW_VERSION) predates in-place upgrade, so it cannot
       upgrade the install at $APP_DIR.
       Install a newer release (unset JCLAW_VERSION), or — accepting that it
       DELETES the database, workspace and credentials — reinstall from scratch
       with JCLAW_FORCE_REINSTALL=1."
    cp "$TMP_DL/staged/jclaw/jclaw.sh" "$APP_DIR/jclaw.sh"
    chmod +x "$APP_DIR/jclaw.sh"

    step "Upgrading in place"
    JCLAW_UPGRADE_ASSET_URL="file://$ZIP"
    export JCLAW_UPGRADE_ASSET_URL
    # Not exec: the EXIT trap has to survive to delete $TMP_DL, which still
    # holds the archive the upgrade is reading.
    # shellcheck disable=SC2086
    "$APP_DIR/jclaw.sh" $upgrade_args
    exit $?
fi

step "Resolving release"
URL=$(resolve_url)
substep "$JCLAW_VERSION → ${DIM}$URL${RESET}"

step "Downloading $ASSET ${DIM}(~190 MB, first run only)${RESET}"
mkdir -p "$WORK_DIR/bundle"
ZIP="$WORK_DIR/bundle/$ASSET"
download "$URL" "$ZIP"
verify_bundle "$ZIP" "$WORK_DIR/bundle"

step "Installing to $APP_DIR"
set_previous_aside
extract "$ZIP" "$JCLAW_HOME"
[ -f "$APP_DIR/jclaw.sh" ] || die "extract did not produce $APP_DIR/jclaw.sh — the archive layout may have changed."
chmod +x "$APP_DIR/jclaw.sh" "$APP_DIR/play" "$APP_DIR/gradlew" 2>/dev/null || true
write_manifest
settle_jre
record_unrunnable_jre
substep "extracted"

# Convenience shim so `jclaw` works from anywhere. Delegated to the bundle's own
# `shim` command, for the same reason completion is below: `upgrade` refreshes
# the shim too, and two writers of one file drift.
JCLAW_BIN_DIR="$JCLAW_BIN_DIR" "$APP_DIR/jclaw.sh" shim >/dev/null \
    || die "could not write the jclaw shim to $JCLAW_BIN_DIR"
substep "linked ${CYAN}jclaw${RESET} → $JCLAW_BIN_DIR/jclaw"

# Shell tab-completion for `jclaw`/`jclaw.sh`. Delegated to the bundle's own
# `completion install` so the command list stays single-sourced; best-effort,
# never fails the install. Honors JCLAW_NO_RC_EDIT.
step "Enabling shell completion"
"$APP_DIR/jclaw.sh" completion install || substep "completion setup skipped (non-fatal)"

step "Putting jclaw on PATH"
wire_path

settle_install

# ─── Launch ──────────────────────────────────────────────────────────────────
if [ -n "$JCLAW_NO_START" ]; then
    step "Install complete"
    printf '\n  Start it with:  %s%s/jclaw.sh start%s\n' "$CYAN" "$APP_DIR" "$RESET"
else
    step "Starting JClaw"
    "$APP_DIR/jclaw.sh" start || die "JClaw failed to start — see the output above."
fi

# ─── Summary ─────────────────────────────────────────────────────────────────
printf '\n%s✓ JClaw is installed.%s\n\n' "$BOLD$EMERALD" "$RESET"
[ -z "$JCLAW_NO_START" ] && printf '  Open       %shttp://localhost:%s%s\n' "$CYAN" "$JCLAW_PORT" "$RESET"
printf '  Manage     %sjclaw status%s · %sjclaw stop%s · %sjclaw restart%s\n' \
    "$CYAN" "$RESET" "$CYAN" "$RESET" "$CYAN" "$RESET"
printf '  Installed  %s%s\n' "$DIM" "$APP_DIR$RESET"
printf '  Uninstall  %sjclaw uninstall%s %s(removes %s, undoes completion)%s\n' \
    "$CYAN" "$RESET" "$DIM" "$JCLAW_HOME" "$RESET"
printf '\n'
