# Records the installed version in config.json after an in-place update.
# Only the "version" value changes; port, mode and any other keys are kept.
# This is a script (not an inline command) because the version must be passed as a quoted
# string: an unquoted 3.39.0 on a PowerShell command line parses as a number and a member
# access and came out as an empty string.
param(
  [Parameter(Mandatory = $true)][string]$Version,
  [string]$Root = ""
)

$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($Root)) {
  if ([string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) { exit 0 }
  $Root = Join-Path $env:LOCALAPPDATA "Drivebay"
}
$cfg = Join-Path $Root "config.json"
if (-not (Test-Path -LiteralPath $cfg)) { exit 0 }
$j = Get-Content -LiteralPath $cfg -Raw | ConvertFrom-Json
if ($null -ne $j.PSObject.Properties["version"]) {
  $j.version = $Version
} else {
  $j | Add-Member -NotePropertyName version -NotePropertyValue $Version
}
$utf8 = New-Object System.Text.UTF8Encoding $false
[System.IO.File]::WriteAllText($cfg, ($j | ConvertTo-Json -Compress), $utf8)
exit 0
