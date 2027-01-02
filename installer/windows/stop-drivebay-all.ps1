# Stops every running Drivebay tray, launcher, and server for this user,
# including older copies in %LOCALAPPDATA%\Drivebay, so setup sees the saved
# port as free and never moves to another one. Touches no data or settings.
param([int]$WaitSeconds = 10)

$ErrorActionPreference = 'SilentlyContinue'
# Matches ...\Drivebay\launcher.mjs, ...\Drivebay\app\server\index.mjs and the
# same under any folder named Drivebay* (Programs\Drivebay, old copies).
$serverPattern = '(?i)\\drivebay[^\\"]*\\(launcher\.mjs|app\\server\\index\.mjs)'
$me = $PID
$stopped = @()

# Stop the Windows service first so it does not start the server again.
$sc = Get-Command sc.exe -ErrorAction SilentlyContinue
if ($sc) {
  $query = ""
  try { $query = (& $sc.Source query Drivebay 2>&1 | Out-String) } catch { $query = [string]$_ }
  if ($query -match 'STATE\s*:\s*\d+\s+' -and $query -notmatch '(?i)does not exist') {
    & $sc.Source stop Drivebay 1>$null 2>$null
    $stopped += "service Drivebay"
    Start-Sleep -Milliseconds 400
  }
}
$winsw = Get-Process -Name "DrivebayService" -ErrorAction SilentlyContinue
if ($winsw) {
  foreach ($proc in @($winsw)) { & taskkill.exe /PID $proc.Id /T /F *> $null }
  $stopped += "DrivebayService.exe"
}


function Get-DrivebayProcesses {
  Get-CimInstance Win32_Process | Where-Object {
    $_.ProcessId -ne $me -and (
      ($_.Name -ieq 'DrivebayTray.exe') -or
      ($_.Name -ieq 'node.exe' -and $_.CommandLine -match $serverPattern)
    )
  }
}

# Trays first so they don't restart the server, then launchers, then servers.
$procs = @(Get-DrivebayProcesses)
$order = @($procs | Where-Object { $_.Name -ieq 'DrivebayTray.exe' }) +
         @($procs | Where-Object { $_.CommandLine -match '(?i)launcher\.mjs' }) +
         @($procs | Where-Object { $_.Name -ieq 'node.exe' -and $_.CommandLine -notmatch '(?i)launcher\.mjs' })
foreach ($p in $order) {
  & taskkill.exe /PID $p.ProcessId /T /F *> $null
  $stopped += "$($p.ProcessId) $($p.Name)"
}

$deadline = (Get-Date).AddSeconds($WaitSeconds)
while ((Get-Date) -lt $deadline -and @(Get-DrivebayProcesses).Count -gt 0) { Start-Sleep -Milliseconds 250 }

if ($stopped.Count -gt 0) { Write-Output ("Stopped Drivebay processes: " + ($stopped -join ', ')) }
else { Write-Output "No running Drivebay processes." }
exit 0
