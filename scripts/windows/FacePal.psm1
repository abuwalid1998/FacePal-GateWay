# FacePal's Windows scripts: the shared functions (ADR-0064).
#
# Every script in scripts\windows imports this module. It reads tools.psd1 and servers.psd1, and
# keeps everything it makes in the git-ignored .local folder at the repository root:
#   .local\servers\<server>\env.ps1, env.cmd   the server's local settings
#   .local\secrets\                             throwaway secrets, never printed
#   .local\bin\, .local\venv\                   built programs and Python environments
#   .local\run\<server>.pid, .local\logs\       running servers and their logs
#
# Plain ASCII, and Windows PowerShell 5.1 syntax, so both 5.1 and PowerShell 7 load it.

Set-StrictMode -Version 2.0

$script:Root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$script:Local = Join-Path $script:Root '.local'

function Get-FacePalRoot { $script:Root }
function Get-FacePalLocal { $script:Local }

function Test-FacePalIsWindows {
    if ($PSVersionTable.PSEdition -eq 'Desktop') { return $true }
    return [bool]$IsWindows
}

function Get-FacePalExe {
    param([Parameter(Mandatory)][string]$Name)
    if (Test-FacePalIsWindows) { return "$Name.exe" }
    return $Name
}

function Write-FacePalLine {
    param(
        [ValidateSet('step', 'ok', 'warn', 'fail', 'plan', 'run', 'info')][string]$Level = 'info',
        [Parameter(Mandatory)][string]$Text
    )
    $tags = @{ step = '==>'; ok = '[ OK ]'; warn = '[WARN]'; fail = '[FAIL]'; plan = '[PLAN]'; run = '[ RUN]'; info = '      ' }
    $colors = @{ step = 'Cyan'; ok = 'Green'; warn = 'Yellow'; fail = 'Red'; plan = 'Magenta'; run = 'Gray'; info = 'Gray' }
    Write-Host ('{0} {1}' -f $tags[$Level], $Text) -ForegroundColor $colors[$Level]
}

function Assert-FacePalEnvironment {
    # Production is changed by a person following docs/golive/checklist.md, never by a script.
    param([string]$Environment = 'local')
    if ($Environment -eq 'production') {
        Write-FacePalLine fail 'production is changed by a person (docs/golive/checklist.md), never by these scripts; refusing'
        return $false
    }
    return $true
}

function Split-FacePalList {
    # A .bat launcher runs its script with -File, which passes "a,b" as one string, not a list:
    # split it, and check each value against the allowed ones (instead of ValidateSet).
    param([string[]]$Value = @(), [string[]]$Allowed = @(), [string]$Parameter = 'value')
    $out = @($Value | Where-Object { $_ } | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    foreach ($v in $out) {
        if ($Allowed.Count -gt 0 -and $Allowed -notcontains $v) {
            throw ("-{0}: '{1}' is not one of: {2}" -f $Parameter, $v, ($Allowed -join ', '))
        }
    }
    return $out
}

# ---- catalogues ---------------------------------------------------------------------------------

function Import-FacePalDataFile {
    # Reads a .psd1 data file the way Import-PowerShellDataFile does (constants only, nothing runs),
    # without that cmdlet: Windows PowerShell 5.1 does not find it when started from PowerShell 7.
    param([Parameter(Mandatory)][string]$Path)
    $tokens = $null
    $errors = $null
    $ast = [System.Management.Automation.Language.Parser]::ParseFile($Path, [ref]$tokens, [ref]$errors)
    if ($errors.Count -gt 0) { throw ("{0}: {1}" -f $Path, $errors[0].Message) }
    $table = $ast.Find({ param($a) $a -is [System.Management.Automation.Language.HashtableAst] }, $false)
    if (-not $table) { throw "$Path holds no data" }
    return $table.SafeGetValue()
}

function Get-FacePalToolCatalogue { Import-FacePalDataFile (Join-Path $PSScriptRoot 'tools.psd1') }
function Get-FacePalServerCatalogue { Import-FacePalDataFile (Join-Path $PSScriptRoot 'servers.psd1') }

function Get-FacePalServer {
    param([string]$Name)
    $all = @((Get-FacePalServerCatalogue).Servers)
    if (-not $Name) { return $all }
    $found = @($all | Where-Object { $_.Name -eq $Name })
    if ($found.Count -eq 0) {
        throw ("no server named '{0}'; known: {1}" -f $Name, (($all | ForEach-Object { $_.Name }) -join ', '))
    }
    return $found[0]
}

# ---- tools --------------------------------------------------------------------------------------

function ConvertTo-FacePalVersion {
    param([string]$Text)
    if (-not $Text) { return $null }
    $parts = @($Text.Split('.') | Where-Object { $_ -match '^\d+$' } | Select-Object -First 4)
    while ($parts.Count -lt 2) { $parts += '0' }
    return [version]($parts -join '.')
}

function Find-FacePalProgram {
    param([Parameter(Mandatory)][hashtable]$Tool)
    $exe = Get-FacePalExe $Tool.Command
    if ($Tool.EnvOverride) {
        $override = [Environment]::GetEnvironmentVariable($Tool.EnvOverride)
        if ($override) {
            if (Test-Path -LiteralPath $override -PathType Container) { $override = Join-Path $override $exe }
            if (Test-Path -LiteralPath $override -PathType Leaf) { return $override }
        }
    }
    $cmd = Get-Command $Tool.Command -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($cmd) { return $cmd.Source }
    if ($Tool.Name -eq 'psql' -and $env:ProgramFiles) {
        $pg = Get-ChildItem (Join-Path $env:ProgramFiles 'PostgreSQL') -Directory -ErrorAction SilentlyContinue |
            Sort-Object { ConvertTo-FacePalVersion $_.Name } -Descending |
            ForEach-Object { Join-Path (Join-Path $_.FullName 'bin') $exe } |
            Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
        if ($pg) { return $pg }
    }
    return $null
}

function Test-FacePalTool {
    # One tool: found, its version, and whether it is new enough. Never installs anything.
    param([Parameter(Mandatory)][string]$Name)
    $tool = @((Get-FacePalToolCatalogue).Tools | Where-Object { $_.Name -eq $Name })
    if ($tool.Count -eq 0) { throw "no tool named '$Name' in tools.psd1" }
    $tool = $tool[0]
    $path = Find-FacePalProgram $tool
    $version = $null
    if ($path) {
        try {
            $out = (& $path @($tool.VersionArgs) 2>&1 | Out-String)
            if ($out -match $tool.VersionPattern) { $version = $Matches[1] }
        } catch {
            $version = $null
        }
    }
    $ok = [bool]$path
    if ($ok -and $tool.Minimum) {
        $have = ConvertTo-FacePalVersion $version
        $ok = ($null -ne $have) -and ($have -ge (ConvertTo-FacePalVersion $tool.Minimum))
    }
    [pscustomobject]@{
        Name = $tool.Name; Found = [bool]$path; Path = $path; Version = $version; Minimum = $tool.Minimum
        Ok = $ok; Winget = $tool.Winget; Hint = $tool.Hint
    }
}

function Install-FacePalTool {
    # Installs with winget, only when asked (-Install) and only on Windows.
    param([Parameter(Mandatory)]$Result, [switch]$DryRun)
    if (-not $Result.Winget) {
        Write-FacePalLine warn ("{0}: no winget package; {1}" -f $Result.Name, $Result.Hint)
        return $false
    }
    $wingetArgs = @('install', '--exact', '--id', $Result.Winget, '--accept-source-agreements', '--accept-package-agreements')
    if ($DryRun) {
        Write-FacePalLine plan ('winget ' + ($wingetArgs -join ' '))
        return $true
    }
    if (-not (Test-FacePalIsWindows) -or -not (Get-Command winget -ErrorAction SilentlyContinue)) {
        Write-FacePalLine warn ("{0}: winget is not available here; {1}" -f $Result.Name, $Result.Hint)
        return $false
    }
    Write-FacePalLine run ('winget ' + ($wingetArgs -join ' '))
    & winget @wingetArgs | Out-Host
    return ($LASTEXITCODE -eq 0)
}

function Test-FacePalToolSet {
    # Checks a list of tools, installs the missing ones when asked; returns how many are still missing.
    param([string[]]$Names, [switch]$Install, [switch]$DryRun)
    $missing = 0
    foreach ($name in $Names) {
        $r = Test-FacePalTool $name
        if ($r.Ok) {
            Write-FacePalLine ok ("{0} {1} ({2})" -f $r.Name, $r.Version, $r.Path)
            continue
        }
        if ($r.Found) {
            Write-FacePalLine fail ("{0} {1} is older than {2}" -f $r.Name, $r.Version, $r.Minimum)
        } else {
            Write-FacePalLine fail ("{0} not found" -f $r.Name)
        }
        if ($Install) {
            if (Install-FacePalTool $r -DryRun:$DryRun) { continue }
        } elseif ($r.Winget) {
            Write-FacePalLine info ("install: winget install --exact --id {0}   (or run with -Install)" -f $r.Winget)
        } else {
            Write-FacePalLine info ("install: {0}" -f $r.Hint)
        }
        $missing++
    }
    return $missing
}

function Set-FacePalToolVariable {
    # The tests find vault, opa and PostgreSQL through VAULT_BIN, OPA_BIN and PG_BIN (LocalVault,
    # LocalPostgres, tests/e2e/run.sh); set them for this session when the tools are installed.
    foreach ($pair in @(@('vault', 'VAULT_BIN', $false), @('opa', 'OPA_BIN', $false), @('psql', 'PG_BIN', $true))) {
        if ([Environment]::GetEnvironmentVariable($pair[1])) { continue }
        $r = Test-FacePalTool $pair[0]
        if (-not $r.Found) { continue }
        $value = $r.Path
        if ($pair[2]) { $value = Split-Path $r.Path -Parent }
        [Environment]::SetEnvironmentVariable($pair[1], $value, 'Process')
    }
}

# ---- network ------------------------------------------------------------------------------------

function Test-FacePalPort {
    param([string]$HostName = '127.0.0.1', [Parameter(Mandatory)][int]$Port, [int]$TimeoutMs = 800)
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $task = $client.ConnectAsync($HostName, $Port)
        return ($task.Wait($TimeoutMs) -and $client.Connected)
    } catch {
        return $false
    } finally {
        $client.Dispose()
    }
}

function Get-FacePalNeed {
    # The ports of the services a server can depend on, as the local stack (dev-up) publishes them.
    param([Parameter(Mandatory)][string]$Name, [string]$DbHost = '127.0.0.1', [int]$DbPort = 5433)
    switch ($Name) {
        'postgres' { return @{ Host = $DbHost; Port = $DbPort; Hint = 'dev-up.bat (YugabyteDB on 5433), or PostgreSQL with -DbPort 5432' } }
        'redis' { return @{ Host = '127.0.0.1'; Port = 6379; Hint = 'dev-up.bat' } }
        'vault' { return @{ Host = '127.0.0.1'; Port = 8200; Hint = 'dev-up.bat, then -FetchDevSecrets' } }
        'opa' { return @{ Host = '127.0.0.1'; Port = 8181; Hint = 'opa run --server --addr 127.0.0.1:8181 services/dashboard-bff/policy' } }
        'kafka' { return @{ Host = '127.0.0.1'; Port = 9092; Hint = 'dev-up.bat' } }
        default { throw "unknown need '$Name'" }
    }
}

# ---- files and secrets --------------------------------------------------------------------------

function Write-FacePalText {
    # UTF-8 without a byte order mark (Go and Java JSON readers refuse one), optional CRLF.
    param([Parameter(Mandatory)][string]$Path, [Parameter(Mandatory)][AllowEmptyString()][string]$Text, [switch]$Crlf)
    $dir = Split-Path $Path -Parent
    if (-not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
    $body = $Text -replace "`r`n", "`n"
    if ($Crlf) { $body = $body -replace "`n", "`r`n" }
    [System.IO.File]::WriteAllText($Path, $body, (New-Object System.Text.UTF8Encoding($false)))
}

function Protect-FacePalFile {
    # Only the current user may read a secret file.
    param([Parameter(Mandatory)][string]$Path)
    if (Test-FacePalIsWindows) {
        & icacls $Path /inheritance:r /grant:r ("{0}:(R,W)" -f $env:USERNAME) | Out-Null
    } else {
        & chmod 600 $Path
    }
}

function New-FacePalSecretFile {
    # A throwaway secret, made once; its value is never printed or logged.
    param([Parameter(Mandatory)][string]$Name, [switch]$DryRun)
    $path = Join-Path (Join-Path $script:Local 'secrets') $Name
    if (Test-Path -LiteralPath $path) {
        Write-FacePalLine ok "secret $Name exists (.local\secrets)"
        return
    }
    if ($DryRun) {
        Write-FacePalLine plan "make secret $Name in .local\secrets (24 random bytes, hex)"
        return
    }
    $bytes = New-Object byte[] 24
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    Write-FacePalText -Path $path -Text ((($bytes | ForEach-Object { $_.ToString('x2') }) -join ''))
    Protect-FacePalFile $path
    Write-FacePalLine ok "secret $Name made (.local\secrets)"
}

function Copy-FacePalDevSecret {
    # The local stack's own throwaway secrets (platform/local/secrets/dev-secrets.sh), copied from
    # its dev-secrets volume through the vault container, which mounts it read-only.
    param([Parameter(Mandatory)][string]$Name, [switch]$DryRun)
    $path = Join-Path (Join-Path $script:Local 'secrets') $Name
    $compose = Join-Path $script:Root 'platform\local\docker-compose.yml'
    if ($DryRun) {
        Write-FacePalLine plan "copy $Name from the local stack (docker compose exec vault) to .local\secrets"
        return $true
    }
    $value = (& docker compose -f $compose exec -T vault cat "/run/facepal/$Name" 2>$null | Out-String).Trim()
    if ($LASTEXITCODE -ne 0 -or -not $value) {
        Write-FacePalLine warn "could not copy $Name from the local stack (is it running? dev-up.bat)"
        return $false
    }
    Write-FacePalText -Path $path -Text $value
    Protect-FacePalFile $path
    Write-FacePalLine ok "secret $Name copied from the local stack (.local\secrets)"
    return $true
}

# ---- settings -----------------------------------------------------------------------------------

function ConvertTo-FacePalPath { param([string]$Path) ($Path -replace '\\', '/') }

function Resolve-FacePalTemplate {
    # Fills {{root}}, {{local}}, {{secrets}}, {{server}}, {{jdbc}}, {{pgurl}}, {{dbuser}},
    # {{softhsm_lib}} and {{url:<server>}}. Paths use forward slashes, which Java and Go take on Windows.
    param(
        [Parameter(Mandatory)][AllowEmptyString()][string]$Text,
        [Parameter(Mandatory)][hashtable]$Server,
        [string]$DbHost = '127.0.0.1', [int]$DbPort = 5433, [string]$DbUser = 'yugabyte'
    )
    $local = ConvertTo-FacePalPath $script:Local
    $softhsm = $env:SOFTHSM_LIB
    if (-not $softhsm) { $softhsm = 'C:/SoftHSM2/lib/softhsm2-x64.dll' }
    $values = @{
        root = ConvertTo-FacePalPath $script:Root
        local = $local
        secrets = "$local/secrets"
        server = "$local/servers/$($Server.Name)"
        jdbc = "jdbc:postgresql://${DbHost}:${DbPort}/$($Server.Database)"
        pgurl = "postgres://${DbHost}:${DbPort}/$($Server.Database)?sslmode=disable"
        dbuser = $DbUser
        softhsm_lib = ConvertTo-FacePalPath $softhsm
    }
    $out = $Text
    foreach ($k in $values.Keys) { $out = $out.Replace("{{$k}}", [string]$values[$k]) }
    $evaluator = {
        param($m)
        $other = Get-FacePalServer $m.Groups[1].Value
        'http://127.0.0.1:{0}' -f $other.Port
    }
    $out = [regex]::Replace($out, '\{\{url:([a-z0-9-]+)\}\}', [System.Text.RegularExpressions.MatchEvaluator]$evaluator)
    if ($out -match '\{\{[^}]*\}\}') { throw "unknown placeholder in '$Text'" }
    return $out
}

function Get-FacePalServerEnv {
    # The server's local settings, in name order: its kind's common ones, its own, then the ports.
    param([Parameter(Mandatory)][hashtable]$Server, [string]$DbHost = '127.0.0.1', [int]$DbPort = 5433, [string]$DbUser = 'yugabyte')
    $common = (Get-FacePalServerCatalogue).Common
    $merged = @{}
    if ($common.ContainsKey($Server.Kind)) {
        foreach ($k in $common[$Server.Kind].Keys) {
            if (-not $Server.Database -and ($k -in @('DB_URL', 'DB_USERNAME', 'DATABASE_URL', 'DB_CREDENTIALS_FILE'))) { continue }
            $merged[$k] = $common[$Server.Kind][$k]
        }
    }
    foreach ($k in $Server.Env.Keys) { $merged[$k] = $Server.Env[$k] }
    if ($Server.Port -gt 0 -and $Server.Kind -ne 'python') { $merged['PORT'] = [string]$Server.Port }
    if ($Server.ManagementPort -gt 0) { $merged['MANAGEMENT_PORT'] = [string]$Server.ManagementPort }
    $result = [ordered]@{}
    foreach ($k in ($merged.Keys | Sort-Object)) {
        $result[$k] = Resolve-FacePalTemplate -Text ([string]$merged[$k]) -Server $Server -DbHost $DbHost -DbPort $DbPort -DbUser $DbUser
    }
    return $result
}

function Write-FacePalEnvFile {
    # env.ps1 (dot-source it in PowerShell) and env.cmd (call it in cmd): settings only, no secret values.
    param([Parameter(Mandatory)][hashtable]$Server, [Parameter(Mandatory)]$Env, [switch]$DryRun)
    $dir = Join-Path (Join-Path $script:Local 'servers') $Server.Name
    if ($DryRun) {
        Write-FacePalLine plan ("write .local\servers\{0}\env.ps1 and env.cmd ({1} settings)" -f $Server.Name, $Env.Count)
        return
    }
    $head = "Written by prepare-$($Server.Name) (scripts/windows, ADR-0064). Local settings only: secrets are file paths."
    $ps = @("# $head")
    $cmd = @('@rem ' + $head)
    foreach ($k in $Env.Keys) {
        $v = [string]$Env[$k]
        $ps += ('$env:{0} = ''{1}''' -f $k, ($v -replace "'", "''"))
        $cmd += ('set "{0}={1}"' -f $k, $v)
    }
    Write-FacePalText -Path (Join-Path $dir 'env.ps1') -Text (($ps -join "`n") + "`n")
    Write-FacePalText -Path (Join-Path $dir 'env.cmd') -Text (($cmd -join "`n") + "`n") -Crlf
    foreach ($k in $Server.Files.Keys) {
        $text = Resolve-FacePalTemplate -Text $Server.Files[$k] -Server $Server
        Write-FacePalText -Path (Join-Path $dir $k) -Text $text
    }
    Write-FacePalLine ok ("settings written to .local\servers\{0} ({1} values)" -f $Server.Name, $Env.Count)
}

# ---- running native programs --------------------------------------------------------------------

function Invoke-FacePalNative {
    # Runs a program (or only says what it would run, with -DryRun); returns its exit code.
    param(
        [Parameter(Mandatory)][string]$FilePath, [string[]]$ArgumentList = @(),
        [string]$WorkingDirectory = $script:Root, [switch]$DryRun
    )
    $shown = ('{0} {1}' -f $FilePath, ($ArgumentList -join ' ')).Trim()
    $rel = $WorkingDirectory
    if ($rel.StartsWith($script:Root)) { $rel = '.' + $rel.Substring($script:Root.Length) }
    if ($DryRun) {
        Write-FacePalLine plan "$shown   (in $rel)"
        return 0
    }
    Write-FacePalLine run "$shown   (in $rel)"
    Push-Location $WorkingDirectory
    try {
        & $FilePath @ArgumentList | Out-Host
        return [int]$LASTEXITCODE
    } finally {
        Pop-Location
    }
}

function Get-FacePalGradle {
    if (Test-FacePalIsWindows) { return (Join-Path $script:Root 'gradlew.bat') }
    return (Join-Path $script:Root 'gradlew')
}

function Get-FacePalPython {
    # The server's own virtual environment's python, or the system one to make it with.
    param([string]$Venv)
    if ($Venv) {
        if (Test-FacePalIsWindows) { return (Join-Path (Join-Path $Venv 'Scripts') 'python.exe') }
        return (Join-Path (Join-Path $Venv 'bin') 'python')
    }
    $r = Test-FacePalTool python
    if ($r.Found) { return $r.Path }
    $py3 = Get-Command python3 -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($py3) { return $py3.Source }
    return 'python'
}

# ---- database -----------------------------------------------------------------------------------

function Initialize-FacePalDatabase {
    # Creates the server's database when it is missing; with psql, else through the local stack.
    param(
        [Parameter(Mandatory)][string]$Database, [string]$DbHost = '127.0.0.1', [int]$DbPort = 5433,
        [string]$DbUser = 'yugabyte', [switch]$DryRun
    )
    if ($Database -notmatch '^[a-z][a-z0-9_]{0,40}$') { throw "database name: $Database" }
    $check = "SELECT 1 FROM pg_database WHERE datname = '$Database'"
    $psql = Test-FacePalTool psql
    if ($DryRun) {
        Write-FacePalLine plan "create database $Database on ${DbHost}:${DbPort} as $DbUser when it is missing"
        return $true
    }
    if ($psql.Found) {
        # A password, if the server needs one, comes from FACEPAL_DB_PASSWORD for this run only.
        $old = $env:PGPASSWORD
        if ($env:FACEPAL_DB_PASSWORD) { $env:PGPASSWORD = $env:FACEPAL_DB_PASSWORD }
        try {
            $base = @('-h', $DbHost, '-p', [string]$DbPort, '-U', $DbUser, '-d', 'postgres', '-v', 'ON_ERROR_STOP=1', '-tAc')
            $exists = (& $psql.Path @($base + $check) 2>&1 | Out-String).Trim()
            if ($LASTEXITCODE -ne 0) {
                Write-FacePalLine fail "psql could not reach ${DbHost}:${DbPort}: $exists"
                return $false
            }
            if ($exists -eq '1') {
                Write-FacePalLine ok "database $Database exists"
                return $true
            }
            & $psql.Path @($base + "CREATE DATABASE $Database") | Out-Host
            if ($LASTEXITCODE -ne 0) { return $false }
            Write-FacePalLine ok "database $Database created"
            return $true
        } finally {
            $env:PGPASSWORD = $old
        }
    }
    if (Get-Command docker -ErrorAction SilentlyContinue) {
        $compose = Join-Path $script:Root 'platform\local\docker-compose.yml'
        $sql = "SELECT 'CREATE DATABASE $Database' WHERE NOT EXISTS ($check)\gexec"
        $sql | & docker compose -f $compose exec -T yugabytedb bin/ysqlsh -h yugabytedb -U yugabyte | Out-Host
        if ($LASTEXITCODE -eq 0) {
            Write-FacePalLine ok "database $Database ready (local stack)"
            return $true
        }
    }
    Write-FacePalLine fail "cannot create database ${Database}: install psql (setup.bat -Install) or start the local stack (dev-up.bat)"
    return $false
}

# ---- build --------------------------------------------------------------------------------------

function Get-FacePalServerDir {
    param([Parameter(Mandatory)][string]$Name)
    Join-Path (Join-Path $script:Local 'servers') $Name
}

function Invoke-FacePalBuild {
    # Builds one server the way its kind needs; returns 0 when it built.
    param([Parameter(Mandatory)][hashtable]$Server, [switch]$DryRun)
    $root = $script:Root
    switch ($Server.Kind) {
        'kotlin' {
            return (Invoke-FacePalNative (Get-FacePalGradle) @('-q', "$($Server.Package):bootJar") -DryRun:$DryRun)
        }
        { $_ -in @('go', 'connector') } {
            $name = $Server.Name
            if ($Server.Kind -eq 'connector') { $name = 'facepal-connector' }
            $out = Join-Path (Join-Path $script:Local 'bin') (Get-FacePalExe $name)
            return (Invoke-FacePalNative 'go' @('build', '-o', $out, $Server.Package) -DryRun:$DryRun)
        }
        'python' {
            $venv = Join-Path (Join-Path $script:Local 'venv') $Server.Name
            $py = Get-FacePalPython
            if (-not (Test-Path -LiteralPath $venv) -or $DryRun) {
                $code = Invoke-FacePalNative $py @('-m', 'venv', $venv) -DryRun:$DryRun
                if ($code -ne 0) { return $code }
            }
            $vpy = Get-FacePalPython -Venv $venv
            $req = Join-Path $root (Join-Path $Server.Path 'requirements.txt')
            $code = Invoke-FacePalNative $vpy @('-m', 'pip', 'install', '--quiet', '-r', $req) -DryRun:$DryRun
            if ($code -ne 0) { return $code }
            # A small fixture model, as the e2e run trains it (tests/e2e/risk_model.py).
            $model = Join-Path (Get-FacePalServerDir $Server.Name) 'model'
            $old = $env:PYTHONPATH
            $env:PYTHONPATH = Join-Path $root $Server.Path
            try {
                return (Invoke-FacePalNative $vpy @((Join-Path $root 'tests\e2e\risk_model.py'), '--out', $model, '--version', 'lgbm-local') -DryRun:$DryRun)
            } finally {
                $env:PYTHONPATH = $old
            }
        }
        'web' {
            $dir = Join-Path $root $Server.Path
            $npm = 'npm'
            if (Test-FacePalIsWindows) { $npm = 'npm.cmd' }
            $code = Invoke-FacePalNative $npm @('ci', '--no-audit', '--no-fund') -WorkingDirectory $dir -DryRun:$DryRun
            if ($code -ne 0) { return $code }
            return (Invoke-FacePalNative $npm @('run', 'build') -WorkingDirectory $dir -DryRun:$DryRun)
        }
        default { throw "unknown kind '$($Server.Kind)'" }
    }
}

# ---- prepare: one server ------------------------------------------------------------------------

function Invoke-FacePalPrepare {
    <#
    .SYNOPSIS
    Prepares this machine to run one server: tools, the services it needs, its database, its
    secrets, its settings and its build. Returns 0 (ready), 1 (a step failed) or 2 (tools missing).
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Name,
        [switch]$DryRun, [switch]$Install, [switch]$SkipBuild, [switch]$FetchDevSecrets, [switch]$Strict,
        [string]$DbHost = '127.0.0.1', [int]$DbPort = 5433, [string]$DbUser = 'yugabyte',
        [ValidateSet('local', 'sandbox', 'production')][string]$Environment = 'local'
    )
    if (-not (Assert-FacePalEnvironment $Environment)) { return 1 }
    $server = Get-FacePalServer $Name
    $mode = ''
    if ($DryRun) { $mode = ' (dry run: nothing is changed)' }
    Write-FacePalLine step ("prepare {0} [{1}] for {2}{3}" -f $server.Name, $server.Kind, $Environment, $mode)

    Write-FacePalLine step 'tools'
    $missing = Test-FacePalToolSet -Names $server.Tools -Install:$Install -DryRun:$DryRun
    if ($missing -gt 0 -and -not $DryRun) {
        Write-FacePalLine fail "$missing tool(s) missing: install them, then run this again"
        return 2
    }

    $failed = $false
    if (@($server.Needs).Count -gt 0) {
        Write-FacePalLine step 'services it needs'
        foreach ($need in $server.Needs) {
            $n = Get-FacePalNeed -Name $need -DbHost $DbHost -DbPort $DbPort
            if (Test-FacePalPort -HostName $n.Host -Port $n.Port) {
                Write-FacePalLine ok ("{0} answers on {1}:{2}" -f $need, $n.Host, $n.Port)
            } elseif ($Strict) {
                Write-FacePalLine fail ("{0} does not answer on {1}:{2}; start it: {3}" -f $need, $n.Host, $n.Port, $n.Hint)
                $failed = $true
            } else {
                Write-FacePalLine warn ("{0} does not answer on {1}:{2}; start it before the server: {3}" -f $need, $n.Host, $n.Port, $n.Hint)
            }
        }
    }

    if ($server.Database) {
        Write-FacePalLine step 'database'
        $dbUp = Test-FacePalPort -HostName $DbHost -Port $DbPort
        if ($DryRun -or $dbUp) {
            if (-not (Initialize-FacePalDatabase -Database $server.Database -DbHost $DbHost -DbPort $DbPort -DbUser $DbUser -DryRun:$DryRun)) { $failed = $true }
        } else {
            Write-FacePalLine warn ("database {0} not created: nothing answers on {1}:{2}; run this again once it does" -f $server.Database, $DbHost, $DbPort)
        }
    }

    $secretNames = @($server.Secrets) + @($server.DevSecrets)
    if ($secretNames.Count -gt 0) {
        Write-FacePalLine step 'secrets (files in .local\secrets, never printed)'
        foreach ($s in $server.Secrets) { New-FacePalSecretFile -Name $s -DryRun:$DryRun }
        foreach ($s in $server.DevSecrets) {
            $path = Join-Path (Join-Path $script:Local 'secrets') $s
            if ((Test-Path -LiteralPath $path) -and -not $FetchDevSecrets) {
                Write-FacePalLine ok "secret $s exists (.local\secrets)"
                continue
            }
            if ($FetchDevSecrets -and (Copy-FacePalDevSecret -Name $s -DryRun:$DryRun)) { continue }
            New-FacePalSecretFile -Name $s -DryRun:$DryRun
            if ($s -eq 'vault-token') {
                Write-FacePalLine info 'a Vault of your own must use it: vault server -dev -dev-root-token-id (Get-Content .local\secrets\vault-token)'
            }
        }
    }

    Write-FacePalLine step 'settings'
    $envValues = Get-FacePalServerEnv -Server $server -DbHost $DbHost -DbPort $DbPort -DbUser $DbUser
    Write-FacePalEnvFile -Server $server -Env $envValues -DryRun:$DryRun

    if ($SkipBuild) {
        Write-FacePalLine info 'build skipped (-SkipBuild)'
    } else {
        Write-FacePalLine step 'build'
        $code = Invoke-FacePalBuild -Server $server -DryRun:$DryRun
        if ($code -ne 0) {
            Write-FacePalLine fail "build failed (exit $code)"
            $failed = $true
        } elseif (-not $DryRun) {
            Write-FacePalLine ok 'built'
        }
    }

    foreach ($note in $server.Notes) { Write-FacePalLine info "note: $note" }
    if ($failed) {
        Write-FacePalLine fail "$($server.Name) is not ready"
        return 1
    }
    if (Get-FacePalServerCommand $server) {
        Write-FacePalLine ok ("{0} is prepared; start it with: start-server.bat -Name {0}" -f $server.Name)
    } else {
        Write-FacePalLine ok ("{0} is prepared" -f $server.Name)
    }
    return 0
}

# ---- start, stop, status ------------------------------------------------------------------------

function Get-FacePalServerCommand {
    # The program, its arguments and folder that run a prepared server.
    param([Parameter(Mandatory)][hashtable]$Server)
    switch ($Server.Kind) {
        'kotlin' {
            $jar = Join-Path $script:Root (Join-Path $Server.Path 'build\libs\app.jar')
            return @{ File = 'java'; Args = @('-jar', $jar); Dir = (Get-FacePalServerDir $Server.Name); Built = $jar }
        }
        'go' {
            $exe = Join-Path (Join-Path $script:Local 'bin') (Get-FacePalExe $Server.Name)
            return @{ File = $exe; Args = @(); Dir = (Get-FacePalServerDir $Server.Name); Built = $exe }
        }
        'python' {
            $vpy = Get-FacePalPython -Venv (Join-Path (Join-Path $script:Local 'venv') $Server.Name)
            $model = Join-Path (Get-FacePalServerDir $Server.Name) 'model'
            return @{ File = $vpy; Args = @('-m', $Server.Package, 'serve', '--model', $model, '--host', '127.0.0.1', '--port', [string]$Server.Port)
                      Dir = (Join-Path $script:Root $Server.Path); Built = $model }
        }
        default { return $null }
    }
}

function Get-FacePalPidFile { param([string]$Name) Join-Path (Join-Path $script:Local 'run') "$Name.pid" }
function Get-FacePalLogFile { param([string]$Name) Join-Path (Join-Path $script:Local 'logs') "$Name.log" }

function Get-FacePalRunningProcess {
    param([Parameter(Mandatory)][string]$Name)
    $pidFile = Get-FacePalPidFile $Name
    if (-not (Test-Path -LiteralPath $pidFile)) { return $null }
    $id = [int](Get-Content -LiteralPath $pidFile -Raw).Trim()
    return (Get-Process -Id $id -ErrorAction SilentlyContinue)
}

function Start-FacePalServer {
    # Starts a prepared server in the background with its env file; logs to .local\logs.
    param([Parameter(Mandatory)][string]$Name, [switch]$DryRun)
    $server = Get-FacePalServer $Name
    $cmd = Get-FacePalServerCommand $server
    if (-not $cmd) {
        Write-FacePalLine warn ("{0} is not started on its own ({1}); see its notes in prepare-{0}" -f $server.Name, $server.Kind)
        return 0
    }
    $envFile = Join-Path (Get-FacePalServerDir $server.Name) 'env.ps1'
    if (-not $DryRun) {
        if (-not (Test-Path -LiteralPath $envFile) -or -not (Test-Path -LiteralPath $cmd.Built)) {
            Write-FacePalLine fail ("{0} is not prepared: run prepare-{0}.bat first" -f $server.Name)
            return 1
        }
        if (Get-FacePalRunningProcess $server.Name) {
            Write-FacePalLine ok ("{0} is already running" -f $server.Name)
            return 0
        }
        # The local stack runs bank-sim, iburaq-sim and risk-model itself, on the same ports.
        if ($server.Port -gt 0 -and (Test-FacePalPort -Port $server.Port)) {
            Write-FacePalLine warn ("{0} not started: port {1} is in use already (the local stack's {0}?)" -f $server.Name, $server.Port)
            return 0
        }
    }
    $log = Get-FacePalLogFile $server.Name
    if ($DryRun) {
        Write-FacePalLine plan ("{0} {1}   (settings .local\servers\{2}\env.ps1, log .local\logs\{2}.log)" -f $cmd.File, ($cmd.Args -join ' '), $server.Name)
        return 0
    }
    foreach ($d in @((Split-Path $log -Parent), (Split-Path (Get-FacePalPidFile $server.Name) -Parent), $cmd.Dir)) {
        if (-not (Test-Path -LiteralPath $d)) { New-Item -ItemType Directory -Path $d -Force | Out-Null }
    }
    # The settings apply to the child only: this session's variables are put back afterwards.
    $saved = @{}
    Get-ChildItem Env: | ForEach-Object { $saved[$_.Name] = $_.Value }
    $start = @{ FilePath = $cmd.File; WorkingDirectory = $cmd.Dir; PassThru = $true
                RedirectStandardOutput = $log; RedirectStandardError = "$log.err" }
    # Windows PowerShell does not quote arguments with spaces (a repository under "C:\Users\...").
    $quoted = @($cmd.Args | ForEach-Object { if ($_ -match '\s') { '"{0}"' -f $_ } else { $_ } })
    if ($quoted.Count -gt 0) { $start.ArgumentList = $quoted }
    if (Test-FacePalIsWindows) { $start.WindowStyle = 'Hidden' }
    try {
        . $envFile
        $p = Start-Process @start
    } finally {
        Get-ChildItem Env: | Where-Object { -not $saved.ContainsKey($_.Name) } | ForEach-Object { Remove-Item -LiteralPath "Env:$($_.Name)" }
        foreach ($k in $saved.Keys) { [Environment]::SetEnvironmentVariable($k, $saved[$k], 'Process') }
    }
    Write-FacePalText -Path (Get-FacePalPidFile $server.Name) -Text ([string]$p.Id)
    Write-FacePalLine ok ("{0} started (pid {1}); log .local\logs\{0}.log" -f $server.Name, $p.Id)
    return 0
}

function Stop-FacePalServer {
    param([Parameter(Mandatory)][string]$Name, [switch]$DryRun)
    $proc = Get-FacePalRunningProcess $Name
    $pidFile = Get-FacePalPidFile $Name
    if (-not $proc) {
        if (Test-Path -LiteralPath $pidFile) { Remove-Item -LiteralPath $pidFile -Force }
        Write-FacePalLine ok "$Name is not running"
        return 0
    }
    if ($DryRun) {
        Write-FacePalLine plan ("stop {0} (pid {1})" -f $Name, $proc.Id)
        return 0
    }
    Stop-Process -Id $proc.Id -Force
    Remove-Item -LiteralPath $pidFile -Force
    Write-FacePalLine ok ("{0} stopped (pid {1})" -f $Name, $proc.Id)
    return 0
}

function Get-FacePalHealthUrl {
    # Where a server says it is ready: the management port when it has one, else its own port.
    param([Parameter(Mandatory)][hashtable]$Server)
    if (-not $Server.Health) { return $null }
    $port = $Server.ManagementPort
    if ($port -eq 0) { $port = $Server.Port }
    return ('http://127.0.0.1:{0}{1}' -f $port, $Server.Health)
}

function Test-FacePalReady {
    param([Parameter(Mandatory)][hashtable]$Server)
    $url = Get-FacePalHealthUrl $Server
    if (-not $url) { return $true }
    try {
        Invoke-WebRequest -Uri $url -UseBasicParsing -TimeoutSec 2 | Out-Null
        return $true
    } catch {
        return $false
    }
}

function Wait-FacePalServer {
    # Waits until a started server says it is ready; returns $false after the given seconds.
    param([Parameter(Mandatory)][hashtable]$Server, [int]$Seconds = 90)
    $until = (Get-Date).AddSeconds($Seconds)
    while ((Get-Date) -lt $until) {
        if (Test-FacePalReady $Server) { return $true }
        if (-not (Get-FacePalRunningProcess $Server.Name)) { return $false }
        Start-Sleep -Milliseconds 500
    }
    return $false
}

function Get-FacePalStartOrder {
    # The servers start-server -All runs, in order: simulators, the model server, Go, then Kotlin.
    # The dashboard (a static build) and the connector (a bank-side install) are not started.
    $runnable = @(Get-FacePalServer | Where-Object { $_.Kind -in @('python', 'go', 'kotlin') })
    $sims = @($runnable | Where-Object { $_.Name -like '*-sim' })
    $rest = @()
    foreach ($kind in @('python', 'go', 'kotlin')) {
        $rest += @($runnable | Where-Object { $_.Name -notlike '*-sim' -and $_.Kind -eq $kind })
    }
    return @(($sims + $rest) | ForEach-Object { $_.Name })
}

function Get-FacePalServerStatus {
    # One row per server: prepared, running, and whether its readiness check answers.
    param([string[]]$Names)
    $servers = Get-FacePalServer
    if ($Names) { $servers = @($servers | Where-Object { $_.Name -in $Names }) }
    foreach ($s in $servers) {
        $prepared = Test-Path -LiteralPath (Join-Path (Get-FacePalServerDir $s.Name) 'env.ps1')
        $proc = Get-FacePalRunningProcess $s.Name
        $health = '-'
        $url = Get-FacePalHealthUrl $s
        if ($url) {
            try {
                $r = Invoke-WebRequest -Uri $url -UseBasicParsing -TimeoutSec 2
                $health = "up ($($r.StatusCode))"
            } catch {
                $health = 'down'
            }
        }
        $procId = $null
        if ($proc) { $procId = $proc.Id }
        [pscustomobject]@{ Server = $s.Name; Kind = $s.Kind; Port = $s.Port; Prepared = $prepared; Pid = $procId; Health = $health }
    }
}

# ---- suites: test.ps1, lint.ps1, prepare-all.ps1 -----------------------------------------------

function Test-FacePalCommand {
    # A tool from tools.psd1 by its name, else any program on PATH (dbt, npx, kyverno).
    param([Parameter(Mandatory)][string]$Name)
    $catalogued = @((Get-FacePalToolCatalogue).Tools | Where-Object { $_.Name -eq $Name })
    if ($catalogued.Count -gt 0) { return [bool](Test-FacePalTool $Name).Ok }
    return [bool](Get-Command $Name -ErrorAction SilentlyContinue)
}

function Invoke-FacePalChain {
    # Runs programs one after another, stopping at the first that fails; returns its exit code.
    # Each step: @{ File = ...; Args = @(...); Dir = <folder, default the repository> }
    param([Parameter(Mandatory)][object[]]$Steps, [switch]$DryRun)
    foreach ($s in $Steps) {
        $dir = $script:Root
        if ($s.ContainsKey('Dir') -and $s.Dir) { $dir = $s.Dir }
        $stepArgs = @()
        if ($s.ContainsKey('Args')) { $stepArgs = @($s.Args) }
        $code = Invoke-FacePalNative -FilePath $s.File -ArgumentList $stepArgs -WorkingDirectory $dir -DryRun:$DryRun
        if ($code -ne 0) { return $code }
    }
    return 0
}

function Invoke-FacePalStep {
    # Runs one check and returns a row for the summary. A check whose tool is missing is SKIP,
    # never PASS. The script block returns an exit code (its last output).
    param(
        [Parameter(Mandatory)][string]$Suite, [Parameter(Mandatory)][string]$Name,
        [string[]]$Needs = @(), [Parameter(Mandatory)][scriptblock]$Run,
        # The script block only shows its commands: the row says PLAN, not PASS.
        [switch]$DryRun
    )
    foreach ($tool in $Needs) {
        if (-not (Test-FacePalCommand $tool)) {
            Write-FacePalLine warn ("{0}: {1} skipped: {2} is not installed (setup.bat)" -f $Suite, $Name, $tool)
            return [pscustomobject]@{ Suite = $Suite; Step = $Name; Result = 'SKIP'; Seconds = 0; Note = "$tool not installed" }
        }
    }
    Write-FacePalLine step ("{0}: {1}" -f $Suite, $Name)
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $code = 1
    $note = ''
    try {
        $out = @(& $Run)
        if ($out.Count -gt 0) { $code = [int]$out[-1] } else { $code = 0 }
    } catch {
        $note = $_.Exception.Message
        Write-FacePalLine fail $note
        $code = 1
    }
    $watch.Stop()
    $result = 'PASS'
    if ($DryRun -and $code -eq 0) { $result = 'PLAN' }
    if ($code -ne 0) {
        $result = 'FAIL'
        if (-not $note) { $note = "exit $code" }
    }
    return [pscustomobject]@{ Suite = $Suite; Step = $Name; Result = $result; Seconds = [math]::Round($watch.Elapsed.TotalSeconds, 1); Note = $note }
}

function Write-FacePalSummary {
    # Prints the rows as a table and one line of counts; returns 1 when any row failed.
    param([object[]]$Results = @(), [string]$Title = 'Summary')
    $rows = @($Results | Where-Object { $_ -ne $null })
    Write-FacePalLine step $Title
    if ($rows.Count -gt 0) { $rows | Format-Table -AutoSize | Out-String -Width 200 | Out-Host }
    $pass = @($rows | Where-Object { $_.Result -eq 'PASS' }).Count
    $fail = @($rows | Where-Object { $_.Result -eq 'FAIL' }).Count
    $skip = @($rows | Where-Object { $_.Result -eq 'SKIP' }).Count
    $plan = @($rows | Where-Object { $_.Result -eq 'PLAN' }).Count
    $line = '{0} passed, {1} failed, {2} skipped' -f $pass, $fail, $skip
    if ($plan -gt 0) { $line = '{0} planned (dry run), {1}' -f $plan, $line }
    if ($fail -gt 0) {
        Write-FacePalLine fail $line
        return 1
    }
    if ($skip -gt 0) { Write-FacePalLine warn "$line (a skipped check proves nothing: install its tool with setup.bat)" }
    else { Write-FacePalLine ok $line }
    return 0
}

# ---- the local stack (docker compose) -----------------------------------------------------------

function Get-FacePalComposeFile { Join-Path $script:Root 'platform\local\docker-compose.yml' }

function Get-FacePalProperty {
    # A property of a parsed JSON object, or the default when it has none (strict mode safe).
    param($Object, [Parameter(Mandatory)][string]$Name, $Default = '')
    $p = $Object.PSObject.Properties[$Name]
    if ($p -and $null -ne $p.Value) { return $p.Value }
    return $Default
}

function ConvertFrom-FacePalComposeStatus {
    # Reads "docker compose ps -a --format json" (one array, or one object per line, depending on
    # the Compose version) and grades each service as platform/local/dev-check.sh does: one-shot
    # jobs must have exited 0; the rest must be healthy, or running when they have no health check.
    param([AllowEmptyString()][string]$Json)
    $text = ([string]$Json).Trim()
    if (-not $text) { return @() }
    $items = @()
    if ($text.StartsWith('[')) {
        # Windows PowerShell 5.1 returns a JSON array as one object: unwrap it here.
        $parsed = ConvertFrom-Json -InputObject $text
        $items = @($parsed)
    } else {
        $items = @($text -split "`r?`n" | Where-Object { $_.Trim() } | ForEach-Object { $_ | ConvertFrom-Json })
    }
    $jobs = @('dev-secrets', 'ysql-init', 'kafka-topics', 'seed')
    foreach ($s in $items) {
        $name = [string](Get-FacePalProperty $s 'Service')
        $state = [string](Get-FacePalProperty $s 'State')
        $health = [string](Get-FacePalProperty $s 'Health')
        $exit = [int](Get-FacePalProperty $s 'ExitCode' 0)
        if ($jobs -contains $name) {
            $ok = ($state -eq 'exited' -and $exit -eq 0)
            $detail = 'done'
            if (-not $ok) { $detail = "$state (exit $exit)" }
        } else {
            $ok = ($health -eq 'healthy') -or (-not $health -and $state -eq 'running')
            $detail = $health
            if (-not $detail) { $detail = $state }
            if (-not $ok) { $detail = ("$state $health").Trim() }
        }
        [pscustomobject]@{ Name = $name; Green = $ok; Detail = $detail }
    }
}

# ---- launchers ----------------------------------------------------------------------------------

function Get-FacePalScriptSynopsis {
    # The .SYNOPSIS line of a script's comment help: it becomes the first line of its launcher.
    param([Parameter(Mandatory)][string]$Path)
    $tokens = $null
    $errors = $null
    $ast = [System.Management.Automation.Language.Parser]::ParseFile($Path, [ref]$tokens, [ref]$errors)
    $help = $ast.GetHelpContent()
    if (-not $help -or -not $help.Synopsis) { throw "$Path has no .SYNOPSIS" }
    return (($help.Synopsis -split "`r?`n") -join ' ').Trim()
}

function Get-FacePalLauncherPlan {
    # Every script in scripts\windows (and its folders) with the launcher it should have.
    $dir = Join-Path $script:Root 'scripts\windows'
    foreach ($ps1 in @(Get-ChildItem -LiteralPath $dir -Filter '*.ps1' -Recurse | Sort-Object FullName)) {
        $bat = [IO.Path]::ChangeExtension($ps1.FullName, '.bat')
        $text = Get-FacePalLauncherText -Script $ps1.Name -Summary (Get-FacePalScriptSynopsis $ps1.FullName)
        [pscustomobject]@{ Script = $ps1.FullName; Launcher = $bat; Text = $text }
    }
}
function Get-FacePalLauncherText {
    # The .bat file that runs a .ps1 of the same name: pwsh when installed, else Windows
    # PowerShell; arguments passed on; the exit code kept; a pause when double-clicked (unless
    # FACEPAL_NO_PAUSE is set, for scheduled tasks and other scripts that run it with cmd /c).
    param([Parameter(Mandatory)][string]$Script, [Parameter(Mandatory)][string]$Summary)
    $lines = @(
        '@echo off'
        "rem $Summary"
        "rem Runs $Script with PowerShell (ADR-0064). Arguments are passed on, for example: -DryRun"
        'setlocal'
        'set "FACEPAL_PS=pwsh"'
        'where pwsh >nul 2>nul || set "FACEPAL_PS=powershell"'
        "%FACEPAL_PS% -NoLogo -NoProfile -ExecutionPolicy Bypass -File ""%~dp0$Script"" %*"
        'set "FACEPAL_CODE=%ERRORLEVEL%"'
        'if not defined FACEPAL_NO_PAUSE echo %CMDCMDLINE% | findstr /i /c:"%~nx0" >nul && pause'
        'endlocal & exit /b %FACEPAL_CODE%'
    )
    return (($lines -join "`r`n") + "`r`n")
}

Export-ModuleMember -Function *-FacePal*
