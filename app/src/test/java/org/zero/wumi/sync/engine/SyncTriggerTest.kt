package org.zero.wumi.sync.engine

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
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
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.entity.AccountEntity
import org.zero.wumi.data.local.entity.AccountType
import org.zero.wumi.data.local.entity.OutboxEntity
import org.zero.wumi.data.local.entity.SettingEntity
import org.zero.wumi.data.local.entity.TransactionEntity
import org.zero.wumi.data.local.entity.TxType
import org.zero.wumi.data.repo.TransactionRepository
import org.zero.wumi.di.KEY_LAST_SYNC_AT
import org.zero.wumi.di.KEY_SYNC_URL
import org.zero.wumi.sync.backend.FileWithEtag
import org.zero.wumi.sync.backend.InMemoryWebDav
import org.zero.wumi.sync.backend.PutResult
import org.zero.wumi.sync.backend.RemoteFile
import org.zero.wumi.sync.backend.ServerBusyException
import org.zero.wumi.sync.backend.SyncBackend
import org.zero.wumi.sync.crypto.PassStore
import org.zero.wumi.util.uuid7

/**
 * 触发接线单测（v0.3 Task 11）：SyncUiState 状态流转 + scheduleSyncIfDirty 门禁
 * + 会话全路径互斥（审查 Important）+ repo 写入触发链回归。
 *
 * 引擎挂 TestScope——防抖窗口走虚拟时钟（advanceUntilIdle 推进）；Room 挂起调用走真实
 * 线程池，join 等排期任务真正收尾后再断言（FxViewModelTest 同款竞速规避）。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncTriggerTest {
    private val backend = InMemoryWebDav()
    private val pass = "correct-horse-电池".toCharArray()
    private val passStore = FakePassStore(pass)
    private lateinit var db: WumiDatabase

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

    /** 首个 GET 挂在 gate 上的慢后端：制造确定性的「会话在途」窗口供并发断言（其余原语直通内存后端）。 */
    private class GatedBackend(private val inner: SyncBackend, private val gate: CompletableDeferred<Unit>) : SyncBackend by inner {
        override suspend fun get(path: String): FileWithEtag? {
            gate.await()
            return inner.get(path)
        }
    }

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), WumiDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun teardown() {
        db.close()
    }

    // ---- 测试脚手架 ----

    /** 已配置引擎（syncUrl 落库）：scope/settings 装配齐——自动触发与状态流的生产形态。 */
    private suspend fun configuredEngine(scope: TestScope): SyncEngine {
        db.settingDao().put(SettingEntity(KEY_SYNC_URL, "https://dav.example.com/dav/"))
        return SyncEngine(db, { backend }, passStore, "dev-a", clock = { 1_234L }, scope = scope, settings = db.settingDao())
    }

    /** 业务写等价物：账户 + 交易落表并各入队一条 outbox（与 repo 同事务语义，测试直接串行写）。 */
    private suspend fun seedPendingTx() {
        val a = AccountEntity(uuid7(1L), "现金", "💵", "CNY", 0, AccountType.CASH, createdAt = 1, updatedAt = 1, deviceId = "dev-a")
        db.accountDao().upsert(a)
        db.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = a.id, queuedAt = 1))
        val t = TransactionEntity(
            uuid7(1L), TxType.EXPENSE, 2500, "CNY", null, 2500, a.id, null, null,
            1, "午饭", createdAt = 1, updatedAt = 1, deletedAt = null, deviceId = "dev-a",
        )
        db.transactionDao().insert(t)
        db.outboxDao().enqueue(OutboxEntity(entityType = "transaction", recordId = t.id, queuedAt = 1))
    }

    // ---- ① 状态流转：SYNCING → OK（写 settings 最近同步时间 + outbox 消费） ----

    @Test
    fun sync_transitions_state_and_persists_last_ok() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val engine = configuredEngine(this)
        seedPendingTx()

        val session = launch { engine.sync() }
        // SYNCING 在会话首个挂起点之前同步置位，此处必然观察得到
        engine.syncState.first { it.phase == SyncEngine.Phase.SYNCING }
        session.join()

        val s = engine.syncState.value
        assertEquals(SyncEngine.Phase.OK, s.phase)
        assertEquals(1_234L, s.lastOkAt)
        assertNull(s.reason)
        // 自动同步成功也落「最近同步时间」，角标/设置页共享
        assertEquals("1234", db.settingDao().get(KEY_LAST_SYNC_AT))
        assertTrue(db.outboxDao().pending().isEmpty())
        assertNotNull(backend.get(SyncEngine.MANIFEST_PATH)) // 首初始化确实发生
    }

    // ---- ② 防抖门禁：outbox 空不触发；有脏数据才发起会话 ----

    @Test
    fun schedule_sync_triggers_only_when_outbox_dirty() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val engine = configuredEngine(this)

        // 空窗口：已配置但 outbox 无待推 → 门禁拦截，状态不动、云端无痕
        val idle = engine.scheduleSyncIfDirty(debounceMs = 1_000)
        advanceUntilIdle()
        idle!!.join()
        assertEquals(SyncEngine.Phase.IDLE, engine.syncState.value.phase)
        assertNull(backend.get(SyncEngine.MANIFEST_PATH))

        // 种脏数据后再排期：防抖到点过门禁 → 会话执行 → 终态 OK 且 outbox 清空
        seedPendingTx()
        val dirty = engine.scheduleSyncIfDirty(debounceMs = 1_000)
        advanceUntilIdle()
        dirty!!.join()
        assertEquals(SyncEngine.Phase.OK, engine.syncState.value.phase)
        assertEquals(1_234L, engine.syncState.value.lastOkAt)
        assertTrue(db.outboxDao().pending().isEmpty())
        assertNotNull(backend.get(SyncEngine.MANIFEST_PATH))
    }

    // ---- ③ 触发链回归（T11 审查盲区）：repo 写入 → 尾部调度 → 防抖到点自动会话 ----

    @Test
    fun repo_write_triggers_sync_scheduling() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val engine = configuredEngine(this)
        val repo = TransactionRepository(db, db.transactionDao(), db.outboxDao(), "dev-a", engine)
        val a = AccountEntity(uuid7(1L), "现金", "💵", "CNY", 0, AccountType.CASH, createdAt = 1, updatedAt = 1, deviceId = "dev-a")
        db.accountDao().upsert(a)

        // 经 repo 记一笔支出（同事务入队 outbox + 尾部 30s 防抖调度）；advanceUntilIdle 推过防抖窗口
        repo.addExpense(2_500, "CNY", a.id, null, date = 1, note = "午饭")
        advanceUntilIdle()

        // 触发链通：自动会话确实发起到收尾（终态 OK 且 outbox 清空；链路若断则此处挂起至 runTest 超时失败）
        engine.syncState.first { it.phase == SyncEngine.Phase.OK }
        assertTrue(db.outboxDao().pending().isEmpty())
    }

    // ---- ③b 义务未了时 outbox 为空也排期（v0.4 spec §1.5 规则 3：对账义务的触发点） ----

    @Test
    fun schedule_sync_triggers_with_empty_outbox_when_reconcile_pending() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val engine = configuredEngine(this)
        // 义务为 true、outbox 为空：防抖到点后仍须发起会话——义务的修复不能只等 6h 周期任务、
        // 手动同步或下一次写入（无义务且 outbox 为空不触发的反向用例见 ② 第一段）
        db.settingDao().put(SettingEntity(KEY_RECONCILE_PENDING, "true"))

        val scheduled = engine.scheduleSyncIfDirty(debounceMs = 1_000)
        advanceUntilIdle()
        scheduled!!.join()

        assertEquals(SyncEngine.Phase.OK, engine.syncState.value.phase)
        assertNotNull("会话确实发生（空仓库首初始化）", backend.get(SyncEngine.MANIFEST_PATH))
    }

    // ---- ④ 会话全路径互斥（T11 审查 Important）：已有会话在途 → 第二会话被拒且不污染状态流 ----

    @Test
    fun sync_rejects_concurrent_session_and_keeps_state_clean() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val gate = CompletableDeferred<Unit>()
        db.settingDao().put(SettingEntity(KEY_SYNC_URL, "https://dav.example.com/dav/"))
        val engine = SyncEngine(db, { GatedBackend(backend, gate) }, passStore, "dev-a", clock = { 1_234L }, scope = this, settings = db.settingDao())
        seedPendingTx()

        val first = launch { engine.sync() }
        engine.syncState.first { it.phase == SyncEngine.Phase.SYNCING } // 首会话已入途（卡在受闸 GET）

        // 第二会话（模拟手动 syncNow 撞自动会话）：入口 CAS 拒绝、状态流仍归属首会话（不落 FAILED 误导）
        assertEquals(SyncEngine.SyncResult.Failed("已有同步在进行"), engine.sync())
        assertEquals(SyncEngine.Phase.SYNCING, engine.syncState.value.phase)

        gate.complete(Unit) // 放行首会话收尾
        first.join()
        assertEquals(SyncEngine.Phase.OK, engine.syncState.value.phase)
        assertTrue(db.outboxDao().pending().isEmpty())
    }

    // ---- ⑤ 引擎侧 503（ServerBusyException 直抛）：可重试失败 → 当日冷却 → 成功复位 ----

    @Test
    fun server_busy_maps_to_retryable_failure_then_daily_cooldown_then_reset_by_success() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        var busyMode = true
        val busy = object : SyncBackend {
            override suspend fun get(path: String): FileWithEtag? = throw ServerBusyException().also { calls.incrementAndGet() }
            override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult = throw ServerBusyException().also { calls.incrementAndGet() }
            override suspend fun list(path: String): List<RemoteFile> = throw ServerBusyException().also { calls.incrementAndGet() }
            override suspend fun mkdir(path: String) {
                calls.incrementAndGet()
                throw ServerBusyException()
            }
        }
        db.settingDao().put(SettingEntity(KEY_SYNC_URL, "https://dav.example.com/dav/"))
        val engine = SyncEngine(db, { if (busyMode) busy else backend }, passStore, "dev-a", clock = { 1_234L }, scope = this, settings = db.settingDao())
        seedPendingTx()

        // 后端直抛 ServerBusyException（非 HTTP 层包装）→ 可自动重试的中文失败，不发 Offline
        repeat(3) {
            assertEquals(SyncEngine.SyncResult.Failed("服务端限流，稍后自动重试"), engine.sync())
        }

        // 连续三次后进入当日冷却（clock 冻结，距首次限流 0ms）：脏数据也不再排期
        assertNull("冷却中不排期（返回 null）", engine.scheduleSyncIfDirty())

        // 一次成功会话（限流解除）→ 计数清零，自动排期恢复
        busyMode = false
        assertEquals(SyncEngine.SyncResult.Success, engine.sync())
        val scheduled = engine.scheduleSyncIfDirty(debounceMs = 1_000)
        advanceUntilIdle()
        scheduled!!.join()
        assertEquals(SyncEngine.Phase.OK, engine.syncState.value.phase)
        assertTrue(db.outboxDao().pending().isEmpty())
    }

    // ---- ⑥ 周期任务走冷却门禁（Task 9 B2）：6h Worker 不得绕过 503 当日冷却 ----

    @Test
    fun periodic_entry_skips_session_with_zero_backend_calls_while_cooldown_active() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val busy = object : SyncBackend {
            override suspend fun get(path: String): FileWithEtag? = throw ServerBusyException().also { calls.incrementAndGet() }
            override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult = throw ServerBusyException().also { calls.incrementAndGet() }
            override suspend fun list(path: String): List<RemoteFile> = throw ServerBusyException().also { calls.incrementAndGet() }
            override suspend fun mkdir(path: String) {
                calls.incrementAndGet()
                throw ServerBusyException()
            }
        }
        db.settingDao().put(SettingEntity(KEY_SYNC_URL, "https://dav.example.com/dav/"))
        val engine = SyncEngine(db, { busy }, passStore, "dev-a", clock = { 1_234L }, scope = this, settings = db.settingDao())
        seedPendingTx()
        repeat(3) { assertEquals(SyncEngine.SyncResult.Failed("服务端限流，稍后自动重试"), engine.sync()) }

        // 冷却中：周期入口直接返回「已跳过」——后端零调用、不触碰状态流（相位仍归属上次失败）
        val callsBefore = calls.get()
        assertEquals(SyncEngine.SyncResult.Skipped, engine.syncForPeriodic())
        assertEquals("冷却中周期入口零后端调用", callsBefore.toLong(), calls.get().toLong())
        assertEquals(SyncEngine.Phase.FAILED, engine.syncState.value.phase)
    }

    @Test
    fun periodic_entry_runs_normal_session_when_not_in_cooldown() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val engine = configuredEngine(this)
        seedPendingTx()

        // 非冷却：周期入口与手动 sync 同一会话语义（终态 OK、outbox 清空、云端建仓）
        assertEquals(SyncEngine.SyncResult.Success, engine.syncForPeriodic())
        assertEquals(SyncEngine.Phase.OK, engine.syncState.value.phase)
        assertTrue(db.outboxDao().pending().isEmpty())
        assertNotNull(backend.get(SyncEngine.MANIFEST_PATH))
    }

    // ---- ⑦ 压实周期内的 503 计入限流统计（spec §6 末句，终审 B Minor 9） ----

    @Test
    fun compaction_503_counts_toward_busy_cooldown() = runTest(timeout = SYNC_TEST_TIMEOUT) {
        val engine = configuredEngine(this)
        seedPendingTx()
        assertEquals(SyncEngine.SyncResult.Success, engine.sync())
        growShardCount(backend, pass, extra = 10) // 清单 11 片超阈值，后续会话 finalize 后进压实周期

        // 压实写回遇 503：会话仍 Success（主流程数据已交付），但须计入限流统计——
        // 区分手法：会话内第一次 manifest CAS PUT 是主流程登记（放行），第二次起（压实写回）抛 503
        var manifestCasPuts = 0
        val busyOnCompact = object : SyncBackend by backend {
            override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
                if (path == SyncEngine.MANIFEST_PATH && ifMatch != null && ifMatch != SyncBackend.IF_NONE_MATCH_CREATE) {
                    manifestCasPuts++
                    if (manifestCasPuts >= 2) throw ServerBusyException()
                }
                return backend.put(path, bytes, ifMatch)
            }
        }
        val busyEngine = SyncEngine(db, { busyOnCompact }, passStore, "dev-a", clock = { 1_234L }, scope = this, settings = db.settingDao())

        // 首个 busy 会话要有增量（主流程登记第 12 片成功——第 1 次 manifest CAS PUT 放行），
        // finalize 后才进入压实周期（第 2 次起抛 503）；后续会话清单仍超阈值，每轮重试压实
        seedPendingTx()
        repeat(3) {
            assertEquals("会话本身仍 Success", SyncEngine.SyncResult.Success, busyEngine.sync())
        }
        assertTrue("三次会话的压实写回均被 503 拒（每次都进入压实周期）", manifestCasPuts >= 4)

        // 连续三次后进入当日冷却（clock 冻结）：自动排期静默——修复前压实期 503 被 catch-all
        // 吞掉且 Success 分支清零计数，永远凑不满三次
        assertNull("压实期 503 计满三次 → 自动排期进入冷却", busyEngine.scheduleSyncIfDirty())
    }
}
