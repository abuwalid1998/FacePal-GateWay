<#
.SYNOPSIS
Shows each FacePal server: prepared or not, running or not, and whether it says it is ready.

.DESCRIPTION
One row per server from servers.psd1. Prepared: its settings are in .local\servers. Pid: the
process start-server started. Health: its readiness endpoint (Kotlin services on their
management port, Go services /readyz, simulators /healthz).

.EXAMPLE
.\status.ps1

.EXAMPLE
.\status.ps1 -Name transaction-engine,bank-sim
#>
[CmdletBinding()]
param(
    # Only these servers.
    [string[]]$Name
)
Import-Module (Join-Path $PSScriptRoot 'FacePal.psm1') -Force
$Name = @(Split-FacePalList $Name -Parameter Name)
foreach ($n in $Name) { Get-FacePalServer $n | Out-Null }
Get-FacePalServerStatus -Names $Name | Format-Table -AutoSize | Out-String -Width 200 | Out-Host
exit 0
