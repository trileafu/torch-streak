package com.torchstreak.poc.nfc

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import org.json.JSONObject
import java.security.SecureRandom

class TorchHceService : HostApduService() {

    companion object {
        val AID_BYTES = byteArrayOf(
            0xF0.toByte(), 0x54, 0x4F, 0x52, 0x43, 0x48, 0x01 // F0 + "TORCH" + 01
        )
        val SW_OK = byteArrayOf(0x90.toByte(), 0x00)
        val SW_APP_NOT_OPEN = byteArrayOf(0x69, 0x85.toByte())
        val SW_CLOCK_MISMATCH = byteArrayOf(0x69, 0x82.toByte())
        val SW_ERR = byteArrayOf(0x6F, 0x00)

        const val CLA_CUSTOM = 0x80.toByte()
        const val INS_HELLO = 0x01.toByte()
        const val INS_VERIFY = 0x02.toByte()
        const val INS_COMMIT = 0x03.toByte()
    }

    private enum class Step { AWAIT_VERIFY, AWAIT_COMMIT }

    private data class PendingSession(
        var step: Step,
        val peerId: String,
        val peerName: String,
        val peerSec: Long,
        val peerVerified: Boolean,
        val mySec: Long,
        val myVerified: Boolean,
        val myNonce: String,
        var candidate: ReconcileResult? = null
    )

    private var pending: PendingSession? = null
    private val rng = SecureRandom()

    override fun onCreate() {
        super.onCreate()
        TrustedClock.init(applicationContext)
    }

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        if (commandApdu == null || commandApdu.size < 4) return SW_ERR

        // Wajib kedua HP membuka aplikasi di layar
        if (!TorchNfcState.isAppForeground || TorchNfcState.myUserId.isBlank()) {
            return SW_APP_NOT_OPEN
        }

        // Fase 1: SELECT AID
        if (isSelectAid(commandApdu)) {
            TorchNfcState.markHceBusy(2500L)
            pending = null
            return SW_OK
        }

        if (commandApdu[0] != CLA_CUSTOM || commandApdu.size < 5) {
            return SW_ERR
        }

        val ins = commandApdu[1]
        val lc = commandApdu[4].toInt() and 0xFF
        if (commandApdu.size < 5 + lc) return SW_ERR
        val data = commandApdu.copyOfRange(5, 5 + lc)

        return when (ins) {
            INS_HELLO -> handleHello(data)
            INS_VERIFY -> handleVerify(data)
            INS_COMMIT -> handleCommit(data)
            else -> SW_ERR
        }
    }

    /** Fase 2: Terima profil Reader, balas profil HCE + kuitansi lama milik Reader */
    private fun handleHello(data: ByteArray): ByteArray {
        return try {
            TorchNfcState.markHceBusy(2500L)
            val req = JSONObject(String(data, Charsets.UTF_8))
            val peerId = req.getString("i")
            val peerName = TorchNfcState.truncateUtf8(req.optString("n", "Friend"), 16)
            val peerSec = req.getLong("t")
            val peerVerified = req.optInt("v", 0) == 1
            val peerNonce = req.getString("r")

            if (peerId.isBlank() || peerId == TorchNfcState.myUserId) return SW_ERR

            val (mySec, myVerified) = TrustedClock.nowSec()
            val myNonce = randomHex(4)
            val local = StreakStore.getRecord(applicationContext, peerId)

            pending = PendingSession(
                step = Step.AWAIT_VERIFY,
                peerId = peerId,
                peerName = peerName,
                peerSec = peerSec,
                peerVerified = peerVerified,
                mySec = mySec,
                myVerified = myVerified,
                myNonce = myNonce
            )

            val reply = JSONObject().apply {
                put("i", TorchNfcState.myUserId)
                put("n", TorchNfcState.truncateUtf8(TorchNfcState.myDisplayName, 16))
                put("t", mySec)
                put("v", if (myVerified) 1 else 0)
                put("r", myNonce)
                put("e", peerNonce)
                put("c", local?.count ?: 0)
                put("d", local?.lastDay ?: 0)
                if (!local?.peerSig.isNullOrBlank()) {
                    put("s", local!!.peerSig)
                }
            }.toString().toByteArray(Charsets.UTF_8)

            reply + SW_OK
        } catch (_: Exception) {
            pending = null
            SW_ERR
        }
    }

    /** Fase 3: Verifikasi kuitansi lama dari Reader, hitung konsensus, tanda tangani kuitansi baru */
    private fun handleVerify(data: ByteArray): ByteArray {
        return try {
            val session = pending ?: return SW_ERR
            if (session.step != Step.AWAIT_VERIFY) return SW_ERR
            TorchNfcState.markHceBusy(2500L)

            val req = JSONObject(String(data, Charsets.UTF_8))
            if (req.optString("e") != session.myNonce) return SW_ERR

            val readerClaimCount = req.optInt("c", 0)
            val readerClaimDay = req.optInt("d", 0)
            val readerClaimSig = req.optString("s", "")

            val agreedTime = StreakStore.resolveAgreedTime(
                session.mySec, session.myVerified,
                session.peerSec, session.peerVerified
            ) ?: run {
                pending = null
                return SW_CLOCK_MISMATCH
            }

            val candidate = StreakStore.computeCandidate(
                context = applicationContext,
                myUserId = TorchNfcState.myUserId,
                peerId = session.peerId,
                peerName = session.peerName,
                peerClaimCount = readerClaimCount,
                peerClaimDay = readerClaimDay,
                peerClaimSig = readerClaimSig,
                agreedEpochSec = agreedTime.first,
                timeVerified = agreedTime.second
            )

            val newSigH = TorchKeystore.signReceipt(
                TorchNfcState.myUserId,
                session.peerId,
                candidate.record.count,
                candidate.record.lastDay
            )

            session.candidate = candidate
            session.step = Step.AWAIT_COMMIT

            val reply = JSONObject().apply {
                put("c", candidate.record.count)
                put("d", candidate.record.lastDay)
                put("ns", newSigH)
            }.toString().toByteArray(Charsets.UTF_8)

            reply + SW_OK
        } catch (_: Exception) {
            pending = null
            SW_ERR
        }
    }

    /** Fase 4: Terima tanda tangan baru dari Reader, simpan ke storage, dan kirim event ke UI */
    private fun handleCommit(data: ByteArray): ByteArray {
        return try {
            val session = pending ?: return SW_ERR
            if (session.step != Step.AWAIT_COMMIT) return SW_ERR
            val candidate = session.candidate ?: return SW_ERR

            val req = JSONObject(String(data, Charsets.UTF_8))
            if (req.optString("e") != session.myNonce) return SW_ERR
            val readerNewSig = req.optString("ns", "")
            if (readerNewSig.isBlank()) return SW_ERR

            val committedRecord = candidate.record.copy(peerSig = readerNewSig)
            StreakStore.saveCommitted(applicationContext, committedRecord)

            val finalResult = candidate.copy(record = committedRecord)
            pending = null
            TorchNfcState.clearHceBusy()

            if (TorchNfcState.claimSparkSlot(session.peerId)) {
                TorchNfcState.onSparkEvent?.invoke(finalResult, "HCE")
            }
            SW_OK
        } catch (_: Exception) {
            pending = null
            SW_ERR
        }
    }

    override fun onDeactivated(reason: Int) {
        pending = null
        TorchNfcState.clearHceBusy()
    }

    private fun isSelectAid(apdu: ByteArray): Boolean {
        if (apdu.size < 5 + AID_BYTES.size) return false
        if (apdu[0] != 0x00.toByte() || apdu[1] != 0xA4.toByte() ||
            apdu[2] != 0x04.toByte() || apdu[3] != 0x00.toByte()
        ) return false
        val lc = apdu[4].toInt() and 0xFF
        if (lc != AID_BYTES.size) return false
        return apdu.copyOfRange(5, 5 + lc).contentEquals(AID_BYTES)
    }

    private fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        rng.nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it) }
    }
}
