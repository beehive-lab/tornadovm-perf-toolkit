# SPDX-License-Identifier: Apache-2.0
# Adds a folder to the user's PATH, or removes it (the Windows installer). Not done in NSIS itself: its strings end at
# 1024 characters, which would cut a longer PATH. Entries with %VARIABLES% stay as they are.
param([Parameter(Mandatory)][ValidateSet('add', 'remove')][string]$Action, [Parameter(Mandatory)][string]$Folder)
$ErrorActionPreference = 'Stop'
$key = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Environment')
$old = [string]$key.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames)
$kind = if ($key.GetValueNames() -contains 'Path') { $key.GetValueKind('Path') } else { [Microsoft.Win32.RegistryValueKind]::ExpandString }
$same = { param($entry) $entry.TrimEnd('\') -ieq $Folder.TrimEnd('\') }
$entries = @($old -split ';' | Where-Object { $_ -ne '' })
$present = @($entries | Where-Object { & $same $_ }).Count -gt 0
if ($Action -eq 'add' -and -not $present) {
    $key.SetValue('Path', (($entries + $Folder) -join ';'), $kind)
} elseif ($Action -eq 'remove' -and $present) {
    $key.SetValue('Path', (@($entries | Where-Object { -not (& $same $_) }) -join ';'), $kind)
}
$key.Close()
