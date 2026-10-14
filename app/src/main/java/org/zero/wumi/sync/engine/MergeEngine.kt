package org.zero.wumi.sync.engine

import org.zero.wumi.data.local.entity.SyncMeta

/**
 * LWW（Last-Writer-Wins）合并决策纯函数（spec §6 同步引擎）。
 *
 * 无状态、无 IO：不触碰 DB 与时钟，全部裁决依据只来自两行的 SyncMeta 五基因。
 * 三级裁决：带外按 updatedAt 新者胜；带内（±30s 模糊区，时钟不可信）按 deviceId 字典序大者胜；
 * 墓碑一旦在 LWW 中胜出即代表删除。
 */
object MergeEngine {
    /** 模糊区宽度 30s：双设备时钟漂移容忍带，带内不信任时间戳先后，改用 deviceId 决胜保确定性。 */
    const val SKEW_MS = 30_000L

    /**
     * 将远端行合并进本地，返回值语义由调用方执行：
     * - 返回实体：本地应 upsert 该实体（可能是 local 原样，表示远端未胜出）；
     * - 返回 null：本地应删除该行——墓碑胜出，或本地无行且远端已删（无需插入）。
     */
    fun <T : SyncMeta> merge(local: T?, remote: T): T? =
        when {
            local == null -> if (remote.deletedAt != null) null else remote
            else -> when {
                remote.updatedAt > local.updatedAt + SKEW_MS -> if (remote.deletedAt != null) null else remote
                remote.updatedAt < local.updatedAt - SKEW_MS -> local
                else -> if (remote.deviceId > local.deviceId) (if (remote.deletedAt != null) null else remote) else local
            }
        }
}
