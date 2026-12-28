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
    fun sync_transitions_state_and_persists_last_ok() = runTest {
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
    fun schedule_sync_triggers_only_when_outbox_dirty() = runTest {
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
    fun repo_write_triggers_sync_scheduling() = runTest {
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
    fun schedule_sync_triggers_with_empty_outbox_when_reconcile_pending() = runTest {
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
    fun sync_rejects_concurrent_session_and_keeps_state_clean() = runTest {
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
}
