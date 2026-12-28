package org.zero.wumi.sync.engine

/**
 * 同步本机进度态的 settings 键（v0.4 manifest v2）。独立于 [SyncEngine] 放顶层常量，
 * 供设置页与 [org.zero.wumi.data.backup.BackupManager] 引用而不依赖引擎重类。
 *
 * 均为设备本地态：不入备份/导出（BackupManager 的本机态键过滤）。断开同步或换仓库时由
 * 设置页清除 **consumedShards/seenSnapshots 两键**（上一个仓库的消费进度对新仓库没有意义）；
 * 两个例外保留——[KEY_RECONCILE_PENDING] 是对云端仓库的义务，与本地数据、与是否仍连着它
 * 无关，履行完毕自行解除；[KEY_PUSH_SEQ] 是设备级单调计数，**永不回退清除**（spec §1.2、
 * §1.7）：清掉后重连从头计数，片名唯一性就只剩随机后缀在兜底，而分片是裸 PUT——同名即
 * 覆盖别人可能还没拉到的旧片。引擎未装配 settings（旧测试直构造）时不持久化，行为退化
 * 为每次全量重拉。
 */

/** 本机已完整消费的分片路径集合（JSON 数组 `List<String>`，仓内相对路径）。 */
const val KEY_CONSUMED_SHARDS = "consumedShards"

/** 本机已应用过的快照路径集合（JSON 数组 `List<String>`，仓内相对路径）。 */
const val KEY_SEEN_SNAPSHOTS = "seenSnapshots"

/**
 * 本机分片命名计数（十进制整数字符串，单调递增）：每次打包分片 +1 后写回。
 * 恢复旧备份会让计数回退，片名的 64 位随机后缀兜底唯一性（见 [SyncEngine]）；
 * 断开同步、换仓库时**同样保留**——计数与连着哪个仓库无关，回退只会放大撞名风险。
 */
const val KEY_PUSH_SEQ = "pushSeq"

/**
 * 对账义务标志（"true"/"false"）：记录本机对云端清单做过一次无法区分「真创建」与「覆盖」的
 * 写入（首初始化的 create-only 盲写，覆盖型服务器上两者不可分辨）。必须等目录对账完成——
 * 清单外文件全部重新登记或确认无法登记——才能清除；会话失败（冲突超限等）时保持 true，
 * 下次会话继续对账。**断开同步、换仓库时同样保留**（是对云端仓库的义务，与本地数据、
 * 与是否仍连着它无关）；义务未了时即使 outbox 为空也会在回前台触发点排期一次同步。
 */
const val KEY_RECONCILE_PENDING = "reconcilePending"
