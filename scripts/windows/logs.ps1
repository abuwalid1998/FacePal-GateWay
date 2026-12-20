<#
.SYNOPSIS
Shows the end of a FacePal server's log, and with -Follow keeps showing new lines.

.DESCRIPTION
Reads .local\logs\<server>.log (standard output) or, with -Errors, <server>.log.err.

.EXAMPLE
.\logs.ps1 -Name transaction-engine

.EXAMPLE
.\logs.ps1 -Name bank-sim -Tail 200 -Follow
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Name,
    # How many lines from the end.
    [int]$Tail = 100,
    # Keep showing new lines until Ctrl+C.
    [switch]$Follow,
    # The error output instead.
    [switch]$Errors
)
Import-Module (Join-Path $PSScriptRoot 'FacePal.psm1') -Force
Get-FacePalServer $Name | Out-Null
$log = Get-FacePalLogFile $Name
if ($Errors) { $log = "$log.err" }
if (-not (Test-Path -LiteralPath $log)) {
    Write-FacePalLine fail ("no log yet for {0}: start it with start-server.bat -Name {0}" -f $Name)
    exit 1
}
if ($Follow) { Get-Content -LiteralPath $log -Tail $Tail -Wait }
else { Get-Content -LiteralPath $log -Tail $Tail }
exit 0
