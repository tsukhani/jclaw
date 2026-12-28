#!/usr/bin/env bash
# Sign a release file (SHA256SUMS, IMAGE_DIGEST) with both release keys (JF-1634), then
# verify each result under the public key jclaw.sh pins for it, with both verifiers a client
# uses: openssl (install.sh) and the precompiled utils.ReleaseSignature this build is
# about to ship (jclaw.sh upgrade). A credential that no longer matches its pinned key,
# or a verifier class that cannot run on the JDK alone, fails the release here rather
# than on every installed client — those refuse a signature they cannot verify.
#
# Usage: SIGNING_KEY=<P-256 private key file> SIGNING_KEY_P384=<P-384 private key file> sign-release.sh <file>
# Writes <file>.sig, the only signature installs up to 1.1.21 know, and <file>.p384.sig, the one later installs require.
# Run after the bundle is built: it reads precompiled/java.
set -euo pipefail

SUMS="${1:?usage: sign-release.sh <file>}"
: "${SIGNING_KEY:?sign-release: SIGNING_KEY must name the P-256 private key file}"
: "${SIGNING_KEY_P384:?sign-release: SIGNING_KEY_P384 must name the P-384 private key file}"
[ -f "$SUMS" ] || { echo "sign-release: no such file: $SUMS" >&2; exit 2; }
command -v openssl >/dev/null || { echo "sign-release: openssl not on PATH" >&2; exit 2; }

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CLASSES="$ROOT/precompiled/java"
[ -f "$CLASSES/utils/ReleaseSignature.class" ] \
    || { echo "sign-release: no precompiled utils.ReleaseSignature under $CLASSES" >&2; exit 2; }
PUB="$(mktemp)"
trap 'rm -f "$PUB"' EXIT

# Signs $SUMS into $4 with private key file $2, whose public half jclaw.sh pins as $3; $1 names the key's curve.
sign_with() {
    local curve="$1" key="$2" pin="$3" sig="$4"
    # \047 is the quote closing the assignment; the PEM itself never contains one.
    awk -v pin="$pin=" 'index($0, pin) == 1 { p = 1; sub(/^[^-]*/, "") }
         p { sub(/\047$/, ""); print }
         p && /END PUBLIC KEY/ { exit }' "$ROOT/jclaw.sh" >"$PUB"
    openssl pkey -pubin -in "$PUB" -noout 2>/dev/null \
        || { echo "sign-release: jclaw.sh pins no readable $pin" >&2; exit 2; }

    # Signing sits in the test too: openssl creates $sig before it reads the key, so an unreadable key leaves an empty one.
    if ! openssl dgst -sha256 -sign "$key" -out "$sig" "$SUMS" \
        || ! openssl dgst -sha256 -verify "$PUB" -signature "$sig" "$SUMS" >/dev/null 2>&1 \
        || ! java -cp "$CLASSES" utils.ReleaseSignature "$PUB" "$sig" "$SUMS"; then
        rm -f "$SUMS.sig" "$SUMS.p384.sig"
        echo "sign-release: no $curve signature that verifies under the key pinned in jclaw.sh —" >&2
        echo "              the signing credential cannot be read or has diverged from the" >&2
        echo "              pinned key, or the shipped verifier cannot run." >&2
        exit 1
    fi
}

sign_with P-256 "$SIGNING_KEY" UPGRADE_RELEASE_PUBKEY "$SUMS.sig"
sign_with P-384 "$SIGNING_KEY_P384" UPGRADE_RELEASE_PUBKEY_P384 "$SUMS.p384.sig"
echo "sign-release: signed $SUMS, verified under both pinned keys by openssl and the shipped verifier"
