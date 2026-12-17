<#
  Pre-release privacy/secret audit for JARVIS Community Edition.
  - Scans the project's allowlisted source tree.
  - Extracts and scans dist ZIP/APK artifacts (and any extra installed test folder).
  - Uses private owner patterns from .audit/owner-patterns.json (never committed/shipped)
    plus generic secret-shape rules.
  - Reports file paths and pattern labels only; matched values are never printed or written
    to the report. That keeps the audit itself from leaking what it finds.
#>
[CmdletBinding()]
param(
    [string]$ProjectRoot = '',
    [string]$PatternsFile = '',
    [string[]]$ExtraPaths = @(),
    [switch]$SourceOnly,
    [string]$ReportFile = ''
)
$ErrorActionPreference = 'Stop'
if (-not $ProjectRoot) { $ProjectRoot = Split-Path -Parent $PSScriptRoot }
$root = (Resolve-Path -LiteralPath $ProjectRoot).Path
if (-not $PatternsFile) {
    # Raw owner-derived patterns are kept outside the repository in a private sibling folder.
    $candidates = @(
        (Join-Path $root '.audit\owner-patterns.json'),
        (Join-Path (Split-Path -Parent $root) 'jarvis-community-private-audit\owner-patterns.json')
    )
    foreach ($candidate in $candidates) {
        if (Test-Path -LiteralPath $candidate) { $PatternsFile = $candidate; break }
    }
}
if (-not $PatternsFile) { throw 'Private owner patterns not found. Pass -PatternsFile pointing at the private owner-patterns.json.' }
if (-not (Test-Path -LiteralPath $PatternsFile)) { throw "Private owner patterns not found: $PatternsFile" }
if (-not $ReportFile) { $ReportFile = Join-Path $root '.audit\audit-report.json' }
$patterns = Get-Content -LiteralPath $PatternsFile -Raw | ConvertFrom-Json
$literalRegexes = @()
$ruleLabels = @()
foreach ($item in @($patterns.literals)) {
    if (-not $item.value -or $item.value.Length -lt 4) { continue }
    $literalRegexes += [pscustomobject]@{
        label = [string]$item.label
        regex = [regex]::new([regex]::Escape([string]$item.value), [System.Text.RegularExpressions.RegexOptions]::IgnoreCase)
    }
    $ruleLabels += [string]$item.label
}
$regexes = @()
foreach ($item in @($patterns.regex)) {
    $regexes += [pscustomobject]@{ label = [string]$item.label; regex = [regex]::new([string]$item.regex, [System.Text.RegularExpressions.RegexOptions]::IgnoreCase) }
    $ruleLabels += [string]$item.label
}
$scanRules = @($literalRegexes) + @($regexes)
$genericLabels = @('secret-env-key','api-key-shape','github-token-shape','private-key-block','jwt-shape','bearer-token')
$vendorRuntime = '(?i)[\\/](node_runtime[\\/]node\.exe|runtime[\\/]node-linux[\\/]node)$'

$excludeDirNames = @('.git','node_modules','.audit','dist','target','build','.gradle','.kotlin','.npm-cache','__pycache__','.venv','.idea','.vscode')
$excludeRel = @('GITHUB-DETAILS.local.env','installer\cache','installer\stage','installer\server-stage','installer\portable-stage','desktop\src-tauri\target','mobile\.gradle','mobile\.kotlin','mobile\app\build','mobile\wear\build')
$scanned = New-Object System.Collections.Generic.List[string]
$findings = New-Object System.Collections.Generic.List[object]
$suppressed = New-Object System.Collections.Generic.List[object]
$fatal = New-Object System.Collections.Generic.List[string]

function Test-Excluded([string]$full) {
    $rel = $full.Substring($root.Length).TrimStart('\','/')
    foreach ($e in $excludeRel) {
        if ($rel -eq $e -or $rel.StartsWith($e + '\') -or $rel.StartsWith($e + '/')) { return $true }
    }
    foreach ($part in ($rel -split '[\\/]')) {
        if ($excludeDirNames -contains $part) { return $true }
    }
    if ($rel -match '(^|[\\/])(\.env($|\.)|secrets\.properties|local\.properties|.*\.keystore|.*\.jks|.*\.pfx|.*\.p12|.*\.pem|.*\.key)$') { return $true }
    return $false
}

function Scan-File([string]$file, [string]$group) {
    if (-not (Test-Path -LiteralPath $file -PathType Leaf)) { return }
    $item = Get-Item -LiteralPath $file
    if ($item.Length -gt 450MB) { $fatal.Add("too-large:$file"); return }
    $bytes = [System.IO.File]::ReadAllBytes($item.FullName)
    $text = [System.Text.Encoding]::GetEncoding(28591).GetString($bytes)
    # The configured GitHub owner/repo is an intentional public update repository
    # identifier (it must appear in generated update defaults). Mask that exact string
    # only; any other occurrence of the owner handle still fails the scan.
    foreach ($allowed in @($patterns.publicAllowlist)) {
        if ($allowed) {
            $text = [regex]::Replace($text, [regex]::Escape([string]$allowed), '[PUBLIC-REPO]', [System.Text.RegularExpressions.RegexOptions]::IgnoreCase)
        }
    }
    foreach ($rule in $scanRules) {
        if ($rule.regex.IsMatch($text)) {
            if (($genericLabels -contains $rule.label) -and ($item.FullName -match $vendorRuntime)) {
                # Node's binary contains parser strings such as PEM headers; these are not secrets.
                $suppressed.Add([pscustomobject]@{ group = $group; file = $item.FullName; label = $rule.label; reason = 'vendor runtime parser string' })
            } else {
                $findings.Add([pscustomobject]@{ group = $group; file = $item.FullName; label = $rule.label })
            }
        }
    }
    $scanned.Add($item.FullName)
}

Write-Host "[audit] Scanning source tree at $root"
$sourceFiles = Get-ChildItem -LiteralPath $root -Recurse -File -Force -ErrorAction SilentlyContinue | Where-Object {
    $_.FullName -notmatch '\\installer\\(stage|server-stage|portable-stage|cache)\\' -and
    $_.FullName -notmatch '\\dist\\' -and
    $_.FullName -notmatch '\\scripts\\audit\.ps1$' -and
    -not (Test-Excluded $_.FullName)
}
foreach ($f in $sourceFiles) { Scan-File $f.FullName 'source' }

if (-not $SourceOnly) {
    $dist = Join-Path $root 'dist'
    if (Test-Path -LiteralPath $dist) {
        Write-Host '[audit] Scanning dist artifacts and extracting ZIP/APK payloads'
        $scanRoot = Join-Path $root '.audit\artifact-scan'
        if (Test-Path -LiteralPath $scanRoot) { Remove-Item -LiteralPath $scanRoot -Recurse -Force }
        New-Item -ItemType Directory -Force -Path $scanRoot | Out-Null
        foreach ($f in Get-ChildItem -LiteralPath $dist -File -Force) {
            Scan-File $f.FullName 'artifact'
            if ($f.Extension -in '.zip','.apk') {
                $dest = Join-Path $scanRoot ($f.Name + '.unpacked')
                New-Item -ItemType Directory -Force -Path $dest | Out-Null
                if ($f.Extension -eq '.apk') {
                    $copy = Join-Path $scanRoot ($f.Name + '.zip')
                    Copy-Item -LiteralPath $f.FullName -Destination $copy -Force
                    Expand-Archive -LiteralPath $copy -DestinationPath $dest -Force
                    Remove-Item -LiteralPath $copy -Force
                } else {
                    Expand-Archive -LiteralPath $f.FullName -DestinationPath $dest -Force
                }
                foreach ($inner in Get-ChildItem -LiteralPath $dest -Recurse -File -Force) { Scan-File $inner.FullName ('artifact:' + $f.Name) }
            }
        }
    } else {
        Write-Host '[audit] No dist/ artifacts yet'
    }
    foreach ($extra in $ExtraPaths) {
        if (-not (Test-Path -LiteralPath $extra)) { continue }
        Write-Host "[audit] Scanning extra path: $extra"
        foreach ($f in Get-ChildItem -LiteralPath $extra -Recurse -File -Force -ErrorAction SilentlyContinue) {
            if ($f.FullName -match '\\artifact-scan\\') { continue }
            Scan-File $f.FullName 'installed'
        }
    }
}

Write-Host ("[audit] Scanned {0} files; findings: {1}; suppressed vendor-runtime false positives: {2}; errors: {3}" -f $scanned.Count, $findings.Count, $suppressed.Count, $fatal.Count)
$report = [pscustomobject]@{
    generatedAt = (Get-Date).ToUniversalTime().ToString('o')
    projectRoot = $root
    filesScanned = $scanned.Count
    rules = $ruleLabels
    findings = $findings.ToArray()
    suppressed = $suppressed.ToArray()
    errors = $fatal.ToArray()
    passed = ($findings.Count -eq 0)
}
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($ReportFile, ($report | ConvertTo-Json -Depth 6) + "`n", $utf8NoBom)
Write-Host ("[audit] Scanned {0} files; findings: {1}; errors: {2}" -f $scanned.Count, $findings.Count, $fatal.Count)
if ($findings.Count -gt 0) {
    Write-Host '[audit] Findings (paths and rule labels only; values withheld):'
    foreach ($hit in $findings) { Write-Host ("  {0}  [{1}]  {2}" -f $hit.label, $hit.group, $hit.file) }
    exit 1
}
Write-Host "[audit] PASS - no owner patterns or generic credential shapes matched. Report: $ReportFile"
exit 0
