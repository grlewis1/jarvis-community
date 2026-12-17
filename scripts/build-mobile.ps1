<#
  Rebuilds the Android and Wear OS debug APKs from mobile/ source and updates
  mobile\dist\android.json (the hub's Android update metadata).

  Requires:
  - an Android SDK (ANDROID_HOME/ANDROID_SDK_ROOT, or ..\android-sdk beside this repo)
  - the community debug keystore in .audit\ (gitignored; never copy it into the repo)
  - JDK and the Gradle wrapper available offline

  Outputs: mobile\dist\Jarvis-Android-<versionName>.apk
           mobile\dist\Jarvis-Wear-<versionName>.apk
           mobile\dist\android.json
#>
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$mobile = Join-Path $root 'mobile'
$dist = Join-Path $mobile 'dist'
$appGradle = Join-Path $mobile 'app\build.gradle.kts'
$wearGradle = Join-Path $mobile 'wear\build.gradle.kts'
$props = Join-Path $root '.audit\mobile-debug.keystore.properties'
$key = Join-Path $root '.audit\mobile-debug.keystore'

function Get-GradleString([string]$file, [string]$name) {
    $raw = Get-Content -LiteralPath $file -Raw
    if ($raw -notmatch "(?m)^\s*$([regex]::Escape($name))\s*=\s*`"([^`"]+)`"") {
        throw "Could not read $name from $file"
    }
    return $Matches[1]
}
function Get-GradleInt([string]$file, [string]$name) {
    $raw = Get-Content -LiteralPath $file -Raw
    if ($raw -notmatch "(?m)^\s*$([regex]::Escape($name))\s*=\s*(\d+)") {
        throw "Could not read $name from $file"
    }
    return [int]$Matches[1]
}
function Get-Sdk {
    $candidates = @()
    if ($env:ANDROID_HOME) { $candidates += $env:ANDROID_HOME }
    if ($env:ANDROID_SDK_ROOT) { $candidates += $env:ANDROID_SDK_ROOT }
    $candidates += (Join-Path (Split-Path -Parent $root) 'android-sdk')
    $candidates += (Join-Path $root '..\android-sdk')
    foreach ($candidate in $candidates) {
        if (-not $candidate) { continue }
        if ((Test-Path -LiteralPath (Join-Path $candidate 'platforms')) -and
            (Test-Path -LiteralPath (Join-Path $candidate 'build-tools'))) {
            return (Resolve-Path -LiteralPath $candidate).Path
        }
    }
    throw "Android SDK not found. Set ANDROID_HOME or place it at ..\android-sdk."
}

$appVersionName = Get-GradleString $appGradle 'versionName'
$appVersionCode = Get-GradleInt $appGradle 'versionCode'
$wearVersionName = Get-GradleString $wearGradle 'versionName'
$wearVersionCode = Get-GradleInt $wearGradle 'versionCode'
$androidName = "Jarvis-Android-$appVersionName.apk"
$wearName = "Jarvis-Wear-$wearVersionName.apk"

if (-not (Test-Path -LiteralPath $props) -or -not (Test-Path -LiteralPath $key)) {
    throw 'Community signing material is missing from .audit\. Rebuilds must preserve the same signing key as the published APKs.'
}

$sdk = Get-Sdk
$env:ANDROID_HOME = $sdk
$env:ANDROID_SDK_ROOT = $sdk
# Keep Gradle/Android state beside the checkout where a sandboxed agent can write it.
$workspace = Split-Path -Parent $root
$localGradleHome = Join-Path $workspace '.gradle-home'
if (-not $env:GRADLE_USER_HOME -and (Test-Path -LiteralPath $localGradleHome)) {
    $env:GRADLE_USER_HOME = $localGradleHome
}
$localAndroidHome = Join-Path $workspace '.android'
if (-not $env:ANDROID_USER_HOME -and (Test-Path -LiteralPath $localAndroidHome)) {
    $env:ANDROID_USER_HOME = $localAndroidHome
}
Write-Host "[build-mobile] Android SDK: $sdk"
if ($env:GRADLE_USER_HOME) { Write-Host "[build-mobile] Gradle home: $($env:GRADLE_USER_HOME)" }

Push-Location $mobile
try {
    Write-Host '[build-mobile] gradlew :app:assembleDebug :wear:assembleDebug --offline'
    & .\gradlew.bat ':app:assembleDebug' ':wear:assembleDebug' '--offline' '--console=plain' '--no-daemon'
    if ($LASTEXITCODE -ne 0) { throw "Gradle build failed with exit code $LASTEXITCODE" }
} finally {
    Pop-Location
}

$appApk = Join-Path $mobile 'app\build\outputs\apk\debug\app-debug.apk'
$wearApk = Join-Path $mobile 'wear\build\outputs\apk\debug\wear-debug.apk'
foreach ($apk in @($appApk, $wearApk)) {
    if (-not (Test-Path -LiteralPath $apk)) { throw "Gradle did not produce $apk" }
}
New-Item -ItemType Directory -Force -Path $dist | Out-Null
$androidTarget = Join-Path $dist $androidName
$wearTarget = Join-Path $dist $wearName
Copy-Item -LiteralPath $appApk -Destination $androidTarget -Force
Copy-Item -LiteralPath $wearApk -Destination $wearTarget -Force

# Verify both APKs are signed and share the same certificate. An unsigned or
# differently-signed APK would break Android updates in the field.
$buildTools = Get-ChildItem -LiteralPath (Join-Path $sdk 'build-tools') -Directory |
    Sort-Object { try { [version]$_.Name } catch { [version]'0.0.0' } } -Descending
$apksigner = $null
foreach ($tool in $buildTools) {
    $candidate = Join-Path $tool.FullName 'apksigner.bat'
    if (Test-Path -LiteralPath $candidate) { $apksigner = $candidate; break }
}
if (-not $apksigner) { throw 'apksigner.bat was not found in the Android SDK build-tools.' }

function Get-SignerDigest([string]$apk) {
    $output = & $apksigner verify --print-certs $apk 2>&1
    if ($LASTEXITCODE -ne 0) { throw "apksigner verification failed for $apk" }
    foreach ($line in @($output)) {
        if ([string]$line -match 'certificate SHA-256 digest:\s*([0-9a-fA-F]{64})') { return $Matches[1].ToLowerInvariant() }
    }
    throw "No signer certificate digest found for $apk"
}
$androidCert = Get-SignerDigest $androidTarget
$wearCert = Get-SignerDigest $wearTarget
if ($androidCert -ne $wearCert) { throw 'Phone and watch APKs are signed by different certificates.' }

$sha = (Get-FileHash -LiteralPath $androidTarget -Algorithm SHA256).Hash.ToLowerInvariant()
$size = (Get-Item -LiteralPath $androidTarget).Length
$publishedAt = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
$meta = [ordered]@{
    ok = $true
    versionCode = $appVersionCode
    versionName = $appVersionName
    size = $size
    sha256 = $sha
    apkFile = $androidName
    apkUrl = '/update/JARVIS-latest.apk'
    publishedAt = $publishedAt
    notes = 'JARVIS Community Android build; runtime hub setup and pairing.'
}
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$json = ($meta | ConvertTo-Json -Depth 4) + "`n"
[System.IO.File]::WriteAllText((Join-Path $dist 'android.json'), $json, $utf8NoBom)

Write-Host "[build-mobile] Android $appVersionName (code $appVersionCode): $androidName ($size bytes, sha256 $sha)"
Write-Host "[build-mobile] Wear $wearVersionName (code $wearVersionCode): $wearName"
Write-Host "[build-mobile] signing cert SHA-256: $androidCert"
