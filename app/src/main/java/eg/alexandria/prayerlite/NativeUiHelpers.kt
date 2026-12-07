package eg.alexandria.prayerlite

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

data class AppPalette(
    val dark: Boolean,
    val bg: Int,
    val card: Int,
    val cardAlt: Int,
    val border: Int,
    val text: Int,
    val subText: Int,
    val mutedText: Int,
    val teal: Int,
    val tealSoft: Int,
    val tealBorder: Int,
    val tealText: Int,
    val goldBg: Int,
    val goldBorder: Int,
    val goldText: Int,
    val dangerBg: Int,
    val dangerText: Int,
    val navBg: Int
)

fun appPalette(dark: Boolean): AppPalette = if (dark) {
    AppPalette(
        dark = true,
        bg = Color.parseColor("#0B111E"),
        card = Color.parseColor("#111A2B"),
        cardAlt = Color.parseColor("#172338"),
        border = Color.parseColor("#24334C"),
        text = Color.parseColor("#F1F5F9"),
        subText = Color.parseColor("#CBD5E1"),
        mutedText = Color.parseColor("#94A3B8"),
        teal = Color.parseColor("#14B8A6"),
        tealSoft = Color.parseColor("#113438"),
        tealBorder = Color.parseColor("#115E59"),
        tealText = Color.parseColor("#5EEAD4"),
        goldBg = Color.parseColor("#33230C"),
        goldBorder = Color.parseColor("#92400E"),
        goldText = Color.parseColor("#FDE68A"),
        dangerBg = Color.parseColor("#3B141A"),
        dangerText = Color.parseColor("#FCA5A5"),
        navBg = Color.parseColor("#111A2B")
    )
} else {
    AppPalette(
        dark = false,
        bg = Color.parseColor("#F4F6F9"),
        card = Color.parseColor("#FFFFFF"),
        cardAlt = Color.parseColor("#F8FAFC"),
        border = Color.parseColor("#E2E8F0"),
        text = Color.parseColor("#0F172A"),
        subText = Color.parseColor("#334155"),
        mutedText = Color.parseColor("#64748B"),
        teal = Color.parseColor("#0D5F56"),
        tealSoft = Color.parseColor("#EEF7F5"),
        tealBorder = Color.parseColor("#BFE3DC"),
        tealText = Color.parseColor("#0D5F56"),
        goldBg = Color.parseColor("#FEF3C7"),
        goldBorder = Color.parseColor("#F59E0B"),
        goldText = Color.parseColor("#92400E"),
        dangerBg = Color.parseColor("#FEF2F2"),
        dangerText = Color.parseColor("#B91C1C"),
        navBg = Color.parseColor("#FFFFFF")
    )
}

fun dp(ctx: Context, v: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

fun roundBox(
    ctx: Context,
    fill: Int,
    radiusDp: Int = 16,
    strokeColor: Int = 0,
    strokeWidthDp: Int = 1
): GradientDrawable = GradientDrawable().apply {
    setColor(fill)
    cornerRadius = dp(ctx, radiusDp).toFloat()
    if (strokeColor != 0 && strokeWidthDp > 0) {
        setStroke(dp(ctx, strokeWidthDp), strokeColor)
    }
}

fun makeLabel(
    ctx: Context,
    textStr: String,
    sp: Float = 14f,
    color: Int,
    bold: Boolean = false,
    mono: Boolean = false
): TextView = TextView(ctx).apply {
    text = textStr
    textSize = sp
    setTextColor(color)
    typeface = when {
        mono && bold -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        mono -> Typeface.MONOSPACE
        bold -> Typeface.DEFAULT_BOLD
        else -> Typeface.DEFAULT
    }
}

class CountdownRingView(context: Context) : View(context) {
    private var progressRatio = 0.35f
    private var darkMode = false

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val oval = RectF()

    fun updateState(ratio: Float, dark: Boolean) {
        progressRatio = ratio.coerceIn(0.03f, 1f)
        darkMode = dark
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val stroke = width * 0.11f
        val pad = stroke / 2f + 2f
        oval.set(pad, pad, width - pad, height - pad)
        trackPaint.strokeWidth = stroke
        arcPaint.strokeWidth = stroke
        trackPaint.color = if (darkMode) Color.parseColor("#24334C") else Color.parseColor("#E2E8F0")
        arcPaint.color = if (darkMode) Color.parseColor("#14B8A6") else Color.parseColor("#0D5F56")
        canvas.drawArc(oval, 0f, 360f, false, trackPaint)
        canvas.drawArc(oval, -90f, 360f * progressRatio, false, arcPaint)
    }
}

class QiblaCompassView(context: Context) : View(context) {
    private var qiblaDeg: Float? = null
    private var headingDeg: Float = 0f
    private var darkMode = false

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val needlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val haloOval = RectF()

    fun updateCompass(qDeg: Float?, hDeg: Float, dark: Boolean) {
        qiblaDeg = qDeg
        headingDeg = hDeg
        darkMode = dark
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        val radius = size * 0.42f

        val aligned = qiblaDeg?.let { q ->
            val diff = ((q - headingDeg + 540f) % 360f) - 180f
            abs(diff) <= 5f
        } ?: false

        // Outer dial circle
        fillPaint.color = if (aligned) {
            Color.parseColor(if (darkMode) "#103B34" else "#ECFDF5")
        } else {
            Color.parseColor(if (darkMode) "#111A2B" else "#FFFFFF")
        }
        canvas.drawCircle(cx, cy, radius, fillPaint)

        ringPaint.strokeWidth = dp(context, if (aligned) 3 else 2).toFloat()
        ringPaint.color = if (aligned) Color.parseColor("#10B981") else Color.parseColor(if (darkMode) "#24334C" else "#CBD5E1")
        canvas.drawCircle(cx, cy, radius, ringPaint)

        // Top phone lubber triangle
        val triSize = dp(context, 9).toFloat()
        val lubberPath = android.graphics.Path().apply {
            moveTo(cx, cy - radius - dp(context, 4))
            lineTo(cx - triSize, cy - radius - dp(context, 16))
            lineTo(cx + triSize, cy - radius - dp(context, 16))
            close()
        }
        fillPaint.color = if (aligned) Color.parseColor("#10B981") else Color.parseColor(if (darkMode) "#14B8A6" else "#0D5F56")
        canvas.drawPath(lubberPath, fillPaint)

        // Rotated compass rose (-headingDeg)
        canvas.save()
        canvas.rotate(-headingDeg, cx, cy)

        for (deg in 0 until 360 step 15) {
            val isMajor = deg % 30 == 0
            val isNorth = deg == 0
            val rad = Math.toRadians((deg - 90).toDouble())
            val outer = radius - dp(context, 6)
            val inner = outer - dp(context, if (isMajor) 12 else 6)
            tickPaint.strokeWidth = dp(context, if (isNorth) 3 else if (isMajor) 2 else 1).toFloat()
            tickPaint.color = when {
                isNorth -> Color.parseColor("#EF4444")
                isMajor -> Color.parseColor(if (darkMode) "#94A3B8" else "#475569")
                else -> Color.parseColor(if (darkMode) "#334155" else "#CBD5E1")
            }
            canvas.drawLine(
                (cx + cos(rad) * inner).toFloat(),
                (cy + sin(rad) * inner).toFloat(),
                (cx + cos(rad) * outer).toFloat(),
                (cy + sin(rad) * outer).toFloat(),
                tickPaint
            )
        }

        labelPaint.textSize = size * 0.068f
        val textRing = radius - dp(context, 28)
        val dirs = listOf(0 to "N", 90 to "E", 180 to "S", 270 to "W")
        for ((deg, lbl) in dirs) {
            val rad = Math.toRadians((deg - 90).toDouble())
            labelPaint.color = if (lbl == "N") Color.parseColor("#EF4444") else Color.parseColor(if (darkMode) "#CBD5E1" else "#334155")
            val tx = (cx + cos(rad) * textRing).toFloat()
            val ty = (cy + sin(rad) * textRing).toFloat() + labelPaint.textSize * 0.35f
            canvas.drawText(lbl, tx, ty, labelPaint)
        }

        // Qibla needle when locked
        qiblaDeg?.let { qDeg ->
            canvas.save()
            canvas.rotate(qDeg, cx, cy)

            haloOval.set(cx - radius * 0.86f, cy - radius * 0.86f, cx + radius * 0.86f, cy + radius * 0.86f)
            ringPaint.strokeWidth = dp(context, 4).toFloat()
            ringPaint.color = if (aligned) Color.parseColor("#10B981") else Color.parseColor("#F59E0B")
            canvas.drawArc(haloOval, -108f, 36f, false, ringPaint)

            needlePaint.strokeWidth = dp(context, 4).toFloat()
            needlePaint.color = if (aligned) Color.parseColor("#10B981") else Color.parseColor("#D97706")
            canvas.drawLine(cx, cy + dp(context, 14), cx, cy - radius + dp(context, 22), needlePaint)

            val tipPath = android.graphics.Path().apply {
                moveTo(cx, cy - radius + dp(context, 12))
                lineTo(cx - dp(context, 10), cy - radius + dp(context, 30))
                lineTo(cx + dp(context, 10), cy - radius + dp(context, 30))
                close()
            }
            fillPaint.color = if (aligned) Color.parseColor("#10B981") else Color.parseColor("#D97706")
            canvas.drawPath(tipPath, fillPaint)

            // Small Kaaba square badge near tip
            val kaabaR = dp(context, 10).toFloat()
            val ky = cy - radius * 0.56f
            fillPaint.color = Color.parseColor("#111827")
            canvas.drawRoundRect(cx - kaabaR, ky - kaabaR, cx + kaabaR, ky + kaabaR, 4f, 4f, fillPaint)
            ringPaint.strokeWidth = dp(context, 2).toFloat()
            ringPaint.color = Color.parseColor("#FBBF24")
            canvas.drawLine(cx - kaabaR + 2f, ky - kaabaR * 0.35f, cx + kaabaR - 2f, ky - kaabaR * 0.35f, ringPaint)

            canvas.restore()
        }

        canvas.restore()

        // Center dot
        fillPaint.color = if (aligned) Color.parseColor("#10B981") else Color.parseColor(if (darkMode) "#14B8A6" else "#0D5F56")
        canvas.drawCircle(cx, cy, dp(context, 6).toFloat(), fillPaint)
    }
}

object TonePreviewPlayer {
    private var mediaPlayer: MediaPlayer? = null
    @Volatile
    private var synthTrack: AudioTrack? = null

    fun playSlotOrPreset(
        context: Context,
        slotKey: String,
        presetTone: String,
        maxVolPct: Int,
        onEnded: () -> Unit
    ) {
        stop()
        val prefs = context.getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
        val uriStr = when {
            slotKey == "default-adhan" -> prefs.getString("default_adhan_uri", null)
            slotKey.startsWith("prayer-") -> {
                val pid = slotKey.removePrefix("prayer-")
                val sel = prefs.getString("adhan_sel_" + pid, "default") ?: "default"
                if (sel == "prayer-custom") {
                    prefs.getString("prayer_uri_" + pid, null)
                } else {
                    prefs.getString("default_adhan_uri", null) ?: prefs.getString("ringtone_uri", null)
                }
            }
            presetTone == "custom" -> prefs.getString("ringtone_uri", null)
            else -> null
        }

        val gain = (maxVolPct.coerceIn(20, 100) / 100f)

        if (!uriStr.isNullOrEmpty()) {
            val started = runCatching {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                mediaPlayer = MediaPlayer().apply {
                    setAudioAttributes(attrs)
                    setDataSource(context, Uri.parse(uriStr))
                    prepare()
                    setVolume(gain, gain)
                    setOnCompletionListener { onEnded() }
                    start()
                }
            }.isSuccess
            if (started) return
        }

        playSynthesizedChime(presetTone, gain * 0.55f, onEnded)
    }

    private fun playSynthesizedChime(presetTone: String, gain: Float, onEnded: () -> Unit) {
        thread(start = true) {
            val sampleRate = 22050
            val notes = when (presetTone) {
                "bell" -> listOf(
                    Triple(880.0, 0.0, 0.16),
                    Triple(880.0, 0.22, 0.16),
                    Triple(880.0, 0.44, 0.16),
                    Triple(1046.5, 0.70, 0.35)
                )
                "ascending" -> listOf(
                    Triple(440.0, 0.0, 0.45),
                    Triple(554.37, 0.32, 0.45),
                    Triple(659.25, 0.64, 0.72)
                )
                else -> listOf(
                    Triple(523.25, 0.0, 0.65),
                    Triple(659.25, 0.22, 0.65),
                    Triple(783.99, 0.44, 0.85)
                )
            }
            val totalSec = 1.45
            val totalSamples = (sampleRate * totalSec).toInt()
            val pcm = ShortArray(totalSamples)

            for ((freq, startSec, durSec) in notes) {
                val startIdx = (startSec * sampleRate).toInt().coerceIn(0, totalSamples - 1)
                val lenSamples = (durSec * sampleRate).toInt()
                for (i in 0 until lenSamples) {
                    val idx = startIdx + i
                    if (idx >= totalSamples) break
                    val t = i.toDouble() / sampleRate
                    val env = if (t < 0.03) (t / 0.03) else exp(-(t - 0.03) * 3.8)
                    val wave = sin(2.0 * PI * freq * t) * 0.8 + sin(2.0 * PI * (freq * 2.0) * t) * 0.2
                    val v = (pcm[idx].toDouble() + wave * env * gain * 22000.0)
                        .coerceIn(-32767.0, 32767.0)
                    pcm[idx] = v.roundToInt().toShort()
                }
            }

            runCatching {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
                val track = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                synthTrack = track
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep((totalSec * 1000).toLong())
                runCatching { track.stop(); track.release() }
                if (synthTrack === track) synthTrack = null
            }
            onEnded()
        }
    }

    fun stop() {
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
        val t = synthTrack
        synthTrack = null
        if (t != null) {
            runCatching { t.stop(); t.release() }
        }
    }
}
