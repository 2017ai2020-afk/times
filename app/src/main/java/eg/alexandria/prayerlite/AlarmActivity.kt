package eg.alexandria.prayerlite

import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

class AlarmActivity : Activity() {
    private var player: MediaPlayer? = null
    private var timer: CountDownTimer? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var enteredCode = ""
    private var currentAlarmMode = "pre"
    private var currentPrayerId = "Prayer"

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.parseColor("#0D5F56")

        val rawName = intent.getStringExtra("prayer_name") ?: "Prayer"
        val prayerTimeStr = intent.getStringExtra("prayer_time_str") ?: ""
        val alarmMode = intent.getStringExtra("alarm_mode") ?: "pre"
        currentAlarmMode = alarmMode
        val isTest = rawName.contains("Test", ignoreCase = true)
        val cleanPrayerId = rawName.substringBefore(" ").trim()
        currentPrayerId = cleanPrayerId
        val isFri = AlexandriaSchedule.isFridayInSavedZone(this, SntpSync.exactInternetNowMs(this))
        val prayerName = if (cleanPrayerId == "Dhuhr" && isFri) "Al-Jumu'ah" else rawName
        val prefs = getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
        val expectedCode = prefs.getString("stop_code", "1234") ?: "1234"
        val leadMin = intent.getIntExtra("lead_minutes", prefs.getInt("lead_minutes", 15))
        val rawDur = intent.getIntExtra("duration_minutes", prefs.getInt("duration_minutes", 2))
        val durationMin = if (rawDur == 4 || rawDur == 6) rawDur else 2
        val durationSec = durationMin * 60
        val ringtoneStr = prefs.getString("ringtone_uri", null)
        val selectedTone = prefs.getString("selected_tone", "medina") ?: "medina"
        val maxVolPct = prefs.getInt("max_volume", 85).coerceIn(20, 100)
        val gentleFade = prefs.getBoolean("gentle_fade_in", true)

        val uri: Uri? = if (alarmMode == "adhan") {
            val prayerSel = prefs.getString("adhan_sel_" + cleanPrayerId, "default") ?: "default"
            val prayerCustomStr = prefs.getString("prayer_uri_" + cleanPrayerId, null)
            val defaultAdhanStr = prefs.getString("default_adhan_uri", null)
            when {
                prayerSel == "prayer-custom" && !prayerCustomStr.isNullOrEmpty() -> Uri.parse(prayerCustomStr)
                prayerSel == "default" && !defaultAdhanStr.isNullOrEmpty() -> Uri.parse(defaultAdhanStr)
                prayerSel == "default" && selectedTone == "custom" && !ringtoneStr.isNullOrEmpty() -> Uri.parse(ringtoneStr)
                else -> RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            }
        } else {
            if (selectedTone == "custom" && !ringtoneStr.isNullOrEmpty()) {
                Uri.parse(ringtoneStr)
            } else {
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            }
        }

        val placeName = AlexandriaSchedule.savedPlaceName(this)

        val rootBg = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor("#0D5F56"), Color.parseColor("#083D37"))
        )

        val scrollView = ScrollView(this).apply {
            isFillViewport = true
            fitsSystemWindows = true
            background = rootBg
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }

        if (alarmMode == "adhan") {
            container.gravity = Gravity.CENTER
            val badgeSize = dp(116)
            val logoBadge = LinearLayout(this).apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(Color.argb(32, 255, 255, 255))
                    cornerRadius = dp(30).toFloat()
                    setStroke(dp(1), Color.argb(72, 255, 255, 255))
                }
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_launcher)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }, LinearLayout.LayoutParams(dp(80), dp(80)))
            }
            container.addView(logoBadge, LinearLayout.LayoutParams(badgeSize, badgeSize).apply {
                bottomMargin = dp(20)
            })

            container.addView(TextView(this).apply {
                text = prayerName
                textSize = 36f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            })
            container.addView(TextView(this).apply {
                text = if (prayerTimeStr.isNotEmpty()) "$prayerTimeStr · $placeName" else placeName
                textSize = 15f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(Color.parseColor("#FDE68A"))
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(28))
            })

            val dismissBtn = Button(this).apply {
                text = "Dismiss"
                isAllCaps = false
                textSize = 14f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(Color.parseColor("#D1FAE5"))
                setPadding(dp(24), dp(10), dp(24), dp(10))
                background = GradientDrawable().apply {
                    setColor(Color.argb(32, 255, 255, 255))
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), Color.argb(72, 255, 255, 255))
                }
                setOnClickListener { finishAlarmAndReschedule() }
            }
            container.addView(dismissBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

            scrollView.addView(container)
            setContentView(scrollView)

            val gain = maxVolPct / 100f
            startAlarmSound(uri, gain, loop = false)
            // Fallback guard so splash never stays open indefinitely if system sound loops internally
            timer = object : CountDownTimer(300_000L, 60_000L) {
                override fun onTick(msLeft: Long) {}
                override fun onFinish() = finishAlarmAndReschedule()
            }.start()
            return
        }

        // Pre-prayer Splash Logo Badge matching app splash screen
        val badgeSize = dp(82)
        val logoBadge = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.argb(32, 255, 255, 255))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.argb(72, 255, 255, 255))
            }
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_launcher)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(dp(56), dp(56)))
        }
        container.addView(logoBadge, LinearLayout.LayoutParams(badgeSize, badgeSize).apply {
            bottomMargin = dp(12)
        })

        // App Title + Subtitle ("Prayer Times" / "Get ready to pray")
        container.addView(TextView(this).apply {
            text = "Prayer Times"
            textSize = 28f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        })
        container.addView(TextView(this).apply {
            text = if (alarmMode == "sunrise-backup") "WAKE UP BEFORE SUNRISE" else "GET READY TO PRAY"
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            letterSpacing = 0.16f
            setTextColor(Color.parseColor("#FDE68A"))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(14))
        })

        // Prayer Reminder Pill / Time Info
        val detailText = when {
            isTest -> "TEST ALARM ACTIVE · $placeName"
            alarmMode == "sunrise-backup" -> "Fajr pre-alarm missed · Sunrise $prayerTimeStr · $placeName"
            prayerTimeStr.isNotEmpty() -> "$leadMin min before $prayerName ($prayerTimeStr) · $placeName"
            else -> "$leadMin min before $prayerName · $placeName"
        }
        container.addView(TextView(this).apply {
            text = detailText
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#D1FAE5"))
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.argb(26, 255, 255, 255))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.argb(48, 255, 255, 255))
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(16)
        })

        // Alarm Duration Clock Card
        val clockCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(16), dp(20), dp(18))
            background = GradientDrawable().apply {
                setColor(Color.argb(30, 255, 255, 255))
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.argb(60, 255, 255, 255))
            }
        }
        clockCard.addView(TextView(this).apply {
            text = "AUTO-STOPS IN"
            textSize = 11f
            setTypeface(Typeface.DEFAULT_BOLD)
            letterSpacing = 0.14f
            setTextColor(Color.parseColor("#A7F3D0"))
            gravity = Gravity.CENTER
        })
        val countdownLabel = TextView(this).apply {
            text = String.format(Locale.US, "%02d:%02d", durationSec / 60, durationSec % 60)
            textSize = 48f
            typeface = Typeface.MONOSPACE
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(10))
        }
        clockCard.addView(countdownLabel)

        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = durationSec
            progress = durationSec
            progressTintList = ColorStateList.valueOf(Color.parseColor("#FDE68A"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.argb(60, 255, 255, 255))
        }
        clockCard.addView(progressBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8)))

        container.addView(clockCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(18)
        })

        // Stop-code Prompt & Controls
        container.addView(TextView(this).apply {
            text = "Enter stop code to silence alarm"
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(10))
        })

        val errorLabel = TextView(this).apply {
            text = "Incorrect code — try again"
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#FECACA"))
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, dp(4), 0, dp(8))
        }

        val isNumeric = expectedCode.isNotEmpty() && expectedCode.all { it.isDigit() }
        if (isNumeric) {
            val dotViews = ArrayList<TextView>()
            val dotsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            for (i in expectedCode.indices) {
                val dotBox = TextView(this).apply {
                    text = ""
                    textSize = 22f
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextColor(Color.parseColor("#FDE68A"))
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        setColor(Color.argb(28, 255, 255, 255))
                        cornerRadius = dp(12).toFloat()
                        setStroke(dp(1), Color.argb(80, 255, 255, 255))
                    }
                }
                dotViews.add(dotBox)
                dotsRow.addView(dotBox, LinearLayout.LayoutParams(dp(44), dp(46)).apply {
                    setMargins(dp(5), 0, dp(5), 0)
                })
            }
            container.addView(dotsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            })
            container.addView(errorLabel)

            fun refreshDots() {
                for (i in dotViews.indices) {
                    val filled = i < enteredCode.length
                    dotViews[i].text = if (filled) "•" else ""
                    dotViews[i].background = GradientDrawable().apply {
                        setColor(if (filled) Color.argb(65, 253, 230, 138) else Color.argb(28, 255, 255, 255))
                        cornerRadius = dp(12).toFloat()
                        setStroke(dp(1), if (filled) Color.parseColor("#FDE68A") else Color.argb(80, 255, 255, 255))
                    }
                }
            }

            fun onDigitTap(d: String) {
                errorLabel.visibility = View.GONE
                enteredCode += d
                if (enteredCode == expectedCode) {
                    refreshDots()
                    finishAlarmAndReschedule()
                    return
                }
                if (enteredCode.length >= expectedCode.length) {
                    enteredCode = ""
                    errorLabel.visibility = View.VISIBLE
                }
                refreshDots()
            }

            val rows = listOf(
                listOf("1", "2", "3"),
                listOf("4", "5", "6"),
                listOf("7", "8", "9"),
                listOf("Clear", "0", "⌫")
            )
            val padWrap = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            for (r in rows) {
                val rowLayout = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                for (lbl in r) {
                    val keyBtn = Button(this).apply {
                        text = lbl
                        isAllCaps = false
                        textSize = if (lbl == "Clear") 14f else 21f
                        setTypeface(Typeface.DEFAULT_BOLD)
                        setTextColor(if (lbl == "Clear" || lbl == "⌫") Color.parseColor("#FDE68A") else Color.WHITE)
                        background = GradientDrawable().apply {
                            setColor(Color.argb(34, 255, 255, 255))
                            cornerRadius = dp(14).toFloat()
                            setStroke(dp(1), Color.argb(55, 255, 255, 255))
                        }
                        setOnClickListener {
                            when (lbl) {
                                "Clear" -> {
                                    enteredCode = ""
                                    errorLabel.visibility = View.GONE
                                    refreshDots()
                                }
                                "⌫" -> {
                                    if (enteredCode.isNotEmpty()) {
                                        enteredCode = enteredCode.dropLast(1)
                                    }
                                    errorLabel.visibility = View.GONE
                                    refreshDots()
                                }
                                else -> onDigitTap(lbl)
                            }
                        }
                    }
                    rowLayout.addView(keyBtn, LinearLayout.LayoutParams(0, dp(54), 1f).apply {
                        setMargins(dp(5), dp(5), dp(5), dp(5))
                    })
                }
                padWrap.addView(rowLayout)
            }
            container.addView(padWrap, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        } else {
            val codeInput = EditText(this).apply {
                hint = "Enter stop code"
                setHintTextColor(Color.argb(170, 255, 255, 255))
                setTextColor(Color.WHITE)
                textSize = 18f
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(12), dp(16), dp(12))
                background = GradientDrawable().apply {
                    setColor(Color.argb(32, 255, 255, 255))
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), Color.argb(80, 255, 255, 255))
                }
            }
            val stopBtn = Button(this).apply {
                text = "Stop Alarm"
                isAllCaps = false
                textSize = 16f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(Color.parseColor("#0D5F56"))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#FDE68A"))
                    cornerRadius = dp(14).toFloat()
                }
                setOnClickListener {
                    if (codeInput.text.toString().trim() == expectedCode) {
                        finishAlarmAndReschedule()
                    } else {
                        codeInput.text.clear()
                        errorLabel.visibility = View.VISIBLE
                    }
                }
            }
            container.addView(codeInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply {
                bottomMargin = dp(8)
            })
            container.addView(errorLabel)
            container.addView(stopBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply {
                topMargin = dp(4)
            })
        }

        scrollView.addView(container)
        setContentView(scrollView)

        val targetGain = maxVolPct / 100f
        startAlarmSound(uri, if (gentleFade) targetGain * 0.15f else targetGain, loop = true)

        timer = object : CountDownTimer(durationSec * 1000L, 1000L) {
            override fun onTick(msLeft: Long) {
                val sec = (msLeft / 1000L).toInt().coerceIn(0, durationSec)
                countdownLabel.text = String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60)
                progressBar.progress = sec
                if (gentleFade) {
                    val elapsedSec = durationSec - sec
                    val ramp = if (elapsedSec >= 12) 1f else (0.15f + 0.85f * (elapsedSec / 12f))
                    val gain = (targetGain * ramp).coerceIn(0.05f, 1f)
                    runCatching { player?.setVolume(gain, gain) }
                }
            }
            override fun onFinish() = finishAlarmAndReschedule(stoppedByUser = false)
        }.start()
    }

    private fun startAlarmSound(uri: Uri?, initialGain: Float, loop: Boolean = true) {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            .build()
            .also { audioManager?.requestAudioFocus(it) }

        val defaultUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        val primaryUri = uri ?: defaultUri
        val started = if (primaryUri != null) {
            runCatching {
                player = MediaPlayer().apply {
                    setAudioAttributes(attrs)
                    setDataSource(this@AlarmActivity, primaryUri)
                    isLooping = loop
                    if (!loop) {
                        setOnCompletionListener { runOnUiThread { finishAlarmAndReschedule(stoppedByUser = true) } }
                    }
                    prepare()
                    setVolume(initialGain, initialGain)
                    start()
                }
            }.isSuccess
        } else false

        if (!started && defaultUri != null && defaultUri != primaryUri) {
            runCatching {
                player = MediaPlayer().apply {
                    setAudioAttributes(attrs)
                    setDataSource(this@AlarmActivity, defaultUri)
                    isLooping = loop
                    if (!loop) {
                        setOnCompletionListener { runOnUiThread { finishAlarmAndReschedule(stoppedByUser = true) } }
                    }
                    prepare()
                    setVolume(initialGain, initialGain)
                    start()
                }
            }
        }
    }

    private fun finishAlarmAndReschedule(stoppedByUser: Boolean = true) {
        timer?.cancel()
        runCatching {
            player?.stop()
            player?.release()
        }
        player = null
        focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(700)
        val nowMs = SntpSync.exactInternetNowMs(this)
        if (currentAlarmMode == "pre" && currentPrayerId.equals("Fajr", ignoreCase = true)) {
            AlexandriaSchedule.setSunriseBackupArmedToday(this, nowMs, !stoppedByUser)
        } else if (currentAlarmMode == "sunrise-backup") {
            AlexandriaSchedule.setSunriseBackupArmedToday(this, nowMs, false)
        }
        AlarmScheduler.scheduleNext(this)
        finish()
    }

    override fun onDestroy() {
        timer?.cancel()
        runCatching { player?.release() }
        super.onDestroy()
    }
}
