#!/usr/bin/env bash
set -euo pipefail

# Generates a dedicated PKCS12 Android release keystore for Antigravity Samsung
# and prints exact `gh secret set` commands for GitHub Actions self-upgrade builds.
#
# Usage:
#   ./scripts/generate-release-keystore.sh [--out <path>] [--alias <alias>] [--repo <owner/repo>] [--force]

KEYSTORE_PATH="./antigravity-release.jks"
KEY_ALIAS="antigravity-release"
GITHUB_REPO="jimone1/antigravity-samsung"
FORCE=0

while [ "$#" -gt 0 ]; do
    case "$1" in
        --out)
            KEYSTORE_PATH="${2:?--out requires a file path}"
            shift 2
            ;;
        --alias)
            KEY_ALIAS="${2:?--alias requires a value}"
            shift 2
            ;;
        --repo)
            GITHUB_REPO="${2:?--repo requires owner/repo}"
            shift 2
            ;;
        --force)
            FORCE=1
            shift
            ;;
        -h|--help)
            echo "Usage: $0 [--out ./antigravity-release.jks] [--alias antigravity-release] [--repo owner/repo] [--force]"
            exit 0
            ;;
        *)
            echo "Unknown argument: $1" >&2
            exit 1
            ;;
    esac
done

if ! command -v keytool >/dev/null 2>&1; then
    echo "Error: keytool not found on PATH. Install JDK 17+ first." >&2
    exit 1
fi

if [ -e "$KEYSTORE_PATH" ] && [ "$FORCE" -ne 1 ]; then
    echo "Refusing to overwrite existing keystore at $KEYSTORE_PATH (pass --force if intentional)." >&2
    echo "WARNING: Replacing a release keystore prevents in-place APK upgrades on existing installs!" >&2
    exit 1
fi

if [ -e "$KEYSTORE_PATH" ]; then
    rm -f "$KEYSTORE_PATH"
fi

if [ -n "${RELEASE_KEYSTORE_PASSWORD:-}" ]; then
    STORE_PASS="$RELEASE_KEYSTORE_PASSWORD"
else
    read -r -s -p "Enter new keystore password (min 6 chars): " STORE_PASS
    echo
fi

if [ "${#STORE_PASS}" -lt 6 ]; then
    echo "Error: keystore password must be at least 6 characters." >&2
    exit 1
fi

if [ -n "${RELEASE_KEY_PASSWORD:-}" ]; then
    KEY_PASS="$RELEASE_KEY_PASSWORD"
else
    KEY_PASS="$STORE_PASS"
fi

DNAME="${RELEASE_KEY_DNAME:-CN=Antigravity Samsung, OU=Mobile, O=Antigravity, L=Unknown, ST=Unknown, C=US}"

umask 077
export STORE_PASS KEY_PASS
keytool -genkeypair \
    -v \
    -storetype PKCS12 \
    -keystore "$KEYSTORE_PATH" \
    -alias "$KEY_ALIAS" \
    -keyalg RSA \
    -keysize 4096 \
    -validity 10000 \
    -storepass:env STORE_PASS \
    -keypass:env KEY_PASS \
    -dname "$DNAME"
unset STORE_PASS KEY_PASS

chmod 600 "$KEYSTORE_PATH"

echo
echo "Created PKCS12 release keystore: $KEYSTORE_PATH (alias: $KEY_ALIAS)"
echo "IMPORTANT: Back up this keystore securely and NEVER commit it to Git!"
echo
echo "Configure GitHub Actions signing secrets with:"
echo "  base64 -w 0 \"$KEYSTORE_PATH\" | gh secret set RELEASE_KEYSTORE_BASE64 --repo \"$GITHUB_REPO\""
echo "  gh secret set RELEASE_KEY_ALIAS --repo \"$GITHUB_REPO\" --body \"$KEY_ALIAS\""
echo "  gh secret set RELEASE_KEYSTORE_PASSWORD --repo \"$GITHUB_REPO\""
echo "  gh secret set RELEASE_KEY_PASSWORD --repo \"$GITHUB_REPO\""
echo
echo "For local signed release builds (uses read -rs so passwords stay out of shell history):"
echo "  export RELEASE_KEYSTORE_PATH=\"$(realpath "$KEYSTORE_PATH" 2>/dev/null || echo "$KEYSTORE_PATH")\""
echo "  export RELEASE_KEY_ALIAS=\"$KEY_ALIAS\""
echo "  read -rs -p 'Keystore password: ' RELEASE_KEYSTORE_PASSWORD && echo && export RELEASE_KEYSTORE_PASSWORD"
echo "  read -rs -p 'Key password: ' RELEASE_KEY_PASSWORD && echo && export RELEASE_KEY_PASSWORD"
echo "  gradle assembleRelease"
