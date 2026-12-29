package org.zero.wumi.sync.engine

import java.io.IOException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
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
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.entity.OutboxEntity
import org.zero.wumi.sync.backend.Fault
import org.zero.wumi.sync.backend.FileWithEtag
import org.zero.wumi.sync.backend.InMemoryWebDav
import org.zero.wumi.sync.backend.SyncBackend
import org.zero.wumi.sync.engine.SyncEngine.Companion.MANIFEST_PATH
import org.zero.wumi.sync.engine.SyncEngine.Companion.ROOT

/**
 * 不可读文件的重试与 3 次放弃（spec §4）：整片判定三步（GET / 解密 / 全部实体解码）、
 * 失败计数每文件每会话至多一次、IOException 不计、恢复可读清零计数、放弃后不再拉取 /
 * 不登记进清单 / 不阻塞压实（分片与快照两维）、对账孤儿坏文件 3 次后解除义务、
 * 部分应用禁止。共用脚手架见 [SyncTestScaffolding]。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnreadableFilesTest {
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

    private fun engine(database: WumiDatabase = db, dev: String = "dev-a") =
        SyncEngine(database, { backend }, passStore, dev, clock = { 1_000L }, settings = database.settingDao())

    /** 对端设备的独立库（语义别名：测试里代表另一台设备）。 */
    private fun newPeerDb() = newSyncTestDb()

    /** 屏蔽某文件 GET（404 布置）。 */
    private fun maskingGet(targetPath: String): SyncBackend = object : SyncBackend by backend {
        override suspend fun get(path: String): FileWithEtag? =
            if (path == targetPath) null else backend.get(path)
    }

    // ---- 1 清单内坏分片：逐会话计数 → 第 3 会话放弃 → 不再拉取 ----

    @Test
    fun manifest_bad_shard_counts_per_session_then_abandons() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val seeded = seedTx(2_500, database = db)
        engine().sync() // A 建仓：shard1 + snapA
        val shard1 = decodeManifestOf(backend, pass).shards.single()
        corruptCloudFile(backend, pass, shard1)

        val dbB = newSyncTestDb()
        try {
            // 会话 1：快照可读（数据经快照到齐），坏分片计 1 次失败、不应用、不记账、会话 Success
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync())
            assertNotNull("数据经快照到齐", dbB.transactionDao().getById(seeded.id))
            assertFalse("坏分片不记账", readConsumedOf(dbB).contains(shard1))
            assertEquals(mapOf(shard1 to 1), readUnreadableFailuresOf(dbB))
            assertEquals(emptySet<String>(), readAbandonedOf(dbB))

            // 会话 2：重试再计一次
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync())
            assertEquals(mapOf(shard1 to 2), readUnreadableFailuresOf(dbB))

            // 会话 3：计满 MAX_READ_FAILURES=3 → 放弃：计数表无残留、进放弃集合、会话仍 Success
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync())
            assertEquals(emptyMap<String, Int>(), readUnreadableFailuresOf(dbB))
            assertEquals(setOf(shard1), readAbandonedOf(dbB))

            // 会话 4：不再拉取（坏片零 GET）且其余一切照常
            var shardGets = 0
            val counting = object : SyncBackend by backend {
                override suspend fun get(path: String): FileWithEtag? {
                    if (path == "$ROOT/$shard1") shardGets++
                    return backend.get(path)
                }
            }
            assertEquals(
                SyncEngine.SyncResult.Success,
                SyncEngine(dbB, { counting }, passStore, "dev-b", settings = dbB.settingDao()).sync(),
            )
            assertEquals("放弃后不再拉取", 0, shardGets)
            assertTrue(dbB.outboxDao().pending().isEmpty())
        } finally {
            dbB.close()
        }
    }

    // ---- 2 同会话多轮（CAS 冲突重试）只计一次失败 ----

    @Test
    fun same_session_rounds_count_failure_once() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        seedTx(2_500, database = db)
        engine().sync()
        val shard1 = decodeManifestOf(backend, pass).shards.single()
        corruptCloudFile(backend, pass, shard1)

        val dbB = newSyncTestDb()
        try {
            val accB = syncTestAccount("dev-b", 2L).also { dbB.accountDao().upsert(it) }
            dbB.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = accB.id, queuedAt = 2))
            // 注入一次清单 CAS 冲突 → 会话跑两轮；坏分片轮 1 已失败，轮 2 拉取集合必须排除
            val flaky = ManifestCasFlaker(backend, conflicts = 1)
            assertEquals(
                SyncEngine.SyncResult.Success,
                SyncEngine(dbB, { flaky }, passStore, "dev-b", settings = dbB.settingDao()).sync(),
            )
            assertEquals("同会话多轮只计一次", mapOf(shard1 to 1), readUnreadableFailuresOf(dbB))
        } finally {
            dbB.close()
        }
    }

    // ---- 3 清单内文件 GET 404：同样计数与放弃 ----

    @Test
    fun missing_file_404_counts_and_abandons_like_corrupt() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        seedTx(2_500, database = db)
        engine().sync()
        val shard1 = decodeManifestOf(backend, pass).shards.single()
        val masked = maskingGet("$ROOT/$shard1")

        val dbB = newSyncTestDb()
        try {
            val engineB = SyncEngine(dbB, { masked }, passStore, "dev-b", settings = dbB.settingDao())
            repeat(3) { assertEquals(SyncEngine.SyncResult.Success, engineB.sync()) }
            assertEquals("404 三会话后放弃", setOf(shard1), readAbandonedOf(dbB))
            assertEquals(emptyMap<String, Int>(), readUnreadableFailuresOf(dbB))
            assertFalse(readConsumedOf(dbB).contains(shard1))
        } finally {
            dbB.close()
        }
    }

    // ---- 4 瞬时 IOException：会话 Offline，不计失败 ----

    @Test
    fun transient_io_exception_fails_session_without_counting() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        seedTx(2_500, database = db)
        engine().sync()
        val shard1 = decodeManifestOf(backend, pass).shards.single()
        corruptCloudFile(backend, pass, shard1)

        val dbB = newSyncTestDb()
        try {
            backend.fault = Fault.Offline
            assertEquals(SyncEngine.SyncResult.Offline, engine(dbB, "dev-b").sync())
            assertEquals("网络层失败不计失败次数", emptyMap<String, Int>(), readUnreadableFailuresOf(dbB))

            backend.fault = Fault.None
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync())
            assertEquals("恢复后正常计数", mapOf(shard1 to 1), readUnreadableFailuresOf(dbB))
        } finally {
            dbB.close()
        }
    }

    // ---- 4b 分片 GET 的网络异常：会话 Offline、不计失败、恢复后从零计数（审查 Important 1） ----

    /** 仅对目标路径的 GET 抛 IOException（其余一切正常）：拉取**中途**的网络故障形态。 */
    private fun ioFaultingGet(targetPath: String): SyncBackend = object : SyncBackend by backend {
        override suspend fun get(path: String): FileWithEtag? {
            if (path == targetPath) throw IOException("transient network failure on shard get")
            return backend.get(path)
        }
    }

    @Test
    fun shard_get_io_exception_offline_without_counting_then_applies_cleanly() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val seeded = seedTx(2_500, database = db)
        engine().sync()
        val shard1 = decodeManifestOf(backend, pass).shards.single()

        val dbB = newPeerDb()
        try {
            // 用例 4 的全后端离线在首个清单 GET 即失败，到不了分片拉取；本用例只对该分片
            // 路径的 GET 抛 IOException（清单与快照 GET 均正常）——故障点恰在拉取中途
            val flaky = ioFaultingGet("$ROOT/$shard1")
            assertEquals(
                SyncEngine.SyncResult.Offline,
                SyncEngine(dbB, { flaky }, passStore, "dev-b", settings = dbB.settingDao()).sync(),
            )
            assertEquals("网络层失败不计失败次数", emptyMap<String, Int>(), readUnreadableFailuresOf(dbB))
            assertEquals(emptySet<String>(), readAbandonedOf(dbB))
            assertFalse("该分片不在已消费集合", readConsumedOf(dbB).contains(shard1))
            assertNull("IOException 在读取阶段上抛，合并事务未发生", dbB.transactionDao().getById(seeded.id))

            // 撤掉故障再同步：该片正常应用，计数从零开始（未被上一次故障污染）
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync())
            assertTrue("恢复后正常记账", readConsumedOf(dbB).contains(shard1))
            assertNotNull(dbB.transactionDao().getById(seeded.id))
            assertEquals("计数从零开始", emptyMap<String, Int>(), readUnreadableFailuresOf(dbB))
            assertEquals(emptySet<String>(), readAbandonedOf(dbB))
        } finally {
            dbB.close()
        }
    }

    // ---- 4c 失败计数表随文件离开清单而裁剪（终审 B Minor 8） ----

    @Test
    fun failure_counts_trimmed_when_file_leaves_manifest() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 文件计 2 次失败（在表未放弃）后被压实移出清单：收尾裁剪须把它从计数表移除，
        // 否则陈旧条目极慢速累积永留 settings
        seedTx(2_500, database = db)
        engine().sync()
        val bad = decodeManifestOf(backend, pass).shards.single()
        corruptCloudFile(backend, pass, bad)

        val dbB = newPeerDb()
        try {
            val engineB = engine(dbB, "dev-b")
            repeat(2) { assertEquals(SyncEngine.SyncResult.Success, engineB.sync()) }
            assertEquals(mapOf(bad to 2), readUnreadableFailuresOf(dbB))

            // 他机压实把坏片移出清单（与本轮对账孤儿也不再有它）
            val compacted = decodeManifestOf(backend, pass).copy(shards = emptyList())
            backend.put(MANIFEST_PATH, encryptForCloud(SyncJson.encodeToString(compacted), pass), null)

            assertEquals(SyncEngine.SyncResult.Success, engineB.sync())
            assertEquals("文件离开清单后计数表不再含它", emptyMap<String, Int>(), readUnreadableFailuresOf(dbB))
        } finally {
            dbB.close()
        }
    }

    // ---- 5 失败两次后恢复可读：正常应用、计数清零 ----

    @Test
    fun recovered_file_applies_and_clears_counts() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val seeded = seedTx(2_500, database = db)
        engine().sync()
        val shard1 = decodeManifestOf(backend, pass).shards.single()
        val original = backend.get("$ROOT/$shard1")!!.bytes.copyOf()
        corruptCloudFile(backend, pass, shard1)

        val dbB = newSyncTestDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync())
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync())
            assertEquals(mapOf(shard1 to 2), readUnreadableFailuresOf(dbB))

            backend.put("$ROOT/$shard1", original, null) // 文件恢复可读
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync())
            assertTrue("恢复后正常记账", readConsumedOf(dbB).contains(shard1))
            assertEquals("读取成功清掉计数", emptyMap<String, Int>(), readUnreadableFailuresOf(dbB))
            assertEquals(emptySet<String>(), readAbandonedOf(dbB))
            assertNotNull(dbB.transactionDao().getById(seeded.id))
        } finally {
            dbB.close()
        }
    }

    // ---- 6 放弃的坏分片不再阻塞压实 ----

    @Test
    fun abandoned_shard_no_longer_blocks_compaction() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        seedTx(100, database = db)
        val engineA = engine()
        engineA.sync()
        growShardCount(backend, pass, extra = 10) // 11 片超阈值
        val bad = decodeManifestOf(backend, pass).shards.last()
        corruptCloudFile(backend, pass, bad)

        // 会话 2：完好 filler 照常消费，坏片计 1 次失败；前置不成立不压实
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
        assertEquals(mapOf(bad to 1), readUnreadableFailuresOf(db))
        assertEquals(11, decodeManifestOf(backend, pass).shards.size)

        // 会话 3：计 2 次，仍不压实
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
        assertEquals(11, decodeManifestOf(backend, pass).shards.size)

        // 会话 4：计满 3 次 → 放弃；已放弃视为已了结 → 同会话压实放行
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
        val manifest = decodeManifestOf(backend, pass)
        assertTrue("放弃后压实放行: ${manifest.shards}", manifest.shards.isEmpty())
        assertEquals(1, manifest.latestSnapshots.size)
        assertEquals(emptySet<String>(), readConsumedOf(db)) // 压实后本地进度重置
        assertEquals(manifest.latestSnapshots.toSet(), readSeenOf(db))
        // 坏片已随压实离开清单 → 收尾裁剪把放弃集合清空（日后重新登记会重新纳入拉取）
        assertEquals("离开清单后放弃集合裁剪", emptySet<String>(), readAbandonedOf(db))
    }

    // ---- 7 坏快照同理：3 次放弃后不再阻塞压实 ----

    @Test
    fun abandoned_snapshot_no_longer_blocks_compaction() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        seedTx(100, database = db)
        engine().sync()
        growShardCount(backend, pass, extra = 11) // 12 片
        val snapA = decodeManifestOf(backend, pass).latestSnapshots.single()
        corruptCloudFile(backend, pass, snapA)

        val dbB = newPeerDb()
        try {
            val engineB = engine(dbB, "dev-b")
            repeat(3) { assertEquals(SyncEngine.SyncResult.Success, engineB.sync()) }

            val manifest = decodeManifestOf(backend, pass)
            assertTrue("坏快照放弃后压实放行: ${manifest.shards}", manifest.shards.isEmpty())
            assertEquals(1, manifest.latestSnapshots.size)
            assertEquals("B 的 seen 重置为新快照", manifest.latestSnapshots.toSet(), readSeenOf(dbB))
            assertEquals("离开清单后放弃集合裁剪", emptySet<String>(), readAbandonedOf(dbB))
        } finally {
            dbB.close()
        }
    }

    // ---- 8 对账孤儿坏文件：3 次后放弃 → 对账义务解除、坏孤儿不进清单 ----

    @Test
    fun bad_orphan_abandoned_releases_reconcile_obligation() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        backend.createOverwritesExisting = true
        val seeded = seedTx(2_500, database = db)
        engine().sync() // A 建仓：shardA + snapA
        val shardA = decodeManifestOf(backend, pass).shards.single()
        corruptCloudFile(backend, pass, shardA) // B 对账时永远拉不下来的坏孤儿

        val dbB = newPeerDb()
        try {
            val accB = syncTestAccount("dev-b", 2L).also { dbB.accountDao().upsert(it) }
            dbB.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = accB.id, queuedAt = 2))
            // B 屏蔽首 GET 盲写清单（覆盖 A 的登记）→ 负对账义务；坏孤儿拉不下来 → 义务保留
            assertEquals(
                SyncEngine.SyncResult.Success,
                SyncEngine(dbB, { maskedFirstGet(backend) }, passStore, "dev-b", settings = dbB.settingDao()).sync(),
            )
            assertEquals("坏孤儿未能登记，义务保留", "true", dbB.settingDao().get(KEY_RECONCILE_PENDING))
            assertEquals(mapOf(shardA to 1), readUnreadableFailuresOf(dbB))

            val engineB = engine(dbB, "dev-b")
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync())
            assertEquals(mapOf(shardA to 2), readUnreadableFailuresOf(dbB))
            assertEquals("true", dbB.settingDao().get(KEY_RECONCILE_PENDING))

            // 第 3 次：放弃 → 坏孤儿不计入「未能登记的孤儿」→ 义务解除
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync())
            assertEquals("false", dbB.settingDao().get(KEY_RECONCILE_PENDING))
            assertEquals(setOf(shardA), readAbandonedOf(dbB))
            val manifest = decodeManifestOf(backend, pass)
            assertFalse("坏孤儿不登记进清单", manifest.shards.contains(shardA))
            assertTrue("B 自己的片在清单", manifest.shards.any { "-dev-b-" in it })

            // 第三台：A 的数据经 snapA（已被 B 重新登记）仍可达
            val dbC = newPeerDb()
            try {
                assertEquals(SyncEngine.SyncResult.Success, engine(dbC, "dev-c").sync())
                assertNotNull(dbC.transactionDao().getById(seeded.id))
                assertNotNull(dbC.accountDao().getById(accB.id))
            } finally {
                dbC.close()
            }
        } finally {
            dbB.close()
        }
    }

    // ---- 9 整片判定：可解密但缺必需字段的分片 → 整片不应用、计数；其余分片正常 ----

    @Test
    fun whole_file_verdict_rejects_shard_with_undecodable_entity() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val t1 = seedTx(1_100, now = 1L, database = db)
        engine().sync() // shard1 = 账户 + t1
        val shard1 = decodeManifestOf(backend, pass).shards.single()
        val t2 = seedTx(2_200, now = 2L, database = db)
        engine().sync() // shard2 = [t2]
        val shard2 = decodeManifestOf(backend, pass).shards.first { it != shard1 }

        // 改写 shard2：混入一个缺必需字段（name）的账户实体 + 原本完好的 t2——文件可解密、
        // JSON 合法，但整片按不可读处理（spec §4：任一实体无法解码即整片失败，不做部分应用）
        val ghost = syncTestAccount("dev-a", 3L) // 仅构造坏实体，不落库
        val brokenPayload = JsonObject(accountToJson(ghost).filterKeys { it != "name" })
        val tampered = decodeOpsOf(backend, pass, shard2)
            .copy(entities = listOf(OpEntity("account", ghost.id, brokenPayload)) + decodeOpsOf(backend, pass, shard2).entities)
        backend.put("$ROOT/$shard2", encryptForCloud(SyncJson.encodeToString(tampered), pass), null)

        val dbB = newPeerDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync())
            assertNotNull("其余分片数据到齐", dbB.transactionDao().getById(t1.id))
            assertNull("同片完好的实体也不应用（整片判定）", dbB.transactionDao().getById(t2.id))
            assertNull("缺字段的实体不落库", dbB.accountDao().getById(ghost.id))
            assertEquals(mapOf(shard2 to 1), readUnreadableFailuresOf(dbB))
            assertTrue("完好片正常记账", readConsumedOf(dbB).contains(shard1))
            assertFalse("坏片不记账", readConsumedOf(dbB).contains(shard2))
        } finally {
            dbB.close()
        }
    }

    // ---- 10 notice 生命周期：置位 / 离线不改写 / 离开清单清空 / resetState ----

    @Test
    fun notice_set_while_abandoned_file_in_manifest_and_clears_when_leaving() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 两片 ≤ KEEP_SHARDS：放弃后不会触发本机压实，坏片留在清单里——notice 持续可见的前提
        seedTx(100, database = db)
        engine().sync()
        seedTx(200, now = 2L, database = db)
        engine().sync()
        val bad = decodeManifestOf(backend, pass).shards[1]
        corruptCloudFile(backend, pass, bad)

        val dbB = newPeerDb()
        try {
            val engineB = engine(dbB, "dev-b")
            assertNull("初始无警告", engineB.syncState.value.notice)
            repeat(2) {
                assertEquals(SyncEngine.SyncResult.Success, engineB.sync())
                assertNull("未放弃前不置位", engineB.syncState.value.notice)
            }
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync()) // 第 3 次：放弃且仍在清单
            assertEquals("放弃且仍在清单 → 置位", SyncEngine.NOTICE_UNREADABLE, engineB.syncState.value.notice)

            // Failed / Offline 会话不改写警告
            backend.fault = Fault.Offline
            assertEquals(SyncEngine.SyncResult.Offline, engineB.sync())
            assertEquals("离线会话不改写", SyncEngine.NOTICE_UNREADABLE, engineB.syncState.value.notice)
            backend.fault = Fault.None

            // 文件离开清单（他机压实改写清单）→ 下个会话清空
            val compacted = decodeManifestOf(backend, pass).copy(shards = listOf(decodeManifestOf(backend, pass).shards[0]))
            backend.put(MANIFEST_PATH, encryptForCloud(SyncJson.encodeToString(compacted), pass), null)
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync())
            assertNull("文件离开清单 → 清空", engineB.syncState.value.notice)
            assertEquals("放弃集合随裁剪移除", emptySet<String>(), readAbandonedOf(dbB))

            // resetState 清除
            engineB.resetState()
            assertNull(engineB.syncState.value.notice)
        } finally {
            dbB.close()
        }
    }
}
