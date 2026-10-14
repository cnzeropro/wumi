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
import org.zero.wumi.data.local.entity.SettingEntity
import org.zero.wumi.data.local.entity.TransactionEntity
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 备份文件顶层结构；formatVersion 用于未来格式演进（spec §9.2）。
 *
 * v2 起含币种表；v1 旧文件缺 `currencies` 字段，decode 时按缺省空列表补齐（向后兼容）。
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
            settings = db.settingDao().allForBackup(),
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
     */
    suspend fun restoreFrom(file: File) {
        val data = withContext(Dispatchers.IO) { json.decodeFromString<BackupFile>(file.readText()) }
        require(data.formatVersion <= 2) { "unsupported backup formatVersion: ${data.formatVersion}" }
        withContext(Dispatchers.IO + NonCancellable) {
            db.clearAllTables()
            db.withTransaction {
                data.accounts.forEach { db.accountDao().upsert(it) }
                data.categories.forEach { db.categoryDao().upsert(it) }
                data.transactions.forEach { db.transactionDao().insert(it) }
                data.settings.forEach { db.settingDao().put(it) }
                db.currencyDao().upsertAll(data.currencies)
            }
            if (db.currencyDao().countAll() == 0L) {
                db.currencyDao().upsertAll(DefaultFx.defs(System.currentTimeMillis(), deviceId))
            }
        }
    }
}
