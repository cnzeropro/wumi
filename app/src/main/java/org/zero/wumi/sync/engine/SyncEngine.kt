package org.zero.wumi.sync.engine

import androidx.room.withTransaction
import android.util.Log
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.data.local.entity.AccountEntity
import org.zero.wumi.data.local.entity.CategoryEntity
import org.zero.wumi.data.local.entity.CurrencyEntity
import org.zero.wumi.data.local.entity.OutboxEntity
import org.zero.wumi.data.local.entity.SettingEntity
import org.zero.wumi.data.local.entity.SyncMeta
import org.zero.wumi.data.local.entity.TransactionEntity
import org.zero.wumi.di.ApplicationScope
import org.zero.wumi.di.DeviceId
import org.zero.wumi.di.KEY_LAST_SYNC_AT
import org.zero.wumi.di.KEY_SYNC_URL
import org.zero.wumi.sync.backend.FileWithEtag
import org.zero.wumi.sync.backend.PutResult
import org.zero.wumi.sync.backend.RemoteFile
import org.zero.wumi.sync.backend.ServerBusyException
import org.zero.wumi.sync.backend.SyncBackend
import org.zero.wumi.time.NowProvider
import org.zero.wumi.sync.crypto.CryptoEngine
import org.zero.wumi.sync.crypto.PassStore
import org.zero.wumi.sync.crypto.WrongPassException

/**
 * 全量快照（压实与首初始化共用）：本机当前全表行的 [OpEntity] 集，云端单独成文件。
 *
 * 快照与 ops 分片同一行格式，消费侧经同一 LWW 升序回放合并——新设备先应用清单快照
 * 再消费余片（或混合同轮回放），天然收敛。
 */
@Serializable
private data class Snapshot(val entities: List<OpEntity>)

/** 目录对账发现的「清单外文件」：仓内相对路径（对账义务方重新登记的候选）。 */
private data class UnlistedFiles(val shards: List<String>, val snapshots: List<String>)

/**
 * 对时采样包装（v0.4 采样点紧贴响应，spec §3）：每个后端调用**正常返回后**检查
 * [inner] 的 `lastServerTimeMs`，值与上次采到的**不同**才记录样本 `(serverMs, 本机收到时刻)`。
 *
 * 为什么逐响应采样：v0.4 会话的最后一个响应之后还有解密清单的一整次 PBKDF2 与收尾事务，
 * 若等到会话结束才取本机时刻，这些耗时全被算进偏移（偏移系统性偏小）。
 *
 * 为什么值变化守卫：404/412 等不刷新 `Date` 头的响应不会更新 `lastServerTimeMs`——没有
 * 守卫会把**旧服务器时间**配上**新时刻**，同样污染偏移；值变了才说明这是新样本。
 * 抛异常的调用不采样（无完整响应）。`sampledAt` 用真实墙钟而非注入 clock：采样度量的是
 * 本机系统钟与服务器钟的偏差，测试冻结的假时钟不得污染偏移。
 */
private class SamplingBackend(private val inner: SyncBackend) : SyncBackend by inner {

    /** 上次采到的服务器时间（值变化守卫的记忆）。 */
    private var lastSampledServerMs: Long? = null

    /** 最后记录的样本 `(服务器时间, 本机收到时刻)`；尚无样本为 null，供会话结束落盘。 */
    var lastSample: Pair<Long, Long>? = null
        private set

    override suspend fun get(path: String): FileWithEtag? = inner.get(path).also { sample() }

    override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult =
        inner.put(path, bytes, ifMatch).also { sample() }

    override suspend fun list(path: String): List<RemoteFile> = inner.list(path).also { sample() }

    override suspend fun mkdir(path: String) {
        inner.mkdir(path)
        sample()
    }

    private fun sample() {
        val serverMs = inner.lastServerTimeMs ?: return
        if (serverMs != lastSampledServerMs) {
            lastSampledServerMs = serverMs
            lastSample = serverMs to System.currentTimeMillis()
        }
    }
}

/**
 * 同步会话引擎（v0.4 manifest v2）：本地 Room 唯一真相源不变，云端只存密文分片。
 *
 * 模型原则：**唯一性靠命名保证（物理上不可能覆盖），一致性只依赖 manifest 的 If-Match
 * 比对交换**。坚果云对已存在文件的 `If-None-Match: *` 返回 204 照常覆盖（实测），
 * 「仅创建」语义不存在，v0.3 依赖它的一切保证（同号分片不互踩、并发首初始化不互清）
 * 在这类服务器上不成立。
 *
 * 会话流程（单一路径，首初始化不设特殊收尾）：
 * ① GET manifest；不存在 → 首初始化：建目录，快照与 outbox 分片一律唯一名**裸 PUT**
 *   （名字含设备前缀 + 本机计数 + 随机后缀，物理不可覆盖），随后 create-only 试写清单；
 * ② 读到清单 → 解码 → 版本门禁**双向**（`repoVersion != [REPO_VERSION]` 一律拒绝且不拉取、
 *   不上传、不改云端：更旧提示清空后重新同步，更新提示升级 App——更高版本放行会让本机把它不
 *   认识的表 / 字段以降级形态固化进快照与清单，spec §1.3）→ passCheck 口令闸；
 * ③ 对账（仅负有义务时，见 [KEY_RECONCILE_PENDING]）：列 ops/ 与 snapshots/ 目录，清单之外
 *   的文件 = 可能被本机盲写抹掉的登记，重新登记回清单；
 * ④ 拉取合并：清单片 ∪ 对账孤儿 − 本机已见集合 − 已放弃文件 − 本会话已失败文件（并排除
 *   本会话自己刚推的片）逐片做「GET → 解密 → 全部实体解码」整片判定，任一步失败即本会话
 *   读取失败：不应用、不记账、计一次失败（每文件每会话至多一次，累计 [MAX_READ_FAILURES]
 *   次放弃，spec §4）；全部通过才以已解码实体做同 id 多版本按 (updatedAt, deviceId) 升序
 *   LWW 合并入 Room——合并入库、已见记账与失败计数同一事务；
 * ⑤ 未注册即广播：devices 不含本机（登记被盲写抹掉、云端清空重建/换仓库）→ 本次会话上传
 *   一份全量快照，本机数据经 LWW 重新进入同步线（见 [runSession] 不变式 4）；
 * ⑥ 推送：outbox 未打包行按 (entityType, recordId) 去重取当前行 → ≤500 条/片唯一名裸 PUT，
 *   **不删 outbox**；
 * ⑦ 清单登记：next = 读到的清单 + 已并入本机的孤儿 + 本会话新片/快照 + 本机设备注册；
 *   next == manifest → 读即确认；否则 If-Match CAS 写回，Conflict 回①重拉重放（≤3 轮防活锁）；
 * ⑧ finalize（读即确认与 CAS 成功两条出口共用）：**登记成功后才删 outbox**，同事务把新片
 *   并入 consumedShards、快照并入 seenSnapshots、按「是否仍有未能登记的孤儿」落盘对账义务；
 * ⑨ 压实：独立「读-判定-写」周期（见 [compactIfNeeded]），前置三条——片数超限、清单分片
 *   全部已在本机 consumedShards **或已放弃**、清单快照全部已在 seenSnapshots **或已放弃**
 *   （放弃 = 对所有设备同样不可读，视为已了结，spec §4）——任一不成立不压实，
 *   防止把拉不到的数据从同步线上抹掉。
 *
 * **LWW 三理论边界与防线**（T7 审查裁决 A 强制落地）：
 * - (a) 双设备带内乱序依赖：消费侧对同 id 多版本**按 updatedAt 升序**（次级 deviceId 升序）排序回放，
 *   消灭传入顺序对终态的影响；
 * - (b) 双设备同刻带内碰撞：跨设备 deviceId 字典序决胜（MergeEngine 原有语义）；
 *   同设备（deviceId 相等 = 同一编辑流）改按 updatedAt 时间序（[MergeEngine] 语义修正），
 *   同设备 V2/V1 不再随顺序翻转；
 * - (c) ≥3 设备带内链环（A、B、C 同模糊区循环覆盖）：升序回放使带内链环收敛为
 *   「(updatedAt, deviceId) 字典序最大」的终态，任意设备任意顺序一致。
 *   **家庭共享（≥3 设备高频并写）上线前需重审 (c)** 的语义合理性。
 *
 * 边界补充：本地保留全部墓碑（merge 返回 null 时以墓碑行 upsert 落库而非物理删），
 * 使后续到达的更旧活行仍会被本地墓碑压制——30 天物理清理属生产态治理，不在本引擎。
 *
 * 本机进度态（settings 六键，均设备本地、不入备份）：[KEY_CONSUMED_SHARDS] /
 * [KEY_SEEN_SNAPSHOTS]（已消费片/已应用快照的路径集合；恢复备份后由 BackupManager 归零——
 * 数据回滚后进度即假）、[KEY_PUSH_SEQ]（分片命名计数）、[KEY_RECONCILE_PENDING]（对账义务）、
 * [KEY_UNREADABLE_FAILURES] / [KEY_ABANDONED_FILES]（不可读文件的失败计数与放弃集合，spec §4）。
 *
 * @param db 本地库（五 DAO + outbox；合并与 outbox 删除均走库事务）
 * @param backendFactory 后端工厂：每次 sync/testConnection 现场构造 [SyncBackend]
 *   （T8 审查 Important 2 修复——注入构造好的单例会在进程启动时冻结 settings 快照，
 *   设置页保存新配置后旧凭据一直用到重启；工厂化让保存即时生效）
 * @param passStore 口令存取（Keystore 加密，见 [PassStore]）
 * @param deviceId 本机设备标识（LWW 决胜、片名前缀与设备注册键）
 * @param clock 时钟注入（快照文件名的毫秒部分、设备加入时刻、`lastSyncAt`、503 冷却计时；
 *   测试可控）。生产为系统钟且**不做对时**——这些用途都不参与合并裁决、只要求自身一致
 *   （快照文件名的唯一性由随机后缀保证，不依赖时间准确）；实体同步基因的时间戳走
 *   [NowProvider]（对时后的钟），两把钟的分工见 spec §3
 * @param scope 防抖调度作用域（@ApplicationScope 进程级单例）；null = 未装配（旧测试直构造），
 *   自动触发为无操作、状态流仅承载手动 sync 的相位
 * @param settings 键值存取（最近同步时间 + 已配置门禁 + 本机进度态四键）；null 同上，
 *   进度态退化为引擎内存（consumedShards/seenSnapshots/pushSeq 驻实例字段，reconcilePending
 *   仅会话内有效），行为退化为「每次全量重拉」——保证既有直构造的测试可运行
 * @param nowProvider 对时采样落点（v0.4）：会话内每个后端调用返回后、服务器时间值与上次
 *   不同时记 `(serverMs, 收到时刻)` 样本（[SamplingBackend]），会话结束取最后样本写入偏移——
 *   采样紧贴响应，最后响应之后的 PBKDF2 与收尾事务不计入偏移（spec §3）；
 *   null = 未装配（旧测试直构造，不对时）
 */
class SyncEngine(
    private val db: WumiDatabase,
    private val backendFactory: suspend () -> SyncBackend,
    private val passStore: PassStore,
    @DeviceId private val deviceId: String,
    private val clock: () -> Long = System::currentTimeMillis,
    @ApplicationScope private val scope: CoroutineScope? = null,
    private val settings: SettingDao? = null,
    private val nowProvider: NowProvider? = null,
) {

    /** 会话结果：成功 / 失败（中文原因，直供 UI） / 离线（网络层失败，静默待补同步）/ 已跳过（周期任务命中冷却门禁）。 */
    sealed class SyncResult {
        data object Success : SyncResult()

        data class Failed(val reason: String) : SyncResult()

        data object Offline : SyncResult()

        /**
         * 会话未发起（[syncForPeriodic] 专用）：503 当日冷却中，周期任务静默让路——
         * 不发请求、不触碰状态流、不计失败。与 [Failed] 区分开，调用方（Worker）不据此报错。
         */
        data object Skipped : SyncResult()
    }

    /**
     * 同步状态（明细页角标 / 设置页共享数据源，Task 11）：引擎为 @Singleton 单例，
     * 状态流随引擎驻留进程全局，不另设 SyncStatusHolder。
     *
     * @param phase 当前相位；IDLE 不出角标（未配置用户零打扰）
     * @param lastOkAt 最近一次成功同步的时间戳（epochMillis；初始从 settings `lastSyncAt` 回填）
     * @param reason FAILED 时的中文原因（直供 UI）
     * @param notice OK 相位的持续警告（当前仅 [NOTICE_UNREADABLE]，spec §4）：放弃集合中
     *   仍有文件在已确认清单里时置位，文件离开清单即清空。失败/离线会话不改写（保留旧值，
     *   下次成功会话校正）；[resetState] 连同整个状态流一并清除；init 的异步回填在放弃
     *   集合非空时保守先置（下次会话按清单实况校正）
     */
    data class SyncUiState(
        val phase: Phase = Phase.IDLE,
        val lastOkAt: Long? = null,
        val reason: String? = null,
        val notice: String? = null,
    )

    /** 同步相位：IDLE 未动（未配置或会话之间）/ SYNCING 会话中 / OK·OFFLINE·FAILED 终态。 */
    enum class Phase { IDLE, SYNCING, OK, OFFLINE, FAILED }

    private val _syncState = MutableStateFlow(SyncUiState())

    /** 同步状态流（角标数据源；手动/自动同步共用）。 */
    val syncState: StateFlow<SyncUiState> = _syncState.asStateFlow()

    /** 防抖排期在途标志：true = 已有窗口未到点（新请求合并，不另起排期）。 */
    private val scheduled = AtomicBoolean(false)

    /** 会话在途标志（手动/Worker/防抖自动全路径共用）：同一时刻只允许一个会话，防撞 manifest 乐观锁。 */
    private val syncing = AtomicBoolean(false)

    /**
     * 连续 503 计数（未再遇 503 的成功会话清零）：驱动防抖窗口递增与当日冷却门禁。会话线程写、
     * 调度线程读，@Volatile 保可见性。
     */
    @Volatile
    private var busyCount = 0

    /** 首次进入 503 的时刻（epochMillis）：24h 冷却窗口起点（busyCount 归零后再次限流时重新起算）。 */
    @Volatile
    private var busySince = 0L

    /**
     * 本会话是否遇过 503（含压实周期，spec §6 末句）：Success 分支据此决定是否清零退避
     * 计数——压实写回被限流的会话虽仍算成功（主流程数据已交付），但服务器确在限流，
     * 计数不得被「成功」抹掉，否则压实期的持续 503 永远凑不满三次冷却。会话协程内写、
     * sync() 同协程读，每会话开始时复位。
     */
    private var sessionSawBusy = false

    /** settings 未装配时的 consumedShards 内存镜像（退化形态，见类 KDoc）。 */
    private var memConsumedShards: Set<String> = emptySet()

    /** settings 未装配时的 seenSnapshots 内存镜像。 */
    private var memSeenSnapshots: Set<String> = emptySet()

    /** settings 未装配时的 pushSeq 内存镜像。 */
    private var memPushSeq = 0L

    /** settings 未装配时的失败计数表内存镜像。 */
    private var memUnreadableFailures: Map<String, Int> = emptyMap()

    /** settings 未装配时的放弃集合内存镜像。 */
    private var memAbandonedFiles: Set<String> = emptySet()

    /**
     * 最近一次成功会话结算出的不可读警告（[NOTICE_UNREADABLE] 或 null）：[sync] 成功落状态流
     * 时读取；失败/离线会话不改写，[resetState] 清除。会话协程内写、sync() 同协程读。
     */
    private var pendingNotice: String? = null

    init {
        // 设置页历史写过的 lastSyncAt 异步回填状态（构造不做 I/O）；未装配 scope/settings 时跳过
        if (scope != null && settings != null) {
            scope.launch {
                settings.get(KEY_LAST_SYNC_AT)?.toLongOrNull()?.let { last ->
                    _syncState.value = _syncState.value.copy(lastOkAt = last)
                }
                // 放弃集合非空 → 保守先置警告（构造处无法核对清单实况；下次会话按
                // 「仍在已确认清单里」置 / 清，spec §4）
                if (loadAbandonedFiles().isNotEmpty()) {
                    _syncState.value = _syncState.value.copy(notice = NOTICE_UNREADABLE)
                }
            }
        }
    }

    /**
     * 执行一次完整同步会话（幂等：重复执行收敛到同一终态）。
     *
     * 失败语义：口令未配置/错误 → [SyncResult.Failed]；网络层（IOException）→ [SyncResult.Offline]；
     * 服务端限流（[ServerBusyException]）→ [SyncResult.Failed]（busyCount 递增驱动退避；未再遇
     * 503 的成功会话清零——压实周期内遇过 503 的会话除外，见 [recordServerBusy]）；
     * 其余非预期异常 → [SyncResult.Failed]（固定中文文案，Log.e 记录细节）；
     * 分片损坏（GCM 失败/JSON 畸形）→ 跳过该片继续，不致整体失败（spec §5）；
     * 版本不符仓库（repoVersion != [REPO_VERSION]，spec §1.3 双向门禁：更旧提示清空云端
     * 目录后重新同步、更新提示升级 App）→ [SyncResult.Failed]（不拉取不上传不改云端）。
     *
     * 状态流（Task 11）：进入即置 SYNCING；终态落 OK（同时把最近同步时间写回 settings，
     * 自动触发场景的唯一定期落点，设置页/角标共享）/ OFFLINE / FAILED+reason；取消则回 IDLE。
     *
     * 互斥（T11 审查 Important 修复）：入口 CAS 与防抖路径共用 [syncing]，手动 syncNow、
     * 下拉刷新、6h Worker、防抖到点全路径同一时刻只放行一个会话。已有会话在途时立即返回
     * [SyncResult.Failed]（reason「已有同步在进行」）且**不触碰状态流**——角标仍归属在途
     * 会话，不落 FAILED 误导；手动入口该文案经 Snackbar 显示属可接受打扰。
     */
    suspend fun sync(): SyncResult {
        if (!syncing.compareAndSet(false, true)) return SyncResult.Failed("已有同步在进行")
        try {
            sessionSawBusy = false // 上会话（含被取消的）残留不得影响本会话的清零判定
            _syncState.value = _syncState.value.copy(phase = Phase.SYNCING, reason = null)
            val result = try {
                doSync()
            } catch (e: CancellationException) {
                _syncState.value = _syncState.value.copy(phase = Phase.IDLE)
                throw e
            }
            when (result) {
                is SyncResult.Success -> {
                    // 未再遇 503 的成功会话：退避计数与冷却窗口一并复位；压实期遇过 503 的
                    // 会话保留计数（服务器确在限流，spec §6 末句——「成功即清零」不涵盖它）
                    if (!sessionSawBusy) busyCount = 0
                    val now = clock()
                    settings?.put(SettingEntity(KEY_LAST_SYNC_AT, now.toString()))
                    // notice 由会话收尾结算（settleUnreadableNotice）：失败/离线会话保留旧值
                    _syncState.value = SyncUiState(Phase.OK, lastOkAt = now, reason = null, notice = pendingNotice)
                }
                SyncResult.Offline -> _syncState.value = _syncState.value.copy(phase = Phase.OFFLINE)
                is SyncResult.Failed -> _syncState.value = _syncState.value.copy(phase = Phase.FAILED, reason = result.reason)
                // doSync 不产生 Skipped（只有 syncForPeriodic 的冷却门禁会）；穷尽分支占位
                SyncResult.Skipped -> Unit
            }
            return result
        } finally {
            syncing.set(false)
        }
    }

    /**
     * 周期任务专用入口：503 当日冷却中直接返回 [SyncResult.Skipped]（不发请求、不触碰
     * 状态流、不写最近同步时间），其余与 [sync] 完全一致。
     *
     * 为什么单独设入口（Task 9 B2）：6h 周期任务原先直调 [sync]，绕过了只作用于自动
     * 排期路径的冷却门禁（[scheduleSyncIfDirty]）——服务端已连续 503 限流时，周期任务
     * 每天仍会再撞 4 次限流，既打扰服务器也无产出。手动同步不受影响（用户主动行为，
     * 保持可重试语义）。
     */
    suspend fun syncForPeriodic(): SyncResult {
        // 冷却门禁（与 scheduleSyncIfDirty 同一道）：连续 ≥3 次 503 且 24h 内 → 静默让路，
        // 一个请求都不发；手动 sync() 不走此门禁（用户主动行为保持可重试语义）
        if (busyCooldownActive(busyCount, busySince, clock())) return SyncResult.Skipped
        return sync()
    }

    /**
     * 脏触发防抖调度（业务写入 30s / 回前台 5s 共用入口）：防抖窗口内的新请求合并为一次
     * （同一时刻只有一个排期任务）；到点后过两道门禁——outbox 为空**且对账义务已了**不
     * 触发、未配置不触发——通过才调 [sync]。义务未了时 outbox 为空也排期（spec §1.5
     * 规则 3）：义务的修复不能只等 6h 周期任务、手动同步或下一次写入。「已有会话在途」
     * 门禁内移至 [sync] 入口 CAS：撞锁返回的 Failed 不写状态流，此处直接忽略结果即可
     * （角标语义不受污染，outbox 残留由下个触发点补推）。
     *
     * @param debounceMs 防抖窗口：业务写入用默认 [WRITE_DEBOUNCE_MS]，回前台用 [FOREGROUND_DEBOUNCE_MS]；
     *   busyCount > 0（503 退避中）时改用 [busyDebounceMs] 的递增窗口
     * @return 排期任务；合并进既有窗口、当日冷却静默或未装配 scope 时为 null
     */
    fun scheduleSyncIfDirty(debounceMs: Long = WRITE_DEBOUNCE_MS): Job? {
        // 冷却门禁最先：连续 ≥3 次 503 且 24h 内 → 当日静默不排期（无排期任务，24h 过后自然恢复）
        if (busyCooldownActive(busyCount, busySince, clock())) return null
        val s = scope ?: return null
        if (!scheduled.compareAndSet(false, true)) return null // 已在防抖窗口：合并请求
        return s.launch {
            // 503 退避：busy 期间窗口改用递增值；无 busy 保持调用方窗口（回前台 5s 语义不变）
            val window = if (busyCount > 0) busyDebounceMs(busyCount) else debounceMs
            try {
                delay(window)
            } finally {
                scheduled.set(false)
            }
            if ((db.outboxDao().pending().isNotEmpty() || loadReconcilePending()) && isConfigured()) sync()
        }
    }

    /** 同步是否已配置（syncUrl 非空）：自动触发与下拉刷新的统一门禁；未装配 settings 视为未配置。 */
    suspend fun isConfigured(): Boolean = !settings?.get(KEY_SYNC_URL).isNullOrBlank()

    /** 断开同步后清空状态流（角标回到隐藏态，不可读警告一并清除）；本机进度态键由设置页断开流程删除。 */
    fun resetState() {
        _syncState.value = SyncUiState()
    }

    /**
     * 会话执行与异常→结果映射（状态流包装见 [sync]；语义与拆分前完全一致）。
     *
     * 会话体固定跑在 [Dispatchers.Default]：手动同步（立即同步 / 下拉刷新）的调用方是主线程，
     * 而会话里每个文件的加解密都要做一次 210k 迭代的 PBKDF2，在主线程执行会冻结界面甚至 ANR
     * （2026-12-18 真机盲区排查发现；后台任务路径本来就在 Default，统一后无行为差异）。
     */
    private suspend fun doSync(): SyncResult = withContext(Dispatchers.Default) {
        val pass = passStore.load() ?: return@withContext SyncResult.Failed("未配置加密口令")
        try {
            val sampling = SamplingBackend(backendFactory())
            try {
                runSession(sampling, pass)
            } finally {
                // 对时采样落盘（v0.4 采样点紧贴响应）：取逐响应记录的最后样本，每会话仍只
                // 持久化一次；会话成败与否均采样（失败会话同样见过响应）
                sampling.lastSample?.let { (serverMs, sampledAt) -> nowProvider?.setOffset(serverMs, sampledAt) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ServerBusyException) {
            // 503 限流：映射为可自动重试的失败——防抖窗口随 busyCount 递增
            recordServerBusy()
            SyncResult.Failed("服务端限流，稍后自动重试")
        } catch (e: IOException) {
            SyncResult.Offline
        } catch (e: WrongPassException) {
            SyncResult.Failed("口令错误")
        } catch (e: Exception) {
            // 非预期异常（畸形地址、序列化崩溃等）：内部 message 可能是英文技术细节甚至含
            // 地址等敏感信息，不得透给 UI——固定中文文案，细节只进日志供排障
            Log.e(TAG, "sync failed", e)
            SyncResult.Failed("同步失败，请重试")
        }
    }

    /** 连接探测：列出远端根目录成功即认为可达（设置页「保存并测试连接」）。 */
    suspend fun testConnection(): Boolean = try {
        backendFactory().list(ROOT)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /**
     * 记一次 503（会话入口与压实周期两处共用，spec §6 末句）：计数递增，首次进入时记
     * 冷却窗口起点 [busySince]；同时置 [sessionSawBusy]，使「压实期被限流但仍 Success」
     * 的会话不被 Success 分支清零。
     */
    private fun recordServerBusy() {
        sessionSawBusy = true
        busyCount += 1
        if (busyCount == 1) busySince = clock()
    }

    // ---- 会话主体（≤3 轮 manifest 乐观锁重试） ----

    /**
     * 会话主体（v0.4 单一路径）。四个不变式（KDoc 按控制者裁决的推理链）：
     *
     * **1. 盲写者对账原则**：首初始化的 create-only 清单写入在覆盖型服务器（坚果云）上
     * 无法区分「真创建」与「覆盖了别人」，一律记对账义务（[KEY_RECONCILE_PENDING]，
     * 先落盘再盲写——盲写后进程被杀也不丢义务）。被盲写抹掉的只是清单里的**登记项**：
     * 文件先于清单上传、名字全局唯一，都还在云端；负有义务的会话用目录列表对账
     * （清单外文件 = 可能被抹掉的登记），重新登记回清单即可恢复。后到盲写者的目录列表
     * 必然晚于先到者上传文件的时刻，所以总能发现——「写后回读」只能发现比自己**更早**
     * 的覆盖，发现不了更晚的，目录列表对账则两者都能发现。每个盲写者只修复自己那次
     * 盲写造成的损失。规范服务器上 create-only 得 Conflict（写未落地、不可能抹掉任何人），
     * 当场解除义务且不列目录。
     *
     * **2. 读即确认**：next == 读到的清单（本机全部登记项——新片、快照、设备注册、
     * 已并入本机的孤儿——都已在内）时无需再写，直接 finalize 收尾。这同时是首初始化
     * 「不需要特殊收尾」的原因：盲写 Ok 后的下一轮读到自己的清单即走此路径完成 outbox
     * 删除与已见记账；读到别人的清单（被覆盖）则走常规登记路径把自己的登记项追加回去。
     *
     * **3. 登记成功才删 outbox**：outbox 行只在 finalize（读即确认或 CAS 成功）的事务里
     * 删除。CAS Conflict 轮里已上传的分片名仍有效（唯一名不会被覆盖），下一轮把它们追加
     * 进新读到的清单即可，不必重传（[packedSeqs] 去重）；3 轮耗尽则 outbox 完整保留，
     * 下次同步重试，数据不丢。
     *
     * **4. 未注册即广播（被抹除方自愈，去单点）**：对账义务只挂在盲写者一台——它若退网、
     * 卸载或义务因故丢失，被抹掉的登记就无人修复。因此常规路径读到清单后，若 `devices`
     * 不含本机，本次会话上传一份全量快照并随登记写入清单：本机全部数据经 LWW 重新进入
     * 同步线，不依赖任何别的设备来修。同一条规则覆盖「云端目录被清空重建 / 换仓库」——
     * 后接入设备读到清单走常规路径时 outbox 为空、无物可推，独有数据会永久留在本机
     * （v0.3 → v0.4 升级的旧格式门禁正是引导用户清空云端目录）。每台设备对每个仓库至多
     * 广播一次（登记成功即注册，devices 含本机后不再广播）；广播后会话失败的孤儿快照
     * 不在清单即不会被拉取，无害。
     */
    private suspend fun runSession(backend: SyncBackend, pass: CharArray): SyncResult {
        // —— 会话级状态（跨轮保留）——
        var pendingOwnSnapshot: String? = null // 本会话已上传、尚未确认登记的快照路径
        val newShards = mutableListOf<String>() // 本会话已上传的分片路径
        val packedSeqs = mutableSetOf<Long>() // 已打包进上述分片（或确认无物可推）的 outbox 行 seq
        val consumed = loadConsumedShards().toMutableSet()
        val seen = loadSeenSnapshots().toMutableSet()
        var reconcile = loadReconcilePending()
        // 本会话已读取失败的文件（§4 每文件每会话至多计一次失败）：后续轮的拉取集合排除它们
        val sessionFailed = mutableSetOf<String>()

        for (round in 1..MAX_ROUNDS) {
            val file = backend.get(MANIFEST_PATH)
            if (file == null) {
                // ① 首初始化：文件先行（唯一名裸 PUT），清单最后 create-only 试写
                backend.mkdir(ROOT)
                backend.mkdir(OPS_DIR)
                backend.mkdir(SNAPSHOTS_DIR)
                if (pendingOwnSnapshot == null) {
                    pendingOwnSnapshot = putSnapshot(backend, pass, collectSnapshotEntities())
                }
                pushOutbox(backend, pass, newShards, packedSeqs)
                val attempt = Manifest(
                    shards = newShards.toList(),
                    latestSnapshots = listOfNotNull(pendingOwnSnapshot),
                    devices = mapOf(deviceId to clock()),
                    passCheck = passCheckOf(pass),
                )
                // ★ 先落盘义务再盲写；Ok 无法区分真创建与覆盖（负义务），Conflict 未落地（解义务）
                persistReconcilePending(true)
                reconcile = when (backend.put(MANIFEST_PATH, encrypt(pass, SyncJson.encodeToString(attempt)), SyncBackend.IF_NONE_MATCH_CREATE)) {
                    is PutResult.Ok -> true
                    is PutResult.Conflict -> {
                        persistReconcilePending(false)
                        false
                    }
                }
                continue // 登记（含并发被覆盖的情形）交给下一轮常规路径
            }

            // ② 门禁（双向，spec §1.3）：repoVersion != REPO_VERSION 一律拒绝——不拉取、不上传、
            //    不改云端。更高版本同样拒绝：旧版本 App 继续读写会把它不认识的表 / 字段以降级
            //    形态（丢弃）固化进快照与清单，压实后那部分数据对所有新设备永久不可见；
            //    口令闸在后（GCM 失败由外层映射「口令错误」）
            val manifest = decodeManifest(pass, file.bytes)
            if (manifest.repoVersion != REPO_VERSION) {
                return if (manifest.repoVersion < REPO_VERSION) {
                    SyncResult.Failed("仓库格式过旧，请清空云端同步目录后重新同步")
                } else {
                    SyncResult.Failed("仓库格式较新，请先将本应用升级到最新版本")
                }
            }
            if (manifest.passCheck != passCheckOf(pass)) return SyncResult.Failed("口令错误")

            // ③ 对账：仅负有义务时列目录（规范服务器的 Conflict 首初始化不列——见 3e 语义）
            val orphans = if (reconcile) listUnlisted(backend, manifest) else UnlistedFiles(emptyList(), emptyList())

            // ④ 拉取合并（清单 ∪ 孤儿 − 已见 − 已放弃 − 本会话已失败 − 本会话自己的新文件）
            pullAndMerge(backend, pass, manifest, orphans, consumed, seen, newShards, pendingOwnSnapshot, sessionFailed)

            // ⑤ 未注册即广播：devices 不含本机 = 本机数据不在同步线的任何保证之内——要么登记
            //    被盲写抹掉（对账义务只挂在盲写者一台，它退网/卸载即无人修复），要么云端目录
            //    被清空重建/换仓库后本机读到他人清单（outbox 已空、无物可推）。上传一份全量快照，
            //    本机全部数据经 LWW 重新进入同步线，不依赖任何别的设备来修。登记成功（devices
            //    含本机）后不再广播；会话失败的孤儿快照不在清单即不会被拉取，无害
            if (deviceId !in manifest.devices && pendingOwnSnapshot == null) {
                pendingOwnSnapshot = putSnapshot(backend, pass, collectSnapshotEntities())
            }

            // ⑥ 推送（只上传，不删 outbox）
            pushOutbox(backend, pass, newShards, packedSeqs)

            // ⑦ 清单登记：已并入本机的孤儿（本轮拉取成功或早已消费）+ 本会话新文件 + 设备注册
            val accountedShards = orphans.shards.filter { it in consumed }
            val accountedSnapshots = orphans.snapshots.filter { it in seen }
            val next = manifest.copy(
                shards = (manifest.shards + accountedShards + newShards).distinct(),
                latestSnapshots = (manifest.latestSnapshots + accountedSnapshots + listOfNotNull(pendingOwnSnapshot)).distinct(),
                devices = if (deviceId in manifest.devices) manifest.devices else manifest.devices + (deviceId to clock()),
            )
            // 未能登记的孤儿 = 既不在本机已见集合、也非本会话自己刚推的文件、也未被放弃
            // （读取失败/异常；已放弃的坏孤儿视为已了结——§4，对账义务得以解除）
            val abandoned = loadAbandonedFiles()
            val hasUnregisteredOrphans =
                orphans.shards.any { it !in consumed && it !in newShards && it !in abandoned } ||
                    orphans.snapshots.any { it !in seen && it != pendingOwnSnapshot && it !in abandoned }

            if (next == manifest) {
                // 读即确认：清单已含本机全部登记项，直接收尾（含压实——只读设备也能推进）
                finalizeRegistration(packedSeqs, newShards, pendingOwnSnapshot, consumed, seen, reconcile, hasUnregisteredOrphans)
                val compacted = compactIfNeeded(backend, pass, manifest, consumed, seen)
                settleUnreadableNotice(compacted ?: manifest, orphans)
                return SyncResult.Success
            }
            when (backend.put(MANIFEST_PATH, encrypt(pass, SyncJson.encodeToString(next)), file.etag)) {
                is PutResult.Ok -> {
                    finalizeRegistration(packedSeqs, newShards, pendingOwnSnapshot, consumed, seen, reconcile, hasUnregisteredOrphans)
                    val compacted = compactIfNeeded(backend, pass, next, consumed, seen)
                    settleUnreadableNotice(compacted ?: next, orphans)
                    return SyncResult.Success
                }
                is PutResult.Conflict -> continue // outbox 未删、分片名仍有效 → 下一轮追加登记
            }
        }
        return SyncResult.Failed("云端冲突重试超过 3 轮") // reconcilePending 保持现值：义务未了，下次会话继续对账
    }

    // ---- ③ 目录对账 ----

    /** 列 ops/ 与 snapshots/ 目录，找出清单之外的分片与快照（仓内相对路径）。 */
    private suspend fun listUnlisted(backend: SyncBackend, manifest: Manifest): UnlistedFiles {
        val listedShards = manifest.shards.toSet()
        val listedSnapshots = manifest.latestSnapshots.toSet()
        return UnlistedFiles(
            shards = cloudFileNames(backend, OPS_DIR).filter { it !in listedShards },
            snapshots = cloudFileNames(backend, SNAPSHOTS_DIR).filter { it !in listedSnapshots },
        )
    }

    /** 目录直接子项中的密文文件（滤目录条目与非 .json.enc 项）转为仓内相对路径。 */
    private suspend fun cloudFileNames(backend: SyncBackend, dir: String): List<String> =
        backend.list(dir)
            .filter { it.path.endsWith(".json.enc") }
            .map { it.path.removePrefix("$ROOT/") }

    // ---- ④ 拉取与合并 ----

    /**
     * 拉取合并（spec §4 不可读文件）：待拉取 = 清单片/快照 ∪ 对账孤儿 − 本机已见集合 −
     * 本会话自己刚推的文件（本地已是最新，回拉纯浪费）− 已放弃的文件 − 本会话已失败的文件。
     *
     * **整片判定**：对每个待拉文件「GET → 解密 → 全部实体 payload 解码」三步任一失败即该文件
     * 本会话读取失败——不应用、不记账（部分应用会让半片数据入库后该片被记为已消费，剩余
     * 实体永不再来）；三步全过才进合并，且合并直接使用已解码结果（避免二次解码）。
     *
     * **失败计数与放弃**（每文件每会话至多一次，[sessionFailed] 跨轮排除重试）：失败计数 +1，
     * 达 [MAX_READ_FAILURES] 移入放弃集合并从计数表删除；读取成功的文件若在计数表里则清掉。
     * 计数与放弃的持久化与合并入库同一事务——它们是拉取阶段的事实，与会话最终成败无关。
     * IOException（网络层）照旧向上传播使会话失败，**不计**失败。
     */
    private suspend fun pullAndMerge(
        backend: SyncBackend,
        pass: CharArray,
        manifest: Manifest,
        orphans: UnlistedFiles,
        consumed: MutableSet<String>,
        seen: MutableSet<String>,
        ownShards: List<String>,
        ownSnapshot: String?,
        sessionFailed: MutableSet<String>,
    ) {
        val abandoned = loadAbandonedFiles().toMutableSet()
        val own = ownShards.toHashSet() + listOfNotNull(ownSnapshot)
        val wantSnapshots = (manifest.latestSnapshots + orphans.snapshots)
            .filter { it !in seen && it !in own && it !in abandoned && it !in sessionFailed }
        val wantShards = (manifest.shards + orphans.shards)
            .filter { it !in consumed && it !in own && it !in abandoned && it !in sessionFailed }
        if (wantSnapshots.isEmpty() && wantShards.isEmpty()) return

        val failed = mutableListOf<String>()
        val pulled = PulledEntities()
        val appliedSnapshots = mutableListOf<String>()
        val appliedShards = mutableListOf<String>()
        for (relative in wantSnapshots) {
            val file = readCloudFile(backend, pass, relative) { p, b -> decodeSnapshot(p, b).entities }
            if (file == null) failed += relative
            else {
                pulled.addAll(file)
                appliedSnapshots += relative
            }
        }
        for (relative in wantShards) {
            val file = readCloudFile(backend, pass, relative) { p, b -> decodeOps(p, b).entities }
            if (file == null) failed += relative
            else {
                pulled.addAll(file)
                appliedShards += relative
            }
        }
        sessionFailed += failed

        val failures = loadUnreadableFailures()
        var failuresChanged = false
        var abandonedChanged = false
        db.withTransaction {
            pulled.accounts.mergeInto(
                fetch = { db.accountDao().getById(it) },
                write = { db.accountDao().upsert(it) },
            )
            pulled.categories.mergeInto(
                fetch = { db.categoryDao().getById(it) },
                write = { db.categoryDao().upsert(it) },
            )
            pulled.transactions.mergeInto(
                fetch = { db.transactionDao().getById(it) },
                write = { db.transactionDao().insert(it) },
            )
            pulled.currencies.mergeInto(
                fetch = { db.currencyDao().getByCodeAny(it) },
                write = { db.currencyDao().upsertAll(listOf(it)) },
            )
            if (appliedShards.isNotEmpty()) {
                consumed += appliedShards
                persistConsumedShards(consumed)
            }
            if (appliedSnapshots.isNotEmpty()) {
                seen += appliedSnapshots
                persistSeenSnapshots(seen)
            }
            // 失败计数与放弃：拉取事务内持久化（IOException 到不了这里，天然不计）
            for (f in failed) {
                val next = (failures[f] ?: 0) + 1
                if (next >= MAX_READ_FAILURES) {
                    failures.remove(f)
                    if (abandoned.add(f)) abandonedChanged = true
                } else {
                    failures[f] = next
                }
                failuresChanged = true
            }
            val succeeded = appliedSnapshots + appliedShards
            if (succeeded.isNotEmpty() && failures.keys.removeAll(succeeded.toSet())) {
                failuresChanged = true // 读取成功的文件清掉旧计数（曾失败后恢复可读）
            }
            if (failuresChanged) persistUnreadableFailures(failures)
            if (abandonedChanged) persistAbandonedFiles(abandoned)
        }
    }

    /** 单文件整片判定的产物：全部实体解码成功后的分类装载（直接供合并，避免二次解码）。 */
    private class PulledEntities {
        val accounts = mutableListOf<AccountEntity>()
        val categories = mutableListOf<CategoryEntity>()
        val transactions = mutableListOf<TransactionEntity>()
        val currencies = mutableListOf<CurrencyEntity>()

        /** 解码一个实体装入对应表；未知表跳过（前向兼容，与推送侧 currentOp 同口径）。 */
        fun add(op: OpEntity) {
            when (op.table) {
                TABLE_ACCOUNT -> accounts += accountFromJson(op.payload)
                TABLE_CATEGORY -> categories += categoryFromJson(op.payload)
                TABLE_TRANSACTION -> transactions += transactionFromJson(op.payload)
                TABLE_CURRENCY -> currencies += currencyFromJson(op.payload)
                else -> Unit
            }
        }

        fun addAll(other: PulledEntities) {
            accounts += other.accounts
            categories += other.categories
            transactions += other.transactions
            currencies += other.currencies
        }
    }

    /**
     * 读取并整片判定一个云端文件（§4）：GET → 解密 → JSON 解码 → 逐实体 payload 解码，
     * 任一步失败返回 null（本会话读取失败）。IOException 向上传播（网络层失败使会话失败，
     * 不计失败）。实体解码用与合并侧同一组 `*FromJson`——「可读」的判定口径即「能进合并」
     * 的口径，也是为日后字段演进留出的余地：旧版本 App 读到新格式分片只是「暂时读不了」。
     */
    private suspend fun readCloudFile(
        backend: SyncBackend,
        pass: CharArray,
        relative: String,
        decodeEntities: (CharArray, ByteArray) -> List<OpEntity>,
    ): PulledEntities? {
        val file = backend.get("$ROOT/$relative") ?: return null
        val entities = orNull { decodeEntities(pass, file.bytes) } ?: return null
        val pulled = PulledEntities()
        for (op in entities) {
            try {
                pulled.add(op)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return null // 整片判定：任一实体无法解码 → 整片不可读，不做部分应用
            }
        }
        return pulled
    }

    /**
     * 同 id 多版本按 (updatedAt, deviceId) 升序回放（升序铁律——消灭边界 (a) 顺序依赖与
     * (c) 链环）；输入为整片判定阶段已解码的实体。merge 返回 null 表示远端墓碑胜出，
     * 改以墓碑行本身继续回放并落库（保持墓碑可见性，压制后续到达的更旧活行）。
     * 终态与本地原行相同则免写。
     */
    private suspend fun <T : SyncMeta> List<T>.mergeInto(
        fetch: suspend (String) -> T?,
        write: suspend (T) -> Unit,
    ) {
        for ((id, versions) in groupBy { it.id }) {
            val sorted = versions.sortedWith(compareBy({ it.updatedAt }, { it.deviceId }))
            val original = fetch(id)
            var state = original
            for (remote in sorted) {
                state = MergeEngine.merge(state, remote) ?: remote
            }
            if (state != null && state != original) write(state)
        }
    }

    // ---- ⑥ outbox 出队推送 ----

    /** outbox 去重读出（只存 id 不存载荷）→ 当前行全量转 OpEntity；行已物理删则丢弃该条。 */
    private suspend fun currentOp(entry: OutboxEntity): OpEntity? = when (entry.entityType) {
        TABLE_ACCOUNT -> db.accountDao().getById(entry.recordId)?.let { OpEntity(TABLE_ACCOUNT, it.id, accountToJson(it)) }
        TABLE_CATEGORY -> db.categoryDao().getById(entry.recordId)?.let { OpEntity(TABLE_CATEGORY, it.id, categoryToJson(it)) }
        TABLE_TRANSACTION -> db.transactionDao().getById(entry.recordId)?.let { OpEntity(TABLE_TRANSACTION, it.id, transactionToJson(it)) }
        TABLE_CURRENCY -> db.currencyDao().getByCodeAny(entry.recordId)?.let { OpEntity(TABLE_CURRENCY, it.code, currencyToJson(it)) }
        else -> null // 未知表（前向兼容）：跳过
    }

    /**
     * 推送 outbox：读 [OutboxEntity] 中未打包（seq ∉ [packedSeqs]，之前轮次已打包的不重传）
     * 的行 → 按 (entityType, recordId) 去重取当前行 → ≤500 条/片**唯一名裸 PUT**。
     *
     * **不在此处删除 outbox**（删除时机在登记成功的 finalize 事务）；任一片 PUT 抛异常向上
     * 传播（整轮失败，outbox 未删，数据不丢）。行已物理删（[currentOp] 为 null）无物可推，
     * 计入 packedSeqs 随登记一并清理，防死行泄漏。
     */
    private suspend fun pushOutbox(
        backend: SyncBackend,
        pass: CharArray,
        newShards: MutableList<String>,
        packedSeqs: MutableSet<Long>,
    ) {
        val pending = db.outboxDao().pending().filter { it.seq !in packedSeqs }
        if (pending.isEmpty()) return

        val rows = LinkedHashMap<String, MutableList<OutboxEntity>>()
        val currentOps = HashMap<String, OpEntity>()
        for (entry in pending.sortedBy { it.seq }) {
            val op = currentOp(entry)
            if (op == null) {
                packedSeqs += entry.seq
                continue
            }
            val key = "${entry.entityType}/${entry.recordId}"
            rows.getOrPut(key) { mutableListOf() } += entry
            currentOps[key] = op // 同键后写覆盖先写：去重取当前行（沿用 v0.3 语义）
        }
        val dev8 = deviceId.take(8)
        for (chunk in rows.entries.chunked(SHARD_MAX_ENTITIES)) {
            val seq = allocatePushSeq()
            val relative = shardRelativePath(seq, dev8, randomSuffix16())
            val batch = OpBatch(seq.toInt(), deviceId, chunk.map { currentOps.getValue(it.key) })
            backend.put("$ROOT/$relative", encrypt(pass, SyncJson.encodeToString(batch)), null)
            newShards += relative
            packedSeqs += chunk.flatMap { it.value.map { e -> e.seq } }
        }
    }

    // ---- ⑧ finalize：登记成功后的收尾 ----

    /**
     * 登记收尾（读即确认与 CAS 成功共用）：同一事务内删 outbox 已打包行、把新片并入
     * consumedShards、快照并入 seenSnapshots、按「是否仍有未能登记的孤儿」落盘或解除
     * 对账义务。会话随即以 Success 结束，会话级集合就地清空（[pendingOwnSnapshot] 为局部
     * 只读传参，不在此清）。
     */
    private suspend fun finalizeRegistration(
        packedSeqs: MutableSet<Long>,
        newShards: MutableList<String>,
        pendingOwnSnapshot: String?,
        consumed: MutableSet<String>,
        seen: MutableSet<String>,
        reconcile: Boolean,
        hasUnregisteredOrphans: Boolean,
    ) {
        db.withTransaction {
            if (packedSeqs.isNotEmpty()) db.outboxDao().deleteBySeqs(packedSeqs.toList())
            if (newShards.isNotEmpty()) {
                consumed += newShards
                persistConsumedShards(consumed)
            }
            if (pendingOwnSnapshot != null && pendingOwnSnapshot !in seen) {
                seen += pendingOwnSnapshot
                persistSeenSnapshots(seen)
            }
            persistReconcilePending(reconcile && hasUnregisteredOrphans)
        }
        packedSeqs.clear()
        newShards.clear()
    }

    // ---- ⑨ 压实 ----

    /**
     * 压实（尽力而为，独立「读-判定-写」周期，≤2 次尝试）。
     *
     * **etag 必须来自压实自己的 GET，不得沿用主流程写回返回的 `PutResult.Ok.etag`**：
     * [org.zero.wumi.sync.backend.WebDavBackend] 在服务端不回 ETag 头时返回占位符
     * `local-<毫秒时间戳>`，而坚果云实测 PUT 不回 ETag——沿用主流程 etag 的紧接第二次
     * If-Match 在坚果云上必然 412、每轮放弃，压实从未生效（v0.3 真机实证）；GET 的 ETag
     * 则总是真实的。判定与改写都基于**重读到的清单**而非主流程手里的 next：三条前置
     * （片数超限、清单分片全部已在本机 consumedShards、清单快照全部已在 seenSnapshots）
     * 在重读后重新检查——期间他设备登记了本机尚未消费的新分片/新快照则前置不成立，本轮
     * 放弃（防止把拉不到的数据从同步线上抹掉）。
     *
     * [known] 为主流程刚解码的清单，仅作快速路径：片数远未达阈值时免去一次 GET+解密
     * （每次解密都是 210k 迭代的 PBKDF2）；真正超阈值后仍走完整的重读周期。
     *
     * 前置三条（重读后逐一检查，任一不成立本轮放弃）：片数超限、**清单内分片本机已全部
     * 消费或放弃**、**清单内快照本机已全部应用或放弃**——快照维度与分片并列（spec §1.6）：
     * 新设备遇到坏掉/缺失的清单快照时快照被静默跳过、分片照常消费，此时若放行压实，会用
     * **不完整**的本地全量压实，旧快照与分片被移出清单后，那部分数据对新设备永久不可见。
     * 已放弃的文件视为已了结（spec §4）：它的数据对所有设备同样不可读，压实不会多丢任何
     * 东西；不放弃则任何一件坏文件都会卡住所有设备的压实。
     *
     * 成功后本地 consumedShards 清空、seenSnapshots 重置为新快照（新快照即本机全量，
     * 无需再拉）；其他设备看到清单变化拉新快照，旧已见记录因不在新清单里自然失效。
     * Conflict 重读再试（快照名唯一，上一张成无害孤儿）；**不删除云端旧分片与旧快照**：
     * 不在清单里即不会被拉取，属云端垃圾，清理留待 v1.0 的 delete 原语。
     *
     * @return 压实成功后的新清单（shards=[]、latestSnapshots=[新快照]）；未压实或失败返回
     *   null——调用方以它结算不可读警告（压实会把放弃文件移出清单，警告应随之下，spec §4）
     */
    private suspend fun compactIfNeeded(
        backend: SyncBackend,
        pass: CharArray,
        known: Manifest,
        consumed: MutableSet<String>,
        seen: MutableSet<String>,
    ): Manifest? {
        try {
            if (known.shards.size <= KEEP_SHARDS) return null // 快速路径：会话内已见清单远未达阈值
            val abandoned = loadAbandonedFiles()
            repeat(COMPACT_ATTEMPTS) {
                val file = backend.get(MANIFEST_PATH) ?: return null
                val manifest = decodeManifest(pass, file.bytes)
                // 版本门禁重读后复核（Task 9 B7）：会话入口门禁与压实重读之间有一个极窄窗口，
                // 他机可能恰在此间以更高版本格式改写仓库——不复核的话，旧版本会把自己读不懂的
                // 清单解码成降级形态压实写回（与 spec §1.3 双向门禁同一理由）；不等于即放弃压实
                if (manifest.repoVersion != REPO_VERSION) return null
                if (manifest.shards.size <= KEEP_SHARDS) return null
                // 已放弃的文件视为已了结（§4）：不阻塞压实（见 KDoc 前置段）
                if (!manifest.shards.all { it in consumed || it in abandoned }) return null
                if (!manifest.latestSnapshots.all { it in seen || it in abandoned }) return null
                val newSnap = putSnapshot(backend, pass, collectSnapshotEntities())
                val next = manifest.copy(shards = emptyList(), latestSnapshots = listOf(newSnap))
                when (backend.put(MANIFEST_PATH, encrypt(pass, SyncJson.encodeToString(next)), file.etag)) {
                    is PutResult.Ok -> {
                        consumed.clear()
                        seen.clear()
                        seen += newSnap
                        persistConsumedShards(consumed)
                        persistSeenSnapshots(seen)
                        return next
                    }
                    is PutResult.Conflict -> Unit
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ServerBusyException) {
            // 压实周期内的 503 同样计入限流统计（spec §6 末句）：会话本身仍算成功（主流程
            // 的数据已交付、下面照常返回 null），但不计数会让压实期的持续限流绕过退避与
            // 当日冷却——Success 分支凭 sessionSawBusy 不清零
            recordServerBusy()
        } catch (_: Exception) {
            // 压实是尽力而为：任何失败不影响本次同步已交付的数据正确性
        }
        return null
    }

    // ---- 本机进度态读写（settings 装配时持久，否则驻内存退化） ----

    /** 已消费分片集合：settings 读库（损坏值视同空集，代价只是全量重拉）；未装配用内存镜像。 */
    private suspend fun loadConsumedShards(): Set<String> =
        settings?.get(KEY_CONSUMED_SHARDS)?.let { runCatching { SyncJson.decodeFromString<List<String>>(it) }.getOrNull()?.toSet() }
            ?: memConsumedShards

    private suspend fun persistConsumedShards(value: Set<String>) {
        if (settings != null) {
            settings.put(SettingEntity(KEY_CONSUMED_SHARDS, SyncJson.encodeToString(value.sorted())))
        } else {
            memConsumedShards = value
        }
    }

    /** 已应用快照集合：同 [loadConsumedShards] 的退化口径。 */
    private suspend fun loadSeenSnapshots(): Set<String> =
        settings?.get(KEY_SEEN_SNAPSHOTS)?.let { runCatching { SyncJson.decodeFromString<List<String>>(it) }.getOrNull()?.toSet() }
            ?: memSeenSnapshots

    private suspend fun persistSeenSnapshots(value: Set<String>) {
        if (settings != null) {
            settings.put(SettingEntity(KEY_SEEN_SNAPSHOTS, SyncJson.encodeToString(value.sorted())))
        } else {
            memSeenSnapshots = value
        }
    }

    /** 分片计数分配：读当前值（settings 或内存镜像）+ 1 并立即写回，返回新值（每片一次）。 */
    private suspend fun allocatePushSeq(): Long {
        val next = (settings?.get(KEY_PUSH_SEQ)?.toLongOrNull() ?: memPushSeq) + 1
        if (settings != null) {
            settings.put(SettingEntity(KEY_PUSH_SEQ, next.toString()))
        } else {
            memPushSeq = next
        }
        return next
    }

    /** 对账义务：settings 读库；未装配时不持久化（退化形态下义务仅会话内有效）。 */
    private suspend fun loadReconcilePending(): Boolean = settings?.get(KEY_RECONCILE_PENDING) == "true"

    private suspend fun persistReconcilePending(value: Boolean) {
        settings?.put(SettingEntity(KEY_RECONCILE_PENDING, value.toString()))
    }

    // ---- 不可读文件的失败计数与放弃（spec §4） ----

    /** 失败计数表：settings 读库（损坏值视同空表，代价只是重新计数）；未装配用内存镜像。 */
    private suspend fun loadUnreadableFailures(): MutableMap<String, Int> =
        settings?.get(KEY_UNREADABLE_FAILURES)
            ?.let { runCatching { SyncJson.decodeFromString<Map<String, Int>>(it) }.getOrNull() }
            ?.toMutableMap()
            ?: memUnreadableFailures.toMutableMap()

    private suspend fun persistUnreadableFailures(value: Map<String, Int>) {
        if (settings != null) {
            // 空表落 "{}" 不删键，与其它进度键的写侧口径一致（读侧「缺失 ≡ 空」不变，简化
            // 心智模型）；依键排序落盘保证字节稳定，但必须转普通 Map——SortedMap 实现类
            // （TreeMap）无对应 serializer，直接编码会抛 SerializationException
            settings.put(
                SettingEntity(KEY_UNREADABLE_FAILURES, SyncJson.encodeToString(value.entries.sortedBy { it.key }.associate { it.toPair() })),
            )
        } else {
            memUnreadableFailures = value
        }
    }

    /** 放弃集合：同 [loadConsumedShards] 的退化口径。 */
    private suspend fun loadAbandonedFiles(): Set<String> =
        settings?.get(KEY_ABANDONED_FILES)?.let { runCatching { SyncJson.decodeFromString<List<String>>(it) }.getOrNull()?.toSet() }
            ?: memAbandonedFiles

    private suspend fun persistAbandonedFiles(value: Set<String>) {
        if (settings != null) {
            // 空集落 "[]" 不删键，与其它进度键的写侧口径一致（读侧「缺失 ≡ 空」不变）
            settings.put(SettingEntity(KEY_ABANDONED_FILES, SyncJson.encodeToString(value.sorted())))
        } else {
            memAbandonedFiles = value
        }
    }

    /**
     * 收尾结算失败计数、放弃集合与不可读警告（§4，两个 Success 出口在压实之后调用）：
     * ① 裁剪（两表同口径）——只保留「仍在已确认清单或本轮对账孤儿里」的文件：放弃集合里
     *   离开清单与目录列表的文件移除，日后若被重新登记会重新纳入拉取（数据幂等，重新计
     *   3 次失败再放弃）；失败计数表同理，文件被压实移出清单后计数永留只会极慢速累积
     *   陈旧条目（终审 B Minor 8）；
     * ② 置 / 清 [pendingNotice]——「裁剪后的放弃集合中仍有文件在已确认清单里」即置
     *   [NOTICE_UNREADABLE]，否则清空；[sync] 成功时写入状态流，清单里不再有已放弃
     *   文件时警告自动消失（spec §4）。
     */
    private suspend fun settleUnreadableNotice(confirmed: Manifest, orphans: UnlistedFiles) {
        val anchored = (confirmed.shards + confirmed.latestSnapshots + orphans.shards + orphans.snapshots).toSet()
        val failures = loadUnreadableFailures()
        val trimmedFailures = failures.filterKeys { it in anchored }
        if (trimmedFailures.size != failures.size) persistUnreadableFailures(trimmedFailures)
        val abandoned = loadAbandonedFiles()
        if (abandoned.isEmpty()) {
            pendingNotice = null
            return
        }
        val trimmed = abandoned.filterTo(mutableSetOf()) { it in anchored }
        if (trimmed.size != abandoned.size) persistAbandonedFiles(trimmed)
        pendingNotice = if (trimmed.any { it in confirmed.shards || it in confirmed.latestSnapshots }) NOTICE_UNREADABLE else null
    }

    // ---- 快照与工具 ----

    /** 全表全量（含墓碑）转 [OpEntity]。 */
    private suspend fun collectSnapshotEntities(): List<OpEntity> =
        db.accountDao().allForBackup().map { OpEntity(TABLE_ACCOUNT, it.id, accountToJson(it)) } +
            db.categoryDao().allForBackup().map { OpEntity(TABLE_CATEGORY, it.id, categoryToJson(it)) } +
            db.transactionDao().allForBackup().map { OpEntity(TABLE_TRANSACTION, it.id, transactionToJson(it)) } +
            db.currencyDao().allForBackup().map { OpEntity(TABLE_CURRENCY, it.code, currencyToJson(it)) }

    /**
     * 上传快照（唯一名裸 PUT，无覆盖风险故无重试）；返回仓内相对路径（manifest.latestSnapshots 值）。
     */
    private suspend fun putSnapshot(backend: SyncBackend, pass: CharArray, entities: List<OpEntity>): String {
        val relative = snapshotRelativePath(clock(), deviceId.take(8), randomSuffix16())
        backend.put("$ROOT/$relative", encrypt(pass, SyncJson.encodeToString(Snapshot(entities))), null)
        return relative
    }

    private fun decodeManifest(pass: CharArray, bytes: ByteArray): Manifest =
        SyncJson.decodeFromString<Manifest>(String(CryptoEngine.decrypt(bytes, pass), Charsets.UTF_8))

    private fun decodeOps(pass: CharArray, bytes: ByteArray): OpBatch =
        SyncJson.decodeFromString<OpBatch>(String(CryptoEngine.decrypt(bytes, pass), Charsets.UTF_8))

    private fun decodeSnapshot(pass: CharArray, bytes: ByteArray): Snapshot =
        SyncJson.decodeFromString<Snapshot>(String(CryptoEngine.decrypt(bytes, pass), Charsets.UTF_8))

    private fun encrypt(pass: CharArray, plain: String): ByteArray =
        CryptoEngine.encrypt(plain.toByteArray(Charsets.UTF_8), pass)

    /**
     * manifest 口令校验值：passCheckValue(口令, 固定盐) 的 Base64。
     *
     * 盐为常量（与 KEK 派生盐、PassStore 校验盐均不同源）：manifest 校验值须跨设备可比，
     * 只能是口令的确定性函数；与 KEK 盐结构分离（KEK 盐仅在 CryptoEngine.encrypt 内部随机生成），
     * 不触 T2 审查的「校验值即 KEK 本体」红线。
     */
    private fun passCheckOf(pass: CharArray): String =
        Base64.getEncoder().encodeToString(CryptoEngine.passCheckValue(pass, PASS_CHECK_SALT))

    /** 损坏容忍执行：分片级解码失败（GCM/JSON）返回 null 由调用方跳过；取消属控制流须放行。 */
    private inline fun <T> orNull(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        /** 日志标签。 */
        private const val TAG = "SyncEngine"

        /** 远端仓库根（spec §6.1 布局）。 */
        const val ROOT = "/wumi"

        const val MANIFEST_PATH = "$ROOT/manifest.json.enc"

        /** 写入触发防抖窗口（Task 11：30s 内连续写入合并为一次同步）。 */
        const val WRITE_DEBOUNCE_MS = 30_000L

        /** 回前台触发防抖窗口（5s，避开切回应用的瞬时连发）。 */
        const val FOREGROUND_DEBOUNCE_MS = 5_000L

        /** 503 当日冷却窗口：连续 ≥3 次限流后静默 24h。 */
        private const val BUSY_DAY_MS = 24 * 3_600_000L

        /** 503 退避的递增防抖窗口：0 次→默认写入防抖、1 次→1 分钟、≥2 次→5 分钟。 */
        fun busyDebounceMs(busyCount: Int): Long = when (busyCount) {
            0 -> WRITE_DEBOUNCE_MS
            1 -> 60_000L
            else -> 300_000L
        }

        /** 503 当日冷却门禁：连续 ≥3 次限流且距首次限流不足 24h → 自动同步静默。 */
        fun busyCooldownActive(busyCount: Int, busySince: Long, now: Long): Boolean =
            busyCount >= 3 && now - busySince < BUSY_DAY_MS

        const val OPS_DIR = "$ROOT/ops"

        const val SNAPSHOTS_DIR = "$ROOT/snapshots"

        /** 分片在清单中记录的仓内相对路径前缀。 */
        private const val OPS_DIR_RELATIVE = "ops"

        /** 快照在清单中记录的仓内相对路径前缀。 */
        private const val SNAPSHOTS_DIR_RELATIVE = "snapshots"

        /** 表名（与 outbox.entityType / OpEntity.table 同域）。 */
        private const val TABLE_ACCOUNT = "account"
        private const val TABLE_CATEGORY = "category"
        private const val TABLE_TRANSACTION = "transaction"
        private const val TABLE_CURRENCY = "currency"

        /** manifest 乐观锁重试轮数上限（spec §3.2⑤ 防活锁）。 */
        private const val MAX_ROUNDS = 3

        /** 同一文件累计失败会话数达到该值即放弃，不再拉取（spec §4）。 */
        const val MAX_READ_FAILURES = 3

        /** 云端存在已放弃的不可读文件且仍在清单里时的持续警告文案（spec §4 用户可见）。 */
        const val NOTICE_UNREADABLE = "云端存在无法读取的同步数据"

        /** ops 分片容量上限（spec §3.1 ≤500 条/片）。 */
        private const val SHARD_MAX_ENTITIES = 500

        /**
         * 压实阈值：清单分片数**超过**该值即压实（公开供真云 harness 按同一数字布置剧本，避免两处漂移）。
         */
        const val KEEP_SHARDS = 10

        /** 压实独立读-写周期的尝试次数（Conflict 重读后再试一次）。 */
        private const val COMPACT_ATTEMPTS = 2

        /** manifest 口令校验值的固定派生盐（跨设备确定性；与 KEK 盐不同源）。 */
        private val PASS_CHECK_SALT = "wumi-manifest-passcheck-v1".toByteArray(Charsets.UTF_8)

        /** 片名随机后缀源（[randomSuffix16]）：恢复旧备份导致计数回退时兜底唯一性。 */
        private val shardRandom = SecureRandom()

        /**
         * 分片仓内相对路径（纯函数，便于测试）：`ops/%04d-<dev8>-<rand16>.json.enc`。
         *
         * 三段唯一性：`%04d` 本机递增计数、`dev8` 设备前缀（deviceId 前 8 位）、`rand16` 随机
         * 后缀——**随机后缀是必需的**：恢复旧备份会让计数回退，仅靠「设备 + 计数」会与自己的
         * 旧分片同名并覆盖它（覆盖型服务器上无哨兵可挡）。
         */
        fun shardRelativePath(seq: Long, dev8: String, rand16: String): String =
            "$OPS_DIR_RELATIVE/" + seq.toString().padStart(4, '0') + "-$dev8-$rand16.json.enc"

        /** 快照仓内相对路径（纯函数，便于测试）：`snapshots/snap-<millis>-<dev8>-<rand16>.json.enc`。 */
        fun snapshotRelativePath(millis: Long, dev8: String, rand16: String): String =
            "$SNAPSHOTS_DIR_RELATIVE/snap-$millis-$dev8-$rand16.json.enc"

        /**
         * 16 位小写十六进制随机后缀（64 比特，SecureRandom；Locale.ROOT 防本地化数字形变）。
         *
         * 后缀长度不是装饰（A0 加固）：分片是裸 PUT，唯一性全靠命名——`%016x` 对任意 Long
         * （含负数，按二补码无符号输出）恒为 16 字符，无需截断补齐。
         */
        fun randomSuffix16(): String = String.format(Locale.ROOT, "%016x", shardRandom.nextLong())
    }
}
