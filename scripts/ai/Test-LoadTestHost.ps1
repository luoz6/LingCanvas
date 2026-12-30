#requires -Version 7.2
# Read-only checks. Do not print environment values or rendered Compose secrets.
[CmdletBinding()]
param([ValidateSet('G03','L','P')][string] $Profile = 'G03', [string] $Out)
$ErrorActionPreference = 'Stop'
$bad = [Collections.Generic.List[string]]::new()
$versions = [ordered]@{ PowerShell=$PSVersionTable.PSVersion.ToString() }
function Test-QaTool([string]$Command, [string[]]$Arguments, [string]$Expected, [string]$Label) {
    if (!(Get-Command $Command -ErrorAction SilentlyContinue)) { $bad.Add("Missing $Command"); return }
    try {
        $lines = & $Command @Arguments 2>&1
        $plain = ($lines -join ' ') -replace '\x1b\[[0-9;]*m',''
        if ($LASTEXITCODE -or $plain -notmatch $Expected) { $bad.Add("Check $Label version"); return }
        $versions[$Label] = $Matches[0]
    } catch { $bad.Add("Unable to run $Label") }
}
Test-QaTool 'git' @('--version') 'git version [0-9.]+' 'Git'
Test-QaTool 'python' @('--version') 'Python 3\.(1[1-9]|[2-9]\d)\.\d+' 'Python'
Test-QaTool 'java' @('-version') 'version "17[\d.]*' 'Java'
Test-QaTool 'javac' @('-version') 'javac 17[\d.]*' 'JDK'
Test-QaTool 'mvn' @('-version') 'Apache Maven 3\.9\.[\d]+.*?Java version: 17[\d.]*' 'Maven'
Test-QaTool 'pwsh' @('-Version') 'PowerShell 7\.([2-9]|\d\d+)\.\d+' 'pwsh'
Test-QaTool 'docker' @('compose','version','--short') 'v?(2\.(2[4-9]|[3-9]\d)|[3-9]\.\d+)\.\d+' 'Compose'
if ($Profile -eq 'P') {
    Test-QaTool 'node' @('--version') 'v\d+\.\d+\.\d+' 'Node'
    Test-QaTool 'npm' @('--version') '\d+\.\d+\.\d+' 'npm'
}
$engine = $null
$projects = @()
if (Get-Command docker -ErrorAction SilentlyContinue) {
    $info = docker info --format '{{.OSType}} {{.NCPU}} {{.MemTotal}} {{.ServerVersion}}' 2>$null
    if ($LASTEXITCODE -or $info -notmatch '^linux ') { $bad.Add('Docker Linux engine unavailable') }
    else {
        $engine = $info
        $active = docker ps --format '{{.Label "com.docker.compose.project"}} {{.Label "com.docker.compose.service"}}'
        if ($LASTEXITCODE) { $bad.Add('Cannot inspect running stacks') }
        $projects = @($active | Where-Object { $_ -match ' (mysql|campaign|broker|order)$' })
        if ($projects) { $bad.Add('Competing Compose stack running') }
    }
} else { $bad.Add('Docker CLI unavailable') }
$ports = if ($Profile -eq 'P') { @(26085,26101,28080,28443) }
         else { @(23316,26389,28081,29000,29001,28025,26085,26101,26102,26103,26104) }
if ($Profile -eq 'G03') { $ports += 26390 }
$listening = [Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners()
$busy = @($ports | Where-Object { $_ -in $listening.Port })
if ($busy) { $bad.Add('Required loopback port in use') }
$overrides = @(Get-ChildItem Env: | Where-Object { $_.Name -match '^(AI_|LC_(TEST_|WORKTREE_DIR|RELEASE|VOLUME_PREFIX)|COMPOSE_|SPRING_(DATA_REDIS|DATASOURCE))' } | Select-Object -ExpandProperty Name)
if ($overrides) { $bad.Add('Use a clean QA shell without inherited overrides') }
$disks = @(Get-PSDrive -PSProvider FileSystem | Where-Object { $_.Free -ne $null } |
    Select-Object Name,@{Name='freeGiB';Expression={[Math]::Round($_.Free/1GB,1)}})
$report = [ordered]@{
    checkedUtc=[DateTime]::UtcNow; profile=$Profile; ok=($bad.Count -eq 0); violations=$bad
    versions=$versions; linuxCpuMemoryBytesVersion=$engine; disks=$disks; competingServices=$projects
    checkedPorts=$ports; busyPorts=$busy; overrideNames=$overrides
}
$json = $report | ConvertTo-Json -Depth 5
if ($Out) { Set-Content -LiteralPath $Out -Value $json -Encoding utf8NoBOM }
$json
if ($bad.Count) { throw "Host not ready. $($bad -join ', ')" }
