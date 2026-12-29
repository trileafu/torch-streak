package com.torchstreak.poc.nfc

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec

object TorchKeystore {
    private const val PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "torch_streak_ecdsa_v1"

    private fun getOrCreateEntry(): KeyStore.PrivateKeyEntry {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.PrivateKeyEntry
        if (existing != null) return existing

        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()

        kpg.initialize(spec)
        kpg.generateKeyPair()
        return ks.getEntry(KEY_ALIAS, null) as KeyStore.PrivateKeyEntry
    }

    /** ID unik 16 karakter hex yang terikat permanen ke kunci hardware HP ini */
    fun getUserId(): String {
        val pubEncoded = getOrCreateEntry().certificate.publicKey.encoded
        val hash = MessageDigest.getInstance("SHA-256").digest(pubEncoded)
        return hash.take(8).joinToString("") { "%02x".format(it) }
    }

    /** Format string kanonik (ID diurutkan agar Reader & HCE menghasilkan byte persis sama) */
    fun buildReceiptMessage(idA: String, idB: String, count: Int, day: Int): String {
        val (first, second) = if (idA <= idB) idA to idB else idB to idA
        return "$first:$second|$count|$day"
    }

    /** Tanda tangani kuitansi pakai Private Key di Android Keystore */
    fun signReceipt(idA: String, idB: String, count: Int, day: Int): String {
        val msg = buildReceiptMessage(idA, idB, count, day).toByteArray(Charsets.UTF_8)
        val sig = Signature.getInstance("SHA256withECDSA").run {
            initSign(getOrCreateEntry().privateKey)
            update(msg)
            sign()
        }
        return Base64.encodeToString(sig, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    /**
     * Verifikasi klaim milik lawan menggunakan Public Key KITA SENDIRI.
     * Jika valid, berarti kuitansi itu memang kita sendiri yang tanda tangani sebelumnya.
     */
    fun verifyMyOwnReceipt(idA: String, idB: String, count: Int, day: Int, sigB64: String): Boolean {
        if (count <= 0 || day <= 0 || sigB64.isBlank()) return false
        return try {
            val sigBytes = Base64.decode(sigB64, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            val msg = buildReceiptMessage(idA, idB, count, day).toByteArray(Charsets.UTF_8)
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(getOrCreateEntry().certificate.publicKey)
                update(msg)
                verify(sigBytes)
            }
        } catch (_: Exception) {
            false
        }
    }
}
