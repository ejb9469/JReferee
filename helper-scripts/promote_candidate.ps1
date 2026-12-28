<#
.SYNOPSIS
Prepare, activate, inspect, launch, or roll back a confirmed JReferee candidate.
.DESCRIPTION
Place with promote_candidate.py and PromotionRuntimeCheck.java in helper-scripts/.
Prepare requires a completed confirmation and its reviewed result.json SHA-256.
It writes a separate promotion directory. Activate requires the prepared package
hash and atomically updates the helper-managed active selection. Other launchers
are not reconfigured. Launch reads that selection and starts a recorded
SelfPlayGameApp game; it requires an explicitly chosen unused seed and new output.
Prepare can restore two missing empty configuration directories in the campaign's
copied reference after receipt checks, then runs the original package verifier.
Frozen file contents, training state, and benchmark identity stay unchanged.
Keep failed attempts. After updating helpers, use a new promotion output path;
an existing request pins the helper version that created it.
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('Prepare', 'Activate', 'Rollback', 'Status', 'Launch')]
    [string]$Stage,
    [string]$ProjectRoot = (Split-Path -Parent $PSScriptRoot),
    [string]$Confirmation,
    [string]$Output,
    [string]$ActiveFile = 'data\deployment\active-agent.json',
    [string]$ResultSha256,
    [string]$PackageSha256,
    [string]$GameOutput,
    [string]$GameSeed
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$root = (Resolve-Path -LiteralPath $ProjectRoot).Path
$python = Join-Path $root '.venv-cuda\Scripts\python.exe'
$driver = Join-Path $PSScriptRoot 'promote_candidate.py'
foreach ($path in @($python, $driver)) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        throw "Required file is missing: $path"
    }
}
$arguments = @(
    '-B', $driver, $Stage.ToLowerInvariant(),
    '--repo-root', $root, '--active-file', $ActiveFile
)
foreach ($pair in @(
        @('--confirmation', $Confirmation), @('--output', $Output),
        @('--result-sha256', $ResultSha256), @('--package-sha256', $PackageSha256),
        @('--game-output', $GameOutput), @('--game-seed', $GameSeed))) {
    if (-not [string]::IsNullOrWhiteSpace($pair[1])) {
        $arguments += $pair
    }
}
Push-Location -LiteralPath $root
try {
    $global:LASTEXITCODE = -1
    & $python @arguments
    if ($LASTEXITCODE -ne 0) {
        throw 'Promotion helper stopped. Preserve the traceback, output and logs. Do not edit frozen artifacts or bypass a failed check.'
    }
}
finally {
    Pop-Location
}
