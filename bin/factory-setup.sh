#!/usr/bin/env bash
# The `setup` of .software-factory.json: makes the software factory's container ready to check and test JClaw. The gate
# runs it again each time it changes between the branch and main, so what is done already costs little.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${FACTORY_CACHE:?is not set. Only a container of the factory runs this: it writes settings for git and Gradle}"

gradle_home="$HOME/.gradle"
if [[ ! -f "$gradle_home/init.d/factory.gradle" ]]; then
    mkdir -p "$gradle_home/init.d"
    # Docker makes the folder that holds the mounted .git as root, and git then refuses to work in it, as two of
    # policy-guard's tests do.
    git config --global --add safe.directory "$(dirname "$(git rev-parse --path-format=absolute --git-common-dir)")"
    # What Gradle downloads, about 600 MB, from the containers before this one.
    jars="$FACTORY_CACHE/gradle-$(cat build.gradle.kts gradle.lockfile gradle/wrapper/gradle-wrapper.properties .play-version | sha256sum | cut -c1-16).tar"
    if [[ -f "$jars" ]]; then
        tar -xf "$jars" -C "$gradle_home"
        touch "$jars"
    fi
    # Gradle's JVMs ignore HTTPS_PROXY, the container's only way out. One test JVM: the build's 6 need more than its memory.
    proxy="${HTTPS_PROXY#*://}"
    cat > "$gradle_home/gradle.properties" <<PROPERTIES
systemProp.http.proxyHost=${proxy%:*}
systemProp.http.proxyPort=${proxy##*:}
systemProp.https.proxyHost=${proxy%:*}
systemProp.https.proxyPort=${proxy##*:}
systemProp.http.nonProxyHosts=localhost|127.*|[::1]
testJvms=1
PROPERTIES
    if [[ ! -f "$jars" ]]; then
        # Whatever breaks here is the check's to report.
        ./gradlew --quiet spotlessCheck compileTestJava || true
        part=$(mktemp "$FACTORY_CACHE/part.XXXXXX")
        tar -C "$gradle_home" --exclude='*.lock' --exclude=gc.properties -cf "$part" caches/modules-2 wrapper/dists
        mv "$part" "$jars"
        find "$FACTORY_CACHE" -maxdepth 1 \( -name 'gradle-*.tar' -o -name 'part.*' \) -mtime +30 -delete
    fi
    # A quarter of the container's memory, the default, runs out 124 classes in (2026-12-30). Set once the projects are
    # evaluated, or the play plugin's own value replaces it. Last, since it marks this part as done.
    echo 'gradle.projectsEvaluated { rootProject.tasks.named("test") { maxHeapSize = "2560m" } }' > "$gradle_home/init.d/factory.gradle"
fi

./jclaw.sh init-worktree
grep -q '^PLAY_SECRET=' certs/.env

cd frontend
pnpm install --frozen-lockfile --store-dir "$FACTORY_CACHE/pnpm"
# A stale .nuxt or vite cache has passed a broken page before (JCLAW-680).
rm -rf .nuxt node_modules/.vite
pnpm exec nuxi prepare
