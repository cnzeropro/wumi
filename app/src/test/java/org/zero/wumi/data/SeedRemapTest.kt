package org.zero.wumi.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.zero.wumi.data.local.SeedIds
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.WumiDbCallback
import org.zero.wumi.data.local.entity.CategoryEntity
import org.zero.wumi.data.local.entity.CategoryType
import org.zero.wumi.data.local.entity.CurrencyEntity
import org.zero.wumi.data.local.entity.TransactionEntity
import org.zero.wumi.data.local.entity.TxType
import org.zero.wumi.util.uuid7
import java.io.File

/**
 * 存量种子重映射回归（v0.4 spec §2）：必须挂 [WumiDbCallback] 的 file-based 库覆盖真实
 * onOpen 路径。存量模拟法——先开无 callback 库手工写入随机 id 种子行（模拟旧版本各设备
 * uuid7 种子），再挂 callback 同名重开触发修复。防回归点：错配行未重映射、交易引用未跟随、
 * 旧行未软删、确定性行未继承旧行内容、重复重启重复入队（幂等破坏）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SeedRemapTest {
    private lateinit var ctx: Context

    @Before
    fun setup() {
        ctx = ApplicationProvider.getApplicationContext()
    }

    @After
    fun teardown() {
        // 兜底清理测试期间创建的全部库文件（各用例再用 nanoTime 名自清）
        ctx.getDatabasePath("remap-").parentFile
            ?.listFiles { f -> f.name.startsWith("remap-") }?.forEach { it.delete() }
    }

    /** 打开 file-based 库；seedCallback=true 挂真实 [WumiDbCallback]（onOpen 种子 + 重映射路径）。 */
    private fun open(name: String, seedCallback: Boolean): WumiDatabase {
        ctx.getDatabasePath(name).parentFile?.mkdirs()
        val b = Room.databaseBuilder(ctx, WumiDatabase::class.java, name).allowMainThreadQueries()
        if (seedCallback) b.addCallback(WumiDbCallback("remap-test-device"))
        return b.build()
    }

    @Test
    fun remaps_legacy_category_repoints_transactions_and_is_idempotent() = runTest {
        val name = "remap-cat-${System.nanoTime()}.db"
        val oldId = "legacy-${uuid7()}"
        val newId = SeedIds.category(CategoryType.EXPENSE, "餐饮")
        try {
            // ① 存量模拟：随机 id 的「餐饮/支出」行（字段故意不同于种子定义）+ 自定义分类 + 引用交易
            val db1 = open(name, seedCallback = false)
            db1.categoryDao().upsert(
                CategoryEntity(oldId, null, CategoryType.EXPENSE, "餐饮", "🍴", 9, null, 1000, 1000, null, "old-device"),
            )
            db1.categoryDao().upsert(
                CategoryEntity("custom-1", null, CategoryType.EXPENSE, "奶茶", "🧋", 50, null, 2000, 2000, null, "old-device"),
            )
            db1.transactionDao().insert(
                TransactionEntity(
                    "tx-1", TxType.EXPENSE, 1000, "CNY", "1", 1000, "acc-1",
                    categoryId = oldId, date = 3000, createdAt = 3000, updatedAt = 5000, deviceId = "old-device",
                ),
            )
            db1.close()

            // ② 挂真实 callback 重开：onOpen 触发存量重映射
            val db2 = open(name, seedCallback = true)
            try {
                // 交易引用已改挂确定性行；身份修正不改 updatedAt（升序回放顺序不变）
                val tx = db2.transactionDao().getById("tx-1")!!
                assertEquals(newId, tx.categoryId)
                assertEquals(5000L, tx.updatedAt)
                // 确定性行存在且继承旧行内容（emoji/sortOrder/createdAt/updatedAt/deviceId 均非种子定义值）
                val det = db2.categoryDao().getById(newId)!!
                assertEquals("🍴", det.emoji)
                assertEquals(9, det.sortOrder)
                assertEquals(1000L, det.createdAt)
                assertEquals(1000L, det.updatedAt)
                assertEquals("old-device", det.deviceId)
                assertNull(det.deletedAt)
                // 旧行软删墓碑
                assertNotNull(db2.categoryDao().getById(oldId)!!.deletedAt)
                // 自定义分类（name 不在种子清单）不动
                val custom = db2.categoryDao().getById("custom-1")!!
                assertNull(custom.deletedAt)
                assertEquals(2000L, custom.updatedAt)
                // outbox 恰两条：旧行墓碑 + 确定性行 upsert（同步传播的载体）
                val outbox = db2.outboxDao().pending().map { it.entityType to it.recordId }
                assertEquals(2, outbox.size)
                assertTrue(("category" to oldId) in outbox)
                assertTrue(("category" to newId) in outbox)
            } finally {
                runCatching { db2.close() }
            }

            // ③ 幂等：再次重开 no-op——outbox 不新增、重映射结果不变
            val db3 = open(name, seedCallback = true)
            try {
                assertEquals(newId, db3.transactionDao().getById("tx-1")!!.categoryId)
                assertNotNull(db3.categoryDao().getById(oldId)!!.deletedAt)
                assertNull(db3.categoryDao().getById(newId)!!.deletedAt)
                assertEquals(2, db3.outboxDao().pending().size)
            } finally {
                runCatching { db3.close() }
            }
        } finally {
            deleteDbFiles(name)
        }
    }

    @Test
    fun remaps_legacy_currency_ids_inheriting_manual_rate_and_is_idempotent() = runTest {
        val name = "remap-cur-${System.nanoTime()}.db"
        try {
            // ① 存量模拟：三条随机 id 币种，USD 汇率已被「用户手改」为 7.50（种子缺省 7.12）
            val db1 = open(name, seedCallback = false)
            listOf("CNY" to "1", "USD" to "7.50", "EUR" to "7.85").forEach { (code, rate) ->
                db1.currencyDao().upsertAll(
                    listOf(CurrencyEntity(code, "n", "s", 2, rate, 777, "legacy-$code", 1000, 777, null, "old-device")),
                )
            }
            db1.close()

            // ② 重开触发修复：主键即 code，错配行原位换确定性 id，其余字段继承旧行
            val db2 = open(name, seedCallback = true)
            try {
                val usd = db2.currencyDao().getByCodeAny("USD")!!
                assertEquals(SeedIds.currency("USD"), usd.id)
                assertEquals("7.50", usd.rateToBase) // 手改汇率继承，不被种子缺省覆盖
                assertEquals(777L, usd.updatedAt)
                assertNull(usd.deletedAt)
                assertEquals(SeedIds.currency("CNY"), db2.currencyDao().getByCodeAny("CNY")!!.id)
                assertEquals(SeedIds.currency("EUR"), db2.currencyDao().getByCodeAny("EUR")!!.id)
                // 每条错配币种恰一条 currency outbox
                assertEquals(3, db2.outboxDao().pending().size)
                val curOutbox = db2.outboxDao().pending().map { it.entityType to it.recordId }.toSet()
                assertTrue(("currency" to "USD") in curOutbox)
                assertTrue(("currency" to "CNY") in curOutbox)
                assertTrue(("currency" to "EUR") in curOutbox)
            } finally {
                runCatching { db2.close() }
            }

            // ③ 幂等：再次重开 no-op
            val db3 = open(name, seedCallback = true)
            try {
                assertEquals(3, db3.outboxDao().pending().size)
                assertEquals(SeedIds.currency("USD"), db3.currencyDao().getByCodeAny("USD")!!.id)
                assertEquals("7.50", db3.currencyDao().getByCodeAny("USD")!!.rateToBase)
            } finally {
                runCatching { db3.close() }
            }
        } finally {
            deleteDbFiles(name)
        }
    }

    /** 库主文件及 WAL/journal 伴生文件清理。 */
    private fun deleteDbFiles(name: String) =
        listOf("", "-wal", "-shm", "-journal").forEach { s -> File(ctx.getDatabasePath(name).absolutePath + s).delete() }
}
