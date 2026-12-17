import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { spawn } from 'node:child_process';
import {
  VERSION, compareSemver, ensureDir, isWindows, safeErrorText, trimSlash,
} from './util.mjs';
import { installMode } from './config.mjs';

const cache = new Map();

function apiBase() {
  return trimSlash(process.env.JARVIS_GITHUB_API || 'https://api.github.com');
}

function parseRepo(repo) {
  const value = String(repo || '').trim();
  const m = value.match(/^([A-Za-z0-9_.-]+)\/([A-Za-z0-9_.-]+)$/);
  if (!m) throw new Error('Update repository is not configured. Set it to owner/repo in Settings.');
  return { owner: m[1], repo: m[2] };
}

function assetName(a) {
  return String(a?.name || '');
}

export function pickAssets(assets) {
  const installer = assets.find((a) => /^Jarvis-Setup(?:-.+)?\.exe$/i.test(assetName(a)));
  const checksums = assets.find((a) => /^SHA256SUMS(?:\.txt)?$/i.test(assetName(a)));
  const server = assets.find((a) => /^jarvis-server-.+\.(?:zip|tar\.gz)$/i.test(assetName(a)));
  const android = assets.find((a) => /^Jarvis-Android(?:-.+)?\.apk$/i.test(assetName(a)));
  const watch = assets.find((a) => /^Jarvis-Wear(?:-.+)?\.apk$/i.test(assetName(a)));
  return { installer, checksums, server, android, watch };
}

export async function fetchLatest(repo, refresh = false) {
  const key = repo.toLowerCase();
  const cached = cache.get(key);
  if (!refresh && cached && Date.now() - cached.at < 10 * 60 * 1000) return cached.data;
  const { owner, repo: name } = parseRepo(repo);
  const res = await fetch(`${apiBase()}/repos/${encodeURIComponent(owner)}/${encodeURIComponent(name)}/releases/latest`, {
    headers: { Accept: 'application/vnd.github+json', 'User-Agent': `Jarvis-Community/${VERSION}` },
    signal: AbortSignal.timeout(15000),
  });
  const text = await res.text();
  if (res.status === 404) throw new Error('No public release was found. Check that the update repository is public and has a published GitHub Release.');
  if (!res.ok) {
    let message = text.slice(0, 200);
    try {
      const json = JSON.parse(text);
      message = json.message || message;
    } catch {
      // ignore
    }
    throw new Error(`GitHub returned HTTP ${res.status}${message ? `: ${message}` : ''}`);
  }
  let data;
  try {
    data = JSON.parse(text);
  } catch {
    throw new Error('GitHub returned an unreadable release response.');
  }
  cache.set(key, { at: Date.now(), data });
  return data;
}

export async function checkForUpdate({ runtime, config, refresh = false }) {
  const updates = config.updates || {};
  if (updates.enabled === false) {
    return { ok: false, enabled: false, reason: 'Update checks are disabled in Settings.' };
  }
  const repo = String(updates.repo || process.env.JARVIS_UPDATE_REPO || '').trim();
  if (!repo) return { ok: false, enabled: true, reason: 'Update channel not configured. Add owner/repo in Settings.' };
  let release;
  try {
    release = await fetchLatest(repo, refresh);
  } catch (e) {
    return { ok: false, enabled: true, reason: safeErrorText(e), repo };
  }
  const latestTag = String(release.tag_name || release.name || '').trim();
  const latest = latestTag.replace(/^v/i, '');
  const current = VERSION;
  const known = Boolean(latest.match(/^\d+\.\d+\.\d+/));
  const updateAvailable = known && compareSemver(latest, current) > 0;
  const assets = Array.isArray(release.assets) ? release.assets : [];
  const picked = pickAssets(assets);
  const platformAssets = isWindows() ? picked.installer : picked.server;
  const installable = Boolean(updateAvailable && isWindows() && picked.installer && picked.checksums && fs.existsSync(runtime.modeFile));
  return {
    ok: true,
    enabled: true,
    repo,
    current,
    latest: known ? latest : latestTag,
    updateAvailable,
    releaseUrl: release.html_url || `https://github.com/${repo}/releases/latest`,
    notes: String(release.body || '').slice(0, 6000),
    publishedAt: release.published_at || null,
    assets: assets.map((a) => ({ name: a.name, size: a.size, url: a.browser_download_url })),
    platform: process.platform,
    installable,
    platformAsset: platformAssets?.name || null,
  };
}

function sha256File(file) {
  return new Promise((resolve, reject) => {
    const hash = crypto.createHash('sha256');
    const stream = fs.createReadStream(file);
    stream.on('data', (chunk) => hash.update(chunk));
    stream.on('end', () => resolve(hash.digest('hex')));
    stream.on('error', reject);
  });
}

export async function downloadVerifiedInstaller({ runtime, release, destDir }) {
  const assets = Array.isArray(release.assets) ? release.assets : [];
  const picked = pickAssets(assets);
  if (!picked.installer) throw new Error('The latest release has no Windows installer asset.');
  if (!picked.checksums) throw new Error('The latest release has no SHA256SUMS file; refusing to auto-install an unverified update.');
  ensureDir(destDir);
  const fetchText = async (url) => {
    if (!/^https:\/\//i.test(url) && !/^http:\/\/(127\.0\.0\.1|localhost)(:\d+)?\//i.test(url)) {
      throw new Error('Refusing to download update artifacts over an insecure connection.');
    }
    const res = await fetch(url, {
      headers: { Accept: 'application/octet-stream', 'User-Agent': `Jarvis-Community/${VERSION}` },
      signal: AbortSignal.timeout(120000),
    });
    if (!res.ok) throw new Error(`Download failed: HTTP ${res.status}`);
    return Buffer.from(await res.arrayBuffer());
  };
  const checksumText = (await fetchText(picked.checksums.browser_download_url)).toString('utf8');
  const wanted = picked.installer.name;
  let expected = null;
  for (const line of checksumText.split(/\r?\n/)) {
    const m = line.trim().match(/^([a-fA-F0-9]{64})\s+\*?(.+)$/);
    if (m && (m[2] === wanted || path.basename(m[2]) === wanted)) {
      expected = m[1].toLowerCase();
      break;
    }
  }
  if (!expected) throw new Error('No checksum was found for the installer in SHA256SUMS.txt.');
  const bytes = await fetchText(picked.installer.browser_download_url);
  const actual = crypto.createHash('sha256').update(bytes).digest('hex');
  if (actual !== expected) throw new Error('The downloaded installer failed its SHA-256 check. The update was not started.');
  const target = path.join(destDir, picked.installer.name);
  fs.writeFileSync(target, bytes, { mode: 0o700 });
  return { installerPath: target, sha256: actual, size: bytes.length };
}

export function launchInstaller({ runtime, installerPath }) {
  if (!isWindows()) throw new Error('Automatic installation is only available on Windows. Download the release and follow the update instructions.');
  if (!fs.existsSync(runtime.modeFile)) throw new Error('This hub is not running from an installed build, so there is no installer to update.');
  const addons = [];
  if (fs.existsSync(path.join(runtime.installDir, 'addons', 'Jarvis-Android.apk'))) addons.push('mobile');
  if (fs.existsSync(path.join(runtime.installDir, 'addons', 'Jarvis-Wear.apk'))) addons.push('watch');
  const mode = installMode(runtime);
  let autostart = '1';
  try {
    const raw = fs.readFileSync(path.join(runtime.installDir, 'autostart.txt'), 'utf8').replace(/^\uFEFF/, '').replace(/\0/g, '').trim();
    if (raw === '0' || raw === '1') autostart = raw;
  } catch {
    autostart = '1';
  }
  const desktop = fs.existsSync(path.join(runtime.installDir, 'desktop', 'JarvisHud.exe')) ? '1' : '0';
  const args = [
    '/S',
    `/MODE=${mode}`,
    `/ADDONS=${addons.join(',')}`,
    `/DESKTOP=${desktop}`,
    `/AUTOSTART=${autostart}`,
    `/NOOPEN=1`,
    `/D=${runtime.installDir}`,
  ];
  const child = spawn(installerPath, args, {
    detached: true,
    stdio: 'ignore',
    windowsHide: true,
    cwd: path.dirname(installerPath),
  });
  child.unref();
  return { pid: child.pid, mode, addons };
}
