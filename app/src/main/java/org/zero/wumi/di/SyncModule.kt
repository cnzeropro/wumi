package org.zero.wumi.di

import android.util.Log
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.sync.backend.WebDavBackend
import org.zero.wumi.sync.crypto.AndroidPassStore
import org.zero.wumi.sync.crypto.PassStore
import org.zero.wumi.sync.engine.SyncEngine
import org.zero.wumi.time.NowProvider
import javax.inject.Singleton

/** settings 键：WebDAV 服务器地址（如 `https://dav.jianguoyun.com/dav`）。 */
const val KEY_SYNC_URL = "syncUrl"

/** settings 键：WebDAV 账号。 */
const val KEY_SYNC_USER = "syncUser"

/**
 * settings 键：WebDAV 应用密码。刻意不叫 `syncPassEnc`——该键已被
 * [AndroidPassStore.KEY_SYNC_PASS_ENC]（加密口令，Keystore 密文）占用；
 * 应用密码明文存储是 v0.3 简化，升级加密属 T10+ 范畴。
 */
const val KEY_SYNC_DAV_PASS = "syncDavPass"

/** settings 键：最近一次成功同步的时间戳（epochMillis，同步设置页状态卡「上次同步」）。 */
const val KEY_LAST_SYNC_AT = "lastSyncAt"

/** v0.3 同步组件装配（T3 起，后续任务追加 SyncBackend/SyncEngine 等提供者）。 */
@Module
@InstallIn(SingletonComponent::class)
object SyncModule {
    /** Keystore 薄壳走默认参数（构造零 I/O，首次加解密才触 KeyStore），便于将来替换注入。 */
    @Provides
    @Singleton
    fun passStore(settingDao: SettingDao): PassStore = AndroidPassStore(settingDao)

    /**
     * 进程级协程作用域（Task 11）：同步引擎的防抖调度与状态流初始化驻留其间，随进程消亡。
     * 与 WumiApplication.appScope 区分用途——后者只管启动期一次性注册；未捕获异常仅记日志不崩进程。
     */
    @Provides
    @Singleton
    @ApplicationScope
    fun applicationScope(): CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.e("AppScope", "uncaught in application scope", e) },
    )

    /**
     * 无凭据基础 HTTP 客户端（进程级单例）：连接池与线程池全局共享，所有 WebDAV 后端
     * 实例经 `newBuilder` 派生各自凭据的客户端——避免每次 sync/testConnection 现场构造
     * 后端时重复建池。超时基准见 [WebDavBackend.defaultBaseClient]。
     */
    @Provides
    @Singleton
    fun baseClient(): OkHttpClient = WebDavBackend.defaultBaseClient()

    /**
     * 应用统一时间源（进程级单例，v0.4）：各仓库的同步基因时间戳经其对时——偏移由引擎
     * 会话结束处从 WebDAV `Date` 头采样写入并持久化 settings。构造参数可空导致 Dagger
     * 无法决定注入语义，故此处 @Provides（类上无 @Inject）。
     */
    @Provides
    @Singleton
    fun nowProvider(settingDao: SettingDao): NowProvider = NowProvider(settingDao)

    /**
     * 同步引擎（单例，**不绑定后端**）：WebDAV 后端由引擎的后端工厂在每次
     * sync/testConnection 时按 settings **现场构造**（T8 审查 Important 2 修复——原先的
     * `@Singleton` backend 在进程启动时冻结 settings 快照，设置页保存新配置后旧凭据
     * 一直用到重启；工厂化让保存即时生效）。工厂体在 [webDavBackendFactory]（internal，
     * 供单测钉住「共享 baseClient 连接池」与「凭据按当次 settings 现读」两条装配不变式）。
     *
     * 未配置时三值为空串——构造不失败（无网络 I/O），首次 sync/testConnection 才报
     * 不可达；UI 侧（T10）以配置完整性门禁入口。
     *
     * scope/settings 装配（Task 11）：引擎即状态流与防抖调度的宿主（@Singleton 保证全局
     * 唯一，不另设 SyncStatusHolder）；settings 直读最近同步时间与配置门禁。
     */
    @Provides
    @Singleton
    fun syncEngine(
        db: WumiDatabase,
        passStore: PassStore,
        @DeviceId deviceId: String,
        settingDao: SettingDao,
        @ApplicationScope scope: CoroutineScope,
        baseClient: OkHttpClient,
        nowProvider: NowProvider,
    ): SyncEngine = SyncEngine(
        db,
        backendFactory = webDavBackendFactory(baseClient, settingDao),
        passStore = passStore,
        deviceId = deviceId,
        scope = scope,
        settings = settingDao,
        nowProvider = nowProvider,
    )

    /**
     * 后端工厂（终审 I-1 测试缺口，spec §7）：每次 create 按**当次** settings 现读凭据
     * （保存新配置即生效，不回退），并把 [baseClient] 传入构造——backend 内部经 `newBuilder`
     * 派生，连接池/线程池随基础客户端全局共享。internal 供单测直接断言两条不变式；
     * 变异（各自 defaultBaseClient() / 不传 baseClient）会让池共享用例变红。
     */
    internal fun webDavBackendFactory(baseClient: OkHttpClient, settingDao: SettingDao): suspend () -> WebDavBackend = {
        WebDavBackend(
            baseUrl = settingDao.get(KEY_SYNC_URL).orEmpty(),
            user = settingDao.get(KEY_SYNC_USER).orEmpty(),
            pass = settingDao.get(KEY_SYNC_DAV_PASS).orEmpty(),
            baseClient = baseClient,
        )
    }
}
