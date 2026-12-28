package org.zero.wumi.sync.realcloud

import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.zero.wumi.sync.backend.InMemoryWebDav

/**
 * 剧本 harness 的常规全量保底（Task 9 C）：用 [InMemoryWebDav] 跑会改变清单形态的剧本
 * （R1 / R2 / R3 / R4），保证 [CloudScenarios] 的剧本逻辑**及其预期**始终被编译与执行——
 * 真云路径（[RealCloudScenariosTest]）无凭据时整类跳过，没有这层保底，harness 只在被
 * 「真云启用」时才第一次运行。
 *
 * 真云首跑的教训：R2、R3 起初不在保底之列，它们的预期（记录数、压实触发点）从未被执行过，
 * 第一次真跑两条都红在预期本身而不是引擎上（记录数写死成 3、压实点算错一片）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudScenariosHarnessTest {

    @Test
    fun r1_dual_device_visibility_on_inmemory() = runTest(timeout = 120.seconds) {
        val out = scenarioR1(CloudEnv(InMemoryWebDav()))
        assertEquals("A 应见全部 4 笔", 4, out.aTxCount)
        assertEquals("B 应见全部 4 笔", 4, out.bTxCount)
        assertEquals(2, out.devicesRegistered)
        assertTrue(out.outboxesEmpty)
        assertTrue(out.rowIdsEqual)
    }

    @Test
    fun r2_blind_write_reconciles_on_overwrite_server() = runTest(timeout = 180.seconds) {
        // 开关打开 = 坚果云行为：create-only 对已存在文件照常覆盖并返回 Ok（真云实测）
        val out = scenarioR2(CloudEnv(InMemoryWebDav().apply { createOverwritesExisting = true }))
        assertEquals("覆盖型服务器上 create-only 写入照常成功", "Ok", out.createOnlyPut)
        assertEquals("B 会话成功", "Success", out.bSession)
        assertEquals("C 会话成功", "Success", out.cSession)
        assertEquals("全新设备看到 A 与 B 的全部记录", out.expectedTxCount, out.cTxCount)
        assertEquals(2, out.cAccountCount)
        assertTrue(out.cSeesA)
        assertTrue(out.cSeesB)
    }

    @Test
    fun r3_compaction_fires_right_past_threshold_on_inmemory() = runTest(timeout = 180.seconds) {
        val out = scenarioR3(CloudEnv(InMemoryWebDav()))
        assertEquals(12, out.sessionsOk)
        assertEquals("跨过阈值的那次会话即压实", 0, out.shardsAtThresholdCrossing)
        assertEquals(1, out.shardsAfter)
        assertEquals(1, out.snapshotsAfter)
        assertEquals(12, out.freshDeviceTxCount)
    }

    @Test
    fun r4_stale_etag_retry_converges_on_inmemory() = runTest(timeout = 120.seconds) {
        val out = scenarioR4(CloudEnv(InMemoryWebDav()))
        assertTrue(out.conflictInjected)
        assertEquals("B 会话收敛成功", "Success", out.bSession)
        assertTrue(out.aHasB)
        assertTrue(out.bHasA)
        assertTrue(out.outboxesEmpty)
    }
}
