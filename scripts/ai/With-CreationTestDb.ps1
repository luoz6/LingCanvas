#requires -Version 7.2
# Fault injection must never pause the development provider or occupy its slots.
param([Parameter(Mandatory)][scriptblock] $Run, [switch] $CampaignRedis)
$ErrorActionPreference = 'Stop'
$oldPort = $env:AI_CREATION_TEST_PORT
$oldPassword = $env:AI_CREATION_TEST_PASSWORD
$previous = $env:MYSQL_PASSWORD
$oldRoot = $env:MYSQL_ROOT_PASSWORD
$oldRedisPort = $env:AI_CAMPAIGN_TEST_REDIS_PORT
try {
    $env:MYSQL_PASSWORD = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
    $env:AI_CREATION_TEST_PASSWORD = $env:MYSQL_PASSWORD
    $env:MYSQL_ROOT_PASSWORD = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
    $container = docker run --rm -d -p 127.0.0.1::3306 -e MYSQL_ROOT_PASSWORD `
        -e MYSQL_DATABASE=ai_creation_db -e MYSQL_USER=task_test -e MYSQL_PASSWORD `
        mysql:8.0 --collation-server=utf8mb4_0900_bin
    $env:MYSQL_PASSWORD = $previous
    if ($LASTEXITCODE -or $container -notmatch '^[a-f0-9]{64}$') { throw 'Could not start isolated MySQL' }
    $env:AI_CREATION_TEST_PORT = (docker port $container 3306).Split(':')[-1]
    $deadline = [DateTime]::UtcNow.AddSeconds(90)
    do {
        docker exec $container sh -c 'MYSQL_PWD=$MYSQL_PASSWORD mysql -h127.0.0.1 -utask_test -e "SELECT 1" ai_creation_db' *> $null
        if (!$LASTEXITCODE) { break }
        if ([DateTime]::UtcNow -gt $deadline) { throw 'Test MySQL did not become ready' }
        Start-Sleep -Seconds 1
    } while ($true)
    # Use distinct schemas so concurrent service tests never share an Outbox or development data.
    $schemas = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/01-campaign.sql","$PSScriptRoot/../../sql/ai/02-order.sql","$PSScriptRoot/../../sql/ai/03-pay.sql"
    $upgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/08-order-recovery.sql"
    $schemas += @($upgrade, $upgrade) # Also exercise upgrades on an initialized database.
    $campaignUpgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/12-campaign-reservations.sql"
    $schemas += @($campaignUpgrade, $campaignUpgrade)
    $reservationUpgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/13-reservation-recovery.sql"
    $schemas += @($reservationUpgrade,$reservationUpgrade)
    $reconciliationUpgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/23-reconciliation-indexes.sql"
    $schemas += @($reconciliationUpgrade,$reconciliationUpgrade)
    $grants = "GRANT ALL ON ai_order_db.* TO 'task_test'@'%'; GRANT ALL ON ai_pay_db.* TO 'task_test'@'%';"
    $grants += " GRANT ALL ON ai_campaign_db.* TO 'task_test'@'%';"
    ($schemas + $grants) | docker exec -i $container sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot --default-character-set=utf8mb4'
    if ($LASTEXITCODE) { throw 'Order and payment test database setup failed' }
    Get-Content -Encoding utf8 "$PSScriptRoot/../../sql/ai/04-creation.sql","$PSScriptRoot/../../sql/ai/06-local-catalog.sql","$PSScriptRoot/../../sql/ai/07-creation-v1a.sql" |
        docker exec -i $container sh -c 'MYSQL_PWD=$MYSQL_PASSWORD mysql -utask_test --default-character-set=utf8mb4'
    if ($LASTEXITCODE) { throw 'Test database setup failed' }
    $receiptUpgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/11-wan-receipt-outcomes.sql"
    $budgetUpgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/10-creation-budget.sql"
    $dispatchUpgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/14-creation-fair-dispatch.sql"
    $admissionUpgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/15-creation-dispatch-admission.sql"
    $concurrencyUpgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/16-wan-adaptive-concurrency.sql"
    $sharingUpgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/17-asset-sharing.sql"
    $favoritesUpgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/18-asset-favorites.sql"
    $batchUpgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/19-creation-batches.sql"
    $communityUpgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/20-community.sql"
    $operationsUpgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/21-operations.sql"
    $providerUpgrade = Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/22-provider-routing.sql"
    @($budgetUpgrade, $receiptUpgrade, $receiptUpgrade, $dispatchUpgrade, $dispatchUpgrade, $admissionUpgrade, $admissionUpgrade, $concurrencyUpgrade, $concurrencyUpgrade, $sharingUpgrade, $sharingUpgrade, $favoritesUpgrade, $favoritesUpgrade, $batchUpgrade, $batchUpgrade, $communityUpgrade, $communityUpgrade, $operationsUpgrade, $operationsUpgrade, $providerUpgrade, $providerUpgrade) |
        docker exec -i $container sh -c 'MYSQL_PWD=$MYSQL_PASSWORD mysql -utask_test --default-character-set=utf8mb4'
    if ($LASTEXITCODE) { throw 'Test Creation migration failed' }
    $caseUpgrade=Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/24-reconciliation.sql"
    @($caseUpgrade,$caseUpgrade) |
        docker exec -i $container sh -c 'MYSQL_PWD=$MYSQL_PASSWORD mysql -utask_test --default-character-set=utf8mb4'
    if ($LASTEXITCODE) { throw 'Test reconciliation migration failed' }
    $stabilityUpgrade=Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/25-v6-stability.sql"
    $likesUpgrade=Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/26-community-likes.sql"
    $stylesUpgrade=Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/27-style-templates.sql"
    @($stabilityUpgrade,$stabilityUpgrade,$likesUpgrade,$likesUpgrade,$stylesUpgrade,$stylesUpgrade) |
        docker exec -i $container sh -c 'MYSQL_PWD=$MYSQL_PASSWORD mysql -utask_test --default-character-set=utf8mb4'
    if ($LASTEXITCODE) { throw 'Test V6 stability migration failed' }
    $dispatchUpgrade=Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/28-outbox-dispatch-class.sql"
    @($dispatchUpgrade,$dispatchUpgrade) |
        docker exec -i $container sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot --default-character-set=utf8mb4'
    if ($LASTEXITCODE) { throw 'Test Outbox dispatch index upgrade failed' }
    $queueUpgrade=Get-Content -Raw -Encoding utf8 "$PSScriptRoot/../../sql/ai/29-campaign-queue.sql","$PSScriptRoot/../../sql/ai/30-campaign-stock-flow.sql","$PSScriptRoot/../../sql/ai/31-campaign-projection-backlog.sql","$PSScriptRoot/../../sql/ai/32-campaign-rebuild.sql","$PSScriptRoot/../../sql/ai/33-campaign-admission-control.sql","$PSScriptRoot/../../sql/ai/34-campaign-recovery.sql","$PSScriptRoot/../../sql/ai/35-campaign-queue-buckets.sql","$PSScriptRoot/../../sql/ai/36-campaign-default-redis-mq.sql","$PSScriptRoot/../../sql/ai/39-campaign-confirm-quarantine.sql","$PSScriptRoot/../../sql/ai/40-reservation-recovery-kind-index.sql","$PSScriptRoot/../../sql/ai/41-campaign-confirm-replay-lifecycle.sql"
    ($queueUpgrade+$queueUpgrade) |
        docker exec -i $container sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot --default-character-set=utf8mb4'
    if ($LASTEXITCODE) { throw 'Test Campaign queue migration failed' }
    if ($CampaignRedis) {
        $redisContainer = docker run --rm -d -p 127.0.0.1::6379 redis:7.2
        if ($LASTEXITCODE -or $redisContainer -notmatch '^[a-f0-9]{64}$') { throw 'Could not start isolated Campaign Redis' }
        $env:AI_CAMPAIGN_TEST_REDIS_PORT = (docker port $redisContainer 6379).Split(':')[-1]
        $redisDeadline = [DateTime]::UtcNow.AddSeconds(15)
        do {
            if ((docker exec $redisContainer redis-cli ping) -eq 'PONG') { break }
            if ([DateTime]::UtcNow -gt $redisDeadline) { throw 'Test Redis did not become ready' }
            Start-Sleep -Milliseconds 250
        } while ($true)
    }
    & $Run
} finally {
    $env:MYSQL_ROOT_PASSWORD = $oldRoot
    $env:MYSQL_PASSWORD = $previous
    $env:AI_CREATION_TEST_PORT = $oldPort
    $env:AI_CREATION_TEST_PASSWORD = $oldPassword
    $env:AI_CAMPAIGN_TEST_REDIS_PORT = $oldRedisPort
    if ($redisContainer -match '^[a-f0-9]{64}$') { docker stop $redisContainer | Out-Null }
    if ($container -match '^[a-f0-9]{64}$') { docker stop $container | Out-Null }
}
