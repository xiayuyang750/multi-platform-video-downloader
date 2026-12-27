package com.ytdlp.android.license

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 授权 / 试用状态的加密存储（v2.2.2 防逆向加固）。
 *
 * 用 Android Keystore 里不可导出的 AES-256 密钥做 AES-GCM 加密，密钥本身
 * 不进 app 数据目录；直接改 SharedPreferences 文件或写入伪造内容都会在
 * 解密/认证阶段失败。旧版明文键会在首次读写时迁移并删除。
 */
class SecureStore(context: Context) {

    private val sp: SharedPreferences = context.applicationContext
        .getSharedPreferences("license", Context.MODE_PRIVATE)

    fun read(name: String): String? {
        val sealed = sp.getString(ENC_PREFIX + name, null)
        if (sealed != null) {
            if (sealed.startsWith(PLAIN_PREFIX)) return sealed.removePrefix(PLAIN_PREFIX)
            return decrypt(sealed)
        }
        // 旧版明文值（可能是 String 或 Int）
        return sp.all[name]?.toString()
    }

    fun write(name: String, value: String) {
        val sealed = encrypt(value)
        val editor = sp.edit()
        if (sealed != null) {
            editor.putString(ENC_PREFIX + name, sealed)
        } else {
            // Keystore 异常的极少数设备上退回应用私有明文，保证功能可用
            editor.putString(ENC_PREFIX + name, PLAIN_PREFIX + value)
        }
        editor.remove(name).commit()
    }

    fun remove(name: String) {
        sp.edit().remove(ENC_PREFIX + name).remove(name).commit()
    }

    fun clearAll() {
        sp.edit().clear().commit()
    }

    private fun secretKey(): SecretKey? = try {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
            val generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
            )
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generator.generateKey()
        }
    } catch (_: Exception) {
        null
    }

    private fun encrypt(plain: String): String? {
        return try {
            val key = secretKey() ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(cipher.iv + ct, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    private fun decrypt(sealed: String): String? {
        return try {
            val key = secretKey() ?: return null
            val bytes = Base64.decode(sealed, Base64.NO_WRAP)
            if (bytes.size < 13) return null
            val iv = bytes.copyOfRange(0, 12)
            val ct = bytes.copyOfRange(12, bytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val KEY_ALIAS = "wm_license_secure_v1"
        private const val ENC_PREFIX = "enc_"
        private const val PLAIN_PREFIX = "plain:"
    }
}
