package eg.alexandria.prayerlite

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

object AlarmScheduler {
    private const val REQ_CODE = 515

    fun scheduleNext(context: Context) {
        val internetNowMs = SntpSync.exactInternetNowMs(context)
        AlexandriaSchedule.ensureDefaultSchedule(context, internetNowMs)
        val settings = context.getSharedPreferences("alex_settings", Context.MODE_PRIVATE)
        val leadMin = settings.getInt("lead_minutes", 15).coerceIn(5, 60)
        val durationMin = settings.getInt("duration_minutes", 2).let { if (it == 4 || it == 6) it else 2 }

        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val fireIntent = Intent(context, AlarmReceiver::class.java)
        val existingPending = PendingIntent.getBroadcast(
            context,
            REQ_CODE,
            fireIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )

        val target = AlexandriaSchedule.nextAlarmTarget(context, internetNowMs, leadMin)
        if (target == null) {
            if (existingPending != null) am.cancel(existingPending)
            return
        }

        val delayMs = (target.alarmUtcMs - internetNowMs).coerceAtLeast(1000L)
        val triggerWallMs = System.currentTimeMillis() + delayMs

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
            return
        }

        fireIntent.putExtra("prayer_name", target.id)
        fireIntent.putExtra("prayer_time_str", target.prayerTimeStr)
        fireIntent.putExtra("lead_minutes", leadMin)
        fireIntent.putExtra("alarm_mode", target.mode)
        fireIntent.putExtra("duration_minutes", durationMin)

        val firePending = PendingIntent.getBroadcast(
            context,
            REQ_CODE,
            fireIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val showPending = PendingIntent.getActivity(
            context,
            REQ_CODE + 1,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val info = AlarmManager.AlarmClockInfo(triggerWallMs, showPending)
        am.setAlarmClock(info, firePending)
    }
}
