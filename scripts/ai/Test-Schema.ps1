#requires -Version 7.2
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
function Test-LocalStatement([string] $name, [string] $sql, [int] $errorCode = 0) {
    # Explicit rollback on success. mysql disconnects and rolls back on statement failure.
    $output = "START TRANSACTION; $sql; ROLLBACK;" | docker compose @composeArgs exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -B' 2>&1
    if (($errorCode -eq 0 -and $LASTEXITCODE) -or
        ($errorCode -ne 0 -and (!$LASTEXITCODE -or "$output" -notmatch "ERROR $errorCode "))) {
        throw "Unexpected result for $name : $output"
    }
    Write-Output "PASS: $name"
}
$id = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
Test-LocalStatement 'two ordinary orders and two never-initiated payments' @"
INSERT INTO ai_order_db.orders(order_no,purchase_no,user_id,order_type,snapshot,amount_fen,credits,status)
VALUES ($id,$id,$id,'NORMAL','{}',100,10,'CLOSED'),($id+1,$id+1,$id,'NORMAL','{}',100,10,'CLOSED');
INSERT INTO ai_pay_db.payment(order_no,amount_fen,expire_at,status,closed_at)
VALUES ($id,100,NOW(),'CLOSED',NOW()),($id+1,100,NOW(),'CLOSED',NOW())
"@
Test-LocalStatement 'same campaign and user cannot hold two quotas' @"
INSERT INTO ai_campaign_db.campaign_user_quota(campaign_id,user_id,reservation_id,status)
VALUES ($id,$id,$id,'RESERVED'),($id,$id,$id+1,'RESERVED')
"@ 1062
Test-LocalStatement 'reject negative inventory' @"
INSERT INTO ai_campaign_db.campaign(campaign_id,package_id,package_version,start_at,end_at,price_fen,total,available)
VALUES ($id,$id,1,NOW(),NOW()+INTERVAL 1 HOUR,1,10,-1)
"@ 3819
Test-LocalStatement 'account balance must reconcile' @"
INSERT INTO ai_creation_db.credit_account(user_id,available,granted) VALUES ($id,11,10)
"@ 3819
Test-LocalStatement 'same order cannot grant twice' @"
INSERT INTO ai_creation_db.credit_ledger(ledger_id,user_id,biz_type,biz_id,action,delta_available,delta_frozen,delta_consumed)
VALUES ($id,$id,'ORDER',$id,'GRANT',10,0,0),($id+1,$id,'ORDER',$id,'GRANT',10,0,0)
"@ 1062
Test-LocalStatement 'isolated slot requires a review time' @"
INSERT INTO ai_creation_db.provider_slot(provider_id,slot_no,task_id,attempt_id,status,occupied_at)
VALUES ($id,1,$id,$id,'ISOLATED',NOW())
"@ 3819
Test-LocalStatement 'payment cannot be submitted without a channel' @"
INSERT INTO ai_pay_db.payment(order_no,amount_fen,expire_at,status) VALUES ($id,100,NOW(),'PAYING')
"@ 3819
