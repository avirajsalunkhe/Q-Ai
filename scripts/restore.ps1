<#
.SYNOPSIS
  Restores a Q-AI backup made by scripts\backup.ps1 into the live database "qai" (and the data folders/volumes).
.DESCRIPTION
  1. Verifies the SHA-256 of every file in the backup's manifest.json (refuses a corrupt backup).
  2. Refuses without -Force. Refuses while the compose backend container runs; warns when something listens on the
     host backend port (SERVER_PORT) - stop the host backend and workers first (scripts\stop.ps1).
  3. Takes a safety dump of the current "qai" into <BackupRoot>\pre-restore-<stamp>\ (skip with -NoSafetyDump).
  4. Drops and recreates "qai", loads the dump, checks the Flyway version and per-table row counts against the
     manifest. User grants on qai.* are kept by MySQL across DROP/CREATE DATABASE.
  5. Restores the data archives: host folders are moved aside to <folder>.pre-restore-<stamp> first; container
     volumes are emptied and refilled.
  Bash twin: scripts/restore.sh.
.PARAMETER Path
  Backup folder to restore. Use -Latest for the newest backup under BackupRoot.
.PARAMETER Files
  auto (the mode recorded in the manifest), host, container or none (database only).
.EXAMPLE
  scripts\restore.ps1 -Path backups\qai-20261211-120000 -Force
#>
[CmdletBinding()]
param(
    [string]$Path,
    [switch]$Latest,
    [string]$BackupRoot,
    [ValidateSet('auto', 'host', 'container', 'none')]
    [string]$Files = 'auto',
    [switch]$Force,
    [switch]$NoSafetyDump
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib\backup-common.ps1')

if (-not $BackupRoot) { $BackupRoot = Get-DotEnv 'QAI_BACKUP_ROOT' 'backups' }
if (-not [System.IO.Path]::IsPathRooted($BackupRoot)) { $BackupRoot = Join-Path $script:QaiRoot $BackupRoot }
$BackupRoot = [System.IO.Path]::GetFullPath($BackupRoot)

if ($Latest) {
    $newest = Get-ChildItem -LiteralPath $BackupRoot -Directory -ErrorAction Stop |
        Where-Object { $_.Name -match $script:BackupNamePattern -and (Test-Path (Join-Path $_.FullName 'manifest.json')) } |
        Sort-Object Name -Descending | Select-Object -First 1
    if (-not $newest) { throw "No backups found in $BackupRoot" }
    $Path = $newest.FullName
}
if (-not $Path) { throw 'Give -Path <backup folder> or -Latest.' }
$dir = [System.IO.Path]::GetFullPath($Path)

$manifest = Test-ManifestHashes $dir
if ($manifest.verification -and -not $manifest.verification.ok) {
    Write-Warning 'This backup FAILED its restore check when it was taken (see manifest.json verification).'
}
Write-Host "Backup ${dir}: created $($manifest.createdAt), Flyway version $($manifest.database.flywayVersion), files mode $($manifest.filesMode)"

if (-not $Force) {
    throw "Restore REPLACES database '$($script:LiveDb)' and the data folders. Re-run with -Force to proceed."
}
if (Test-ComposeBackendRunning) {
    throw 'The compose backend is running. Stop it first: docker compose --profile app stop frontend backend ai-engine automation-engine'
}
$backendPort = [int](Get-DotEnv 'SERVER_PORT' '8080')
if (Get-NetTCPConnection -LocalPort $backendPort -State Listen -ErrorAction SilentlyContinue) {
    Write-Warning "Something listens on port $backendPort (host backend?). Stop the backend and workers (scripts\stop.ps1) - writes during the restore would be lost or inconsistent."
}

$container = Get-MysqlContainer
$stamp = (Get-Date).ToUniversalTime().ToString('yyyyMMdd-HHmmss')
$live = $script:LiveDb

if (-not $NoSafetyDump) {
    $safetyDir = Join-Path $BackupRoot "pre-restore-$stamp"
    New-Item -ItemType Directory -Force -Path $safetyDir | Out-Null
    Export-Dump $container $live (Join-Path $safetyDir 'qai.sql.gz')
    Write-Host "Safety dump of the current database: $safetyDir\qai.sql.gz"
}

Write-Host "Restoring database '$live'..."
Invoke-MysqlQuery $container "DROP DATABASE IF EXISTS ``$live``" | Out-Null
Invoke-MysqlQuery $container "CREATE DATABASE ``$live`` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci" | Out-Null
Import-Dump $container (Join-Path $dir $manifest.database.dump) $live

$restoredFlyway = Get-FlywayVersion $container $live
if ("$restoredFlyway" -ne "$($manifest.database.flywayVersion)") {
    throw "Flyway version after restore is $restoredFlyway, manifest says $($manifest.database.flywayVersion)."
}
if ($manifest.tableRowCounts) {
    $counts = Get-TableRowCounts $container $live
    $expected = $manifest.tableRowCounts.PSObject.Properties
    $bad = @($expected | Where-Object { -not $counts.Contains($_.Name) -or $counts[$_.Name] -ne [long]$_.Value })
    if ($bad.Count -gt 0 -or $counts.Count -ne @($expected).Count) {
        throw "Row counts after restore differ from the manifest for: $(($bad | ForEach-Object Name) -join ', ')"
    }
    Write-Host "Database restored: $($counts.Count) tables, row counts match the manifest, Flyway version $restoredFlyway."
}
else {
    Write-Warning 'Manifest has no row counts (backup was not verified); only the Flyway version was checked.'
}

if ($Files -eq 'auto') { $Files = $manifest.filesMode }
if (-not $Files) { $Files = 'none' }
foreach ($archive in @($manifest.archives)) {
    if ($Files -eq 'none' -or -not $archive) { break }
    $file = Join-Path $dir $archive.path
    if ($Files -eq 'host') {
        $folders = Get-HostDataFolders
        if (-not $folders.Contains($archive.kind)) {
            Write-Warning "No host folder configured for '$($archive.kind)'; skipped."
            continue
        }
        $target = $folders[$archive.kind]
        if (Test-Path -LiteralPath $target) {
            Move-Item -LiteralPath $target -Destination "$target.pre-restore-$stamp"
            Write-Host "Moved existing $target to $target.pre-restore-$stamp"
        }
        New-Item -ItemType Directory -Force -Path $target | Out-Null
        & (Get-TarExe) -xzf $file -C $target
        Assert-Native "extract $($archive.kind)"
        Write-Host "Restored $($archive.kind) into $target"
    }
    else {
        $volumes = Get-ContainerVolumes
        if (-not $volumes.Contains($archive.kind)) {
            Write-Warning "Archive '$($archive.kind)' is not a container volume; use -Files host."
            continue
        }
        $volume = $volumes[$archive.kind]
        if (-not (Test-DockerVolume $volume)) {
            docker volume create --label "com.docker.compose.project=$(Get-ComposeProject)" --label "com.docker.compose.volume=$($archive.kind)" $volume | Out-Null
            Assert-Native "create volume $volume"
        }
        $image = Get-HelperImage $container
        $filesDir = Split-Path -Parent $file
        $name = Split-Path -Leaf $file
        docker run --rm --entrypoint sh -v "${volume}:/dst" -v "${filesDir}:/backup:ro" $image `
            -c "find /dst -mindepth 1 -delete && tar -xzf /backup/$name --numeric-owner -C /dst"
        Assert-Native "restore volume $volume"
        Write-Host "Restored volume $volume"
    }
}
Write-Host 'RESTORE COMPLETE. Start the stack again (scripts\start.ps1 or docker compose --profile app up -d).'
