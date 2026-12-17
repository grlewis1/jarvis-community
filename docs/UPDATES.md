# Updates and rollback

JARVIS checks a **GitHub Releases** feed. The repository is `owner/repo` configured in
setup or **Settings → Updates**. It must be **public**: the hub uses the unauthenticated
GitHub API. A private repository's releases cannot be read by friends' hubs; in that
case disable update checks and share installers directly.

The release tag must look like `v0.1.0` (semver after the `v`). The release should carry:

| Asset | Purpose |
|---|---|
| `Jarvis-Setup-<version>.exe` | Windows update/download |
| `Jarvis-Portable-<version>.zip` | Windows portable download (manual update) |
| `jarvis-server-<version>.zip` | server download/update |
| `Jarvis-Android-<version>.apk` | phone add-on |
| `Jarvis-Wear-<version>.apk` | watch add-on (manual install) |
| `SHA256SUMS.txt` | checksums for all of the above |

The HUD's **Check for updates** compares the hub version (currently 0.1.0) with the latest
release tag. If a newer version exists it shows the release notes and a release link.
On an **installed Windows build** it also offers to install: the hub downloads the
installer and `SHA256SUMS.txt`, verifies the installer's SHA-256, launches the installer
silently with the current install folder/mode/add-ons/autostart, and the installer stops
and replaces the hub. Data in `<install>\data` is preserved. The update cannot be
auto-installed when:

- the hub is not running from an installed Windows build (for example a source
  checkout or a Linux server);
- the release has no installer or no matching checksum;
- the download URL is not HTTPS (localhost test URLs are allowed);
- update checks are disabled or no repo is configured.

In those cases the HUD shows a link or instructions. The updater uses a new process; close
any open browser tabs and allow the installer to finish.

## Updating Windows by hand

1. Download the newer `Jarvis-Setup-<version>.exe` from the release.
2. Close the JARVIS desktop app if it is open. The installer stops the hub itself.
3. Run the installer. It detects the existing installation, keeps your component
   selection and add-ons, preserves `<install>\data`, and restarts the hub. The setup
   wizard does not rerun; the HUD/desktop reconnects to the same data.
4. If you installed a server-mode build, run the installer as Administrator so it can
   update the boot task.

You can also check the **SHA-256** against `SHA256SUMS.txt` before running an installer you
downloaded manually.

## Updating a server

### Native systemd

From a new `jarvis-server-<version>.zip`:

```bash
unzip jarvis-server-0.2.0.zip
cd jarvis-server-0.2.0
sudo bash install.sh --update
```

The new installer reads `/etc/jarvis-community/install.conf`, stops the service,
replaces program files, keeps data and your add-on selection, and restarts. The setup
code is not regenerated because configuration is intact.

Or use the installed helper (requires the repo to be configured and public, plus `curl`
and `unzip`):

```bash
sudo /opt/jarvis/update.sh          # check and update
sudo /opt/jarvis/update.sh --check  # only show the latest release
```

It downloads the server ZIP and checksum, verifies SHA-256, extracts it and runs
`install.sh --update`. Review this script before running it.

### Docker

Run `sudo bash install.sh --update` from the new bundle, or copy the new source over your
install folder and run `docker compose up -d --build` there. The data volume is
external and retained. The setup code is not recreated when configuration exists.

## Android and watch

- The hub serves the current add-on at `<hub>/update/android.json` and
  `<hub>/update/JARVIS-latest.apk` (and `/addons`). The phone checks that feed and offers
  an update when its `versionCode` is lower than the hub's. The app verifies size/SHA-256
  and hands the APK to Android's installer; Android itself enforces that the package id
  and signing key match.
- Updating the hub/installer to a release that includes a newer APK updates the add-on
  payload; the phone then sees the higher versionCode. You can also publish an APK by
  replacing the files in the hub's `addons` folder and updating `android.json`.
- The watch has no self-updater in this test build. Reinstall the newer Wear APK with
  ADB or your internal testing track.
- Never reuse a different signing key for an in-place phone update. Keep the community
  mobile key backed up. If the key changes, users must uninstall and reinstall, and the
  watch must be reinstalled with the matching phone build.

## Update checks are not silent installs

- The check only reads the public release metadata; it does not upload data.
- Automatic installation happens only on Windows installed builds and only after you
  press the button.
- On Linux/other platforms the HUD shows the release link; you apply updates.
- Updating the hub does not update DSH or agent runners on other machines.

## Rollback

1. Back up the data folder before updating if the release notes mention data or config
   changes. This test build has a schemaVersion in its data model but does not guarantee
   backward migration.
2. To roll back, run the previous installer/server bundle. Data may remain compatible
   for patch releases; if not, restore the backup from before the update.
3. Android rollback means installing an older APK (Android may block downgrades unless
   the app is uninstalled, which removes its stored token); watch has no updater.

## Release checklist for the project owner

1. Update versions in `core/package.json` (hub/update comparison), `desktop/src-tauri/`
   (`Cargo.toml`/`tauri.conf.json`), `mobile` app/wear build files, and installer/server
   version metadata.
2. Rebuild everything and run the audit.
3. Create a GitHub **Release** with tag `v<version>`, attach the installer, server
   archive, APKs and `SHA256SUMS.txt`.
4. Keep the previous release available for rollback.
5. Publishing source alone is not enough: update checks read **Releases**, not commits.

See [Release and GitHub](GITHUB-RELEASE.md).
