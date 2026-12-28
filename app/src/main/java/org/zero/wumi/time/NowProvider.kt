package org.zero.wumi.time

import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.data.local.entity.SettingEntity
import javax.inject.Singleton

/** settings 键：时钟偏移毫秒数（[NowProvider.setOffset] 采样写入，重启后 [NowProvider.restore] 读回）。 */
const val KEY_CLOCK_OFFSET_MS = "clockOffsetMs"

/**
 * 应用统一时间源：`now() = 系统时间 + 时钟偏移`。
 *
 * 偏移来自 WebDAV 服务器 `Date` 头采样：SyncEngine 会话内每个后端调用返回后记录
 * `(服务器时间, 本机收到时刻)` 样本，会话结束取最后样本调 [setOffset]（采样点紧贴
 * 响应，最后响应之后的收尾工作不计入偏移），使各设备写入的同步基因时间戳
 * （createdAt/updatedAt/queuedAt/rateUpdatedAt）对齐到同一把钟——否则时钟偏快的设备
 * 在 LWW 合并中「赢家通吃」。只校正同步基因时间戳，不校正业务时间
 * （交易的 `date` 是用户记账时刻，保持系统时间）。
 *
 * 未注入 [settingDao] 时偏移只驻内存（测试直构造默认实例即此形态，偏移恒 0）；
 * 注入后持久化于 settings `clockOffsetMs`，进程重启经 [restore] 读回。
 *
 * 构造参数可空导致 Dagger 无法决定注入语义，故类上不加 `@Inject`——装配走
 * SyncModule 的 `@Provides @Singleton`，生产环境恒注入带 dao 的单例。
 */
@Singleton
class NowProvider(private val settingDao: SettingDao? = null) {

    /** 时钟偏移毫秒数（server − 本机采样时刻）：会话线程写、各仓库线程读，@Volatile 保可见性。 */
    @Volatile
    private var offsetMs = 0L

    /** 当前时间：系统时间 + 偏移。未采样（偏移 0）时与系统时间一致。 */
    fun now(): Long = System.currentTimeMillis() + offsetMs

    /** 当前偏移毫秒数（测试断言用）。 */
    fun offset(): Long = offsetMs

    /**
     * 采样写入偏移：`offset = serverTimeMs − sampledAtMs`。`serverTimeMs` 为响应 `Date`
     * 头换算的 epoch 毫秒（秒精度），`sampledAtMs` 为收到响应那一刻的本机时间——两者同一
     * 时刻相减即本机钟相对服务器钟的偏差；同时落 settings 供重启后读回。
     */
    suspend fun setOffset(serverTimeMs: Long, sampledAtMs: Long) {
        val offset = serverTimeMs - sampledAtMs
        offsetMs = offset
        settingDao?.put(SettingEntity(KEY_CLOCK_OFFSET_MS, offset.toString()))
    }

    /** 启动时从 settings 读回偏移；无记录或值非法保持 0（下次同步会重新采样校正）。 */
    suspend fun restore() {
        val saved = settingDao?.get(KEY_CLOCK_OFFSET_MS)?.toLongOrNull() ?: return
        offsetMs = saved
    }
}
