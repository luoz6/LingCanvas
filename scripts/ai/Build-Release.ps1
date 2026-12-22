#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^[a-z0-9][a-z0-9_.-]{0,63}$')][string] $Release,
    [Parameter(Mandatory)][string] $OutputDirectory,
    [switch] $SaveImages
)
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path "$PSScriptRoot/../..").Path
$output = [IO.Path]::GetFullPath($OutputDirectory)
$relativeOutput = [IO.Path]::GetRelativePath($repo, $output)
if (![IO.Path]::IsPathRooted($relativeOutput) -and $relativeOutput -notmatch '^\.\.(?:[\\/]|$)') {
    throw 'Build the release outside the source checkout.'
}
if (Test-Path -LiteralPath $output) { throw 'Use a new release directory.' }

$services = [ordered]@{
    'base-data' = 'lingcanvas-server/lingcanvas-base-data-service'
    user = 'lingcanvas-server/lingcanvas-user-service'
    gateway = 'lingcanvas-server/lingcanvas-gateway-service'
    campaign = 'lingcanvas-ai/lingcanvas-ai-campaign-service'
    order = 'lingcanvas-ai/lingcanvas-ai-order-service'
    pay = 'lingcanvas-ai/lingcanvas-ai-pay-service'
    creation = 'lingcanvas-ai/lingcanvas-ai-creation-service'
}
$commit = git -C $repo rev-parse HEAD
if ($LASTEXITCODE -or $commit -notmatch '^[a-f0-9]{40}$') { throw 'Could not determine source revision.' }
$changes = git -C $repo status --porcelain
if ($LASTEXITCODE) { throw 'Could not determine source status.' }

Push-Location $repo
try {
    mvn -B -ntp -Pai -pl ($services.Values -join ',') -am '-DskipTests' clean package
    if ($LASTEXITCODE) { throw 'Release JAR build failed.' }
    Push-Location lingcanvas-web
    try {
        npm ci
        if ($LASTEXITCODE) { throw 'Web dependency installation failed.' }
        npm run build
        if ($LASTEXITCODE) { throw 'Release web build failed.' }
    } finally { Pop-Location }
} finally { Pop-Location }

foreach ($folder in 'jars','web','web-auth','deploy/ai','sql/ai','scripts/ai') {
    New-Item -ItemType Directory -Path (Join-Path $output $folder) | Out-Null
}
$deploy = Join-Path $output 'deploy/ai'
foreach ($name in 'compose.yaml','compose.production.yaml','production.env.example','broker.conf','proxy.json','java.Dockerfile','web.Dockerfile','web-auth.Dockerfile','catalog-canal.sh') {
    Copy-Item -LiteralPath (Join-Path $repo "deploy/ai/$name") -Destination $deploy
}
Copy-Item -LiteralPath "$repo/scripts/ai/Initialize-Release.ps1" -Destination (Join-Path $output 'scripts/ai')
Copy-Item -LiteralPath "$repo/scripts/ai/Start-CatalogCdc.ps1" -Destination (Join-Path $output 'scripts/ai')
Copy-Item -LiteralPath "$repo/docs/ai-v7.2-release.md" -Destination (Join-Path $output 'README.md')
Copy-Item -LiteralPath "$repo/deploy/ai/console-log4j2.xml" -Destination (Join-Path $output 'jars')
Get-ChildItem -LiteralPath "$repo/sql/ai" -File -Filter '*.sql' |
    Copy-Item -Destination (Join-Path $output 'sql/ai')
Copy-Item -LiteralPath "$repo/lingcanvas-web/dist" -Destination (Join-Path $output 'web/dist') -Recurse
foreach ($file in 'edge.conf.template','proxy-headers.conf') {
    Copy-Item -LiteralPath "$repo/deploy/ai/$file" -Destination (Join-Path $output 'web')
}
foreach ($file in 'authServer.ts','authMiddleware.ts') {
    Copy-Item -LiteralPath "$repo/lingcanvas-web/server/$file" -Destination (Join-Path $output 'web-auth')
}

$images = [Collections.Generic.List[object]]::new()
function Build-Image([string] $Service, [string] $Dockerfile, [string] $Context, [string[]] $Extra = @()) {
    $tag = "lingcanvas/${Service}:$Release"
    docker build --tag $tag --label "org.opencontainers.image.version=$Release" `
        --label "org.opencontainers.image.revision=$commit" --file (Join-Path $deploy $Dockerfile) @Extra $Context | Out-Host
    if ($LASTEXITCODE) { throw "Image build failed for $Service." }
    $config = docker image inspect $tag | ConvertFrom-Json
    if ($LASTEXITCODE) { throw "Image inspection failed for $Service." }
    $images.Add([ordered]@{ tag=$tag; id=$config.Id; os=$config.Os; architecture=$config.Architecture; bytes=$config.Size })
}

foreach ($service in $services.Keys) {
    $module = $services[$service]
    $artifact = @(Get-ChildItem -LiteralPath "$repo/$module/target" -File -Filter '*.jar' |
        Where-Object { $_.Name -notmatch '-(?:sources|javadoc|tests)\.jar$' })
    if ($artifact.Count -ne 1) { throw "Expected one packaged JAR for $service." }
    $filename = "$service-$Release.jar"
    Copy-Item -LiteralPath $artifact[0].FullName -Destination (Join-Path $output "jars/$filename")
    Build-Image $service 'java.Dockerfile' (Join-Path $output 'jars') @('--build-arg',"APP_JAR=$filename")
}
Build-Image 'web-auth' 'web-auth.Dockerfile' (Join-Path $output 'web-auth')
Build-Image 'web' 'web.Dockerfile' (Join-Path $output 'web')
if ($SaveImages) {
    docker image save --output (Join-Path $output 'images.tar') @($images | ForEach-Object { $_.tag })
    if ($LASTEXITCODE) { throw 'Release image export failed.' }
}

$files = @(Get-ChildItem -LiteralPath $output -File -Recurse | Sort-Object FullName | ForEach-Object {
    [ordered]@{
        path=[IO.Path]::GetRelativePath($output,$_.FullName).Replace('\','/')
        bytes=$_.Length
        sha256=(Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
    }
})
$releaseManifest = Join-Path $output 'release.json'
$manifestTemp = Join-Path $output 'release.json.tmp'
[ordered]@{
    release=$Release; commit=$commit; includesUncommittedChanges=[bool]$changes
    builtAt=[DateTime]::UtcNow.ToString('o'); files=$files; images=$images.ToArray()
} | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $manifestTemp -Encoding utf8
Move-Item -LiteralPath $manifestTemp -Destination $releaseManifest
Write-Output "Release ready at $output"
