#requires -Version 7.2
# Run with the object returned by New-LoadTestRound -Profile G03, after a clean reset.
[CmdletBinding()]
param([Parameter(Mandatory)] $Round)
$ErrorActionPreference = 'Stop'
if ($Round.Profile -ne 'G03' -or $Round.Variant -ne 'candidate-b' -or $Round.Project -notmatch '^v92-qa-[0-9a-f]{12}$') {
    throw 'Expected a G03 candidate round'
}
$stack = $Round.Stack
$dc = $Round.Docker
$smoke = $Round.Smoke
$dir = $Round.Directory
$values = @{}
foreach ($line in (Get-Content -LiteralPath $smoke.EnvFile)) {
    if ($line -match '^([A-Z][A-Z0-9_]*)=(.*)$') { $values[$Matches[1]] = $Matches[2] }
}
if ($values.COMPOSE_PROJECT_NAME -ne $Round.Project -or $smoke.Project -ne $Round.Project) { throw 'Round mismatch' }
python -B "$PSScriptRoot/Prepare-LoadTestStack.py" preflight @stack --out "$dir/receipt-preflight.json"
if ($LASTEXITCODE) { throw 'G03 preflight failed' }
foreach ($binding in @('mysql 3306 23316','proxy 8081 28081','campaign-redis 6379 26390','redis 6379 26389',
                        'order 16102 26102','gateway 6085 26085','creation 16104 26104','object-store 9000 29000')) {
    $service,$port,$expected = $binding.Split(' ')
    $actual = docker @dc port $service $port
    if ($LASTEXITCODE -or $actual -ne "127.0.0.1:$expected") { throw "Unexpected G03 port for $service" }
}
$group = docker @dc exec -T broker sh mqadmin updateSubGroup -n namesrv:9876 -b 127.0.0.1:10911 -g ai-v1b-check -r 1
if ($LASTEXITCODE -or !($group -match 'success')) { throw 'Could not initialize DLQ probe group' }
& "$PSScriptRoot/Test-Schema.ps1" @smoke
& "$PSScriptRoot/Test-CampaignAdmission.ps1" @smoke
& "$PSScriptRoot/Test-Login.ps1" @smoke -Gateway 'http://127.0.0.1:26085'
& "$PSScriptRoot/Test-OutboxFailure.ps1" @smoke
& "$PSScriptRoot/Test-Trade.ps1" @smoke -GatewayPort 26085 -CreationPort 26104 -ObjectStorePort 29000

$settings = @{
    AI_V0_TEST='true'; AI_DLQ_TEST='true'; AI_MYSQL='127.0.0.1:23316'; AI_MQ_ENDPOINTS='127.0.0.1:28081'
    AI_SERVICE_PASSWORD=$values.AI_CAMPAIGN_PASSWORD; AI_INTERNAL_KEY=$values.AI_INTERNAL_KEY
    AI_ORDER_URL='http://127.0.0.1:26102'; SPRING_DATA_REDIS_HOST='127.0.0.1'; SPRING_DATA_REDIS_PORT='26390'
    AI_CATALOG_REDIS_HOST='127.0.0.1'; AI_CATALOG_REDIS_PORT='26389'
    LC_QA_COMPOSE_JSON=($smoke | ConvertTo-Json -Compress)
}
$old = @{}
Push-Location "$PSScriptRoot/../.."
try {
    foreach ($key in $settings.Keys) {
        $old[$key] = [Environment]::GetEnvironmentVariable($key)
        [Environment]::SetEnvironmentVariable($key,$settings[$key])
    }
    $start = [DateTime]::UtcNow
    mvn -B -ntp -Pai -pl ':lingcanvas-ai-campaign-service' -am test '-Dtest=InfrastructureTest' '-Dsurefire.failIfNoSpecifiedTests=false'
    if ($LASTEXITCODE) { throw 'InfrastructureTest failed' }
    $file = Get-Item 'lingcanvas-ai/lingcanvas-ai-campaign-service/target/surefire-reports/TEST-com.lingcanvas.ai.campaign.InfrastructureTest.xml'
    [xml] $report = Get-Content -Raw -LiteralPath $file.FullName
    $suite = $report.testsuite
    if ($file.LastWriteTimeUtc -lt $start -or [int]$suite.tests -lt 5 -or [int]$suite.skipped -or
        [int]$suite.errors -or [int]$suite.failures -or
        !($suite.testcase.name -match 'verifiedDeadLetterReplayRetainsTheOriginalEnvelope')) {
        throw 'Missing, stale, skipped or failed infrastructure/DLQ test evidence'
    }
    [ordered]@{ project=$Round.Project; revision=$Round.Revision; completedUtc=[DateTime]::UtcNow
        tests=[int]$suite.tests; skipped=[int]$suite.skipped; names=$suite.testcase.name
        smoke=@('Schema','CampaignAdmission','OutboxFailure','Trade/Login') } |
        ConvertTo-Json -Depth 4 | Set-Content -LiteralPath "$dir/g03-receipt.json" -Encoding utf8NoBOM
} finally {
    foreach ($key in $old.Keys) { [Environment]::SetEnvironmentVariable($key,$old[$key]) }
    Pop-Location
}
