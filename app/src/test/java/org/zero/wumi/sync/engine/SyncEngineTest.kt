package org.zero.wumi.sync.engine

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlin.math.abs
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
import org.zero.wumi.data.local.entity.AccountEntity
import org.zero.wumi.data.local.entity.AccountType
import org.zero.wumi.data.local.entity.OutboxEntity
import org.zero.wumi.data.local.entity.TransactionEntity
import org.zero.wumi.data.local.entity.TxType
import org.zero.wumi.sync.backend.FileWithEtag
import org.zero.wumi.sync.backend.InMemoryWebDav
import org.zero.wumi.sync.backend.SyncBackend
import org.zero.wumi.sync.crypto.CryptoEngine
import org.zero.wumi.sync.crypto.PassStore
import org.zero.wumi.sync.engine.SyncEngine.Companion.MANIFEST_PATH
import org.zero.wumi.sync.engine.SyncEngine.Companion.opsPath
import org.zero.wumi.time.NowProvider
import org.zero.wumi.util.uuid7

/**
 * SyncEngine 单设备会话流测试（spec §3.2 七步 + T4/T7 裁决）：
 * 首初始化 create-only 哨兵 / 双设备拉取应用 / 压实清旧片。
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

    private suspend fun manifestBytes(): ByteArray = backend.get(MANIFEST_PATH)!!.bytes

    private suspend fun decodeManifest(): Manifest =
        SyncJson.decodeFromString<Manifest>(String(CryptoEngine.decrypt(manifestBytes(), pass), Charsets.UTF_8))

    private suspend fun decodeOps(seq: Int): OpBatch =
        SyncJson.decodeFromString<OpBatch>(String(CryptoEngine.decrypt(backend.get(opsPath(seq))!!.bytes, pass), Charsets.UTF_8))

    // ---- ① 首同步：首初始化 + 本地数据上推 ----

    @Test
    fun testConnection_succeeds_on_empty_backend() = runTest {
        // M-A：全新账号（云端无任何目录）list 返回空而非抛 → 首次「保存并测试连接」可达
        assertTrue(engine().testConnection())
    }

    @Test
    fun first_sync_initializes_and_pushes_local() = runTest {
        val seeded = seedTx(2500)

        assertEquals(SyncEngine.SyncResult.Success, engine().sync())

        // 云端存在 manifest 与 ops/0001（create-only 路径建立）
        assertNotNull(backend.get(MANIFEST_PATH))
        assertNotNull(backend.get(opsPath(1)))
        // manifest.devices 含本机，水位覆盖已推片号
        val manifest = decodeManifest()
        assertTrue("dev-a must register: ${manifest.devices}", "dev-a" in manifest.devices)
        assertEquals(1, manifest.opsCursor)
        assertEquals(1L, manifest.devices["dev-a"])
        // 上推内容正确（账户 + 交易都在片内）
        val entities = decodeOps(1).entities.map { it.table to it.id }
        assertTrue("account must be pushed", "account" to seeded.accountId in entities)
        assertTrue("transaction must be pushed", "transaction" to seeded.id in entities)
        // outbox 清空
        assertTrue(db.outboxDao().pending().isEmpty())
    }

    // ---- ② 第二台设备：拉取并应用远端 ops ----

    @Test
    fun second_device_pull_applies_remote_ops() = runTest {
        val seeded = seedTx(2500)
        engine().sync()

        // 设备 B：同一 backend、独立 in-memory 库、自己的 deviceId
        val dbB = newDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, engine(dbB, "dev-b").sync())
            val acc = dbB.accountDao().getById(seeded.accountId)
            assertNotNull("B must pull A's account", acc)
            assertEquals("现金", acc!!.name)
            val t = dbB.transactionDao().getById(seeded.id)
            assertNotNull("B must pull A's transaction", t)
            assertEquals(2500L, t!!.amountMinor)
        } finally {
            dbB.close()
        }
    }

    // ---- ③ 首初始化 create-only 哨兵：不清他人 manifest ----

    @Test
    fun first_init_uses_create_only_sentinel() = runTest {
        val seeded = seedTx(2500)
        engine().sync()

        // B 处于并发首初始化窗口：第一次 manifest GET 恰逢 404（模拟竞态），
        // 后续请求走真实 backend——B 的 manifest 写入必须被 create-only 哨兵拒绝，
        // 落回正常同步流，A 的设备注册与数据不受任何破坏
        var masked = true
        val racing = object : SyncBackend by backend {
            override suspend fun get(path: String): FileWithEtag? {
                if (masked && path == MANIFEST_PATH) {
                    masked = false
                    return null
                }
                return backend.get(path)
            }
        }
        val dbB = newDb()
        try {
            val accB = account("dev-b", 2L).also { dbB.accountDao().upsert(it) }
            dbB.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = accB.id, queuedAt = 2))
            val engineB = SyncEngine(dbB, { racing }, passStore, "dev-b")
            assertEquals(SyncEngine.SyncResult.Success, engineB.sync())

            val manifest = decodeManifest()
            assertTrue("A's registration must survive", "dev-a" in manifest.devices)
            assertTrue("B must register via normal sync", "dev-b" in manifest.devices)
            // B 走正常同步后拿到 A 的数据；A 侧（原库）不因 B 的首初始化丢行
            assertNotNull(dbB.accountDao().getById(seeded.accountId))
            assertNotNull(db.accountDao().getById(seeded.accountId))
        } finally {
            dbB.close()
        }
    }

    // ---- ④ 压实：片数超限后全量快照 + 清旧片（保留 10）----

    @Test
    fun compaction_snapshots_and_clears_old_shards() = runTest {
        var now = 1_000L
        val engineA = engine(clock = { now })
        // 12 次写+同步 → 12 个 ops 片，超过保留阈值 10 触发压实
        repeat(12) { i ->
            seedTx(100L + i, now = now)
            now += 1
            assertEquals(SyncEngine.SyncResult.Success, engineA.sync())
        }

        val manifest = decodeManifest()
        assertNotNull("compaction must upload snapshot", manifest.latestSnapshot)
        // 旧片被清空（解密为空批次），新片保留数据
        assertTrue("shard 1 must be emptied", decodeOps(1).entities.isEmpty())
        assertTrue("shard 2 must be emptied", decodeOps(2).entities.isEmpty())
        assertTrue("shard 12 must keep content", decodeOps(12).entities.isNotEmpty())

        // 新设备 C：从快照 + 余片拿到全部 12 笔交易
        val dbC = newDb()
        try {
            assertEquals(SyncEngine.SyncResult.Success, engine(dbC, "dev-c").sync())
            assertEquals(12, dbC.transactionDao().allForBackup().size)
        } finally {
            dbC.close()
        }
    }

    // ---- ⑤ 对时采样（v0.4 Task 4）：会话结束把后端服务器时间样本写入 NowProvider ----

    @Test
    fun sync_samples_server_time_into_now_provider() = runTest {
        val nowProvider = NowProvider()
        backend.serverTimeMs = System.currentTimeMillis() + 120_000

        assertEquals(
            SyncEngine.SyncResult.Success,
            SyncEngine(db, { backend }, passStore, "dev-a", nowProvider = nowProvider).sync(),
        )

        // offset = serverTimeMs − 采样时刻 ≈ +120s（±2s 容设置样本到断言间的执行间隙）
        assertTrue("offset ${nowProvider.offset()}", abs(nowProvider.offset() - 120_000L) <= 2_000)
    }

    /** 记录每次后端调用所在线程的后端包装（行为原样委托给内存实现）。 */
    private class ThreadRecordingBackend(private val inner: SyncBackend) : SyncBackend by inner {
        val threads = java.util.concurrent.CopyOnWriteArrayList<String>()
        private fun note() { threads += Thread.currentThread().name }

        override suspend fun get(path: String): FileWithEtag? { note(); return inner.get(path) }
        override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): org.zero.wumi.sync.backend.PutResult { note(); return inner.put(path, bytes, ifMatch) }
        override suspend fun list(path: String): List<org.zero.wumi.sync.backend.RemoteFile> { note(); return inner.list(path) }
        override suspend fun mkdir(path: String) { note(); inner.mkdir(path) }
    }

    /**
     * 会话体不得在调用方线程执行。调用方是 ViewModel 的主线程，而会话里每个文件的加解密都要做
     * 210k 迭代的 PBKDF2——在主线程跑会让界面冻结甚至 ANR（2026-12-18 真机盲区排查发现）。
     * 后端调用与会话体的加解密处于同一协程上下文，故以后端调用的线程代表整个会话体。
     */
    @Test fun sync_runs_off_the_caller_thread() = runTest {
        val recording = ThreadRecordingBackend(InMemoryWebDav())
        val caller = Thread.currentThread().name

        val result = SyncEngine(db, { recording }, passStore, "dev-a").sync()

        assertTrue(result.toString(), result is SyncEngine.SyncResult.Success)
        assertTrue("会话应产生后端调用", recording.threads.isNotEmpty())
        assertTrue("会话体不得在调用方线程执行：${recording.threads}", recording.threads.none { it == caller })
    }

    // ---- ⑥ 非预期异常：固定中文文案（v0.4 Task 5）----

    /**
     * 后端工厂抛非预期异常（如畸形服务器地址的 IllegalArgumentException）时，
     * 不得把内部异常 message（英文技术细节，可能含地址等敏感信息）直接透给 UI——
     * 固定中文文案兜底，细节只进日志。
     */
    @Test
    fun unexpected_exception_maps_to_fixed_message() = runTest {
        val result = SyncEngine(db, { throw IllegalArgumentException("malformed url") }, passStore, "dev-a").sync()

        assertTrue(result.toString(), result is SyncEngine.SyncResult.Failed)
        assertEquals("同步失败，请重试", (result as SyncEngine.SyncResult.Failed).reason)
    }
}
