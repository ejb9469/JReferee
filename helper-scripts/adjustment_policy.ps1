param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('Export', 'Train', 'Check')]
    [string]$Stage,
    [string]$RuntimeFromRun,
    [string]$Approvals,
    [string]$Dataset,
    [string]$Output,
    [string]$Python = '.\.venv-cuda\Scripts\python.exe',
    [ValidateRange(1, 10000)][int]$Epochs = 20,
    [ValidateRange(16, 128)][int]$Hidden = 32,
    [ValidateRange(1, 256)][int]$Threads = 4,
    [ValidateSet('cpu', 'cuda')][string]$Device = 'cpu'
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$repo = Split-Path -Parent $PSScriptRoot
$build = $null

function Assert-Receipt([string]$Path, $Pin) {
    $file = Get-Item -LiteralPath $Path
    if ($file.PSIsContainer -or ($file.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
            $file.Length -ne $Pin.bytes -or
            (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant() -ne $Pin.sha256) {
        throw "Pinned input changed: $Path"
    }
}

function Invoke-Checked([string]$Executable, [string[]]$Arguments) {
    $global:LASTEXITCODE = -1
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "Adjustment $Stage stopped with exit code $LASTEXITCODE. Preserve the output and use a new output directory on retry."
    }
}

Push-Location $repo
try {
    if ($Stage -eq 'Train') {
        if (-not $Dataset -or -not $Output) { throw 'Train requires -Dataset and -Output.' }
        Invoke-Checked $Python @('-B', '-m', 'training.adjustments', 'train',
            '--dataset', $Dataset, '--output', $Output, '--epochs', "$Epochs",
            '--hidden', "$Hidden", '--threads', "$Threads", '--device', $Device)
    } else {
        if (-not $RuntimeFromRun) { throw 'Export and Check require -RuntimeFromRun for read-only JDK/classpath discovery.' }
        if ($Stage -eq 'Export' -and (-not $Approvals -or -not $Dataset)) {
            throw 'Export requires -Approvals and a new -Dataset directory.'
        }
        if ($Stage -eq 'Check' -and -not $Output) { throw 'Check requires -Output pointing to a completed model bundle.' }
        $run = (Resolve-Path -LiteralPath $RuntimeFromRun).Path
        $identity = Get-Content -LiteralPath (Join-Path $run 'identity.json') -Raw | ConvertFrom-Json
        $protocolPath = Join-Path $run 'protocol.json'
        Assert-Receipt $protocolPath $identity.protocol
        $plan = Get-Content -LiteralPath $protocolPath -Raw | ConvertFrom-Json
        Assert-Receipt $plan.java $plan.java_receipt
        $entries = @($plan.classpath | ForEach-Object {
            if ([IO.Path]::IsPathRooted($_.file) -or $_.file -match '(^|[\\/])\.\.([\\/]|$)') {
                throw 'Invalid frozen classpath member.'
            }
            $path = Join-Path $run $_.file
            Assert-Receipt $path $_
            $path
        })
        if ($entries.Count -eq 0) { throw 'The source protocol has no frozen classpath.' }
        $compiler = Join-Path (Split-Path -Parent $plan.java) ('javac' + [IO.Path]::GetExtension($plan.java))
        if (-not (Test-Path -LiteralPath $compiler -PathType Leaf)) { throw "Missing matching JDK compiler: $compiler" }
        $build = Join-Path ([IO.Path]::GetTempPath()) ('jreferee-adjustments-' + [guid]::NewGuid().ToString('N'))
        New-Item -ItemType Directory -Path $build | Out-Null
        $classpath = $entries -join [IO.Path]::PathSeparator
        Invoke-Checked $compiler @('-encoding', 'UTF-8', '-Xprefer:source', '-cp', $classpath, '-sourcepath', 'src',
            '-d', $build, 'src/_app/AdjustmentDatasetApp.java',
            'src/testing/selfcheck/AdjustmentPolicySelfCheck.java')
        $classpath = $build + [IO.Path]::PathSeparator + $classpath
        if ($Stage -eq 'Export') {
            Invoke-Checked $plan.java @('-Xmx1g', '-cp', $classpath, '_app.AdjustmentDatasetApp', $Approvals, $Dataset)
        } else {
            Invoke-Checked $Python @('-B', '-m', 'training.adjustments', 'verify', '--model-dir', $Output)
            Invoke-Checked $plan.java @('-Xmx1g', '-cp', $classpath,
                'testing.selfcheck.AdjustmentPolicySelfCheck', '--parity',
                (Join-Path $Output 'model.json'), (Join-Path $Output 'parity.json'))
        }
    }
    Write-Host 'Campaigns, seed reservations, reference packages and deployment were not modified.'
} finally {
    if ($build -and (Test-Path -LiteralPath $build)) {
        Remove-Item -LiteralPath $build -Recurse -Force
    }
    Pop-Location
}
