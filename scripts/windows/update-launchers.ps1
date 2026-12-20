<#
.SYNOPSIS
Writes the .bat launcher next to every script in scripts\windows, from the script's synopsis.

.DESCRIPTION
Each launcher runs its script with PowerShell 7 when installed, else Windows PowerShell, passes
its arguments on, keeps the exit code, and pauses when double-clicked (ADR-0064). Run this after
adding a script or changing a synopsis. -Check changes nothing and fails when a launcher is
missing, out of date, or has no script.

.EXAMPLE
.\update-launchers.ps1

.EXAMPLE
.\update-launchers.ps1 -Check
#>
[CmdletBinding()]
param(
    # Change nothing; exit 1 when a launcher differs from what it should be.
    [switch]$Check,
    # Show what would be written; change nothing.
    [switch]$DryRun
)
Import-Module (Join-Path $PSScriptRoot 'FacePal.psm1') -Force
$root = Get-FacePalRoot
$stale = 0
$plan = @(Get-FacePalLauncherPlan)
foreach ($item in $plan) {
    $rel = $item.Launcher.Substring($root.Length + 1)
    $current = $null
    if (Test-Path -LiteralPath $item.Launcher) { $current = [IO.File]::ReadAllText($item.Launcher) }
    if ($current -ceq $item.Text) { continue }
    if ($Check) {
        Write-FacePalLine fail "$rel is missing or out of date (run update-launchers.bat)"
        $stale++
    } elseif ($DryRun) {
        Write-FacePalLine plan "write $rel"
    } else {
        Write-FacePalText -Path $item.Launcher -Text $item.Text -Crlf
        Write-FacePalLine ok "wrote $rel"
    }
}
$scripts = @($plan | ForEach-Object { $_.Launcher })
foreach ($bat in @(Get-ChildItem -LiteralPath $PSScriptRoot -Filter '*.bat' -Recurse)) {
    if ($scripts -notcontains $bat.FullName) {
        Write-FacePalLine fail ("{0} has no script of the same name" -f $bat.FullName.Substring($root.Length + 1))
        $stale++
    }
}
if ($stale -gt 0) { exit 1 }
if ($Check) { Write-FacePalLine ok ("{0} launchers match their scripts" -f $plan.Count) }
exit 0
