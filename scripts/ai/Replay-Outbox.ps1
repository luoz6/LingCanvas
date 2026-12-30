#requires -Version 7.2
# Local Compose operator tool. Inspect by default. Requeue the original outbox row only.
param(
    [Parameter(Mandatory)][string] $Topic,
    [Parameter(Mandatory)][guid] $EventId,
    [Parameter(Mandatory)][ValidatePattern('\A[1-9][0-9]{0,18}\z')][string] $BizId,
    [long] $Version = -1,
    [int] $QueueId = -1,
    [long] $Offset = -1,
    [string] $Operator,
    [string] $Reason,
    [switch] $Apply,
    [switch] $FromQuarantine,
    [ValidateSet('creation-grant','campaign-sold')][string] $ConsumerGroup,
    [string[]] $ComposeFile = @((Join-Path $PSScriptRoot '../../deploy/ai/compose.yaml')),
    [string] $EnvFile = '',
    [string] $Project = ''
)
$ErrorActionPreference = 'Stop'
$composeArgs = @()
foreach ($cf in $ComposeFile) { $composeArgs += @('-f', $cf) }
if ($EnvFile) { $composeArgs += @('--env-file', $EnvFile) }
if ($Project) { $composeArgs += @('--project-name', $Project) }
# Producer, consumer, group, business key.
$routes = @{
    'ai-campaign-confirm' = 'campaign','campaign','campaign-confirm','purchaseNo'
    'ai-order-create' = 'campaign','order','order-create','purchaseNo'
    'ai-order-terminate' = 'campaign','order','order-terminate','purchaseNo'
    'ai-order-expire' = 'order','order','order-expire','orderNo'
    'ai-payment-close-requested' = 'order','pay','pay-close','orderNo'
    'ai-payment-closed' = 'pay','order','order-close','orderNo'
    'ai-payment-confirmed' = 'pay','order','order-payment','orderNo'
    'ai-order-paid' = 'order','creation','creation-grant','orderNo'
    'ai-credit-granted' = 'creation','order','order-fulfillment','orderNo'
    'ai-task-ready' = 'creation','creation','task-dispatch','taskId'
    'ai-order-closed' = 'order','campaign','campaign-release','orderNo'
    'ai-v1b-probe' = 'campaign','campaign','ai-v1b-check','orderNo'
}
if ($Topic -cnotin $routes.Keys) { throw 'Unknown topic' }
$sender,$receiver,$group,$key = $routes[$Topic]
if ($ConsumerGroup) {
    if ($Topic -ne 'ai-order-paid') { throw 'ConsumerGroup only applies to the order-paid topic' }
    if ($ConsumerGroup -eq 'campaign-sold') { $receiver = 'campaign'; $group = $ConsumerGroup }
}
$database = "ai_${sender}_db"
function Invoke-ReplaySql([string] $Sql) {
    $result = $Sql | docker compose @composeArgs exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -BN --default-character-set=utf8mb4'
    if ($LASTEXITCODE) { throw 'Outbox query or transaction failed' }
    return $result
}
function ConvertTo-ReplayHex([string] $Text) {
    return [Convert]::ToHexString([Text.Encoding]::UTF8.GetBytes($Text))
}
$deadLetter = $QueueId -ge 0 -or $Offset -ge 0
if ($FromQuarantine -and $Topic -ne 'ai-campaign-confirm') {
    throw 'FromQuarantine only applies to ai-campaign-confirm'
}
if ($FromQuarantine -and $deadLetter) {
    throw 'Use either -FromQuarantine or DLQ (-QueueId/-Offset), not both'
}
$source = 'FAILED'
$offsetSql = 'NULL'
$bodyCheck = '1'
if ($deadLetter) {
    if (!$group -or $QueueId -lt 0 -or $Offset -lt 0) { throw 'A DLQ requires a mapped consumer group, queue and offset' }
    $dlq = "%DLQ%$group"
    $lines = docker compose @composeArgs exec -T broker sh mqadmin queryMsgByOffset -n namesrv:9876 -b ai-v0 -t $dlq -i $QueueId -o $Offset -f UTF-8
    if ($LASTEXITCODE -or !($lines -match "^Topic:\s+$dlq\s*$") -or
        !($lines -match "^Queue ID:\s+$QueueId\s*$") -or !($lines -match "^Queue Offset:\s+$Offset\s*$")) {
        throw 'No matching dead letter on the local broker'
    }
    $offsetId = ($lines -match '^OffsetID:') -replace '^OffsetID:\s*',''
    $body = ($lines -match '^Message Body:') -replace '^Message Body:\s*',''
    if ($offsetId.Count -ne 1 -or $offsetId[0] -cnotmatch '\A[A-F0-9]{32,80}\z' -or $body.Count -ne 1) {
        throw 'Unrecognized DLQ record'
    }
    $hash = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($body[0])))
    $bodyCheck = "SHA2(CAST(payload AS CHAR CHARACTER SET utf8mb4),256)=LOWER('$hash')"
    $source = 'SENT'
    $offsetSql = "'$($offsetId[0])'"
}
$unconsumed = '1'
if ($group) {
    $unconsumed = "NOT EXISTS (SELECT 1 FROM ai_${receiver}_db.consumed_event WHERE consumer_group='$group' AND event_id='$EventId')"
}
$match = @"
event_id='$EventId' AND topic='$Topic' AND biz_id='$BizId'
AND payload->>'$.eventId'=event_id AND payload->>'$.bizId'=biz_id
AND payload->>'$.payload.$key'=biz_id AND JSON_TYPE(payload->'$.payload.$key')='STRING'
AND JSON_TYPE(payload->'$.schemaVersion')='INTEGER' AND payload->>'$.schemaVersion'='1'
AND (topic<>'ai-order-expire' OR deliver_at IS NOT NULL) AND $bodyCheck
"@
if (!$Apply) {
    $quarantineFields = ''
    if ($Topic -eq 'ai-campaign-confirm') {
        $quarantineFields = ",'quarantineStatus',(SELECT status FROM campaign_confirmation_exception WHERE consumer_group='campaign-confirm' AND identity_key=CONCAT('event:',outbox_event.event_id) LIMIT 1),'quarantineOwner',(SELECT owner FROM campaign_confirmation_exception WHERE consumer_group='campaign-confirm' AND identity_key=CONCAT('event:',outbox_event.event_id) LIMIT 1),'quarantineAuditRef',(SELECT audit_ref FROM campaign_confirmation_exception WHERE consumer_group='campaign-confirm' AND identity_key=CONCAT('event:',outbox_event.event_id) LIMIT 1)"
    }
    $preview = Invoke-ReplaySql @"
USE $database;
SELECT JSON_OBJECT('eventId',event_id,'topic',topic,'bizId',biz_id,'version',lease_version,
 'state',state,'attempts',attempts,'lastError',last_error,'group','$group','unconsumed',$unconsumed,
 'deliverAt',deliver_at,'dlqOffsetId',$offsetSql$quarantineFields) FROM outbox_event WHERE $match;
"@
    if (!$preview) { throw 'Event or broker evidence does not match' }
    return ($preview | ConvertFrom-Json)
}
if ($Version -lt 0 -or [string]::IsNullOrWhiteSpace($Operator) -or $Operator.Length -gt 96 -or
    [string]::IsNullOrWhiteSpace($Reason) -or $Reason.Length -gt 500) {
    throw 'Apply requires the inspected Version, Operator and Reason'
}
$actor = ConvertTo-ReplayHex $Operator
$note = ConvertTo-ReplayHex $Reason
$withinDeadline = '1'
if ($Topic -eq 'ai-order-create') {
    $withinDeadline = "NOT EXISTS (SELECT 1 FROM campaign_reservation WHERE purchase_no=$BizId AND create_by<=UTC_TIMESTAMP(3))"
}
if ($Topic -eq 'ai-campaign-confirm') {
    $quarantineGuard = if ($FromQuarantine) {
        "EXISTS (SELECT 1 FROM campaign_confirmation_exception q WHERE q.consumer_group='campaign-confirm' AND q.identity_key=CONCAT('event:',outbox_event.event_id) AND q.status='ISOLATED')"
    } else {
        "NOT EXISTS (SELECT 1 FROM campaign_confirmation_exception q WHERE q.consumer_group='campaign-confirm' AND q.identity_key=CONCAT('event:',outbox_event.event_id) AND q.status IN ('ISOLATED','REPLAY_PENDING'))"
    }
    $withinDeadline = @"
attempts<10 AND $quarantineGuard AND EXISTS (SELECT 1 FROM campaign_intent i WHERE i.purchase_no=$BizId
    AND i.state='QUEUED' AND i.confirm_by>UTC_TIMESTAMP(3)
    AND CAST(i.reservation_id AS CHAR)=outbox_event.payload->>'$.payload.reservationId'
    AND CAST(i.campaign_id AS CHAR)=outbox_event.payload->>'$.payload.campaignId'
    AND CAST(i.epoch AS CHAR)=outbox_event.payload->>'$.payload.epoch')
"@
}
$stateFilter = if ($FromQuarantine) { "state IN ('SENT','FAILED')" } else { "state='$source'" }
$effectiveOffsetSql = if ($FromQuarantine) {
    "IF(state='SENT',CONCAT('QUARANTINE:',(SELECT exception_id FROM campaign_confirmation_exception WHERE consumer_group='campaign-confirm' AND identity_key=CONCAT('event:',event_id) LIMIT 1),':',lease_version),NULL)"
} else {
    $offsetSql
}
$quarantineUpdate = if ($FromQuarantine) {
    @"
UPDATE campaign_confirmation_exception
   SET status='REPLAY_PENDING',owner=CONVERT(0x$actor USING utf8mb4),
       audit_ref=LEFT(CONCAT('replay:',CONVERT(0x$note USING utf8mb4)),128),
       replay_attempts=replay_attempts+1,replay_temp_failures=0,
       last_replay_error=NULL,last_operator=CONVERT(0x$actor USING utf8mb4),
       last_operated_at=UTC_TIMESTAMP(3),disposition=NULL,
       last_seen_at=UTC_TIMESTAMP(3)
 WHERE consumer_group='campaign-confirm' AND identity_key=CONCAT('event:',@locked)
   AND status='ISOLATED' AND @accepted=1;
"@
} else {
    ""
}
$changed = Invoke-ReplaySql @"
USE $database;
SET TRANSACTION ISOLATION LEVEL READ COMMITTED;
START TRANSACTION;
SET @locked=NULL;
SELECT event_id INTO @locked FROM outbox_event WHERE $match AND $stateFilter
 AND lease_version=$Version AND owner IS NULL AND lease_until IS NULL
 AND COALESCE(last_error,'') NOT IN ('DEADLINE_EXPIRED','INVALID_BUSINESS_ID','INVALID_PAYLOAD') FOR UPDATE;
INSERT INTO outbox_replay(event_id,lease_version,topic,biz_id,previous_state,attempts,last_error,
                          consumer_group,dlq_offset_id,operator_name,reason)
SELECT event_id,lease_version,topic,biz_id,state,attempts,last_error,NULLIF('$group',''),$effectiveOffsetSql,
       CONVERT(0x$actor USING utf8mb4),CONVERT(0x$note USING utf8mb4)
  FROM outbox_event WHERE event_id=@locked AND $unconsumed AND $withinDeadline;
SET @accepted=ROW_COUNT();
$quarantineUpdate
UPDATE outbox_event SET state='PENDING',next_send_at=UTC_TIMESTAMP(3) WHERE event_id=@locked AND @accepted=1;
SELECT ROW_COUNT();
COMMIT;
"@
if ($changed -ne 1) { throw 'Replay refused. Check event, state, version, consumption and DLQ evidence.' }
Write-Output "Requeued $Topic $EventId at version $Version"
