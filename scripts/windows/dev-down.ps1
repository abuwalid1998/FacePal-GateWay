<#
.SYNOPSIS
Stops the local stack and, unless -KeepVolumes, drops its data.

.DESCRIPTION
The Windows form of "make dev-down". Dropping the volumes also drops the stack's Vault token and
HSM PIN: run prepare-<server>.bat -FetchDevSecrets again after the next dev-up.

.EXAMPLE
.\dev-down.ps1

.EXAMPLE
.\dev-down.ps1 -KeepVolumes
#>
[CmdletBinding()]
param(
    # Keep the databases and other volumes.
    [switch]$KeepVolumes,
    # Show the command; run nothing.
    [switch]$DryRun
)
Import-Module (Join-Path $PSScriptRoot 'FacePal.psm1') -Force
if (-not (Test-FacePalCommand docker)) {
    Write-FacePalLine fail 'docker is not installed'
    exit 2
}
$down = @('compose', '-f', (Get-FacePalComposeFile), 'down')
if (-not $KeepVolumes) { $down += '--volumes' }
exit (Invoke-FacePalNative docker $down -DryRun:$DryRun)
