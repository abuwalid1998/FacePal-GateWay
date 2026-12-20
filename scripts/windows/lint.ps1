<#
.SYNOPSIS
Runs FacePal's formatters and static checks on Windows and prints one summary table.

.DESCRIPTION
The same checks as "make lint", plus these scripts' own. Suites:
  kotlin      ktlint (gradlew ktlintCheck; -Fix runs ktlintFormat)
  go          gofmt (-Fix rewrites the files) and go vet
  contracts   Spectral on the OpenAPI contracts (npx, needs Node.js)
  policies    opa fmt on every services\*\policy folder (-Fix rewrites them)
  powershell  PSScriptAnalyzer on scripts\windows with its settings file (Install-Module PSScriptAnalyzer)
  launchers   every .bat launcher matches its script (-Fix rewrites them)
A check whose tool is missing is reported SKIP. The exit code is 1 when any failed.

.EXAMPLE
.\lint.ps1

.EXAMPLE
.\lint.ps1 -Suite go,kotlin -Fix
Formats the Go and Kotlin code.
#>
[CmdletBinding()]
param(
    # Suites, comma-separated (see the description).
    [string[]]$Suite = @('all'),
    # Apply the formatters instead of only checking.
    [switch]$Fix,
    # Show the commands; run nothing.
    [switch]$DryRun
)
Import-Module (Join-Path $PSScriptRoot 'FacePal.psm1') -Force
if ($DryRun) { Write-FacePalLine info 'dry run: commands are shown, not run' }
$root = Get-FacePalRoot
$order = @('kotlin', 'go', 'contracts', 'policies', 'powershell', 'launchers')
$Suite = @(Split-FacePalList $Suite -Allowed (@('all') + $order) -Parameter Suite)
$chosen = $Suite
if ($Suite -contains 'all') { $chosen = $order }
$chosen = @($order | Where-Object { $chosen -contains $_ })
$npx = 'npx'
if (Test-FacePalIsWindows) { $npx = 'npx.cmd' }

$results = @()
foreach ($s in $chosen) {
    switch ($s) {
        'kotlin' {
            $task = 'ktlintCheck'
            if ($Fix) { $task = 'ktlintFormat' }
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite kotlin -Name $task -Needs java -Run {
                Invoke-FacePalNative (Get-FacePalGradle) @('--console=plain', '-q', $task) -DryRun:$DryRun
            }
        }
        'go' {
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite go -Name 'gofmt' -Needs go -Run {
                if ($DryRun) { return (Invoke-FacePalNative gofmt @('-l', '.') -DryRun) }
                $files = @(git -C $root ls-files '*.go')
                if ($Fix) { return (Invoke-FacePalNative gofmt (@('-w') + $files)) }
                Push-Location $root
                try { $bad = @(& gofmt -l @files) } finally { Pop-Location }
                if ($bad.Count -gt 0) {
                    Write-FacePalLine fail ('gofmt needed (lint.bat -Suite go -Fix): ' + ($bad -join ', '))
                    return 1
                }
                return 0
            }
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite go -Name 'go vet ./...' -Needs go -Run {
                Invoke-FacePalNative go @('vet', './...') -DryRun:$DryRun
            }
        }
        'contracts' {
            # scripts/contracts.sh lint, with the file list spelt out (cmd does not expand *).
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite contracts -Name 'spectral' -Needs node -Run {
                $specs = @()
                foreach ($d in @('contracts\openapi', 'contracts\connector', 'contracts\pci')) {
                    $specs += @(Get-ChildItem -Path (Join-Path $root $d) -Filter '*.yaml' | Sort-Object Name |
                        ForEach-Object { ($d -replace '\\', '/') + '/' + $_.Name })
                }
                Invoke-FacePalNative $npx (@('--yes', '@stoplight/spectral-cli@6.14.2', 'lint', '--fail-severity=warn',
                        '--ruleset', 'contracts/.spectral.yaml') + $specs) -DryRun:$DryRun
            }
        }
        'policies' {
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite policies -Name 'opa fmt' -Needs opa -Run {
                $opa = (Test-FacePalTool opa).Path
                $dirs = @(Get-ChildItem -Path (Join-Path $root 'services\*\policy') -Directory | ForEach-Object { $_.FullName })
                if ($Fix -or $DryRun) { return (Invoke-FacePalNative $opa (@('fmt', '-w') + $dirs) -DryRun:$DryRun) }
                $bad = @(& $opa fmt -l @dirs)
                if ($bad.Count -gt 0) {
                    Write-FacePalLine fail ('Rego not formatted (lint.bat -Suite policies -Fix): ' + ($bad -join ', '))
                    return 1
                }
                return 0
            }
        }
        'powershell' {
            $module = $env:PSSA_MODULE
            if (-not $module) {
                $found = Get-Module -ListAvailable PSScriptAnalyzer | Select-Object -First 1
                if ($found) { $module = $found.Path }
            }
            if (-not $module) {
                Write-FacePalLine warn 'powershell: skipped: PSScriptAnalyzer is not installed (Install-Module PSScriptAnalyzer -Scope CurrentUser)'
                $results += [pscustomobject]@{ Suite = 'powershell'; Step = 'PSScriptAnalyzer'; Result = 'SKIP'; Seconds = 0; Note = 'PSScriptAnalyzer not installed' }
                continue
            }
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite powershell -Name 'PSScriptAnalyzer' -Run {
                if ($DryRun) {
                    Write-FacePalLine plan 'Invoke-ScriptAnalyzer -Path scripts\windows -Recurse -Settings scripts\windows\PSScriptAnalyzerSettings.psd1'
                    return 0
                }
                Import-Module $module -Force
                $found = @(Invoke-ScriptAnalyzer -Path $PSScriptRoot -Recurse -Settings (Join-Path $PSScriptRoot 'PSScriptAnalyzerSettings.psd1'))
                if ($found.Count -gt 0) {
                    $found | Format-Table RuleName, Severity, ScriptName, Line, Message -AutoSize -Wrap | Out-Host
                    return 1
                }
                return 0
            }
        }
        'launchers' {
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite launchers -Name 'update-launchers' -Run {
                $launcherArgs = @{ Check = (-not $Fix); DryRun = $DryRun }
                & (Join-Path $PSScriptRoot 'update-launchers.ps1') @launcherArgs
                $LASTEXITCODE
            }
        }
    }
}
exit (Write-FacePalSummary -Results $results -Title 'lint')
