package com.studyfriend.app.data.ai

import java.util.Base64
import javax.crypto.AEADBadTagException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SecretCryptoTest {

    @Test
    fun roundTrip_preservesChineseAndSymbols() {
        val key = SecretCrypto.newKey()
        val plain = "sk-密钥Key_123!@# 中文"
        val payload = SecretCrypto.encrypt(plain, key)
        assertEquals(plain, SecretCrypto.decrypt(payload, key))
    }

    @Test
    fun sameInputTwoCiphertexts_differByRandomIv() {
        val key = SecretCrypto.newKey()
        assertNotEquals(SecretCrypto.encrypt("同一明文", key), SecretCrypto.encrypt("同一明文", key))
    }

    @Test(expected = SecretCryptoException::class)
    fun tamperedCiphertext_throws() {
        val key = SecretCrypto.newKey()
        val payload = SecretCrypto.encrypt("机密内容", key)
        val raw = Base64.getDecoder().decode(payload)
        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 0x01).toByte()
        SecretCrypto.decrypt(Base64.getEncoder().encodeToString(raw), key)
    }

    @Test(expected = SecretCryptoException::class)
    fun wrongKey_throws() {
        val payload = SecretCrypto.encrypt("机密内容", SecretCrypto.newKey())
        SecretCrypto.decrypt(payload, SecretCrypto.newKey())
    }

    @Test(expected = SecretCryptoException::class)
    fun tooShortPayload_throws() {
        // 不足 12B IV 的 payload 直接拒绝
        SecretCrypto.decrypt(Base64.getEncoder().encodeToString(ByteArray(8)), SecretCrypto.newKey())
    }

    @Test(expected = SecretCryptoException::class)
    fun nonBase64Payload_throws() {
        SecretCrypto.decrypt("这不是@@Base64!!", SecretCrypto.newKey())
    }

    @Test
    fun permanentFlag_trueForWrongKeyTamperedAndCorruptPayloads() {
        val key = SecretCrypto.newKey()
        val payload = SecretCrypto.encrypt("sk-secret", key)

        try {
            SecretCrypto.decrypt(payload, SecretCrypto.newKey())
            fail("不同密钥应抛出异常")
        } catch (e: SecretCryptoException) {
            assertTrue(e.permanent)
            assertTrue(e.cause is AEADBadTagException)
        }

        val raw = Base64.getDecoder().decode(payload)
        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 0xFF).toByte()
        try {
            SecretCrypto.decrypt(Base64.getEncoder().encodeToString(raw), key)
            fail("篡改密文应抛出异常")
        } catch (e: SecretCryptoException) {
            assertTrue(e.permanent)
            assertTrue(e.cause is AEADBadTagException)
        }

        try {
            SecretCrypto.decrypt(Base64.getEncoder().encodeToString(ByteArray(5)), key)
            fail("短 payload 应抛出异常")
        } catch (e: SecretCryptoException) {
            assertTrue(e.permanent)
        }

        try {
            SecretCrypto.decrypt("坏掉@@Base64!!", key)
            fail("非法 Base64 应抛出异常")
        } catch (e: SecretCryptoException) {
            assertTrue(e.permanent)
        }
    }
}
