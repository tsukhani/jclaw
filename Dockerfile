# JClaw self-contained Docker build.
#
# Builds the playBundle from source in Stage 1 — no need to pre-run
# `./gradlew playBundle` on the host first. The runtime stage ships
# only the unpacked bundle plus the Azul Zulu 25 JRE.
#
# Build context: the repo root. .dockerignore strips out the heavy
# generated trees (node_modules/, .gradle/, build/, precompiled/) so the
# bundle stage rebuilds them fresh from source rather than reusing
# possibly-stale host artifacts.
#
# Cache layering principle: stable instructions come first (apt, play1
# fork install — change rarely), volatile come last (the
# source-tree COPY + playBundle RUN — change every iteration). Inside
# Stage 1's build RUN, BuildKit cache mounts persist Gradle's dep cache,
# pnpm's content-addressed store, and the project's resolved
# frontend/node_modules across builds even though the COPY
# layer they sit under invalidates per source change — saves ~60-90 s of
# dep resolution + pnpm install on warm-cache rebuilds. The mounts hold
# no application state; missing them just reverts to clean rebuilds.

# ── Stage 1: Build the playBundle zip ──────────────────────────────────────
# Azul Zulu 25 JDK (Ubuntu noble base) + Node 26 + Play 1.13.x; Gradle is
# the version the repo's wrapper pins. `./gradlew playBundle` runs the play1
# plugin's full pipeline:
#   1. pnpm install + pnpm run generate (Nuxt SPA → frontend/.output/public/)
#   2. copy frontend SPA into public/spa/
#   3. javac on app/, template precompile → precompiled/
#   4. resolve runtime deps + framework jars into the bundle's lib/
#   5. assemble dist/<rootProject.name>-bundle.zip with the ./play launcher
#
# The output zip is self-contained: precompiled bytecode, framework jar +
# framework lib, Gradle-resolved app deps, extracted modules, the built
# SPA, and a launcher (./play at the bundle root, +x preserved via
# ZipFileSystem POSIX attrs) that invokes `java -classpath ...
# play.server.Server` directly. We unpack it inline so Stage 2's COPY
# pulls a flat /app tree.
#
# --platform=$BUILDPLATFORM pins this stage to the builder's own architecture
# instead of the target's. Emulated (the Jenkins agent registers QEMU binfmt to
# produce arm64), the forked playPrecompile JVM ran ~21x slower and then
# deadlocked in JVM shutdown after logging "Done.", hanging the build until the
# pipeline timeout. Everything this stage emits is arch-neutral: the bundle
# carries no sherpa-onnx native lib, which JClaw fetches on first use (JF-1097).
# Major tag plus digest: Azul re-pushes version tags with OS updates, so only a
# digest is reproducible, and Renovate bumps it on each push.
FROM --platform=$BUILDPLATFORM azul/zulu-openjdk:25@sha256:b4e8e06bf1249494d31f71c047e4047806ba81de7210c0cdac5808326008a931 AS bundle-stage

ENV DEBIAN_FRONTEND=noninteractive

# TARGETARCH and BUILDARCH are buildx-provided global ARGs (amd64, arm64,
# …) that have to be redeclared inside each stage that wants to read them;
# without the ARG lines they stay empty in this stage's RUN commands.
# Both key the cache mounts below.
ARG TARGETARCH
ARG BUILDARCH

# Toolchain. unzip extracts the play1 release zip + the bundle. curl/git fetch the play1 fork. Node 26 runs Nuxt and vitest; pnpm is
# installed on its own because Node 25+ no longer ships corepack, and corepack
# could not launch pnpm 12 regardless — it is a per-platform native binary now.
# pnpm reads the version pinned in frontend/package.json's "packageManager"
# field and verifies it against frontend/pnpm-lock.yaml on first invocation.
#
# Each installer is fetched to a file, then run: `curl ... | sh` reports the
# shell's exit status, so a failed fetch would leave the layer green and the
# toolchain absent. curl retries the fetch; the wrapper retries the run, which
# is where these scripts do their own downloading — pnpm's dist-tag lookup to
# registry.npmjs.org 502'd there on v0.18.41's arm64 leg, 12 s after the amd64
# leg's identical request succeeded, and took the whole release build with it.
RUN retry() { n=0; until "$@"; do n=$((n + 1)); [ "$n" -ge 5 ] && return 1; sleep $((n * 3)); done; }; \
    echo 'Acquire::Retries "5";' > /etc/apt/apt.conf.d/80-retries && \
    apt-get update && \
    apt-get install -y --no-install-recommends \
        ca-certificates curl unzip git gnupg && \
    curl -fsSL --retry 5 --retry-all-errors \
        https://deb.nodesource.com/setup_26.x -o /tmp/nodesource.sh && \
    retry bash /tmp/nodesource.sh && \
    apt-get install -y --no-install-recommends nodejs && \
    curl -fsSL --retry 5 --retry-all-errors \
        https://get.pnpm.io/install.sh -o /tmp/pnpm-install.sh && \
    retry env ENV=/root/.bashrc SHELL=/bin/bash sh /tmp/pnpm-install.sh && \
    rm -f /tmp/nodesource.sh /tmp/pnpm-install.sh && \
    rm -rf /var/lib/apt/lists/*
# $PNPM_HOME/bin, not $PNPM_HOME: pnpm 12 installs the executable one level
# down and prints that path itself. pnpm 11 was reachable from the parent,
# which is what makes the wrong one look right until a build says
# "pnpm: not found" immediately after a successful install.
ENV PNPM_HOME=/root/.local/share/pnpm
ENV PATH=$PNPM_HOME/bin:$PATH
# The package store moves out of $PNPM_HOME: pnpm 12's installer puts pnpm itself
# in $PNPM_HOME/store, so the store's cache mount below would hide pnpm on any
# builder whose cache lacks those files (JF-192).
RUN pnpm config set --global store-dir /root/.cache/pnpm-store

# Play 1.13.x — tsukhani/play1 fork at /opt/play1, matching the path
# build.gradle.kts (frameworkPath) and settings.gradle.kts (gradle-plugin-repo)
# both point at. The exact version is pinned in .play-version at the
# repo root (single source of truth shared with build.gradle.kts and
# the .devcontainer Dockerfile). build.gradle.kts also enforces a
# 1.13.x range at configure time, so a typo in .play-version fails
# the build with a clear message rather than producing mysterious
# "play-X.Y.Z.jar not found" errors deeper down.
COPY .play-version /tmp/.play-version
RUN PLAY_VERSION=$(tr -d '[:space:]' < /tmp/.play-version) && \
    test -n "$PLAY_VERSION" || (echo "Could not read .play-version" && exit 1) && \
    curl -fsSL -L --retry 5 --retry-all-errors \
        "https://github.com/tsukhani/play1/releases/download/v${PLAY_VERSION}/play-${PLAY_VERSION}.zip" \
        -o /tmp/play.zip && \
    unzip -q /tmp/play.zip -d /opt/ && \
    ln -s "/opt/play-${PLAY_VERSION}" /opt/play1 && \
    ln -s /opt/play1/play /usr/local/bin/play && \
    rm /tmp/play.zip /tmp/.play-version

WORKDIR /src
COPY . /src/

# Initialize a throwaway git repo so PlayBundleTask's `git ls-files
# --cached --others --exclude-standard` source enumeration succeeds.
# .dockerignore strips the host's .git/ from the build context (would
# bloat by the full repo history), but the plugin uses git as a layered-
# .gitignore parser, not for VCS metadata. A `git init` with no commits
# leaves --cached empty and lets --others --exclude-standard walk the
# working tree honoring every .gitignore (root, frontend/, nested) just
# as the plugin expects. user.email/name are unset because we never
# commit — `git init` itself doesn't need them.
#
# BuildKit cache mounts (require Docker 23.0+ / BuildKit on by default).
# Mounts marked [per-target] use id=…-${BUILDARCH}-${TARGETARCH}; [shared]
# mounts are content-addressed or read-mostly and safe to pool. TARGETARCH
# separates the two concurrent target builds — BuildKit mounts default to
# sharing=shared, which would drop two simultaneous pnpm/Nuxt runs into one
# node_modules tree. BUILDARCH is what the trees are valid *for*: pnpm
# resolves optional native packages against the running CPU, so a tree left
# behind by an emulated build serves the wrong lightningcss binding to a
# native one.
#   /root/.gradle              [per-target] Gradle's user cache — resolved
#                              jars, dep metadata, configuration cache,
#                              and the distribution ./gradlew downloads.
#                              ~500 MB warm. Gradle takes exclusive locks
#                              on this tree, so a shared id would serialise
#                              the two target builds for their whole run.
#   /root/.cache/pnpm-store    [shared] pnpm's content-addressed store
#                              (store-dir, set above). ~200 MB. Writes are
#                              hash-addressed adds, so concurrent builds pool
#                              it safely and skip re-downloading the same
#                              tarballs. Never under $PNPM_HOME: that holds
#                              pnpm itself, in its own store/ and global/,
#                              and a cache mount starts empty, so mounting
#                              there hid pnpm from this RUN ("pnpm: not
#                              found", exit 127) on every builder whose cache
#                              did not already hold it.
#   /src/frontend/node_modules [per-target] pnpm's project-resolved tree
#                              (symlinks into the store). ~200 MB. A
#                              mutable tree that two simultaneous `pnpm
#                              install` + `nuxi generate` runs would
#                              corrupt if they shared it.
# These mounts hold no application state — eviction reverts to clean
# rebuilds, never to corrupt artifacts. CI that doesn't carry a warm
# BuildKit cache simply pays the dep-resolution cost once and exits.
#
# --no-daemon because this runs in a container that exits — the daemon
# is overhead with no warm-cache payoff. After the bundle is built we
# extract it and drop the zip to keep the stage's layer slim (the
# unpacked tree gets COPY'd into Stage 2, the zip would just be dead
# weight on the way through).
#
# Deliberately NOT running `./gradlew playSecret` here. Baking a secret into
# the image is a layer-caching anti-pattern: a cold cache regenerates it
# needlessly on every source change; a warm cache reuses the same secret
# across rebuilds, leaking it as an admin-session-forgery primitive
# shared between everyone who pulls the image. The secret is generated
# fresh per-container at entrypoint time instead — see
# docker-entrypoint.sh.
RUN --mount=type=cache,target=/root/.gradle,id=gradle-${BUILDARCH}-${TARGETARCH} \
    --mount=type=cache,target=/root/.cache/pnpm-store \
    --mount=type=cache,target=/src/frontend/node_modules,id=node_modules-${BUILDARCH}-${TARGETARCH} \
    git init -q && \
    ./gradlew --no-daemon playBundle && \
    mkdir /staging && \
    unzip -q dist/jclaw-bundle.zip -d /staging && \
    rm dist/jclaw-bundle.zip

# ── Stage 2: Runtime on Ubuntu 26.04 + Zulu 25 JRE ──────────────────────────
# The unpacked bundle just needs a Java 25 runtime to launch via the
# bundled `./play` launcher — no javac, no Node, no pnpm, no Python, no
# Play CLI. We install Azul's Zulu 25 JRE from their apt repo onto
# ubuntu:26.04 rather than using azul/zulu-openjdk:25-jre-headless-latest
# directly: the upstream image is pinned to Ubuntu 22.04 (jammy), which
# freezes tesseract-ocr at 4.1.1 and ships ~500 MB vs resolute's ~160 MB
# base. The JRE binary is identical either way; the difference is the
# surrounding OS. The JRE lands at /usr/lib/jvm/zulu25-ca-amd64 with a
# /usr/lib/jvm/zulu25 symlink, matching the upstream image's layout.
#
# Runtime contents:
#   - zulu25-jre-headless         JRE for the Play JVM (the only HARD requirement)
#   - openssl                     entrypoint self-signs PEM cert + key
#   - tesseract-ocr               DocumentsTool's OCR path
#   - ffmpeg                      WhisperTranscriber audio→PCM coercion
#                                 (local Whisper only; cloud transcription
#                                 clients ship raw bytes to the API)
#   - lib(asound|atk|...)t64+ etc Playwright/Chromium shared libs. Chromium itself and the
#                                 Playwright driver's Node.js are not baked in: JClaw downloads
#                                 them on first browser use, as a bundle install does, onto the
#                                 data volume so they survive image upgrades.
#   - curl                        docker-compose healthcheck probe
#   - bash                        ./play launcher (already in base)
#
# Layer order is engineered for cache stability across source-only local
# rebuilds. The volatile bundle COPY (~880 MB unpacked) sits at the end
# so apt installs, ENV declarations, the entrypoint COPY, and `mkdir` all stay cached when only application
# code changes. Metadata instructions (ENTRYPOINT, EXPOSE, CMD) sit
# after the bundle COPY because they re-stamp cheaply (no filesystem
# diff) — a quick CMD edit shouldn't drag the bundle COPY into a
# cache-miss.
#
# A release candidate skips that cache for this stage on purpose, pulling
# the base fresh and naming the stage in --no-cache-filter (JF-533), so
# each release takes that day's Zulu and OS patches. Keep the installs
# unpinned, and the stage name in step with the Jenkinsfile.
FROM ubuntu:26.04 AS runtime

LABEL org.opencontainers.image.source=https://github.com/tsukhani/jclaw

ENV DEBIAN_FRONTEND=noninteractive

# Single RUN so apt lists are dropped in the same layer they were
# resolved from. Two `apt-get update` calls because the Azul sources
# file doesn't exist until midway through.
#
# Ubuntu 24.04+ ran the time_t 64-bit ABI transition — the t64 suffix on
# libasound2, libatk*, libatspi*, libcups2, libglib2 below is load-bearing;
# the un-suffixed jammy-era names no longer resolve.
RUN echo 'Acquire::Retries "5";' > /etc/apt/apt.conf.d/80-retries && \
    apt-get update && \
    apt-get install -y --no-install-recommends \
        ca-certificates curl gnupg && \
    curl -fsSL --retry 5 --retry-all-errors https://repos.azul.com/azul-repo.key \
        | gpg --dearmor -o /usr/share/keyrings/azul.gpg && \
    echo "deb [signed-by=/usr/share/keyrings/azul.gpg] https://repos.azul.com/zulu/deb stable main" \
        > /etc/apt/sources.list.d/zulu.list && \
    apt-get update && \
    apt-get install -y --no-install-recommends \
        zulu25-jre-headless \
        openssl \
        tesseract-ocr \
        ffmpeg \
        tini \
        bubblewrap \
        git \
        libasound2t64 libatk-bridge2.0-0t64 libatk1.0-0t64 libatspi2.0-0t64 \
        libcairo2 libcups2t64 libdbus-1-3 libdrm2 libgbm1 libglib2.0-0t64 \
        libnspr4 libnss3 libpango-1.0-0 libwayland-client0 libx11-6 \
        libxcb1 libxcomposite1 libxdamage1 libxext6 libxfixes3 \
        libxkbcommon0 libxrandr2 && \
    rm -rf /var/lib/apt/lists/*

# Combined into one ENV block — five values, one layer.
# LANG: without a UTF-8 locale the JVM encodes process arguments and file
# names as ASCII (sun.jnu.encoding), so `exec` would turn "café" into "caf?".
# JCLAW_CONTAINER makes the in-app upgrade refuse: here the image is the
# upgrade unit, and a tree swap under /app is discarded by the next
# `docker compose up`. Read by UpgradeService.isContainer and jclaw.sh's
# is_container, alongside a /.dockerenv probe for images built elsewhere.
# PLAYWRIGHT_BROWSERS_PATH puts the first-use Chromium on the data volume beside the
# driver's Node.js (data/playwright-node), so neither re-downloads on an image upgrade.
# JCLAW_AOT_DIR keeps the JDK's AOT cache on the data volume as well, so it outlives the container;
# jclaw.sh links it into the bundle root, where the launcher looks for it.
ENV JAVA_HOME=/usr/lib/jvm/zulu25 \
    LANG=C.UTF-8 \
    PLAYWRIGHT_BROWSERS_PATH=/app/data/pw-browsers \
    JCLAW_AOT_DIR=/app/data/aot \
    JCLAW_CONTAINER=1

# glibc keeps freed native memory in an arena per core: on a 48-core host the JVM
# held 1,109 MB of it five minutes after a load burst, 566 MB with two arenas, at
# the same throughput (JF-1505). jclaw.sh's Linux start sets the same, but the
# server here starts from CMD, not through it. `-e MALLOC_ARENA_MAX=<n>` overrides.
ENV MALLOC_ARENA_MAX=2

# uv runs every Python sidecar: LocalSidecarDaemon launches `uv run serve.py` from PATH. Without it no
# sidecar could start here: speech-to-text, text-to-speech, video, image, fetch (JF-1514). Its cache, and
# the Pythons it downloads, live on the data volume, so a container upgrade reuses them instead of
# fetching them again. A sidecar's .venv stays in the image's /app/sidecar, filled from that cache by copy,
# since the volume is another filesystem and cannot be hard-linked from.
COPY --from=ghcr.io/astral-sh/uv:0.14.0@sha256:63f073253f2826c7776cfd6072c08003422c4ada0ed87c7edc734ad2358f2c7f /uv /uvx /usr/local/bin/
# The uv image carries no license file, so its two (MIT OR Apache-2.0, from its 0.14.0 tag) travel with it,
# beside every Ubuntu package's copyright file.
COPY docker/uv/LICENSE-MIT docker/uv/LICENSE-APACHE /usr/share/doc/uv/
ENV UV_CACHE_DIR=/app/data/uv-cache \
    UV_PYTHON_INSTALL_DIR=/app/data/uv-python \
    UV_LINK_MODE=copy

# The health check's curl runs as root, and curl reads ~/.curlrc unless it finds one here first. The home folder is
# open to agents, so it takes this empty one (JF-1746), whichever docker-compose.yml an install has.
RUN mkdir -p /etc/jclaw/curl && : > /etc/jclaw/curl/.curlrc
ENV CURL_HOME=/etc/jclaw/curl

# The home and temp folders of the browser and the sidecars, which run as root and load libraries that files there
# name (JF-1748). Agents can change /root and /tmp, and cannot change this one (services.HelperHome).
RUN mkdir -p /var/lib/jclaw/home/tmp
ENV JCLAW_HELPER_HOME=/var/lib/jclaw/home

# Entrypoint script. Cache hits unless docker-entrypoint.sh changes.
COPY --chmod=755 docker-entrypoint.sh /usr/local/bin/docker-entrypoint.sh

# Operator-data dirs — populated at container start (data/ via H2,
# logs/ via Play's log4j2 config, certs/ via the entrypoint).
RUN mkdir -p /app/data /app/logs /app/certs

# ── Volatile: bundle COPY sits last among filesystem-mutating steps ──────
# The unpacked bundle tree from Stage 1 lands at /app — a single COPY
# moves the entire precompiled + conf + framework + lib + modules +
# public + skills + workspace tree + ./play launcher into place in one
# layer. Every source change in the application invalidates Stage 1's
# RUN-playBundle layer, which propagates here as a hash change on this
# COPY's source. Everything above this line stays cached; only this
# COPY and the metadata layers below re-execute.
COPY --from=bundle-stage /staging/jclaw/ /app/

WORKDIR /app

# Entrypoint resolves PLAY_SECRET and provisions the TLS PEM cert + key
# on first boot — see the script header for the resolution order. The
# secret is a 64-char alphanumeric, matching the value `play secret`
# would write; the cert is a 10-year self-signed RSA-2048 with SANs for
# localhost + loopback. Both land under /app/certs, which docker-compose
# bind-mounts to ./certs on the host so they persist across `compose up`
# cycles. Operators wanting browser-trusted local TLS replace the
# self-signed pair with mkcert-signed PEMs (Chrome's QUIC stack only
# negotiates h3 against a cert whose chain validates against the system
# trust store).
#
# tini is PID 1: it forwards signals to the JVM and reaps the orphans that
# sidecars, ffmpeg and shell commands leave, which a JVM at PID 1 never does.
ENTRYPOINT ["/usr/bin/tini", "--", "/usr/local/bin/docker-entrypoint.sh"]

# 9000: HTTP/1.1. 9443: HTTP/2 over TLS (TCP) and HTTP/3 over QUIC (UDP).
# Both 9443 entries are required — Compose must publish UDP separately
# for QUIC packets to reach the JVM's UDP listener.
EXPOSE 9000
EXPOSE 9443/tcp
EXPOSE 9443/udp

# The JVM flags match jclaw.sh's do_start_prod, which carries the rationale
# and measurements: ZGC (sub-millisecond pauses, so SSE token streams don't
# stutter), asymmetric Xms 128m / Xmx 2g, SoftMaxHeapSize 1g, a 60 s
# ZUncommitDelay so memory goes back after load — -Xms is the floor ZGC
# never uncommits below — compact object headers, a heap dump named by start
# time and pid (the JVM is pid 7 on every start here) and exit on OOM (so
# `restart: unless-stopped` brings the container back), the direct-memory
# and metaspace caps (an uncapped metaspace leak meets the container's memory
# limit as a kernel OOM kill, with no dump) and the GC log. Override per-flag
# with `-e JCLAW_JVM_XMS` / `-e JCLAW_JVM_XMX` / `-e JCLAW_JVM_SOFTMAX`, or pin
# both heap bounds with `-e JCLAW_JVM_HEAP=4g`.
#
# Every java process in the container inherits JAVA_TOOL_OPTIONS, including
# one an agent starts from another directory, so its paths are absolute. The
# GC log is passed to ./play run instead, which hands it to the server JVM
# alone: a JVM that cannot open its -Xlog file refuses to start.
#
# JAVA_TOOL_OPTIONS is honored by the JVM and prepended to its argv — we
# use it to inject GC, heap and prod-only system-property flags without
# forking the bundle's `play` launcher. An operator's own
# `-e JAVA_TOOL_OPTIONS=...` (INSTALL.md's OpenTelemetry agent recipe) is
# appended after ours rather than replaced by the export, so it reaches the
# JVM and wins any value flag it repeats. The launcher itself sets
# -javaagent (framework jar), -Dprecompiled=true, -Dapplication.path,
# -Dplay.id, classpath, and execs play.server.Server directly. The
# launcher also auto-sources certs/.env (so the entrypoint-generated
# PLAY_SECRET propagates) before the exec.
#
# io.netty.leakDetection.level=DISABLED: Netty's default (SIMPLE) allocates
# an Exception with a captured stack per sampled ByteBuf for leak
# diagnostics. Useful in dev (catches forgotten releases), pure overhead
# in prod (~100+ Exception allocs/sec under sustained SSE traffic). The
# Dockerfile is a prod-only artifact, so it's always set here.
#
# h2.bindAddress=127.0.0.1 keeps the H2 server db.url's AUTO_SERVER starts
# on the container's loopback, which H2 otherwise opens on every interface;
# `jclaw.sh reset` reaches it from inside the container (JF-992). jclaw.sh
# sets the same flag as H2_BIND_LOOPBACK for every other launch.
#
# --https.port=9443 lights up the HTTPS listener (ALPN h2 + h3 over
# QUIC) for which the entrypoint provisioned cert + key. The launcher
# parses --https.port= and forwards it to play.server.Server, which
# resolves the conf placeholder `https.port=${https.port:-1}` to 9443.
# Operators who want HTTP-only can override with `-e JCLAW_HTTPS_PORT=-1`,
# which collapses the placeholder back to the conf's "don't listen"
# sentinel.
#
# `--%prod` pins play.id to prod even though the launcher's PLAY_ID
# default is already prod — explicit beats implicit, and surfaces the
# choice for anyone reading `docker inspect`.
#
# `./play run` (foreground) NOT `./play start` (daemonized). The
# launcher's `start` subcommand does `nohup java ... &; echo $! > pid;
# return`, intended for SSH/host-bg use; in a container that exits the
# script (tini's child), so Docker tears the container down with the JVM
# still in the background — clean exit 0, no application logs, container
# stops. `run` does `exec "${JAVA_CMD[@]}"` so the JVM replaces the
# shell as tini's child, and the SIGTERM tini forwards from `docker stop`
# lands on Play's graceful-shutdown hooks rather than on a script that's
# already gone.
#
# `jclaw.sh aot-cache` keeps the JDK's AOT cache current before the launch, with
# the same options and arguments: on the first start, and after the JRE, these
# options or the image's libraries change, it trains a cache with one full start
# and stop, which ./play run then loads. It never fails the start, and
# `-e JCLAW_AOT=off` turns it off.
#
# Shell-form CMD is required for env-var expansion. The `sh -c` shell
# is itself replaced by `bash ./play` (exec), which is itself replaced
# by `java` (exec inside the launcher), so the signal chain is intact
# end-to-end.
CMD ["sh", "-c", "started=$(date -u +%Y%m%dT%H%M%SZ) && export JAVA_TOOL_OPTIONS=\"-Xms${JCLAW_JVM_XMS:-${JCLAW_JVM_HEAP:-128m}} -Xmx${JCLAW_JVM_XMX:-${JCLAW_JVM_HEAP:-2g}} -XX:+UseZGC -XX:SoftMaxHeapSize=${JCLAW_JVM_SOFTMAX:-1g} -XX:ZUncommitDelay=60 -XX:+UseCompactObjectHeaders -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/app/data/heap-dumps/heap-oom-${started}-%p.hprof -XX:+ExitOnOutOfMemoryError -XX:ErrorFile=/app/logs/hs_err-${started}-%p.log -XX:MaxDirectMemorySize=256m -XX:MaxMetaspaceSize=512m -Dio.netty.leakDetection.level=DISABLED -Dh2.bindAddress=127.0.0.1 ${JAVA_TOOL_OPTIONS:-}\" && { bash ./jclaw.sh aot-cache --https.port=${JCLAW_HTTPS_PORT:-9443} || true; } && exec ./play run --%prod --https.port=${JCLAW_HTTPS_PORT:-9443} '-Xlog:gc*:file=/app/logs/gc.log:time,uptime,level,tags:filecount=5,filesize=10M'"]
