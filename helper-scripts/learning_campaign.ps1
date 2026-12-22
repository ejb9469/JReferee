<#
.SYNOPSIS
Prepares or resumes an unchanged-budget continuation from a completed campaign.
.EXAMPLE
.\helper-scripts\learning_campaign.ps1 -Stage Prepare -FromRun data\learning-stochastic-010 -Run data\learning-stochastic-011
.EXAMPLE
.\helper-scripts\learning_campaign.ps1 -Stage Run -FromRun data\learning-stochastic-010 -Run data\learning-stochastic-011
.DESCRIPTION
Place both launchers in the JReferee root's helper-scripts/ directory. The
project root defaults to that directory's parent, independently of the working
directory; ProjectRoot overrides it. Campaign paths are relative to that root,
and absolute campaign paths are accepted.
The existing CUDA environment, frozen helpers, replay budget, Adam state,
seed ledger and fixed reference are inherited. Review the destination's
continuation-preparation.json before Run. Repeat the same stage after an
interruption. Keep the original launcher for an already prepared campaign.
#>
param(
    [ValidateSet('Prepare', 'Run')]
    [string]$Stage = 'Prepare',
    [Parameter(Mandatory = $true)]
    [string]$FromRun,
    [Parameter(Mandatory = $true)]
    [string]$Run,
    [string]$ProjectRoot = (Split-Path -Parent $PSScriptRoot)
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$root = (Resolve-Path -LiteralPath $ProjectRoot).Path
$python = Join-Path $root '.venv-cuda\Scripts\python.exe'
$driver = Join-Path $PSScriptRoot 'learning_campaign.py'

foreach ($path in @($python, $driver)) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        throw "Required file is missing: $path"
    }
}

Push-Location -LiteralPath $root
try {
    $global:LASTEXITCODE = -1
    & $python -B $driver ($Stage.ToLowerInvariant()) `
        --repo-root $root --from-run $FromRun --run $Run
    if ($LASTEXITCODE -ne 0) {
        throw 'Continuation stopped. Preserve the traceback, named logs, campaigns and seed ledger. Repeat the same stage after resolving the error; never delete a partial campaign to recycle its seeds.'
    }
}
finally {
    Pop-Location
}
