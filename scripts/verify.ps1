<#
.SYNOPSIS
  Runs every verification gate: Node build + typecheck + tests, backend unit/contract/architecture tests,
  integration tests against the real MySQL/Redis (skipped by the tests themselves when unreachable),
  Maven lockfile validation, and optionally the end-to-end smoke test against a running stack (-Smoke).
  -Evidence (implies -Smoke) records a verification run for the phase gate: stale reports are removed, every suite
  writes JUnit results, the code fingerprint is taken before and after, and scripts/verification/collect.mjs writes
  docs/verification/test-results.json. Then run: node scripts/verification/gate.mjs
  .env is loaded into this process only; values are never printed.
#>
[CmdletBinding()]
param(
    [switch]$Smoke,
    [switch]$Evidence
)
if ($Evidence) { $Smoke = $true }
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

if (Test-Path .env) {
    foreach ($line in Get-Content .env) {
        if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)=(.*)$') {
            [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2], 'Process')
        }
    }
}

$gates = [System.Collections.Generic.List[object]]::new()
function Invoke-Gate([string]$name, [scriptblock]$command) {
    Write-Host "`n=== $name ===" -ForegroundColor Cyan
    $sw = [Diagnostics.Stopwatch]::StartNew()
    & $command
    $ok = ($LASTEXITCODE -eq 0)
    $gates.Add([pscustomobject]@{ Gate = $name; Result = $(if ($ok) { 'PASS' } else { 'FAIL' }); Seconds = [int]$sw.Elapsed.TotalSeconds })
}

$runDir = Join-Path $root 'test-results\verification'
if ($Evidence) {
    # Reports of earlier runs must never count as evidence of this one.
    foreach ($ws in 'packages\contracts', 'packages\worker-runtime', 'ai-engine', 'automation-engine', 'frontend') {
        $junit = Join-Path $root "$ws\test-results\junit.xml"
        if (Test-Path $junit) { Remove-Item -LiteralPath $junit -Force }
    }
    if (Test-Path $runDir) { Remove-Item -LiteralPath $runDir -Recurse -Force }
    node scripts/verification/collect.mjs start
    if ($LASTEXITCODE -ne 0) { exit 1 }
}

Invoke-Gate 'node: build' { npm run build }
Invoke-Gate 'node: typecheck' { npm run typecheck }
if ($Evidence) {
    Invoke-Gate 'node: tests' {
        npm run build -w @qai/contracts -w @qai/worker-runtime
        if ($LASTEXITCODE -eq 0) {
            npm run test --workspaces --if-present -- --reporter=default --reporter=junit --outputFile.junit=test-results/junit.xml
        }
    }
} else {
    Invoke-Gate 'node: tests' { npm test }
}
Invoke-Gate 'backend: verify (unit, contract, architecture, integration, lockfile)' {
    Push-Location backend
    try { if ($Evidence) { .\mvnw.cmd -B clean verify } else { .\mvnw.cmd -B verify } } finally { Pop-Location }
}
if ($Smoke) {
    if ($Evidence) { $env:QAI_SMOKE_RESULTS = Join-Path $runDir 'smoke.json' }
    Invoke-Gate 'smoke: end-to-end against running stack' { node scripts/smoke-test.mjs }
}

$gates | Format-Table -AutoSize | Out-String | Write-Host
if ($Evidence) {
    $list = @($gates | ForEach-Object { [ordered]@{ name = $_.Gate; result = $_.Result; seconds = $_.Seconds } })
    ConvertTo-Json -InputObject $list | Out-File -Encoding utf8 (Join-Path $runDir 'gates.json')
    node scripts/verification/collect.mjs finish
    if ($LASTEXITCODE -ne 0) { exit 1 }
}
if ($gates.Result -contains 'FAIL') { exit 1 }
