# Installing on a server (Linux / Docker)

The server package is `jarvis-server-<version>.zip`. It contains the same hub, web HUD,
docs and add-on packages as the Windows edition, plus:

- a bundled Linux x64 Node runtime for native installs;
- `install.sh` / `uninstall.sh` and an optional `update.sh`;
- a `Dockerfile` for Docker Compose installs.

A native install uses systemd and a dedicated `jarviscom` account. Docker mode builds a
local image and runs it with Compose. Either way, data lives in a folder you choose and
survives updates.

> **Test-build status:** native install/update, Docker Compose install/uninstall and the
> uninstall script were run on a clean Debian 13 VM on 2026-12-17. Not yet exercised
> there: applying a real GitHub release through `update.sh`, Docker updates, and boot
> persistence. See [Audit](AUDIT.md).

## Requirements

- Linux x64 for the bundled runtime (systemd for native mode, or Docker + Compose).
- Other architectures: install Node 22+ on the server and use native mode (the script
  uses the system Node if no bundled runtime matches), or use Docker.
- Root access for the installer (it creates the service, user and chosen folders).
- Port 8099 (default) available, or pass `--port`.
- Outbound HTTPS if you want update checks or a remote AI provider.

## Native install (systemd)

```bash
unzip jarvis-server-0.1.0.zip
cd jarvis-server-0.1.0
sudo bash install.sh
```

Use `bash install.sh` (rather than `./install.sh`) because a ZIP created on Windows does
not reliably preserve Unix execute bits. The installed copy sets execute permissions on
its helper scripts for later use.

The script asks for:

- **Install folder** — default `/opt/jarvis`.
- **Data folder** — default `/var/lib/jarvis` (the service user `jarviscom` owns it).
- **HTTP port** — default `8099`.
- **Add-ons** — Android phone (`Y`) and Wear OS watch (`N`) by default. Choosing watch
  also stages the Android package it depends on.
- **Listen address** — default `0.0.0.0` (LAN/other devices). Use `127.0.0.1` to keep
  it local until you finish configuring a VPN/reverse proxy.

Non-interactive example:

```bash
sudo bash install.sh --yes \
  --dir /opt/jarvis --data /var/lib/jarvis --port 8099 \
  --addons mobile,watch --host 0.0.0.0
```

What it does:

1. Copies `core/`, docs, license files and selected add-ons to the install folder.
2. Uses the bundled Node runtime (or a system Node 22+).
3. Creates a `jarviscom` system user and a data folder it owns.
4. Writes and starts `/etc/systemd/system/jarvis-community.service`.
5. Writes `/etc/jarvis-community/install.conf` with the choices, so updates and
   uninstalls know where things are.
6. Waits for the hub and prints a setup URL and one-time code.

The first-run setup URL looks like:

```text
http://<server-ip>:8099/setup?code=<one-time-code>
```

The code is also in `<data folder>/setup-code.txt` until setup is completed. It is
needed for first-run access from another machine; the setup completes over HTTPS only if
you put a TLS proxy in front of it.

Useful commands:

```bash
sudo systemctl status jarvis-community
sudo journalctl -u jarvis-community -n 80 --no-pager
```

The hub listens on all interfaces by default. Open TCP 8099 in the server firewall for
your trusted network, for example:

```bash
sudo ufw allow 8099/tcp
```

(or the equivalent firewalld rule). Do not expose it to the public internet without a
VPN or TLS reverse proxy.

### Add-ons on a server

If you selected them, the APKs are in `<install folder>/addons` and are served by the
hub. After setup, open **Add-ons** in the HUD; download/pairing QR codes use the hub
address from Settings/Setup. If you add or remove APK files later, restart the service
and reload the page.

## Docker install

Docker mode builds a local image from the bundle; no external image is pulled except the
Node base image used by `Dockerfile` (`node:26-alpine`). The installer:

- copies the app, docs and selected add-ons into the chosen install folder;
- writes a `docker-compose.yml` mapping `<port>:8099` and `<data folder>:/data`;
- runs `docker compose up -d --build`.

```bash
sudo bash install.sh --mode docker --dir /opt/jarvis --data /srv/jarvis-data --port 8099 --addons mobile
```

Or, once you have copied the files yourself, use Docker directly:

```bash
docker compose up -d --build
```

The setup code is read from `<data folder>/setup-code.txt`. The hub inside the container
listens on 8099; the compose mapping publishes it on the chosen host port. If you change
the **host** port, set the hub's public address in **Settings → Network** to the address
and port phones will use, otherwise pairing QR codes can show the wrong port. Keeping
8099 is simplest.

Docker logs:

```bash
docker logs jarvis-community --tail 80
```

The bundled Linux runtime and systemd are not used in Docker mode.

## First-run setup

Same wizard as Windows. Connect your own AI provider, optional Home Assistant, optional
agent runners and updates. See [Setup](SETUP.md). After setup, sign in with the access
token; changing most settings does not require restarting the service.

## Updates

### From the HUD

**HUD → Check for updates** uses the configured GitHub repository and shows the latest
release. Linux installation is not automatic: it links to the release so you can
download the new server ZIP. (On Windows installed builds the HUD can run the installer
for you.)

### Native server

1. Download `jarvis-server-<new-version>.zip` from the release and unzip it.
2. From the new folder run:

   ```bash
   sudo bash install.sh --update
   ```

   It reads `/etc/jarvis-community/install.conf`, stops the service, replaces program
   files, keeps the data folder and your add-on selection, restarts, and prints the HUD
   URL. The first-run setup code is not recreated because your configuration is kept.

### Docker server

From the new bundle folder, either run `sudo bash install.sh --update` (recommended) or
copy the new files over your install folder and run `docker compose up -d --build`. The
data volume is external and preserved.

### Optional automatic download

The packaged `update.sh` can fetch the latest server ZIP from the GitHub release
configured in Settings/install.conf, verify it against `SHA256SUMS.txt`, unpack it and
run the update. Run it as root:

```bash
sudo /opt/jarvis/update.sh
```

It needs `curl` and `unzip` on the host. Review the script before relying on it. If you
prefer to control downloads yourself, use the manual steps above.

After an update, the phone can self-update from the hub once the new APK is present; the
watch package must be reinstalled manually.

## Firewall, TLS and remote access

- Native default binds `0.0.0.0:8099`. Docker publishes `<port>:8099`.
- Use a firewall restricted to your LAN/VPN.
- For access away from home, use a VPN/Tailscale-style network or a TLS reverse proxy
  in front of 8099. Do not port-forward plain HTTP to the internet.
- Set **Settings → Network → Hub address for phones** to the external HTTPS URL if you
  use one, so pairing QR codes and links are correct.
- The hub's own token is the access boundary; keep it private and rotate it from
  Settings if it leaks (this invalidates existing sessions and paired clients).

## Uninstall

```bash
sudo /opt/jarvis/uninstall.sh
```

The script reads `/etc/jarvis-community/install.conf`, stops and removes the systemd
service or Docker Compose project, and removes program files. It asks before deleting
the data folder; add `--purge` to delete data non-interactively, or `--keep-data` to keep
it without asking.

## Troubleshooting

- **Service will not start** — `journalctl -u jarvis-community -n 80 --no-pager`; check
  the port and data folder permissions.
- **No setup page** — confirm `<data>/setup-code.txt` exists and the firewall allows the
  port. If setup is already complete, use `/` and the access token.
- **"No bundled Node and no system Node 22+"** — use `--mode docker` or install Node 22+.
- **Docker build fails** — confirm Docker and the Compose plugin are installed and the
  host can reach the Node base image; build from the install folder so `Dockerfile` can
  see `core/`.
- More in [Troubleshooting](TROUBLESHOOTING.md).
