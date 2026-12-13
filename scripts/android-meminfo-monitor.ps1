<#
.SYNOPSIS
  Periodically records an Android app's memory (dumpsys meminfo) and process state via adb.

.DESCRIPTION
  For DurationMin minutes, samples at clock-aligned marks of IntervalSec (default 600s ->
  hh:10, hh:20, hh:30, hh:40, hh:50) and every BurstIntervalSec seconds within
  +/- BurstWindowMin minutes of every hh:00 (default hh:58:00 - hh:01:59). Records:
    - time, PID, whether the PID changed or disappeared (= process killed / restarted)
    - screen state (Awake / Asleep / Dozing)
    - whether the given service is running
    - App Summary of dumpsys meminfo (Java / Native / Code / Graphics, TOTAL PSS / RSS) in MB
  Output (under OutDir/<timestamp>/):
    - meminfo.csv       : one row per sample
    - raw/<time>.txt    : full dumpsys meminfo output per sample
    - start_info.txt    : device / standby bucket / battery whitelist / exit-info at start
    - exit-info_end.txt : exit-info at the end (and exit-info_<time>.txt when a kill is detected)

  Read-only: this script does not change any device or app setting.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\android-meminfo-monitor.ps1
  powershell -ExecutionPolicy Bypass -File .\android-meminfo-monitor.ps1 -DurationMin 120 -IntervalSec 600
  powershell -ExecutionPolicy Bypass -File .\android-meminfo-monitor.ps1 -DurationMin 2 -IntervalSec 20   # quick test
#>
param(
  [string]$Package = "com.example.yama_kanko_map_android",
  [string]$ServiceName = "LocationForegroundService",
  [double]$DurationMin = 120,
  [int]$IntervalSec = 600,
  [string]$OutDir = ".\meminfo_logs",
  [string]$Serial = "",
  # Dense sampling around every hh:00 (kills were observed at 09:00:01 / 13:00:01).
  # From hh:(60-BurstWindowMin):00 to hh:BurstWindowMin:00, sample every BurstIntervalSec. 0 disables.
  [int]$BurstWindowMin = 2,
  [int]$BurstIntervalSec = 15
)

# Continue: in Windows PowerShell 5.1, adb's stderr output must not abort the script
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

function Invoke-Adb {
  param([string[]]$AdbArgs)
  $all = @()
  if ($Serial -ne "") { $all += @("-s", $Serial) }
  $all += $AdbArgs
  try {
    $out = & $adb @all 2>&1
    return ($out | ForEach-Object { "$_" })
  } catch {
    return @("ADB_ERROR: $_")
  }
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

# ---- output ----
$runDir = Join-Path $OutDir (Get-Date -Format "yyyyMMdd_HHmmss")
$rawDir = Join-Path $runDir "raw"
New-Item -ItemType Directory -Force -Path $rawDir | Out-Null
$csv = Join-Path $runDir "meminfo.csv"
"time,burst,pid,pid_event,screen,service_running,java_mb,native_mb,code_mb,graphics_mb,total_pss_mb,total_rss_mb" |
  Out-File -FilePath $csv -Encoding utf8

# ---- start info ----
$startInfo = @()
$startInfo += "=== start: $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') ==="
$startInfo += "package: $Package"
$startInfo += "model: " + ((Invoke-Adb @("shell", "getprop", "ro.product.manufacturer")) -join "") + " " + ((Invoke-Adb @("shell", "getprop", "ro.product.model")) -join "")
$startInfo += "android: " + ((Invoke-Adb @("shell", "getprop", "ro.build.version.release")) -join "") + " (API " + ((Invoke-Adb @("shell", "getprop", "ro.build.version.sdk")) -join "") + ")"
$startInfo += "standby bucket (5=EXEMPTED,10=ACTIVE,20=WORKING_SET,30=FREQUENT,40=RARE,45=RESTRICTED): " + ((Invoke-Adb @("shell", "am", "get-standby-bucket", $Package)) -join "")
$wl = Invoke-Adb @("shell", "dumpsys", "deviceidle", "whitelist") | Where-Object { $_ -match [regex]::Escape($Package) }
$startInfo += "battery optimization whitelist (Unrestricted): " + ($(if (@($wl).Count -gt 0) { $wl -join " " } else { "not listed (Optimized)" }))
$startInfo += ""
$startInfo += "=== exit-info at start ==="
$startInfo += Invoke-Adb @("shell", "dumpsys", "activity", "exit-info", $Package)
$startInfo | Out-File -FilePath (Join-Path $runDir "start_info.txt") -Encoding utf8

# ---- helpers ----
function Get-ScreenState {
  $line = Invoke-Adb @("shell", "dumpsys", "power") | Where-Object { $_ -match "mWakefulness=" } | Select-Object -First 1
  if ($line -match "mWakefulness=(\w+)") { return $Matches[1] }
  return "unknown"
}

function Get-ServiceRunning {
  $out = Invoke-Adb @("shell", "dumpsys", "activity", "services", $Package)
  if (@($out | Where-Object { $_ -match [regex]::Escape($ServiceName) }).Count -gt 0) { return "yes" }
  return "no"
}

function Get-Pid {
  $p = (Invoke-Adb @("shell", "pidof", $Package)) -join " "
  $p = $p.Trim()
  if ($p -match "^\d+( \d+)*$") { return $p }
  return ""
}

function Test-InBurstWindow([datetime]$t) {
  if ($BurstWindowMin -le 0) { return $false }
  return ($t.Minute -ge (60 - $BurstWindowMin)) -or ($t.Minute -lt $BurstWindowMin)
}

# Seconds to sleep until the next sample:
#   inside the window  -> BurstIntervalSec
#   outside the window -> next clock-aligned mark of IntervalSec (600 -> hh:10, hh:20, ... hh:50),
#                         but wake up exactly when the next window starts (hh:58:00)
function Get-NextSleepSec([datetime]$t) {
  if (Test-InBurstWindow $t) { return $BurstIntervalSec }
  $secOfDay = [int][math]::Floor($t.TimeOfDay.TotalSeconds)
  $untilAligned = $IntervalSec - ($secOfDay % $IntervalSec)
  if ($untilAligned -lt 1) { $untilAligned = $IntervalSec }
  if ($BurstWindowMin -le 0) { return $untilAligned }
  $nextHour = $t.Date.AddHours($t.Hour + 1)
  $windowStart = $nextHour.AddMinutes(-$BurstWindowMin)
  $untilWindow = [int][math]::Ceiling(($windowStart - $t).TotalSeconds)
  if ($untilWindow -lt 1) { $untilWindow = 1 }
  return [math]::Min($untilAligned, $untilWindow)
}

function ConvertTo-Mb([string]$kb) {
  if ($kb -eq "") { return "" }
  return [math]::Round([double]$kb / 1024, 1)
}

# ---- loop ----
$endTime = (Get-Date).AddMinutes($DurationMin)
$prevPid = $null
$sample = 0

Write-Host "Logging to $runDir"
Write-Host "Package=$Package Interval=${IntervalSec}s Duration=${DurationMin}min (until $($endTime.ToString('HH:mm:ss')))"
Write-Host "Burst: every ${BurstIntervalSec}s within +/-${BurstWindowMin}min of hh:00"
Write-Host "Keep the screen OFF and recording ON. Ctrl+C to stop early."
Write-Host ""

while ($true) {
  $sample++
  $now = Get-Date
  $ts = $now.ToString("HH:mm:ss")
  $pidNow = Get-Pid

  $pidEvent = ""
  if ($null -ne $prevPid) {
    if ($pidNow -eq "" -and $prevPid -ne "") { $pidEvent = "GONE" }
    elseif ($pidNow -ne "" -and $prevPid -eq "") { $pidEvent = "STARTED" }
    elseif ($pidNow -ne $prevPid) { $pidEvent = "CHANGED" }
  }

  $screen = Get-ScreenState
  $svc = Get-ServiceRunning

  $java = ""; $native = ""; $code = ""; $gfx = ""; $pss = ""; $rss = ""
  if ($pidNow -ne "") {
    $mem = Invoke-Adb @("shell", "dumpsys", "meminfo", $Package)
    $mem | Out-File -FilePath (Join-Path $rawDir ($now.ToString("HHmmss") + ".txt")) -Encoding utf8
    foreach ($l in $mem) {
      if ($l -match "^\s*Java Heap:\s+(\d+)\s+(\d+)") { $java = ConvertTo-Mb $Matches[2] }
      elseif ($l -match "^\s*Native Heap:\s+(\d+)\s+(\d+)") { $native = ConvertTo-Mb $Matches[2] }
      elseif ($l -match "^\s*Code:\s+(\d+)\s+(\d+)") { $code = ConvertTo-Mb $Matches[2] }
      elseif ($l -match "^\s*Graphics:\s+(\d+)\s+(\d+)") { $gfx = ConvertTo-Mb $Matches[2] }
      elseif ($l -match "TOTAL PSS:\s+(\d+)\s+TOTAL RSS:\s+(\d+)") { $pss = ConvertTo-Mb $Matches[1]; $rss = ConvertTo-Mb $Matches[2] }
    }
  }

  $burst = ""
  if (Test-InBurstWindow $now) { $burst = "burst" }
  "$ts,$burst,$pidNow,$pidEvent,$screen,$svc,$java,$native,$code,$gfx,$pss,$rss" | Out-File -FilePath $csv -Append -Encoding utf8
  Write-Host ("[{0}] #{1} {2} pid={3} {4} screen={5} service={6} RSS={7}MB (Native={8} Graphics={9} Java={10})" -f $ts, $sample, $burst, $pidNow, $pidEvent, $screen, $svc, $rss, $native, $gfx, $java)

  if ($pidEvent -eq "GONE" -or $pidEvent -eq "CHANGED") {
    Write-Host "  !! Process killed or restarted. Saving exit-info." -ForegroundColor Yellow
    Invoke-Adb @("shell", "dumpsys", "activity", "exit-info", $Package) |
      Out-File -FilePath (Join-Path $runDir ("exit-info_" + $now.ToString("HHmmss") + ".txt")) -Encoding utf8
  }

  $prevPid = $pidNow
  $sleepSec = Get-NextSleepSec (Get-Date)
  if ((Get-Date).AddSeconds($sleepSec) -gt $endTime) { break }
  Start-Sleep -Seconds $sleepSec
}

Invoke-Adb @("shell", "dumpsys", "activity", "exit-info", $Package) |
  Out-File -FilePath (Join-Path $runDir "exit-info_end.txt") -Encoding utf8

Write-Host ""
Write-Host "Done. CSV: $csv"
Write-Host "Check exit-info_end.txt for kills (reason / timestamp) during the run."
