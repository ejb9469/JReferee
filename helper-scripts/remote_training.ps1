<#
.SYNOPSIS
Runs the frozen remote policy/value trainer or a receiving worker.
.EXAMPLE
.\helper-scripts\remote_training.ps1 -Action Worker -Config workers.json -Run data\remote-001 -WorkerId worker-a -JavaHome 'C:\Program Files\Java\jdk-25' -Python python
.EXAMPLE
.\helper-scripts\remote_training.ps1 -Action Run -Config workers.json -Run data\remote-001
.DESCRIPTION
Initialize a new campaign with the updated training package first. All nodes
must see the campaign at the same absolute shared path. Configure the four
JREFEREE_TLS_* environment variables on each node before starting it.
Check verifies mutual TLS, campaign identity and shared read/write access.
Run collects remotely and fits policy/value networks on the coordinator.
#>
param(
    [ValidateSet('Worker', 'Check', 'Collect', 'Run')]
    [string]$Action = 'Check',
    [Parameter(Mandatory = $true)]
    [string]$Config,
    [Parameter(Mandatory = $true)]
    [string]$Run,
    [string]$WorkerId,
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$Python,
    [string]$ProjectRoot = (Split-Path -Parent $PSScriptRoot)
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$root = (Resolve-Path -LiteralPath $ProjectRoot).Path

Push-Location -LiteralPath $root
try {
    $runPath = (Resolve-Path -LiteralPath $Run).Path
    $configPath = (Resolve-Path -LiteralPath $Config).Path
    $driver = Join-Path $runPath 'runtime/training/remote.py'
    if (-not (Test-Path -LiteralPath $driver -PathType Leaf)) {
        throw 'Initialize a new campaign with remote support. Preserve existing frozen campaigns.'
    }
    if (-not $Python) {
        $environmentPython = Join-Path $root '.venv-cuda/Scripts/python.exe'
        $Python = if (Test-Path -LiteralPath $environmentPython -PathType Leaf) {
            $environmentPython
        } else {
            (Get-Command python -CommandType Application -ErrorAction Stop).Source
        }
    }
    $arguments = @('-B', '-X', 'utf8', $driver, $Action.ToLowerInvariant(),
                   '--config', $configPath, '--run', $runPath)
    if ($Action -eq 'Worker') {
        if (-not $WorkerId -or -not $JavaHome) {
            throw 'Worker mode requires WorkerId and JavaHome (or JAVA_HOME).'
        }
        $arguments += @('--worker-id', $WorkerId, '--java-home',
                        (Resolve-Path -LiteralPath $JavaHome).Path)
    } elseif ($WorkerId) {
        throw 'WorkerId applies only to Worker mode.'
    }
    $global:LASTEXITCODE = -1
    & $Python @arguments
    if ($LASTEXITCODE -ne 0) {
        throw 'Remote training stopped. Preserve the campaign, seed ledger and logs. An unknown remote outcome must be resolved before resubmission.'
    }
}
finally {
    Pop-Location
}