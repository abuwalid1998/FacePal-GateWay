# The tools FacePal's servers and tests use (ADR-0064). Read by FacePal.psm1.
#   Command        the program looked for on PATH (".exe" is added on Windows)
#   VersionArgs    how to make it print its version
#   VersionPattern the version in that output (first group)
#   Minimum        the oldest version that works (empty: any)
#   Winget         the winget package ID; empty when winget has none
#   Hint           how to get it otherwise
#   EnvOverride    a variable that names the program's full path instead (as the bash scripts use)
@{
    Tools = @(
        @{ Name = 'git'; Command = 'git'; VersionArgs = @('--version'); VersionPattern = '(\d+\.\d+(\.\d+)?)';
           Minimum = '2.40'; Winget = 'Git.Git'; Hint = 'https://git-scm.com/download/win'; EnvOverride = '' }
        @{ Name = 'java'; Command = 'java'; VersionArgs = @('-version'); VersionPattern = 'version "(\d+(\.\d+)*)';
           Minimum = '21'; Winget = 'Microsoft.OpenJDK.21'; Hint = 'JDK 21 (Temurin or Microsoft Build of OpenJDK)'; EnvOverride = '' }
        @{ Name = 'go'; Command = 'go'; VersionArgs = @('version'); VersionPattern = 'go(\d+\.\d+(\.\d+)?)';
           Minimum = '1.24'; Winget = 'GoLang.Go'; Hint = 'https://go.dev/dl/'; EnvOverride = '' }
        @{ Name = 'node'; Command = 'node'; VersionArgs = @('--version'); VersionPattern = 'v(\d+\.\d+\.\d+)';
           Minimum = '22.18'; Winget = 'OpenJS.NodeJS.LTS'; Hint = 'Node.js 22 LTS from https://nodejs.org'; EnvOverride = '' }
        @{ Name = 'python'; Command = 'python'; VersionArgs = @('--version'); VersionPattern = 'Python (\d+\.\d+(\.\d+)?)';
           Minimum = '3.11'; Winget = 'Python.Python.3.12'; Hint = 'https://www.python.org/downloads/windows/'; EnvOverride = '' }
        @{ Name = 'docker'; Command = 'docker'; VersionArgs = @('--version'); VersionPattern = 'version (\d+\.\d+(\.\d+)?)';
           Minimum = '24.0'; Winget = 'Docker.DockerDesktop'; Hint = 'Docker Desktop, for the local stack (dev-up)'; EnvOverride = '' }
        @{ Name = 'psql'; Command = 'psql'; VersionArgs = @('--version'); VersionPattern = '(\d+(\.\d+)?)';
           Minimum = '15'; Winget = 'PostgreSQL.PostgreSQL.16'; Hint = 'PostgreSQL 16; add its bin folder to PATH or set PG_BIN'; EnvOverride = 'PG_BIN' }
        @{ Name = 'vault'; Command = 'vault'; VersionArgs = @('version'); VersionPattern = 'v(\d+\.\d+\.\d+)';
           Minimum = '1.15'; Winget = 'Hashicorp.Vault'; Hint = 'https://developer.hashicorp.com/vault/install'; EnvOverride = 'VAULT_BIN' }
        @{ Name = 'opa'; Command = 'opa'; VersionArgs = @('version'); VersionPattern = 'Version: (\d+\.\d+\.\d+)';
           Minimum = '0.60'; Winget = ''; Hint = 'opa_windows_amd64.exe from https://www.openpolicyagent.org/docs/latest/#running-opa, renamed opa.exe'; EnvOverride = 'OPA_BIN' }
        @{ Name = 'openssl'; Command = 'openssl'; VersionArgs = @('version'); VersionPattern = 'OpenSSL (\d+\.\d+(\.\d+)?)';
           Minimum = '3.0'; Winget = 'ShiningLight.OpenSSL.Light'; Hint = 'also ships with Git for Windows (usr\bin)'; EnvOverride = '' }
        @{ Name = 'softhsm2-util'; Command = 'softhsm2-util'; VersionArgs = @('--version'); VersionPattern = '(\d+\.\d+(\.\d+)?)';
           Minimum = '2.5'; Winget = ''; Hint = 'SoftHSM2 for Windows (github.com/disig/SoftHSM2-for-Windows), or run the HSM in the local stack'; EnvOverride = '' }
        @{ Name = 'wsl'; Command = 'wsl'; VersionArgs = @('--version'); VersionPattern = '(\d+\.\d+\.\d+)';
           Minimum = ''; Winget = ''; Hint = 'wsl --install (needed for e2e, load and chaos runs)'; EnvOverride = '' }
    )

    # The tools setup.ps1 checks for each kind of work.
    Profiles = @{
        core   = @('git', 'java', 'go', 'python')
        web    = @('node')
        stack  = @('docker')
        data   = @('psql', 'vault', 'opa')
        hsm    = @('openssl', 'softhsm2-util')
        e2e    = @('wsl')
    }
}
