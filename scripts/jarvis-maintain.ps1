<#
  Guarded maintainer gate for JARVIS Community.

  Actions:
    Check   - run core, runner and desktop tests, then the source privacy audit.
    Verify  - Check, then rebuild desktop + mobile + all release artifacts, scan the
              artifacts with the privacy audit, and validate dist\SHA256SUMS.txt.
    Publish - Verify, then (only with -ConfirmRelease) tag and push main/tag and create
              the GitHub Release. The owner must explicitly ask for a release first.

  Examples:
    powershell -ExecutionPolicy Bypass -File scripts\jarvis-maintain.ps1 -Action Check
    powershell -ExecutionPolicy Bypass -File scripts\jarvis-maintain.ps1 -Action Verify
    powershell -ExecutionPolicy Bypass -File scripts\jarvis-maintain.ps1 -Action Publish `
        -ConfirmRelease -ReleaseNotesFile .audit\release-notes.md

  This script never edits the live JARVIS install. It only works in this checkout.
#>
[CmdletBinding()]
param(
    [ValidateSet('Check', 'Verify', 'Publish')]
    [string]$Action = 'Check',
    [switch]$ConfirmRelease,
    [switch]$DryRun,
    [string]$ReleaseNotesFile = '',
    [string]$GitHubDetailsFile = ''
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
# Build machines used for this project keep the offline Rust registry beside the
# checkout in .cargo-home. Use it when CARGO_HOME is not already configured.
$localCargoHome = Join-Path (Split-Path -Parent $root) '.cargo-home'
if (-not $env:CARGO_HOME -and (Test-Path -LiteralPath (Join-Path $localCargoHome 'registry'))) {
    $env:CARGO_HOME = $localCargoHome
}
$auditScript = Join-Path $PSScriptRoot 'audit.ps1'
$version = (Get-Content (Join-Path $root 'core\package.json') -Raw | ConvertFrom-Json).version
if (-not $version) { throw 'Could not read the version from core/package.json' }
if (-not $GitHubDetailsFile) { $GitHubDetailsFile = Join-Path $root 'GITHUB-DETAILS.local.env' }
$dist = Join-Path $root 'dist'
$mobileDist = Join-Path $root 'mobile\dist'
$auditDir = Join-Path $root '.audit'

function Write-Step([string]$message) { Write-Host "[maintain] $message" }
function Require-File([string]$path, [string]$what) {
    if (-not (Test-Path -LiteralPath $path)) { throw "Missing ${what}: $path" }
}
function Read-Detail([string]$file, [string]$name) {
    if (-not (Test-Path -LiteralPath $file)) { return '' }
    foreach ($line in Get-Content -LiteralPath $file) {
        if ($line -match "^\s*$([regex]::Escape($name))\s*=\s*(.*?)\s*$") { return $Matches[1].Trim() }
    }
    return ''
}
function Resolve-RepoPath([string]$path) {
    if ([System.IO.Path]::IsPathRooted($path)) {
        return (Resolve-Path -LiteralPath $path -ErrorAction Stop).Path
    }
    return (Resolve-Path -LiteralPath (Join-Path $root $path) -ErrorAction Stop).Path
}

function Invoke-NodeTests {
    Write-Step 'core tests (node core/tests/hub.test.mjs)'
    & node (Join-Path $root 'core\tests\hub.test.mjs')
    if ($LASTEXITCODE -ne 0) { throw "Core tests failed (exit $LASTEXITCODE)" }
    Write-Step 'runner tests (node runners/tests/runner.test.mjs)'
    & node (Join-Path $root 'runners\tests\runner.test.mjs')
    if ($LASTEXITCODE -ne 0) { throw "Runner tests failed (exit $LASTEXITCODE)" }
}

function Invoke-DesktopTests {
    Write-Step 'desktop tests (cargo test --offline)'
    if (-not (Get-Command cargo -ErrorAction SilentlyContinue)) { throw 'cargo is not on PATH.' }
    Push-Location (Join-Path $root 'desktop\src-tauri')
    try {
        & cargo test --offline
        if ($LASTEXITCODE -ne 0) { throw "Desktop tests failed (exit $LASTEXITCODE)" }
    } finally {
        Pop-Location
    }
}

function Invoke-SourceAudit {
    New-Item -ItemType Directory -Force -Path $auditDir | Out-Null
    $report = Join-Path $auditDir 'maintainer-source-audit.json'
    Write-Step 'source privacy audit'
    & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $auditScript -SourceOnly -ReportFile $report
    if ($LASTEXITCODE -ne 0) { throw 'Source privacy audit failed; do not commit or publish.' }
}

function Invoke-FullAudit {
    $report = Join-Path $auditDir 'maintainer-release-audit.json'
    Write-Step 'release privacy audit (source + dist artifacts)'
    & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $auditScript -ReportFile $report
    if ($LASTEXITCODE -ne 0) { throw 'Release privacy audit failed; do not publish.' }
    $scanRoot = Join-Path $auditDir 'artifact-scan'
    if (Test-Path -LiteralPath $scanRoot) { Remove-Item -LiteralPath $scanRoot -Recurse -Force }
}

function Get-ExpectedAssets {
    Require-File (Join-Path $mobileDist 'android.json') 'Android build metadata'
    $meta = Get-Content (Join-Path $mobileDist 'android.json') -Raw | ConvertFrom-Json
    $wear = @(Get-ChildItem -LiteralPath $mobileDist -File -Filter 'Jarvis-Wear-*.apk')
    if ($wear.Count -ne 1) { throw "Expected exactly one Jarvis-Wear-*.apk in mobile/dist, found $($wear.Count)." }
    $list = @(
        "Jarvis-Setup-$version.exe",
        "jarvis-server-$version.zip",
        "Jarvis-Portable-$version.zip",
        [string]$meta.apkFile,
        $wear[0].Name,
        'SHA256SUMS.txt'
    )
    if (($list | Select-Object -Unique).Count -ne $list.Count) { throw 'Duplicate expected release asset names.' }
    return $list
}

function Test-ReleaseAssets {
    Write-Step 'checking the release asset set and SHA256SUMS'
    $expected = @(Get-ExpectedAssets)
    $actual = @(Get-ChildItem -LiteralPath $dist -File | ForEach-Object { $_.Name })
    $missing = @($expected | Where-Object { $actual -notcontains $_ })
    $extra = @($actual | Where-Object { $expected -notcontains $_ })
    if ($missing.Count -gt 0) { throw "dist is missing: $($missing -join ', ')" }
    if ($extra.Count -gt 0) { throw "dist has unexpected files: $($extra -join ', ')" }
    $sums = @{}
    foreach ($line in (Get-Content -LiteralPath (Join-Path $dist 'SHA256SUMS.txt'))) {
        if (-not $line.Trim()) { continue }
        if ($line -notmatch '^([0-9a-fA-F]{64})\s{2}(.+)$') { throw 'Malformed SHA256SUMS.txt line.' }
        $sums[$Matches[2]] = $Matches[1].ToLowerInvariant()
    }
    foreach ($name in $expected) {
        if ($name -eq 'SHA256SUMS.txt') { continue }
        if (-not $sums.ContainsKey($name)) { throw "SHA256SUMS.txt does not list $name" }
        $hash = (Get-FileHash -LiteralPath (Join-Path $dist $name) -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($hash -ne $sums[$name]) { throw "SHA256SUMS.txt mismatch for $name" }
    }
}

function Invoke-Rebuild {
    Write-Step 'cleaning prior dist/ artifacts'
    if (Test-Path -LiteralPath $dist) { Remove-Item -LiteralPath $dist -Recurse -Force }
    if (Test-Path -LiteralPath $mobileDist) { Remove-Item -LiteralPath $mobileDist -Recurse -Force }

    Write-Step 'rebuilding mobile APKs'
    & (Join-Path $PSScriptRoot 'build-mobile.ps1')
    if (-not $?) { throw 'Mobile build script failed.' }

    Write-Step 'rebuilding desktop HUD'
    & (Join-Path $PSScriptRoot 'build-desktop.ps1')
    if (-not $?) { throw 'Desktop build script failed.' }

    Write-Step 'building installer, server and portable ZIP'
    & (Join-Path $PSScriptRoot 'build-release.ps1')
    if (-not $?) { throw 'Release build failed.' }
}

function Get-GitStatus {
    $out = & git -C $root status --porcelain 2>&1
    if ($LASTEXITCODE -ne 0) { throw 'git status failed.' }
    return @($out | Where-Object { "$_".Trim() -ne '' })
}

function Test-CleanMain {
    $branch = (& git -C $root rev-parse --abbrev-ref HEAD 2>&1 | Out-String).Trim()
    if ($LASTEXITCODE -ne 0) { throw 'Could not determine the git branch.' }
    if ($branch -ne 'main') { throw "Publishing is only allowed from main (current: $branch)." }
    $dirty = Get-GitStatus
    if ($dirty.Count -gt 0) {
        throw "Working tree is not clean. Commit the release changes before publishing:`n$($dirty -join "`n")"
    }
}

function Assert-GitHubDetails {
    if (-not (Test-Path -LiteralPath $GitHubDetailsFile)) {
        throw "GitHub details not found at $GitHubDetailsFile. The release build needs the update repository settings."
    }
    $owner = Read-Detail $GitHubDetailsFile 'GITHUB_OWNER'
    $repo = Read-Detail $GitHubDetailsFile 'GITHUB_REPO'
    if (-not $owner -or -not $repo) { throw 'GITHUB_OWNER and GITHUB_REPO must be set in the local GitHub details file.' }
}

$useToken = ($Action -eq 'Publish')
$token = ''
if ($useToken) {
    $token = Read-Detail $GitHubDetailsFile 'GH_TOKEN'
    if (-not $token) { throw 'GH_TOKEN is required for publishing and must be in the local GitHub details file.' }
}

Write-Step "version $version; action $Action"

# ---- Check ----
if ($Action -in @('Check', 'Verify', 'Publish')) {
    Invoke-NodeTests
    Invoke-DesktopTests
    Invoke-SourceAudit
}

if ($Action -eq 'Check') {
    Write-Step 'CHECK PASSED (tests + source privacy audit). No build or GitHub action was performed.'
    return
}

# ---- Verify ----
if ($Action -in @('Verify', 'Publish')) {
    Assert-GitHubDetails
    if ($useToken -and -not $DryRun) {
        if (-not $ConfirmRelease) {
            throw 'Refusing to publish without -ConfirmRelease. Only pass it after the owner has explicitly asked for a release.'
        }
        if (-not $ReleaseNotesFile) { throw '-ReleaseNotesFile is required for Publish.' }
        Require-File (Resolve-RepoPath $ReleaseNotesFile) 'release notes file'
        Test-CleanMain
    }
    Invoke-Rebuild
    Invoke-FullAudit
    Test-ReleaseAssets
    $again = Get-GitStatus
    if ($again.Count -gt 0) {
        if ($Action -eq 'Publish' -and -not $DryRun) {
            throw "The working tree changed during verification. Review and commit before publishing:`n$($again -join "`n")"
        }
        Write-Host '[maintain] note: working tree has uncommitted source changes (fine for Check/Verify/DryRun; commit before a real Publish).'
    }
    Write-Step "VERIFY PASSED for version $version. Assets:"
    Get-ChildItem -LiteralPath $dist -File | Sort-Object Name | ForEach-Object {
        $hash = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
        Write-Host ("  {0}  {1}" -f $hash, $_.Name)
    }
}

if ($Action -eq 'Verify') {
    Write-Step 'VERIFY finished. Nothing was pushed to GitHub.'
    return
}

# ---- Publish ----
if ($Action -eq 'Publish') {
    $notesPath = Resolve-RepoPath $ReleaseNotesFile
    $owner = Read-Detail $GitHubDetailsFile 'GITHUB_OWNER'
    $repo = Read-Detail $GitHubDetailsFile 'GITHUB_REPO'
    $env:GH_TOKEN = $token
    $env:GITHUB_OWNER = $owner
    $env:GITHUB_REPO = $repo
    $publishScript = Join-Path $PSScriptRoot 'publish-release.mjs'

    Write-Step 'dry-run GitHub release preconditions'
    & node $publishScript --version $version --notes-file $notesPath --dry-run
    if ($LASTEXITCODE -ne 0) { throw 'GitHub release preconditions failed; nothing was tagged or pushed.' }

    if ($DryRun) {
        Write-Step 'PUBLISH DRY RUN PASSED. No tag, push or Release was created.'
        return
    }

    $tag = "v$version"
    if ((& git -C $root tag -l $tag 2>&1 | Out-String).Trim()) {
        throw "Local tag $tag already exists; refusing to overwrite it."
    }

    $basic = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("x-access-token:$token"))
    $previous = @{
        GIT_CONFIG_COUNT = $env:GIT_CONFIG_COUNT
        GIT_CONFIG_KEY_0 = $env:GIT_CONFIG_KEY_0
        GIT_CONFIG_VALUE_0 = $env:GIT_CONFIG_VALUE_0
        GIT_TERMINAL_PROMPT = $env:GIT_TERMINAL_PROMPT
        JARVIS_RELEASE_APPROVED = $env:JARVIS_RELEASE_APPROVED
    }
    try {
        $env:GIT_CONFIG_COUNT = '1'
        $env:GIT_CONFIG_KEY_0 = 'http.extraHeader'
        $env:GIT_CONFIG_VALUE_0 = "Authorization: Basic $basic"
        $env:GIT_TERMINAL_PROMPT = '0'
        $env:JARVIS_RELEASE_APPROVED = '1'

        Write-Step "creating tag $tag"
        & git -C $root tag -a $tag -m "JARVIS Community $version"
        if ($LASTEXITCODE -ne 0) { throw "Could not create tag $tag." }

        Write-Step 'pushing main and the tag'
        & git -C $root -c http.sslBackend=openssl -c credential.helper= push origin main
        if ($LASTEXITCODE -ne 0) { throw 'git push main failed.' }
        & git -C $root -c http.sslBackend=openssl -c credential.helper= push origin "refs/tags/$tag"
        if ($LASTEXITCODE -ne 0) { throw 'git push tag failed.' }

        Write-Step 'creating the GitHub Release and uploading assets'
        & node $publishScript --version $version --notes-file $notesPath --allow-existing-tag
        if ($LASTEXITCODE -ne 0) { throw 'GitHub Release upload failed after the tag was pushed. Do not re-tag; repair or finish the Release manually.' }
    } finally {
        foreach ($k in $previous.Keys) {
            if ($null -eq $previous[$k]) { Remove-Item "Env:$k" -ErrorAction SilentlyContinue }
            else { Set-Item "Env:$k" $previous[$k] }
        }
    }
    Write-Step "PUBLISHED v$version. Homepage and live update check still need a final owner-side check."
}
