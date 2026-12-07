package eg.alexandria.prayerlite

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.icu.util.Calendar as IcuCalendar
import android.icu.util.IslamicCalendar
import android.icu.util.TimeZone as IcuTimeZone
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

data class HolidayItem(
    val dateKey: String,
    val name: String,
    val category: String,
    val isVacation: Boolean
)

data class HijriParts(val day: Int, val month: Int, val year: Int, val monthName: String, val label: String)

object NativeHolidays {
    private val HIJRI_MONTHS = arrayOf(
        "Muharram", "Safar", "Rabi al-Awwal", "Rabi al-Thani",
        "Jumada al-Ula", "Jumada al-Thani", "Rajab", "Sha'ban",
        "Ramadan", "Shawwal", "Dhu al-Qi'dah", "Dhu al-Hijjah"
    )
    private val ISLAMIC_MAJORITY = setOf("EG", "SA", "AE", "TR", "PK", "ID", "MY", "MA", "DZ", "TN", "JO", "KW", "QA", "BH", "OM")
    private val COUNTRY_NAMES = mapOf(
        "EG" to "Egypt",
        "SA" to "Saudi Arabia",
        "AE" to "United Arab Emirates",
        "TR" to "Turkey",
        "GB" to "United Kingdom",
        "US" to "United States",
        "FR" to "France",
        "JP" to "Japan"
    )

    fun countryCode(place: String, tzId: String): String {
        val fromTz = when (tzId) {
            "Africa/Cairo" -> "EG"
            "Asia/Riyadh" -> "SA"
            "Asia/Dubai" -> "AE"
            "Europe/Istanbul" -> "TR"
            "Europe/London" -> "GB"
            "America/New_York", "America/Chicago", "America/Los_Angeles" -> "US"
            "Europe/Paris" -> "FR"
            "Asia/Tokyo" -> "JP"
            else -> ""
        }
        if (fromTz.isNotEmpty()) return fromTz
        val lp = place.lowercase(Locale.US)
        return when {
            lp.contains("egypt") || lp.contains("cairo") || lp.contains("alexandria") -> "EG"
            lp.contains("saudi") || lp.contains("mecca") || lp.contains("medina") || lp.contains("riyadh") -> "SA"
            lp.contains("dubai") || lp.contains("uae") || lp.contains("abu dhabi") -> "AE"
            lp.contains("london") || lp.contains("united kingdom") -> "GB"
            lp.contains("new york") || lp.contains("united states") -> "US"
            lp.contains("paris") || lp.contains("france") -> "FR"
            lp.contains("tokyo") || lp.contains("japan") -> "JP"
            lp.contains("turkey") || lp.contains("istanbul") -> "TR"
            else -> "EG"
        }
    }

    fun countryLabel(cc: String): String = COUNTRY_NAMES[cc] ?: cc

    fun hijriPartsForYmd(y: Int, m: Int, d: Int): HijriParts {
        val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(y, m - 1, d, 12, 0, 0)
        }
        val cal = IslamicCalendar(IcuTimeZone.getTimeZone("UTC")).apply {
            calculationType = IslamicCalendar.CalculationType.ISLAMIC_UMALQURA
            timeInMillis = utc.timeInMillis
        }
        val hy = cal.get(IcuCalendar.YEAR)
        val hm = (cal.get(IcuCalendar.MONTH) + 1).coerceIn(1, 12)
        val hd = cal.get(IcuCalendar.DAY_OF_MONTH)
        val mName = HIJRI_MONTHS[hm - 1]
        return HijriParts(hd, hm, hy, mName, hd.toString() + " " + mName + " " + hy + " AH")
    }

    fun formatHijriForEpochMs(utcMs: Long, tzId: String): String {
        val localFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone(tzId.ifEmpty { "Africa/Cairo" })
        }
        val parts = localFmt.format(Date(utcMs)).split("-")
        if (parts.size != 3) return ""
        return hijriPartsForYmd(parts[0].toInt(), parts[1].toInt(), parts[2].toInt()).label
    }

    private fun orthodoxEasterDateKey(yr: Int): String {
        val a = yr % 4
        val b = yr % 7
        val c = yr % 19
        val d = (19 * c + 15) % 30
        val e = (2 * a + 4 * b - d + 34) % 7
        val m = (d + e + 114) / 31
        val day = ((d + e + 114) % 31) + 1
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(yr, m - 1, day, 12, 0, 0)
            add(Calendar.DAY_OF_MONTH, 13)
        }
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(cal.time)
    }

    private fun shiftDateKey(dk: String, deltaDays: Int): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val dt = fmt.parse(dk) ?: return dk
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            time = dt
            add(Calendar.DAY_OF_MONTH, deltaDays)
        }
        return fmt.format(cal.time)
    }

    fun holidaysForYear(cc: String, yr: Int): List<HolidayItem> {
        val out = ArrayList<HolidayItem>()
        fun ymd(m: Int, d: Int): String = String.format(Locale.US, "%04d-%02d-%02d", yr, m, d)

        when (cc) {
            "EG" -> {
                val ce = orthodoxEasterDateKey(yr)
                out.add(HolidayItem(ymd(1, 7), "Coptic Christmas Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(1, 25), "January 25 Revolution & Police Day", "Official Vacation", true))
                out.add(HolidayItem(ce, "Coptic Easter Sunday", "Festival", false))
                out.add(HolidayItem(shiftDateKey(ce, 1), "Sham El-Nessim (Spring Festival)", "Official Vacation", true))
                out.add(HolidayItem(ymd(4, 25), "Sinai Liberation Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(5, 1), "Labour Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(6, 30), "June 30 Revolution Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(7, 23), "July 23 Revolution Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(10, 6), "Armed Forces Day", "Official Vacation", true))
            }
            "SA" -> {
                out.add(HolidayItem(ymd(2, 22), "Saudi Founding Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(3, 11), "Saudi Flag Day", "Festival", false))
                out.add(HolidayItem(ymd(9, 23), "Saudi National Day", "Official Vacation", true))
            }
            "AE" -> {
                out.add(HolidayItem(ymd(1, 1), "New Year's Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(11, 30), "Commemoration Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(12, 2), "UAE National Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(12, 3), "UAE National Day Holiday", "Official Vacation", true))
            }
            "TR" -> {
                out.add(HolidayItem(ymd(1, 1), "New Year's Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(4, 23), "National Sovereignty & Children's Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(5, 1), "Labour & Solidarity Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(5, 19), "Youth & Sports Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(7, 15), "Democracy & National Unity Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(8, 30), "Victory Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(10, 29), "Republic Day", "Official Vacation", true))
            }
            "GB" -> {
                out.add(HolidayItem(ymd(1, 1), "New Year's Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(12, 25), "Christmas Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(12, 26), "Boxing Day", "Official Vacation", true))
            }
            "US" -> {
                out.add(HolidayItem(ymd(1, 1), "New Year's Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(6, 19), "Juneteenth National Independence Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(7, 4), "Independence Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(11, 11), "Veterans Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(12, 25), "Christmas Day", "Official Vacation", true))
            }
            "FR" -> {
                out.add(HolidayItem(ymd(1, 1), "New Year's Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(5, 1), "Labour Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(5, 8), "Victory in Europe Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(7, 14), "Bastille Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(11, 11), "Armistice Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(12, 25), "Christmas Day", "Official Vacation", true))
            }
            "JP" -> {
                out.add(HolidayItem(ymd(1, 1), "New Year's Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(2, 11), "National Foundation Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(2, 23), "Emperor's Birthday", "Official Vacation", true))
                out.add(HolidayItem(ymd(4, 29), "Showa Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(5, 3), "Constitution Memorial Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(5, 5), "Children's Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(11, 3), "Culture Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(11, 23), "Labour Thanksgiving Day", "Official Vacation", true))
            }
            else -> {
                out.add(HolidayItem(ymd(1, 1), "New Year's Day", "Official Vacation", true))
                out.add(HolidayItem(ymd(5, 1), "International Workers' Day", "Official Vacation", true))
            }
        }

        val islVac = ISLAMIC_MAJORITY.contains(cc)
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(yr, Calendar.JANUARY, 1, 12, 0, 0)
        }
        val daysInYear = if ((yr % 4 == 0 && yr % 100 != 0) || yr % 400 == 0) 366 else 365
        for (i in 0 until daysInYear) {
            val y = cal.get(Calendar.YEAR)
            val m = cal.get(Calendar.MONTH) + 1
            val d = cal.get(Calendar.DAY_OF_MONTH)
            val dk = String.format(Locale.US, "%04d-%02d-%02d", y, m, d)
            val h = hijriPartsForYmd(y, m, d)
            when {
                h.month == 1 && h.day == 1 -> out.add(HolidayItem(dk, "Islamic New Year (1 Muharram)", if (islVac) "Official Vacation" else "Islamic Festival", islVac))
                h.month == 1 && h.day == 10 -> out.add(HolidayItem(dk, "Day of Ashura (10 Muharram)", "Islamic Festival", false))
                h.month == 3 && h.day == 12 -> out.add(HolidayItem(dk, "Mawlid al-Nabi", if (islVac) "Official Vacation" else "Islamic Festival", islVac))
                h.month == 7 && h.day == 27 -> out.add(HolidayItem(dk, "Al-Isra' wal-Mi'raj", "Islamic Festival", false))
                h.month == 9 && h.day == 1 -> out.add(HolidayItem(dk, "Start of Ramadan", "Islamic Festival", false))
                h.month == 9 && h.day == 27 -> out.add(HolidayItem(dk, "Laylat al-Qadr (27 Ramadan)", "Islamic Festival", false))
                h.month == 10 && h.day in 1..3 -> out.add(HolidayItem(dk, "Eid Al-Fitr (Day " + h.day + ")", if (islVac) "Official Vacation" else "Islamic Festival", islVac))
                h.month == 12 && h.day == 9 -> out.add(HolidayItem(dk, "Day of Arafah (9 Dhu al-Hijjah)", if (islVac) "Official Vacation" else "Islamic Festival", islVac))
                h.month == 12 && h.day in 10..12 -> out.add(HolidayItem(dk, "Eid Al-Adha (Day " + (h.day - 9) + ")", if (islVac) "Official Vacation" else "Islamic Festival", islVac))
            }
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }

        return out.sortedBy { it.dateKey }
    }

    fun fetchPublicHolidaysIfOnline(cc: String, yr: Int): List<HolidayItem>? = runCatching {
        val conn = (URL("https://date.nager.at/api/v3/PublicHolidays/" + yr + "/" + cc).openConnection() as HttpURLConnection).apply {
            connectTimeout = 4000
            readTimeout = 4000
            setRequestProperty("User-Agent", "PrayerTimes/2.0 (Android)")
        }
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            return null
        }
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        val arr = JSONArray(text)
        val out = ArrayList<HolidayItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val dk = o.optString("date", "")
            val name = o.optString("name", o.optString("localName", ""))
            if (dk.isNotEmpty() && name.isNotEmpty()) {
                out.add(HolidayItem(dk, name, "Official Vacation", true))
            }
        }
        out
    }.getOrNull()
}

class HolidayCalendarController(
    private val context: Context,
    private val onClose: () -> Unit
) {
    private val monthNames = arrayOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December"
    )
    private val dayNames = arrayOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")

    private var viewYear = 2026
    private var viewMonth = 11 // 0-based
    private var selectedDateKey = ""
    private val apiHolidaysCache = HashMap<String, List<HolidayItem>>()
    private var rootLayout: LinearLayout? = null

    fun createView(palette: AppPalette, nowMs: Long, place: String, tzId: String): View {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone(tzId.ifEmpty { "Africa/Cairo" })
        }
        val todayKey = fmt.format(Date(nowMs))
        if (selectedDateKey.isEmpty()) {
            val p = todayKey.split("-")
            if (p.size == 3) {
                viewYear = p[0].toInt()
                viewMonth = p[1].toInt() - 1
                selectedDateKey = todayKey
            }
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 16))
        }
        rootLayout = root
        renderContent(root, palette, place, tzId, todayKey)
        return root
    }

    private fun renderContent(
        root: LinearLayout,
        palette: AppPalette,
        place: String,
        tzId: String,
        todayKey: String
    ) {
        root.removeAllViews()
        val cc = NativeHolidays.countryCode(place, tzId)
        val cacheKey = cc + "-" + viewYear

        val baseList = NativeHolidays.holidaysForYear(cc, viewYear)
        val extraApi = apiHolidaysCache[cacheKey].orEmpty()
        val mergedMap = LinkedHashMap<String, MutableList<HolidayItem>>()
        for (item in (baseList + extraApi)) {
            val bucket = mergedMap.getOrPut(item.dateKey) { ArrayList() }
            if (bucket.none { it.name.equals(item.name, ignoreCase = true) }) {
                bucket.add(item)
            }
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 16), dp(context, 16), dp(context, 16), dp(context, 16))
            background = roundBox(context, palette.card, 20, palette.border, 1)
        }

        // Top close + title
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backBtn = Button(context).apply {
            text = "← Schedule"
            isAllCaps = false
            textSize = 13f
            setTextColor(palette.tealText)
            setPadding(dp(context, 12), dp(context, 6), dp(context, 12), dp(context, 6))
            background = roundBox(context, palette.tealSoft, 10, palette.tealBorder, 1)
            setOnClickListener { onClose() }
        }
        topBar.addView(backBtn)
        topBar.addView(makeLabel(context, "  Official Vacations & Festivals", 16f, palette.text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        card.addView(topBar)

        card.addView(makeLabel(
            context,
            "Country: " + NativeHolidays.countryLabel(cc) + " (" + cc + ") · " + place,
            12.5f,
            palette.tealText,
            bold = true
        ).apply {
            setPadding(0, dp(context, 8), 0, dp(context, 12))
        })

        // Month controls
        val navRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 10), dp(context, 10), dp(context, 10), dp(context, 10))
            background = roundBox(context, palette.cardAlt, 14, palette.border, 1)
        }
        val prevBtn = Button(context).apply {
            text = "◀"
            textSize = 14f
            setTextColor(palette.text)
            background = roundBox(context, palette.card, 10, palette.border, 1)
            setOnClickListener {
                viewMonth -= 1
                if (viewMonth < 0) { viewMonth = 11; viewYear -= 1 }
                renderContent(root, palette, place, tzId, todayKey)
            }
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val mLabel = monthNames[viewMonth] + " " + viewYear
        val sHijri = NativeHolidays.hijriPartsForYmd(viewYear, viewMonth + 1, 1)
        val calTemp = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear(); set(viewYear, viewMonth, 1)
        }
        val daysInMonth = calTemp.getActualMaximum(Calendar.DAY_OF_MONTH)
        val firstDow = calTemp.get(Calendar.DAY_OF_WEEK) - 1 // 0=Sun
        val eHijri = NativeHolidays.hijriPartsForYmd(viewYear, viewMonth + 1, daysInMonth)
        val hijriRange = if (sHijri.monthName == eHijri.monthName) {
            sHijri.monthName + " " + sHijri.year + " AH"
        } else {
            sHijri.monthName + " – " + eHijri.monthName + " " + eHijri.year + " AH"
        }
        titleCol.addView(makeLabel(context, mLabel, 17f, palette.text, bold = true).apply { gravity = Gravity.CENTER })
        titleCol.addView(makeLabel(context, hijriRange, 11.5f, palette.tealText, bold = true).apply { gravity = Gravity.CENTER })

        val todayBtn = Button(context).apply {
            text = "Today"
            isAllCaps = false
            textSize = 12f
            setTextColor(palette.tealText)
            setPadding(dp(context, 10), dp(context, 4), dp(context, 10), dp(context, 4))
            background = roundBox(context, palette.tealSoft, 10, palette.tealBorder, 1)
            setOnClickListener {
                val p = todayKey.split("-")
                if (p.size == 3) {
                    viewYear = p[0].toInt()
                    viewMonth = p[1].toInt() - 1
                    selectedDateKey = todayKey
                    renderContent(root, palette, place, tzId, todayKey)
                }
            }
        }
        val nextBtn = Button(context).apply {
            text = "▶"
            textSize = 14f
            setTextColor(palette.text)
            background = roundBox(context, palette.card, 10, palette.border, 1)
            setOnClickListener {
                viewMonth += 1
                if (viewMonth > 11) { viewMonth = 0; viewYear += 1 }
                renderContent(root, palette, place, tzId, todayKey)
            }
        }
        navRow.addView(prevBtn, LinearLayout.LayoutParams(dp(context, 40), dp(context, 38)))
        navRow.addView(titleCol)
        navRow.addView(todayBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(context, 36)).apply {
            rightMargin = dp(context, 6)
        })
        navRow.addView(nextBtn, LinearLayout.LayoutParams(dp(context, 40), dp(context, 38)))
        card.addView(navRow)

        // Legend
        card.addView(makeLabel(
            context,
            "● Official Vacation   ● Festival / Islamic Event   ● Both",
            11.5f,
            palette.mutedText,
            bold = true
        ).apply {
            setPadding(0, dp(context, 10), 0, dp(context, 8))
        })

        // Weekday headers
        val hdrRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (idx in 0 until 7) {
            hdrRow.addView(makeLabel(
                context,
                dayNames[idx],
                11.5f,
                if (idx == 5) palette.tealText else palette.mutedText,
                bold = true
            ).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
        }
        card.addView(hdrRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(context, 6)
        })

        // 7-column Month Grid
        var cellIndex = 0
        var weekRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        fun pushCell(v: View) {
            weekRow.addView(v, LinearLayout.LayoutParams(0, dp(context, 52), 1f).apply {
                setMargins(dp(context, 2), dp(context, 2), dp(context, 2), dp(context, 2))
            })
            cellIndex++
            if (cellIndex % 7 == 0) {
                card.addView(weekRow)
                weekRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            }
        }

        for (b in 0 until firstDow) {
            pushCell(View(context))
        }
        for (day in 1..daysInMonth) {
            val dk = String.format(Locale.US, "%04d-%02d-%02d", viewYear, viewMonth + 1, day)
            val events = mergedMap[dk].orEmpty()
            val hasVac = events.any { it.isVacation }
            val hasFest = events.any { !it.isVacation }
            val isToday = dk == todayKey
            val isSelected = dk == selectedDateKey
            val h = NativeHolidays.hijriPartsForYmd(viewYear, viewMonth + 1, day)

            val cell = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = when {
                    isSelected -> roundBox(context, palette.tealSoft, 10, palette.teal, 2)
                    hasVac -> roundBox(context, Color.argb(26, 225, 29, 72), 10, Color.argb(95, 225, 29, 72), 1)
                    hasFest -> roundBox(context, palette.goldBg, 10, palette.goldBorder, 1)
                    isToday -> roundBox(context, palette.cardAlt, 10, palette.teal, 1)
                    else -> roundBox(context, palette.cardAlt, 10, palette.border, 1)
                }
                setOnClickListener {
                    selectedDateKey = dk
                    renderContent(root, palette, place, tzId, todayKey)
                }
            }
            cell.addView(makeLabel(
                context,
                day.toString(),
                13.5f,
                if (isSelected) palette.tealText else palette.text,
                bold = true
            ).apply { gravity = Gravity.CENTER })
            cell.addView(makeLabel(context, h.day.toString() + " H", 9.5f, palette.mutedText).apply {
                gravity = Gravity.CENTER
            })
            if (events.isNotEmpty()) {
                val dot = if (hasVac && hasFest) "◆" else "●"
                val dotColor = if (hasVac) Color.parseColor("#E11D48") else Color.parseColor("#D97706")
                cell.addView(makeLabel(context, dot, 8.5f, dotColor, bold = true).apply {
                    gravity = Gravity.CENTER
                })
            }
            pushCell(cell)
        }
        while (cellIndex % 7 != 0) {
            pushCell(View(context))
        }

        // Selected Day Panel
        val selBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
            background = roundBox(context, palette.cardAlt, 12, palette.border, 1)
        }
        val sp = selectedDateKey.split("-")
        val selHijri = if (sp.size == 3) NativeHolidays.hijriPartsForYmd(sp[0].toInt(), sp[1].toInt(), sp[2].toInt()).label else ""
        selBox.addView(makeLabel(context, selectedDateKey + " · " + selHijri, 13f, palette.text, bold = true))
        val selEvents = mergedMap[selectedDateKey].orEmpty()
        if (selEvents.isEmpty()) {
            selBox.addView(makeLabel(context, "No official holidays or festivals on this date.", 12f, palette.mutedText).apply {
                setPadding(0, dp(context, 4), 0, 0)
            })
        } else {
            for (ev in selEvents) {
                val c = if (ev.isVacation) Color.parseColor("#E11D48") else Color.parseColor("#D97706")
                selBox.addView(makeLabel(context, "• " + ev.name + " (" + ev.category + ")", 12.5f, c, bold = true).apply {
                    setPadding(0, dp(context, 4), 0, 0)
                })
            }
        }
        card.addView(selBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(context, 12)
        })

        // Month Events Directory
        card.addView(makeLabel(context, "Holidays & Festivals This Month", 13.5f, palette.text, bold = true).apply {
            setPadding(0, dp(context, 14), 0, dp(context, 6))
        })
        val prefix = String.format(Locale.US, "%04d-%02d-", viewYear, viewMonth + 1)
        val monthEvents = mergedMap.entries
            .filter { it.key.startsWith(prefix) }
            .flatMap { it.value }
        if (monthEvents.isEmpty()) {
            card.addView(makeLabel(context, "No major holidays listed for this month.", 12f, palette.mutedText))
        } else {
            for (ev in monthEvents) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8))
                    background = roundBox(context, palette.cardAlt, 10, palette.border, 1)
                }
                row.addView(makeLabel(context, ev.dateKey, 11.5f, palette.mutedText, bold = true, mono = true).apply {
                    setPadding(0, 0, dp(context, 8), 0)
                })
                row.addView(makeLabel(context, ev.name, 12.5f, palette.text, bold = true).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(makeLabel(
                    context,
                    if (ev.isVacation) "Vacation" else "Festival",
                    11f,
                    if (ev.isVacation) Color.parseColor("#E11D48") else Color.parseColor("#D97706"),
                    bold = true
                ))
                card.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(context, 5)
                })
            }
        }

        root.addView(card)

        // Optional live fetch of public holidays if online & not yet cached
        if (!apiHolidaysCache.containsKey(cacheKey)) {
            thread(start = true) {
                val live = NativeHolidays.fetchPublicHolidaysIfOnline(cc, viewYear) ?: emptyList()
                apiHolidaysCache[cacheKey] = live
                if (live.isNotEmpty()) {
                    root.post { renderContent(root, palette, place, tzId, todayKey) }
                }
            }
        }
    }
}

class QuranReaderController(private val activity: Activity) {
    private val arDigits = charArrayOf('٠', '١', '٢', '٣', '٤', '٥', '٦', '٧', '٨', '٩')
    private var surahArray: JSONArray? = null
    private var juzArray: JSONArray? = null
    private var pagesArray: JSONArray? = null

    private val prefs = activity.getSharedPreferences("alex_quran_prefs", Context.MODE_PRIVATE)
    private var currentPage = prefs.getInt("last_page", 1).coerceIn(1, 604)
    private var zoomSp = prefs.getFloat("zoom_sp", 22f).coerceIn(16f, 36f)
    private var paperTheme = prefs.getString("paper_theme", "cream") ?: "cream" // cream | sepia | night
    private var isLandscape = false

    private var rootWrap: LinearLayout? = null
    private var mushafCard: LinearLayout? = null
    private var surahTitleTv: TextView? = null
    private var juzTv: TextView? = null
    private var ayahTv: TextView? = null
    private var pageNumArTv: TextView? = null
    private var pageBadgeBtn: Button? = null
    private var stopToggleBtn: Button? = null
    private var goStopBtn: Button? = null
    private var progressBar: ProgressBar? = null
    private var pctTv: TextView? = null
    private var themeBtn: Button? = null
    private var landscapeBtn: Button? = null

    private fun toArabicNum(n: Int): String =
        n.toString().map { c -> if (c in '0'..'9') arDigits[c - '0'] else c }.joinToString("")

    private fun ensureLoaded() {
        if (pagesArray != null) return
        runCatching {
            val rawStream: InputStream = listOf("quran.dat", "quran", "quran.gz")
                .firstNotNullOfOrNull { name -> runCatching { activity.assets.open(name) }.getOrNull() }
                ?: return
            val buffered = BufferedInputStream(rawStream, 8192)
            buffered.mark(4)
            val b0 = buffered.read()
            val b1 = buffered.read()
            buffered.reset()
            val textStream: InputStream = if (b0 == 0x1F && b1 == 0x8B) {
                GZIPInputStream(buffered)
            } else {
                buffered
            }
            textStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val obj = JSONObject(reader.readText())
                surahArray = obj.getJSONArray("s")
                juzArray = obj.getJSONArray("j")
                pagesArray = obj.getJSONArray("p")
            }
        }
    }

    private fun readStopSign(): Triple<Int, Int, Int>? {
        val p = prefs.getInt("stop_page", -1)
        val s = prefs.getInt("stop_surah", -1)
        val a = prefs.getInt("stop_ayah", -1)
        return if (p in 1..604 && s >= 1 && a >= 1) Triple(p, s, a) else null
    }

    private fun saveStopSign(page: Int, surah: Int, ayah: Int) {
        prefs.edit()
            .putInt("stop_page", page)
            .putInt("stop_surah", surah)
            .putInt("stop_ayah", ayah)
            .apply()
        renderPage(currentPage)
    }

    private fun readBookmarks(): MutableList<Int> {
        val raw = prefs.getString("bookmarks_csv", "") ?: ""
        return raw.split(",").mapNotNull { it.toIntOrNull() }.filter { it in 1..604 }.distinct().sorted().toMutableList()
    }

    private fun saveBookmarks(list: List<Int>) {
        prefs.edit().putString("bookmarks_csv", list.sorted().distinct().joinToString(",")).apply()
    }

    fun createView(palette: AppPalette): View {
        ensureLoaded()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 14))
        }
        rootWrap = root

        // Toolbar row 1: Title + Controls
        val ctrlScroll = HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false }
        val ctrlRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val lb = Button(activity).apply {
            text = if (isLandscape) "Portrait" else "Landscape"
            isAllCaps = false
            textSize = 12f
            setTextColor(palette.text)
            setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 10), dp(activity, 4))
            background = roundBox(activity, palette.card, 10, palette.border, 1)
            setOnClickListener {
                isLandscape = !isLandscape
                activity.requestedOrientation = if (isLandscape) {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
                text = if (isLandscape) "Portrait" else "Landscape"
            }
        }.also { landscapeBtn = it }

        val indexBtn = Button(activity).apply {
            text = "Index (114 / 30)"
            isAllCaps = false
            textSize = 12.5f
            setTextColor(Color.WHITE)
            setPadding(dp(activity, 12), dp(activity, 4), dp(activity, 12), dp(activity, 4))
            background = roundBox(activity, palette.teal, 10)
            setOnClickListener { openIndexDialog(palette) }
        }

        val zoomMinus = Button(activity).apply {
            text = "A-"
            isAllCaps = false
            textSize = 12f
            setTextColor(palette.text)
            background = roundBox(activity, palette.card, 10, palette.border, 1)
            setOnClickListener {
                zoomSp = (zoomSp - 2f).coerceAtLeast(16f)
                prefs.edit().putFloat("zoom_sp", zoomSp).apply()
                renderPage(currentPage)
            }
        }
        val zoomPlus = Button(activity).apply {
            text = "A+"
            isAllCaps = false
            textSize = 12f
            setTextColor(palette.text)
            background = roundBox(activity, palette.card, 10, palette.border, 1)
            setOnClickListener {
                zoomSp = (zoomSp + 2f).coerceAtMost(36f)
                prefs.edit().putFloat("zoom_sp", zoomSp).apply()
                renderPage(currentPage)
            }
        }

        val tb = Button(activity).apply {
            text = paperTheme.replaceFirstChar { it.uppercase() }
            isAllCaps = false
            textSize = 12f
            setTextColor(palette.text)
            setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 10), dp(activity, 4))
            background = roundBox(activity, palette.card, 10, palette.border, 1)
            setOnClickListener {
                paperTheme = when (paperTheme) {
                    "cream" -> "sepia"
                    "sepia" -> "night"
                    else -> "cream"
                }
                prefs.edit().putString("paper_theme", paperTheme).apply()
                text = paperTheme.replaceFirstChar { it.uppercase() }
                renderPage(currentPage)
            }
        }.also { themeBtn = it }

        ctrlRow.addView(indexBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(activity, 36)).apply { rightMargin = dp(activity, 6) })
        ctrlRow.addView(tb, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(activity, 36)).apply { rightMargin = dp(activity, 6) })
        ctrlRow.addView(zoomMinus, LinearLayout.LayoutParams(dp(activity, 42), dp(activity, 36)).apply { rightMargin = dp(activity, 4) })
        ctrlRow.addView(zoomPlus, LinearLayout.LayoutParams(dp(activity, 42), dp(activity, 36)).apply { rightMargin = dp(activity, 6) })
        ctrlRow.addView(lb, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(activity, 36)))
        ctrlScroll.addView(ctrlRow)
        root.addView(ctrlScroll)

        // Page navigation + Stop Reading Sign bar
        val pageNavRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 8), 0, dp(activity, 8))
        }
        val prevPageBtn = Button(activity).apply {
            text = "◀ Prev"
            isAllCaps = false
            textSize = 12.5f
            setTextColor(palette.text)
            background = roundBox(activity, palette.card, 10, palette.border, 1)
            setOnClickListener { turnPage(-1) }
        }
        val pBadge = Button(activity).apply {
            text = "Page 1 / 604"
            isAllCaps = false
            textSize = 13f
            setTextColor(palette.tealText)
            background = roundBox(activity, palette.tealSoft, 10, palette.tealBorder, 1)
            setOnClickListener { promptJumpPage() }
        }.also { pageBadgeBtn = it }
        val nextPageBtn = Button(activity).apply {
            text = "Next ▶"
            isAllCaps = false
            textSize = 12.5f
            setTextColor(palette.text)
            background = roundBox(activity, palette.card, 10, palette.border, 1)
            setOnClickListener { turnPage(1) }
        }
        pageNavRow.addView(prevPageBtn, LinearLayout.LayoutParams(0, dp(activity, 38), 1f).apply { rightMargin = dp(activity, 6) })
        pageNavRow.addView(pBadge, LinearLayout.LayoutParams(0, dp(activity, 38), 1.3f).apply { rightMargin = dp(activity, 6) })
        pageNavRow.addView(nextPageBtn, LinearLayout.LayoutParams(0, dp(activity, 38), 1f))
        root.addView(pageNavRow)

        val stopRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(activity, 8))
        }
        val stBtn = Button(activity).apply {
            text = "Set Stop Sign Here (علامة التوقف)"
            isAllCaps = false
            textSize = 12f
            setOnClickListener {
                val arr = pagesArray ?: return@setOnClickListener
                val pObj = arr.optJSONArray(currentPage - 1) ?: return@setOnClickListener
                val runs = pObj.optJSONArray(1)
                val first = runs?.optJSONArray(0)
                val sNum = first?.optInt(0, 1) ?: 1
                val aNum = first?.optInt(1, 1) ?: 1
                val existing = readStopSign()
                if (existing != null && existing.first == currentPage) {
                    prefs.edit().remove("stop_page").remove("stop_surah").remove("stop_ayah").apply()
                    renderPage(currentPage)
                } else {
                    saveStopSign(currentPage, sNum, aNum)
                }
            }
        }.also { stopToggleBtn = it }
        val gsBtn = Button(activity).apply {
            text = "Go to Stop Sign"
            isAllCaps = false
            textSize = 12f
            visibility = View.GONE
            setTextColor(palette.tealText)
            background = roundBox(activity, palette.tealSoft, 10, palette.tealBorder, 1)
            setOnClickListener {
                readStopSign()?.let { goToPage(it.first) }
            }
        }.also { goStopBtn = it }
        stopRow.addView(stBtn, LinearLayout.LayoutParams(0, dp(activity, 38), 1f))
        stopRow.addView(gsBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(activity, 38)).apply {
            leftMargin = dp(activity, 6)
        })
        root.addView(stopRow)

        // Mushaf Paper Card
        val mCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 16), dp(activity, 14), dp(activity, 16), dp(activity, 16))
        }.also { mushafCard = it }
        val hdr = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(activity, 8))
        }
        val sTitle = makeLabel(activity, "سُورَةُ الْفَاتِحَةِ", 16f, palette.text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }.also { surahTitleTv = it }
        val jLbl = makeLabel(activity, "Juz 1", 12f, palette.tealText, bold = true).also { juzTv = it }
        hdr.addView(sTitle)
        hdr.addView(jLbl)
        mCard.addView(hdr)

        val aBody = TextView(activity).apply {
            textDirection = View.TEXT_DIRECTION_RTL
            gravity = Gravity.RIGHT
            setLineSpacing(dp(activity, 6).toFloat(), 1.45f)
            movementMethod = LinkMovementMethod.getInstance()
            highlightColor = Color.TRANSPARENT
        }.also { ayahTv = it }
        mCard.addView(aBody)

        val pAr = makeLabel(activity, "١", 13f, palette.mutedText, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(activity, 10), 0, 0)
        }.also { pageNumArTv = it }
        mCard.addView(pAr)

        root.addView(mCard)

        // Footer Progress bar
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(activity, 10), 0, 0)
        }
        val pBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 604
            progress = currentPage
        }.also { progressBar = it }
        val pTxt = makeLabel(activity, "Offline Built-in Mushaf · Tap any ayah to set Stop Sign", 11.5f, palette.mutedText).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(activity, 4), 0, 0)
        }.also { pctTv = it }
        footer.addView(pBar)
        footer.addView(pTxt)
        root.addView(footer)

        renderPage(currentPage)
        return root
    }

    private fun turnPage(delta: Int) = goToPage(currentPage + delta)

    fun goToPage(p: Int) {
        currentPage = p.coerceIn(1, 604)
        prefs.edit().putInt("last_page", currentPage).apply()
        renderPage(currentPage)
    }

    private fun promptJumpPage() {
        val input = EditText(activity).apply {
            hint = "Enter page (1 - 604)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(currentPage.toString())
        }
        AlertDialog.Builder(activity)
            .setTitle("Jump to Mushaf Page")
            .setView(input)
            .setPositiveButton("Go") { _, _ ->
                input.text.toString().trim().toIntOrNull()?.let { goToPage(it) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderPage(pageNum: Int) {
        val pArr = pagesArray ?: return
        val packed = pArr.optJSONArray(pageNum - 1) ?: return
        val juz = packed.optInt(0, 1)
        val runs = packed.optJSONArray(1) ?: JSONArray()

        val colors = when (paperTheme) {
            "sepia" -> listOf("#F4ECD8", "#D6C5A3", "#3B2B17", "#78350F", "#FDE68A")
            "night" -> listOf("#111A2B", "#24334C", "#E2E8F0", "#5EEAD4", "#0F4C46")
            else -> listOf("#FFFDF7", "#E6DFCE", "#1E293B", "#0D5F56", "#CCFBF1")
        }
        val bgCol = colors[0]
        val strokeCol = colors[1]
        val fgCol = colors[2]
        val titleCol = colors[3]
        val hlBg = colors[4]

        mushafCard?.background = roundBox(activity, Color.parseColor(bgCol), 18, Color.parseColor(strokeCol), 1)
        surahTitleTv?.setTextColor(Color.parseColor(titleCol))
        juzTv?.setTextColor(Color.parseColor(titleCol))
        pageNumArTv?.setTextColor(Color.parseColor(titleCol))
        ayahTv?.setTextColor(Color.parseColor(fgCol))
        ayahTv?.textSize = zoomSp

        val surahMap = HashMap<Int, JSONArray>()
        surahArray?.let { sa ->
            for (i in 0 until sa.length()) {
                val item = sa.optJSONArray(i) ?: continue
                surahMap[item.optInt(0)] = item
            }
        }

        val firstRun = runs.optJSONArray(0)
        val firstSurahNum = firstRun?.optInt(0, 1) ?: 1
        val firstSurah = surahMap[firstSurahNum]
        val sArName = firstSurah?.optString(1, "") ?: ""
        val sEnName = firstSurah?.optString(2, "Surah " + firstSurahNum) ?: ""
        surahTitleTv?.text = sArName + " (" + sEnName + ")"
        juzTv?.text = "Juz " + juz
        pageNumArTv?.text = toArabicNum(pageNum)
        pageBadgeBtn?.text = "Page " + pageNum + " / 604"
        progressBar?.progress = pageNum
        pctTv?.text = "Offline Built-in Mushaf · " + ((pageNum * 100) / 604) + "% read · Tap ayah = Stop Sign"

        val stopSign = readStopSign()
        if (stopSign != null && stopSign.first == pageNum) {
            stopToggleBtn?.text = "✓ Stop Sign Here (Remove)"
            stopToggleBtn?.setTextColor(Color.parseColor("#92400E"))
            stopToggleBtn?.background = roundBox(activity, Color.parseColor("#FEF3C7"), 10, Color.parseColor("#F59E0B"), 1)
        } else {
            stopToggleBtn?.text = "Set Stop Sign Here (علامة التوقف)"
            stopToggleBtn?.setTextColor(Color.parseColor("#0D5F56"))
            stopToggleBtn?.background = roundBox(activity, Color.parseColor("#EEF7F5"), 10, Color.parseColor("#BFE3DC"), 1)
        }
        if (stopSign != null && stopSign.first != pageNum) {
            goStopBtn?.visibility = View.VISIBLE
            goStopBtn?.text = "Stop Sign P." + stopSign.first
        } else {
            goStopBtn?.visibility = View.GONE
        }

        val ssb = SpannableStringBuilder()
        for (r in 0 until runs.length()) {
            val run = runs.optJSONArray(r) ?: continue
            val sNum = run.optInt(0, 1)
            val startAyah = run.optInt(1, 1)
            val texts = run.optJSONArray(2) ?: continue

            if (startAyah == 1) {
                val sr = surahMap[sNum]
                if (sr != null) {
                    ssb.append("
﴿ ").append(sr.optString(1, "")).append(" ﴾
")
                    if (sNum != 1 && sNum != 9) {
                        ssb.append("بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ
")
                    }
                }
            }

            for (i in 0 until texts.length()) {
                val aNum = startAyah + i
                val verseText = texts.optString(i, "")
                val startSpan = ssb.length
                val isStopped = stopSign != null && stopSign.first == pageNum && stopSign.second == sNum && stopSign.third == aNum
                if (isStopped) ssb.append("🔖 ")
                ssb.append(verseText).append(" ﴿").append(toArabicNum(aNum)).append("﴾ ")
                val endSpan = ssb.length

                ssb.setSpan(object : ClickableSpan() {
                    override fun onClick(widget: View) {
                        saveStopSign(pageNum, sNum, aNum)
                    }
                    override fun updateDrawState(ds: android.text.TextPaint) {
                        ds.isUnderlineText = false
                    }
                }, startSpan, endSpan, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

                if (isStopped) {
                    ssb.setSpan(BackgroundColorSpan(Color.parseColor(hlBg)), startSpan, endSpan, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ssb.setSpan(ForegroundColorSpan(Color.parseColor(titleCol)), startSpan, endSpan, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            ssb.append("
")
        }
        ayahTv?.text = ssb
    }

    private fun openIndexDialog(palette: AppPalette) {
        ensureLoaded()
        var activeTab = "surahs"
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10))
        }

        val tabsRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnSurahs = Button(activity).apply { text = "114 Surahs"; isAllCaps = false; textSize = 12f }
        val btnJuz = Button(activity).apply { text = "30 Juz"; isAllCaps = false; textSize = 12f }
        val btnBm = Button(activity).apply { text = "Bookmarks"; isAllCaps = false; textSize = 12f }
        tabsRow.addView(btnSurahs, LinearLayout.LayoutParams(0, dp(activity, 38), 1f).apply { rightMargin = dp(activity, 4) })
        tabsRow.addView(btnJuz, LinearLayout.LayoutParams(0, dp(activity, 38), 1f).apply { rightMargin = dp(activity, 4) })
        tabsRow.addView(btnBm, LinearLayout.LayoutParams(0, dp(activity, 38), 1f))
        wrap.addView(tabsRow)

        val searchInput = EditText(activity).apply {
            hint = "Search Surah name or number..."
            textSize = 14f
            setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
        }
        wrap.addView(searchInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(activity, 8)
            bottomMargin = dp(activity, 8)
        })

        val listScroll = ScrollView(activity)
        val listBody = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        listScroll.addView(listBody)
        wrap.addView(listScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(activity, 360)))

        val dialog = AlertDialog.Builder(activity)
            .setTitle("Quran Index & Stop Sign")
            .setView(wrap)
            .setNegativeButton("Close", null)
            .create()

        fun refreshIndex() {
            listBody.removeAllViews()
            btnSurahs.setBackgroundColor(if (activeTab == "surahs") palette.teal else palette.cardAlt)
            btnSurahs.setTextColor(if (activeTab == "surahs") Color.WHITE else palette.text)
            btnJuz.setBackgroundColor(if (activeTab == "juz") palette.teal else palette.cardAlt)
            btnJuz.setTextColor(if (activeTab == "juz") Color.WHITE else palette.text)
            btnBm.setBackgroundColor(if (activeTab == "bm") palette.teal else palette.cardAlt)
            btnBm.setTextColor(if (activeTab == "bm") Color.WHITE else palette.text)

            searchInput.visibility = if (activeTab == "surahs") View.VISIBLE else View.GONE

            if (activeTab == "surahs") {
                val q = searchInput.text.toString().trim().lowercase(Locale.US)
                val sa = surahArray ?: return
                for (i in 0 until sa.length()) {
                    val s = sa.optJSONArray(i) ?: continue
                    val num = s.optInt(0)
                    val ar = s.optString(1)
                    val en = s.optString(2)
                    val pg = s.optInt(5, 1)
                    if (q.isNotEmpty() && !num.toString().contains(q) && !ar.contains(q) && !en.lowercase(Locale.US).contains(q)) {
                        continue
                    }
                    val row = Button(activity).apply {
                        text = num.toString() + ". " + en + " — " + ar + "   (P." + pg + ")"
                        isAllCaps = false
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        textSize = 13f
                        setTextColor(palette.text)
                        setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))
                        background = roundBox(activity, palette.cardAlt, 10, palette.border, 1)
                        setOnClickListener {
                            goToPage(pg)
                            dialog.dismiss()
                        }
                    }
                    listBody.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(activity, 6)
                    })
                }
            } else if (activeTab == "juz") {
                val ja = juzArray ?: return
                for (i in 0 until ja.length()) {
                    val j = ja.optJSONArray(i) ?: continue
                    val jNum = j.optInt(0)
                    val pg = j.optInt(1, 1)
                    val row = Button(activity).apply {
                        text = "Juz " + jNum + " (" + toArabicNum(jNum) + ")   —   Page " + pg
                        isAllCaps = false
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        textSize = 13.5f
                        setTextColor(palette.text)
                        setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
                        background = roundBox(activity, palette.cardAlt, 10, palette.border, 1)
                        setOnClickListener {
                            goToPage(pg)
                            dialog.dismiss()
                        }
                    }
                    listBody.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(activity, 6)
                    })
                }
            } else {
                val stop = readStopSign()
                val stopInfo = makeLabel(
                    activity,
                    if (stop != null) "Stop Sign (علامة التوقف): Page " + stop.first + " (Surah " + stop.second + ":" + stop.third + ")" else "No Stop Sign saved yet (tap any ayah).",
                    13f,
                    palette.goldText,
                    bold = true
                ).apply {
                    setPadding(dp(activity, 10), dp(activity, 10), dp(activity, 10), dp(activity, 10))
                    background = roundBox(activity, palette.goldBg, 10, palette.goldBorder, 1)
                    if (stop != null) {
                        setOnClickListener { goToPage(stop.first); dialog.dismiss() }
                    }
                }
                listBody.addView(stopInfo, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(activity, 10)
                })

                val bms = readBookmarks()
                val toggleBmBtn = Button(activity).apply {
                    text = if (bms.contains(currentPage)) "Remove Page " + currentPage + " Bookmark" else "+ Bookmark Current Page (" + currentPage + ")"
                    isAllCaps = false
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    background = roundBox(activity, palette.teal, 10)
                    setOnClickListener {
                        if (bms.contains(currentPage)) bms.remove(currentPage) else bms.add(currentPage)
                        saveBookmarks(bms)
                        refreshIndex()
                    }
                }
                listBody.addView(toggleBmBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(activity, 42)).apply {
                    bottomMargin = dp(activity, 10)
                })

                for (pg in bms) {
                    val row = Button(activity).apply {
                        text = "🔖 Bookmarked Page " + pg
                        isAllCaps = false
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        setTextColor(palette.text)
                        background = roundBox(activity, palette.cardAlt, 10, palette.border, 1)
                        setOnClickListener { goToPage(pg); dialog.dismiss() }
                    }
                    listBody.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(activity, 6)
                    })
                }
            }
        }

        btnSurahs.setOnClickListener { activeTab = "surahs"; refreshIndex() }
        btnJuz.setOnClickListener { activeTab = "juz"; refreshIndex() }
        btnBm.setOnClickListener { activeTab = "bm"; refreshIndex() }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) { refreshIndex() }
            override fun afterTextChanged(s: Editable?) {}
        })

        refreshIndex()
        dialog.show()
    }
}
