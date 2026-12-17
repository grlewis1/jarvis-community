# Opens the JARVIS HUD in the default browser, starting the local hub first if needed.
$ErrorActionPreference = 'SilentlyContinue'
$install = $PSScriptRoot
$port = 8099
$configPath = Join-Path $install 'data\config.json'
$configured = $false
if (Test-Path -LiteralPath $configPath) {
    try {
        $cfg = Get-Content -LiteralPath $configPath -Raw | ConvertFrom-Json
        if ($cfg.network -and $cfg.network.port) { $port = [int]$cfg.network.port }
        if ($cfg.configured -eq $true) { $configured = $true }
    } catch { }
}
$health = "http://127.0.0.1:$port/api/health"
$up = $false
try {
    $r = Invoke-WebRequest -Uri $health -UseBasicParsing -TimeoutSec 2
    $up = $r.StatusCode -eq 200
} catch { $up = $false }
if (-not $up) {
    $vbs = Join-Path $install 'JarvisHub.vbs'
    if (Test-Path -LiteralPath $vbs) {
        Start-Process -FilePath "$env:SystemRoot\System32\wscript.exe" -ArgumentList ('"' + $vbs + '"') -WindowStyle Hidden
        for ($i = 0; $i -lt 20 -and -not $up; $i++) {
            Start-Sleep -Milliseconds 500
            try {
                $r = Invoke-WebRequest -Uri $health -UseBasicParsing -TimeoutSec 2
                $up = $r.StatusCode -eq 200
            } catch { $up = $false }
        }
    }
}
$path = if ($configured) { '/' } else { '/setup' }
Start-Process "http://127.0.0.1:$port$path"
