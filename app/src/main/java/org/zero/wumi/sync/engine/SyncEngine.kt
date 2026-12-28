package org.zero.wumi.sync.engine

import androidx.room.withTransaction
import android.util.Log
import java.io.IOException
import java.util.Base64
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.data.local.entity.OutboxEntity
import org.zero.wumi.data.local.entity.SettingEntity
import org.zero.wumi.data.local.entity.SyncMeta
import org.zero.wumi.di.ApplicationScope
import org.zero.wumi.di.DeviceId
import org.zero.wumi.di.KEY_LAST_SYNC_AT
import org.zero.wumi.di.KEY_SYNC_URL
import org.zero.wumi.sync.backend.PutResult
import org.zero.wumi.sync.backend.RemoteFile
import org.zero.wumi.sync.backend.ServerBusyException
import org.zero.wumi.sync.backend.SyncBackend
import org.zero.wumi.sync.crypto.CryptoEngine
import org.zero.wumi.sync.crypto.PassStore
import org.zero.wumi.sync.crypto.WrongPassException
import org.zero.wumi.time.NowProvider

/**
 * 全量快照（压实与首初始化共用）：本机当前全表行的 [OpEntity] 集，云端单独成文件。
 *
 * 快照与 ops 分片同一行格式，消费侧经同一 LWW 升序回放合并——新设备（未注册水位）
 * 先应用快照再消费余片，混合回放天然收敛。
 */
@Serializable
private data class Snapshot(val entities: List<OpEntity>)

/**
 * 同步会话引擎（spec §3.2 七步）：本地 Room 唯一真相源不变，云端只存密文分片。
 *
 * 会话流程：
 * ① GET manifest（404 → 首初始化：快照 + outbox 首片 + manifest 全部 create-only 上传）；
 * ② 口令校验值比对（decrypt 失败或 passCheck 不符 → 终止，绝不拉错数据）；
 * ③ 按本机水位拉 ops 分片 → 同 id 多版本按 (updatedAt, deviceId) 升序逐条 LWW 合并入 Room（事务内）；
 * ④ outbox 出队 → 当前行全量转 OpBatch → create-only PUT 新片（片号被占则递增重试）→ 成功后同事务删行；
 * ⑤ PUT manifest（If-Match=会话起始 ETag）→ 412 冲突回①重拉重放（≤3 轮防活锁）；
 * ⑥ ops 片数 > 10 → 全量快照上传 + 清旧片（仅清「全体已注册设备水位均已越过」的片，保留最新 10）；
 * ⑦ 本机水位（=已完整消费的最大片号）随 manifest 写回。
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
 * 水位语义（简化口径）：manifest.devices[deviceId] = 该设备已完整消费的最大 ops 片号；
 * 新设备不在注册表 → 先应用 latestSnapshot 再从头消费全部分片。
 *
 * @param db 本地库（五 DAO + outbox；合并与 outbox 删除均走库事务）
 * @param backendFactory 后端工厂：每次 sync/testConnection 现场构造 [SyncBackend]
 *   （T8 审查 Important 2 修复——注入构造好的单例会在进程启动时冻结 settings 快照，
 *   设置页保存新配置后旧凭据一直用到重启；工厂化让保存即时生效）
 * @param passStore 口令存取（Keystore 加密，见 [PassStore]）
 * @param deviceId 本机设备标识（LWW 决胜与水位注册键）
 * @param clock 时钟注入（快照命名；测试可控）
 * @param scope 防抖调度作用域（@ApplicationScope 进程级单例）；null = 未装配（旧测试直构造），
 *   自动触发为无操作、状态流仅承载手动 sync 的相位
 * @param settings 键值存取（最近同步时间读写 + 已配置门禁）；null 同上
 * @param nowProvider 对时采样落点（v0.4）：会话结束把后端 `Date` 头样本写入偏移；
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

    /** 会话结果：成功 / 失败（中文原因，直供 UI） / 离线（网络层失败，静默待补同步）。 */
    sealed class SyncResult {
        data object Success : SyncResult()

        data class Failed(val reason: String) : SyncResult()

        data object Offline : SyncResult()
    }

    /**
     * 同步状态（明细页角标 / 设置页共享数据源，Task 11）：引擎为 @Singleton 单例，
     * 状态流随引擎驻留进程全局，不另设 SyncStatusHolder。
     *
     * @param phase 当前相位；IDLE 不出角标（未配置用户零打扰）
     * @param lastOkAt 最近一次成功同步的时间戳（epochMillis；初始从 settings `lastSyncAt` 回填）
     * @param reason FAILED 时的中文原因（直供 UI）
     */
    data class SyncUiState(
        val phase: Phase = Phase.IDLE,
        val lastOkAt: Long? = null,
        val reason: String? = null,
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

    /** 连续 503 计数（会话成功清零）：驱动防抖窗口递增与当日冷却门禁。会话线程写、调度线程读，@Volatile 保可见性。 */
    @Volatile
    private var busyCount = 0

    /** 首次进入 503 的时刻（epochMillis）：24h 冷却窗口起点（busyCount 归零后再次限流时重新起算）。 */
    @Volatile
    private var busySince = 0L

    init {
        // 设置页历史写过的 lastSyncAt 异步回填状态（构造不做 I/O）；未装配 scope/settings 时跳过
        if (scope != null && settings != null) {
            scope.launch {
                settings.get(KEY_LAST_SYNC_AT)?.toLongOrNull()?.let { last ->
                    _syncState.value = _syncState.value.copy(lastOkAt = last)
                }
            }
        }
    }

    /**
     * 执行一次完整同步会话（幂等：重复执行收敛到同一终态）。
     *
     * 失败语义：口令未配置/错误 → [SyncResult.Failed]；网络层（IOException）→ [SyncResult.Offline]；
     * 服务端限流（[ServerBusyException]）→ [SyncResult.Failed]（busyCount 递增驱动退避，成功后清零）；
     * 其余非预期异常 → [SyncResult.Failed]（固定中文文案，Log.e 记录细节）；
     * 分片损坏（GCM 失败/JSON 畸形）→ 跳过该片继续，不致整体失败（spec §5）。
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
            _syncState.value = _syncState.value.copy(phase = Phase.SYNCING, reason = null)
            val result = try {
                doSync()
            } catch (e: CancellationException) {
                _syncState.value = _syncState.value.copy(phase = Phase.IDLE)
                throw e
            }
            when (result) {
                is SyncResult.Success -> {
                    busyCount = 0 // 会话成功：503 退避计数与冷却窗口一并复位
                    val now = clock()
                    settings?.put(SettingEntity(KEY_LAST_SYNC_AT, now.toString()))
                    _syncState.value = SyncUiState(Phase.OK, lastOkAt = now, reason = null)
                }
                SyncResult.Offline -> _syncState.value = _syncState.value.copy(phase = Phase.OFFLINE)
                is SyncResult.Failed -> _syncState.value = _syncState.value.copy(phase = Phase.FAILED, reason = result.reason)
            }
            return result
        } finally {
            syncing.set(false)
        }
    }

    /**
     * 脏触发防抖调度（业务写入 30s / 回前台 5s 共用入口）：防抖窗口内的新请求合并为一次
     * （同一时刻只有一个排期任务）；到点后过两道门禁——outbox 为空不触发、未配置不触发——
     * 通过才调 [sync]。「已有会话在途」门禁内移至 [sync] 入口 CAS：撞锁返回的 Failed 不写
     * 状态流，此处直接忽略结果即可（角标语义不受污染，outbox 残留由下个触发点补推）。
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
            if (db.outboxDao().pending().isNotEmpty() && isConfigured()) sync()
        }
    }

    /** 同步是否已配置（syncUrl 非空）：自动触发与下拉刷新的统一门禁；未装配 settings 视为未配置。 */
    suspend fun isConfigured(): Boolean = !settings?.get(KEY_SYNC_URL).isNullOrBlank()

    /** 断开同步后清空状态流（角标回到隐藏态）；lastSyncAt 键由设置页断开流程删除。 */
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
            val backend = backendFactory()
            try {
                runSession(backend, pass)
            } finally {
                // 对时采样（v0.4）：会话内任一成功响应的 `Date` 头即服务器钟样本，会话成败与否
                // 均采样（失败会话同样见过响应）；sampledAt 取真实墙钟而非注入 clock——采样度量
                // 的是本机系统钟与服务器钟的偏差，测试冻结的假时钟不得污染偏移
                backend.lastServerTimeMs?.let { nowProvider?.setOffset(it, System.currentTimeMillis()) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ServerBusyException) {
            // 503 限流：计数递增（首次记冷却起点），映射为可自动重试的失败——防抖窗口随 busyCount 递增
            busyCount += 1
            if (busyCount == 1) busySince = clock()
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

    // ---- 会话主体（≤3 轮 manifest 乐观锁重试） ----

    private suspend fun runSession(backend: SyncBackend, pass: CharArray): SyncResult {
        var maxPushedSeq = 0 // 本会话内已确认写上云端的最大片号（含冲突轮残留，防孤儿片丢失）
        for (round in 1..MAX_ROUNDS) {
            val file = backend.get(MANIFEST_PATH)
            if (file == null) {
                // ① 首初始化：快照 + outbox 首片 + manifest，全部 create-only（裁决 B：
                // 双设备并发首初始化互不清除，Conflict 者落回正常同步流）
                backend.mkdir(ROOT)
                backend.mkdir(OPS_DIR)
                backend.mkdir(SNAPSHOTS_DIR)
                val snapshotName = putSnapshot(backend, pass, collectSnapshotEntities())
                val pending = db.outboxDao().pending()
                if (pending.isNotEmpty()) {
                    maxPushedSeq = pushShards(backend, pass, startSeq = 0, pending)
                }
                val cursor = maxPushedSeq
                val manifest = Manifest(
                    devices = mapOf(deviceId to cursor.toLong()),
                    opsCursor = cursor,
                    latestSnapshot = snapshotName,
                    passCheck = passCheckOf(pass),
                )
                when (backend.put(MANIFEST_PATH, encrypt(pass, SyncJson.encodeToString(manifest)), SyncBackend.IF_NONE_MATCH_CREATE)) {
                    is PutResult.Ok -> {
                        db.withTransaction { db.outboxDao().deleteBySeqs(pending.map { it.seq }) }
                        return SyncResult.Success
                    }
                    is PutResult.Conflict -> continue // 他设备先建成仓库：下一轮走正常流
                }
            }

            // ② 口令闸：manifest 能解密 + 校验值相符才继续（GCM 失败由外层映射「口令错误」）
            val manifest = decodeManifest(pass, file.bytes)
            if (manifest.passCheck != passCheckOf(pass)) return SyncResult.Failed("口令错误")

            // ③ 拉取合并：水位之后的全部分片（含 list 发现的孤儿片）
            val existingSeqs = backend.list(OPS_DIR).mapNotNull(::shardSeqOf).sorted()
            val effectiveCursor = maxOf(manifest.opsCursor, existingSeqs.lastOrNull() ?: 0)
            pullAndMerge(backend, pass, manifest, effectiveCursor)

            // ④ outbox 出队推送（无可推返回 null）
            val pending = db.outboxDao().pending()
            if (pending.isNotEmpty()) {
                maxPushedSeq = maxOf(maxPushedSeq, pushShards(backend, pass, effectiveCursor, pending))
            }

            // ⑤⑦ manifest 写回：opsCursor 覆盖已知最大片号，水位=本机已消费到的片号
            val newCursor = maxOf(effectiveCursor, maxPushedSeq)
            val next = manifest.copy(
                devices = manifest.devices + (deviceId to newCursor.toLong()),
                opsCursor = newCursor,
            )
            if (next == manifest) return SyncResult.Success // 无新片且水位未变：幂等空转
            when (val put = backend.put(MANIFEST_PATH, encrypt(pass, SyncJson.encodeToString(next)), file.etag)) {
                is PutResult.Ok -> {
                    // ⑥ 压实：片数超限 → 快照 + 清全体已消费的旧片
                    compactIfNeeded(backend, pass, next, put.etag, existingSeqs)
                    return SyncResult.Success
                }
                is PutResult.Conflict -> continue // 412 → 回①重拉重放
            }
        }
        return SyncResult.Failed("云端冲突重试超过 3 轮")
    }

    // ---- ③ 拉取与合并 ----

    /** 拉取水位之后的分片并 LWW 合并入库；新设备（未注册）先应用最新快照（快照+ops 混合回放）。 */
    private suspend fun pullAndMerge(backend: SyncBackend, pass: CharArray, manifest: Manifest, effectiveCursor: Int) {
        val watermark = (manifest.devices[deviceId] ?: 0L).toInt()
        val collected = mutableListOf<OpEntity>()

        if (deviceId !in manifest.devices && manifest.latestSnapshot != null) {
            val snapshotFile = backend.get("$ROOT/${manifest.latestSnapshot}")
            if (snapshotFile != null) {
                orNull { decodeSnapshot(pass, snapshotFile.bytes) }?.let { collected += it.entities }
            }
        }
        for (seq in watermark + 1..effectiveCursor) {
            val shard = backend.get(opsPath(seq)) ?: continue // 已被压实清空的片：内容在快照里
            val batch = orNull { decodeOps(pass, shard.bytes) } ?: continue // 损坏片跳过不崩（spec §5）
            collected += batch.entities
        }
        if (collected.isEmpty()) return

        db.withTransaction {
            collected.filter { it.table == TABLE_ACCOUNT }.mergeInto(
                fetch = { db.accountDao().getById(it) },
                decode = ::accountFromJson,
                write = { db.accountDao().upsert(it) },
            )
            collected.filter { it.table == TABLE_CATEGORY }.mergeInto(
                fetch = { db.categoryDao().getById(it) },
                decode = ::categoryFromJson,
                write = { db.categoryDao().upsert(it) },
            )
            collected.filter { it.table == TABLE_TRANSACTION }.mergeInto(
                fetch = { db.transactionDao().getById(it) },
                decode = ::transactionFromJson,
                write = { db.transactionDao().insert(it) },
            )
            collected.filter { it.table == TABLE_CURRENCY }.mergeInto(
                fetch = { db.currencyDao().getByCodeAny(it) },
                decode = ::currencyFromJson,
                write = { db.currencyDao().upsertAll(listOf(it)) },
            )
        }
    }

    /**
     * 同 id 多版本按 (updatedAt, deviceId) 升序回放（升序铁律——消灭边界 (a) 顺序依赖与
     * (c) 链环）；merge 返回 null 表示远端墓碑胜出，改以墓碑行本身继续回放并落库
     * （保持墓碑可见性，压制后续到达的更旧活行）。终态与本地原行相同则免写。
     */
    private suspend fun <T : SyncMeta> List<OpEntity>.mergeInto(
        fetch: suspend (String) -> T?,
        decode: (JsonObject) -> T,
        write: suspend (T) -> Unit,
    ) {
        for ((id, versions) in groupBy { it.id }) {
            val sorted = versions.sortedWith(
                compareBy({ it.payload.updatedAtOf() }, { it.payload.deviceIdOf() }),
            )
            val original = fetch(id)
            var state = original
            for (op in sorted) {
                val remote = decode(op.payload)
                state = MergeEngine.merge(state, remote) ?: remote
            }
            if (state != null && state != original) write(state)
        }
    }

    // ---- ④ outbox 出队推送 ----

    /** outbox 去重读出（只存 id 不存载荷）→ 当前行全量转 OpEntity；行已物理删则丢弃该条。 */
    private suspend fun currentOp(entry: OutboxEntity): OpEntity? = when (entry.entityType) {
        TABLE_ACCOUNT -> db.accountDao().getById(entry.recordId)?.let { OpEntity(TABLE_ACCOUNT, it.id, accountToJson(it)) }
        TABLE_CATEGORY -> db.categoryDao().getById(entry.recordId)?.let { OpEntity(TABLE_CATEGORY, it.id, categoryToJson(it)) }
        TABLE_TRANSACTION -> db.transactionDao().getById(entry.recordId)?.let { OpEntity(TABLE_TRANSACTION, it.id, transactionToJson(it)) }
        TABLE_CURRENCY -> db.currencyDao().getByCodeAny(entry.recordId)?.let { OpEntity(TABLE_CURRENCY, it.code, currencyToJson(it)) }
        else -> null // 未知表（前向兼容）：跳过
    }

    /**
     * 推送 outbox：按 seq 升序读出 → (entityType, recordId) 去重取当前行 → ≤500 条/片
     * create-only PUT（片号被占递增重试）→ 全部成功后**同一事务**删 outbox 行。
     *
     * @return 最后占用的片号；net 效果至少一次推送（PUT 成功而删行失败时下轮重推，LWW 幂等）
     */
    private suspend fun pushShards(backend: SyncBackend, pass: CharArray, startSeq: Int, pending: List<OutboxEntity>): Int {
        val ops = LinkedHashMap<String, OpEntity>()
        for (entry in pending.sortedBy { it.seq }) {
            currentOp(entry)?.let { ops["${entry.entityType}/${entry.recordId}"] = it }
        }
        var seq = startSeq
        if (ops.isNotEmpty()) {
            for (chunk in ops.values.chunked(SHARD_MAX_ENTITIES)) {
                seq = putNextFreeShard(backend, pass, seq, chunk)
            }
        }
        db.withTransaction { db.outboxDao().deleteBySeqs(pending.map { it.seq }) }
        return seq
    }

    /** 从 [fromSeq]+1 起寻找空闲片号写入（create-only；被占=并发或孤儿片，递增重试）。 */
    private suspend fun putNextFreeShard(backend: SyncBackend, pass: CharArray, fromSeq: Int, entities: List<OpEntity>): Int {
        var seq = fromSeq
        repeat(SHARD_SLOT_RETRIES) {
            seq++
            val bytes = encrypt(pass, SyncJson.encodeToString(OpBatch(seq, deviceId, entities)))
            when (backend.put(opsPath(seq), bytes, SyncBackend.IF_NONE_MATCH_CREATE)) {
                is PutResult.Ok -> return seq
                is PutResult.Conflict -> Unit
            }
        }
        throw IllegalStateException("ops shard slot exhausted beyond seq $fromSeq")
    }

    // ---- ⑥ 压实 ----

    /**
     * 片数 > 10 时压实：上传全量快照 → manifest 指向新快照（If-Match）→ 清旧片。
     *
     * 清片门槛：seq ≤ (opsCursor - 10) 且 ≤ **全体已注册设备的最小水位**——保证任何已注册
     * 设备都不会再拉被清的片；未注册的新设备由 manifest.latestSnapshot 先行快照兜底。
     * 清片实现为覆写空批次（SyncBackend 无 delete 原语）：清后的片解密为 0 实体，消费即无操作。
     *
     * 已知窄窗（记录在案）：新设备若恰在「读到旧 manifest」与「拉片」之间撞上首次压实清片，
     * 可能错过被清内容——需要新设备同步与首次压实严格并发才会发生，家庭共享上线前一并重审。
     */
    private suspend fun compactIfNeeded(backend: SyncBackend, pass: CharArray, current: Manifest, etag: String, existingSeqs: List<Int>) {
        try {
            if (existingSeqs.size <= KEEP_SHARDS) return
            val minWatermark = current.devices.values.minOrNull() ?: return
            val clearable = existingSeqs.filter { it <= current.opsCursor - KEEP_SHARDS && it <= minWatermark }
            if (clearable.isEmpty()) return

            val snapshotName = putSnapshot(backend, pass, collectSnapshotEntities())
            val next = current.copy(latestSnapshot = snapshotName)
            when (backend.put(MANIFEST_PATH, encrypt(pass, SyncJson.encodeToString(next)), etag)) {
                is PutResult.Ok -> clearable.forEach { seq ->
                    // manifest 先行（读新 manifest 的新设备走快照），随后才清片，最小化窄窗
                    backend.put(opsPath(seq), encrypt(pass, SyncJson.encodeToString(OpBatch(seq, deviceId, emptyList()))), null)
                }
                is PutResult.Conflict -> Unit // 他设备抢先更新：本轮放弃压实（快照成无害孤儿），下轮重试
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 压实是尽力而为：任何失败不影响本次同步已交付的数据正确性
        }
    }

    // ---- 快照与工具 ----

    /** 全表全量（含墓碑）转 [OpEntity]。 */
    private suspend fun collectSnapshotEntities(): List<OpEntity> =
        db.accountDao().allForBackup().map { OpEntity(TABLE_ACCOUNT, it.id, accountToJson(it)) } +
            db.categoryDao().allForBackup().map { OpEntity(TABLE_CATEGORY, it.id, categoryToJson(it)) } +
            db.transactionDao().allForBackup().map { OpEntity(TABLE_TRANSACTION, it.id, transactionToJson(it)) } +
            db.currencyDao().allForBackup().map { OpEntity(TABLE_CURRENCY, it.code, currencyToJson(it)) }

    /** 上传快照（create-only，文件名含时钟戳防覆盖）；返回仓内相对路径（manifest.latestSnapshot 值）。 */
    private suspend fun putSnapshot(backend: SyncBackend, pass: CharArray, entities: List<OpEntity>): String {
        var attempt = 0
        while (true) {
            val stamp = if (attempt == 0) "${clock()}" else "${clock()}-$attempt"
            val relative = "$SNAPSHOTS_DIR_RELATIVE/snap-$stamp.json.enc"
            val bytes = encrypt(pass, SyncJson.encodeToString(Snapshot(entities)))
            when (backend.put("$ROOT/$relative", bytes, SyncBackend.IF_NONE_MATCH_CREATE)) {
                is PutResult.Ok -> return relative
                is PutResult.Conflict -> attempt++ // 同毫秒撞名：换名重试
            }
        }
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

    private fun shardSeqOf(file: RemoteFile): Int? =
        file.path.removePrefix("$OPS_DIR/").removeSuffix(".json.enc").toIntOrNull()

    private fun JsonObject.updatedAtOf(): Long = getValue("updatedAt").jsonPrimitive.long

    private fun JsonObject.deviceIdOf(): String = getValue("deviceId").jsonPrimitive.content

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

        /** 快照在 manifest 中记录的仓内相对路径前缀（latestSnapshot 字段值）。 */
        private const val SNAPSHOTS_DIR_RELATIVE = "snapshots"

        /** 表名（与 outbox.entityType / OpEntity.table 同域）。 */
        private const val TABLE_ACCOUNT = "account"
        private const val TABLE_CATEGORY = "category"
        private const val TABLE_TRANSACTION = "transaction"
        private const val TABLE_CURRENCY = "currency"

        /** manifest 乐观锁重试轮数上限（spec §3.2⑤ 防活锁）。 */
        private const val MAX_ROUNDS = 3

        /** ops 分片容量上限（spec §3.1 ≤500 条/片）。 */
        private const val SHARD_MAX_ENTITIES = 500

        /** 压实保留的最近片数。 */
        private const val KEEP_SHARDS = 10

        /** 片号占用的递增重试上限（create-only 冲突=并发或孤儿片）。 */
        private const val SHARD_SLOT_RETRIES = 64

        /** manifest 口令校验值的固定派生盐（跨设备确定性；与 KEK 盐不同源）。 */
        private val PASS_CHECK_SALT = "wumi-manifest-passcheck-v1".toByteArray(Charsets.UTF_8)

        /** ops 片文件名：`ops/%04d.json.enc`（spec §3.1）。 */
        fun opsPath(seq: Int): String = "$OPS_DIR/" + seq.toString().padStart(4, '0') + ".json.enc"
    }
}
