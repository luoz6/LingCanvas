#requires -Version 7.2
# Run after the schema migrations and topic initialization.
param([string] $EnvFile = "$PSScriptRoot/../../deploy/ai/.env", [string] $ProjectName)
$ErrorActionPreference = 'Stop'
$deploy = (Resolve-Path "$PSScriptRoot/../../deploy/ai").Path
$path = (Resolve-Path -LiteralPath $EnvFile).Path
$compose = @('compose', '--env-file', $path, '-f', "$deploy/compose.yaml")
if ($ProjectName) {
    if ($ProjectName -eq 'lingcanvas-ai-v0') { throw 'Use a separate release project.' }
    $compose += @('-p', $ProjectName, '-f', "$deploy/compose.production.yaml")
}
$compose += @('--profile', 'cdc')
$config = docker @compose config --format json | ConvertFrom-Json
if ($LASTEXITCODE -or !$config.services.canal) { throw 'Invalid Canal Compose configuration.' }
if ($ProjectName -and $config.volumes.'mysql-data'.name -eq 'lingcanvas-ai-v0_mysql-data') {
    throw 'Use separate release volumes.'
}
$pw = $config.services.canal.environment.AI_CANAL_PASSWORD
if ($pw -cnotmatch '^[0-9A-Fa-f]{32}$') { throw 'Set AI_CANAL_PASSWORD to a dedicated random 32-character hex value.' }
$settings = 'SELECT @@log_bin,@@binlog_format,@@binlog_row_image;' |
    docker @compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -N -B -uroot'
if ($LASTEXITCODE -or $settings -notmatch '^1\s+ROW\s+FULL$') { throw 'Canal requires binlog ROW FULL.' }
@"
CREATE USER IF NOT EXISTS 'lc_catalog_cdc'@'%' IDENTIFIED BY '$pw';
GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'lc_catalog_cdc'@'%';
GRANT SELECT ON ai_campaign_db.ai_application TO 'lc_catalog_cdc'@'%';
GRANT SELECT ON ai_campaign_db.application_model TO 'lc_catalog_cdc'@'%';
GRANT SELECT ON ai_campaign_db.credit_package TO 'lc_catalog_cdc'@'%';
GRANT SELECT ON ai_creation_db.creation_template TO 'lc_catalog_cdc'@'%';
GRANT SELECT ON ai_creation_db.template_head TO 'lc_catalog_cdc'@'%';
"@ | docker @compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot' 2>$null
if ($LASTEXITCODE) { throw 'Unable to initialize the catalog replication user.' }
docker @compose up -d --no-deps canal
if ($LASTEXITCODE) { throw 'Canal startup failed.' }
$deadline = [DateTime]::UtcNow.AddSeconds(45)
do {
    $connected = "SELECT COUNT(*) FROM information_schema.processlist WHERE user='lc_catalog_cdc' AND command LIKE 'Binlog Dump%';" |
        docker @compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -N -B -uroot'
    if (!$LASTEXITCODE -and $connected -eq '1') {
        Write-Output 'Canal connected to MySQL binlog.'
        return
    }
    Start-Sleep -Seconds 1
} while ([DateTime]::UtcNow -lt $deadline)
throw 'No unique Canal binlog reader. Check credentials and logs/example/example.log in the canal container.'
