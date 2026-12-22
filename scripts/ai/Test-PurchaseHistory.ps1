#requires -Version 7.2
# Use a disposable Compose project. The fixture keeps trade rows for inspection.
param(
    [string] $Gateway = 'http://127.0.0.1:16085',
    [switch] $VerifyOrderOutage
)
$ErrorActionPreference = 'Stop'
$compose = Join-Path $PSScriptRoot '../../deploy/ai/compose.yaml'

function Invoke-HistoryApi([string] $path, [hashtable] $auth = @{}, [string] $method = 'GET',
                           [int] $expected = 200, $body = $null) {
    $options = @{
        Uri="$Gateway$path"; Method=$method; Headers=$auth; SkipHttpErrorCheck=$true; TimeoutSec=15
    }
    if ($null -ne $body) {
        $options.ContentType = 'application/json'
        $options.Body = $body | ConvertTo-Json -Compress
    }
    $response = Invoke-RestMethod @options -StatusCodeVariable status -ResponseHeadersVariable headers
    if ($status -ne $expected) { throw "$method $path returned $status, expected $expected" }
    if ($path.StartsWith('/api/purchases?') -and $status -eq 400) {
        if ($response.code -ne 'INVALID_CURSOR' -or $response.traceId -cne $headers['X-Trace-Id'][0]) {
            throw 'Cursor failure has an unexpected code or trace ID'
        }
    }
    return $response
}

function Invoke-HistorySql([string] $sql) {
    $sql | docker compose -f $compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -BN'
    if ($LASTEXITCODE) { throw 'Purchase history fixture SQL failed' }
}

function Wait-HistoryOrder([string] $requestId, [string] $state, [hashtable] $auth) {
    $deadline = [DateTime]::UtcNow.AddSeconds(40)
    do {
        $order = Invoke-HistoryApi "/api/purchases/$requestId" $auth
        if ($order.orderStatus -eq $state -or $order.fulfillmentStatus -eq $state) { return $order }
        Start-Sleep -Milliseconds 350
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Timed out waiting for order state $state"
}

& "$PSScriptRoot/Test-Login.ps1" -Gateway $Gateway -WithSession {
    param($buyer, $buyerId)
    & "$PSScriptRoot/Test-Login.ps1" -Gateway $Gateway -WithSession {
        param($stranger, $strangerId)
        $null = Invoke-HistoryApi '/api/purchases' @{'X-AI-User'=$buyerId} GET 401
        $package = @(Invoke-HistoryApi '/api/packages')[0]
        if ($buyerId -notmatch '^[0-9]+$' -or $package.packageId -notmatch '^[0-9]+$') { throw 'Invalid fixture IDs' }
        $normalKey = "normal-$buyerId"
        $flashKey = "flash-$buyerId"
        $pendingKey = "pending-$buyerId"
        $campaign = $buyerId
        $null = Invoke-HistorySql @"
INSERT INTO ai_campaign_db.campaign(initial_mode,campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
VALUES ('MYSQL',$campaign,$($package.packageId),$($package.version),UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,
        UTC_TIMESTAMP(3)+INTERVAL 10 MINUTE,'ACTIVE',1,1,1);
"@
        $normal = Invoke-HistoryApi '/api/purchases' ($buyer + @{'Idempotency-Key'=$normalKey}) POST 202 @{
            orderType='NORMAL'; packageId=$package.packageId; packageVersion=$package.version
        }
        $order = Wait-HistoryOrder $normalKey PENDING_PAYMENT $buyer
        $null = Invoke-HistoryApi "/api/orders/$($order.orderNo)/payments" $buyer POST
        $paid = Wait-HistoryOrder $normalKey GRANTED $buyer
        $flash = Invoke-HistoryApi '/api/purchases' ($buyer + @{'Idempotency-Key'=$flashKey}) POST 202 @{
            orderType='SECKILL'; campaignId="$campaign"; packageId=$package.packageId
            packageVersion=$package.version; campaignPriceFen=1
        }
        $flashOrder = Wait-HistoryOrder $flashKey PENDING_PAYMENT $buyer
        # Persist a purchase without a creation event so the ACCEPTED state stays stable during the test.
        $null = Invoke-HistorySql @"
INSERT INTO ai_campaign_db.purchase_request(purchase_no,user_id,request_id,payload_hash,order_type,package_id,snapshot)
VALUES ($buyerId,$buyerId,'$pendingKey',UNHEX(REPEAT('00',32)),'NORMAL',$($package.packageId),
        JSON_OBJECT('amountFen',$($package.priceFen),'credits',$($package.credits)));
"@
        $first = Invoke-HistoryApi '/api/purchases?limit=2' $buyer
        $second = Invoke-HistoryApi "/api/purchases?cursor=$($first.nextCursor)" $buyer
        if ($first.items.Count -ne 2 -or !$first.nextCursor -or $second.items.Count -ne 1 -or $second.nextCursor) {
            throw 'Invalid purchase history pagination'
        }
        $rows = @($first.items) + @($second.items)
        if (($rows.requestId -join ',') -cne "$pendingKey,$flashKey,$normalKey" -or
            $rows[0].orderStatus -ne 'ACCEPTED' -or $rows[0].orderNo -or
            $rows[1].orderType -ne 'SECKILL' -or $rows[1].amountFen -ne 1 -or
            $rows[1].purchaseNo -cne $flash.purchaseNo -or $rows[1].orderNo -cne $flashOrder.orderNo -or
            $rows[2].purchaseNo -cne $normal.purchaseNo -or $rows[2].orderNo -cne $paid.orderNo -or
            $rows[2].orderNo -isnot [string] -or $rows[2].fulfillmentStatus -ne 'GRANTED') {
            throw 'History did not match the accepted requests and order facts'
        }
        $foreign = $stranger + @{'X-AI-User'=$buyerId}
        if ((Invoke-HistoryApi "/api/purchases?userId=$buyerId" $foreign).items.Count -ne 0) {
            throw 'History accepted another account ID'
        }
        $null = Invoke-HistoryApi "/api/purchases?cursor=$($first.nextCursor)" $foreign GET 400
        $replacement = if ($first.nextCursor.StartsWith('A')) { 'B' } else { 'A' }
        $null = Invoke-HistoryApi "/api/purchases?cursor=$replacement$($first.nextCursor.Substring(1))" $buyer GET 400
        $null = Invoke-HistoryApi "/api/purchases/$normalKey" $foreign GET 404
        Write-Output 'PASS: normal paid, flash pending and accepted history, pagination, trace IDs and account isolation'

        if ($VerifyOrderOutage) {
            try {
                docker compose -f $compose stop order | Out-Null
                if ($LASTEXITCODE) { throw 'Could not stop the disposable Order service' }
                $degraded = Invoke-HistoryApi '/api/purchases' $buyer
                if ($degraded.items.Count -ne 3 -or @($degraded.items | Where-Object {
                    $_.lookupStatus -ne 'UNAVAILABLE' -or $_.orderStatus -or $_.fulfillmentStatus -or $_.orderNo
                }).Count) {
                    throw 'An unavailable Order service produced misleading states'
                }
            } finally {
                docker compose -f $compose --profile ai up -d --no-deps --wait --wait-timeout 90 order | Out-Null
                if ($LASTEXITCODE) { throw 'Could not restart the disposable Order service' }
            }
            $recovered = (Invoke-HistoryApi '/api/purchases' $buyer).items
            if ($recovered[0].orderStatus -ne 'ACCEPTED' -or $recovered[2].fulfillmentStatus -ne 'GRANTED') {
                throw 'Order facts were not restored after recovery'
            }
            Write-Output 'PASS: Order outage preserved requests and recovery restored facts'
        }
    }
}
