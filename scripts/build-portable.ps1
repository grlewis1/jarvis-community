<#
  Builds dist\Jarvis-Portable-<version>.zip: extract anywhere and run Start-Jarvis.cmd.
  No installer, shortcuts or uninstaller; all add-ons are included and can be enabled in
  setup. Useful for testing and for PCs where running an installer is not convenient.
#>
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$version = (Get-Content (Join-Path $root 'core\package.json') -Raw | ConvertFrom-Json).version
$stage = Join-Path $root 'installer\stage'
$portableRoot = Join-Path $root 'installer\portable-stage'
$portable = Join-Path $portableRoot "Jarvis-Portable-$version"
$dist = Join-Path $root 'dist'

function Need([string]$path, [string]$what) {
    if (-not (Test-Path -LiteralPath $path)) { throw "Missing ${what}: $path" }
}

# Reuse the Windows staging step so the portable ZIP is byte-for-byte the same payload.
if (-not (Test-Path -LiteralPath (Join-Path $stage 'core\server.mjs'))) {
    & (Join-Path $PSScriptRoot 'build-windows.ps1') -SkipCompile
}
Need (Join-Path $stage 'core\server.mjs') 'Windows staging'
Need (Join-Path $stage 'node_runtime\node.exe') 'bundled Node'
Need (Join-Path $stage 'desktop\JarvisHud.exe') 'desktop exe'
Need (Join-Path $stage 'addons\Jarvis-Android.apk') 'Android APK'
Need (Join-Path $stage 'addons\Jarvis-Wear.apk') 'Wear APK'

if (Test-Path -LiteralPath $portableRoot) { Remove-Item -LiteralPath $portableRoot -Recurse -Force }
New-Item -ItemType Directory -Force -Path $portable | Out-Null
foreach ($dir in 'core','node_runtime','desktop','addons','runners','docs') {
    if (Test-Path -LiteralPath (Join-Path $stage $dir)) {
        Copy-Item -LiteralPath (Join-Path $stage $dir) -Destination $portable -Recurse -Force
    }
}
foreach ($file in 'README.md','LICENSE','THIRD-PARTY-NOTICES.md','icon.ico') {
    Need (Join-Path $stage $file) $file
    Copy-Item -LiteralPath (Join-Path $stage $file) -Destination $portable -Force
}
foreach ($file in 'JarvisHub.vbs','Open-Hud.ps1','Open-Desktop.ps1','Allow-LAN.ps1','Wait-Jarvis.ps1') {
    Need (Join-Path $root "installer\helpers\$file") $file
    Copy-Item -LiteralPath (Join-Path $root "installer\helpers\$file") -Destination $portable -Force
}
foreach ($file in 'Start-Jarvis.cmd','Start-Desktop.cmd','Start-Jarvis-Console.cmd') {
    Need (Join-Path $root "installer\portable\$file") $file
    Copy-Item -LiteralPath (Join-Path $root "installer\portable\$file") -Destination $portable -Force
}

New-Item -ItemType Directory -Force -Path $dist | Out-Null
$zip = Join-Path $dist "Jarvis-Portable-$version.zip"
if (Test-Path -LiteralPath $zip) { Remove-Item -LiteralPath $zip -Force }
Push-Location $portableRoot
try {
    & tar.exe -a -c -f $zip "Jarvis-Portable-$version"
    if ($LASTEXITCODE -ne 0) { throw "tar.exe failed creating $zip" }
} finally { Pop-Location }
$item = Get-Item -LiteralPath $zip
Write-Host ("[build-portable] Built {0} ({1:N1} MB)" -f $item.FullName, ($item.Length / 1MB))
Write-Host ("[build-portable] SHA256 {0}" -f (Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash.ToLowerInvariant())
