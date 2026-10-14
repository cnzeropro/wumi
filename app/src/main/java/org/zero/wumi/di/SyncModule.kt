package org.zero.wumi.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.runBlocking
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.sync.backend.SyncBackend
import org.zero.wumi.sync.backend.WebDavBackend
import org.zero.wumi.sync.crypto.AndroidPassStore
import org.zero.wumi.sync.crypto.PassStore
import org.zero.wumi.sync.engine.SyncEngine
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

/** v0.3 同步组件装配（T3 起，后续任务追加 SyncBackend/SyncEngine 等提供者）。 */
@Module
@InstallIn(SingletonComponent::class)
object SyncModule {
    /** Keystore 薄壳走默认参数（构造零 I/O，首次加解密才触 KeyStore），便于将来替换注入。 */
    @Provides
    @Singleton
    fun passStore(settingDao: SettingDao): PassStore = AndroidPassStore(settingDao)

    /**
     * WebDAV 后端：服务器地址/账号/应用密码取自 settings（同步设置页 T10 写入）。
     *
     * 未配置时三值为空串——构造不失败（无网络 I/O），首次 sync/testConnection 才报
     * 不可达；UI 侧（T10）以配置完整性门禁入口。设置读取用 runBlocking 同步化
     * （[DatabaseModule.deviceId] 同款先例，Provider 无挂起上下文）。
     */
    @Provides
    @Singleton
    fun syncBackend(settingDao: SettingDao): SyncBackend = runBlocking {
        WebDavBackend(
            baseUrl = settingDao.get(KEY_SYNC_URL).orEmpty(),
            user = settingDao.get(KEY_SYNC_USER).orEmpty(),
            pass = settingDao.get(KEY_SYNC_DAV_PASS).orEmpty(),
        )
    }

    @Provides
    @Singleton
    fun syncEngine(
        db: WumiDatabase,
        backend: SyncBackend,
        passStore: PassStore,
        @DeviceId deviceId: String,
    ): SyncEngine = SyncEngine(db, backend, passStore, deviceId)
}
