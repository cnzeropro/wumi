package org.zero.wumi.ui.sync

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
import org.zero.wumi.data.local.entity.SettingEntity
import org.zero.wumi.di.KEY_LAST_SYNC_AT
import org.zero.wumi.di.KEY_SYNC_DAV_PASS
import org.zero.wumi.di.KEY_SYNC_URL
import org.zero.wumi.di.KEY_SYNC_USER
import org.zero.wumi.sync.backend.Fault
import org.zero.wumi.sync.backend.InMemoryWebDav
import org.zero.wumi.sync.crypto.CryptoEngine
import org.zero.wumi.sync.crypto.PassStore
import org.zero.wumi.sync.engine.KEY_ABANDONED_FILES
import org.zero.wumi.sync.engine.KEY_CONSUMED_SHARDS
import org.zero.wumi.sync.engine.KEY_PUSH_SEQ
import org.zero.wumi.sync.engine.KEY_RECONCILE_PENDING
import org.zero.wumi.sync.engine.KEY_SEEN_SNAPSHOTS
import org.zero.wumi.sync.engine.KEY_UNREADABLE_FAILURES
import org.zero.wumi.sync.engine.Manifest
import org.zero.wumi.sync.engine.SyncEngine
import org.zero.wumi.sync.engine.SyncJson
import org.zero.wumi.sync.engine.SyncEngine.Companion.MANIFEST_PATH

/**
 * 同步设置页 ViewModel 测试（v0.3 Task 10）：保存并测试连接 / 配置持久化回读 / 断开清除。
 *
 * in-memory db + 假 PassStore（绕开 Keystore）+ 假后端（InMemoryWebDav，故障注入连接失败）；
 * SyncEngine 的后端工厂在测试里直接给内存实现——「按 settings 现场构造」的生产装配在
 * SyncModule（工厂读库时机即修复点，Hilt 装配不属单测范围）。
 * Task 11 起保存/断开联动 WorkManager 周期任务，测试里用 work-testing 初始化实例承接。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SyncViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var db: WumiDatabase
    private lateinit var passStore: FakePassStore
    private lateinit var backend: InMemoryWebDav

    /** 提为字段：newVm 共享同一引擎实例，断言状态卡回显时取的就是 VM 持有的那个。 */
    private lateinit var engine: SyncEngine
    private lateinit var vm: SyncViewModel

    /** 口令假存储：绕开 Keystore 设备 API，记录 save/clear 结果供断言。 */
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
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context) // 承接保存/断开的周期任务联动
        db = Room.inMemoryDatabaseBuilder(context, WumiDatabase::class.java).allowMainThreadQueries().build()
        passStore = FakePassStore(null)
        backend = InMemoryWebDav()
        engine = SyncEngine(db, { backend }, passStore, "dev-test")
        vm = newVm()
    }

    @After
    fun teardown() {
        Dispatchers.resetMain()
        db.close()
    }

    private fun newVm(): SyncViewModel = SyncViewModel(
        settingDao = db.settingDao(),
        passStore = passStore,
        engine = engine,
        context = ApplicationProvider.getApplicationContext(),
    )

    /** 表单已填的完整配置（含加密口令）。 */
    private fun SyncViewModel.fillForm() = update {
        it.copy(url = "https://dav.jianguoyun.com/dav/", user = "a@b.com", appPass = "app-pass", pass = "secret-口令")
    }

    private suspend fun nextMessage(): String = vm.message.first()

    @Test
    fun saveAndTest_persists_and_reports_connection_result() = runTest(dispatcher) {
        advanceUntilIdle() // 等 init 读回 settings
        vm.fillForm()
        vm.saveAndTest().join()

        // 三键落库 + 口令记忆 + 表单口令清空并标记已存
        assertEquals("https://dav.jianguoyun.com/dav/", db.settingDao().get(KEY_SYNC_URL))
        assertEquals("a@b.com", db.settingDao().get(KEY_SYNC_USER))
        assertEquals("app-pass", db.settingDao().get(KEY_SYNC_DAV_PASS))
        assertEquals("secret-口令", String(passStore.pass!!))
        assertTrue(vm.syncConfig.value.passStored)
        assertEquals("", vm.syncConfig.value.pass)
        assertTrue(vm.status.value.configured)
        assertEquals("连接成功", nextMessage())
    }

    @Test
    fun saveAndTest_reports_failure_when_backend_offline() = runTest(dispatcher) {
        advanceUntilIdle()
        backend.fault = Fault.Offline
        vm.fillForm()
        vm.saveAndTest().join()
        // 配置仍已保存（先存后测），但连接结果如实报告失败
        assertEquals("app-pass", db.settingDao().get(KEY_SYNC_DAV_PASS))
        assertEquals("连接失败，请检查地址、账号与应用密码", nextMessage())
    }

    @Test
    fun form_initializes_from_persisted_settings() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.fillForm()
        vm.saveAndTest().join()

        // 重建 VM（模拟重进设置页）：明文配置回显；加密口令不回显，仅标记已存储。
        // advanceUntilIdle 推不动 Room 真实线程池（FxViewModelTest 同款竞速），挂起等 init 读回配置
        val reloaded = newVm()
        reloaded.status.first { it.configured }
        assertEquals("https://dav.jianguoyun.com/dav/", reloaded.syncConfig.value.url)
        assertEquals("a@b.com", reloaded.syncConfig.value.user)
        assertEquals("app-pass", reloaded.syncConfig.value.appPass)
        assertEquals("", reloaded.syncConfig.value.pass)
        assertTrue(reloaded.syncConfig.value.passStored)
        assertTrue(reloaded.status.value.configured)
    }

    @Test
    fun disconnect_clears_local_config_and_pass() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.fillForm()
        vm.saveAndTest().join()
        assertEquals("连接成功", nextMessage()) // 先消费保存时的提示，避免断言吃到旧消息
        db.settingDao().put(SettingEntity(KEY_LAST_SYNC_AT, "123"))
        // 本机进度态（v0.4）：consumedShards/seenSnapshots 与不可读文件两键（§4）断开时清除；
        // pushSeq 与义务键例外保留
        db.settingDao().put(SettingEntity(KEY_CONSUMED_SHARDS, """["ops/0001-a-1234.json.enc"]"""))
        db.settingDao().put(SettingEntity(KEY_SEEN_SNAPSHOTS, """["snapshots/snap-1-a-1234.json.enc"]"""))
        db.settingDao().put(SettingEntity(KEY_PUSH_SEQ, "3"))
        db.settingDao().put(SettingEntity(KEY_RECONCILE_PENDING, "true"))
        db.settingDao().put(SettingEntity(KEY_UNREADABLE_FAILURES, """{"ops/0002-b-bad.json.enc":2}"""))
        db.settingDao().put(SettingEntity(KEY_ABANDONED_FILES, """["ops/0002-b-bad.json.enc"]"""))

        vm.disconnect().join()
        assertNull(db.settingDao().get(KEY_SYNC_URL))
        assertNull(db.settingDao().get(KEY_SYNC_USER))
        assertNull(db.settingDao().get(KEY_SYNC_DAV_PASS))
        assertNull(db.settingDao().get(KEY_LAST_SYNC_AT))
        assertNull(db.settingDao().get(KEY_CONSUMED_SHARDS))
        assertNull(db.settingDao().get(KEY_SEEN_SNAPSHOTS))
        assertNull("不可读计数随断开清除（重连后重新计数）", db.settingDao().get(KEY_UNREADABLE_FAILURES))
        assertNull("放弃集合随断开清除", db.settingDao().get(KEY_ABANDONED_FILES))
        // pushSeq 是设备级单调计数（A0）：断开/换仓库均保留——清掉后重连从头计数，
        // 片名唯一性就只剩随机后缀在兜底（spec §1.2、§1.7）
        assertEquals("单调计数保留", "3", db.settingDao().get(KEY_PUSH_SEQ))
        // 对账义务是对云端仓库的义务（spec §1.7）：断开重连后首个会话仍须对账，履行完毕自行解除
        assertEquals("义务键保留至履行完毕", "true", db.settingDao().get(KEY_RECONCILE_PENDING))
        assertNull(passStore.pass)
        assertFalse(vm.syncConfig.value.passStored)
        assertFalse(vm.status.value.configured)
        assertEquals("已断开同步，云端数据不受影响", nextMessage())
    }

    @Test
    fun saveAndTest_clears_last_sync_time_when_repo_changes() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.fillForm()
        vm.saveAndTest().join()
        assertEquals("连接成功", nextMessage())
        db.settingDao().put(SettingEntity(KEY_LAST_SYNC_AT, "123")) // 上一个仓库的同步时间

        // 换服务器：旧仓库的「上次同步」不应继续显示在状态卡上
        vm.update { it.copy(url = "https://other.example.com/dav/") }
        vm.saveAndTest().join()

        assertNull(db.settingDao().get(KEY_LAST_SYNC_AT))
        assertNull(vm.status.value.lastSyncAt)
        assertEquals("https://other.example.com/dav/", db.settingDao().get(KEY_SYNC_URL))
    }

    @Test
    fun saveAndTest_keeps_last_sync_time_when_repo_unchanged() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.fillForm()
        vm.saveAndTest().join()
        assertEquals("连接成功", nextMessage())
        db.settingDao().put(SettingEntity(KEY_LAST_SYNC_AT, "123"))

        // 同一仓库重新保存（如只改应用密码）：同步时间保留
        vm.saveAndTest().join()

        assertEquals("123", db.settingDao().get(KEY_LAST_SYNC_AT))
    }

    @Test
    fun saveAndTest_treats_differently_written_same_url_as_same_repo() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.fillForm()
        vm.saveAndTest().join()
        assertEquals("连接成功", nextMessage())
        db.settingDao().put(SettingEntity(KEY_LAST_SYNC_AT, "123"))
        db.settingDao().put(SettingEntity(KEY_CONSUMED_SHARDS, """["ops/0001-a-1234.json.enc"]"""))

        // 同一仓库仅写法不同（多打尾斜杠 + 路径双斜杠）：规范化后地址相同 → 不判换仓库，
        // 进度键与「上次同步」保留（原文串比较会误清并全量重拉，终审 A Minor 5）
        vm.update { it.copy(url = "https://dav.jianguoyun.com/dav//") }
        vm.saveAndTest().join()

        assertEquals("进度键保留", """["ops/0001-a-1234.json.enc"]""", db.settingDao().get(KEY_CONSUMED_SHARDS))
        assertEquals("上次同步保留", "123", db.settingDao().get(KEY_LAST_SYNC_AT))
    }

    @Test
    fun saveAndTest_clears_progress_keys_but_keeps_reconcile_when_repo_changes() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.fillForm()
        vm.saveAndTest().join()
        assertEquals("连接成功", nextMessage())
        db.settingDao().put(SettingEntity(KEY_LAST_SYNC_AT, "123"))
        db.settingDao().put(SettingEntity(KEY_CONSUMED_SHARDS, """["ops/0001-a-1234.json.enc"]"""))
        db.settingDao().put(SettingEntity(KEY_SEEN_SNAPSHOTS, """["snapshots/snap-1-a-1234.json.enc"]"""))
        db.settingDao().put(SettingEntity(KEY_PUSH_SEQ, "3"))
        db.settingDao().put(SettingEntity(KEY_RECONCILE_PENDING, "true"))
        db.settingDao().put(SettingEntity(KEY_UNREADABLE_FAILURES, """{"ops/0002-b-bad.json.enc":2}"""))
        db.settingDao().put(SettingEntity(KEY_ABANDONED_FILES, """["ops/0002-b-bad.json.enc"]"""))

        // 换仓库：上一个仓库的消费进度对新仓库没有意义，与断开对齐清除；义务键与 pushSeq 保留
        vm.update { it.copy(url = "https://other.example.com/dav/") }
        vm.saveAndTest().join()

        assertNull(db.settingDao().get(KEY_LAST_SYNC_AT))
        assertNull(db.settingDao().get(KEY_CONSUMED_SHARDS))
        assertNull(db.settingDao().get(KEY_SEEN_SNAPSHOTS))
        assertNull("不可读计数随换库清除", db.settingDao().get(KEY_UNREADABLE_FAILURES))
        assertNull("放弃集合随换库清除", db.settingDao().get(KEY_ABANDONED_FILES))
        // pushSeq 换仓库同样保留（设备级单调计数，与连着哪个仓库无关）
        assertEquals("单调计数保留", "3", db.settingDao().get(KEY_PUSH_SEQ))
        assertEquals("义务键保留（是对云端仓库的义务，与换库无关）", "true", db.settingDao().get(KEY_RECONCILE_PENDING))
    }

    @Test
    fun saveAndTest_keeps_all_progress_keys_when_repo_unchanged() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.fillForm()
        vm.saveAndTest().join()
        assertEquals("连接成功", nextMessage())
        db.settingDao().put(SettingEntity(KEY_LAST_SYNC_AT, "123"))
        db.settingDao().put(SettingEntity(KEY_CONSUMED_SHARDS, """["ops/0001-a-1234.json.enc"]"""))
        db.settingDao().put(SettingEntity(KEY_SEEN_SNAPSHOTS, """["snapshots/snap-1-a-1234.json.enc"]"""))
        db.settingDao().put(SettingEntity(KEY_PUSH_SEQ, "3"))
        db.settingDao().put(SettingEntity(KEY_RECONCILE_PENDING, "true"))
        db.settingDao().put(SettingEntity(KEY_UNREADABLE_FAILURES, """{"ops/0002-b-bad.json.enc":2}"""))
        db.settingDao().put(SettingEntity(KEY_ABANDONED_FILES, """["ops/0002-b-bad.json.enc"]"""))

        // 同一仓库重复保存（如只改应用密码）：本机进度态一键都不清
        vm.saveAndTest().join()

        assertEquals("123", db.settingDao().get(KEY_LAST_SYNC_AT))
        assertEquals("""["ops/0001-a-1234.json.enc"]""", db.settingDao().get(KEY_CONSUMED_SHARDS))
        assertEquals("""["snapshots/snap-1-a-1234.json.enc"]""", db.settingDao().get(KEY_SEEN_SNAPSHOTS))
        assertEquals("3", db.settingDao().get(KEY_PUSH_SEQ))
        assertEquals("true", db.settingDao().get(KEY_RECONCILE_PENDING))
        assertEquals("""{"ops/0002-b-bad.json.enc":2}""", db.settingDao().get(KEY_UNREADABLE_FAILURES))
        assertEquals("""["ops/0002-b-bad.json.enc"]""", db.settingDao().get(KEY_ABANDONED_FILES))
    }

    @Test
    fun saveAndTest_repo_change_clears_stale_notice() = runTest(dispatcher) {
        advanceUntilIdle()
        // 云端放一份含已放弃坏分片的清单，用 settings 装配的引擎真实置位警告（上一仓库的残留）：
        // 会话结算后 abandoned 里的文件仍在清单里 → notice 持续置位
        val pass = "repo-change-口令".toCharArray()
        passStore.pass = pass
        val abandoned = "ops/0001-cafe0000-0123456789abcdef.json.enc"
        val manifestJson = SyncJson.encodeToString(
            Manifest(
                shards = listOf(abandoned),
                devices = mapOf("dev-test" to 1L),
                passCheck = java.util.Base64.getEncoder()
                    .encodeToString(CryptoEngine.passCheckValue(pass, "wumi-manifest-passcheck-v1".toByteArray())),
            ),
        )
        backend.put(MANIFEST_PATH, CryptoEngine.encrypt(manifestJson.toByteArray(Charsets.UTF_8), pass), null)
        db.settingDao().put(SettingEntity(KEY_SYNC_URL, "https://dav.example.com/dav/"))
        db.settingDao().put(SettingEntity(KEY_SYNC_USER, "u@b.com"))
        db.settingDao().put(SettingEntity(KEY_SYNC_DAV_PASS, "app-pass"))
        db.settingDao().put(SettingEntity(KEY_ABANDONED_FILES, """["$abandoned"]"""))
        val settingsEngine = SyncEngine(db, { backend }, passStore, "dev-test", clock = { 1_234L }, settings = db.settingDao())
        val vm2 = SyncViewModel(settingDao = db.settingDao(), passStore = passStore, engine = settingsEngine, context = ApplicationProvider.getApplicationContext())
        vm2.status.first { it.configured } // 等 init 慢读回填（表单已有完整配置）
        vm2.syncNow().join()
        assertEquals(SyncEngine.NOTICE_UNREADABLE, settingsEngine.syncState.value.notice)
        vm2.status.first { it.notice != null } // 订阅投递后状态卡跟随（不再有 syncNow 手工回显）
        assertEquals(SyncEngine.NOTICE_UNREADABLE, vm2.status.value.notice)

        // 同仓库重复保存：警告描述的是当前仓库的实况，不得清除
        vm2.saveAndTest().join()
        assertEquals("同仓库重复保存不清除（引擎状态流）", SyncEngine.NOTICE_UNREADABLE, settingsEngine.syncState.value.notice)
        assertEquals("同仓库重复保存不清除（状态卡）", SyncEngine.NOTICE_UNREADABLE, vm2.status.value.notice)

        // 换仓库：不可读两键已清 + 引擎状态复位 → 状态流与状态卡的警告均清空（否则到首次
        // 成功同步之前，角标 / 状态卡残留上一仓库的「云端存在无法读取的同步数据」）
        vm2.update { it.copy(url = "https://other.example.com/dav/") }
        vm2.saveAndTest().join()
        assertNull("引擎状态流复位", settingsEngine.syncState.value.notice)
        assertNull("SyncStatus.notice 清空", vm2.status.value.notice)
    }

    @Test
    fun syncNow_success_reflects_engine_last_ok_at() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.fillForm()
        vm.saveAndTest().join()
        assertEquals("连接成功", nextMessage()) // 先消费保存时的提示，避免断言吃到旧消息

        // 同步成功：状态卡「上次同步」必须与引擎状态的 lastOkAt 同源（KEY_LAST_SYNC_AT 只由引擎写）
        vm.syncNow().join()

        val lastOk = engine.syncState.value.lastOkAt
        assertNotNull("同步成功后引擎应有 lastOkAt", lastOk)
        assertEquals(lastOk, vm.status.value.lastSyncAt)
        assertNull(vm.status.value.error)
    }

    @Test
    fun status_notice_follows_engine_state_flow_both_directions() = runTest(dispatcher) {
        advanceUntilIdle()
        // 自动同步（防抖 / 6h 周期任务）不经 syncNow 的手工回显——SyncStatus.notice 只能靠
        // 订阅引擎状态流跟随。置位：会话结算发现已放弃文件仍在清单；清除：文件离开清单
        val pass = "notice-flow-口令".toCharArray()
        passStore.pass = pass
        val abandoned = "ops/0001-flow0000-0123456789abcdef.json.enc"
        fun manifestJson(shards: List<String>) = SyncJson.encodeToString(
            Manifest(
                shards = shards,
                devices = mapOf("dev-test" to 1L),
                passCheck = java.util.Base64.getEncoder()
                    .encodeToString(CryptoEngine.passCheckValue(pass, "wumi-manifest-passcheck-v1".toByteArray())),
            ),
        )
        backend.put(MANIFEST_PATH, CryptoEngine.encrypt(manifestJson(listOf(abandoned)).toByteArray(Charsets.UTF_8), pass), null)
        db.settingDao().put(SettingEntity(KEY_SYNC_URL, "https://dav.example.com/dav/"))
        db.settingDao().put(SettingEntity(KEY_ABANDONED_FILES, """["$abandoned"]"""))
        val settingsEngine = SyncEngine(db, { backend }, passStore, "dev-test", clock = { 1_234L }, settings = db.settingDao())
        val vm2 = SyncViewModel(settingDao = db.settingDao(), passStore = passStore, engine = settingsEngine, context = ApplicationProvider.getApplicationContext())
        vm2.status.first { it.configured } // 等 init 回填完成
        assertNull("初始无警告", vm2.status.value.notice)

        // 置位方向：直接驱动引擎会话（自动同步等价物），VM 未经任何手动入口
        assertEquals(SyncEngine.SyncResult.Success, settingsEngine.sync())
        advanceUntilIdle()
        assertEquals("引擎置位 → SyncStatus 跟随", SyncEngine.NOTICE_UNREADABLE, vm2.status.value.notice)

        // 清除方向：清单不再含该文件 → 会话结算清空 notice → SyncStatus 跟随清空
        backend.put(MANIFEST_PATH, CryptoEngine.encrypt(manifestJson(emptyList()).toByteArray(Charsets.UTF_8), pass), null)
        assertEquals(SyncEngine.SyncResult.Success, settingsEngine.sync())
        advanceUntilIdle()
        assertNull("引擎清空 → SyncStatus 跟随清空", vm2.status.value.notice)
    }

    @Test
    fun syncNow_notice_reports_snackbar_and_status_follows_engine() = runTest(dispatcher) {
        advanceUntilIdle()
        // 云端放一份清单，含一个已放弃的坏分片路径 → settings 装配的引擎会话成功即置 notice
        val pass = "notice-test-口令".toCharArray()
        passStore.pass = pass
        val abandoned = "ops/0001-deadbeef-0123456789abcdef.json.enc"
        val manifestJson = SyncJson.encodeToString(
            Manifest(
                shards = listOf(abandoned),
                devices = mapOf("dev-test" to 1L),
                // passCheck 盐与引擎 PASS_CHECK_SALT 同源（跨设备确定性校验值）
                passCheck = java.util.Base64.getEncoder()
                    .encodeToString(CryptoEngine.passCheckValue(pass, "wumi-manifest-passcheck-v1".toByteArray())),
            ),
        )
        backend.put(MANIFEST_PATH, CryptoEngine.encrypt(manifestJson.toByteArray(Charsets.UTF_8), pass), null)
        db.settingDao().put(SettingEntity(KEY_ABANDONED_FILES, """["$abandoned"]"""))

        val settingsEngine = SyncEngine(db, { backend }, passStore, "dev-test", clock = { 1_234L }, settings = db.settingDao())
        // URL 先落 settings：vm2 的 init 慢读回填表单，syncNow 的表单门禁确定性通过
        db.settingDao().put(SettingEntity(KEY_SYNC_URL, "https://dav.example.com/dav/"))
        val vm2 = SyncViewModel(settingDao = db.settingDao(), passStore = passStore, engine = settingsEngine, context = ApplicationProvider.getApplicationContext())
        vm2.syncConfig.first { it.url.isNotEmpty() } // 等 init 回填完成，避免与表单门禁竞态

        vm2.syncNow().join()
        assertEquals("同步完成，但云端存在无法读取的同步数据", vm2.message.first())
        // notice 经 init 的订阅跟随引擎状态流（唯一写者），在流上等待投递
        vm2.status.first { it.notice != null }
        assertEquals("SyncStatus.notice 跟随引擎状态", SyncEngine.NOTICE_UNREADABLE, vm2.status.value.notice)
        assertNull(vm2.status.value.error)

        // 刷新路径：新 VM 的 init 慢读也从引擎状态回显 notice
        val vm3 = SyncViewModel(settingDao = db.settingDao(), passStore = passStore, engine = settingsEngine, context = ApplicationProvider.getApplicationContext())
        vm3.status.first { it.notice != null }
        assertEquals(SyncEngine.NOTICE_UNREADABLE, vm3.status.value.notice)
    }

    @Test
    fun status_error_and_last_sync_follow_engine_state_for_auto_sync() = runTest(dispatcher) {
        advanceUntilIdle()
        // 实测发现（v0.4 冒烟 · 升级路径）：自动同步被版本门禁拦下后，首屏角标是红点，
        // 设置页状态卡却写着「同步已开启 / 上次同步 · …」——失败原因只在手动同步之后才出现。
        // 状态卡的失败原因与「上次同步」须随引擎状态流跟随（自动同步等价物：直接驱动引擎会话）
        val pass = "error-flow-口令".toCharArray()
        passStore.pass = pass
        fun manifestJson(repoVersion: Int) = SyncJson.encodeToString(
            Manifest(
                repoVersion = repoVersion,
                devices = mapOf("dev-test" to 1L),
                passCheck = java.util.Base64.getEncoder()
                    .encodeToString(CryptoEngine.passCheckValue(pass, "wumi-manifest-passcheck-v1".toByteArray())),
            ),
        )
        suspend fun putManifest(repoVersion: Int) =
            backend.put(MANIFEST_PATH, CryptoEngine.encrypt(manifestJson(repoVersion).toByteArray(Charsets.UTF_8), pass), null)
        db.settingDao().put(SettingEntity(KEY_SYNC_URL, "https://dav.example.com/dav/"))
        val settingsEngine = SyncEngine(db, { backend }, passStore, "dev-test", clock = { 1_234L }, settings = db.settingDao())
        val vm2 = SyncViewModel(settingDao = db.settingDao(), passStore = passStore, engine = settingsEngine, context = ApplicationProvider.getApplicationContext())
        vm2.status.first { it.configured } // 等 init 回填完成
        assertNull("初始无错误", vm2.status.value.error)

        // 失败方向：旧格式清单 → 版本门禁；VM 未经任何手动入口
        putManifest(1)
        assertEquals(
            SyncEngine.SyncResult.Failed("仓库格式过旧，请清空云端同步目录后重新同步"),
            settingsEngine.sync(),
        )
        vm2.status.first { it.error != null }
        assertEquals("自动同步失败 → 状态卡跟随显示原因", "仓库格式过旧，请清空云端同步目录后重新同步", vm2.status.value.error)

        // 成功方向：换成当前格式 → 错误清除，「上次同步」跟随引擎 lastOkAt
        putManifest(2)
        assertEquals(SyncEngine.SyncResult.Success, settingsEngine.sync())
        vm2.status.first { it.error == null && it.lastSyncAt != null }
        assertNull(vm2.status.value.error)
        assertEquals(settingsEngine.syncState.value.lastOkAt, vm2.status.value.lastSyncAt)

        // 离线方向：与手动同步的文案一致
        backend.fault = Fault.Offline
        assertEquals(SyncEngine.SyncResult.Offline, settingsEngine.sync())
        vm2.status.first { it.error != null }
        assertEquals("网络不可用", vm2.status.value.error)
        backend.fault = Fault.None
        assertEquals(SyncEngine.SyncResult.Success, settingsEngine.sync())
        vm2.status.first { it.error == null }
        assertNull(vm2.status.value.error)
    }
}
