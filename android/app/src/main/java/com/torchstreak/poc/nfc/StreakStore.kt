package com.torchstreak.poc.nfc

import android.content.Context
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max

data class StreakRecord(
    val peerId: String,
    val peerName: String,
    val count: Int,
    val lastDay: Int
)

data class ReconcileResult(
    val record: StreakRecord,
    val status: String, // "new", "continued", "already_sparked_today", "restarted"
    val timeVerified: Boolean
)

object StreakStore {
    private const val PREF_NAME = "torch_streaks_v1"

    fun getRecord(context: Context, peerId: String): StreakRecord? {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(peerId, null) ?: return null
        return try {
            val j = JSONObject(raw)
            StreakRecord(
                peerId = peerId,
                peerName = j.optString("n", "Friend"),
                count = j.optInt("c", 0),
                lastDay = j.optInt("d", 0)
            )
        } catch (_: Exception) {
            null
        }
    }

    fun getAll(context: Context): List<StreakRecord> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.all.mapNotNull { (peerId, _) -> getRecord(context, peerId) }
    }

    /**
     * Memilih waktu yang disepakati kedua HP.
     * Return null jika keduanya terverifikasi tapi waktunya meleset jauh (indikasi aneh).
     */
    fun resolveAgreedTime(
        mySec: Long, myVerified: Boolean,
        peerSec: Long, peerVerified: Boolean
    ): Pair<Long, Boolean>? {
        return when {package com.torchstreak.poc.nfc

import android.content.Context
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max

data class StreakRecord(
    val peerId: String,
    val peerName: String,
    val count: Int,
    val lastDay: Int,
    val peerSig: String
)

data class ReconcileResult(
    val record: StreakRecord,
    val status: String, // "new", "continued", "already_sparked_today", "restarted"
    val timeVerified: Boolean,
    val peerReceiptValid: Boolean
)

object StreakStore {
    private const val PREF_NAME = "torch_streaks_v2"

    fun getRecord(context: Context, peerId: String): StreakRecord? {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(peerId, null) ?: return null
        return try {
            val j = JSONObject(raw)
            StreakRecord(
                peerId = peerId,
                peerName = j.optString("n", "Friend"),
                count = j.optInt("c", 0),
                lastDay = j.optInt("d", 0),
                peerSig = j.optString("s", "")
            )
        } catch (_: Exception) {
            null
        }
    }

    fun getAll(context: Context): List<StreakRecord> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.all.keys
            .mapNotNull { getRecord(context, it) }
            .sortedByDescending { it.count }
    }

    /**
     * Memilih waktu yang disepakati kedua HP.
     * Return null jika selisih jam terlalu jauh (potensi manipulasi jam).
     */
    fun resolveAgreedTime(
        mySec: Long, myVerified: Boolean,
        peerSec: Long, peerVerified: Boolean
    ): Pair<Long, Boolean>? {
        return when {
            myVerified && peerVerified -> {
                if (abs(mySec - peerSec) > 120L) null else Pair((mySec + peerSec) / 2L, true)
            }
            myVerified -> Pair(mySec, true)
            peerVerified -> Pair(peerSec, true)
            else -> {
                if (abs(mySec - peerSec) > 300L) null else Pair((mySec + peerSec) / 2L, false)
            }
        }
    }

    /**
     * Menghitung hasil rekonsiliasi secara deterministik TANPA menyimpan dulu.
     * Klaim lawan (peerClaimCount, peerClaimDay) hanya diakui jika peerClaimSig
     * lolos verifikasi menggunakan Public Key milik HP ini sendiri.
     */
    fun computeCandidate(
        context: Context,
        myUserId: String,
        peerId: String,
        peerName: String,
        peerClaimCount: Int,
        peerClaimDay: Int,
        peerClaimSig: String,
        agreedEpochSec: Long,
        timeVerified: Boolean
    ): ReconcileResult {
        val today = TrustedClock.toLocalEpochDay(agreedEpochSec)
        val local = getRecord(context, peerId)
        val localCount = local?.count ?: 0
        val localDay = local?.lastDay ?: 0

        val isPeerReceiptAuthentic = TorchKeystore.verifyMyOwnReceipt(
            myUserId, peerId, peerClaimCount, peerClaimDay, peerClaimSig
        )

        val trustedPeerCount = if (isPeerReceiptAuthentic) peerClaimCount else 0
        val trustedPeerDay = if (isPeerReceiptAuthentic) peerClaimDay else 0

        val validLocalDay = if (localDay in 1..today) localDay else 0
        val validPeerDay = if (trustedPeerDay in 1..today) trustedPeerDay else 0

        val bestDay: Int
        val bestCount: Int
        when {
            validLocalDay > validPeerDay -> {
                bestDay = validLocalDay; bestCount = localCount
            }
            validPeerDay > validLocalDay -> {
                bestDay = validPeerDay; bestCount = trustedPeerCount
            }
            else -> {
                bestDay = validLocalDay; bestCount = max(localCount, trustedPeerCount)
            }
        }

        val (newCount, status) = when {
            bestDay == today && bestCount > 0 -> Pair(bestCount, "already_sparked_today")
            bestDay == today - 1 && bestCount > 0 -> Pair(bestCount + 1, "continued")
            bestCount == 0 -> Pair(1, "new")
            else -> Pair(1, "restarted")
        }

        val candidateRecord = StreakRecord(
            peerId = peerId,
            peerName = peerName,
            count = newCount,
            lastDay = today,
            peerSig = "" // Diisi setelah menerima tanda tangan baru dari lawan
        )

        return ReconcileResult(
            record = candidateRecord,
            status = status,
            timeVerified = timeVerified,
            peerReceiptValid = isPeerReceiptAuthentic
        )
    }

    fun saveCommitted(context: Context, record: StreakRecord) {
        val json = JSONObject().apply {
            put("n", record.peerName)
            put("c", record.count)
            put("d", record.lastDay)
            put("s", record.peerSig)
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(record.peerId, json.toString())
            .apply()
    }
}
