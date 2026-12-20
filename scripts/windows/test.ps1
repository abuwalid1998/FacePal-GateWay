<#
.SYNOPSIS
Runs FacePal's tests on Windows, suite by suite, and prints one summary table.

.DESCRIPTION
The same checks as "make test", plus the larger suites on request. Suites:
  kotlin     Kotlin unit and slice tests (gradlew test); database and Vault tests find
             PostgreSQL and Vault through PG_BIN and VAULT_BIN, which this script sets
  go         Go unit tests (go test ./...); -Race adds the race detector (needs a C compiler)
  contracts  contract checks (go test ./contracts/...)
  policies   Rego policy tests (opa fmt, check and test, one services\*\policy folder each)
  python     runbooks, go-live, pilot, evidence and approval checks, generated files current
  node       the k6 phone library (node --test)
  scripts    these Windows scripts (tests\scripts)
  web        dashboard and checkout.js: types and unit tests; -Browser adds the Chromium tests
  reports    statements and reports: dbt on DuckDB against the expected results
  risk-ml    the risk model (pytest in ml\risk)
"default" is the make test set: kotlin, go, contracts, policies, python, node and scripts.
A check whose tool is missing is reported SKIP, never PASS. The exit code is 1 when any failed.
The end-to-end payment runs through WSL: e2e.bat.

.EXAMPLE
.\test.ps1
Runs the default suites.

.EXAMPLE
.\test.ps1 -Suite go,contracts

.EXAMPLE
.\test.ps1 -Suite kotlin -Project transaction-engine
Runs one Kotlin project's tests.
#>
[CmdletBinding()]
param(
    # Suites, comma-separated (see the description).
    [string[]]$Suite = @('default'),
    # Kotlin only: one project, for example transaction-engine or service-kit-data.
    [string]$Project,
    # Go only: the race detector (needs cgo and a C compiler on Windows).
    [switch]$Race,
    # Web only: also build and run the Chromium tests (needs Playwright's browser).
    [switch]$Browser,
    # Show the commands; run nothing.
    [switch]$DryRun
)
Import-Module (Join-Path $PSScriptRoot 'FacePal.psm1') -Force
if ($DryRun) { Write-FacePalLine info 'dry run: commands are shown, not run' }
$root = Get-FacePalRoot
$python = 'python'
$npm = 'npm'
if (Test-FacePalIsWindows) { $npm = 'npm.cmd' }

$order = @('kotlin', 'go', 'contracts', 'policies', 'python', 'node', 'scripts', 'web', 'reports', 'risk-ml')
$Suite = @(Split-FacePalList $Suite -Allowed (@('default', 'all') + $order) -Parameter Suite)
$chosen = @()
foreach ($s in $Suite) {
    if ($s -eq 'all') { $chosen += $order }
    elseif ($s -eq 'default') { $chosen += @('kotlin', 'go', 'contracts', 'policies', 'python', 'node', 'scripts') }
    else { $chosen += $s }
}
$chosen = @($order | Where-Object { $chosen -contains $_ })
Set-FacePalToolVariable

$gradleTask = 'test'
if ($Project) {
    if (Test-Path -LiteralPath (Join-Path $root "services\$Project")) { $gradleTask = ":services:${Project}:test" }
    elseif (Test-Path -LiteralPath (Join-Path $root "libs\$Project")) { $gradleTask = ":libs:${Project}:test" }
    else {
        Write-FacePalLine fail "no Kotlin project named $Project under services\ or libs\"
        exit 2
    }
}

$results = @()
foreach ($s in $chosen) {
    switch ($s) {
        'kotlin' {
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite kotlin -Name $gradleTask -Needs java -Run {
                Invoke-FacePalNative (Get-FacePalGradle) @('--console=plain', '-q', $gradleTask) -DryRun:$DryRun
            }
        }
        'go' {
            $goArgs = @('test')
            if ($Race) { $goArgs += '-race' }
            $goArgs += './...'
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite go -Name ('go ' + ($goArgs -join ' ')) -Needs go -Run {
                Invoke-FacePalNative go $goArgs -DryRun:$DryRun
            }
        }
        'contracts' {
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite contracts -Name 'go test ./contracts/...' -Needs go -Run {
                Invoke-FacePalNative go @('test', './contracts/...') -DryRun:$DryRun
            }
        }
        'policies' {
            foreach ($dir in @(Get-ChildItem -Path (Join-Path $root 'services\*\policy') -Directory -ErrorAction SilentlyContinue)) {
                $rel = 'services/{0}/policy' -f $dir.Parent.Name
                $results += Invoke-FacePalStep -DryRun:$DryRun -Suite policies -Name $rel -Needs opa -Run {
                    $opa = (Test-FacePalTool opa).Path
                    if (-not $DryRun) {
                        $unformatted = @(& $opa fmt -l $dir.FullName)
                        if ($unformatted.Count -gt 0) {
                            Write-FacePalLine fail ('Rego not formatted (opa fmt -w): ' + ($unformatted -join ', '))
                            return 1
                        }
                    }
                    Invoke-FacePalChain -DryRun:$DryRun @(
                        @{ File = $opa; Args = @('check', '--strict', $dir.FullName) }
                        @{ File = $opa; Args = @('test', $dir.FullName) }
                    )
                }
            }
            Write-FacePalLine info 'Kyverno policy tests run in CI and through WSL (e2e.bat -Target test-policies)'
        }
        'python' {
            foreach ($t in @('tests/runbooks', 'tests/golive', 'tests/pilot', 'tests/evidence tests/approvals')) {
                $paths = $t -split ' '
                $results += Invoke-FacePalStep -DryRun:$DryRun -Suite python -Name "pytest $t" -Needs python -Run {
                    Invoke-FacePalNative $python (@('-m', 'pytest', '-q') + $paths) -DryRun:$DryRun
                }
            }
            foreach ($check in @('scripts/config-maps.py', 'scripts/w-report.py')) {
                $results += Invoke-FacePalStep -DryRun:$DryRun -Suite python -Name "$check --check" -Needs python -Run {
                    Invoke-FacePalNative $python @($check, '--check') -DryRun:$DryRun
                }
            }
        }
        'node' {
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite node -Name 'node --test tests/load/lib' -Needs node -Run {
                Invoke-FacePalNative node @('--test', 'tests/load/lib/*.test.js') -DryRun:$DryRun
            }
        }
        'scripts' {
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite scripts -Name 'pytest tests/scripts' -Needs python -Run {
                Invoke-FacePalNative $python @('-m', 'pytest', '-q', 'tests/scripts') -DryRun:$DryRun
            }
        }
        'web' {
            $dash = Join-Path $root 'web\dashboard'
            $steps = @(
                @{ File = $npm; Args = @('ci', '--no-audit', '--no-fund'); Dir = $dash }
                @{ File = $npm; Args = @('run', 'typecheck'); Dir = $dash }
                @{ File = $npm; Args = @('test'); Dir = $dash }
            )
            if ($Browser) {
                $steps += @{ File = $npm; Args = @('run', 'build'); Dir = $dash }
                $steps += @{ File = $npm; Args = @('run', 'test:browser'); Dir = $dash }
            }
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite web -Name 'web/dashboard' -Needs node -Run { Invoke-FacePalChain $steps -DryRun:$DryRun }
            $co = Join-Path $root 'web\checkout'
            $steps2 = @(
                @{ File = $npm; Args = @('ci', '--no-audit', '--no-fund'); Dir = $co }
                @{ File = $npm; Args = @('run', 'typecheck'); Dir = $co }
                @{ File = $npm; Args = @('run', 'check'); Dir = $co }
                @{ File = $npm; Args = @('test'); Dir = $co }
            )
            if ($Browser) { $steps2 += @{ File = $npm; Args = @('run', 'test:browser'); Dir = $co } }
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite web -Name 'web/checkout' -Needs node -Run { Invoke-FacePalChain $steps2 -DryRun:$DryRun }
        }
        'reports' {
            # services\reconciliation\dbt\test.sh, step for step (ADR-0038, ADR-0039).
            $dbt = $env:DBT
            if (-not $dbt) { $dbt = 'dbt' }
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite reports -Name 'dbt on DuckDB' -Needs $dbt -Run {
                $dir = Join-Path $root 'services\reconciliation\dbt'
                $work = Join-Path ([IO.Path]::GetTempPath()) ('facepal-reports-' + [guid]::NewGuid().ToString('N'))
                $db = Join-Path $work 'reports-test.duckdb'
                $vars = "{as_of_date: '2026-12-12'}"
                $py = Join-Path (Split-Path (Get-Command $dbt).Source -Parent) (Get-FacePalExe 'python')
                if (-not (Test-Path -LiteralPath $py)) { $py = $python }
                $saved = @{ DBT_PROFILES_DIR = $env:DBT_PROFILES_DIR; DO_NOT_TRACK = $env:DO_NOT_TRACK; DBT_DUCKDB_PATH = $env:DBT_DUCKDB_PATH }
                if (-not $DryRun) { New-Item -ItemType Directory -Path $work -Force | Out-Null }
                $env:DBT_PROFILES_DIR = '.'
                $env:DO_NOT_TRACK = '1'
                $env:DBT_DUCKDB_PATH = $db
                try {
                    $code = Invoke-FacePalChain -DryRun:$DryRun @(
                        @{ File = $dbt; Args = @('seed', '--target', 'test', '--full-refresh', '-q'); Dir = $dir }
                        @{ File = $dbt; Args = @('run', '--target', 'test', '-q', '--vars', $vars); Dir = $dir }
                        @{ File = $dbt; Args = @('test', '--target', 'test', '--vars', $vars); Dir = $dir }
                        @{ File = $py; Args = @('check_served.py', $db); Dir = $dir }
                    )
                    if ($code -ne 0 -or $DryRun) { return $code }
                    # A real build must carry none of the test-only seeds and checks.
                    $target = $env:REAL_TARGET
                    if (-not $target) { $target = 'dev' }
                    Push-Location $dir
                    try {
                        $leaks = @(& $dbt ls --target $target --resource-type seed -q --output name)
                        $leaks += @(& $dbt ls --target $target --resource-type test -q --output name | Where-Object { $_ -match 'equals_expected' })
                    } finally { Pop-Location }
                    if ($leaks.Count -gt 0) {
                        Write-FacePalLine fail ('test-only seeds or checks in a real build: ' + ($leaks -join ', '))
                        return 1
                    }
                    return 0
                } finally {
                    foreach ($k in $saved.Keys) { [Environment]::SetEnvironmentVariable($k, $saved[$k], 'Process') }
                    if (Test-Path -LiteralPath $work) { Remove-Item -LiteralPath $work -Recurse -Force }
                }
            }
        }
        'risk-ml' {
            $results += Invoke-FacePalStep -DryRun:$DryRun -Suite risk-ml -Name 'pytest ml/risk' -Needs python -Run {
                Invoke-FacePalNative $python @('-m', 'pytest', '-q') -WorkingDirectory (Join-Path $root 'ml\risk') -DryRun:$DryRun
            }
        }
    }
}
exit (Write-FacePalSummary -Results $results -Title 'tests')
