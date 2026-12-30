#requires -Version 7.2
# Local or isolated Compose smoke test. Retain test orders, ledger and Outbox rows for inspection.
param(
    [string[]] $ComposeFile = @((Join-Path $PSScriptRoot '../../deploy/ai/compose.yaml')),
    [string] $EnvFile = '',
    [string] $Project = '',
    [int] $GatewayPort = 16085,
    [int] $CreationPort = 16104,
    [int] $ObjectStorePort = 19000
)
$ErrorActionPreference = 'Stop'
$composeArgs = @()
foreach ($cf in $ComposeFile) { $composeArgs += @('-f', $cf) }
if ($EnvFile) { $composeArgs += @('--env-file', $EnvFile) }
if ($Project) { $composeArgs += @('--project-name', $Project) }
$gatewayOrigin = "http://127.0.0.1:$GatewayPort"
$base = "$gatewayOrigin/api"
function Invoke-TradeSql([string] $sql) {
    $result = $sql | docker compose @composeArgs exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -BN'
    if ($LASTEXITCODE) { throw 'Trade fixture SQL failed' }
    return $result
}
function Invoke-Trade([string] $path, [hashtable] $auth, [string] $method = 'GET', [int] $expect = 200, $data = $null) {
    $options = @{ Uri="$base/$path"; Headers=$auth; Method=$method; TimeoutSec=15; SkipHttpErrorCheck=$true }
    if ($null -ne $data) {
        $options.Body = $data | ConvertTo-Json -Compress
        $options.ContentType = 'application/json'
    }
    $result = Invoke-RestMethod @options -StatusCodeVariable status
    if ($status -ne $expect) { throw "$method $path returned $status, expected $expect ($($result.code))" }
    return $result
}
function Wait-Order([string] $requestId, [string] $stage) {
    $until = [DateTime]::UtcNow.AddSeconds(55)
    do {
        $state = Invoke-Trade "purchases/$requestId" $buyer
        if ($state.orderStatus -eq $stage -or $state.fulfillmentStatus -eq $stage) { return $state }
        Start-Sleep -Milliseconds 300
    } while ([DateTime]::UtcNow -lt $until)
    throw "Timeout waiting for $stage, got $($state.orderStatus)/$($state.fulfillmentStatus) purchase $($state.purchaseNo)"
}
function Wait-TradeCount([string] $query, [int] $expected, [string] $description) {
    $until = [DateTime]::UtcNow.AddSeconds(45)
    do {
        $count = Invoke-TradeSql $query
        if ($count -eq $expected) { return }
        Start-Sleep -Milliseconds 700
    } while ([DateTime]::UtcNow -lt $until)
    throw "$description expected $expected, got $count"
}
function Test-PurchaseFlow {
    $apps = Invoke-Trade applications @{}
    $packages = Invoke-Trade packages @{}
    if (!$apps[0].modelIds -or $packages.Count -lt 2 -or $packages[0].packageId -isnot [string]) { throw 'Catalog incomplete' }
    $null = Invoke-Trade credits @{'X-AI-User'=$buyerId} GET 401
    $null = Invoke-Trade credits @{code=$buyer.code; token='invalid'} GET 401
    $null = Invoke-RestMethod "http://127.0.0.1:$CreationPort/api/credits" -Headers @{'X-AI-User'=$buyerId} -SkipHttpErrorCheck -StatusCodeVariable direct
    if ($direct -ne 403) { throw 'Backend accepted a request without the internal key' }
    if ((Invoke-Trade credits $buyer).available -ne 0) { throw 'Expected a new account' }
    Write-Output 'PASS: public catalog, authenticated account and initial zero balance'

    $keys = @("buy-$buyerId-a", "buy-$buyerId-b")
    if ($buyerId -notmatch '^[0-9]+$') { throw 'Invalid fixture user ID' }
    $strict = $buyer + @{'Idempotency-Key'=$keys[0]}
    foreach ($version in @('1.9','1.1','1.0','"1"','-1','0')) {
        # Send raw JSON so PowerShell cannot normalize 1.0 into 1.
        $raw = '{"orderType":"NORMAL","packageId":"' + $packages[0].packageId + '","packageVersion":' + $version + '}'
        $null = Invoke-RestMethod -Method Post -Uri "$base/purchases" -Headers $strict -ContentType 'application/json' -Body $raw -SkipHttpErrorCheck -StatusCodeVariable rejected -TimeoutSec 15
        if ($rejected -ne 400) { throw "Version $version produced $rejected instead of 400" }
    }
    $null = Invoke-Trade "purchases/$($keys[0])" $buyer GET 404
    Write-Output 'PASS: invalid versions rejected before idempotency, request ID still free'
    $orders = @()
    foreach ($i in 0,1) {
        $headers = $buyer + @{'Idempotency-Key'=$keys[$i]}
        $inputData = @{orderType='NORMAL'; packageId=$packages[$i].packageId; packageVersion=$packages[$i].version}
        $bodyJson = $inputData | ConvertTo-Json -Compress
        $races = 1..4 | ForEach-Object -Parallel {
            for ($attempt = 0; $attempt -lt 4; $attempt++) {
                $result = Invoke-RestMethod -Method Post -Uri "$using:base/purchases" -Headers $using:headers `
                    -TimeoutSec 15 -ContentType 'application/json' -Body $using:bodyJson `
                    -SkipHttpErrorCheck -StatusCodeVariable status -ResponseHeadersVariable responseHeaders
                if ($status -eq 202) { return $result }
                if ($status -ne 429 -or $result.code -notin 'CAMPAIGN_BUSY','GATEWAY_BUSY') {
                    throw "Concurrent purchase returned $status ($($result.code))"
                }
                $delay = @($responseHeaders['Retry-After'])[0]
                if ($delay -notmatch '^[1-9][0-9]?$') { throw 'Rate-limited purchase is missing a valid Retry-After' }
                Start-Sleep -Seconds ([int]$delay)
            }
            throw 'Concurrent purchase was still rate-limited after retrying its original request ID'
        } -ThrottleLimit 4
        if ($races.Count -ne 4 -or ($races.purchaseNo | Sort-Object -Unique).Count -ne 1) { throw 'Concurrent purchase mismatch' }
        $accepted = $races[0]
        $again = Invoke-Trade purchases $headers POST 202 $inputData
        if ($accepted.purchaseNo -isnot [string] -or $again.purchaseNo -cne $accepted.purchaseNo) { throw 'Purchase replay changed number' }
        $inputData.packageId = $packages[1-$i].packageId
        $null = Invoke-Trade purchases $headers POST 409 $inputData
        $order = Wait-Order $keys[$i] PENDING_PAYMENT
        if ($order.orderNo -isnot [string] -or $order.amountFen -ne $packages[$i].priceFen -or
            $order.credits -ne $packages[$i].credits -or $order.purchaseNo -cne $accepted.purchaseNo) { throw 'Order snapshot mismatch' }
        $orders += $order
    }
    Write-Output 'PASS: two orders, idempotent retries, conflicting request rejected and snapshot preserved'

    $foreign = $other + @{'X-AI-User'=$buyerId; userId=$buyerId}
    $null = Invoke-Trade "purchases/$($keys[0])" $foreign GET 404
    $null = Invoke-Trade "orders/$($orders[0].orderNo)/payments" $foreign POST 404
    $null = Invoke-Trade "orders/$($orders[0].orderNo)/payments" $buyer POST 400 @{amountFen=1}
    $null = Invoke-Trade purchases ($buyer + @{'Idempotency-Key'="stale-$buyerId"}) POST 409 @{
        orderType='NORMAL'; packageId=$packages[0].packageId; packageVersion=($packages[0].version + 1)
    }
    Write-Output 'PASS: owner checks, no client amount, stale quote rejected'

    $requests = foreach ($item in $orders) { "$base/orders/$($item.orderNo)/payments"; "$base/orders/$($item.orderNo)/payments" }
    $results = $requests | ForEach-Object -Parallel {
        Invoke-RestMethod -Method Post -Uri $_ -Headers $using:buyer -TimeoutSec 20
    } -ThrottleLimit 4
    if ($results.Count -ne 4 -or ($results.paymentNo | Sort-Object -Unique).Count -ne 2) { throw 'Duplicate payments' }
    foreach ($key in $keys) {
        $order = Wait-Order $key GRANTED
        if ($order.orderStatus -ne 'PAID') { throw 'Grant before paid' }
        $retry = Invoke-Trade "orders/$($order.orderNo)/payments" $buyer POST
        if ($retry.paymentNo -isnot [string] -or $retry.paymentNo -notin $results.paymentNo) { throw 'Payment retry changed number' }
    }
    Write-Output 'PASS: four concurrent payment submissions, two payments and two fulfillment receipts'

    # Use new event IDs to exercise business deduplication, independently of transport deduplication.
    $numbers = $orders.orderNo -join ','
    if ($numbers -notmatch '^[0-9]+,[0-9]+$') { throw 'Unexpected order numbers' }
    $firstNo = $orders[0].orderNo
    $secondNo = $orders[1].orderNo
    $receipts = @"
FROM ai_creation_db.outbox_event e JOIN ai_creation_db.credit_ledger l
  ON l.biz_type='ORDER' AND l.action='GRANT' AND l.biz_id IN ($numbers)
 AND e.biz_id=CAST(l.biz_id AS CHAR) AND CAST(l.ledger_id AS CHAR)=e.payload->>'$.payload.ledgerId'
WHERE e.topic='ai-credit-granted' AND l.user_id=$buyerId AND e.state='SENT'
"@
    Wait-TradeCount "SELECT COUNT(*) $receipts" 2 'Original grant receipts'
    $original = Invoke-TradeSql "SELECT e.event_id $receipts AND e.biz_id='$firstNo'"
    if ($original -notmatch '^[0-9a-f-]{36}$') { throw 'Missing original event ID' }
    # Simulate a failed receipt and a missing receipt for these two disposable test orders only.
    $prepared = Invoke-TradeSql @"
USE ai_creation_db;
START TRANSACTION;
UPDATE ai_creation_db.outbox_event SET state='FAILED',attempts=10,next_send_at=UTC_TIMESTAMP(3)+INTERVAL 1 DAY
 WHERE event_id='$original' AND topic='ai-credit-granted' AND biz_id='$firstNo' AND state='SENT';
SELECT ROW_COUNT();
DELETE e $receipts AND e.biz_id='$secondNo';
SELECT ROW_COUNT();
COMMIT;
"@
    if (($prepared -join ',') -ne '1,1') { throw 'Could not prepare receipt recovery' }
    $run = [guid]::NewGuid().ToString()
    Invoke-TradeSql @"
START TRANSACTION;
INSERT INTO ai_order_db.outbox_event(event_id,topic,biz_id,payload)
WITH RECURSIVE copies(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM copies WHERE n<100)
SELECT UUID(),topic,biz_id,JSON_SET(payload,'$.traceId','$run')
FROM ai_order_db.outbox_event JOIN copies ON n=1 OR biz_id='$firstNo'
WHERE topic='ai-order-paid' AND biz_id IN ('$firstNo','$secondNo');
UPDATE ai_order_db.outbox_event SET payload=JSON_SET(payload,'$.eventId',event_id)
WHERE payload->>'$.traceId'='$run';
COMMIT;
"@
    $until = [DateTime]::UtcNow.AddSeconds(45)
    do {
        $consumed = Invoke-TradeSql "SELECT COUNT(*) FROM ai_order_db.outbox_event e JOIN ai_creation_db.consumed_event c ON e.event_id=c.event_id WHERE c.consumer_group='creation-grant' AND e.payload->>'$.traceId'='$run'"
        if ($consumed -eq 101) { break }
        Start-Sleep -Seconds 1
    } while ([DateTime]::UtcNow -lt $until)
    if ($consumed -ne 101) { throw "Replay did not complete, consumed $consumed of 101" }
    Wait-TradeCount "SELECT COUNT(*) $receipts" 2 'Repaired receipts matching original ledger IDs'
    Wait-TradeCount "SELECT COUNT(*) $receipts AND e.event_id='$original' AND attempts=11" 1 'Original failed receipt requeued'
    # Now fail the same receipt again with no input replay. The scheduled scan must recover it.
    Invoke-TradeSql "UPDATE ai_creation_db.outbox_event SET state='FAILED',next_send_at=UTC_TIMESTAMP(3) WHERE event_id='$original' AND state='SENT' AND attempts=11"
    Wait-TradeCount "SELECT COUNT(*) $receipts AND e.event_id='$original' AND attempts=12" 1 'Independent failed receipt scan'
    Write-Output 'PASS: repaired missing and failed receipts, retained ledger IDs, scanner recovered without input replay'
    $account = Invoke-Trade credits $buyer
    $entries = @(Invoke-Trade credits/ledger $buyer)
    $total = $packages[0].credits + $packages[1].credits
    if ($account.available -ne $total -or $account.granted -ne $total -or $account.frozen -ne 0 -or
        $account.consumed -ne 0 -or $entries.Count -ne 2 -or (Invoke-Trade credits $foreign).available -ne 0) {
        throw 'Credit balance or ledger mismatch'
    }
    foreach ($item in $orders) {
        $matchesForOrder = @($entries | Where-Object { $_.bizId -ceq $item.orderNo -and $_.action -eq 'GRANT' -and $_.deltaAvailable -eq $item.credits })
        if ($matchesForOrder.Count -ne 1) { throw 'Grant mismatch' }
    }
    Write-Output "PASS: replayed paid events 100+1 times, exactly two GRANT entries, $total credits, isolated second account"

    $expiredKey = "expire-$buyerId"
    $null = Invoke-Trade purchases ($buyer + @{'Idempotency-Key'=$expiredKey}) POST 202 @{
        orderType='NORMAL'; packageId=$packages[0].packageId
    }
    $expired = Wait-Order $expiredKey PENDING_PAYMENT
    if ($expired.orderNo -notmatch '^[0-9]+$' -or $buyerId -notmatch '^[0-9]+$') { throw 'Invalid test IDs' }
    $unpaid = $expired.orderNo
    Wait-TradeCount "SELECT COUNT(*) FROM ai_order_db.orders o JOIN ai_order_db.outbox_event e ON e.biz_id='$unpaid' AND e.topic='ai-order-expire' AND e.deliver_at=o.expire_at WHERE o.order_no=$unpaid AND e.state='SENT' AND TIMESTAMPDIFF(SECOND,o.created_at,o.expire_at)=900" 1 'Original 15-minute timer'
    # Accelerate only this test order, with a matching timer on the real DELAY topic.
    $timer = [guid]::NewGuid().ToString()
    Invoke-TradeSql @"
USE ai_order_db;
START TRANSACTION;
UPDATE orders SET expire_at=UTC_TIMESTAMP(3)+INTERVAL 6 SECOND WHERE order_no=$unpaid AND user_id=$buyerId AND status='PENDING_PAYMENT';
INSERT INTO outbox_event(event_id,topic,biz_id,payload,deliver_at)
SELECT '$timer','ai-order-expire','$unpaid',JSON_OBJECT(
 'eventId','$timer','schemaVersion',1,'bizId','$unpaid','traceId','$timer','occurredAt',UTC_TIMESTAMP(3),
 'payload',JSON_OBJECT('orderNo','$unpaid','expireAt',DATE_FORMAT(expire_at,'%Y-%m-%dT%H:%i:%s.%fZ'))),expire_at
 FROM orders WHERE order_no=$unpaid;
COMMIT;
"@
    Wait-TradeCount "SELECT COUNT(*) FROM ai_order_db.consumed_event WHERE consumer_group='order-expire' AND event_id='$timer'" 1 'Timer consumed'
    $null = Wait-Order $expiredKey CLOSED
    if ((Invoke-TradeSql "SELECT COUNT(*) FROM ai_order_db.outbox_event WHERE topic='ai-payment-close-requested' AND biz_id='$unpaid' AND payload->>'$.traceId'='$timer'") -ne 1) {
        throw 'Timer was consumed but did not initiate closure'
    }
    $null = Invoke-Trade "orders/$unpaid/payments" $buyer POST 409
    Wait-TradeCount "SELECT COUNT(*) FROM ai_pay_db.payment WHERE order_no=$unpaid AND status='CLOSED' AND channel IS NULL AND payment_no IS NULL AND closed_at>=expire_at" 1 'Uninitiated payment closed without assigning a number'
    Wait-TradeCount "SELECT COUNT(*) FROM ai_order_db.outbox_event WHERE biz_id='$unpaid' AND topic='ai-order-closed' AND state='SENT'" 1 'Final closure published'
    if ((Invoke-TradeSql "SELECT COUNT(*) FROM ai_order_db.outbox_event WHERE biz_id='$unpaid' AND topic IN ('ai-order-paid','ai-order-closed','ai-payment-close-requested')") -ne 2) {
        throw 'Duplicate close or paid event'
    }
    Write-Output 'PASS: 15-minute timer scheduled, accelerated RocketMQ expiry, one closure, late payment rejected'

    $expiredKey = "late-$buyerId"
    $null = Invoke-Trade purchases ($buyer + @{'Idempotency-Key'=$expiredKey}) POST 202 @{
        orderType='NORMAL'; packageId=$packages[0].packageId
    }
    $expired = Wait-Order $expiredKey PENDING_PAYMENT
    if ($expired.orderNo -notmatch '^[0-9]+$') { throw 'Invalid order number' }
    # Place the mock Pay database ahead of Order, as if the confirmation were still in transit.
    $no = $expired.orderNo
    $payNo = $no
    $eventId = [guid]::NewGuid().ToString()
    # Hold this fixture's very first grant receipt before it can be published or acknowledged.
    $trigger = "test_hold_receipt_$no"
    $paidTrigger = "test_hold_paid_$no"
    $installed = $false
    $paidInstalled = $false
    try {
        Invoke-TradeSql @"
USE ai_creation_db;
DELIMITER //
CREATE TRIGGER $trigger BEFORE INSERT ON outbox_event FOR EACH ROW
BEGIN
    IF NEW.topic='ai-credit-granted' AND NEW.biz_id='$no' THEN
        SET NEW.state='FAILED', NEW.attempts=10, NEW.next_send_at=UTC_TIMESTAMP(3)+INTERVAL 5 MINUTE;
    END IF;
END//
DELIMITER ;
"@
        $installed = $true
        Invoke-TradeSql @"
USE ai_order_db;
DELIMITER //
CREATE TRIGGER $paidTrigger BEFORE INSERT ON outbox_event FOR EACH ROW
BEGIN
    IF NEW.topic='ai-order-paid' AND NEW.biz_id='$no' THEN
        SET NEW.state='FAILED', NEW.attempts=10, NEW.next_send_at=UTC_TIMESTAMP(3);
    END IF;
END//
DELIMITER ;
"@
        $paidInstalled = $true
        $created = Invoke-TradeSql @"
START TRANSACTION;
UPDATE ai_order_db.orders SET expire_at=UTC_TIMESTAMP(3)-INTERVAL 15 SECOND
 WHERE order_no=$no AND user_id=$buyerId AND status='PENDING_PAYMENT';
INSERT INTO ai_pay_db.payment(order_no,payment_no,channel,channel_trade_no,amount_fen,expire_at,status,version,created_at)
SELECT order_no,$payNo,'MOCK','MOCK-$payNo',amount_fen,expire_at,'PAID',2,expire_at-INTERVAL 1 SECOND
  FROM ai_order_db.orders WHERE order_no=$no AND user_id=$buyerId AND status='PENDING_PAYMENT';
INSERT INTO ai_pay_db.outbox_event(event_id,topic,biz_id,payload,next_send_at)
SELECT '$eventId','ai-payment-confirmed','$no',JSON_OBJECT(
 'eventId','$eventId','schemaVersion',1,'bizId','$no','traceId','$no','occurredAt',UTC_TIMESTAMP(3),
 'payload',JSON_OBJECT('orderNo','$no','paymentNo','$payNo','channelTradeNo','MOCK-$payNo','amountFen',amount_fen)),
 UTC_TIMESTAMP(3)+INTERVAL 5 MINUTE FROM ai_pay_db.payment WHERE order_no=$no;
SELECT ROW_COUNT();
COMMIT;
"@
        if ($created -ne 1) { throw 'Missing delayed confirmation fixture' }
        $late = Invoke-Trade "orders/$no/payments" $buyer POST
        $pending = Invoke-Trade "purchases/$expiredKey" $buyer
        if ($late.status -ne 'PAID' -or $late.paymentNo -cne $payNo -or $pending.orderStatus -notin @('PENDING_PAYMENT','CLOSING','PAID')) {
            throw 'Existing payment not returned while confirmation pending'
        }
        # Keep the original confirmation in transit. Only the close check can recover it.
        Wait-TradeCount "SELECT COUNT(*) FROM ai_order_db.outbox_event WHERE topic='ai-payment-close-requested' AND biz_id='$no'" 1 'Overdue scan requested payment reconciliation'
        $paidEvent = "FROM ai_order_db.outbox_event WHERE topic='ai-order-paid' AND biz_id='$no'"
        Wait-TradeCount "SELECT COUNT(*) $paidEvent AND state='FAILED' AND attempts=10" 1 'Held original paid event'
        $paidId = Invoke-TradeSql "SELECT event_id $paidEvent"
        if ($paidId -notmatch '^[0-9a-f-]{36}$') { throw 'Invalid paid event ID' }
        Invoke-TradeSql "UPDATE ai_order_db.orders SET next_check_at=UTC_TIMESTAMP(3) WHERE order_no=$no AND status='PAID' AND fulfillment_status='PENDING'"
        Wait-TradeCount "SELECT COUNT(*) $paidEvent AND event_id='$paidId' AND state='SENT' AND attempts=11" 1 'Original paid event recovered'
        Write-Output 'PASS: scanner recovered a failed paid event using the original event ID'
        $receipt = "FROM ai_creation_db.outbox_event WHERE topic='ai-credit-granted' AND biz_id='$no'"
        Wait-TradeCount "SELECT COUNT(*) $receipt AND state='FAILED' AND attempts=10" 1 'Held first receipt'
        $heldId = Invoke-TradeSql "SELECT event_id $receipt"
        if ($heldId -notmatch '^[0-9a-f-]{36}$') { throw 'Invalid held receipt ID' }
        $consumption = "SELECT COUNT(*) FROM ai_order_db.consumed_event WHERE consumer_group='order-fulfillment' AND event_id='$heldId'"
        $before = Invoke-Trade "purchases/$expiredKey" $buyer
        $balanceBefore = Invoke-Trade credits $buyer
        if ($before.orderStatus -ne 'PAID' -or $before.fulfillmentStatus -ne 'PENDING' -or
            $balanceBefore.available -ne ($total+$expired.credits) -or (Invoke-TradeSql $consumption) -ne 0) {
            throw 'Expected credited account and unfulfilled order before first receipt delivery'
        }
    } finally {
        if ($paidInstalled) { Invoke-TradeSql "DROP TRIGGER IF EXISTS ai_order_db.$paidTrigger" }
        if ($installed) {
            Invoke-TradeSql "DROP TRIGGER IF EXISTS ai_creation_db.$trigger"
            Invoke-TradeSql "UPDATE ai_creation_db.outbox_event SET next_send_at=UTC_TIMESTAMP(3) WHERE topic='ai-credit-granted' AND biz_id='$no' AND state='FAILED'"
        }
    }
    $null = Wait-Order $expiredKey GRANTED
    Invoke-TradeSql "UPDATE ai_pay_db.outbox_event SET next_send_at=UTC_TIMESTAMP(3) WHERE event_id='$eventId' AND state='PENDING'"
    Wait-TradeCount "SELECT COUNT(*) FROM ai_order_db.consumed_event WHERE consumer_group='order-payment' AND event_id='$eventId'" 1 'Delayed confirmation replay'
    if ((Invoke-TradeSql "SELECT COUNT(*) FROM ai_order_db.outbox_event WHERE topic='ai-order-paid' AND biz_id='$no'") -ne 1) { throw 'Duplicate order-paid event' }
    Wait-TradeCount $consumption 1 'Order consumed the first recovered receipt'
    Wait-TradeCount "SELECT COUNT(*) $receipt AND event_id='$heldId' AND state='SENT' AND attempts=11" 1 'Original receipt delivered'
    $grants = @(Invoke-Trade credits/ledger $buyer | Where-Object { $_.bizId -ceq $no -and $_.action -eq 'GRANT' })
    if ($grants.Count -ne 1 -or $grants[0].deltaAvailable -ne $expired.credits) { throw 'Recovery changed grant ledger' }
    Write-Output 'PASS: PAID/PENDING -> GRANTED after first receipt failure, one order acknowledgement and one grant'
    $settled = Invoke-Trade "orders/$no/payments" $buyer POST
    if ($settled.paymentNo -cne $payNo -or (Invoke-Trade credits $buyer).available -ne ($total+$expired.credits)) {
        throw 'Delayed confirmation changed the payment or grant'
    }
    Write-Output 'PASS: expired retry before and after confirmation returns same PAID result, one additional grant'
    Test-CreationFlow
}
function Test-CreationFlow {
    $quote = Invoke-Trade models/301/quote $buyer
    $before = Invoke-Trade credits $buyer
    $headers = $buyer + @{'Idempotency-Key'="draw-$buyerId"}
    foreach ($invalid in @(@{modelId=301;prompt='sunrise'}, @{modelId='301';prompt=$false}, @{modelId='301';prompt=42})) {
        $null = Invoke-Trade tasks $headers POST 400 ($invalid + @{pricingVersion=$quote.pricingVersion})
    }
    Write-Output 'PASS: invalid model ID and prompt types rejected before task acceptance'
    $data = @{modelId='301';prompt='山间的晨光';pricingVersion=$quote.pricingVersion+1}
    $changed = Invoke-Trade tasks $headers POST 409 $data
    if ($changed.code -ne 'PRICE_CHANGED' -or $changed.quote.costCredits -ne $quote.costCredits) {
        throw 'Expected current price after stale quote'
    }
    $data.pricingVersion = $quote.pricingVersion
    $null = Invoke-Trade tasks ($other + @{'Idempotency-Key'="draw-$buyerId"}) POST 409 $data
    $body = $data | ConvertTo-Json -Compress
    $results = 1..4 | ForEach-Object -Parallel {
        Invoke-RestMethod -Uri "$using:base/tasks" -Method Post -Headers $using:headers -ContentType 'application/json; charset=utf-8' -Body $using:body -TimeoutSec 20
    }
    $taskId = $results[0].taskId
    if ($results.Count -ne 4 -or ($results.taskId | Sort-Object -Unique).Count -ne 1 -or
        $taskId -isnot [string] -or $taskId -notmatch '^[0-9]+$') { throw 'Expected one accepted task' }
    $different = $data.Clone()
    $different.prompt = 'different'
    $conflict = Invoke-Trade tasks $headers POST 409 $different
    if ($conflict.code -ne 'IDEMPOTENCY_CONFLICT') { throw 'Expected a task idempotency conflict' }
    $null = Invoke-Trade "tasks/$taskId" $other GET 404
    $null = Invoke-Trade "tasks/$taskId/cancel" $other POST 404
    $until = [DateTime]::UtcNow.AddSeconds(45)
    do {
        $view = Invoke-Trade "tasks/$taskId" $buyer
        if ($view.status -in @('SUCCEEDED','FAILED')) { break }
        Start-Sleep -Milliseconds 250
    } while ([DateTime]::UtcNow -lt $until)
    if ($view.status -ne 'SUCCEEDED' -or $view.assets.Count -ne 1) { throw "Task $taskId ended in $($view.status)" }
    $asset = $view.assets[0].assetId
    if ($asset -isnot [string] -or $asset -notmatch '^[0-9]+$') { throw 'Missing asset ID' }
    $null = Invoke-Trade "assets/$asset" @{} GET 401
    $null = Invoke-Trade "assets/$asset" $other GET 404
    $image = Invoke-WebRequest "$base/assets/$asset" -Headers $buyer -TimeoutSec 15
    if ([Convert]::ToHexString($image.Content,0,8) -ne '89504E470D0A1A0A' -or
        $image.Headers['Cache-Control'] -notcontains 'no-store') { throw 'Expected a private PNG' }
    $object = Invoke-TradeSql "SELECT object_key FROM ai_creation_db.asset WHERE asset_id=$asset AND owner_id=$buyerId"
    if ($object -notmatch "^ai-assets/$buyerId/$taskId/[0-9]+/image-0.png$") { throw 'Unexpected storage key' }
    $anon = Invoke-WebRequest "http://127.0.0.1:$ObjectStorePort/lingcanvas-private/$object" -SkipHttpErrorCheck -TimeoutSec 10
    if ($anon.StatusCode -ne 403) { throw 'Object storage should deny anonymous reads' }
    $again = Invoke-Trade tasks $headers POST 202 $data
    if (@(Invoke-Trade tasks $buyer | Where-Object { $_.taskId -ceq $taskId }).Count -ne 1 -or
        @(Invoke-Trade tasks $other | Where-Object { $_.taskId -ceq $taskId }).Count -ne 0) {
        throw 'Task history ownership mismatch'
    }
    $cancel = Invoke-Trade "tasks/$taskId/cancel" $buyer POST
    $after = Invoke-Trade credits $buyer
    if ($cancel.status -ne 'SUCCEEDED' -or $again.taskId -cne $taskId -or
        $after.frozen -ne 0 -or $after.available -ne ($before.available-$quote.costCredits) -or
        $after.consumed -ne ($before.consumed+$quote.costCredits)) { throw 'Incorrect task settlement' }
    $audit = Invoke-TradeSql @"
USE ai_creation_db;
SELECT COUNT(*) FROM creation_task t JOIN task_attempt a ON a.attempt_id=t.current_attempt_id AND a.task_id=t.task_id
  JOIN asset p ON p.task_id=t.task_id AND p.attempt_id=a.attempt_id AND p.owner_id=t.user_id
 WHERE t.task_id=$taskId AND t.user_id=$buyerId AND p.asset_id=$asset
   AND t.status='SUCCEEDED' AND a.status='SUCCEEDED' AND t.lease_until IS NULL
   AND NOT EXISTS (SELECT 1 FROM task_delivery d WHERE d.attempt_id=a.attempt_id)
   AND NOT EXISTS (SELECT 1 FROM provider_slot s WHERE s.task_id=t.task_id)
   AND (SELECT GROUP_CONCAT(action ORDER BY action) FROM credit_ledger
         WHERE biz_type='TASK' AND biz_id=t.task_id AND user_id=t.user_id)='CONSUME,FREEZE';
"@
    if ($audit -ne 1) { throw 'Unexpected delivery, lease, slot or task ledger state' }
    Wait-TradeCount "SELECT COUNT(*) FROM ai_creation_db.outbox_event e JOIN ai_creation_db.consumed_event c ON e.event_id=c.event_id WHERE e.biz_id='$taskId' AND e.topic='ai-task-ready' AND c.consumer_group='task-dispatch'" 1 'Task ready delivery'
    Write-Output 'PASS: purchase to private PNG, stale price, concurrent replay, one charge, owner isolation and task-ready consumption'
    Test-AssetSharing $asset
}
function Test-AssetSharing([string] $asset) {
    $path = "assets/$asset/sharing"
    $foreign = $other + @{'X-AI-User'=$buyerId}
    $initial = Invoke-Trade $path $buyer
    if ($initial.visibility -ne 'PRIVATE' -or $initial.auditStatus -ne 'UNREVIEWED' -or $initial.sharePath) {
        throw 'Asset should start private and unreviewed'
    }
    $null = Invoke-Trade $path @{'X-AI-User'=$buyerId} GET 401
    $null = Invoke-Trade $path $foreign GET 404
    $null = Invoke-Trade "$path/submit" $foreign POST 404 @{version=$initial.version}
    $null = Invoke-Trade "$path/publish" $buyer POST 409 @{version=$initial.version}
    $null = Invoke-Trade "shared-assets/$asset" @{} GET 404
    $null = Invoke-Trade favorites @{'X-AI-User'=$buyerId} GET 401

    if (!$env:AI_ASSET_REVIEW_KEY) {
        Write-Output 'PASS: sharing starts private, and publication requires moderation'
        return
    }
    $internal = "http://127.0.0.1:$CreationPort/internal/asset-reviews"
    $secretFile = if ($EnvFile) { $EnvFile } else { Join-Path $PSScriptRoot '../../deploy/ai/.env' }
    $internalKey = (Select-String -LiteralPath $secretFile -Pattern '^AI_INTERNAL_KEY=').Line.Split('=',2)[1]
    $reviewHeaders = @{'X-AI-Internal'=$internalKey; 'X-Asset-Review-Key'=$env:AI_ASSET_REVIEW_KEY}
    $pending = Invoke-Trade "$path/submit" $buyer POST 200 @{version=$initial.version}
    if ($pending.auditStatus -ne 'PENDING' -or $pending.sharePath) { throw 'Submission published the asset' }
    $null = Invoke-Trade "$path/publish" $buyer POST 409 @{version=$pending.version}
    $decision = @{version=$pending.version; outcome='APPROVED'; reviewer='local-test'; note='Demo PNG smoke test'} |
        ConvertTo-Json -Compress
    $request = @{Uri="$internal/$asset/decision"; Method='Post'; ContentType='application/json'
        Body=$decision; SkipHttpErrorCheck=$true; TimeoutSec=15}
    $null = Invoke-RestMethod "$gatewayOrigin/internal/asset-reviews" -Headers $buyer -SkipHttpErrorCheck -StatusCodeVariable routed -TimeoutSec 15
    if ($routed -ne 404) { throw 'The gateway routed internal asset moderation' }
    $null = Invoke-RestMethod @request -Headers @{'X-Asset-Review-Key'=$env:AI_ASSET_REVIEW_KEY} -StatusCodeVariable direct
    if ($direct -ne 403) { throw 'Moderation accepted a request without the internal key' }
    $null = Invoke-RestMethod @request -Headers @{'X-AI-Internal'=$internalKey} -StatusCodeVariable unprivileged
    if ($unprivileged -ne 403) { throw 'Moderation accepted a request without the review key' }
    $preview = Invoke-WebRequest "$internal/$asset/image" -Headers $reviewHeaders -TimeoutSec 15
    if ([Convert]::ToHexString($preview.Content,0,8) -ne '89504E470D0A1A0A') { throw 'Missing moderation PNG' }
    $null = Invoke-RestMethod @request -Headers $reviewHeaders -StatusCodeVariable reviewed
    if ($reviewed -ne 204) { throw 'Moderation did not record the approval' }

    $approved = Invoke-Trade $path $buyer
    if ($approved.auditStatus -ne 'APPROVED' -or $approved.visibility -ne 'PRIVATE' -or $approved.sharePath) {
        throw 'Approval should require a separate publication'
    }
    $null = Invoke-Trade "$path/publish" $foreign POST 404 @{version=$approved.version}
    $published = Invoke-Trade "$path/publish" $buyer POST 200 @{version=$approved.version}
    try {
        if ($published.sharePath -cnotmatch '^/api/shared-assets/[a-f0-9-]{36}$') { throw 'Missing public share path' }
        $url = "$gatewayOrigin$($published.sharePath)"
        $public = Invoke-WebRequest $url -TimeoutSec 15
        if ([Convert]::ToHexString($public.Content,0,8) -ne '89504E470D0A1A0A' -or
            $public.Headers['Cache-Control'] -notcontains 'no-store') { throw 'Expected an uncached public PNG' }
        $null = Invoke-Trade "assets/$asset" $foreign GET 404
        $favoritePath = $published.sharePath.Substring('/api/'.Length) + '/favorite'
        $null = Invoke-Trade $favoritePath @{'X-AI-User'=$buyerId} PUT 401
        $viewer = $other + @{'X-AI-User'=$buyerId}
        foreach ($retry in 1,2) {
            $saved = Invoke-Trade $favoritePath $viewer PUT
            if ($saved.assetId -cne $asset) { throw 'Favorite did not return the saved asset ID' }
        }
        $list = Invoke-Trade favorites $viewer
        if (@($list.items | Where-Object { $_.assetId -ceq $asset -and $_.sharePath -ceq $published.sharePath }).Count -ne 1) {
            throw 'Expected one favorite pointing to the current share'
        }
        $null = Invoke-Trade "favorites/$asset" $buyer DELETE 204
        if (@((Invoke-Trade favorites $viewer).items | Where-Object { $_.assetId -ceq $asset }).Count -ne 1) {
            throw 'Another account removed the favorite'
        }
    } finally {
        $null = Invoke-Trade "$path/withdraw" $buyer POST 200 @{version=$published.version}
    }
    $revoked = Invoke-WebRequest $url -Headers @{Accept='image/png'} -TimeoutSec 15 -SkipHttpErrorCheck
    if ($revoked.StatusCode -ne 404 -or $revoked.RawContentLength -ne 0 -or
        $revoked.Headers['Cache-Control'] -notcontains 'no-store') {
        throw 'Withdrawn link should return an uncached 404'
    }
    $original = Invoke-WebRequest "$base/assets/$asset" -Headers $buyer -TimeoutSec 15
    if ([Convert]::ToHexString($original.Content,0,8) -ne '89504E470D0A1A0A') { throw 'Owner lost access after withdrawal' }
    Write-Output 'PASS: owner submission, protected moderation, anonymous publication, immediate withdrawal and private owner download'

    $null = Invoke-Trade $favoritePath $other PUT 404
    if (@((Invoke-Trade favorites $other).items | Where-Object { $_.assetId -ceq $asset }).Count) {
        throw 'Withdrawn work remains visible in favorites'
    }
    $state = Invoke-Trade $path $buyer
    $republished = Invoke-Trade "$path/publish" $buyer POST 200 @{version=$state.version}
    try {
        $restored = @((Invoke-Trade favorites $other).items | Where-Object { $_.assetId -ceq $asset })
        if ($restored.Count -ne 1 -or $restored[0].sharePath -cne $republished.sharePath -or
            $republished.sharePath -ceq $published.sharePath) { throw 'Favorite did not use the new share link' }
    } finally {
        $null = Invoke-Trade "$path/withdraw" $buyer POST 200 @{version=$republished.version}
        $null = Invoke-Trade "favorites/$asset" $other DELETE 204
        $null = Invoke-Trade "favorites/$asset" $other DELETE 204
    }
    $remaining = Invoke-TradeSql "SELECT COUNT(*) FROM ai_creation_db.asset_favorite WHERE asset_id=$asset"
    if ($remaining -ne 0) { throw 'Favorite was not removed after withdrawal' }
    Write-Output 'PASS: authenticated favorites, account isolation, withdrawal, new share link and repeated removal'
}
function Test-CampaignFlow {
    $package = @(Invoke-Trade packages @{})[0]
    $campaign = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()*100000 + [Security.Cryptography.RandomNumberGenerator]::GetInt32(10000,80000)
    $orphan = $campaign+1
    $price = [Math]::Max(1,$package.priceFen-1)
    $null = Invoke-TradeSql @"
INSERT INTO ai_campaign_db.campaign(initial_mode,campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
VALUES ('MYSQL',$campaign,$($package.packageId),$($package.version),UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,
        UTC_TIMESTAMP(3)+INTERVAL 10 MINUTE,'ACTIVE',$price,1,1),
       ('MYSQL',$orphan,$($package.packageId),$($package.version),UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,
        UTC_TIMESTAMP(3)+INTERVAL 10 MINUTE,'ACTIVE',$price,1,0);
"@
    $entry = @(Invoke-Trade campaigns @{} | Where-Object { $_.campaignId -ceq "$campaign" })
    if ($entry.Count -ne 1 -or $entry[0].campaignId -isnot [string] -or $entry[0].priceFen -ne $price) {
        throw 'Campaign catalog lost the activity price or ID'
    }
    $quote = @{orderType='SECKILL';campaignId="$campaign";packageId=$package.packageId;packageVersion=$package.version;campaignPriceFen=$price}
    $stale = ($quote.Clone())
    $stale.campaignPriceFen++
    $mismatch = Invoke-Trade purchases ($buyer + @{'Idempotency-Key'="campaign-$campaign-stale"}) POST 409 $stale
    if ($mismatch.code -ne 'PRICE_CHANGED') { throw 'Stale campaign price was accepted' }
    $firstKey = "campaign-$campaign-first"
    $firstAuth = $buyer + @{'Idempotency-Key'=$firstKey}
    $old = Invoke-Trade purchases $firstAuth POST 202 $quote
    if ((Invoke-Trade purchases $firstAuth POST 202 $quote).purchaseNo -cne $old.purchaseNo) {
        throw 'Campaign replay returned a new purchase'
    }
    $limit = Invoke-Trade purchases ($buyer + @{'Idempotency-Key'="campaign-$campaign-quota"}) POST 409 $quote
    if ($limit.code -ne 'ALREADY_RESERVED') { throw 'Duplicate campaign quota was accepted' }
    $soldOut = Invoke-Trade purchases ($other + @{'Idempotency-Key'="campaign-$campaign-soldout"}) POST 409 $quote
    if ($soldOut.code -ne 'CAMPAIGN_SOLD_OUT') { throw 'Incorrect sold-out result' }
    $first = Wait-Order $firstKey 'PENDING_PAYMENT'
    if ($first.amountFen -ne $price -or $first.credits -ne $package.credits) { throw 'Campaign order lost its snapshot' }
    $firstOrder = $first.orderNo
    $createMs = Invoke-TradeSql @"
SELECT TIMESTAMPDIFF(MICROSECOND,p.created_at,o.created_at) DIV 1000
FROM ai_campaign_db.purchase_request p JOIN ai_order_db.orders o USING(purchase_no)
WHERE o.order_no=$firstOrder;
"@
    try {
        docker compose @composeArgs stop campaign-redis | Out-Null
        if ($LASTEXITCODE) { throw 'Could not stop the admission Redis fixture' }
        $paused = Invoke-Trade purchases ($other + @{'Idempotency-Key'="campaign-$campaign-pause"}) POST 503 $quote
        if ($paused.code -ne 'CAMPAIGN_ADMISSION_UNAVAILABLE') { throw 'Admission did not fail closed' }
        if ((Invoke-Trade purchases $firstAuth POST 202 $quote).purchaseNo -cne $old.purchaseNo) {
            throw 'An accepted purchase stopped replaying during a Redis outage'
        }
        $null = Invoke-Trade "orders/$firstOrder/cancel" $other POST 404
        $null = Invoke-Trade "orders/$firstOrder/cancel" $buyer POST 202
        $null = Wait-Order $firstKey 'CLOSED'
        Wait-TradeCount "SELECT available FROM ai_campaign_db.campaign WHERE campaign_id=$campaign" 1 'Released stock during Redis outage'
    } finally {
        docker compose @composeArgs up -d --wait --no-deps campaign-redis | Out-Null
        if ($LASTEXITCODE) { throw 'Could not restore the admission Redis fixture' }
    }

    $secondKey = "campaign-$campaign-second"
    $second = Invoke-Trade purchases ($buyer + @{'Idempotency-Key'=$secondKey}) POST 202 $quote
    if ($second.purchaseNo -ceq $old.purchaseNo) { throw 'Repurchase did not create another reservation' }
    $secondOrder = (Wait-Order $secondKey 'PENDING_PAYMENT').orderNo
    $replay = [guid]::NewGuid().ToString()
    $null = Invoke-TradeSql @"
INSERT INTO ai_order_db.outbox_event(event_id,topic,biz_id,payload)
SELECT '$replay',topic,biz_id,JSON_SET(payload,'$.eventId','$replay')
FROM ai_order_db.outbox_event WHERE topic='ai-order-closed' AND biz_id='$firstOrder' ORDER BY created_at LIMIT 1;
"@
    Wait-TradeCount "SELECT COUNT(*) FROM ai_campaign_db.consumed_event WHERE consumer_group='campaign-release' AND event_id='$replay'" 1 'Old closure replay'
    Wait-TradeCount "SELECT COUNT(*) FROM ai_campaign_db.campaign_reservation r JOIN ai_campaign_db.campaign c USING(campaign_id) WHERE r.purchase_no=$($second.purchaseNo) AND r.status='RESERVED' AND c.available=0" 1 'Repurchase remains reserved'
    $null = Invoke-Trade "orders/$secondOrder/payments" $buyer POST
    $null = Wait-Order $secondKey 'GRANTED'
    Wait-TradeCount "SELECT COUNT(*) FROM ai_campaign_db.campaign_reservation WHERE purchase_no=$($second.purchaseNo) AND status='SOLD'" 1 'Paid campaign order confirmed'
    Wait-TradeCount "SELECT COUNT(*) FROM ai_creation_db.credit_ledger WHERE biz_type='ORDER' AND action='GRANT' AND biz_id=$secondOrder" 1 'One campaign grant'

    # A local fixture represents a reservation whose original CREATE was never delivered.
    $missingPurchase = $campaign+2
    $missingReservation = $campaign+3
    $missingKey = "missing-campaign-$campaign"
    $null = Invoke-TradeSql @"
USE ai_campaign_db;
SET @cut=UTC_TIMESTAMP()-INTERVAL 2 MINUTE;
START TRANSACTION;
INSERT INTO purchase_request(purchase_no,user_id,request_id,payload_hash,order_type,package_id,snapshot,reservation_id)
VALUES ($missingPurchase,$buyerId,'$missingKey',UNHEX(SHA2('$missingKey',256)),'SECKILL',$($package.packageId),
        JSON_OBJECT('packageId','$($package.packageId)','packageVersion',$($package.version),'amountFen',$price,
                    'credits',$($package.credits),'campaignId','$orphan'),$missingReservation);
INSERT INTO campaign_user_quota(campaign_id,user_id,reservation_id,status) VALUES ($orphan,$buyerId,$missingReservation,'RESERVED');
INSERT INTO campaign_reservation(reservation_id,purchase_no,campaign_id,user_id,status,create_by,next_check_at)
VALUES ($missingReservation,$missingPurchase,$orphan,$buyerId,'RESERVED',@cut,@cut);
COMMIT;
"@
    $missing = Wait-Order $missingKey 'CLOSED'
    if ($null -ne $missing.expireAt) { throw 'Uncreated order unexpectedly has a payable deadline' }
    Wait-TradeCount "SELECT available FROM ai_campaign_db.campaign WHERE campaign_id=$orphan" 1 'Missing-order termination releases stock'
    $late = [guid]::NewGuid().ToString()
    $null = Invoke-TradeSql @"
INSERT INTO ai_campaign_db.outbox_event(event_id,topic,biz_id,payload)
SELECT '$late','ai-order-create',biz_id,JSON_SET(payload,'$.eventId','$late')
FROM ai_campaign_db.outbox_event WHERE topic='ai-order-terminate' AND biz_id='$missingPurchase' ORDER BY created_at LIMIT 1;
"@
    Wait-TradeCount "SELECT COUNT(*) FROM ai_campaign_db.outbox_event WHERE event_id='$late' AND state='FAILED' AND last_error='DEADLINE_EXPIRED' AND attempts=0" 1 'Expired create blocked before send'
    try {
        $null = & "$PSScriptRoot/Replay-Outbox.ps1" -Topic 'ai-order-create' -EventId $late -BizId "$missingPurchase" `
            -Apply -Version 0 -Operator 'integration-test' -Reason 'Verify expired create stays closed' `
            -ComposeFile $ComposeFile -EnvFile $EnvFile -Project $Project
        throw 'Replay accepted an expired create'
    } catch {
        if ($_.Exception.Message -notlike 'Replay refused.*') { throw }
    }
    $delayedDelivery = [guid]::NewGuid().ToString()
    # Inject a delivery that already left Campaign before the cutoff and reached Order late.
    $null = Invoke-TradeSql @"
INSERT INTO ai_order_db.outbox_event(event_id,topic,biz_id,payload)
SELECT '$delayedDelivery',topic,biz_id,JSON_SET(payload,'$.eventId','$delayedDelivery')
FROM ai_campaign_db.outbox_event WHERE event_id='$late';
"@
    Wait-TradeCount "SELECT COUNT(*) FROM ai_order_db.consumed_event WHERE consumer_group='order-create' AND event_id='$delayedDelivery'" 1 'Delayed create consumed'
    $again = Invoke-Trade "purchases/$missingKey" $buyer
    if ($again.orderStatus -ne 'CLOSED' -or $again.orderNo -cne $missing.orderNo) {
        throw 'Late create reopened a terminated order'
    }
    Write-Output "PASS: campaign admission, Redis outage, price, cancellation, repurchase, old close replay, grant, and late create. First order creation: ${createMs}ms"
}
& "$PSScriptRoot/Test-Login.ps1" -Gateway $gatewayOrigin -ComposeFile $ComposeFile -EnvFile $EnvFile -Project $Project -WithSession {
    param($buyer, $buyerId)
    & "$PSScriptRoot/Test-Login.ps1" -Gateway $gatewayOrigin -ComposeFile $ComposeFile -EnvFile $EnvFile -Project $Project -WithSession {
        param($other, $otherId)
        Test-PurchaseFlow
        Test-CampaignFlow
    }
}
