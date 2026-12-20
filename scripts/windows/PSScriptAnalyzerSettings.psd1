# PSScriptAnalyzer settings for scripts\windows (ADR-0064); tests/scripts runs it on every file.
@{
    Severity     = @('Error', 'Warning')
    ExcludeRules = @(
        # Console scripts for people: coloured status lines are the point.
        'PSAvoidUsingWriteHost',
        # Every changing step takes -DryRun instead of -WhatIf, so that the .bat launchers pass it on.
        'PSUseShouldProcessForStateChangingFunctions'
    )
    Rules        = @{
        # Each script must parse on Windows PowerShell 5.1 as well as PowerShell 7.
        PSUseCompatibleSyntax = @{ Enable = $true; TargetVersions = @('5.1', '7.0') }
    }
}
