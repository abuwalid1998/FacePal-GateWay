<#
.SYNOPSIS
Prepares this machine to run every FacePal server (or the ones named), one after another.

.DESCRIPTION
Runs each server's prepare step (prepare-<server>.bat) and prints one summary table: tools,
the services it needs, its database, its throwaway secrets, its settings and its build.
Local and sandbox machines only: production is refused.

.EXAMPLE
.\prepare-all.ps1 -DryRun
Shows every step for every server and changes nothing.

.EXAMPLE
.\prepare-all.ps1 -Name bank-sim,transaction-engine -FetchDevSecrets
#>
[CmdletBinding()]
param(
    # Only these servers (default: all). Names as in servers.psd1.
    [string[]]$Name,
    # Show the steps; change nothing.
    [switch]$DryRun,
    # Install missing tools with winget.
    [switch]$Install,
    # Do not build; only check and write settings.
    [switch]$SkipBuild,
    # Copy the local stack's Vault token and HSM PIN instead of making new ones.
    [switch]$FetchDevSecrets,
    # Fail when a service a server needs does not answer, instead of warning.
    [switch]$Strict,
    [string]$DbHost = '127.0.0.1',
    [int]$DbPort = 5433,
    [string]$DbUser = 'yugabyte',
    [ValidateSet('local', 'sandbox', 'production')][string]$Environment = 'local'
)
Import-Module (Join-Path $PSScriptRoot '..\FacePal.psm1') -Force
if (-not (Assert-FacePalEnvironment $Environment)) { exit 1 }
$names = @(Get-FacePalServer | ForEach-Object { $_.Name })
$Name = @(Split-FacePalList $Name -Parameter Name)
if ($Name.Count -gt 0) { $names = @($Name | ForEach-Object { (Get-FacePalServer $_).Name }) }
$pass = @{}
foreach ($k in @('DryRun', 'Install', 'SkipBuild', 'FetchDevSecrets', 'Strict', 'DbHost', 'DbPort', 'DbUser', 'Environment')) {
    if ($PSBoundParameters.ContainsKey($k)) { $pass[$k] = $PSBoundParameters[$k] }
}
$results = @()
foreach ($n in $names) {
    $results += Invoke-FacePalStep -DryRun:$DryRun -Suite prepare -Name $n -Run { Invoke-FacePalPrepare -Name $n @pass }
}
exit (Write-FacePalSummary -Results $results -Title 'prepare')
