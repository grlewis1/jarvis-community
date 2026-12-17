# Opens the installed Windows desktop HUD. For a local hub it supplies the hub URL and
# access token to this process via the app's documented env overrides (nothing is written
# to disk). If the hub is not set up yet, the browser setup wizard is opened instead.
$ErrorActionPreference = 'SilentlyContinue'
$install = $PSScriptRoot
$exe = Join-Path $install 'desktop\JarvisHud.exe'
$port = 8099
$configPath = Join-Path $install 'data\config.json'
$configured = $false
$token = ''
if (Test-Path -LiteralPath $configPath) {
    try {
        $cfg = Get-Content -LiteralPath $configPath -Raw | ConvertFrom-Json
        if ($cfg.network -and $cfg.network.port) { $port = [int]$cfg.network.port }
        if ($cfg.configured -eq $true -and $cfg.token) { $configured = $true; $token = [string]$cfg.token }
    } catch { }
}
if (-not $configured -or -not (Test-Path -LiteralPath $exe)) {
    & (Join-Path $install 'Open-Hud.ps1')
    exit 0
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
$env:JARVIS_HUB_URL = "http://127.0.0.1:$port"
$env:JARVIS_HUB_TOKEN = $token
Start-Process -FilePath $exe -WorkingDirectory (Split-Path -Parent $exe)
