package org.zero.wumi.sync.crypto

import java.util.Base64
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.data.local.entity.SettingEntity

/** 内存假 SettingDao：仅驱动 PassStore 逻辑，不建 Room。 */
private class MemSettingDao : SettingDao {
    val map = LinkedHashMap<String, String>()

    override suspend fun get(key: String): String? = map[key]

    override fun observe(key: String): Flow<String?> = flowOf(map[key])

    override suspend fun put(e: SettingEntity) {
        map[e.key] = e.value
    }

    override suspend fun allForBackup(): List<SettingEntity> = map.map { (k, v) -> SettingEntity(k, v) }

    override suspend fun delete(key: String) {
        map.remove(key)
    }
}

/** 假 Keystore 加密器（按任务裁决：Base64 + 前缀标记模拟），并模拟密文失效场景。 */
private class FakeKeystoreCipher : KeystoreCipher {
    override fun encrypt(plain: ByteArray): String = PREFIX + Base64.getEncoder().encodeToString(plain)

    override fun decrypt(stored: String): ByteArray {
        require(stored.startsWith(PREFIX)) { "bad prefix" }
        return Base64.getDecoder().decode(stored.removePrefix(PREFIX))
    }

    companion object {
        const val PREFIX = "fakeenc:"
    }
}

class PassStoreTest {
    @Test fun save_then_load_round_trip() = runTest {
        val store = AndroidPassStore(MemSettingDao(), FakeKeystoreCipher())
        val password = "正-确 horse 🔑".toCharArray()
        store.save(password)
        // CharArray 等值须 assertArrayEquals（JUnit4 对数组只比引用，同 T2 踩坑）
        assertArrayEquals(password, store.load())
    }

    @Test fun load_before_save_returns_null() = runTest {
        assertNull(AndroidPassStore(MemSettingDao(), FakeKeystoreCipher()).load())
    }

    @Test fun clear_removes_all_pass_keys_and_load_returns_null() = runTest {
        val dao = MemSettingDao()
        val store = AndroidPassStore(dao, FakeKeystoreCipher())
        store.save("pw".toCharArray())
        store.clear()
        assertNull(store.load())
        // 密文与盐/校验值一并清除，不留残余口令痕迹
        assertFalse(dao.map.containsKey(AndroidPassStore.KEY_SYNC_PASS_ENC))
        assertFalse(dao.map.containsKey(AndroidPassStore.KEY_PASS_SALT))
        assertFalse(dao.map.containsKey(AndroidPassStore.KEY_PASS_CHECK))
    }

    @Test fun undecryptable_stored_value_returns_null_silently() = runTest {
        val dao = MemSettingDao()
        val store = AndroidPassStore(dao, FakeKeystoreCipher())
        store.save("pw".toCharArray())
        // 模拟 Keystore 密钥失效（设备克隆/整机迁移）后密文不可解：静默返 null，上层要求重输。
        // 值须真正让 decrypt 抛异常（%%% 非法 Base64 → 解码即抛）；曾用 "AAAA"——那是合法
        // Base64（3 个 NUL 字节），假加密器解出乱码字符数组而非异常，测试就没测到降级路径
        dao.map[AndroidPassStore.KEY_SYNC_PASS_ENC] = FakeKeystoreCipher.PREFIX + "%%%"
        assertNull(store.load())
    }

    @Test fun save_twice_rotates_pass_store_salt() = runTest {
        val dao = MemSettingDao()
        val store = AndroidPassStore(dao, FakeKeystoreCipher())
        store.save("pw".toCharArray())
        val salt1 = Base64.getDecoder().decode(dao.map[AndroidPassStore.KEY_PASS_SALT])
        store.save("pw".toCharArray())
        val salt2 = Base64.getDecoder().decode(dao.map[AndroidPassStore.KEY_PASS_SALT])
        // 每次落库前强制换盐（落库 require 两盐不同的正向路径）：盐不轮换 = RNG 失效征兆，save 须直接抛
        assertFalse(salt1.contentEquals(salt2))
    }

    @Test fun pass_store_salt_isolated_from_kek_header_salt() = runTest {
        // T2 审查硬项：passCheck 存储用盐必须与 KEK 派生盐独立生成且不同。
        // 结构保证：passStoreSalt 由 PassStore 自产自管（settings 通道）；
        // kekSalt 只在 CryptoEngine.encrypt 内部生成、只随加密文件头走，对 PassStore 不可见。
        // 本测试对两通道做实证断言，防将来重构把两盐合流。
        val dao = MemSettingDao()
        val store = AndroidPassStore(dao, FakeKeystoreCipher())
        val password = "pw".toCharArray()
        store.save(password)

        val storedSalt = Base64.getDecoder().decode(dao.map[AndroidPassStore.KEY_PASS_SALT])
        val storedCheck = Base64.getDecoder().decode(dao.map[AndroidPassStore.KEY_PASS_CHECK])
        // ① 自有盐 16B，且校验值与盐成对、可由当前口令复算
        assertEquals16(storedSalt)
        assertArrayEquals(CryptoEngine.passCheckValue(password, storedSalt), storedCheck)

        // ② KEK 盐：模拟一次真实文件加密，取文件头 [7..23) 的派生盐
        val blob = CryptoEngine.encrypt("body".toByteArray(), password)
        val kekSalt = blob.copyOfRange(7, 23)
        assertFalse("passStoreSalt 不得与 KEK 文件头盐相同", storedSalt.contentEquals(kekSalt))

        // ③ 隔离的意义（T2 KDoc）：盐不同 ⇒ 校验值 ≠ KEK 本体
        assertFalse(
            CryptoEngine.passCheckValue(password, storedSalt).toList() ==
                CryptoEngine.deriveKek(password, kekSalt).encoded.toList(),
        )
    }

    private fun assertEquals16(salt: ByteArray) {
        assert(salt.size == 16) { "salt size ${salt.size}" }
    }

    /** 记录每次加解密所在线程的假加密器（Base64 往返，行为与 FakeKeystoreCipher 等价）。 */
    private class ThreadRecordingCipher : KeystoreCipher {
        val threads = java.util.concurrent.CopyOnWriteArrayList<String>()
        private fun note() { threads += Thread.currentThread().name }

        override fun encrypt(plain: ByteArray): String { note(); return Base64.getEncoder().encodeToString(plain) }
        override fun decrypt(stored: String): ByteArray { note(); return Base64.getDecoder().decode(stored) }
    }

    /**
     * 口令存取的加解密不得在调用方线程执行：save 要做一次 210k 迭代的 PBKDF2 派生，load 要走
     * Keystore，调用方是设置页的主线程（2026-12-18 真机盲区排查发现）。
     */
    @Test fun crypto_runs_off_the_caller_thread() = runTest {
        val cipher = ThreadRecordingCipher()
        val store = AndroidPassStore(MemSettingDao(), cipher)
        val caller = Thread.currentThread().name

        store.save("pw".toCharArray())
        store.load()

        org.junit.Assert.assertTrue("save 与 load 各应触发加解密", cipher.threads.size >= 2)
        org.junit.Assert.assertTrue("加解密不得在调用方线程执行：${cipher.threads}", cipher.threads.none { it == caller })
    }
}
