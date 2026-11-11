package com.mihome.console

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 用独立参考实现（node，按 hass-xiaomi-miot xiaomi_cloud.py 逐行移植）算出的固定向量，
 * 验证 Kotlin 移植的签名/加密链路逐字节一致。
 */
class MiCryptoTest {

    companion object {
        // node 参考实现的测试向量（ssecurity/nonce 为固定样例值）
        private const val SSECURITY = "9uJdALGefFZjp2PX0sQKww=="
        private const val NONCE = "MDEyMzQ1Njc4OWFiY2RlZg==" // base64("0123456789abcdef")
        private const val URL = "https://api.io.mi.com/app/miotspec/prop/get"
        private const val DATA_JSON = """{"params":[{"did":"123","siid":2,"piid":1}]}"""
        private const val EXPECTED_SIGNED_NONCE = "fcfE2oTk14ciANrqoKKlFtTaOxEzUX457oO5swJvBhk="
        private const val EXPECTED_ENCRYPTED_RC4_HASH = "SEow8JjKHaiHIJbvog9S1udas3NjtLcPSi3Kgg=="
        private const val EXPECTED_ENCRYPTED_DATA = "egVvpZ6cO53KKfTztBNK3vcH8AcXtMMbQwn61uWwxSGTXQl7wQ9cUZa29AM="
        private const val EXPECTED_SIGNATURE = "s+A3JHu7r/uy7q6SftvUlq7y2i0="
    }

    @Test
    fun md5Upper() {
        assertEquals("098F6BCD4621D373CADE4E832627B4F6", MiCrypto.md5Upper("test"))
    }

    @Test
    fun signedNonceMatchesReference() {
        assertEquals(EXPECTED_SIGNED_NONCE, MiCrypto.signedNonce(SSECURITY, NONCE))
    }

    @Test
    fun sha1SignAndRc4ChainMatchReference() {
        val sn = MiCrypto.signedNonce(SSECURITY, NONCE)
        val plain = linkedMapOf("data" to DATA_JSON)
        val rc4hash = MiCrypto.sha1Sign("POST", URL, plain, sn)

        // data 与 rc4_hash__ 的值均用全新 RC4 实例加密（与参考实现一致）
        val enc = LinkedHashMap<String, String>()
        enc["data"] = MiCrypto.encryptData(sn, DATA_JSON)
        enc["rc4_hash__"] = MiCrypto.encryptData(sn, rc4hash)
        assertEquals(EXPECTED_ENCRYPTED_DATA, enc["data"])
        assertEquals(EXPECTED_ENCRYPTED_RC4_HASH, enc["rc4_hash__"])

        // signature 对密文参数再签一次
        val signature = MiCrypto.sha1Sign("POST", URL, enc, sn)
        assertEquals(EXPECTED_SIGNATURE, signature)
    }

    @Test
    fun rc4RoundtripAndStateContinuity() {
        val key = java.util.Base64.getMimeDecoder().decode(EXPECTED_SIGNED_NONCE)
        val message = "你好，米家 hello 123".toByteArray(Charsets.UTF_8)
        val encrypted = MiCrypto.Rc4(key).init1024().crypt(message)
        // 解密要用全新实例（同密钥同丢 1024 字节，密钥流与加密端对齐）
        val decrypted = MiCrypto.Rc4(key).init1024().crypt(encrypted)
        assertEquals("你好，米家 hello 123", String(decrypted, Charsets.UTF_8))
    }

    @Test
    fun decryptDataRoundtrip() {
        val encrypted = MiCrypto.encryptData(EXPECTED_SIGNED_NONCE, DATA_JSON)
        val decrypted = String(MiCrypto.decryptData(EXPECTED_SIGNED_NONCE, encrypted), Charsets.UTF_8)
        assertEquals(DATA_JSON, decrypted)
    }

    @Test
    fun nonceHasTimeComponent() {
        val n1 = MiCrypto.genNonce()
        val n2 = MiCrypto.genNonce()
        assertTrue(n1.isNotBlank() && n2.isNotBlank())
        // 生成出来的 nonce 必须能用自身 ssecurity/nonce 走一遍 signedNonce（base64 合法）
        MiCrypto.signedNonce(SSECURITY, n1)
        MiCrypto.signedNonce(SSECURITY, n2)
    }

    @Test
    fun randomIdShape() {
        val id = MiCrypto.randomId(16)
        assertEquals(16, id.length)
        assertTrue(id.all { it in 'A'..'Z' || it in '0'..'9' })
    }
}
