package org.zero.wumi.data.local

import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import org.zero.wumi.data.local.entity.CategoryEntity
import org.zero.wumi.data.local.entity.CategoryType

/** 默认一级分类种子（spec 调研结论：冷启动无分类是记账 App 大忌）。 */
object DefaultSeed {
    val expense = listOf(
        "餐饮" to "🍜", "交通" to "🚌", "购物" to "🛍️", "居住" to "🏠", "娱乐" to "🎮",
        "医疗" to "💊", "教育" to "📚", "人情" to "🧧", "其他" to "📦",
    )
    val income = listOf("工资" to "💰", "奖金" to "🎁", "理财" to "📈", "红包" to "🧧", "其他" to "💵")

    /**
     * 生成全部种子分类（收入 + 支出）。
     * id 用 [SeedIds] 确定性派生：跨设备同 (type, name) 同 id，同步合并幂等
     * （uuid7 会使各设备种子 id 不同，合并出两套默认分类）。
     */
    fun categories(now: Long, deviceId: String): List<CategoryEntity> =
        (expense.mapIndexed { i, (n, e) -> CategoryEntity(SeedIds.category(CategoryType.EXPENSE, n), null, CategoryType.EXPENSE, n, e, i, null, now, now, null, deviceId) } +
            income.mapIndexed { i, (n, e) -> CategoryEntity(SeedIds.category(CategoryType.INCOME, n), null, CategoryType.INCOME, n, e, i, null, now, now, null, deviceId) })
}

/**
 * 预置默认分类与币种的数据库回调，供 Hilt 模块以 addCallback 挂载。
 *
 * 用 [onOpen] 而非 onCreate 做幂等种子：deviceId 读取会先用无 callback 的独立连接
 * 建库，主库打开时文件已存在，onCreate 不再触发；改为「表空才插入」，与建库顺序无关。
 * 以全表 COUNT（含已软删）判断是否种过，避免用户删光分类后重启被重新种回。
 * INSERT 包在事务里：首启中途被杀时种子要么全写入要么全回滚，不会残留半份种子。
 *
 * 分类与币种各自独立 COUNT 守卫 + 独立事务：v0.1→v0.2 升级库分类已有而 currencies
 * 为空，若共用守卫或提前 return，币种种子将永远不会落地。
 *
 * [onOpen] 末尾追加存量重映射（v0.4 spec §2）：旧版本各设备用 uuid7 种出的种子 id
 * 各不相同，升级后由 [remapLegacySeeds] 一次性收敛到 [SeedIds] 确定性 id——
 * 交易引用跟随、旧行软删墓碑、确定性行补齐，outbox 入队供同步传播，幂等可重跑。
 */
class WumiDbCallback(private val deviceId: String) : RoomDatabase.Callback() {
    override fun onOpen(db: SupportSQLiteDatabase) {
        super.onOpen(db)
        val now = System.currentTimeMillis()
        val categoriesSeeded = db.query("SELECT COUNT(*) FROM categories").use { cursor ->
            cursor.moveToFirst()
            cursor.getLong(0) > 0L
        }
        if (!categoriesSeeded) {
            db.beginTransaction()
            try {
                DefaultSeed.categories(now, deviceId).forEach { c ->
                    db.execSQL(
                        // VALUES 顺序须与 categories 列顺序严格一致：
                        // id, parentId, type, name, emoji, sortOrder, archivedAt, createdAt, updatedAt, deletedAt, deviceId
                        "INSERT INTO categories VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                        arrayOf(c.id, c.parentId, c.type, c.name, c.emoji, c.sortOrder, c.archivedAt, c.createdAt, c.updatedAt, c.deletedAt, c.deviceId),
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        // 币种种子：仅首次（幂等），后续汇率由周期拉取/用户手改维护，种子不覆盖
        val currenciesSeeded = db.query("SELECT COUNT(*) FROM currencies").use { cursor ->
            cursor.moveToFirst()
            cursor.getLong(0) > 0L
        }
        if (!currenciesSeeded) {
            db.beginTransaction()
            try {
                DefaultFx.defs(now, deviceId).forEach { c ->
                    db.execSQL(
                        // VALUES 顺序须与 currencies 列顺序严格一致（与 MIGRATION_1_2 建表列序一致）：
                        // code, name, symbol, decimals, rateToBase, rateUpdatedAt, id, createdAt, updatedAt, deletedAt, deviceId
                        "INSERT OR IGNORE INTO currencies VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                        arrayOf(c.code, c.name, c.symbol, c.decimals, c.rateToBase, c.rateUpdatedAt, c.id, c.createdAt, c.updatedAt, c.deletedAt, c.deviceId),
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        // 存量重映射：把旧版本 uuid7 种出的错配行收敛到确定性 id（幂等，无错配行时 no-op）
        remapLegacySeeds(db, now)
    }

    /**
     * 存量重映射（幂等启动修复，v0.4 spec §2）：对每个种子定义，查同 (type, name)（分类）
     * 或同 code（币种）且 id ≠ 确定性 id、deletedAt IS NULL 的存量错配行，逐条收敛：
     *
     * - 分类：错配行按 `ORDER BY updatedAt DESC` 逐条处理（多行双套脏数据时以最新行为
     *   继承源，收敛结果不依赖 SQLite 返回顺序，跨设备确定）。每行：交易 `categoryId`
     *   改挂确定性行（身份修正而非编辑，不改 updatedAt，升序回放顺序不变），且被改挂的
     *   交易逐条入 outbox——错峰升级时对端交易副本靠它跟随，否则将永久悬空在已被墓碑的
     *   旧分类 id 上（对端修复查询带 deletedAt IS NULL，命中不了已死行）→ 确定性行不
     *   存活（缺失或已软删）时 `INSERT OR REPLACE` 补齐（非 id 字段继承继承源行，
     *   createdAt 等历史事实不篡改），存活时跳过内容写入（不回滚用户在确定性行上的
     *   较新编辑）→ 旧行软删墓碑（updatedAt = now，使墓碑在 LWW 中胜出并传播压制对端
     *   旧行）。outbox 入队：每旧行一条墓碑、确定性行 upsert 一条、每被改挂交易一条。
     * - 币种：主键即 code，错配行与确定性行同位——`INSERT OR REPLACE` 原位换 id 字段，
     *   其余字段继承旧行当前值（rateToBase/rateUpdatedAt 不动，避免覆盖用户手改的汇率），
     *   无交易引用，outbox 入队一条 upsert。
     *
     * 幂等：修复后旧行已软删（不命中 deletedAt IS NULL）、新行 id 已确定性（不命中
     * id ≠ 确定性 id），重跑整体 no-op。自定义分类（name 不在种子清单）永不命中、不动。
     * 全部写（含 outbox）包在同一事务：outbox 与业务写同事务（spec §6.3）。
     */
    private fun remapLegacySeeds(db: SupportSQLiteDatabase, now: Long) {
        db.beginTransaction()
        try {
            // 分类错配：同 (type, name) 且 id ≠ 确定性 id 的活行（可能多条——双套脏数据）；
            // ORDER BY updatedAt DESC 使继承源固定为最新行，多行收敛结果跨设备确定
            DefaultSeed.categories(now, deviceId).forEach { seed ->
                db.query(
                    "SELECT id, parentId, emoji, sortOrder, archivedAt, createdAt, updatedAt, deviceId " +
                        "FROM categories WHERE type = ? AND name = ? AND id != ? AND deletedAt IS NULL " +
                        "ORDER BY updatedAt DESC",
                    arrayOf(seed.type, seed.name, seed.id),
                ).use { c ->
                    if (!c.moveToFirst()) return@use
                    // 确定性行存活判定：存活则跳过内容写入——错配行旧内容不得回滚用户在
                    // 确定性行上的较新编辑（emoji、排序等）；仅缺失或已软删时才写
                    val detAlive = db.query(
                        "SELECT deletedAt FROM categories WHERE id = ?",
                        arrayOf(seed.id),
                    ).use { d -> d.moveToFirst() && d.isNull(0) }
                    if (!detAlive) {
                        // 确定性行补齐/复活：非 id 字段继承继承源行（游标首行 = updatedAt 最新，
                        // 列序与 categories 表结构严格一致）
                        db.execSQL(
                            "INSERT OR REPLACE INTO categories VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                            arrayOf(
                                seed.id, c.getString(1), seed.type, seed.name, c.getString(2),
                                c.getInt(3), if (c.isNull(4)) null else c.getLong(4),
                                c.getLong(5), c.getLong(6), null, c.getString(7),
                            ),
                        )
                    }
                    // 确定性行 upsert 入队恰一次：内容或已补齐、或保持存活现状，均作为对端收敛基准
                    db.execSQL(
                        "INSERT INTO outbox (entityType, recordId, queuedAt) VALUES (?,?,?)",
                        arrayOf("category", seed.id, now),
                    )
                    do {
                        val oldId = c.getString(0)
                        // 交易引用重映射：先收集将被改挂的交易 id（categoryId 改挂确定性行，
                        // updatedAt 显式保持原值——身份修正非编辑）
                        val txIds = buildList {
                            db.query(
                                "SELECT id FROM transactions WHERE categoryId = ? AND deletedAt IS NULL",
                                arrayOf(oldId),
                            ).use { t -> while (t.moveToNext()) add(t.getString(0)) }
                        }
                        db.execSQL(
                            "UPDATE transactions SET categoryId = ?, updatedAt = updatedAt " +
                                "WHERE categoryId = ? AND deletedAt IS NULL",
                            arrayOf(seed.id, oldId),
                        )
                        // 被改挂交易逐条入 outbox（与本事务业务写同事务）：updatedAt 不变，
                        // 升序回放顺序不受影响，对端靠此条目跟随引用
                        txIds.forEach { txId ->
                            db.execSQL(
                                "INSERT INTO outbox (entityType, recordId, queuedAt) VALUES (?,?,?)",
                                arrayOf("transaction", txId, now),
                            )
                        }
                        // 旧行软删墓碑（updatedAt = now：墓碑比旧行内容新，LWW 传播压制对端）
                        db.execSQL(
                            "UPDATE categories SET deletedAt = ?, updatedAt = ? WHERE id = ?",
                            arrayOf(now, now, oldId),
                        )
                        db.execSQL(
                            "INSERT INTO outbox (entityType, recordId, queuedAt) VALUES (?,?,?)",
                            arrayOf("category", oldId, now),
                        )
                    } while (c.moveToNext())
                }
            }
            // 币种错配：主键即 code，原位 REPLACE 换确定性 id；汇率/时间戳继承旧行当前值
            DefaultFx.defs(now, deviceId).forEach { seed ->
                db.query(
                    "SELECT name, symbol, decimals, rateToBase, rateUpdatedAt, createdAt, updatedAt, deviceId " +
                        "FROM currencies WHERE code = ? AND id != ? AND deletedAt IS NULL",
                    arrayOf(seed.code, seed.id),
                ).use { c ->
                    if (c.moveToFirst()) {
                        db.execSQL(
                            "INSERT OR REPLACE INTO currencies VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                            arrayOf(
                                seed.code, c.getString(0), c.getString(1), c.getInt(2),
                                c.getString(3), c.getLong(4), seed.id, c.getLong(5), c.getLong(6),
                                null, c.getString(7),
                            ),
                        )
                        db.execSQL(
                            "INSERT INTO outbox (entityType, recordId, queuedAt) VALUES (?,?,?)",
                            arrayOf("currency", seed.code, now),
                        )
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
