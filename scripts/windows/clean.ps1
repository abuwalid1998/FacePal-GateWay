<#
.SYNOPSIS
Removes what these scripts made in .local: settings, builds, Python environments, logs.

.DESCRIPTION
Removes .local\servers, .local\bin, .local\venv, .local\logs and .local\run. The throwaway
secrets in .local\secrets are kept unless -Secrets. -Gradle also runs gradlew clean. Refuses
while a server it started is still running (stop-server.bat -All first).

.EXAMPLE
.\clean.ps1 -DryRun

.EXAMPLE
.\clean.ps1 -Secrets -Gradle
#>
[CmdletBinding()]
param(
    # Also remove the throwaway secrets in .local\secrets.
    [switch]$Secrets,
    # Also run gradlew clean.
    [switch]$Gradle,
    # Show what would be removed; remove nothing.
    [switch]$DryRun
)
Import-Module (Join-Path $PSScriptRoot 'FacePal.psm1') -Force
$running = @(Get-FacePalServer | Where-Object { Get-FacePalRunningProcess $_.Name } | ForEach-Object { $_.Name })
if ($running.Count -gt 0) {
    Write-FacePalLine fail ('still running: {0}; stop them first: stop-server.bat -All' -f ($running -join ', '))
    exit 1
}
$local = Get-FacePalLocal
$parts = @('servers', 'bin', 'venv', 'logs', 'run')
if ($Secrets) { $parts += 'secrets' }
$present = @($parts | Where-Object { Test-Path -LiteralPath (Join-Path $local $_) })
if ($present.Count -eq 0) { Write-FacePalLine ok 'nothing to remove in .local' }
foreach ($p in $present) {
    $path = Join-Path $local $p
    if ($DryRun) { Write-FacePalLine plan "remove .local\$p"; continue }
    Remove-Item -LiteralPath $path -Recurse -Force
    Write-FacePalLine ok "removed .local\$p"
}
if (-not $Secrets -and (Test-Path -LiteralPath (Join-Path $local 'secrets'))) {
    Write-FacePalLine info 'kept .local\secrets (-Secrets removes it)'
}
if ($Gradle) {
    exit (Invoke-FacePalNative (Get-FacePalGradle) @('--console=plain', '-q', 'clean') -DryRun:$DryRun)
}
exit 0
