package org.zero.wumi.sync.crypto

import java.security.SecureRandom
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoEngineTest {
    @Test fun round_trip() {
        val password = "correct horse".toCharArray()
        val plain = "账单数据".toByteArray(Charsets.UTF_8)
        val blob = CryptoEngine.encrypt(plain, password)
        // byte[] 等值须用 assertArrayEquals，JUnit4 assertEquals 对数组只比引用
        assertArrayEquals(plain, CryptoEngine.decrypt(blob, password))
    }

    @Test fun wrong_pass_throws() {
        val blob = CryptoEngine.encrypt("x".toByteArray(), "a".toCharArray())
        // kotlin-test 未进测试依赖，按 T4 先例用 runCatching 断言异常类型
        val result = runCatching { CryptoEngine.decrypt(blob, "b".toCharArray()) }
        assertTrue(result.isFailure)
        assertTrue(
            "expected WrongPassException but was ${result.exceptionOrNull()?.javaClass?.name}",
            result.exceptionOrNull() is WrongPassException,
        )
    }

    @Test fun tampered_blob_fails() {
        // 安全裁决：GCM 校验失败（错口令与篡改同因）统一映射 WrongPassException，
        // 不向调用方区分失败原因，故此处断言同为 WrongPassException
        val blob = CryptoEngine.encrypt("secret data".toByteArray(), "pw".toCharArray())
        blob[blob.size - 3] = blob[blob.size - 3].inc()
        val result = runCatching { CryptoEngine.decrypt(blob, "pw".toCharArray()) }
        assertTrue(result.isFailure)
        assertTrue(
            "expected WrongPassException but was ${result.exceptionOrNull()?.javaClass?.name}",
            result.exceptionOrNull() is WrongPassException,
        )
    }

    @Test fun pass_check_value_differs_by_salt() {
        val password = "pw".toCharArray()
        val s1 = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val s2 = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val v1 = CryptoEngine.passCheckValue(password, s1)
        val v2 = CryptoEngine.passCheckValue(password, s2)
        assertEquals(32, v1.size)
        assertEquals(32, v2.size)
        assertNotEquals(v1.toList(), v2.toList())
    }

    @Test fun magic_header_present() {
        val blob = CryptoEngine.encrypt("data".toByteArray(), "pw".toCharArray())
        // 头部格式 [MAGIC(5B)][version(1B)][algId(1B)]，version/algId 一并钉死防格式漂移
        assertTrue(blob.size >= 7)
        assertEquals(CryptoEngine.MAGIC, blob.decodeToString(0, 5))
        assertEquals(1.toByte(), blob[5])
        assertEquals(1.toByte(), blob[6])
    }
}
