package org.zero.wumi.ui.sync

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.data.local.entity.SettingEntity
import org.zero.wumi.di.KEY_LAST_SYNC_AT
import org.zero.wumi.di.KEY_SYNC_DAV_PASS
import org.zero.wumi.di.KEY_SYNC_URL
import org.zero.wumi.di.KEY_SYNC_USER
import org.zero.wumi.sync.backend.WebDavBackend
import org.zero.wumi.sync.crypto.PassStore
import org.zero.wumi.sync.engine.KEY_ABANDONED_FILES
import org.zero.wumi.sync.engine.KEY_CONSUMED_SHARDS
import org.zero.wumi.sync.engine.KEY_RECONCILE_PENDING
import org.zero.wumi.sync.engine.KEY_SEEN_SNAPSHOTS
import org.zero.wumi.sync.engine.KEY_UNREADABLE_FAILURES
import org.zero.wumi.sync.engine.SyncEngine
import org.zero.wumi.work.applyPeriodicSync
import javax.inject.Inject

/**
 * 同步设置页表单态：URL/账号/应用密码自 settings 回显（应用密码 v0.3 明文存储）；
 * 加密口令永不回显——[pass] 仅承载本次输入，[passStored] 为 true 时占位「已存储（留空不变）」。
 */
data class SyncFormState(
    val url: String = "",
    val user: String = "",
    val appPass: String = "",
    val pass: String = "",
    val passStored: Boolean = false,
)

/**
 * 状态卡数据：未配置 / 上次同步时间 / 最近一次同步失败原因（成功即清空）/ 不可读警告
 * （spec §4：云端存在已放弃的不可读文件）。失败原因、上次同步时间与警告三项都由 init 订阅
 * 引擎状态流跟随——自动同步之后同样新鲜；非失败态下追加显示警告。
 */
data class SyncStatus(
    val configured: Boolean = false,
    val lastSyncAt: Long? = null,
    val error: String? = null,
    val notice: String? = null,
)

/** 引擎状态流 → 状态卡的投影（[distinctUntilChanged] 的比较单位）。 */
private data class StatusMirror(
    val error: String?,
    val lastOkAt: Long?,
    val notice: String?,
)

/**
 * 同步设置页 ViewModel：代理「保存并测试连接 / 立即同步 / 断开并清除本机配置」。
 *
 * 后端不经本类构造——注入的 [SyncEngine] 持后端工厂，每次 sync/testConnection 按
 * settings 现场构造 WebDAV 后端（T8 修复），本类只负责把表单落库再触发引擎。
 * 操作结果经 [message] 单次事件回传 Snackbar；同步失败原因同时驻留 [status] 状态卡。
 * 保存/断开联动 WorkManager 6h 周期任务（Task 11）：配置存续即注册、断开即取消。
 */
@HiltViewModel
class SyncViewModel @Inject constructor(
    private val settingDao: SettingDao,
    private val passStore: PassStore,
    private val engine: SyncEngine,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val _form = MutableStateFlow(SyncFormState())

    /** 四字段表单（init 从 settings 读初始化；加密口令只回显「已存储」标记）。 */
    val syncConfig: StateFlow<SyncFormState> = _form.asStateFlow()

    private val _status = MutableStateFlow(SyncStatus())

    /** 状态卡（未配置 / 上次同步 · N 分钟前 / 失败原因）。 */
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    private val _busy = MutableStateFlow(false)

    /** 「保存并测试连接」「立即同步」进行中：按钮禁用。 */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _message = Channel<String>(Channel.BUFFERED)

    /** 一次性提示（连接/同步结果），由页面 Snackbar 消费。 */
    val message: Flow<String> = _message.receiveAsFlow()

    /** 用户已手动操作（保存/断开）：init 的慢读（挂起在 Room 真实线程）不得再覆盖其结果。 */
    private var userActed = false

    init {
        // 状态卡随引擎状态流跟随自动同步（防抖 / 6h 周期任务不经 syncNow 的手工回显）：
        // - notice：不可读警告（spec §4）——角标走引擎状态流本就实时，这里同步进状态卡；
        // - error：失败原因 / 离线文案。v0.4 冒烟（升级路径）实测：自动同步被版本门禁拦下后，
        //   首屏角标是红点，设置页却写着「同步已开启 / 上次同步 · …」，原因要点一次手动同步才出现；
        // - lastSyncAt：引擎 lastOkAt（KEY_LAST_SYNC_AT 只由引擎写，这里只做回显；引擎尚无值时
        //   保留 init 慢读出的历史值）。
        // 手动入口（syncNow）在会话返回时仍就地写一次同一事实——不依赖调度立即可见，与订阅不会漂移
        viewModelScope.launch {
            engine.syncState
                .map { state ->
                    StatusMirror(
                        error = when (state.phase) {
                            SyncEngine.Phase.FAILED -> state.reason
                            SyncEngine.Phase.OFFLINE -> "网络不可用"
                            else -> null
                        },
                        lastOkAt = state.lastOkAt,
                        notice = state.notice,
                    )
                }
                .distinctUntilChanged()
                .collect { m ->
                    _status.value = _status.value.copy(
                        lastSyncAt = m.lastOkAt ?: _status.value.lastSyncAt,
                        error = m.error,
                        notice = m.notice,
                    )
                }
        }
        viewModelScope.launch {
            val f = SyncFormState(
                url = settingDao.get(KEY_SYNC_URL).orEmpty(),
                user = settingDao.get(KEY_SYNC_USER).orEmpty(),
                appPass = settingDao.get(KEY_SYNC_DAV_PASS).orEmpty(),
                passStored = passStore.load() != null,
            )
            if (!userActed) {
                _form.value = f
                // error / notice 不在此回显（上面的订阅负责跟随引擎状态）；copy 保留订阅可能已写入的值；
                // lastSyncAt 取引擎尚无值时的历史记录（引擎 init 异步回填的也是同一来源）
                _status.value = _status.value.copy(
                    configured = f.url.isNotEmpty(),
                    lastSyncAt = _status.value.lastSyncAt ?: settingDao.get(KEY_LAST_SYNC_AT)?.toLongOrNull(),
                )
            }
        }
    }

    /** 表单字段更新（UI TextField onValueChange 直改对应字段）。 */
    fun update(transform: (SyncFormState) -> SyncFormState) {
        _form.value = transform(_form.value)
    }

    /**
     * 保存并测试连接：三键落 settings + 口令填了才存（留空不变）→ 引擎探测（后端按
     * 刚保存的 settings 现场构造）→ Snackbar 报告可达性。
     * 服务器地址或账号变了，说明换了一个仓库：上一个仓库的「上次同步」时间不再有意义，清掉以免状态卡误导；
     * 消费进度两键（consumedShards/seenSnapshots）与不可读文件两键（unreadableFailures/
     * abandonedFiles，spec §4）同样清除——上一个仓库的进度与文件可读性记录对新仓库没有意义
     * （坏文件重连后至多重新计 3 次即重新放弃），引擎状态流与状态卡的 notice 一并复位（上一
     * 仓库的警告残留到首次成功同步之前会误导）。对账义务键与 pushSeq **保留**：前者是对云端
     * 仓库的义务，与换库无关，履行完毕自行解除；后者是设备级单调计数（A0 加固），清掉后重连
     * 从头计数，片名唯一性就只剩随机后缀在兜底。
     */
    fun saveAndTest(): Job = viewModelScope.launch {
        userActed = true
        val f = _form.value
        if (f.url.isBlank() || f.user.isBlank() || f.appPass.isBlank()) {
            _message.send("请填写服务器地址、账号与应用密码")
            return@launch
        }
        _busy.value = true
        try {
            val newUrl = f.url.trim()
            val newUser = f.user.trim()
            // 换仓库判定按规范化后的地址比较（终审 A Minor 5）：仅尾斜杠或路径 `//` 写法不同
            // 是同一仓库，按原文串比较会误清进度键并全量重拉（LWW 幂等、无数据损失，仅浪费流量）
            val repoChanged =
                WebDavBackend.normalizeBaseUrl(settingDao.get(KEY_SYNC_URL).orEmpty()) != WebDavBackend.normalizeBaseUrl(newUrl) ||
                    settingDao.get(KEY_SYNC_USER).orEmpty() != newUser
            if (repoChanged) {
                settingDao.delete(KEY_LAST_SYNC_AT)
                settingDao.delete(KEY_CONSUMED_SHARDS)
                settingDao.delete(KEY_SEEN_SNAPSHOTS)
                settingDao.delete(KEY_UNREADABLE_FAILURES)
                settingDao.delete(KEY_ABANDONED_FILES)
                // 引擎状态流一并复位：上一仓库会话留下的 notice（角标 / 状态卡的「云端存在
                // 无法读取的同步数据」）随两键清除已失去事实依据，不复位会残留到新仓库首次
                // 成功同步之前（断开路径的 resetState 同理）
                engine.resetState()
                _status.value = _status.value.copy(lastSyncAt = null, error = null, notice = null)
            }
            settingDao.put(SettingEntity(KEY_SYNC_URL, newUrl))
            settingDao.put(SettingEntity(KEY_SYNC_USER, newUser))
            settingDao.put(SettingEntity(KEY_SYNC_DAV_PASS, f.appPass))
            if (f.pass.isNotEmpty()) {
                passStore.save(f.pass.toCharArray())
                _form.value = _form.value.copy(pass = "", passStored = true)
            }
            _status.value = _status.value.copy(configured = true)
            applyPeriodicSync(context, settingDao) // 配置存续 → 6h 周期任务入队（KEEP 幂等）
            _message.send(
                if (engine.testConnection()) "连接成功" else "连接失败，请检查地址、账号与应用密码",
            )
        } finally {
            _busy.value = false
        }
    }

    /**
     * 立即同步：引擎会话式同步（结果映射 Snackbar）；成功后从引擎状态回显最近同步时间与
     * 不可读警告（KEY_LAST_SYNC_AT 只由引擎写）。手动同步成功且警告非空时 Snackbar 额外
     * 提示一次（自动同步只靠角标与状态卡，不弹提示）。
     */
    fun syncNow(): Job = viewModelScope.launch {
        if (_form.value.url.isBlank()) {
            _message.send("请先保存同步配置")
            return@launch
        }
        _busy.value = true
        try {
            when (val r = engine.sync()) {
                is SyncEngine.SyncResult.Success -> {
                    // 引擎在 sync() 成功时已写 settings 并把时刻放进 syncState——此处只回显，不再写库；
                    // 就地写一次与 init 订阅相同的事实（会话返回即见，不依赖订阅的调度时机）
                    val notice = engine.syncState.value.notice
                    _status.value = _status.value.copy(lastSyncAt = engine.syncState.value.lastOkAt, error = null)
                    _message.send(if (notice != null) "同步完成，但云端存在无法读取的同步数据" else "同步完成")
                }
                is SyncEngine.SyncResult.Offline -> {
                    _status.value = _status.value.copy(error = "网络不可用")
                    _message.send("网络不可用，请检查网络后重试")
                }
                is SyncEngine.SyncResult.Failed -> {
                    _status.value = _status.value.copy(error = r.reason)
                    _message.send("同步失败：${r.reason}")
                }
                // 手动入口不会产生 Skipped（仅周期任务冷却门禁使用）；穷尽分支占位
                SyncEngine.SyncResult.Skipped -> Unit
            }
        } finally {
            _busy.value = false
        }
    }

    /**
     * 断开并清除本机配置：清同步四键 + 消费进度两键（consumedShards/seenSnapshots——重连同一
     * 仓库会全量重拉并对齐，进度留着只会误导）+ 不可读文件两键（unreadableFailures/
     * abandonedFiles——重连后重新计数，至多 3 次即重新放弃）+ 忘记口令 + 取消 6h 周期任务 +
     * 引擎状态复位（角标回隐藏）。**对账义务键（reconcilePending）与 pushSeq 不清**（spec
     * §1.7）：前者是对云端仓库的义务，断开重连后首个会话仍须对账，履行完毕自行解除；后者是
     * 设备级单调计数（A0 加固），清掉后重连从头计数，片名唯一性就只剩随机后缀在兜底。
     */
    fun disconnect(): Job = viewModelScope.launch {
        userActed = true
        settingDao.delete(KEY_SYNC_URL)
        settingDao.delete(KEY_SYNC_USER)
        settingDao.delete(KEY_SYNC_DAV_PASS)
        settingDao.delete(KEY_LAST_SYNC_AT)
        settingDao.delete(KEY_CONSUMED_SHARDS)
        settingDao.delete(KEY_SEEN_SNAPSHOTS)
        settingDao.delete(KEY_UNREADABLE_FAILURES)
        settingDao.delete(KEY_ABANDONED_FILES)
        passStore.clear()
        applyPeriodicSync(context, settingDao) // syncUrl 已清 → 周期任务取消
        engine.resetState()
        _form.value = SyncFormState()
        _status.value = SyncStatus()
        _message.send("已断开同步，云端数据不受影响")
    }
}
