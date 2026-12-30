# Deployment Guide

How JClaw is built, packaged, and shipped.

## Artifacts

| Artifact | Source | Consumers |
|---|---|---|
| `dist/jclaw.zip` | `./jclaw.sh dist` (== gradle `playDist`) | Source distribution; target host needs Java 25 + Gradle + the Play fork. |
| `dist/jclaw-bundle.zip` | `./jclaw.sh bundle` (== gradle `playBundle`) — self-contained: precompiled bytecode, framework jar + lib, Gradle-resolved deps, `conf/`, `public/` with the staged SPA, and a `./play` launcher | One-line installers + GitHub Releases; runs with only a Java 25 JRE. |
| `ghcr.io/tsukhani/jclaw:<tag>` | Multi-stage `Dockerfile` | `docker-compose.yml`, anywhere a container runtime is available. |
| GitHub Release | Jenkins `Release` stage | End-users downloading the bundle zip (or the installer). |

## Build pipeline (Jenkins)

`Jenkinsfile` runs on `agent any` with `tools { jdk 'JDK25'; nodejs 'node-26' }`.

```
Setup ──► Build (parallel BE + FE) ──► Test (parallel BE + FE) ──► Sonar
      ──► Package ──► [Release, Publish Dev Container, Cleanup] (gated by params)
```

Key steps:

- **Setup** — check Java/Play versions, install pnpm via `get.pnpm.io`, `pnpm install --frozen-lockfile`.
- **Build.Backend** — `play precompile` (Gradle resolves deps transitively; PF-90 dropped the legacy `play deps --sync`).
- **Build.Frontend** — `(cd frontend && npx nuxi generate)`.
- **Test.Backend** — `./gradlew test --rerun` + JaCoCo XML; JUnit XML published from `build/test-results/test/*.xml`.
- **Test.Frontend** — `(cd frontend && pnpm test --coverage)` (Vitest + lcov).
- **Sonar** — `./gradlew sonar -Dsonar.projectVersion=v${appVersion}` (project key `abundent:jclaw`), with the quality-gate binding.
- **Package** — `./gradlew playDist playBundle` writes `dist/jclaw.zip` and `dist/jclaw-bundle.zip`, `bin/sbom.mjs` the component list `dist/jclaw-sbom.cdx.json`, `bin/cbom.mjs` the cryptography list `dist/jclaw-cbom.cdx.json`, and `bin/bom-page.mjs` a page of each, archived as Jenkins artifacts. The SPA **is** baked into the bundle — `nuxi generate` output is copied into `public/spa/` before packaging.
- **Release** (param `RELEASE=true`): refresh the GitHub Release `v<application.version>` with both zips, the component and cryptography lists with their pages (`jclaw-sbom.*`, `jclaw-cbom.*`), the one-line installers (`install.sh`, `install.ps1`, `install-docker.sh`, also published as `docker-pull-verified.sh`) and the release keys (`release-signing.pub`, `release-signing-p384.pub`), plus `SHA256SUMS` listing them all and its two signatures (`SHA256SUMS.sig`, `SHA256SUMS.p384.sig`), then tag the candidate build's tested `linux/amd64` + `linux/arm64` image as `ghcr.io/tsukhani/jclaw:<tag>` + `:latest`.
- **Publish Dev Container** (param `PUBLISH_DEVCONTAINER=true`): buildx push `ghcr.io/tsukhani/jclaw-devcontainer:latest`.
- **Cleanup** (on release): keep the 5 most recent GitHub Releases and only the GHCR images they and `:latest` reference (`bin/ghcr-prune.mjs`); prune BuildKit cache older than 30 days.

## Bare-metal deploy (no Docker)

Build a self-contained bundle, unzip it wherever you want to install, and start it in place:

```bash
./jclaw.sh bundle                         # writes dist/jclaw-bundle.zip (self-contained, JRE-only)
unzip -o dist/jclaw-bundle.zip -d /opt
cd /opt/jclaw && ./jclaw.sh start         # start; stop; status; logs
```

Or use the one-line installer (downloads the latest bundle, installs to `~/.jclaw`, wires the `jclaw` PATH shim + shell completion):

```bash
curl -fsSL https://github.com/tsukhani/jclaw/releases/latest/download/install.sh | sh
```

Custom port: `./jclaw.sh --backend-port 8080 start`.

## Docker (preferred in prod)

Shipped `docker-compose.yml`:

```yaml
services:
  jclaw:
    image: ${JCLAW_IMAGE:-ghcr.io/tsukhani/jclaw:latest}
    pull_policy: always
    ports:
      - "${JCLAW_PORT:-9000}:9000"
      - "${JCLAW_HTTPS_PORT:-9443}:9443/tcp"   # HTTP/2 over TLS
      - "${JCLAW_HTTPS_PORT:-9443}:9443/udp"   # HTTP/3 over QUIC
    volumes:
      - ./data:/app/data
      - ./logs:/app/logs
      - ./workspace:/app/workspace
      - ./skills:/app/skills
      - ./certs:/app/certs
    restart: unless-stopped
    healthcheck:
      test: ["CMD", "curl", "-fsS", "http://127.0.0.1:9000/api/status"]
      interval: 30s
      timeout: 5s
      retries: 3
      start_period: 120s
```

Start / stop:

```bash
docker compose up -d
docker compose logs -f
docker compose down
```

On first boot the entrypoint generates a 64-char `PLAY_SECRET` (persisted to `./certs/.env`) and a self-signed TLS cert at `certs/host.cert` if none exists, then runs the backend in prod mode with the 9443 HTTPS listener. The SPA is baked into the image — no Node/pnpm/Play toolchain on the host. For browser-trusted HTTPS + working HTTP/3, sign the cert with mkcert's local CA (`./jclaw.sh https`) and restart.

### Persisted volumes

| Volume | Purpose |
|---|---|
| `./data` | H2 DB file, `jclaw-lucene/` index. |
| `./logs` | Runtime logs. |
| `./workspace` | Per-agent workspace files (Standing Orders under `main/`). |
| `./skills` | Global skills registry (authoring output). |
| `./certs` | TLS cert + key (`host.cert` / `host.key`), `.env` (`PLAY_SECRET`). |

## Dockerfile stages

1. **bundle stage** (`azul/zulu-openjdk:25`) — Node 26 (NodeSource) + standalone pnpm + Gradle 9; downloads the `tsukhani/play1` release pinned in `.play-version`, runs `./gradlew playBundle`, which does `pnpm install` + `nuxi generate` (SPA → `public/spa/`) and the precompile, to produce the self-contained bundle. (The exact base-image tag is pinned in the `Dockerfile`, the Gradle version by the repo's wrapper.)
2. **runtime** (`ubuntu:26.04` + Zulu 25 JRE) — copies the unpacked bundle and installs Chromium's shared libs (Chromium itself downloads on first browser use into `PLAYWRIGHT_BROWSERS_PATH=/app/data/pw-browsers`); `EXPOSE 9000 9443/tcp 9443/udp`; entrypoint auto-provisions `PLAY_SECRET` + certs, then `./play run --%prod --https.port=9443`.

## Production configuration

All environment-specific config lives in the single `conf/application.conf` via Play's `%prod.` / `%test.` line prefixes — there is no separate `application.prod.conf`. The only operator-managed value outside the file is `application.secret`, which resolves from the `PLAY_SECRET` env var (`./jclaw.sh secret` / the container entrypoint writes it).

- Production runs on the H2 file, as the shipped `application.conf` sets it. PostgreSQL is not supported yet: its template (`%prod.db.url=jdbc:postgresql://…`) is commented out, and on it finding memories by meaning fails and falls back to keywords (JCLAW-1653).
- `jpa.ddl=update` in prod (`%prod.jpa.ddl=update`). Explicit tradeoff — additive schema only; renames/type changes need manual intervention.
- Pool: `%prod.db.pool.maxSize=64`, `%prod.db.pool.timeout=5000` (raised for SSE chat streams that hold a JPA connection).
- Logging: `%prod.application.log.path=/log4j2-prod.xml`.
- HTTPS: off by default; `./jclaw.sh https` + a valid cert enables the 9443 listener (HTTP/2 + HTTP/3) at runtime via `-Dhttps.port=9443`. `conf/application.conf` is never modified by the toggle.

## Reverse proxy

If fronting with nginx:
- `proxy_buffering off` for SSE endpoints (`/api/events`, `/api/conversations/{id}/stream`).
- `proxy_set_header Host $host` so Play computes self-URLs correctly.
- Pass cookies through (don't strip the `PLAY_SESSION` cookie).

## Release cadence

- `/release-check` bumps `application.version` in `conf/application.conf` in the signed release commit; `/deploy` pushes that commit to both remotes and tags it (`vX.Y.Z`).
- Jenkins triggers on push; release builds (GitHub Release + GHCR) are gated by the `RELEASE` parameter.
- Current release version is `application.version` in `conf/application.conf`; the matching tag is `v<application.version>`.
