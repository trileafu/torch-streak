package com.torchstreak.poc.nfc

import android.content.Context
import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URL
import java.util.TimeZone
import javax.net.ssl.HttpsURLConnection

object TrustedClock {
    private const val PREF_NAME = "torch_clock_anchor"
    private const val KEY_SERVER_MS = "server_ms"
    private const val KEY_ELAPSED_MS = "elapsed_ms"
    private const val NTP_EPOCH_OFFSET_SEC = 2208988800L

    @Volatile private var anchorServerMs: Long = 0L
    @Volatile private var anchorElapsedMs: Long = 0L

    fun init(context: Context) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val savedServer = prefs.getLong(KEY_SERVER_MS, 0L)
        val savedElapsed = prefs.getLong(KEY_ELAPSED_MS, 0L)
        val nowElapsed = SystemClock.elapsedRealtime()

        // Valid hanya jika HP belum di-reboot sejak sinkronisasi terakhir
        if (savedServer > 0L && savedElapsed > 0L && nowElapsed >= savedElapsed) {
            anchorServerMs = savedServer
            anchorElapsedMs = savedElapsed
        }
    }

    /** Panggil di background thread (IO) saat app start / resume */
    fun sync(context: Context): Boolean {
        val fetchedMs = fetchSntpTime("time.google.com")
            ?: fetchSntpTime("pool.ntp.org")
            ?: fetchHttpsDateTime("https://www.google.com/generate_204")
            ?: return false

        val elapsed = SystemClock.elapsedRealtime()
        anchorServerMs = fetchedMs
        anchorElapsedMs = elapsed

        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putLong(KEY_SERVER_MS, fetchedMs)
            .putLong(KEY_ELAPSED_MS, elapsed)
            .apply()
        return true
    }

    fun isVerified(): Boolean {
        val nowElapsed = SystemClock.elapsedRealtime()
        return anchorServerMs > 0L && anchorElapsedMs > 0L && nowElapsed >= anchorElapsedMs
    }

    /** Mengembalikan (epochSec, isVerified) */
    fun nowSec(): Pair<Long, Boolean> {
        return if (isVerified()) {
            val trustedMs = anchorServerMs + (SystemClock.elapsedRealtime() - anchorElapsedMs)
            Pair(trustedMs / 1000L, true)
        } else {
            Pair(System.currentTimeMillis() / 1000L, false)
        }
    }

    /** Epoch day lokal (integer) dari timestamp detik */
    fun toLocalEpochDay(epochSec: Long): Int {
        val ms = epochSec * 1000L
        val tzOffsetMs = TimeZone.getDefault().getOffset(ms)
        return ((ms + tzOffsetMs) / 86_400_000L).toInt()
    }

    private fun fetchSntpTime(host: String): Long? {
        return try {
            DatagramSocket().use { socket ->
                socket.soTimeout = 2500
                val buf = ByteArray(48)
                buf[0] = 0x1B // LI=0, VN=3, Mode=3 (Client)

                val t0 = SystemClock.elapsedRealtime()
                val addr = InetAddress.getByName(host)
                socket.send(DatagramPacket(buf, buf.size, addr, 123))

                val resp = DatagramPacket(buf, buf.size)
                socket.receive(resp)
                val rtt = SystemClock.elapsedRealtime() - t0

                // Transmit Timestamp berada di byte 40..47
                val sec = readUint32(buf, 40)
                val frac = readUint32(buf, 44)
                if (sec == 0L) return null

                val unixMs = (sec - NTP_EPOCH_OFFSET_SEC) * 1000L + ((frac * 1000L) ushr 32)
                unixMs + (rtt / 2L)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchHttpsDateTime(urlStr: String): Long? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpsURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 2500
                readTimeout = 2500
                useCaches = false
            }
            val t0 = SystemClock.elapsedRealtime()
            conn.connect()
            val rtt = SystemClock.elapsedRealtime() - t0
            val dateMs = conn.date
            conn.disconnect()
            if (dateMs > 0L) dateMs + (rtt / 2L) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun readUint32(b: ByteArray, offset: Int): Long {
        return ((b[offset].toLong() and 0xFF) shl 24) or
            ((b[offset + 1].toLong() and 0xFF) shl 16) or
            ((b[offset + 2].toLong() and 0xFF) shl 8) or
            (b[offset + 3].toLong() and 0xFF)
    }
}
