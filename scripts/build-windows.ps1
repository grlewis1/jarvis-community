<#
  Builds dist\Jarvis-Setup-<version>.exe.
  Stages only allowlisted community files; never copies the owner's old folders/data.
#>
[CmdletBinding()]
param(
    [switch]$SkipCompile
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$version = (Get-Content (Join-Path $root 'core\package.json') -Raw | ConvertFrom-Json).version
$stage = Join-Path $root 'installer\stage'
$dist = Join-Path $root 'dist'
$nsis = Join-Path $env:LOCALAPPDATA 'tauri\NSIS-3.13\makensis.exe'
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)

function Need([string]$path, [string]$what) {
    if (-not (Test-Path -LiteralPath $path)) { throw "Missing ${what}: $path" }
}
function Copy-Dir([string]$from, [string]$to) {
    Need $from $from
    New-Item -ItemType Directory -Force -Path $to | Out-Null
    Copy-Item -Path (Join-Path $from '*') -Destination $to -Recurse -Force
}
function Read-Details([string]$name) {
    $file = Join-Path $root 'GITHUB-DETAILS.local.env'
    if (-not (Test-Path -LiteralPath $file)) { return '' }
    foreach ($line in Get-Content -LiteralPath $file) {
        if ($line -match "^\s*$([regex]::Escape($name))\s*=\s*(.*?)\s*$") { return $Matches[1].Trim() }
    }
    return ''
}

Need (Join-Path $root 'core\server.mjs') 'hub server'
Need (Join-Path $root 'core\public\index.html') 'HUD index'
Need (Join-Path $root 'core\public\app.js') 'HUD app.js'
Need (Join-Path $root 'core\public\setup.js') 'setup wizard'
Need (Join-Path $root 'desktop\src-tauri\target\release\jarvis-hud.exe') 'desktop exe'
Need (Join-Path $root 'mobile\dist\Jarvis-Android-0.8.3-community.apk') 'Android APK'
Need (Join-Path $root 'mobile\dist\Jarvis-Wear-0.2.4-community.apk') 'Wear APK'
Need (Join-Path $root 'installer\helpers\JarvisHub.vbs') 'launcher'
Need (Join-Path $root 'installer\licences\LICENSE-node.txt') 'Node licence'
Need $nsis 'NSIS (from the Tauri toolchain)'

if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
New-Item -ItemType Directory -Force -Path $stage, (Join-Path $stage 'core'), (Join-Path $stage 'node_runtime'), (Join-Path $stage 'docs'), (Join-Path $stage 'desktop'), (Join-Path $stage 'addons'), (Join-Path $stage 'runners'), $dist | Out-Null

Write-Host "[build-windows] Staging core $version"
Copy-Item (Join-Path $root 'core\server.mjs'), (Join-Path $root 'core\package.json') (Join-Path $stage 'core') -Force
Copy-Dir (Join-Path $root 'core\lib') (Join-Path $stage 'core\lib')
Copy-Dir (Join-Path $root 'core\public') (Join-Path $stage 'core\public')
Copy-Dir (Join-Path $root 'core\tests') (Join-Path $stage 'core\tests')
if (Test-Path (Join-Path $root 'runners')) { Copy-Dir (Join-Path $root 'runners') (Join-Path $stage 'runners') }
else { Write-Host '[build-windows] WARNING: no runners/ folder yet' }

Copy-Dir (Join-Path $root 'docs') (Join-Path $stage 'docs')
Copy-Item (Join-Path $root 'README.md') (Join-Path $stage 'README.md') -Force
Copy-Item (Join-Path $root 'LICENSE') (Join-Path $stage 'LICENSE') -Force
Copy-Item (Join-Path $root 'THIRD-PARTY-NOTICES.md') (Join-Path $stage 'THIRD-PARTY-NOTICES.md') -Force

# Bundled Node runtime. Use the Node running this script (Windows x64).
$nodeExe = (Get-Command node).Source
Copy-Item $nodeExe (Join-Path $stage 'node_runtime\node.exe') -Force
Copy-Item (Join-Path $root 'installer\licences\LICENSE-node.txt') (Join-Path $stage 'node_runtime\LICENSE') -Force

# Desktop and add-ons.
Copy-Item (Join-Path $root 'desktop\src-tauri\target\release\jarvis-hud.exe') (Join-Path $stage 'desktop\JarvisHud.exe') -Force
if (-not (Test-Path (Join-Path $root 'desktop\src-tauri\icons\icon.ico'))) { throw 'Missing desktop icon' }
Copy-Item (Join-Path $root 'desktop\src-tauri\icons\icon.ico') (Join-Path $stage 'icon.ico') -Force
$android = Join-Path $root 'mobile\dist\Jarvis-Android-0.8.3-community.apk'
$wear = Join-Path $root 'mobile\dist\Jarvis-Wear-0.2.4-community.apk'
Copy-Item $android (Join-Path $stage 'addons\Jarvis-Android.apk') -Force
Copy-Item $wear (Join-Path $stage 'addons\Jarvis-Wear.apk') -Force
$meta = Get-Content (Join-Path $root 'mobile\dist\android.json') -Raw | ConvertFrom-Json
$apkItem = Get-Item (Join-Path $stage 'addons\Jarvis-Android.apk')
$meta.size = $apkItem.Length
$meta.sha256 = (Get-FileHash -LiteralPath $apkItem.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
$meta.apkUrl = '/update/JARVIS-latest.apk'
[System.IO.File]::WriteAllText((Join-Path $stage 'addons\android.json'), ($meta | ConvertTo-Json -Depth 5) + "`n", $utf8NoBom)

# Build-time update repository (owner/repo only, never a token or personal detail).
$owner = Read-Details 'GITHUB_OWNER'
$repo = Read-Details 'GITHUB_REPO'
$defaults = @{}
if ($owner -and $repo) {
    $defaults.updateRepo = "$owner/$repo"
    Write-Host "[build-windows] Default update repository: $owner/$repo"
} else {
    Write-Host '[build-windows] No GitHub repo in GITHUB-DETAILS.local.env; update checks can be configured in Setup/Settings'
}
[System.IO.File]::WriteAllText((Join-Path $stage 'core\defaults.json'), ($defaults | ConvertTo-Json -Depth 3) + "`n", $utf8NoBom)

if ($SkipCompile) {
    Write-Host "[build-windows] Staged at $stage (skipping NSIS)"
    return
}

$expected = Join-Path $dist "Jarvis-Setup-$version.exe"
if (Test-Path -LiteralPath $expected) { Remove-Item -LiteralPath $expected -Force }
Push-Location (Join-Path $root 'installer')
try {
    & $nsis "/DVERSION=$version" 'jarvis.nsi'
    if ($LASTEXITCODE -ne 0) { throw "NSIS failed with exit code $LASTEXITCODE" }
} finally { Pop-Location }
if (-not (Test-Path -LiteralPath $expected)) { throw "NSIS reported success but $expected is missing" }
$item = Get-Item -LiteralPath $expected
Write-Host ("[build-windows] Built {0} ({1:N1} MB)" -f $item.FullName, ($item.Length / 1MB))
Write-Host ("[build-windows] SHA256 {0}" -f (Get-FileHash -LiteralPath $expected -Algorithm SHA256).Hash.ToLowerInvariant())
