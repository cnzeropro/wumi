package org.zero.wumi.sync.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.data.local.entity.SettingEntity

/**
 * 同步口令的静默存取：记住口令让同步全自动无感，换设备/密钥失效后要求重输（spec §1）。
 *
 * 口令明文永不直接落库——经 [KeystoreCipher]（Android Keystore 硬件密钥）加密后存 settings；
 * 设备克隆导致 Keystore 密钥不可用时静默降级为「未记住」。
 */
interface PassStore {
    /** 记住口令：密文落 settings，并轮换生成校验盐 + 口令校验值（本机自洽三元组，当前无跨端消费者，见 [AndroidPassStore]）。 */
    suspend fun save(password: CharArray)

    /** 取回记住的口令；未存或解密失败（Keystore 密钥失效等）返回 null，上层据此要求重输。 */
    suspend fun load(): CharArray?

    /** 忘记口令：清除密文与校验盐/校验值（「断开同步」用）。 */
    suspend fun clear()
}

/** Keystore 加密抽象：Android 实现薄壳走 AndroidKeyStore；JVM 测试用假实现隔离设备 API。 */
interface KeystoreCipher {
    /** 加密并编码为可落库字符串。 */
    fun encrypt(plain: ByteArray): String

    /** 解码并解密；密钥失效或密文损坏时抛异常（由调用方决定降级策略）。 */
    fun decrypt(stored: String): ByteArray
}

/**
 * [PassStore] 的应用实现：Keystore AES-256-GCM 加密口令 → settings `"syncPassEnc"`（Base64）。
 *
 * 本类仅依赖 [KeystoreCipher] + [SettingDao]（纯 JVM），Keystore 设备 API 全部隔离在
 * [AndroidKeystoreCipher] 薄壳内，三段逻辑可在 JVM 用假加密器全测。
 *
 * **盐隔离（T2 审查硬项）**：save 时轮换生成自有校验盐 [KEY_PASS_SALT]（settings 通道），
 * 配套落库口令校验值 [KEY_PASS_CHECK] = `CryptoEngine.passCheckValue(口令, 盐)`（成对写入；
 * 当前无消费者——manifest 校验值由 SyncEngine 以常量盐自行派生，不经此键）。该盐与 KEK 派生盐在结构上完全分离：
 *
 * - 生成点不同：本盐由 [AndroidPassStore] 的 SecureRandom 生成；KEK 盐只在
 *   `CryptoEngine.encrypt` 内部生成，不经任何参数出入该函数；
 * - 通道不同：本盐持久化于 settings 表；KEK 盐只随加密文件头（blob[7..23)）走，本地永不落库；
 * - 落库前 require：新盐须与上一枚不同（同盐重放 = RNG 失效征兆，save 直接抛错拒绝落库），
 *   且两通道无共同代码路径，不存在被同一盐值喂给 `passCheckValue` 与 `deriveKek` 的通路
 *   （若同盐，校验值即 KEK 本体，见 CryptoEngine.passCheckValue KDoc）。
 *
 * 盐每次 save 轮换：settings 中盐/校验值/密文三元组总是同一次 save 的产物，内部自洽；
 * 云端 manifest 比对用的是远端 manifest 自带的盐+校验值，与本地三元组无关（spec §3.2②）。
 *
 * 线程：[save] 的口令校验值派生（210k 迭代 PBKDF2）与 [load] 的 Keystore 解密固定跑在
 * [Dispatchers.Default]——调用方是设置页的主线程，在主线程执行会卡顿（2026-12-18 真机盲区排查发现）。
 */
class AndroidPassStore(
    private val settingDao: SettingDao,
    private val cipher: KeystoreCipher = AndroidKeystoreCipher(),
) : PassStore {

    override suspend fun save(password: CharArray) = withContext(Dispatchers.Default) {
        val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
        val previous = settingDao.get(KEY_PASS_SALT)?.let { Base64.getDecoder().decode(it) }
        require(!salt.contentEquals(previous)) { "passStoreSalt did not rotate on save" }

        val check = CryptoEngine.passCheckValue(password, salt)
        // 写入顺序：盐/校验值在前、密文殿后——任一步中断只留下「无密文」状态，
        // load() 返 null 走重输路径，不产生「密文在而校验对缺失」的半态
        settingDao.put(SettingEntity(KEY_PASS_SALT, Base64.getEncoder().encodeToString(salt)))
        settingDao.put(SettingEntity(KEY_PASS_CHECK, Base64.getEncoder().encodeToString(check)))
        settingDao.put(SettingEntity(KEY_SYNC_PASS_ENC, cipher.encrypt(String(password).toByteArray(Charsets.UTF_8))))
        Unit
    }

    override suspend fun load(): CharArray? = withContext(Dispatchers.Default) {
        val stored = settingDao.get(KEY_SYNC_PASS_ENC) ?: return@withContext null
        try {
            String(cipher.decrypt(stored), Charsets.UTF_8).toCharArray()
        } catch (e: Exception) {
            // Keystore 密钥失效/密文损坏：静默降级为未记住（不向 UI 泄漏失败细节）；
            // 取消属协程控制流，必须原样放行
            if (e is CancellationException) throw e
            null
        }
    }

    override suspend fun clear() {
        // 先清密文（秘密本体）再清盐/校验值；顺序中断最多留下无口令的盐对，load 仍为 null
        settingDao.delete(KEY_SYNC_PASS_ENC)
        settingDao.delete(KEY_PASS_SALT)
        settingDao.delete(KEY_PASS_CHECK)
    }

    companion object {
        /** settings 键：Keystore 加密后的口令（Base64），T10 设置页/断开同步引用。 */
        const val KEY_SYNC_PASS_ENC = "syncPassEnc"

        /** settings 键：口令校验盐（Base64，PassStore 自有通道，与 KEK 文件头盐无关）。 */
        const val KEY_PASS_SALT = "passStoreSalt"

        /**
         * settings 键：口令校验值（Base64 32B = passCheckValue(口令, passStoreSalt)）。
         *
         * 当前无消费者：SyncEngine 的 manifest 校验值用常量盐自行派生（passCheckOf），不经此键。
         * 不可直接拿它做跨设备比对——盐每次 save 随机轮换，两设备即使口令相同校验值也永不相等。
         */
        const val KEY_PASS_CHECK = "passCheck"

        private const val SALT_LEN = 16
    }
}

/**
 * [KeystoreCipher] 的 AndroidKeyStore 实现（薄壳，无 JVM 测试——设备 API，实机验收覆盖）。
 *
 * 密钥 `"wumi-pass-key"`：AES-256-GCM、无用户认证要求（后台同步需静默解密）、惰性生成
 * （首次加解密才触 Keystore I/O，进程启动装配零开销）。GCM 随机 IV 由系统生成、前置随密文存储。
 */
class AndroidKeystoreCipher : KeystoreCipher {

    private val key: SecretKey by lazy { getOrCreateKey() }

    override fun encrypt(plain: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ct = cipher.doFinal(plain)
        // 自描述格式：iv(12B) || GCM tag+密文（与 CryptoEngine blob 的 encDek 同款布局）
        return Base64.getEncoder().encodeToString(cipher.iv + ct)
    }

    override fun decrypt(stored: String): ByteArray {
        val all = Base64.getDecoder().decode(stored)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, all, 0, IV_LEN))
        return cipher.doFinal(all, IV_LEN, all.size - IV_LEN)
    }

    /** 已有则复用；缺失（首启/密钥库被清）则生成。密钥不出安全硬件，备份迁移不可携——失效即重输。 */
    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        private const val PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "wumi-pass-key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val IV_LEN = 12
    }
}
