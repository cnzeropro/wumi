package org.zero.wumi.time

import kotlin.math.abs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.data.local.entity.SettingEntity

/**
 * NowProvider 纯 JVM 单测（内存 [SettingDao] 假实现）：
 * 默认偏移 0 / 采样偏移定义（server − sampledAt）与 now() 校正 / settings 持久化读回。
 */
class NowProviderTest {

    /** 内存键值假实现：put/get 即 Map；observe 未被 NowProvider 使用，返回单次当前值流。 */
    private class FakeSettingDao : SettingDao {
        val map = mutableMapOf<String, String>()
        override suspend fun get(key: String): String? = map[key]
        override fun observe(key: String): Flow<String?> = flowOf(map[key])
        override suspend fun put(e: SettingEntity) { map[e.key] = e.value }
        override suspend fun allForBackup(): List<SettingEntity> = map.map { (k, v) -> SettingEntity(k, v) }
        override suspend fun delete(key: String) { map.remove(key) }
    }

    @Test
    fun default_offset_is_zero_and_now_tracks_system_time() {
        val np = NowProvider()
        assertEquals(0L, np.offset())
        // 未采样时 now() 与系统时间差 < 1s（容忍两次取样的执行间隙）
        assertTrue(abs(np.now() - System.currentTimeMillis()) < 1_000)
    }

    @Test
    fun setOffset_shifts_now_by_server_minus_sampled_and_persists() = runTest {
        val dao = FakeSettingDao()
        val np = NowProvider(dao)
        val sampledAt = System.currentTimeMillis() - 60_000

        np.setOffset(serverTimeMs = 1_700_000_000_000, sampledAtMs = sampledAt)

        // 偏移定义本身：server − sampledAt（精确等值，无抖动）
        assertEquals(1_700_000_000_000L - sampledAt, np.offset())
        // now() = 系统时间 + 偏移 ≈ server + 60s（±2s 容采样后的执行抖动；
        // 简报期望的「≈ 系统时间 + 60s」即 server ≈ 系统时间时的特例）
        assertTrue(abs(np.now() - (1_700_000_000_000L + 60_000L)) <= 2_000)
        // 注入 dao 时偏移落 settings（restore() 读回的依据）
        assertEquals((1_700_000_000_000L - sampledAt).toString(), dao.map[KEY_CLOCK_OFFSET_MS])
    }

    @Test
    fun restore_reads_persisted_offset_into_fresh_instance() = runTest {
        val dao = FakeSettingDao()
        val writer = NowProvider(dao)
        val sampledAt = System.currentTimeMillis()
        writer.setOffset(serverTimeMs = sampledAt + 120_000, sampledAtMs = sampledAt)
        assertEquals(120_000L, writer.offset())

        // 模拟进程重启：新实例内存偏移清零，restore() 从 settings 读回
        val restarted = NowProvider(dao)
        assertEquals(0L, restarted.offset())
        restarted.restore()
        assertEquals(120_000L, restarted.offset())
    }

    @Test
    fun restore_without_persisted_record_keeps_zero() = runTest {
        val np = NowProvider(FakeSettingDao())
        np.restore()
        assertEquals(0L, np.offset())
    }
}
