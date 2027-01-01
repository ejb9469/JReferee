#Requires -Version 5.1
<#
.SYNOPSIS
Prepares Windows remote workers and resumes a frozen training campaign.
.DESCRIPTION
Settings is a per-machine JSON file. Paths support %ENVIRONMENT_VARIABLES%;
relative paths are relative to that JSON file. Passwords are prompted.
Run Share/Firewall elevated; run other actions as the account owning the
drive mapping and TLS stores. Keep only one coordinator running.
Historical continuation: Prepare -FromRun with a WorkerTemplate, Configure,
Identity/Trust/Firewall, Worker, Check, Run. Prepare uses learning_campaign.py
beside this helper and preserves it in the campaign. Run reuses that driver.
Basic setup: Share, Mount on every machine, Initialize, Configure with a
WorkerTemplate, Identity everywhere, Trust everywhere, Firewall, Worker,
Check. Existing campaigns: Mount, Configure, Worker, Check, Round.
Requires installed Python, JDK and the coordinator's training dependencies.
IPv4 addresses may belong to Tailscale or another private network.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('Share', 'Mount', 'Initialize', 'Prepare', 'Configure', 'Identity',
                 'Trust', 'Firewall', 'Worker', 'Check', 'Round', 'Run', 'Status')]
    [string]$Action,
    [Parameter(Mandatory = $true)]
    [string]$Settings,
    [string]$WorkerTemplate,
    [string]$FromRun,
    [ValidateRange(1, 2147483647)]
    [int]$RoundNumber
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
Set-StrictMode -Version Latest

function Invoke-Program([string]$Program, [string[]]$Arguments) {
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$Program exited $LASTEXITCODE. Preserve the campaign and inspect the error above."
    }
}

function Require-File([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { throw "Missing file: $Path" }
}

function Read-Json([string]$Path) {
    Require-File $Path
    Get-Content -LiteralPath $Path -Raw -Encoding UTF8 | ConvertFrom-Json
}

function Expand-Text([string]$Text) {
    if ([string]::IsNullOrWhiteSpace($Text)) { throw 'A required setting is empty.' }
    $text = [Environment]::ExpandEnvironmentVariables($Text)
    if ($text -match '%[^%]+%') { throw "Undefined environment variable in: $Text" }
    $text
}

function Setting-Path([string]$Text) {
    $path = Expand-Text $Text
    if ($path -match '^[A-Za-z]:[^\\/]') { throw "Use an absolute or file-relative path: $path" }
    if (-not [IO.Path]::IsPathRooted($path)) { $path = Join-Path $settingsDirectory $path }
    $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($path)
}

function New-Parent([string]$Path) {
    $null = New-Item -ItemType Directory -Path (Split-Path -Parent $Path) -Force
}

function Write-NewJson([string]$Path, $Document) {
    New-Parent $Path
    $json = ConvertTo-Json -InputObject $Document -Depth 20
    $null = New-Item -ItemType File -Path $Path -Value $json
}

function Checked-Name([string]$Name) {
    if ($Name -notmatch '^[A-Za-z0-9_.-]+$' -or $Name -in @('.', '..')) { throw "Invalid name: $Name" }
    $Name
}

function Checked-Ip([string]$Text) {
    $ip = [Net.IPAddress]::Parse($Text)
    $bytes = $ip.GetAddressBytes()
    if ($bytes.Length -ne 4 -or $bytes[0] -eq 0 -or $bytes[0] -ge 224) {
        throw "Use a specific unicast IPv4 address: $Text"
    }
    $ip.ToString()
}

function Require-LocalIp([string]$Ip) {
    if ([Net.IPAddress]::IsLoopback([Net.IPAddress]::Parse($Ip))) { return }
    $assigned = @(Get-NetIPAddress -AddressFamily IPv4 | Select-Object -ExpandProperty IPAddress)
    if ($assigned -notcontains $Ip) { throw "Configured IP $Ip is not assigned to this machine." }
}

function Require-Admin {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = [Security.Principal.WindowsPrincipal]::new($identity)
    if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
        throw 'Run this action in Administrator PowerShell.'
    }
}

function Set-InboundRule([string]$Name, [string]$LocalIp, [string[]]$Peers, [int]$Port) {
    $name = Checked-Name $Name
    $localIp = Checked-Ip $LocalIp
    Require-LocalIp $localIp
    if ($Peers.Count -eq 0) { throw 'Firewall allowedClientIps must not be empty.' }
    $addresses = @($Peers | ForEach-Object { Checked-Ip $_ })
    $rule = @{
        Name = $name; Direction = 'Inbound'; Action = 'Allow'; Enabled = 'True'
        Protocol = 'TCP'; LocalPort = $Port; LocalAddress = $localIp
        RemoteAddress = $addresses; Profile = 'Any'
    }
    if (Get-NetFirewallRule -Name $name -ErrorAction SilentlyContinue) {
        Set-NetFirewallRule @rule
    } else { New-NetFirewallRule @rule -DisplayName $name }
}

function Get-Python {
    $program = Expand-Text $s.python
    if ($program -match '[\\/]') { $program = Setting-Path $program }
    (Get-Command $program -CommandType Application).Source
}

function Get-JavaHome {
    $path = Setting-Path $s.javaHome
    foreach ($name in @('java.exe', 'javac.exe', 'keytool.exe')) {
        Require-File (Join-Path $path "bin\$name")
    }
    $path
}

function Invoke-Training([string]$Command) {
    Invoke-Program (Get-Python) @('-B', '-X', 'utf8', "$run\runtime\training",
                                 $Command, '--run', $run)
}

function Read-WorkerConfig([string]$Candidate) {
    Require-File "$run\runtime\training\remote.py"
    $code = @'
import json, sys
from pathlib import Path
run = Path(sys.argv[1])
sys.path.insert(0, str(run / 'runtime'))
from training.remote import Configuration, frozen_plan
from training.artifacts import read_json, receipt
frozen_plan(run)
config = Configuration.read(sys.argv[2]).document()
for name in ('remote-execution.json', 'remote-continuation.json'):
    record = run / name
    if record.exists():
        saved = read_json(record)
        if saved['protocol'] != receipt(run / 'protocol.json') or saved['configuration'] != config:
            raise ValueError('Worker configuration differs from this campaign record: ' + name)
print(json.dumps(config))
'@
    $output = @(Invoke-Program (Get-Python) @('-B', '-X', 'utf8', '-c', $code, $run, $Candidate))
    ($output -join "`n") | ConvertFrom-Json
}

function Read-Password([string]$Prompt, [string]$Fallback = '') {
    $password = Read-Host $Prompt -AsSecureString
    if ($null -eq $password -or $password.Length -eq 0) {
        if ($Fallback) { return $Fallback }
        throw 'A password is required.'
    }
    [Net.NetworkCredential]::new('', $password).Password
}

function Invoke-Keytool([string[]]$Arguments) {
    Invoke-Program $script:Keytool (@('-J-Duser.language=en', '-J-Duser.country=US') + $Arguments)
}

function Certificate-Hash([string]$Path) {
    $cert = [Security.Cryptography.X509Certificates.X509Certificate2]::new($Path)
    $hash = [Security.Cryptography.SHA256]::Create()
    try {
        if ([DateTime]::Now -lt $cert.NotBefore -or [DateTime]::Now -gt $cert.NotAfter) {
            throw "Certificate is outside its validity period: $Path"
        }
        ([BitConverter]::ToString($hash.ComputeHash($cert.RawData))).Replace('-', '')
    } finally { $hash.Dispose(); $cert.Dispose() }
}

function Export-Certificate([string]$Store, [string]$PasswordVariable,
                            [string]$Alias, [string]$Destination) {
    Invoke-Keytool @('-exportcert', '-rfc', '-alias', $Alias, '-keystore', $Store,
                    '-storepass:env', $PasswordVariable, '-file', $Destination)
}

$settingsPath = (Resolve-Path -LiteralPath $Settings).Path
$settingsDirectory = Split-Path -Parent $settingsPath
$s = Read-Json $settingsPath
if ($s.schema -ne 'remote-campaign-helper-v1' -or $s.role -notin @('coordinator', 'worker')) {
    throw 'Unsupported settings schema or role.'
}
if ($s.role -eq 'worker' -and $Action -in @('Share', 'Initialize', 'Prepare', 'Configure', 'Check', 'Round', 'Run', 'Status')) {
    throw 'This action requires the coordinator settings.'
}
if ($WorkerTemplate -and $Action -notin @('Prepare', 'Configure')) { throw 'WorkerTemplate applies only to Prepare/Configure.' }
if ($FromRun -and $Action -ne 'Prepare') { throw 'FromRun applies only to Prepare.' }

$tlsNames = @('JREFEREE_TLS_KEYSTORE', 'JREFEREE_TLS_TRUSTSTORE',
              'JREFEREE_TLS_KEYSTORE_PASSWORD', 'JREFEREE_TLS_TRUSTSTORE_PASSWORD')
$savedEnvironment = @{}
foreach ($name in $tlsNames) {
    $savedEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
}
try {
    if ($Action -eq 'Share' -or ($Action -eq 'Firewall' -and $s.role -eq 'coordinator')) {
        Require-Admin
        $share = $s.share
        $shareName = Checked-Name $share.name
        $hostIp = Checked-Ip $share.hostIp
        Require-LocalIp $hostIp
        if ($Action -eq 'Share') {
            $root = Setting-Path $share.root
            $account = Expand-Text $share.account
            $parts = @($account -split '\\')
            if ($parts.Count -ne 2 -or $parts[0] -ine $env:COMPUTERNAME) {
                throw 'Share account must be THIS-COMPUTER\local-user.'
            }
            $userName = Checked-Name $parts[1]
            $existing = @(Get-SmbShare | Where-Object Name -eq $shareName)
            if ($existing.Count -gt 0 -and
                ($existing[0].Path -ine $root -or -not $existing[0].EncryptData)) {
                throw 'Existing share path/encryption differs; inspect it manually.'
            }
            if ($existing.Count -eq 0 -and (Test-Path -LiteralPath $root) -and
                @(Get-ChildItem -LiteralPath $root -Force).Count -gt 0) {
                throw 'Refusing to change permissions on a populated, unshared directory.'
            }
            $user = @(Get-LocalUser | Where-Object Name -eq $userName)
            if ($user.Count -eq 0) {
                $password = Read-Host "New SMB password for $account" -AsSecureString
                if ($null -eq $password -or $password.Length -lt 12) { throw 'Use at least 12 characters.' }
                $null = New-LocalUser -Name $userName -Password $password
                $user = @(Get-LocalUser -Name $userName)
            }
            if (-not $user[0].Enabled) { throw "Account is disabled: $account" }
            if ($existing.Count -gt 0) {
                $access = @(Get-SmbShareAccess -Name $shareName)
                if (-not @($access | Where-Object {
                    $_.AccountName -ieq $account -and $_.AccessControlType -eq 'Allow' -and
                    $_.AccessRight -in @('Change', 'Full')
                }).Count) { throw 'Existing share does not grant this account write access.' }
            } else {
                $null = New-Item -ItemType Directory -Path $root -Force
                $sid = $user[0].SID.Value
                Invoke-Program 'icacls.exe' @($root, '/inheritance:r', '/grant:r',
                    "*${sid}:(OI)(CI)M", '*S-1-5-32-544:(OI)(CI)F', '*S-1-5-18:(OI)(CI)F')
                New-SmbShare -Name $shareName -Path $root -ChangeAccess $account `
                    -EncryptData $true -CachingMode None
            }
            Write-Host "SMB username: $account"
        }
        Set-InboundRule $share.firewallRule $hostIp @($share.allowedClientIps) 445
        return
    }

    if ($Action -eq 'Mount') {
        $shareName = Checked-Name $s.share.name
        $hostIp = Checked-Ip $s.share.hostIp
        $drive = $s.share.drive
        if ($drive -notmatch '^[A-Za-z]:$') { throw 'share.drive must be a drive letter followed by a colon.' }
        $unc = '\\' + $hostIp + '\' + $shareName
        $mapping = @(Get-SmbMapping | Where-Object LocalPath -eq $drive)
        if ($mapping.Count -gt 0) {
            if ($mapping[0].RemotePath.TrimEnd('\') -ine $unc) { throw "$drive already points elsewhere." }
        } else {
            if (Get-PSDrive -Name $drive.Substring(0, 1) -ErrorAction SilentlyContinue) {
                throw "$drive is already in use."
            }
            $account = Expand-Text $s.share.account
            Invoke-Program 'net.exe' @('use', $drive, $unc, '*', "/user:$account", '/persistent:yes')
        }
        $probe = "$drive\remote-helper-" + [Guid]::NewGuid().ToString('N') + '.tmp'
        $created = $false
        try {
            $null = New-Item -ItemType File -Path $probe -Value 'shared-write-check'
            $created = $true
            if ((Get-Content -LiteralPath $probe -Raw) -ne 'shared-write-check') { throw 'Shared readback failed.' }
        } finally { if ($created) { Remove-Item -LiteralPath $probe } }
        Write-Host "$drive is writable: $unc"
        return
    }

    $run = Setting-Path $s.run
    $continuation = $s.PSObject.Properties.Name -contains 'fromRun'
    $remoteContinuation = Test-Path -LiteralPath "$run\remote-continuation.json"
    if ($Action -eq 'Prepare') {
        $source = if ($FromRun) { Setting-Path $FromRun } elseif ($continuation) {
            Setting-Path $s.fromRun
        } else { throw 'Supply -FromRun with a completed historical-replay campaign.' }
        if ($FromRun -and $continuation -and $source -ine (Setting-Path $s.fromRun)) {
            throw 'FromRun differs from the source selected in this bundle.'
        }
        $driver = if ($remoteContinuation) { "$run\remote-continuation\learning_campaign.py" } else {
            Join-Path $PSScriptRoot 'learning_campaign.py'
        }
        Require-File $driver
        $candidate = if ($WorkerTemplate) {
            (Resolve-Path -LiteralPath $WorkerTemplate).Path
        } elseif ($remoteContinuation) { "$run\remote-continuation\workers.json" } else {
            Setting-Path $s.workerConfig
        }
        Require-File $candidate
        New-Parent $run
        Invoke-Program (Get-Python) @('-B', '-X', 'utf8', $driver, 'prepare',
            '--repo-root', $settingsDirectory, '--from-run', $source, '--run', $run,
            '--remote-config', $candidate)
        Write-Host 'Review continuation-preparation.json, then Configure, start workers, Check, and Run.'
        return
    }
    if ($Action -eq 'Initialize' -and ($continuation -or $remoteContinuation)) {
        throw 'This bundle uses historical continuation. Use Prepare, then Run.'
    }
    if ($Action -eq 'Initialize') {
        if (Test-Path -LiteralPath $run) {
            Invoke-Training 'status'
            Write-Host 'Existing campaign preserved; initialization was not repeated.'
            return
        }
        $init = $s.initialize
        $learning = Setting-Path $init.learningConfig
        Push-Location -LiteralPath (Setting-Path $init.projectRoot)
        try {
            if (-not (Test-Path -LiteralPath $learning)) {
                New-Parent $learning
                Invoke-Program (Get-Python) @('-B', '-m', 'training', 'configure', '--output', $learning)
                Write-Host "Review $learning, then run Initialize again."
                return
            }
            $classpath = @($init.classpath | ForEach-Object {
                $path = Setting-Path $_
                if (-not (Test-Path -LiteralPath $path)) { throw "Missing classpath entry: $path" }
                if (Test-Path -LiteralPath $path -PathType Container) {
                    if (Test-Path -LiteralPath (Join-Path $path 'game\GamePhase.class')) {
                        throw 'Stale game.GamePhase class. Perform a clean rebuild first.'
                    }
                }
                $path
            })
            if ($classpath.Count -eq 0) { throw 'initialize.classpath must not be empty.' }
            $arguments = @('-B', '-m', 'training', 'init', '--output', $run, '--config', $learning,
                           '--java-home', (Get-JavaHome), '--classpath', ($classpath -join ';'))
            foreach ($pair in @(@('policy', '--initial-policy'), @('anchor', '--anchor'),
                                @('valueModel', '--value'), @('seedLedger', '--seed-ledger'))) {
                $path = Setting-Path $init.($pair[0])
                Require-File $path
                $arguments += @($pair[1], $path)
            }
            if ($init.referenceExport) { $arguments += @('--reference-export', (Setting-Path $init.referenceExport)) }
            New-Parent $run
            Invoke-Program (Get-Python) $arguments
            Invoke-Training 'status'
        } finally { Pop-Location }
        return
    }
    Require-File "$run\runtime\training\remote.py"
    if ($Action -eq 'Status') { Invoke-Training 'status'; return }
    $historical = Test-Path -LiteralPath "$run\historical-replay"
    if ($Action -in @('Round', 'Run')) {
        if ($remoteContinuation) {
            if ($Action -eq 'Round') { throw 'Historical continuation uses Run, which also performs the fixed-reference comparison.' }
            Require-File "$run\continuation-preparation.json"
        } elseif ($continuation -or $historical -or (Test-Path -LiteralPath "$run\continuation-preparation.json")) {
            throw 'Complete remote Prepare before Run; keep the original launcher for existing campaigns.'
        }
    }
    $config = Setting-Path $s.workerConfig

    if ($Action -eq 'Configure') {
        $scratch = $null
        try {
            $candidate = $config
            if ($WorkerTemplate) {
                $candidate = (Resolve-Path -LiteralPath $WorkerTemplate).Path
            } elseif (-not (Test-Path -LiteralPath $config)) {
                $recordPath = "$run\remote-execution.json"
                if (-not (Test-Path -LiteralPath $recordPath)) { $recordPath = "$run\remote-continuation.json" }
                if (-not (Test-Path -LiteralPath $recordPath)) {
                    throw 'For a new campaign, supply -WorkerTemplate with your worker IP/port/slot configuration.'
                }
                $record = Read-Json $recordPath
                $scratch = [IO.Path]::GetTempFileName()
                $json = $record.configuration | ConvertTo-Json -Depth 20
                [IO.File]::WriteAllText($scratch, $json, [Text.UTF8Encoding]::new($false))
                $candidate = $scratch
            }
            $document = Read-WorkerConfig $candidate
            if (Test-Path -LiteralPath $config) {
                $existing = Read-WorkerConfig $config
                if (($existing | ConvertTo-Json -Depth 20 -Compress) -cne
                    ($document | ConvertTo-Json -Depth 20 -Compress)) {
                    throw 'Worker template differs; existing configuration was preserved.'
                }
            } else { Write-NewJson $config $document }
            $document | ConvertTo-Json -Depth 20
        } finally { if ($scratch) { Remove-Item -LiteralPath $scratch } }
        return
    }

    $configuration = Read-WorkerConfig $config
    $nodes = @($configuration.workers | Where-Object id -eq $s.workerId)
    if ($nodes.Count -ne 1) { throw "Expected one configured worker with ID $($s.workerId)." }
    $node = $nodes[0]
    if ($Action -in @('Identity', 'Trust', 'Worker', 'Firewall')) {
        $ip = Checked-Ip $node.ip
        Require-LocalIp $ip
    }
    if ($Action -eq 'Firewall') {
        Require-Admin
        Set-InboundRule $s.workerFirewall.name $node.ip @($s.workerFirewall.allowedClientIps) $node.port
        return
    }
    if ($Action -eq 'Round') {
        if (-not $PSBoundParameters.ContainsKey('RoundNumber')) { throw 'Supply -RoundNumber.' }
        $state = (@(Invoke-Training 'status') -join "`n") | ConvertFrom-Json
        if ($RoundNumber -gt $state.planned_rounds) { throw 'Round is outside the frozen schedule.' }
        if ($state.completed_rounds -ge $RoundNumber) {
            Write-Host "Round $RoundNumber is already complete; no training was started."
            return
        }
        if ($state.completed_rounds -ne $RoundNumber - 1) { throw 'Complete the preceding round first.' }
    }

    $tls = $s.tls
    $directory = Setting-Path $tls.directory
    $identityPath = Join-Path $directory (Checked-Name $tls.identityFile)
    $trustPath = Join-Path $directory (Checked-Name $tls.trustFile)
    if ($identityPath -ieq $trustPath) { throw 'Identity and trust store paths must differ.' }
    $env:JREFEREE_TLS_KEYSTORE = $identityPath
    $env:JREFEREE_TLS_TRUSTSTORE = $trustPath
    $env:JREFEREE_TLS_KEYSTORE_PASSWORD = Read-Password 'TLS identity password on THIS machine'
    $env:JREFEREE_TLS_TRUSTSTORE_PASSWORD = Read-Password `
        'TLS trust-store password (Enter to reuse identity password)' $env:JREFEREE_TLS_KEYSTORE_PASSWORD

    if ($Action -in @('Identity', 'Trust')) {
        $script:Keytool = Join-Path (Get-JavaHome) 'bin\keytool.exe'
        $alias = Checked-Name $tls.identityAlias
        $public = Setting-Path $tls.publicCertificate
        $scratch = [IO.Path]::GetTempFileName()
        try {
            if ($Action -eq 'Identity') {
                if (-not (Test-Path -LiteralPath $identityPath)) {
                    if ((Test-Path -LiteralPath $public) -or (Test-Path -LiteralPath $trustPath)) {
                        throw 'Existing certificate/trust store found without its identity; inspect before replacing.'
                    }
                    if ($env:JREFEREE_TLS_KEYSTORE_PASSWORD.Length -lt 12 -or $tls.validityDays -lt 1) {
                        throw 'New identities require a 12-character password and positive validityDays.'
                    }
                    if (-not (Test-Path -LiteralPath $directory)) {
                        $null = New-Item -ItemType Directory -Path $directory -Force
                        $sid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
                        Invoke-Program 'icacls.exe' @($directory, '/inheritance:r', '/grant:r',
                            "*${sid}:(OI)(CI)F", '*S-1-5-32-544:(OI)(CI)F', '*S-1-5-18:(OI)(CI)F')
                    }
                    Invoke-Keytool @('-genkeypair', '-alias', $alias, '-keyalg', 'RSA', '-keysize', '3072',
                        '-validity', [string]$tls.validityDays, '-dname', "CN=$alias", '-ext', "SAN=ip:$($node.ip)",
                        '-ext', 'EKU=serverAuth,clientAuth', '-storetype', 'PKCS12', '-keystore', $identityPath,
                        '-storepass:env', 'JREFEREE_TLS_KEYSTORE_PASSWORD',
                        '-keypass:env', 'JREFEREE_TLS_KEYSTORE_PASSWORD')
                }
                Export-Certificate $identityPath 'JREFEREE_TLS_KEYSTORE_PASSWORD' $alias $scratch
                $detail = @(Invoke-Keytool @('-printcert', '-file', $scratch))
                $pattern = '(?m)^\s*IPAddress:\s*' + [regex]::Escape($node.ip) + '\s*$'
                if (($detail -join "`n") -notmatch $pattern) { throw 'Identity IP SAN does not match the worker IP.' }
                $hash = Certificate-Hash $scratch
                if (Test-Path -LiteralPath $public) {
                    if ($hash -ne (Certificate-Hash $public)) { throw 'Published certificate differs from identity.' }
                } else {
                    New-Parent $public
                    Copy-Item -LiteralPath $scratch -Destination $public
                }
                Write-Host "SHA256 for $alias : $hash"
            } else {
                Require-File $identityPath
                Invoke-Keytool @('-list', '-alias', $alias, '-keystore', $identityPath,
                                '-storepass:env', 'JREFEREE_TLS_KEYSTORE_PASSWORD')
                $aliases = @()
                if (Test-Path -LiteralPath $trustPath) {
                    $listing = @(Invoke-Keytool @('-list', '-rfc', '-keystore', $trustPath,
                                                 '-storepass:env', 'JREFEREE_TLS_TRUSTSTORE_PASSWORD'))
                    $aliases = @([regex]::Matches(($listing -join "`n"), '(?m)^Alias name: (.+)\r?$') |
                        ForEach-Object { $_.Groups[1].Value.Trim() })
                } elseif ($env:JREFEREE_TLS_TRUSTSTORE_PASSWORD.Length -lt 12) {
                    throw 'Use at least 12 characters for a new trust store.'
                }
                if (@($tls.trustedPeers).Count -eq 0) { throw 'tls.trustedPeers must not be empty.' }
                foreach ($peer in $tls.trustedPeers) {
                    $peerAlias = Checked-Name $peer.alias
                    $certificate = Setting-Path $peer.certificate
                    Require-File $certificate
                    $hash = Certificate-Hash $certificate
                    if ($aliases -contains $peerAlias) {
                        Export-Certificate $trustPath 'JREFEREE_TLS_TRUSTSTORE_PASSWORD' $peerAlias $scratch
                        if ((Certificate-Hash $scratch) -ne $hash) { throw "Trusted $peerAlias certificate differs." }
                        continue
                    }
                    Write-Host "$peerAlias certificate SHA256: $hash"
                    $confirmed = (Read-Host 'Paste SHA256 displayed directly on the certificate owner').Replace(':', '').Replace(' ', '')
                    if ($confirmed -ine $hash) { throw 'Certificate fingerprint differs.' }
                    Invoke-Keytool @('-importcert', '-noprompt', '-alias', $peerAlias, '-file', $certificate,
                        '-storetype', 'PKCS12', '-keystore', $trustPath,
                        '-storepass:env', 'JREFEREE_TLS_TRUSTSTORE_PASSWORD')
                }
            }
        } finally { Remove-Item -LiteralPath $scratch }
        return
    }

    Require-File $identityPath
    Require-File $trustPath
    $remote = @('-B', '-X', 'utf8', "$run\runtime\training\remote.py")
    $options = @('--config', $config, '--run', $run)
    if ($Action -eq 'Worker') {
        Invoke-Program (Get-Python) ($remote + @('worker') + $options +
            @('--worker-id', $node.id, '--java-home', (Get-JavaHome)))
    } elseif ($Action -eq 'Run' -and $remoteContinuation) {
        $prepared = Read-Json "$run\continuation-preparation.json"
        $driver = "$run\remote-continuation\learning_campaign.py"
        Require-File $driver
        Invoke-Program (Get-Python) @('-B', '-X', 'utf8', $driver, 'run',
            '--repo-root', $settingsDirectory, '--from-run', $prepared.source, '--run', $run,
            '--remote-config', $config)
        Invoke-Training 'status'
    } elseif ($Action -eq 'Round') {
        Invoke-Program (Get-Python) ($remote + @('collect') + $options)
        $state = (@(Invoke-Training 'status') -join "`n") | ConvertFrom-Json
        if ($state.completed_rounds -ne $RoundNumber - 1) { throw 'Campaign advanced concurrently; inspect status.' }
        Invoke-Training 'fit'
        $state = (@(Invoke-Training 'status') -join "`n") | ConvertFrom-Json
        if ($state.completed_rounds -ne $RoundNumber) { throw 'Requested round did not finish as expected.' }
        $state | ConvertTo-Json -Depth 12
    } else {
        Invoke-Program (Get-Python) ($remote + @($Action.ToLowerInvariant()) + $options)
        if ($Action -eq 'Run') { Invoke-Training 'status' }
    }
} finally {
    foreach ($name in $tlsNames) {
        [Environment]::SetEnvironmentVariable($name, $savedEnvironment[$name], 'Process')
    }
}