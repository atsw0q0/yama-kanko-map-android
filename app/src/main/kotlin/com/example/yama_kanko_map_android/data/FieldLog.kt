package com.example.yama_kanko_map_android.data

import android.Manifest
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 山行中（adb もネットも無い状態）に、何が起きたかを端末内のファイルに残すためのログ。
 *
 * 保存先: Android/data/<package>/files/logs/yyyyMMdd_<process>.log
 *   - プロセスごとに別ファイル（UI = main、記録 Service = tracker）。2つのプロセスが同じファイルに書いて衝突しないようにする
 *   - 1行ずつ追記して、その都度ファイルを閉じる。プロセスが kill されても、書いた行は残る
 *   - 1ファイルが MAX_FILE_BYTES を超えたら .old に退避して書き直す
 *
 * 帰宅後に adb で回収する: scripts/android-field-log-collect.ps1
 */
object FieldLog {
  private const val MAX_FILE_BYTES = 8L * 1024 * 1024
  private const val PREFS_NAME = "field_log_prefs"
  private const val KEY_LAST_EXIT_TS = "last_logged_exit_timestamp"

  private val lock = Any()
  private val lineTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
  private val fileDate = SimpleDateFormat("yyyyMMdd", Locale.US)

  @Volatile private var dir: File? = null
  @Volatile private var processTag: String = "unknown"

  /** Application.onCreate から1回呼ぶ（全プロセスで呼ばれる） */
  fun init(context: Context) {
    val appContext = context.applicationContext
    dir = (appContext.getExternalFilesDir("logs") ?: File(appContext.filesDir, "logs")).apply { mkdirs() }
    val name = currentProcessName(appContext)
    processTag = if (name.contains(':')) name.substringAfter(':') else "main"
  }

  fun i(tag: String, message: String) = write("I", tag, message)

  fun w(tag: String, message: String, t: Throwable? = null) =
    write("W", tag, if (t == null) message else "$message : ${t.javaClass.name}: ${t.message}")

  fun e(tag: String, message: String, t: Throwable? = null) =
    write("E", tag, if (t == null) message else "$message\n${android.util.Log.getStackTraceString(t)}")

  private fun write(level: String, tag: String, message: String) {
    val d = dir ?: return
    try {
      synchronized(lock) {
        val now = Date()
        val file = File(d, "${fileDate.format(now)}_$processTag.log")
        if (file.length() > MAX_FILE_BYTES) {
          val old = File(d, file.name + ".old")
          old.delete()
          file.renameTo(old)
        }
        val line = "${lineTime.format(now)} pid=${Process.myPid()} $level/$tag: $message\n"
        FileOutputStream(file, true).use { it.write(line.toByteArray(Charsets.UTF_8)) }
      }
    } catch (_: Exception) {
      // ログの失敗でアプリを止めない
    }
    // adb がつながっているときは logcat でも見られるようにする
    android.util.Log.println(if (level == "E") android.util.Log.ERROR else android.util.Log.INFO, "FieldLog/$tag", message)
  }

  /** 未処理の例外（クラッシュ）を、プロセスが落ちる前にファイルへ書く */
  fun installCrashHandler() {
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
      e("Crash", "uncaught exception on thread=${thread.name}", throwable)
      previous?.uncaughtException(thread, throwable)
    }
  }

  /**
   * 端末とアプリの状態を1行にまとめる。生存確認（heartbeat）で使う。
   * Debug.getPss() は数ミリ秒かかるので、数分おき程度で呼ぶ。
   */
  fun snapshot(context: Context): String {
    val sb = StringBuilder()
    try {
      sb.append("pssKB=").append(Debug.getPss())

      val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
      sb.append(" battery=").append(bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)).append('%')
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) sb.append(" charging=").append(bm.isCharging)

      val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
      sb.append(" screenOn=").append(pm.isInteractive)
      sb.append(" powerSave=").append(pm.isPowerSaveMode)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        sb.append(" doze=").append(pm.isDeviceIdleMode)
        sb.append(" batteryOptIgnored=").append(pm.isIgnoringBatteryOptimizations(context.packageName))
      }

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        sb.append(" standbyBucket=").append(usm.appStandbyBucket)
      }

      val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) sb.append(" locationOn=").append(lm.isLocationEnabled)
      sb.append(" gpsProvider=").append(lm.isProviderEnabled(LocationManager.GPS_PROVIDER))

      sb.append(" fine=").append(granted(context, Manifest.permission.ACCESS_FINE_LOCATION))
      sb.append(" coarse=").append(granted(context, Manifest.permission.ACCESS_COARSE_LOCATION))
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        sb.append(" background=").append(granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION))
      }

      sb.append(" recordingPref=").append(RecordingPreferences.isRecording(context))
    } catch (ex: Exception) {
      sb.append(" snapshotError=").append(ex.javaClass.simpleName)
    }
    return sb.toString()
  }

  /**
   * 前回このログに書いた後に増えた「プロセスの終了記録（ApplicationExitInfo）」を書き出す。
   * UI プロセスの起動時に呼ぶ。kill された理由は、次にアプリを開いたこのタイミングで分かる。
   */
  fun logNewExitInfos(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
    try {
      val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      val lastTs = prefs.getLong(KEY_LAST_EXIT_TS, 0L)
      val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
      val infos = am.getHistoricalProcessExitReasons(context.packageName, 0, 16)
        .filter { it.timestamp > lastTs }
        .sortedBy { it.timestamp }
      if (infos.isEmpty()) {
        i("ExitInfo", "no new exit records")
        return
      }
      infos.forEach { info ->
        i(
          "ExitInfo",
          "time=${lineTime.format(Date(info.timestamp))} process=${info.processName} pid=${info.pid} " +
            "reason=${info.reason}(${reasonName(info.reason)}) status=${info.status} importance=${info.importance} " +
            "pssKB=${info.pss} rssKB=${info.rss} description=${info.description}"
        )
      }
      prefs.edit().putLong(KEY_LAST_EXIT_TS, infos.last().timestamp).commit()
    } catch (ex: Exception) {
      w("ExitInfo", "failed to read exit infos", ex)
    }
  }

  private fun reasonName(reason: Int): String = when (reason) {
    ApplicationExitInfo.REASON_UNKNOWN -> "UNKNOWN"
    ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
    ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
    ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
    ApplicationExitInfo.REASON_CRASH -> "CRASH"
    ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
    ApplicationExitInfo.REASON_ANR -> "ANR"
    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
    ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
    ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
    ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
    ApplicationExitInfo.REASON_OTHER -> "OTHER"
    else -> "?"
  }

  private fun granted(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

  private fun currentProcessName(context: Context): String {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return Application.getProcessName()
    return try {
      File("/proc/self/cmdline").readText().trim { it <= ' ' || it == '\u0000' }
    } catch (_: Exception) {
      context.packageName
    }
  }
}
