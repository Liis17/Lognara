package com.lognara.client.data

import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Тот же AES-GCM, что и на устройстве, но с ключом в памяти вместо Android Keystore. */
class TestResponseCipher : ResponseCipher {
    private var key: SecretKey? = null
    var failure: Exception? = null

    override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
        failure?.let { throw it }
        val secret = key ?: KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        cipher.updateAAD(aad)
        return cipher.iv + cipher.doFinal(plaintext)
    }

    override fun decrypt(encrypted: ByteArray, aad: ByteArray): ByteArray {
        failure?.let { throw it }
        if (encrypted.size < 28) throw AEADBadTagException()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key ?: throw UnrecoverableKeyException(),
            GCMParameterSpec(128, encrypted, 0, 12),
        )
        cipher.updateAAD(aad)
        return cipher.doFinal(encrypted, 12, encrypted.size - 12)
    }

    override fun clear() {
        key = null
    }

    val hasKey get() = key != null
}
