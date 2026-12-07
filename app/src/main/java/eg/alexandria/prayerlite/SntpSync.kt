package eg.alexandria.prayerlite

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

object SntpSync {
    private const val PREFS = "alex_time_prefs"
    private const val KEY_ANCHOR_UTC = "anchor_utc_ms"
    private const val KEY_ANCHOR_ELAPSED = "anchor_elapsed_ms"
    private const val KEY_BOOT_COUNT = "anchor_boot_count"
    private const val KEY_SOURCE = "sync_source"
    private const val KEY_RTT = "sync_rtt_ms"
    private const val KEY_DRIFT = "sync_drift_ms"
    private const val KEY_SYNCED = "sync_ok"

    data class SyncInfo(
        val utcMs: Long,
        val source: String,
        val rttMs: Long,
        val driftMs: Long,
        val syncedOk: Boolean
    )

    private fun currentBootCount(context: Context): Int =
        runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)

    fun clearAnchor(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_ANCHOR_ELAPSED)
            .putBoolean(KEY_SYNCED, false)
            .apply()
    }

    fun syncNow(context: Context): Long {
        return syncNowWithInfo(context).utcMs
    }

    fun syncNowWithInfo(context: Context): SyncInfo {
        val sample = queryBestAtomicNtp() ?: queryHttpsDateSample()
        val elapsed = SystemClock.elapsedRealtime()
        val wallNow = System.currentTimeMillis()
        if (sample != null) {
            val drift = wallNow - sample.utcMs
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_ANCHOR_UTC, sample.utcMs)
                .putLong(KEY_ANCHOR_ELAPSED, elapsed)
                .putInt(KEY_BOOT_COUNT, currentBootCount(context))
                .putString(KEY_SOURCE, sample.source)
                .putLong(KEY_RTT, sample.rttMs)
                .putLong(KEY_DRIFT, drift)
                .putBoolean(KEY_SYNCED, true)
                .apply()
            return SyncInfo(sample.utcMs, sample.source, sample.rttMs, drift, true)
        }
        return SyncInfo(exactInternetNowMs(context), "Device clock (offline)", 0L, 0L, false)
    }

    fun needsWeeklySync(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val anchorUtc = prefs.getLong(KEY_ANCHOR_UTC, 0L)
        val anchorElapsed = prefs.getLong(KEY_ANCHOR_ELAPSED, -1L)
        val savedBoot = prefs.getInt(KEY_BOOT_COUNT, -1)
        val nowBoot = currentBootCount(context)
        val ok = prefs.getBoolean(KEY_SYNCED, false) &&
            anchorUtc > 0L &&
            anchorElapsed >= 0L &&
            (savedBoot == -1 || nowBoot == savedBoot)
        if (!ok) return true
        val delta = SystemClock.elapsedRealtime() - anchorElapsed
        return delta < 0L || delta >= 7L * 24L * 3600_000L
    }

    fun currentSyncInfo(context: Context): SyncInfo {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val anchorUtc = prefs.getLong(KEY_ANCHOR_UTC, 0L)
        val anchorElapsed = prefs.getLong(KEY_ANCHOR_ELAPSED, -1L)
        val savedBoot = prefs.getInt(KEY_BOOT_COUNT, -1)
        val nowBoot = currentBootCount(context)
        val ok = prefs.getBoolean(KEY_SYNCED, false) &&
            anchorUtc > 0L &&
            anchorElapsed >= 0L &&
            (savedBoot == -1 || nowBoot == savedBoot)
        val nowMs = exactInternetNowMs(context)
        val source = if (ok) {
            prefs.getString(KEY_SOURCE, "Atomic NTP") ?: "Atomic NTP"
        } else {
            "Device clock"
        }
        val rtt = if (ok) prefs.getLong(KEY_RTT, 0L) else 0L
        val drift = if (ok) prefs.getLong(KEY_DRIFT, 0L) else 0L
        return SyncInfo(nowMs, source, rtt, drift, ok)
    }

    fun exactInternetNowMs(context: Context): Long {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val anchorUtc = prefs.getLong(KEY_ANCHOR_UTC, 0L)
        val anchorElapsed = prefs.getLong(KEY_ANCHOR_ELAPSED, -1L)
        val savedBoot = prefs.getInt(KEY_BOOT_COUNT, -1)
        val nowBoot = currentBootCount(context)
        if (anchorUtc == 0L || anchorElapsed < 0L || (savedBoot != -1 && nowBoot != savedBoot)) {
            return System.currentTimeMillis()
        }
        val delta = SystemClock.elapsedRealtime() - anchorElapsed
        return if (delta >= 0L) anchorUtc + delta else System.currentTimeMillis()
    }

    private data class NtpSample(val utcMs: Long, val stratum: Int, val rttMs: Long, val source: String)

    private fun queryBestAtomicNtp(): NtpSample? {
        val hosts = listOf("time.nist.gov", "time.cloudflare.com", "time.google.com")
        val samples = hosts.mapNotNull { queryNtpHost(it) }
        if (samples.isEmpty()) return null
        return samples.sortedWith(
            compareBy<NtpSample> { if (it.stratum == 1 && it.rttMs < 350L) 0 else 1 }
                .thenBy { it.rttMs }
        ).first()
    }

    private fun queryNtpHost(host: String): NtpSample? = runCatching<NtpSample?> {
        val buf = ByteArray(48)
        buf[0] = 0x23
        DatagramSocket().use { socket ->
            socket.soTimeout = 2000
            val address = InetAddress.getByName(host)
            val t1Elapsed = SystemClock.elapsedRealtime()
            val t1Wall = System.currentTimeMillis()
            socket.send(DatagramPacket(buf, buf.size, address, 123))
            socket.receive(DatagramPacket(buf, buf.size))
            val rtt = SystemClock.elapsedRealtime() - t1Elapsed
            val stratum = buf[1].toInt() and 0xFF
            if (stratum in 1..15) {
                val t2 = readNtpMs(buf, 32)
                val t3 = readNtpMs(buf, 40)
                val t4Wall = t1Wall + rtt
                val offset = ((t2 - t1Wall) + (t3 - t4Wall)) / 2L
                val label = if (stratum == 1) {
                    "NIST Atomic Clock (Stratum 1 · " + host + ")"
                } else {
                    "NTP Atomic Clock (Stratum " + stratum + " · " + host + ")"
                }
                NtpSample(t4Wall + offset, stratum, rtt, label)
            } else {
                null
            }
        }
    }.getOrNull()

    private fun readNtpMs(buf: ByteArray, offset: Int): Long {
        val sec = read32(buf, offset) - 2208988800L
        val frac = read32(buf, offset + 4)
        return sec * 1000L + (frac * 1000L) / 0x100000000L
    }

    private fun queryHttpsDateSample(): NtpSample? {
        val urls = listOf(
            "https://www.google.com/generate_204",
            "https://1.1.1.1/cdn-cgi/trace"
        )
        for (urlStr in urls) {
            val sample = runCatching {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 2800
                    readTimeout = 2800
                }
                val t0 = SystemClock.elapsedRealtime()
                conn.connect()
                val rtt = SystemClock.elapsedRealtime() - t0
                val date = conn.date
                conn.disconnect()
                if (date > 0L) NtpSample(date + rtt / 2L, 2, rtt, "HTTPS Internet Clock") else null
            }.getOrNull()
            if (sample != null) return sample
        }
        return null
    }

    private fun read32(b: ByteArray, offset: Int): Long {
        return ((b[offset].toLong() and 0xFF) shl 24) or
            ((b[offset + 1].toLong() and 0xFF) shl 16) or
            ((b[offset + 2].toLong() and 0xFF) shl 8) or
            (b[offset + 3].toLong() and 0xFF)
    }
}
