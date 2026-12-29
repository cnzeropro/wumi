package org.zero.wumi.data.backup

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.zero.wumi.data.local.DefaultFx
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.entity.AccountEntity
import org.zero.wumi.data.local.entity.CategoryEntity
import org.zero.wumi.data.local.entity.CurrencyEntity
import org.zero.wumi.data.local.entity.OutboxEntity
import org.zero.wumi.data.local.entity.SettingEntity
import org.zero.wumi.data.local.entity.TransactionEntity
import org.zero.wumi.di.KEY_SYNC_DAV_PASS
import org.zero.wumi.sync.crypto.AndroidPassStore
import org.zero.wumi.sync.engine.KEY_ABANDONED_FILES
import org.zero.wumi.sync.engine.KEY_CONSUMED_SHARDS
import org.zero.wumi.sync.engine.KEY_PUSH_SEQ
import org.zero.wumi.sync.engine.KEY_RECONCILE_PENDING
import org.zero.wumi.sync.engine.KEY_SEEN_SNAPSHOTS
import org.zero.wumi.sync.engine.KEY_UNREADABLE_FAILURES
import org.zero.wumi.time.KEY_CLOCK_OFFSET_MS
import org.zero.wumi.time.KEY_NOW_FLOOR_MS
import org.zero.wumi.time.NowProvider
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** settings 键：设备身份（与 `DatabaseModule.DEVICE_ID_KEY` 同源；后者 private 不可见，故以字面量定义）。 */
private const val DEVICE_ID_SETTING_KEY = "deviceId"

/**
 * 本机态 settings 键：不入备份/导出，恢复时保留本机现值（v0.3 终审必修 F-1）。
 *
 * - `deviceId`：设备身份，同步基因的「最后修改者」；随备份走会让换机后的两台设备共用同一身份；
 * - 同步凭据与口令校验材料（WebDAV 应用密码明文、Keystore 口令密文、PassStore 校验盐与
 *   校验值）：设备私有秘密，随 JSON 导出/滚动备份离开设备即扩大泄露面
 *   （passCheck/passStoreSalt 是加密口令的离线验证材料）；
 * - `clockOffsetMs`：本机钟相对服务器钟的对时偏移（v0.4），随备份走会让本机偏移错套他机时钟；
 * - `nowFloorMs`：时间源单调下限（终审 I-1），同属「本机的钟」的属性，口径与 `clockOffsetMs` 一致；
 * - 同步进度态四键（v0.4 manifest v2）：`consumedShards`/`seenSnapshots`/`pushSeq`/
 *   `reconcilePending`；
 * - 不可读文件两键（v0.4 spec §4）：`unreadableFailures`/`abandonedFiles`——描述云端文件的
 *   可读性，与本地数据无关，恢复时保留。
 *
 * **唯一例外**：`consumedShards`/`seenSnapshots` 描述「本机数据相对同步线的消费进度」，
 * 属于本机数据的一部分而非独立于数据的设备属性——不入备份（数据与进度必须同源），
 * 恢复时也**不保留**（[restoreFrom] 归零，见其 KDoc）；这是「恢复时保留本机现值」机制的
 * 唯一例外。`pushSeq`（单调计数，随机后缀兜底唯一性）与 `reconcilePending`（对云端清单的
 * 义务，与本地数据无关）照旧保留。
 */
private val DEVICE_LOCAL_SETTINGS_KEYS = setOf(
    DEVICE_ID_SETTING_KEY,
    AndroidPassStore.KEY_SYNC_PASS_ENC,
    AndroidPassStore.KEY_PASS_SALT,
    AndroidPassStore.KEY_PASS_CHECK,
    KEY_SYNC_DAV_PASS,
    // 对时偏移与单调下限是「本机钟相对服务器钟」的属性（v0.4 Task 4 / 终审 I-1）：随备份走到
    // 他机会把 A 机偏移套到 B 机钟上；恢复时保留本机现值，下次同步会重新采样校正
    KEY_CLOCK_OFFSET_MS,
    KEY_NOW_FLOOR_MS,
    // 同步进度态（v0.4 manifest v2）：进度随本机数据走、义务与计数随本机行为走，均不得
    // 随备份迁移；恢复时的差异处理见 restoreFrom
    KEY_CONSUMED_SHARDS,
    KEY_SEEN_SNAPSHOTS,
    KEY_PUSH_SEQ,
    KEY_RECONCILE_PENDING,
    // 不可读文件的失败计数与放弃（v0.4 spec §4）：描述云端文件的可读性，恢复时保留
    KEY_UNREADABLE_FAILURES,
    KEY_ABANDONED_FILES,
)

/**
 * 备份文件顶层结构；formatVersion 用于未来格式演进（spec §9.2）。
 *
 * v2 起含币种表；v1 旧文件缺 `currencies` 字段，decode 时按缺省空列表补齐（向后兼容）。
 * `settings` 不含本机态键（[DEVICE_LOCAL_SETTINGS_KEYS]）：设备身份与同步凭据/口令校验
 * 材料属设备私有，不入备份与导出；[BackupManager.restoreFrom] 恢复时保留本机现值。
 */
@Serializable
data class BackupFile(
    val formatVersion: Int = 2,
    val exportedAt: String,
    val accounts: List<AccountEntity>,
    val categories: List<CategoryEntity>,
    val transactions: List<TransactionEntity>,
    val settings: List<SettingEntity>,
    val currencies: List<CurrencyEntity> = emptyList(),
)

/**
 * 本地备份（spec §9.2）。
 *
 * 写入策略：先写 `.json.tmp` 临时文件再原子 `renameTo` 最终名——防止写一半崩溃留下残缺备份；
 * 保留策略：滚动保留最近 [rotate] 份（默认 7），按文件名（内嵌时间戳）倒序判定新旧。
 */
class BackupManager(
    private val db: WumiDatabase,
    private val dir: File,
    private val deviceId: String,   // 币种兜底种子的归属设备（与 WumiDbCallback 同源）
    /** 同步基因时间戳源（对时偏移，v0.4）：兜底种子的时间戳经它取值，与 DefaultFx.defs 其它调用点一致。 */
    private val nowProvider: NowProvider = NowProvider(),
) {
    // encodeDefaults：formatVersion 等默认值字段必须显式落盘（与 JsonExporter 口径一致）
    private val json = Json { prettyPrint = true; encodeDefaults = true }
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    init {
        dir.mkdirs()
    }

    /** 一致性快照（读事务，5 表含软删墓碑）。[backupNow] 与导出页共用单一出口。 */
    suspend fun snapshot(now: LocalDateTime = LocalDateTime.now()): BackupFile = db.withTransaction {
        BackupFile(
            exportedAt = now.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
            accounts = db.accountDao().allForBackup(),
            categories = db.categoryDao().allForBackup(),
            transactions = db.transactionDao().allForBackup(),
            // 本机态键（设备身份/同步凭据/口令校验材料）不入备份；导出页走同一出口同享口径
            settings = db.settingDao().allForBackup().filter { it.key !in DEVICE_LOCAL_SETTINGS_KEYS },
            currencies = db.currencyDao().allForBackup(),
        )
    }

    /** 全量导出为单 JSON 文件（含软删墓碑），返回原子 rename 后的最终文件。 */
    suspend fun backupNow(): File = withContext(Dispatchers.IO) {
        val snapshotData = snapshot()
        val tmp = File(dir, "wumi-backup-${LocalDateTime.now().format(stamp)}.json.tmp")
        tmp.writeText(json.encodeToString(snapshotData))
        val final = File(dir, tmp.name.removeSuffix(".tmp"))
        if (!tmp.renameTo(final)) {
            tmp.delete()
            error("backup rename failed: ${tmp.path}")
        }
        final
    }

    /** 滚动保留最近 [keep] 份备份，删除其余最旧的。 */
    suspend fun rotate(keep: Int = 7) = withContext(Dispatchers.IO) {
        dir.listFiles { f -> f.name.startsWith("wumi-backup-") && f.name.endsWith(".json") }
            ?.sortedByDescending { it.name }
            ?.drop(keep)
            ?.forEach { it.delete() }
        Unit
    }

    /**
     * 从备份文件恢复：先清空全库再整表导入（恢复场景专用，接受 formatVersion 1~2）。
     *
     * 注意 `clearAllTables()` 禁止在事务内调用（Room 限制），故先清库，
     * 再单独事务批量 upsert 以提高写入效率。
     * **清库→回填→兜底种子整段不可取消**（T1 审查遗留 2a）：协程中断若落在清库与回填之间
     * 会留下空库；`NonCancellable` 保证恢复原子完成，取消在完成后才抛回调用方。
     * 兜底：v1 旧文件无币种数据（v2 文件币种也可能为空），clearAllTables 后汇率表
     * 可能被清空——最后按 [DefaultFx] 缺省种子补齐，保证恢复后仍可记外币账；
     * 判空口径为含墓碑的全表 COUNT（T1 审查遗留 2b，与 WumiDbCallback 一致）——
     * 用户删光币种（留墓碑）后恢复不会被重新种回。
     *
     * 本机态键（[DEVICE_LOCAL_SETTINGS_KEYS]）不随备份走，但 clearAllTables 会连带清掉——
     * 清库前先读出本机现值，回填后原样写回：同机恢复同步配置不变；异机恢复保留
     * 本机值、备份来源设备的值不覆盖进来（旧版本备份文件里残留的本机态键同样滤除）。
     * 设备身份（`deviceId`）自 v0.4 起只存于 SharedPreferences，恢复不往 Room 回写该键
     * （终审 B Minor 5：旧兜底每次恢复都会复活一个无人读取的 Room 孤儿键）。
     *
     * **消费进度归零（本机态「恢复时保留」的唯一例外）**：`consumedShards`/`seenSnapshots`
     * 在回填完成后删除（缺失即空集）。进度描述「本机数据已消费到同步线的哪个位置」，数据被
     * 换成备份内容后这份进度就是假的——(a) 备份之后从云端消费过的他人变更在本机已不存在，
     * 却因「已消费」永不再拉，设备间永久静默分叉；(b) 更危险的是恢复过的设备带着过期进度
     * 通过「清单分片全部已消费」的压实前置检查，用回滚后的数据压实，清单清空后那批分片的
     * 数据就从同步线上消失。归零后的语义结论：恢复 = 本地数据回滚到备份；下次同步按 LWW
     * 重新对齐同步线（已同步过的变更会回来，未同步过的变更被干净撤销）。`pushSeq`（单调
     * 计数，随机后缀兜底唯一性）与 `reconcilePending`（对云端清单的义务，与本地数据无关）照旧保留。
     *
     * **备份的全部行重新入 outbox（spec §1.7「恢复备份的完整语义」，终审 B Minor 6）**：
     * outbox 随 `clearAllTables()` 一并清空，而已注册的设备不会触发「未注册即广播」——备份里
     * 从未上云的行（拍备份时的待传变更）若不补队列就只留本机。重新入队后下次同步既按进度
     * 归零全量重拉，又把备份内容重放一遍：云端已有的更新版本按 LWW 胜出（不覆盖、不复活
     * 已删数据），从未上云的行得以传播。queuedAt 统一取恢复时刻（[NowProvider.now]）。
     *
     * **调用方必须保证恢复期间没有在途同步会话**（先等会话结束、再暂停新会话——spec §1.7
     * 已知约束）：本方法与 SyncEngine 会话之间没有互斥，若恢复落在某个会话的中途，该会话
     * 内存里的进度集合会在恢复之后被原样回写，「进度归零」被击穿。v0.4 的恢复备份尚无
     * 生产调用方（仅测试调用），恢复入口接入 UI 前必须落实此约束。
     */
    suspend fun restoreFrom(file: File) {
        val data = withContext(Dispatchers.IO) { json.decodeFromString<BackupFile>(file.readText()) }
        require(data.formatVersion <= 2) { "unsupported backup formatVersion: ${data.formatVersion}" }
        withContext(Dispatchers.IO + NonCancellable) {
            // 本机态键不随备份走（见上）：clearAllTables 前先抢救本机现值
            val localValues = db.withTransaction {
                DEVICE_LOCAL_SETTINGS_KEYS.associateWith { db.settingDao().get(it) }
            }
            db.clearAllTables()
            db.withTransaction {
                data.accounts.forEach { db.accountDao().upsert(it) }
                data.categories.forEach { db.categoryDao().upsert(it) }
                data.transactions.forEach { db.transactionDao().insert(it) }
                // 回填同样滤本机态键：旧版本 App 产出的备份可能仍带这些键（全表入备份），
                // 恢复时不得让他机身份/凭据覆盖本机
                data.settings.filter { it.key !in DEVICE_LOCAL_SETTINGS_KEYS }
                    .forEach { db.settingDao().put(it) }
                db.currencyDao().upsertAll(data.currencies)
                // 本机态键原样写回：原先非 null 的恢复原值，原先为 null 的保持缺失
                DEVICE_LOCAL_SETTINGS_KEYS.forEach { key ->
                    localValues[key]?.let { db.settingDao().put(SettingEntity(key, it)) }
                }
                // 消费进度归零（见 KDoc「消费进度归零」段）：数据已回滚，进度必须一并作废
                db.settingDao().delete(KEY_CONSUMED_SHARDS)
                db.settingDao().delete(KEY_SEEN_SNAPSHOTS)
                // 备份的全部行重新入 outbox（见 KDoc「备份的全部行重新入 outbox」段）：
                // entityType 与引擎约定同域（account/category/transaction/currency，币种的
                // recordId 是 code）；queuedAt 取恢复时刻，与各仓库「每操作一次 now 复用」口径一致
                val queuedAt = nowProvider.now()
                data.accounts.forEach { db.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = it.id, queuedAt = queuedAt)) }
                data.categories.forEach { db.outboxDao().enqueue(OutboxEntity(entityType = "category", recordId = it.id, queuedAt = queuedAt)) }
                data.transactions.forEach { db.outboxDao().enqueue(OutboxEntity(entityType = "transaction", recordId = it.id, queuedAt = queuedAt)) }
                data.currencies.forEach { db.outboxDao().enqueue(OutboxEntity(entityType = "currency", recordId = it.code, queuedAt = queuedAt)) }
            }
            if (db.currencyDao().countAll() == 0L) {
                // 兜底种子时间戳走注入的统一时间源（对时偏移随种子落到同步基因，与
                // DefaultFx.defs 的其它调用点一致；Task 9 B5 对齐——旧实现取系统钟）
                db.currencyDao().upsertAll(DefaultFx.defs(nowProvider.now(), deviceId))
            }
        }
    }
}
