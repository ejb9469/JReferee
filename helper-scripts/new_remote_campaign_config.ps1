#Requires -Version 5.1
<#
.SYNOPSIS
Generates settings for a coordinator/local worker and one remote worker.
.DESCRIPTION
Run on the Windows coordinator. OutputDirectory must be a new local directory.
BaselineCampaign supplies its original incumbent, seed ledger and learning
settings. LearningConfig optionally overrides those learning settings.
Continuation requires BaselineCampaign, inherits its settings unchanged and
selects the same historical-replay Prepare/Run workflow as learning_campaign.ps1.
The wizard prompts for deployment details; Enter accepts a displayed default.
Remote %ENVIRONMENT_VARIABLES% remain unexpanded for the remote machine.
No passwords are saved. No campaign, share, firewall rule or certificate is
created here. The output contains coordinator.json, worker.json,
workers-template.json, learning.json, remote_campaign.ps1 and learning_campaign.py.
Configure in the copied helper publishes the shared workers.json.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$OutputDirectory,
    [Parameter(Mandatory = $true)]
    [string]$Python,
    [string]$ProjectRoot = (Split-Path -Parent $PSScriptRoot),
    [string]$BaselineCampaign,
    [string]$LearningConfig,
    [switch]$Continuation
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
Set-StrictMode -Version Latest

function Invoke-Program([string]$Program, [string[]]$Arguments) {
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Program exited $LASTEXITCODE. Configuration generation stopped." }
}

function Local-Path([string]$Text) {
    $path = [Environment]::ExpandEnvironmentVariables($Text)
    if ([string]::IsNullOrWhiteSpace($path) -or $path -match '%[^%]+%') {
        throw "Missing path or undefined environment variable: $Text"
    }
    $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($path)
}

function Ask([string]$Label, [string]$Default = '') {
    $prompt = if ($Default) { "$Label [$Default]" } else { $Label }
    $value = Read-Host $prompt
    if ([string]::IsNullOrWhiteSpace($value)) { $value = $Default }
    if ([string]::IsNullOrWhiteSpace($value)) { throw "A value is required: $Label" }
    $value.Trim()
}

function Ask-Name([string]$Label, [string]$Default = '') {
    $value = Ask $Label $Default
    if ($value -notmatch '^[A-Za-z0-9_.-]+$' -or $value -in @('.', '..')) {
        throw "$Label must contain only letters, digits, dots, underscores or hyphens."
    }
    $value
}

function Ask-Id([string]$Label, [string]$Default) {
    $value = Ask $Label $Default
    if ($value -cnotmatch '^[a-z][a-z0-9-]{0,63}$') {
        throw "$Label must start with a lowercase letter and use lowercase letters, digits or hyphens."
    }
    $value
}

function Ask-Int([string]$Label, [int]$Default, [int]$Minimum, [int]$Maximum) {
    $text = Ask $Label ([string]$Default)
    $value = 0
    if (-not [int]::TryParse($text, [ref]$value) -or $value -lt $Minimum -or $value -gt $Maximum) {
        throw "$Label must be an integer from $Minimum through $Maximum."
    }
    $value
}

function Ask-Rate([string]$Label, [double]$Default) {
    $culture = [Globalization.CultureInfo]::InvariantCulture
    $text = Ask $Label ($Default.ToString('R', $culture))
    $value = 0.0
    if (-not [double]::TryParse($text, [Globalization.NumberStyles]::Float, $culture, [ref]$value) -or
        [double]::IsNaN($value) -or [double]::IsInfinity($value) -or $value -le 0) {
        throw "$Label must be a finite positive number, using a decimal point."
    }
    $value
}

function Ask-Ip([string]$Label, [string]$Default = '') {
    $text = Ask $Label $Default
    if ($text -notmatch '^\d{1,3}(\.\d{1,3}){3}$') { throw "$Label requires a dotted IPv4 address." }
    $ip = [Net.IPAddress]::Parse($text)
    $bytes = $ip.GetAddressBytes()
    if ($bytes[0] -eq 0 -or $bytes[0] -ge 224) { throw "$Label requires a specific unicast IPv4 address." }
    $ip.ToString()
}

function Ask-LocalPath([string]$Label, [string]$Default = '', [string]$Kind = 'Any') {
    $path = Local-Path (Ask $Label $Default)
    if ($Kind -eq 'File' -and -not (Test-Path -LiteralPath $path -PathType Leaf)) {
        throw "Missing file: $path"
    }
    if ($Kind -eq 'Directory' -and -not (Test-Path -LiteralPath $path -PathType Container)) {
        throw "Missing directory: $path"
    }
    $path
}

function Ask-RemotePath([string]$Label, [string]$Default = '') {
    $path = Ask $Label $Default
    if ($path -notmatch '^(?:[A-Za-z]:[\\/]|%[A-Za-z_][A-Za-z0-9_]*%[\\/])') {
        throw "$Label requires an absolute Windows path or a %VARIABLE%\path on the remote machine."
    }
    $path
}

function Ask-SharedPath([string]$Label, [string]$Default, [string]$Drive) {
    $path = (Ask $Label $Default).Replace('/', '\')
    if (-not $path.StartsWith("$Drive\", [StringComparison]::OrdinalIgnoreCase) -or
        $path.Length -le 3 -or @($path.Substring(3).Split('\') | Where-Object { $_ -in @('', '.', '..') }).Count) {
        throw "$Label must be a full path beneath $Drive with no empty, dot or parent components."
    }
    $path
}

function Write-Json([string]$Path, $Value) {
    $json = ConvertTo-Json -InputObject $Value -Depth 30
    $stream = [IO.File]::Open($Path, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
    $writer = [IO.StreamWriter]::new($stream, [Text.UTF8Encoding]::new($false))
    try { $writer.WriteLine($json) } finally { $writer.Dispose() }
}

function Ask-Tls([string]$Label, [string]$Id, [bool]$Remote, [string]$SharedDirectory) {
    $default = "%LOCALAPPDATA%\RemoteTraining\$campaign"
    $directory = if ($Remote) {
        Ask-RemotePath "$Label private TLS directory" $default
    } else { Ask-LocalPath "$Label private TLS directory" $default }
    $identity = Ask-Name "$Label identity-store filename" 'identity.p12'
    $trust = Ask-Name "$Label trust-store filename" 'peers.p12'
    if ($identity -ieq $trust) { throw 'Identity and trust-store filenames must differ.' }
    [ordered]@{
        directory = $directory
        identityFile = $identity
        trustFile = $trust
        identityAlias = (Ask-Name "$Label identity alias" $Id)
        publicCertificate = (Ask-SharedPath "$Label public certificate path" "$SharedDirectory\$Id.cer" $drive)
        validityDays = $validity
        trustedPeers = @()
    }
}

$project = Local-Path $ProjectRoot
$output = Local-Path $OutputDirectory
$helper = Join-Path $PSScriptRoot 'remote_campaign.ps1'
$driver = Join-Path $PSScriptRoot 'learning_campaign.py'
if ($Continuation -and (-not $BaselineCampaign -or $LearningConfig)) {
    throw 'Continuation requires BaselineCampaign and inherits its learning settings without LearningConfig overrides.'
}
if (Test-Path -LiteralPath $output) { throw "OutputDirectory already exists; preserve it: $output" }
foreach ($file in @($helper, $driver, "$project\training\cli.py", "$project\training\remote.py")) {
    if (-not (Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing required file: $file" }
}
$tokens = $null
$parseErrors = $null
$helperAst = [Management.Automation.Language.Parser]::ParseFile($helper, [ref]$tokens, [ref]$parseErrors)
if ($parseErrors.Count -gt 0 -or $null -eq $helperAst.ParamBlock) { throw 'The helper has invalid syntax.' }
$parameters = @($helperAst.ParamBlock.Parameters | ForEach-Object { $_.Name.VariablePath.UserPath })
foreach ($name in @('Action', 'Settings', 'WorkerTemplate', 'RoundNumber', 'FromRun')) {
    if ($parameters -notcontains $name) { throw 'Install the JSON-settings version of remote_campaign.ps1 beside this generator.' }
}
$pythonText = [Environment]::ExpandEnvironmentVariables($Python)
if ($pythonText -match '[\\/]') { $pythonText = Local-Path $pythonText }
$pythonExe = (Get-Command $pythonText -CommandType Application).Source
$baseline = if ($BaselineCampaign) { Local-Path $BaselineCampaign } else { '-' }
$learningInput = if ($LearningConfig) { Local-Path $LearningConfig } else { '-' }
$defaultsCode = @'
import json, sys
from dataclasses import asdict
from pathlib import Path
sys.path.insert(0, sys.argv[1])
from training.artifacts import read_json
from training.settings import Settings, SCHEMA
defaults = dict(policy='', anchor='', valueModel='', seedLedger='', referenceExport='')
learning = asdict(Settings())
if sys.argv[2] != '-':
    run = Path(sys.argv[2])
    identity = read_json(run / 'identity.json')
    plan = read_json(run / 'protocol.json', identity['protocol'])
    if identity['schema'] != SCHEMA or plan['schema'] != SCHEMA or identity['run_id'] != plan['run_id']:
        raise ValueError('Unsupported baseline campaign')
    learning = asdict(Settings(**plan['settings']))
    defaults.update(policy=str(run / 'assets/incumbent/policy.pt'),
        anchor=str(run / 'assets/anchor.bin'), valueModel=str(run / 'assets/incumbent/value.bin'),
        seedLedger=plan['seeds']['ledger'], referenceExport=str(run / 'assets/incumbent/policy-java'))
if sys.argv[3] != '-':
    learning = asdict(Settings(**read_json(sys.argv[3])))
print(json.dumps(dict(inputs=defaults, learning=learning)))
'@
$raw = @(Invoke-Program $pythonExe @('-B', '-X', 'utf8', '-c', $defaultsCode, $project, $baseline, $learningInput))
$defaults = ($raw -join "`n") | ConvertFrom-Json

Write-Host 'Enter paths without surrounding quotes. Enter accepts a displayed default.'
if ($Continuation) {
    Write-Host 'Use Prepare then Run: final learner, Adam state, historical replay and fixed reference are inherited.'
} else {
    Write-Host 'BaselineCampaign uses its ORIGINAL INCUMBENT; final learner/optimizer continuation is a separate action.'
}
$campaign = Ask-Id 'New campaign name' 'campaign-001'
$drive = (Ask 'Shared drive letter including colon' 'Z:').ToUpperInvariant()
if ($drive -notmatch '^[A-Z]:$') { throw 'Use one drive letter followed by a colon.' }
if ($output.StartsWith("$drive\", [StringComparison]::OrdinalIgnoreCase) -or $output.StartsWith('\\')) {
    throw 'Keep OutputDirectory on a local coordinator disk, separate from the shared mapping.'
}
$run = Ask-SharedPath 'New shared campaign directory' "$drive\campaigns\$campaign" $drive
$config = Ask-SharedPath 'New shared worker configuration file' "$drive\config\$campaign\workers.json" $drive
if ($config -ieq $run) { throw 'Campaign directory and worker configuration paths must differ.' }
if (Get-PSDrive -Name $drive.Substring(0, 1) -ErrorAction SilentlyContinue) {
    foreach ($path in @($run, $config)) {
        if (Test-Path -LiteralPath $path) { throw "New campaign/configuration path already exists: $path" }
    }
} else { Write-Warning "Mount $drive and check that the campaign/configuration paths are unused before initializing." }
$desktopIp = Ask-Ip 'Desktop private/VPN IPv4'
$remoteIp = Ask-Ip 'Remote worker private/VPN IPv4'
if ($desktopIp -eq $remoteIp -or [Net.IPAddress]::IsLoopback([Net.IPAddress]::Parse($desktopIp)) -or
    [Net.IPAddress]::IsLoopback([Net.IPAddress]::Parse($remoteIp))) {
    throw 'Desktop and remote network addresses must be distinct and non-loopback.'
}
$shareName = Ask-Name 'SMB share name' 'TrainData'
$shareRoot = Ask-LocalPath 'Desktop directory backing the SMB share'
$shareUser = Ask-Name 'Desktop local SMB username' 'TrainShare'
$account = "$env:COMPUTERNAME\$shareUser"
$localId = Ask-Id 'Local worker ID' 'local'
$remoteId = Ask-Id 'Remote worker ID' 'cloud'
if ($localId -eq $remoteId) { throw 'Worker IDs must differ.' }
$localIp = Ask-Ip 'Local worker loopback IPv4' '127.0.0.1'
if (-not [Net.IPAddress]::IsLoopback([Net.IPAddress]::Parse($localIp))) { throw 'Local worker must use loopback.' }
$timeout = Ask-Int 'Job timeout in seconds' 7200 1 604800
$nodes = @()
foreach ($entry in @(@('Local', $localId, $localIp), @('Remote', $remoteId, $remoteIp))) {
    $nodes += [ordered]@{
        id = $entry[1]; ip = $entry[2]
        port = (Ask-Int "$($entry[0]) worker TCP port" 7443 1 65535)
        slots = (Ask-Int "$($entry[0]) worker slots" 8 1 32)
        heap_mib = (Ask-Int "$($entry[0]) per-game JVM heap MiB" 1024 64 65536)
    }
}
$jdk = Ask-LocalPath 'Desktop JDK directory containing bin' $env:JAVA_HOME 'Directory'
foreach ($file in @('java.exe', 'javac.exe', 'keytool.exe')) {
    if (-not (Test-Path -LiteralPath (Join-Path $jdk "bin\$file") -PathType Leaf)) {
        throw "Missing JDK executable: $file"
    }
}
$remoteJdk = Ask-RemotePath 'Remote JDK directory containing bin'
$remotePython = Ask 'Remote Python command or full executable path' 'python'
if ($remotePython -match '[\\/]' -and $remotePython -notmatch '^(?:[A-Za-z]:[\\/]|%[A-Za-z_][A-Za-z0-9_]*%[\\/])') {
    throw 'Remote Python must be a command name or an absolute remote executable path.'
}
$smbRule = Ask-Name 'Desktop SMB firewall rule name' "$campaign-SMB"
$workerRule = Ask-Name 'Remote worker firewall rule name' "$campaign-$remoteId-worker"
$validity = Ask-Int 'Validity in days for newly created certificates' 365 1 3650
$sharedDirectory = Split-Path -Parent $config
$localTls = Ask-Tls 'Desktop' $localId $false $sharedDirectory
$remoteTls = Ask-Tls 'Remote' $remoteId $true $sharedDirectory
if ($localTls.identityAlias -ieq $remoteTls.identityAlias -or
    $localTls.publicCertificate -ieq $remoteTls.publicCertificate) {
    throw 'The two certificate aliases and public certificate paths must be distinct.'
}
foreach ($certificate in @($localTls.publicCertificate, $remoteTls.publicCertificate)) {
    if ($certificate -ieq $config -or $certificate -ieq $run) {
        throw 'Certificate paths must differ from the worker configuration and campaign directory.'
    }
}
$localTls.trustedPeers = @(
    [ordered]@{ alias = $localTls.identityAlias; certificate = $localTls.publicCertificate },
    [ordered]@{ alias = $remoteTls.identityAlias; certificate = $remoteTls.publicCertificate }
)
$remoteTls.trustedPeers = @(
    [ordered]@{ alias = $localTls.identityAlias; certificate = $localTls.publicCertificate }
)

$classpath = @()
$count = Ask-Int 'Number of initialization classpath entries' 2 1 32
for ($index = 0; $index -lt $count; $index++) {
    $suggested = if ($index -eq 0) { Join-Path $project ('out\production\' + (Split-Path $project -Leaf)) } else { '' }
    $path = Ask-LocalPath "Classpath entry $($index + 1) (directory or JAR)" $suggested
    if (-not (Test-Path -LiteralPath $path)) { throw "Missing classpath entry: $path" }
    if ((Test-Path -LiteralPath $path -PathType Container) -and
        (Test-Path -LiteralPath (Join-Path $path 'game\GamePhase.class'))) {
        throw 'Stale game.GamePhase class. Perform a clean project rebuild.'
    }
    $classpath += $path
}
$init = [ordered]@{
    projectRoot = $project; learningConfig = (Join-Path $output 'learning.json'); classpath = $classpath
}
foreach ($name in @('policy', 'anchor', 'valueModel', 'seedLedger')) {
    $init[$name] = Ask-LocalPath "Initialization $name file" $defaults.inputs.$name 'File'
}
$init.referenceExport = Ask-LocalPath 'Matching policy Java-export directory' $defaults.inputs.referenceExport 'Directory'

$learning = $defaults.learning
if ($Continuation) {
    Write-Host 'All learning settings are inherited unchanged. Prepare validates the source and replay contract.'
} else {
    Write-Host 'Learning values come from LearningConfig, otherwise BaselineCampaign, otherwise trainer defaults.'
    $learning.rounds = Ask-Int 'Learning rounds' $learning.rounds 1 1000
    $learning.train_games = Ask-Int 'Training games per round' $learning.train_games 1 512
    $learning.validation_games = Ask-Int 'Validation games per round' $learning.validation_games 2 512
    $learning.device = Ask 'Coordinator fitting device: cpu or cuda' $learning.device
    $learning.learning_rate = Ask-Rate 'Policy learning rate' $learning.learning_rate
    $learning.value_learning_rate = Ask-Rate 'Value learning rate' $learning.value_learning_rate
    $learning.warmup_steps = Ask-Int 'Optimizer warmup steps' $learning.warmup_steps 0 100000
}

$coordinator = [ordered]@{
    schema = 'remote-campaign-helper-v1'; role = 'coordinator'; workerId = $localId
    run = $run; workerConfig = $config; python = $pythonExe; javaHome = $jdk
    share = [ordered]@{
        hostIp = $desktopIp; name = $shareName; drive = $drive; root = $shareRoot
        account = $account; allowedClientIps = @($remoteIp); firewallRule = $smbRule
    }
    tls = $localTls; initialize = $init
}
if ($Continuation) { $coordinator.fromRun = $baseline }
$worker = [ordered]@{
    schema = 'remote-campaign-helper-v1'; role = 'worker'; workerId = $remoteId
    run = $run; workerConfig = $config; python = $remotePython; javaHome = $remoteJdk
    share = [ordered]@{ hostIp = $desktopIp; name = $shareName; drive = $drive; account = $account }
    workerFirewall = [ordered]@{ name = $workerRule; allowedClientIps = @($desktopIp) }
    tls = $remoteTls
}
$workers = [ordered]@{ schema = 'jreferee-remote-workers-v1'; job_timeout_seconds = $timeout; workers = $nodes }
$validateCode = @'
import sqlite3, sys
from pathlib import Path
sys.path.insert(0, sys.argv[1])
from training.artifacts import read_json
from training.settings import Settings
from training.remote import Configuration
from training.experiment import reference_export
folder = Path(sys.argv[2])
Settings(**read_json(folder / 'learning.json'))
Configuration.read(folder / 'workers-template.json')
init = read_json(folder / 'coordinator.json')['initialize']
reference_export(init['policy'], init['anchor'], init['referenceExport'])
ledger = Path(init['seedLedger']).resolve()
with sqlite3.connect(ledger.as_uri() + '?mode=ro', uri=True) as db:
    if db.execute('SELECT MAX(last) FROM reservations').fetchone()[0] is None:
        raise ValueError('Use an initialized seed ledger containing existing reservations')
print('Learning settings, worker settings, reference export and existing seed ledger verified.')
'@
$parent = Split-Path -Parent $output
$null = New-Item -ItemType Directory -Path $parent -Force
$staging = Join-Path $parent ('.remote-config-' + [Guid]::NewGuid().ToString('N'))
$null = New-Item -ItemType Directory -Path $staging
$files = @('coordinator.json', 'worker.json', 'workers-template.json', 'learning.json',
           'remote_campaign.ps1', 'learning_campaign.py')
try {
    Write-Json (Join-Path $staging 'coordinator.json') $coordinator
    Write-Json (Join-Path $staging 'worker.json') $worker
    Write-Json (Join-Path $staging 'workers-template.json') $workers
    Write-Json (Join-Path $staging 'learning.json') $learning
    Copy-Item -LiteralPath $helper -Destination (Join-Path $staging 'remote_campaign.ps1')
    Copy-Item -LiteralPath $driver -Destination (Join-Path $staging 'learning_campaign.py')
    Invoke-Program $pythonExe @('-B', '-X', 'utf8', '-c', $validateCode, $project, $staging)
    [IO.Directory]::Move($staging, $output)
} finally {
    if (Test-Path -LiteralPath $staging) {
        foreach ($file in $files) {
            $path = Join-Path $staging $file
            if (Test-Path -LiteralPath $path -PathType Leaf) { Remove-Item -LiteralPath $path }
        }
        [IO.Directory]::Delete($staging, $false)
    }
}
Write-Host "Created local configuration bundle: $output"
Write-Host "Campaign destination: $run"
Write-Host "Shared worker configuration destination: $config"
Write-Host "SMB account: $account"
Write-Host 'Copy worker.json and remote_campaign.ps1 to a local folder on the remote machine.'
if ($Continuation) {
    Write-Host 'Mount, Prepare with workers-template.json, review continuation-preparation.json, Configure, provision TLS, start workers, Check, Run.'
} else {
    Write-Host 'Review learning.json. Mount, Initialize once, Configure with workers-template.json, then provision TLS and start workers.'
}