#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string] $TestLog,
    [Parameter(Mandatory)][string] $OutputDirectory
)
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path "$PSScriptRoot/../..").Path
$output = [IO.Path]::GetFullPath($OutputDirectory)
$public = Join-Path $repo 'lingcanvas-web/public'
$relative = [IO.Path]::GetRelativePath($public, $output)
if (![IO.Path]::IsPathRooted($relative) -and $relative -notmatch '^\.\.(?:[\\/]|$)') {
    throw 'Export into a new candidate directory outside the published web assets.'
}
if (Test-Path -LiteralPath $output) { throw 'Use a new candidate directory.' }

$log = Get-Content -Encoding utf8 -LiteralPath $TestLog
if (-not ($log -match '^\[INFO\] BUILD SUCCESS\s*$')) { throw 'No successful Maven test run found.' }
$commit = git -C $repo rev-parse HEAD
if ($LASTEXITCODE -or $commit -notmatch '^[a-f0-9]{40}$') { throw 'Git revision unavailable.' }
$recorded = (Get-Item -LiteralPath $TestLog).LastWriteTimeUtc.ToString('yyyy-MM-ddTHH:mm:ssZ')
$testPath = 'lingcanvas-ai/lingcanvas-ai-creation-service/src/test/java/com/lingcanvas/ai/creation'
$tests = @('CreationTaskTest.java','CreationBatchTest.java') | ForEach-Object {
    "采集源 $_ SHA-256 $((Get-FileHash -LiteralPath (Join-Path $repo "$testPath/$_")).Hash.ToLowerInvariant())"
}

function Read-Variant([string] $Algorithm, [string] $Parameters) {
    $matchesInLog = @($log -match "^SHOWCASE $Algorithm (?:B|S:\d{1,2}|[0-4]:[0-4])(?:,(?:B|S:\d{1,2}|[0-4]:[0-4])){1,63}$")
    if ($matchesInLog.Count -ne 1) { throw "Expected one sanitized $Algorithm sequence." }
    $parts = $matchesInLog[0].Split(' ', 3)[2].Split(',')
    $waits = [Collections.Generic.List[int]]::new()
    $rounds = for ($i = 0; $i -lt $parts.Count; $i++) {
        $part = $parts[$i]
        if ($Algorithm -in 'FIFO','FAIR') {
            if ($part -notmatch '^(B|S:\d{1,2})$') { throw 'Invalid dispatch sequence.' }
            $subject = $part.Substring(0,1)
            $wait = if ($subject -eq 'S') { [int]$part.Substring(2) } else { $null }
            if ($null -ne $wait) { $waits.Add($wait) }
            @{ seq=$i+1; submitted=1; completed=1; throttled=0; subject=$subject; wait=$wait }
        } else {
            if ($part -notmatch '^([0-4]):([0-4])$') { throw 'Invalid capacity sequence.' }
            $submitted = [int]$Matches[1]
            $completed = [int]$Matches[2]
            if ($completed -gt $submitted) { throw 'Invalid completion count.' }
            for ($j = 0; $j -lt $completed; $j++) { $waits.Add($i) }
            @{ seq=$i+1; submitted=$submitted; completed=$completed; throttled=$submitted-$completed; subject=$null; wait=$null }
        }
    }
    if (!$waits.Count) { throw 'No wait samples.' }
    $waits.Sort()
    $summary = @{ waitP95=$waits[[int][Math]::Ceiling($waits.Count*0.95)-1] }
    foreach ($metric in 'submitted','completed','throttled') {
        $summary[$metric] = ($rounds | ForEach-Object { $_[$metric] } | Measure-Object -Sum).Sum
    }
    @{ algorithm=$Algorithm; parameters=$Parameters; rounds=$rounds; summary=$summary }
}

function New-Report([string] $Id,[string] $Workload,[string[]] $Samples,[string[]] $Metrics,[string[]] $Failures,[string[]] $Limitations) {
    @{
        id=$Id; source='ISOLATED_TEST'; commit=$commit; recordedAt=$recorded
        environment='Java 17、隔离 MySQL 8.0 容器与本地 Maven 测试进程'
        workload=$Workload; samples=@($Samples)+$tests; metrics=$Metrics; failures=$Failures; limitations=$Limitations
        commands=@('./scripts/ai/With-CreationTestDb.ps1 -Run { mvn -B -Pai -pl lingcanvas-ai/lingcanvas-ai-creation-service -am "-Dlingcanvas.showcase=true" "-Dtest=CreationTaskTest#comparesFifoWithFairSchedulingForOccasionalSmallUsers+compareAdaptiveAndFixedConcurrencyUnderChangingSimulatedCapacity,CreationBatchTest#competingWorkersShareOneSlotAndScheduleNewOwnersBeforeTheSixthImage" "-Dsurefire.failIfNoSpecifiedTests=false" test }')
        verdict='VERIFIED'
    }
}

$fair = @{
    id='fair-vs-fifo'; source='ISOLATED_TEST'; unit='round'; reportId='fair-dispatch'
    load='24 个积压任务与 8 个零星用户请求，共用一个槽位，每次领取后固定等待 10 ms。'
    variants=@((Read-Variant 'FIFO' '按队列先进先出领取。'),(Read-Variant 'FAIR' '按用户虚拟进度选择可领取任务。'))
}
$adaptive = @{
    id='aimd-vs-fixed'; source='ISOLATED_TEST'; unit='round'; reportId='adaptive-concurrency'
    load='28 个任务同时入队，共用硬上限 4。模拟上游容量在第 5 至第 8 轮从 3 降至 1，其余轮次为 3。'
    variants=@((Read-Variant 'FIXED' '固定并发上限 4。'),(Read-Variant 'AIMD' '每成功 2 次可升额，429 后延迟两个轮次恢复升额。'))
}
$dispatchTiming = @($log -match '^FAIR_DISPATCH fifo_small_p95_turns=\d+ fifo_small_p95_ms=\d+ fifo_claims_per_s=\d+\.\d fair_small_p95_turns=\d+ fair_small_p95_ms=\d+ fair_claims_per_s=\d+\.\d$')
if ($dispatchTiming.Count -ne 1 -or $dispatchTiming[0] -notmatch 'fifo_small_p95_ms=(\d+) fifo_claims_per_s=(\d+\.\d).*fair_small_p95_ms=(\d+) fair_claims_per_s=(\d+\.\d)$') {
    throw 'Expected one sanitized wall-clock dispatch sample.'
}
$wallClock = "本次本地计时，FIFO 等待 P95 $($Matches[1]) ms、领取 $($Matches[2]) 次/秒。公平调度等待 P95 $($Matches[3]) ms、领取 $($Matches[4]) 次/秒。"
$comparisons = @($fair,$adaptive)
$reports = foreach ($comparison in $comparisons) {
    $metrics = @($comparison.variants | ForEach-Object {
        "$($_.algorithm) 完成 $($_.summary.completed) 项，提交 $($_.summary.submitted) 次，429 $($_.summary.throttled) 次，等待 P95 $($_.summary.waitP95) 轮。"
    })
    $isFair = $comparison.id -eq 'fair-vs-fifo'
    if ($isFair) { $metrics += $wallClock }
    $sample = if ($isFair) { '同一输入各执行一次，每组 32 次领取，等待以 8 个零星任务为样本。' } else { '同一容量变化下各执行一次，每组 28 个入队任务。' }
    $failures = if ($isFair) { '测试以失败结算释放槽位，完成数表示已处理任务。' } else {
        @($comparison.variants | ForEach-Object { "第 $($_.rounds.Where({ $_.throttled -gt 0 }).seq -join '、') 轮出现 $($_.algorithm) 的预期 429。" })
    }
    New-Report $comparison.reportId $comparison.load @($sample) $metrics @($failures) @(
        '轮次表示离散领取或提交步骤，无法换算为秒。'
        '版本为采集工作树的 Git 基线，另记录实际采集测试文件摘要。'
        '单次隔离对照，真实渠道、整机吞吐和公网延迟尚未验证。'
    )
}

$sequence = @($log -match '^V4-10 claim sequence: \[A(?:, [ABC]){7}\]$')
if ($sequence.Count -ne 1) { throw 'Expected one sanitized V4-10 sequence.' }
$owners = [regex]::Matches(($sequence[0] -split ': ',2)[1],'[ABC]').Value
if (@($owners -eq 'A').Count -ne 6 -or @($owners -eq 'B').Count -ne 1 -or @($owners -eq 'C').Count -ne 1) {
    throw 'Unexpected batch competition result.'
}
$events = [Collections.Generic.List[hashtable]]::new()
function Add-Event([int] $Round,[string] $Action,[string] $Ref,[int[]] $Delta = @(0,0,0)) {
    $events.Add(@{ seq=$events.Count+1; at=$Round; service='Creation'; action=$Action; ref=$Ref; delta=$Delta })
}
Add-Event 0 BATCH_ACCEPTED X1 @(-60,60,0)
Add-Event 1 CLAIMED A1
Add-Event 1 TASK_ACCEPTED B1
Add-Event 1 TASK_ACCEPTED C1
Add-Event 1 CLAIM_MISSED X2
Add-Event 1 DELIVERED A1 @(0,-10,10)
$index = 1
for ($i = 1; $i -lt $owners.Count; $i++) {
    $round = $i+1
    $owner = $owners[$i]
    $ref = if ($owner -eq 'A') {
        $index++
        "A$index"
    } else { "${owner}1" }
    $delta = if ($owner -eq 'A') { @(0,-10,10) } else { @(0,0,0) }
    Add-Event $round CLAIMED $ref
    Add-Event $round CLAIM_MISSED X2
    Add-Event $round DELIVERED $ref $delta
}
$batch = @{
    id='batch-fairness'; source='ISOLATED_TEST'; unit='round'; reportId='batch-dispatch'
    initial=@{ available=100; frozen=0; consumed=0 }; events=$events
    assertions=@{ available=40; frozen=0; consumed=60 }
}
$reports = @($reports) + (New-Report 'batch-dispatch' 'A 先提交六图批次，第一次领取后 B 和 C 各提交一张图。两个 worker 竞争同一个槽位。' @(
    '一次隔离测试，共 8 次成功领取和 8 次未领取。'
) @(
    "成功领取顺序 $($owners -join '、')。"
    'B 和 C 均在 A 的第六张图前获得槽位，账本共结算 8 张图。'
) @(
    '每轮最多一个 worker 领取，另一方未取得槽位。'
) @(
    '回放余额仅对应批次账号 A，B 和 C 的结算由各自账户承担。'
    '同一轮内并发动作按因果关系展示，时延未采集。'
    '版本为采集工作树的 Git 基线，另记录实际采集测试文件摘要。'
))

foreach ($kind in 'cases','comparisons','reports') {
    New-Item -ItemType Directory -Path (Join-Path $output $kind) | Out-Null
}
$batch | ConvertTo-Json -Depth 12 | Set-Content -Encoding utf8 (Join-Path $output 'cases/batch-fairness.json')
foreach ($comparison in $comparisons) {
    $comparison | ConvertTo-Json -Depth 12 | Set-Content -Encoding utf8 (Join-Path $output "comparisons/$($comparison.id).json")
}
foreach ($report in $reports) {
    $report | ConvertTo-Json -Depth 12 | Set-Content -Encoding utf8 (Join-Path $output "reports/$($report.id).json")
}
Write-Output $output
