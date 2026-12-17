param(
    [int]$Port = 0,
    [string]$RuleName = 'JARVIS Community Hub (LAN)',
    [switch]$Quiet
)
$ErrorActionPreference = 'Stop'
$install = $PSScriptRoot
if ($Port -le 0) {
    $Port = 8099
    $configPath = Join-Path $install 'data\config.json'
    if (Test-Path -LiteralPath $configPath) {
        try {
            $cfg = Get-Content -LiteralPath $configPath -Raw | ConvertFrom-Json
            if ($cfg.network -and $cfg.network.port) { $Port = [int]$cfg.network.port }
        } catch { }
    }
}
$principal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    if (-not $Quiet) {
        Write-Host 'This needs Administrator rights. Right-click this shortcut and choose "Run as administrator".'
        Start-Sleep -Seconds 6
    }
    exit 1
}
$existing = Get-NetFirewallRule -DisplayName $RuleName -ErrorAction SilentlyContinue
if ($existing) { Remove-NetFirewallRule -DisplayName $RuleName -ErrorAction SilentlyContinue }
New-NetFirewallRule -DisplayName $RuleName -Direction Inbound -Action Allow -Protocol TCP -LocalPort $Port -Profile Domain,Private | Out-Null
if (-not $Quiet) {
    Write-Host "Windows Firewall now allows JARVIS on TCP port $Port for Domain and Private networks."
    Write-Host 'If your home network is marked Public in Windows, set it to Private or tell JARVIS to bind only to trusted networks.'
    Start-Sleep -Seconds 4
}
