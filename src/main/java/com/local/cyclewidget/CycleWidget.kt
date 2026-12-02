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

data class CycleStatus(
    val updatedAt: String,
    val bikesAvailable: Int,
    val docksAvailable: Int,
    val capacity: Int,
    val isRenting: Boolean,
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
                    nowStr, 0, 0, 6, false, "",
                    "ステーション情報が見つかりません\n（タップで再試行）"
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
                    nowStr, 0, 0, 6, false, "",
                    "空き状況データが見つかりません\n（タップで再試行）"
                )
            }

            val vehicleSummary = buildVehicleSummary(context, rawStatus.vehicleTypeCounts)
            CycleStatus(
                updatedAt = nowStr,
                bikesAvailable = rawStatus.bikesAvailable,
                docksAvailable = rawStatus.docksAvailable,
                capacity = meta.capacity,
                isRenting = rawStatus.isRenting,
                vehicleSummary = vehicleSummary,
                error = null
            )
        } catch (e: Exception) {
            val reason = when (e) {
                is SocketTimeoutException -> "タイムアウト"
                is UnknownHostException -> "オフライン/通信制限"
                is HttpStatusException -> "HTTP ${e.code}"
                is SSLException -> "SSLエラー"
                is IllegalStateException -> "JSON解析エラー"
                else -> e.javaClass.simpleName
            }
            CycleStatus(nowStr, 0, 0, 6, false, "", "取得エラー: $reason\n（タップで再試行）")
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
        return if (isGzip) G
