#!/usr/bin/env bash
# JARVIS Community — download, verify and apply the latest server release.
# Data is kept. Requires the update repository to be public (or a token in the usual
# git credential helper would not help here; this script uses the unauthenticated API).
set -euo pipefail

CONF_FILE="/etc/jarvis-community/install.conf"
CHECK_ONLY=0
log()  { printf '%s\n' "$*"; }
die()  { printf 'Error: %s\n' "$*" >&2; exit 1; }
usage() {
  cat <<EOF
Usage: sudo ./update.sh [--check] [--yes]

  --check   show the latest available version without installing it
  --yes     accepted for compatibility; the update itself does not prompt

Downloads the latest GitHub release's jarvis-server-<version>.zip and SHA256SUMS.txt,
verifies the checksum, extracts it and runs its install.sh --update. The data folder and
the add-on selection from install.conf are preserved. Needs curl, unzip and sha256sum.
EOF
}
while [ $# -gt 0 ]; do
  case "$1" in
    --check) CHECK_ONLY=1; shift ;;
    --yes|-y) shift ;;
    --help|-h) usage; exit 0 ;;
    *) die "Unknown option: $1" ;;
  esac
done

[ "$(id -u)" -eq 0 ] || die "Run as root: sudo ./update.sh"
[ -f "$CONF_FILE" ] || die "No JARVIS Community install record at $CONF_FILE"
# shellcheck disable=SC1090
source "$CONF_FILE"

for cmd in curl unzip sha256sum awk sed; do
  command -v "$cmd" >/dev/null 2>&1 || die "Missing required command: $cmd"
done

# Prefer the repo currently configured in Settings (the same one the HUD checks).
REPO=""
if [ -f "$DATA_DIR/config.json" ]; then
  REPO="$(sed -n '/"updates"[[:space:]]*:[[:space:]]*{/,/}/s/.*"repo"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$DATA_DIR/config.json" | head -n 1)"
fi
if [ -z "$REPO" ]; then REPO="${UPDATE_REPO:-}"; fi
[ -n "$REPO" ] || die "No update repository is configured. Set owner/repo in JARVIS Settings → Updates, or in ${CONF_FILE}."
case "$REPO" in
  */*) ;;
  *) die "Update repository must look like owner/repo (got: $REPO)" ;;
esac

log "Checking ${REPO} for the latest release…"
release="$(curl -fsSL -H 'Accept: application/vnd.github+json' -H 'User-Agent: jarvis-community-update' "https://api.github.com/repos/${REPO}/releases/latest")" || \
  die "Could not read the latest release for ${REPO}. The repository must be public and have a published GitHub Release."
urls="$(printf '%s' "$release" | grep -o '"browser_download_url":[[:space:]]*"[^"]*"' | sed -E 's/.*"([^"]+)"$/\1/' || true)"
zip_url="$(printf '%s\n' "$urls" | grep -E '/jarvis-server-[^/]+\.zip$' | head -n 1 || true)"
sums_url="$(printf '%s\n' "$urls" | grep -E '/SHA256SUMS(\.txt)?$' | head -n 1 || true)"
tag="$(printf '%s' "$release" | sed -n 's/.*"tag_name"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1)"
[ -n "$zip_url" ] || die "The latest release has no jarvis-server-<version>.zip asset."
[ -n "$sums_url" ] || die "The latest release has no SHA256SUMS asset; refusing an unverified update."
log "Latest release: ${tag:-unknown}"
if [ "$CHECK_ONLY" -eq 1 ]; then
  log "Server asset: $(basename "$zip_url")"
  exit 0
fi

tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
zip_file="$tmp/$(basename "$zip_url")"
log "Downloading $(basename "$zip_url")…"
curl -fsSL "$zip_url" -o "$zip_file" || die "Server download failed."
curl -fsSL "$sums_url" -o "$tmp/SHA256SUMS.txt" || die "Checksum download failed."
base="$(basename "$zip_url")"
expected="$(awk -v f="$base" '{n=$2; sub(/^\*/,"",n); if (n==f) {print $1; exit}}' "$tmp/SHA256SUMS.txt")"
[ -n "$expected" ] || die "No checksum for ${base} in SHA256SUMS."
actual="$(sha256sum "$zip_file" | awk '{print $1}')"
[ "$actual" = "$expected" ] || die "SHA-256 mismatch for ${base}; the update was not applied."
mkdir -p "$tmp/extract"
unzip -q "$zip_file" -d "$tmp/extract" || die "Could not unzip the server package."
installer="$(find "$tmp/extract" -maxdepth 3 -type f -name install.sh | head -n 1)"
[ -n "$installer" ] || die "The server package has no install.sh."
log "Checksum verified. Running the new installer with --update…"
bash "$installer" --update
