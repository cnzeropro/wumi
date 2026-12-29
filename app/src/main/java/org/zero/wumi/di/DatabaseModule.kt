package org.zero.wumi.di

import android.content.Context
import android.content.SharedPreferences
import androidx.room.Room
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.runBlocking
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.WumiDbCallback
import org.zero.wumi.data.local.dao.AccountDao
import org.zero.wumi.data.local.dao.CategoryDao
import org.zero.wumi.data.local.dao.CurrencyDao
import org.zero.wumi.data.local.dao.OutboxDao
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.data.local.dao.TransactionDao
import java.util.UUID
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    /** 测试需以同名文件库预置/核验旧键，internal 防字面量漂移。 */
    internal const val DB_NAME = "wumi.db"

    private const val DEVICE_ID_KEY = "deviceId"

    /** 设备身份的常态存取处（SharedPreferences）：读路径无任何数据库 I/O。测试需同名访问，internal。 */
    internal const val PREFS_NAME = "wumi-prefs"

    /**
     * deviceId：常态零库访问，仅首启/升级首启一次 bootstrap（spec §5.1 的 SP 化改造）。
     *
     * 设备身份迁入 SharedPreferences：绝大多数冷启动走「SP 有值直接返回」的微秒级路径，
     * 消除旧实现的每次冷启动 runBlocking 主线程库访问；SP 无值（全新安装或旧版升级后首启，
     * 一生一次）才走 bootstrap——用无 callback 的独立连接读 Room settings 的旧 deviceId，
     * 决策与落盘统一在 [migrateDeviceId]（internal 测试缝，供 Robolectric 直调钉住顺序）。
     *
     * 迁移窗口根治：先**同步** commit() 把身份落盘 SP，再删 settings 的旧键——两步之间
     * 任意时刻被杀，SP 都已持有身份，不会退化为新设备；残留的旧键无害（deviceId 本就是
     * 备份排除的本机态键，下次启动 SP 命中直接返回）。
     *
     * Dagger 依赖顺序（[db] 注入 @DeviceId）保证先 deviceId 后主库，注入方式与调用点不变。
     */
    @Provides
    @Singleton
    @DeviceId
    fun deviceId(@ApplicationContext ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val fromPrefs = prefs.getString(DEVICE_ID_KEY, null)
        if (fromPrefs != null) return fromPrefs
        // bootstrap 连接与主库打开同一个库文件，必须同样挂迁移：
        // 老用户升级后此处先开 version=1 的库，缺迁移会直接抛 IllegalStateException 崩在首启
        val bootstrap = Room.databaseBuilder(ctx, WumiDatabase::class.java, DB_NAME)
            .addMigrations(WumiDatabase.MIGRATION_1_2)
            .build()
        try {
            return runBlocking { migrateDeviceId(prefs, bootstrap.settingDao()) }
        } finally {
            bootstrap.close()
        }
    }

    /**
     * 迁移一步（测试缝，终审 I-2）：解析身份（纯函数 [resolveDeviceId]）→ 同步 commit()
     * 落盘 SP → 成功后才删 Room 旧键。**顺序不可换**：先删键后落盘（或改异步 apply()）
     * 的窗口内被杀会让身份两边都不在，下次启动退化为新设备（设备重新注册、LWW 作者切换）。
     * internal 供单测以 commit() 返回 false 的假 SP 断言「抛既有异常且删键未执行」。
     */
    internal suspend fun migrateDeviceId(prefs: SharedPreferences, settingDao: SettingDao): String {
        val resolved = resolveDeviceId(prefs.getString(DEVICE_ID_KEY, null), settingDao.get(DEVICE_ID_KEY)) {
            UUID.randomUUID().toString()
        }
        // 同步 commit()（迁移路径一生一次，同步写的代价可接受）：失败即崩不得静默继续，
        // 否则身份两边都不落，下次启动必然变成新设备
        check(prefs.edit().putString(DEVICE_ID_KEY, resolved).commit()) {
            "Failed to persist deviceId to SharedPreferences (key=$DEVICE_ID_KEY)"
        }
        // SP 已持有身份后才退役旧键：顺序不可换（见上 KDoc 迁移窗口根治）
        settingDao.delete(DEVICE_ID_KEY)
        return resolved
    }

    /**
     * 设备身份的迁移决策（纯函数，便于单测）：SP 已有 → 沿用；否则取数据库里的旧身份（升级迁移）；
     * 都没有 → 新生成。返回值即应写入 SP 并对外提供的 deviceId。
     */
    internal fun resolveDeviceId(fromPrefs: String?, legacyFromSettings: String?, generate: () -> String): String =
        fromPrefs ?: legacyFromSettings ?: generate()

    /** 主库：依赖顺序保证已持有 deviceId，再建库并挂上种子 callback。 */
    @Provides
    @Singleton
    fun db(@ApplicationContext ctx: Context, @DeviceId deviceId: String): WumiDatabase =
        Room.databaseBuilder(ctx, WumiDatabase::class.java, DB_NAME)
            .addMigrations(WumiDatabase.MIGRATION_1_2)
            .addCallback(WumiDbCallback(deviceId))
            .build()

    @Provides
    fun accountDao(db: WumiDatabase): AccountDao = db.accountDao()

    @Provides
    fun categoryDao(db: WumiDatabase): CategoryDao = db.categoryDao()

    @Provides
    fun transactionDao(db: WumiDatabase): TransactionDao = db.transactionDao()

    @Provides
    fun outboxDao(db: WumiDatabase): OutboxDao = db.outboxDao()

    @Provides
    fun settingDao(db: WumiDatabase): SettingDao = db.settingDao()

    @Provides
    fun currencyDao(db: WumiDatabase): CurrencyDao = db.currencyDao()
}
