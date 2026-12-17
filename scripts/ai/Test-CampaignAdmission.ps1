#requires -Version 7.2
$ErrorActionPreference = 'Stop'
$stack = Join-Path $PSScriptRoot '../../deploy/ai/compose.yaml'
$lua = Join-Path $PSScriptRoot '../../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/resources/campaign-admission.lua'
$prefix = 'lingcanvas:test:campaign:' + [guid]::NewGuid().ToString('N')
$sha = Get-Content -Raw -Encoding utf8 $lua | docker compose -f $stack exec -T campaign-redis redis-cli --raw -x SCRIPT LOAD
if ($LASTEXITCODE -or $sha -cnotmatch '^[0-9a-f]{40}$') { throw 'Cannot load the campaign admission script' }

function Invoke-CampaignBucket([string] $key, [int] $attempts, [int] $rate, [int] $burst) {
    $values = docker compose -f $stack exec -T campaign-redis redis-cli --raw -r $attempts EVALSHA $sha 1 $key $rate $burst
    if ($LASTEXITCODE -or @($values).Count -ne $attempts -or @($values | Where-Object { $_ -notin '0','1' }).Count) {
        throw 'Unexpected result from Redis campaign bucket'
    }
    return @($values | Where-Object { $_ -eq '1' }).Count
}

if ((Invoke-CampaignBucket "$prefix-a" 5 1 3) -ne 3 -or
    (Invoke-CampaignBucket "$prefix-b" 4 1 2) -ne 2) { throw 'Campaign token buckets exceeded their burst capacity' }
Start-Sleep -Milliseconds 2400
if ((Invoke-CampaignBucket "$prefix-a" 5 1 3) -lt 1) { throw 'Campaign bucket did not refill' }
Write-Output 'PASS: Redis admission burst, refill and independent activity keys'
