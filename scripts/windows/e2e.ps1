<#
.SYNOPSIS
Runs the end-to-end sandbox payment, or another bash-only check, in WSL.

.DESCRIPTION
The end-to-end run and the load, chaos, database and security drills are bash scripts that
start every service as a Linux process (tests/e2e/run.sh); on Windows they run in WSL, in this
same checkout. The WSL distribution needs the Linux tools: JDK 21, Go, Python, PostgreSQL,
Vault, OPA and SoftHSM2 (docs/stages/skipped.md lists what CI installs). -Set passes settings
such as RATE=1000 to make.

.EXAMPLE
.\e2e.ps1
Runs make e2e in the default WSL distribution.

.EXAMPLE
.\e2e.ps1 -Target load-risk -Set RATE=1000,DURATION=60s
#>
[CmdletBinding()]
param(
    [ValidateSet('e2e', 'load', 'load-risk', 'chaos-drill', 'db-drills', 'security', 'test-policies', 'facereader', 'reports')]
    [string]$Target = 'e2e',
    # Settings for make, NAME=value each.
    [string[]]$Set = @(),
    # The WSL distribution (default: WSL's default).
    [string]$Distribution,
    # Show the command; run nothing.
    [switch]$DryRun
)
Import-Module (Join-Path $PSScriptRoot 'FacePal.psm1') -Force
$Set = @(Split-FacePalList $Set -Parameter Set)
foreach ($pair in $Set) {
    # Plain NAME=value only: the value reaches a Linux shell.
    if ($pair -notmatch '^[A-Z_][A-Z0-9_]*=[A-Za-z0-9._:/-]*$') {
        Write-FacePalLine fail "-Set: '$pair' is not NAME=value (letters, digits and . _ : / - only)"
        exit 2
    }
}
if (-not (Test-FacePalCommand wsl)) {
    Write-FacePalLine fail 'WSL is not installed: wsl --install, then install the Linux tools in it'
    exit 2
}
$wslArgs = @()
if ($Distribution) { $wslArgs += @('-d', $Distribution) }
$wslArgs += @('--cd', (Get-FacePalRoot), '--')
if ($Set.Count -gt 0) { $wslArgs += @('env') + $Set }
$wslArgs += @('make', $Target)
exit (Invoke-FacePalNative wsl $wslArgs -DryRun:$DryRun)
