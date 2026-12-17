#requires -Version 7.2
# Use a disposable local stack with AI_BATCH_ENABLED=true and AI_INBOX_STREAM_ENABLED=true.
# PeerCreation, when supplied, points to a second Creation instance sharing the same MySQL and Redis.
param(
    [string] $Gateway = 'http://127.0.0.1:16085',
    [string] $PeerCreation
)
$ErrorActionPreference = 'Stop'
if ($PeerCreation -and !$env:AI_INTERNAL_KEY) { throw 'Set the test stack internal key to test the peer instance' }
$stack = Join-Path $PSScriptRoot '../../deploy/ai/compose.yaml'

function Inbox-Request([string] $Path, [int] $Status, [hashtable] $Headers = @{},
                       [string] $Method = 'GET', $Body = $null) {
    $options = @{Uri="$Gateway$Path";Headers=$Headers;Method=$Method;TimeoutSec=20;SkipHttpErrorCheck=$true}
    if ($null -ne $Body) {
        $options.Body = $Body | ConvertTo-Json -Depth 8 -Compress
        $options.ContentType = 'application/json; charset=utf-8'
    }
    $result = Invoke-WebRequest @options
    if ($result.StatusCode -ne $Status) { throw "$Method $Path returned $($result.StatusCode), expected $Status" }
    return $result.Content | ConvertFrom-Json
}

function Open-InboxStream([string] $Server, [hashtable] $Headers) {
    $request = [Net.Http.HttpRequestMessage]::new('GET',"$Server/api/messages/stream")
    foreach ($key in $Headers.Keys) { $request.Headers.Add($key,[string]$Headers[$key]) }
    $request.Headers.Accept.ParseAdd('text/event-stream')
    $requests.Add($request)
    return $client.SendAsync($request,[Net.Http.HttpCompletionOption]::ResponseHeadersRead)
}

function Read-InboxEvent([IO.StreamReader] $Reader, [string] $Expected, [int] $Seconds = 15) {
    $deadline = [Threading.CancellationTokenSource]::new([TimeSpan]::FromSeconds($Seconds))
    try {
        $kind = ''
        $data = ''
        do {
            $line = $Reader.ReadLineAsync($deadline.Token).AsTask().GetAwaiter().GetResult()
            if ($null -eq $line) { throw "Stream closed before $Expected" }
            if ($line.StartsWith('event:')) { $kind = $line.Substring(6).Trim() }
            if ($line.StartsWith('data:')) { $data = $line.Substring(5).Trim() }
            if (!$line) {
                if ($kind -ceq $Expected) { return $data | ConvertFrom-Json }
                $kind = ''; $data = ''
            }
        } while ($true)
    } finally { $deadline.Dispose() }
}

$null = Inbox-Request '/api/messages' 401
$null = Inbox-Request '/api/messages/stream' 401
& "$PSScriptRoot/Test-Login.ps1" -Gateway $Gateway -WithSession {
    param($session,$userId)
    if ($userId -notmatch '^[1-9][0-9]{0,18}$') { throw 'Invalid inbox fixture user' }
    "INSERT INTO ai_creation_db.credit_account(user_id,available,granted) VALUES ($userId,100,100)" |
        docker compose -f $stack exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot'
    if ($LASTEXITCODE) { throw 'Could not fund the disposable inbox owner' }

    $handler = [Net.Http.SocketsHttpHandler]::new()
    $handler.UseProxy = $false
    $handler.MaxResponseDrainSize = 0
    $client = [Net.Http.HttpClient]::new($handler)
    $client.Timeout = [TimeSpan]::FromSeconds(30)
    $requests = [Collections.Generic.List[Net.Http.HttpRequestMessage]]::new()
    $responses = [Collections.Generic.List[Net.Http.HttpResponseMessage]]::new()
    $readers = [Collections.Generic.List[IO.StreamReader]]::new()
    try {
        $attempts = @((Open-InboxStream $Gateway $session),(Open-InboxStream $Gateway $session))
        if ($PeerCreation) {
            $attempts += Open-InboxStream $PeerCreation @{'X-AI-Internal'=$env:AI_INTERNAL_KEY;'X-AI-User'=$userId}
        } else { $attempts += Open-InboxStream $Gateway $session }
        foreach ($attempt in $attempts) { $responses.Add($attempt.GetAwaiter().GetResult()) }
        $open = @($responses | Where-Object StatusCode -eq 200)
        $limited = @($responses | Where-Object StatusCode -eq 429)
        if ($open.Count -ne 2 -or $limited.Count -ne 1 -or !$limited[0].Headers.RetryAfter) {
            throw "Expected SSE statuses 200/200/429, got $($responses.StatusCode -join '/')"
        }
        foreach ($response in $open) {
            if ($response.Content.Headers.ContentType.MediaType -ne 'text/event-stream') { throw 'Missing SSE content type' }
            $reader = [IO.StreamReader]::new($response.Content.ReadAsStream())
            $readers.Add($reader)
            if ((Read-InboxEvent $reader 'snapshot').unreadCount -ne 0) { throw 'Unexpected unread count at connection open' }
        }

        $draft = @{templateId='1001';templateVersion=1;modelId='301';fields=@{subject='白瓷杯'};styles=@('warm','minimal','daylight')}
        $quote = Inbox-Request '/api/batches/preview' 200 $session 'POST' $draft
        $batch = Inbox-Request '/api/batches' 202 ($session+@{'Idempotency-Key'=[guid]::NewGuid().ToString('N')}) 'POST' (
            $draft + @{pricingVersion=$quote.pricingVersion;previewHash=$quote.previewHash})
        $event = Read-InboxEvent $readers[0] 'inbox' 30
        $first = Inbox-Request '/api/messages' 200 $session
        if ($first.unreadCount -ne 1 -or $first.items.Count -ne 1 -or $first.items[0].kind -cne 'BATCH_RESULT' -or
                $first.items[0].target.id -cne $batch.batchId -or $event.messageId -cne $first.items[0].messageId) {
            throw 'SSE hint and deduplicated batch message disagree'
        }
        $messageId = $first.items[0].messageId
        & "$PSScriptRoot/Test-Login.ps1" -Gateway $Gateway -WithSession {
            param($other,$otherId)
            if ((Inbox-Request '/api/messages' 200 $other).items.Count -ne 0) { throw 'Viewer could see owner messages' }
            $null = Inbox-Request "/api/messages/$messageId/read" 404 $other 'PUT'
        }
        $read = Inbox-Request "/api/messages/$messageId/read" 200 $session 'PUT'
        $retry = Inbox-Request "/api/messages/$messageId/read" 200 $session 'PUT'
        if (!$read.readAt -or $read.readAt -cne $retry.readAt -or $retry.unreadCount -ne 0 -or
                (Inbox-Request '/api/messages?unreadOnly=true' 200 $session).items.Count -ne 0) {
            throw 'Idempotent read or unread filter failed'
        }

        $readers[0].Dispose()
        $open[0].Dispose()
        $until = [DateTime]::UtcNow.AddSeconds(50)
        do {
            $replacement = (Open-InboxStream $Gateway $session).GetAwaiter().GetResult()
            $responses.Add($replacement)
            if ($replacement.StatusCode -eq 200) { break }
            if ($replacement.StatusCode -ne 429) { throw 'Unexpected reconnect status' }
            $replacement.Dispose()
            Start-Sleep -Seconds 2
        } while ([DateTime]::UtcNow -lt $until)
        if ($replacement.StatusCode -ne 200) { throw 'Disconnected stream did not release its lease' }
        $reader = [IO.StreamReader]::new($replacement.Content.ReadAsStream())
        $readers.Add($reader)
        if ((Read-InboxEvent $reader 'snapshot').unreadCount -ne 0) { throw 'Reconnected stream did not sync unread count' }
        if ((Inbox-Request '/api/messages' 200 $session).items[0].readAt -cne $read.readAt) {
            throw 'Authoritative inbox could not restore read state after reconnect'
        }
    } finally {
        foreach ($reader in $readers) { $reader.Dispose() }
        foreach ($response in $responses) { $response.Dispose() }
        foreach ($request in $requests) { $request.Dispose() }
        $client.Dispose()
    }
}
Write-Output 'PASS: SSE lease quota, push, one batch notification, account isolation, idempotent read, disconnect and reconnect'
