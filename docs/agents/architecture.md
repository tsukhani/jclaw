# Architecture

Read this before changing `build.gradle.kts`, `settings.gradle.kts`, `.play-version`, `.githooks/`, `aot_prepare` in `jclaw.sh` or the JVM options, or bumping the play1 fork.

## Project overview

JClaw is an AI-powered automation platform built on **Play Framework 1.x** (Java) with a **Nuxt 4** (Vue 3 + TypeScript) SPA frontend. It combines OpenClaw agent orchestration and JavaClaw job scheduling into a single Java-first platform.

**Status**: released; 1.0.0 was the first stable version.

## Backend
- **Play 1.x** conventions: controllers are static methods in `app/controllers/`, models in `app/models/`, views (Groovy templates) in `app/views/`
- Routes defined in `conf/routes` — uses Play's `{controller}.{action}` catch-all pattern
- Configuration in `conf/application.conf` — supports environment prefixes (`%prod.`, `%test.`)
- Dependencies managed via `build.gradle.kts` using the `org.playframework.play1` plugin from the `/opt/play1` fork. `settings.gradle.kts` resolves that plugin from a flat `file:///opt/play1/framework/gradle-plugin-repo` Maven repo — **not** `includeBuild("/opt/play1")`, which builds the plugin from source and needs write access into the fork, so it fails on read-only installs. The plugin version is read from the installed fork's `framework/src/play/version`, and `build.gradle.kts` cross-checks that against `.play-version` (plus a pinned range), failing the build on drift. To bump the fork: edit `.play-version` **and** check out the matching version in `/opt/play1`.
  - Consequence: `/opt/play1` is a separate root build with its own Gradle wrapper, so builds there start their own daemon.
- The Gradle wrapper (`gradle/wrapper/`, `gradlew`, `gradlew.bat`) follows the fork's own (PF-216): the plugin warns once per build while `gradle-wrapper.properties` names another distribution, or the same one with another checksum or none, and `play gradle-sync` moves it. Never bump it on its own: a newer Gradle needed sooner is bumped in the fork, through its Renovate PR, then `/renovate` and `/deploy` there. The wrapper checks `distributionSha256Sum` only when it downloads, so a stale sum passes on every machine that already has that Gradle unpacked and fails only on a clean one, such as the release candidate's image build (JF-484).
- Every resolvable configuration resolves from the committed `gradle.lockfile` in STRICT mode (JF-176), the playClasspath and playBundle classpaths included: a version above the lock, a module the lock lacks, or a lock entry nothing resolves fails the build. A dependency change rewrites the lock with `./gradlew dependencies --write-locks`, and the rewrite goes in the same commit. A declaration below the locked version resolves to the lock's version without a word, so a downgrade needs the rewrite too. sherpa-onnx's native-lib jar is left out of the lock, being the one module whose name depends on the build host.
- The `JClaw Vulnerabilities` Jenkins job (`Jenkinsfile.vulnerabilities`, JF-1622) scans `gradle.lockfile` and `frontend/pnpm-lock.yaml` for known vulnerabilities every Monday, indirect dependencies included, and touches no landing or release: an unstable build has findings, a failed one did not read everything. `/renovate` acts on them (its step 0h). `osv-scanner.toml`, beside each lockfile, leaves out the flaws the operator accepted, each with its reason and an end date. It cannot see the sidecars' Python packages, whose `uv.lock` each install resolves for itself.
- Tests in `test/` — JUnit 6 (Jupiter 6.1.3, bundled by the play1 fork in `framework/lib`), extending Play's `UnitTest` or `FunctionalTest`
- Test mode uses H2 in-memory database (`%test.db.url` in application.conf)

## Frontend
- Nuxt 4 SPA in `frontend/` with Tailwind CSS v4
- API proxy: dev requests to `/api/*` are forwarded to the Play backend via Nitro devProxy (see `frontend/nuxt.config.ts`)
- Reads use Nuxt's auto-imported `useFetch` / `$fetch`, with `fetchParsed` in `frontend/composables/useApiParsed.ts` for schema-validated reads (JCLAW-287); writes go through `useApiMutation` or `useSaveAttempt`, and the lint fails a bare write `$fetch`
- Package manager: **pnpm 12+**, pinned to the version the play1 fork names; how the pin moves, and the Node 25+ test flag: [frontend-toolchain.md](frontend-toolchain.md).

## Fork and production start

- Bumping the fork is two-sided: `.play-version` and `/opt/play1` at the same tag, which a fork session checks out and rebuilds, never a JClaw session (`framework/src/play/version` is a build artifact); a mismatch fails Gradle configure, which pre-push reports as "spotlessCheck failed without reporting format violations". Then rewrite `gradle.lockfile`: the plugin leaves every library framework/lib ships out of the graph, so a fork that starts or stops shipping one the graph reaches fails resolution against the old lock. Then run `play gradle-sync` and `play pnpm-sync`, which move the Gradle wrapper and the pnpm pin to the fork's, and commit what they change.
- A production start keeps the JDK's AOT cache current (`aot_prepare` in `jclaw.sh`; the Docker `CMD` calls it as `jclaw.sh aot-cache`): when the JDK, the JVM options or the jars changed, it first trains a cache with a start and stop of the real instance on spare ports (`BACKEND_PORT` + 1000 up, so 9000 and 9443 stay dark) that leaves channel sessions, the task scheduler, MCP connections and the embedding backfill to the real start (JF-927, JF-929), and it never uses one on a JDK without JDK-8377932's fix (25.0.4, 26.0.2, 27), where a stale cache serves old library classes. A changed application class is still loaded fresh, so a code-only restart keeps the cache. `JCLAW_AOT=off` starts without one.

## Serving and git hooks

- `play run` serves the backend on :9000; `cd frontend && pnpm dev` serves the SPA on :3000 and proxies `/api/**` to it. The frontend's scripts are in `frontend/package.json`.
- `pre-commit` runs `lint-staged` (ESLint and Stylelint `--fix`) over staged `frontend/**` files and re-stages what it fixed: fix what it cannot and commit again, and if a rule is wrong, fix the rule rather than bypass it. `pre-push` runs only the backend test classes the push reaches (`bin/select-tests.mjs`), the frontend checks only when a frontend input changed, and `node --test bin/*.test.mjs` only when a `bin/` file changed, cached per HEAD across the two remotes; nothing else runs those `bin/` tests, the policy guard's among them; Jenkins runs the full suite on every pushed commit no green `/release-check` candidate already tested (`/deploy` pushes only one a candidate tested, before the push), so its failure is an integration failure to fix, not a flake to rerun. A push publishes to both — which is why only `/deploy` pushes, so a release is a deliberate act rather than the side effect of finishing a task. `post-checkout` seeds a new worktree's `certs/.env`. The hook bypasses in [DEVELOPMENT.md](../../DEVELOPMENT.md#git-hooks) are for a human, never an agent.
- A broken `test/` class fails `./jclaw.sh dist|bundle`: precompile compiles tests without running them.
