package com.example.yama_kanko_map_android.data

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mapbox.common.Cancelable
import com.mapbox.common.NetworkRestriction
import com.mapbox.common.TileRegionLoadOptions
import com.mapbox.common.TileStore
import com.mapbox.geojson.Point
import com.mapbox.geojson.Polygon
import com.mapbox.maps.GlyphsRasterizationMode
import com.mapbox.maps.OfflineManager
import com.mapbox.maps.Style
import com.mapbox.maps.StylePackLoadOptions
import com.mapbox.maps.TilesetDescriptorOptions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

/**
 * 山域の地図を端末に保存して、圏外でも地図（等高線を含む）を表示できるようにする。
 *
 * 仕組み（Mapbox Maps SDK v11 の公式機能）
 *   - スタイルパック: 地図の見た目の定義・アイコン。OfflineManager.loadStylePack で保存する
 *   - タイル領域: 指定した範囲・ズームの地図データ（道・地名・等高線・陰影）。TileStore.loadTileRegion で保存する
 *   - 保存したデータは、MapView が自動で使う。圏外のときに表示側で切り替える処理は要らない
 *
 * UI プロセスでだけ使う（:tracker プロセスでは使わない）。
 * 状態は Compose の State にしてあるので、画面がそのまま表示に使える。
 */
object OfflineMapManager {
  /** 地図のスタイル。MainScreen の MapStyle と必ず同じにする（違うと保存した地図が使われない） */
  const val STYLE_URI: String = Style.OUTDOORS

  /** 保存するズームの範囲。10 = 山域全体、14 以上 = 等高線 10m 間隔、16 = 登山道がはっきり見える */
  private const val MIN_ZOOM: Byte = 10
  private const val MAX_ZOOM: Byte = 16

  /** 1回で保存するタイル数の上限（目安）。広すぎる範囲を誤って保存しないため */
  const val MAX_TILES: Long = 20_000

  private const val TAG = "OfflineMap"

  private val mainHandler = Handler(Looper.getMainLooper())
  private val idFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

  // TileStore と OfflineManager はダウンロード中に GC されると処理が止まるので、ここで持ち続ける
  private val tileStore: TileStore by lazy { TileStore.create() }
  private val offlineManager: OfflineManager by lazy { OfflineManager() }
  private var running: Cancelable? = null

  /** ダウンロード中なら true */
  var isDownloading by mutableStateOf(false)
    private set

  /** 進み具合・結果の表示用。null なら何も表示しない */
  var statusText by mutableStateOf<String?>(null)
    private set

  /** 保存済みの地図の要約（例：「2 か所・48.3 MB」） */
  var summaryText by mutableStateOf("確認中...")
    private set

  /** 範囲。south/west が南西の角、north/east が北東の角 */
  data class Area(val west: Double, val south: Double, val east: Double, val north: Double)

  /**
   * 保存するタイル数の目安（ズーム 10〜16 の合計、1つの地図データあたり）。
   * Outdoors は複数の地図データ（道路・地名と等高線）を重ねているので、実際のファイル数はこの数倍になる。
   */
  fun estimateTiles(area: Area): Long {
    var total = 0L
    for (z in MIN_ZOOM..MAX_ZOOM) {
      val n = 1 shl z
      val x1 = lngToTileX(area.west, n)
      val x2 = lngToTileX(area.east, n)
      val y1 = latToTileY(area.north, n)
      val y2 = latToTileY(area.south, n)
      total += (x2 - x1 + 1).toLong() * (y2 - y1 + 1).toLong()
    }
    return total
  }

  /** 範囲のおおよその大きさ（km）。確認ダイアログの表示用 */
  fun sizeKm(area: Area): Pair<Double, Double> {
    val midLat = Math.toRadians((area.north + area.south) / 2)
    val widthKm = (area.east - area.west) * 111.32 * kotlin.math.cos(midLat)
    val heightKm = (area.north - area.south) * 110.57
    return widthKm to heightKm
  }

  /** 範囲を保存する。先にスタイルパック、続けてタイル領域をダウンロードする */
  fun saveArea(area: Area) {
    if (isDownloading) return
    isDownloading = true
    val regionId = "area_${idFormat.format(Date())}"
    setStatus("地図の保存を準備中...")
    FieldLog.i(TAG, "save start id=$regionId area=$area estTiles=${estimateTiles(area)}")

    val styleOptions = StylePackLoadOptions.Builder()
      // 日本語の文字は端末のフォントで描く（フォントのダウンロードが要らず、容量も小さい）
      .glyphsRasterizationMode(GlyphsRasterizationMode.IDEOGRAPHS_RASTERIZED_LOCALLY)
      .acceptExpired(false)
      .build()

    running = offlineManager.loadStylePack(STYLE_URI, styleOptions) { styleResult ->
      if (styleResult.isError) {
        finish("地図の保存に失敗しました（スタイル）: ${styleResult.error?.message}", isError = true)
        return@loadStylePack
      }
      loadTiles(regionId, area)
    }
  }

  private fun loadTiles(regionId: String, area: Area) {
    val descriptor = offlineManager.createTilesetDescriptor(
      TilesetDescriptorOptions.Builder()
        .styleURI(STYLE_URI)
        .minZoom(MIN_ZOOM)
        .maxZoom(MAX_ZOOM)
        .build()
    )
    val polygon = Polygon.fromLngLats(
      listOf(
        listOf(
          Point.fromLngLat(area.west, area.south),
          Point.fromLngLat(area.east, area.south),
          Point.fromLngLat(area.east, area.north),
          Point.fromLngLat(area.west, area.north),
          Point.fromLngLat(area.west, area.south)
        )
      )
    )
    val options = TileRegionLoadOptions.Builder()
      .geometry(polygon)
      .descriptors(listOf(descriptor))
      .acceptExpired(true)
      // モバイルデータでも保存する（Wi-Fi のときだけにしたい場合は DISALLOW_EXPENSIVE）
      .networkRestriction(NetworkRestriction.NONE)
      .build()

    running = tileStore.loadTileRegion(
      regionId,
      options,
      { progress ->
        val done = progress.completedResourceCount
        val required = progress.requiredResourceCount.coerceAtLeast(1)
        val percent = done * 100 / required
        setStatus("地図を保存中 $percent%（$done / $required・${mb(progress.completedResourceSize)}）")
      }
    ) { result ->
      if (result.isValue) {
        val region = result.value!!
        FieldLog.i(TAG, "save done id=${region.id} resources=${region.completedResourceCount} bytes=${region.completedResourceSize}")
        finish("地図を保存しました（${mb(region.completedResourceSize)}）。圏外でも表示できます", isError = false)
      } else {
        // 途中まで保存した分は残る。もう一度同じ範囲を保存すると続きから取り直す
        finish("地図の保存に失敗しました: ${result.error?.type} ${result.error?.message}", isError = true)
      }
    }
  }

  /** 保存中のダウンロードを止める */
  fun cancel() {
    running?.cancel()
  }

  /** 保存済みの地図の数と容量を数え直す */
  fun refreshSummary() {
    tileStore.getAllTileRegions { result ->
      val regions = result.value
      val text = if (regions == null) {
        "確認できませんでした: ${result.error?.message}"
      } else if (regions.isEmpty()) {
        "保存した地図はありません"
      } else {
        "${regions.size} か所・${mb(regions.sumOf { it.completedResourceSize })}"
      }
      mainHandler.post { summaryText = text }
    }
  }

  /** 保存した地図（タイル領域）をすべて消す。スタイルパックは小さいので残す */
  fun removeAll() {
    tileStore.getAllTileRegions { result ->
      val regions = result.value.orEmpty()
      regions.forEach { tileStore.removeTileRegion(it.id) }
      FieldLog.i(TAG, "removed ${regions.size} region(s)")
      mainHandler.post { statusText = "保存した地図を削除しました（${regions.size} か所）" }
      refreshSummary()
    }
  }

  /** 結果のメッセージを消す */
  fun clearStatus() {
    if (!isDownloading) statusText = null
  }

  private fun finish(message: String, isError: Boolean) {
    if (isError) FieldLog.w(TAG, message) else FieldLog.i(TAG, message)
    running = null
    mainHandler.post {
      isDownloading = false
      statusText = message
    }
    refreshSummary()
  }

  // Mapbox のコールバックは別スレッドで呼ばれるので、画面の状態はメインスレッドで変える
  private fun setStatus(text: String) {
    mainHandler.post { statusText = text }
  }

  private fun mb(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)

  private fun lngToTileX(lng: Double, n: Int): Int =
    floor((lng + 180.0) / 360.0 * n).toInt().coerceIn(0, n - 1)

  private fun latToTileY(lat: Double, n: Int): Int {
    val rad = Math.toRadians(lat.coerceIn(-85.0511, 85.0511))
    val y = (1.0 - ln(tan(rad) + 1.0 / kotlin.math.cos(rad)) / PI) / 2.0 * n
    return floor(y).toInt().coerceIn(0, n - 1)
  }
}
