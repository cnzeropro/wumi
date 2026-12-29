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

        /** put 的键按调用顺序记录——钉住 `setOffset` 两步落盘的先后。 */
        val putLog = mutableListOf<String>()

        override suspend fun get(key: String): String? = map[key]
        override fun observe(key: String): Flow<String?> = flowOf(map[key])
        override suspend fun put(e: SettingEntity) { putLog += e.key; map[e.key] = e.value }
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

    // ---- 严格单调（终审 I-1/I-3）：偏移跳变与系统钟回拨均不得使时间戳逆序 ----

    @Test
    fun now_stays_increasing_across_downward_offset_jump() = runTest {
        // 场景：设备钟比服务器快 10 分钟——首次成功同步采样后偏移从 0 跳变为 −10 分钟。
        // 跳变后对同一条记录的再次编辑若拿到更小的 updatedAt，MergeEngine 同设备时间序
        // 会判旧版本胜（较新编辑被静默撤销）
        var sys = 1_700_000_000_000L
        val np = NowProvider(systemClock = { sys })
        val first = np.now()

        np.setOffset(serverTimeMs = sys - 600_000, sampledAtMs = sys) // 偏移 −10 分钟

        val second = np.now()
        assertTrue("偏移向下跳变后仍大于上次返回: $second vs $first", second > first)
        // 之后若干次调用严格递增（钟未校正期间以 1ms 步幅停在最后已知的好时间上）
        val seq = listOf(second) + List(5) { np.now() }
        assertTrue("严格递增: $seq", seq.zipWithNext().all { (a, b) -> b > a })
    }

    @Test
    fun now_never_goes_backward_when_system_clock_steps_back() = runTest {
        var sys = 5_000_000L
        val np = NowProvider(systemClock = { sys })
        val before = np.now()

        sys -= 120_000 // 系统钟被回拨 2 分钟（NITZ/NTP/手动校正）且未重新对时

        val after = np.now()
        assertTrue("系统钟回拨后 now() 不倒退: $after vs $before", after > before)
    }

    @Test
    fun setOffset_persists_floor_and_restore_protects_fresh_instance() = runTest {
        // setOffset 先落盘下限、再落盘偏移：同一 DAO 的新实例（模拟重启）把系统钟回拨后
        // restore()，now() 不低于下限 + 1——两步落盘之间被杀也仍有下限在保护
        val dao = FakeSettingDao()
        var sys = 10_000L
        val np = NowProvider(dao, systemClock = { sys })
        np.now() // 下限 = 10_000
        np.setOffset(serverTimeMs = sys, sampledAtMs = sys) // 偏移 0，但下限已随之一并落盘
        assertEquals("下限随 setOffset 一并落盘", "10000", dao.map[KEY_NOW_FLOOR_MS])

        sys = 4_000L // 重启期间系统钟被回拨
        val restarted = NowProvider(dao, systemClock = { sys })
        restarted.restore()
        assertTrue("restore 后 now() 不低于下限 + 1", restarted.now() >= 10_001L)
    }

    @Test
    fun setOffset_persists_floor_before_offset() = runTest {
        // 两步落盘的先后不可换（终审复核的变异：先落偏移再落下限时其余用例全绿）。
        // 两步之间被杀：「下限已落、偏移还是旧值」→ 重启后下限仍在保护；反过来「新偏移已落、
        // 下限还是旧值」→ 偏移向下跳变后，重启以来的时间戳会穿透本次采样之前的写入
        val dao = FakeSettingDao()
        var sys = 10_000L
        val np = NowProvider(dao, systemClock = { sys })
        np.now()

        np.setOffset(serverTimeMs = sys - 600_000, sampledAtMs = sys) // 偏移 −10 分钟

        assertEquals(listOf(KEY_NOW_FLOOR_MS, KEY_CLOCK_OFFSET_MS), dao.putLog)
    }

    @Test
    fun persistFloor_restored_into_fresh_instance() = runTest {
        val dao = FakeSettingDao()
        var sys = 100_000L
        val np = NowProvider(dao, systemClock = { sys })
        val last = np.now()

        np.persistFloor() // 退后台落盘

        sys = 1L // 应用未运行期间系统钟被回拨
        val restarted = NowProvider(dao, systemClock = { sys })
        restarted.restore()
        assertTrue("重启后 now() 仍高于退后台前的最后返回: ${restarted.now()}", restarted.now() > last)
    }

    @Test
    fun restore_never_lowers_in_memory_floor() = runTest {
        val dao = FakeSettingDao()
        var sys = 1_000L
        val np = NowProvider(dao, systemClock = { sys })
        np.now() // 内存下限 1_000（尚未落盘）
        dao.map[KEY_NOW_FLOOR_MS] = "5" // 持久化值更小（陈旧记录）

        np.restore()

        sys = 900L
        assertTrue("内存下限不被更小的持久化值调低", np.now() >= 1_001L)
    }
}
