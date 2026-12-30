#requires -Version 7.2
param(
    [scriptblock] $WithSession,
    [string] $Gateway = 'http://127.0.0.1:16085',
    [string[]] $ComposeFile = @((Join-Path $PSScriptRoot '../../deploy/ai/compose.yaml')),
    [string] $EnvFile = '',
    [string] $Project = ''
)
# A disposable local account and channel exercise the actual signed Gateway -> User -> Base Data flow.
$ErrorActionPreference = 'Stop'
$composeArgs = @()
foreach ($cf in $ComposeFile) { $composeArgs += @('-f', $cf) }
if ($EnvFile) { $composeArgs += @('--env-file', $EnvFile) }
if ($Project) { $composeArgs += @('--project-name', $Project) }
function Invoke-LocalAuthSql([string] $sql) {
    $sql | docker compose @composeArgs exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot ai_local_auth'
    if ($LASTEXITCODE) { throw 'Local login fixture failed' }
}
function New-LoginRequest([string] $field, [string] $json, [Security.Cryptography.RSA] $key) {
    $content = [Text.Encoding]::UTF8.GetBytes("$field=$json&code=$code")
    $sign = [Convert]::ToBase64String($key.SignData($content, 'SHA256', [Security.Cryptography.RSASignaturePadding]::Pkcs1))
    return @{code=$code; $field=$json; sign=$sign}
}
function Test-LoginRequest([string] $name, [hashtable] $request, [int] $expected = 0,
                           [hashtable] $headers = @{}, [string] $contentType = 'application/json',
                           [string] $endpoint = 'login') {
    $payload = $request | ConvertTo-Json -Compress
    $response = Invoke-RestMethod "$Gateway/lingcanvas/user/user/$endpoint" -Method Post -ContentType $contentType -Body $payload -Headers $headers -TimeoutSec 30
    if ($expected) {
        if ($response.code -ne $expected -or $response.data.token) {
            throw "$name expected rejection $expected, got $($response.code)"
        }
    } elseif ($response.data.userId -isnot [string] -or $response.data.userId -cne "$id" -or !$response.data.token) {
        throw "$name failed, expected exact string user ID and token, got code $($response.code)"
    } else {
        $session.token = $response.data.token
    }
    Write-Output "PASS: $name"
}
$rsa = [Security.Cryptography.RSA]::Create(2048)
$dataKey = [Security.Cryptography.RSA]::Create(2048)
# Odd, above 2^53, and deliberately not representable as a JS Number.
$id = 992950000000000001L + 2L * [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
$code = "v0$id"
$session = @{code=$code}
$mobile = '19' + $id.ToString().Substring(9)
$password = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(16))
$public = [Convert]::ToBase64String($rsa.ExportSubjectPublicKeyInfo())
$dataPublic = [Convert]::ToBase64String($dataKey.ExportSubjectPublicKeyInfo())
$tokenKey = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(64))
Invoke-LocalAuthSql @"
START TRANSACTION;
INSERT INTO d_channel_data(id,code,sign_public_key,data_public_key,token_secret) VALUES ($id,'$code','$public','$dataPublic','$tokenKey');
INSERT INTO d_user(id,name,mobile,password) VALUES ($id,'AI V0 local test','$mobile','$password');
INSERT INTO d_user_mobile(id,user_id,mobile) VALUES ($id,$id,'$mobile');
COMMIT;
"@
try {
    $body = @{code=$code; mobile=$mobile; password=$password} | ConvertTo-Json -Compress
    $vue = New-LoginRequest businessBody $body $rsa
    Test-LoginRequest 'Vue signed login and lossless string ID' $vue
    if ($WithSession) {
        & $WithSession $session "$id"
        return
    }
    Test-LoginRequest 'V0 signed login and lossless string ID' (New-LoginRequest body $body $rsa)
    Test-LoginRequest 'reject encryption key as signing key' (New-LoginRequest body $body $dataKey) 10000
    Test-LoginRequest 'reject ambiguous body fields' ($vue + @{body=$body}) 10000
    Test-LoginRequest 'reject missing signature' @{code=$code; businessBody=$body} 10000
    Test-LoginRequest 'reject different inner channel' (New-LoginRequest businessBody ($body.Replace($code, 'other')) $rsa) 10000
    Test-LoginRequest 'reject unsigned access' $vue 517 @{no_verify='true'}
    Test-LoginRequest 'reject non-JSON login' $vue 517 @{} 'text/plain'
    $signupBody = @{code=$code; mobile=$mobile; password=$password; operation='register'} | ConvertTo-Json -Compress
    $signup = New-LoginRequest businessBody $signupBody $rsa
    Test-LoginRequest 'reject login signature on registration' $vue 10000 -endpoint 'register/phone'
    Test-LoginRequest 'reject registration signature on login' $signup 10000
    Test-LoginRequest 'reject duplicate mobile registration' $signup 20003 -endpoint 'register/phone'
    $vue.businessBody += ' '
    Test-LoginRequest 'reject modified signed bytes' $vue 10000
} finally {
    $rsa.Dispose()
    $dataKey.Dispose()
    Invoke-LocalAuthSql @"
DELETE FROM d_user_mobile WHERE id=$id AND user_id=$id;
DELETE FROM d_user WHERE id=$id AND mobile='$mobile';
DELETE FROM d_channel_data WHERE id=$id AND code='$code';
"@
    foreach ($pattern in @("*-channel_data_$code", "*-user_login_${code}_$id")) {
        $keys = docker compose @composeArgs exec -T redis redis-cli --scan --pattern $pattern
        foreach ($entry in $keys) {
            if ($entry -like $pattern) {
                $null = docker compose @composeArgs exec -T redis redis-cli DEL $entry
            }
        }
    }
}
