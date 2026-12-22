#requires -Version 7.2
param([string] $Gateway = 'http://127.0.0.1:16085')
$ErrorActionPreference = 'Stop'

function Read-TemplateResponse([string] $Path, [int] $Status, [hashtable] $Headers = @{},
                               [string] $Method = 'GET', [string] $Body) {
    $request = @{ Uri = "$Gateway$Path"; Headers = $Headers; Method = $Method
        SkipHttpErrorCheck = $true; TimeoutSec = 20 }
    if ($PSBoundParameters.ContainsKey('Body')) {
        $request.Body = $Body
        $request.ContentType = 'application/json; charset=utf-8'
    }
    $response = Invoke-WebRequest @request
    if ($response.StatusCode -ne $Status) { throw "$Method $Path returned $($response.StatusCode), expected $Status" }
    $trace = @($response.Headers['X-Trace-Id'])
    if ($trace.Count -ne 1 -or $trace[0] -notmatch '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$') {
        throw "$Method $Path did not return one gateway trace"
    }
    $json = $response.Content | ConvertFrom-Json
    if ($Status -ge 400 -and ($json.traceId -cne $trace[0] -or !$json.message -or !$json.code)) {
        throw "$Method $Path did not return the structured error with the same trace"
    }
    return $json
}

$guest = Read-TemplateResponse '/api/templates' 200 @{'X-Trace-Id' = 'external'; 'X-AI-User' = '1'}
if ($guest.items.Count -ne 8 -or ($guest.items.title -join ',') -cne '商品场景,灵感插画,人像写真,风景壁纸,室内设计,萌宠创作,国风艺术,创意海报' -or
        @($guest.items.modelIds | Where-Object { $_ -ne '301' }).Count) {
    throw 'Public template listing differs from the expected demo catalog'
}
$anonymous = Read-TemplateResponse '/api/templates/1001/models?templateVersion=2' 401 @{'X-AI-User' = '1'}
if ($anonymous.code -ne 'UNAUTHORIZED') { throw 'Gateway allowed an anonymous private request' }
& "$PSScriptRoot/Test-Login.ps1" -Gateway $Gateway -WithSession {
    param($session, $userId)
    $models = Read-TemplateResponse '/api/templates/1001/models?templateVersion=2' 200 $session
    if ($models.items.Count -ne 1 -or $models.items[0].modelId -ne '301') {
        throw 'An account without trial access should only see the demo model'
    }
    foreach ($template in $guest.items) {
        if ($template.styles.Count -ne 8 -or $template.recommended.Count -ne 3 -or
                $template.ideas.Count -lt 1 -or $template.styles.image.Count -ne 8) {
            throw "Missing styles, references or ideas for $($template.title)"
        }
        $fields = $template.example.fields | Select-Object *
        $fields | Add-Member -NotePropertyName avoid -NotePropertyValue '水印' -Force
        $inputBody = @{ templateId = $template.templateId; templateVersion = $template.version
            modelId = '301'; fields = $fields; styles = $template.recommended }
        $quote = Read-TemplateResponse '/api/batches/preview' 200 $session 'POST' ($inputBody | ConvertTo-Json -Depth 5 -Compress)
        if (($quote.items.style -join ',') -cne ($template.recommended -join ',') -or
                $quote.totalCredits -ne 3 * $guest.demoUnitCredits -or
                @($quote.items | Where-Object { $_.prompt -notlike '*避免出现：水印*' }).Count) {
            throw "Incorrect recommended styles, price or prompt for $($template.title)"
        }
    }
    $updated = Read-TemplateResponse '/api/templates/1001/models?templateVersion=999' 409 $session
    if ($updated.code -ne 'TEMPLATE_CHANGED' -or $updated.details.templateVersion -ne 2) {
        throw 'Creation did not return the current template version'
    }
    $invalid = Read-TemplateResponse '/api/batches/preview' 400 $session 'POST' '{'
    if ($invalid.code -ne 'INVALID_ARGUMENT') { throw 'Creation did not report malformed JSON' }
    $body = @{ templateId = '1001'; templateVersion = 2; modelId = '301'; fields = @{ subject = '白瓷杯' }
        styles = @('warm', 'daylight', 'minimal') }
    $first = Read-TemplateResponse '/api/batches/preview' 200 $session 'POST' ($body | ConvertTo-Json -Compress)
    if ($first.totalCredits -ne 3 * $first.unitCredits -or ($first.items.style -join ',') -ne 'warm,daylight,minimal' -or
            $first.previewHash -notmatch '^[0-9a-f]{64}$' -or $first.width -ne 768 -or $first.height -ne 768 -or
            $first.items[0].prompt -notlike '*暖调木桌*') {
        throw 'Preview does not match the server quote, ordered styles and image size'
    }
    $body.modelId = '302'
    $hidden = Read-TemplateResponse '/api/batches/preview' 404 $session 'POST' ($body | ConvertTo-Json -Compress)
    if ($hidden.code -ne 'MODEL_UNAVAILABLE') { throw 'Unauthorized trial must be reported as unavailable' }
}
Write-Output 'PASS: gateway -> Creation template catalog, sign-in, models, preview and traced errors'
