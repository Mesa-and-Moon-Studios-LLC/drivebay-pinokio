# Sets Drivebay Windows startup: off, start at sign-in, or a boot service.
# Service install and removal require administrator rights and self-elevate
# with a UAC prompt. Login-only changes do not. ASCII only.
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File set-startup.ps1 -Mode service -HomeDir "..." -InstallDir "..."
#   powershell ... -Mode status

param(
  [Parameter(Mandatory = $true)]
  [ValidateSet("off", "login", "service", "status", "stop-service", "start-service", "restart-service")]
  [string]$Mode,
  [string]$HomeDir = "",
  [string]$InstallDir = "",
  [string]$UserSid = "",
  [string]$UserProfile = "",
  [string]$Account = "LocalSystem",
  [switch]$Elevated,
  [switch]$Uninstall
)

$ErrorActionPreference = "Continue"
$ServiceId = "Drivebay"
$RunValueName = "Drivebay"
$WinswVersion = "2.12.0"
$WinswUrl = "https://github.com/winsw/winsw/releases/download/v2.12.0/WinSW.NET461.exe"
$WinswSha256 = "b5066b7bbdfba1293e5d15cda3caaea88fbeab35bd5b38c41c913d492aadfc4f"
$ResultPrefix = "DRIVEBAY_STARTUP_RESULT:"

function Write-Result($Object) {
  $json = ($Object | ConvertTo-Json -Compress -Depth 6)
  Write-Output ($ResultPrefix + $json)
}

function Test-IsAdmin {
  try {
    $id = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = New-Object Security.Principal.WindowsPrincipal($id)
    return $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
  } catch {
    return $false
  }
}

function Get-DefaultHome {
  if (-not [string]::IsNullOrWhiteSpace($env:DRIVEBAY_HOME)) { return $env:DRIVEBAY_HOME }
  if (-not [string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) { return (Join-Path $env:LOCALAPPDATA "Drivebay") }
  return (Join-Path $env:USERPROFILE "AppData\Local\Drivebay")
}

function Get-DefaultInstallDir {
  if (-not [string]::IsNullOrWhiteSpace($env:DRIVEBAY_PROGRAM)) { return $env:DRIVEBAY_PROGRAM }
  $here = $PSScriptRoot
  if ([string]::IsNullOrWhiteSpace($here)) { $here = Split-Path -Parent $MyInvocation.MyCommand.Path }
  $parent = Split-Path -Parent $here
  if (Test-Path -LiteralPath (Join-Path $parent "launcher.mjs")) { return $parent }
  $programs = Join-Path $env:LOCALAPPDATA "Programs\Drivebay"
  if (Test-Path -LiteralPath (Join-Path $programs "launcher.mjs")) { return $programs }
  $legacy = Join-Path $env:LOCALAPPDATA "Drivebay"
  if (Test-Path -LiteralPath (Join-Path $legacy "launcher.mjs")) { return $legacy }
  return $parent
}

if ([string]::IsNullOrWhiteSpace($HomeDir)) { $HomeDir = Get-DefaultHome }
if ([string]::IsNullOrWhiteSpace($InstallDir)) { $InstallDir = Get-DefaultInstallDir }
if ([string]::IsNullOrWhiteSpace($UserProfile)) { $UserProfile = $env:USERPROFILE }
if ([string]::IsNullOrWhiteSpace($UserSid)) {
  try { $UserSid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value } catch { $UserSid = "" }
}

function Get-ServiceState {
  $sc = Get-Command sc.exe -ErrorAction SilentlyContinue
  if (-not $sc) { return @{ installed = $false; state = "absent" } }
  $output = ""
  try { $output = (& $sc.Source query $ServiceId 2>&1 | Out-String) } catch { $output = [string]$_ }
  if ($output -match '(?i)does not exist' -or $output -match '\b1060\b') {
    return @{ installed = $false; state = "absent" }
  }
  $match = [regex]::Match($output, 'STATE\s*:\s*\d+\s+([A-Z_]+)')
  if (-not $match.Success) { return @{ installed = $false; state = "absent" } }
  $word = $match.Groups[1].Value.ToUpperInvariant()
  $state = "stopped"
  if ($word -eq "RUNNING") { $state = "running" }
  elseif ($word -eq "START_PENDING" -or $word -eq "CONTINUE_PENDING") { $state = "starting" }
  elseif ($word -eq "STOP_PENDING") { $state = "stopping" }
  return @{ installed = $true; state = $state }
}

function Test-LoginEnabled {
  try {
    $path = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run"
    if (-not (Test-Path -LiteralPath $path)) { return $false }
    $value = (Get-ItemProperty -LiteralPath $path -Name $RunValueName -ErrorAction SilentlyContinue).$RunValueName
    return -not [string]::IsNullOrWhiteSpace([string]$value)
  } catch {
    return $false
  }
}

function Set-LoginEnabled([bool]$Enabled) {
  $path = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run"
  if (-not (Test-Path -LiteralPath $path)) {
    New-Item -Path $path -Force | Out-Null
  }
  if ($Enabled) {
    $tray = Join-Path $InstallDir "DrivebayTray.exe"
    $cmd = ""
    if (Test-Path -LiteralPath $tray) {
      $cmd = '"' + $tray + '" --background'
    } else {
      $vbs = Join-Path $InstallDir "start-drivebay.vbs"
      $cmd = 'wscript.exe "' + $vbs + '"'
    }
    New-ItemProperty -LiteralPath $path -Name $RunValueName -Value $cmd -PropertyType String -Force | Out-Null
    if (-not [string]::IsNullOrWhiteSpace($UserSid)) {
      $hkUser = "Registry::HKEY_USERS\$UserSid\Software\Microsoft\Windows\CurrentVersion\Run"
      if (Test-Path -LiteralPath $hkUser) {
        New-ItemProperty -LiteralPath $hkUser -Name $RunValueName -Value $cmd -PropertyType String -Force | Out-Null
      }
    }
  } else {
    try { Remove-ItemProperty -LiteralPath $path -Name $RunValueName -ErrorAction SilentlyContinue } catch {}
    if (-not [string]::IsNullOrWhiteSpace($UserSid)) {
      $hkUser = "Registry::HKEY_USERS\$UserSid\Software\Microsoft\Windows\CurrentVersion\Run"
      if (Test-Path -LiteralPath $hkUser) {
        try { Remove-ItemProperty -LiteralPath $hkUser -Name $RunValueName -ErrorAction SilentlyContinue } catch {}
      }
    }
  }
}

function Get-CurrentMode {
  $svc = Get-ServiceState
  if ($svc.installed) { return "service" }
  if (Test-LoginEnabled) { return "login" }
  return "off"
}

function Write-StartupFile([string]$SavedMode) {
  New-Item -ItemType Directory -Force -Path $HomeDir | Out-Null
  $payload = @{
    mode = $SavedMode
    userSid = $UserSid
    userProfile = $UserProfile
    home = $HomeDir
    installDir = $InstallDir
    account = $Account
    updatedAt = [DateTime]::UtcNow.ToString("o")
  }
  $file = Join-Path $HomeDir "startup.json"
  $utf8 = New-Object System.Text.UTF8Encoding $false
  [System.IO.File]::WriteAllText($file, (($payload | ConvertTo-Json -Depth 4) + "`n"), $utf8)
}

function Get-StatusObject([string]$ErrorText) {
  $svc = Get-ServiceState
  $login = Test-LoginEnabled
  $mode = "off"
  if ($svc.installed) { $mode = "service" }
  elseif ($login) { $mode = "login" }
  $obj = @{
    ok = [string]::IsNullOrWhiteSpace($ErrorText)
    mode = $mode
    loginEnabled = $login
    serviceInstalled = [bool]$svc.installed
    serviceRunning = ($svc.state -eq "running")
    serviceState = $svc.state
    home = $HomeDir
    installDir = $InstallDir
    cancelled = $false
  }
  if (-not [string]::IsNullOrWhiteSpace($ErrorText)) { $obj.error = $ErrorText; $obj.ok = $false }
  return $obj
}

function Request-Elevation {
  $shell = Get-Command powershell.exe -ErrorAction SilentlyContinue
  if (-not $shell) { throw "powershell.exe was not found." }
  $argList = New-Object System.Collections.Generic.List[string]
  [void]$argList.Add("-NoProfile")
  [void]$argList.Add("-ExecutionPolicy")
  [void]$argList.Add("Bypass")
  [void]$argList.Add("-File")
  [void]$argList.Add($PSCommandPath)
  [void]$argList.Add("-Mode")
  [void]$argList.Add($Mode)
  if (-not [string]::IsNullOrWhiteSpace($HomeDir)) { [void]$argList.Add("-HomeDir"); [void]$argList.Add($HomeDir) }
  if (-not [string]::IsNullOrWhiteSpace($InstallDir)) { [void]$argList.Add("-InstallDir"); [void]$argList.Add($InstallDir) }
  if (-not [string]::IsNullOrWhiteSpace($UserSid)) { [void]$argList.Add("-UserSid"); [void]$argList.Add($UserSid) }
  if (-not [string]::IsNullOrWhiteSpace($UserProfile)) { [void]$argList.Add("-UserProfile"); [void]$argList.Add($UserProfile) }
  if (-not [string]::IsNullOrWhiteSpace($Account)) { [void]$argList.Add("-Account"); [void]$argList.Add($Account) }
  [void]$argList.Add("-Elevated")
  if ($Uninstall) { [void]$argList.Add("-Uninstall") }
  try {
    $proc = Start-Process -FilePath $shell.Source -Verb RunAs -Wait -PassThru -ArgumentList $argList.ToArray()
    if ($null -eq $proc) { return 1223 }
    return $proc.ExitCode
  } catch {
    return 1223
  }
}

function Get-WinswExe {
  $windowsDir = Join-Path $InstallDir "windows"
  New-Item -ItemType Directory -Force -Path $windowsDir | Out-Null
  $exe = Join-Path $windowsDir "DrivebayService.exe"
  if (Test-Path -LiteralPath $exe) { return $exe }
  $bundled = @(
    (Join-Path $windowsDir "WinSW.NET461.exe"),
    (Join-Path $windowsDir "WinSW.exe"),
    (Join-Path $windowsDir "winsw.exe")
  )
  foreach ($candidate in $bundled) {
    if (Test-Path -LiteralPath $candidate) {
      Copy-Item -LiteralPath $candidate -Destination $exe -Force
      return $exe
    }
  }
  $tmp = Join-Path $env:TEMP ("WinSW-" + $WinswVersion + ".exe")
  Write-Host "Downloading WinSW $WinswVersion."
  [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
  Invoke-WebRequest -Uri $WinswUrl -OutFile $tmp -UseBasicParsing
  $hash = (Get-FileHash -LiteralPath $tmp -Algorithm SHA256).Hash.ToLowerInvariant()
  if ($hash -ne $WinswSha256) {
    Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
    throw "WinSW checksum mismatch ($hash)."
  }
  Copy-Item -LiteralPath $tmp -Destination $exe -Force
  Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
  return $exe
}

function Write-WinswXml {
  $node = Join-Path $InstallDir "runtime\node.exe"
  $launcher = Join-Path $InstallDir "launcher.mjs"
  if (-not (Test-Path -LiteralPath $node)) { throw "Drivebay's bundled runtime is missing: $node" }
  if (-not (Test-Path -LiteralPath $launcher)) { throw "Drivebay's launcher is missing: $launcher" }
  $localAppData = if ($UserProfile) { Join-Path $UserProfile "AppData\Local" } else { $env:LOCALAPPDATA }
  $homeDrive = ""
  $homePath = ""
  if ($UserProfile -match '^([A-Za-z]:)(.*)$') { $homeDrive = $Matches[1]; $homePath = $Matches[2] }
  function Esc([string]$Value) {
    return (($Value -replace '&', '&amp;') -replace '<', '&lt;' -replace '>', '&gt;' -replace '"', '&quot;')
  }
  $lines = New-Object System.Collections.Generic.List[string]
  [void]$lines.Add("<service>")
  [void]$lines.Add("  <id>$ServiceId</id>")
  [void]$lines.Add("  <name>$ServiceId</name>")
  [void]$lines.Add("  <description>Drivebay file server. Starts at Windows boot, even when no one is signed in.</description>")
  [void]$lines.Add("  <executable>" + (Esc $node) + "</executable>")
  [void]$lines.Add("  <arguments>" + (Esc ('"' + $launcher + '"')) + "</arguments>")
  [void]$lines.Add("  <workingdirectory>" + (Esc $InstallDir) + "</workingdirectory>")
  [void]$lines.Add("  <stopparentprocessfirst>true</stopparentprocessfirst>")
  [void]$lines.Add("  <stoptimeout>15sec</stoptimeout>")
  [void]$lines.Add("  <startmode>Automatic</startmode>")
  [void]$lines.Add("  <delayedAutoStart>true</delayedAutoStart>")
  [void]$lines.Add('  <env name="DRIVEBAY_HOME" value="' + (Esc $HomeDir) + '"/>')
  [void]$lines.Add('  <env name="DRIVEBAY_NO_BROWSER" value="1"/>')
  [void]$lines.Add('  <env name="DRIVEBAY_SERVICE" value="1"/>')
  if ($UserProfile) { [void]$lines.Add('  <env name="USERPROFILE" value="' + (Esc $UserProfile) + '"/>') }
  if ($localAppData) { [void]$lines.Add('  <env name="LOCALAPPDATA" value="' + (Esc $localAppData) + '"/>') }
  if ($homeDrive) { [void]$lines.Add('  <env name="HOMEDRIVE" value="' + (Esc $homeDrive) + '"/>') }
  if ($homePath) { [void]$lines.Add('  <env name="HOMEPATH" value="' + (Esc $homePath) + '"/>') }
  [void]$lines.Add("  <logpath>" + (Esc $HomeDir) + "</logpath>")
  [void]$lines.Add('  <log mode="roll-by-size">')
  [void]$lines.Add("    <sizeThreshold>10240</sizeThreshold>")
  [void]$lines.Add("    <keepFiles>8</keepFiles>")
  [void]$lines.Add("  </log>")
  [void]$lines.Add('  <onfailure action="restart" delay="5 sec"/>')
  [void]$lines.Add('  <onfailure action="restart" delay="10 sec"/>')
  [void]$lines.Add('  <onfailure action="restart" delay="30 sec"/>')
  [void]$lines.Add("  <resetfailure>1 hour</resetfailure>")
  [void]$lines.Add("</service>")
  $xmlPath = Join-Path $InstallDir "windows\DrivebayService.xml"
  New-Item -ItemType Directory -Force -Path (Split-Path -Parent $xmlPath) | Out-Null
  $utf8 = New-Object System.Text.UTF8Encoding $false
  [System.IO.File]::WriteAllText($xmlPath, (($lines -join "`r`n") + "`r`n"), $utf8)
  return $xmlPath
}

function Stop-UserServer {
  $node = Join-Path $InstallDir "runtime\node.exe"
  $launcher = Join-Path $InstallDir "launcher.mjs"
  if ((Test-Path -LiteralPath $node) -and (Test-Path -LiteralPath $launcher)) {
    try {
      $p = Start-Process -FilePath $node -ArgumentList @($launcher, "--stop") -Wait -PassThru -WindowStyle Hidden
      if ($p) { Start-Sleep -Milliseconds 200 }
    } catch {
    }
  }
}

function Set-ServiceRecovery {
  $sc = Get-Command sc.exe -ErrorAction SilentlyContinue
  if (-not $sc) { return }
  & $sc.Source failure $ServiceId reset= 86400 actions= restart/5000/restart/10000/restart/30000 1>$null 2>$null
  & $sc.Source failureflag $ServiceId 1 1>$null 2>$null
  & $sc.Source config $ServiceId start= auto 1>$null 2>$null
}

function Grant-ServiceControl {
  if ([string]::IsNullOrWhiteSpace($UserSid)) { return }
  $sc = Get-Command sc.exe -ErrorAction SilentlyContinue
  if (-not $sc) { return }
  # SY and BA keep full control. The installing user may start, stop, and query.
  $sd = "D:(A;;CCLCSWRPWPDTLOCRRC;;;SY)(A;;CCDCLCSWRPWPDTLOCRSDRCWDWO;;;BA)(A;;RPWPDTRC;;;$UserSid)"
  & $sc.Source sdset $ServiceId $sd 1>$null 2>$null
}

function Install-DrivebayService {
  New-Item -ItemType Directory -Force -Path $HomeDir | Out-Null
  New-Item -ItemType Directory -Force -Path (Join-Path $HomeDir "data") | Out-Null
  Set-LoginEnabled $false
  Stop-UserServer
  $exe = Get-WinswExe
  Write-WinswXml | Out-Null
  $state = Get-ServiceState
  if ($state.installed) {
    try { & $exe stop 1>$null 2>$null } catch {}
    Start-Sleep -Milliseconds 400
    try { & $exe uninstall 1>$null 2>$null } catch {}
    Start-Sleep -Milliseconds 400
  }
  & $exe install
  if ($LASTEXITCODE -ne 0) { throw "WinSW could not install the Drivebay service ($LASTEXITCODE)." }
  Set-ServiceRecovery
  Grant-ServiceControl
  & $exe start
  if ($LASTEXITCODE -ne 0) {
    $sc = Get-Command sc.exe -ErrorAction SilentlyContinue
    if ($sc) { & $sc.Source start $ServiceId 1>$null 2>$null }
  }
}

function Remove-DrivebayService {
  $exe = Join-Path $InstallDir "windows\DrivebayService.exe"
  $state = Get-ServiceState
  if ($state.installed) {
    if (Test-Path -LiteralPath $exe) {
      try { & $exe stop 1>$null 2>$null } catch {}
      Start-Sleep -Milliseconds 500
      try { & $exe uninstall 1>$null 2>$null } catch {}
    }
    $sc = Get-Command sc.exe -ErrorAction SilentlyContinue
    if ($sc) {
      & $sc.Source stop $ServiceId 1>$null 2>$null
      Start-Sleep -Milliseconds 400
      & $sc.Source delete $ServiceId 1>$null 2>$null
    }
  }
}

function Invoke-ServiceControl([string]$Action) {
  $exe = Join-Path $InstallDir "windows\DrivebayService.exe"
  if (Test-Path -LiteralPath $exe) {
    & $exe $Action
    return $LASTEXITCODE
  }
  $sc = Get-Command sc.exe -ErrorAction SilentlyContinue
  if (-not $sc) { throw "sc.exe was not found." }
  if ($Action -eq "restart") {
    & $sc.Source stop $ServiceId 1>$null 2>$null
    Start-Sleep -Seconds 2
    & $sc.Source start $ServiceId
    return $LASTEXITCODE
  }
  & $sc.Source $Action $ServiceId
  return $LASTEXITCODE
}

function Need-AdminForMode([string]$Target) {
  if ($Uninstall) { return $true }
  $svc = Get-ServiceState
  if ($Target -eq "service" -or $Target -eq "stop-service" -or $Target -eq "start-service" -or $Target -eq "restart-service") { return $true }
  if ($svc.installed -and ($Target -eq "off" -or $Target -eq "login")) { return $true }
  return $false
}

try {
  if ($Mode -eq "status") {
    Write-Result (Get-StatusObject "")
    exit 0
  }

  $target = $Mode
  if ($Uninstall) { $target = "off" }

  if ((Need-AdminForMode $target) -and -not (Test-IsAdmin)) {
    $code = Request-Elevation
    if ($code -eq 1223) {
      $cancelled = Get-StatusObject "The administrator prompt was cancelled. The startup setting was not changed."
      $cancelled.cancelled = $true
      Write-Result $cancelled
      exit 1223
    }
    # Re-read after the elevated process finishes.
    $after = Get-StatusObject ""
    if ($code -ne 0 -and $after.mode -ne $target) {
      $after.ok = $false
      $after.error = "The startup helper exited with code $code."
    }
    Write-Result $after
    exit $code
  }

  if ($Mode -eq "stop-service") {
    Invoke-ServiceControl "stop" | Out-Null
    Write-Result (Get-StatusObject "")
    exit 0
  }
  if ($Mode -eq "start-service") {
    Invoke-ServiceControl "start" | Out-Null
    Write-Result (Get-StatusObject "")
    exit 0
  }
  if ($Mode -eq "restart-service") {
    Invoke-ServiceControl "restart" | Out-Null
    Write-Result (Get-StatusObject "")
    exit 0
  }

  if ($target -eq "service") {
    Install-DrivebayService
    Write-StartupFile "service"
  } elseif ($target -eq "login") {
    Remove-DrivebayService
    Set-LoginEnabled $true
    Write-StartupFile "login"
  } else {
    Remove-DrivebayService
    Set-LoginEnabled $false
    Write-StartupFile "off"
  }

  Write-Result (Get-StatusObject "")
  exit 0
} catch {
  $message = $_.Exception.Message
  if (-not $message) { $message = "$_" }
  Write-Result (Get-StatusObject $message)
  exit 1
}
