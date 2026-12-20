<#
.SYNOPSIS
Checks (and with -Install, installs) the tools FacePal needs on this Windows machine.

.DESCRIPTION
Checks each tool group from tools.psd1 against its minimum version and says how to get what is
missing. -Install installs the missing tools with winget; nothing is installed without it.
Also makes the git-ignored .local folder and warns about git settings that break the bash
scripts run through WSL. Groups:
  core   git, JDK 21, Go, Python       (build and test the services)
  web    Node.js 22                    (dashboard, checkout.js, the k6 phone library)
  stack  Docker Desktop                (the local stack: dev-up.bat)
  data   PostgreSQL, Vault, OPA        (database and Vault tests, Rego policies)
  hsm    OpenSSL, SoftHSM2             (the connector and transaction engine's HSM tests)
  e2e    WSL                           (the end-to-end run and other bash-only checks)

.EXAMPLE
.\setup.ps1
Checks the core, web, stack and data groups.

.EXAMPLE
.\setup.ps1 -Group all -Install
Installs everything missing that winget has.
#>
[CmdletBinding()]
param(
    # Tool groups, comma-separated: all, core, web, stack, data, hsm, e2e.
    [string[]]$Group = @('core', 'web', 'stack', 'data'),
    # Install missing tools with winget.
    [switch]$Install,
    # Show what would be installed; change nothing.
    [switch]$DryRun
)
Import-Module (Join-Path $PSScriptRoot 'FacePal.psm1') -Force
$Group = @(Split-FacePalList $Group -Allowed @('all', 'core', 'web', 'stack', 'data', 'hsm', 'e2e') -Parameter Group)

$profiles = (Get-FacePalToolCatalogue).Profiles
$groups = $Group
if ($Group -contains 'all') { $groups = @('core', 'web', 'stack', 'data', 'hsm', 'e2e') }
if (-not (Test-FacePalIsWindows)) { Write-FacePalLine warn 'not Windows: winget and WSL checks will not apply here' }

$missing = 0
foreach ($g in $groups) {
    Write-FacePalLine step "tools: $g"
    $missing += Test-FacePalToolSet -Names $profiles[$g] -Install:$Install -DryRun:$DryRun
}

Write-FacePalLine step 'this checkout'
$local = Get-FacePalLocal
if (-not (Test-Path -LiteralPath $local)) {
    if ($DryRun) { Write-FacePalLine plan 'make .local (git-ignored: settings, secrets, builds, logs)' }
    else {
        New-Item -ItemType Directory -Path $local -Force | Out-Null
        Write-FacePalLine ok 'made .local (git-ignored: settings, secrets, builds, logs)'
    }
} else {
    Write-FacePalLine ok '.local exists'
}
if (Test-FacePalCommand 'git') {
    $autocrlf = (& git -C (Get-FacePalRoot) config --get core.autocrlf)
    if ($autocrlf -eq 'true') {
        Write-FacePalLine info 'core.autocrlf is true: .gitattributes keeps .sh files LF, so WSL can still run them'
    }
}

if ($missing -gt 0) {
    Write-FacePalLine fail "$missing tool(s) missing; the checks that need them are skipped by test.bat"
    exit 1
}
Write-FacePalLine ok 'every tool is installed; next: dev-up.bat, then prepare\prepare-all.bat'
exit 0
