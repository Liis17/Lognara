package com.lognara.client.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AEAD для снимков ответов. Результат [encrypt] содержит уникальный IV перед шифротекстом.
 * [decrypt] сообщает о повреждении через [AEADBadTagException], об утрате ключа через
 * [UnrecoverableKeyException]; остальные ошибки считаются временными.
 */
interface ResponseCipher {
    fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray
    fun decrypt(encrypted: ByteArray, aad: ByteArray): ByteArray
    fun clear()
}

/** Отдельный ключ кеша: его удаление не затрагивает токен устройства. */
class AndroidKeystoreResponseCipher : ResponseCipher {
    override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray = try {
        encryptWith(existingKey() ?: generateKey(), plaintext, aad)
    } catch (_: KeyPermanentlyInvalidatedException) {
        clear()
        encryptWith(generateKey(), plaintext, aad)
    } catch (_: UnrecoverableKeyException) {
        clear()
        encryptWith(generateKey(), plaintext, aad)
    }

    override fun decrypt(encrypted: ByteArray, aad: ByteArray): ByteArray {
        if (encrypted.size < IV_BYTES + TAG_BITS / 8) throw AEADBadTagException("Response snapshot is truncated")
        val key = existingKey() ?: throw UnrecoverableKeyException("Response cache key is missing")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, encrypted, 0, IV_BYTES))
        } catch (exception: KeyPermanentlyInvalidatedException) {
            throw UnrecoverableKeyException("Response cache key is invalidated").apply { initCause(exception) }
        }
        cipher.updateAAD(aad)
        return cipher.doFinal(encrypted, IV_BYTES, encrypted.size - IV_BYTES)
    }

    override fun clear() {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
    }

    private fun encryptWith(key: SecretKey, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == IV_BYTES)
        cipher.updateAAD(aad)
        return cipher.iv + cipher.doFinal(plaintext)
    }

    private fun existingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return keyStore.getKey(KEY_ALIAS, null) as? SecretKey
    }

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "lognara_response_cache"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
