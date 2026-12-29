package org.zero.wumi.sync.engine

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.zero.wumi.data.local.entity.AccountEntity
import org.zero.wumi.data.local.entity.AccountType
import org.zero.wumi.data.local.entity.OutboxEntity
import org.zero.wumi.data.local.entity.TransactionEntity
import org.zero.wumi.data.local.entity.TxType
import org.zero.wumi.sync.backend.FileWithEtag
import org.zero.wumi.sync.backend.Fault
import org.zero.wumi.sync.backend.InMemoryWebDav
import org.zero.wumi.sync.backend.PutResult
import org.zero.wumi.sync.backend.SyncBackend
import org.zero.wumi.sync.crypto.CryptoEngine
import org.zero.wumi.sync.crypto.PassStore
import org.zero.wumi.sync.engine.SyncEngine.Companion.MANIFEST_PATH
import org.zero.wumi.sync.engine.SyncEngine.Companion.OPS_DIR
import org.zero.wumi.sync.engine.SyncEngine.Companion.ROOT
import org.zero.wumi.util.uuid7

/**
 * 双设备剧本测试（spec §10 五剧本全覆盖 + T8 审查已知行为实证）：并发写双活 / 断网重连无丢失 /
 * 冲突 LWW（含 manifest If-Match 412 重放）/ 损坏分片不崩溃 / 墓碑传播与 30 天治理推演。
 *
 * 构造模式复用 SyncEngineTest（T8）：独立 in-memory 库 + 共享 InMemoryWebDav，
 * 故障经 [Fault] 注入，云端手工破坏经 backend 包装拦截。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncScenariosTest {
    private val backend = InMemoryWebDav()
    private val pass = "correct-horse-电池".toCharArray()
    private val passStore = FakePassStore(pass)
    private lateinit var db: WumiDatabase

    @Before
    fun setup() {
        db = newDb()
    }

    @After
    fun teardown() {
        db.close()
    }

    // ---- 测试脚手架（与 SyncEngineTest 同法：口令假存 + 独立库 + 共享 backend） ----

    /** 口令假存储：绕开 Keystore 设备 API，口令直接驻内存。 */
    private class FakePassStore(var pass: CharArray?) : PassStore {
        override suspend fun save(password: CharArray) {
            pass = password
        }

        override suspend fun load(): CharArray? = pass

        override suspend fun clear() {
            pass = null
        }
    }

    /** [dev] 非空时挂生产种子回调（onOpen 幂等种 14 分类 + 21 币种），供种子扩散实证用。 */
    private fun newDb(dev: String? = null): WumiDatabase =
        Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), WumiDatabase::class.java)
            .allowMainThreadQueries()
            .apply { if (dev != null) addCallback(WumiDbCallback(dev)) }
            .build()

    private fun engine(database: WumiDatabase = db, dev: String = "dev-a", clock: () -> Long = { 1_000L }) =
        SyncEngine(database, { backend }, passStore, dev, clock)

    private fun account(dev: String = "dev-a", now: Long = 1L) = AccountEntity(
        uuid7(now), "现金", "💵", "CNY", 0, AccountType.CASH,
        createdAt = now, updatedAt = now, deviceId = dev,
    )

    private fun tx(id: String, amountMinor: Long, accountId: String, dev: String = "dev-a", now: Long = 1L) =
        TransactionEntity(
            id, TxType.EXPENSE, amountMinor, "CNY", null, amountMinor, accountId, null, null,
            now, "午饭", createdAt = now, updatedAt = now, deletedAt = null, deviceId = dev,
        )

    /** 业务写等价物：实体落表 + outbox 入队（与 repo 同事务语义，测试直接串行写）；账户每设备只种一次。 */
    private suspend fun seedTx(amountMinor: Long, dev: String = "dev-a", now: Long = 1L, database: WumiDatabase = db): TransactionEntity {
        val a = database.accountDao().allForBackup().firstOrNull { it.deviceId == dev }
            ?: account(dev, now).also {
                database.accountDao().upsert(it)
                database.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = it.id, queuedAt = now))
            }
        val t = tx(uuid7(now), amountMinor, a.id, dev, now)
        database.transactionDao().insert(t)
        database.outboxDao().enqueue(OutboxEntity(entityType = "transaction", recordId = t.id, queuedAt = now))
        return t
    }

    private suspend fun decodeManifest(): Manifest =
        SyncJson.decodeFromString<Manifest>(String(CryptoEngine.decrypt(backend.get(MANIFEST_PATH)!!.bytes, pass), Charsets.UTF_8))

    /** 双端收敛断言：交易 id 集合一致（无丢失）且无重复；账户集合一致。 */
    private suspend fun assertConverged(expectedTxIds: List<String>, databaseB: WumiDatabase) {
        val idsA = db.transactionDao().allForBackup().map { it.id }
        val idsB = databaseB.transactionDao().allForBackup().map { it.id }
        assertEquals("A 无丢失", expectedTxIds.sorted(), idsA.sorted())
        assertEquals("B 无丢失", expectedTxIds.sorted(), idsB.sorted())
        assertEquals("A 无重复", idsA.size, idsA.toSet().size)
        assertEquals("B 无重复", idsB.size, idsB.toSet().size)
        assertEquals(
            db.accountDao().allForBackup().map { it.id }.toSet(),
            databaseB.accountDao().allForBackup().map { it.id }.toSet(),
        )
    }

    // ---- s1 并发写双活：双端离线各记一笔，恢复后互见 ----

    @Test
    fun s1_concurrent_writes_both_survive() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        backend.fault = Fault.Offline
        val dbB = newDb()
        try {
            val txa = seedTx(2_500, "dev-a", now = 1_000L)
            val txb = seedTx(1_800, "dev-b", now = 1_001L, database = dbB)
            // 断网期间同步失败无妨（Offline），outbox 承接待推
            assertEquals(SyncEngine.SyncResult.Offline, engine().sync())
            assertEquals(SyncEngine.SyncResult.Offline, engine(dbB, "dev-b").sync())

            backend.fault = Fault.None
            assertEquals(SyncEngine.SyncResult.Success, engine().sync()) // A 首初始化 + 推自己的
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync()) // B 拉 A + 推自己的
            assertEquals(SyncEngine.SyncResult.Success, engine().sync()) // A 拉 B 的
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync()) // 幂等空转

            assertConverged(listOf(txa.id, txb.id), dbB)
        } finally {
            dbB.close()
        }
    }

    // ---- s2 断网重连无丢失：B 离线记 2 笔，重连后全量到齐 ----

    @Test
    fun s2_offline_reconnect_no_loss() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val txa = seedTx(2_500)
        assertEquals(SyncEngine.SyncResult.Success, engine().sync())

        backend.fault = Fault.Offline
        val dbB = newDb()
        try {
            assertEquals(SyncEngine.SyncResult.Offline, engine(dbB, "dev-b").sync())
            // 断网期间继续记 2 笔（本地真相源不受影响）
            val b1 = seedTx(100, "dev-b", now = 2_000L, database = dbB)
            val b2 = seedTx(200, "dev-b", now = 2_001L, database = dbB)

            backend.fault = Fault.None
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync()) // 重连：拉 A + 推 2 笔
            assertEquals(SyncEngine.SyncResult.Success, engine().sync()) // A 拉回 B 的
            assertTrue("outbox must drain", dbB.outboxDao().pending().isEmpty())

            assertConverged(listOf(txa.id, b1.id, b2.id), dbB)
        } finally {
            dbB.close()
        }
    }

    // ---- s3 冲突 LWW：同实体各改一版，新者胜且两台一致；B 推送轮注入 If-Match 412 重放 ----

    @Test
    fun s3_conflict_lww_resolves_and_412_replays() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val t0 = 1_000_000L
        val seeded = seedTx(2_500, "dev-a", now = t0)
        assertEquals(SyncEngine.SyncResult.Success, engine().sync())

        val dbB = newDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync()) // B 拉到初始版
            // B 先改（旧版，updatedAt=t1）
            val t1 = t0 + 60_000L
            dbB.transactionDao().insert(seeded.copy(amountMinor = 9_999, updatedAt = t1, deviceId = "dev-b"))
            dbB.outboxDao().enqueue(OutboxEntity(entityType = "transaction", recordId = seeded.id, queuedAt = t1))

            // B 推旧版这一轮注入 manifest If-Match 冲突：B 读到 manifest 后 A 抢先无条件覆写
            //（内容不变、仅 ETag 前进）→ B 的登记 PUT 撞 412 → 回①重拉重放 → 第 2 轮成功
            //（spec §3.2⑤ ≤3 轮防活锁；v2 语义下纯拉取会话读即确认不写清单，412 必须注入在有推送的会话）
            var bumped = false
            var manifestPuts = 0
            val racing = object : SyncBackend by backend {
                override suspend fun get(path: String): FileWithEtag? {
                    val f = backend.get(path)
                    if (path == MANIFEST_PATH && !bumped) {
                        bumped = true
                        backend.put(MANIFEST_PATH, f!!.bytes, null)
                    }
                    return f
                }

                override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
                    if (path == MANIFEST_PATH) manifestPuts++
                    return backend.put(path, bytes, ifMatch)
                }
            }
            assertEquals(SyncEngine.SyncResult.Success, SyncEngine(dbB, { racing }, passStore, "dev-b").sync())
            assertEquals("412 一次重放后成功", 2, manifestPuts)

            // A 后改（新版，updatedAt=t2 超出 30s 模糊区 → 时间决胜确定性）
            val t2 = t1 + 60_000L
            db.transactionDao().insert(seeded.copy(amountMinor = 7_777, updatedAt = t2, deviceId = "dev-a"))
            db.outboxDao().enqueue(OutboxEntity(entityType = "transaction", recordId = seeded.id, queuedAt = t2))
            assertEquals(SyncEngine.SyncResult.Success, engine().sync()) // A 本地新者守住 + 推新版
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync()) // B 拉到 A 的新版

            // 终态 = A 版（LWW），两台一致
            val expected = seeded.copy(amountMinor = 7_777, updatedAt = t2, deviceId = "dev-a")
            assertEquals(expected, db.transactionDao().getById(seeded.id))
            assertEquals(expected, dbB.transactionDao().getById(seeded.id))
        } finally {
            dbB.close()
        }
    }

    // ---- s4 损坏分片：云端单片字节翻转，B 同步不崩溃，其余分片数据到齐，损坏片不记账待重试 ----

    @Test
    fun s4_corrupt_slice_skipped_not_crash() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val tx1 = seedTx(1_100, "dev-a", now = 1_000L)
        assertEquals(SyncEngine.SyncResult.Success, engine().sync()) // shard1 = 账户 + tx1
        val tx2 = seedTx(2_200, "dev-a", now = 2_000L)
        // A 第二次同步时注入损坏：翻转本次会话上传分片的密文尾字节（恰在 GCM tag 内，必检出）
        var corruptedPath: String? = null
        var opsPuts = 0
        val corrupting = object : SyncBackend by backend {
            override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
                val toStore = if (path.startsWith("$OPS_DIR/") && ++opsPuts == 1) {
                    corruptedPath = path
                    val broken = bytes.copyOf()
                    broken[broken.size - 1] = (broken[broken.size - 1].toInt() xor 0x01).toByte()
                    broken
                } else {
                    bytes
                }
                return backend.put(path, toStore, ifMatch)
            }
        }
        assertEquals(SyncEngine.SyncResult.Success, SyncEngine(db, { corrupting }, passStore, "dev-a").sync())

        // 前置证明：该分片确已不可解密（GCM 校验失败统一抛 WrongPassException）
        val corrupt = corruptedPath!!
        assertTrue(
            "corrupted shard must be undecodable",
            runCatching { CryptoEngine.decrypt(backend.get(corrupt)!!.bytes, pass) }.isFailure,
        )

        val dbB = newDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, SyncEngine(dbB, { backend }, passStore, "dev-b", settings = dbB.settingDao()).sync())

            assertNotNull("其余分片数据必须到齐", dbB.transactionDao().getById(tx1.id))
            assertNull("损坏片内容缺席", dbB.transactionDao().getById(tx2.id))
            // v0.4 T6 语义：损坏片不进 consumedShards（下次同步重试，失败计数与放弃属 T8）；
            // 完好分片正常记账
            val consumed = SyncJson.decodeFromString<List<String>>(dbB.settingDao().get(KEY_CONSUMED_SHARDS)!!)
            val shard1 = decodeManifest().shards.first { "$ROOT/$it" != corrupt }
            assertTrue("完好片已记账", shard1 in consumed)
            assertFalse("损坏片不记账（待重试）", consumed.any { "$ROOT/$it" == corrupt })
        } finally {
            dbB.close()
        }
    }

    // ---- s5 墓碑传播与 30 天治理推演 ----

    @Test
    fun s5_tombstone_propagates_and_expired_tombstone_yields_to_newer_edit() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val tC = 1_000_000L
        val seeded = seedTx(2_500, "dev-a", now = tC)
        assertEquals(SyncEngine.SyncResult.Success, engine().sync())

        val dbB = newDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync()) // B 有活行

            // A 软删 → 同步传播：B 侧该行从活跃视图消失（墓碑胜出）
            val tDel = tC + 60_000L
            db.transactionDao().softDelete(seeded.id, tDel, "dev-a")
            db.outboxDao().enqueue(OutboxEntity(entityType = "transaction", recordId = seeded.id, queuedAt = tDel))
            assertEquals(SyncEngine.SyncResult.Success, engine().sync())
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync())

            val tombOnB = dbB.transactionDao().getById(seeded.id)
            assertNotNull("物理行保留为墓碑（压制后续更旧活行）", tombOnB)
            assertEquals(tDel, tombOnB!!.deletedAt)

            // 30 天治理推演（注入时间戳构造过期墓碑，不真实等待）：逾 30 天的墓碑不永久压制
            // 更新的合法编辑——新活行胜过过期墓碑，双端一致（物理清除属生产态治理，不在引擎）
            val tLate = tC + 31L * 24 * 60 * 60 * 1000
            dbB.transactionDao().insert(
                seeded.copy(amountMinor = 5_555, updatedAt = tLate, deletedAt = null, deviceId = "dev-b"),
            )
            dbB.outboxDao().enqueue(OutboxEntity(entityType = "transaction", recordId = seeded.id, queuedAt = tLate))
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync()) // B 推活行
            assertEquals(SyncEngine.SyncResult.Success, engine().sync()) // A：过期墓碑被新活行胜出

            val expected = seeded.copy(amountMinor = 5_555, updatedAt = tLate, deletedAt = null, deviceId = "dev-b")
            assertEquals(expected, db.transactionDao().getById(seeded.id))
            assertEquals(expected, dbB.transactionDao().getById(seeded.id))
        } finally {
            dbB.close()
        }
    }

    // ---- 种子经快照收敛（v0.4 确定性种子 id；T8 审查 Important 1 的「双套分类」旧实证已随裁决翻转）----

    @Test
    fun seed_snapshot_merge_converges_with_deterministic_ids() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 默认种子不经 outbox，但 A 首初始化的「全表快照」含 A 的 14 条种子分类；B 首次同步
        //（未注册设备）先应用快照。确定性种子 id（v0.4 spec §2）使 A、B 种子同 id 同内容，
        // LWW 合并幂等——uuid7 时代「14 自带 + 14 经快照扩散 = 28 条两套分类」已根除。
        val dbA = newDb("dev-a")
        val dbB = newDb("dev-b")
        try {
            assertEquals(SyncEngine.SyncResult.Success, engine(dbA, "dev-a").sync()) // A 首初始化：快照含种子
            assertEquals(14, dbB.categoryDao().allForBackup().size) // B 自带种子（onOpen 幂等触发）
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync()) // B 应用 A 快照
            // 同 id 幂等合并：仍是 14 条，且与 A 的种子 id 集完全一致（确定性派生的直接证据）
            assertEquals(14, dbB.categoryDao().allForBackup().size)
            assertEquals(
                dbA.categoryDao().allForBackup().map { it.id }.toSet(),
                dbB.categoryDao().allForBackup().map { it.id }.toSet(),
            )
            assertTrue(dbB.categoryDao().allForBackup().all { SeedIds.isSeedId(it.id) })
            // 对照：币种以 code 为主键合并，不随快照翻倍
            assertEquals(21, dbB.currencyDao().allForBackup().size)
        } finally {
            dbA.close()
            dbB.close()
        }
    }
}
