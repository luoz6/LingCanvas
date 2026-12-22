#requires -Version 7.2
# Local disposable stack only. Requires batch/community flags and reviewer credentials. Uses model 301.
param([string] $Gateway = 'http://127.0.0.1:16085', [string] $Creation = 'http://127.0.0.1:16104')
$ErrorActionPreference = 'Stop'
if (!$env:AI_INTERNAL_KEY -or !$env:AI_ASSET_REVIEW_KEY) { throw 'Set both internal and reviewer credentials before running' }
$stack = Join-Path $PSScriptRoot '../../deploy/ai/compose.yaml'
$reviewHeaders = @{ 'X-AI-Internal'=$env:AI_INTERNAL_KEY; 'X-Asset-Review-Key'=$env:AI_ASSET_REVIEW_KEY }

function Request-Community([string] $Path, [int] $Status, [hashtable] $Headers = @{},
                           [string] $Method = 'GET', $Body = $null, [switch] $Internal, [switch] $Binary) {
    $base = if ($Internal) { $Creation } else { $Gateway }
    $args = @{ Uri="$base$Path"; Headers=$Headers; Method=$Method; TimeoutSec=30; SkipHttpErrorCheck=$true }
    if ($null -ne $Body) {
        $args.Body = $Body | ConvertTo-Json -Depth 8 -Compress
        $args.ContentType = 'application/json; charset=utf-8'
    }
    $result = Invoke-WebRequest @args
    if ($result.StatusCode -ne $Status) { throw "$Method $Path returned $($result.StatusCode), expected $Status" }
    if ($Binary -or !$result.Content) { return $result }
    $value = $result.Content | ConvertFrom-Json
    if ($Status -ge 400 -and $value.traceId -and $value.traceId -cne @($result.Headers['X-Trace-Id'])[0]) {
        throw "Trace mismatch on $Path"
    }
    return $value
}

$null = Request-Community '/api/assets/1/post' 401
& "$PSScriptRoot/Test-Login.ps1" -Gateway $Gateway -WithSession {
    param($session, $userId)
    if ($userId -notmatch '^[1-9][0-9]{0,18}$') { throw 'Invalid fixture owner' }
    "INSERT INTO ai_creation_db.credit_account(user_id,available,granted) VALUES ($userId,100,100)" |
        docker compose -f $stack exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot'
    if ($LASTEXITCODE) { throw 'Could not fund the disposable owner' }
    $draft = @{templateId='1001'; templateVersion=2; modelId='301'; fields=@{subject='白瓷杯'}; styles=@('warm')}
    $quote = Request-Community '/api/batches/preview' 200 $session 'POST' $draft
    $batch = Request-Community '/api/batches' 202 ($session + @{'Idempotency-Key'=[guid]::NewGuid().ToString('N')}) 'POST' (
        $draft + @{pricingVersion=$quote.pricingVersion; previewHash=$quote.previewHash})
    $deadline = [DateTime]::UtcNow.AddSeconds(35)
    do {
        $done = Request-Community "/api/batches/$($batch.batchId)" 200 $session
        if (!$done.pending) { break }
        Start-Sleep -Milliseconds 500
    } while ([DateTime]::UtcNow -lt $deadline)
    if ($done.status -ne 'SUCCEEDED') { throw 'Demo image did not complete' }
    $asset = $done.items[0].assetId
    $path = "/api/assets/$asset/post"
    $empty = Request-Community $path 200 $session
    if ($empty.listed -or $empty.allowRemix -or $empty.revision -ne 0 -or !$empty.enabled -or !$empty.alias) {
        throw 'New owner configuration must require explicit consent'
    }
    $sharing = Request-Community "/api/assets/$asset/sharing" 200 $session
    $submitted = Request-Community "/api/assets/$asset/sharing/submit" 200 $session 'POST' @{version=$sharing.version}
    $null = Request-Community "/internal/asset-reviews/$asset/decision" 204 $reviewHeaders 'POST' @{
        version=$submitted.version; outcome='APPROVED'; reviewer='community-smoke'; note='Local demo fixture'
    } -Internal
    $sharing = Request-Community "/api/assets/$asset/sharing" 200 $session
    $published = Request-Community "/api/assets/$asset/sharing/publish" 200 $session 'POST' @{version=$sharing.version}
    $null = Request-Community $published.sharePath 200 -Binary
    $application = @{shareVersion=$published.version; revision=0; listed=$true; allowRemix=$true;
        title='窗边的白瓷杯'; category='PRODUCT'; tags=@('minimal','warm')}
    $bad = $application.Clone(); $bad.title=123
    $null = Request-Community $path 400 $session 'PUT' $bad
    $post = Request-Community $path 200 $session 'PUT' $application
    if ($post.status -ne 'PENDING' -or $post.revision -ne 1 -or $post.alias -cne $empty.alias) {
        throw 'First application did not preserve the alias or advance to revision 1'
    }
    $staleApplication = $application.Clone()
    $staleApplication.title='其他标签页的过期草稿'
    $conflict = Request-Community $path 409 $session 'PUT' $staleApplication
    if ($conflict.code -cne 'VERSION_CONFLICT') { throw 'Stale first application was not rejected' }
    $publicPath = "/api/community/posts/$($post.postId)"
    $null = Request-Community $publicPath 404
    $reviewPath = "/internal/post-reviews/$($post.postId)"
    $null = Request-Community $reviewPath 403 @{'X-AI-Internal'=$env:AI_INTERNAL_KEY} -Internal
    $null = Request-Community $reviewPath 403 @{'X-Asset-Review-Key'=$env:AI_ASSET_REVIEW_KEY} -Internal
    $review = Request-Community $reviewPath 200 $reviewHeaders -Internal
    if ($review.alias -eq $userId -or !$review.recipe.prompt -or $review.recipe.modelId -cne '301') {
        throw 'Review did not contain the approved public snapshot'
    }
    $image = Request-Community "$reviewPath/image?revision=$($review.revision)" 200 $reviewHeaders -Internal -Binary
    if (@($image.Headers['Content-Type'])[0] -notlike 'image/png*') { throw 'Reviewer preview is not a PNG' }
    $decision = @{revision=$review.revision; outcome='APPROVED'; reviewer='community-smoke'; publicReason=''; privateNote='Internal local review'}
    $live = Request-Community "$reviewPath/decision" 200 $reviewHeaders 'POST' $decision -Internal
    if ($live.status -ne 'LIVE' -or !$live.allowRemix -or ($live | ConvertTo-Json) -match 'Internal local review') {
        throw 'Review status or private note isolation failed'
    }
    $null = Request-Community "$reviewPath/decision" 409 $reviewHeaders 'POST' $decision -Internal
    $thumbDeadline = [DateTime]::UtcNow.AddSeconds(30)
    do {
        $ownerState = Request-Community $path 200 $session
        if ($ownerState.thumbnailStatus -eq 'READY') { break }
        if ($ownerState.thumbnailStatus -eq 'FAILED') { throw 'Thumbnail generation failed' }
        Start-Sleep -Milliseconds 500
    } while ([DateTime]::UtcNow -lt $thumbDeadline)
    $gallery = Request-Community '/api/community/posts?sort=new&category=PRODUCT&tag=warm&limit=20' 200
    if ($gallery.items.postId -notcontains $post.postId) { throw 'Approved post missing from the filtered gallery' }
    $detail = Request-Community $publicPath 200
    if ($detail.sharePath -cne $published.sharePath -or !$detail.thumbUrl -or
            ($detail | ConvertTo-Json) -match '"(prompt|objectKey|taskId|privateNote)"') {
        throw 'Gallery detail does not match public fields'
    }
    $jpeg = Request-Community $detail.thumbUrl 200 -Binary
    if (@($jpeg.Headers['Content-Type'])[0] -notlike 'image/jpeg*' -or
            (@($jpeg.Headers['Cache-Control']) -join ',') -notmatch 'no-store' -or
            $jpeg.Content[0] -ne 255 -or $jpeg.Content[1] -ne 216) { throw 'Expected private JPEG response' }
    $recipePath = "$publicPath/recipe?revision=$($live.revision)"
    $null = Request-Community $recipePath 401
    & "$PSScriptRoot/Test-Login.ps1" -Gateway $Gateway -WithSession {
        param($other, $otherUserId)
        $null = Request-Community $path 404 $other
        $null = Request-Community $path 404 $other 'PUT' $application
        $me = Request-Community "$publicPath/me" 200 $other
        if ($me.liked -or $me.favorited) { throw 'New viewer already has interaction state' }
        $null = Request-Community "$publicPath/like" 200 $other 'PUT'
        $liked = Request-Community "$publicPath/like" 200 $other 'PUT'
        if (!$liked.liked -or $liked.likeCount -ne 1) { throw 'Like retry changed the count' }
        $null = Request-Community "$publicPath/like" 200 $other 'DELETE'
        $unliked = Request-Community "$publicPath/like" 200 $other 'DELETE'
        if ($unliked.liked -or $unliked.likeCount -ne 0) { throw 'Unlike retry changed the count' }
        $null = Request-Community "$($detail.sharePath)/favorite" 200 $other 'PUT'
        if (!(Request-Community "$publicPath/me" 200 $other).favorited) { throw 'Legacy favorite was not visible' }
        $null = Request-Community "$($detail.sharePath)/favorite" 204 $other 'DELETE'
        $recipe = Request-Community $recipePath 200 $other
        if ($recipe.prompt -cne $review.recipe.prompt -or $recipe.modelId -cne '301' -or
                (@($recipe.PSObject.Properties.Name | Sort-Object) -join ',') -cne 'height,modelId,postId,prompt,revision,width') {
            throw 'Remix exposed fields outside the approved recipe'
        }
        if ($otherUserId -notmatch '^[1-9][0-9]{0,18}$') { throw 'Invalid fixture viewer' }
        "INSERT INTO ai_creation_db.credit_account(user_id,available,granted) VALUES ($otherUserId,100,100)" |
            docker compose -f $stack exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot'
        if ($LASTEXITCODE) { throw 'Could not fund the disposable remix viewer' }
        $quote = Request-Community '/api/models/301/quote' 200 $other
        $input = @{modelId='301';pricingVersion=$quote.pricingVersion;prompt=$recipe.prompt;width=768;height=768;
            sourcePostId=$recipe.postId;sourceRevision=$recipe.revision}
        $stale = $input.Clone(); $stale.sourceRevision=0
        $refused = Request-Community '/api/tasks' 409 ($other+@{'Idempotency-Key'=[guid]::NewGuid().ToString('N')}) 'POST' $stale
        if ($refused.code -cne 'SOURCE_UNAVAILABLE') { throw 'Stale source was not rejected before admission' }
        $submit = $other+@{'Idempotency-Key'=[guid]::NewGuid().ToString('N')}
        $created = Request-Community '/api/tasks' 202 $submit 'POST' $input
        $replay = Request-Community '/api/tasks' 202 $submit 'POST' $input
        if ($created.taskId -cne $replay.taskId) { throw 'Remix replay created a second task' }
    }
    # Identical LIVE content keeps its revision. Enough calls cover a minute-boundary transition.
    $application.revision = $live.revision
    $limited = $false
    for ($attempt=0; $attempt -lt 12; $attempt++) {
        $result = Invoke-WebRequest "$Gateway$path" -Method PUT -Headers $session -ContentType 'application/json' `
            -Body ($application | ConvertTo-Json -Compress) -SkipHttpErrorCheck -TimeoutSec 20
        if ($result.StatusCode -eq 429) {
            if ([int]@($result.Headers['Retry-After'])[0] -lt 1) { throw 'Rate rejection lacks retry guidance' }
            $limited = $true
            break
        }
        if ($result.StatusCode -ne 200) { throw 'Unexpected application response before rate limit' }
    }
    if (!$limited) { throw 'Application limit did not reject excess requests' }
    $hidden = Request-Community $path 200 $session 'PUT' @{
        shareVersion=$published.version; revision=$live.revision; listed=$false}
    if ($hidden.status -ne 'HIDDEN' -or $hidden.allowRemix) { throw 'Rate limit prevented withdrawal' }
    $null = Request-Community $publicPath 404
    $null = Request-Community $detail.thumbUrl 404 -Binary
    $after = Request-Community '/api/community/posts?category=PRODUCT&tag=warm' 200
    if ($after.items.postId -contains $post.postId) { throw 'Withdrawn work remained in the gallery' }
    $null = Request-Community $published.sharePath 200 -Binary
    $withdrawn = Request-Community "/api/assets/$asset/sharing/withdraw" 200 $session 'POST' @{version=$published.version}
    $null = Request-Community $published.sharePath 404 -Binary
    $again = Request-Community "/api/assets/$asset/sharing/publish" 200 $session 'POST' @{version=$withdrawn.version}
    $current = Request-Community $path 200 $session
    if ($current.listed -or $current.allowRemix -or $again.sharePath -ceq $published.sharePath) {
        throw 'Republishing implicitly restored community authorization or the old token'
    }
    $null = Request-Community $published.sharePath 404 -Binary
    $null = Request-Community $again.sharePath 200 -Binary
}
Write-Output 'PASS: owner consent, gallery, reactions, remix admission and replay, rate limit and withdrawal'
