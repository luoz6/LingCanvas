#requires -Version 7.2
# Local integration test. Only inserts private DRAFT rows, never changes a live price or public listing.
param([string] $Gateway = 'http://127.0.0.1:16085', [switch] $RestartCanal)
$ErrorActionPreference = 'Stop'
$stack = (Resolve-Path "$PSScriptRoot/../../deploy/ai/compose.yaml").Path
$config = docker compose -f $stack --profile ai config --format json | ConvertFrom-Json
if ($LASTEXITCODE -or $config.services.campaign.environment.AI_CATALOG_CACHE_ENABLED -ne 'true') {
    throw 'Start the local services with AI_CATALOG_CACHE_ENABLED=true first.'
}
$prefix = "lc:$($config.services.campaign.environment.AI_ENV):catalog:v1:"
$ttlRanges = @{ applications = @(240, 300); templates = @(90, 120); packages = @(24, 30) }
function Invoke-CatalogSql([string] $sql) {
    $sql | docker compose -f $stack exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -N -B -uroot'
    if ($LASTEXITCODE) { throw 'Catalog fixture SQL failed.' }
}
function Get-CatalogTtl([string] $kind) {
    $result = docker compose -f $stack exec -T redis redis-cli TTL "$prefix{$kind}"
    if ($LASTEXITCODE) { throw 'Could not read catalog TTL.' }
    return [int]$result
}
function Test-CatalogInvalidation([string] $kind, [string] $sql, [switch] $WhileStopped) {
    # Require more TTL than the entire timeout so natural expiry cannot count as an eviction.
    $null = Invoke-RestMethod "$Gateway/api/$kind" -TimeoutSec 10
    $ttl = Get-CatalogTtl $kind
    if ($ttl -lt 20) {
        Start-Sleep -Seconds ([Math]::Max(2, $ttl + 2))
        $null = Invoke-RestMethod "$Gateway/api/$kind" -TimeoutSec 10
        if ((Get-CatalogTtl $kind) -lt 20) { throw "Cache did not warm for $kind." }
    }
    if ($WhileStopped) {
        Start-Sleep -Seconds 2
        docker compose -f $stack --profile cdc stop -t 5 canal
        if ($LASTEXITCODE) { throw 'Cannot stop Canal for recovery test.' }
    }
    $timer = [Diagnostics.Stopwatch]::StartNew()
    try { Invoke-CatalogSql $sql }
    finally {
        if ($WhileStopped) {
            docker compose -f $stack --profile cdc start canal
            if ($LASTEXITCODE) { throw 'Cannot restart Canal.' }
        }
    }
    do {
        if ((Get-CatalogTtl $kind) -eq -2) {
            Write-Output "PASS $kind invalidated in $($timer.ElapsedMilliseconds) ms including Docker exec."
            # A stale embedded cache library can still evict correctly while using the wrong TTL.
            $null = Invoke-RestMethod "$Gateway/api/$kind" -TimeoutSec 10
            $fresh = Get-CatalogTtl $kind
            $min, $max = $ttlRanges[$kind]
            if ($fresh -lt ($min - 2) -or $fresh -gt $max) {
                throw "Unexpected $kind TTL after refill ($fresh seconds), expected $min to $max seconds."
            }
            Write-Output "PASS $kind refilled with $fresh seconds remaining."
            return
        }
        Start-Sleep -Milliseconds 120
    } while ($timer.Elapsed.TotalSeconds -lt 12)
    throw "Missing binlog invalidation for $kind. Inspect Canal, topic ai-catalog-cdc and consumer logs."
}
$id = Get-Random -Minimum 81000000000000L -Maximum 81999999999999L
try {
    Invoke-CatalogSql @"
START TRANSACTION;
INSERT INTO ai_campaign_db.credit_package(package_id,price_fen,credits,status) VALUES ($id,10,1,'DRAFT');
INSERT INTO ai_campaign_db.ai_application(app_id,title,status) VALUES ($id,'cdc-$id','DRAFT');
INSERT INTO ai_creation_db.creation_template(template_id,version,app_id,title,schema_json,renderer_key,styles_json,model_ids,cover,status)
VALUES ($id,1,$id,'cdc-$id','{}','themed','[]','[]','','DRAFT');
COMMIT;
"@
    $inserted = $true
    Start-Sleep -Seconds 2
    Test-CatalogInvalidation packages "UPDATE ai_campaign_db.credit_package SET price_fen=11 WHERE package_id=$id;"
    Test-CatalogInvalidation applications "UPDATE ai_campaign_db.ai_application SET description='CDC' WHERE app_id=$id;"
    Test-CatalogInvalidation templates "UPDATE ai_creation_db.creation_template SET cover='/cdc' WHERE template_id=$id;"
    Test-CatalogInvalidation applications "INSERT INTO ai_campaign_db.application_model(app_id,model_id) VALUES ($id,301);"
    Test-CatalogInvalidation templates "INSERT INTO ai_creation_db.template_head(template_id,current_version) VALUES ($id,1);" -WhileStopped:$RestartCanal
} finally {
    if ($inserted) {
        Invoke-CatalogSql @"
DELETE FROM ai_creation_db.template_head WHERE template_id=$id AND current_version=1;
DELETE FROM ai_creation_db.creation_template WHERE template_id=$id AND status='DRAFT';
DELETE FROM ai_campaign_db.application_model WHERE app_id=$id AND model_id=301;
DELETE FROM ai_campaign_db.ai_application WHERE app_id=$id AND status='DRAFT';
DELETE FROM ai_campaign_db.credit_package WHERE package_id=$id AND status='DRAFT';
"@
    }
}
