package org.zero.wumi

import android.app.Application
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Configuration
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.data.repo.CurrencyRepository
import org.zero.wumi.sync.engine.SyncEngine
import org.zero.wumi.time.NowProvider
import org.zero.wumi.work.DailyBackupWorker
import org.zero.wumi.work.applyAutoSync
import org.zero.wumi.work.applyPeriodicSync
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@HiltAndroidApp
class WumiApplication : Application(), Configuration.Provider {

    @Inject
    lateinit var hiltWorkerFactory: HiltWorkerFactory

    @Inject
    lateinit var currencyRepo: CurrencyRepository

    @Inject
    lateinit var settingDao: SettingDao

    @Inject
    lateinit var syncEngine: SyncEngine

    @Inject
    lateinit var nowProvider: NowProvider

    /** 进程级作用域：启动期一次性注册用，随进程消亡，无需显式取消；未捕获异常仅记日志，不崩进程。 */
    private val appScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.e("WumiApp", "uncaught in appScope", e) },
    )

    // WorkManager 按需初始化（Manifest 已移除默认 InitializationProvider 注入），
    // 工厂换成 Hilt 提供的 HiltWorkerFactory 以支持 @HiltWorker 注入
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(hiltWorkerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        // 每日滚动备份（spec §9.2）：KEEP 策略——已有排期则保留，避免重复注册改期
        val request = PeriodicWorkRequestBuilder<DailyBackupWorker>(24, TimeUnit.HOURS)
            .build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            DailyBackupWorker.NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
        // 每周汇率拉取（v0.2，可关）：异步读开关后入队/取消，不阻塞 onCreate
        appScope.launch { applyAutoSync(this@WumiApplication, currencyRepo) }
        // 对时偏移读回（v0.4）：进程重启后 NowProvider 内存偏移归零，启动即恢复上次采样值，
        // 首次同步前的写入也用对时后的时间戳
        appScope.launch { nowProvider.restore() }
        // 6h 周期同步（v0.3 Task 11）：已配置（syncUrl 非空）才注册，断开即取消——fx 开关同款异步判定
        appScope.launch { applyPeriodicSync(this@WumiApplication, settingDao) }
        // 回前台防抖 5s 触发（引擎内再过「outbox 非空且已配置」门禁，未配置用户零打扰）；
        // 退后台把时间源单调下限落盘（终审 I-1）：系统钟在应用未运行期间被回拨，重启后
        // NowProvider.restore() 读回下限，时间戳也不会穿透退后台前的最后写入
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> syncEngine.scheduleSyncIfDirty(SyncEngine.FOREGROUND_DEBOUNCE_MS)
                    Lifecycle.Event.ON_STOP -> appScope.launch { nowProvider.persistFloor() }
                    else -> Unit
                }
            },
        )
    }
}
