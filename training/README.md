# Persistent policy/value learning

`python -m training` manages a learner separately from the frozen incumbent.
Its default incumbent is v5. The fixed human anchor, original incumbent files,
and completed v6 artifacts are never updated. Evaluation has no promotion step.
Use the maintained `training` commands and Java apps under `src/_app`.
`ArchiveReplayApp` opens completed games and native paired matches directly.
No separate programs under `data/learning-tools` are required.

## Installation scope

Install the Python package and its Java dependencies before running any commands.
Keep the project-root `README.md`, `.gitignore`, `JReferee.iml`, and existing
`.idea` configuration in place. No root-level launcher is required.

The cleanup command below removes only seven explicitly named root scripts.
Preserve all existing model files, catalogs, datasets, reports, seed ledgers,
and frozen run runtimes. There is no root-level `.txt` deletion in this migration.

## Algorithm and relationship to Diplodocus

This follows the learning structure in *Mastering the Game of No-Press Diplomacy
via Human-Regularized Reinforcement Learning and Planning*, arXiv:2210.05492,
Sections 2.3, 4.1 and 5.1, Appendix H, Algorithm 2, and Table 7:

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

The value contract is `jreferee-movement-bootstrap-sos-v2`: discount one, no
intermediate reward, and exact SoS at a solo or a configured fixed winter
horizon.

### Dynamic end-date and value weights

`src/game/GameEnder.java` supplies the shared ending rule and its weights for
actual play, search, training targets, evaluation, and archive verification.
It is an immutable value object supporting fixed winter limits and arbitrary
year-start stopping schedules. Each schedule entry starts a probability that
continues until the next entry; the probability before the first entry is zero.
Probabilities may range from zero to one. The schedule is copied defensively.

```java
GameEnder.fixed(1930);
GameEnder.stochastic(Map.of(1905, 0.1, 1910, 0.25));
        GameEnder.diplodocus();
```

The Diplodocus factory creates a preset of the same general scheduling
mechanism. Java's `Integer` is final; `GameEnder` contains its fixed-year value
and schedule directly.

New campaigns default to that `DIPLODOCUS_V1` preset, following Section 5.1 and Appendix H.
Each game still in progress faces these probabilities at the start of each year:

| Spring boundary | Stop now (`p`) | Continue (`1 - p`) |
| --- | --- | --- |
| 1901-1908 | 0% | 100% |
| 1909-1912 | 20% | 80% |
| 1913 onward | 40% | 60% |

The draw occurs after the previous winter adjustments and before spring orders.
A solo takes precedence. The earliest random ending is spring 1909, after the
1908 movements and adjustments. For example, an archive ending at
`1909 SPRING_MOVEMENT` contains no spring 1909 orders.
A surviving game receives another draw the following year; 1913 is not a
mandatory final year. A rule-ended game receives its final SoS score.

The value network predicts continuation conditional on surviving the current
year-start draw. A successor at a spring boundary receives
`p * current SoS + (1 - p) * continuation prediction`; a fall successor receives
the continuation prediction directly. Search and fresh value backups apply
this weight once. Eliminated powers have zero continuation mass. Fresh backups
include their stopping weight and conditional prediction so readers can verify
the mixture independently of search's historical per-candidate Q estimates.
Every actual game is replayed before its target manifest is published.

Stopping draws use a separate seed/year hash. Paired games share the same draws
even when their actions, retreats, adjustments, or execution order differ.
Agents receive the probabilities, without access to future stopping draws.
The emergency bound is year 2000; exceeding it fails the attempt without
publishing a completed score.

Collection records random endings as `STOCHASTIC_END`; replay archives classify
them as `RULE_LIMIT`, and comparison reports count them in `stochastic_games`.
These are completed outcomes under the configured rule. Fixed-year endings
remain `ARTIFICIAL_CUTOFF` in replay archives. Compare initial and trained
snapshots under the same ending rule; the old 1930 scores measure a different
objective.

### Other learning choices

LOW training samples `{0.0001, 0.1}` equally; HIGH samples `{0.01, 0.1}` equally.
The existing eleven-feature type adapter uses two zero-weight padding slots.
Existing deployment/opening profiles are unchanged. Training policy targets and
actual exploratory actions are recorded independently.

Repository-scale adaptations are explicit: synchronous finite rounds, existing
small networks and hybrid candidate generation, and uniform candidate sampling
in retreat/adjustment phases. The paper uses asynchronous learning and larger
networks and budgets. This package
implements an adapted learning loop; it does not reproduce the paper's reported
playing strength. Historical position reanalysis is outside this loop.

## Recommended next steps

1. Save all replacement Java, Python and viewer files, then run the installation
   checks below.
2. Generate and review a new configuration with `last_year: null`. Keep the other
   budgets unchanged for this ending-rule experiment.
3. Initialize `data/learning-stochastic-001` from the frozen v5 assets in
   `learning-001`, then run its scheduled learning rounds. Reuse the existing
   seed ledger; keep old campaigns and their frozen runtimes intact.
4. Run `python -m training compare` to compare snapshot zero with the final
   snapshot. Review `comparison.json` before deciding on further training or
   promotion; open the completed match with `ArchiveReplayApp`.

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

The real-engine integration check creates random small fixture models, exercises
fixed-year recovery and continuation, and runs a separate stochastic campaign.
It also runs a custom stopping schedule, the maintained controlled-comparison
command, and the native replay viewer. It checks conditional targets, model
contracts, paired ending draws and replay.
It uses temporary directories and private seed ledgers. Its results are
engineering evidence only.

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

## New stochastic campaign

This is a new objective and artifact contract. Keep `learning-001`,
`learning-comparison-001`, their reports and frozen runtimes unchanged.
Initialize from the frozen v5 weights with fresh optimizer state and replay.
Do not continue a fixed-year learner into the stochastic rule.
Old v1 campaigns remain executable through their own `runtime/training` entry
point; the new package deliberately rejects their old protocol.
If a stochastic campaign was already initialized using earlier code, preserve
it too and choose a new directory name. Its frozen runtime must not be replaced
to add the maintained comparison command.

Create and review the complete configuration:

```powershell
& .\.venv-cuda\Scripts\python.exe -m training configure --output data\learning-stochastic-config.json
if ($LASTEXITCODE -ne 0) { throw 'Configuration failed.' }
```

Defaults are three rounds, 32 TRAIN and 24 separate VALIDATION games per round,
`last_year: null` and `stopping_schedule: null` for the Diplodocus preset,
eight candidates, 32 search iterations, eight fresh value samples,
LOW training population, and epsilon 0.1. The replay window holds up to three
rounds and 100,000 movement positions. Both networks use Adam at `1e-4`, a
1,000-step warmup, gradient clipping at 0.5, and one scheduled pass per round.
Policy batches contain eight roots, value batches contain 128 positions, and
candidate chunks contain at most 32 actions. Reuse is capped at six training
examples per newly generated example, separately for policy and value.
An integer `last_year`, such as `1930`, explicitly selects fixed-year mode.
For a separate custom-rule experiment, a configuration can instead contain:

```json
{
  "last_year": null,
  "stopping_schedule": [[1905, 0.1], [1910, 0.25]]
}
```

These are fields to edit in the complete generated configuration. Years must be
unique and increasing, within 1901-2000. A probability of one ends at that spring
boundary if no solo occurred earlier. This example stops with 10% probability each spring
1905-1909 and 25% each spring from 1910. A fixed `last_year` and a custom schedule
cannot be combined. Custom rules are recorded as `YEAR_START_SCHEDULE_V1`;
their full schedule participates in value-model identity and compatibility
checks. Keep the default preset for the next paper-aligned experiment.

The other learning budgets and the warmup schedule are unchanged; a small
campaign can finish before the value optimizer completes its warmup.

Four leaf JVMs may run concurrently, each with a maximum 1 GiB heap. Java search,
collection, validation of artifacts, and playing comparisons use CPUs. PyTorch
fitting and neural validation use the configured CUDA device. Change settings
in the configuration before initialization. Production configurations require
at least 24 independent validation games; `development: true` permits smaller
engineering checks and permanently marks their evaluation as development-only.

The following command reuses `data/learning-seeds.sqlite3` and automatically
allocates its next unused range. Preserve the existing ledger. If creating a
ledger for the first time, supply `--first-seed` with a value beyond every prior
reservation; the program cannot infer reservations made by unrelated scripts.

Initialize a new run:

```powershell
& .\.venv-cuda\Scripts\python.exe -m training init `
    --output data\learning-stochastic-001 `
    --config data\learning-stochastic-config.json `
    --java-home 'C:\Program Files\Java\jdk-25' `
    --initial-policy data\learning-001\assets\incumbent\policy.pt `
    --anchor data\learning-001\assets\anchor.bin `
    --value data\learning-001\assets\incumbent\value.bin `
    --reference-export data\learning-001\assets\incumbent\policy-java
if ($LASTEXITCODE -ne 0) { throw 'Initialization failed; inspect the reported log.' }
```

A new ledger requires an explicit first unused seed. Defaults reserve 224 seeds:
168 collection games and 56 independent evaluation pairs.
The controlled `compare` command reserves an additional 56 fresh pair seeds on
its first preparation attempt. It keeps that completed plan on resume. Failed
preparations retain their reservations and artifacts.
`data/learning-seeds.sqlite3` records reservations transactionally. Later runs
using that ledger allocate the next range automatically; resumes retain their
existing reservation. Never recycle partially used or failed ranges.
The example reuses the exact incumbent assets frozen in the completed campaign.
For a first installation without that campaign, omit those four asset overrides
and use the default paths below.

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
& .\.venv-cuda\Scripts\python.exe -m training run --run data\learning-stochastic-001
if ($LASTEXITCODE -ne 0) { throw 'Learning stopped; preserve the run and its logs.' }

& .\.venv-cuda\Scripts\python.exe -m training status --run data\learning-stochastic-001
if ($LASTEXITCODE -ne 0) { throw 'Status verification failed.' }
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
& .\.venv-cuda\Scripts\python.exe data\learning-stochastic-001\runtime\training run --run data\learning-stochastic-001
if ($LASTEXITCODE -ne 0) { throw 'Frozen-runtime learning stopped.' }
```

The ordinary module command rejects source changes against its frozen runtime.
Python/numerical-library versions, interpreter and Java executable receipts,
frozen classpaths, and model inputs are checked. Keep the numerical environment
stable for a campaign.

For the next learning-effect experiment, use the controlled snapshot comparison
below. The separate incumbent comparison is available with:

```powershell
& .\.venv-cuda\Scripts\python.exe -m training evaluate --run data\learning-stochastic-001
if ($LASTEXITCODE -ne 0) { throw 'Evaluation stopped; preserve the run and its logs.' }
```

`evaluate` uses the predeclared final round, fresh reserved seeds, and eight
complete seven-power rotations by default: 56 paired comparisons / 112 games.
One candidate plays against six reference agents, paired with an all-reference
control. The deployment budget is eight candidates and 16 iterations.
Both actual network tensor identities are checked before scheduling matches;
unchanged parameters skip the comparison even if checkpoint metadata differs.

The candidate uses learned policy/value weights and the movement-bootstrap
evaluator, with uniform auxiliary actions. v5 retains its original weights and
auxiliary behavior; its legacy year-end evaluator incorporates the same
stopping probabilities around its existing continuation forecasts. Those frozen
weights have not been retrained for the new objective. Thus this measures the
combined learner/evaluator change. It cannot isolate learning alone or attribute
a result solely to either network. Uncertainty is calculated over whole
seven-power rotations using a two-sided 95% Student-t interval. Stochastic
reports distinguish rule-ended games from solos; explicit fixed-year scores
continue to include artificial cutoffs.
Even positive evidence against this opponent does not establish general or
human-compatible strength. No model becomes incumbent automatically.

### Controlled initial-versus-trained comparison

After learning finishes:

```powershell
& .\.venv-cuda\Scripts\python.exe -m training compare --run data\learning-stochastic-001
if ($LASTEXITCODE -ne 0) { throw 'Comparison stopped; preserve the run and retry the same command.' }
```

Both focal agents use the same bootstrap evaluator and auxiliary behavior;
their policy/value snapshot weights differ. Each faces six frozen v5 opponents.
The immutable plan reserves fresh paired seeds from the same ledger, alternates
side execution order and rotates the focal power. Completed pairs are replayed
on readback. The command uses `LearningMatchApp` and `PolicyMatchApp`, including
their persistent pair jobs, archive verification and native match format.
This comparison performs no training or promotion.

The report is `comparison.json`. Its `REFERENCE` fields describe snapshot zero;
its `CANDIDATE` fields describe the final snapshot. It includes final SoS,
rotation-level uncertainty, focal and opponent solo wins, and stochastic
endings. Per-power intervals are exploratory and unadjusted for multiple
comparisons. `status.json` records `comparison_complete` separately from
incumbent evaluation.

```powershell
& .\.venv-cuda\Scripts\python.exe data\learning-stochastic-001\runtime\training compare `
    --run data\learning-stochastic-001
if ($LASTEXITCODE -ne 0) { throw 'Frozen-runtime comparison stopped.' }
```

Use that frozen-package form after repository code changes. Repeating either
form verifies and reuses the saved comparison; it does not allocate another
successful experiment or replace its results.

### View the completed comparison

Open the native match directly with `ArchiveReplayApp`. It shows both sides
together as `INITIAL` and `TRAINED`. Use the campaign's frozen classpath in its
recorded order:

```powershell
& {
    $ErrorActionPreference = 'Stop'
    $run = (Resolve-Path -LiteralPath 'data\learning-stochastic-001').Path
    $plan = Get-Content -LiteralPath (Join-Path $run 'protocol.json') -Raw | ConvertFrom-Json
    $result = Get-Content -LiteralPath (Join-Path $run 'comparison.json') -Raw | ConvertFrom-Json
    if ($result.state -ne 'COMPLETED') { throw 'There is no completed match to view.' }
    $classpath = ($plan.classpath | ForEach-Object { Join-Path $run $_.file }) -join ';'
    & $plan.java -Xmx1g -cp $classpath _app.ArchiveReplayApp `
        (Join-Path $run $result.match) 8765 'src\resources\ui'
    if ($LASTEXITCODE -ne 0) { throw 'Archive viewer failed.' }
}
```

Open `http://127.0.0.1:8765` while that command runs. The viewer verifies the
completed match and displays its full ending contract, including custom
schedules. It does not modify archives. To view the separate incumbent
evaluation, change `comparison.json` to `evaluation.json` in the same command.
An individual archive directory can also be passed directly to the app.

### Four-way policy/value diagnostic

`ablate` separates changes to the move-proposal model from changes to the
position-value model. It imports snapshot zero and the final snapshot from a
completed campaign, then plays all four combinations:

| Arm | Policy weights | Value weights |
| --- | --- | --- |
| `INITIAL` | Initial | Initial |
| `POLICY_ONLY` | Final | Initial |
| `VALUE_ONLY` | Initial | Final |
| `JOINT` | Final | Final |

For a continuation campaign, initial means the beginning of that campaign.
For example, `learning-stochastic-003` starts with the final learner from
`learning-stochastic-002`; its initial snapshot is already trained.
This diagnostic performs no learning and does not rebuild starting models.

Use the current maintained package for the first launch. The source campaign
must have a frozen runtime supporting the native `LEARNER_SNAPSHOTS` comparison.
The command verifies the source through that campaign's own frozen Python
entry point, copies its Java classpath and model exports, and freezes the new
diagnostic runner separately. No recompilation or replacement of old runtimes
is required. Source models, protocols, status and comparison reports remain
unchanged. Its existing seed ledger receives one new reservation.

```powershell
& {
    $ErrorActionPreference = 'Stop'
    $PSNativeCommandUseErrorActionPreference = $false
    $python = '.\.venv-cuda\Scripts\python.exe'
    $source = 'data\learning-stochastic-003'
    $output = 'data\learning-ablation-001'
    if (Test-Path -LiteralPath $output) {
        throw 'Use the resume command below for an existing diagnostic, or choose an unused path.'
    }

    & $python -B -m training ablate --from-run $source --output $output `
        --workers 8 --rotations 32
    if ($LASTEXITCODE -ne 0) { throw 'Diagnostic stopped; preserve the output and named logs.' }

    Get-Content -LiteralPath (Join-Path $output 'result.json') -Raw
}
```

Defaults are **eight workers and 32 rotations**: 224 matched seeds, four games
per seed, **896 games total**. Each arm plays each focal power 32 times against
the same six frozen incumbent opponents. All four arms share the ending draws
and game seeds. Search budgets, evaluator, auxiliary behavior and ending rule
are inherited from the source campaign. Up to eight leaf JVMs run concurrently,
each with a maximum 1 GiB heap; allow additional memory for JVM overhead and the
Python process. GPU fitting is not part of this command.

Two native paired collections hold the value weights fixed at their initial
or final snapshot while varying the policy. Both collections use the same
new seed range. Pair jobs alternate policy-side execution order; the runner
also alternates which fixed-value collection is scheduled first for a seed.
No arm is replayed as an extra control game. Completed pairs survive a retry;
partial pair or finish artifacts are preserved under `abandoned/`.

After initialization, resume or verify the diagnostic with its own frozen
package, including after repository code changes:

```powershell
& .\.venv-cuda\Scripts\python.exe -B data\learning-ablation-001\runtime\training ablate `
    --from-run data\learning-stochastic-003 --output data\learning-ablation-001 `
    --workers 8 --rotations 32
if ($LASTEXITCODE -ne 0) { throw 'Diagnostic stopped; preserve the output and named logs.' }
```

The output directory, source path, worker count and rotations are frozen.
Repeating the command verifies and reuses the result without reserving more
seeds. If initialization itself failed before `identity.json` was published,
preserve that directory and choose another output path. Any already-reserved
seeds remain reserved.

Return `result.json`. It includes arm means and endings, country-level results,
and eight predeclared contrasts. `policy_only`, `value_only` and `joint` compare
each changed arm with `INITIAL`. The two conditional effects measure a change
when the other model is already final. Main effects average the two conditional
effects. `interaction` is `JOINT - POLICY_ONLY - VALUE_ONLY + INITIAL`; it
measures whether the combined effect differs from the sum of the separate
effects. Its possible range is -2 to 2.

All uncertainty is computed from matched complete seven-power rotations,
including covariance between arms. Intervals are exploratory and unadjusted
for the multiple contrasts and countries. An apparent best arm is diagnostic
evidence; it is not automatically selected or promoted. Games from this
diagnostic never enter training.

Open either native collection directly with the existing viewer:

```powershell
& {
    $ErrorActionPreference = 'Stop'
    $output = (Resolve-Path -LiteralPath 'data\learning-ablation-001').Path
    $plan = Get-Content -LiteralPath (Join-Path $output 'protocol.json') -Raw | ConvertFrom-Json
    $result = Get-Content -LiteralPath (Join-Path $output 'result.json') -Raw | ConvertFrom-Json
    if ($result.state -ne 'COMPLETED') { throw 'The diagnostic has not completed.' }
    $match = $result.matches.'initial-value'.directory
    $classpath = ($plan.classpath | ForEach-Object { Join-Path $output $_.file }) -join ';'
    & $plan.java -Xmx1g -cp $classpath _app.ArchiveReplayApp `
        (Join-Path $output $match) 8765 'src\resources\ui'
    if ($LASTEXITCODE -ne 0) { throw 'Archive viewer failed.' }
}
```

Open `http://127.0.0.1:8765`. Change `initial-value` to `trained-value` to view
the other collection. In these diagnostic collections, the viewer's
`INITIAL` and `TRAINED` labels refer to the **policy weights**. The collection
title names the value weights shared by both sides:
`initial-value` shows `INITIAL` versus `POLICY_ONLY`; `trained-value` shows
`VALUE_ONLY` versus `JOINT`. The metadata includes the exact model receipts.

Focused checks are available with
`python -m unittest training.tests.test_artifacts training.tests.test_ablation -q`.
The ablation integration test uses the same `JAVA_HOME` and
`JREFEREE_TEST_CLASSPATH` setup as the installation checks above. It exercises
all four arms, eight-worker scheduling, interrupted pair/finish recovery,
frozen readback, immutable inputs and both native viewers.

## Carry the learner forward

After a campaign finishes learning, start another without changing its incumbent:

```powershell
& .\.venv-cuda\Scripts\python.exe -m training continue `
    --from-run data\learning-stochastic-001 --output data\learning-stochastic-002
if ($LASTEXITCODE -ne 0) { throw 'Continuation initialization failed.' }

& .\.venv-cuda\Scripts\python.exe -m training run --run data\learning-stochastic-002
if ($LASTEXITCODE -ne 0) { throw 'Learning stopped.' }
```

This carries both final networks and both Adam states forward, reserves fresh
seeds in the same ledger, and retains the original v5 reference assets and
human anchor. It reuses the verified frozen Java classes, so continuation also
works through the archived `runtime/training` entry point without Java sources.
The new campaign has its own immutable protocol. `--config` can provide the next
schedule; the ending rule and policy split-seed contract must stay compatible.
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
The controlled snapshot experiment has its own `comparison.json` and
`comparison/` directory; its games never enter training.

Return the following outputs at each stage:

| Stage | Output for review |
| --- | --- |
| Installation checks | Final check summaries; full traceback on failure |
| Initialization | `protocol.json` and `status.json` |
| Learning | Updated `status.json` and each published `training.json` |
| Controlled snapshot comparison | `comparison.json` |
| Four-way policy/value diagnostic | Its separate `result.json` |
| Separate incumbent evaluation | `evaluation.json` |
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