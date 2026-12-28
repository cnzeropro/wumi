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
 * 剧本 harness 的常规全量保底（Task 9 C）：用 [InMemoryWebDav] 跑 R1 与 R4 两条剧本，
 * 保证 [CloudScenarios] 的剧本逻辑始终被编译与执行——真云路径（[RealCloudScenariosTest]）
 * 无凭据时整类跳过，没有这层保底，harness 只在被「真云启用」时才第一次运行。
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
    fun r4_stale_etag_retry_converges_on_inmemory() = runTest(timeout = 120.seconds) {
        val out = scenarioR4(CloudEnv(InMemoryWebDav()))
        assertTrue(out.conflictInjected)
        assertEquals("B 会话收敛成功", "Success", out.bSession)
        assertTrue(out.aHasB)
        assertTrue(out.bHasA)
        assertTrue(out.outboxesEmpty)
    }
}
