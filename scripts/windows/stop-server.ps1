<#
.SYNOPSIS
Stops FacePal servers that start-server started.

.DESCRIPTION
Stops each server by the process id in .local\run. -All stops every one, in the reverse of the
order start-server -All starts them.

.EXAMPLE
.\stop-server.ps1 -Name transaction-engine

.EXAMPLE
.\stop-server.ps1 -All
#>
[CmdletBinding()]
param(
    # The servers to stop. Names as in servers.psd1.
    [string[]]$Name,
    # Stop every server.
    [switch]$All,
    # Show what would be stopped; stop nothing.
    [switch]$DryRun
)
Import-Module (Join-Path $PSScriptRoot 'FacePal.psm1') -Force
$Name = @(Split-FacePalList $Name -Parameter Name)
if ($Name.Count -eq 0 -and -not $All) {
    Write-FacePalLine fail 'say which: -Name <server>[,<server>] or -All'
    exit 2
}
$names = $Name
if ($All) {
    $names = @(Get-FacePalStartOrder)
    [array]::Reverse($names)
}
foreach ($n in $names) {
    Get-FacePalServer $n | Out-Null
    Stop-FacePalServer -Name $n -DryRun:$DryRun | Out-Null
}
exit 0
