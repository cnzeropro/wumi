package org.zero.wumi.sync.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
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
import org.zero.wumi.data.backup.BackupManager
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.entity.OutboxEntity
import org.zero.wumi.data.local.entity.TransactionEntity
import org.zero.wumi.sync.backend.FileWithEtag
import org.zero.wumi.sync.backend.InMemoryWebDav
import org.zero.wumi.sync.backend.PutResult
import org.zero.wumi.sync.backend.RemoteFile
import org.zero.wumi.sync.backend.SyncBackend
import org.zero.wumi.sync.crypto.CryptoEngine
import org.zero.wumi.sync.engine.SyncEngine.Companion.MANIFEST_PATH
import org.zero.wumi.sync.engine.SyncEngine.Companion.ROOT

/**
 * 并发剧本测试（spec §10「并发剧本（补充）」，S1–S11）：三台互相盲写 / 并发增量 + CAS 冲突
 * 重放 / 压实与登记竞争 / 离线设备跨压实 / 对账义务跨越压实 / 陈旧设备广播不回退他机 /
 * 多台同时未注册 / 崩溃窗口三态 / 会话期间继续记账 / 不可读与并发交叉 / 暂时 404 放弃后
 * 他机压实回填。
 *
 * 每个剧本都用包装后端**真实制造交错**（首 GET 掩蔽、CAS 冲突注入、写前注入他机整会话、
 * createOverwritesExisting 开关），并同时断言**各设备数据终态**与**清单 / outbox / 本机进度键**。
 * 共用脚手架见 [SyncTestScaffolding]；单用例控制在约 20 秒内（每次解密都是一次 210k 迭代
 * 的 PBKDF2，用小数据集）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncConcurrencyScenariosTest {
    private val backend = InMemoryWebDav()
    private val pass = "correct-horse-电池".toCharArray()
    private val passStore = FakePassStore(pass)
    private lateinit var db: WumiDatabase

    @Before
    fun setup() {
        db = newSyncTestDb()
    }

    @After
    fun teardown() {
        db.close()
    }

    /** settings 装配的生产形态引擎（本机进度态持久化，供进度断言）。 */
    private fun engineOf(database: WumiDatabase, dev: String, dav: SyncBackend = backend) =
        SyncEngine(database, { dav }, passStore, dev, clock = { 1_000L }, settings = database.settingDao())

    // ---- S1 三台互相盲写（坚果云开关），两种完成顺序各一条 ----
    // 原单用例串两种顺序全链，是全组最重用例（与另一 Gradle 构建并发时观测到超 runTest 60s），
    // 拆成两条独立用例分摊时长；断言不弱化

    /** S1 公共剧本：按 [order]（= 完成顺序）跑三台交错盲写首初始化并断言两波后收敛。 */
    private suspend fun s1ThreeWayBlindWriteConverges(order: List<String>) {
        val cloud = InMemoryWebDav().apply { createOverwritesExisting = true }
        val dbs = order.associateWith { newSyncTestDb() }
        try {
            // 各设备离线记一笔（各带自己的一枚账户）
            order.forEachIndexed { i, dev -> seedTx(100L + i, dev, now = 1_000L + i, dbs.getValue(dev)) }

            // 嵌套注入链：Z 的首个写操作处跑完 Y 的整会话，Y 的首个写操作处跑完 X 的——
            // 三台都在「清单不存在」的观察下交错首初始化，盲写互覆（后完成者覆盖先完成者）
            val engines = mutableListOf<SyncEngine>()
            for (dev in order) {
                val inner = engines.lastOrNull()
                val wrapped: SyncBackend = if (inner == null) cloud
                else InterleavedBackend(cloud, inject = { assertEquals(SyncEngine.SyncResult.Success, inner.sync()) })
                engines += engineOf(dbs.getValue(dev), dev, wrapped)
            }
            assertEquals(SyncEngine.SyncResult.Success, engines.last().sync())

            // 第一波后：三台文件都在云端；清单（最后盲写者的对账产物）已含全部文件
            val m1 = decodeManifestOf(cloud, pass)
            order.forEach { dev ->
                assertTrue("shard of $dev in manifest", m1.shards.any { "-$dev-" in it })
                assertTrue("snapshot of $dev in manifest", m1.latestSnapshots.any { "-$dev-" in it })
            }

            // 第二波：被抹掉注册的两台各自「未注册即广播」补登记
            engines.forEach { assertEquals(SyncEngine.SyncResult.Success, it.sync()) }

            val m2 = decodeManifestOf(cloud, pass)
            assertEquals(setOf("dev-a", "dev-b", "dev-c"), m2.devices.keys)
            order.forEach { dev ->
                val d = dbs.getValue(dev)
                assertTrue("$dev outbox 全清", d.outboxDao().pending().isEmpty())
                assertTrue("$dev 已消费清单全部分片", readConsumedOf(d).containsAll(m2.shards))
            }

            // 第四台全新设备同步后数据齐全
            val dbD = newSyncTestDb()
            try {
                assertEquals(SyncEngine.SyncResult.Success, engineOf(dbD, "dev-d", cloud).sync())
                assertEquals("三台交易齐全", 3, dbD.transactionDao().allForBackup().size)
                assertEquals("三台账户齐全", 3, dbD.accountDao().allForBackup().size)
            } finally {
                dbD.close()
            }
        } finally {
            dbs.values.forEach { it.close() }
        }
    }

    @Test
    fun s1a_three_way_blind_write_order_a_b_c_converges() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 完成顺序 = 列表顺序（最先完成者最内层被注入，最后完成者的盲写最终覆盖清单）
        s1ThreeWayBlindWriteConverges(listOf("dev-a", "dev-b", "dev-c"))
    }

    @Test
    fun s1b_three_way_blind_write_order_b_a_c_converges() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        s1ThreeWayBlindWriteConverges(listOf("dev-b", "dev-a", "dev-c"))
    }

    // ---- S2 并发增量 + CAS 冲突重放 ----

    @Test
    fun s2_concurrent_increments_with_cas_conflict_replay_converge() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val t0 = 1_000_000L
        val seeded = seedTx(2_500, now = t0, database = db)
        engineOf(db, "dev-a").sync()
        val dbB = newSyncTestDb()
        try {
            engineOf(dbB, "dev-b").sync() // B 拉到基底并注册

            // 离线记账：B 改同一记录的旧版（t1）+ 记新笔；A 改新版（t2，t2−t1 > 30s 模糊区）+ 记新笔
            val t1 = t0 + 60_000L
            dbB.transactionDao().insert(seeded.copy(amountMinor = 9_999, updatedAt = t1, deviceId = "dev-b"))
            dbB.outboxDao().enqueue(OutboxEntity(entityType = "transaction", recordId = seeded.id, queuedAt = t1))
            val bNew = seedTx(700, "dev-b", now = t1, database = dbB)
            val t2 = t1 + 60_000L
            db.transactionDao().insert(seeded.copy(amountMinor = 7_777, updatedAt = t2, deviceId = "dev-a"))
            db.outboxDao().enqueue(OutboxEntity(entityType = "transaction", recordId = seeded.id, queuedAt = t2))
            val aNew = seedTx(800, "dev-a", now = t2, database = db)

            // 门控交错：B 读到清单后、CAS 写回前，他机抢先无条件改写清单（内容不变、ETag 前进）
            // → B 的登记 PUT 撞 412 → 回①重拉重放 → 第 2 轮成功（spec §1.6）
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
            assertEquals(SyncEngine.SyncResult.Success, SyncEngine(dbB, { racing }, passStore, "dev-b", settings = dbB.settingDao()).sync())
            assertEquals("412 一次重放后成功", 2, manifestPuts)

            assertEquals(SyncEngine.SyncResult.Success, engineOf(db, "dev-a").sync())
            assertEquals(SyncEngine.SyncResult.Success, engineOf(dbB, "dev-b").sync())

            // 双方终态一致：同一条记录同一版本（A 版决胜，LWW 带外时间）
            val expected = seeded.copy(amountMinor = 7_777, updatedAt = t2, deviceId = "dev-a")
            assertEquals(expected, db.transactionDao().getById(seeded.id))
            assertEquals(expected, dbB.transactionDao().getById(seeded.id))
            assertEquals(1, dbB.transactionDao().allForBackup().count { it.id == seeded.id })
            // 新笔互见
            assertNotNull(db.transactionDao().getById(bNew.id))
            assertNotNull(dbB.transactionDao().getById(aNew.id))
            // 清单无重复片名 + outbox 双清 + B 进度覆盖清单全部分片
            val m = decodeManifestOf(backend, pass)
            assertEquals("清单无重复片名", m.shards.size, m.shards.toSet().size)
            assertTrue(db.outboxDao().pending().isEmpty())
            assertTrue(dbB.outboxDao().pending().isEmpty())
            assertTrue(readConsumedOf(dbB).containsAll(m.shards))
        } finally {
            dbB.close()
        }
    }

    // ---- S3 压实与登记竞争 ----

    @Test
    fun s3_compaction_registration_race_conflicts_then_heals_next_session() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val t1 = seedTx(100, now = 1L, database = db)
        engineOf(db, "dev-a").sync()
        val shardA1 = decodeManifestOf(backend, pass).shards.single()
        growShardCount(backend, pass, extra = 10) // 11 片
        val dbC = newSyncTestDb()
        try {
            // C 接入并消费全部分片；首会话的压实重读被 404 短路（网络闪断），压实延后到竞争会话
            var cGets = 0
            val cFirst = object : SyncBackend by backend {
                override suspend fun get(path: String): FileWithEtag? {
                    if (path == MANIFEST_PATH && ++cGets >= 2) return null
                    return backend.get(path)
                }
            }
            assertEquals(SyncEngine.SyncResult.Success, SyncEngine(dbC, { cFirst }, passStore, "dev-c", settings = dbC.settingDao()).sync())
            assertEquals(11, readConsumedOf(dbC).size)
            assertEquals(11, decodeManifestOf(backend, pass).shards.size)

            // A 离线记一笔；A 的竞争会话只完成登记（压实的重读被 404 短路——剧本只考察登记竞争）
            val t2 = seedTx(400, "dev-a", now = 2L, database = db)
            var aGets = 0
            val aRegisterOnly = object : SyncBackend by backend {
                override suspend fun get(path: String): FileWithEtag? {
                    if (path == MANIFEST_PATH && ++aGets >= 2) return null
                    return backend.get(path)
                }
            }
            val engineA2 = SyncEngine(db, { aRegisterOnly }, passStore, "dev-a", settings = db.settingDao())

            // C 的竞争会话：压实的清单写回（If-Match PUT）前注入 A 的登记会话 → C 撞 412 →
            // 重读后前置不成立（A 的新片未消费）→ 放弃压实；A 的登记不丢
            var injected = false
            val racing = object : SyncBackend by backend {
                override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
                    if (path == MANIFEST_PATH && ifMatch != null && ifMatch != SyncBackend.IF_NONE_MATCH_CREATE && !injected) {
                        injected = true
                        assertEquals(SyncEngine.SyncResult.Success, engineA2.sync())
                    }
                    return backend.put(path, bytes, ifMatch)
                }
            }
            assertEquals(SyncEngine.SyncResult.Success, SyncEngine(dbC, { racing }, passStore, "dev-c", settings = dbC.settingDao()).sync())

            val raced = decodeManifestOf(backend, pass)
            assertEquals("清单 12 片（C 未压实）", 12, raced.shards.size)
            val aNewShard = raced.shards.single { it != shardA1 && "-dev-a-" in it }
            assertTrue("A 的新片已登记", raced.shards.contains(aNewShard))
            assertTrue("A 的注册不丢", "dev-a" in raced.devices)
            assertNull("C 尚未消费 A 的新片", dbC.transactionDao().getById(t2.id))

            // C 下一个会话：消费 A 的新片后压实成功；A 的数据经压实快照保全
            assertEquals(SyncEngine.SyncResult.Success, engineOf(dbC, "dev-c").sync())
            val compacted = decodeManifestOf(backend, pass)
            assertTrue("C 消费新片后压实成功: ${compacted.shards}", compacted.shards.isEmpty())
            assertEquals(1, compacted.latestSnapshots.size)
            assertNotNull("C 拿到 A 的新数据", dbC.transactionDao().getById(t2.id))
            assertTrue("A 的登记仍在", "dev-a" in compacted.devices)
            assertTrue("A 的登记会话已收尾", db.outboxDao().pending().isEmpty())

            val dbD = newSyncTestDb()
            try {
                assertEquals(SyncEngine.SyncResult.Success, engineOf(dbD, "dev-d").sync())
                assertNotNull("新设备经压实快照拿到旧数据", dbD.transactionDao().getById(t1.id))
                assertNotNull("新设备经压实快照拿到新数据", dbD.transactionDao().getById(t2.id))
            } finally {
                dbD.close()
            }
        } finally {
            dbC.close()
        }
    }

    // ---- S4 离线设备跨压实 ----

    @Test
    fun s4_offline_device_crosses_compaction() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val tA1 = seedTx(100, now = 1L, database = db)
        val engineA = engineOf(db, "dev-a")
        engineA.sync()
        val dbB = newSyncTestDb()
        try {
            val engineB = engineOf(dbB, "dev-b")
            engineB.sync() // B 拉到 tA1 并注册

            // A 离线记一笔；B 记两笔（一笔进压实快照、一笔留在压实后的余片）并触发压实
            val tA2 = seedTx(200, "dev-a", now = 2L, database = db)
            val tB2 = seedTx(300, "dev-b", now = 3L, database = dbB)
            growShardCount(backend, pass, extra = 10)
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync()) // 消费 filler + 推 tB2 → 12 片全消费 → 压实
            var m = decodeManifestOf(backend, pass)
            assertTrue("B 触发压实: ${m.shards}", m.shards.isEmpty())
            assertEquals(1, m.latestSnapshots.size)
            val tB3 = seedTx(400, "dev-b", now = 4L, database = dbB)
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync()) // 压实后的余片
            m = decodeManifestOf(backend, pass)
            assertEquals(1, m.shards.size)

            // A 重连：从新快照与余片拿到全部数据；不回拉已离开清单的旧片（进度集合正确）
            var ownOpsGets = 0
            val countingA = object : SyncBackend by backend {
                override suspend fun get(path: String): FileWithEtag? {
                    if (path.startsWith("$ROOT/ops/") && "-dev-a-" in path) ownOpsGets++
                    return backend.get(path)
                }
            }
            assertEquals(SyncEngine.SyncResult.Success, SyncEngine(db, { countingA }, passStore, "dev-a", settings = db.settingDao()).sync())
            assertNotNull("跨压实拿到快照内的数据", db.transactionDao().getById(tB2.id))
            assertNotNull("跨压实拿到余片的数据", db.transactionDao().getById(tB3.id))
            assertEquals("不回拉已离开清单的旧片", 0, ownOpsGets)
            assertTrue(readSeenOf(db).contains(decodeManifestOf(backend, pass).latestSnapshots.single()))

            // A 的离线数据回流；终态双方四笔齐全、outbox 全清
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync())
            assertNotNull(dbB.transactionDao().getById(tA2.id))
            val expected = listOf(tA1.id, tA2.id, tB2.id, tB3.id).sorted()
            assertEquals(expected, db.transactionDao().allForBackup().map { it.id }.sorted())
            assertEquals(expected, dbB.transactionDao().allForBackup().map { it.id }.sorted())
            assertTrue(db.outboxDao().pending().isEmpty())
            assertTrue(dbB.outboxDao().pending().isEmpty())
        } finally {
            dbB.close()
        }
    }

    // ---- S5 对账义务跨越压实 ----

    @Test
    fun s5_reconcile_obligation_crosses_compaction_and_self_heals() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val tA1 = seedTx(100, now = 1L, database = db)
        val engineA = engineOf(db, "dev-a")
        engineA.sync()
        val shardA1 = decodeManifestOf(backend, pass).shards.single()
        growShardCount(backend, pass, extra = 10)
        backend.createOverwritesExisting = true

        val dbB = newSyncTestDb()
        try {
            val tB1 = seedTx(200, "dev-b", now = 2L, database = dbB)
            // B 盲写清单（覆盖 A 的登记）负义务；B 收尾列目录对账时 A 抢先压实（旧片移出清单）。
            // B 的对账把被压实移出清单的旧片重新登记（幂等，数据无损）——记录 B 写回的各版
            // 清单以直接钉住「重新登记」确实发生（随后同会话即满足前置、压实自愈收敛）
            val engineA2 = engineOf(db, "dev-a")
            val manifestWrites = mutableListOf<ByteArray>()
            val racingB = object : SyncBackend by backend {
                private var masked = true
                private var injected = false

                override suspend fun get(path: String): FileWithEtag? {
                    if (masked && path == MANIFEST_PATH) {
                        masked = false
                        return null
                    }
                    return backend.get(path)
                }

                override suspend fun list(path: String): List<RemoteFile> {
                    if (!injected) {
                        injected = true
                        assertEquals(SyncEngine.SyncResult.Success, engineA2.sync())
                    }
                    return backend.list(path)
                }

                override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
                    if (path == MANIFEST_PATH) manifestWrites += bytes.copyOf()
                    return backend.put(path, bytes, ifMatch)
                }
            }
            assertEquals(SyncEngine.SyncResult.Success, SyncEngine(dbB, { racingB }, passStore, "dev-b", settings = dbB.settingDao()).sync())

            assertEquals("对账完成，义务解除", "false", dbB.settingDao().get(KEY_RECONCILE_PENDING))
            assertTrue(dbB.outboxDao().pending().isEmpty())
            assertNotNull("B 拿到 A 的数据（多路径幂等）", dbB.transactionDao().getById(tA1.id))
            assertTrue(
                "被压实移出清单的旧片重新登记（写回清单的某一版含 shardA1）",
                manifestWrites.any { w -> String(CryptoEngine.decrypt(w, pass), Charsets.UTF_8).contains(shardA1) },
            )

            // 压实自愈：重新登记使清单回到超阈值状态，B 同会话即满足前置直接收敛（brief 预期
            // 「下一轮」——引擎在义务方会话内即完成，语义更强：清单曾含全部旧片、终态单快照）
            var m = decodeManifestOf(backend, pass)
            assertTrue("自愈压实: ${m.shards}", m.shards.isEmpty())
            assertEquals(1, m.latestSnapshots.size)
            // 幂等再同步一轮：终态保持、数据无损
            assertEquals(SyncEngine.SyncResult.Success, engineOf(dbB, "dev-b").sync())
            m = decodeManifestOf(backend, pass)
            assertTrue(m.shards.isEmpty())

            val dbC = newSyncTestDb()
            try {
                assertEquals(SyncEngine.SyncResult.Success, engineOf(dbC, "dev-c").sync())
                assertNotNull("C 拿到 A 的数据", dbC.transactionDao().getById(tA1.id))
                assertNotNull("C 拿到 B 的数据", dbC.transactionDao().getById(tB1.id))
            } finally {
                dbC.close()
            }
        } finally {
            dbB.close()
        }
    }

    // ---- S6 陈旧设备广播不回退他机（LWW + 墓碑） ----

    @Test
    fun s6_stale_device_broadcast_does_not_regress_others() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val t0 = 1_000_000L
        val dir = File(ApplicationProvider.getApplicationContext<Context>().filesDir, "s6-backups").apply { mkdirs() }
        val cloud1 = InMemoryWebDav()
        val dbA = newSyncTestDb()
        val dbB = newSyncTestDb()
        try {
            // cloud1：A 记 t（活行）与 u（v1）并首同步；B 接入互见后拍下「很久以前」的备份
            val t = seedTx(2_500, "dev-a", now = t0, database = dbA)
            val u = seedTx(3_300, "dev-a", now = t0 + 1, database = dbA)
            val engineA1 = engineOf(dbA, "dev-a", cloud1)
            assertEquals(SyncEngine.SyncResult.Success, engineA1.sync())
            val engineB1 = engineOf(dbB, "dev-b", cloud1)
            assertEquals(SyncEngine.SyncResult.Success, engineB1.sync())
            val oldBackup = BackupManager(dbB, dir, "dev-b").backupNow()

            // A 删 t（墓碑 @T1）并改 u（v2 @T1）→ 同步
            val t1 = t0 + 60_000L
            dbA.transactionDao().softDelete(t.id, t1, "dev-a")
            dbA.outboxDao().enqueue(OutboxEntity(entityType = "transaction", recordId = t.id, queuedAt = t1))
            dbA.transactionDao().insert(u.copy(amountMinor = 9_999, updatedAt = t1, deviceId = "dev-a"))
            dbA.outboxDao().enqueue(OutboxEntity(entityType = "transaction", recordId = u.id, queuedAt = t1))
            assertEquals(SyncEngine.SyncResult.Success, engineA1.sync())

            // B 恢复旧备份：本地回到 t 活行 @T0、u v1 @T0（备份里的行按 spec §1.7 重新入 outbox）
            BackupManager(dbB, dir, "dev-b").restoreFrom(oldBackup)
            assertNull("恢复后 t 回到活行", dbB.transactionDao().getById(t.id)!!.deletedAt)

            // 云端目录清空重建：B 先接入（未注册即广播，快照含 t 活行与 u 旧版）→ A 后接入
            // （拉到陈旧快照，墓碑与较新版本守住）→ B 再同步对齐
            val cloud2 = InMemoryWebDav()
            val engineB2 = engineOf(dbB, "dev-b", cloud2)
            val engineA2 = engineOf(dbA, "dev-a", cloud2)
            assertEquals(SyncEngine.SyncResult.Success, engineB2.sync())
            assertEquals(SyncEngine.SyncResult.Success, engineA2.sync())
            assertEquals(SyncEngine.SyncResult.Success, engineB2.sync())

            // 墓碑与较新版本胜出，双方终态一致
            val tFinal = dbA.transactionDao().getById(t.id)!!
            assertEquals("墓碑不被陈旧广播回退", t1, tFinal.deletedAt)
            assertEquals(tFinal, dbB.transactionDao().getById(t.id))
            val uFinal = dbA.transactionDao().getById(u.id)!!
            assertEquals("较新版本不被陈旧广播回退", 9_999L, uFinal.amountMinor)
            assertEquals(uFinal, dbB.transactionDao().getById(u.id))
        } finally {
            dbA.close()
            dbB.close()
            dir.deleteRecursively()
        }
    }

    // ---- S7 多台同时未注册 ----

    @Test
    fun s7_multiple_unregistered_devices_each_broadcast_once() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val tA = seedTx(100, "dev-a", now = 1L, database = db)
        engineOf(db, "dev-a").sync()
        val dbB = newSyncTestDb()
        val dbD = newSyncTestDb()
        try {
            val tB = seedTx(200, "dev-b", now = 2L, database = dbB)
            engineOf(dbB, "dev-b").sync()

            // 第三台 D 盲写覆盖清单（坚果云行为）：A、B 的注册与登记一并被抹；D 的对账把
            // A、B 的文件重新登记（数据不丢），但 devices 只剩 D
            backend.createOverwritesExisting = true
            val tD = seedTx(300, "dev-d", now = 3L, database = dbD)
            assertEquals(
                SyncEngine.SyncResult.Success,
                SyncEngine(dbD, { maskedFirstGet(backend) }, passStore, "dev-d", settings = dbD.settingDao()).sync(),
            )
            val wiped = decodeManifestOf(backend, pass)
            assertEquals(setOf("dev-d"), wiped.devices.keys)
            assertTrue(wiped.shards.any { "-dev-a-" in it })
            assertTrue(wiped.shards.any { "-dev-b-" in it })

            // A、B 同时发现自己未注册：A 的清单 CAS 处插入 B 的整会话（真实交错）→ B 先登记
            // 成功，A 的 PUT 撞 412 → 下一轮追加登记；两台各只上传一份快照（跨轮复用）
            var bSnapPuts = 0
            val countingB = object : SyncBackend by backend {
                override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
                    if (path.startsWith("$ROOT/snapshots/")) bSnapPuts++
                    return backend.put(path, bytes, ifMatch)
                }
            }
            val engineB2 = SyncEngine(dbB, { countingB }, passStore, "dev-b", settings = dbB.settingDao())
            var aSnapPuts = 0
            var injected = false
            val racingA = object : SyncBackend by backend {
                override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
                    if (path.startsWith("$ROOT/snapshots/")) aSnapPuts++
                    if (path == MANIFEST_PATH && ifMatch != null && ifMatch != SyncBackend.IF_NONE_MATCH_CREATE && !injected) {
                        injected = true
                        assertEquals(SyncEngine.SyncResult.Success, engineB2.sync())
                    }
                    return backend.put(path, bytes, ifMatch)
                }
            }
            assertEquals(SyncEngine.SyncResult.Success, SyncEngine(db, { racingA }, passStore, "dev-a", settings = db.settingDao()).sync())
            assertEquals("A 只上传一份快照", 1, aSnapPuts)
            assertEquals("B 只上传一份快照", 1, bSnapPuts)

            val m = decodeManifestOf(backend, pass)
            assertEquals(setOf("dev-a", "dev-b", "dev-d"), m.devices.keys)
            assertTrue(db.outboxDao().pending().isEmpty())
            assertTrue(dbB.outboxDao().pending().isEmpty())

            // 第四台拿到并集；三台数据终态一致
            val dbE = newSyncTestDb()
            try {
                assertEquals(SyncEngine.SyncResult.Success, engineOf(dbE, "dev-e").sync())
                assertNotNull(dbE.transactionDao().getById(tA.id))
                assertNotNull(dbE.transactionDao().getById(tB.id))
                assertNotNull(dbE.transactionDao().getById(tD.id))
                val expected = setOf(tA.id, tB.id, tD.id)
                assertEquals(expected, dbE.transactionDao().allForBackup().map { it.id }.toSet())
                assertEquals(expected, db.transactionDao().allForBackup().map { it.id }.toSet())
                assertEquals(expected, dbB.transactionDao().allForBackup().map { it.id }.toSet())
            } finally {
                dbE.close()
            }
        } finally {
            dbB.close()
            dbD.close()
        }
    }

    // ---- S8 崩溃窗口 ----

    /** 清单 CAS 成功后、收尾前会话中止（进程被杀等价物）：下次会话收敛、outbox 清空。 */
    @Test
    fun s8_1_crash_after_manifest_cas_converges_next_session() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        seedTx(100, now = 1L, database = db)
        engineOf(db, "dev-a").sync()
        seedTx(200, now = 2L, database = db)

        val crashed = object : SyncBackend by backend {
            override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
                val r = backend.put(path, bytes, ifMatch)
                if (path == MANIFEST_PATH && ifMatch != null && ifMatch != SyncBackend.IF_NONE_MATCH_CREATE && r is PutResult.Ok) {
                    throw IllegalStateException("process death after manifest CAS")
                }
                return r
            }
        }
        assertEquals(SyncEngine.SyncResult.Failed("同步失败，请重试"), SyncEngine(db, { crashed }, passStore, "dev-a", settings = db.settingDao()).sync())
        assertTrue("outbox 完整保留（收尾未发生）", db.outboxDao().pending().isNotEmpty())
        val m = decodeManifestOf(backend, pass)
        assertEquals("清单已含新片（CAS 已成功）", 2, m.shards.size)
        assertFalse("收尾未发生：新片未记账", readConsumedOf(db).containsAll(m.shards))

        assertEquals(SyncEngine.SyncResult.Success, engineOf(db, "dev-a").sync())
        assertTrue("下次会话收敛，outbox 清空", db.outboxDao().pending().isEmpty())
        assertTrue(readConsumedOf(db).containsAll(decodeManifestOf(backend, pass).shards))
    }

    /** 盲写之后会话中止：义务已先落盘不丢，下次会话对账完成、被抹登记恢复。 */
    @Test
    fun s8_2_crash_after_blind_write_reconciles_next_session() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        backend.createOverwritesExisting = true
        val tA = seedTx(100, "dev-a", now = 1L, database = db)
        engineOf(db, "dev-a").sync()
        val shardA1 = decodeManifestOf(backend, pass).shards.single()

        val dbB = newSyncTestDb()
        try {
            val tB = seedTx(200, "dev-b", now = 2L, database = dbB)
            val crashed = object : SyncBackend by backend {
                override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
                    val r = backend.put(path, bytes, ifMatch)
                    if (path == MANIFEST_PATH && ifMatch == SyncBackend.IF_NONE_MATCH_CREATE && r is PutResult.Ok) {
                        throw IllegalStateException("process death after blind write")
                    }
                    return r
                }
            }
            assertEquals(
                SyncEngine.SyncResult.Failed("同步失败，请重试"),
                SyncEngine(dbB, { maskedFirstGet(crashed) }, passStore, "dev-b", settings = dbB.settingDao()).sync(),
            )
            assertEquals("义务先落盘再盲写，中止不丢", "true", dbB.settingDao().get(KEY_RECONCILE_PENDING))
            assertTrue("outbox 完整保留", dbB.outboxDao().pending().isNotEmpty())
            assertFalse("A 的登记被盲写抹掉", decodeManifestOf(backend, pass).shards.contains(shardA1))

            assertEquals(SyncEngine.SyncResult.Success, engineOf(dbB, "dev-b").sync())
            assertEquals("对账完成，义务解除", "false", dbB.settingDao().get(KEY_RECONCILE_PENDING))
            val m = decodeManifestOf(backend, pass)
            assertTrue("A 的片经对账回到清单", m.shards.contains(shardA1))
            assertNotNull("B 拿到 A 的数据", dbB.transactionDao().getById(tA.id))
            assertTrue(dbB.outboxDao().pending().isEmpty())

            assertEquals(SyncEngine.SyncResult.Success, engineOf(db, "dev-a").sync())
            assertNotNull("A 拿到 B 的数据", db.transactionDao().getById(tB.id))
        } finally {
            dbB.close()
        }
    }

    /** 分片上传后会话失败：outbox 完整、下次会话新唯一名重传、孤儿不被任何人拉取。 */
    @Test
    fun s8_3_crash_after_shard_upload_leaves_harmless_orphan() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        seedTx(100, now = 1L, database = db)
        engineOf(db, "dev-a").sync()
        val t2 = seedTx(200, now = 2L, database = db)

        var orphanPath: String? = null
        val flaky = object : SyncBackend by backend {
            override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
                val r = backend.put(path, bytes, ifMatch)
                if (r is PutResult.Ok && path.startsWith("$ROOT/ops/") && orphanPath == null) {
                    orphanPath = path
                    throw IOException("connection lost after shard upload")
                }
                return r
            }
        }
        assertEquals(SyncEngine.SyncResult.Offline, SyncEngine(db, { flaky }, passStore, "dev-a", settings = db.settingDao()).sync())
        val orphan = orphanPath!!
        assertTrue("outbox 完整保留", db.outboxDao().pending().isNotEmpty())
        assertFalse("孤儿不在清单", decodeManifestOf(backend, pass).shards.any { "$ROOT/$it" == orphan })

        // 下次会话用新唯一名重传并登记成功
        assertEquals(SyncEngine.SyncResult.Success, engineOf(db, "dev-a").sync())
        assertTrue(db.outboxDao().pending().isEmpty())
        val m = decodeManifestOf(backend, pass)
        assertEquals(2, m.shards.size)
        assertFalse("清单只含重传的新片", m.shards.any { "$ROOT/$it" == orphan })

        // 孤儿不被任何人拉取；B 经登记的新片拿到数据
        var orphanGets = 0
        val counting = object : SyncBackend by backend {
            override suspend fun get(path: String): FileWithEtag? {
                if (path == orphan) orphanGets++
                return backend.get(path)
            }
        }
        val dbB = newSyncTestDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, SyncEngine(dbB, { counting }, passStore, "dev-b", settings = dbB.settingDao()).sync())
            assertNotNull("B 经登记的新片拿到数据", dbB.transactionDao().getById(t2.id))
        } finally {
            dbB.close()
        }
        assertEquals("孤儿零拉取", 0, orphanGets)
    }

    // ---- S9 会话期间继续记账 ----

    @Test
    fun s9_writes_during_session_survive_and_push_next_session() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val t1 = seedTx(100, now = 1L, database = db)
        engineOf(db, "dev-a").sync()
        seedTx(200, now = 2L, database = db)

        // 会话进行中（outbox 已读、登记 PUT 前）用户继续记账：新行不得被收尾误删
        var late: TransactionEntity? = null
        val racing = object : SyncBackend by backend {
            override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
                if (path == MANIFEST_PATH && ifMatch != null && ifMatch != SyncBackend.IF_NONE_MATCH_CREATE && late == null) {
                    late = seedTx(300, "dev-a", now = 3L, database = db)
                }
                return backend.put(path, bytes, ifMatch)
            }
        }
        assertEquals(SyncEngine.SyncResult.Success, SyncEngine(db, { racing }, passStore, "dev-a", settings = db.settingDao()).sync())
        val t3 = late!!
        assertEquals("会话期间新增的行不被误删", listOf(t3.id), db.outboxDao().pending().map { it.recordId })
        assertEquals("该行尚未登记", 2, decodeManifestOf(backend, pass).shards.size)

        // 下个会话推送该行；B 两轮后拿全三笔
        assertEquals(SyncEngine.SyncResult.Success, engineOf(db, "dev-a").sync())
        assertTrue(db.outboxDao().pending().isEmpty())
        val dbB = newSyncTestDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, engineOf(dbB, "dev-b").sync())
            assertNotNull(dbB.transactionDao().getById(t1.id))
            assertNotNull(dbB.transactionDao().getById(t3.id))
            assertEquals(3, dbB.transactionDao().allForBackup().size)
        } finally {
            dbB.close()
        }
    }

    // ---- S10 不可读与并发的交叉 ----

    @Test
    fun s10_unreadable_abandonment_crosses_foreign_compaction() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        seedTx(100, now = 1L, database = db)
        val engineA = engineOf(db, "dev-a")
        engineA.sync()
        val shard1 = decodeManifestOf(backend, pass).shards.single()
        growShardCount(backend, pass, extra = 10)
        val bad = decodeManifestOf(backend, pass).shards.last { it != shard1 }
        corruptCloudFile(backend, pass, bad)

        // B：3 会话放弃坏片（放弃且仍在清单 → 警告置位）。B 的压实重读逐会话被 404 短路：
        // 剧本要考察的是「他机压实」，B 若在第 3 会话自行压实会折叠掉跨压实环节
        val dbB = newSyncTestDb()
        var abandonEngine: SyncEngine? = null
        repeat(3) {
            var manifestGets = 0
            val noCompact = object : SyncBackend by backend {
                override suspend fun get(path: String): FileWithEtag? {
                    if (path == MANIFEST_PATH && ++manifestGets >= 2) return null
                    return backend.get(path)
                }
            }
            abandonEngine = SyncEngine(dbB, { noCompact }, passStore, "dev-b", settings = dbB.settingDao())
            assertEquals(SyncEngine.SyncResult.Success, abandonEngine!!.sync())
        }
        assertEquals(setOf(bad), readAbandonedOf(dbB))
        assertEquals(SyncEngine.NOTICE_UNREADABLE, abandonEngine!!.syncState.value.notice)

        // 他机 A 同样放弃后压实：坏片移出清单
        repeat(3) { assertEquals(SyncEngine.SyncResult.Success, engineA.sync()) }
        val m = decodeManifestOf(backend, pass)
        assertTrue("A 放弃坏片后压实: ${m.shards}", m.shards.isEmpty())
        assertEquals(1, m.latestSnapshots.size)

        // B 跨压实：拉到新快照、零分片回拉、放弃集合裁剪、警告消失
        var opsGets = 0
        val counting = object : SyncBackend by backend {
            override suspend fun get(path: String): FileWithEtag? {
                if (path.startsWith("$ROOT/ops/")) opsGets++
                return backend.get(path)
            }
        }
        val crossEngine = SyncEngine(dbB, { counting }, passStore, "dev-b", settings = dbB.settingDao())
        assertEquals(SyncEngine.SyncResult.Success, crossEngine.sync())
        assertEquals("跨压实只拉快照（快照即全量）", 0, opsGets)
        assertEquals("放弃集合随离开清单裁剪", emptySet<String>(), readAbandonedOf(dbB))
        assertNull("文件离开清单 → 警告消失", crossEngine.syncState.value.notice)
        assertTrue("B 的 seen 含新快照", readSeenOf(dbB).containsAll(m.latestSnapshots))
        dbB.close()
    }

    // ---- S11 暂时 404 → 放弃 → 他机压实后回填（对抗性推演的测试盲区） ----

    @Test
    fun s11_transient_404_abandons_then_foreign_compaction_refills() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 基底：A 建仓并真实压实一次，再推一片只存在于分片的新数据 t2（快照 K 早于 t2）——
        // B 对该分片连续 3 会话 GET 404（服务器暂时异常，对他机 A 正常）而放弃后，t2 的唯一
        // 回填通道是「他机消费该分片并压实，B 从新快照拿全量」
        val t1 = seedTx(100, now = 1L, database = db)
        val engineA = engineOf(db, "dev-a")
        engineA.sync()
        growShardCount(backend, pass, extra = 10)
        engineA.sync() // 消费 filler 后压实：shards=[]、snaps=[K]（K 含 t1）
        assertTrue("基底已压实", decodeManifestOf(backend, pass).shards.isEmpty())
        val t2 = seedTx(200, now = 2L, database = db)
        engineA.sync() // 推 shard2（含 t2）并登记；finalize 把它并入 A 的 consumed
        val shard2 = decodeManifestOf(backend, pass).shards.single()
        assertTrue("A 已消费 shard2", readConsumedOf(db).contains(shard2))
        growShardCount(backend, pass, extra = 10) // 清单 11 片超阈值（filler 对 A、B 都可读）

        // B：连续 3 会话对 shard2 GET 404；B 的压实重读逐会话被 404 短路（S10 同手法）——
        // 剧本考察「他机压实」，B 不得在第 3 会话（放弃即满足前置）自行压实折叠该环节
        val dbB = newSyncTestDb()
        var bEngine: SyncEngine? = null
        repeat(3) {
            var manifestGets = 0
            val transient = object : SyncBackend by backend {
                override suspend fun get(path: String): FileWithEtag? {
                    if (path == "$ROOT/$shard2") return null // 暂时 404：仅对 B 生效，A 走原生 backend
                    if (path == MANIFEST_PATH && ++manifestGets >= 2) return null // 短路 B 的压实重读
                    return backend.get(path)
                }
            }
            bEngine = SyncEngine(dbB, { transient }, passStore, "dev-b", settings = dbB.settingDao())
            assertEquals(SyncEngine.SyncResult.Success, bEngine!!.sync())
        }
        assertEquals("3 会话后放弃", setOf(shard2), readAbandonedOf(dbB))
        assertEquals("放弃且仍在清单 → 警告置位", SyncEngine.NOTICE_UNREADABLE, bEngine!!.syncState.value.notice)
        assertFalse("放弃的片未消费", readConsumedOf(dbB).contains(shard2))
        assertNull("t2 仅存于分片，B 尚未拿到", dbB.transactionDao().getById(t2.id))
        assertNotNull("基底数据经快照 K 到达", dbB.transactionDao().getById(t1.id))

        // 他机 A 正常消费全部清单分片并压实：新快照 K2 含 t2（回填载体）
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
        val m = decodeManifestOf(backend, pass)
        assertTrue("A 消费 filler 后压实: ${m.shards}", m.shards.isEmpty())
        val k2 = m.latestSnapshots.single()
        assertTrue(
            "新快照含 t2",
            t2.id in String(CryptoEngine.decrypt(backend.get("$ROOT/$k2")!!.bytes, pass), Charsets.UTF_8),
        )

        // B 下一个会话：只从新快照拿到完整数据、放弃集合被裁剪、警告清除
        var opsGets = 0
        val counting = object : SyncBackend by backend {
            override suspend fun get(path: String): FileWithEtag? {
                if (path.startsWith("$ROOT/ops/")) opsGets++
                return backend.get(path)
            }
        }
        val crossEngine = SyncEngine(dbB, { counting }, passStore, "dev-b", settings = dbB.settingDao())
        assertEquals(SyncEngine.SyncResult.Success, crossEngine.sync())
        assertEquals("只从新快照回填（ops 零 GET）", 0, opsGets)
        assertNotNull("t2 经新快照回填", dbB.transactionDao().getById(t2.id))
        assertEquals("放弃集合随离开清单裁剪", emptySet<String>(), readAbandonedOf(dbB))
        assertNull("警告清除", crossEngine.syncState.value.notice)
        assertTrue("B 的 seen 含新快照", readSeenOf(dbB).contains(k2))
        dbB.close()
    }
}
