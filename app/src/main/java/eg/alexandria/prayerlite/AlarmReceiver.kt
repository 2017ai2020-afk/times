package eg.alexandria.prayerlite

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "PrayerTimes:AlarmWake"
        )
        wakeLock.acquire(380_000L)

        val prayerName = intent.getStringExtra("prayer_name") ?: "Prayer"
        val prayerTimeStr = intent.getStringExtra("prayer_time_str") ?: ""
        val alarmMode = intent.getStringExtra("alarm_mode") ?: "pre"
        val settings = context.getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
        val leadMin = intent.getIntExtra("lead_minutes", settings.getInt("lead_minutes", 15))
        val durationMin = intent.getIntExtra("duration_minutes", settings.getInt("duration_minutes", 2))

        val alarmIntent = Intent(context, AlarmActivity::class.java).apply {
            putExtra("prayer_name", prayerName)
            putExtra("prayer_time_str", prayerTimeStr)
            putExtra("lead_minutes", leadMin)
            putExtra("alarm_mode", alarmMode)
            putExtra("duration_minutes", durationMin)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }

        val fullScreenPending = PendingIntent.getActivity(
            context,
            700,
            alarmIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "alex_prayer_alarm_high"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "Prayer Alarm (High Priority)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                setBypassDnd(true)
                setSound(null, null)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(ch)
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.Notification.Builder(context, channelId)
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(context)
        }

        val displayPrayer = if (prayerName == "Dhuhr" && AlexandriaSchedule.isFridayInSavedZone(context, System.currentTimeMillis())) {
            "Al-Jumu'ah"
        } else {
            prayerName
        }
        val notifTitle = when (alarmMode) {
            "sunrise-backup" -> "Wake Up Before Sunrise"
            "adhan" -> "$displayPrayer · Time for Prayer"
            else -> "$displayPrayer in $leadMin minutes"
        }
        val notifText = when (alarmMode) {
            "sunrise-backup" -> "Fajr pre-alarm was missed · Enter stop code before sunrise"
            "adhan" -> "Adhan is playing"
            else -> "Get ready to pray · Enter stop code to dismiss"
        }

        val notif = builder
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(notifTitle)
            .setContentText(notifText)
            .setCategory(android.app.Notification.CATEGORY_ALARM)
            .setFullScreenIntent(fullScreenPending, true)
            .setOngoing(true)
            .build()

        nm.notify(700, notif)
        runCatching { context.startActivity(alarmIntent) }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            SntpSync.clearAnchor(context)
        }
        AlarmScheduler.scheduleNext(context)
    }
}
