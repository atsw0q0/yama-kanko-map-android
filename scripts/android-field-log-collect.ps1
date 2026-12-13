<#
.SYNOPSIS
  Collects everything needed to analyze a field session (e.g. a hike) from an Android device via adb.

.DESCRIPTION
  Run this AFTER returning home and BEFORE charging the phone
  (battery history may be reset after a full charge).

  Output (under OutDir/<timestamp>/):
    device_info.txt     : model, Android version, uptime, battery state, standby bucket, battery whitelist
    exit-info.txt       : dumpsys activity exit-info <package>  (why each process ended: KILL UID, LOW_MEMORY, ...)
    batterystats.txt    : dumpsys batterystats --history  (GPS on/off, Doze, screen, process start/kill with times)
    deviceidle.txt      : dumpsys deviceidle
    power.txt           : dumpsys power
    location.txt        : dumpsys location
    logcat_all.txt      : logcat -d -b all  (only the last few hours remain on the device)
    logcat_events.txt   : logcat -d -b events  (am_kill, am_proc_died, am_proc_start, ...)
    applogs/            : the app's own field logs (Android/data/<package>/files/logs)
    bugreport.zip       : full bug report (unless -SkipBugreport). Takes a few minutes.

  Read-only: this script does not change any device or app setting.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\android-field-log-collect.ps1
  powershell -ExecutionPolicy Bypass -File .\android-field-log-collect.ps1 -SkipBugreport
#>
param(
  [string]$Package = "com.example.yama_kanko_map_android",
  [string]$OutDir = ".\field_logs",
  [string]$Serial = "",
  [switch]$SkipBugreport
)

$ErrorActionPreference = "Continue"

# ---- adb ----
$adb = (Get-Command adb -ErrorAction SilentlyContinue)
if ($null -ne $adb) {
  $adb = $adb.Source
} else {
  $adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
}
if (-not (Test-Path $adb)) {
  Write-Error "adb not found. Add platform-tools to PATH."
  exit 1
}

$serialArgs = @()
if ($Serial -ne "") { $serialArgs = @("-s", $Serial) }

function Invoke-Adb {
  param([string[]]$AdbArgs)
  $all = $serialArgs + $AdbArgs
  try {
    $out = & $adb @all 2>&1
    return ($out | ForEach-Object { "$_" })
  } catch {
    return @("ADB_ERROR: $_")
  }
}

# Saves the text output of an adb command to a UTF-8 file
function Save-Adb {
  param([string]$Name, [string[]]$AdbArgs)
  $path = Join-Path $runDir $Name
  Write-Host ("  {0,-20} <- adb {1}" -f $Name, ($AdbArgs -join " "))
  Invoke-Adb $AdbArgs | Out-File -FilePath $path -Encoding utf8
}

# ---- device check ----
$devices = Invoke-Adb @("devices") | Where-Object { $_ -match "\tdevice$" }
if (@($devices).Count -eq 0) {
  Write-Error "No device connected (adb devices)."
  exit 1
}
if (@($devices).Count -gt 1 -and $Serial -eq "") {
  Write-Error "Multiple devices connected. Specify -Serial <serial>."
  exit 1
}

# ---- charge warning ----
$battery = Invoke-Adb @("shell", "dumpsys", "battery")
$level = ($battery | Where-Object { $_ -match "^\s*level:" } | Select-Object -First 1) -replace "[^\d]", ""
$powered = @($battery | Where-Object { $_ -match "(AC|USB|Wireless) powered: true" }).Count -gt 0
Write-Host "Battery level: $level%  charging: $powered"
if ($powered) {
  Write-Host "WARNING: the phone is charging. Battery history may be reset after a full charge. Unplug it if possible." -ForegroundColor Yellow
}

# ---- output ----
$runDir = Join-Path $OutDir (Get-Date -Format "yyyyMMdd_HHmmss")
New-Item -ItemType Directory -Force -Path $runDir | Out-Null
Write-Host "Saving to $runDir"

# ---- device info ----
$info = @()
$info += "=== collected: $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') (PC time) ==="
$info += "device time: " + ((Invoke-Adb @("shell", "date")) -join "")
$info += "package: $Package"
$info += "model: " + ((Invoke-Adb @("shell", "getprop", "ro.product.manufacturer")) -join "") + " " + ((Invoke-Adb @("shell", "getprop", "ro.product.model")) -join "")
$info += "android: " + ((Invoke-Adb @("shell", "getprop", "ro.build.version.release")) -join "") + " (API " + ((Invoke-Adb @("shell", "getprop", "ro.build.version.sdk")) -join "") + ")"
$info += "uptime: " + ((Invoke-Adb @("shell", "uptime")) -join "")
$info += "standby bucket (5=EXEMPTED,10=ACTIVE,20=WORKING_SET,30=FREQUENT,40=RARE,45=RESTRICTED): " + ((Invoke-Adb @("shell", "am", "get-standby-bucket", $Package)) -join "")
$wl = Invoke-Adb @("shell", "dumpsys", "deviceidle", "whitelist") | Where-Object { $_ -match [regex]::Escape($Package) }
$info += "battery optimization whitelist (Unrestricted): " + ($(if (@($wl).Count -gt 0) { $wl -join " " } else { "not listed (Optimized)" }))
$info += "processes now:"
$info += Invoke-Adb @("shell", "ps", "-A", "-o", "PID,RSS,NAME") | Where-Object { $_ -match [regex]::Escape($Package) }
$info += ""
$info += "=== dumpsys battery ==="
$info += $battery
$info | Out-File -FilePath (Join-Path $runDir "device_info.txt") -Encoding utf8
Write-Host "  device_info.txt"

# ---- system records ----
Save-Adb "exit-info.txt"     @("shell", "dumpsys", "activity", "exit-info", $Package)
Save-Adb "batterystats.txt"  @("shell", "dumpsys", "batterystats", "--history")
Save-Adb "deviceidle.txt"    @("shell", "dumpsys", "deviceidle")
Save-Adb "power.txt"         @("shell", "dumpsys", "power")
Save-Adb "location.txt"      @("shell", "dumpsys", "location")
Save-Adb "logcat_events.txt" @("logcat", "-d", "-b", "events", "-v", "threadtime")
Save-Adb "logcat_all.txt"    @("logcat", "-d", "-b", "all", "-v", "threadtime")

# ---- app field logs ----
$remoteDir = "/sdcard/Android/data/$Package/files/logs"
$localApp = Join-Path $runDir "applogs"
New-Item -ItemType Directory -Force -Path $localApp | Out-Null
Write-Host "  applogs/            <- $remoteDir"
$pull = Invoke-Adb @("pull", $remoteDir, $localApp)
$pulled = @(Get-ChildItem -Path $localApp -Recurse -File -ErrorAction SilentlyContinue)
if ($pulled.Count -eq 0) {
  # Fallback for debuggable builds: read the files as the app's own user
  Write-Host "    adb pull failed ($($pull -join ' ')). Trying run-as..." -ForegroundColor Yellow
  $names = Invoke-Adb @("shell", "run-as", $Package, "ls", $remoteDir) | Where-Object { $_ -match "\.log" }
  foreach ($n in $names) {
    $n = $n.Trim()
    $dest = Join-Path $localApp $n
    # cmd redirection keeps the bytes as-is (PowerShell 5.1 would re-encode them)
    $serialCmd = ""
    if ($Serial -ne "") { $serialCmd = "-s $Serial " }
    cmd /c "`"$adb`" $serialCmd exec-out run-as $Package cat $remoteDir/$n > `"$dest`""
  }
  $pulled = @(Get-ChildItem -Path $localApp -Recurse -File -ErrorAction SilentlyContinue)
}
Write-Host "    $($pulled.Count) app log file(s)"

# ---- bugreport ----
if (-not $SkipBugreport) {
  Write-Host "  bugreport.zip       <- adb bugreport (takes a few minutes)"
  & $adb @($serialArgs + @("bugreport", (Join-Path $runDir "bugreport.zip"))) | Out-Null
}

Write-Host ""
Write-Host "Done: $runDir"
Write-Host "Start with: applogs/*.log (timeline), exit-info.txt (why it stopped), batterystats.txt (GPS / Doze / screen around that time)."
