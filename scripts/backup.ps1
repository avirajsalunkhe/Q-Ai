<#
.SYNOPSIS
  Backs up Q-AI (MySQL database "qai" + storage/repository files) and proves the backup restores.
.DESCRIPTION
  Creates <BackupRoot>\qai-<yyyyMMdd-HHmmss>\ (UTC) containing:
    qai.sql.gz      mysqldump --single-transaction --routines --triggers of "qai", taken via docker exec on the
                    compose "mysql" container (root password from .env, passed only through MYSQL_PWD)
    files\*.tar.gz  data folders: host run = QAI_STORAGE_ROOT / QAI_REPOSITORIES_ROOT / QAI_GIT_EXPORT_ROOT;
                    container run = volumes storage-data and workspace-data (temporary trees excluded)
    manifest.json   SHA-256 of every file, Flyway schema version, verification result and per-table row counts
  Then (unless -SkipVerify) restores the dump into the scratch database qai_restore_check, compares per-table row
  counts with the live "qai" database, drops the scratch database, and keeps only the newest -Keep backups.
  With QAI_BACKUP_S3_URI set, a verified backup is also copied off-host to S3-compatible storage (docs/OPERATIONS.md).
  Bash twin: scripts/backup.sh.
.PARAMETER BackupRoot
  Folder holding the backups. Default: QAI_BACKUP_ROOT from .env, else .\backups (gitignored).
.PARAMETER Keep
  Retention: number of newest backups kept after a successful run. Default: QAI_BACKUP_KEEP from .env, else 7.
  0 disables pruning.
.PARAMETER Files
  auto (container volumes when a compose backend container exists, else host folders), host, container or none.
.PARAMETER Verify
  Only verify an existing backup (-Path, default: the newest one) instead of creating a new one.
.PARAMETER SkipVerify
  Create the backup without the restore check (not recommended).
.EXAMPLE
  scripts\backup.ps1
.EXAMPLE
  scripts\backup.ps1 -Verify -Path backups\qai-20261211-120000
#>
[CmdletBinding()]
param(
    [string]$BackupRoot,
    [int]$Keep = -1,
    [ValidateSet('auto', 'host', 'container', 'none')]
    [string]$Files = 'auto',
    [switch]$Verify,
    [string]$Path,
    [switch]$SkipVerify
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib\backup-common.ps1')

if (-not $BackupRoot) { $BackupRoot = Get-DotEnv 'QAI_BACKUP_ROOT' 'backups' }
if (-not [System.IO.Path]::IsPathRooted($BackupRoot)) { $BackupRoot = Join-Path $script:QaiRoot $BackupRoot }
$BackupRoot = [System.IO.Path]::GetFullPath($BackupRoot)
if ($Keep -lt 0) { $Keep = [int](Get-DotEnv 'QAI_BACKUP_KEEP' '7') }

function Get-BackupDirs {
    if (-not (Test-Path $BackupRoot)) { return @() }
    return @(Get-ChildItem -LiteralPath $BackupRoot -Directory |
            Where-Object { $_.Name -match $script:BackupNamePattern -and (Test-Path (Join-Path $_.FullName 'manifest.json')) } |
            Sort-Object Name -Descending)
}

# Restores the dump into qai_restore_check, compares row counts with the live database, always drops the scratch DB.
function Invoke-Verification([string]$dir) {
    Write-Host "Verifying $dir"
    $manifest = Test-ManifestHashes $dir
    $container = Get-MysqlContainer
    $scratch = $script:ScratchDb
    Invoke-MysqlQuery $container "DROP DATABASE IF EXISTS ``$scratch``" | Out-Null
    Invoke-MysqlQuery $container "CREATE DATABASE ``$scratch`` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci" | Out-Null
    try {
        $started = Get-Date
        Import-Dump $container (Join-Path $dir $manifest.database.dump) $scratch
        Write-Host ("Dump restored into {0} in {1:N1}s" -f $scratch, ((Get-Date) - $started).TotalSeconds)
        $restored = Get-TableRowCounts $container $scratch
        $live = Get-TableRowCounts $container $script:LiveDb
        $restoredFlyway = Get-FlywayVersion $container $scratch
    }
    finally {
        Invoke-MysqlQuery $container "DROP DATABASE IF EXISTS ``$scratch``" | Out-Null
        Write-Host "Scratch database $scratch dropped."
    }

    $mismatches = @()
    $names = @($restored.Keys) + @($live.Keys) | Sort-Object -Unique
    foreach ($t in $names) {
        $b = if ($restored.Contains($t)) { $restored[$t] } else { $null }
        $l = if ($live.Contains($t)) { $live[$t] } else { $null }
        if ($b -ne $l) { $mismatches += [ordered]@{ table = $t; backup = $b; live = $l } }
    }
    $totalRows = ($restored.Values | Measure-Object -Sum).Sum
    if ($null -eq $totalRows) { $totalRows = 0 }
    $flywayOk = ("$restoredFlyway" -eq "$($manifest.database.flywayVersion)")
    $ok = ($mismatches.Count -eq 0) -and $flywayOk -and ($restored.Count -gt 0)

    Write-Host ("Row counts: {0} tables, {1} rows in backup, {2} table(s) differ from live '{3}'." -f `
            $restored.Count, $totalRows, $mismatches.Count, $script:LiveDb)
    foreach ($m in $mismatches) { Write-Warning ("  {0}: backup={1} live={2}" -f $m.table, $m.backup, $m.live) }
    if ($mismatches.Count -gt 0) {
        Write-Warning 'Differences can come from writes after the dump; verify again with the backend and workers stopped.'
    }
    if (-not $flywayOk) { Write-Warning "Flyway version in restored copy ($restoredFlyway) differs from manifest ($($manifest.database.flywayVersion))." }

    $manifest | Add-Member -Force -NotePropertyName verification -NotePropertyValue ([ordered]@{
            verifiedAt          = (Get-Date).ToUniversalTime().ToString('o')
            ok                  = $ok
            scratchDatabase     = $scratch
            tables              = $restored.Count
            totalRows           = $totalRows
            restoredFlyway      = $restoredFlyway
            mismatchesVsLive    = $mismatches
        })
    $manifest | Add-Member -Force -NotePropertyName tableRowCounts -NotePropertyValue $restored
    Write-Manifest $dir $manifest
    return $ok
}

function Remove-OldBackups {
    if ($Keep -le 0) { return }
    $old = Get-BackupDirs | Select-Object -Skip $Keep
    foreach ($d in $old) {
        Remove-Item -LiteralPath $d.FullName -Recurse -Force
        Write-Host "Retention: removed $($d.Name) (keeping newest $Keep)"
    }
}

if ($Verify) {
    if (-not $Path) {
        $latest = Get-BackupDirs | Select-Object -First 1
        if (-not $latest) { throw "No backups found in $BackupRoot" }
        $Path = $latest.FullName
    }
    $ok = Invoke-Verification ([System.IO.Path]::GetFullPath($Path))
    if (-not $ok) { Write-Host 'VERIFICATION FAILED'; exit 2 }
    Write-Host 'VERIFICATION PASSED'
    exit 0
}

# ---- Create a backup --------------------------------------------------------------------------------------------
$container = Get-MysqlContainer
$stamp = (Get-Date).ToUniversalTime().ToString('yyyyMMdd-HHmmss')
$dir = Join-Path $BackupRoot "qai-$stamp"
if (Test-Path $dir) { throw "$dir already exists" }
New-Item -ItemType Directory -Force -Path (Join-Path $dir 'files') | Out-Null
$started = Get-Date
try {
    $flyway = Get-FlywayVersion $container $script:LiveDb
    Write-Host "Backing up database '$($script:LiveDb)' (Flyway version $flyway) to $dir"
    Export-Dump $container $script:LiveDb (Join-Path $dir 'qai.sql.gz')

    if ($Files -eq 'auto') { $Files = if (Test-ComposeBackendExists) { 'container' } else { 'host' } }
    $archives = @()
    $filesDir = Join-Path $dir 'files'
    if ($Files -eq 'host') {
        $tar = Get-TarExe
        $folders = Get-HostDataFolders
        foreach ($kind in $folders.Keys) {
            $src = $folders[$kind]
            if (-not (Test-Path -LiteralPath $src)) { Write-Host "Skipping $kind (folder does not exist)"; continue }
            & $tar -czf (Join-Path $filesDir "$kind.tar.gz") -C $src .
            Assert-Native "tar $kind"
            $archives += [ordered]@{ kind = $kind; path = "files/$kind.tar.gz" }
            Write-Host "Archived $kind folder"
        }
    }
    elseif ($Files -eq 'container') {
        $image = Get-HelperImage $container
        $volumes = Get-ContainerVolumes
        foreach ($kind in $volumes.Keys) {
            $volume = $volumes[$kind]
            if (-not (Test-DockerVolume $volume)) { Write-Host "Skipping $kind (volume $volume does not exist)"; continue }
            $exclude = @()
            if ($kind -eq 'workspace-data') { $exclude = @('--exclude=./temporary') }
            docker run --rm --entrypoint tar -v "${volume}:/src:ro" -v "${filesDir}:/backup" $image `
                -czf "/backup/$kind.tar.gz" --numeric-owner @exclude -C /src .
            Assert-Native "tar volume $volume"
            # The helper writes through a bind mount resolved by the Docker engine; never record an absent archive.
            $written = Join-Path $filesDir "$kind.tar.gz"
            if (-not (Test-Path -LiteralPath $written) -or (Get-Item -LiteralPath $written).Length -eq 0) {
                throw "Archive of volume $volume was not written to $filesDir (the backup root must be visible to the Docker engine)"
            }
            $archives += [ordered]@{ kind = $kind; path = "files/$kind.tar.gz" }
            Write-Host "Archived volume $volume"
        }
    }

    $fileEntries = @(Get-ChildItem -LiteralPath $dir -Recurse -File | Where-Object { $_.Name -ne 'manifest.json' } |
            Sort-Object FullName | ForEach-Object {
                [ordered]@{
                    path   = $_.FullName.Substring($dir.Length + 1).Replace('\', '/')
                    bytes  = $_.Length
                    sha256 = Get-FileSha256 $_.FullName
                }
            })
    $manifest = [ordered]@{
        format    = 1
        createdAt = (Get-Date).ToUniversalTime().ToString('o')
        database  = [ordered]@{
            name          = $script:LiveDb
            dump          = 'qai.sql.gz'
            flywayVersion = $flyway
            mysqlImage    = Get-HelperImage $container
        }
        filesMode = $Files
        archives  = $archives
        files     = $fileEntries
    }
    Write-Manifest $dir $manifest
}
catch {
    Remove-Item -LiteralPath $dir -Recurse -Force -ErrorAction SilentlyContinue
    throw
}
$size = (Get-ChildItem -LiteralPath $dir -Recurse -File | Measure-Object Length -Sum).Sum
Write-Host ("Backup written: {0} ({1} files, {2:N1} MB, {3:N1}s)" -f $dir, ($fileEntries.Count + 1), ($size / 1MB), ((Get-Date) - $started).TotalSeconds)

if ($SkipVerify) {
    Write-Warning 'Verification skipped: run scripts\backup.ps1 -Verify before relying on this backup.'
}
else {
    $ok = Invoke-Verification $dir
    if (-not $ok) { Write-Host 'VERIFICATION FAILED: backup kept, retention not applied.'; exit 2 }
    Write-Host 'VERIFICATION PASSED'
    Copy-BackupOffsite $dir
}
Remove-OldBackups
