#requires -Version 7.2
# Run a single round on a previously reset stack. No teardown or automatic retries.
[CmdletBinding()]
param(
    [Parameter(Mandatory)] $Round,
    [string] $Receipt,
    [Parameter(Mandatory)][ValidateSet(100,150,200)][int] $Qps,
    [ValidateRange(1,3600)][int] $Duration = 30,
    [int] $Stock = 0,
    [ValidateRange(0,300)][int] $Lookup = 0,
    [switch] $Mixed,
    [switch] $CapacityProbe,
    [ValidateRange(0,60)][int] $BrokerPause = 0,
    [switch] $PlanOnly
)
$ErrorActionPreference = 'Stop'
if (!$PlanOnly) {
    $proof = Get-Content -LiteralPath $Receipt -Raw | ConvertFrom-Json
    if ($proof.revision -ne '1943967cf9bef0c55f60c7a11f4ddf05b69bbf71' -or $proof.tests -lt 5 -or
        $proof.skipped -ne 0 -or !($proof.names -match 'verifiedDeadLetterReplay') -or $Round.Profile -eq 'G03') {
        throw 'Requires a completed candidate G03 receipt and a separate performance stack'
    }
}
$dir = $Round.Directory
$stack = $Round.Stack
$load = $Round.Load
$dc = $Round.Docker
if (Test-Path -LiteralPath "$dir/events.jsonl") { throw 'Round already used. Preserve it and create a new one.' }
$config = docker @dc config --format json | ConvertFrom-Json
if ($LASTEXITCODE -or $config.name -ne $Round.Project -or $config.services.pay.environment.AI_MOCK_PAYMENT -ne 'true') {
    throw 'Wrong project or mock payment disabled'
}
$holds = [int]$config.services.campaign.environment.AI_CAMPAIGN_MAX_HOLDS
$redisArgs = $config.services.'campaign-redis'.command
$memory = $redisArgs[[array]::IndexOf($redisArgs,'--maxmemory')+1]
if ($memory -notmatch '^(\d+)mb$') { throw 'Expected Campaign Redis maxmemory in MiB' }
$mb = [int]$Matches[1]
if ($CapacityProbe -and ($holds -ne 10000 -or $Mixed -or $BrokerPause)) { throw 'Use default capacity for a dedicated probe' }
if (!$Stock) { $Stock = $Qps * $Duration }
if ($Stock -lt 1 -or $Stock -gt $Qps*$Duration -or $Qps*$Duration -gt 500000) { throw 'Invalid stock or request plan' }
if ($BrokerPause -ge $Duration) { throw 'Pause must be shorter than duration' }
$workers = [int]($Qps * 0.64)
$actions = @()
$extra = @()
$observe = 0
if ($Mixed) {
    if (!$Lookup) { $Lookup = 200 }
    $actions = @('--pay-ratio','0.6','--cancel-ratio','0.2','--natural-expiry-ratio','0.2')
    $observe = 960
    $extra += @('--terminal-qps',$Qps,'--terminal-workers',8,'--post-load-observe-seconds',$observe,'--require-natural-expiry-converged')
}
if ($BrokerPause) { $extra += @('--broker-pause-seconds',$BrokerPause) }
$common = @('--workers',$workers,'--stock',$Stock,'--duration',$Duration,'--live-poll-qps',$Lookup) + $actions
$budget = @('--qps',$Qps,'--max-holds',$holds,'--campaign-redis-maxmemory-mb',$mb,'--gateway-lookup-qps-limit',300) + $common
if ($CapacityProbe) { $budget += '--capacity-protection-probe'; $extra += '--allow-exceed-max-holds' }
$plan = python -B "$PSScriptRoot/Prepare-LoadTestStack.py" budget @budget
$code = $LASTEXITCODE
$plan | Set-Content -LiteralPath "$dir/budget.json" -Encoding utf8NoBOM
if ($code) { throw "Budget rejected. Inspect $dir/budget.json" }
if ($PlanOnly) { $plan; return }
python -B "$PSScriptRoot/Prepare-LoadTestStack.py" preflight @stack --out "$dir/preflight.json"
if ($LASTEXITCODE) { throw 'Preflight failed. Keep the stack for diagnosis.' }
foreach ($binding in @('campaign 16101 26101','gateway 6085 26085')) {
    $service,$port,$expected = $binding.Split(' ')
    $actual = docker @dc port $service $port
    if ($LASTEXITCODE -or $actual -ne "127.0.0.1:$expected") { throw "Unexpected port for $service" }
}
$actualMemory = docker @dc exec -T campaign-redis redis-cli --raw CONFIG GET maxmemory
if ($LASTEXITCODE -or [long]$actualMemory[1] -ne $mb * 1MB) { throw 'Redis maxmemory differs from budget' }
$actualHolds = docker @dc exec -T campaign printenv AI_CAMPAIGN_MAX_HOLDS
if ($LASTEXITCODE -or [int]$actualHolds -ne $holds) { throw 'Campaign max holds differs from budget' }
$window = [Math]::Min(60,$Duration)
$started = [DateTime]::UtcNow
python -B "$PSScriptRoot/Test-CampaignLoad.py" @load --segmented --arrival-rate $Qps --window-seconds $window --seed 20261229 --max-holds-limit $holds --live-poll-workers 16 @common @extra --output-jsonl "$dir/events.jsonl"
if ($LASTEXITCODE) { throw 'Load or reconciliation failed. Preserve this round.' }
$result = Get-Content -LiteralPath "$dir/events.jsonl" -Tail 1 | ConvertFrom-Json
if ($result.type -ne 'final_summary' -or $result.ledger_ok -ne $true -or $result.project -ne $Round.Project -or
    $result.sent_requests + $result.not_sent_requests -ne $Qps*$Duration) { throw 'Missing or inconsistent final summary' }
$result | Add-Member -NotePropertyMembers @{
    profile=$Round.Profile; revision=$Round.Revision; started_utc=$started; finished_utc=[DateTime]::UtcNow
    confirm_batch=[int]$config.services.campaign.environment.AI_CAMPAIGN_CONFIRM_MAX_BATCH
    capacity_probe=[bool]$CapacityProbe
}
$result | ConvertTo-Json -Depth 20 | Set-Content -LiteralPath "$dir/round.json" -Encoding utf8NoBOM
if ($result.admission_unavailable -ne 0) { throw 'Admission 503 detected. Keep evidence for investigation.' }
if ($Mixed) {
    $f = $result.fulfillment
    if ($result.coverage.unassigned_orders -ne 0 -or $result.terminal_actions.error_count -ne 0 -or
        $f.paid_and_granted -lt 1000 -or $f.paid_to_grant_p99_within_3s -ne $true -or
        $f.paid_to_grant_ms.samples -ne $f.paid_and_granted -or $f.paid_to_sell_ms.samples -ne $f.paid_and_granted -or
        $f.paid_to_fulfilled_ms.samples -ne $f.paid_and_granted) { throw 'Mixed round did not meet coverage or fulfillment criteria' }
}
