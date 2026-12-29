package org.zero.wumi.sync.engine

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.data.local.entity.AccountEntity
import org.zero.wumi.data.local.entity.AccountType
import org.zero.wumi.data.local.entity.OutboxEntity
import org.zero.wumi.data.local.entity.SettingEntity
import org.zero.wumi.data.local.entity.TransactionEntity
import org.zero.wumi.data.local.entity.TxType
import org.zero.wumi.sync.backend.FileWithEtag
import org.zero.wumi.sync.backend.InMemoryWebDav
import org.zero.wumi.sync.backend.PutResult
import org.zero.wumi.sync.backend.RemoteFile
import org.zero.wumi.sync.backend.SyncBackend
import org.zero.wumi.sync.crypto.CryptoEngine
import org.zero.wumi.sync.crypto.PassStore
import org.zero.wumi.sync.engine.SyncEngine.Companion.MANIFEST_PATH
import org.zero.wumi.sync.engine.SyncEngine.Companion.OPS_DIR
import org.zero.wumi.sync.engine.SyncEngine.Companion.ROOT
import org.zero.wumi.sync.engine.SyncEngine.Companion.SNAPSHOTS_DIR
import org.zero.wumi.time.NowProvider
import org.zero.wumi.util.uuid7

/**
 * SyncEngine 会话流测试（v0.4 manifest v2）：首初始化唯一名登记 / 双设备拉取记账 /
 * 并发首初始化（规范服务器与覆盖型服务器两类剧本 + 对账义务跨会话）/ 比对交换失败不丢数据 /
 * 压实（含前置门禁与无 ETag 服务器）/ 旧格式门禁 / 计数回退不撞名 / 恢复备份后进度归零重拉。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncEngineTest {
    private val backend = InMemoryWebDav()
    private val pass = "correct-horse-电池".toCharArray()
    private val passStore = FakePassStore(pass)
    private lateinit var db: WumiDatabase

    @Before
    fun setup() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = newDb()
    }

    @After
    fun teardown() {
        db.close()
    }

    // ---- 测试脚手架 ----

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

    private fun newDb(): WumiDatabase =
        Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), WumiDatabase::class.java)
            .allowMainThreadQueries()
            .build()

    /** 旧形态引擎（未装配 settings）：进度态驻内存，仅供无需断言持久进度的用例。 */
    private fun engine(database: WumiDatabase = db, dev: String = "dev-a", clock: () -> Long = { 1_000L }) =
        SyncEngine(database, { backend }, passStore, dev, clock)

    /** 生产形态引擎（装配 settings）：本机进度态四键持久化，供进度断言用例。 */
    private fun settingsEngine(database: WumiDatabase = db, dev: String = "dev-a", clock: () -> Long = { 1_000L }) =
        SyncEngine(database, { backend }, passStore, dev, clock, settings = database.settingDao())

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

    private suspend fun manifestBytes(): ByteArray = backend.get(MANIFEST_PATH)!!.bytes

    private suspend fun decodeManifest(): Manifest =
        SyncJson.decodeFromString<Manifest>(String(CryptoEngine.decrypt(manifestBytes(), pass), Charsets.UTF_8))

    private suspend fun decodeOpsAt(relative: String): OpBatch =
        SyncJson.decodeFromString<OpBatch>(String(CryptoEngine.decrypt(backend.get("$ROOT/$relative")!!.bytes, pass), Charsets.UTF_8))

    private fun encryptForCloud(json: String): ByteArray = CryptoEngine.encrypt(json.toByteArray(Charsets.UTF_8), pass)

    // ---- 本机进度态读取（settings 直读） ----

    private suspend fun readConsumedRaw(database: WumiDatabase = db): String? = database.settingDao().get(KEY_CONSUMED_SHARDS)

    private suspend fun readSeenRaw(database: WumiDatabase = db): String? = database.settingDao().get(KEY_SEEN_SNAPSHOTS)

    private fun decodePaths(raw: String?): Set<String> =
        raw?.let { runCatching { SyncJson.decodeFromString<List<String>>(it) }.getOrNull()?.toSet() } ?: emptySet()

    private suspend fun readConsumed(database: WumiDatabase = db): Set<String> = decodePaths(readConsumedRaw(database))

    private suspend fun readSeen(database: WumiDatabase = db): Set<String> = decodePaths(readSeenRaw(database))

    private suspend fun readPushSeq(database: WumiDatabase = db): String? = database.settingDao().get(KEY_PUSH_SEQ)

    private suspend fun readReconcile(database: WumiDatabase = db): String? = database.settingDao().get(KEY_RECONCILE_PENDING)

    // ---- 可组合的后端包装 ----

    /** manifest 的 If-Match CAS 写回前 [conflicts] 次直接返回 Conflict（不落盘）；create-only 与裸 PUT 透传。 */
    private class ManifestCasFlaker(private val inner: SyncBackend, private val conflicts: Int) : SyncBackend by inner {
        private var left = conflicts

        override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
            if (path == MANIFEST_PATH && ifMatch != null && ifMatch != SyncBackend.IF_NONE_MATCH_CREATE && left > 0) {
                left--
                return PutResult.Conflict
            }
            return inner.put(path, bytes, ifMatch)
        }
    }

    /** 模拟坚果云：PUT 成功不回 ETag（占位符 local-<时间戳>），GET 正常回真实 ETag。 */
    private class LocalEtagBackend(private val inner: SyncBackend) : SyncBackend by inner {
        override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult =
            when (val r = inner.put(path, bytes, ifMatch)) {
                is PutResult.Ok -> PutResult.Ok("local-${System.currentTimeMillis()}")
                is PutResult.Conflict -> r
            }
    }

    /** 屏蔽首次 manifest GET（制造并发首初始化窗口）。 */
    private fun maskedFirstGet(inner: SyncBackend): SyncBackend = object : SyncBackend by inner {
        private var masked = true

        override suspend fun get(path: String): FileWithEtag? {
            if (masked && path == MANIFEST_PATH) {
                masked = false
                return null
            }
            return inner.get(path)
        }
    }

    /**
     * 并发首初始化插入手法：B 屏蔽首次 manifest GET（看到空仓库），首次写操作（mkdir/put）钩子里
     * 同步跑完先到者的整个会话（[inject]）；可选叠加 manifest CAS 前 [casConflicts] 次强制 Conflict。
     */
    private class InterleavedBackend(
        private val inner: SyncBackend,
        private val inject: (suspend () -> Unit)?,
        private val casConflicts: Int = 0,
    ) : SyncBackend by inner {
        private var masked = true
        private var injected = inject == null
        private var conflictsLeft = casConflicts

        override suspend fun get(path: String): FileWithEtag? {
            if (masked && path == MANIFEST_PATH) {
                masked = false
                return null
            }
            return inner.get(path)
        }

        override suspend fun mkdir(path: String) {
            injectOnce()
            inner.mkdir(path)
        }

        override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
            if (path == MANIFEST_PATH && ifMatch != null && ifMatch != SyncBackend.IF_NONE_MATCH_CREATE && conflictsLeft > 0) {
                conflictsLeft--
                return PutResult.Conflict
            }
            injectOnce()
            return inner.put(path, bytes, ifMatch)
        }

        private suspend fun injectOnce() {
            if (!injected) {
                injected = true
                inject?.invoke()
            }
        }
    }

    /** 记录每次后端调用所在线程的后端包装（行为原样委托给内存实现）。 */
    private class ThreadRecordingBackend(private val inner: SyncBackend) : SyncBackend by inner {
        val threads = java.util.concurrent.CopyOnWriteArrayList<String>()
        private fun note() { threads += Thread.currentThread().name }

        override suspend fun get(path: String): FileWithEtag? { note(); return inner.get(path) }
        override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult { note(); return inner.put(path, bytes, ifMatch) }
        override suspend fun list(path: String): List<RemoteFile> { note(); return inner.list(path) }
        override suspend fun mkdir(path: String) { note(); inner.mkdir(path) }
    }

    // ---- ① 首同步：首初始化 + 本地数据上推 + 进度记账 ----

    @Test
    fun testConnection_succeeds_on_empty_backend() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // M-A：全新账号（云端无任何目录）list 返回空而非抛 → 首次「保存并测试连接」可达
        assertTrue(engine().testConnection())
    }

    @Test
    fun first_sync_registers_unique_shards_and_records_progress() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val seeded = seedTx(2500)

        assertEquals(SyncEngine.SyncResult.Success, settingsEngine().sync())

        val manifest = decodeManifest()
        // 片名全局唯一格式：ops/%04d-<dev8>-<rand16>.json.enc（随机后缀防计数回退撞名）；
        // 后缀为 64 位（16 位小写十六进制，A0 加固）——16 比特时断开重连后每片约 1/65536
        // 概率与自己旧的同号分片同名并覆盖它，正碰在「唯一性靠命名保证」的前提上
        val shardPattern = Regex("""^ops/\d{4}-dev-a-[0-9a-f]{16}\.json\.enc$""")
        assertTrue("shards must not be empty", manifest.shards.isNotEmpty())
        manifest.shards.forEach {
            assertTrue("shard name must be globally-unique form: $it", shardPattern.matches(it))
        }
        val snapPattern = Regex("""^snapshots/snap-\d+-dev-a-[0-9a-f]{16}\.json\.enc$""")
        assertEquals(1, manifest.latestSnapshots.size)
        assertTrue("snapshot name form: ${manifest.latestSnapshots.single()}", snapPattern.matches(manifest.latestSnapshots.single()))
        // 设备注册（加入时刻 = 注入 clock），outbox 清空
        assertEquals(1_000L, manifest.devices["dev-a"])
        assertTrue(db.outboxDao().pending().isEmpty())
        // 本机进度记账：已消费含全部已推片名、已见含快照路径
        assertEquals(manifest.shards.toSet(), readConsumed())
        assertEquals(manifest.latestSnapshots.toSet(), readSeen())
        // 上推内容正确（账户 + 交易都在片内）
        val entities = decodeOpsAt(manifest.shards.single()).entities.map { it.table to it.id }
        assertTrue("account must be pushed", "account" to seeded.accountId in entities)
        assertTrue("transaction must be pushed", "transaction" to seeded.id in entities)
        // 规范服务器上盲写=真创建，目录对账无孤儿 → 对账义务解除
        assertEquals("false", readReconcile())
    }

    // ---- ② 第二台设备：拉取并应用远端 ops + 已见集合记账 ----

    @Test
    fun second_device_pull_applies_remote_ops_and_records_seen_state() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val seeded = seedTx(2500)
        settingsEngine().sync()
        val manifestBefore = decodeManifest()

        // 设备 B：同一 backend、独立 in-memory 库、自己的 deviceId、生产形态（settings 装配）
        val dbB = newDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, settingsEngine(dbB, "dev-b").sync())
            val acc = dbB.accountDao().getById(seeded.accountId)
            assertNotNull("B must pull A's account", acc)
            assertEquals("现金", acc!!.name)
            assertEquals(2500L, dbB.transactionDao().getById(seeded.id)!!.amountMinor)
            // B 的已消费覆盖 A 的片名；已见覆盖 A 的快照路径，另含自己广播的快照（未注册即
            // 广播——B 首次接入不在 devices 里，finalize 把广播快照一并记账）
            assertEquals(manifestBefore.shards.toSet(), readConsumed(dbB))
            assertTrue("B 的已见须覆盖 A 的快照: ${readSeen(dbB)}", readSeen(dbB).containsAll(manifestBefore.latestSnapshots))
            assertTrue(readSeen(dbB).any { "-dev-b-" in it })
        } finally {
            dbB.close()
        }
    }

    // ---- ③ 并发首初始化 ----

    @Test
    fun concurrent_first_init_spec_server_appends_via_normal_path_without_listing() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val seeded = seedTx(2500)
        settingsEngine().sync()

        // 3a + 3e：规范服务器（create-only 遇已存在得 Conflict）。B 处于并发首初始化窗口
        //（首次 manifest GET 恰逢 404），后续走真实 backend——B 落回常规路径追加登记，
        // A 的设备注册与数据不受任何破坏；且「盲写未落地」的会话不列目录（不触发对账）
        var masked = true
        var lists = 0
        val racing = object : SyncBackend by backend {
            override suspend fun get(path: String): FileWithEtag? {
                if (masked && path == MANIFEST_PATH) {
                    masked = false
                    return null
                }
                return backend.get(path)
            }

            override suspend fun list(path: String): List<RemoteFile> {
                lists++
                return backend.list(path)
            }
        }
        val dbB = newDb()
        try {
            val accB = account("dev-b", 2L).also { dbB.accountDao().upsert(it) }
            dbB.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = accB.id, queuedAt = 2))
            val engineB = SyncEngine(dbB, { racing }, passStore, "dev-b", settings = dbB.settingDao())
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync())

            assertEquals("盲写未落地（Conflict）不得列目录对账", 0, lists)
            assertEquals("false", readReconcile(dbB))

            val manifest = decodeManifest()
            assertTrue("A's registration must survive", "dev-a" in manifest.devices)
            assertTrue("B must register via normal path", "dev-b" in manifest.devices)
            assertTrue(manifest.shards.any { "-dev-a-" in it })
            assertTrue(manifest.shards.any { "-dev-b-" in it })
            assertEquals(2, manifest.latestSnapshots.size)
            // 双方数据互见、双方 outbox 清空
            assertNotNull("B 拿到 A 的数据", dbB.accountDao().getById(seeded.accountId))
            assertTrue(dbB.outboxDao().pending().isEmpty())
            assertTrue(db.outboxDao().pending().isEmpty())
            assertThirdDeviceSeesBoth(seeded.id)
        } finally {
            dbB.close()
        }
    }

    @Test
    fun concurrent_first_init_overwrite_server_later_writer_lands_first() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 3b：覆盖型服务器（坚果云行为）。A 首初始化盲写清单后、回读前，B 的整个会话插入并
        // 覆盖 A 的清单 → A 回读到 B 的清单 → 追加登记自己（回读只能发现更早的覆盖，
        // 这里 B 比 A 晚落地，A 读到的恰是 B 的清单）
        backend.createOverwritesExisting = true
        val seeded = seedTx(2500)

        val dbB = newDb()
        try {
            val accB = account("dev-b", 2L).also { dbB.accountDao().upsert(it) }
            dbB.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = accB.id, queuedAt = 2))
            val engineB = SyncEngine(dbB, { maskedFirstGet(backend) }, passStore, "dev-b", settings = dbB.settingDao())

            var bInjected = false
            val racingA = object : SyncBackend by backend {
                override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
                    val result = backend.put(path, bytes, ifMatch)
                    if (!bInjected && path == MANIFEST_PATH && ifMatch == SyncBackend.IF_NONE_MATCH_CREATE) {
                        bInjected = true
                        assertEquals(SyncEngine.SyncResult.Success, engineB.sync()) // B 整会话在 A 的盲写后同步跑完
                    }
                    return result
                }
            }
            val engineA = SyncEngine(db, { racingA }, passStore, "dev-a", settings = db.settingDao())
            assertEquals(SyncEngine.SyncResult.Success, engineA.sync())

            val manifest = decodeManifest()
            assertTrue("dev-a" in manifest.devices)
            assertTrue("dev-b" in manifest.devices)
            assertEquals("两台的分片都在清单", 2, manifest.shards.size)
            assertEquals("两台的快照都在清单", 2, manifest.latestSnapshots.size)
            // 双向数据互见 + 双方 outbox 清空 + 义务均解除
            assertNotNull("B 拿到 A 的数据", dbB.accountDao().getById(seeded.accountId))
            assertNotNull("A 拿到 B 的数据", db.accountDao().getById(accB.id))
            assertTrue(dbB.outboxDao().pending().isEmpty())
            assertTrue(db.outboxDao().pending().isEmpty())
            assertEquals("false", readReconcile())
            assertEquals("false", readReconcile(dbB))
            assertThirdDeviceSeesBoth(seeded.id)
        } finally {
            dbB.close()
        }
    }

    @Test
    fun concurrent_first_init_overwrite_server_reconciles_after_earlier_writer_finished() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 3c（原规格漏洞的 interleaving，最重要）：A、B 的首 GET 都为空 → A 整个会话跑完
        //（已回读确认、outbox 已删、义务已清）→ B 才上传并盲写覆盖 → B 收尾目录对账，
        // 把被自己抹掉的 A 的登记重新登记回去
        backend.createOverwritesExisting = true
        val seeded = seedTx(2500)
        val engineA = settingsEngine()

        val dbB = newDb()
        try {
            val accB = account("dev-b", 2L).also { dbB.accountDao().upsert(it) }
            dbB.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = accB.id, queuedAt = 2))
            val racingB = InterleavedBackend(backend, inject = { assertEquals(SyncEngine.SyncResult.Success, engineA.sync()) })
            val engineB = SyncEngine(dbB, { racingB }, passStore, "dev-b", settings = dbB.settingDao())
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync())

            // B 通过对账拿到 A 的数据；A 的登记被 B 的盲写抹掉后由 B 重新登记（清单同时含两台文件）
            assertNotNull("B 经对账拿到 A 的数据", dbB.accountDao().getById(seeded.accountId))
            var manifest = decodeManifest()
            assertTrue(manifest.shards.any { "-dev-a-" in it })
            assertTrue(manifest.shards.any { "-dev-b-" in it })
            assertEquals(2, manifest.latestSnapshots.size)
            // A 的设备注册随清单被覆盖而丢失（片名里只有 dev8，恢复不了完整 id）——A 再同步一次补登记
            assertFalse("A 的注册被盲写抹掉（需再同步补登记）", "dev-a" in manifest.devices)
            assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
            manifest = decodeManifest()
            assertTrue("dev-a" in manifest.devices)
            assertTrue("dev-b" in manifest.devices)
            assertNotNull("A 再同步后拿到 B 的数据", db.accountDao().getById(accB.id))
            // 双方 outbox 均清空（A 首会话已清，B 经登记收尾清）+ 义务解除
            assertTrue(db.outboxDao().pending().isEmpty())
            assertTrue(dbB.outboxDao().pending().isEmpty())
            assertEquals("false", readReconcile())
            assertEquals("false", readReconcile(dbB))
            assertThirdDeviceSeesBoth(seeded.id)
        } finally {
            dbB.close()
        }
    }

    @Test
    fun reconcile_obligation_survives_conflict_exhaustion_and_completes_next_session() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 3d：3c 场景中 B 收尾的 If-Match 写回连续冲突到会话 Failed → 义务保持、outbox 完整；
        // 下一次会话（不再注入冲突）完成对账登记并清标志
        backend.createOverwritesExisting = true
        val seeded = seedTx(2500)
        val engineA = settingsEngine()

        val dbB = newDb()
        try {
            val accB = account("dev-b", 2L).also { dbB.accountDao().upsert(it) }
            dbB.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = accB.id, queuedAt = 2))
            // 轮次 1=首初始化（create-only 不受影响），轮次 2、3 的 CAS 两次 Conflict → Failed
            val racingB = InterleavedBackend(backend, inject = { assertEquals(SyncEngine.SyncResult.Success, engineA.sync()) }, casConflicts = 2)
            val engineB = SyncEngine(dbB, { racingB }, passStore, "dev-b", settings = dbB.settingDao())
            assertEquals(SyncEngine.SyncResult.Failed("云端冲突重试超过 3 轮"), engineB.sync())

            assertEquals("义务跨会话保留", "true", readReconcile(dbB))
            assertTrue("outbox must survive", dbB.outboxDao().pending().isNotEmpty())
            assertNotNull("数据面拉取在 CAS 之前完成", dbB.accountDao().getById(seeded.accountId))

            // 下一次会话：完成登记对账并清标志
            val engineB2 = SyncEngine(dbB, { backend }, passStore, "dev-b", settings = dbB.settingDao())
            assertEquals(SyncEngine.SyncResult.Success, engineB2.sync())
            assertEquals("false", readReconcile(dbB))
            assertTrue(dbB.outboxDao().pending().isEmpty())
            val manifest = decodeManifest()
            assertTrue("A 的分片经对账回到清单", manifest.shards.any { "-dev-a-" in it })
            assertTrue(manifest.shards.any { "-dev-b-" in it })
            assertTrue(manifest.latestSnapshots.any { "-dev-a-" in it })
        } finally {
            dbB.close()
        }
    }

    /** 第三台全新设备同步后能看到两台数据（3a–3c 共用断言）。 */
    private suspend fun assertThirdDeviceSeesBoth(seededTxId: String) {
        val dbC = newDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, engine(dbC, "dev-c").sync())
            assertNotNull("C 看到 A 的数据", dbC.transactionDao().getById(seededTxId))
            assertEquals(2, dbC.accountDao().allForBackup().size)
        } finally {
            dbC.close()
        }
    }

    // ---- ③b 未注册即广播（spec §1.5 规则 4：被抹除方自愈，去单点） ----

    /** 解密云端密文文件的明文（断言快照内容用——Snapshot 为引擎文件私有，按 JSON 文本检查）。 */
    private suspend fun decryptToPlain(dav: SyncBackend, relative: String): String =
        String(CryptoEngine.decrypt(dav.get("$ROOT/$relative")!!.bytes, pass), Charsets.UTF_8)

    /** 指定后端上的清单解码（清空重建用例的仓库是局部新实例，不走类字段 backend）。 */
    private suspend fun decodeManifestOf(dav: SyncBackend): Manifest =
        SyncJson.decodeFromString<Manifest>(String(CryptoEngine.decrypt(dav.get(MANIFEST_PATH)!!.bytes, pass), Charsets.UTF_8))

    @Test
    fun wiped_repo_rebuilt_by_reregistering_broadcast() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // FIX-2 (a) 清空重建：云端目录被清空重建后，后接入设备读到清单走常规路径、outbox 已空
        // 无物可推——「未注册即广播」把它的独有数据经全量快照重新推回同步线
        var cloud = InMemoryWebDav()
        val dbA = newDb()
        val dbB = newDb()
        try {
            val engineA = SyncEngine(dbA, { cloud }, passStore, "dev-a", clock = { 1_000L }, settings = dbA.settingDao())
            val engineB = SyncEngine(dbB, { cloud }, passStore, "dev-b", clock = { 2_000L }, settings = dbB.settingDao())
            seedTx(100, "dev-a", database = dbA)
            seedTx(200, "dev-b", now = 2L, database = dbB)
            assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync())
            val bOnly = seedTx(300, "dev-b", now = 3L, database = dbB)
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync()) // B 的独有记录只进过旧仓库

            cloud = InMemoryWebDav() // 云端目录被清空重建（本地库与 settings 原样保留）

            assertEquals(SyncEngine.SyncResult.Success, engineA.sync()) // A 首初始化新仓库
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync()) // B 常规路径：未注册 → 广播

            val manifest = decodeManifestOf(cloud)
            val bSnap = manifest.latestSnapshots.first { "-dev-b-" in it }
            assertTrue("B 的广播快照含 B 独有记录", bOnly.id in decryptToPlain(cloud, bSnap))

            assertEquals(SyncEngine.SyncResult.Success, engineA.sync()) // A 再同步
            assertNotNull("A 拿到 B 的独有记录", dbA.transactionDao().getById(bOnly.id))

            val dbC = newDb()
            try {
                assertEquals(
                    SyncEngine.SyncResult.Success,
                    SyncEngine(dbC, { cloud }, passStore, "dev-c").sync(),
                )
                assertEquals("三台数据齐全", 3, dbC.transactionDao().allForBackup().size)
            } finally {
                dbC.close()
            }
        } finally {
            dbA.close()
            dbB.close()
        }
    }

    @Test
    fun unregistered_device_rebroadcasts_when_reconciler_is_gone() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // FIX-2 (b) 义务无人履行时的自愈：对账义务只挂在盲写者 B 一台，B 收尾冲突耗尽后不再
        // 同步（退网/卸载）——被抹掉登记的 A 自行同步一次即广播快照、重新登记，恢复全量可见
        backend.createOverwritesExisting = true
        val seeded = seedTx(2500)
        val engineA = settingsEngine()

        val dbB = newDb()
        try {
            val accB = account("dev-b", 2L).also { dbB.accountDao().upsert(it) }
            dbB.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = accB.id, queuedAt = 2))
            val racingB = InterleavedBackend(backend, inject = { assertEquals(SyncEngine.SyncResult.Success, engineA.sync()) }, casConflicts = 2)
            val engineB = SyncEngine(dbB, { racingB }, passStore, "dev-b", settings = dbB.settingDao())
            assertEquals(SyncEngine.SyncResult.Failed("云端冲突重试超过 3 轮"), engineB.sync())
            assertEquals("B 负义务但此后不再同步", "true", readReconcile(dbB))

            assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
            val manifest = decodeManifest()
            assertTrue("A 被重新登记", "dev-a" in manifest.devices)
            val aSnap = manifest.latestSnapshots.first { "-dev-a-" in it }
            assertTrue("A 的广播快照含 A 的记录", seeded.id in decryptToPlain(backend, aSnap))

            val dbC = newDb()
            try {
                assertEquals(SyncEngine.SyncResult.Success, engine(dbC, "dev-c").sync())
                assertNotNull("C 看到 A 的记录", dbC.transactionDao().getById(seeded.id))
                assertNotNull("C 看到 B 的记录", dbC.accountDao().getById(accB.id))
            } finally {
                dbC.close()
            }
        } finally {
            dbB.close()
        }
    }

    @Test
    fun registered_device_incremental_session_uploads_no_snapshot() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // FIX-2 (c)：已注册设备的常规增量会话不产生任何快照上传（每设备每仓库至多一次广播）
        val engineA = settingsEngine()
        seedTx(100)
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync()) // 注册
        var snapPuts = 0
        val counting = object : SyncBackend by backend {
            override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
                if (path.startsWith("$ROOT/snapshots/")) snapPuts++
                return backend.put(path, bytes, ifMatch)
            }
        }

        seedTx(200, now = 2L)
        assertEquals(
            SyncEngine.SyncResult.Success,
            SyncEngine(db, { counting }, passStore, "dev-a", settings = db.settingDao()).sync(),
        )

        assertEquals("已注册设备的增量会话不上传快照", 0, snapPuts)
    }

    @Test
    fun broadcast_retried_after_failed_session_leaves_harmless_orphan() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // FIX-2 (d)：广播后会话失败（CAS 耗尽）→ 下次会话再次广播并登记成功；多出的孤儿快照
        // 不在清单即不会被拉取，无害
        val seeded = seedTx(2500)
        assertEquals(SyncEngine.SyncResult.Success, settingsEngine().sync()) // A 建仓库并注册

        val dbB = newDb()
        try {
            val accB = account("dev-b", 2L).also { dbB.accountDao().upsert(it) }
            dbB.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = accB.id, queuedAt = 2))
            val flaky = ManifestCasFlaker(backend, conflicts = 99)
            val engineB = SyncEngine(dbB, { flaky }, passStore, "dev-b", settings = dbB.settingDao())
            assertEquals(SyncEngine.SyncResult.Failed("云端冲突重试超过 3 轮"), engineB.sync())
            assertEquals("广播已发生（孤儿快照在云端）", 1, backend.list(SNAPSHOTS_DIR).count { "-dev-b-" in it.path })
            assertFalse("登记未成功", "dev-b" in decodeManifest().devices)

            assertEquals(
                SyncEngine.SyncResult.Success,
                SyncEngine(dbB, { backend }, passStore, "dev-b", settings = dbB.settingDao()).sync(),
            )
            val manifest = decodeManifest()
            assertTrue("再次广播并登记成功", "dev-b" in manifest.devices)
            assertTrue(manifest.latestSnapshots.any { "-dev-b-" in it })
            assertEquals("孤儿快照无害（仍在云端、不在清单）", 2, backend.list(SNAPSHOTS_DIR).count { "-dev-b-" in it.path })
            assertTrue(dbB.outboxDao().pending().isEmpty())
        } finally {
            dbB.close()
        }
    }

    // ---- ④ 比对交换失败不丢数据 ----

    @Test
    fun cas_conflict_replays_next_round_without_duplicating_shards() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val seeded = seedTx(2500)
        settingsEngine().sync()
        val shardsBefore = backend.list(OPS_DIR).size

        val dbB = newDb()
        try {
            val accB = account("dev-b", 2L).also { dbB.accountDao().upsert(it) }
            dbB.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = accB.id, queuedAt = 2))
            // B 首次 CAS 登记被拒一次：下一轮重读清单后追加登记（packedSeqs 保证不重传分片）
            val flaky = ManifestCasFlaker(backend, conflicts = 1)
            val engineB = SyncEngine(dbB, { flaky }, passStore, "dev-b", settings = dbB.settingDao())
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync())

            val manifest = decodeManifest()
            assertTrue("清单含 B 的片", manifest.shards.any { "-dev-b-" in it })
            assertTrue("outbox 清空", dbB.outboxDao().pending().isEmpty())
            assertEquals("不产生重复分片", shardsBefore + 1, backend.list(OPS_DIR).size)
        } finally {
            dbB.close()
        }
    }

    @Test
    fun cas_conflict_exhaustion_preserves_outbox() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val seeded = seedTx(2500)
        settingsEngine().sync()

        val dbB = newDb()
        try {
            val accB = account("dev-b", 2L).also { dbB.accountDao().upsert(it) }
            dbB.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = accB.id, queuedAt = 2))
            // 三轮 CAS 全部被拒 → Failed；outbox 完整保留（删除只发生在登记成功之后），
            // 分片只上传过一次（不重传）
            val flaky = ManifestCasFlaker(backend, conflicts = 99)
            val engineB = SyncEngine(dbB, { flaky }, passStore, "dev-b", settings = dbB.settingDao())
            assertEquals(SyncEngine.SyncResult.Failed("云端冲突重试超过 3 轮"), engineB.sync())

            assertTrue("outbox 完整保留", dbB.outboxDao().pending().isNotEmpty())
            assertEquals("分片只上传一次", 2, backend.list(OPS_DIR).size)
            assertFalse("登记未成功，清单不含 B 的片", decodeManifest().shards.any { "-dev-b-" in it })
        } finally {
            dbB.close()
        }
    }

    // ---- ⑤ 压实 ----

    /**
     * 压实前置布置（降低测试负载，替代 12 次真实写+同步）：真实首同步（1 片）后，
     * 直接上传 [extra] 个可解密的空批次分片并改写清单列为现存——仓库达到 1+extra 片，
     * 与多会话累积在引擎视角（清单计数、拉取、消费）完全等价。
     */
    private suspend fun growShardCount(extra: Int) {
        val current = decodeManifest()
        val fillers = (1..extra).map { "ops/9${it.toString().padStart(3, '0')}-filler0-aaaa.json.enc" }
        fillers.forEach { name ->
            backend.put("$ROOT/$name", encryptForCloud(SyncJson.encodeToString(OpBatch(0, "filler", emptyList()))), null)
        }
        backend.put(MANIFEST_PATH, encryptForCloud(SyncJson.encodeToString(current.copy(shards = current.shards + fillers))), null)
    }

    @Test
    fun compaction_swaps_manifest_to_single_snapshot() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        var now = 1_000L
        val engineA = SyncEngine(db, { backend }, passStore, "dev-a", clock = { now }, settings = db.settingDao())
        seedTx(100, now = now)
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
        seedTx(200, now = ++now)
        growShardCount(extra = 10) // 清单 11 片 > KEEP_SHARDS=10
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync()) // 登记第 12 片 → 触发压实

        val manifest = decodeManifest()
        assertTrue("压实后清单分片清空: ${manifest.shards}", manifest.shards.isEmpty())
        assertEquals(1, manifest.latestSnapshots.size)
        // 本地消费进度随压实重置（新快照即本机全量，无需再拉）
        assertEquals(emptySet<String>(), readConsumed())
        assertEquals(manifest.latestSnapshots.toSet(), readSeen())
        // 云端旧分片不删除（不在清单里即不会被拉取，清理留待 v1.0 delete 原语）
        assertEquals("1 真实 + 10 filler + 1 新 = 12 个文件仍在", 12, backend.list(OPS_DIR).size)

        // 另一台设备同步后数据完整（从新快照拿全量）
        val dbC = newDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, engine(dbC, "dev-c").sync())
            assertEquals(2, dbC.transactionDao().allForBackup().size)
        } finally {
            dbC.close()
        }
    }

    @Test
    fun compaction_works_when_server_returns_no_etag_on_put() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 5c：坚果云实测 PUT 不回 ETag（占位符 local-<ts>）——压实不得沿用主流程写回的 etag，
        // 必须自己 GET 取真实 etag，否则每轮 412、压实从未生效（v0.3 真机实证）
        var now = 1_000L
        val noEtag = LocalEtagBackend(backend)
        val engineA = SyncEngine(db, { noEtag }, passStore, "dev-a", clock = { now }, settings = db.settingDao())
        seedTx(100, now = now)
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
        seedTx(200, now = ++now)
        growShardCount(extra = 10)
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())

        val manifest = decodeManifest()
        assertTrue("无 ETag 服务器上压实仍成功: ${manifest.shards}", manifest.shards.isEmpty())
        assertEquals(1, manifest.latestSnapshots.size)
        assertEquals(emptySet<String>(), readConsumed())
        assertEquals(manifest.latestSnapshots.toSet(), readSeen())

        val dbC = newDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, engine(dbC, "dev-c").sync())
            assertEquals(2, dbC.transactionDao().allForBackup().size)
        } finally {
            dbC.close()
        }
    }

    @Test
    fun compaction_skipped_when_a_listed_shard_is_corrupt() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 5b：清单超阈值但其中 1 片字节损坏（本机拿不到）→ 不压实——清空清单会让那片的
        // 数据从同步线上消失；会话仍 Success（损坏片跳过）
        val engineA = SyncEngine(db, { backend }, passStore, "dev-a", clock = { 1_000L }, settings = db.settingDao())
        seedTx(100)
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
        growShardCount(extra = 10) // 11 片超阈值
        val corruptRelative = decodeManifest().shards.last()
        val broken = backend.get("$ROOT/$corruptRelative")!!.bytes.copyOf()
        broken[broken.size - 1] = (broken[broken.size - 1].toInt() xor 0x01).toByte()
        backend.put("$ROOT/$corruptRelative", broken, null)

        val shardsBefore = decodeManifest().shards
        val snapsBefore = backend.list(SNAPSHOTS_DIR).size
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())

        assertEquals("清单分片不变（不压实）", shardsBefore, decodeManifest().shards)
        assertEquals("无新快照上传", snapsBefore, backend.list(SNAPSHOTS_DIR).size)
        assertFalse("损坏片未进已见集合（下次同步重试）", readConsumed().contains(corruptRelative))
    }

    /**
     * 「清单快照未应用」布置（FIX-1）：A 首同步后真实压实一次——清单只剩 1 张快照 K
     * （含 account 与基底交易，**仅存于快照、不在任何分片**）；再补 11 个可解密 filler 分片
     * 超过阈值，并把 dev-c 预注册进 devices（隔离「未注册即广播」对快照计数的干扰）。
     * 此后 dev-c（全新库、settings 装配、未见过 K）同步。
     */
    private suspend fun prepareUnappliedSnapshotRepo(corruptSnapshot: Boolean) {
        val engineA = SyncEngine(db, { backend }, passStore, "dev-a", clock = { 1_000L }, settings = db.settingDao())
        seedTx(100)
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
        growShardCount(extra = 10)
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync()) // 真实压实：shards=[]、snaps=[K]
        if (corruptSnapshot) {
            val snap = decodeManifest().latestSnapshots.single()
            val broken = backend.get("$ROOT/$snap")!!.bytes.copyOf()
            broken[broken.size - 1] = (broken[broken.size - 1].toInt() xor 0x01).toByte()
            backend.put("$ROOT/$snap", broken, null)
        }
        growShardCount(extra = 11) // 清单 11 片 > KEEP_SHARDS=10，全部可解密
        // 预注册 dev-c（改写清单，与 growShardCount 同手法）：本用例只考察压实前置
        val m = decodeManifest().copy(devices = mapOf("dev-a" to 1_000L, "dev-c" to 1_000L))
        backend.put(MANIFEST_PATH, encryptForCloud(SyncJson.encodeToString(m)), null)
    }

    @Test
    fun compaction_skipped_when_a_listed_snapshot_is_corrupt() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // FIX-1 变体 A：清单快照密文尾字节翻转（解密失败）→ 分片全部消费也不得压实——
        // 压实会把快照移出清单，快照独有的基底数据对新设备永久不可见
        prepareUnappliedSnapshotRepo(corruptSnapshot = true)
        val manifestBefore = backend.get(MANIFEST_PATH)!!.bytes.copyOf()
        val snapsBefore = backend.list(SNAPSHOTS_DIR).size

        val dbC = newDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, settingsEngine(dbC, "dev-c").sync())

            assertArrayEquals("清单字节不变（分片与快照仍全部在列）", manifestBefore, backend.get(MANIFEST_PATH)!!.bytes)
            assertEquals("无新快照上传", snapsBefore, backend.list(SNAPSHOTS_DIR).size)
            assertTrue("坏快照未进已见集合（下次同步重试）", readSeen(dbC).isEmpty())
        } finally {
            dbC.close()
        }
    }

    @Test
    fun compaction_skipped_when_a_listed_snapshot_is_missing() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // FIX-1 变体 B：清单快照文件缺失（GET 返回 null）→ 同变体 A，不得压实
        prepareUnappliedSnapshotRepo(corruptSnapshot = false)
        val snap = decodeManifest().latestSnapshots.single()
        val masked = object : SyncBackend by backend {
            override suspend fun get(path: String): FileWithEtag? =
                if (path == "$ROOT/$snap") null else backend.get(path)
        }
        val manifestBefore = backend.get(MANIFEST_PATH)!!.bytes.copyOf()
        val snapsBefore = backend.list(SNAPSHOTS_DIR).size

        val dbC = newDb()
        try {
            assertEquals(
                SyncEngine.SyncResult.Success,
                SyncEngine(dbC, { masked }, passStore, "dev-c", settings = dbC.settingDao()).sync(),
            )

            assertArrayEquals("清单字节不变", manifestBefore, backend.get(MANIFEST_PATH)!!.bytes)
            assertEquals("无新快照上传", snapsBefore, backend.list(SNAPSHOTS_DIR).size)
            assertTrue(readSeen(dbC).isEmpty())
        } finally {
            dbC.close()
        }
    }

    @Test
    fun compaction_proceeds_when_listed_snapshot_is_intact() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 对照：快照完好时同一布置会压实（证明变体 A/B 的「不压实」确由快照前置拦截）
        prepareUnappliedSnapshotRepo(corruptSnapshot = false)

        val dbC = newDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, settingsEngine(dbC, "dev-c").sync())

            val manifest = decodeManifest()
            assertTrue("快照完好 → 压实发生: ${manifest.shards}", manifest.shards.isEmpty())
            assertEquals(1, manifest.latestSnapshots.size)
            assertEquals("C 经快照拿到基底数据", 1, dbC.transactionDao().allForBackup().size)
        } finally {
            dbC.close()
        }
    }

    @Test
    fun compaction_rechecks_repo_version_after_manifest_reread() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // Task 9 B7：会话入口门禁与压实重读之间有一个极窄窗口——他机恰在此间以更高版本格式
        // 改写仓库。压实重读后必须再过一次 repoVersion != REPO_VERSION 门禁，否则旧版本会把
        // 自己读不懂的 v3 清单解码成 v2 形态、压实写回（降级覆盖）
        val engineA = SyncEngine(db, { backend }, passStore, "dev-a", clock = { 1_000L }, settings = db.settingDao())
        seedTx(100)
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
        growShardCount(extra = 10) // 清单 11 片 > KEEP_SHARDS=10

        // 压实重读（目标会话第 2 次 manifest GET）返回 repoVersion=3 的字节（etag 保持真实值，
        // 使「无门禁时的 CAS 写回必然落地」——否则测不出降级覆盖）
        var manifestGets = 0
        val v3OnReread = object : SyncBackend by backend {
            override suspend fun get(path: String): FileWithEtag? {
                val real = backend.get(path)
                if (path == MANIFEST_PATH) {
                    manifestGets++
                    if (manifestGets == 2 && real != null) {
                        val v3 = decodeManifest().copy(repoVersion = 3)
                        return FileWithEtag(encryptForCloud(SyncJson.encodeToString(v3)), real.etag)
                    }
                }
                return real
            }
        }
        val snapsBefore = backend.list(SNAPSHOTS_DIR).size

        seedTx(200, now = 2L) // 本会话有增量（登记第 12 片，finalize 后进入压实周期）
        assertEquals(
            SyncEngine.SyncResult.Success,
            SyncEngine(db, { v3OnReread }, passStore, "dev-a", settings = db.settingDao()).sync(),
        )

        assertEquals("压实重读确实发生", 2, manifestGets)
        // 门禁生效：清单只多出本会话登记的第 12 片（未被压实的 v2 降级形态覆盖），无压实快照
        assertEquals("清单仍 12 片在列（未压实）", 12, decodeManifest().shards.size)
        assertEquals("无新快照上传", snapsBefore, backend.list(SNAPSHOTS_DIR).size)
    }

    // ---- ⑥ 格式门禁 ----

    @Test
    fun legacy_repo_version_is_rejected_without_touching_anything() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val legacyJson = """
            {"repoVersion":1,"devices":{"old-dev":5},"opsCursor":5,
             "latestSnapshot":"snapshots/snap-1.json.enc","passCheck":"whatever"}
        """.trimIndent()
        backend.put(MANIFEST_PATH, encryptForCloud(legacyJson), null)
        val seeded = seedTx(2500)
        val manifestBefore = backend.get(MANIFEST_PATH)!!.bytes.copyOf()
        val txCount = db.transactionDao().allForBackup().size
        val outboxCount = db.outboxDao().pending().size

        val result = settingsEngine().sync()

        assertEquals(SyncEngine.SyncResult.Failed("仓库格式过旧，请清空云端同步目录后重新同步"), result)
        assertEquals("本地数据未被改动", txCount, db.transactionDao().allForBackup().size)
        assertEquals("outbox 未被改动", outboxCount, db.outboxDao().pending().size)
        assertArrayEquals("云端清单字节不变", manifestBefore, backend.get(MANIFEST_PATH)!!.bytes)
    }

    @Test
    fun newer_repo_version_is_rejected_without_touching_anything() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 门禁双向（spec §1.3）：更高版本仓库同样拒绝——旧版本 App 继续读写会把它不认识的
        // 表 / 字段以降级形态（丢弃）固化进快照与清单，压实后那部分数据对所有新设备永久
        // 不可见。本地预置待推 outbox 行，更能说明「不上传」
        val newerJson = """
            {"repoVersion":3,"shards":[],"latestSnapshots":[],"devices":{"future-dev":5},"passCheck":"whatever"}
        """.trimIndent()
        backend.put(MANIFEST_PATH, encryptForCloud(newerJson), null)
        val seeded = seedTx(2500)
        val manifestBefore = backend.get(MANIFEST_PATH)!!.bytes.copyOf()
        val opsBefore = backend.list(OPS_DIR).size
        val snapsBefore = backend.list(SNAPSHOTS_DIR).size
        val txCount = db.transactionDao().allForBackup().size
        val outboxIds = db.outboxDao().pending().map { it.seq }

        val result = settingsEngine().sync()

        assertEquals(SyncEngine.SyncResult.Failed("仓库格式较新，请先将本应用升级到最新版本"), result)
        assertEquals("本地数据未被改动", txCount, db.transactionDao().allForBackup().size)
        assertEquals("outbox 未被改动（不上传）", outboxIds, db.outboxDao().pending().map { it.seq })
        assertArrayEquals("云端清单字节不变", manifestBefore, backend.get(MANIFEST_PATH)!!.bytes)
        assertEquals("云端没有新增分片", opsBefore, backend.list(OPS_DIR).size)
        assertEquals("云端没有新增快照", snapsBefore, backend.list(SNAPSHOTS_DIR).size)
    }

    // ---- ⑦ 计数回退不撞名 ----

    @Test
    fun random_suffix_is_16_lowercase_hex_and_names_embed_it() {
        // A0 命名加固：随机后缀 64 位（16 位小写十六进制）。后缀是计数回退时唯一性的最后
        // 兜底，长度不是装饰——16 比特时「断开重连后计数从头开始」每片约 1/65536 概率与
        // 自己旧的同号分片同名并覆盖它（裸 PUT 无哨兵可挡），正碰在「唯一性靠命名保证」上
        repeat(8) {
            val suffix = SyncEngine.randomSuffix16()
            assertEquals(16, suffix.length)
            assertTrue(Regex("""^[0-9a-f]{16}$""").matches(suffix))
        }
        assertTrue(
            SyncEngine.shardRelativePath(7, "dev2468a", "0123456789abcdef").endsWith("-0123456789abcdef.json.enc"),
        )
        assertTrue(
            SyncEngine.snapshotRelativePath(1L, "dev2468a", "fedcba9876543210").endsWith("-fedcba9876543210.json.enc"),
        )
    }

    @Test
    fun push_seq_rollback_does_not_collide_with_existing_names() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val engineA = settingsEngine()
        seedTx(100)
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
        val firstShards = decodeManifest().shards.toSet()
        assertEquals("1", readPushSeq())

        // 模拟恢复旧备份导致计数回退：新片名必须与清单里已有片名全部不同（随机后缀兜底）
        db.settingDao().put(SettingEntity(KEY_PUSH_SEQ, "0"))
        seedTx(200)
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())

        val shards = decodeManifest().shards
        assertEquals("清单内无重名", shards.size, shards.toSet().size)
        val newOnes = shards.filter { it !in firstShards }
        assertEquals("恰好一片新片且与旧片不撞名", 1, newOnes.size)
    }

    // ---- ⑧ 恢复备份后进度归零、重拉已消费分片 ----

    @Test
    fun restoring_backup_wipes_progress_and_repulls_consumed_shards() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val seeded = seedTx(2500)
        settingsEngine().sync()

        val dbB = newDb()
        val dir = File(ApplicationProvider.getApplicationContext<Context>().filesDir, "backups-sync-test").apply { mkdirs() }
        try {
            val mgrB = BackupManager(dbB, dir, "dev-b")
            val backup = mgrB.backupNow() // 旧备份：不含 A 的任何记录（B 同步前拍）
            seedTx(999, "dev-b", now = 2L, database = dbB)
            val engineB = SyncEngine(dbB, { backend }, passStore, "dev-b", settings = dbB.settingDao())
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync())
            assertNotNull("同步后 B 有 A 的记录", dbB.transactionDao().getById(seeded.id))
            assertTrue(readConsumed(dbB).isNotEmpty())
            assertEquals("1", readPushSeq(dbB))

            // 恢复旧备份：数据回滚、消费进度归零（pushSeq 等本机态保留）
            mgrB.restoreFrom(backup)
            assertNull("A 的记录随回滚消失", dbB.transactionDao().getById(seeded.id))
            assertNull("消费进度归零", readConsumedRaw(dbB))
            assertNull(readSeenRaw(dbB))
            assertEquals("单调计数保留", "1", readPushSeq(dbB))

            // 再同步：进度归零 → A 的分片重新拉取，记录回来（LWW 重新对齐同步线）
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync())
            assertNotNull("进度归零后重拉 A 的分片", dbB.transactionDao().getById(seeded.id))
        } finally {
            dbB.close()
            dir.deleteRecursively()
        }
    }

    // ---- ⑧b 恢复备份的完整语义（spec §1.7 终审 B 修订：全表重新入队） ----

    @Test
    fun restored_backup_rows_never_uploaded_propagate_after_requeue() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 备份里从未上云的交易（拍备份时的待传变更）：恢复后必须经重新入队传播——
        // outbox 已被清库清空、设备已注册不触发「未注册即广播」，不补队列就只留本机
        val seeded = seedTx(2500)
        settingsEngine().sync() // A 建仓并注册

        val dbB = newDb()
        val dir = File(ApplicationProvider.getApplicationContext<Context>().filesDir, "backups-sync-reenqueue").apply { mkdirs() }
        try {
            val engineB = SyncEngine(dbB, { backend }, passStore, "dev-b", settings = dbB.settingDao())
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync()) // B 注册（尚无数据）
            val bOnly = seedTx(999, "dev-b", now = 2L, database = dbB) // 从未上云
            val backup = BackupManager(dbB, dir, "dev-b").backupNow()

            // 恢复同一份备份：数据不变，但 outbox 已随 clearAllTables 清空——重新入队是唯一通道
            BackupManager(dbB, dir, "dev-b").restoreFrom(backup)
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync())

            assertEquals(SyncEngine.SyncResult.Success, settingsEngine().sync())
            assertNotNull("B 从未上云的记录经重排队传播到 A", db.transactionDao().getById(bOnly.id))
        } finally {
            dbB.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun restored_older_backup_rows_lose_to_newer_cloud_versions_and_tombstones() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 备份里某行的版本比云端旧（他机此后改过并已同步）：恢复并同步后两台都是云端的新版本
        // （旧版本没有覆盖），已删数据没有复活（更新的墓碑仍胜出）
        val engineA = settingsEngine()
        val txEdit = seedTx(100, now = 1L)
        val txDel = seedTx(50, now = 2L)
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())

        val dbB = newDb()
        val dir = File(ApplicationProvider.getApplicationContext<Context>().filesDir, "backups-sync-lww").apply { mkdirs() }
        try {
            val engineB = SyncEngine(dbB, { backend }, passStore, "dev-b", settings = dbB.settingDao())
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync()) // B 与云端对齐（旧版本）
            val backup = BackupManager(dbB, dir, "dev-b").backupNow()

            // A 在 B 拍备份之后改一条、删一条并同步（云端从此是新版与墓碑）
            db.transactionDao().insert(txEdit.copy(amountMinor = 200, baseAmountMinor = 200, updatedAt = 3L))
            db.outboxDao().enqueue(OutboxEntity(entityType = "transaction", recordId = txEdit.id, queuedAt = 3L))
            db.transactionDao().softDelete(txDel.id, at = 3L, device = "dev-a")
            db.outboxDao().enqueue(OutboxEntity(entityType = "transaction", recordId = txDel.id, queuedAt = 3L))
            assertEquals(SyncEngine.SyncResult.Success, engineA.sync())

            // B 恢复旧备份（旧版本重新入队）并同步：云端新版按 LWW 胜出、墓碑不复活
            BackupManager(dbB, dir, "dev-b").restoreFrom(backup)
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync())
            assertEquals("B 拿到云端新版（备份旧版没有覆盖）", 200L, dbB.transactionDao().getById(txEdit.id)!!.amountMinor)
            assertNotNull("B 的已删数据没有复活", dbB.transactionDao().getById(txDel.id)!!.deletedAt)

            // A 再同步拉到 B 重放的分片（旧版本）：本地新版与墓碑仍胜
            assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
            assertEquals("A 仍是新版", 200L, db.transactionDao().getById(txEdit.id)!!.amountMinor)
            assertNotNull("A 的墓碑不被旧活行复活", db.transactionDao().getById(txDel.id)!!.deletedAt)
        } finally {
            dbB.close()
            dir.deleteRecursively()
        }
    }

    // ---- ⑨ 会话线程与异常映射（既有防线） ----

    @Test
    fun sync_samples_server_time_into_now_provider() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 采样点紧贴响应（spec §3）：每个后端调用正常返回、服务器时间值与上次不同时记
        // (serverMs, 本机收到时刻)，会话结束取最后样本落盘——最后一个响应之后的收尾工作
        // （解密清单的 PBKDF2、finalize 事务）不得计入偏移，否则偏移系统性偏小
        val nowProvider = NowProvider()
        val syncStart = System.currentTimeMillis()
        // 服务器钟冻结（值恒定）：仅首个响应记录样本，其收到时刻 ≈ syncStart；期望偏移 ≈ +120s
        backend.serverTimeMs = syncStart + 120_000
        // 最后一个后端调用之后注入确定的长延时：finalize 的 seen 记账 put 睡 3s 真实时间
        // （runTest 的虚拟 delay 不推真实墙钟、区分不了采样点，故用 Thread.sleep）
        val realDao = db.settingDao()
        val slowDao = object : SettingDao by realDao {
            override suspend fun put(e: SettingEntity) {
                if (e.key == KEY_SEEN_SNAPSHOTS) Thread.sleep(3_000)
                realDao.put(e)
            }
        }

        assertEquals(
            SyncEngine.SyncResult.Success,
            SyncEngine(db, { backend }, passStore, "dev-a", settings = slowDao, nowProvider = nowProvider).sync(),
        )

        // offset = serverMs − 首个响应的本机时刻 ≈ +120s（容差 1s 吸收首响应耗时）；
        // 旧采样点（会话结束才取本机时刻）把 finalize 的 ≥3s 延时计入，偏移 ≤ +117s，差 ≥3s
        assertTrue("offset ${nowProvider.offset()}", abs(nowProvider.offset() - 120_000L) <= 1_000)
    }

    @Test
    fun sampling_uses_last_response_sample_when_server_time_changes() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 阶跃钟（冻结，非连续）：轮 2 重读清单的响应起服务器时间跳至 S2——落盘须用**最后一个**
        // 样本 (S2, 收到时刻)，而非首个样本（S1 配对，差 60s）或会话结束时刻（差收尾 PBKDF2
        // 与 finalize 延时）。S2 在阶跃时刻现场生成：其样本配对 (S2, ≈生成时刻) ≈ +180s 精确成立
        val nowProvider = NowProvider()
        val realStart = System.currentTimeMillis()
        val s1 = realStart + 120_000
        val inner = InMemoryWebDav()
        inner.serverTimeMs = s1
        var manifestGets = 0
        var steppedMs: Long? = null
        val stepped = object : SyncBackend by inner {
            override val lastServerTimeMs: Long? get() = steppedMs ?: s1
            override suspend fun get(path: String): FileWithEtag? {
                val r = inner.get(path)
                if (path == MANIFEST_PATH) {
                    manifestGets++
                    if (manifestGets >= 2 && steppedMs == null) steppedMs = System.currentTimeMillis() + 180_000
                }
                return r
            }
        }
        val realDao = db.settingDao()
        val slowDao = object : SettingDao by realDao {
            override suspend fun put(e: SettingEntity) {
                if (e.key == KEY_SEEN_SNAPSHOTS) Thread.sleep(3_000) // 收尾延时：会话结束时刻不得计入
                realDao.put(e)
            }
        }

        assertEquals(
            SyncEngine.SyncResult.Success,
            SyncEngine(db, { stepped }, passStore, "dev-a", settings = slowDao, nowProvider = nowProvider).sync(),
        )

        // 最后样本胜出：首个样本是 S1（→ +120s，差 60s）；旧采样点把收尾延时计入（偏小 ≥3s）
        // ——两者都出 ±1s 容差
        assertTrue("offset ${nowProvider.offset()}", abs(nowProvider.offset() - 180_000L) <= 1_000)
    }

    @Test
    fun sampling_ignores_responses_that_do_not_refresh_server_time() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        // 值变化守卫：最后带 Date 的正常响应之后，某个 GET 以 ≥3s 真实延时返回 null（模拟不
        // 刷新 Date 头的 404——lastServerTimeMs 保持旧值）——守卫下不产生新样本，旧服务器
        // 时间不得配上 404 之后的新时刻；无守卫时偏移偏小 ≥3s。借压实周期的清单重读制造该 GET
        val engineA = settingsEngine()
        seedTx(100)
        assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
        growShardCount(extra = 10) // 清单 11 片 → 目标会话 finalize 后压实重读清单（manifest GET #2）
        val realStart = System.currentTimeMillis()
        backend.serverTimeMs = realStart + 120_000 // 冻结钟（engineA 已收工，注入只影响目标会话）
        var manifestGets = 0
        val slow404 = object : SyncBackend by backend {
            override suspend fun get(path: String): FileWithEtag? {
                if (path == MANIFEST_PATH) {
                    manifestGets++
                    if (manifestGets == 2) { // 压实周期的重读：慢 404，不刷新 Date 头
                        Thread.sleep(3_000)
                        return null
                    }
                }
                return backend.get(path)
            }
        }
        val nowProvider = NowProvider()
        val dbB = newDb()
        try {
            assertEquals(
                SyncEngine.SyncResult.Success,
                SyncEngine(dbB, { slow404 }, passStore, "dev-b", settings = dbB.settingDao(), nowProvider = nowProvider).sync(),
            )

            // 守卫生效：落盘样本仍是首个正常响应的配对 (S, ≈realStart) → +120s；无守卫时
            // 404 之后的重记把全部拉取解密 + 3s 延时算进偏移 → ≤ +117s
            assertTrue("offset ${nowProvider.offset()}", abs(nowProvider.offset() - 120_000L) <= 1_000)
        } finally {
            dbB.close()
        }
    }

    /**
     * 会话体不得在调用方线程执行。调用方是 ViewModel 的主线程，而会话里每个文件的加解密都要做
     * 210k 迭代的 PBKDF2——在主线程跑会让界面冻结甚至 ANR（2026-12-18 真机盲区排查发现）。
     * 后端调用与会话体的加解密处于同一协程上下文，故以后端调用的线程代表整个会话体。
     */
    @Test fun sync_runs_off_the_caller_thread() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val recording = ThreadRecordingBackend(InMemoryWebDav())
        val caller = Thread.currentThread().name

        val result = SyncEngine(db, { recording }, passStore, "dev-a").sync()

        assertTrue(result.toString(), result is SyncEngine.SyncResult.Success)
        assertTrue("会话应产生后端调用", recording.threads.isNotEmpty())
        assertTrue("会话体不得在调用方线程执行：${recording.threads}", recording.threads.none { it == caller })
    }

    /**
     * 后端工厂抛非预期异常（如畸形服务器地址的 IllegalArgumentException）时，
     * 不得把内部异常 message（英文技术细节，可能含地址等敏感信息）直接透给 UI——
     * 固定中文文案兜底，细节只进日志。
     */
    @Test
    fun unexpected_exception_maps_to_fixed_message() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val result = SyncEngine(db, { throw IllegalArgumentException("malformed url") }, passStore, "dev-a").sync()

        assertTrue(result.toString(), result is SyncEngine.SyncResult.Failed)
        assertEquals("同步失败，请重试", (result as SyncEngine.SyncResult.Failed).reason)
    }
}
