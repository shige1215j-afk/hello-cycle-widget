package com.local.cyclewidget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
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

data class HasamaStationData(
    val bikesAvailable: Int,
    val docksAvailable: Int,
    val isRenting: Boolean
)

data class HasamaStatus(
    val updatedAt: String,
    val station1: HasamaStationData,
    val station2: HasamaStationData,
    val error: String? = null
)

object HasamaPrefs {
    private const val PREFS_NAME = "hasama_widget_prefs_v1"
    private const val KEY_HAS_CACHE = "has_cache"
    private const val KEY_UPDATED = "updated"
    private const val KEY_S1_BIKES = "s1_bikes"
    private const val KEY_S1_DOCKS = "s1_docks"
    private const val KEY_S1_RENTING = "s1_renting"
    private const val KEY_S2_BIKES = "s2_bikes"
    private const val KEY_S2_DOCKS = "s2_docks"
    private const val KEY_S2_RENTING = "s2_renting"

    fun save(context: Context, status: HasamaStatus) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_HAS_CACHE, true)
            .putString(KEY_UPDATED, status.updatedAt)
            .putInt(KEY_S1_BIKES, status.station1.bikesAvailable)
            .putInt(KEY_S1_DOCKS, status.station1.docksAvailable)
            .putBoolean(KEY_S1_RENTING, status.station1.isRenting)
            .putInt(KEY_S2_BIKES, status.station2.bikesAvailable)
            .putInt(KEY_S2_DOCKS, status.station2.docksAvailable)
            .putBoolean(KEY_S2_RENTING, status.station2.isRenting)
            .apply()
    }

    fun load(context: Context): HasamaStatus? {
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!p.getBoolean(KEY_HAS_CACHE, false)) return null
        return HasamaStatus(
            updatedAt = p.getString(KEY_UPDATED, "--:--") ?: "--:--",
            station1 = HasamaStationData(
                p.getInt(KEY_S1_BIKES, 0),
                p.getInt(KEY_S1_DOCKS, 0),
                p.getBoolean(KEY_S1_RENTING, true)
            ),
            station2 = HasamaStationData(
                p.getInt(KEY_S2_BIKES, 0),
                p.getInt(KEY_S2_DOCKS, 0),
                p.getBoolean(KEY_S2_RENTING, true)
            ),
            error = null
        )
    }
}

object HasamaFetcher {
    private const val STATION_STATUS_URL =
        "https://api-public.odpt.org/api/v4/gbfs/hellocycling/station_status.json"

    // 東葉高速鉄道 飯山満駅 / 東葉高速鉄道 飯山満駅北側
    const val STATION_ID_1 = "6365"
    const val STATION_ID_2 = "11484"

    fun fetch(): HasamaStatus {
        val nowStr = SimpleDateFormat("HH:mm", Locale.JAPAN).format(Date())
        val empty = HasamaStationData(0, 0, false)
        return try {
            val conn = URL(STATION_STATUS_URL).openConnection() as HttpURLConnection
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

            var s1: HasamaStationData? = null
            var s2: HasamaStationData? = null

            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    return HasamaStatus(nowStr, empty, empty, "HTTP $code\n（再試行）")
                }
                val buffered = BufferedInputStream(conn.inputStream, 16 * 1024)
                val isGzip = conn.contentEncoding?.contains("gzip", ignoreCase = true) == true
                val stream: InputStream = if (isGzip) GZIPInputStream(buffered) else buffered

                JsonReader(InputStreamReader(stream, "UTF-8")).use { reader ->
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
                                                "station_id" -> id = reader.nextStrOrNull()
                                                "num_bikes_available" -> bikesField = reader.nextIntDef(0)
                                                "num_vehicles_available" -> vehiclesField = reader.nextIntDef(0)
                                                "num_docks_available" -> docks = reader.nextIntDef(0)
                                                "is_renting" -> renting = reader.nextBoolDef(true)
                                                else -> reader.skipValue()
                                            }
                                        }
                                        reader.endObject()

                                        if (id == STATION_ID_1 || id == STATION_ID_2) {
                                            val bikes = listOfNotNull(bikesField, vehiclesField).maxOrNull() ?: 0
                                            val parsed = HasamaStationData(bikes, docks, renting)
                                            if (id == STATION_ID_1) s1 = parsed
                                            if (id == STATION_ID_2) s2 = parsed
                                            if (s1 != null && s2 != null) break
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

            if (s1 == null && s2 == null) {
                HasamaStatus(nowStr, empty, empty, "データなし\n（再試行）")
            } else {
                HasamaStatus(nowStr, s1 ?: empty, s2 ?: empty, null)
            }
        } catch (e: Exception) {
            val reason = when (e) {
                is SocketTimeoutException -> "タイムアウト"
                is UnknownHostException -> "通信エラー"
                is SSLException -> "SSLエラー"
                else -> e.javaClass.simpleName
            }
            HasamaStatus(nowStr, empty, empty, "$reason\n（再試行）")
        }
    }

    private fun JsonReader.nextStrOrNull(): String? {
        return if (peek() == JsonToken.NULL) {
            nextNull()
            null
        } else {
            nextString()
        }
    }

    private fun JsonReader.nextIntDef(def: Int): Int {
        return when (peek()) {
            JsonToken.NULL -> { nextNull(); def }
            JsonToken.NUMBER, JsonToken.STRING -> nextString().toDoubleOrNull()?.toInt() ?: def
            else -> { skipValue(); def }
        }
    }

    private fun JsonReader.nextBoolDef(def: Boolean): Boolean {
        return when (peek()) {
            JsonToken.NULL -> { nextNull(); def }
            JsonToken.BOOLEAN -> nextBoolean()
            JsonToken.NUMBER, JsonToken.STRING -> {
                val raw = nextString()
                raw == "1" || raw.equals("true", ignoreCase = true)
            }
            else -> { skipValue(); def }
        }
    }
}

class HasamaRefreshWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val result = try {
            HasamaFetcher.fetch()
        } catch (e: Throwable) {
            val nowStr = SimpleDateFormat("HH:mm", Locale.JAPAN).format(Date())
            val empty = HasamaStationData(0, 0, false)
            HasamaStatus(nowStr, empty, empty, "エラー\n（再試行）")
        }

        if (result.error == null) {
            HasamaPrefs.save(applicationContext, result)
        }
        HasamaWidgetReceiver.renderResultToAll(applicationContext, result)
        return Result.success()
    }
}

class HasamaWidgetReceiver : AppWidgetProvider() {

    companion object {
        const val ACTION_REFRESH_HASAMA = "com.local.cyclewidget.ACTION_REFRESH_HASAMA"
        private const val WORK_NAME = "hasama_widget_manual_refresh"

        fun renderResultToAll(context: Context, data: HasamaStatus) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, HasamaWidgetReceiver::class.java)
            )
            for (id in ids) {
                manager.updateAppWidget(id, buildResultViews(context, data))
            }
        }

        private fun applyDockBadge(context: Context, views: RemoteViews, viewId: Int, docksCount: Int) {
            val (bgRes, textRes) = when {
                docksCount <= 0 -> R.color.widget_dock_full_bg to R.color.widget_dock_full_text
                docksCount <= 2 -> R.color.widget_dock_warn_bg to R.color.widget_dock_warn_text
                else -> R.color.widget_dock_bg to R.color.widget_dock_text
            }
            views.setInt(
                viewId,
                "setBackgroundTintList",
                context.getColor(bgRes)
            )
            views.setTextColor(viewId, context.getColor(textRes))
            views.setTextViewText(viewId, "返 $docksCount")
        }

        private fun buildBaseViews(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_hasama)

            val refreshIntent = Intent(context, HasamaWidgetReceiver::class.java).apply {
                action = ACTION_REFRESH_HASAMA
            }
            val refreshPending = PendingIntent.getBroadcast(
                context, 300, refreshIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btn_hasama_refresh, refreshPending)
            views.setOnClickPendingIntent(R.id.txt_hasama_status, refreshPending)

            val open1 = Intent(context, OpenHelloCyclingActivity::class.java).apply {
                putExtra(OpenHelloCyclingActivity.EXTRA_STATION_ID, HasamaFetcher.STATION_ID_1)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            views.setOnClickPendingIntent(
                R.id.card_hasama_1,
                PendingIntent.getActivity(
                    context, 301, open1,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )

            val open2 = Intent(context, OpenHelloCyclingActivity::class.java).apply {
                putExtra(OpenHelloCyclingActivity.EXTRA_STATION_ID, HasamaFetcher.STATION_ID_2)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            views.setOnClickPendingIntent(
                R.id.card_hasama_2,
                PendingIntent.getActivity(
                    context, 302, open2,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )

            return views
        }

        private fun buildInitialViews(context: Context): RemoteViews {
            val views = buildBaseViews(context)
            views.setTextViewText(R.id.txt_hasama_updated, "--:--")
            views.setTextViewText(R.id.btn_hasama_refresh, "↻")
            views.setViewVisibility(R.id.txt_hasama_status, View.VISIBLE)
            views.setViewVisibility(R.id.hasama_container, View.GONE)
            views.setTextViewText(R.id.txt_hasama_status, "↻ を押して取得")
            return views
        }

        private fun buildResultViews(context: Context, data: HasamaStatus): RemoteViews {
            val views = buildBaseViews(context)
            views.setTextViewText(R.id.txt_hasama_updated, data.updatedAt)
            views.setTextViewText(R.id.btn_hasama_refresh, "↻")

            if (data.error != null) {
                views.setViewVisibility(R.id.txt_hasama_status, View.VISIBLE)
                views.setViewVisibility(R.id.hasama_container, View.GONE)
                views.setTextViewText(R.id.txt_hasama_status, data.error)
                return views
            }

            views.setViewVisibility(R.id.txt_hasama_status, View.GONE)
            views.setViewVisibility(R.id.hasama_container, View.VISIBLE)

            val s1Text = if (data.station1.isRenting) "${data.station1.bikesAvailable}台" else "停止中"
            val s2Text = if (data.station2.isRenting) "${data.station2.bikesAvailable}台" else "停止中"

            views.setTextViewText(R.id.txt_hasama1_bikes, s1Text)
            applyDockBadge(context, views, R.id.txt_hasama1_docks, data.station1.docksAvailable)

            views.setTextViewText(R.id.txt_hasama2_bikes, s2Text)
            applyDockBadge(context, views, R.id.txt_hasama2_docks, data.station2.docksAvailable)

            return views
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val cached = HasamaPrefs.load(context)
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
        if (intent.action == ACTION_REFRESH_HASAMA) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, HasamaWidgetReceiver::class.java)
            )
            if (ids.isEmpty()) return

            for (id in ids) {
                val loadingViews = buildBaseViews(context)
                loadingViews.setTextViewText(R.id.txt_hasama_updated, "...")
                loadingViews.setTextViewText(R.id.btn_hasama_refresh, "…")
                manager.updateAppWidget(id, loadingViews)
            }

            val request = OneTimeWorkRequestBuilder<HasamaRefreshWorker>()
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
