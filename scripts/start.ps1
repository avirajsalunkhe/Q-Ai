<#
.SYNOPSIS
  Starts the local stack.
  Default: MySQL + Redis in Docker, then backend (dev profile) and both workers as host processes.
  Logs go to logs\<name>.log; process ids to logs\<name>.pid (used by stop.ps1).
  -InfraOnly: only MySQL + Redis.   -Containers: everything in Docker (compose profile "app").
#>
[CmdletBinding()]
param(
    [switch]$InfraOnly,
    [switch]$Containers,
    [int]$TimeoutSeconds = 180
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root
if (-not (Test-Path .env)) { throw '.env missing. Run scripts\setup.ps1 first.' }

function Get-DotEnv([string]$name, [string]$default) {
    $line = Get-Content .env | Where-Object { $_ -match "^\s*$name=" } | Select-Object -First 1
    if ($line) {
        $value = ($line -split '=', 2)[1].Trim()
        if ($value) { return $value }
    }
    return $default
}
$backendPort = [int](Get-DotEnv 'SERVER_PORT' '8080')

function Wait-Http([string]$url, [int]$timeoutSeconds) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        try {
            $r = Invoke-WebRequest $url -UseBasicParsing -TimeoutSec 3
            if ($r.StatusCode -eq 200) { return }
        } catch [System.Net.WebException] {
            Write-Verbose "waiting for ${url}: $($_.Exception.Message)"
        }
        Start-Sleep -Seconds 2
    }
    throw "Timed out waiting for $url"
}

if ($Containers) {
    docker compose --profile app up -d --build --wait --wait-timeout $TimeoutSeconds
    if ($LASTEXITCODE -ne 0) { throw 'docker compose up failed' }
    Write-Host "Stack running. UI: http://localhost:$((Select-String .env -Pattern '^QAI_FRONTEND_HOST_PORT=(\d+)').Matches.Groups[1].Value)"
    return
}

docker compose up -d --wait --wait-timeout $TimeoutSeconds mysql redis
if ($LASTEXITCODE -ne 0) { throw 'MySQL/Redis failed to become healthy' }
Write-Host 'MySQL and Redis are healthy.'
if ($InfraOnly) { return }

New-Item -ItemType Directory -Force logs | Out-Null
npm run build -w @qai/contracts -w @qai/worker-runtime -w @qai/ai-engine -w @qai/automation-engine | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'Worker build failed' }

function Start-Logged([string]$name, [string]$file, [string]$arguments, [string]$workDir) {
    $log = Join-Path $root "logs\$name.log"
    $p = Start-Process -FilePath $file -ArgumentList $arguments -WorkingDirectory $workDir -WindowStyle Hidden `
        -RedirectStandardOutput $log -RedirectStandardError "$log.err" -PassThru
    Set-Content -Path (Join-Path $root "logs\$name.pid") -Value $p.Id -Encoding ascii
    Write-Host "$name started (pid $($p.Id), log logs\$name.log)"
}

# Fail fast instead of mistaking another application on the port for the backend.
foreach ($port in $backendPort, 8091, 8092) {
    if (Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue) {
        throw "Port $port is already in use. Stop that process, or set SERVER_PORT and QAI_BACKEND_URL in .env."
    }
}

# No -q: maven-lockfile 5.19.2 cannot verify its own checksum in quiet mode (validation fails).
Start-Logged 'backend' (Join-Path $root 'backend\mvnw.cmd') '-B spring-boot:run' (Join-Path $root 'backend')
Wait-Http "http://localhost:$backendPort/actuator/health/readiness" $TimeoutSeconds
Write-Host "Backend ready on http://localhost:$backendPort"

Start-Logged 'ai-engine' 'node' '--env-file=../.env dist/main.js' (Join-Path $root 'ai-engine')
Start-Logged 'automation-engine' 'node' '--env-file=../.env dist/main.js' (Join-Path $root 'automation-engine')
Wait-Http 'http://localhost:8091/health/ready' 60
Wait-Http 'http://localhost:8092/health/ready' 60
Write-Host 'Workers ready. Frontend dev server: npm run dev -w @qai/frontend (http://localhost:5173)'
