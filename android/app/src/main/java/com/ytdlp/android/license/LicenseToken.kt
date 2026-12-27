package com.ytdlp.android.license

import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * 授权凭证本地验签（v2.2.2 防逆向加固）。
 *
 * 服务端用 ECDSA P-256 私钥签发 `v2.<payload>.<sig>`，客户端只内置**公钥**，
 * 因此即使拿到 APK 也无法伪造 token；本地可独立校验证书里的密钥、设备码、
 * 过期时间，不再只看「token 是否非空」。
 *
 * payload JSON 由本服务端生成，字段固定为 k/d/e/i；这里按固定字段提取，
 * 任何格式损坏、签名不符、密钥/设备不匹配或已过期的 token 都返回 null。
 */
object LicenseToken {

    /** 正式授权服务（Cloudflare Worker）的 P-256 公钥（SubjectPublicKeyInfo DER）。 */
    private const val PUBLIC_KEY_SPKI_B64 =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE3qAvJLX9ZgKvf9524Hq7nD3T2DuzW6wQenjVnOMH1QFhRKOGzahFMedeh53cRIA0tA/G52Lyna5cIggr4JwfdQ=="

    /** 允许的时钟偏差（秒）：设备时间略快/慢 5 分钟内不影响正常使用。 */
    private const val SKEW_SECONDS = 300L

    data class Claims(
        val key: String,
        val device: String,
        val exp: Long,
        val issuedAt: Long,
    )

    fun verify(
        token: String,
        expectKey: String,
        expectDevice: String,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): Claims? {
        if (token.isBlank() || token.length > 4096) return null
        val parts = token.split('.')
        if (parts.size != 3 || parts[0] != "v2") return null
        val payloadB64 = parts[1]
        val sigB64 = parts[2]
        if (payloadB64.isEmpty() || sigB64.isEmpty()) return null
        return try {
            val rawSig = Base64.getUrlDecoder().decode(sigB64)
            if (rawSig.size != 64) return null
            val pub = KeyFactory.getInstance("EC").generatePublic(
                X509EncodedKeySpec(Base64.getDecoder().decode(PUBLIC_KEY_SPKI_B64))
            )
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(pub)
            verifier.update("v2.$payloadB64".toByteArray(Charsets.US_ASCII))
            if (!verifier.verify(rawToDer(rawSig))) return null

            val payload = String(Base64.getUrlDecoder().decode(payloadB64), Charsets.UTF_8)
            val key = strField(payload, "k") ?: return null
            val device = strField(payload, "d") ?: return null
            val exp = numField(payload, "e") ?: return null
            val issuedAt = numField(payload, "i") ?: 0L

            if (!key.trim().equals(expectKey.trim(), ignoreCase = true)) return null
            if (device != expectDevice) return null
            if (exp + SKEW_SECONDS <= nowSeconds) return null
            if (issuedAt > nowSeconds + SKEW_SECONDS) return null
            Claims(key = key.trim().uppercase(), device = device, exp = exp, issuedAt = issuedAt)
        } catch (_: Exception) {
            null
        }
    }

    /** WebCrypto 的 ECDSA 签名是 r||s 各 32 字节，Java 需要 ASN.1 DER。 */
    private fun rawToDer(raw: ByteArray): ByteArray {
        val r = positiveInt(raw.copyOfRange(0, 32))
        val s = positiveInt(raw.copyOfRange(32, 64))
        val body = ByteArray(4 + r.size + s.size)
        body[0] = 0x02
        body[1] = r.size.toByte()
        System.arraycopy(r, 0, body, 2, r.size)
        val off = 2 + r.size
        body[off] = 0x02
        body[off + 1] = s.size.toByte()
        System.arraycopy(s, 0, body, off + 2, s.size)
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    /** 去掉前导 0，最高位为 1 时补一个 0 字节（ASN.1 有符号整数语义）。 */
    private fun positiveInt(value: ByteArray): ByteArray {
        var start = 0
        while (start < value.size - 1 && value[start].toInt() == 0) start++
        val trimmed = value.copyOfRange(start, value.size)
        return if ((trimmed[0].toInt() and 0x80) != 0) byteArrayOf(0) + trimmed else trimmed
    }

    private fun strField(json: String, name: String): String? =
        Regex("\"$name\"\\s*:\\s*\"([^\"]*)\"").find(json)?.groupValues?.get(1)

    private fun numField(json: String, name: String): Long? =
        Regex("\"$name\"\\s*:\\s*(-?\\d+)").find(json)?.groupValues?.get(1)?.toLongOrNull()
}
