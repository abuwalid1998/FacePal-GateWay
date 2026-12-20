<#
.SYNOPSIS
Starts the local stack (databases, Kafka, Vault, simulators) with Docker and loads seed data.

.DESCRIPTION
The Windows form of "make dev": docker compose up on platform\local\docker-compose.yml, the
seed job, then dev-check. Needs Docker Desktop running. The stack's Vault token and HSM PIN
stay inside it; prepare-<server>.bat -FetchDevSecrets copies them into .local\secrets.

.EXAMPLE
.\dev-up.ps1

.EXAMPLE
.\dev-up.ps1 -NoBuild -NoSeed
Starts the stack from the images already built, without loading seed data again.
#>
[CmdletBinding()]
param(
    # Use the images already built.
    [switch]$NoBuild,
    # Do not run the seed job.
    [switch]$NoSeed,
    # Show the commands; run nothing.
    [switch]$DryRun
)
Import-Module (Join-Path $PSScriptRoot 'FacePal.psm1') -Force
if (-not (Test-FacePalCommand docker)) {
    Write-FacePalLine fail 'docker is not installed: setup.bat -Group stack -Install'
    exit 2
}
$compose = Get-FacePalComposeFile
$up = @('compose', '-f', $compose, 'up', '-d')
if (-not $NoBuild) { $up += '--build' }
$steps = @(@{ File = 'docker'; Args = $up })
if (-not $NoSeed) { $steps += @{ File = 'docker'; Args = @('compose', '-f', $compose, 'run', '--rm', 'seed') } }
$code = Invoke-FacePalChain $steps -DryRun:$DryRun
if ($code -ne 0) {
    Write-FacePalLine fail "the stack did not start (exit $code); is Docker Desktop running?"
    exit $code
}
if ($DryRun) {
    Write-FacePalLine plan 'dev-check.ps1'
    exit 0
}
& (Join-Path $PSScriptRoot 'dev-check.ps1')
exit $LASTEXITCODE
