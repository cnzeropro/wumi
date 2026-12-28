package org.zero.wumi.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.di.KEY_SYNC_URL
import org.zero.wumi.sync.engine.SyncEngine

/** 6h 周期自动同步（v0.3，充电+联网约束）：失败不重试堆积，等下个周期（与 fx 同策略）。 */
@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted ctx: Context,
    @Assisted params: WorkerParameters,
    private val engine: SyncEngine,
    private val settingDao: SettingDao,
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        // 断开后残留的排期：静默成功不发起（WorkerManager 层取消由 applyPeriodicSync 负责）
        if (settingDao.get(KEY_SYNC_URL).isNullOrBlank()) return Result.success()
        return try {
            // 走周期专用入口：503 当日冷却中静默跳过（Skipped）——直调 sync() 会绕过冷却门禁，
            // 服务端限流期间每天仍多撞 4 次（6h 周期）；手动同步不受影响
            engine.syncForPeriodic()
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.success() // 引擎已把失败收敛为结果并落状态流；周期任务不重试堆积
        }
    }

    companion object {
        /** 唯一周期任务名：重复注册以 KEEP 策略幂等。 */
        const val WORK_NAME = "sync-6h"
    }
}

/** 6h 周期同步请求：需联网且充电中（夜间充电窗口自然覆盖，白天不耗电不打扰）。 */
private fun sync6hRequest(): PeriodicWorkRequest =
    PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS)
        .setConstraints(
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresCharging(true)
                .build(),
        )
        .build()

/** 按配置状态入队/取消 6h 周期同步（仅 syncUrl 非空才注册，断开即取消）。须在协程内调用（读配置是 suspend）。 */
suspend fun applyPeriodicSync(context: Context, settingDao: SettingDao) {
    val wm = WorkManager.getInstance(context)
    if (settingDao.get(KEY_SYNC_URL).isNullOrBlank()) {
        wm.cancelUniqueWork(SyncWorker.WORK_NAME)
    } else {
        wm.enqueueUniquePeriodicWork(SyncWorker.WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, sync6hRequest())
    }
}
