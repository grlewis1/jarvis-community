#!/usr/bin/env node
// Publish the already-built release in dist/ to GitHub.
//
// Called by scripts/jarvis-maintain.ps1 -Action Publish only after Verify and
// after the owner has explicitly approved the release. It is deliberately not
// a general-purpose uploader: it accepts one version, requires the six expected
// release assets, verifies the local SHA256SUMS, and refuses to overwrite an
// existing tag/Release.
//
// Usage:
//   node scripts/publish-release.mjs --version 0.1.1 --notes-file .audit/release-notes.md [--dry-run]
//
// Environment: GH_TOKEN (required unless --dry-run), GITHUB_REPOSITORY or
// GITHUB_OWNER + GITHUB_REPO (the maintainer gate supplies these from the local,
// gitignored GitHub details file).
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const dist = path.join(root, 'dist');
const args = process.argv.slice(2);
function arg(name) {
  const i = args.indexOf(name);
  return i >= 0 ? args[i + 1] : '';
}
const version = arg('--version');
const notesFile = arg('--notes-file');
const dryRun = args.includes('--dry-run');
if (!version) {
  console.error('publish-release: --version is required');
  process.exit(2);
}
const token = process.env.GH_TOKEN || '';
if (!token && !dryRun) {
  console.error('publish-release: GH_TOKEN is required');
  process.exit(2);
}

const packageVersion = JSON.parse(fs.readFileSync(path.join(root, 'core', 'package.json'), 'utf8')).version;
if (packageVersion !== version) {
  console.error(`publish-release: core/package.json is ${packageVersion}, not ${version}`);
  process.exit(2);
}
const repoSlug = process.env.GITHUB_REPOSITORY || `${process.env.GITHUB_OWNER || ''}/${process.env.GITHUB_REPO || 'jarvis-community'}`;
if (!/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/.test(repoSlug)) {
  console.error(`publish-release: invalid repository ${repoSlug}`);
  process.exit(2);
}

// Build the exact asset set from local metadata. This rejects stale files from
// an older release that may have been left in dist/.
let androidMeta;
try {
  androidMeta = JSON.parse(fs.readFileSync(path.join(root, 'mobile', 'dist', 'android.json'), 'utf8'));
} catch (err) {
  console.error(`publish-release: cannot read mobile/dist/android.json: ${err.message}`);
  process.exit(2);
}
const mobileDir = path.join(root, 'mobile', 'dist');
const wearName = fs.readdirSync(mobileDir).find((n) => /^Jarvis-Wear-.+\.apk$/.test(n));
if (!wearName) {
  console.error('publish-release: no Jarvis-Wear-*.apk in mobile/dist');
  process.exit(2);
}
const expected = [
  `Jarvis-Setup-${version}.exe`,
  `Jarvis-Portable-${version}.zip`,
  `jarvis-server-${version}.zip`,
  androidMeta.apkFile,
  wearName,
  'SHA256SUMS.txt',
];
if (new Set(expected).size !== expected.length) {
  console.error('publish-release: duplicate expected asset names');
  process.exit(2);
}
const actual = fs.readdirSync(dist).filter((n) => fs.statSync(path.join(dist, n)).isFile());
const missing = expected.filter((n) => !actual.includes(n));
const extra = actual.filter((n) => !expected.includes(n));
if (missing.length || extra.length) {
  console.error(`publish-release: dist/ does not match the expected release set. missing: ${missing.join(', ') || '-'}; unexpected: ${extra.join(', ') || '-'}`);
  process.exit(2);
}

// Verify SHA256SUMS against the files on disk so a stale checksum file cannot
// be uploaded alongside fresh binaries.
const sumLines = fs.readFileSync(path.join(dist, 'SHA256SUMS.txt'), 'utf8').trim().split(/\r?\n/).filter(Boolean);
const sums = new Map();
for (const line of sumLines) {
  const m = line.match(/^([0-9a-fA-F]{64})\s{2}(.+)$/);
  if (!m) {
    console.error('publish-release: malformed SHA256SUMS line');
    process.exit(2);
  }
  sums.set(m[2], m[1].toLowerCase());
}
for (const name of expected) {
  if (name === 'SHA256SUMS.txt') continue;
  if (!sums.has(name)) {
    console.error(`publish-release: SHA256SUMS is missing ${name}`);
    process.exit(2);
  }
  const h = crypto.createHash('sha256').update(fs.readFileSync(path.join(dist, name))).digest('hex');
  if (h !== sums.get(name)) {
    console.error(`publish-release: SHA256SUMS mismatch for ${name}`);
    process.exit(2);
  }
}
const notes = notesFile ? fs.readFileSync(path.resolve(root, notesFile), 'utf8').trim() : '';
if (!notes) {
  console.error('publish-release: a non-empty --notes-file is required');
  process.exit(2);
}

const api = 'https://api.github.com';
const headers = {
  Accept: 'application/vnd.github+json',
  'X-GitHub-Api-Version': '2022-11-28',
  'User-Agent': 'jarvis-community-maintainer',
  ...(token ? { Authorization: `Bearer ${token}` } : {}),
};
async function apiCall(method, route, body) {
  const res = await fetch(api + route, {
    method,
    headers: { ...headers, ...(body ? { 'Content-Type': 'application/json' } : {}) },
    body: body ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(30000),
  });
  const text = await res.text();
  let json = null;
  try { json = JSON.parse(text); } catch {}
  return { res, text, json };
}

const repo = await apiCall('GET', `/repos/${repoSlug}`);
if (!repo.res.ok) {
  console.error(`publish-release: cannot read ${repoSlug} (HTTP ${repo.res.status})`);
  process.exit(1);
}
if (repo.json.private) {
  console.error('publish-release: repository is private; public update checks would receive 404. Make it public first.');
  process.exit(1);
}
if (!token) {
  console.log(`publish-release: dry run OK for ${repoSlug} v${version}; assets: ${expected.join(', ')}; notes bytes: ${notes.length}`);
  process.exit(0);
}
const tagRef = await apiCall('GET', `/repos/${repoSlug}/git/ref/tags/v${version}`);
if (tagRef.res.status === 200 && !args.includes('--allow-existing-tag')) {
  console.error(`publish-release: tag v${version} already exists on GitHub; refusing to move or overwrite it.`);
  process.exit(1);
}
if (tagRef.res.status !== 200 && tagRef.res.status !== 404) {
  console.error(`publish-release: could not check existing tag (HTTP ${tagRef.res.status})`);
  process.exit(1);
}
const existing = await apiCall('GET', `/repos/${repoSlug}/releases/tags/v${version}`);
if (existing.res.status === 200) {
  console.error(`publish-release: Release v${version} already exists; refusing to overwrite it.`);
  process.exit(1);
}
if (existing.res.status !== 404) {
  console.error(`publish-release: could not check existing Release (HTTP ${existing.res.status})`);
  process.exit(1);
}

if (dryRun) {
  console.log(`publish-release: dry run OK for ${repoSlug} v${version}; assets: ${expected.join(', ')}; notes bytes: ${notes.length}`);
  process.exit(0);
}

const created = await apiCall('POST', `/repos/${repoSlug}/releases`, {
  tag_name: `v${version}`,
  target_commitish: 'main',
  name: `JARVIS Community ${version}`,
  body: notes,
  draft: false,
  prerelease: false,
  make_latest: 'true',
});
if (!created.res.ok) {
  console.error(`publish-release: release creation failed (HTTP ${created.res.status}): ${created.text.slice(0, 300)}`);
  process.exit(1);
}
const release = created.json;
console.log(`publish-release: created ${release.html_url}`);
const uploadBase = release.upload_url.split('{')[0];
for (const name of expected) {
  const data = fs.readFileSync(path.join(dist, name));
  const res = await fetch(`${uploadBase}?name=${encodeURIComponent(name)}`, {
    method: 'POST',
    headers: {
      ...headers,
      'Content-Type': 'application/octet-stream',
    },
    body: data,
    signal: AbortSignal.timeout(600000),
  });
  const text = await res.text();
  if (!res.ok) {
    console.error(`publish-release: upload failed for ${name} (HTTP ${res.status}): ${text.slice(0, 300)}`);
    process.exit(1);
  }
  let asset = null;
  try { asset = JSON.parse(text); } catch {}
  console.log(`publish-release: uploaded ${name} (${asset?.size ?? data.length} bytes)`);
}
const final = await apiCall('GET', `/repos/${repoSlug}/releases/tags/v${version}`);
const names = (final.json?.assets || []).map((a) => a.name).sort();
if (names.length !== expected.length || expected.slice().sort().some((n) => !names.includes(n))) {
  console.error('publish-release: post-upload verification failed: asset set is incomplete');
  process.exit(1);
}
console.log(`publish-release: verified ${release.html_url} with ${names.length} assets`);
