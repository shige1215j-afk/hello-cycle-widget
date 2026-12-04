package com.local.cyclewidget

import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.util.JsonReader
import android.util.JsonToken
import android.view.View
import android.widget.RemoteViews
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream
import javax.net.ssl.SSLException

data class StationMeta(
    val stationId: String,
    val capacity: Int
)

data class StationSimpleStatus(
    val bikesAvailable: Int,
    val docksAvailable: Int,
    val isRenting: Boolean
)

data class UnifiedCycleStatus(
    val updatedAt: String,
    val ninomiya: StationSimpleStatus,
    val ninomiyaCapacity: Int,
    val hasama1: StationSimpleStatus,
    val hasama2: StationSimpleStatus,
    val error: String? = null
)

private class HttpStatusException(val code: Int) : Exception("HTTP $code")

object CyclePrefs {
    private const val PREFS_NAME = "cycle_widget_prefs_v3"
    private const val KEY_STATION_ID = "station_id"
    private const val KEY_CAPACITY = "capacity"

    private const val KEY_HAS_CACHE = "has_cache"
    private const val KEY_UPDATED = "updated"
    private const val KEY_N_BIKES = "n_bikes"
    private const val KEY_N_DOCKS = "n_docks"
    private const val KEY_N_RENTING = "n_renting"
    private const val KEY_H1_BIKES = "h1_bikes"
    private const val KEY_H1_DOCKS = "h1_docks"
    private const val KEY_H1_RENTING = "h1_renting"
    private const val KEY_H2_BIKES = "h2_bikes"
    private const val KEY_H2_DOCKS = "h2_docks"
    private const val KEY_H2_RENTING = "h2_renting"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getStationMeta(context: Context): StationMeta? {
        val p = prefs(context)
        val id = p.getString(KEY_STATION_ID, null) ?: return null
        val cap = p.getInt(KEY_CAPACITY, 6)
        return StationMeta(id, if (cap > 0) cap else 6)
    }

    fun saveStationMeta(context: Context, meta: StationMeta) {
        prefs(context).edit()
            .putString(KEY_STATION_ID, meta.stationId)
            .putInt(KEY_CAPACITY, meta.capacity)
            .apply()
    }

    fun clearStationMeta(context: Context) {
        prefs(context).edit()
            .remove(KEY_STATION_ID)
            .remove(KEY_CAPACITY)
            .apply()
    }

    fun saveLastStatus(context: Context, status: UnifiedCycleStatus) {
        prefs(context).edit()
            .putBoolean(KEY_HAS_CACHE, true)
            .putString(KEY_UPDATED, status.updatedAt)
            .putInt(KEY_CAPACITY, status.ninomiyaCapacity)
            .putInt(KEY_N_BIKES, status.ninomiya.bikesAvailable)
            .putInt(KEY_N_DOCKS, status.ninomiya.docksAvailable)
            .putBoolean(KEY_N_RENTING, status.ninomiya.isRenting)
            .putInt(KEY_H1_BIKES, status.hasama1.bikesAvailable)
            .putInt(KEY_H1_DOCKS, status.hasama1.docksAvailable)
            .putBoolean(KEY_H1_RENTING, status.hasama1.isRenting)
            .putInt(KEY_H2_BIKES, status.hasama2.bikesAvailable)
            .putInt(KEY_H2_DOCKS, status.hasama2.docksAvailable)
            .putBoolean(KEY_H2_RENTING, status.hasama2.isRenting)
            .apply()
    }

    fun loadLastStatus(context: Context): UnifiedCycleStatus? {
        val p = prefs(context)
        if (!p.getBoolean(KEY_HAS_CACHE, false)) return null
        return UnifiedCycleStatus(
            updatedAt = p.getString(KEY_UPDATED, "--:--") ?: "--:--",
            ninomiya = StationSimpleStatus(
                p.getInt(KEY_N_BIKES, 0),
                p.getInt(KEY_N_DOCKS, 0),
                p.getBoolean(KEY_N_RENTING, true)
            ),
            ninomiyaCapacity = p.getInt(KEY_CAPACITY, 6),
            hasama1 = StationSimpleStatus(
                p.getInt(KEY_H1_BIKES, 0),
                p.getInt(KEY_H1_DOCKS, 0),
                p.getBoolean(KEY_H1_RENTING, true)
            ),
            hasama2 = StationSimpleStatus(
                p.getInt(KEY_H2_BIKES, 0),
                p.getInt(KEY_H2_DOCKS, 0),
                p.getBoolean(KEY_H2_RENTING, true)
            ),
            error = null
        )
    }
}

object HelloCyclingFetcher {
    private const val STATION_INFO_URL =
        "https://api-public.odpt.org/api/v4/gbfs/hellocycling/station_information.json"
    private const val STATION_STATUS_URL =
        "https://api-public.odpt.org/api/v4/gbfs/hellocycling/station_status.json"

    private const val TARGET_NAME = "市営二宮第二団地"
    const val STATION_ID_HASAMA_1 = "6365"
    const val STATION_ID_HASAMA_2 = "11484"

    fun fetch(context: Context): UnifiedCycleStatus {
        val nowStr = SimpleDateFormat("HH:mm", Locale.JAPAN).format(Date())
        val empty = StationSimpleStatus(0, 0, false)
        return try {
            var meta = CyclePrefs.getStationMeta(context)
            if (meta == null) {
                meta = findStationMetaByName(TARGET_NAME)
                if (meta != null) CyclePrefs.saveStationMeta(context, meta)
            }

            var map = fetchStationsStatus(
                setOfNotNull(meta?.stationId, STATION_ID_HASAMA_1, STATION_ID_HASAMA_2)
            )

            if (meta != null && !map.containsKey(meta.stationId)) {
                CyclePrefs.clearStationMeta(context)
                meta = findStationMetaByName(TARGET_NAME)
                if (meta != null) {
                    CyclePrefs.saveStationMeta(context, meta)
                    map = fetchStationsStatus(
                        setOf(meta.stationId, STATION_ID_HASAMA_1, STATION_ID_HASAMA_2)
                    )
                }
            }

            if (map.isEmpty()) {
                return UnifiedCycleStatus(nowStr, empty, 6, empty, empty, "データなし\n（タップで再試行）")
            }

            val nStatus = meta?.stationId?.let { map[it] } ?: empty
            val h1Status = map[STATION_ID_HASAMA_1] ?: empty
            val h2Status = map[STATION_ID_HASAMA_2] ?: empty

            UnifiedCycleStatus(
                updatedAt = nowStr,
                ninomiya = nStatus,
                ninomiyaCapacity = meta?.capacity ?: 6,
                hasama1 = h1Status,
                hasama2 = h2Status,
                error = null
            )
        } catch (e: Exception) {
            val reason = when (e) {
                is SocketTimeoutException -> "タイムアウト"
                is UnknownHostException -> "通信エラー"
                is HttpStatusException -> "HTTP ${e.code}"
                is SSLException -> "SSLエラー"
                else -> e.javaClass.simpleName
            }
            UnifiedCycleStatus(nowStr, empty, 6, empty, empty, "$reason\n（タップで再試行）")
        }
    }

    private fun openConnection(urlStr: String): HttpURLConnection {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 10_000
        conn.readTimeout = 20_000
        conn.setRequestProperty(
            "User-Agent",
            "Mozilla/5.0 (Linux; Android 15; Pixel) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        )
        conn.setRequestProperty("Accept", "application/json, text/plain, */*")
        conn.setRequestProperty("Accept-Encoding", "gzip")
        return conn
    }

    private fun openDecodedStream(conn: HttpURLConnection): InputStream {
        val code = conn.responseCode
        if (code !in 200..299) throw HttpStatusException(code)
        val buffered = BufferedInputStream(conn.inputStream, 16 * 1024)
        val isGzip = conn.contentEncoding?.contains("gzip", ignoreCase = true) == true
        return if (isGzip) GZIPInputStream(buffered) else buffered
    }

    private fun JsonReader.nextStringOrNull(): String? {
        return if (peek() == JsonToken.NULL) {
            nextNull()
            null
        } else {
            nextString()
        }
    }

    private fun JsonReader.nextIntOrDefault(defaultValue: Int): Int {
        return when (peek()) {
            JsonToken.NULL -> { nextNull(); defaultValue }
            JsonToken.NUMBER, JsonToken.STRING -> nextString().toDoubleOrNull()?.toInt() ?: defaultValue
            else -> { skipValue(); defaultValue }
        }
    }

    private fun JsonReader.nextBooleanOrDefault(defaultValue: Boolean): Boolean {
        return when (peek()) {
            JsonToken.NULL -> { nextNull(); defaultValue }
            JsonToken.BOOLEAN -> nextBoolean()
            JsonToken.NUMBER, JsonToken.STRING -> {
                val raw = nextString()
                raw == "1" || raw.equals("true", ignoreCase = true)
            }
            else -> { skipValue(); defaultValue }
        }
    }

    private fun readLocalizedOrString(reader: JsonReader): String? {
        return when (reader.peek()) {
            JsonToken.NULL -> { reader.nextNull(); null }
            JsonToken.STRING -> reader.nextString()
            JsonToken.BEGIN_ARRAY -> {
                var jaText: String? = null
                var fallbackText: String? = null
                reader.beginArray()
                while (reader.hasNext()) {
                    var lang: String? = null
                    var text: String? = null
                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "language" -> lang = reader.nextStringOrNull()
                            "text" -> text = reader.nextStringOrNull()
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()
                    if (fallbackText == null && !text.isNullOrBlank()) fallbackText = text
                    if (lang?.startsWith("ja") == true && !text.isNullOrBlank()) jaText = text
                }
                reader.endArray()
                jaText ?: fallbackText
            }
            else -> { reader.skipValue(); null }
        }
    }

    private fun findStationMetaByName(targetName: String): StationMeta? {
        val conn = openConnection(STATION_INFO_URL)
        try {
            JsonReader(InputStreamReader(openDecodedStream(conn), "UTF-8")).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() == "data") {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            if (reader.nextName() == "stations") {
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    var id: String? = null
                                    var name: String? = null
                                    var capacity = 6
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        when (reader.nextName()) {
                                            "station_id" -> id = reader.nextStringOrNull()
                                            "name" -> name = readLocalizedOrString(reader)
                                            "capacity" -> capacity = reader.nextIntOrDefault(6)
                                            else -> reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                    if (!id.isNullOrEmpty() && name?.contains(targetName) == true) {
                                        return StationMeta(id, if (capacity > 0) capacity else 6)
                                    }
                                }
                                reader.endArray()
                            } else {
                                reader.skipValue()
                            }
                        }
                        reader.endObject()
                    } else {
                        reader.skipValue()
                    }
                }
                reader.endObject()
            }
        } finally {
            conn.disconnect()
        }
        return null
    }

    private fun fetchStationsStatus(targetIds: Set<String>): Map<String, StationSimpleStatus> {
        val result = mutableMapOf<String, StationSimpleStatus>()
        if (targetIds.isEmpty()) return result

        val conn = openConnection(STATION_STATUS_URL)
        try {
            JsonReader(InputStreamReader(openDecodedStream(conn), "UTF-8")).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() == "data") {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            if (reader.nextName() == "stations") {
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    var id: String? = null
                                    var bikesField: Int? = null
                                    var vehiclesField: Int? = null
                                    var docks = 0
                                    var renting = true
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        when (reader.nextName()) {
                                            "station_id" -> id = reader.nextStringOrNull()
                                            "num_bikes_available" -> bikesField = reader.nextIntOrDefault(0)
                                            "num_vehicles_available" -> vehiclesField = reader.nextIntOrDefault(0)
                                            "num_docks_available" -> docks = reader.nextIntOrDefault(0)
                                            "is_renting" -> renting = reader.nextBooleanOrDefault(true)
                                            else -> reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                    if (id != null && targetIds.contains(id)) {
                                        val bikes = listOfNotNull(bikesField, vehiclesField).maxOrNull() ?: 0
                                        result[id] = StationSimpleStatus(bikes, docks, renting)
                                        if (result.size >= targetIds.size) break
                                    }
                                }
                                break
                            } else {
                                reader.skipValue()
                            }
                        }
                        break
                    } else {
                        reader.skipValue()
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        return result
    }
}

class CycleRefreshWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val result = try {
            HelloCyclingFetcher.fetch(applicationContext)
        } catch (e: Throwable) {
            val nowStr = SimpleDateFormat("HH:mm", Locale.JAPAN).format(Date())
            val empty = StationSimpleStatus(0, 0, false)
            UnifiedCycleStatus(nowStr, empty, 6, empty, empty, "エラー\n（タップで再試行）")
        }

        if (result.error == null) {
            CyclePrefs.saveLastStatus(applicationContext, result)
        }
        CycleWidgetReceiver.renderResultToAll(applicationContext, result)
        return Result.success()
    }
}

class OpenHelloCyclingActivity : Activity() {
    companion object {
        const val EXTRA_STATION_ID = "extra_station_id"
        private const val LINE_MINI_APP_BASE_URL = "https://miniapp.line.me/1656283056-V4m4ZGWR"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val extraId = intent?.getStringExtra(EXTRA_STATION_ID)
        val stationId = if (!extraId.isNullOrEmpty()) {
            extraId
        } else {
            CyclePrefs.getStationMeta(this)?.stationId
        }
        val targetUrl = if (!stationId.isNullOrEmpty()) {
            "$LINE_MINI_APP_BASE_URL/station?id=$stationId&is_kuroad=false"
        } else {
            LINE_MINI_APP_BASE_URL
        }
        val uri = Uri.parse(targetUrl)
        try {
            val lineIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("jp.naver.line.android")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(lineIntent)
        } catch (_: Exception) {
            try {
                val fallbackIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(fallbackIntent)
            } catch (_: Exception) {
            }
        }
        finish()
    }
}

class CycleWidgetReceiver : AppWidgetProvider() {

    companion object {
        const val ACTION_REFRESH = "com.local.cyclewidget.ACTION_REFRESH"
        private const val WORK_NAME = "cycle_widget_unified_refresh"

        fun renderResultToAll(context: Context, data: UnifiedCycleStatus) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, CycleWidgetReceiver::class.java)
            )
            for (id in ids) {
                manager.updateAppWidget(id, buildResultViews(context, data))
            }
        }

        private fun applyDockBadge(context: Context, views: RemoteViews, viewId: Int, docksCount: Int) {
            val (bgDrawable, textRes) = when {
                docksCount <= 0 -> R.drawable.bg_dock_full to R.color.widget_dock_full_text
                docksCount <= 2 -> R.drawable.bg_dock_warn to R.color.widget_dock_warn_text
                else -> R.drawable.bg_dock_ok to R.color.widget_dock_text
            }
            views.setInt(viewId, "setBackgroundResource", bgDrawable)
            views.setTextColor(viewId, context.getColor(textRes))
            views.setTextViewText(viewId, "返却枠 $docksCount")
        }

        private fun buildBaseViews(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_cycle)

            val refreshIntent = Intent(context, CycleWidgetReceiver::class.java).apply {
                action = ACTION_REFRESH
            }
            val refreshPending = PendingIntent.getBroadcast(
                context, 200, refreshIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btn_refresh, refreshPending)
            views.setOnClickPendingIntent(R.id.txt_status, refreshPending)

            // 1行目：二宮第二団地
            val openNinomiya = Intent(context, OpenHelloCyclingActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            views.setOnClickPendingIntent(
                R.id.card_ninomiya,
                PendingIntent.getActivity(
                    context, 201, openNinomiya,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )

            // 2行目：飯山満駅
            val openHasama1 = Intent(context, OpenHelloCyclingActivity::class.java).apply {
                putExtra(OpenHelloCyclingActivity.EXTRA_STATION_ID, HelloCyclingFetcher.STATION_ID_HASAMA_1)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            views.setOnClickPendingIntent(
                R.id.card_hasama1,
                PendingIntent.getActivity(
                    context, 202, openHasama1,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )

            // 3行目：飯山満駅北側
            val openHasama2 = Intent(context, OpenHelloCyclingActivity::class.java).apply {
                putExtra(OpenHelloCyclingActivity.EXTRA_STATION_ID, HelloCyclingFetcher.STATION_ID_HASAMA_2)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            views.setOnClickPendingIntent(
                R.id.card_hasama2,
                PendingIntent.getActivity(
                    context, 203, openHasama2,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )

            return views
        }

        private fun buildInitialViews(context: Context): RemoteViews {
            val views = buildBaseViews(context)
            views.setTextViewText(R.id.txt_updated, "--:-- 更新")
            views.setTextViewText(R.id.btn_refresh, "↻ 更新")
            views.setViewVisibility(R.id.txt_status, View.VISIBLE)
            views.setViewVisibility(R.id.cycle_container, View.GONE)
            views.setTextViewText(R.id.txt_status, "↻ 更新 を押して取得")
            return views
        }

        private fun buildResultViews(context: Context, data: UnifiedCycleStatus): RemoteViews {
            val views = buildBaseViews(context)
            views.setTextViewText(R.id.txt_updated, "${data.updatedAt} 更新")
            views.setTextViewText(R.id.btn_refresh, "↻ 更新")

            if (data.error != null) {
                views.setViewVisibility(R.id.txt_status, View.VISIBLE)
                views.setViewVisibility(R.id.cycle_container, View.GONE)
                views.setTextViewText(R.id.txt_status, data.error)
                return views
            }

            views.setViewVisibility(R.id.txt_status, View.GONE)
            views.setViewVisibility(R.id.cycle_container, View.VISIBLE)

            // 二宮第二団地
            if (data.ninomiya.isRenting) {
                views.setTextViewText(R.id.txt_ninomiya_bikes, "${data.ninomiya.bikesAvailable}台")
                views.setViewVisibility(R.id.txt_ninomiya_cap, View.VISIBLE)
                views.setTextViewText(R.id.txt_ninomiya_cap, "/ ${data.ninomiyaCapacity}")
            } else {
                views.setTextViewText(R.id.txt_ninomiya_bikes, "停止中")
                views.setViewVisibility(R.id.txt_ninomiya_cap, View.GONE)
            }
            applyDockBadge(context, views, R.id.txt_ninomiya_docks, data.ninomiya.docksAvailable)

            // 飯山満駅
            val h1Text = if (data.hasama1.isRenting) "${data.hasama1.bikesAvailable}台" else "停止中"
            views.setTextViewText(R.id.txt_hasama1_bikes, h1Text)
            applyDockBadge(context, views, R.id.txt_hasama1_docks, data.hasama1.docksAvailable)

            // 飯山満駅北側
            val h2Text = if (data.hasama2.isRenting) "${data.hasama2.bikesAvailable}台" else "停止中"
            views.setTextViewText(R.id.txt_hasama2_bikes, h2Text)
            applyDockBadge(context, views, R.id.txt_hasama2_docks, data.hasama2.docksAvailable)

            return views
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val cached = CyclePrefs.loadLastStatus(context)
        for (id in appWidgetIds) {
            val views = if (cached != null) buildResultViews(context, cached) else buildInitialViews(context)
            appWidgetManager.updateAppWidget(id, views)
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        onUpdate(context, appWidgetManager, intArrayOf(appWidgetId))
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, CycleWidgetReceiver::class.java)
            )
            if (ids.isEmpty()) return

            for (id in ids) {
                val loadingViews = buildBaseViews(context)
                loadingViews.setTextViewText(R.id.txt_updated, "取得中…")
                loadingViews.setTextViewText(R.id.btn_refresh, "…")
                manager.updateAppWidget(id, loadingViews)
            }

            val request = OneTimeWorkRequestBuilder<CycleRefreshWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
