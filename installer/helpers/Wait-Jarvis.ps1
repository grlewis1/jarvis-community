# Waits until the local hub answers its health endpoint (up to ~25 seconds).
$ErrorActionPreference = 'SilentlyContinue'
$install = $PSScriptRoot
$port = 8099
$configPath = Join-Path $install 'data\config.json'
if (Test-Path -LiteralPath $configPath) {
    try {
        $cfg = Get-Content -LiteralPath $configPath -Raw | ConvertFrom-Json
        if ($cfg.network -and $cfg.network.port) { $port = [int]$cfg.network.port }
    } catch { }
}
for ($i = 0; $i -lt 50; $i++) {
    try {
        $r = Invoke-WebRequest -Uri "http://127.0.0.1:$port/api/health" -UseBasicParsing -TimeoutSec 2
        if ($r.StatusCode -eq 200) { exit 0 }
    } catch { }
    Start-Sleep -Milliseconds 500
}
exit 1
