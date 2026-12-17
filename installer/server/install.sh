#!/usr/bin/env bash
# JARVIS Community — server installer (native systemd or Docker Compose).
# Usage is interactive; all questions can be supplied as flags for scripted installs.
set -euo pipefail

APP="JARVIS Community"
SRC="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CONF_DIR="/etc/jarvis-community"
CONF_FILE="$CONF_DIR/install.conf"
SERVICE_NAME="jarvis-community"
SERVICE_FILE="/etc/systemd/system/${SERVICE_NAME}.service"
SERVICE_USER="jarviscom"
DEFAULT_INSTALL="/opt/jarvis"
DEFAULT_DATA="/var/lib/jarvis"
DEFAULT_PORT="8099"
DEFAULT_HOST="0.0.0.0"
VERSION="$(cat "$SRC/VERSION" 2>/dev/null || echo "0.1.0")"
NEW_VERSION="$VERSION"
UPDATE_REPO="$(cat "$SRC/UPDATE_REPO" 2>/dev/null || true)"
NEW_UPDATE_REPO="$UPDATE_REPO"

OPT_DIR=""; OPT_DATA=""; OPT_PORT=""; OPT_MODE=""; OPT_ADDONS=""; OPT_HOST=""; OPT_YES=0; OPT_UPDATE=0
INSTALL_DIR=""; DATA_DIR=""; PORT=""; MODE=""; ADDONS=""; HOST=""; YES=0; UPDATE=0
NODE_BIN=""; SERVICE_KIND=""

log()  { printf '%s\n' "$*"; }
warn() { printf 'Warning: %s\n' "$*" >&2; }
die()  { printf 'Error: %s\n' "$*" >&2; exit 1; }

usage() {
  cat <<EOF
${APP} ${VERSION} — server installer

Usage:
  sudo ./install.sh [options]

Options:
  --dir PATH        Install folder (default ${DEFAULT_INSTALL})
  --data PATH       Data folder — conversations, memory and settings (default ${DEFAULT_DATA})
  --port PORT       HTTP port (default ${DEFAULT_PORT})
  --mode MODE       native (systemd) or docker (Compose)
  --addons LIST     mobile,watch | mobile | watch | none
  --host ADDRESS    Native bind address (default ${DEFAULT_HOST}; use 127.0.0.1 for local only)
  --yes             Accept defaults and skip prompts
  --update          Replace the installed code using this release, keeping data/settings
  --help            Show this help

Native installs use the bundled Node runtime when present and install a systemd unit named
${SERVICE_NAME}. Docker installs build a local image and start Compose. Your data folder is
never overwritten by an update. The first-run setup URL and code are printed at the end.

Examples:
  sudo ./install.sh
  sudo ./install.sh --mode docker --data /srv/jarvis-data --port 8099
  sudo ./install.sh --update
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --dir) OPT_DIR="${2:-}"; shift 2 ;;
    --data) OPT_DATA="${2:-}"; shift 2 ;;
    --port) OPT_PORT="${2:-}"; shift 2 ;;
    --mode) OPT_MODE="${2:-}"; shift 2 ;;
    --addons) OPT_ADDONS="${2:-}"; shift 2 ;;
    --host) OPT_HOST="${2:-}"; shift 2 ;;
    --yes|-y) OPT_YES=1; shift ;;
    --update) OPT_UPDATE=1; shift ;;
    --help|-h) usage; exit 0 ;;
    *) die "Unknown option: $1 (try --help)" ;;
  esac
done

[ "$(id -u)" -eq 0 ] || die "Run this installer as root: sudo ./install.sh"
command -v systemctl >/dev/null 2>&1 || true
command -v docker >/dev/null 2>&1 || true

normalize_addons() {
  local raw; raw="$(printf '%s' "$1" | tr '[:upper:]' '[:lower:]' | tr -d ' ')"
  local out=""
  case "$raw" in
    ""|none) out="" ;;
    *)
      case ",$raw," in *,mobile,*|*,android,*) out="mobile" ;; esac
      case ",$raw," in *,watch,*) out="${out:+$out,}watch" ;; esac
      ;;
  esac
  printf '%s' "$out"
}

validate_dir() {
  local label="$1" value="$2"
  [ -n "$value" ] || die "$label is required"
  case "$value" in /*) ;; *) die "$label must be an absolute path" ;; esac
  case "$value" in
    /|/usr|/etc|/var|/bin|/sbin|/lib|/lib64|/boot|/dev|/proc|/sys|/home|/root|/opt|/srv|/tmp|/run)
      die "$label cannot be $value" ;;
  esac
  case "$value" in *..*) die "$label must not contain '..'" ;; esac
}

prompt_value() {
  local label="$1" def="$2" answer
  if [ -t 0 ]; then
    read -r -p "$label [$def]: " answer || true
    printf '%s' "${answer:-$def}"
  else
    printf '%s' "$def"
  fi
}

prompt_yes() {
  local label="$1" def="$2" answer
  if [ -t 0 ]; then
    read -r -p "$label [$def]: " answer || true
    answer="${answer:-$def}"
    case "$answer" in [Yy]*) return 0 ;; *) return 1 ;; esac
  else
    [ "$def" = "Y" ]
  fi
}

read_conf() {
  [ -f "$CONF_FILE" ] || die "No existing install found at $CONF_FILE. Run a fresh install first."
  # shellcheck disable=SC1090
  source "$CONF_FILE"
}

docker_ready() {
  command -v docker >/dev/null 2>&1 || return 1
  docker compose version >/dev/null 2>&1 || command -v docker-compose >/dev/null 2>&1
}
compose_cmd() {
  if docker compose version >/dev/null 2>&1; then printf 'docker compose'; else printf 'docker-compose'; fi
}

node_ok() {
  local bin="$1"
  [ -n "$bin" ] && [ -x "$bin" ] || return 1
  "$bin" -e 'process.exit(Number(process.versions.node.split(".")[0]) >= 22 ? 0 : 1)' >/dev/null 2>&1
}

install_native() {
  local bundled_node="$SRC/runtime/node-linux/node"
  # Windows-created ZIPs do not preserve Unix execute bits, so test for the file and
  # fix its mode when it is copied into the install folder.
  if [ -f "$bundled_node" ]; then
    NODE_BIN="$INSTALL_DIR/runtime/node"
  else
    NODE_BIN="$(command -v node || true)"
    node_ok "$NODE_BIN" || die "No bundled Node runtime and no system Node 22+ found. Install Node 22+ or use --mode docker."
  fi

  if [ "$UPDATE" -eq 1 ] && command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then
    systemctl stop "${SERVICE_NAME}.service" 2>/dev/null || true
    sleep 1
  fi

  if ! id -u "$SERVICE_USER" >/dev/null 2>&1; then
    useradd --system --home-dir "$DATA_DIR" --shell /usr/sbin/nologin "$SERVICE_USER" 2>/dev/null || \
      useradd --system --home-dir "$DATA_DIR" --shell /bin/false "$SERVICE_USER"
  fi

  mkdir -p "$INSTALL_DIR" "$DATA_DIR"
  log "Installing JARVIS ${VERSION} to ${INSTALL_DIR}"
  rm -rf "$INSTALL_DIR/core" "$INSTALL_DIR/docs" "$INSTALL_DIR/addons" "$INSTALL_DIR/runtime" "$INSTALL_DIR/runners"
  cp -a "$SRC/core" "$INSTALL_DIR/core"
  if [ -d "$SRC/docs" ]; then cp -a "$SRC/docs" "$INSTALL_DIR/docs"; fi
  if [ -d "$SRC/runners" ]; then cp -a "$SRC/runners" "$INSTALL_DIR/runners"; fi
  mkdir -p "$INSTALL_DIR/addons"
  if [ -f "$bundled_node" ]; then
    mkdir -p "$INSTALL_DIR/runtime"
    cp -a "$bundled_node" "$INSTALL_DIR/runtime/node"
    chmod 755 "$INSTALL_DIR/runtime/node"
    if [ -f "$SRC/runtime/node-linux/LICENSE" ]; then cp -a "$SRC/runtime/node-linux/LICENSE" "$INSTALL_DIR/runtime/LICENSE"; fi
  fi
  for f in LICENSE README.md THIRD-PARTY-NOTICES.md install.sh uninstall.sh update.sh; do
    if [ -f "$SRC/$f" ]; then cp -a "$SRC/$f" "$INSTALL_DIR/$f"; fi
  done
  chmod 755 "$INSTALL_DIR/install.sh" "$INSTALL_DIR/uninstall.sh" "$INSTALL_DIR/update.sh" 2>/dev/null || true
  printf '%s\n' "$VERSION" > "$INSTALL_DIR/VERSION"
  printf 'server\n' > "$INSTALL_DIR/install-mode.txt"

  # The phone package is required by the watch, so watch also includes Android.
  case ",$ADDONS," in
    *,mobile,*|*,watch,*)
      if [ -f "$SRC/addons/Jarvis-Android.apk" ]; then cp -a "$SRC/addons/Jarvis-Android.apk" "$INSTALL_DIR/addons/"; fi ;;
  esac
  case ",$ADDONS," in
    *,mobile,*|*,watch,*)
      if [ -f "$SRC/addons/android.json" ]; then cp -a "$SRC/addons/android.json" "$INSTALL_DIR/addons/"; fi ;;
  esac
  case ",$ADDONS," in
    *,watch,*)
      if [ -f "$SRC/addons/Jarvis-Wear.apk" ]; then cp -a "$SRC/addons/Jarvis-Wear.apk" "$INSTALL_DIR/addons/"; fi ;;
  esac

  # Data may already exist on update; never delete it.
  mkdir -p "$DATA_DIR"
  chown -R "$SERVICE_USER:$SERVICE_USER" "$DATA_DIR"
  chmod 750 "$DATA_DIR"
  chown -R root:root "$INSTALL_DIR"
  chmod -R u=rwX,go=rX "$INSTALL_DIR"

  if command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then
    SERVICE_KIND="systemd"
    cat > "$SERVICE_FILE" <<EOF
[Unit]
Description=${APP} hub
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=${SERVICE_USER}
Group=${SERVICE_USER}
WorkingDirectory=${INSTALL_DIR}
ExecStart="${NODE_BIN}" "${INSTALL_DIR}/core/server.mjs" --install-dir "${INSTALL_DIR}" --data "${DATA_DIR}" --host "${HOST}" --port "${PORT}"
Restart=on-failure
RestartSec=5
NoNewPrivileges=true
PrivateTmp=true

[Install]
WantedBy=multi-user.target
EOF
    systemctl daemon-reload
    systemctl enable "${SERVICE_NAME}.service" >/dev/null
    if [ "$UPDATE" -eq 1 ]; then systemctl restart "${SERVICE_NAME}.service"; else systemctl start "${SERVICE_NAME}.service"; fi
  else
    SERVICE_KIND="none"
    warn "systemd was not detected. Files are installed; start manually with:"
    warn "  ${NODE_BIN} ${INSTALL_DIR}/core/server.mjs --install-dir ${INSTALL_DIR} --data ${DATA_DIR} --host ${HOST} --port ${PORT}"
  fi
}

install_docker() {
  docker_ready || die "Docker with the Compose plugin is required for --mode docker."
  local compose; compose="$(compose_cmd)"
  if [ "$UPDATE" -eq 1 ] && [ -f "$INSTALL_DIR/docker-compose.yml" ]; then
    (cd "$INSTALL_DIR" && $compose down) || true
    sleep 1
  fi
  mkdir -p "$INSTALL_DIR" "$DATA_DIR"
  log "Staging JARVIS ${VERSION} Docker install in ${INSTALL_DIR}"
  rm -rf "$INSTALL_DIR/core" "$INSTALL_DIR/docs" "$INSTALL_DIR/addons" "$INSTALL_DIR/runners"
  cp -a "$SRC/core" "$INSTALL_DIR/core"
  if [ -d "$SRC/docs" ]; then cp -a "$SRC/docs" "$INSTALL_DIR/docs"; fi
  if [ -d "$SRC/runners" ]; then cp -a "$SRC/runners" "$INSTALL_DIR/runners"; fi
  mkdir -p "$INSTALL_DIR/addons"
  case ",$ADDONS," in
    *,mobile,*|*,watch,*)
      if [ -f "$SRC/addons/Jarvis-Android.apk" ]; then cp -a "$SRC/addons/Jarvis-Android.apk" "$INSTALL_DIR/addons/"; fi ;;
  esac
  case ",$ADDONS," in
    *,mobile,*|*,watch,*)
      if [ -f "$SRC/addons/android.json" ]; then cp -a "$SRC/addons/android.json" "$INSTALL_DIR/addons/"; fi ;;
  esac
  case ",$ADDONS," in
    *,watch,*)
      if [ -f "$SRC/addons/Jarvis-Wear.apk" ]; then cp -a "$SRC/addons/Jarvis-Wear.apk" "$INSTALL_DIR/addons/"; fi ;;
  esac
  cp -a "$SRC/Dockerfile" "$INSTALL_DIR/Dockerfile"
  for f in LICENSE README.md THIRD-PARTY-NOTICES.md install.sh uninstall.sh update.sh; do
    if [ -f "$SRC/$f" ]; then cp -a "$SRC/$f" "$INSTALL_DIR/$f"; fi
  done
  chmod 755 "$INSTALL_DIR/install.sh" "$INSTALL_DIR/uninstall.sh" "$INSTALL_DIR/update.sh" 2>/dev/null || true
  printf '%s\n' "$VERSION" > "$INSTALL_DIR/VERSION"
  printf 'server\n' > "$INSTALL_DIR/install-mode.txt"
  cat > "$INSTALL_DIR/docker-compose.yml" <<EOF
services:
  jarvis:
    build: .
    image: jarvis-community:${VERSION}
    container_name: jarvis-community
    restart: unless-stopped
    ports:
      - "${PORT}:8099"
    environment:
      JARVIS_DATA_DIR: /data
      JARVIS_MODE: server
    volumes:
      - "${DATA_DIR}:/data"
EOF
  mkdir -p "$DATA_DIR"
  chown -R root:root "$INSTALL_DIR"
  chmod -R u=rwX,go=rX "$INSTALL_DIR"
  (cd "$INSTALL_DIR" && $compose up -d --build)
  SERVICE_KIND="docker"
}

write_conf() {
  mkdir -p "$CONF_DIR"
  chmod 700 "$CONF_DIR"
  {
    printf 'INSTALL_DIR=%q\n' "$INSTALL_DIR"
    printf 'DATA_DIR=%q\n' "$DATA_DIR"
    printf 'PORT=%q\n' "$PORT"
    printf 'MODE=%q\n' "$MODE"
    printf 'ADDONS=%q\n' "$ADDONS"
    printf 'HOST=%q\n' "$HOST"
    printf 'UPDATE_REPO=%q\n' "${UPDATE_REPO:-}"
    printf 'VERSION=%q\n' "$VERSION"
    printf 'SERVICE_KIND=%q\n' "$SERVICE_KIND"
    printf 'NODE_BIN=%q\n' "${NODE_BIN:-}"
  } > "$CONF_FILE"
  cp "$CONF_FILE" "$INSTALL_DIR/install.conf"
  chmod 600 "$CONF_FILE" "$INSTALL_DIR/install.conf"
}

wait_for_setup() {
  local codefile="$DATA_DIR/setup-code.txt"
  for _ in $(seq 1 30); do
    if [ -f "$codefile" ]; then break; fi
    sleep 1
  done
  local ip
  ip="$(hostname -I 2>/dev/null | awk '{print $1}')"
  [ -n "$ip" ] || ip="127.0.0.1"
  log ""
  log "${APP} ${VERSION} is installed."
  log "Data folder: ${DATA_DIR}"
  if [ -f "$codefile" ]; then
    local code; code="$(tr -d '[:space:]' < "$codefile")"
    log "Setup code: ${code}"
    log "Open setup: http://${ip}:${PORT}/setup?code=${code}"
    log "Local setup: http://127.0.0.1:${PORT}/setup?code=${code}"
  else
    log "Open JARVIS: http://${ip}:${PORT}/ (or http://127.0.0.1:${PORT}/)"
    log "If this is a fresh install and setup did not start, check logs:"
    if [ "${SERVICE_KIND:-}" = "systemd" ]; then log "  journalctl -u ${SERVICE_NAME} -n 50 --no-pager"; else log "  docker logs jarvis-community --tail 50"; fi
  fi
  log ""
  if [ "$MODE" = "native" ] && [ "$HOST" = "0.0.0.0" ]; then
    log "This hub is listening for other devices. If your server firewall is on, allow TCP port ${PORT}"
    log "(for example: sudo ufw allow ${PORT}/tcp, or the equivalent firewalld rule)."
  fi
  log "Add-ons included: ${ADDONS:-none}. After setup, open Add-ons in the HUD for the APK download and pairing QR."
  log "Update later with: sudo ${INSTALL_DIR}/update.sh (or download a new release and run sudo ./install.sh --update)."
}

if [ "$OPT_UPDATE" -eq 1 ]; then
  read_conf
  VERSION="$NEW_VERSION"
  if [ -n "$NEW_UPDATE_REPO" ]; then UPDATE_REPO="$NEW_UPDATE_REPO"; fi
  UPDATE=1
  YES=1
  if [ -n "$OPT_DIR" ]; then INSTALL_DIR="$OPT_DIR"; fi
  if [ -n "$OPT_DATA" ]; then DATA_DIR="$OPT_DATA"; fi
  if [ -n "$OPT_PORT" ]; then PORT="$OPT_PORT"; fi
  if [ -n "$OPT_MODE" ]; then MODE="$OPT_MODE"; fi
  if [ -n "$OPT_ADDONS" ]; then ADDONS="$(normalize_addons "$OPT_ADDONS")"; fi
  if [ -n "$OPT_HOST" ]; then HOST="$OPT_HOST"; fi
  [ -n "$INSTALL_DIR" ] || die "Existing install has no INSTALL_DIR"
  validate_dir "Install folder" "$INSTALL_DIR"
  validate_dir "Data folder" "$DATA_DIR"
else
  UPDATE=0
  YES="$OPT_YES"
  INSTALL_DIR="${OPT_DIR:-}"
  DATA_DIR="${OPT_DATA:-}"
  PORT="${OPT_PORT:-}"
  MODE="${OPT_MODE:-}"
  ADDONS="${OPT_ADDONS:-}"
  HOST="${OPT_HOST:-}"

  if [ -z "$INSTALL_DIR" ]; then
    if [ "$YES" -eq 1 ]; then INSTALL_DIR="$DEFAULT_INSTALL"; else INSTALL_DIR="$(prompt_value 'Install folder' "$DEFAULT_INSTALL")"; fi
  fi
  if [ -z "$DATA_DIR" ]; then
    if [ "$YES" -eq 1 ]; then DATA_DIR="$DEFAULT_DATA"; else DATA_DIR="$(prompt_value 'Data folder' "$DEFAULT_DATA")"; fi
  fi
  if [ -z "$PORT" ]; then
    if [ "$YES" -eq 1 ]; then PORT="$DEFAULT_PORT"; else PORT="$(prompt_value 'HTTP port' "$DEFAULT_PORT")"; fi
  fi
  if [ -z "$MODE" ]; then
    if [ "$YES" -eq 1 ]; then
      if [ -f "$SRC/runtime/node-linux/node" ] || node_ok "$(command -v node || true)"; then MODE="native"; elif docker_ready; then MODE="docker"; else MODE="native"; fi
    elif [ -t 0 ] && docker_ready; then
      if prompt_yes 'Use Docker Compose instead of native systemd? (y/N)' 'N'; then MODE="docker"; else MODE="native"; fi
    else
      MODE="native"
    fi
  fi
  if [ -z "$ADDONS" ]; then
    if [ "$YES" -eq 1 ]; then
      ADDONS="mobile"
    elif [ -t 0 ]; then
      ADDONS=""
      if prompt_yes 'Include the Android phone add-on? (Y/n)' 'Y'; then ADDONS="mobile"; fi
      if prompt_yes 'Include the Wear OS watch add-on? (y/N)' 'N'; then ADDONS="${ADDONS:+$ADDONS,}watch"; fi
    else
      ADDONS="mobile"
    fi
  fi
  ADDONS="$(normalize_addons "$ADDONS")"
  if [ -z "$HOST" ]; then
    if [ "$YES" -eq 1 ]; then HOST="$DEFAULT_HOST"; elif [ -t 0 ]; then HOST="$(prompt_value 'Listen address (0.0.0.0 for LAN, 127.0.0.1 local only)' "$DEFAULT_HOST")"; else HOST="$DEFAULT_HOST"; fi
  fi
  validate_dir "Install folder" "$INSTALL_DIR"
  validate_dir "Data folder" "$DATA_DIR"
fi

case "$PORT" in ''|*[!0-9]*) die "Port must be a number" ;; esac
[ "$PORT" -ge 1 ] && [ "$PORT" -le 65535 ] || die "Port must be between 1 and 65535"
case "$MODE" in native|docker) ;; *) die "Mode must be native or docker" ;; esac
case "$HOST" in 0.0.0.0|127.0.0.1|::|::1) ;; *) die "Host must be 0.0.0.0, 127.0.0.1, :: or ::1" ;; esac
if [ "$MODE" = "docker" ]; then HOST="0.0.0.0"; fi
if [ "$MODE" = "docker" ]; then
  SERVICE_KIND="docker"
else
  SERVICE_KIND="systemd"
fi

log "${APP} ${VERSION}"
log "  install: ${INSTALL_DIR}"
log "  data:    ${DATA_DIR}"
log "  port:    ${PORT}"
log "  mode:    ${MODE}"
log "  add-ons: ${ADDONS:-none}"

if [ "$MODE" = "docker" ]; then
  install_docker
else
  install_native
fi

write_conf
if [ "$UPDATE" -eq 1 ]; then
  log "Updated to ${APP} ${VERSION}. Your data folder was preserved: ${DATA_DIR}"
  wait_for_setup
else
  wait_for_setup
fi
