<#
  Builds dist\jarvis-server-<version>.zip for Linux x64 (native or Docker) with the
  bundled Node runtime and add-ons. Does not include the owner's data/secrets.
#>
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$version = (Get-Content (Join-Path $root 'core\package.json') -Raw | ConvertFrom-Json).version
$nodeVersion = (node -v).TrimStart('v')
$stageRoot = Join-Path $root 'installer\server-stage'
$stage = Join-Path $stageRoot "jarvis-server-$version"
$dist = Join-Path $root 'dist'
$cache = Join-Path $root 'installer\cache'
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
Need (Join-Path $root 'mobile\dist\Jarvis-Android-0.8.3-community.apk') 'Android APK'
Need (Join-Path $root 'mobile\dist\Jarvis-Wear-0.2.4-community.apk') 'Wear APK'
Need (Join-Path $root 'installer\server\install.sh') 'server install.sh'
Need (Join-Path $root 'installer\server\uninstall.sh') 'server uninstall.sh'
Need (Join-Path $root 'installer\server\update.sh') 'server update.sh'
Need (Join-Path $root 'installer\server\Dockerfile') 'Dockerfile'
Need (Join-Path $root 'installer\licences\LICENSE-node.txt') 'Node licence'

$archive = Join-Path $cache "node-v$nodeVersion-linux-x64.tar.xz"
if (-not (Test-Path -LiteralPath $archive)) { throw "Linux Node runtime archive missing: $archive" }
$extract = Join-Path $cache 'node-linux-extract'
$nodeDir = Join-Path $extract "node-v$nodeVersion-linux-x64"
if (-not (Test-Path -LiteralPath (Join-Path $nodeDir 'bin\node'))) {
    if (Test-Path -LiteralPath $extract) { Remove-Item -LiteralPath $extract -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $extract | Out-Null
    # Extract only the files the server bundle needs. The npm/npx symlinks in the
    # full Node archive cannot be created without symlink privileges on Windows.
    $prefix = "node-v$nodeVersion-linux-x64"
    & tar.exe -xf $archive -C $extract "$prefix/bin/node" "$prefix/LICENSE"
    if ($LASTEXITCODE -ne 0) { throw 'Failed to extract the Linux Node runtime archive' }
}

if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
New-Item -ItemType Directory -Force -Path $stage, (Join-Path $stage 'core'), (Join-Path $stage 'docs'), (Join-Path $stage 'addons'), (Join-Path $stage 'runners'), (Join-Path $stage 'runtime\node-linux'), $dist | Out-Null

Write-Host "[build-server] Staging $version"
Copy-Item (Join-Path $root 'core\server.mjs'), (Join-Path $root 'core\package.json') (Join-Path $stage 'core') -Force
Copy-Dir (Join-Path $root 'core\lib') (Join-Path $stage 'core\lib')
Copy-Dir (Join-Path $root 'core\public') (Join-Path $stage 'core\public')
Copy-Dir (Join-Path $root 'core\tests') (Join-Path $stage 'core\tests')
Copy-Dir (Join-Path $root 'docs') (Join-Path $stage 'docs')
if (Test-Path (Join-Path $root 'runners')) { Copy-Dir (Join-Path $root 'runners') (Join-Path $stage 'runners') }
Copy-Item (Join-Path $root 'README.md'), (Join-Path $root 'LICENSE'), (Join-Path $root 'THIRD-PARTY-NOTICES.md') $stage -Force
Copy-Item (Join-Path $root 'installer\server\install.sh'), (Join-Path $root 'installer\server\uninstall.sh'), (Join-Path $root 'installer\server\update.sh'), (Join-Path $root 'installer\server\Dockerfile') $stage -Force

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

Copy-Item (Join-Path $nodeDir 'bin\node') (Join-Path $stage 'runtime\node-linux\node') -Force
Copy-Item (Join-Path $nodeDir 'LICENSE') (Join-Path $stage 'runtime\node-linux\LICENSE') -Force

$owner = Read-Details 'GITHUB_OWNER'
$repo = Read-Details 'GITHUB_REPO'
$defaults = @{}
$updateRepo = ''
if ($owner -and $repo) {
    $updateRepo = "$owner/$repo"
    $defaults.updateRepo = $updateRepo
    Write-Host "[build-server] Default update repository: $updateRepo"
}
[System.IO.File]::WriteAllText((Join-Path $stage 'core\defaults.json'), ($defaults | ConvertTo-Json -Depth 3) + "`n", $utf8NoBom)
[System.IO.File]::WriteAllText((Join-Path $stage 'VERSION'), $version + "`n", [System.Text.Encoding]::ASCII)
[System.IO.File]::WriteAllText((Join-Path $stage 'UPDATE_REPO'), $updateRepo + "`n", [System.Text.Encoding]::ASCII)

$zip = Join-Path $dist "jarvis-server-$version.zip"
if (Test-Path -LiteralPath $zip) { Remove-Item -LiteralPath $zip -Force }
# Use bsdtar for ZIP creation: Windows PowerShell's Compress-Archive writes backslash
# entry names, which Linux unzip treats as literal filename characters. bsdtar writes
# standard forward-slash paths that extract correctly on Linux/macOS.
Push-Location $stageRoot
try {
    & tar.exe -a -c -f $zip "jarvis-server-$version"
    if ($LASTEXITCODE -ne 0) { throw "tar.exe failed creating $zip" }
} finally { Pop-Location }
$item = Get-Item -LiteralPath $zip
Write-Host ("[build-server] Built {0} ({1:N1} MB)" -f $item.FullName, ($item.Length / 1MB))
Write-Host ("[build-server] SHA256 {0}" -f (Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash.ToLowerInvariant())
