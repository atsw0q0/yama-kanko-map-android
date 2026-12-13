package com.example.yama_kanko_map_android

import android.app.Application
import android.content.ComponentCallbacks2
import com.example.yama_kanko_map_android.data.FieldLog

/**
 * UI プロセスと :tracker プロセスの両方で、最初に1回ずつ呼ばれる。
 * プロセスの起動（＝ kill の後の再起動も含む）とメモリ警告を、山行ログに残す。
 */
class YamaKankoApp : Application() {
  override fun onCreate() {
    super.onCreate()
    FieldLog.init(this)
    FieldLog.installCrashHandler()
    FieldLog.i("Process", "process start ${FieldLog.snapshot(this)}")
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    // 画面を消したときの UI_HIDDEN(20) などは毎回来るので、メモリ不足を示すものだけ残す
    if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return
    FieldLog.w("Memory", "onTrimMemory level=$level ${FieldLog.snapshot(this)}")
  }

  @Deprecated("Deprecated in Java")
  override fun onLowMemory() {
    @Suppress("DEPRECATION")
    super.onLowMemory()
    FieldLog.w("Memory", "onLowMemory ${FieldLog.snapshot(this)}")
  }
}
