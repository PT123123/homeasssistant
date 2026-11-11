package com.mihome.console

import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * 小米云协议的加密与签名原语（照 hass-xiaomi-miot / micloud 的 Python 实现逐行移植）。
 *
 * 关键约定：
 * - nonce = 8 随机字节 + 分钟级时间戳的最短大端字节（服务端校验时效）；
 * - signed_nonce = base64( sha256( base64decode(ssecurity) ++ base64decode(nonce) ) )；
 * - sha1_sign = base64( sha1( "METHOD&path&k=v按插入序&signed_nonce" ) )，path 必须剥掉 "/app" 前缀；
 * - RC4 丢前 1024 字节 keystream，且同一次请求内 RC4 状态连续（先算 rc4_hash__，
 *   再把 data 和 rc4_hash__ 的值一起加密，最后对密文参数再签一次 signature）。
 */
object MiCrypto {

    private val random = SecureRandom()

    /** 米家 App 风格的随机 client_id：16 位 [A-Z0-9] */
    fun randomId(length: Int = 16): String {
        val seq = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val sb = StringBuilder(length)
        repeat(length) { sb.append(seq[random.nextInt(seq.length)]) }
        return sb.toString()
    }

    /** 登录用的大写 MD5（密码散列） */
    fun md5Upper(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { String.format("%02X", it) }

    fun genNonce(): String {
        val bytes = ByteArray(8)
        random.nextBytes(bytes)
        val minutes = System.currentTimeMillis() / 60000
        return Base64.getEncoder().encodeToString(bytes + minimalBigEndian(minutes))
    }

    fun signedNonce(ssecurity: String, nonce: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(
            Base64.getMimeDecoder().decode(ssecurity) + Base64.getMimeDecoder().decode(nonce)
        )
        return Base64.getEncoder().encodeToString(digest)
    }

    /** method 大写 + 剥 /app 的路径 + 按插入顺序的 k=v + signed_nonce，以 & 拼接后取 SHA-1 */
    fun sha1Sign(method: String, url: String, params: LinkedHashMap<String, String>, signedNonce: String): String {
        var path = URL(url).path
        if (path.startsWith("/app/")) path = path.substring(4)
        val parts = mutableListOf(method.uppercase(), path)
        params.forEach { (k, v) -> parts.add("$k=$v") }
        parts.add(signedNonce)
        val raw = MessageDigest.getInstance("SHA-1")
            .digest(parts.joinToString("&").toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(raw)
    }

    /** 用 signed_nonce 派生 RC4 密钥加密文本（丢 1024 字节），返回 base64 */
    fun encryptData(signedNonce: String, value: String): String {
        val cipher = Rc4(Base64.getMimeDecoder().decode(signedNonce)).init1024()
        return Base64.getEncoder().encodeToString(cipher.crypt(value.toByteArray(Charsets.UTF_8)))
    }

    /** 解密 RC4 加密的响应体（base64 输入） */
    fun decryptData(signedNonce: String, body: String): ByteArray =
        Rc4(Base64.getMimeDecoder().decode(signedNonce)).init1024()
            .crypt(Base64.getMimeDecoder().decode(body))

    /** 标准 RC4，密钥流状态在多次 crypt 之间保持（KSA 一次，PRGA 连续） */
    class Rc4(key: ByteArray) {
        private val s = IntArray(256)
        private var i = 0
        private var j = 0

        init {
            for (k in 0..255) s[k] = k
            var jj = 0
            for (k in 0..255) {
                jj = (jj + s[k] + (key[k % key.size].toInt() and 0xFF)) and 0xFF
                val t = s[k]
                s[k] = s[jj]
                s[jj] = t
            }
        }

        fun crypt(data: ByteArray): ByteArray {
            val out = ByteArray(data.size)
            var ii = i
            var jj = j
            for (n in data.indices) {
                ii = (ii + 1) and 0xFF
                jj = (jj + s[ii]) and 0xFF
                val t = s[ii]
                s[ii] = s[jj]
                s[jj] = t
                out[n] = (data[n].toInt() xor s[(s[ii] + s[jj]) and 0xFF]).toByte()
            }
            i = ii
            j = jj
            return out
        }

        /** 加密 1024 个零字节以跳过密钥流前段（dropped bytes） */
        fun init1024(): Rc4 {
            crypt(ByteArray(1024))
            return this
        }
    }

    private fun minimalBigEndian(value: Long): ByteArray {
        var bits = 0
        var v = value
        while (v != 0L) {
            bits++
            v = v ushr 1
        }
        val size = ((bits + 7) / 8).coerceAtLeast(1)
        val out = ByteArray(size)
        for (n in 0 until size) {
            out[size - 1 - n] = ((value ushr (8 * n)) and 0xFF).toByte()
        }
        return out
    }
}
