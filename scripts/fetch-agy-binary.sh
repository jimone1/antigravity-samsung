#!/usr/bin/env bash
set -euo pipefail

# Downloads the official Google Antigravity CLI native Android ARM64 (Bionic) binary,
# places it at app/src/main/jniLibs/arm64-v8a/libagy.so for APK packaging,
# and writes the installed version to app/agy-version.txt for BuildConfig.AGY_BUNDLED_VERSION.
#
# Optional pinning (CLI flags or environment variables):
#   AGY_VERSION=1.6.1 AGY_SHA512=<hex> ./scripts/fetch-agy-binary.sh
#   ./scripts/fetch-agy-binary.sh --version 1.6.1 --sha512 <hex>

PINNED_VERSION="${AGY_VERSION:-}"
PINNED_SHA512="${AGY_SHA512:-}"

while [ "$#" -gt 0 ]; do
    case "$1" in
        --version)
            PINNED_VERSION="${2:?--version requires a value}"
            shift 2
            ;;
        --sha512)
            PINNED_SHA512="${2:?--sha512 requires a value}"
            shift 2
            ;;
        -h|--help)
            echo "Usage: $0 [--version <ver>] [--sha512 <expected_sha512>]"
            exit 0
            ;;
        *)
            echo "Unknown argument: $1" >&2
            exit 1
            ;;
    esac
done

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MANIFEST_URL="https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json"
DEST_DIR="$ROOT_DIR/app/src/main/jniLibs/arm64-v8a"
VERSION_FILE="$ROOT_DIR/app/agy-version.txt"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

echo "Querying official android_arm64 manifest..."
MANIFEST_JSON="$(curl -fsSL "$MANIFEST_URL")"
VERSION="$(printf '%s' "$MANIFEST_JSON" | jq -r '.version')"
TAR_URL="$(printf '%s' "$MANIFEST_JSON" | jq -r '.url')"
MANIFEST_SHA512="$(printf '%s' "$MANIFEST_JSON" | jq -r '.sha512')"

if ! printf '%s' "$VERSION" | grep -Eq '^[0-9A-Za-z._+-]+$'; then
    echo "Invalid version returned by manifest: $VERSION" >&2
    exit 1
fi

if ! printf '%s' "$TAR_URL" | grep -Eq '^https://(storage\.googleapis\.com|antigravity\.google)/'; then
    echo "Refusing untrusted download URL: $TAR_URL" >&2
    exit 1
fi

if [ -n "$PINNED_VERSION" ] && [ "$VERSION" != "$PINNED_VERSION" ]; then
    echo "Version mismatch! Pinned $PINNED_VERSION, manifest returned $VERSION" >&2
    exit 1
fi

EXPECTED_SHA512="${PINNED_SHA512:-$MANIFEST_SHA512}"
if [ -n "$PINNED_SHA512" ] && [ "$MANIFEST_SHA512" != "$PINNED_SHA512" ]; then
    echo "Manifest SHA-512 mismatch! Pinned $PINNED_SHA512, manifest returned $MANIFEST_SHA512" >&2
    exit 1
fi

echo "Downloading Antigravity CLI v$VERSION (android_arm64 Bionic)..."
curl -fsSL "$TAR_URL" -o "$TMP_DIR/cli_android_arm64.tar.gz"

ACTUAL_SHA512="$(sha512sum "$TMP_DIR/cli_android_arm64.tar.gz" | awk '{print $1}')"
if [ "$ACTUAL_SHA512" != "$EXPECTED_SHA512" ]; then
    echo "SHA-512 mismatch! Expected $EXPECTED_SHA512, got $ACTUAL_SHA512" >&2
    exit 1
fi

tar -xzf "$TMP_DIR/cli_android_arm64.tar.gz" -C "$TMP_DIR"
mkdir -p "$DEST_DIR"
mv "$TMP_DIR/antigravity" "$DEST_DIR/libagy.so"
chmod 755 "$DEST_DIR/libagy.so"
printf '%s\n' "$VERSION" > "$VERSION_FILE"

echo "Installed $DEST_DIR/libagy.so (Antigravity CLI v$VERSION)"
echo "Synced $VERSION_FILE -> $VERSION"
