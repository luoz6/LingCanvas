#requires -Version 7.2
# Look up this probe by its unique business key across all queues. The replay tool
# verifies the exact event, DLQ coordinates and original body before changing anything.
param(
    [Parameter(Mandatory)][guid] $EventId,
    [Parameter(Mandatory)][string] $BizId,
    [string[]] $ComposeFile = @((Join-Path $PSScriptRoot '../../deploy/ai/compose.yaml')),
    [string] $EnvFile = '',
    [string] $Project = ''
)
$ErrorActionPreference = 'Stop'
$composeArgs = @()
foreach ($cf in $ComposeFile) { $composeArgs += @('-f', $cf) }
if ($EnvFile) { $composeArgs += @('--env-file', $EnvFile) }
if ($Project) { $composeArgs += @('--project-name', $Project) }
$until = [DateTime]::UtcNow.AddSeconds(135)
$last = 'No indexed message'
do {
    Start-Sleep -Seconds 4
    $lines = docker compose @composeArgs exec -T broker sh mqadmin queryMsgByKey -n namesrv:9876 -t '%DLQ%ai-v1b-check' -k $BizId 2>$null
    foreach ($row in $lines) {
        if ($row -notmatch '^\s*[0-9a-f]+\s+(\d+)\s+(\d+)\s*$') { continue }
        $params = @{ Topic='ai-v1b-probe'; EventId=$EventId; BizId=$BizId; QueueId=[int]$Matches[1]; Offset=[long]$Matches[2]; ComposeFile=$ComposeFile; EnvFile=$EnvFile; Project=$Project }
        try {
            $preview = & "$PSScriptRoot/Replay-Outbox.ps1" @params
        } catch {
            $last = $_.Exception.Message
            continue
        }
        if (!$preview.dlqOffsetId -or !$preview.unconsumed -or $preview.state -ne 'SENT') { throw 'Unexpected preview' }
        & "$PSScriptRoot/Replay-Outbox.ps1" @params -Version $preview.version -Apply -Operator 'integration-test' -Reason 'Probe consumer recovered'
        exit 0
    }
} while ([DateTime]::UtcNow -lt $until)
throw "DLQ probe was not found or did not match the original Outbox row. $last"
