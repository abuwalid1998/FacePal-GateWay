<#
.SYNOPSIS
Starts prepared FacePal servers in the background, with their settings from .local\servers.

.DESCRIPTION
Each server runs as its own process with the settings prepare-<server>.bat wrote, logging to
.local\logs\<server>.log; its process id is kept in .local\run. -All starts every runnable
server: simulators first, then the risk model, the Go services and the Kotlin services.
-WaitSeconds waits until each says it is ready before starting the next. A server whose port is
in use already (the local stack runs bank-sim, iburaq-sim and risk-model) is left alone.

.EXAMPLE
.\start-server.ps1 -Name bank-sim,transaction-engine

.EXAMPLE
.\start-server.ps1 -All -WaitSeconds 90
#>
[CmdletBinding()]
param(
    # The servers to start. Names as in servers.psd1.
    [string[]]$Name,
    # Start every runnable server.
    [switch]$All,
    # Wait up to this many seconds for each server to be ready (0: do not wait).
    [int]$WaitSeconds = 0,
    # Show the commands; start nothing.
    [switch]$DryRun
)
Import-Module (Join-Path $PSScriptRoot 'FacePal.psm1') -Force
$Name = @(Split-FacePalList $Name -Parameter Name)
$names = $Name
if ($All) { $names = Get-FacePalStartOrder }
if ($Name.Count -eq 0 -and -not $All) {
    Write-FacePalLine fail 'say which: -Name <server>[,<server>] or -All'
    exit 2
}
$failed = 0
foreach ($n in $names) {
    $server = Get-FacePalServer $n
    $code = Start-FacePalServer -Name $n -DryRun:$DryRun
    if ($code -ne 0) { $failed++; continue }
    if ($WaitSeconds -gt 0 -and -not $DryRun -and (Get-FacePalRunningProcess $n)) {
        if (Wait-FacePalServer -Server $server -Seconds $WaitSeconds) {
            Write-FacePalLine ok "$n is ready"
        } else {
            Write-FacePalLine fail ("{0} is not ready after {1}s: logs.bat -Name {0}" -f $n, $WaitSeconds)
            $failed++
        }
    }
}
if ($failed -gt 0) { exit 1 }
exit 0
