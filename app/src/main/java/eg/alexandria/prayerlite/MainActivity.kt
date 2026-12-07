package eg.alexandria.prayerlite

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

class MainActivity : Activity(), SensorEventListener {
    private var darkMode = false
    private var activeSection = "schedule" // schedule | alarm | quran | qibla | calendar
    private var scheduleSubView = "today" // today | week

    private var pendingRingtoneSlot = "pre-prayer"
    private var playingPreviewKey: String? = null

    private var sensorManager: SensorManager? = null
    private var qiblaCompassWanted = false
    private var sensorsRegistered = false
    private var accelReading = FloatArray(3)
    private var magReading = FloatArray(3)
    private var hasAccel = false
    private var hasMag = false
    private var smoothedHeading = 0f
    private var lastCompassEmitMs = 0L
    private var compassLowAcc = false
    private var compassAvailable = true

    private var locationManager: LocationManager? = null
    private var activeGpsListener: LocationListener? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var gpsTimeoutRunnable: Runnable? = null
    private var pendingGpsPermCity: String? = null
    private var pendingGpsSettingsCity: String? = null

    private var quranController: QuranReaderController? = null
    private var calendarController: HolidayCalendarController? = null

    private lateinit var rootScaffold: LinearLayout
    private lateinit var contentScroll: ScrollView
    private lateinit var contentContainer: LinearLayout
    private lateinit var bottomNavBar: LinearLayout

    // Live Schedule dynamic view references updated every 1s
    private var clockDigitsTv: TextView? = null
    private var clockPeriodTv: TextView? = null
    private var clockMetaTv: TextView? = null
    private var dateProminentTv: TextView? = null
    private var countdownSubTv: TextView? = null
    private var countdownDigitsTv: TextView? = null
    private var countdownAdhanTv: TextView? = null
    private var countdownRingView: CountdownRingView? = null
    private var sunriseBadgeTv: TextView? = null
    private var dhuhrTitleTv: TextView? = null
    private var dhuhrArTv: TextView? = null

    // Live Qibla dynamic view references
    private var qiblaCompassView: QiblaCompassView? = null
    private var qiblaHeadingTv: TextView? = null
    private var qiblaGuidanceTv: TextView? = null
    private var qiblaSensorNoteTv: TextView? = null
    private var qiblaErrorTv: TextView? = null

    private var lastSyncedInfo: SntpSync.SyncInfo? = null
    private val tickRunnable = object : Runnable {
        override fun run() {
            if (activeSection == "schedule") {
                updateLiveScheduleViews()
            }
            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val settings = getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
        darkMode = settings.getBoolean("dark_mode", false)
        window.statusBarColor = Color.parseColor(if (darkMode) "#0B111E" else "#0D5F56")

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        locationManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        quranController = QuranReaderController(this)
        calendarController = HolidayCalendarController(this) {
            switchSection("schedule")
        }

        ensureAndroidPermissions()
        lastSyncedInfo = SntpSync.currentSyncInfo(this)

        rootScaffold = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
        }
        setContentView(rootScaffold)
        rebuildAllUi()

        thread(start = true) {
            runCatching {
                val nowMs = SntpSync.exactInternetNowMs(this@MainActivity)
                AlexandriaSchedule.ensureDefaultSchedule(this@MainActivity, nowMs)
                val wifiOnly = getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
                    .getBoolean("wifi_only", true)
                if (isOnWifi() || !wifiOnly) {
                    val info = if (SntpSync.needsWeeklySync(this@MainActivity)) {
                        SntpSync.syncNowWithInfo(this@MainActivity)
                    } else {
                        SntpSync.currentSyncInfo(this@MainActivity)
                    }
                    AlexandriaSchedule.syncWeek(this@MainActivity, info.utcMs, null, false)
                    lastSyncedInfo = info
                }
                AlarmScheduler.scheduleNext(this@MainActivity)
                runOnUiThread { rebuildSectionBody() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.post(tickRunnable)
        if (qiblaCompassWanted) startCompassSensors()

        val waitingCity = pendingGpsSettingsCity
        if (waitingCity != null) {
            pendingGpsSettingsCity = null
            if (locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true) {
                startSingleGpsFix(waitingCity)
            } else {
                showQiblaError("GPS remained disabled. Enable GPS to lock the Qibla angle.")
            }
        }
    }

    override fun onPause() {
        mainHandler.removeCallbacks(tickRunnable)
        stopCompassSensors()
        TonePreviewPlayer.stop()
        playingPreviewKey = null
        super.onPause()
    }

    private fun switchSection(target: String) {
        if (activeSection != target) {
            TonePreviewPlayer.stop()
            playingPreviewKey = null
        }
        activeSection = target
        qiblaCompassWanted = (target == "qibla")
        if (qiblaCompassWanted) startCompassSensors() else stopCompassSensors()
        rebuildAllUi()
    }

    private fun rebuildAllUi() {
        val pal = appPalette(darkMode)
        window.statusBarColor = Color.parseColor(if (darkMode) "#0B111E" else "#0D5F56")
        rootScaffold.removeAllViews()
        rootScaffold.setBackgroundColor(pal.bg)

        // Sticky Top Header Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10))
            setBackgroundColor(if (darkMode) pal.card else pal.teal)
        }

        val moonBtn = Button(this).apply {
            text = if (darkMode) "☀" else "☾"
            textSize = 18f
            setTextColor(Color.WHITE)
            background = roundBox(context, Color.argb(40, 255, 255, 255), 12)
            setOnClickListener {
                darkMode = !darkMode
                getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
                    .edit().putBoolean("dark_mode", darkMode).apply()
                rebuildAllUi()
            }
        }
        topBar.addView(moonBtn, LinearLayout.LayoutParams(dp(this, 42), dp(this, 42)))

        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(this@MainActivity, 10)
            }
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        brandRow.addView(logo, LinearLayout.LayoutParams(dp(this, 36), dp(this, 36)).apply {
            rightMargin = dp(this, 10)
        })
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(makeLabel(this, "Prayer Times", 18f, Color.WHITE, bold = true))
        titleCol.addView(makeLabel(this, "Get ready to pray", 11.5f, Color.parseColor("#D1FAE5")))
        brandRow.addView(titleCol)
        topBar.addView(brandRow)

        val gearBtn = Button(this).apply {
            text = if (activeSection == "alarm") "✕ Close" else "⚙ Alarm"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(dp(context, 12), dp(context, 6), dp(context, 12), dp(context, 6))
            background = roundBox(
                context,
                if (activeSection == "alarm") Color.argb(80, 255, 255, 255) else Color.argb(40, 255, 255, 255),
                12
            )
            setOnClickListener {
                switchSection(if (activeSection == "alarm") "schedule" else "alarm")
            }
        }
        topBar.addView(gearBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(this, 40)))
        rootScaffold.addView(topBar)

        // Scrollable Body
        contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        contentScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(contentContainer)
        }
        rootScaffold.addView(contentScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))

        // Bottom 3-Tab Bar
        bottomNavBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 8))
            setBackgroundColor(pal.navBg)
        }
        val tabs = listOf(
            "schedule" to "Schedule",
            "quran" to "Quran",
            "qibla" to "Qibla"
        )
        for ((id, label) in tabs) {
            val active = (activeSection == id)
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 13f
                setTextColor(if (active) Color.WHITE else pal.subText)
                background = roundBox(context, if (active) pal.teal else pal.cardAlt, 12, if (active) 0 else pal.border, 1)
                setOnClickListener { switchSection(id) }
            }
            bottomNavBar.addView(b, LinearLayout.LayoutParams(0, dp(this, 44), 1f).apply {
                setMargins(dp(this@MainActivity, 4), 0, dp(this@MainActivity, 4), 0)
            })
        }
        rootScaffold.addView(bottomNavBar)

        rebuildSectionBody()
    }

    private fun rebuildSectionBody() {
        contentContainer.removeAllViews()
        clockDigitsTv = null
        clockPeriodTv = null
        clockMetaTv = null
        dateProminentTv = null
        countdownSubTv = null
        countdownDigitsTv = null
        countdownAdhanTv = null
        countdownRingView = null
        sunriseBadgeTv = null
        dhuhrTitleTv = null
        dhuhrArTv = null
        qiblaCompassView = null
        qiblaHeadingTv = null
        qiblaGuidanceTv = null
        qiblaSensorNoteTv = null
        qiblaErrorTv = null

        val pal = appPalette(darkMode)
        when (activeSection) {
            "alarm" -> buildAlarmSettingsUi(pal)
            "quran" -> contentContainer.addView(quranController!!.createView(pal))
            "qibla" -> buildQiblaUi(pal)
            "calendar" -> {
                val nowMs = SntpSync.exactInternetNowMs(this)
                contentContainer.addView(
                    calendarController!!.createView(
                        pal,
                        nowMs,
                        AlexandriaSchedule.savedPlaceName(this),
                        AlexandriaSchedule.savedTimezone(this)
                    )
                )
            }
            else -> buildScheduleUi(pal)
        }
    }

    private fun buildScheduleUi(pal: AppPalette) {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 18))
        }

        val nowMs = SntpSync.exactInternetNowMs(this)
        val place = AlexandriaSchedule.savedPlaceName(this)
        val tzId = AlexandriaSchedule.savedTimezone(this)
        val tz = TimeZone.getTimeZone(tzId)
        val dateFmt = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.US).apply { timeZone = tz }
        val hijri = AlexandriaSchedule.savedHijri(this).ifEmpty {
            NativeHolidays.formatHijriForEpochMs(nowMs, tzId)
        }

        // Location + Prominent Date + Month Calendar Button Card
        val headerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14))
            background = roundBox(context, pal.card, 18, pal.border, 1)
        }
        val topMetaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dateCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        dateCol.addView(makeLabel(this, place, 14f, pal.tealText, bold = true))
        val dpv = makeLabel(this, dateFmt.format(Date(nowMs)), 17.5f, pal.text, bold = true).apply {
            setPadding(0, dp(context, 2), 0, dp(context, 2))
        }.also { dateProminentTv = it }
        dateCol.addView(dpv)
        if (hijri.isNotEmpty()) {
            dateCol.addView(makeLabel(this, hijri, 13f, pal.subText, bold = true))
        }
        topMetaRow.addView(dateCol)

        val calBtn = Button(this).apply {
            text = "📅 Calendar"
            isAllCaps = false
            textSize = 13f
            setTextColor(pal.tealText)
            setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8))
            background = roundBox(context, pal.tealSoft, 12, pal.tealBorder, 1)
            setOnClickListener { switchSection("calendar") }
        }
        topMetaRow.addView(calBtn)
        headerCard.addView(topMetaRow)

        // Place Search Bar
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 12), 0, 0)
        }
        val placeInput = EditText(this).apply {
            hint = "City or country (e.g. Alexandria)"
            setText(place)
            textSize = 14f
            setTextColor(pal.text)
            setHintTextColor(pal.mutedText)
            setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8))
            background = roundBox(context, pal.cardAlt, 12, pal.border, 1)
        }
        val getTimesBtn = Button(this).apply {
            text = "Get Times"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8))
            background = roundBox(context, pal.teal, 12)
            setOnClickListener {
                val query = placeInput.text.toString().trim().ifEmpty { "Alexandria, Egypt" }
                isEnabled = false
                text = "..."
                syncFromPlaceInput(query)
            }
        }
        searchRow.addView(placeInput, LinearLayout.LayoutParams(0, dp(this, 42), 1f).apply { rightMargin = dp(this, 6) })
        searchRow.addView(getTimesBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(this, 42)))
        headerCard.addView(searchRow)

        wrap.addView(headerCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(this, 10)
        })

        // Exact Internet Clock Card
        val clockCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14))
            background = roundBox(context, pal.card, 18, pal.border, 1)
        }
        clockCard.addView(makeLabel(this, "EXACT INTERNET CLOCK (" + tzId + ")", 11f, pal.mutedText, bold = true))
        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 4), 0, dp(context, 4))
        }
        val cdv = makeLabel(this, "--:--:--", 30f, pal.text, bold = true, mono = true).also { clockDigitsTv = it }
        val cpv = makeLabel(this, "AM", 15f, pal.tealText, bold = true).apply {
            setPadding(dp(context, 8), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }.also { clockPeriodTv = it }
        val syncClockBtn = Button(this).apply {
            text = "Sync Clock"
            isAllCaps = false
            textSize = 12f
            setTextColor(pal.tealText)
            setPadding(dp(context, 12), dp(context, 6), dp(context, 12), dp(context, 6))
            background = roundBox(context, pal.tealSoft, 10, pal.tealBorder, 1)
            setOnClickListener { syncTimeManually() }
        }
        timeRow.addView(cdv)
        timeRow.addView(cpv)
        timeRow.addView(syncClockBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(this, 36)))
        clockCard.addView(timeRow)

        val cmv = makeLabel(this, buildSyncMetaLabel(), 12f, pal.subText).also { clockMetaTv = it }
        clockCard.addView(cmv)
        wrap.addView(clockCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(this, 10)
        })

        // Next Alarm Hero Card + CountdownRingView
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 16), dp(context, 16), dp(context, 16), dp(context, 16))
            background = roundBox(context, pal.card, 18, pal.tealBorder, 1)
        }
        val ringView = CountdownRingView(this).also { countdownRingView = it }
        heroCard.addView(ringView, LinearLayout.LayoutParams(dp(this, 78), dp(this, 78)).apply {
            rightMargin = dp(this, 14)
        })
        val heroCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val cSub = makeLabel(this, "Next alarm", 12.5f, pal.tealText, bold = true).also { countdownSubTv = it }
        val cDig = makeLabel(this, "00:00:00", 28f, pal.text, bold = true, mono = true).also { countdownDigitsTv = it }
        val cAdh = makeLabel(this, "", 12f, pal.subText).also { countdownAdhanTv = it }
        heroCol.addView(cSub)
        heroCol.addView(cDig)
        heroCol.addView(cAdh)
        heroCard.addView(heroCol)
        wrap.addView(heroCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(this, 12)
        })

        // Today / 7-Day Cache Tabs
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(context, 10))
        }
        val todayTabBtn = Button(this).apply {
            text = "Today's Schedule"
            isAllCaps = false
            textSize = 13f
            setTextColor(if (scheduleSubView == "today") Color.WHITE else pal.subText)
            background = roundBox(context, if (scheduleSubView == "today") pal.teal else pal.card, 10, pal.border, 1)
            setOnClickListener { scheduleSubView = "today"; rebuildSectionBody() }
        }
        val weekTabBtn = Button(this).apply {
            text = "7-Day Cache"
            isAllCaps = false
            textSize = 13f
            setTextColor(if (scheduleSubView == "week") Color.WHITE else pal.subText)
            background = roundBox(context, if (scheduleSubView == "week") pal.teal else pal.card, 10, pal.border, 1)
            setOnClickListener { scheduleSubView = "week"; rebuildSectionBody() }
        }
        modeRow.addView(todayTabBtn, LinearLayout.LayoutParams(0, dp(this, 38), 1f).apply { rightMargin = dp(this, 6) })
        modeRow.addView(weekTabBtn, LinearLayout.LayoutParams(0, dp(this, 38), 1f))
        wrap.addView(modeRow)

        val weekRows = AlexandriaSchedule.loadWeekRows(this)
        val settings = getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
        val leadMin = settings.getInt("lead_minutes", 15).coerceIn(5, 60)
        val isFri = AlexandriaSchedule.isFridayInSavedZone(this, nowMs)

        if (scheduleSubView == "week") {
            val tableCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 12))
                background = roundBox(context, pal.card, 16, pal.border, 1)
            }
            tableCard.addView(makeLabel(this, "7-Day Offline Prayer Cache · " + AlexandriaSchedule.savedMethodName(this), 12f, pal.mutedText, bold = true).apply {
                setPadding(0, 0, 0, dp(context, 8))
            })
            for (dayObj in weekRows) {
                val dk = dayObj.optString("dateKey", "")
                val rowText = dk.takeLast(5) + "  |  F:" + dayObj.optString("Fajr") +
                    "  S:" + dayObj.optString("Sunrise", AlexandriaSchedule.savedSunrise(this)) +
                    "  D:" + dayObj.optString("Dhuhr") +
                    "  A:" + dayObj.optString("Asr") +
                    "  M:" + dayObj.optString("Maghrib") +
                    "  I:" + dayObj.optString("Isha")
                tableCard.addView(makeLabel(this, rowText, 11.5f, pal.text, mono = true).apply {
                    setPadding(dp(context, 6), dp(context, 8), dp(context, 6), dp(context, 8))
                    background = roundBox(context, pal.cardAlt, 8, pal.border, 1)
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(this@MainActivity, 5)
                })
            }
            wrap.addView(tableCard)
        } else {
            val todayRow = weekRows.firstOrNull() ?: JSONObject()
            val srStr = todayRow.optString("Sunrise", AlexandriaSchedule.savedSunrise(this)).ifEmpty { "06:30" }

            fun addPrayerCard(pid: String, titleEn: String, titleAr: String, raw24: String, isSunriseBackup: Boolean = false) {
                val pCard = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
                    background = roundBox(
                        context,
                        if (isSunriseBackup) pal.goldBg else pal.card,
                        16,
                        if (isSunriseBackup) pal.goldBorder else pal.border,
                        1
                    )
                }

                val leftCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                val enTv = makeLabel(this, titleEn, 16f, if (isSunriseBackup) pal.goldText else pal.text, bold = true)
                val arTv = makeLabel(this, "  " + titleAr, 14.5f, if (isSunriseBackup) pal.goldText else pal.tealText, bold = true)
                if (pid == "Dhuhr") {
                    dhuhrTitleTv = enTv
                    dhuhrArTv = arTv
                }
                titleRow.addView(enTv)
                titleRow.addView(arTv)
                leftCol.addView(titleRow)

                if (isSunriseBackup) {
                    val armed = AlexandriaSchedule.isSunriseBackupArmedToday(this, nowMs)
                    val sbTv = makeLabel(
                        this,
                        if (armed) "ACTIVE: Fires at Sunrise (Fajr missed)" else "Standby: activates only if Fajr alarm unstopped",
                        11.5f,
                        pal.goldText,
                        bold = true
                    ).also { sunriseBadgeTv = it }
                    leftCol.addView(sbTv)
                } else {
                    val armed = settings.getBoolean("enabled_" + pid, true)
                    leftCol.addView(makeLabel(
                        this,
                        if (armed) "Pre-alarm -" + leadMin + "m: " + subtractMinsFormatted(raw24, leadMin) else "Alarm muted",
                        12f,
                        pal.mutedText
                    ))
                }

                pCard.addView(leftCol)
                pCard.addView(makeLabel(
                    this,
                    format24To12(raw24),
                    17f,
                    if (isSunriseBackup) pal.goldText else pal.text,
                    bold = true,
                    mono = true
                ).apply { setPadding(dp(context, 8), 0, dp(context, 8), 0) })

                if (!isSunriseBackup) {
                    val sw = Switch(this).apply {
                        isChecked = settings.getBoolean("enabled_" + pid, true)
                        setOnCheckedChangeListener { _, checked ->
                            settings.edit().putBoolean("enabled_" + pid, checked).apply()
                            AlarmScheduler.scheduleNext(this@MainActivity)
                            rebuildSectionBody()
                        }
                    }
                    pCard.addView(sw)
                }

                wrap.addView(pCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(this@MainActivity, 8)
                })
            }

            addPrayerCard("Fajr", "Fajr", "الفجر", todayRow.optString("Fajr", "05:05"))
            addPrayerCard("Sunrise", "Sunrise (Backup)", "الشروق", srStr, isSunriseBackup = true)
            addPrayerCard(
                "Dhuhr",
                if (isFri) "Al-Jumu'ah" else "Dhuhr",
                if (isFri) "الجمعة" else "الظهر",
                todayRow.optString("Dhuhr", "11:51")
            )
            addPrayerCard("Asr", "Asr", "العصر", todayRow.optString("Asr", "14:38"))
            addPrayerCard("Maghrib", "Maghrib", "المغرب", todayRow.optString("Maghrib", "16:59"))
            addPrayerCard("Isha", "Isha", "العشاء", todayRow.optString("Isha", "18:21"))

            wrap.addView(makeLabel(this, "Authority: " + AlexandriaSchedule.savedMethodName(this), 11.5f, pal.mutedText).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(context, 6), 0, 0)
            })
        }

        contentContainer.addView(wrap)
        updateLiveScheduleViews()
    }

    private fun buildAlarmSettingsUi(pal: AppPalette) {
        val prefs = getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 20))
        }

        // Back button + heading
        val hdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(context, 12))
        }
        val backBtn = Button(this).apply {
            text = "← Schedule"
            isAllCaps = false
            textSize = 13f
            setTextColor(pal.tealText)
            setPadding(dp(context, 12), dp(context, 6), dp(context, 12), dp(context, 6))
            background = roundBox(context, pal.tealSoft, 10, pal.tealBorder, 1)
            setOnClickListener { switchSection("schedule") }
        }
        hdr.addView(backBtn)
        hdr.addView(makeLabel(this, "  Alarm Rules & Ringtones", 18f, pal.text, bold = true))
        wrap.addView(hdr)

        fun sectionCard(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 14), dp(context, 14), dp(context, 14))
            background = roundBox(context, pal.card, 16, pal.border, 1)
        }

        // 1) Pre-Prayer Timing & Duration & Stop Code
        val c1 = sectionCard()
        c1.addView(makeLabel(this, "PRE-PRAYER WAKE-UP TIMING", 11.5f, pal.mutedText, bold = true))
        val curLead = prefs.getInt("lead_minutes", 15).coerceIn(5, 60)
        val leadRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(context, 8), 0, dp(context, 12)) }
        for (m in listOf(5, 10, 15, 20, 30)) {
            val active = (curLead == m)
            leadRow.addView(Button(this).apply {
                text = m.toString() + "m"
                isAllCaps = false
                textSize = 12.5f
                setTextColor(if (active) Color.WHITE else pal.text)
                background = roundBox(context, if (active) pal.teal else pal.cardAlt, 10, pal.border, 1)
                setOnClickListener {
                    prefs.edit().putInt("lead_minutes", m).apply()
                    AlarmScheduler.scheduleNext(this@MainActivity)
                    rebuildSectionBody()
                }
            }, LinearLayout.LayoutParams(0, dp(this, 38), 1f).apply { setMargins(dp(this, 2), 0, dp(this, 2), 0) })
        }
        c1.addView(leadRow)

        c1.addView(makeLabel(this, "AUTO-STOP ALARM DURATION", 11.5f, pal.mutedText, bold = true))
        val curDur = prefs.getInt("duration_minutes", 2).let { if (it == 4 || it == 6) it else 2 }
        val durRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(context, 8), 0, dp(context, 12)) }
        for (d in listOf(2, 4, 6)) {
            val active = (curDur == d)
            durRow.addView(Button(this).apply {
                text = d.toString() + " min"
                isAllCaps = false
                textSize = 12.5f
                setTextColor(if (active) Color.WHITE else pal.text)
                background = roundBox(context, if (active) pal.teal else pal.cardAlt, 10, pal.border, 1)
                setOnClickListener {
                    prefs.edit().putInt("duration_minutes", d).apply()
                    AlarmScheduler.scheduleNext(this@MainActivity)
                    rebuildSectionBody()
                }
            }, LinearLayout.LayoutParams(0, dp(this, 38), 1f).apply { setMargins(dp(this, 3), 0, dp(this, 3), 0) })
        }
        c1.addView(durRow)

        c1.addView(makeLabel(this, "LOCK-SCREEN STOP CODE", 11.5f, pal.mutedText, bold = true))
        val codeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(context, 8), 0, 0) }
        val codeInput = EditText(this).apply {
            setText(prefs.getString("stop_code", "1234") ?: "1234")
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(pal.text)
            setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8))
            background = roundBox(context, pal.cardAlt, 10, pal.border, 1)
        }
        val saveCodeBtn = Button(this).apply {
            text = "Save"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBox(context, pal.teal, 10)
            setOnClickListener {
                val clean = codeInput.text.toString().trim().ifEmpty { "1234" }
                prefs.edit().putString("stop_code", clean).apply()
                codeInput.setText(clean)
                AlertDialog.Builder(this@MainActivity)
                    .setMessage("Stop code saved: " + clean)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
        codeRow.addView(codeInput, LinearLayout.LayoutParams(0, dp(this, 42), 1f).apply { rightMargin = dp(this, 6) })
        codeRow.addView(saveCodeBtn, LinearLayout.LayoutParams(dp(this, 80), dp(this, 42)))
        c1.addView(codeRow)
        wrap.addView(c1, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(this, 10)
        })

        // 2) Pre-Prayer Tones + Play Button Beside Each + Custom File
        val c2 = sectionCard()
        c2.addView(makeLabel(this, "PRE-PRAYER RINGTONE", 11.5f, pal.mutedText, bold = true).apply {
            setPadding(0, 0, 0, dp(context, 8))
        })
        val selectedTone = prefs.getString("selected_tone", "medina") ?: "medina"
        val maxVol = prefs.getInt("max_volume", 85).coerceIn(20, 100)
        val customName = prefs.getString("ringtone_name", null)
        val preTones = mutableListOf(
            "medina" to "Medina Sanctuary Chime",
            "bell" to "Makkah Morning Bell",
            "ascending" to "Gentle Ascending Dawn"
        )
        if (!customName.isNullOrEmpty()) {
            preTones.add("custom" to "Custom: " + customName)
        }
        for ((tKey, tTitle) in preTones) {
            val isSel = (selectedTone == tKey)
            val isPlaying = (playingPreviewKey == "pre-" + tKey)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8))
                background = roundBox(context, if (isSel) pal.tealSoft else pal.cardAlt, 12, if (isSel) pal.teal else pal.border, 1)
                setOnClickListener {
                    prefs.edit().putString("selected_tone", tKey).apply()
                    rebuildSectionBody()
                }
            }
            row.addView(makeLabel(
                this,
                (if (isSel) "● " else "○ ") + tTitle,
                13.5f,
                if (isSel) pal.tealText else pal.text,
                bold = isSel
            ).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(Button(this).apply {
                text = if (isPlaying) "■ Stop" else "▶ Play"
                isAllCaps = false
                textSize = 12f
                setTextColor(pal.tealText)
                background = roundBox(context, pal.card, 8, pal.tealBorder, 1)
                setOnClickListener { toggleTonePreview("pre-" + tKey, "pre-prayer", tKey, maxVol) }
            }, LinearLayout.LayoutParams(dp(this, 76), dp(this, 36)))
            c2.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(this@MainActivity, 6)
            })
        }

        c2.addView(Button(this).apply {
            text = "Choose Custom Pre-Prayer Audio File / Ringtone"
            isAllCaps = false
            textSize = 13f
            setTextColor(pal.tealText)
            background = roundBox(context, pal.tealSoft, 12, pal.tealBorder, 1)
            setOnClickListener {
                pendingRingtoneSlot = "pre-prayer"
                chooseRingtone()
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(this, 42)).apply {
            topMargin = dp(this@MainActivity, 4)
            bottomMargin = dp(this@MainActivity, 10)
        })

        // Fade-in + Volume Slider
        val fadeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fadeRow.addView(makeLabel(this, "Gentle 12-second fade-in", 13.5f, pal.text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        fadeRow.addView(Switch(this).apply {
            isChecked = prefs.getBoolean("gentle_fade_in", true)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("gentle_fade_in", checked).apply() }
        })
        c2.addView(fadeRow)

        val volLabel = makeLabel(this, "Alarm Max Volume: " + maxVol + "%", 13f, pal.subText, bold = true).apply {
            setPadding(0, dp(context, 8), 0, dp(context, 4))
        }
        c2.addView(volLabel)
        c2.addView(SeekBar(this).apply {
            max = 80
            progress = (maxVol - 20).coerceIn(0, 80)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = p + 20
                    volLabel.text = "Alarm Max Volume: " + v + "%"
                    if (fromUser) prefs.edit().putInt("max_volume", v).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })
        wrap.addView(c2, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(this@MainActivity, 10)
        })

        // 3) Default Adhan + Per-Prayer Adhan Ringtone & Play Buttons
        val c3 = sectionCard()
        c3.addView(makeLabel(this, "ADHAN RINGTONES (DEFAULT & PER PRAYER)", 11.5f, pal.mutedText, bold = true).apply {
            setPadding(0, 0, 0, dp(context, 8))
        })

        val defAdhanName = prefs.getString("default_adhan_name", null) ?: "Default System / Selected Tone"
        val defRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8))
            background = roundBox(context, pal.cardAlt, 12, pal.border, 1)
        }
        defRow.addView(makeLabel(this, "Default Adhan: " + defAdhanName, 13f, pal.text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        defRow.addView(Button(this).apply {
            text = "File"
            isAllCaps = false
            textSize = 12f
            setTextColor(pal.tealText)
            background = roundBox(context, pal.tealSoft, 8, pal.tealBorder, 1)
            setOnClickListener {
                pendingRingtoneSlot = "default-adhan"
                chooseRingtone()
            }
        }, LinearLayout.LayoutParams(dp(this, 60), dp(this, 36)).apply { rightMargin = dp(this, 6) })
        defRow.addView(Button(this).apply {
            text = if (playingPreviewKey == "default-adhan") "■" else "▶"
            isAllCaps = false
            textSize = 13f
            setTextColor(pal.tealText)
            background = roundBox(context, pal.card, 8, pal.border, 1)
            setOnClickListener { toggleTonePreview("default-adhan", "default-adhan", selectedTone, maxVol) }
        }, LinearLayout.LayoutParams(dp(this, 44), dp(this, 36)))
        c3.addView(defRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(this@MainActivity, 8)
        })

        for (pid in listOf("Fajr", "Dhuhr", "Asr", "Maghrib", "Isha")) {
            val sel = prefs.getString("adhan_sel_" + pid, "default") ?: "default"
            val pFile = prefs.getString("prayer_name_" + pid, null)
            val pTitle = pid + ": " + (if (sel == "prayer-custom" && !pFile.isNullOrEmpty()) pFile else "Using Default")
            val pSlotKey = "prayer-" + pid
            val pRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(context, 10), dp(context, 6), dp(context, 10), dp(context, 6))
                background = roundBox(context, pal.cardAlt, 10, pal.border, 1)
            }
            pRow.addView(makeLabel(this, pTitle, 12.5f, pal.text, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            pRow.addView(Button(this).apply {
                text = "Choose"
                isAllCaps = false
                textSize = 11.5f
                setTextColor(pal.tealText)
                background = roundBox(context, pal.tealSoft, 8, pal.tealBorder, 1)
                setOnClickListener {
                    pendingRingtoneSlot = pSlotKey
                    chooseRingtone()
                }
            }, LinearLayout.LayoutParams(dp(this, 68), dp(this, 34)).apply { rightMargin = dp(this, 6) })
            pRow.addView(Button(this).apply {
                text = if (playingPreviewKey == pSlotKey) "■" else "▶"
                isAllCaps = false
                textSize = 12f
                setTextColor(pal.tealText)
                background = roundBox(context, pal.card, 8, pal.border, 1)
                setOnClickListener { toggleTonePreview(pSlotKey, pSlotKey, selectedTone, maxVol) }
            }, LinearLayout.LayoutParams(dp(this, 42), dp(this, 34)))
            c3.addView(pRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(this@MainActivity, 5)
            })
        }
        wrap.addView(c3, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(this, 10)
        })

        // 4) Network Policy & Test Full Alarm
        val c4 = sectionCard()
        val wifiRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, dp(context, 10)) }
        wifiRow.addView(makeLabel(this, "Wi-Fi Only Weekly Sync", 13.5f, pal.text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        wifiRow.addView(Switch(this).apply {
            isChecked = prefs.getBoolean("wifi_only", true)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("wifi_only", checked).apply() }
        })
        c4.addView(wifiRow)

        c4.addView(Button(this).apply {
            text = "Test Full Lock-Screen Pre-Prayer Alarm"
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.WHITE)
            background = roundBox(context, pal.teal, 12)
            setOnClickListener {
                val dur = prefs.getInt("duration_minutes", 2)
                startActivity(Intent(this@MainActivity, AlarmActivity::class.java).apply {
                    putExtra("prayer_name", "Fajr (Test)")
                    putExtra("alarm_mode", "pre")
                    putExtra("duration_minutes", dur)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(this, 46)))
        wrap.addView(c4)

        contentContainer.addView(wrap)
    }

    private fun buildQiblaUi(pal: AppPalette) {
        val prefs = getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
        val qCity = prefs.getString("qibla_city", null)
        val qDeg = if (prefs.contains("qibla_deg")) prefs.getFloat("qibla_deg", -1f) else -1f
        val distKm = prefs.getInt("qibla_dist_km", 0)
        val lockedDeg = if (qDeg >= 0f) qDeg else null

        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 20))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(context, 16), dp(context, 16), dp(context, 16), dp(context, 18))
            background = roundBox(context, pal.card, 18, pal.border, 1)
        }

        card.addView(makeLabel(this, "Qibla Compass (True North)", 18f, pal.text, bold = true))
        val subText = if (lockedDeg != null && qCity != null) {
            String.format(Locale.US, "%s · Qibla %.1f° · %d km to Makkah", qCity, lockedDeg, distKm)
        } else {
            "Tap GPS button below once to lock exact Kaaba bearing"
        }
        card.addView(makeLabel(this, subText, 13f, pal.tealText, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(context, 4), 0, dp(context, 10))
        })

        val qGuide = makeLabel(this, "Turn phone flat to align with Kaaba", 13.5f, pal.text, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(context, 12), dp(context, 6), dp(context, 12), dp(context, 10))
        }.also { qiblaGuidanceTv = it }
        card.addView(qGuide)

        val qCompass = QiblaCompassView(this).apply {
            updateCompass(lockedDeg, smoothedHeading, darkMode)
        }.also { qiblaCompassView = it }
        card.addView(qCompass, LinearLayout.LayoutParams(dp(this, 260), dp(this, 260)))

        val qHead = makeLabel(this, "True Heading: 0°", 14f, pal.subText, bold = true, mono = true).apply {
            setPadding(0, dp(context, 8), 0, dp(context, 4))
        }.also { qiblaHeadingTv = it }
        card.addView(qHead)

        val qNote = makeLabel(
            this,
            if (!compassAvailable) "Magnetometer sensor unavailable on this device."
            else if (compassLowAcc) "Move phone in a figure-8 to calibrate compass sensor."
            else "GeomagneticField True North declination active.",
            12f,
            pal.mutedText
        ).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(context, 10)) }.also { qiblaSensorNoteTv = it }
        card.addView(qNote)

        val qErr = makeLabel(this, "", 12.5f, pal.dangerText, bold = true).apply {
            visibility = View.GONE
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(context, 8))
        }.also { qiblaErrorTv = it }
        card.addView(qErr)

        card.addView(Button(this).apply {
            text = if (lockedDeg != null) "Re-Lock Qibla via One-Time GPS" else "Lock Exact Qibla via GPS Once"
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.WHITE)
            background = roundBox(context, pal.teal, 12)
            setOnClickListener {
                qiblaErrorTv?.visibility = View.GONE
                requestQiblaGpsOnce(AlexandriaSchedule.savedPlaceName(this@MainActivity))
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(this, 46)))

        wrap.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        contentContainer.addView(wrap)
        refreshCompassVisuals()
    }

    private fun updateLiveScheduleViews() {
        val nowMs = SntpSync.exactInternetNowMs(this)
        val tzId = AlexandriaSchedule.savedTimezone(this)
        val tz = TimeZone.getTimeZone(tzId)
        val clockFmt = SimpleDateFormat("hh:mm:ss", Locale.US).apply { timeZone = tz }
        val amPmFmt = SimpleDateFormat("a", Locale.US).apply { timeZone = tz }
        val dateFmt = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.US).apply { timeZone = tz }

        clockDigitsTv?.text = clockFmt.format(Date(nowMs))
        clockPeriodTv?.text = amPmFmt.format(Date(nowMs))
        clockMetaTv?.text = buildSyncMetaLabel()
        dateProminentTv?.text = dateFmt.format(Date(nowMs))

        val isFri = AlexandriaSchedule.isFridayInSavedZone(this, nowMs)
        dhuhrTitleTv?.text = if (isFri) "Al-Jumu'ah" else "Dhuhr"
        dhuhrArTv?.text = if (isFri) "  الجمعة" else "  الظهر"

        val srArmed = AlexandriaSchedule.isSunriseBackupArmedToday(this, nowMs)
        sunriseBadgeTv?.text = if (srArmed) "ACTIVE: Fires at Sunrise (Fajr missed)" else "Standby: activates only if Fajr alarm unstopped"

        val settings = getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
        val leadMin = settings.getInt("lead_minutes", 15).coerceIn(5, 60)
        val target = AlexandriaSchedule.nextAlarmTarget(this, nowMs, leadMin)
        if (target == null) {
            countdownSubTv?.text = "All alarms muted"
            countdownDigitsTv?.text = "--:--:--"
            countdownAdhanTv?.text = "Enable a prayer below"
            countdownRingView?.updateState(0.05f, darkMode)
            return
        }

        val displayName = if (isFri && target.id == "Dhuhr") "Al-Jumu'ah" else target.id
        val alarmDiffSec = ((target.alarmUtcMs - nowMs) / 1000L).coerceAtLeast(0L)
        val prayerDiffSec = ((target.prayerUtcMs - nowMs) / 1000L).coerceAtLeast(0L)

        countdownSubTv?.text = when (target.mode) {
            "sunrise-backup" -> "BACKUP ALARM BEFORE SUNRISE"
            "adhan" -> "Adhan for " + displayName + " (" + target.prayerTimeStr + ")"
            else -> "Pre-alarm · " + leadMin + "m before " + displayName + " (" + target.prayerTimeStr + ")"
        }
        countdownDigitsTv?.text = formatDurationSec(alarmDiffSec)
        countdownAdhanTv?.text = displayName + " time in " + formatDurationSec(prayerDiffSec)

        val ratio = (1f - (alarmDiffSec.toFloat() / (6f * 3600f))).coerceIn(0.05f, 1f)
        countdownRingView?.updateState(ratio, darkMode)
    }

    private fun buildSyncMetaLabel(): String {
        val info = lastSyncedInfo ?: SntpSync.currentSyncInfo(this)
        if (!info.syncedOk) return "Offline local clock · Tap Sync Clock on Wi-Fi"
        val absDrift = abs(info.driftMs)
        val driftStr = if (absDrift >= 2000L) {
            val sec = (absDrift / 1000L).toInt()
            "Phone clock " + (if (info.driftMs > 0L) "fast" else "slow") + " by " + sec + "s (corrected)"
        } else {
            "Phone clock accurate"
        }
        return info.source + " · " + info.rttMs + "ms · " + driftStr
    }

    private fun toggleTonePreview(key: String, slotKey: String, presetTone: String, maxVol: Int) {
        if (playingPreviewKey == key) {
            TonePreviewPlayer.stop()
            playingPreviewKey = null
            rebuildSectionBody()
            return
        }
        playingPreviewKey = key
        rebuildSectionBody()
        TonePreviewPlayer.playSlotOrPreset(this, slotKey, presetTone, maxVol) {
            runOnUiThread {
                if (playingPreviewKey == key) {
                    playingPreviewKey = null
                    rebuildSectionBody()
                }
            }
        }
    }

    private fun formatDurationSec(sec: Long): String {
        val h = sec / 3600L
        val m = (sec % 3600L) / 60L
        val s = sec % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    private fun format24To12(t24: String): String {
        val p = t24.split(":")
        val h = p.getOrNull(0)?.toIntOrNull() ?: return t24
        val m = p.getOrNull(1)?.toIntOrNull() ?: return t24
        val period = if (h >= 12) "PM" else "AM"
        val h12 = if (h % 12 == 0) 12 else h % 12
        return String.format(Locale.US, "%d:%02d %s", h12, m, period)
    }

    private fun subtractMinsFormatted(t24: String, mins: Int): String {
        val p = t24.split(":")
        val h = p.getOrNull(0)?.toIntOrNull() ?: return t24
        val m = p.getOrNull(1)?.toIntOrNull() ?: return t24
        val total = (((h * 60 + m - mins) % 1440) + 1440) % 1440
        return format24To12(String.format(Locale.US, "%02d:%02d", total / 60, total % 60))
    }

    private fun syncTimeManually() {
        checkWifiOrAskMobileData(
            onProceed = {
                thread(start = true) {
                    val info = SntpSync.syncNowWithInfo(this@MainActivity)
                    lastSyncedInfo = info
                    AlarmScheduler.scheduleNext(this@MainActivity)
                    runOnUiThread {
                        updateLiveScheduleViews()
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("Clock Synchronized")
                            .setMessage(buildSyncMetaLabel())
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
            }
        )
    }

    private fun syncFromPlaceInput(typedPlace: String) {
        checkWifiOrAskMobileData(
            onProceed = {
                thread(start = true) {
                    val info = SntpSync.syncNowWithInfo(this@MainActivity)
                    lastSyncedInfo = info
                    val ok = AlexandriaSchedule.syncWeek(this@MainActivity, info.utcMs, typedPlace, force = true)
                    AlarmScheduler.scheduleNext(this@MainActivity)
                    runOnUiThread {
                        rebuildSectionBody()
                        if (ok) {
                            promptQiblaGpsIfCityChanged(AlexandriaSchedule.savedPlaceName(this@MainActivity))
                        } else {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("City Not Found")
                                .setMessage("Could not find prayer times for " + typedPlace)
                                .setPositiveButton("OK", null)
                                .show()
                        }
                    }
                }
            },
            onCancel = {
                thread(start = true) {
                    val nowMs = SntpSync.exactInternetNowMs(this@MainActivity)
                    val ok = AlexandriaSchedule.syncWeek(this@MainActivity, nowMs, typedPlace, force = true)
                    if (ok) AlarmScheduler.scheduleNext(this@MainActivity)
                    runOnUiThread {
                        rebuildSectionBody()
                        if (ok) {
                            promptQiblaGpsIfCityChanged(AlexandriaSchedule.savedPlaceName(this@MainActivity))
                        }
                    }
                }
            }
        )
    }

    private fun startCompassSensors() {
        if (sensorsRegistered) return
        val sm = sensorManager ?: return
        val rotVec = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (rotVec != null) {
            sm.registerListener(this, rotVec, SensorManager.SENSOR_DELAY_UI)
            sensorsRegistered = true
            compassAvailable = true
            return
        }
        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val mag = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        if (acc != null && mag != null) {
            sm.registerListener(this, acc, SensorManager.SENSOR_DELAY_UI)
            sm.registerListener(this, mag, SensorManager.SENSOR_DELAY_UI)
            sensorsRegistered = true
            compassAvailable = true
        } else {
            compassAvailable = false
            qiblaSensorNoteTv?.text = "Compass sensor unavailable on this device."
        }
    }

    private fun stopCompassSensors() {
        if (!sensorsRegistered) return
        sensorManager?.unregisterListener(this)
        sensorsRegistered = false
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type == Sensor.TYPE_MAGNETIC_FIELD || sensor?.type == Sensor.TYPE_ROTATION_VECTOR) {
            compassLowAcc = accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val rotMatrix = FloatArray(9)
        var ready = false
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                ready = true
            }
            Sensor.TYPE_ACCELEROMETER -> {
                System.arraycopy(event.values, 0, accelReading, 0, minOf(3, event.values.size))
                hasAccel = true
                if (hasMag) ready = SensorManager.getRotationMatrix(rotMatrix, null, accelReading, magReading)
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                System.arraycopy(event.values, 0, magReading, 0, minOf(3, event.values.size))
                hasMag = true
                if (hasAccel) ready = SensorManager.getRotationMatrix(rotMatrix, null, accelReading, magReading)
            }
        }
        if (!ready) return
        val orientation = FloatArray(3)
        SensorManager.getOrientation(rotMatrix, orientation)
        var azimuth = ((Math.toDegrees(orientation[0].toDouble()) % 360.0 + 360.0) % 360.0).toFloat()

        val prefs = getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
        if (prefs.contains("qibla_lat") && prefs.contains("qibla_lng")) {
            val field = GeomagneticField(prefs.getFloat("qibla_lat", 0f), prefs.getFloat("qibla_lng", 0f), 0f, System.currentTimeMillis())
            azimuth = ((azimuth + field.declination) % 360f + 360f) % 360f
        }

        val delta = ((azimuth - smoothedHeading + 540f) % 360f) - 180f
        smoothedHeading = ((smoothedHeading + delta * 0.25f) % 360f + 360f) % 360f

        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastCompassEmitMs < 40L) return
        lastCompassEmitMs = nowMs

        refreshCompassVisuals()
    }

    private fun refreshCompassVisuals() {
        val prefs = getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
        val lockedDeg = if (prefs.contains("qibla_deg")) prefs.getFloat("qibla_deg", -1f).takeIf { it >= 0f } else null
        qiblaCompassView?.updateCompass(lockedDeg, smoothedHeading, darkMode)
        qiblaHeadingTv?.text = String.format(Locale.US, "True Heading: %.0f°", smoothedHeading)
        if (lockedDeg != null) {
            val diff = ((lockedDeg - smoothedHeading + 540f) % 360f) - 180f
            qiblaGuidanceTv?.text = when {
                abs(diff) <= 5f -> "✓ ALIGNED WITH QIBLA"
                diff > 0f -> String.format(Locale.US, "Turn Right %.0f°", diff)
                else -> String.format(Locale.US, "Turn Left %.0f°", abs(diff))
            }
        }
    }

    fun requestQiblaGpsOnce(city: String) {
        val targetCity = city.trim().ifEmpty { AlexandriaSchedule.savedPlaceName(this) }
        val hasFine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            pendingGpsPermCity = targetCity
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                302
            )
            return
        }

        val lm = locationManager
        if (lm == null || !lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            pendingGpsSettingsCity = targetCity
            AlertDialog.Builder(this)
                .setTitle("Turn On GPS Once")
                .setMessage("Enable device GPS to measure the exact Qibla angle from North for " + targetCity + ". GPS turns off right after locking.")
                .setPositiveButton("Open GPS Settings") { _, _ ->
                    runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                }
                .setNegativeButton("Cancel") { _, _ ->
                    pendingGpsSettingsCity = null
                    showQiblaError("GPS is turned off. Enable GPS once to measure your Qibla angle.")
                }
                .show()
            return
        }

        startSingleGpsFix(targetCity)
    }

    @SuppressLint("MissingPermission")
    private fun startSingleGpsFix(targetCity: String) {
        val lm = locationManager ?: run {
            showQiblaError("Location service unavailable.")
            return
        }
        cancelActiveGps()

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                cancelActiveGps()
                saveAndShowQiblaFromLocation(targetCity, location)
            }
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        activeGpsListener = listener

        runCatching {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, listener, Looper.getMainLooper())
        }.onFailure {
            val cached = runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()
            if (cached != null) {
                saveAndShowQiblaFromLocation(targetCity, cached)
            } else {
                showQiblaError("Unable to start GPS receiver on this device.")
            }
            return
        }

        val timeoutTask = Runnable {
            cancelActiveGps()
            val cached = runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()
            if (cached != null) {
                saveAndShowQiblaFromLocation(targetCity, cached)
            } else {
                showQiblaError("GPS signal timed out. Step outdoors or near a window and try again.")
            }
        }
        gpsTimeoutRunnable = timeoutTask
        mainHandler.postDelayed(timeoutTask, 20_000L)
    }

    private fun cancelActiveGps() {
        gpsTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        gpsTimeoutRunnable = null
        activeGpsListener?.let { listener ->
            runCatching { locationManager?.removeUpdates(listener) }
        }
        activeGpsListener = null
    }

    private fun saveAndShowQiblaFromLocation(city: String, location: Location) {
        val lat = location.latitude
        val lng = location.longitude
        val kaabaLat = Math.toRadians(21.422487)
        val kaabaLng = Math.toRadians(39.826206)
        val userLat = Math.toRadians(lat)
        val userLng = Math.toRadians(lng)
        val dLon = kaabaLng - userLng

        val y = sin(dLon)
        val x = cos(userLat) * tan(kaabaLat) - sin(userLat) * cos(dLon)
        val qiblaDeg = ((Math.toDegrees(atan2(y, x)) % 360.0) + 360.0) % 360.0

        val dLat = kaabaLat - userLat
        val havA = sin(dLat / 2.0) * sin(dLat / 2.0) +
            cos(userLat) * cos(kaabaLat) * sin(dLon / 2.0) * sin(dLon / 2.0)
        val distKm = (6371.0 * 2.0 * atan2(sqrt(havA), sqrt(1.0 - havA))).roundToInt()

        getSharedPreferences("alex_settings", Context.MODE_PRIVATE).edit()
            .putString("qibla_city", city)
            .putFloat("qibla_deg", qiblaDeg.toFloat())
            .putInt("qibla_dist_km", distKm)
            .putFloat("qibla_lat", lat.toFloat())
            .putFloat("qibla_lng", lng.toFloat())
            .apply()

        if (activeSection == "qibla") rebuildSectionBody()
    }

    private fun showQiblaError(msg: String) {
        qiblaErrorTv?.text = msg
        qiblaErrorTv?.visibility = View.VISIBLE
    }

    private fun promptQiblaGpsIfCityChanged(newPlace: String) {
        val prefs = getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
        val qCity = prefs.getString("qibla_city", "") ?: ""
        if (qCity.isNotEmpty() && !qCity.equals(newPlace, ignoreCase = true)) {
            AlertDialog.Builder(this)
                .setTitle("City Changed to " + newPlace)
                .setMessage("Open GPS once again to measure your new Qibla direction from North for " + newPlace + "?")
                .setPositiveButton("Open GPS Once") { _, _ ->
                    switchSection("qibla")
                    requestQiblaGpsOnce(newPlace)
                }
                .setNegativeButton("Later", null)
                .show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 302) {
            val city = pendingGpsPermCity
            pendingGpsPermCity = null
            if (grantResults.any { it == PackageManager.PERMISSION_GRANTED } && city != null) {
                requestQiblaGpsOnce(city)
            } else {
                showQiblaError("Location permission denied. Allow GPS once to measure your Qibla angle.")
            }
        }
    }

    private fun chooseRingtone() {
        val options = arrayOf("Audio File (MP3 / WAV / M4A)", "System Alarm Ringtones")
        AlertDialog.Builder(this)
            .setTitle("Choose Alarm Ringtone")
            .setItems(options) { _, which ->
                if (which == 0) {
                    val filePicker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "audio/*"
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }
                    @Suppress("DEPRECATION")
                    startActivityForResult(filePicker, 402)
                } else {
                    val sysPicker = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                        putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALARM)
                    }
                    @Suppress("DEPRECATION")
                    startActivityForResult(sysPicker, 401)
                }
            }
            .show()
    }

    private fun onCustomRingtoneSelected(fileName: String, slot: String) {
        if (activeSection == "alarm") {
            rebuildSectionBody()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK || data == null) return
        if (requestCode == 401 || requestCode == 402) {
            val uri: Uri? = if (requestCode == 402) {
                data.data
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                data.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                data.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            }
            if (uri != null) {
                if (requestCode == 402) {
                    runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                }
                val fileName = resolveDisplayName(uri)
                val slot = pendingRingtoneSlot
                val editor = getSharedPreferences("alex_settings", Context.MODE_PRIVATE).edit()
                when {
                    slot == "default-adhan" -> {
                        editor.putString("default_adhan_uri", uri.toString())
                        editor.putString("default_adhan_name", fileName)
                    }
                    slot.startsWith("prayer-") -> {
                        val pid = slot.removePrefix("prayer-")
                        editor.putString("prayer_uri_" + pid, uri.toString())
                        editor.putString("prayer_name_" + pid, fileName)
                        editor.putString("adhan_sel_" + pid, "prayer-custom")
                    }
                    else -> {
                        editor.putString("ringtone_uri", uri.toString())
                        editor.putString("ringtone_name", fileName)
                        editor.putString("selected_tone", "custom")
                    }
                }
                editor.apply()
                onCustomRingtoneSelected(fileName, slot)
            }
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        val queried = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx) else null
                } else null
            }
        }.getOrNull()
        if (!queried.isNullOrBlank()) return queried
        val title = runCatching { RingtoneManager.getRingtone(this, uri)?.getTitle(this) }.getOrNull()
        return title?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "Custom Ringtone"
    }

    private fun isOnWifi(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun isOnlineAny(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun checkWifiOrAskMobileData(onProceed: () -> Unit, onCancel: (() -> Unit)? = null) {
        val wifiOnly = getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
            .getBoolean("wifi_only", true)
        if (isOnWifi() || (!wifiOnly && isOnlineAny())) {
            onProceed()
        } else {
            AlertDialog.Builder(this)
                .setTitle("Wi-Fi Unavailable")
                .setMessage("Wi-Fi is not connected. Would you like to use mobile data for this one-time sync?")
                .setPositiveButton("Allow One-Time Mobile Data") { _, _ -> onProceed() }
                .setNegativeButton("Cancel") { _, _ -> onCancel?.invoke() }
                .setOnCancelListener { onCancel?.invoke() }
                .show()
        }
    }

    private fun ensureAndroidPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 301)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            if (!am.canScheduleExactAlarms()) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                        data = Uri.parse("package:" + packageName)
                    })
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!nm.canUseFullScreenIntent()) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                        data = Uri.parse("package:" + packageName)
                    })
                }
            }
        }
    }

    override fun onDestroy() {
        cancelActiveGps()
        stopCompassSensors()
        TonePreviewPlayer.stop()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (activeSection != "schedule") {
            switchSection("schedule")
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }
}
