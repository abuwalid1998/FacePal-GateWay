<#
.SYNOPSIS
Prepares this machine to run the card token service (PCI segment): token-service.

.DESCRIPTION
Checks the tools token-service needs and the services it talks to, creates its database, makes its
throwaway secrets in .local\secrets, writes its settings to .local\servers\token-service (env.ps1 and
env.cmd) and builds it (services/token-service). Settings and ports come from servers.psd1 (ADR-0064).
Local and sandbox machines only: production is refused.

.EXAMPLE
.\prepare-token-service.ps1 -DryRun
Shows every step and changes nothing.

.EXAMPLE
.\prepare-token-service.ps1 -Install -FetchDevSecrets
Installs missing tools with winget and copies the local stack's Vault token and HSM PIN.
#>
[CmdletBinding()]
param(
    # Show the steps; change nothing.
    [switch]$DryRun,
    # Install missing tools with winget.
    [switch]$Install,
    # Do not build; only check and write settings.
    [switch]$SkipBuild,
    # Copy the local stack's Vault token and HSM PIN instead of making new ones.
    [switch]$FetchDevSecrets,
    # Fail when a service it needs does not answer, instead of warning.
    [switch]$Strict,
    [string]$DbHost = '127.0.0.1',
    [int]$DbPort = 5433,
    [string]$DbUser = 'yugabyte',
    [ValidateSet('local', 'sandbox', 'production')][string]$Environment = 'local'
)
Import-Module (Join-Path $PSScriptRoot '..\FacePal.psm1') -Force
exit (Invoke-FacePalPrepare -Name 'token-service' @PSBoundParameters)
