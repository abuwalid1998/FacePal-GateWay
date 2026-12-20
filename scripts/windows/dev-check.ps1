<#
.SYNOPSIS
Reports every service of the local stack as green or red.

.DESCRIPTION
The Windows form of "make dev-check" (platform/local/dev-check.sh): one-shot jobs must have
exited 0, long-running services must be healthy, and the endpoints below must answer. The exit
code is 1 when anything is red.

.EXAMPLE
.\dev-check.ps1
#>
[CmdletBinding()]
param()
Import-Module (Join-Path $PSScriptRoot 'FacePal.psm1') -Force
if (-not (Test-FacePalCommand docker)) {
    Write-FacePalLine fail 'docker is not installed: setup.bat -Group stack -Install'
    exit 2
}
$raw = (& docker compose -f (Get-FacePalComposeFile) ps -a --format json 2>$null) -join "`n"
if ($LASTEXITCODE -ne 0 -or -not $raw.Trim()) {
    Write-FacePalLine fail 'the stack is not running: dev-up.bat'
    exit 1
}
$red = 0
Write-FacePalLine step 'local stack'
foreach ($row in @(ConvertFrom-FacePalComposeStatus $raw)) {
    if ($row.Green) { Write-FacePalLine ok ('{0,-18} {1}' -f $row.Name, $row.Detail) }
    else { Write-FacePalLine fail ('{0,-18} {1}' -f $row.Name, $row.Detail); $red++ }
}
Write-FacePalLine step 'endpoints'
$probes = [ordered]@{
    'otel-collector'  = 'http://localhost:13133/'
    'tempo'           = 'http://localhost:3200/ready'
    'grafana'         = 'http://localhost:3000/api/health'
    'schema-registry' = 'http://localhost:8081/subjects'
    'bank-sim'        = 'http://localhost:8091/v1/accounts/PS35SBKA000000000000000000001'
    'iburaq-sim'      = 'http://localhost:8092/v1/reconciliation/2026-01-01'
    'risk-model'      = 'http://localhost:8101/v2/health/ready'
}
foreach ($name in $probes.Keys) {
    try {
        Invoke-WebRequest -Uri $probes[$name] -UseBasicParsing -TimeoutSec 3 | Out-Null
        Write-FacePalLine ok ('{0,-18} {1}' -f $name, $probes[$name])
    } catch {
        Write-FacePalLine fail ('{0,-18} {1} unreachable' -f $name, $probes[$name])
        $red++
    }
}
if ($red -gt 0) {
    Write-FacePalLine fail 'something is red: docker compose -f platform/local/docker-compose.yml logs <service>'
    exit 1
}
Write-FacePalLine ok 'all green'
exit 0
