<#
  Rebuilds the Windows desktop HUD executable from desktop/ source.
  The Tauri CLI and Rust toolchain are taken from the local development machine.
  Output: desktop\src-tauri\target\release\jarvis-hud.exe
#>
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$localCargoHome = Join-Path (Split-Path -Parent $root) '.cargo-home'
if (-not $env:CARGO_HOME -and (Test-Path -LiteralPath (Join-Path $localCargoHome 'registry'))) {
    $env:CARGO_HOME = $localCargoHome
}
$desktop = Join-Path $root 'desktop'
$cli = Join-Path $desktop 'node_modules\@tauri-apps\cli'
$exe = Join-Path $root 'desktop\src-tauri\target\release\jarvis-hud.exe'

if (-not (Test-Path -LiteralPath $cli)) {
    throw "Missing desktop dependencies at $cli. Run 'npm ci' in desktop/ or restore the local node_modules."
}
if (-not (Get-Command cargo -ErrorAction SilentlyContinue)) {
    throw 'cargo is not on PATH; install the Rust toolchain to rebuild the desktop HUD.'
}

# Rust stores absolute source paths in panic/debug strings. Remap the owner's
# profile and this checkout so a public executable never contains them.
$remapUser = "--remap-path-prefix=$($env:USERPROFILE)=C:/build/user"
$remapRepo = "--remap-path-prefix=$root=C:/build/jarvis-community"
$extra = @($remapUser, $remapRepo)
if ($env:CARGO_HOME) { $extra += "--remap-path-prefix=$($env:CARGO_HOME)=C:/build/cargo-home" }
$existing = @()
if ($env:RUSTFLAGS) { $existing += $env:RUSTFLAGS }
$env:RUSTFLAGS = (@($existing) + $extra -join ' ').Trim()
Write-Host '[build-desktop] path remapping enabled for the release binary'

Push-Location $desktop
try {
    Write-Host '[build-desktop] tauri build --no-bundle'
    & npm.cmd run tauri:build -- --no-bundle
    if ($LASTEXITCODE -ne 0) { throw "Tauri build failed with exit code $LASTEXITCODE" }
} finally {
    Pop-Location
}
if (-not (Test-Path -LiteralPath $exe)) { throw "Desktop build did not produce $exe" }
Write-Host "[build-desktop] built $exe"
