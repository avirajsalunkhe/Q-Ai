<#
.SYNOPSIS
  Runs every verification gate: Node build + typecheck + tests, backend unit/contract/architecture tests,
  integration tests against the real MySQL/Redis (skipped by the tests themselves when unreachable),
  Maven lockfile validation, and optionally the end-to-end smoke test against a running stack (-Smoke).
  .env is loaded into this process only; values are never printed.
#>
[CmdletBinding()]
param(
    [switch]$Smoke
)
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

Invoke-Gate 'node: build' { npm run build }
Invoke-Gate 'node: typecheck' { npm run typecheck }
Invoke-Gate 'node: tests' { npm test }
Invoke-Gate 'backend: verify (unit, contract, architecture, integration, lockfile)' {
    Push-Location backend
    try { .\mvnw.cmd -B verify } finally { Pop-Location }
}
if ($Smoke) {
    Invoke-Gate 'smoke: end-to-end against running stack' { node scripts/smoke-test.mjs }
}

$gates | Format-Table -AutoSize | Out-String | Write-Host
if ($gates.Result -contains 'FAIL') { exit 1 }
