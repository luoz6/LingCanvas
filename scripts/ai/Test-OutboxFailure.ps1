#requires -Version 7.2
# Uses only a new probe event. The running campaign relay should publish it once.
param(
    [string[]] $ComposeFile = @((Join-Path $PSScriptRoot '../../deploy/ai/compose.yaml')),
    [string] $EnvFile = '',
    [string] $Project = ''
)
$ErrorActionPreference = 'Stop'
$composeArgs = @()
foreach ($cf in $ComposeFile) { $composeArgs += @('-f', $cf) }
if ($EnvFile) { $composeArgs += @('--env-file', $EnvFile) }
if ($Project) { $composeArgs += @('--project-name', $Project) }
function Invoke-ProbeSql([string] $Sql) {
    $result = $Sql | docker compose @composeArgs exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -BN ai_campaign_db'
    if ($LASTEXITCODE) { throw 'Outbox probe query failed' }
    return $result
}
$id = [guid]::NewGuid()
$biz = [string][Random]::Shared.NextInt64(1,[long]::MaxValue)
Invoke-ProbeSql @"
INSERT INTO outbox_event(event_id,topic,biz_id,payload,state,attempts,lease_version,last_error)
VALUES ('$id','ai-v1b-probe','$biz',JSON_OBJECT('eventId','$id','traceId','$id','schemaVersion',1,
        'bizId','$biz','occurredAt',UTC_TIMESTAMP(3),'payload',JSON_OBJECT('orderNo','$biz')),
        'FAILED',10,10,'simulated failure');
"@
$params = @{ Topic='ai-v1b-probe'; EventId=$id; BizId=$biz; ComposeFile=$ComposeFile; EnvFile=$EnvFile; Project=$Project }
$preview = & "$PSScriptRoot/Replay-Outbox.ps1" @params
if ($preview.state -ne 'FAILED' -or $preview.version -ne 10) { throw 'Unexpected failed event' }
$params.Operator = 'integration-test'
$params.Reason = 'Probe transport restored'
$applied = $false
foreach ($version in 9,10,10) {
    $changed = $false
    try {
        $null = & "$PSScriptRoot/Replay-Outbox.ps1" @params -Apply -Version $version
        $changed = $true
    } catch {
        if ($_.Exception.Message -notlike 'Replay refused.*') { throw }
    }
    if ($changed -ne ($version -eq 10 -and !$applied)) { throw 'Unexpected manual replay result' }
    if ($changed) { $applied = $true }
}
$until = [DateTime]::UtcNow.AddSeconds(30)
do {
    $ok = Invoke-ProbeSql @"
SELECT COUNT(*) FROM outbox_replay r JOIN outbox_event e ON r.event_id=e.event_id
 WHERE e.event_id='$id' AND e.state='SENT' AND e.attempts=11 AND e.lease_version=11
 AND r.previous_state='FAILED' AND r.attempts=10 AND r.last_error='simulated failure'
 AND r.operator_name='integration-test' AND r.reason='Probe transport restored';
"@
    if ($ok -eq 1) { Write-Output 'PASS: failed-event preview, stale and repeated replay refusal, one audited retry'; return }
    Start-Sleep -Milliseconds 500
} while ([DateTime]::UtcNow -lt $until)
throw 'Manual retry did not reach SENT with the original ID and attempt history'
