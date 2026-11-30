param(
    [switch]$PrepareOnly,
    [string]$Admission = '',
    [long]$FirstSeed = -1,
    [ValidateRange(1, 8)][int]$Workers = 4,
    [string]$Python = '.\.venv-cuda\Scripts\python.exe',
    [ValidateNotNullOrEmpty()][string]$JavaHome = 'C:\Program Files\Java\jdk-25',
    [string]$InitialPolicy = 'data\movement-self-play-v5\policy.pt',
    [string]$ReferenceExport = '',
    [string]$Anchor = 'data\movement-linear-v1\policy.bin',
    [string]$Value = 'data\value-java-v1\model.bin'
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$base = 'out\production\JReferee'
$java = Join-Path $JavaHome 'bin\java.exe'
$javac = Join-Path $JavaHome 'bin\javac.exe'
foreach ($path in @($Python, $java, $javac, (Join-Path $base 'game\Game.class'), 'v6_prepare.py',
        'v6_run.py', 'webdiplomacy_catalog_audit.py', 'neural\reanalysis_cache.py')) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        throw "Required file is missing: $path"
    }
}
$java = (Resolve-Path -LiteralPath $java).ProviderPath
$javac = (Resolve-Path -LiteralPath $javac).ProviderPath
foreach ($name in @('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS')) {
    if (-not [string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($name))) {
        throw "Unset $name before starting; worker JVM options must be explicit."
    }
}
Write-Host "Python: $Python"
Write-Host "Java: $java"
Write-Host "Compiler: $javac"
Write-Host "Java workers: $Workers (up to 1 GiB heap per collection/evaluation JVM)"
Write-Host 'CUDA is used for policy fitting. Catalog preparation and Java search use the CPU.'
$global:LASTEXITCODE = -1
& $Python -m py_compile v6_prepare.py v6_run.py neural/reanalysis_cache.py
if ($global:LASTEXITCODE -ne 0) { throw 'v6 Python syntax check failed.' }
$global:LASTEXITCODE = -1
& $Python -m unittest test_v6_prepare test_v6_run neural.test_reanalysis_cache -q
if ($global:LASTEXITCODE -ne 0) { throw 'v6 unit tests failed; no preparation or fitting was started.' }

$classes = Join-Path 'out' ('v6-classes-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $classes | Out-Null
$sources = @(
    'src\io\training\MovementFingerprints.java',
    'src\parsing\webdiplomacy\WebDiplomacyAdapter.java',
    'src\_app\WebDiplomacyReplayApp.java',
    'src\_app\TrainingSourcePilotApp.java',
    'src\agents\execution\GameRunner.java',
    'src\io\training\SelfPlayDataset.java',
    'src\io\training\NeuralSelfPlayCache.java',
    'src\io\training\NeuralReanalysisCache.java',
    'src\_app\CatalogFingerprintApp.java',
    'src\_app\WebDiplomacyReanalysisApp.java',
    'src\_app\SelfPlayGameApp.java',
    'src\_app\SelfPlayBatchApp.java',
    'src\_app\PolicyMatchWorkerApp.java',
    'src\testing\selfcheck\GruPolicySelfCheck.java',
    'src\testing\selfcheck\WebDiplomacyParserSelfCheck.java',
    'src\testing\selfcheck\WebDiplomacyV6SelfCheck.java'
)
$global:LASTEXITCODE = -1
& $javac --release 25 -encoding UTF-8 -classpath $base -d $classes @sources
if ($global:LASTEXITCODE -ne 0) { throw 'v6 compilation failed; no preparation or fitting was started.' }
$classpath = "$classes;$base"
$global:LASTEXITCODE = -1
& $java -Xmx1g -cp $classpath testing.selfcheck.WebDiplomacyV6SelfCheck
if ($global:LASTEXITCODE -ne 0) { throw 'v6 source-boundary self-check failed.' }

if ([string]::IsNullOrWhiteSpace($Admission)) {
    $prepared = Join-Path 'data' ('v6-inputs-' + [guid]::NewGuid().ToString('N'))
    $prepareArgs = @('v6_prepare.py', '--classpath', $classpath, '--java', $java,
        '--workers', [string][Math]::Min(4, $Workers), '--output', $prepared)
    $global:LASTEXITCODE = -1
    & $Python @prepareArgs
    if ($global:LASTEXITCODE -notin @(0, 2)) {
        throw 'v6 preparation failed before normal completion.'
    }
    $Admission = Join-Path $prepared 'admission.json'
}
$admitted = Get-Content -LiteralPath $Admission -Raw | ConvertFrom-Json
if ($admitted.schema -ne 'jreferee-webdiplomacy-reanalysis-admission-v1' -or
        $admitted.complete -ne $true) {
    throw 'Unexpected v6 admission report.'
}
Write-Host "Admission report: $Admission"
if ($admitted.ready -ne $true) {
    Write-Host 'Preparation completed with blockers. No collection or fitting was started.'
    return
}
if ($PrepareOnly) {
    Write-Host "Prepared $($admitted.games.Count) source games. No collection or fitting was started."
    return
}
if ($FirstSeed -lt 0) {
    $needed = 64 + $admitted.games.Count + 112
    $FirstSeed = [long](Read-Host "First unused seed from your ledger (reserve $needed consecutive seeds)")
}
$run = Join-Path 'data' ('v6-experiment-' + [guid]::NewGuid().ToString('N'))
$runArgs = @('v6_run.py', '--admission', $Admission, '--output', $run,
    '--classpath', $classpath, '--java', $java, '--workers', [string]$Workers,
    '--first-seed', [string]$FirstSeed, '--initial-policy', $InitialPolicy,
    '--anchor', $Anchor, '--value', $Value)
if (-not [string]::IsNullOrWhiteSpace($ReferenceExport)) {
    $runArgs += @('--reference-export', $ReferenceExport)
}
$global:LASTEXITCODE = -1
& $Python @runArgs
if ($global:LASTEXITCODE -ne 0) {
    throw "v6 input freezing failed. No collection or fitting was started; inspect $run."
}
$global:LASTEXITCODE = -1
& $Python (Join-Path $run 'runtime\v6_run.py') --execute $run
if ($global:LASTEXITCODE -ne 0) {
    throw "v6 collection/fitting failed. Preserve the diagnostic artifacts under $run."
}
$execution = Get-Content -LiteralPath (Join-Path $run 'execution.json') -Raw | ConvertFrom-Json
if ($execution.schema -ne 'jreferee-v6-experiment-v1' -or $execution.complete -ne $false -or
        $execution.state -ne 'READY_FOR_NATIVE_PAIRED_MATCHES' -or $execution.matches.Count -ne 2) {
    throw 'v6 did not publish the expected paired-match handoff.'
}
foreach ($match in $execution.matches) {
    $hash = (Get-FileHash -LiteralPath $match.configuration -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($hash -ne $match.sha256) { throw 'A frozen match configuration changed.' }
    $global:LASTEXITCODE = -1
    & $execution.java -Xmx1g -cp $execution.classpath _app.PolicyMatchWorkerApp $match.configuration
    if ($global:LASTEXITCODE -ne 0) {
        throw "Paired evaluation failed. Preserve $($match.output) for diagnosis."
    }
}
$global:LASTEXITCODE = -1
& $Python (Join-Path $run 'runtime\v6_run.py') --summarize $run
if ($global:LASTEXITCODE -ne 0) { throw 'v6 evaluation readback failed; no completion claim was made.' }
Write-Host "Completed v6 experiment: $(Join-Path $run 'summary.json')"
Write-Host 'The human anchor and value model are unchanged. No automatic promotion was performed.'