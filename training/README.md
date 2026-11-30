# Persistent policy/value learning

`python -m training` manages a learner separately from the frozen incumbent.
Its default incumbent is v5. The fixed human anchor, original incumbent files,
and completed v6 artifacts are never updated. Evaluation has no promotion step.

## Installation scope

Install the Python package and its Java dependencies before running any commands.
Keep the project-root `README.md`, `.gitignore`, `JReferee.iml`, and existing
`.idea` configuration in place. No root-level launcher is required.

Only the seven obsolete scripts named in the cleanup section are retired.
Preserve all existing model files, catalogs, datasets, reports, seed ledgers,
and frozen run runtimes. There is no root-level `.txt` deletion in this migration.

## Algorithm and relationship to Diplodocus

This follows the learning structure in *Mastering the Game of No-Press Diplomacy
via Human-Regularized Reinforcement Learning and Planning*, arXiv:2210.05492,
Sections 2.3 and 4.1, Appendix H, Algorithm 2, and Table 7:

1. Freeze a producer policy and value snapshot for the next collection round.
2. At each movement position, propose complete actions and run one shared
   DiL-piKL solve. The human imitation anchor remains fixed.
3. Sample a training lambda independently for each living power. Distill that
   type's averaged search policy with complete-action cross-entropy. Actual
   play uses the sampled type, with epsilon exploration over its candidate pool.
4. Independently sample fresh joint actions from the returned population
   mixtures. Resolve each through intervening retreats and adjustments to the
   next movement. Train the value network toward their mean successor value.
5. Publish both updated networks and their optimizer state after numerical
   Python/Java parity. Use those networks to generate the following round.

The value contract is `jreferee-movement-bootstrap-sos-v1`: discount one, no
intermediate reward, exact SoS at a solo or the fixed winter horizon, and
otherwise a frozen producer-network prediction at the next movement. Eliminated
powers have zero continuation mass. These fresh backups are recorded separately
from search's historical per-candidate Q estimates. Every actual game is replayed
before its target manifest is published.

LOW training samples `{0.0001, 0.1}` equally; HIGH samples `{0.01, 0.1}` equally.
The existing eleven-feature type adapter uses two zero-weight padding slots.
Existing deployment/opening profiles are unchanged. Training policy targets and
actual exploratory actions are recorded independently.

Repository-scale adaptations are explicit: synchronous finite rounds, existing
small networks and hybrid candidate generation, a fixed final year, and uniform
candidate sampling in retreat/adjustment phases. The paper uses asynchronous
learning, larger networks and budgets, and stochastic ending rules. This package
implements an adapted learning loop; it does not reproduce the paper's reported
playing strength. Historical position reanalysis is outside this loop.

## Installation checks on Windows

Run from the project root with the existing CUDA environment, JDK 25 or newer,
and the compiled engine under `out/production/JReferee`. Both Java executables
come from the supplied JDK. **Do not reinstall `neural/requirements.txt` over a
working CUDA PyTorch environment.** No new Python dependencies are required.

Run the focused Python checks after saving all replacement files:

```powershell
& .\.venv-cuda\Scripts\python.exe -m unittest `
    training.tests.test_artifacts training.tests.test_models `
    training.tests.test_catalog training.tests.test_catalog_audit `
    neural.test_self_play_train -q
if ($LASTEXITCODE -ne 0) { throw 'Python checks failed; do not initialize training.' }
```

The real-engine integration check creates random small fixture models, runs two
short CPU learning rounds, exercises recovery and continuation, and replay-checks
a small paired comparison. It uses temporary directories and a private seed
ledger. Its results are engineering evidence only.

Compile an isolated test overlay and run it:

```powershell
& {
    $ErrorActionPreference = 'Stop'
    $PSNativeCommandUseErrorActionPreference = $false
    $python = '.\.venv-cuda\Scripts\python.exe'
    $base = (Resolve-Path -LiteralPath 'out\production\JReferee').Path
    $jdk = 'C:\Program Files\Java\jdk-25'
    $check = Join-Path 'data' ('learning-check-' + [guid]::NewGuid().ToString('N'))

    & $python -c 'from pathlib import Path; import sys; from training.runtime import build; build(sys.argv[1], sys.argv[2], Path(sys.argv[3]))' $jdk $base $check
    if ($LASTEXITCODE -ne 0) { throw 'Integration compilation failed; inspect compile.log.' }

    $classes = (Resolve-Path -LiteralPath (Join-Path $check 'classes')).Path
    $previousJavaHome = $env:JAVA_HOME
    $previousTestClasspath = $env:JREFEREE_TEST_CLASSPATH
    try {
        $env:JAVA_HOME = $jdk
        $env:JREFEREE_TEST_CLASSPATH = "$classes;$base"
        & $python -m unittest training.tests.test_integration -v
        if ($LASTEXITCODE -ne 0) { throw 'Real-engine integration failed; do not initialize training.' }
    }
    finally {
        $env:JAVA_HOME = $previousJavaHome
        $env:JREFEREE_TEST_CLASSPATH = $previousTestClasspath
    }
}
```

Keep the isolated compilation output if a failure needs investigation. Windows
and CUDA execution must be checked in the local environment; a CPU integration
result does not establish either CUDA compatibility or playing strength.

## First campaign

Create and review the complete configuration:

```powershell
& .\.venv-cuda\Scripts\python.exe -m training configure --output data\learning-config.json
if ($LASTEXITCODE -ne 0) { throw 'Configuration failed.' }
```

Defaults are three rounds, 32 TRAIN and 24 separate VALIDATION games per round,
year 1930, eight candidates, 32 search iterations, eight fresh value samples,
LOW training population, and epsilon 0.1. The replay window holds up to three
rounds and 100,000 movement positions. Both networks use Adam at `1e-4`, a
1,000-step warmup, gradient clipping at 0.5, and one scheduled pass per round.
Policy batches contain eight roots, value batches contain 128 positions, and
candidate chunks contain at most 32 actions. Reuse is capped at six training
examples per newly generated example, separately for policy and value.

Four leaf JVMs may run concurrently, each with a maximum 1 GiB heap. Java search,
collection, validation of artifacts, and playing comparisons use CPUs. PyTorch
fitting and neural validation use the configured CUDA device. Change settings
in the configuration before initialization. Production configurations require
at least 24 independent validation games; `development: true` permits smaller
engineering checks and permanently marks their evaluation as development-only.

The initialization example below uses seed `2575`. Use that value only if prior
seed history still ends at `2574` and nothing else has reserved later seeds.
Otherwise replace it with the first unused seed before executing the command.
The program cannot infer reservations made by earlier scripts.

Initialize a new run:

```powershell
& .\.venv-cuda\Scripts\python.exe -m training init `
    --output data\learning-001 `
    --config data\learning-config.json `
    --java-home 'C:\Program Files\Java\jdk-25' `
    --first-seed 2575
if ($LASTEXITCODE -ne 0) { throw 'Initialization failed; inspect the reported log.' }
```

A new ledger requires an explicit first unused seed. Defaults reserve 224 seeds:
168 collection games and 56 independent evaluation pairs.
`data/learning-seeds.sqlite3` records reservations transactionally. Later runs
using that ledger allocate the next range automatically; resumes retain their
existing reservation. Never recycle partially used or failed ranges.

Default asset paths are:

| Role | Path |
| --- | --- |
| Incumbent policy checkpoint | `data/movement-self-play-v5/policy.pt` |
| Fixed human anchor | `data/movement-linear-v1/policy.bin` |
| Incumbent value export | `data/value-java-v1/model.bin` |

Override these with `--initial-policy`, `--anchor`, and `--value` when needed.
`--reference-export` accepts the directory containing the incumbent policy's
`export.json`, `model.bin`, and `parity.bin`. Without it, initialization searches
the checkpoint's parent-parent directory for matching checkpoint/anchor
receipts. Conflicting matches are refused. A Java value binary is sufficient
to initialize the value learner; its original PyTorch checkpoint is unnecessary.
`--classpath` overrides the compiled engine classpath when additional entries
are required.

Initialization compiles an isolated overlay, freezes Java classpath JARs,
Python modules and model assets, reserves the complete seed schedule, and verifies
the initial exports. It starts no self-play games. Keep the run at its original
absolute path, on a local filesystem supporting SQLite locks and atomic hard
links, such as NTFS.

## Run, inspect, resume, and evaluate

```powershell
& .\.venv-cuda\Scripts\python.exe -m training run --run data\learning-001
if ($LASTEXITCODE -ne 0) { throw 'Learning stopped; preserve the run and its logs.' }

& .\.venv-cuda\Scripts\python.exe -m training status --run data\learning-001
if ($LASTEXITCODE -ne 0) { throw 'Status verification failed.' }

& .\.venv-cuda\Scripts\python.exe -m training evaluate --run data\learning-001
if ($LASTEXITCODE -ne 0) { throw 'Evaluation stopped; preserve the run and its logs.' }
```

`run` alternates collection and fitting until every configured round is
published. `collect` performs only the next collection stage; `fit` performs
only the next ready fitting stage. Validation games are assigned before play,
kept out of the training replay, and refreshed each round. Validation loss is
diagnostic: it cannot select epoch zero or revert a scheduled learner update.
Validation reports both root-weighted and whole-game means.

Repeat the same command after an interruption. Completed games, snapshots, and
pairs are verified and reused. Incomplete attempts remain under numbered
`attempt-*` directories; incomplete evaluation workers and journals move under
`abandoned/` before retry. Fitting resumes from the last published model and
optimizer boundary, so an interrupted fitting stage repeats that stage.
It does not resume halfway through a minibatch. The process-owned run lock
prevents concurrent writers. Ctrl+C terminates active leaf JVMs.

The frozen package can also be executed directly, including after repository
code changes:

```powershell
& .\.venv-cuda\Scripts\python.exe data\learning-001\runtime\training run --run data\learning-001
if ($LASTEXITCODE -ne 0) { throw 'Frozen-runtime learning stopped.' }
```

The ordinary module command rejects source changes against its frozen runtime.
Python/numerical-library versions, interpreter and Java executable receipts,
frozen classpaths, and model inputs are checked. Keep the numerical environment
stable for a campaign.

`evaluate` uses the predeclared final round, fresh reserved seeds, and eight
complete seven-power rotations by default: 56 paired comparisons / 112 games.
One candidate plays against six reference agents, paired with an all-reference
control. The deployment budget is eight candidates and 16 iterations.
Both actual network tensor identities are checked before scheduling matches;
unchanged parameters skip the comparison even if checkpoint metadata differs.

The candidate uses learned policy/value weights and the movement-bootstrap
evaluator, with uniform auxiliary actions. v5 retains its original evaluator
and auxiliary behavior. Thus this measures the combined learner/continuation
change. It cannot attribute a result solely to the policy or solely to the
value network. Uncertainty is calculated over whole seven-power rotations,
using a two-sided 95% Student-t interval. Finite-horizon scores include cutoffs.
Even positive evidence against this opponent does not establish general or
human-compatible strength. No model becomes incumbent automatically.

## Carry the learner forward

After a campaign finishes learning, start another without changing its incumbent:

```powershell
& .\.venv-cuda\Scripts\python.exe -m training continue `
    --from-run data\learning-001 --output data\learning-002
if ($LASTEXITCODE -ne 0) { throw 'Continuation initialization failed.' }

& .\.venv-cuda\Scripts\python.exe -m training run --run data\learning-002
if ($LASTEXITCODE -ne 0) { throw 'Learning stopped.' }
```

This carries both final networks and both Adam states forward, reserves fresh
seeds in the same ledger, and retains the original v5 reference assets and
human anchor. It reuses the verified frozen Java classes, so continuation also
works through the archived `runtime/training` entry point without Java sources.
The new campaign has its own immutable protocol. `--config` can provide the next
schedule; the value horizon and policy split-seed contract must stay compatible.
Current replay starts with the new campaign's games. Evaluation archives never
enter learning. Keep all campaign reports when interpreting sequential
experiments; repeated comparisons do not provide independent confirmatory
evidence automatically.

## Artifacts and requested output

`protocol.json` binds configuration, inputs, runtime and the preassigned seed
schedule. `status.json` reports published snapshots and completed game counts.
Each `rounds/NNNN/collection.json` identifies the producer and exact game cohort.
Each published snapshot contains `training.json`, `policy.pt`, `value.pt`,
`optimizer.pt` after learning, both Java exports, and parity logs. `complete.json`
points to the verified successful attempt. `evaluation.json` appears after a
completed comparison or an explicit unchanged-parameter skip.

Return the following outputs at each stage:

| Stage | Output for review |
| --- | --- |
| Installation checks | Final check summaries; full traceback on failure |
| Initialization | `protocol.json` and `status.json` |
| Learning | Updated `status.json` and each published `training.json` |
| Evaluation | `evaluation.json` |
| Any failure | Traceback and the named process, compilation, or parity log |

`failure.json` records the latest failed learning stage. Preserve the run before
retrying. No model binaries, raw catalog payloads, or full self-play histories
are needed initially.

## Exact root-script cleanup

After all replacements are installed and the installation checks pass, remove
only these obsolete root files. Run this from the project root:

```powershell
$obsolete = @(
    'run-v6.ps1',
    'v6_run.py',
    'test_v6_run.py',
    'v6_prepare.py',
    'webdiplomacy_catalog_audit.py',
    'test_v6_prepare.py',
    'test_webdiplomacy_catalog_audit.py'
)
foreach ($path in $obsolete) {
    if (Test-Path -LiteralPath $path -PathType Leaf) {
        Remove-Item -LiteralPath $path -ErrorAction Stop
    }
}
```

Do not use extension-wide deletion. Keep root documentation, ignore rules, IDE
files, every `data/` directory, and all frozen runtimes. The retired root files
are unnecessary for new campaigns; archived v6 runs retain their own runtime.

## Maintained catalog tools

The reusable source tools moved into maintained modules:

```powershell
& .\.venv-cuda\Scripts\python.exe -m training.catalog --help
if ($LASTEXITCODE -ne 0) { throw 'Catalog command failed.' }

& .\.venv-cuda\Scripts\python.exe -m training.catalog_audit --help
if ($LASTEXITCODE -ne 0) { throw 'Catalog audit command failed.' }
```

Their admission, duplicate, and held-out boundaries remain unchanged. The audit
opens only TRAIN payloads. The separate preparation tool can scan held-out
projections for hash-only duplicate protection; it exports no held-out positions.
Neither tool is a stage of the new self-training loop.

Existing v6 datasets and legacy eventual-value caches retain their schemas.
Bootstrap-agent archives are rejected by the legacy v1 self-play cache exporter.