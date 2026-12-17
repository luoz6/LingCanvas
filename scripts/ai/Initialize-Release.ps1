#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string] $EnvFile,
    [Parameter(Mandatory)][string] $ChannelPublicKeyFile,
    [ValidatePattern('^[a-z0-9][a-z0-9_-]+$')][string] $ProjectName = 'lingcanvas-ai-release'
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot/../..").Path
$configPaths = @(
    'compose','--env-file',(Resolve-Path -LiteralPath $EnvFile).Path,'-p',$ProjectName,
    '-f',"$root/deploy/ai/compose.yaml",'-f',"$root/deploy/ai/compose.production.yaml",
    '--profile','auth','--profile','ai'
)
$config = docker @configPaths config --format json | ConvertFrom-Json
if ($LASTEXITCODE -or !$config) { throw 'Release Compose configuration is invalid.' }
$prefix = $config.volumes.'mysql-data'.name
if ($prefix -eq 'lingcanvas-ai-v0_mysql-data' -or $ProjectName -eq 'lingcanvas-ai-v0') {
    throw 'Use a separate release project and data volumes.'
}
$edge = [uri]$config.services.web.environment.LC_PUBLIC_ORIGIN
if (!$edge.IsAbsoluteUri -or $edge.Scheme -ne 'https' -or !$edge.Host -or $edge.UserInfo -or
        $edge.AbsolutePath -ne '/' -or $edge.Query -or $edge.Fragment -or $edge.OriginalString.EndsWith('/')) {
    throw 'LC_PUBLIC_ORIGIN must be an HTTPS origin without a trailing slash.'
}
$channel = $config.services.'web-auth'.environment.LINGCANVAS_CHANNEL_CODE
if ($channel -notmatch '^[a-zA-Z0-9_-]{1,50}$') { throw 'Invalid web channel code.' }

$rsa = [Security.Cryptography.RSA]::Create()
try {
    $pem = Get-Content -Raw -LiteralPath $ChannelPublicKeyFile
    if ($pem -notmatch '^\s*-----BEGIN (RSA )?PUBLIC KEY-----') { throw 'Provide a public PEM key.' }
    $rsa.ImportFromPem($pem)
    if ($rsa.KeySize -lt 2048) { throw 'RSA public key must be at least 2048 bits.' }
    $publicKey = [Convert]::ToBase64String($rsa.ExportSubjectPublicKeyInfo())
} finally { $rsa.Dispose() }

function Sql-Literal([string] $Value) {
    if (!$Value -or $Value -match '[\x00-\x1f\x7f]') { throw 'Missing credential or unsupported control character.' }
    return "'" + $Value.Replace("'","''") + "'"
}

$credentials = [ordered]@{
    auth = $config.services.user.environment.SPRING_DATASOURCE_PASSWORD
    campaign = $config.services.campaign.environment.AI_SERVICE_PASSWORD
    order = $config.services.order.environment.AI_SERVICE_PASSWORD
    pay = $config.services.pay.environment.AI_SERVICE_PASSWORD
    creation = $config.services.creation.environment.AI_SERVICE_PASSWORD
}
$null = Sql-Literal $config.services.mysql.environment.MYSQL_ROOT_PASSWORD
$null = Sql-Literal $config.services.gateway.environment.AI_INTERNAL_KEY
$null = Sql-Literal $config.services.'object-store'.environment.MINIO_ROOT_USER
$null = Sql-Literal $config.services.'object-store'.environment.MINIO_ROOT_PASSWORD
$statement = [Collections.Generic.List[string]]::new()
$statement.Add("SET SESSION sql_mode='NO_BACKSLASH_ESCAPES';")
foreach ($entry in $credentials.GetEnumerator()) {
    $name = $entry.Key
    $db = if ($name -eq 'auth') { 'ai_local_auth' } else { "ai_${name}_db" }
    $secret = Sql-Literal $entry.Value
    $statement.Add("CREATE USER IF NOT EXISTS 'ai_$name'@'%' IDENTIFIED BY $secret;")
    $statement.Add("GRANT SELECT, INSERT, UPDATE, DELETE ON $db.* TO 'ai_$name'@'%';")
}
$id = 992000000000000000L + [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
$tokenSecret = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(64))
$statement.Add(@"
USE ai_local_auth;
INSERT INTO d_channel_data(id,name,code,sign_public_key,token_secret)
SELECT $id,'LingCanvas Web','$channel','$publicKey','$tokenSecret'
WHERE NOT EXISTS (SELECT 1 FROM d_channel_data WHERE code='$channel');
SELECT COUNT(*) FROM d_channel_data WHERE code='$channel' AND sign_public_key='$publicKey' AND status=1;
"@)

docker @configPaths run --rm --no-deps --user 0 --entrypoint chown broker 3000:3000 /home/rocketmq/store
if ($LASTEXITCODE) { throw 'Could not initialize the release broker volume.' }
docker @configPaths up -d --wait --wait-timeout 240 mysql redis campaign-redis namesrv broker proxy object-store
if ($LASTEXITCODE) { throw 'Release infrastructure did not become healthy.' }

$schema = @"
SELECT COUNT(*) FROM information_schema.columns
WHERE (table_schema='ai_creation_db' AND table_name='community_post' AND column_name='author_listed')
   OR (table_schema='ai_creation_db' AND table_name='reconcile_case' AND column_name='evidence_at');
"@
$latest = $schema | docker @configPaths exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -N -B -uroot'
if ($LASTEXITCODE -or $latest -ne '2') {
    throw 'Existing MySQL volume needs the release schema migrations before services can start.'
}
$count = $statement -join "`n" | docker @configPaths exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -N -B --default-character-set=utf8mb4 -uroot' 2>$null
if ($LASTEXITCODE -or $count -ne '1') { throw 'Database grants or web channel initialization failed. Verify the configured public key and credentials.' }

$topics = docker @configPaths exec -T broker sh mqadmin topicList -n namesrv:9876
if ($LASTEXITCODE) { throw 'Unable to list release topics.' }
foreach ($topic in 'ai-order-create','ai-order-terminate','ai-order-expire','ai-payment-close-requested',
        'ai-payment-closed','ai-order-closed','ai-payment-confirmed','ai-order-paid','ai-credit-granted','ai-task-ready') {
    if ($topics -contains $topic) { continue }
    $type = if ($topic -eq 'ai-order-expire') { 'DELAY' } else { 'NORMAL' }
    $result = docker @configPaths exec -T broker sh mqadmin updateTopic -n namesrv:9876 -b 127.0.0.1:10911 -t $topic -r 2 -w 2 -a "+message.type=$type"
    if ($LASTEXITCODE -or !($result -match 'success')) { throw "Could not configure release topic $topic." }
}
Write-Output "Release infrastructure ready for $ProjectName."
