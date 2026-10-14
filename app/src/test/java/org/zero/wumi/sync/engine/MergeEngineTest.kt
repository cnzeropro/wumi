package org.zero.wumi.sync.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.zero.wumi.data.local.entity.SyncMeta
import kotlin.random.Random

/**
 * MergeEngine LWW 合并决策测试：带外时间决胜 / 带内字典序决胜 / 墓碑胜出即删 /
 * 乱序 1000 条确定性（spec §10 原文：同一变更集、两种顺序、终态一致）。
 */
class MergeEngineTest {
    private val base = 1_700_000_000_000L
    private val id = "01900000-0000-7000-8000-000000000001"

    /** 测试专用最小同步行：只承载 SyncMeta 五基因，屏蔽业务字段噪音。 */
    private data class MergeRow(
        override val id: String,
        override val createdAt: Long,
        override val updatedAt: Long,
        override val deletedAt: Long?,
        override val deviceId: String,
    ) : SyncMeta

    private fun row(
        updatedAt: Long,
        deletedAt: Long? = null,
        deviceId: String = "dev-a",
    ) = MergeRow(id = id, createdAt = base, updatedAt = updatedAt, deletedAt = deletedAt, deviceId = deviceId)

    @Test
    fun remote_newer_beyond_skew_wins() {
        val local = row(updatedAt = base, deviceId = "dev-a")
        val remote = row(updatedAt = base + MergeEngine.SKEW_MS + 1, deviceId = "dev-a")
        assertEquals(remote, MergeEngine.merge(local, remote))
    }

    @Test
    fun local_newer_beyond_skew_wins() {
        val local = row(updatedAt = base + MergeEngine.SKEW_MS + 1, deviceId = "dev-a")
        val remote = row(updatedAt = base, deviceId = "dev-b")
        assertEquals(local, MergeEngine.merge(local, remote))
    }

    @Test
    fun tie_within_skew_resolves_by_device_id() {
        val localA = row(updatedAt = base, deviceId = "dev-a")

        // 带内同刻：remote 字典序大 → remote 胜；remote 字典序小 → local 守住
        val remoteB = row(updatedAt = base, deviceId = "dev-b")
        assertEquals(remoteB, MergeEngine.merge(localA, remoteB))
        val localB = row(updatedAt = base, deviceId = "dev-b")
        val remoteA = row(updatedAt = base, deviceId = "dev-a")
        assertEquals(localB, MergeEngine.merge(localB, remoteA))

        // 恰好 ±SKEW_MS 边界仍属模糊区（裁决用严格不等号）
        val remoteAtUpperEdge = row(updatedAt = base + MergeEngine.SKEW_MS, deviceId = "dev-b")
        assertEquals(remoteAtUpperEdge, MergeEngine.merge(localA, remoteAtUpperEdge))
    }

    @Test
    fun tombstone_win_removes_row() {
        // 带外更新的墓碑 → 本地行删除
        val local = row(updatedAt = base, deviceId = "dev-a")
        val newerTomb = row(
            updatedAt = base + MergeEngine.SKEW_MS + 1,
            deletedAt = base + MergeEngine.SKEW_MS + 1,
            deviceId = "dev-a",
        )
        assertNull(MergeEngine.merge(local, newerTomb))

        // 带内字典序大的墓碑 → 同样删除
        val localA = row(updatedAt = base, deviceId = "dev-a")
        val tombB = row(updatedAt = base, deletedAt = base, deviceId = "dev-b")
        assertNull(MergeEngine.merge(localA, tombB))

        // 墓碑不豁免 LWW：local 更新时旧墓碑无效
        val newerLocal = row(updatedAt = base + MergeEngine.SKEW_MS + 1, deviceId = "dev-a")
        val oldTomb = row(updatedAt = base, deletedAt = base, deviceId = "dev-b")
        assertEquals(newerLocal, MergeEngine.merge(newerLocal, oldTomb))
    }

    @Test
    fun same_device_within_skew_newer_version_wins_regardless_of_order() {
        // T7 审查裁决 A：同设备 = 同一编辑流，带内不再比 deviceId（自己不可能比自己大），
        // 改比 updatedAt——V2 胜 V1 且不随传入顺序翻转（消灭边界 (a) 的顺序依赖）
        val v1 = row(updatedAt = base, deviceId = "dev-a")
        val v2 = row(updatedAt = base + 5_000L, deviceId = "dev-a") // 带内 5s
        assertEquals(v2, MergeEngine.merge(v1, v2)) // 正序：旧 local + 新 remote → 新胜
        assertEquals(v2, MergeEngine.merge(v2, v1)) // 逆序：新 local + 旧 remote → 旧不翻盘
    }

    @Test
    fun same_device_tombstone_resolves_by_recency() {
        // 同设备墓碑同样走时间序：新墓碑胜、旧墓碑败，与传入顺序无关
        val live = row(updatedAt = base + 5_000L, deviceId = "dev-a")
        val newerTomb = row(updatedAt = base + 6_000L, deletedAt = base + 6_000L, deviceId = "dev-a")
        assertNull(MergeEngine.merge(live, newerTomb)) // 正序：新墓碑删除本地行
        assertEquals(newerTomb, MergeEngine.merge(newerTomb, live)) // 逆序：墓碑守住，活行不复活
        // 旧墓碑不豁免：更新的活行胜出
        val newerLive = row(updatedAt = base + 7_000L, deviceId = "dev-a")
        assertEquals(newerLive, MergeEngine.merge(newerTomb, newerLive))
    }

    @Test
    fun local_null_remote_tombstone_yields_null() {
        // 本地无行 + 远端存活 → 插入远端
        val liveRemote = row(updatedAt = base, deviceId = "dev-b")
        assertEquals(liveRemote, MergeEngine.merge(null, liveRemote))
        // 本地无行 + 远端墓碑 → 无需插入
        val tombRemote = row(updatedAt = base, deletedAt = base, deviceId = "dev-b")
        assertNull(MergeEngine.merge(null, tombRemote))
    }

    @Test
    fun out_of_order_1000_deterministic() {
        val rnd = Random(42) // 固定 seed 保证可复现
        val idCount = 250
        val ops = mutableListOf<MergeRow>()
        for (i in 0 until idCount) {
            val rowId = "01900000-0000-7000-8000-" + i.toString().padStart(12, '0')
            val anchor = base + rnd.nextLong(86_400_000L) // 宽范围：一天内随机锚点（秒级粗粒度）
            val otherDev = if (rnd.nextBoolean()) "dev-a" else "dev-b"
            if (rnd.nextDouble() < 0.3) {
                // 墓碑谱系（约 30% 操作）：4 个全墓碑、带外间隔——旧墓碑不可能压过新行，保证乱序收敛
                for (k in 0 until 4) {
                    val t = anchor + k * 60_000L
                    ops += MergeRow(rowId, anchor, t, t, otherDev)
                }
            } else {
                // 活跃谱系：v0/v1 同模糊区（异设备，走字典序决胜）；v2/v3 带外演进（走时间决胜）
                val t0 = anchor
                val t1 = anchor + 1 + rnd.nextLong(20_000L) // 与 t0 差 <30s，真实带内碰撞
                val t2 = anchor + 90_000L + rnd.nextLong(10_000L)
                val t3 = anchor + 190_000L + rnd.nextLong(10_000L)
                ops += MergeRow(rowId, anchor, t0, null, otherDev)
                ops += MergeRow(rowId, anchor, t1, null, if (otherDev == "dev-a") "dev-b" else "dev-a")
                ops += MergeRow(rowId, anchor, t2, null, if (rnd.nextBoolean()) "dev-a" else "dev-b")
                ops += MergeRow(rowId, anchor, t3, null, if (rnd.nextBoolean()) "dev-a" else "dev-b")
            }
        }
        assertEquals(1000, ops.size)

        // 同一变更集：设备 A 按原始顺序合并，设备 B 乱序合并
        fun fold(sequence: List<MergeRow>): Map<String, MergeRow> {
            val state = mutableMapOf<String, MergeRow>()
            for (op in sequence) {
                val merged = MergeEngine.merge(state[op.id], op)
                if (merged == null) state.remove(op.id) else state[op.id] = merged
            }
            return state
        }
        val inOrder = fold(ops)
        val outOfOrder = fold(ops.shuffled(Random(43)))

        assertEquals(inOrder, outOfOrder)
        assertTrue("tombstone lineages must prune ids", inOrder.size < idCount)
        assertTrue("live lineages must survive", inOrder.isNotEmpty())
    }
}
