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
import org.zero.wumi.data.local.entity.TransactionEntity
import org.zero.wumi.data.local.entity.TxType
import org.zero.wumi.data.repo.AccountRepository
import org.zero.wumi.data.repo.CategoryRepository
import org.zero.wumi.data.repo.TransactionRepository
import org.zero.wumi.sync.backend.InMemoryWebDav
import org.zero.wumi.sync.backend.SyncBackend
import org.zero.wumi.sync.engine.FakePassStore
import org.zero.wumi.sync.engine.ManifestCasFlaker
import org.zero.wumi.sync.engine.SyncEngine
import org.zero.wumi.sync.engine.decodeManifestOf

/**
 * v0.4 终局对账验收（Task 9，spec §10 / §12 第 1–3、9 条）：双设备全量数据
 * （普通收支 / 外币含汇率 / 软删墓碑 / 转账）经真实 Repository 路径造数，交错同步，
 * 断言终态与手算对账表一致。两个用例各覆盖一条加固路径（会话数受 PBKDF2 成本约束，
 * 每用例控制在 25s 内，故拆分而不用一个大用例串全程）：
 *
 * ① 交错增量 + 注入一次清单 CAS 冲突（包装后端）→ 冲突轮重放收敛；
 * ② 云端目录清空重建（共享后端整体换新实例）→ 未注册即广播（spec §1.5 规则 4）。
 *
 * 手算对账表（金额均为最小单位；外币 baseAmountMinor 走 addExpense 的 fxRate 快照换算）：
 *
 * | 设备 | 造数 | 同步前 支出 / 收入 |
 * |------|------|--------------------|
 * | A | 现金A：支出 100+200、收入 500；美元卡：支出 100¢（fx 7.12 → 712）、25¢（→ 178）；转账 80（不计收支）；独立支出 999 后软删 | 1190 / 500 |
 * | B | 日元户：支出 1000（fx 0.048 → 48）；现金B：收入 800；转账 60（不计收支） | 48 / 800 |
 * | 基线收敛（①同步前 / ②终态） | | 1238 / 1300 |
 * | ① 离线加记（A 支出 33、B 收入 70）后的终态 | | 1271 / 1370 |
 *
 * 账户净额（initialBalance 全 0；口径 = 收入 − 支出，本位币；转账与墓碑不计）：
 * 基线 现金A +200、美元卡 −890、日元户 −48、现金B +800；① 终态 现金A +167、现金B +870。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AcceptanceHardeningTest {

    private val pass = "hardening-pass-口令".toCharArray()
    private val passStore = FakePassStore(pass)

    /** 共享云端（规范服务器）；用例②整体换新实例模拟「云端目录清空重建」。 */
    private var cloud = InMemoryWebDav()

    /** 用例①开关：置 true 后 A 的下一次会话经 [ManifestCasFlaker] 注入一次清单 CAS 冲突。 */
    private var casConflictArmed = false

    private lateinit var dbA: WumiDatabase
    private lateinit var dbB: WumiDatabase

    @Before
    fun setup() {
        cloud = InMemoryWebDav()
        casConflictArmed = false
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        dbA = Room.inMemoryDatabaseBuilder(ctx, WumiDatabase::class.java).allowMainThreadQueries().build()
        dbB = Room.inMemoryDatabaseBuilder(ctx, WumiDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun teardown() {
        dbA.close()
        dbB.close()
    }

    /** 每设备一套真实组件：SyncEngine（生产形态，settings 装配）+ 三 Repository。 */
    private inner class Device(
        val db: WumiDatabase,
        val deviceId: String,
        backendSelector: () -> SyncBackend,
    ) {
        val engine = SyncEngine(db, backendSelector, passStore, deviceId, settings = db.settingDao())
        val accounts = AccountRepository(db, deviceId, engine)
        val categories = CategoryRepository(db, deviceId, engine)
        val txs = TransactionRepository(db, db.transactionDao(), db.outboxDao(), deviceId, engine)
    }

    /** A 的后端选择器：armed 时包一层单次 CAS 冲突注入，其余直连共享云端。 */
    private fun backendForA(): SyncBackend =
        if (casConflictArmed) {
            casConflictArmed = false
            ManifestCasFlaker(cloud, conflicts = 1)
        } else {
            cloud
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

    /** 对账口径账户净额：initialBalance + 收入 − 支出（本位币；转账与墓碑不计）。 */
    private fun netMinor(rows: List<TransactionEntity>, account: AccountEntity): Long =
        account.initialBalanceMinor + rows
            .filter { it.deletedAt == null && it.accountId == account.id && it.type != TxType.TRANSFER }
            .sumOf { if (it.type == TxType.INCOME) it.baseAmountMinor else -it.baseAmountMinor }

    /** 造数产物的手工句柄（断言按 name / id 回取行）。 */
    private class Seeded(
        val fxId: String,
        val transferId: String,
        val deletedId: String,
    )

    /** 双设备全量造数（普通收支 + 外币含汇率 + 转账 + 软删墓碑），全走真实 Repository 路径。 */
    private suspend fun seedFullData(a: Device, b: Device): Seeded {
        // A：现金A 收支、美元卡外币、现金A→储蓄A 转账、一笔独立支出后软删
        val cashA = a.newAccount("现金A", "CNY")
        val saveA = a.newAccount("储蓄A", "CNY")
        val usdA = a.newAccount("美元卡", "USD", AccountType.BANK)
        val catA = a.newCategory("餐饮A")
        a.txs.addExpense(100, "CNY", cashA.id, catA, DATE, "")
        a.txs.addExpense(200, "CNY", cashA.id, catA, DATE, "")
        a.txs.addIncome(500, "CNY", cashA.id, null, DATE, "")
        val fxId = a.txs.addExpense(100, "USD", usdA.id, catA, DATE, "", fxRate = "7.12") // → 712
        a.txs.addExpense(25, "USD", usdA.id, catA, DATE, "", fxRate = "7.12")            // → 178
        val transferId = a.txs.addTransfer(80, "CNY", 80, cashA.id, saveA.id, DATE, "")  // 不计收支
        val deletedId = a.txs.addExpense(999, "CNY", cashA.id, catA, DATE, "")
        a.txs.softDelete(deletedId)

        // B：日元户外币、现金B 收入、现金B→储蓄B 转账
        val jpyB = b.newAccount("日元户", "JPY")
        val cashB = b.newAccount("现金B", "CNY")
        val saveB = b.newAccount("储蓄B", "CNY")
        val catB = b.newCategory("餐饮B")
        b.txs.addExpense(1000, "JPY", jpyB.id, catB, DATE, "", fxRate = "0.048") // → 48
        b.txs.addIncome(800, "CNY", cashB.id, null, DATE, "")
        b.txs.addTransfer(60, "CNY", 60, cashB.id, saveB.id, DATE, "")           // 不计收支
        return Seeded(fxId, transferId, deletedId)
    }

    /**
     * 终局对账断言（两用例共用）：汇总 = 手算字面量、行集一致且无重复、墓碑 / 转账 /
     * 外币行两侧字段一致、逐账户净额 = 手算字面量、账户与分类实体全等、outbox 清空。
     */
    private suspend fun assertReconciled(
        dbA: WumiDatabase,
        dbB: WumiDatabase,
        seeded: Seeded,
        expected: MonthSums,
        expectedRows: Int,
        expectedNets: Map<String, Long>,
    ) {
        assertEquals(expected, sums(dbA))
        assertEquals(expected, sums(dbB))
        val rowsA = dbA.transactionDao().allForBackup()
        val rowsB = dbB.transactionDao().allForBackup()
        assertEquals("交易 id 集合相等", rowsA.map { it.id }.toSet(), rowsB.map { it.id }.toSet())
        assertEquals("$expectedRows 笔物理行（活跃 + 墓碑）", expectedRows, rowsA.size)
        assertEquals(expectedRows, rowsB.size)
        assertEquals("无重复（A）", rowsA.size, rowsA.map { it.id }.toSet().size)
        assertEquals("无重复（B）", rowsB.size, rowsB.map { it.id }.toSet().size)

        // 软删笔在双方均为墓碑
        assertNotNull("被软删笔在 A 为墓碑", rowsA.single { it.id == seeded.deletedId }.deletedAt)
        assertNotNull("被软删笔在 B 为墓碑", rowsB.single { it.id == seeded.deletedId }.deletedAt)

        // 转账两侧都在：行引用双方账户，两台都持有这两个账户
        val transferAtA = rowsA.single { it.id == seeded.transferId }
        val transferAtB = rowsB.single { it.id == seeded.transferId }
        assertEquals(TxType.TRANSFER, transferAtA.type)
        assertEquals("现金A", dbA.accountDao().getById(transferAtA.accountId)!!.name)
        assertEquals("储蓄A", dbA.accountDao().getById(transferAtA.targetAccountId!!)!!.name)
        assertEquals("B 侧转账行字段一致", transferAtA, transferAtB)
        assertNotNull(dbB.accountDao().getById(transferAtA.targetAccountId!!))

        // 外币原币金额与折算金额（两台一致）
        val fxA = rowsA.single { it.id == seeded.fxId }
        val fxB = rowsB.single { it.id == seeded.fxId }
        assertEquals(100L, fxA.amountMinor)
        assertEquals("7.12", fxA.exchangeRate)
        assertEquals(712L, fxA.baseAmountMinor)
        assertEquals("B 侧外币行字段一致", fxA, fxB)

        // 逐账户净额 = 手算字面量（两台一致）
        val byNameA = dbA.accountDao().allForBackup().associateBy { it.name }
        val byNameB = dbB.accountDao().allForBackup().associateBy { it.name }
        (expectedNets + mapOf("美元卡" to -890L, "日元户" to -48L, "储蓄A" to 0L, "储蓄B" to 0L))
            .forEach { (name, value) ->
                assertEquals("A 侧净额 @$name", value, netMinor(rowsA, byNameA.getValue(name)))
                assertEquals("B 侧净额 @$name", value, netMinor(rowsB, byNameB.getValue(name)))
            }

        // 账户、分类双方一致（实体全字段相等）；两台 outbox 均清空
        assertEquals(
            dbA.accountDao().allForBackup().sortedBy { it.id },
            dbB.accountDao().allForBackup().sortedBy { it.id },
        )
        assertEquals(
            dbA.categoryDao().allForBackup().sortedBy { it.id },
            dbB.categoryDao().allForBackup().sortedBy { it.id },
        )
        assertTrue(dbA.outboxDao().pending().isEmpty())
        assertTrue(dbB.outboxDao().pending().isEmpty())
    }

    @Test
    fun interleaved_sync_with_injected_cas_conflict_converges() = runTest {
        val a = Device(dbA, "dev-a", ::backendForA)
        val b = Device(dbB, "dev-b", { cloud })
        val seeded = seedFullData(a, b)

        // 同步前各自汇总 = 手算表
        assertEquals(MonthSums(incomeMinor = 500, expenseMinor = 1190), sums(dbA))
        assertEquals(MonthSums(incomeMinor = 800, expenseMinor = 48), sums(dbB))

        // 首收敛：A 首初始化推全部 → B 应用 A 快照并广播 + 推自己
        assertEquals(SyncEngine.SyncResult.Success, a.engine.sync())
        assertEquals(SyncEngine.SyncResult.Success, b.engine.sync())

        // 离线各记一笔后交错同步；A 的会话注入一次清单 CAS 冲突（冲突轮重放不丢不重）
        a.txs.addExpense(33, "CNY", dbA.accountDao().allForBackup().single { it.name == "现金A" }.id, null, DATE, "")
        b.txs.addIncome(70, "CNY", dbB.accountDao().allForBackup().single { it.name == "现金B" }.id, null, DATE, "")
        casConflictArmed = true
        assertEquals(SyncEngine.SyncResult.Success, a.engine.sync()) // 冲突一轮后重放收敛（并拉齐 B 的首批）
        assertEquals(SyncEngine.SyncResult.Success, b.engine.sync())
        assertEquals(SyncEngine.SyncResult.Success, a.engine.sync())

        val manifest = decodeManifestOf(cloud, pass)
        assertEquals("清单恰 4 片（A×2 + B×2）", 4, manifest.shards.size)
        assertEquals("清单无重复片名", manifest.shards.size, manifest.shards.toSet().size)
        assertTrue("两台均已注册", "dev-a" in manifest.devices && "dev-b" in manifest.devices)

        assertReconciled(
            dbA, dbB, seeded,
            expected = MonthSums(incomeMinor = 1370, expenseMinor = 1271),
            expectedRows = 12, // 11 活跃 + 1 墓碑
            expectedNets = mapOf("现金A" to 167L, "现金B" to 870L),
        )
    }

    @Test
    fun wiped_cloud_is_rebuilt_by_reregistering_broadcast() = runTest {
        val a = Device(dbA, "dev-a", ::backendForA)
        val b = Device(dbB, "dev-b", { cloud })
        val seeded = seedFullData(a, b)

        // 首收敛后云端目录被清空重建（本地库与 settings 原样保留）
        assertEquals(SyncEngine.SyncResult.Success, a.engine.sync())
        assertEquals(SyncEngine.SyncResult.Success, b.engine.sync())
        cloud = InMemoryWebDav()

        // A 首初始化新仓库（全量快照）→ B 未注册即广播全量快照 → A 拉齐 B 的广播
        assertEquals(SyncEngine.SyncResult.Success, a.engine.sync())
        assertEquals(SyncEngine.SyncResult.Success, b.engine.sync())
        assertEquals(SyncEngine.SyncResult.Success, a.engine.sync())

        val manifest = decodeManifestOf(cloud, pass)
        assertTrue("A 的首初始化快照在清单", manifest.latestSnapshots.any { "-dev-a-" in it })
        assertTrue("B 的广播快照在清单（未注册即广播）", manifest.latestSnapshots.any { "-dev-b-" in it })
        assertTrue("两台均已注册", "dev-a" in manifest.devices && "dev-b" in manifest.devices)
        assertEquals("清单无重复片名", manifest.shards.size, manifest.shards.toSet().size)

        assertReconciled(
            dbA, dbB, seeded,
            expected = MonthSums(incomeMinor = 1300, expenseMinor = 1238),
            expectedRows = 10, // 9 活跃 + 1 墓碑
            expectedNets = mapOf("现金A" to 200L, "现金B" to 800L),
        )
    }

    private companion object {
        /** 固定交易时刻：sumsInRange(0, Long.MAX_VALUE) 恒含，不依赖时钟。 */
        const val DATE = 1_700_000_000_000
    }
}
