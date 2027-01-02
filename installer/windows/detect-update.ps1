# Tells the installer whether this is an update of an existing Drivebay install.
# Exit code: 0 no existing install (fresh), 2 tailscale, 3 regular, 4 both.
# When it finds a saved port it also writes it to %TEMP%\drivebay-update-port.txt.
# This is a script file, not an inline command, because NSIS cuts every command
# string at 1024 characters and the inline version was cut off, so updates were
# treated as fresh installs (which then asked for a username it never had).
# Touches no Drivebay data. LOCALAPPDATA is read from the environment.
param([string]$Root = "")

$ErrorActionPreference = "SilentlyContinue"
if ([string]::IsNullOrWhiteSpace($Root)) {
  if ([string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) { exit 0 }
  $Root = Join-Path $env:LOCALAPPDATA "Drivebay"
}
$code = 0
$portText = $null

$cfg = Join-Path $Root "config.json"
if (Test-Path -LiteralPath $cfg) {
  try {
    $j = Get-Content -LiteralPath $cfg -Raw | ConvertFrom-Json
    $mode = [string]$j.mode
    $portNum = 0
    $ok = [int]::TryParse([string]$j.port, [ref]$portNum)
    if ($ok -and $portNum -ge 1024 -and $portNum -le 65535) {
      if ($mode.StartsWith("t")) { $code = 2; $portText = [string]$portNum }
      elseif ($mode.StartsWith("b")) { $code = 4; $portText = [string]$portNum }
      elseif ($mode.StartsWith("r")) { $code = 3; $portText = [string]$portNum }
    }
  } catch {
  }
}

if ($code -eq 0) {
  # No usable config.json. An existing account (or its data) with a saved port still counts as an update.
  $f = Join-Path $Root "drivebay.port"
  $a = Join-Path $Root "pending-account.json"
  $d = Join-Path $Root "data"
  $s = Join-Path $Root "auth.secret"
  if ((Test-Path -LiteralPath $f) -and ((Test-Path -LiteralPath $a) -or (Test-Path -LiteralPath $d) -or (Test-Path -LiteralPath $s))) {
    $rawPort = [System.IO.File]::ReadAllText($f).Trim()
    $portNum = 0
    $ok = [int]::TryParse($rawPort, [ref]$portNum)
    if ($ok -and $portNum -ge 1024 -and $portNum -le 65535) { $code = 3; $portText = [string]$portNum }
  }
}

if ($portText) {
  $utf8 = New-Object System.Text.UTF8Encoding $false
  $out = Join-Path ([System.IO.Path]::GetTempPath()) "drivebay-update-port.txt"
  [System.IO.File]::WriteAllText($out, $portText, $utf8)
}
exit $code
