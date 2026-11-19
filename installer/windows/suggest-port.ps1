# Picks a free TCP port for a fresh install and writes it to %TEMP%\drivebay-suggested-port.txt.
# Starts at 8765, skips 42000-42999 (Pinokio's Caddy uses that range), then tries 18080 and up,
# and falls back to 8765. Touches no Drivebay data.
# This is a script file because NSIS cuts every command string at 1024 characters.
param(
  [int]$First = 8765,
  [int]$Second = 18080,
  [string]$OutFile = ""
)

$ErrorActionPreference = "SilentlyContinue"

function Test-PortBusy([int]$Port) {
  $busy = $false
  try {
    $c = New-Object System.Net.Sockets.TcpClient
    $a = $c.BeginConnect([System.Net.IPAddress]::Loopback, $Port, $null, $null)
    if ($a.AsyncWaitHandle.WaitOne(200, $false)) {
      try {
        $c.EndConnect($a)
        if ($c.Connected) { $busy = $true }
      } catch {
      }
    }
    $c.Close()
  } catch {
  }
  if (-not $busy) {
    try {
      $l = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Any, $Port)
      $l.Start()
      $l.Stop()
    } catch {
      $busy = $true
    }
  }
  return $busy
}

$found = 0
foreach ($start in @($First, $Second)) {
  if ($found -ge 1024) { break }
  for ($n = 0; $n -le 128; $n++) {
    $cand = $start + $n
    if ($cand -ge 42000 -and $cand -le 42999) { continue }
    if ($cand -gt 65535) { break }
    if (-not (Test-PortBusy $cand)) { $found = $cand; break }
  }
}
if ($found -lt 1024) { $found = 8765 }

if ([string]::IsNullOrWhiteSpace($OutFile)) { $OutFile = Join-Path ([System.IO.Path]::GetTempPath()) "drivebay-suggested-port.txt" }
$utf8 = New-Object System.Text.UTF8Encoding $false
[System.IO.File]::WriteAllText($OutFile, ([string]$found), $utf8)
exit 0
