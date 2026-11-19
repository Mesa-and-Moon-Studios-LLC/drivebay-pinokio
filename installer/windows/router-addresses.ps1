# Finds this PC's local IPv4 address and its public IP for the router-forward page of the installer.
# Writes the local IP, a newline, then the public IP (either may be empty) to
# %TEMP%\drivebay-router-ip.txt. Used only in Regular and Both modes. Touches no Drivebay data.
# This is a script file because NSIS cuts every command string at 1024 characters.
param(
  [string]$OutFile = "",
  [switch]$SkipPublic
)

$ErrorActionPreference = "SilentlyContinue"
$local = $null
$best = $null
$public = $null

try {
  $nics = [System.Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()
  foreach ($nic in $nics) {
    if ($nic.OperationalStatus -ne [System.Net.NetworkInformation.OperationalStatus]::Up) { continue }
    foreach ($addr in $nic.GetIPProperties().UnicastAddresses) {
      if ($addr.Address.AddressFamily -ne [System.Net.Sockets.AddressFamily]::InterNetwork) { continue }
      $ip = $addr.Address.ToString()
      if ($ip -eq "127.0.0.1" -or $ip.StartsWith("169.254.")) { continue }
      if (-not $best) { $best = $ip }
      if ($ip.StartsWith("192.168.") -or $ip.StartsWith("10.")) { $local = $ip }
    }
  }
} catch {
}
if (-not $local) { $local = $best }

if (-not $SkipPublic) {
  try {
    $r = Invoke-WebRequest -UseBasicParsing -Uri "https://api.ipify.org" -TimeoutSec 3
    $text = ([string]$r.Content).Trim()
    $parts = $text.Split([char]46)
    $okIp = ($parts.Count -eq 4)
    foreach ($part in $parts) {
      $n = 0
      if (-not [int]::TryParse($part, [ref]$n) -or $n -lt 0 -or $n -gt 255) { $okIp = $false }
    }
    if ($okIp) { $public = $text }
  } catch {
  }
}

if ([string]::IsNullOrWhiteSpace($OutFile)) { $OutFile = Join-Path ([System.IO.Path]::GetTempPath()) "drivebay-router-ip.txt" }
$utf8 = New-Object System.Text.UTF8Encoding $false
$body = [string]$local + [char]10 + [string]$public
[System.IO.File]::WriteAllText($OutFile, $body, $utf8)
exit 0
