# Shared helpers for scripts\backup.ps1 and scripts\restore.ps1 (dot-sourced). Bash twin: scripts/lib/backup-common.sh.
# The MySQL root password is read from .env and handed to `docker exec` through the MYSQL_PWD environment variable
# only (`docker exec -e MYSQL_PWD` copies it from this process); it never appears on a command line or in output.

$script:QaiRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot) # scripts\lib -> repository root
$script:ComposeFile = Join-Path $script:QaiRoot 'docker-compose.yml'
$script:ScratchDb = 'qai_restore_check'
$script:LiveDb = 'qai'
$script:BackupNamePattern = '^qai-\d{8}-\d{6}$'

function Get-DotEnv([string]$name, [string]$default) {
    $envFile = Join-Path $script:QaiRoot '.env'
    if (Test-Path $envFile) {
        $line = Get-Content $envFile | Where-Object { $_ -match "^\s*$name=" } | Select-Object -Last 1
        if ($line) {
            $value = ($line -split '=', 2)[1].Trim()
            if ($value.Length -ge 2 -and (($value[0] -eq '"' -and $value[-1] -eq '"') -or ($value[0] -eq "'" -and $value[-1] -eq "'"))) {
                $value = $value.Substring(1, $value.Length - 2)
            }
            if ($value) { return $value }
        }
    }
    return $default
}

function Assert-Native([string]$what) {
    if ($LASTEXITCODE -ne 0) { throw "$what failed (exit code $LASTEXITCODE)" }
}

function Invoke-Compose {
    & docker compose -f $script:ComposeFile --project-directory $script:QaiRoot @args
}

function Get-MysqlContainer {
    $id = Invoke-Compose ps -q --status running mysql
    Assert-Native 'docker compose ps mysql'
    $id = "$id".Trim()
    if (-not $id) { throw 'The compose "mysql" service is not running (start it with scripts\start.ps1 -InfraOnly).' }
    return $id
}

function Test-ComposeBackendRunning {
    $id = Invoke-Compose --profile app ps -q --status running backend
    Assert-Native 'docker compose ps backend'
    return [bool]("$id".Trim())
}

function Test-ComposeBackendExists {
    $id = Invoke-Compose --profile app ps -a -q backend
    Assert-Native 'docker compose ps backend'
    return [bool]("$id".Trim())
}

# Runs a docker command with MYSQL_PWD present in this process only for the duration of the call.
function Invoke-WithMysqlPwd([scriptblock]$block) {
    $password = Get-DotEnv 'MYSQL_ROOT_PASSWORD' ''
    if (-not $password) { throw 'MYSQL_ROOT_PASSWORD is not set in .env' }
    $previous = $env:MYSQL_PWD
    $env:MYSQL_PWD = $password
    try { & $block }
    finally { $env:MYSQL_PWD = $previous }
}

# Executes SQL as root; returns the result rows (tab-separated, no header). SQL must not contain double quotes.
function Invoke-MysqlQuery([string]$container, [string]$sql, [string]$database = '') {
    $dbArgs = @()
    if ($database) { $dbArgs = @($database) }
    $rows = Invoke-WithMysqlPwd {
        docker exec -e MYSQL_PWD $container mysql -uroot --batch --skip-column-names --default-character-set=utf8mb4 -e $sql @dbArgs
    }
    Assert-Native "mysql query on $container"
    return @($rows | Where-Object { $_ -ne $null -and "$_" -ne '' })
}

function Assert-SafeIdentifier([string]$name) {
    if ($name -notmatch '^[A-Za-z0-9_$]+$') { throw "Unexpected identifier '$name'" }
}

function Get-TableRowCounts([string]$container, [string]$database) {
    Assert-SafeIdentifier $database
    $tables = Invoke-MysqlQuery $container ("SELECT table_name FROM information_schema.tables WHERE table_schema='$database' " +
        "AND table_type='BASE TABLE' ORDER BY table_name")
    $counts = [ordered]@{}
    if ($tables.Count -eq 0) { return $counts }
    foreach ($t in $tables) { Assert-SafeIdentifier $t }
    $sql = ($tables | ForEach-Object { "SELECT '$_', COUNT(*) FROM ``$database``.``$_``" }) -join ' UNION ALL '
    foreach ($row in (Invoke-MysqlQuery $container $sql)) {
        $parts = "$row" -split "`t"
        $counts[$parts[0]] = [long]$parts[1]
    }
    return $counts
}

# Latest successfully applied Flyway version (installed_rank order: MAX(version) would compare strings, '9' > '15').
function Get-FlywayVersion([string]$container, [string]$database) {
    Assert-SafeIdentifier $database
    $rows = @(Invoke-MysqlQuery $container ("SELECT version FROM ``$database``.flyway_schema_history WHERE success=1 " +
        "AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1"))
    if ($rows.Count -eq 0) { return $null }
    return "$($rows[0])"
}

function Get-FileSha256([string]$path) {
    return (Get-FileHash -Algorithm SHA256 -LiteralPath $path).Hash.ToLowerInvariant()
}

function Read-Manifest([string]$backupDir) {
    $path = Join-Path $backupDir 'manifest.json'
    if (-not (Test-Path $path)) { throw "No manifest.json in $backupDir" }
    return Get-Content -Raw -LiteralPath $path | ConvertFrom-Json
}

function Write-Manifest([string]$backupDir, $manifest) {
    $json = $manifest | ConvertTo-Json -Depth 8
    [System.IO.File]::WriteAllText((Join-Path $backupDir 'manifest.json'), $json, (New-Object System.Text.UTF8Encoding $false))
}

# Recomputes every file hash listed in the manifest; throws on a missing or modified file.
function Test-ManifestHashes([string]$backupDir) {
    $manifest = Read-Manifest $backupDir
    foreach ($entry in $manifest.files) {
        $file = Join-Path $backupDir $entry.path
        if (-not (Test-Path -LiteralPath $file)) { throw "Backup file missing: $($entry.path)" }
        $actual = Get-FileSha256 $file
        if ($actual -ne $entry.sha256) { throw "SHA-256 mismatch for $($entry.path) (backup is corrupt or was modified)" }
    }
    # Every archive must be one of the hashed files: an archive without a hash (or without a file) is never trusted.
    $hashed = @($manifest.files | ForEach-Object { $_.path })
    foreach ($archive in @($manifest.archives)) {
        if ($archive -and $hashed -notcontains $archive.path) {
            throw "Archive $($archive.path) is listed in the manifest but has no file entry with a SHA-256 (incomplete backup)"
        }
    }
    Write-Host "Manifest OK: $(@($manifest.files).Count) file(s), SHA-256 verified."
    return $manifest
}

# Loads a gzipped dump from the backup folder into $database (which must exist) inside the MySQL container.
function Import-Dump([string]$container, [string]$dumpFile, [string]$database) {
    Assert-SafeIdentifier $database
    $tmp = "/tmp/qai-import-$([guid]::NewGuid().ToString('N')).sql.gz"
    docker cp $dumpFile "${container}:$tmp" | Out-Null
    Assert-Native 'docker cp (dump into container)'
    try {
        Invoke-WithMysqlPwd {
            docker exec -e MYSQL_PWD $container sh -c "gunzip -c $tmp | mysql -uroot --default-character-set=utf8mb4 $database"
        }
        Assert-Native "import into $database"
    }
    finally {
        docker exec $container rm -f $tmp | Out-Null
    }
}

function Get-TarExe {
    $system = Join-Path $env:SystemRoot 'System32\tar.exe'
    if (Test-Path $system) { return $system }
    return 'tar'
}

# Resolves a path from .env the way the backend does (relative paths resolve from backend/).
function Resolve-BackendPath([string]$value) {
    if ([System.IO.Path]::IsPathRooted($value)) { return [System.IO.Path]::GetFullPath($value) }
    return [System.IO.Path]::GetFullPath((Join-Path (Join-Path $script:QaiRoot 'backend') $value))
}

# Host-run data folders to archive: kind -> absolute path. Repositories/git default like application.yml.
function Get-HostDataFolders {
    $storage = Resolve-BackendPath (Get-DotEnv 'QAI_STORAGE_ROOT' '../workspace/storage')
    $folders = [ordered]@{ storage = $storage }
    # Unset: application.yml default ../workspace/projects. Set but blank: repositories live under the storage root.
    $reposKeySet = [bool](Get-Content (Join-Path $script:QaiRoot '.env') -ErrorAction SilentlyContinue |
            Where-Object { $_ -match '^\s*QAI_REPOSITORIES_ROOT=' })
    $repos = Get-DotEnv 'QAI_REPOSITORIES_ROOT' $(if ($reposKeySet) { '' } else { '../workspace/projects' })
    if ($repos) { $folders['repositories'] = Resolve-BackendPath $repos }
    $folders['git'] = Resolve-BackendPath (Get-DotEnv 'QAI_GIT_EXPORT_ROOT' '../workspace/git')
    return $folders
}

# Container-run named volumes to archive: kind -> volume name (compose project "qai").
# Compose project name: COMPOSE_PROJECT_NAME overrides the file's "name: qai", as it does for docker compose itself.
function Get-ComposeProject {
    if ($env:COMPOSE_PROJECT_NAME) { return $env:COMPOSE_PROJECT_NAME }
    return 'qai'
}

function Get-ContainerVolumes {
    $p = Get-ComposeProject
    return [ordered]@{ 'storage-data' = "${p}_storage-data"; 'workspace-data' = "${p}_workspace-data" }
}

function Test-DockerVolume([string]$name) {
    $all = docker volume ls -q
    Assert-Native 'docker volume ls'
    return @($all) -contains $name
}

function Get-HelperImage([string]$container) {
    # The MySQL image is already present and ships tar + gzip, so no extra image is pulled.
    $image = docker inspect -f '{{.Config.Image}}' $container
    Assert-Native 'docker inspect'
    return "$image".Trim()
}

# Consistent logical dump of $database (InnoDB snapshot via --single-transaction), gzipped, copied to $destFile.
function Export-Dump([string]$container, [string]$database, [string]$destFile) {
    Assert-SafeIdentifier $database
    $tmp = "/tmp/qai-dump-$([guid]::NewGuid().ToString('N')).sql"
    try {
        Invoke-WithMysqlPwd {
            docker exec -e MYSQL_PWD $container mysqldump -uroot --single-transaction --routines --triggers --hex-blob `
                --set-gtid-purged=OFF --no-tablespaces --default-character-set=utf8mb4 "--result-file=$tmp" $database
        }
        Assert-Native "mysqldump of $database"
        docker exec $container gzip -f $tmp
        Assert-Native 'gzip dump'
        docker cp "${container}:$tmp.gz" $destFile | Out-Null
        Assert-Native 'docker cp (dump out of container)'
    }
    finally {
        docker exec $container rm -f $tmp "$tmp.gz" | Out-Null
    }
}

# Off-host copy of a verified backup to S3-compatible storage (QAI_BACKUP_S3_URI = s3://bucket/prefix), using the
# official AWS CLI image so nothing is installed on the host. Credentials travel only as environment variables.
$script:AwsCliImage = 'amazon/aws-cli:2.43.7'
# Process environment first (cron, CI), then .env.
function Get-Setting([string]$name, [string]$default) {
    $value = [Environment]::GetEnvironmentVariable($name)
    if ($value) { return $value }
    return (Get-DotEnv $name $default)
}
function Copy-BackupOffsite([string]$dir) {
    $uri = Get-Setting 'QAI_BACKUP_S3_URI' ''
    if (-not $uri) { return }
    if ($uri -notmatch '^s3://[a-z0-9][a-z0-9.\-]{1,61}[a-z0-9](/[A-Za-z0-9._/\-]*)?$') { throw "QAI_BACKUP_S3_URI must look like s3://bucket/prefix" }
    $target = $uri.TrimEnd('/') + '/' + (Split-Path $dir -Leaf) + '/'
    $endpoint = Get-Setting 'QAI_BACKUP_S3_ENDPOINT' (Get-Setting 'QAI_S3_ENDPOINT' '')
    $network = Get-Setting 'QAI_BACKUP_S3_NETWORK' ''
    $saved = @{}
    $vars = [ordered]@{
        AWS_ACCESS_KEY_ID                = Get-Setting 'QAI_BACKUP_S3_ACCESS_KEY_ID' (Get-Setting 'QAI_S3_ACCESS_KEY_ID' '')
        AWS_SECRET_ACCESS_KEY            = Get-Setting 'QAI_BACKUP_S3_SECRET_ACCESS_KEY' (Get-Setting 'QAI_S3_SECRET_ACCESS_KEY' '')
        AWS_DEFAULT_REGION               = Get-Setting 'QAI_S3_REGION' 'us-east-1'
        AWS_REQUEST_CHECKSUM_CALCULATION = 'when_required'
        AWS_RESPONSE_CHECKSUM_VALIDATION = 'when_required'
    }
    $dockerArgs = @('run', '--rm', '-v', "${dir}:/backup:ro")
    if ($network) { $dockerArgs += @('--network', $network) }
    foreach ($k in $vars.Keys) {
        $saved[$k] = [Environment]::GetEnvironmentVariable($k)
        if ($vars[$k]) { [Environment]::SetEnvironmentVariable($k, $vars[$k]); $dockerArgs += @('-e', $k) }
    }
    $dockerArgs += @($script:AwsCliImage, 's3', 'cp', '/backup', $target, '--recursive', '--only-show-errors')
    if ($endpoint) { $dockerArgs += @('--endpoint-url', $endpoint) }
    try {
        & docker @dockerArgs
        Assert-Native "off-host copy to $target"
        Write-Host "Off-host copy: $target"
    }
    finally {
        foreach ($k in $saved.Keys) { [Environment]::SetEnvironmentVariable($k, $saved[$k]) }
    }
}
