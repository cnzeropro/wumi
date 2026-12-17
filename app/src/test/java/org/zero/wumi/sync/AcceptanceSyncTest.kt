package org.zero.wumi.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.dao.MonthSums
import org.zero.wumi.data.local.entity.AccountEntity
import org.zero.wumi.data.local.entity.AccountType
import org.zero.wumi.data.local.entity.CategoryType
import org.zero.wumi.data.repo.AccountRepository
import org.zero.wumi.data.repo.CategoryRepository
import org.zero.wumi.data.repo.TransactionRepository
import org.zero.wumi.sync.backend.InMemoryWebDav
import org.zero.wumi.sync.crypto.PassStore
import org.zero.wumi.sync.engine.SyncEngine

/**
 * P5 终局对账验收（Task 12）：双设备混合剧本（多币种/软删/转账）→ 交错同步收敛 →
 * 断言双方终态与手算对账表一致、行集一致且无重复、outbox 清空、账户分类一致。
 *
 * 与 [org.zero.wumi.sync.engine.SyncScenariosTest]（T9 剧本）的差异：那里直写 DAO 模拟
 * 业务写，这里全程走真实 Repository 路径（业务表写入与 outbox 入队同事务的生产语义）；
 * 两个真实 [SyncEngine] 实例共享同一 InMemoryWebDav。库不挂 callback（无默认种子），
 * 避免种子扩散干扰对账；分类每台各建一个以覆盖分类表同步。
 *
 * 手算对账表（金额均为最小单位；fxRate 走 addExpense 的快照参数换算 baseAmountMinor）：
 *
 * | 设备 | 造数 | 同步前 支出 / 收入 |
 * |------|------|--------------------|
 * | A | CNY 账户：支出 100+200+300，收入 500；USD 账户：支出 100¢（fx 7.12 → 712）、50¢（→ 356）；另记一笔独立支出 999 后 softDelete | 1668 / 500 |
 * | B | JPY 账户：支出 1000（fx 0.048 → 48）；两个 CNY 账户（同币种转账需双方同币种）：收入 800，转账 50（不计收支） | 48 / 800 |
 * | 收敛后（双方一致） | | 1716 / 1300 |
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AcceptanceSyncTest {

    private val backend = InMemoryWebDav()
    private val passStore = FakePassStore("accept-pass-口令".toCharArray())
    private lateinit var dbA: WumiDatabase
    private lateinit var dbB: WumiDatabase

    /** 口令假存储：绕开 Keystore 设备 API，口令直接驻内存（与 SyncScenariosTest 同法）。 */
    private class FakePassStore(var pass: CharArray?) : PassStore {
        override suspend fun save(password: CharArray) {
            pass = password
        }

        override suspend fun load(): CharArray? = pass

        override suspend fun clear() {
            pass = null
        }
    }

    @Before
    fun setup() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        dbA = Room.inMemoryDatabaseBuilder(ctx, WumiDatabase::class.java).allowMainThreadQueries().build()
        dbB = Room.inMemoryDatabaseBuilder(ctx, WumiDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun teardown() {
        dbA.close()
        dbB.close()
    }

    /** 每设备一套真实组件：SyncEngine + 三 Repository；engine 未装配 scope，自动触发为无操作。 */
    private class Device(
        val db: WumiDatabase,
        deviceId: String,
        sharedBackend: InMemoryWebDav,
        pass: PassStore,
    ) {
        val engine = SyncEngine(db, { sharedBackend }, pass, deviceId)
        val accounts = AccountRepository(db, deviceId, engine)
        val categories = CategoryRepository(db, deviceId, engine)
        val txs = TransactionRepository(db, db.transactionDao(), db.outboxDao(), deviceId, engine)
    }

    /** 经真实仓库建账户并读回（save 不返回 id；同库内按 name 唯一定位）。 */
    private suspend fun Device.newAccount(name: String, currency: String, type: Int = AccountType.CASH): AccountEntity {
        accounts.save(null, name, "💰", currency, 0, type)
        return db.accountDao().allForBackup().single { it.name == name }
    }

    /** 经真实仓库建分类并读回（每台各建一个，覆盖分类表同步）。 */
    private suspend fun Device.newCategory(name: String): String {
        categories.save(null, null, CategoryType.EXPENSE, name, "🍜", 0)
        return db.categoryDao().allForBackup().single { it.name == name }.id
    }

    /** 全范围月汇总（避开月边界与时区；转账 type=2 与软删墓碑天然不计）。 */
    private suspend fun sums(db: WumiDatabase): MonthSums =
        db.transactionDao().sumsInRange(0, Long.MAX_VALUE).first()

    @Test
    fun dualDevice_finalReconciliation_converges() = runTest {
        val a = Device(dbA, "dev-a", backend, passStore)
        val b = Device(dbB, "dev-b", backend, passStore)

        // ---- A 造数：CNY 支出 100+200+300、收入 500；USD 支出 100¢/50¢（fx 7.12）；独立支出 999 后软删 ----
        val cnyA = a.newAccount("现金A", "CNY")
        val usdA = a.newAccount("美元卡", "USD", AccountType.BANK)
        val catA = a.newCategory("餐饮A")
        a.txs.addExpense(100, "CNY", cnyA.id, catA, DATE, "")
        a.txs.addExpense(200, "CNY", cnyA.id, catA, DATE, "")
        a.txs.addExpense(300, "CNY", cnyA.id, catA, DATE, "")
        a.txs.addIncome(500, "CNY", cnyA.id, null, DATE, "")
        a.txs.addExpense(100, "USD", usdA.id, catA, DATE, "", fxRate = "7.12") // → 712
        a.txs.addExpense(50, "USD", usdA.id, catA, DATE, "", fxRate = "7.12") // → 356
        val deletedId = a.txs.addExpense(999, "CNY", cnyA.id, catA, DATE, "")
        a.txs.softDelete(deletedId)

        // ---- B 造数：JPY 支出 1000（fx 0.048）；CNY 收入 800；同币种转账 50 ----
        val jpyB = b.newAccount("日元户", "JPY")
        val cnyB = b.newAccount("现金B", "CNY")
        val cnyB2 = b.newAccount("储蓄B", "CNY")
        val catB = b.newCategory("餐饮B")
        b.txs.addExpense(1000, "JPY", jpyB.id, catB, DATE, "", fxRate = "0.048") // → 48
        b.txs.addIncome(800, "CNY", cnyB.id, null, DATE, "")
        b.txs.addTransfer(50, "CNY", 50, cnyB.id, cnyB2.id, DATE, "") // 不计收支

        // ---- 断言 1：同步前各自汇总 = 手算表（转账与软删不计） ----
        assertEquals(MonthSums(incomeMinor = 500, expenseMinor = 1668), sums(dbA))
        assertEquals(MonthSums(incomeMinor = 800, expenseMinor = 48), sums(dbB))

        // ---- 交错收敛：A sync → B sync → A sync → B sync ----
        assertEquals(SyncEngine.SyncResult.Success, a.engine.sync()) // A 首初始化 + 推全部
        assertEquals(SyncEngine.SyncResult.Success, b.engine.sync()) // B 应用 A 快照 + 推自己
        assertEquals(SyncEngine.SyncResult.Success, a.engine.sync()) // A 拉 B 的
        assertEquals(SyncEngine.SyncResult.Success, b.engine.sync()) // B 幂等空转

        // ---- 断言 2：收敛后双方均为 1716 / 1300 ----
        assertEquals(MonthSums(incomeMinor = 1300, expenseMinor = 1716), sums(dbA))
        assertEquals(MonthSums(incomeMinor = 1300, expenseMinor = 1716), sums(dbB))

        // ---- 断言 3+4：行集一致、逐笔字段一致、无重复、软删笔在双方均为墓碑 ----
        val rowsA = dbA.transactionDao().allForBackup()
        val rowsB = dbB.transactionDao().allForBackup()
        assertEquals("交易 id 集合相等", rowsA.map { it.id }.toSet(), rowsB.map { it.id }.toSet())
        assertEquals("无重复：id 去重后数量 = 行数（A）", rowsA.size, rowsA.map { it.id }.toSet().size)
        assertEquals("无重复：id 去重后数量 = 行数（B）", rowsB.size, rowsB.map { it.id }.toSet().size)
        assertEquals("10 笔物理行（9 活跃 + 1 墓碑）", 10, rowsA.size)
        val byIdB = rowsB.associateBy { it.id }
        for (row in rowsA) {
            val other = byIdB.getValue(row.id)
            assertEquals("amountMinor 一致 @${row.id}", row.amountMinor, other.amountMinor)
            assertEquals("baseAmountMinor 一致 @${row.id}", row.baseAmountMinor, other.baseAmountMinor)
            assertEquals("currency 一致 @${row.id}", row.currency, other.currency)
            assertEquals("exchangeRate 一致 @${row.id}", row.exchangeRate, other.exchangeRate)
            assertEquals("deletedAt 一致 @${row.id}", row.deletedAt, other.deletedAt)
        }
        assertNotNull("被软删笔在 A 为墓碑", rowsA.single { it.id == deletedId }.deletedAt)
        assertNotNull("被软删笔在 B 为墓碑", byIdB.getValue(deletedId).deletedAt)

        // ---- 断言 5：双方 outbox 均清空 ----
        assertTrue(dbA.outboxDao().pending().isEmpty())
        assertTrue(dbB.outboxDao().pending().isEmpty())

        // ---- 断言 6：账户、分类双方一致（实体全字段相等） ----
        assertEquals(
            dbA.accountDao().allForBackup().sortedBy { it.id },
            dbB.accountDao().allForBackup().sortedBy { it.id },
        )
        assertEquals(
            dbA.categoryDao().allForBackup().sortedBy { it.id },
            dbB.categoryDao().allForBackup().sortedBy { it.id },
        )
    }

    private companion object {
        /** 固定交易时刻：sumsInRange(0, Long.MAX_VALUE) 恒含，不依赖时钟。 */
        const val DATE = 1_700_000_000_000
    }
}
