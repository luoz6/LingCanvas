#requires -Version 7.2
$ErrorActionPreference = 'Stop'
$project = Join-Path $PSScriptRoot '../../deploy/ai'
$envFile = Join-Path $project '.env'
foreach ($key in @('AI_DB_PASSWORD','AI_INTERNAL_KEY','AI_OBJECT_ACCESS_KEY','AI_OBJECT_SECRET_KEY','AUTH','CAMPAIGN','ORDER','PAY','CREATION')) {
    $name = if ($key.StartsWith('AI_')) { $key } else { "AI_${key}_PASSWORD" }
    if (!(Test-Path -LiteralPath $envFile) -or !(Select-String -LiteralPath $envFile -Pattern "^$name=" -Quiet)) {
        $password = if ($key -eq 'AI_OBJECT_ACCESS_KEY') { 'lingcanvas-local' } else {
            [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
        }
        Add-Content -LiteralPath $envFile -Value "$name=$password" -Encoding ascii
    }
}
Push-Location $project
try {
    docker compose run --rm --no-deps --user 0 --entrypoint chown broker 3000:3000 /home/rocketmq/store
    if ($LASTEXITCODE) { throw 'Cannot initialize the local broker volume.' }
    docker compose up -d --wait --wait-timeout 180
    if ($LASTEXITCODE) { throw 'Infrastructure failed. Check docker compose logs.' }
    foreach ($db in @('auth','campaign','order','pay','creation')) {
        $database = if ($db -eq 'auth') { 'ai_local_auth' } else { "ai_${db}_db" }
        $key = 'AI_' + $db.ToUpperInvariant() + '_PASSWORD'
        $line = (Select-String -LiteralPath $envFile -Pattern "^$key=([0-9A-F]{64})$").Matches
        if ($line.Count -ne 1) { throw "Invalid local config: $key" }
        $pw = $line[0].Groups[1].Value
        @"
CREATE USER IF NOT EXISTS 'ai_$db'@'%' IDENTIFIED BY '$pw';
GRANT SELECT, INSERT, UPDATE, DELETE ON $database.* TO 'ai_$db'@'%';
"@ | docker compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot'
        if ($LASTEXITCODE) { throw "Database grant failed: $db" }
    }
    Get-Content -Raw -Encoding utf8 ../../sql/ai/06-local-catalog.sql |
        docker compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --default-character-set=utf8mb4 -uroot'
    if ($LASTEXITCODE) { throw 'Catalog initialization failed' }
    $topics = docker compose exec -T broker sh mqadmin topicList -n namesrv:9876
    Get-Content -Raw -Encoding utf8 ../../sql/ai/07-creation-v1a.sql |
        docker compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --default-character-set=utf8mb4 -uroot'
    if ($LASTEXITCODE) { throw 'Creation V1a initialization failed.' }
    Get-Content -Raw -Encoding utf8 ../../sql/ai/08-order-recovery.sql |
        docker compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --default-character-set=utf8mb4 -uroot'
    if ($LASTEXITCODE) { throw 'Order recovery upgrade failed.' }
    Get-Content -Raw -Encoding utf8 ../../sql/ai/09-outbox-replay.sql |
        docker compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --default-character-set=utf8mb4 -uroot'
    if ($LASTEXITCODE) { throw 'Outbox replay upgrade failed.' }
    Get-Content -Raw -Encoding utf8 ../../sql/ai/12-campaign-reservations.sql,../../sql/ai/13-reservation-recovery.sql |
        docker compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --default-character-set=utf8mb4 -uroot'
    if ($LASTEXITCODE) { throw 'Campaign reservation upgrade failed.' }
    Get-Content -Raw -Encoding utf8 ../../sql/ai/local-offers.sql |
        docker compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --default-character-set=utf8mb4 -uroot'
    if ($LASTEXITCODE) { throw 'Local offer initialization failed.' }
    Get-Content -Raw -Encoding utf8 ../../sql/ai/23-reconciliation-indexes.sql,../../sql/ai/39-campaign-confirm-quarantine.sql,../../sql/ai/40-reservation-recovery-kind-index.sql,../../sql/ai/41-campaign-confirm-replay-lifecycle.sql |
        docker compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --default-character-set=utf8mb4 -uroot'
    if ($LASTEXITCODE) { throw 'Purchase history, reconciliation index, confirm quarantine, or recovery index upgrade failed.' }
    foreach ($topic in @('ai-v0-probe', 'ai-v0-delay', 'ai-v1b-probe', 'ai-campaign-confirm', 'ai-order-create', 'ai-order-terminate', 'ai-order-expire',
                         'ai-payment-close-requested', 'ai-payment-closed', 'ai-order-closed', 'ai-payment-confirmed', 'ai-order-paid', 'ai-credit-granted', 'ai-task-ready', 'ai-catalog-cdc')) {
        if ($topics -contains $topic) { continue }
        $type = if ($topic -in @('ai-v0-delay', 'ai-order-expire')) { 'DELAY' } else { 'NORMAL' }
        $result = docker compose exec -T broker sh mqadmin updateTopic -n namesrv:9876 -b 127.0.0.1:10911 -t $topic -r 2 -w 2 -a "+message.type=$type"
        if ($LASTEXITCODE -or !($result -match 'success')) { throw "Cannot configure $topic" }
    }
} finally {
    Pop-Location
}
