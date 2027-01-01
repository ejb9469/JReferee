# Remote Jobs: Installation and Campaign Guide

This guide installs and operates remote policy/value learning jobs on a Windows
desktop coordinator and a Windows remote worker, such as an EC2 instance.
The desktop also runs a local worker. Tailscale supplies private connectivity,
SMB supplies shared storage, and mutual TLS authenticates job requests.

The coordinator sends registered learning requests through
[`jobs.RemoteWorker`](../src/jobs/RemoteWorker.java). Each worker parses the
request, executes the game, writes artifacts to the shared campaign directory,
and returns its result. The coordinator validates the result before admitting
it to training. Policy/value fitting and Java parity run on the coordinator.

The steps use the JSON-based
[`remote_campaign.ps1`](../helper-scripts/remote_campaign.ps1) and
[`new_remote_campaign_config.ps1`](../helper-scripts/new_remote_campaign_config.ps1).
The generator supports one local worker and one remote worker. The underlying
worker configuration supports more endpoints; see [Adding workers](#adding-workers).
These instructions cover the learning-job integration, not deployment of an
arbitrary remote shell.

For the same training workflow as `learning_campaign.ps1`, use
[historical continuation](#continuing-a-trained-learner): generate with
`-Continuation`, then use **Prepare -> Run**. Both launchers share
`learning_campaign.py`, including parent TRAIN replay, unchanged settings,
optimizer inheritance, fixed-reference comparison, and feedback reports.
Remote workers only collect the new games; fitting and comparison stay local.
The ordinary Initialize/Round route below remains available for basic campaigns.

---

## Contents

- [Machines, windows, and storage](#machines-windows-and-storage)
- [Install prerequisites](#1-install-prerequisites)
- [Prepare the project and inputs](#2-prepare-the-project-models-and-seed-history)
- [Generate settings](#4-generate-the-local-configuration-bundle)
- [Initialize](#7-initialize-the-new-campaign)
- [Start workers](#11-start-both-workers)
- [Run a round](#12-check-and-execute-the-first-round)
- [Restart and recover](#restarting-and-recovering-the-same-campaign)
- [Continue a trained learner](#continuing-a-trained-learner)
- [Bootstrap the first seed ledger](#first-install-seed-bootstrap)
- [Troubleshooting](#troubleshooting)

---

## Read before starting

- Keep existing campaigns, frozen runtimes, model inputs, seed ledgers, and TLS
  stores. A new campaign needs a new output directory.
- Keep one coordinator active per campaign. Before switching campaigns on the
  same ports, finish active work, then stop the old idle worker listeners with
  Ctrl+C in their own terminals and wait for them to exit.
- Stop at every error. Preserve the reported logs and partial outputs.
- Run training and TLS actions under the ordinary account that owns the drive
  mapping and private stores. Elevate only share/firewall administration.
- Keep SMB and worker ports private. Do not expose TCP 445 or the worker port
  to the public Internet.
- The scripts do not install dependencies, train the initial models, or rebuild
  the IDE's complete engine output.
- Existing campaigns continue through their own frozen runtime. Replacing
  repository files does not upgrade a campaign that lacks remote support.

---

## Machines, windows, and storage

Use these window names throughout the guide:

| Window | Machine | Privilege | Purpose |
| --- | --- | --- | --- |
| D1 | Desktop | Ordinary PowerShell | Generate settings, initialize, check, and coordinate training |
| D2 | Desktop | Ordinary PowerShell | Local worker; remains running |
| E1 | Remote machine | Ordinary PowerShell | Remote preparation, then worker; remains running |
| DA | Desktop | Administrator PowerShell | SMB share and desktop firewall |
| EA | Remote machine | Administrator PowerShell | Remote firewall |

Open an elevated window with **Run as administrator**. Prefer elevation from
the same Windows account used for the ordinary window. Drive mappings and
environment variables may differ between elevated and ordinary sessions.

Both machines must see the campaign at the **same absolute shared path**,
for example `Z:\campaigns\cloud-003`. The underlying desktop directory might
be `C:\TrainingShared`; both workers still use the shared `Z:` path.
There is no path-remapping or artifact-copy service in this transport.

Use an NTFS-backed Windows SMB share supporting exclusive creation, locks,
hard links, and atomic rename. Azure Files SMB does not provide the required
hard-link support. Keep the seed ledger on the coordinator's local disk.

The commands below use a new campaign name such as `cloud-003`. That name is
an example. Choose an unused name and enter it consistently in the wizard.
Keep the local JSON settings available before mounting the share.

---

## 1. Install prerequisites

**Where: both machines, before configuring any campaign.**

Install these prerequisites, using an administrator account where the installer
requires it:

| Component | Desktop | Remote machine |
| --- | --- | --- |
| 64-bit Windows PowerShell 5.1+ or PowerShell 7 | Required | Required |
| JDK 25+ with `java`, `javac`, and `keytool` | Required | Required |
| Python 3.11+ | Required | Required |
| Tailscale, signed into the intended tailnet | Required | Required |
| Project checkout with the remote-learning files | Required | Optional |
| Compatible NumPy/PyTorch training environment | Required | Not required |
| Initial model assets and seed ledger | Required | Access through frozen campaign |

For a machine without these tools, install a Windows JDK distribution such as
[Eclipse Temurin](https://adoptium.net/temurin/releases/), selecting JDK 25 or
newer and the correct CPU architecture. Install a compatible Windows Python
from [python.org](https://www.python.org/downloads/windows/), enabling the
`python` command on PATH. Choose a Python version supported by the training
packages as well as by this code. Use the
[Tailscale Windows installer](https://tailscale.com/download/windows), sign in
on both machines, and confirm both devices appear in the intended tailnet.
Open fresh terminals after installation so PATH changes are visible.

For EC2, use a Windows instance for this guide. Install Tailscale on it and
authorize communication between the two machines in your tailnet policy.
Retain the network access Tailscale requires. Application traffic should use
the Tailscale interface; opening SMB or the worker port publicly in an EC2
security group is unnecessary for this deployment.

On each machine, open ordinary PowerShell and run:

```powershell
$PSVersionTable.PSVersion
python --version
tailscale ip -4
```

Record the Tailscale IPv4 from each machine. Use the desktop address for SMB
and the remote address for the remote job endpoint. The desktop job endpoint
uses loopback, normally `127.0.0.1`.

Determine the full JDK home on each machine. It is the directory containing
`bin`, not the path to `java.exe`. `JAVA_HOME` can identify it:

```powershell
$env:JAVA_HOME
```

If that variable is empty, find the installation directory through the JDK
installer or IntelliJ's **File > Project Structure > SDKs**. Verify that exact
installation on each machine:

```powershell
$Jdk = Read-Host 'Full JDK directory on THIS machine'
& "$Jdk\bin\java.exe" -version
if ($LASTEXITCODE -ne 0) { throw 'Java failed.' }
& "$Jdk\bin\javac.exe" -version
if ($LASTEXITCODE -ne 0) { throw 'Java compiler failed.' }
Test-Path -LiteralPath "$Jdk\bin\keytool.exe"
```

Both Java versions must be 25 or newer; the last result must be `True`.
Do not change the coordinator's JDK or Python/numerical-library environment
while a campaign is in progress: initialization records them.

### Desktop Python environment

Reuse a working training environment, such as
`<project>\.venv-cuda\Scripts\python.exe`. Do not reinstall
[`neural/requirements.txt`](../neural/requirements.txt) over a working CUDA
environment. The remote integration adds no Python package requirement.

For a new CPU-only environment, from the project root:

```powershell
Set-Location -LiteralPath (Read-Host 'Full project checkout directory')
python -m venv .venv
if ($LASTEXITCODE -ne 0) { throw 'Virtual environment creation failed.' }
& .\.venv\Scripts\python.exe -m pip install -r .\neural\requirements.txt
if ($LASTEXITCODE -ne 0) { throw 'Dependency installation failed.' }
```

For a new CUDA environment, install the NVIDIA driver and a PyTorch build
compatible with the GPU using the
[official PyTorch installation instructions](https://pytorch.org/get-started/locally/).
Install NumPy in that environment too. A requirements-file installation alone
does not establish GPU compatibility. Select `cpu` in the wizard until the
chosen environment can use CUDA successfully.

## 2. Prepare the project, models, and seed history

**Where: desktop, D1.**

Install the full remote-learning implementation in the checkout before
initializing. Required components include `training/remote.py`, the maintained
`training` and `neural` packages, `_app.RemoteLearningApp`, the `jobs` transport
and learning bridge classes, and both PowerShell scripts linked above.
Installing only the documentation or the generator is insufficient.

Keep both PowerShell scripts and `learning_campaign.py` beside each other in
`helper-scripts`. The generator
checks that the helper accepts `Action`, `Settings`, `WorkerTemplate`, and
`RoundNumber`, plus `FromRun`; older helper versions are incompatible.

In D1, set the session variables. Enter actual full paths at the prompts:

```powershell
$ErrorActionPreference = 'Stop'
$Project = (Resolve-Path -LiteralPath (Read-Host 'Full project directory')).Path
$Python = (Resolve-Path -LiteralPath (Read-Host 'Full desktop training python.exe path')).Path
$Campaign = Read-Host 'New campaign name, for example cloud-003'
$Bundle = Join-Path $Project "remote-configs\$Campaign"
Set-Location -LiteralPath $Project

& $Python -c "import sys, numpy, torch; print(sys.version); print('NumPy:', numpy.__version__); print('PyTorch:', torch.__version__); print('CUDA:', torch.cuda.is_available())"
if ($LASTEXITCODE -ne 0) { throw 'Repair the training environment before proceeding.' }
```

Keep D1 open. Later commands use these variables. If you close it, enter them
again before continuing. Variables in D1 are not automatically available in
D2, E1, DA, or EA.

If execution policy blocks these local scripts and organizational policy
allows it, run the following in each PowerShell window that invokes them:

```powershell
Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass
```

This applies only to that process. Do not change machine-wide policy or bypass
an organizational restriction.

In IntelliJ, select JDK 25+ and perform **Build > Rebuild Project**. Locate the
actual compiled output directory; its name follows the module and can differ
from the repository name. For example, a local project named
`DipAdjudicator25` might use `out\production\DipAdjudicator25`.

Verify the output and locate the annotations JAR:

```powershell
$Classes = (Resolve-Path -LiteralPath (Read-Host 'Full compiled engine directory')).Path
$Annotations = (Resolve-Path -LiteralPath (Read-Host 'Full JetBrains annotations JAR path')).Path
Test-Path -LiteralPath "$Classes\domain\GamePhase.class"
Test-Path -LiteralPath "$Classes\game\GamePhase.class"
```

Expected results: `True`, then `False`. A stale `game.GamePhase.class` alongside
the current `domain.GamePhase` causes ambiguous-reference compilation errors.
Resolve stale build output before initializing. Preserve old outputs if they
are needed for diagnosis; do not add an old output directory to the classpath.

You need a compatible initial policy checkpoint, fixed anchor, value-model
Java binary, and a completed Java export of that exact policy/anchor pair.
The export directory must contain `export.json`, `model.bin`, and `parity.bin`.
Model-production details are in the [training guide](../training/README.md).
This remote setup does not manufacture initial weights.

Choose the input route:

| Available inputs | Route |
| --- | --- |
| Existing compatible campaign | Supply its path as `BaselineCampaign`; its original incumbent assets, ledger path, and settings become defaults |
| Model assets and an initialized seed ledger, without a baseline campaign | Omit `BaselineCampaign`; enter model/export/ledger paths at the wizard prompts |
| Model assets, but no initialized ledger | Complete [First-install seed bootstrap](#first-install-seed-bootstrap), then use that bootstrap campaign as the baseline |

A baseline campaign need not have completed learning. Its initialization must
be complete and its referenced assets and ledger available. The generator
uses the original incumbent; inheriting a final trained learner has additional
requirements described under [Continuing a trained learner](#continuing-a-trained-learner).
With directly supplied assets, common project locations are
`data\movement-self-play-v5\policy.pt`,
`data\movement-linear-v1\policy.bin`, and `data\value-java-v1\model.bin`.
They are examples, not substitutes for checking the actual files and matching
policy export.

If the baseline lives on an existing SMB mapping, make that mapping available
before generation. Restore it through File Explorer's **This PC > Map network
drive**, using the existing drive letter, `\\DESKTOP-TAILSCALE-IP\SHARE-NAME`,
and desktop SMB credentials. Investigate a conflicting mapping instead of
replacing it.

In D1, record the chosen baseline, or leave it blank:

```powershell
$Baseline = Read-Host 'Existing baseline campaign path; Enter if supplying assets directly'
```

## 3. Gather the share and remote-machine settings

**Where: DA for an existing share; E1 for remote runtime details.**

If the desktop already hosts the share, inspect it in DA:

```powershell
$ShareName = Read-Host 'Existing SMB share name'
Get-SmbShare -Name $ShareName | Select-Object Name, Path, EncryptData
Get-SmbShareAccess -Name $ShareName
```

Record its physical `Path`, name, and authorized local username. When reusing
a share, use those exact values in the generator. The helper requires SMB
encryption and write permission for the designated account.

For a new share, choose a dedicated absent or empty NTFS directory and a local
SMB username. The later `Share` action creates them. It refuses to change
permissions on a populated, unshared directory. The generator automatically
qualifies the username with the desktop's computer name.

In E1, record the executable that will launch workers:

```powershell
python -c "import sys; print(sys.executable)"
if ($LASTEXITCODE -ne 0) { throw 'Install or locate the remote Python interpreter.' }
```

At this point have both machines' Tailscale addresses, JDK homes, the remote
Python path, share details, compiled classpath entries, and model inputs ready.

## 4. Generate the local configuration bundle

**Where: desktop, D1; no worker needs to be running.**

```powershell
$Options = @{
    ProjectRoot = $Project
    Python = $Python
    OutputDirectory = $Bundle
}
if ($Baseline) { $Options.BaselineCampaign = $Baseline }
& "$Project\helper-scripts\new_remote_campaign_config.ps1" @Options
```

`OutputDirectory` must be new and local to the desktop. Do not pre-create it.
The generator validates before publishing the complete bundle and refuses to
overwrite an existing bundle.

Type paths with ordinary single backslashes and without surrounding quotes.
Press Enter to accept a displayed default. An invalid answer stops generation;
correct the input and rerun. No passwords are requested or written to JSON.

### Wizard answers

| Prompt | What to enter |
| --- | --- |
| Campaign name | The same name used for `$Campaign`, for example `cloud-003` |
| Shared drive | The same free or correct existing drive on both machines, for example `Z:` |
| Campaign directory | A new path such as `Z:\campaigns\cloud-003` |
| Shared worker configuration | A new file such as `Z:\config\cloud-003\workers.json` |
| Desktop and remote IPv4 | Actual Tailscale IPv4 values from the respective machines |
| Share name, backing directory, username | Existing share details, or the new dedicated share details chosen in step 3 |
| Worker IDs | Unique lowercase identifiers; defaults are `local` and `cloud` |
| Local worker address | Loopback, normally `127.0.0.1` |
| Job timeout | Maximum exchange/job time in seconds; default `7200` |
| Worker ports | Defaults are TCP `7443`; they can match because the machines differ |
| Slots | Concurrent game JVMs on each worker; default `8` per machine |
| Heap MiB | Per-game maximum Java heap; default `1024`, excluding native and OS memory |
| JDK directories | Each machine's actual directory containing `bin` |
| Remote Python | Full remote `python.exe` path, or a working command name |
| Firewall rule names | Accept campaign-specific defaults or select existing dedicated rule names |
| Certificate validity | Days for new certificates; default `365` |
| TLS directories | Private local directory on each machine; defaults are campaign-specific |
| Store filenames and aliases | Accept defaults for new stores; match existing stores exactly when reusing them |
| Public certificate paths | Shared `.cer` paths; each machine needs a distinct file |
| Classpath entry count | Usually `2`: engine classes and annotations JAR; add other required dependencies if applicable |
| Classpath entries | Enter the actual paths checked in step 2; confirm the suggested module output |
| Policy, anchor, value, ledger, export directory | Accept baseline-derived paths or enter the actual compatible input paths |
| Learning rounds and games | Finite schedule for the new campaign |
| Device | `cuda` only when the desktop training environment supports it; otherwise `cpu` |
| Learning rates and warmup | Deliberate optimizer settings for this experiment |

Do not accept eight slots blindly on a small instance. Each slot can launch a
game JVM with its configured heap plus native overhead. Leave room for Windows,
the listener, SMB, and other processes.

For the straightforward new-campaign route, accept the new TLS-directory and
public-certificate defaults. Later steps create separate identities while
preserving old stores. Reusing identities is possible if their SANs, validity,
filenames, aliases, trust entries, and passwords all remain appropriate.

Learning defaults come from `LearningConfig` if explicitly supplied to the
generator, otherwise from `BaselineCampaign`, otherwise from the trainer's
`Settings`. The wizard replaces the fields it prompts for. Other learning
fields retain their selected defaults. Production validation requires at least
24 games per round; development settings have separate restrictions.

After success, the desktop bundle contains:

```text
remote-configs\<campaign>\
    coordinator.json
    worker.json
    workers-template.json
    learning.json
    remote_campaign.ps1
    learning_campaign.py
```

| File | Role |
| --- | --- |
| `coordinator.json` | Desktop paths, share/TLS settings, and initialization inputs |
| `worker.json` | Remote machine paths, share/TLS settings, and worker ID |
| `workers-template.json` | Worker IPs, ports, slots, heap sizes, and job timeout |
| `learning.json` | Complete learning schedule and optimizer settings |
| `remote_campaign.ps1` | Exact helper copy used to operate this deployment |
| `learning_campaign.py` | Shared local/remote historical-continuation driver |

With `-Continuation`, `coordinator.json` also records `fromRun`. All learning
settings are inherited from that campaign; the wizard skips learning overrides.
The generated `learning.json` is informational in this mode: Prepare uses the
source's verified settings directly. Editing it does not change the continuation.

The generated JSON files use UTF-8 without a byte-order mark. When reading
them in PowerShell, specify `-Encoding UTF8`, as in the examples below.
( Windows PowerShell 5.1 otherwise uses the system ANSI encoding, which can
corrupt non-ASCII path names. )

The final shared `workers.json` is created in step 8. You do not hand-write it.
All shared paths must agree across the profiles. Relative helper-setting paths
resolve from the settings file's directory; `%VARIABLE%` paths expand on the
machine using that profile. The generator preserves remote environment
variables for expansion on the remote machine.

## 5. Review the bundle and copy the remote files

**Where: D1, then E1.**

In D1:

```powershell
Set-Location -LiteralPath $Bundle
notepad '.\coordinator.json'
notepad '.\worker.json'
notepad '.\workers-template.json'
notepad '.\learning.json'
```

Confirm answers, especially the two IPs, runtime paths, model inputs, and
learning budget. Save and close the editors before initializing. If you edit
JSON manually, preserve valid JSON syntax and use UTF-8 without a BOM.
The generator handles that encoding automatically.

Keep the desktop bundle at its generated location.
`coordinator.json` contains an absolute path to its local `learning.json`.
Neither the generator nor a changed JSON file relocates an existing campaign.

In E1, choose a new local folder for the remote files:

```powershell
$ErrorActionPreference = 'Stop'
$RemoteBundle = Read-Host 'Full new local folder for this campaign, for example C:\Users\Administrator\RemoteTraining\cloud-003'
if (Test-Path -LiteralPath $RemoteBundle) {
    throw 'Destination exists. Inspect it before copying files.'
}
New-Item -ItemType Directory -Path $RemoteBundle
```

Copy exactly `worker.json` and `remote_campaign.ps1` from the desktop bundle
into that folder. With RDP, enable **Show Options > Local Resources >
Clipboard**, select those two desktop files in File Explorer, press Ctrl+C,
then paste into the destination folder inside the remote desktop.
An approved file-transfer mechanism is also suitable.

Do not copy private `.p12` identity files between machines. The other three
bundle files stay on the desktop.

Confirm the transfer in E1:

```powershell
Set-Location -LiteralPath $RemoteBundle
Test-Path '.\worker.json'
Test-Path '.\remote_campaign.ps1'
```

Both results must be `True`.

## 6. Prepare the share and ordinary-session mappings

**Where: DA, then D1 and E1.**

In DA, enter the desktop bundle's full path; D1's `$Bundle` does not exist in
this new window:

```powershell
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath (Read-Host 'Full generated desktop bundle directory')
.\remote_campaign.ps1 -Settings .\coordinator.json -Action Share
```

For a new deployment, this creates the local SMB account, asks for a new SMB
password of at least 12 characters, creates the encrypted share, and installs
the named inbound TCP 445 rule restricted to the remote address.
Record the SMB password securely.

For an existing deployment it verifies the account/share rather than
resetting their passwords. A share-path, encryption, account, or permission
mismatch must be investigated before proceeding. Existing broader firewall
rules are not removed by this helper; review them separately.

Close DA after success.

In D1, still in the desktop bundle:

```powershell
.\remote_campaign.ps1 -Settings .\coordinator.json -Action Mount
```

In E1, still in the remote bundle:

```powershell
.\remote_campaign.ps1 -Settings .\worker.json -Action Mount
```

Enter the desktop SMB account's password if requested on either machine.
Each command verifies an existing mapping or creates it, then performs a
write/read/delete probe. Both must report a writable drive. A conflicting
drive mapping is preserved and causes an error.

Keep the desktop awake and reachable while the remote worker uses its share.

## 7. Initialize the new campaign

**Where: D1 only; no workers running yet.**

This step starts from the original incumbent models selected by the generator,
with a new learner state. To inherit a completed campaign's final learner and
optimizer, replace this step with
[Continuing a trained learner](#continuing-a-trained-learner).

```powershell
& {
    $ErrorActionPreference = 'Stop'
    $Settings = Get-Content '.\coordinator.json' -Raw -Encoding UTF8 | ConvertFrom-Json
    if (Test-Path -LiteralPath $Settings.run) {
        throw 'Campaign directory exists. Inspect it before proceeding.'
    }
    if (Test-Path -LiteralPath $Settings.workerConfig) {
        throw 'The new worker configuration already exists. Inspect it before proceeding.'
    }

    .\remote_campaign.ps1 -Settings .\coordinator.json -Action Initialize
    .\remote_campaign.ps1 -Settings .\coordinator.json -Action Status
}
```

Run `Initialize` **once**. The generator already created `learning.json`, so
this call immediately initializes. The helper's two-call configuration-review
behavior applies only when its learning file is missing.

Do not manually create the campaign output directory. Initialization creates
it, compiles an isolated Java overlay, freezes runtime/model inputs, reserves
new seeds from the existing ledger, verifies parity, and publishes snapshot
zero. It does not start game collection.

Wait for successful completion. Status must show `completed_rounds: 0` and
your selected `planned_rounds`. If initialization fails, retain the partial
directory and inspect the reported log. `Initialize` on an existing directory
checks status; it does not repair or restart partial initialization.

After success, do not modify the campaign's frozen protocol, runtime, or inputs.
Editing the bundle's `learning.json` does not change a frozen campaign.

## 8. Publish the shared worker configuration

**Where: D1, after initialization succeeds.**

```powershell
.\remote_campaign.ps1 -Settings .\coordinator.json -Action Configure -WorkerTemplate .\workers-template.json
```

The helper validates the template through the campaign's frozen Python
implementation and writes the file named by `workerConfig`, for example
`Z:\config\cloud-003\workers.json`. Both profiles point to that file.

An existing differing configuration is preserved and rejected. Configure
does not silently update a deployed configuration.

`Check` only probes workers. The first collection preparation, reached by
`Round`, `Run`, or direct `collect`, performs preflight and records
`remote-execution.json`. Once recorded, worker IDs, endpoints, slots, heap
sizes, and timeout must match on later collection attempts.
Historical continuation additionally pins these settings during Prepare in
`remote-continuation.json`. Configure can restore a missing shared configuration
from that record without a template.

## 9. Create identities, then establish trust

**Where: ordinary D1 and E1; complete both Identity actions before Trust.**

In D1:

```powershell
.\remote_campaign.ps1 -Settings .\coordinator.json -Action Identity
```

Choose the desktop's new TLS identity password, at least 12 characters.
At the trust-store password prompt, press Enter to reuse it or choose a
separate password. Record the choices securely. Record the displayed SHA256
fingerprint for the desktop certificate.

In E1:

```powershell
.\remote_campaign.ps1 -Settings .\worker.json -Action Identity
```

Choose and retain the remote machine's passwords. They may differ from the
desktop's. Record this certificate's fingerprint directly from E1.

The identities include IP SANs matching their worker endpoints. With default
IDs, the desktop certificate covers `127.0.0.1`; the remote certificate covers
the remote Tailscale IP. Only public certificates are published to the share.

After both succeed, run in D1:

```powershell
.\remote_campaign.ps1 -Settings .\coordinator.json -Action Trust
```

Enter the desktop's TLS passwords. For the local peer, paste the fingerprint
displayed by desktop Identity. For the remote peer, paste the fingerprint
displayed directly by remote Identity. Verify against the owner machine, not
merely another copy of the shared certificate.

Then run in E1:

```powershell
.\remote_campaign.ps1 -Settings .\worker.json -Action Trust
```

Enter the remote passwords and approve the desktop certificate using its
owner-displayed fingerprint. The desktop trusts both worker certificates;
the remote server trusts the desktop client certificate.

Identity and Trust verify compatible existing stores on reruns. They stop on
conflicting certificates, expired certificates, or a mismatched identity SAN.
They do not automatically rotate lost or mismatched identities.

All approved clients can submit the registered tasks for the served campaign.
Limit certificate distribution and shared-directory permissions accordingly.
The helper passes passwords through child-process environment variables and
restores the prior environment afterward. It does not persist passwords.

## 10. Configure the remote firewall

**Where: EA, elevated on the remote machine.**

```powershell
& {
    $ErrorActionPreference = 'Stop'
    Set-Location -LiteralPath (Read-Host 'Full local remote bundle directory')
    .\remote_campaign.ps1 -Settings .\worker.json -Action Mount
    .\remote_campaign.ps1 -Settings .\worker.json -Action Firewall
}
```

The elevated window needs its own usable mapping to read the shared worker
configuration. The firewall action derives the bind IP/port from that file
and permits the configured desktop address. The bind IP must be assigned
to this machine.

If elevation uses a different user, that user's profile directory differs;
enter the actual folder where the files were copied. Close EA after success.
Keep the worker in ordinary E1.

The desktop helper's coordinator `Firewall` action manages the SMB rule.
The local worker stays on loopback; this setup does not expose its port on
the desktop's public or LAN interfaces.

## 11. Start both workers

**Where: E1 for the remote worker, D2 for the local worker.**

In E1, in the remote bundle:

```powershell
.\remote_campaign.ps1 -Settings .\worker.json -Action Worker
```

Enter the remote TLS passwords and leave E1 running.

Open D2 as ordinary PowerShell and run:

```powershell
& {
    $ErrorActionPreference = 'Stop'
    Set-Location -LiteralPath (Read-Host 'Full generated desktop bundle directory')
    .\remote_campaign.ps1 -Settings .\coordinator.json -Action Mount
    .\remote_campaign.ps1 -Settings .\coordinator.json -Action Worker
}
```

Enter the desktop TLS passwords and leave D2 running. Successful listener
commands stay active; they do not immediately return to the prompt.
The launcher reports its log path under `remote-workers/<id>/`.
An active process alone is insufficient evidence of readiness: step 12
checks connectivity and the complete deployment contract.

Start each listener exactly once. A bind/port-in-use error usually means an
older listener still owns the endpoint. Stop it from its own terminal after
confirming no training depends on it.

## 12. Check and execute the first round

**Where: D1, in the desktop bundle. D2 and E1 must remain running.**

This single-round route applies to basic campaigns. Historical continuations
use Check followed by Run as shown under
[Continuing a trained learner](#continuing-a-trained-learner).

```powershell
& {
    $ErrorActionPreference = 'Stop'
    .\remote_campaign.ps1 -Settings .\coordinator.json -Action Check
    .\remote_campaign.ps1 -Settings .\coordinator.json -Action Round -RoundNumber 1
}
```

`Check` verifies both endpoints, mutual TLS, campaign identity, worker settings,
and shared read/write access. It does not collect games or record the execution
configuration. The round command follows only if Check succeeds; collection
also performs its own preflight and records the configuration.

The new campaign begins with round 1. Its games are distributed across worker
slots; fitting and snapshot publication then run on the desktop. Successful
completion reports `completed_rounds: 1`. Keep the worker windows open for
subsequent rounds.

Numerous Java processes and high worker CPU utilization are expected during
collection. Each active game has its own JVM. GPU activity is mainly associated
with coordinator fitting, not game collection. Monitor memory pressure, paging,
temperatures, and cloud-instance limits as well as CPU percentage.

## 13. Advance, inspect, and stop

**Where: D1. Run these commands individually according to intent.**

Inspect progress:

```powershell
.\remote_campaign.ps1 -Settings .\coordinator.json -Action Status
```

Execute round 2 after round 1:

```powershell
.\remote_campaign.ps1 -Settings .\coordinator.json -Action Round -RoundNumber 2
```

Alternatively, execute all remaining scheduled rounds:

```powershell
.\remote_campaign.ps1 -Settings .\coordinator.json -Action Run
```

`Round` requires an explicit next round. Repeating a completed round does no
additional training. `Run` continues until all planned rounds are published.
For basic campaigns it does not automatically evaluate. Historical-continuation
Run also completes the inherited fixed-reference comparison and writes
`continuation-feedback.json`. Neither mode automatically promotes a model.

Once the coordinator has returned successfully and no work is active, Ctrl+C
in E1 and D2 stops the idle listeners. Wait for each to exit before closing
the window or starting another campaign on those ports.

---

### Evaluation after learning

Evaluation and controlled comparison use the frozen coordinator training CLI.
The commands in this subsection apply to basic campaigns. Historical
continuations already use their pinned-package comparison through Run; do not
replace it with the ordinary compare/evaluate commands.
They are currently local coordinator operations and do not use remote slots.
After all learning rounds complete, select either command in D1 by setting
`$Stage`:

```powershell
$Settings = Get-Content '.\coordinator.json' -Raw -Encoding UTF8 | ConvertFrom-Json
$Stage = 'compare'
& $Settings.python -B -X utf8 "$($Settings.run)\runtime\training" $Stage --run $Settings.run
if ($LASTEXITCODE -ne 0) { throw 'Evaluation/comparison failed; preserve its outputs.' }
```

`compare` measures the initial and final learner against frozen opponents.
`evaluate` measures the final challenger against the frozen incumbent.
Use `$Stage = 'evaluate'` for the latter. Comparison reserves additional fresh
seeds through the existing ledger. Neither operation updates the incumbent.
Read [training/README.md](../training/README.md) for result interpretation.

---

## Restarting and recovering the same campaign

Keep the same bundle, mapped path, runtime environment, and TLS stores.
Do not run the generator or initialize again merely because a machine rebooted.

1. Open ordinary D1 and E1 and navigate to their existing local bundles.
2. Run `Mount` with `coordinator.json` in D1 and `worker.json` in E1.
3. Start the remote listener in E1 and the local listener in D2 as in step 11.
4. In D1 run `Status`, then `Check`.
5. For basic campaigns, resume the intended explicit `Round`, or use `Run`.
   For historical continuations, use `Run`; it resumes learning and comparison
   with the preserved driver and validates the original preparation report.

The coordinator verifies and reuses completed games, including a game whose
network response was lost after completion. A confirmed failed attempt with a
cleanup receipt may receive a fresh attempt on an explicit resume.
An unknown remote outcome blocks resubmission.

Ctrl+C or a disconnect requests cancellation. Cancellation of a client Future
does not prove remote cleanup. After an abrupt OS/JVM failure, inspect the named
worker, process state, and attempt receipts. Never manufacture a terminal
receipt, delete attempts to bypass the guard, or recycle reserved seeds.
Interrupted fitting restarts from the last published model/optimizer boundary;
it does not resume partway through a minibatch.

If the shared worker JSON was lost, `Configure` without a template can recover
it from the campaign's recorded `remote-execution.json`. This requires an
existing record and does not change its settings:

```powershell
.\remote_campaign.ps1 -Settings .\coordinator.json -Action Configure
```

---

### Files to preserve

| Location | Purpose |
| --- | --- |
| `protocol.json`, `identity.json`, `runtime/`, `assets/` | Frozen campaign identity and inputs |
| `status.json`, `snapshots/` | Progress, trained models, optimizer state, parity reports |
| `remote-execution.json` | Recorded remote execution configuration |
| `remote-workers/<id>/` | Listener logs |
| `remote-probes/` | TLS/shared-storage preflight receipts and logs |
| `rounds/<round>/games/<seed>/attempt-*/` | Requests, submissions, claims, process logs, terminal receipts |
| Local settings bundle and shared workers/certificates | Deployment configuration |
| Coordinator seed ledger | Cross-campaign seed reservations |
| Each machine's private TLS directory | Identity/trust stores; back up securely |
| `remote-continuation.json` and `remote-continuation/` | Prepared remote configuration and preserved shared driver |
| `continuation-preparation.json`, `continuation-feedback.json` | Historical-continuation preparation and final evidence |
| `historical-replay/`, `fixed-reference/`, `reference-comparison/` | Parent TRAIN cohort, pinned reference, and comparison evidence |

A ZIP of the campaign directory does not automatically include the external
ledger, settings bundle, or private TLS stores.

---

## Starting another campaign

Choose a new campaign name, local bundle directory, shared run directory, and
shared worker-config path. Repeat generation and deployment from step 4 after
stopping old idle listeners. Keep existing campaigns and reservations intact.
Reuse the share and installed software when compatible.

`BaselineCampaign` supplies its original incumbent and learning defaults.
It does not select its latest learned snapshot. Reusing machine certificates
is optional; match their current paths and aliases and check their validity
and IP SANs. Changed endpoint addresses require matching certificates.

---

### Continuing a trained learner

Use this route to mirror `learning_campaign.ps1` precisely. It carries the final
policy, value model, and both Adam states forward, inherits all learning settings,
selects the same immediate-parent TRAIN replay cohort and schedule, and performs
the same pinned-reference comparison. Historical validation/evaluation games
are excluded. The parent's older historical pool is not rolled forward.

**Source prerequisites:** all planned learning rounds and the fixed-reference
comparison must be complete. The source must contain the supported
`historical-replay/` and `fixed-reference/` declarations and their pinned
helpers, as required by the local launcher, plus frozen `runtime/training/remote.py`
and the remote Java bridge. Use the recorded Python/JDK environment.

A completed basic remote campaign without that history/reference contract is
ineligible for this mode. Prepare stops before creating a child campaign or
reserving seeds. Do not fabricate declarations, replace frozen files, or
retrofit a campaign that has already started. Keep its original workflow.

**Where: desktop D1.** Complete steps 1-3 and set `$Project`, `$Python`, and
`$Bundle` as described there. Choose a new bundle and campaign path. Generate:

```powershell
$Source = Read-Host 'Full completed historical-replay source campaign path'
& "$Project\helper-scripts\new_remote_campaign_config.ps1" `
    -OutputDirectory $Bundle -Python $Python -ProjectRoot $Project `
    -BaselineCampaign $Source -Continuation
```

The source's complete schedule and replay budget are retained. There is no
learning-config override. Worker slots, heap, endpoints, and timeout are
deployment choices; comparison concurrency remains the source's
`settings.workers`. Do not pass the local launcher's `--workers` override.

Complete steps 5-6: copy the worker profile/helper to the remote machine,
establish or reuse the share, and Mount on both machines. Keep the new workers
stopped until preparation succeeds. In D1, replace ordinary initialization with:

```powershell
Set-Location -LiteralPath $Bundle
.\remote_campaign.ps1 -Settings .\coordinator.json -Action Prepare `
    -WorkerTemplate .\workers-template.json
```

Prepare reads `fromRun` from the coordinator profile. For a manually maintained
profile without it, pass `-FromRun` with the full source path. It invokes the same
continuation driver as the local launcher, verifies exact learner/Adam continuity,
reserves fresh seeds in the existing ledger, freezes history/reference evidence,
and writes `continuation-preparation.json`. It runs parity/preflight checks but
starts no training games or fitting. TLS passwords and active workers are not
required for Prepare.

Review the preparation report under the new shared campaign path. It must show
the intended source, inherited settings, `adam_state_exactly_carried: true`,
historical schedule, fixed reference, and a `remote_continuation` receipt.
If preparation is interrupted, preserve the output and repeat Prepare with the
same source/configuration. Do not also run Initialize or native `continue`.

Complete steps 8-11: Configure, Identity on both machines, Trust on both
machines, the required private firewall rules, then start Worker in E1 and D2.
Compatible existing identities/share/rules can be reused. In D1 run:

```powershell
& {
    $ErrorActionPreference = 'Stop'
    .\remote_campaign.ps1 -Settings .\coordinator.json -Action Check
    .\remote_campaign.ps1 -Settings .\coordinator.json -Action Run
}
```

Run uses `remote-continuation/learning_campaign.py`, preserved during Prepare.
Only collection is delegated. Each round's historical-replay fitting, Java
parity, and snapshot publication remain unchanged. After the final round,
the inherited fixed-reference comparison runs on the coordinator and
`continuation-feedback.json` records the same evidence as the local launcher,
plus the remote execution declaration. No model is automatically promoted.

Repeat Run after interruption, including an interruption during comparison.
Completed snapshots and comparison pairs are reused. If learning is already
complete, workers are not needed to finish comparison; omit Check in that case.
Never use Round or direct `remote.py collect/run` for a historical continuation.
Keep the preserved driver and recorded configuration; a prepared campaign
cannot switch between local and remote collection.

For direct Python use on the coordinator, the equivalent commands are:

```powershell
& $Python -B -X utf8 "$Project\helper-scripts\learning_campaign.py" prepare `
    --repo-root $Project --from-run $Source --run $NewRun --remote-config $WorkerConfig
if ($LASTEXITCODE -ne 0) { throw 'Remote continuation preparation failed.' }
& $Python -B -X utf8 "$NewRun\remote-continuation\learning_campaign.py" run `
    --repo-root $Project --from-run $Source --run $NewRun
if ($LASTEXITCODE -ne 0) { throw 'Remote continuation stopped; preserve outputs and inspect the error.' }
```

Before using those direct commands, set `$NewRun` to the new shared campaign
path and `$WorkerConfig` to the worker template path. For Run, provision TLS and
set all four `JREFEREE_TLS_*` variables in that process as required by
`training/remote.py`; the PowerShell helper prompts and scopes them automatically.

#### Basic learner-only continuation

The native command remains available for existing basic workflows:

```powershell
& $Python -B -X utf8 "$Source\runtime\training" continue `
    --from-run $Source --output $NewRun --config $LearningConfig
if ($LASTEXITCODE -ne 0) { throw 'Basic continuation initialization failed.' }
```

Run this in D1 with a completed basic source, a new shared `$NewRun` under an
existing parent, and `$LearningConfig` pointing to the generated learning JSON.
Use a basic bundle without `fromRun`. Keep its seed setting and ending rule.
Then follow Configure/Identity/Trust/Worker and the basic Round/Run route.
This carries networks and optimizers but adds no parent-game replay or automatic
fixed-reference comparison. It is not equivalent to `learning_campaign.ps1`.
Existing campaigns are never upgraded by editing their frozen runtime.

---

## First-install seed bootstrap

**Use only when no initialized seed ledger exists. Where: desktop D1.**

The generator and helper require a ledger containing existing reservations.
They cannot infer seed ranges used by unrelated scripts. Do not create an
empty placeholder database or invent a previous reservation.

With compatible initial models and a matching export already available, use
the native trainer to initialize a small local bootstrap campaign with an
explicit audited first unused seed. This creates the real ledger and initial
snapshot without running games. Its reserved range remains allocated even if
you never train the bootstrap campaign.

From the project root in D1, after defining `$Project`, `$Python`, `$Classes`,
and `$Annotations` in step 2:

```powershell
Set-Location -LiteralPath $Project
$Bootstrap = Join-Path $Project 'data\remote-bootstrap-001'
$BootstrapConfig = Join-Path $Project 'data\remote-bootstrap-001-learning.json'
$Ledger = Read-Host 'Full NEW local seed ledger path'
foreach ($Path in @($Bootstrap, $BootstrapConfig, $Ledger)) {
    if (Test-Path -LiteralPath $Path) { throw "Path already exists: $Path" }
}
New-Item -ItemType Directory -Path (Split-Path -Parent $Bootstrap) -Force | Out-Null
New-Item -ItemType Directory -Path (Split-Path -Parent $Ledger) -Force | Out-Null
& $Python -m training configure --output $BootstrapConfig
if ($LASTEXITCODE -ne 0) { throw 'Bootstrap configuration failed.' }
notepad $BootstrapConfig
```

In that file, review the complete schedule and choose `cpu` or a verified
`cuda` device. Save and close the editor. Then run:

```powershell
$BootstrapJdk = Read-Host 'Full desktop JDK home'
$InitialPolicy = Read-Host 'Full initial policy.pt path'
$Anchor = Read-Host 'Full fixed anchor.bin path'
$ValueModel = Read-Host 'Full initial value-model Java binary path'
$ReferenceExport = Read-Host 'Directory containing matching export.json, model.bin and parity.bin'
$FirstSeed = Read-Host 'First unused seed, chosen after auditing existing seed history'
$Arguments = @(
    '-B', '-m', 'training', 'init',
    '--output', $Bootstrap, '--config', $BootstrapConfig,
    '--java-home', $BootstrapJdk, '--classpath', "$Classes;$Annotations",
    '--initial-policy', $InitialPolicy, '--anchor', $Anchor,
    '--value', $ValueModel, '--reference-export', $ReferenceExport,
    '--seed-ledger', $Ledger, '--first-seed', $FirstSeed
)
& $Python @Arguments
if ($LASTEXITCODE -ne 0) { throw 'Bootstrap failed. Preserve the partial run and ledger.' }
& $Python -B "$Bootstrap\runtime\training" status --run $Bootstrap
if ($LASTEXITCODE -ne 0) { throw 'Bootstrap status verification failed.' }
$Baseline = $Bootstrap
```

Choose the first unused seed from actual history; if this is the first ever
reservation, explicitly choose the intended nonnegative starting value.
The trainer checks numeric bounds and ledger overlap, but cannot know about
other unrecorded histories.

Keep the bootstrap directory and ledger. No remote workers or SMB mapping are
needed for this local bootstrap. Return to step 3 and use `$Baseline` when
generating the first remote campaign.

---

## Adding workers

The generator creates two profiles/endpoints. For a new campaign requiring
more remote machines, extend the generated `workers-template.json` and create
a separate local `worker.json` for each machine before deployment.

Each endpoint needs a unique worker ID and `(ip, port)`, its own slots/heap
allocation, and a matching certificate IP SAN. Each machine's profile must
select its ID and its own Python/JDK/TLS paths. All profiles must point to the
same shared campaign and worker configuration.

Add each remote IP to the desktop share's `allowedClientIps`. Give each remote
machine its own worker firewall rule permitting the coordinator. The
coordinator's `trustedPeers` must include every worker certificate; each worker
trusts the coordinator certificate. Complete Identity everywhere before Trust,
start every listener, and require Check to succeed for all configured workers.

The worker parser accepts 1-64 endpoints, 1-32 slots per endpoint, at most
256 total slots, 64-65536 MiB heap per game, and a timeout of 1-604800 seconds.
These are validation limits, not recommended capacity settings.
The PowerShell preparation helpers in this guide require IPv4, even though
the lower-level worker parser also accepts IPv6.

Do not add/remove workers or change capacity by editing an already-recorded
campaign configuration. Plan a new campaign configuration for that change.

---

## Troubleshooting

| Symptom | Action |
| --- | --- |
| Generator says output directory exists | Preserve the bundle; review it or select a genuinely new output directory |
| Helper rejects its parameter/schema version | Use the JSON-based helper beside the generator; do not mix earlier helper versions |
| Missing baseline file or model input | Restore the correct mapping or supply the actual compatible paths; do not replace missing assets with placeholders |
| Empty/new ledger rejected | Follow the first-install bootstrap procedure using audited seed history |
| Ambiguous `GamePhase` compilation | Clean/rebuild the engine output and remove stale output from the active classpath |
| `Z:` missing only in an elevated window | Run Mount in that elevated session before Firewall; keep TLS/worker actions under the ordinary account |
| SMB logon/access failure | Check desktop account credentials, share encryption, share/NTFS permissions, tailnet policy, and TCP 445 reachability |
| Configured IP is not assigned locally | Check Tailscale connectivity and that the profile belongs to this machine |
| Certificate SAN/fingerprint/validity error | Check the actual endpoint and owner-displayed certificate fingerprint; investigate rotation explicitly |
| Worker configuration differs from record | Restore the recorded settings or create a new campaign; preserve `remote-execution.json` |
| Port already in use | Identify the owning listener and stop it from its terminal only after confirming it is idle |
| Check fails | Read `remote-probes/` client logs and the named worker log; both endpoints and the same writable campaign must be available |
| Unknown remote outcome | Inspect the named worker and attempt's process/claim/terminal records; do not bypass the resubmission guard |
| Coordinator environment changed | Restore the recorded environment; repository updates do not rewrite the frozen runtime |
| Low value learning progress despite completed rounds | Inspect optimizer step counts and learning rates; a short run may remain deep in warmup |

The last point is an experiment-design concern. Policy and value optimizers
have different update counts, so a shared warmup length can affect them very
differently. Change learning budgets only when planning a new campaign.

---