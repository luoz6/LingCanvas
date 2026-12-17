#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string] $ReleaseDirectory,
    [string] $EvidenceFile,
    [switch] $KeepOnFailure
)
$ErrorActionPreference = 'Stop'
$release = (Resolve-Path -LiteralPath $ReleaseDirectory).Path
$manifest = Get-Content -Raw -LiteralPath (Join-Path $release 'release.json') | ConvertFrom-Json
if ($manifest.release -notmatch '^[a-z0-9][a-z0-9_.-]{0,63}$') { throw 'Invalid local release tag.' }
$project = 'lc-v72-' + [Guid]::NewGuid().ToString('N').Substring(0,10)
$tmpRoot = (Resolve-Path -LiteralPath ([IO.Path]::GetTempPath())).Path
$temp = Join-Path $tmpRoot $project
New-Item -ItemType Directory -Path $temp | Out-Null
if (!$IsWindows) { chmod 700 $temp }
Write-Host "Disposable release project $project"
$report = [ordered]@{ release=$manifest.release; recordedAt=[DateTime]::UtcNow.ToString('o'); checks=@(); services=@() }
$started = $false
$done = $false
$listeners = @()
$transport = $null
$client = $null
$certificate = $null

function New-Credential {
    [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
}

function Check([string] $Description, [bool] $Condition) {
    if (!$Condition) { throw $Description }
    $report.checks += $Description
    Write-Host "PASS $Description"
}

function Send-Release([string] $Path, [int] $Expected, [string] $Method = 'GET', [hashtable] $Headers = @{}, $Body = $null) {
    $uri = if ($Path.StartsWith('http://')) { $Path } else { "$origin$Path" }
    $request = [Net.Http.HttpRequestMessage]::new([Net.Http.HttpMethod]::new($Method), $uri)
    try {
        foreach ($key in $Headers.Keys) { $request.Headers.Add($key,[string]$Headers[$key]) }
        if ($null -ne $Body) {
            $raw = $Body | ConvertTo-Json -Depth 8 -Compress
            $request.Content = [Net.Http.StringContent]::new($raw,[Text.Encoding]::UTF8,'application/json')
        }
        $result = $client.Send($request)
        if ([int]$result.StatusCode -ne $Expected) {
            $status = [int]$result.StatusCode
            $result.Dispose()
            throw "$Method $Path received HTTP $status instead of $Expected."
        }
        return $result
    } finally { $request.Dispose() }
}

function Json-Release([string] $Path, [int] $Expected, [string] $Method = 'GET', [hashtable] $Headers = @{}, $Body = $null) {
    $result = Send-Release $Path $Expected $Method $Headers $Body
    try { $result.Content.ReadAsStringAsync().GetAwaiter().GetResult() | ConvertFrom-Json } finally { $result.Dispose() }
}

function Wait-Release([string] $Path, [hashtable] $Headers, [scriptblock] $Condition) {
    $deadline = [DateTime]::UtcNow.AddSeconds(65)
    do {
        $result = Json-Release $Path 200 GET $Headers
        if (& $Condition $result) { return $result }
        Start-Sleep -Milliseconds 500
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Timed out waiting for $Path."
}

try {
    $listeners = 1..2 | ForEach-Object {
        $socket = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
        $socket.Start()
        $socket
    }
    $httpPort = $listeners[0].LocalEndpoint.Port
    $httpsPort = $listeners[1].LocalEndpoint.Port
    $origin = "https://127.0.0.1:$httpsPort"
    foreach ($listener in $listeners) { $listener.Stop() }
    $listeners = @()

    $rsa = [Security.Cryptography.RSA]::Create(2048)
    try {
        $request = [Security.Cryptography.X509Certificates.CertificateRequest]::new('CN=127.0.0.1',$rsa,
            [Security.Cryptography.HashAlgorithmName]::SHA256,[Security.Cryptography.RSASignaturePadding]::Pkcs1)
        $san = [Security.Cryptography.X509Certificates.SubjectAlternativeNameBuilder]::new()
        $san.AddIpAddress([Net.IPAddress]::Loopback)
        $request.CertificateExtensions.Add($san.Build())
        $certificate = $request.CreateSelfSigned([DateTimeOffset]::UtcNow.AddMinutes(-2),[DateTimeOffset]::UtcNow.AddHours(2))
        $certificate.ExportCertificatePem() | Set-Content -LiteralPath "$temp/tls.crt" -Encoding ascii
        $rsa.ExportPkcs8PrivateKeyPem() | Set-Content -LiteralPath "$temp/tls.pem" -Encoding ascii
    } finally { $rsa.Dispose() }
    $signer = [Security.Cryptography.RSA]::Create(2048)
    try {
        $signer.ExportPkcs8PrivateKeyPem() | Set-Content -LiteralPath "$temp/channel.pem" -Encoding ascii
        $signer.ExportSubjectPublicKeyInfoPem() | Set-Content -LiteralPath "$temp/channel.pub.pem" -Encoding ascii
    } finally { $signer.Dispose() }
    if (!$IsWindows) { chmod 600 "$temp/tls.pem"; chmod 644 "$temp/channel.pem" }

    $settings = [ordered]@{
        LC_RELEASE=$manifest.release; LC_RELEASE_VOLUME_PREFIX=$project; LC_WEB_BIND='127.0.0.1'
        LC_HTTP_PORT=$httpPort; LC_HTTPS_PORT=$httpsPort; LC_PUBLIC_ORIGIN=$origin
        LC_TLS_CERT_FILE="$temp/tls.crt"; LC_TLS_KEY_FILE="$temp/tls.pem"
        LC_WEB_CHANNEL_CODE='release-smoke'; LC_WEB_CHANNEL_KEY_FILE="$temp/channel.pem"
        AI_DB_PASSWORD=(New-Credential); AI_AUTH_PASSWORD=(New-Credential); AI_CAMPAIGN_PASSWORD=(New-Credential)
        AI_ORDER_PASSWORD=(New-Credential); AI_PAY_PASSWORD=(New-Credential); AI_CREATION_PASSWORD=(New-Credential)
        AI_INTERNAL_KEY=(New-Credential); AI_OBJECT_ACCESS_KEY='release-smoke'; AI_OBJECT_SECRET_KEY=(New-Credential)
        AI_ENV=$project; AI_BATCH_ENABLED='true'; AI_INBOX_STREAM_ENABLED='true'
        AI_COMMUNITY_ENABLED='false'; AI_OPS_WRITES_ENABLED='false'; AI_RECONCILIATION_ENABLED='false'
    }
    $envFile = "$temp/isolation.env"
    $settings.GetEnumerator() | ForEach-Object { "$($_.Key)=$($_.Value)" } | Set-Content -LiteralPath $envFile -Encoding utf8
    $compose = @('compose','--env-file',$envFile,'-p',$project,'-f',"$release/deploy/ai/compose.yaml",
        '-f',"$release/deploy/ai/compose.production.yaml",'--profile','auth','--profile','ai')
    $config = docker @compose config --format json | ConvertFrom-Json
    if ($LASTEXITCODE) { throw 'Cannot resolve release Compose configuration.' }
    $published = @($config.services.PSObject.Properties | Where-Object { $_.Value.ports })
    Check 'Only the disposable edge publishes loopback ports' ($config.name -ceq $project -and
        $published.Count -eq 1 -and $published[0].Name -ceq 'web' -and
        @($published[0].Value.ports | Where-Object host_ip -ne '127.0.0.1').Count -eq 0 -and
        @($config.volumes.PSObject.Properties | Where-Object { $_.Value.name -notlike "${project}_*" }).Count -eq 0)
    Check 'Compose disables paid paths and mounts no application JAR' ($config.services.creation.environment.AI_WAN_ENABLED -ceq 'false' -and
        $config.services.pay.environment.AI_MOCK_PAYMENT -ceq 'true' -and
        @($config.services.PSObject.Properties | Where-Object { $_.Value.volumes.target -contains '/app.jar' }).Count -eq 0)
    Check 'Preview ports, origin, key files and feature switches match the fixture' (
        $config.services.web.environment.LC_PUBLIC_ORIGIN -ceq $origin -and
        @($config.services.web.ports | Where-Object { $_.published -in "$httpPort","$httpsPort" }).Count -eq 2 -and
        [IO.Path]::GetFullPath($config.secrets.web_channel_key.file) -ceq [IO.Path]::GetFullPath("$temp/channel.pem") -and
        $config.services.creation.environment.AI_BATCH_ENABLED -ceq 'true' -and
        $config.services.creation.environment.AI_INBOX_STREAM_ENABLED -ceq 'true')
    foreach ($image in $manifest.images) {
        $digest = docker image inspect --format '{{.Id}}' $image.tag
        if ($LASTEXITCODE -or $digest -cne $image.id) { throw "Local image differs from the release manifest for $($image.tag)." }
    }

    New-Item -ItemType Directory -Path "$temp/probe" | Out-Null
    $compiler = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/javac' } else { 'javac' }
    & $compiler --release 17 -d "$temp/probe" "$PSScriptRoot/ReleaseRuntimeProbe.java"
    if ($LASTEXITCODE) { throw 'Runtime probe compilation failed.' }
    docker run --rm --network none --entrypoint java --mount "type=bind,source=$temp/probe,target=/probe,readonly" `
        $config.services.creation.image '-Djava.awt.headless=true' '-Duser.timezone=UTC' -cp /probe ReleaseRuntimeProbe
    Check 'Release JRE passed headless image, font, timezone and CA checks' ($LASTEXITCODE -eq 0)

    $started = $true
    & "$release/scripts/ai/Initialize-Release.ps1" -EnvFile $envFile -ChannelPublicKeyFile "$temp/channel.pub.pem" -ProjectName $project
    docker @compose up -d --wait --wait-timeout 180
    if ($LASTEXITCODE) { throw 'Release services did not become healthy.' }
    $report.services = @(docker @compose ps --services --status running)

    $transport = [Net.Http.SocketsHttpHandler]::new()
    $transport.AllowAutoRedirect = $false
    $transport.UseProxy = $false
    $transport.SslOptions.CertificateChainPolicy = [Security.Cryptography.X509Certificates.X509ChainPolicy]::new()
    $transport.SslOptions.CertificateChainPolicy.TrustMode = [Security.Cryptography.X509Certificates.X509ChainTrustMode]::CustomRootTrust
    $null = $transport.SslOptions.CertificateChainPolicy.CustomTrustStore.Add($certificate)
    $client = [Net.Http.HttpClient]::new($transport)
    $client.Timeout = [TimeSpan]::FromSeconds(28)

    $redirect = Send-Release "http://127.0.0.1:$httpPort/demo?step=3" 308
    try { Check 'HTTP redirects to the configured HTTPS origin' ($redirect.Headers.Location.AbsoluteUri -ceq "$origin/demo?step=3") } finally { $redirect.Dispose() }
    $shell = Send-Release '/demo/traces/batch-partial?step=3' 200
    try { Check 'HTTPS serves the SPA deep link' ($shell.Content.Headers.ContentType.MediaType -eq 'text/html') } finally { $shell.Dispose() }
    foreach ($path in '/demo/v1/cases/missing.json','/internal/post-reviews','/actuator/health','/bff/healthz') {
        (Send-Release $path 404).Dispose()
    }
    Check 'Missing JSON, management and internal routes return 404' $true
    (Send-Release '/api/credits' 401 GET @{'X-AI-User'='10';'X-AI-Internal'='spoof'}).Dispose()

    $account = @{mobile=('199'+[Security.Cryptography.RandomNumberGenerator]::GetInt32(10000000,99999999));password=(New-Credential)}
    $registered = Json-Release '/bff/auth/register' 200 POST @{} $account
    $session = Json-Release '/bff/auth/login' 200 POST @{} $account
    Check 'Web channel signs registration and login over HTTPS' ($registered.registered -and $session.token -and $session.code -ceq 'release-smoke')
    $auth = @{code=$session.code;token=$session.token}

    $packages = @(Json-Release '/api/packages' 200)
    $package = $packages[0]
    $purchaseKey = 'release-' + [Guid]::NewGuid().ToString('N')
    $null = Json-Release '/api/purchases' 202 POST ($auth + @{'Idempotency-Key'=$purchaseKey}) @{
        orderType='NORMAL'; packageId=$package.packageId; packageVersion=$package.version
    }
    $order = Wait-Release "/api/purchases/$purchaseKey" $auth { param($item) $item.orderStatus -eq 'PENDING_PAYMENT' }
    $payment = Json-Release "/api/orders/$($order.orderNo)/payments" 200 POST $auth
    $settled = Wait-Release "/api/purchases/$purchaseKey" $auth { param($item) $item.fulfillmentStatus -eq 'GRANTED' }
    $wallet = Json-Release '/api/credits' 200 GET $auth
    Check 'Mock payment grants the purchased credits once' ($payment.paymentNo -and $settled.orderStatus -eq 'PAID' -and
        $wallet.available -eq $package.credits -and $wallet.frozen -eq 0)

    $draft = @{ templateId='1001';templateVersion=1;modelId='301';fields=@{subject='白瓷杯'};styles=@('warm','daylight','minimal') }
    $quote = Json-Release '/api/batches/preview' 200 POST $auth $draft
    $batch = Json-Release '/api/batches' 202 POST ($auth + @{'Idempotency-Key'="batch-$purchaseKey"}) (
        $draft + @{pricingVersion=$quote.pricingVersion;previewHash=$quote.previewHash})
    $created = Wait-Release "/api/batches/$($batch.batchId)" $auth { param($item) $item.pending -eq 0 }
    $wallet = Json-Release '/api/credits' 200 GET $auth
    Check 'Three previewed demo images settle through the released services' ($created.status -eq 'SUCCEEDED' -and
        $created.succeeded -eq 3 -and $wallet.frozen -eq 0 -and $wallet.available -eq ($package.credits - $quote.totalCredits))

    $archivePath = "/api/batches/$($batch.batchId)/archive"
    (Send-Release $archivePath 401).Dispose()
    $archive = Send-Release $archivePath 200 GET $auth
    $stream = [IO.MemoryStream]::new($archive.Content.ReadAsByteArrayAsync().GetAwaiter().GetResult())
    $zip = [IO.Compression.ZipArchive]::new($stream)
    try {
        $png = $zip.GetEntry('01.png').Open()
        try {
            $signature = [byte[]]::new(8)
            $png.ReadExactly($signature)
            Check 'Private ZIP contains three PNGs and a manifest' (($zip.Entries.FullName -join ',') -ceq '01.png,02.png,03.png,manifest.json' -and
                [Convert]::ToHexString($signature) -ceq '89504E470D0A1A0A')
        } finally { $png.Dispose() }
    } finally { $zip.Dispose(); $stream.Dispose(); $archive.Dispose() }

    $sse = [Net.Http.HttpRequestMessage]::new([Net.Http.HttpMethod]::Get,"$origin/api/messages/stream")
    foreach ($key in $auth.Keys) { $sse.Headers.Add($key,[string]$auth[$key]) }
    $sse.Headers.Accept.ParseAdd('text/event-stream')
    $events = $client.Send($sse,[Net.Http.HttpCompletionOption]::ResponseHeadersRead)
    $reader = [IO.StreamReader]::new($events.Content.ReadAsStream())
    $until = [Threading.CancellationTokenSource]::new([TimeSpan]::FromSeconds(42))
    try {
        $snapshot = $false
        $heartbeat = $false
        do {
            $line = $reader.ReadLineAsync($until.Token).AsTask().GetAwaiter().GetResult()
            if ($null -eq $line) { break }
            if ($line -eq 'event:snapshot' -or $line -eq 'event: snapshot') { $snapshot = $true }
            if ($line -match '^:\s*heartbeat\s*$') { $heartbeat = $true }
        } until ($snapshot -and $heartbeat)
        Check 'SSE snapshot and heartbeat arrive through the unbuffered HTTPS proxy' ($events.IsSuccessStatusCode -and
            $events.Content.Headers.ContentType.MediaType -eq 'text/event-stream' -and $snapshot -and $heartbeat)
    } finally { $until.Dispose(); $reader.Dispose(); $events.Dispose(); $sse.Dispose() }

    $ids = @(docker @compose ps -q)
    $report.runtime = @(docker stats --no-stream --format '{{json .}}' $ids | ForEach-Object {
        $row = $_ | ConvertFrom-Json
        [ordered]@{ name=$row.Name; memory=$row.MemUsage; cpu=$row.CPUPerc; processes=$row.PIDs }
    })
    $report.creationJreBytes = ($manifest.images | Where-Object tag -ceq $config.services.creation.image).bytes
    $releaseManifest = Json-Release '/demo/v1/manifest.json' 200
    docker @compose stop gateway | Out-Host
    if ($LASTEXITCODE) { throw 'Could not stop the disposable gateway.' }
    $static = Json-Release '/demo/v1/cases/batch-partial.json' 200
    Check 'Static showcase is readable after the gateway stops' ($releaseManifest.schemaVersion -eq 1 -and $static.assertions.available -eq 80)
    $done = $true
} finally {
    foreach ($listener in $listeners) { $listener.Stop() }
    if ($client) { $client.Dispose() } elseif ($transport) { $transport.Dispose() }
    if ($certificate) { $certificate.Dispose() }
    if ($started -and ($done -or !$KeepOnFailure)) {
        docker @compose down --volumes --remove-orphans | Out-Host
        if ($LASTEXITCODE) { Write-Warning "Could not remove disposable project $project." }
    }
    if ($done -or !$KeepOnFailure) {
        $resolved = (Resolve-Path -LiteralPath $temp).Path
        if ([IO.Path]::GetRelativePath($tmpRoot,$resolved) -ceq $project) {
            Remove-Item -LiteralPath $resolved -Recurse -Force
        }
    } else { Write-Host "Fixture retained at $temp" }
}
if ($EvidenceFile) { $report | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $EvidenceFile -Encoding utf8 }
