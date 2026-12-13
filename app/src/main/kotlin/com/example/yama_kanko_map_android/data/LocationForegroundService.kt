package com.example.yama_kanko_map_android.data

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.Build
import android.os.Environment
import android.os.IBinder
import androidx.compose.runtime.mutableStateListOf
import androidx.core.app.NotificationCompat
import androidx.core.util.AtomicFile
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationAvailability
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class Spot(val name: String, val lat: Double, val lng: Double)

/**
 * 軌跡の保持と保存。
 *
 * B3（Service の別プロセス化）以降、この object は「UI プロセス」と「:tracker プロセス」に
 * 1つずつ別々に存在する（メモリは共有されない）。役割は次のとおり。
 *   - :tracker プロセス（LocationForegroundService）: 唯一の書き手。addPoint で追加し、ファイルへ保存する
 *   - UI プロセス（MainScreen）: 読み手。reloadFromDisk でファイルから読み直して表示する
 * 両プロセスをつなぐのは TEMP_FILE_NAME のファイルだけ。
 */
object WalkedPathManager {
  val trackPoints = mutableStateListOf<TrackPoint>()
  private const val TEMP_FILE_NAME = "active_recording_path.json"

  // 保存は1本のスレッドで順番に行う（古いスナップショットが新しいものを上書きしないように）。
  // 書き込み待ちの間に来た保存要求は、最新のスナップショット1つにまとめる。
  private val writer = Executors.newSingleThreadExecutor()
  private val pendingSnapshot = AtomicReference<List<TrackPoint>?>(null)

  fun isServiceRunning(context: Context): Boolean {
    val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    @Suppress("DEPRECATION")
    for (service in manager.getRunningServices(Int.MAX_VALUE)) {
      if (LocationForegroundService::class.java.name == service.service.className) {
        return true
      }
    }
    return false
  }

  fun addPoint(context: Context?, lat: Double, lng: Double, alt: Double, timeMillis: Long = System.currentTimeMillis()) {
    val newPt = TrackPoint(lat, lng, alt, timeMillis)
    if (trackPoints.isEmpty()) {
      trackPoints.add(newPt)
      if (context != null) saveToDisk(context)
    } else {
      val last = trackPoints.last()
      val results = FloatArray(1)
      Location.distanceBetween(
        last.lat, last.lng,
        lat, lng,
        results
      )
      // 3m以上移動した場合に軌跡ポイントとして追加
      if (results[0] >= 3.0f) {
        trackPoints.add(newPt)
        if (context != null) saveToDisk(context)
      }
    }
  }

  private fun trackFile(context: Context): File =
    File(context.getExternalFilesDir(null) ?: context.filesDir, TEMP_FILE_NAME)

  /** ファイルから軌跡を読む（読めなければ null）。メインスレッド以外からも呼べる。 */
  private fun readFromDisk(context: Context): List<TrackPoint>? {
    val file = trackFile(context)
    if (!file.exists()) return null
    return try {
      val content = AtomicFile(file).readFully().toString(Charsets.UTF_8)
      val jsonArray = JSONArray(content)
      val list = ArrayList<TrackPoint>(jsonArray.length())
      for (i in 0 until jsonArray.length()) {
        val obj = jsonArray.getJSONObject(i)
        list.add(
          TrackPoint(
            lat = obj.getDouble("lat"),
            lng = obj.getDouble("lng"),
            alt = obj.getDouble("alt"),
            timeMillis = obj.getLong("timeMillis")
          )
        )
      }
      list
    } catch (_: Exception) {
      null
    }
  }

  /** 読み直した内容が今の表示と違うときだけ置き換える（無駄な再描画を避ける）。 */
  private fun applyIfChanged(list: List<TrackPoint>) {
    if (list.size == trackPoints.size && list.lastOrNull() == trackPoints.lastOrNull()) return
    trackPoints.clear()
    trackPoints.addAll(list)
  }

  /**
   * :tracker プロセス用。Service 起動時に、ファイルの内容でメモリ上の軌跡を作り直す。
   * （プロセスが kill されて再起動した場合は、ここで記録を引き継ぐ）
   */
  fun restoreSessionIfAny(context: Context): Int {
    val list = readFromDisk(context) ?: emptyList()
    trackPoints.clear()
    trackPoints.addAll(list)
    return list.size
  }

  /**
   * UI プロセス用。:tracker プロセスが保存したファイルを読み直して表示に反映する。
   * ファイルの解析は IO スレッドで行い、反映は呼び出し元（メインスレッド）で行う。
   */
  suspend fun reloadFromDisk(context: Context): Int {
    val list = withContext(Dispatchers.IO) { readFromDisk(context) } ?: return trackPoints.size
    applyIfChanged(list)
    return trackPoints.size
  }

  private fun saveToDisk(context: Context) {
    val appContext = context.applicationContext
    // 書き込み待ちが無かったときだけタスクを積む。待ちがあれば、最新のスナップショットに差し替わるだけ
    if (pendingSnapshot.getAndSet(trackPoints.toList()) == null) {
      writer.execute { writePending(appContext) }
    }
  }

  private fun writePending(context: Context) {
    val snapshot = pendingSnapshot.getAndSet(null) ?: return
    try {
      val jsonArray = JSONArray()
      snapshot.forEach { pt ->
        val obj = JSONObject().apply {
          put("lat", pt.lat)
          put("lng", pt.lng)
          put("alt", pt.alt)
          put("timeMillis", pt.timeMillis)
        }
        jsonArray.put(obj)
      }
      val atomicFile = AtomicFile(trackFile(context))
      var stream: FileOutputStream? = null
      try {
        stream = atomicFile.startWrite()
        stream.write(jsonArray.toString().toByteArray(Charsets.UTF_8))
        atomicFile.finishWrite(stream)
      } catch (_: Exception) {
        if (stream != null) {
          atomicFile.failWrite(stream)
        }
      }
    } catch (_: Exception) {
      // Ignore disk write errors
    }
  }

  /**
   * :tracker プロセス用。Service 終了時に、書き込み待ちの軌跡を最後まで書き切る。
   * UI プロセスは Service の終了を待ってからファイルを読むので、最後の点まで結果に入る。
   */
  fun flushBlocking(context: Context) {
    val appContext = context.applicationContext
    try {
      writer.submit { writePending(appContext) }.get(3, TimeUnit.SECONDS)
    } catch (_: Exception) {
      // タイムアウトしても終了処理は続ける
    }
  }

  /** UI プロセス用。Service が止まるまで待つ（最大 timeoutMillis）。 */
  suspend fun awaitServiceStopped(context: Context, timeoutMillis: Long = 5000L) {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (isServiceRunning(context) && System.currentTimeMillis() < deadline) {
      delay(100L)
    }
  }

  fun clearSession(context: Context) {
    trackPoints.clear()
    RecordingPreferences.clear(context)
    val file = trackFile(context)
    AtomicFile(file).delete()
  }

  fun clearPath() {
    trackPoints.clear()
  }

  /**
   * 記録した歩行軌跡をGPX（GPS Exchange Format）形式ファイルに出力する
   */
  fun exportToGpxFile(context: Context): File? {
    if (trackPoints.isEmpty()) return null

    val isoSdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
      timeZone = TimeZone.getTimeZone("UTC")
    }
    val fileDateStr = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val fileName = "yama_track_$fileDateStr.gpx"

    val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
    val gpxFile = File(dir, fileName)

    val sb = StringBuilder()
    sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
    sb.append("<gpx version=\"1.1\" creator=\"yama-kanko-map-android\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
    sb.append("  <trk>\n")
    sb.append("    <name>ヤマ観光マップ 歩行軌跡 (${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.JAPAN).format(Date())})</name>\n")
    sb.append("    <trkseg>\n")

    trackPoints.forEach { pt ->
      val timeStr = isoSdf.format(Date(pt.timeMillis))
      sb.append("      <trkpt lat=\"${pt.lat}\" lon=\"${pt.lng}\">\n")
      sb.append("        <ele>${pt.alt}</ele>\n")
      sb.append("        <time>$timeStr</time>\n")
      sb.append("      </trkpt>\n")
    }

    sb.append("    </trkseg>\n")
    sb.append("  </trk>\n")
    sb.append("</gpx>")

    gpxFile.writeText(sb.toString())
    return gpxFile
  }
}

class LocationForegroundService : Service() {

  companion object {
    const val CHANNEL_ID = "location_foreground_channel"
    const val ARRIVAL_CHANNEL_ID = "arrival_alert_channel"
    const val NOTIF_ID = 1001

    /** 開始時の種目。:tracker プロセスは UI プロセスの SharedPreferences のキャッシュを共有しないため、Intent で渡す */
    const val EXTRA_SPORT_TYPE = "extra_sport_type"

    // 北横岳山頂および総武線沿線各駅データ
    val DEFAULT_SPOTS = listOf(
      Spot("北横岳山頂", 36.082778, 138.322778),
      Spot("千葉駅", 35.613271, 140.113247),
      Spot("西千葉駅", 35.6225867, 140.1033586),
      Spot("稲毛駅", 35.6373207, 140.092457),
      Spot("新検見川駅", 35.651667, 140.072222),
      Spot("幕張駅", 35.659167, 140.057778),
      Spot("幕張本郷駅", 35.672611, 140.042222),
      Spot("津田沼駅", 35.691389, 140.020278),
      Spot("船橋駅", 35.701667, 139.984167),
      Spot("西船橋駅", 35.7075, 139.959167),
      Spot("下総中山駅", 35.714167, 139.943056),
      Spot("本八幡駅", 35.720833, 139.927222),
      Spot("市川駅", 35.728889, 139.907778),
      Spot("小岩駅", 35.733333, 139.881667),
      Spot("新小岩駅", 35.716944, 139.857778),
      Spot("平井駅", 35.706389, 139.8425),
      Spot("亀戸駅", 35.697222, 139.826111),
      Spot("錦糸町駅", 35.696389, 139.814444),
      Spot("両国駅", 35.695556, 139.793056),
      Spot("浅草橋駅", 35.6975, 139.786389),
      Spot("秋葉原駅", 35.698333, 139.773056)
    )
  }

  private lateinit var fusedLocationClient: FusedLocationProviderClient
  private lateinit var locationCallback: LocationCallback
  private val notifiedSpots = mutableSetOf<String>()

  private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
  private var watchdogJob: Job? = null
  private var lastLocationTimeMillis = 0L

  // 山行ログ用の集計（位置の受信はメインスレッド、heartbeat は IO スレッドから読む）
  @Volatile private var locCountWindow = 0
  @Volatile private var locCountTotal = 0L
  @Volatile private var lastAccuracyM = -1f
  @Volatile private var lastLat = 0.0
  @Volatile private var lastLng = 0.0
  private var lastLocSummaryMillis = 0L

  override fun onCreate() {
    super.onCreate()
    FieldLog.i("Service", "onCreate")
    createNotificationChannels()
    fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

    // Restore previous session if recovering from crash/reboot
    WalkedPathManager.restoreSessionIfAny(this)

    locationCallback = object : LocationCallback() {
      override fun onLocationResult(locationResult: LocationResult) {
        val current = locationResult.lastLocation ?: return
        lastLocationTimeMillis = System.currentTimeMillis()
        locCountWindow += locationResult.locations.size
        locCountTotal += locationResult.locations.size
        lastAccuracyM = current.accuracy
        lastLat = current.latitude
        lastLng = current.longitude
        // 1分に1回だけ、受信状況をまとめて残す
        if (lastLocationTimeMillis - lastLocSummaryMillis >= 60_000L) {
          FieldLog.i(
            "Location",
            "received=$locCountWindow (total=$locCountTotal) acc=${"%.0f".format(current.accuracy)}m " +
              "lat=${"%.5f".format(current.latitude)} lng=${"%.5f".format(current.longitude)} " +
              "alt=${"%.0f".format(current.altitude)} provider=${current.provider} trackPoints=${WalkedPathManager.trackPoints.size}"
          )
          locCountWindow = 0
          lastLocSummaryMillis = lastLocationTimeMillis
        }
        // 歩いた軌跡ポイントを記録＆ディスクへ追記保存
        WalkedPathManager.addPoint(this@LocationForegroundService, current.latitude, current.longitude, current.altitude, current.time)
        checkProximity(current)
      }

      override fun onLocationAvailability(availability: LocationAvailability) {
        // false = GPS を見失った（谷間・樹林帯など）。true = 回復
        FieldLog.i("Location", "availability=${availability.isLocationAvailable}")
      }
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val sportType = intent?.getStringExtra(EXTRA_SPORT_TYPE)
      ?.let { name -> ActivitySportType.entries.firstOrNull { it.name == name } }
      ?: RecordingPreferences.getSportType(this) // START_STICKY / 起動時の再開（intent に種目が無い）
    // intent=null は「システムによる再起動（START_STICKY）」を意味する
    FieldLog.i(
      "Service",
      "onStartCommand intent=${if (intent == null) "null(system restart)" else "present"} flags=$flags startId=$startId " +
        "sport=${sportType.name} ${FieldLog.snapshot(this)}"
    )
    val notification = NotificationCompat.Builder(this, CHANNEL_ID)
      .setContentTitle("バックグラウンド位置監視中 (${sportType.displayName})")
      .setContentText("ピン留め地点への接近と軌跡を記録しています...")
      .setSmallIcon(android.R.drawable.ic_menu_mylocation)
      .setOngoing(true)
      .build()

    try {
      startForeground(NOTIF_ID, notification)
    } catch (ex: Exception) {
      // Android 12+ でバックグラウンドから開始したときの ForegroundServiceStartNotAllowedException など
      FieldLog.e("Service", "startForeground failed", ex)
      throw ex
    }
    startLocationUpdates()
    startWatchdogTimer()

    return START_STICKY
  }

  private fun startLocationUpdates() {
    val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5000L)
      .setMinUpdateIntervalMillis(3000L)
      .setMinUpdateDistanceMeters(3f)
      .setMaxUpdateDelayMillis(10000L) // 画面OFF時も10秒バッチでOSから受領
      .build()

    try {
      fusedLocationClient.removeLocationUpdates(locationCallback)
      fusedLocationClient.requestLocationUpdates(locationRequest, locationCallback, mainLooper)
      lastLocationTimeMillis = System.currentTimeMillis()
      FieldLog.i("Location", "requestLocationUpdates ok")
    } catch (ex: SecurityException) {
      // Permission missing（バックグラウンドから起動され、「使用中のみ許可」では位置を取れない場合など）
      FieldLog.e("Location", "requestLocationUpdates SecurityException ${FieldLog.snapshot(this)}", ex)
    }
  }

  private fun startWatchdogTimer() {
    watchdogJob?.cancel()
    watchdogJob = serviceScope.launch {
      var lastHeartbeatMillis = 0L
      while (isActive) {
        delay(15000L) // 15秒おきにヘルスチェック
        val now = System.currentTimeMillis()
        // 5分おきの生存確認。時刻が飛んでいたら、その間 CPU が眠っていたか、プロセスが止まっていた
        if (now - lastHeartbeatMillis >= 5 * 60_000L) {
          val sinceLoc = if (lastLocationTimeMillis > 0L) (now - lastLocationTimeMillis) / 1000 else -1
          FieldLog.i(
            "Heartbeat",
            "sinceLastLocation=${sinceLoc}s acc=${"%.0f".format(lastAccuracyM)}m totalLocations=$locCountTotal " +
              "trackPoints=${WalkedPathManager.trackPoints.size} ${FieldLog.snapshot(this@LocationForegroundService)}"
          )
          lastHeartbeatMillis = now
        }
        // 25秒以上位置情報の更新が途絶えた場合、リスナーの切断と判断して自動再接続（バインド）
        if (lastLocationTimeMillis > 0L && (now - lastLocationTimeMillis) >= 25000L) {
          FieldLog.w("Location", "watchdog: no location for ${(now - lastLocationTimeMillis) / 1000}s, re-requesting")
          startLocationUpdates()
        }
      }
    }
  }

  private fun checkProximity(currentLocation: Location) {
    DEFAULT_SPOTS.forEach { spot ->
      val results = FloatArray(1)
      Location.distanceBetween(
        currentLocation.latitude, currentLocation.longitude,
        spot.lat, spot.lng,
        results
      )

      val distanceMeters = results[0]

      if (distanceMeters <= 15.0) {
        if (!notifiedSpots.contains(spot.name)) {
          notifiedSpots.add(spot.name)
          sendArrivalNotification(spot.name)
        }
      } else if (distanceMeters > 100.0) {
        notifiedSpots.remove(spot.name)
      }
    }
  }

  private fun sendArrivalNotification(spotName: String) {
    val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
    val notification = NotificationCompat.Builder(this, ARRIVAL_CHANNEL_ID)
      .setSmallIcon(android.R.drawable.ic_dialog_info)
      .setContentTitle("目的地に到着しました。 「$spotName」")
      .setContentText("目的地（$spotName）の15m以内に到着しました。")
      .setPriority(NotificationCompat.PRIORITY_HIGH)
      .setDefaults(NotificationCompat.DEFAULT_ALL)
      .setAutoCancel(true)
      .build()

    notificationManager.notify(spotName.hashCode(), notification)
  }

  private fun createNotificationChannels() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val manager = getSystemService(NotificationManager::class.java)

      val serviceChannel = NotificationChannel(
        CHANNEL_ID,
        "バックグラウンド位置情報サービス",
        NotificationManager.IMPORTANCE_LOW
      )

      val alertChannel = NotificationChannel(
        ARRIVAL_CHANNEL_ID,
        "接近通知アラート",
        NotificationManager.IMPORTANCE_HIGH
      )

      manager?.createNotificationChannel(serviceChannel)
      manager?.createNotificationChannel(alertChannel)
    }
  }

  override fun onTaskRemoved(rootIntent: Intent?) {
    // 最近使ったアプリの一覧からスワイプで消されたとき
    FieldLog.i("Service", "onTaskRemoved")
    super.onTaskRemoved(rootIntent)
  }

  override fun onDestroy() {
    FieldLog.i("Service", "onDestroy totalLocations=$locCountTotal trackPoints=${WalkedPathManager.trackPoints.size}")
    watchdogJob?.cancel()
    serviceScope.cancel()
    // 1. 新しい点が来ないようにする（コールバックはメインスレッドなので、ここ以降は呼ばれない）
    fusedLocationClient.removeLocationUpdates(locationCallback)
    // 2. 最後の点までファイルに書き切る（UI プロセスは Service の終了を待ってから読む）
    WalkedPathManager.flushBlocking(this)
    // 3. このプロセスのメモリ上の軌跡を捨てる。:tracker プロセスは Service 終了後もしばらく残るので、
    //    次の記録の開始時に前回の軌跡が混ざらないようにする
    WalkedPathManager.clearPath()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null
}
