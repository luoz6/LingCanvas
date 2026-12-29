#requires -Version 7.2
param([string] $MavenSettings, [switch] $SkipBuild, [switch] $Verify)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$mavenArgs = @('-Pai', '-B', '-ntp', '-T', '3')
if ($MavenSettings) { $mavenArgs += @('-s', (Resolve-Path $MavenSettings).Path) }
Push-Location $root
try {
    & "$PSScriptRoot/Start-Infrastructure.ps1"
    $composeArgs = @('compose', '-f', 'deploy/ai/compose.yaml', '--profile', 'auth', '--profile', 'ai')
    # Stop old workers before backfilling their usage and starting the new accounting code.
    docker @composeArgs stop creation
    if ($LASTEXITCODE) { throw 'Could not stop the local Creation service for the budget upgrade.' }
    Get-Content -Raw -Encoding utf8 sql/ai/10-creation-budget.sql,sql/ai/11-wan-receipt-outcomes.sql,sql/ai/14-creation-fair-dispatch.sql,sql/ai/15-creation-dispatch-admission.sql,sql/ai/16-wan-adaptive-concurrency.sql,sql/ai/17-asset-sharing.sql,sql/ai/18-asset-favorites.sql,sql/ai/19-creation-batches.sql,sql/ai/20-community.sql,sql/ai/21-operations.sql,sql/ai/22-provider-routing.sql,sql/ai/24-reconciliation.sql,sql/ai/25-v6-stability.sql,sql/ai/26-community-likes.sql,sql/ai/27-style-templates.sql |
        docker @composeArgs exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --default-character-set=utf8mb4 -uroot'
    if ($LASTEXITCODE) { throw 'Creation schema upgrade failed.' }
    Get-Content -Raw -Encoding utf8 sql/ai/28-outbox-dispatch-class.sql |
        docker @composeArgs exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --default-character-set=utf8mb4 -uroot'
    if ($LASTEXITCODE) { throw 'Outbox dispatch index upgrade failed.' }
    docker @composeArgs stop campaign
    if ($LASTEXITCODE) { throw 'Could not stop Campaign before the queue migration.' }
    Get-Content -Raw -Encoding utf8 sql/ai/29-campaign-queue.sql,sql/ai/30-campaign-stock-flow.sql,sql/ai/31-campaign-projection-backlog.sql,sql/ai/32-campaign-rebuild.sql,sql/ai/33-campaign-admission-control.sql,sql/ai/34-campaign-recovery.sql,sql/ai/35-campaign-queue-buckets.sql,sql/ai/36-campaign-default-redis-mq.sql,sql/ai/39-campaign-confirm-quarantine.sql,sql/ai/40-reservation-recovery-kind-index.sql,sql/ai/41-campaign-confirm-replay-lifecycle.sql |
        docker @composeArgs exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --default-character-set=utf8mb4 -uroot'
    if ($LASTEXITCODE) { throw 'Campaign queue migration failed.' }
    if (Select-String -LiteralPath deploy/ai/.env -Pattern '^AI_CATALOG_CACHE_ENABLED=true$' -Quiet) {
        if (!(Select-String -LiteralPath deploy/ai/.env -Pattern '^AI_CANAL_PASSWORD=' -Quiet)) {
            $secret = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(16))
            Add-Content -LiteralPath deploy/ai/.env -Value "AI_CANAL_PASSWORD=$secret" -Encoding ascii
        }
        & "$PSScriptRoot/Start-CatalogCdc.ps1"
    }
    if (!$SkipBuild) {
        # App JARs are mounted read-only. Close them before Maven replaces the files.
        docker @composeArgs stop gateway user base-data campaign order pay
        if ($LASTEXITCODE) { throw 'Could not stop local AI apps before build.' }
        mvn @mavenArgs clean package
        if ($LASTEXITCODE) { throw 'AI Maven build failed.' }
    }
    $previousCampaignListCache = $env:AI_CAMPAIGN_LIST_CACHE_MS
    try {
        # Trade fixtures insert campaigns directly and immediately query the default list.
        if ($Verify) { $env:AI_CAMPAIGN_LIST_CACHE_MS = '0' }
        docker @composeArgs up -d --no-deps --force-recreate --wait --wait-timeout 180 base-data user gateway campaign order pay creation
        if ($LASTEXITCODE) { throw 'Local services not ready. Inspect docker compose logs.' }
    } finally {
        $env:AI_CAMPAIGN_LIST_CACHE_MS = $previousCampaignListCache
    }
    & "$PSScriptRoot/Test-Login.ps1"
    if ($Verify) {
        # Only the test group uses a short retry policy. Never change a business group's policy.
        $group = docker @composeArgs exec -T broker sh mqadmin updateSubGroup -n namesrv:9876 -b 127.0.0.1:10911 -g ai-v1b-check -r 1
        if ($LASTEXITCODE -or !($group -match 'success')) { throw 'DLQ probe group initialization failed.' }
        & "$PSScriptRoot/Test-Schema.ps1"
        & "$PSScriptRoot/Test-CampaignAdmission.ps1"
        & "$PSScriptRoot/Test-OutboxFailure.ps1"
        & "$PSScriptRoot/Test-Trade.ps1"
        $previousPassword = $env:AI_SERVICE_PASSWORD
        $previousTest = $env:AI_V0_TEST
        $previousDlqTest = $env:AI_DLQ_TEST
        $previousKey = $env:AI_INTERNAL_KEY
        $previousCreation = $env:AI_TEST_CREATION_PASSWORD
        try {
            $env:AI_INTERNAL_KEY = (Select-String -LiteralPath deploy/ai/.env -Pattern '^AI_INTERNAL_KEY=').Line.Split('=')[1]
            $env:AI_SERVICE_PASSWORD = (Select-String -LiteralPath deploy/ai/.env -Pattern '^AI_CAMPAIGN_PASSWORD=').Line.Split('=')[1]
            $env:AI_V0_TEST = 'true'
            $env:AI_DLQ_TEST = 'true'
            $env:AI_TEST_CREATION_PASSWORD = (Select-String -LiteralPath deploy/ai/.env -Pattern '^AI_CREATION_PASSWORD=').Line.Split('=')[1]
            & "$PSScriptRoot/With-CreationTestDb.ps1" -CampaignRedis -Run {
                mvn @mavenArgs -pl ':lingcanvas-ai-campaign-service,:lingcanvas-ai-order-service,:lingcanvas-ai-pay-service,:lingcanvas-ai-creation-service' -am test
                if ($LASTEXITCODE) { throw 'AI transaction or messaging tests failed.' }
            }
        } finally {
            $env:AI_SERVICE_PASSWORD = $previousPassword
            $env:AI_V0_TEST = $previousTest
            $env:AI_DLQ_TEST = $previousDlqTest
            $env:AI_INTERNAL_KEY = $previousKey
            $env:AI_TEST_CREATION_PASSWORD = $previousCreation
        }
    }
    Write-Output 'AI purchase services ready. Gateway: http://127.0.0.1:16085/actuator/health'
} finally {
    Pop-Location
}
