<#
.SYNOPSIS
  Stops host processes started by start.ps1 (by recorded pid, including child processes) and the Docker stack.
  Data volumes are kept; pass -RemoveVolumes to delete local MySQL/Redis/storage data.
#>
[CmdletBinding()]
param(
    [switch]$RemoveVolumes
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

function Stop-Tree([int]$processId) {
    Get-CimInstance Win32_Process -Filter "ParentProcessId = $processId" | ForEach-Object { Stop-Tree $_.ProcessId }
    $p = Get-Process -Id $processId -ErrorAction SilentlyContinue
    if ($p) { Stop-Process -Id $processId -Force -Confirm:$false }
}

foreach ($pidFile in Get-ChildItem logs -Filter *.pid -ErrorAction SilentlyContinue) {
    $processId = [int](Get-Content $pidFile.FullName -Raw)
    Stop-Tree $processId
    Remove-Item $pidFile.FullName -Confirm:$false
    Write-Host "Stopped $($pidFile.BaseName) (pid $processId)"
}

if ($RemoveVolumes) {
    docker compose --profile app down --volumes
} else {
    docker compose --profile app down
}
if ($LASTEXITCODE -ne 0) { throw 'docker compose down failed' }
