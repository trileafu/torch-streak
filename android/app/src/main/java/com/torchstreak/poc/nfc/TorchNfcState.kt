package com.torchstreak.poc.nfc

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object TorchNfcState {
    @Volatile var isAppForeground: Boolean = false
    @Volatile var myUserId: String = ""
    @Volatile var myDisplayName: String = "Anon"

    val isTransceiving = AtomicBoolean(false)
    private val hceBusyUntilMs = AtomicLong(0L)
    private val lastSparkByPeer = ConcurrentHashMap<String, Long>()

    @Volatile var onSparkEvent: ((result: ReconcileResult, role: String) -> Unit)? = null

    fun markHceBusy(durationMs: Long = 2000L) {
        hceBusyUntilMs.set(System.currentTimeMillis() + durationMs)
    }

    fun clearHceBusy() {
        hceBusyUntilMs.set(0L)
    }

    fun isSessionBusy(): Boolean {
        return isTransceiving.get() || System.currentTimeMillis() < hceBusyUntilMs.get()
    }

    fun claimSparkSlot(peerId: String, cooldownMs: Long = 5000L): Boolean {
        val now = System.currentTimeMillis()
        val prev = lastSparkByPeer[peerId] ?: 0L
        if (now - prev < cooldownMs) return false
        lastSparkByPeer[peerId] = now
        return true
    }

    /** Potong string berdasarkan byte UTF-8 agar emoji tidak membuat APDU overflow */
    fun truncateUtf8(input: String, maxBytes: Int = 16): String {
        val trimmed = input.trim().ifEmpty { "Anon" }
        val sb = StringBuilder()
        var byteCount = 0
        for (ch in trimmed) {
            val chBytes = ch.toString().toByteArray(Charsets.UTF_8).size
            if (byteCount + chBytes > maxBytes) break
            sb.append(ch)
            byteCount += chBytes
        }
        return sb.toString().ifEmpty { "Anon" }
    }
}
