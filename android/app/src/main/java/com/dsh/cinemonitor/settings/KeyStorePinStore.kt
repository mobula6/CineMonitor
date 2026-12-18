package com.dsh.cinemonitor.settings

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AndroidKeyStore AES-256-GCM 的 [PinStore] 基础实现（零额外依赖，替代 iOS Keychain）。
 * 密文格式：`v1:<base64(iv 12B)>:<base64(ciphertext+tag)>`，存放在独立 SharedPreferences `cinemonitor_pin_vault`。
 */
class KeyStorePinStore(context: Context) : PinStore {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_VAULT, Context.MODE_PRIVATE)

    @Synchronized
    override fun savePin(host: String, pin: String) {
        val key = PinStore.normalizeHost(host)
        if (key.isEmpty() || pin.isEmpty()) return
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(pin.toByteArray(Charsets.UTF_8))
            val payload = "v1:" + Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(ct, Base64.NO_WRAP)
            prefs.edit().putString(prefsKey(key), payload).apply()
        } catch (_: Throwable) {
            // 安全存储不可用时不得降级为明文落盘；静默失败由上层重新询问 PIN。
        }
    }

    @Synchronized
    override fun getPin(host: String): String? {
        val key = PinStore.normalizeHost(host)
        if (key.isEmpty()) return null
        val payload = prefs.getString(prefsKey(key), null) ?: return null
        return try {
            val parts = payload.split(':')
            if (parts.size != 3 || parts[0] != "v1") throw IllegalStateException("bad format")
            val iv = Base64.decode(parts[1], Base64.NO_WRAP)
            val ct = Base64.decode(parts[2], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Throwable) {
            prefs.edit().remove(prefsKey(key)).apply()
            null
        }
    }

    override fun hasPin(host: String): Boolean = getPin(host)?.isNotEmpty() == true

    @Synchronized
    override fun deletePin(host: String) {
        val key = PinStore.normalizeHost(host)
        if (key.isEmpty()) return
        prefs.edit().remove(prefsKey(key)).apply()
    }

    @Synchronized
    override fun clearAll() {
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(KEY_PREFIX) }.forEach { editor.remove(it) }
        editor.apply()
    }

    private fun prefsKey(normalizedHost: String): String = KEY_PREFIX + normalizedHost

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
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
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        const val PREFS_VAULT = "cinemonitor_pin_vault"
        const val KEY_ALIAS = "com.dsh.cinemonitor.pin.aes.v1"
        private const val KEY_PREFIX = "pin:"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }
}
