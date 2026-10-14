package org.zero.wumi.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.sync.crypto.AndroidPassStore
import org.zero.wumi.sync.crypto.PassStore
import javax.inject.Singleton

/** v0.3 同步组件装配（T3 起，后续任务追加 SyncBackend/SyncEngine 等提供者）。 */
@Module
@InstallIn(SingletonComponent::class)
object SyncModule {
    /** Keystore 薄壳走默认参数（构造零 I/O，首次加解密才触 KeyStore），便于将来替换注入。 */
    @Provides
    @Singleton
    fun passStore(settingDao: SettingDao): PassStore = AndroidPassStore(settingDao)
}
