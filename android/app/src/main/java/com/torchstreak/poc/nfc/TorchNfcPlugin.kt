package com.torchstreak.poc.nfc

import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.os.Handler
import android.os.Looper
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import org.json.JSONObject
import java.security.SecureRandom
import kotlin.random.Random

@CapacitorPlugin(name = "TorchNfc")
class TorchNfcPlugin : Plugin(), NfcAdapter.ReaderCallback {

    private var nfcAdapter: NfcAdapter? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val rng = SecureRandom()

    private var isEngineEnabled = false
    private var isReaderModeOn = false

    private val roleToggleTask = object : Runnable {
        override fun run() {
            if (!isEngineEnabled || !TorchNfcState.isAppForeground) return

            if (!TorchNfcState.isSessionBusy()) {
                isReaderModeOn = !isReaderModeOn
                if (isReaderModeOn) enableReader() else disableReader()
            }

            val nextDelayMs = Random.nextLong(350L, 850L)
            mainHandler.postDelayed(this, nextDelayMs)
        }
    }

    override fun load() {
        nfcAdapter = NfcAdapter.getDefaultAdapter(context)
        TrustedClock.init(context)
        TorchNfcState.onSparkEvent = { result, role ->
            emitSparkResult(result, role)
        }
    }

    @PluginMethod
    fun startEngine(call: PluginCall) {
        val displayName = TorchNfcState.truncateUtf8(call.getString("displayName") ?: "Anon", 16)
        val adapter = nfcAdapter
        if (adapter == null) {
            call.reject("Perangkat tidak memiliki hardware NFC")
            return
        }
        if (!adapter.isEnabled) {
            call.reject("NFC belum aktif. Nyalakan NFC di pengaturan HP.")
            return
        }

        val hardwareUserId = TorchKeystore.getUserId()
        TorchNfcState.myUserId = hardwareUserId
        TorchNfcState.myDisplayName = displayName
        TorchNfcState.isAppForeground = true
        isEngineEnabled = true

        startToggleLoop()
        triggerClockSyncAsync()

        val res = JSObject().apply {
            put("status", "active")
            put("userId", hardwareUserId)
            put("displayName", displayName)
            put("clockVerified", TrustedClock.isVerified())
        }
        call.resolve(res)
    }

    @PluginMethod
    fun updateDisplayName(call: PluginCall) {
        val name = TorchNfcState.truncateUtf8(call.getString("displayName") ?: "Anon", 16)
        TorchNfcState.myDisplayName = name
        call.resolve(JSObject().put("displayName", name))
    }

    @PluginMethod
    fun stopEngine(call: PluginCall) {
        isEngineEnabled = false
        stopToggleLoop()
        call.resolve(JSObject().put("status", "stopped"))
    }

    @PluginMethod
    fun syncClock(call: PluginCall) {
        Thread {
            val ok = TrustedClock.sync(context)
            val (sec, verified) = TrustedClock.nowSec()
            val res = JSObject().apply {
                put("synced", ok)
                put("clockVerified", verified)
                put("epochSec", sec)
            }
            call.resolve(res)
        }.start()
    }

    @PluginMethod
    fun getStreaks(call: PluginCall) {
        val today = TrustedClock.toLocalEpochDay(TrustedClock.nowSec().first)
        val arr = JSArray()
        for (item in StreakStore.getAll(context)) {
            arr.put(JSObject().apply {
                put("peerId", item.peerId)
                put("peerName", item.peerName)
                put("count", item.count)
                put("lastDay", item.lastDay)
                put("sparkedToday", item.lastDay == today)
                put("isAlive", item.lastDay >= today - 1)
            })
        }
        call.resolve(JSObject().apply {
            put("streaks", arr)
            put("todayDay", today)
        })
    }

    override fun handleOnResume() {
        super.handleOnResume()
        TorchNfcState.isAppForeground = true
        if (isEngineEnabled) {
            startToggleLoop()
            if (!TrustedClock.isVerified()) triggerClockSyncAsync()
        }
    }

    override fun handleOnPause() {
        super.handleOnPause()
        TorchNfcState.isAppForeground = false
        stopToggleLoop()
    }

    override fun handleOnDestroy() {
        super.handleOnDestroy()
        TorchNfcState.isAppForeground = false
        TorchNfcState.onSparkEvent = null
        stopToggleLoop()
    }

    private fun triggerClockSyncAsync() {
        Thread {
            val ok = TrustedClock.sync(context)
            mainHandler.post {
                val (sec, verified) = TrustedClock.nowSec()
                notifyListeners("clockStatus", JSObject().apply {
                    put("synced", ok)
                    put("clockVerified", verified)
                    put("epochSec", sec)
                })
            }
        }.start()
    }

    private fun startToggleLoop() {
        mainHandler.removeCallbacks(roleToggleTask)
        isReaderModeOn = Random.nextBoolean()
        if (isReaderModeOn) enableReader() else disableReader()
        mainHandler.postDelayed(roleToggleTask, Random.nextLong(350L, 850L))
    }

    private fun stopToggleLoop() {
        mainHandler.removeCallbacks(roleToggleTask)
        isReaderModeOn = false
        disableReader()
    }

    private fun enableReader() {
        val act = activity ?: return
        if (act.isFinishing || act.isDestroyed) return
        try {
            val flags = NfcAdapter.FLAG_READER_NFC_A or
                NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or
                NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS
            nfcAdapter?.enableReaderMode(act, this, flags, null)
        } catch (_: Exception) {}
    }

    private fun disableReader() {
        val act = activity ?: return
        try {
            nfcAdapter?.disableReaderMode(act)
        } catch (_: Exception) {}
    }

    override fun onTagDiscovered(tag: Tag?) {
        if (tag == null || !TorchNfcState.isAppForeground) return
        if (!TorchNfcState.isTransceiving.compareAndSet(false, true)) return

        val isoDep = IsoDep.get(tag)
        if (isoDep == null) {
            TorchNfcState.isTransceiving.set(false)
            return
        }

        try {
            isoDep.timeout = 2000
            isoDep.connect()

            // Fase 1: SELECT AID
            val selectCmd = byteArrayOf(
                0x00, 0xA4.toByte(), 0x04, 0x00,
                TorchHceService.AID_BYTES.size.toByte()
            ) + TorchHceService.AID_BYTES + byteArrayOf(0x00)

            val selectResp = isoDep.transceive(selectCmd)
            if (endsWith(selectResp, TorchHceService.SW_APP_NOT_OPEN)) {
                emitStatus("peer_app_closed")
                return
            }
            if (!endsWith(selectResp, TorchHceService.SW_OK)) return

            // Fase 2: INS_HELLO
            val (mySec, myVerified) = TrustedClock.nowSec()
            val myNonce = randomHex(4)
            val helloPayload = JSONObject().apply {
                put("i", TorchNfcState.myUserId)
                put("n", TorchNfcState.truncateUtf8(TorchNfcState.myDisplayName, 16))
                put("t", mySec)
                put("v", if (myVerified) 1 else 0)
                put("r", myNonce)
            }.toString().toByteArray(Charsets.UTF_8)

            val helloResp = isoDep.transceive(buildCustomApdu(TorchHceService.INS_HELLO, helloPayload))
            if (!endsWith(helloResp, TorchHceService.SW_OK) || helloResp.size <= 2) return

            val hceHello = JSONObject(String(helloResp, 0, helloResp.size - 2, Charsets.UTF_8))
            if (hceHello.optString("e") != myNonce) return

            val peerId = hceHello.getString("i")
            val peerName = TorchNfcState.truncateUtf8(hceHello.optString("n", "Friend"), 16)
            val peerSec = hceHello.getLong("t")
            val peerVerified = hceHello.optInt("v", 0) == 1
            val peerNonce = hceHello.getString("r")
            val peerClaimCount = hceHello.optInt("c", 0)
            val peerClaimDay = hceHello.optInt("d", 0)
            val peerClaimSig = hceHello.optString("s", "")

            val agreedTime = StreakStore.resolveAgreedTime(mySec, myVerified, peerSec, peerVerified)
            if (agreedTime == null) {
                emitStatus("clock_mismatch")
                return
            }

            // Hitung kandidat konsensus di sisi Reader (verifikasi kuitansi HCE pakai Public Key kita)
            val candidate = StreakStore.computeCandidate(
                context = context,
                myUserId = TorchNfcState.myUserId,
                peerId = peerId,
                peerName = peerName,
                peerClaimCount = peerClaimCount,
                peerClaimDay = peerClaimDay,
                peerClaimSig = peerClaimSig,
                agreedEpochSec = agreedTime.first,
                timeVerified = agreedTime.second
            )

            // Fase 3: INS_VERIFY (kirim kuitansi lama milik HCE yang tersimpan di HP kita)
            val myLocal = StreakStore.getRecord(context, peerId)
            val verifyPayload = JSONObject().apply {
                put("e", peerNonce)
                put("c", myLocal?.count ?: 0)
                put("d", myLocal?.lastDay ?: 0)
                if (!myLocal?.peerSig.isNullOrBlank()) {
                    put("s", myLocal!!.peerSig)
                }
            }.toString().toByteArray(Charsets.UTF_8)

            val verifyResp = isoDep.transceive(buildCustomApdu(TorchHceService.INS_VERIFY, verifyPayload))
            if (endsWith(verifyResp, TorchHceService.SW_CLOCK_MISMATCH)) {
                emitStatus("clock_mismatch")
                return
            }
            if (!endsWith(verifyResp, TorchHceService.SW_OK) || verifyResp.size <= 2) return

            val hceVerify = JSONObject(String(verifyResp, 0, verifyResp.size - 2, Charsets.UTF_8))
            val hceNewCount = hceVerify.optInt("c", -1)
            val hceNewDay = hceVerify.optInt("d", -1)
            val hceNewSig = hceVerify.optString("ns", "")

            // Kedua HP wajib sepakat angka & hari yang identik sebelum commit
            if (hceNewCount != candidate.record.count ||
                hceNewDay != candidate.record.lastDay ||
                hceNewSig.isBlank()
            ) {
                emitStatus("receipt_mismatch")
                return
            }

            // Fase 4: INS_COMMIT (tanda tangani kuitansi baru pakai Keystore kita & kirim ke HCE)
            val newSigR = TorchKeystore.signReceipt(
                TorchNfcState.myUserId,
                peerId,
                candidate.record.count,
                candidate.record.lastDay
            )
            val commitPayload = JSONObject().apply {
                put("e", peerNonce)
                put("ns", newSigR)
            }.toString().toByteArray(Charsets.UTF_8)

            val commitResp = isoDep.transceive(buildCustomApdu(TorchHceService.INS_COMMIT, commitPayload))
            if (endsWith(commitResp, TorchHceService.SW_OK)) {
                val committedRecord = candidate.record.copy(peerSig = hceNewSig)
                StreakStore.saveCommitted(context, committedRecord)

                if (TorchNfcState.claimSparkSlot(peerId)) {
                    emitSparkResult(candidate.copy(record = committedRecord), "READER")
                }
            }
        } catch (_: Exception) {
            // Normal jika HP terlalu cepat dilepas di tengah transfer
        } finally {
            try { isoDep.close() } catch (_: Exception) {}
            TorchNfcState.isTransceiving.set(false)
        }
    }

    private fun buildCustomApdu(ins: Byte, payload: ByteArray): ByteArray {
        require(payload.size <= 250) { "APDU payload melebihi batas short APDU: ${payload.size}" }
        return byteArrayOf(
            TorchHceService.CLA_CUSTOM,
            ins,
            0x00,
            0x00,
            payload.size.toByte()
        ) + payload + byteArrayOf(0x00)
    }

    private fun endsWith(resp: ByteArray, sw: ByteArray): Boolean {
        if (resp.size < 2) return false
        return resp[resp.size - 2] == sw[0] && resp[resp.size - 1] == sw[1]
    }

    private fun emitSparkResult(result: ReconcileResult, role: String) {
        mainHandler.post {
            val data = JSObject().apply {
                put("peerId", result.record.peerId)
                put("peerName", result.record.peerName)
                put("count", result.record.count)
                put("lastDay", result.record.lastDay)
                put("status", result.status)
                put("timeVerified", result.timeVerified)
                put("peerReceiptValid", result.peerReceiptValid)
                put("role", role)
            }
            notifyListeners("spark", data)
        }
    }

    private fun emitStatus(code: String) {
        mainHandler.post {
            notifyListeners("nfcStatus", JSObject().put("code", code))
        }
    }

    private fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        rng.nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it) }
    }
}
