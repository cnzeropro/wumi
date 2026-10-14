package org.zero.wumi.ui.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.data.local.entity.SettingEntity
import org.zero.wumi.di.KEY_LAST_SYNC_AT
import org.zero.wumi.di.KEY_SYNC_DAV_PASS
import org.zero.wumi.di.KEY_SYNC_URL
import org.zero.wumi.di.KEY_SYNC_USER
import org.zero.wumi.sync.crypto.PassStore
import org.zero.wumi.sync.engine.SyncEngine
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

/** 状态卡数据：未配置 / 上次同步时间 / 最近一次同步失败原因（成功即清空）。 */
data class SyncStatus(
    val configured: Boolean = false,
    val lastSyncAt: Long? = null,
    val error: String? = null,
)

/**
 * 同步设置页 ViewModel：代理「保存并测试连接 / 立即同步 / 断开并清除本机配置」。
 *
 * 后端不经本类构造——注入的 [SyncEngine] 持后端工厂，每次 sync/testConnection 按
 * settings 现场构造 WebDAV 后端（T8 修复），本类只负责把表单落库再触发引擎。
 * 操作结果经 [message] 单次事件回传 Snackbar；同步失败原因同时驻留 [status] 状态卡。
 */
@HiltViewModel
class SyncViewModel @Inject constructor(
    private val settingDao: SettingDao,
    private val passStore: PassStore,
    private val engine: SyncEngine,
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

    init {
        viewModelScope.launch {
            _form.value = SyncFormState(
                url = settingDao.get(KEY_SYNC_URL).orEmpty(),
                user = settingDao.get(KEY_SYNC_USER).orEmpty(),
                appPass = settingDao.get(KEY_SYNC_DAV_PASS).orEmpty(),
                passStored = passStore.load() != null,
            )
            _status.value = SyncStatus(
                configured = _form.value.url.isNotEmpty(),
                lastSyncAt = settingDao.get(KEY_LAST_SYNC_AT)?.toLongOrNull(),
            )
        }
    }

    /** 表单字段更新（UI TextField onValueChange 直改对应字段）。 */
    fun update(transform: (SyncFormState) -> SyncFormState) {
        _form.value = transform(_form.value)
    }

    /**
     * 保存并测试连接：三键落 settings + 口令填了才存（留空不变）→ 引擎探测（后端按
     * 刚保存的 settings 现场构造）→ Snackbar 报告可达性。
     */
    fun saveAndTest(): Job = viewModelScope.launch {
        val f = _form.value
        if (f.url.isBlank() || f.user.isBlank() || f.appPass.isBlank()) {
            _message.send("请填写服务器地址、账号与应用密码")
            return@launch
        }
        _busy.value = true
        try {
            settingDao.put(SettingEntity(KEY_SYNC_URL, f.url.trim()))
            settingDao.put(SettingEntity(KEY_SYNC_USER, f.user.trim()))
            settingDao.put(SettingEntity(KEY_SYNC_DAV_PASS, f.appPass))
            if (f.pass.isNotEmpty()) {
                passStore.save(f.pass.toCharArray())
                _form.value = _form.value.copy(pass = "", passStored = true)
            }
            _status.value = _status.value.copy(configured = true)
            _message.send(
                if (engine.testConnection()) "连接成功" else "连接失败，请检查地址、账号与应用密码",
            )
        } finally {
            _busy.value = false
        }
    }

    /** 立即同步：引擎会话式同步（结果映射 Snackbar）；成功后写 settings 最近同步时间。 */
    fun syncNow(): Job = viewModelScope.launch {
        if (_form.value.url.isBlank()) {
            _message.send("请先保存同步配置")
            return@launch
        }
        _busy.value = true
        try {
            when (val r = engine.sync()) {
                is SyncEngine.SyncResult.Success -> {
                    val now = System.currentTimeMillis()
                    settingDao.put(SettingEntity(KEY_LAST_SYNC_AT, now.toString()))
                    _status.value = _status.value.copy(lastSyncAt = now, error = null)
                    _message.send("同步完成")
                }
                is SyncEngine.SyncResult.Offline -> {
                    _status.value = _status.value.copy(error = "网络不可用")
                    _message.send("网络不可用，请检查网络后重试")
                }
                is SyncEngine.SyncResult.Failed -> {
                    _status.value = _status.value.copy(error = r.reason)
                    _message.send("同步失败：${r.reason}")
                }
            }
        } finally {
            _busy.value = false
        }
    }

    /** 断开并清除本机配置：清同步四键 + 忘记口令（云端数据不受影响，UI 确认框已提示）。 */
    fun disconnect(): Job = viewModelScope.launch {
        settingDao.delete(KEY_SYNC_URL)
        settingDao.delete(KEY_SYNC_USER)
        settingDao.delete(KEY_SYNC_DAV_PASS)
        settingDao.delete(KEY_LAST_SYNC_AT)
        passStore.clear()
        _form.value = SyncFormState()
        _status.value = SyncStatus()
        _message.send("已断开同步，云端数据不受影响")
    }
}
