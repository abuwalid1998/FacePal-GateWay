<#
.SYNOPSIS
Builds FacePal's servers on Windows: one, several, or all of them.

.DESCRIPTION
Builds each server the way its kind needs (servers.psd1): Kotlin services with gradlew bootJar,
Go services and simulators with go build into .local\bin, the risk model's Python environment
in .local\venv, and the dashboard with npm. prepare-<server>.bat builds too; this only builds.

.EXAMPLE
.\build.ps1
Builds every server.

.EXAMPLE
.\build.ps1 -Name transaction-engine,bank-sim
#>
[CmdletBinding()]
param(
    # The servers to build (default: all). Names as in servers.psd1.
    [string[]]$Name,
    # Show the commands; run nothing.
    [switch]$DryRun
)
Import-Module (Join-Path $PSScriptRoot 'FacePal.psm1') -Force
if ($DryRun) { Write-FacePalLine info 'dry run: commands are shown, not run' }
$servers = @(Get-FacePalServer)
$Name = @(Split-FacePalList $Name -Parameter Name)
if ($Name.Count -gt 0) { $servers = @($Name | ForEach-Object { Get-FacePalServer $_ }) }
$results = @()
foreach ($s in $servers) {
    $needs = @($s.Tools | Select-Object -First 1)
    $server = $s
    $results += Invoke-FacePalStep -DryRun:$DryRun -Suite build -Name $s.Name -Needs $needs -Run { Invoke-FacePalBuild -Server $server -DryRun:$DryRun }
}
exit (Write-FacePalSummary -Results $results -Title 'build')
