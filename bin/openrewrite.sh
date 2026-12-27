#!/usr/bin/env bash
# Fails naming each file in app/ and test/ that a recipe in openrewrite.init.gradle.kts would change, and the recipe;
# with --fix, makes the changes instead.
#
# Usage: openrewrite.sh [--fix]
set -euo pipefail

task=rewriteDryRun
if [[ "${1:-}" == --fix ]]; then task=rewriteRun; fi

cd "$(dirname "$0")/.."
# A Gradle of its own that ends with the run: a dry run would crowd the 2 GB daemon every checkout shares.
exec ./gradlew -I bin/openrewrite.init.gradle.kts --no-daemon --no-configuration-cache --console=plain \
    -Dorg.gradle.jvmargs="-Xmx1536m -XX:MaxMetaspaceSize=1g" "$task"
