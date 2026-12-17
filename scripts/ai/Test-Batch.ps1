#requires -Version 7.2
# Run against a local test stack with AI_BATCH_ENABLED=true. Only the demo model is used.
param([string] $Gateway = 'http://127.0.0.1:16085')
$ErrorActionPreference = 'Stop'
$stack = Join-Path $PSScriptRoot '../../deploy/ai/compose.yaml'

function Read-Batch([string] $Path, [int] $Status, [hashtable] $Headers = @{}, [string] $Method = 'GET', $Body = $null) {
    $request = @{ Uri = "$Gateway$Path"; Headers = $Headers; Method = $Method; TimeoutSec = 20; SkipHttpErrorCheck = $true }
    if ($null -ne $Body) {
        $request.Body = $Body | ConvertTo-Json -Compress
        $request.ContentType = 'application/json; charset=utf-8'
    }
    $result = Invoke-WebRequest @request
    $json = $result.Content | ConvertFrom-Json
    if ($result.StatusCode -ne $Status) { throw "$Method $Path returned $($result.StatusCode), expected $Status ($($json.code))" }
    if ($Status -ge 400 -and $json.traceId -cne @($result.Headers['X-Trace-Id'])[0]) { throw "Trace mismatch on $Path" }
    return $json
}

$anonymous = Read-Batch '/api/batches/1' 401
if ($anonymous.code -ne 'UNAUTHORIZED') { throw 'Expected authentication before reading a batch' }

& "$PSScriptRoot/Test-Login.ps1" -Gateway $Gateway -WithSession {
    param($session, $userId)
    if ($userId -notmatch '^[1-9][0-9]{0,18}$') { throw 'Invalid fixture user ID' }
    $draft = @{ templateId = '1001'; templateVersion = 1; modelId = '301'
        fields = @{ subject = '白瓷杯' }; styles = @('warm', 'daylight', 'minimal') }
    $quote = Read-Batch '/api/batches/preview' 200 $session 'POST' $draft
    $payload = $draft + @{ pricingVersion = $quote.pricingVersion; previewHash = $quote.previewHash }
    $requestId = 'smoke-' + [guid]::NewGuid().ToString('N')
    $headers = $session + @{'Idempotency-Key' = $requestId}
    $poor = Read-Batch '/api/batches' 409 $headers 'POST' $payload
    if ($poor.code -ne 'INSUFFICIENT_CREDITS') { throw "Expected insufficient credits, got $($poor.code)" }
    $null = Read-Batch "/api/batches/by-request/$requestId" 404 $session

    $grant = 100 + [long] $quote.totalCredits
    "INSERT INTO ai_creation_db.credit_account(user_id,available,granted) VALUES ($userId,$grant,$grant)" |
        docker compose -f $stack exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot'
    if ($LASTEXITCODE) { throw 'Could not fund the disposable test account' }
    $accepted = Read-Batch '/api/batches' 202 $headers 'POST' $payload
    $retry = Read-Batch '/api/batches' 202 $headers 'POST' $payload
    $recovery = Read-Batch "/api/batches/by-request/$requestId" 200 $session
    if ($accepted.batchId -cne $retry.batchId -or $accepted.batchId -cne $recovery.batchId -or
            $accepted.items.Count -ne 3 -or $accepted.totalCredits -ne $quote.totalCredits) {
        throw 'Batch replay changed the original mapping or quote'
    }
    $final = $null
    $deadline = [DateTime]::UtcNow.AddSeconds(35)
    do {
        $final = Read-Batch "/api/batches/$($accepted.batchId)" 200 $session
        if ($final.pending -eq 0) { break }
        Start-Sleep -Milliseconds 500
    } while ([DateTime]::UtcNow -lt $deadline)
    if ($final.status -ne 'SUCCEEDED' -or $final.succeeded -ne 3 -or $final.frozenCredits -ne 0 -or
            $final.consumedCredits -ne $accepted.totalCredits) {
        throw "Demo settlement failed ($($final.status))"
    }
    $wallet = Read-Batch '/api/credits' 200 $session
    if ($wallet.available -ne 100 -or $wallet.frozen -ne 0 -or $wallet.consumed -ne $accepted.totalCredits) {
        throw 'Wallet disagrees with settled batch'
    }

    $batchPage = Read-Batch '/api/batches?limit=1' 200 $session
    $assetPage = Read-Batch '/api/assets?limit=1' 200 $session
    if ($batchPage.items[0].batchId -cne $accepted.batchId -or $assetPage.items[0].batchId -cne $accepted.batchId -or
            !$assetPage.nextCursor) { throw 'Batch or asset list did not return the new work' }
    $next = Read-Batch "/api/assets?limit=1&cursor=$($assetPage.nextCursor)" 200 $session
    if ($next.items.Count -ne 1 -or $next.items[0].assetId -ceq $assetPage.items[0].assetId) {
        throw 'Asset cursor did not advance'
    }
    $wrongScope = Read-Batch "/api/batches?cursor=$($assetPage.nextCursor)" 400 $session
    if ($wrongScope.code -ne 'INVALID_CURSOR') { throw 'Cursor was accepted by the wrong endpoint' }

    $task = $final.items[0]
    $recipe = Read-Batch "/api/tasks/$($task.taskId)/recipe" 200 $session
    $fromAsset = Read-Batch "/api/assets/$($task.assetId)/recipe" 200 $session
    if ($recipe.style -cne 'warm' -or $recipe.width -ne 768 -or $recipe.workspace -or
            $fromAsset.taskId -cne $task.taskId -or $fromAsset.recipe.prompt -cne $recipe.prompt) {
        throw 'Recipe did not match the owned batch item'
    }

    $archivePath = "/api/batches/$($accepted.batchId)/archive"
    $null = Read-Batch $archivePath 401
    $archiveFile = New-TemporaryFile
    try {
        Invoke-WebRequest "$Gateway$archivePath" -Headers $session -TimeoutSec 30 -OutFile $archiveFile.FullName
        $zip = [IO.Compression.ZipFile]::OpenRead($archiveFile.FullName)
        try {
            $names = @($zip.Entries | ForEach-Object FullName)
            if (($names -join ',') -cne '01.png,02.png,03.png,manifest.json') { throw 'Unexpected ZIP entry list' }
            $reader = [IO.StreamReader]::new($zip.GetEntry('manifest.json').Open())
            try { $manifest = $reader.ReadToEnd() | ConvertFrom-Json } finally { $reader.Dispose() }
            if ($manifest.batchId -cne $accepted.batchId -or $manifest.items.Count -ne 3 -or $manifest.succeeded -ne 3) {
                throw 'ZIP manifest did not match batch details'
            }
            $png = $zip.GetEntry('01.png').Open()
            try {
                $signature = [byte[]]::new(8)
                $png.ReadExactly($signature)
                if ([Convert]::ToHexString($signature) -cne '89504E470D0A1A0A') { throw 'ZIP entry is not a PNG' }
            } finally { $png.Dispose() }
        } finally { $zip.Dispose() }
    } finally { Remove-Item -LiteralPath $archiveFile.FullName }

    $cancelled = Read-Batch "/api/batches/$($accepted.batchId)/cancel" 200 $session 'POST'
    if ($cancelled.status -cne 'SUCCEEDED' -or $cancelled.consumedCredits -ne $final.consumedCredits) {
        throw 'Cancellation modified a settled batch'
    }

    & "$PSScriptRoot/Test-Login.ps1" -Gateway $Gateway -WithSession {
        param($otherSession, $otherUserId)
        $null = Read-Batch "/api/batches/$($accepted.batchId)" 404 $otherSession
        $null = Read-Batch "/api/tasks/$($task.taskId)/recipe" 404 $otherSession
        $null = Read-Batch $archivePath 404 $otherSession
        $otherCursor = Read-Batch "/api/assets?cursor=$($assetPage.nextCursor)" 400 $otherSession
        if ($otherCursor.code -ne 'INVALID_CURSOR') { throw 'Cursor was accepted for another owner' }
    }
}
Write-Output 'PASS: authorization, wallet rollback, replay, demo settlement, pagination, recipes, cancellation and private ZIP'
