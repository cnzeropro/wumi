package org.zero.wumi.di

import android.content.Context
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
import org.zero.wumi.data.local.entity.SettingEntity
import java.util.UUID
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    private const val DB_NAME = "wumi.db"
    private const val DEVICE_ID_KEY = "deviceId"

    /** 设备身份的常态存取处（SharedPreferences）：读路径无任何数据库 I/O。 */
    private const val PREFS_NAME = "wumi-prefs"

    /**
     * deviceId：常态零库访问，仅首启/升级首启一次 bootstrap（spec §5.1 的 SP 化改造）。
     *
     * 设备身份迁入 SharedPreferences：绝大多数冷启动走「SP 有值直接返回」的微秒级路径，
     * 消除旧实现的每次冷启动 runBlocking 主线程库访问；SP 无值（全新安装或旧版升级后首启，
     * 一生一次）才走 bootstrap——用无 callback 的独立连接读 Room settings 的旧 deviceId
     * （读到即迁移身份），读不到则生成 UUIDv4。结果写回 SP，并在 bootstrap 连接仍打开时
     * 顺带删除 settings 表的 deviceId 键（迁移语义：该键此后只活在 SP，避免双真相源）。
     *
     * Dagger 依赖顺序（[db] 注入 @DeviceId）保证先 deviceId 后主库，注入方式与调用点不变。
     */
    @Provides
    @Singleton
    @DeviceId
    fun deviceId(@ApplicationContext ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.getString(DEVICE_ID_KEY, null)?.let { return it }
        // bootstrap 连接与主库打开同一个库文件，必须同样挂迁移：
        // 老用户升级后此处先开 version=1 的库，缺迁移会直接抛 IllegalStateException 崩在首启
        val bootstrap = Room.databaseBuilder(ctx, WumiDatabase::class.java, DB_NAME)
            .addMigrations(WumiDatabase.MIGRATION_1_2)
            .build()
        try {
            val deviceId = runBlocking {
                val dao = bootstrap.settingDao()
                val migrated = dao.get(DEVICE_ID_KEY)
                // 迁移语义：settings 表的 deviceId 键退役（无论是否读到旧值，新真相源都是 SP）
                dao.delete(DEVICE_ID_KEY)
                migrated ?: UUID.randomUUID().toString()
            }
            prefs.edit().putString(DEVICE_ID_KEY, deviceId).apply()
            return deviceId
        } finally {
            bootstrap.close()
        }
    }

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
