package org.zero.wumi.sync.crypto

import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 口令错误或密文被篡改（GCM 校验失败同因）时抛出。
 *
 * 刻意不区分两类失败原因：向调用方泄漏「是口令错还是数据坏」会帮助攻击者离线探测，
 * 故统一映射为单一异常类型，UI 层只提示口令错误。
 */
class WrongPassException : Exception()

/**
 * 信封加密引擎（纯 JVM，无 Android 框架依赖）：随机 DEK 加密数据，口令派生的 KEK 包裹 DEK。
 *
 * blob 格式：`[MAGIC(5B)][version(1B)][algId(1B)][salt(16B)][iv(12B)][encDekLen(2B)][encDek][密文]`
 * 大端序；其中 [encDek] 自带包裹用 IV（`dekIv(12B) || tag+密文`），故头部仅含数据密文的 [iv]。
 */
object CryptoEngine {
    const val MAGIC = "WUMI1"

    /** PBKDF2 迭代次数：OWASP 2023 对 PBKDF2-HMAC-SHA256 的推荐下限。 */
    private const val PBKDF2_ITERATIONS = 210_000

    private const val KEY_BITS = 256
    private const val GCM_TAG_BITS = 128
    private const val SALT_LEN = 16
    private const val IV_LEN = 12

    /** 头部定长部分：MAGIC(5) + version(1) + algId(1) + salt(16) + iv(12) + encDekLen(2)。 */
    private const val HEADER_LEN = 5 + 1 + 1 + SALT_LEN + IV_LEN + 2

    private const val VERSION: Byte = 1

    /** 算法代际：1 = PBKDF2WithHmacSHA256 + AES-256-GCM。 */
    private const val ALG_ID: Byte = 1

    private val random = SecureRandom()

    /**
     * 口令经 PBKDF2-HMAC-SHA256 派生 KEK（密钥加密密钥）。
     *
     * @param password 口令字符数组（安全惯例，本引擎不做用后清零）
     * @param salt 派生盐（16B，encrypt 内随机生成并与 blob 同存）
     */
    fun deriveKek(password: CharArray, salt: ByteArray): SecretKey = SecretKeySpec(pbkdf2(password, salt).encoded, "AES")

    /**
     * 口令校验值：同参数二次派生直出 32B，用于解锁时快速验证口令。
     *
     * 调用方须传入与 KEK 不同的盐，否则校验值即 KEK 本体，失去隔离意义。
     */
    fun passCheckValue(password: CharArray, salt: ByteArray): ByteArray = pbkdf2(password, salt).encoded

    /**
     * 信封加密：生成随机 salt/iv/DEK，DEK-GCM 加密正文，KEK-GCM 包裹 DEK，组装完整 blob。
     */
    fun encrypt(plain: ByteArray, password: CharArray): ByteArray {
        val salt = randomBytes(SALT_LEN)
        val iv = randomBytes(IV_LEN)
        val kek = deriveKek(password, salt)

        val dekGen = KeyGenerator.getInstance("AES")
        dekGen.init(KEY_BITS)
        val dek = dekGen.generateKey()

        // 包裹 DEK 的 IV 独立随机，前置嵌入 encDek 自描述（解密侧按 iv(12B)||tag+密文 切分）
        val dekIv = randomBytes(IV_LEN)
        val encDek = dekIv + gcmEncrypt(kek, dekIv, dek.encoded)
        val body = gcmEncrypt(dek, iv, plain)

        return MAGIC.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(VERSION, ALG_ID) +
            salt + iv +
            byteArrayOf((encDek.size shr 8).toByte(), encDek.size.toByte()) +
            encDek + body
    }

    /**
     * 解密 blob：校验头部格式，派生 KEK 解出 DEK 后解密正文。
     *
     * @throws IllegalArgumentException magic/version/algId 不符或 blob 结构损坏
     * @throws WrongPassException KEK 或 DEK 任一 GCM 校验失败（口令错误与篡改不区分）
     */
    fun decrypt(blob: ByteArray, password: CharArray): ByteArray {
        require(blob.size >= HEADER_LEN) { "blob too short: ${blob.size} bytes" }
        val magic = blob.decodeToString(0, 5)
        if (magic != MAGIC) throw IllegalArgumentException("bad magic: $magic")
        if (blob[5] != VERSION) throw IllegalArgumentException("unsupported version: ${blob[5]}")
        if (blob[6] != ALG_ID) throw IllegalArgumentException("unsupported algId: ${blob[6]}")

        val salt = blob.copyOfRange(7, 7 + SALT_LEN)
        val iv = blob.copyOfRange(23, 23 + IV_LEN)
        val encDekLen = ((blob[35].toInt() and 0xFF) shl 8) or (blob[36].toInt() and 0xFF)
        // encDek 最短 = dekIv(12) + GCM tag(16)；正文最短 = 空明文的 tag(16)
        require(encDekLen >= IV_LEN + GCM_TAG_BITS / 8) { "malformed encDekLen: $encDekLen" }
        require(blob.size >= HEADER_LEN + encDekLen + GCM_TAG_BITS / 8) {
            "blob truncated: encDekLen=$encDekLen size=${blob.size}"
        }

        val encDek = blob.copyOfRange(HEADER_LEN, HEADER_LEN + encDekLen)
        val body = blob.copyOfRange(HEADER_LEN + encDekLen, blob.size)
        val kek = deriveKek(password, salt)
        val dek = SecretKeySpec(
            gcmDecryptChecked(kek, encDek.copyOfRange(0, IV_LEN), encDek.copyOfRange(IV_LEN, encDek.size)),
            "AES",
        )
        return gcmDecryptChecked(dek, iv, body)
    }

    /** PBKDF2-HMAC-SHA256 派生 256bit 密钥材料。 */
    private fun pbkdf2(password: CharArray, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(password, salt, PBKDF2_ITERATIONS, KEY_BITS)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec)
    }

    private fun randomBytes(len: Int) = ByteArray(len).also { random.nextBytes(it) }

    private fun gcmEncrypt(key: SecretKey, iv: ByteArray, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(plain)
    }

    private fun gcmDecrypt(key: SecretKey, iv: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(data)
    }

    /** GCM 解密；校验失败（错口令/篡改同因）统一抛 WrongPassException。 */
    private fun gcmDecryptChecked(key: SecretKey, iv: ByteArray, data: ByteArray): ByteArray =
        try {
            gcmDecrypt(key, iv, data)
        } catch (_: AEADBadTagException) {
            throw WrongPassException()
        }
}
