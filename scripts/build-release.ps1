<#
  Builds the complete release folder: Windows installer, server archive, APKs and
  SHA256SUMS.txt. Reads the GitHub owner/repo (if filled) for the default update channel.
  This is the one command to run before publishing a release.
#>
[CmdletBinding()]
param(
    [switch]$SkipBuild
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$version = (Get-Content (Join-Path $root 'core\package.json') -Raw | ConvertFrom-Json).version
$dist = Join-Path $root 'dist'
$mobileDist = Join-Path $root 'mobile\dist'

if (-not $SkipBuild) {
    & (Join-Path $PSScriptRoot 'build-windows.ps1')
    if ($LASTEXITCODE -and $LASTEXITCODE -ne 0) { throw 'Windows build failed' }
    & (Join-Path $PSScriptRoot 'build-server.ps1')
    if ($LASTEXITCODE -and $LASTEXITCODE -ne 0) { throw 'Server build failed' }
    & (Join-Path $PSScriptRoot 'build-portable.ps1')
    if ($LASTEXITCODE -and $LASTEXITCODE -ne 0) { throw 'Portable ZIP build failed' }
}

$androidName = 'Jarvis-Android-0.8.3-community.apk'
$wearName = 'Jarvis-Wear-0.2.4-community.apk'
foreach ($file in @(
    (Join-Path $mobileDist $androidName),
    (Join-Path $mobileDist $wearName)
)) {
    if (-not (Test-Path -LiteralPath $file)) { throw "Missing mobile artifact: $file" }
    Copy-Item -LiteralPath $file -Destination (Join-Path $dist (Split-Path -Leaf $file)) -Force
}

$sumFile = Join-Path $dist 'SHA256SUMS.txt'
$assets = Get-ChildItem -LiteralPath $dist -File | Where-Object { $_.Name -ne 'SHA256SUMS.txt' -and $_.Name -notmatch '\.(sha256|sig)$' } | Sort-Object Name
$lines = foreach ($asset in $assets) {
    $hash = (Get-FileHash -LiteralPath $asset.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
    "$hash  $($asset.Name)"
}
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($sumFile, ($lines -join "`n") + "`n", $utf8NoBom)
Write-Host "[build-release] Release files:"
Get-ChildItem -LiteralPath $dist -File | Sort-Object Name | ForEach-Object {
    Write-Host ("  {0,-46} {1,10:N1} MB" -f $_.Name, ($_.Length / 1MB))
}
Write-Host "[build-release] Checksums written to $sumFile"
