package eg.alexandria.prayerlite

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

data class PrayerTarget(
    val id: String,
    val prayerUtcMs: Long,
    val alarmUtcMs: Long,
    val placeName: String,
    val prayerTimeStr: String,
    val mode: String = "pre"
)

object AlexandriaSchedule {
    private const val PREFS = "alex_schedule_prefs"
    private const val KEY_WEEK_JSON = "week_json"
    private const val KEY_PLACE_NAME = "place_name"
    private const val KEY_PLACE_TZ = "place_tz"
    private const val KEY_SUNRISE = "sunrise"
    private const val KEY_HIJRI = "hijri"
    private const val KEY_METHOD = "method_name"
    private const val KEY_LAST_SYNC_MS = "last_sync_ms"

    private data class CityCoord(
        val keywords: List<String>,
        val displayName: String,
        val lat: Double,
        val lng: Double,
        val tzId: String,
        val isEgypt: Boolean
    )

    private val KNOWN_CITIES = listOf(
        CityCoord(listOf("alexandria", "alex", "اسكندرية", "الإسكندرية"), "Alexandria, Egypt", 31.2001, 29.9187, "Africa/Cairo", true),
        CityCoord(listOf("cairo", "cario", "al qahirah", "القاهرة"), "Cairo, Egypt", 30.0444, 31.2357, "Africa/Cairo", true),
        CityCoord(listOf("giza", "الجيزة"), "Giza, Egypt", 30.0131, 31.2089, "Africa/Cairo", true),
        CityCoord(listOf("luxor", "الأقصر"), "Luxor, Egypt", 25.6872, 32.6396, "Africa/Cairo", true),
        CityCoord(listOf("aswan", "أسوان"), "Aswan, Egypt", 24.0889, 32.8998, "Africa/Cairo", true),
        CityCoord(listOf("port said", "بورسعيد"), "Port Said, Egypt", 31.2653, 32.3019, "Africa/Cairo", true),
        CityCoord(listOf("suez", "السويس"), "Suez, Egypt", 29.9668, 32.5498, "Africa/Cairo", true),
        CityCoord(listOf("mansoura", "المنصورة"), "Mansoura, Egypt", 31.0409, 31.3785, "Africa/Cairo", true),
        CityCoord(listOf("tanta", "طنطا"), "Tanta, Egypt", 30.7865, 31.0004, "Africa/Cairo", true),
        CityCoord(listOf("mecca", "makkah", "مكة"), "Mecca, Saudi Arabia", 21.4225, 39.8262, "Asia/Riyadh", false),
        CityCoord(listOf("medina", "madinah", "المدينة"), "Medina, Saudi Arabia", 24.5247, 39.5692, "Asia/Riyadh", false),
        CityCoord(listOf("riyadh", "الرياض"), "Riyadh, Saudi Arabia", 24.7136, 46.6753, "Asia/Riyadh", false),
        CityCoord(listOf("jeddah", "جدة"), "Jeddah, Saudi Arabia", 21.4858, 39.1925, "Asia/Riyadh", false),
        CityCoord(listOf("dubai", "دبي"), "Dubai, UAE", 25.2048, 55.2708, "Asia/Dubai", false),
        CityCoord(listOf("abu dhabi", "أبوظبي"), "Abu Dhabi, UAE", 24.4539, 54.3773, "Asia/Dubai", false),
        CityCoord(listOf("istanbul"), "Istanbul, Turkey", 41.0082, 28.9784, "Europe/Istanbul", false),
        CityCoord(listOf("london"), "London, United Kingdom", 51.5085, -0.1257, "Europe/London", false),
        CityCoord(listOf("paris"), "Paris, France", 48.8566, 2.3522, "Europe/Paris", false),
        CityCoord(listOf("new york", "nyc"), "New York, United States", 40.7128, -74.0060, "America/New_York", false),
        CityCoord(listOf("tokyo"), "Tokyo, Japan", 35.6762, 139.6503, "Asia/Tokyo", false)
    )

    private fun matchKnownCity(rawPlace: String): CityCoord? {
        val norm = rawPlace.trim().lowercase(Locale.US)
        return KNOWN_CITIES.firstOrNull { city ->
            city.keywords.any { kw -> norm.contains(kw) }
        }
    }

    fun savedPlaceName(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PLACE_NAME, "Alexandria, Egypt") ?: "Alexandria, Egypt"

    fun savedTimezone(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PLACE_TZ, "Africa/Cairo") ?: "Africa/Cairo"

    fun savedMethodName(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_METHOD, "Egyptian General Authority of Survey")
            ?: "Egyptian General Authority of Survey"

    fun savedSunrise(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SUNRISE, "06:30") ?: "06:30"

    fun savedHijri(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_HIJRI, "") ?: ""

    fun loadWeekRows(context: Context): List<JSONObject> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_WEEK_JSON, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(it) }
        }
        return out
    }

    fun todayDateKey(context: Context, utcMs: Long): String {
        val tz = TimeZone.getTimeZone(savedTimezone(context))
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = tz }.format(Date(utcMs))
    }

    fun isFridayInSavedZone(context: Context, utcMs: Long): Boolean {
        val tz = TimeZone.getTimeZone(savedTimezone(context))
        val cal = Calendar.getInstance(tz).apply { timeInMillis = utcMs }
        return cal.get(Calendar.DAY_OF_WEEK) == Calendar.FRIDAY
    }

    fun isSunriseBackupArmedToday(context: Context, utcMs: Long): Boolean {
        val armed = context.getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
            .getString("sunrise_backup_armed_date", "") ?: ""
        return armed.isNotEmpty() && armed == todayDateKey(context, utcMs)
    }

    fun setSunriseBackupArmedToday(context: Context, utcMs: Long, armed: Boolean) {
        val dk = if (armed) todayDateKey(context, utcMs) else ""
        context.getSharedPreferences("alex_settings", Context.MODE_PRIVATE).edit()
            .putString("sunrise_backup_armed_date", dk)
            .apply()
    }

    fun ensureDefaultSchedule(context: Context, internetNowMs: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getString(KEY_WEEK_JSON, null).isNullOrEmpty()) return
        val alex = KNOWN_CITIES.first()
        saveCalculatedOfflineWeek(prefs, alex.displayName, alex.lat, alex.lng, alex.tzId, true, internetNowMs)
    }

    fun syncWeek(context: Context, internetNowMs: Long, placeInput: String? = null, force: Boolean = false): Boolean {
        val rawPlace = (placeInput ?: savedPlaceName(context)).trim().ifEmpty { "Alexandria, Egypt" }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val known = matchKnownCity(rawPlace)
        val targetQuery = known?.displayName ?: rawPlace

        if (!force &&
            prefs.getString(KEY_PLACE_NAME, null).equals(targetQuery, ignoreCase = true) &&
            !prefs.getString(KEY_WEEK_JSON, null).isNullOrEmpty() &&
            internetNowMs - prefs.getLong(KEY_LAST_SYNC_MS, 0L) < 7 * 24 * 3600_000L
        ) {
            return true
        }

        // 1) Try fast Aladhan calendar fetch (single request per month)
        val liveOk = runCatching { fetchAladhanWeek(prefs, targetQuery, known, internetNowMs) }.getOrDefault(false)
        if (liveOk) return true

        // 2) Try Open-Meteo geocoding + local astronomical formula for unknown cities
        val geocoded = if (known == null) runCatching { geocodeCity(targetQuery) }.getOrNull() else null
        val coord = known ?: geocoded
        if (coord != null) {
            saveCalculatedOfflineWeek(prefs, coord.displayName, coord.lat, coord.lng, coord.tzId, coord.isEgypt, internetNowMs)
            return true
        }

        return false
    }

    private fun fetchAladhanWeek(
        prefs: android.content.SharedPreferences,
        targetPlace: String,
        known: CityCoord?,
        internetNowMs: Long
    ): Boolean {
        val calUtc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = internetNowMs }
        val yr = calUtc.get(Calendar.YEAR)
        val mo = calUtc.get(Calendar.MONTH) + 1
        val encoded = URLEncoder.encode(targetPlace, "UTF-8")
        val isEgypt = known?.isEgypt ?: targetPlace.lowercase(Locale.US).contains("egypt")
        val methodParam = if (isEgypt) "&method=5" else ""

        val urlStr = if (known != null) {
            "https://api.aladhan.com/v1/calendar/" + yr + "/" + mo + "?latitude=" + known.lat + "&longitude=" + known.lng + methodParam
        } else {
            "https://api.aladhan.com/v1/calendarByAddress/" + yr + "/" + mo + "?address=" + encoded + methodParam
        }

        val month1Data = fetchJsonArrayFromAladhan(urlStr) ?: return false
        if (month1Data.length() == 0) return false

        val firstMeta = month1Data.getJSONObject(0).getJSONObject("meta")
        val tzId = known?.tzId ?: firstMeta.optString("timezone", "Africa/Cairo").ifEmpty { "Africa/Cairo" }
        val tz = TimeZone.getTimeZone(tzId)
        val methodName = firstMeta.optJSONObject("method")?.optString("name", "")?.ifEmpty {
            if (isEgypt) "Egyptian General Authority of Survey" else "Islamic Prayer Authority"
        } ?: if (isEgypt) "Egyptian General Authority of Survey" else "Islamic Prayer Authority"

        val dayByKey = LinkedHashMap<String, JSONObject>()
        var todaySunrise = ""
        var todayHijri = ""

        val keyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = tz }
        val todayKey = keyFmt.format(Date(internetNowMs))

        fun ingestMonth(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val dateObj = item.optJSONObject("date") ?: continue
                val gregDate = dateObj.optJSONObject("gregorian")?.optString("date", "") ?: ""
                // Aladhan gregorian.date is dd-MM-yyyy
                val parts = gregDate.split("-")
                if (parts.size != 3) continue
                val dateKey = parts[2] + "-" + parts[1] + "-" + parts[0]
                val timings = item.optJSONObject("timings") ?: continue
                val dayObj = JSONObject().put("dateKey", dateKey)
                for (p in listOf("Fajr", "Dhuhr", "Asr", "Maghrib", "Isha")) {
                    dayObj.put(p, timings.getString(p).substringBefore(" ").trim())
                }
                val sr = timings.optString("Sunrise", "").substringBefore(" ").trim()
                if (sr.isNotEmpty()) dayObj.put("Sunrise", sr)
                dayByKey[dateKey] = dayObj
                if (dateKey == todayKey) {
                    todaySunrise = sr
                    val hObj = dateObj.optJSONObject("hijri")
                    if (hObj != null) {
                        val hd = hObj.optString("day", "")
                        val hm = hObj.optJSONObject("month")?.optString("en", "") ?: ""
                        val hy = hObj.optString("year", "")
                        if (hd.isNotEmpty() && hm.isNotEmpty()) {
                            todayHijri = hd + " " + hm + " " + hy + " AH"
                        }
                    }
                }
            }
        }

        ingestMonth(month1Data)

        // Check if 7-day range crosses into next calendar month
        val lastNeedKey = keyFmt.format(Date(internetNowMs + 6 * 86_400_000L))
        if (!dayByKey.containsKey(lastNeedKey)) {
            val nextCal = Calendar.getInstance(tz).apply {
                timeInMillis = internetNowMs + 6 * 86_400_000L
            }
            val ny = nextCal.get(Calendar.YEAR)
            val nm = nextCal.get(Calendar.MONTH) + 1
            val nextUrl = if (known != null) {
                "https://api.aladhan.com/v1/calendar/" + ny + "/" + nm + "?latitude=" + known.lat + "&longitude=" + known.lng + methodParam
            } else {
                "https://api.aladhan.com/v1/calendarByAddress/" + ny + "/" + nm + "?address=" + encoded + methodParam
            }
            val month2Data = runCatching { fetchJsonArrayFromAladhan(nextUrl) }.getOrNull()
            if (month2Data != null) ingestMonth(month2Data)
        }

        val out = JSONArray()
        for (offset in 0 until 7) {
            val k = keyFmt.format(Date(internetNowMs + offset * 86_400_000L))
            val row = dayByKey[k]
            if (row != null) {
                out.put(row)
            } else if (known != null) {
                val calc = computeAstronomicalDay(k, known.lat, known.lng, tz, known.isEgypt)
                out.put(calc.first)
            }
        }

        if (out.length() == 0) return false

        prefs.edit()
            .putString(KEY_PLACE_NAME, targetPlace)
            .putString(KEY_PLACE_TZ, tzId)
            .putString(KEY_WEEK_JSON, out.toString())
            .putString(KEY_SUNRISE, todaySunrise)
            .putString(KEY_HIJRI, todayHijri)
            .putString(KEY_METHOD, methodName)
            .putLong(KEY_LAST_SYNC_MS, internetNowMs)
            .apply()
        return true
    }

    private fun fetchJsonArrayFromAladhan(urlStr: String): JSONArray? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = 6000
            setRequestProperty("User-Agent", "PrayerTimes/2.0 (Android)")
        }
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            return null
        }
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        return JSONObject(body).optJSONArray("data")
    }

    private fun geocodeCity(query: String): CityCoord? {
        val enc = URLEncoder.encode(query, "UTF-8")
        val url = "https://geocoding-api.open-meteo.com/v1/search?name=" + enc + "&count=1&language=en&format=json"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("User-Agent", "PrayerTimes/2.0 (Android)")
        }
        val body = try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val results = JSONObject(body).optJSONArray("results") ?: return null
        if (results.length() == 0) return null
        val first = results.getJSONObject(0)
        val name = first.optString("name", query)
        val country = first.optString("country", "")
        val display = if (country.isNotEmpty()) name + ", " + country else name
        val lat = first.getDouble("latitude")
        val lng = first.getDouble("longitude")
        val tzId = first.optString("timezone", "UTC").ifEmpty { "UTC" }
        val cc = first.optString("country_code", "")
        return CityCoord(listOf(), display, lat, lng, tzId, cc.equals("EG", ignoreCase = true))
    }

    private fun saveCalculatedOfflineWeek(
        prefs: android.content.SharedPreferences,
        placeName: String,
        lat: Double,
        lng: Double,
        tzId: String,
        isEgypt: Boolean,
        internetNowMs: Long
    ) {
        val tz = TimeZone.getTimeZone(tzId)
        val keyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = tz }
        val out = JSONArray()
        var firstSunrise = "06:30"
        for (offset in 0 until 7) {
            val k = keyFmt.format(Date(internetNowMs + offset * 86_400_000L))
            val res = computeAstronomicalDay(k, lat, lng, tz, isEgypt)
            out.put(res.first)
            if (offset == 0) firstSunrise = res.second
        }
        val method = if (isEgypt) "Egyptian General Authority of Survey" else "Muslim World League"
        prefs.edit()
            .putString(KEY_PLACE_NAME, placeName)
            .putString(KEY_PLACE_TZ, tzId)
            .putString(KEY_WEEK_JSON, out.toString())
            .putString(KEY_SUNRISE, firstSunrise)
            .putString(KEY_HIJRI, "Offline Astronomical Schedule")
            .putString(KEY_METHOD, method)
            .putLong(KEY_LAST_SYNC_MS, internetNowMs)
            .apply()
    }

    private fun computeAstronomicalDay(
        dateKey: String,
        latDeg: Double,
        lngDeg: Double,
        tz: TimeZone,
        isEgypt: Boolean
    ): Pair<JSONObject, String> {
        val parts = dateKey.split("-").map { it.toInt() }
        var y = parts[0]
        var m = parts[1]
        val dDay = parts[2]

        val noonFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = tz }
        val noonMs = noonFmt.parse(dateKey + " 12:00")?.time ?: System.currentTimeMillis()
        val tzHours = tz.getOffset(noonMs) / 3600000.0

        if (m <= 2) { y -= 1; m += 12 }
        val a = floor(y / 100.0)
        val b = 2.0 - a + floor(a / 4.0)
        val jd = floor(365.25 * (y + 4716)) + floor(30.6001 * (m + 1)) + dDay + b - 1524.5

        val d = jd - 2451545.0 + 0.5 - lngDeg / 360.0
        val g = Math.toRadians(((357.529 + 0.98560028 * d) % 360.0 + 360.0) % 360.0)
        val qDeg = ((280.459 + 0.98564736 * d) % 360.0 + 360.0) % 360.0
        val lRad = Math.toRadians(((qDeg + 1.915 * sin(g) + 0.020 * sin(2 * g)) % 360.0 + 360.0) % 360.0)
        val eRad = Math.toRadians(23.439 - 0.00000036 * d)

        val decl = asin(sin(eRad) * sin(lRad))
        var raHours = Math.toDegrees(atan2(cos(eRad) * sin(lRad), cos(lRad))) / 15.0
        while (raHours < 0.0) raHours += 24.0
        while (raHours >= 24.0) raHours -= 24.0

        var eqt = qDeg / 15.0 - raHours
        if (eqt > 12.0) eqt -= 24.0
        if (eqt < -12.0) eqt += 24.0

        val dhuhr = 12.0 + tzHours - lngDeg / 15.0 - eqt
        val latRad = Math.toRadians(latDeg)

        fun sunAngleHours(angleDeg: Double): Double {
            val top = -sin(Math.toRadians(angleDeg)) - sin(latRad) * sin(decl)
            val bottom = cos(latRad) * cos(decl)
            val cosH = (top / bottom).coerceIn(-0.9999, 0.9999)
            return Math.toDegrees(acos(cosH)) / 15.0
        }

        fun asrHours(): Double {
            val angleRad = atan(1.0 / (1.0 + tan(abs(latRad - decl))))
            val top = sin(angleRad) - sin(latRad) * sin(decl)
            val bottom = cos(latRad) * cos(decl)
            val cosH = (top / bottom).coerceIn(-0.9999, 0.9999)
            return Math.toDegrees(acos(cosH)) / 15.0
        }

        val fajrAngle = if (isEgypt) 19.5 else 18.0
        val ishaAngle = if (isEgypt) 17.5 else 17.0

        val fajrH = dhuhr - sunAngleHours(fajrAngle)
        val sunriseH = dhuhr - sunAngleHours(0.833)
        val dhuhrH = dhuhr + (1.0 / 60.0)
        val asrH = dhuhr + asrHours()
        val maghribH = dhuhr + sunAngleHours(0.833)
        val ishaH = dhuhr + sunAngleHours(ishaAngle)

        fun fmtH(hr: Double): String {
            var mins = (hr * 60.0).roundToInt()
            mins = ((mins % 1440) + 1440) % 1440
            return String.format(Locale.US, "%02d:%02d", mins / 60, mins % 60)
        }

        val srStr = fmtH(sunriseH)
        val obj = JSONObject()
            .put("dateKey", dateKey)
            .put("Fajr", fmtH(fajrH))
            .put("Sunrise", srStr)
            .put("Dhuhr", fmtH(dhuhrH))
            .put("Asr", fmtH(asrH))
            .put("Maghrib", fmtH(maghribH))
            .put("Isha", fmtH(ishaH))
        return Pair(obj, srStr)
    }

    fun nextAlarmTarget(context: Context, internetNowMs: Long, leadMinutes: Int = 15): PrayerTarget? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val settingsPrefs = context.getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_WEEK_JSON, null) ?: return null
        val placeName = prefs.getString(KEY_PLACE_NAME, "Alexandria, Egypt") ?: "Alexandria, Egypt"
        val tzId = prefs.getString(KEY_PLACE_TZ, "Africa/Cairo") ?: "Africa/Cairo"
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return null
        val parser = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
            timeZone = TimeZone.getTimeZone(tzId)
        }
        val dispFmt = SimpleDateFormat("h:mm a", Locale.US).apply {
            timeZone = TimeZone.getTimeZone(tzId)
        }
        val leadMs = leadMinutes * 60_000L
        var best: PrayerTarget? = null

        for (i in 0 until arr.length()) {
            val day = arr.getJSONObject(i)
            val dateKey = day.getString("dateKey")
            for (p in listOf("Fajr", "Dhuhr", "Asr", "Maghrib", "Isha")) {
                if (!settingsPrefs.getBoolean("enabled_" + p, true)) continue
                val time24 = day.getString(p)
                val prayerMs = parser.parse(dateKey + " " + time24)?.time ?: continue
                val pretty = dispFmt.format(Date(prayerMs))

                val preMs = prayerMs - leadMs
                if (preMs > internetNowMs + 1000L) {
                    val cand = PrayerTarget(p, prayerMs, preMs, placeName, pretty, "pre")
                    if (best == null || cand.alarmUtcMs < best.alarmUtcMs) best = cand
                }
                if (prayerMs > internetNowMs + 1000L) {
                    val cand = PrayerTarget(p, prayerMs, prayerMs, placeName, pretty, "adhan")
                    if (best == null || cand.alarmUtcMs < best.alarmUtcMs) best = cand
                }
            }
            if (isSunriseBackupArmedToday(context, internetNowMs) && dateKey == todayDateKey(context, internetNowMs)) {
                val sr24 = day.optString("Sunrise", savedSunrise(context))
                val srMs = parser.parse(dateKey + " " + sr24)?.time
                if (srMs != null && srMs > internetNowMs + 1000L) {
                    val cand = PrayerTarget("Sunrise", srMs, srMs, placeName, dispFmt.format(Date(srMs)), "sunrise-backup")
                    if (best == null || cand.alarmUtcMs < best.alarmUtcMs) best = cand
                }
            }
        }
        return best
    }
}
