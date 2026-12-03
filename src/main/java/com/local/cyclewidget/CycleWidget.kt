package com.local.cyclewidget

import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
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

data class CycleStatus(
    val updatedAt: String,
    val bikesAvailable: Int,
    val docksAvailable: Int,
    val capacity: Int,
    val isRenting: Boolean,
    val disabledBikes: Int = 0,
    val vehicleSummary: String = "",
    val error: String? = null
)

data class StationMeta(
    val stationId: String,
    val capacity: Int
)

data class RawStationStatus(
    val bikesAvailable: Int,
    val docksAvailable: Int,
    val isRenting: Boolean,
    val disabledBikes: Int,
    val vehicleTypeCounts: Map<String, Int>
)

private class HttpStatusException(val code: Int) : Exception("HTTP $code")

object CyclePrefs {
    private const val PREFS_NAME = "cycle_widget_prefs_v2"
    private const val KEY_STATION_ID = "station_id"
    private const val KEY_CAPACITY = "capacity"
    private const val KEY_VEHICLE_TYPES = "vehicle_types"

    private const val KEY_HAS_CACHE = "has_cache"
    private const val KEY_LAST_UPDATED = "last_updated"
    private const val KEY_LAST_BIKES = "last_bikes"
    private const val KEY_LAST_DOCKS = "last_docks"
    private const val KEY_LAST_RENTING = "last_renting"
    private const val KEY_LAST_DISABLED = "last_disabled"
    private const val KEY_LAST_VEHICLES = "last_vehicles"

    fun prefs(context: Context): SharedPreferences =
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

    fun loadVehicleTypes(context: Context): Map<String, String> {
        val raw = prefs(context).getString(KEY_VEHICLE_TYPES, null) ?: return emptyMap()
        val map = mutableMapOf<String, String>()
        raw.lineSequence().forEach { line ->
            val idx = line.indexOf('=')
            if (idx > 0) {
                map[line.substring(0, idx)] = line.substring(idx + 1)
            }
        }
        return map
    }

    fun saveVehicleTypes(context: Context, map: Map<String, String>) {
        val serialized = map.entries.joinToString("\n") { (k, v) ->
            "$k=${v.replace("\n", " ")}"
        }
        prefs(context).edit().putString(KEY_VEHICLE_TYPES, serialized).apply()
    }

    fun saveLastStatus(context: Context, status: CycleStatus) {
        prefs(context).edit()
            .putBoolean(KEY_HAS_CACHE, true)
            .putString(KEY_LAST_UPDATED, status.updatedAt)
            .putInt(KEY_LAST_BIKES, status.bikesAvailable)
            .putInt(KEY_LAST_DOCKS, status.docksAvailable)
            .putInt(KEY_CAPACITY, status.capacity)
            .putBoolean(KEY_LAST_RENTING, status.isRenting)
            .putInt(KEY_LAST_DISABLED, status.disabledBikes)
            .putString(KEY_LAST_VEHICLES, status.vehicleSummary)
            .apply()
    }

    fun loadLastStatus(context: Context): CycleStatus? {
        val p = prefs(context)
        if (!p.getBoolean(KEY_HAS_CACHE, false)) return null
        return CycleStatus(
            updatedAt = p.getString(KEY_LAST_UPDATED, "--:--") ?: "--:--",
            bikesAvailable = p.getInt(KEY_LAST_BIKES, 0),
            docksAvailable = p.getInt(KEY_LAST_DOCKS, 0),
            capacity = p.getInt(KEY_CAPACITY, 6),
            isRenting = p.getBoolean(KEY_LAST_RENTING, true),
            disabledBikes = p.getInt(KEY_LAST_DISABLED, 0),
            vehicleSummary = p.getString(KEY_LAST_VEHICLES, "") ?: "",
            error = null
        )
    }
}

object HelloCyclingFetcher {
    private const val STATION_INFO_URL =
        "https://api-public.odpt.org/api/v4/gbfs/hellocycling/station_information.json"
    private const val STATION_STATUS_URL =
        "https://api-public.odpt.org/api/v4/gbfs/hellocycling/station_status.json"
    private const val VEHICLE_TYPES_URL =
        "https://api-public.odpt.org/api/v4/gbfs/hellocycling/vehicle_types.json"

    private const val TARGET_NAME = "市営二宮第二団地"

    fun fetch(context: Context): CycleStatus {
        val nowStr = SimpleDateFormat("HH:mm", Locale.JAPAN).format(Date())
        return try {
            var meta = CyclePrefs.getStationMeta(context)
            if (meta == null) {
                meta = findStationMetaByName(TARGET_NAME)
                if (meta != null) CyclePrefs.saveStationMeta(context, meta)
            }
            if (meta == null) {
                return CycleStatus(
                    nowStr, 0, 0, 6, false, 0, "",
                    "情報なし\n（再試行）"
                )
            }

            var rawStatus = findStationStatus(meta.stationId)
            if (rawStatus == null) {
                CyclePrefs.clearStationMeta(context)
                meta = findStationMetaByName(TARGET_NAME)
                if (meta != null) {
                    CyclePrefs.saveStationMeta(context, meta)
                    rawStatus = findStationStatus(meta.stationId)
                }
            }

            if (meta == null || rawStatus == null) {
                return CycleStatus(
                    nowStr, 0, 0, 6, false, 0, "",
                    "データなし\n（再試行）"
                )
            }

            val vehicleSummary = buildVehicleSummary(context, rawStatus.vehicleTypeCounts)
            CycleStatus(
                updatedAt = nowStr,
                bikesAvailable = rawStatus.bikesAvailable,
                docksAvailable = rawStatus.docksAvailable,
                capacity = meta.capacity,
                isRenting = rawStatus.isRenting,
                disabledBikes = rawStatus.disabledBikes,
                vehicleSummary = vehicleSummary,
                error = null
            )
        } catch (e: Exception) {
            val reason = when (e) {
                is SocketTimeoutException -> "タイムアウト"
                is UnknownHostException -> "通信エラー"
                is HttpStatusException -> "HTTP ${e.code}"
                is SSLException -> "SSLエラー"
                is IllegalStateException -> "解析エラー"
                else -> e.javaClass.simpleName
            }
            CycleStatus(nowStr, 0, 0, 6, false, 0, "", "$reason\n（タップで再試行）")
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
        conn.setRequestProperty("Accept-Language", "ja,en-US;q=0.9,en;q=0.8")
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
            JsonToken.NULL -> {
                nextNull()
                defaultValue
            }
            JsonToken.NUMBER, JsonToken.STRING -> {
                nextString().toDoubleOrNull()?.toInt() ?: defaultValue
            }
            else -> {
                skipValue()
                defaultValue
            }
        }
    }

    private fun JsonReader.nextBooleanOrDefault(defaultValue: Boolean): Boolean {
        return when (peek()) {
            JsonToken.NULL -> {
                nextNull()
                defaultValue
            }
            JsonToken.BOOLEAN -> nextBoolean()
            JsonToken.NUMBER, JsonToken.STRING -> {
                val raw = nextString()
                raw == "1" || raw.equals("true", ignoreCase = true)
            }
            else -> {
                skipValue()
                defaultValue
            }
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

    private fun findStationStatus(targetId: String): RawStationStatus? {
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
                                    var disabledBikesField = 0
                                    var disabledVehiclesField = 0
                                    var renting = true
                                    val typeCounts = linkedMapOf<String, Int>()
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        when (reader.nextName()) {
                                            "station_id" -> id = reader.nextStringOrNull()
                                            "num_bikes_available" -> bikesField = reader.nextIntOrDefault(0)
                                            "num_vehicles_available" -> vehiclesField = reader.nextIntOrDefault(0)
                                            "num_docks_available" -> docks = reader.nextIntOrDefault(0)
                                            "num_bikes_disabled" -> disabledBikesField = reader.nextIntOrDefault(0)
                                            "num_vehicles_disabled" -> disabledVehiclesField = reader.nextIntOrDefault(0)
                                            "is_renting" -> renting = reader.nextBooleanOrDefault(true)
                                            "vehicle_types_available" -> {
                                                when (reader.peek()) {
                                                    JsonToken.BEGIN_ARRAY -> {
                                                        reader.beginArray()
                                                        while (reader.hasNext()) {
                                                            var typeId: String? = null
                                                            var count = 0
                                                            reader.beginObject()
                                                            while (reader.hasNext()) {
                                                                when (reader.nextName()) {
                                                                    "vehicle_type_id" -> typeId = reader.nextStringOrNull()
                                                                    "count" -> count = reader.nextIntOrDefault(0)
                                                                    else -> reader.skipValue()
                                                                }
                                                            }
                                                            reader.endObject()
                                                            if (!typeId.isNullOrEmpty() && count > 0) {
                                                                typeCounts[typeId] = (typeCounts[typeId] ?: 0) + count
                                                            }
                                                        }
                                                        reader.endArray()
                                                    }
                                                    JsonToken.BEGIN_OBJECT -> {
                                                        reader.beginObject()
                                                        while (reader.hasNext()) {
                                                            val typeId = reader.nextName()
                                                            val count = reader.nextIntOrDefault(0)
                                                            if (typeId.isNotEmpty() && count > 0) {
                                                                typeCounts[typeId] = (typeCounts[typeId] ?: 0) + count
                                                            }
                                                        }
                                                        reader.endObject()
                                                    }
                                                    else -> reader.skipValue()
                                                }
                                            }
                                            else -> reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                    if (id == targetId) {
                                        val availableCandidates = listOfNotNull(bikesField, vehiclesField)
                                        val bikes = when {
                                            availableCandidates.isNotEmpty() -> availableCandidates.max()
                                            typeCounts.isNotEmpty() -> typeCounts.values.sum()
                                            else -> 0
                                        }
                                        val disabled = maxOf(disabledBikesField, disabledVehiclesField)
                                        return RawStationStatus(bikes, docks, renting, disabled, typeCounts)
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

    private fun buildVehicleSummary(
        context: Context,
        counts: Map<String, Int>
    ): String {
        val active = counts.filterValues { it > 0 }
        if (active.isEmpty()) return ""

        var typeMap = CyclePrefs.loadVehicleTypes(context)
        val hasUnknown = active.keys.any { !typeMap.containsKey(it) }
        if (typeMap.isEmpty() || hasUnknown) {
            val fetched = fetchVehicleTypes()
            if (fetched.isNotEmpty()) {
                typeMap = fetched
                CyclePrefs.saveVehicleTypes(context, fetched)
            }
        }

        return active.entries.joinToString(" / ") { (id, count) ->
            val label = typeMap[id] ?: "車種$id"
            "$label ${count}台"
        }
    }

    private fun fetchVehicleTypes(): Map<String, String> {
        val conn = openConnection(VEHICLE_TYPES_URL)
        val result = mutableMapOf<String, String>()
        try {
            JsonReader(InputStreamReader(openDecodedStream(conn), "UTF-8")).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() == "data") {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            if (reader.nextName() == "vehicle_types") {
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    var id: String? = null
                                    var name: String? = null
                                    var formFactor: String? = null
                                    var propulsion: String? = null
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        when (reader.nextName()) {
                                            "vehicle_type_id" -> id = reader.nextStringOrNull()
                                            "name" -> name = readLocalizedOrString(reader)
                                            "form_factor" -> formFactor = reader.nextStringOrNull()
                                            "propulsion_type" -> propulsion = reader.nextStringOrNull()
                                            else -> reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                    if (!id.isNullOrEmpty()) {
                                        result[id] = formatVehicleLabel(name, formFactor, propulsion)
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
        } catch (_: Exception) {
            return emptyMap()
        } finally {
            conn.disconnect()
        }
        return result
    }

    private fun readLocalizedOrString(reader: JsonReader): String? {
        return when (reader.peek()) {
            JsonToken.NULL -> {
                reader.nextNull()
                null
            }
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
            else -> {
                reader.skipValue()
                null
            }
        }
    }

    private fun formatVehicleLabel(
        name: String?,
        formFactor: String?,
        propulsion: String?
    ): String {
        val cleaned = name?.trim()
        if (!cleaned.isNullOrEmpty()) {
            return when {
                cleaned.equals("electric_assist", ignoreCase = true) -> "電動アシスト"
                cleaned.equals("bicycle", ignoreCase = true) -> "自転車"
                cleaned.contains("電動アシスト自転車") -> cleaned.replace("電動アシスト自転車", "電動アシスト")
                else -> cleaned
            }
        }
        return when (formFactor) {
            "bicycle" -> when (propulsion) {
                "electric_assist" -> "電動アシスト"
                "electric" -> "電動サイクル"
                else -> "自転車"
            }
            "cargo_bicycle" -> "子乗せ/カーゴ"
            "scooter_standing" -> "電動キックボード"
            "scooter_seated", "moped" -> "電動スクーター"
            else -> "自転車"
        }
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
            CycleStatus(
                nowStr, 0, 0, 6, false, 0, "",
                "エラー: ${e.javaClass.simpleName}\n（タップで再試行）"
            )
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
        private const val WORK_NAME = "cycle_widget_manual_refresh"

        fun renderResultToAll(context: Context, data: CycleStatus) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, CycleWidgetReceiver::class.java)
            )
            for (id in ids) {
                manager.updateAppWidget(id, buildResultViews(context, data))
            }
        }

        private fun buildBaseViews(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_cycle)

            val refreshIntent = Intent(context, CycleWidgetReceiver::class.java).apply {
                action = ACTION_REFRESH
            }
            val refreshPendingIntent = PendingIntent.getBroadcast(
                context,
                200,
                refreshIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btn_refresh, refreshPendingIntent)
            views.setOnClickPendingIntent(R.id.txt_status, refreshPendingIntent)

            val openIntent = Intent(context, OpenHelloCyclingActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            val openPendingIntent = PendingIntent.getActivity(
                context,
                201,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.txt_station, openPendingIntent)
            views.setOnClickPendingIntent(R.id.card_main, openPendingIntent)

            return views
        }

        private fun buildInitialViews(context: Context): RemoteViews {
            val views = buildBaseViews(context)
            views.setTextViewText(R.id.txt_updated, "--:--")
            views.setTextViewText(R.id.btn_refresh, "↻")
            views.setViewVisibility(R.id.txt_status, View.VISIBLE)
            views.setViewVisibility(R.id.cycle_container, View.GONE)
            views.setTextViewText(R.id.txt_status, "↻ を押して取得")
            return views
        }

        private fun buildResultViews(context: Context, data: CycleStatus): RemoteViews {
            val views = buildBaseViews(context)
            views.setTextViewText(R.id.txt_updated, data.updatedAt)
            views.setTextViewText(R.id.btn_refresh, "↻")

            if (data.error != null) {
                views.setViewVisibility(R.id.txt_status, View.VISIBLE)
                views.setViewVisibility(R.id.cycle_container, View.GONE)
                views.setTextViewText(R.id.txt_status, data.error)
                return views
            }

            views.setViewVisibility(R.id.txt_status, View.GONE)
            views.setViewVisibility(R.id.cycle_container, View.VISIBLE)

            if (!data.isRenting) {
                views.setTextViewText(R.id.txt_bikes_label, "ステータス")
                views.setTextViewText(R.id.txt_bikes_count, "停止中")
                views.setViewVisibility(R.id.txt_bikes_capacity, View.GONE)
            } else {
                views.setTextViewText(R.id.txt_bikes_label, "貸出可能")
                views.setTextViewText(R.id.txt_bikes_count, "${data.bikesAvailable}台")
                views.setViewVisibility(R.id.txt_bikes_capacity, View.VISIBLE)
                views.setTextViewText(R.id.txt_bikes_capacity, "/ ${data.capacity}")
            }

            val (dockBgRes, dockTextRes) = when {
                data.docksAvailable <= 0 -> R.color.widget_dock_full_bg to R.color.widget_dock_full_text
                data.docksAvailable <= 2 -> R.color.widget_dock_warn_bg to R.color.widget_dock_warn_text
                else -> R.color.widget_dock_bg to R.color.widget_dock_text
            }
            views.setInt(
                R.id.txt_docks_num,
                "setBackgroundTintList",
                ColorStateList.valueOf(context.getColor(dockBgRes))
            )
            views.setTextColor(R.id.txt_docks_num, context.getColor(dockTextRes))
            views.setTextViewText(R.id.txt_docks_num, "返却枠 ${data.docksAvailable}")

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
            val views = if (cached != null) {
                buildResultViews(context, cached)
            } else {
                buildInitialViews(context)
            }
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
                loadingViews.setTextViewText(R.id.txt_updated, "...")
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
