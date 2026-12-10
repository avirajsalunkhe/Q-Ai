<#
.SYNOPSIS
  One-time local setup on Windows: checks prerequisites, creates .env with random secrets (never overwrites an
  existing .env), installs Node dependencies from the lock file, installs Chromium for Playwright and pre-fetches
  Maven dependencies.
#>
[CmdletBinding()]
param(
    [switch]$SkipBrowsers
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

function Assert-Command([string]$name, [string]$hint) {
    if (-not (Get-Command $name -ErrorAction SilentlyContinue)) {
        throw "Missing prerequisite '$name'. $hint"
    }
}

function New-Secret([int]$bytes = 32) {
    $buffer = New-Object byte[] $bytes
    [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($buffer)
    # URL-safe characters only, so the value works in .env, URLs and shell arguments.
    return ([Convert]::ToBase64String($buffer)).TrimEnd('=').Replace('+', '-').Replace('/', '_')
}

Assert-Command node   'Install Node.js 24+ (https://nodejs.org).'
Assert-Command npm    'npm ships with Node.js.'
Assert-Command java   'Install a JDK 21 (e.g. Eclipse Temurin) and set JAVA_HOME.'
Assert-Command docker 'Install Docker Desktop and start it.'

# java -version writes to stderr; read it through cmd so PowerShell 5.1 does not treat it as an error record.
$javaVersion = (cmd /c 'java -version 2>&1' | Select-Object -First 1)
Write-Host "java: $javaVersion"
if ($javaVersion -notmatch 'version "21[".]') {
    Write-Warning 'The backend is built and tested on Java 21. Point JAVA_HOME (and PATH) at a JDK 21.'
}
Write-Host "node: $(node --version)"
docker info --format '{{.ServerVersion}}' | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'Docker is installed but the engine is not running. Start Docker Desktop.' }

if (Test-Path .env) {
    Write-Host '.env exists: left unchanged.'
} else {
    $content = Get-Content .env.example -Raw
    $content = $content -replace '(?m)^MYSQL_ROOT_PASSWORD=$', "MYSQL_ROOT_PASSWORD=$(New-Secret)"
    $content = $content -replace '(?m)^QAI_DB_PASSWORD=$', "QAI_DB_PASSWORD=$(New-Secret)"
    $content = $content -replace '(?m)^QAI_REDIS_PASSWORD=$', "QAI_REDIS_PASSWORD=$(New-Secret)"
    $content = $content -replace '(?m)^QAI_INTERNAL_TOKEN=$', "QAI_INTERNAL_TOKEN=$(New-Secret 48)"
    [IO.File]::WriteAllText((Join-Path $root '.env'), $content, (New-Object Text.UTF8Encoding $false))
    Write-Host '.env created with random secrets.'
}

New-Item -ItemType Directory -Force workspace/storage | Out-Null

npm ci --no-audit --no-fund
if ($LASTEXITCODE -ne 0) { throw 'npm ci failed' }
npm run build -w @qai/contracts -w @qai/worker-runtime
if ($LASTEXITCODE -ne 0) { throw 'contract/runtime build failed' }

if (-not $SkipBrowsers) {
    npm run browsers:install -w @qai/automation-engine
    if ($LASTEXITCODE -ne 0) { throw 'Playwright Chromium install failed' }
}

Push-Location backend
try {
    .\mvnw.cmd -B -q dependency:go-offline
    if ($LASTEXITCODE -ne 0) { throw 'Maven dependency download failed' }
} finally {
    Pop-Location
}

Write-Host 'Setup complete. Next: scripts\start.ps1'
