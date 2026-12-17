#!/usr/bin/env bash
# JARVIS Community — server uninstaller. Keeps data unless --purge.
set -euo pipefail

CONF_FILE="/etc/jarvis-community/install.conf"
SERVICE_NAME="jarvis-community"
PURGE=0
YES=0
KEEP=0

log()  { printf '%s\n' "$*"; }
die()  { printf 'Error: %s\n' "$*" >&2; exit 1; }
usage() {
  cat <<EOF
Usage: sudo ./uninstall.sh [--purge|--keep-data] [--yes]

  --purge      also delete the data folder (settings, memory, API keys)
  --keep-data  never prompt; keep the data folder
  --yes        do not ask before removing program files
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --purge) PURGE=1; shift ;;
    --keep-data) KEEP=1; shift ;;
    --yes|-y) YES=1; shift ;;
    --help|-h) usage; exit 0 ;;
    *) die "Unknown option: $1" ;;
  esac
done

[ "$(id -u)" -eq 0 ] || die "Run as root: sudo ./uninstall.sh"
[ -f "$CONF_FILE" ] || die "No JARVIS Community install record at $CONF_FILE"
# shellcheck disable=SC1090
source "$CONF_FILE"

case "${INSTALL_DIR:-}" in
  ""|/|/usr|/etc|/var|/bin|/sbin|/lib|/lib64|/boot|/home|/root|/opt|/srv|/tmp)
    die "Refusing to remove unsafe install folder: ${INSTALL_DIR:-<empty>}" ;;
esac
case "${DATA_DIR:-}" in
  ""|/|/usr|/etc|/var|/bin|/sbin|/lib|/lib64|/boot|/home|/root|/opt|/srv|/tmp)
    die "Refusing to remove unsafe data folder: ${DATA_DIR:-<empty>}" ;;
esac

if [ "$YES" -eq 0 ] && [ -t 0 ]; then
  read -r -p "Remove JARVIS Community from ${INSTALL_DIR}? [y/N] " answer || true
  case "${answer:-}" in [Yy]*) ;; *) log "Cancelled."; exit 0 ;; esac
fi

log "Stopping ${SERVICE_NAME}"
case "${MODE:-native}" in
  docker)
    if [ -f "$INSTALL_DIR/docker-compose.yml" ]; then
      if docker compose version >/dev/null 2>&1; then
        (cd "$INSTALL_DIR" && docker compose down) || true
      elif command -v docker-compose >/dev/null 2>&1; then
        (cd "$INSTALL_DIR" && docker-compose down) || true
      fi
    fi ;;
  *)
    if command -v systemctl >/dev/null 2>&1; then
      systemctl disable --now "${SERVICE_NAME}.service" 2>/dev/null || true
      systemctl stop "${SERVICE_NAME}.service" 2>/dev/null || true
      rm -f "/etc/systemd/system/${SERVICE_NAME}.service"
      systemctl daemon-reload 2>/dev/null || true
    fi ;;
esac

log "Removing program files in ${INSTALL_DIR}"
rm -rf -- "$INSTALL_DIR"
rm -rf -- /etc/jarvis-community

if [ "$PURGE" -eq 1 ]; then
  log "Removing data in ${DATA_DIR}"
  rm -rf -- "$DATA_DIR"
elif [ "$KEEP" -eq 1 ]; then
  log "Kept data in ${DATA_DIR}"
else
  if [ -t 0 ]; then
    read -r -p "Also delete the data folder ${DATA_DIR}? This removes settings, memory and API keys. [y/N] " answer || true
    case "${answer:-}" in
      [Yy]*) rm -rf -- "$DATA_DIR"; log "Removed data in ${DATA_DIR}" ;;
      *) log "Kept data in ${DATA_DIR}" ;;
    esac
  else
    log "Kept data in ${DATA_DIR} (pass --purge to delete it)"
  fi
fi

log "JARVIS Community has been removed."
