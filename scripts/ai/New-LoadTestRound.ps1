#requires -Version 7.2
# Create only the isolated env and argument arrays. Never touches a running stack.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string] $Worktree,
    [Parameter(Mandatory)][ValidateSet('benchmark-a','control-b-only','candidate-b')][string] $Variant,
    [Parameter(Mandatory)][string] $Directory,
    [ValidateSet('L','G03','P')][string] $Profile = 'L',
    [ValidateSet(1,4,8,16,24,32)][int] $Batch = 32,
    [switch] $Soak,
    [string] $ReleaseEnv
)
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path "$PSScriptRoot/../..").Path
$deploy = "$repo/deploy/ai"
$wt = (Resolve-Path -LiteralPath $Worktree).Path.Replace('\','/')
$revision = @{ 'benchmark-a'='ea162067615234a31215ce2ebfbbf5b4598b5b5d'
    'control-b-only'='fdd42f7345b64abf95466170bb9d2d7575332792'
    'candidate-b'='1943967cf9bef0c55f60c7a11f4ddf05b69bbf71' }
$head = git -C $wt rev-parse HEAD
if ($LASTEXITCODE -or $head -ne $revision[$Variant]) { throw "Unexpected $Variant revision" }
$changes = git -C $wt status --porcelain --untracked-files=no
if ($LASTEXITCODE -or $changes) { throw 'Use an unmodified business worktree' }
$dir = [IO.Path]::GetFullPath($Directory, $PWD.Path)
foreach ($root in @($repo,$wt)) {
    $relative = [IO.Path]::GetRelativePath($root, $dir)
    if (![IO.Path]::IsPathRooted($relative) -and $relative -notmatch '^\.\.([\\/]|$)') {
        throw 'Use a private round directory outside the source trees'
    }
}
if (Test-Path -LiteralPath $dir) { throw 'Use a new directory for every round' }
if ($Profile -eq 'G03' -and ($Variant -ne 'candidate-b' -or $Soak)) { throw 'G03 requires the default candidate stack' }
$project = 'v92-qa-' + [guid]::NewGuid().ToString('N').Substring(0,12)
$files = @("$deploy/compose.yaml")
$template = "$deploy/isolated.env.example"
if ($Profile -eq 'P') {
    if (!$ReleaseEnv) { throw 'Provide a dedicated QA copy of production.env.example with test release, TLS and channel settings' }
    $template = $ReleaseEnv
    $files += @("$deploy/compose.production.yaml","$deploy/compose.isolated-prod.yaml","$deploy/compose.isolated-probe.yaml")
} else {
    $files += "$deploy/compose.isolated.yaml"
    if ($Profile -eq 'G03') { $files += "$deploy/compose.isolated-smoke.yaml" }
}
$values = [ordered]@{}
foreach ($line in (Get-Content -LiteralPath $template)) {
    if ($line -match '^([A-Z][A-Z0-9_]*)=(.*)$') { $values[$Matches[1]] = $Matches[2] }
}
if ($Profile -eq 'P') {
    foreach ($key in 'LC_TLS_CERT_FILE','LC_TLS_KEY_FILE','LC_WEB_CHANNEL_KEY_FILE') {
        if (!(Test-Path -LiteralPath $values[$key] -PathType Leaf)) { throw "Missing QA file $key" }
        $values[$key] = (Resolve-Path -LiteralPath $values[$key]).Path.Replace('\','/')
    }
    $values.LC_HTTP_PORT = 28080
    $values.LC_HTTPS_PORT = 28443
    $values.LC_RELEASE_VOLUME_PREFIX = $project
}
$values.COMPOSE_PROJECT_NAME = $project
$values.LC_VOLUME_PREFIX = $project
$values.LC_WORKTREE_DIR = $wt
$values.AI_OBJECT_ACCESS_KEY = 'lingcanvas-qa'
$values.AI_MOCK_PAYMENT = 'true'
$values.AI_CAMPAIGN_CONFIRM_PULL_SIZE = 32
$values.AI_CAMPAIGN_CONFIRM_MAX_BATCH = $Batch
$values.AI_CAMPAIGN_CONFIRM_RETRY_BATCH = [Math]::Min(4,$Batch)
$values.AI_CAMPAIGN_MAX_HOLDS = if ($Soak) { 300000 } else { 10000 }
$values.AI_CAMPAIGN_REDIS_MEMORY = if ($Soak) { '512mb' } else { '128mb' }
foreach ($key in 'AI_DB_PASSWORD','AI_INTERNAL_KEY','AI_OBJECT_SECRET_KEY','AI_AUTH_PASSWORD','AI_CAMPAIGN_PASSWORD','AI_ORDER_PASSWORD','AI_PAY_PASSWORD','AI_CREATION_PASSWORD') {
    $values[$key] = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
}
foreach ($key in $values.Keys) {
    if (Test-Path "Env:$key") { throw "Remove environment override $key from this QA shell" }
}
$null = New-Item -ItemType Directory -Path $dir -ErrorAction Stop
$envPath = Join-Path $dir 'private.env'
$values.GetEnumerator() | ForEach-Object { "$($_.Key)=$($_.Value)" } | Set-Content -LiteralPath $envPath -Encoding utf8NoBOM
$common = @('--env-file',$envPath,'--project',$project)
$dockerArgs = @('compose','--profile','auth','--profile','ai','--env-file',$envPath,'-p',$project)
foreach ($file in $files) {
    $common += @('--compose-file',$file)
    $dockerArgs += @('-f',$file)
}
$round = [pscustomobject]@{
    Project=$project; Directory=$dir; Variant=$Variant; Profile=$Profile; Revision=$head
    Common=$common; Docker=$dockerArgs
    Stack=$common + @('--variant',$Variant,'--sql-dir',"$wt/sql/ai")
    Load=$common + @('--variant',$Variant,'--gateway-port','26085','--campaign-port','26101','--mode','REDIS_MQ',
        '--ai-env',$(if ($values.AI_ENV) { $values.AI_ENV } else { 'local' }))
    Smoke=@{ComposeFile=$files; Project=$project; EnvFile=$envPath}
}
$round | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath "$dir/target.json" -Encoding utf8NoBOM
$round
