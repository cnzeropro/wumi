package org.zero.wumi.time

import java.util.concurrent.atomic.AtomicLong
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.data.local.entity.SettingEntity
import javax.inject.Singleton

/** settings 键：时钟偏移毫秒数（[NowProvider.setOffset] 采样写入，重启后 [NowProvider.restore] 读回）。 */
const val KEY_CLOCK_OFFSET_MS = "clockOffsetMs"

/**
 * settings 键：时间源单调下限（上次 [NowProvider.now] 返回值，终审 I-1/I-3）。
 * 与 [KEY_CLOCK_OFFSET_MS] 同为本机态键：不入备份/导出，恢复备份、断开、换仓库时保留本机现值
 * （描述的是本机的钟，与本地数据无关）。
 */
const val KEY_NOW_FLOOR_MS = "nowFloorMs"

/**
 * 应用统一时间源：`now() = max(系统时间 + 时钟偏移, 上次返回值 + 1)`，**严格单调**。
 *
 * 偏移来自 WebDAV 服务器 `Date` 头采样：SyncEngine 会话内每个后端调用返回后记录
 * `(服务器时间, 本机收到时刻)` 样本，会话结束取最后样本调 [setOffset]（采样点紧贴
 * 响应，最后响应之后的收尾工作不计入偏移），使各设备写入的同步基因时间戳
 * （createdAt/updatedAt/queuedAt/rateUpdatedAt）对齐到同一把钟——否则时钟偏快的设备
 * 在 LWW 合并中「赢家通吃」。只校正同步基因时间戳，不校正业务时间
 * （交易的 `date` 是用户记账时刻，保持系统时间）。
 *
 * **为什么必须单调**：合并规则（[org.zero.wumi.sync.engine.MergeEngine]）把**同设备**的
 * 两次写入视为同一编辑流、按 updatedAt 时间序裁决（远端 ≥ 本地才采纳）。而偏移会变
 * （全新配置后的首次同步 0 → 实际偏移、换用时钟不同的服务器、钟漂校正）：设备钟比服务器
 * 快 X 时，偏移跳变后 X 内对同一条记录的再次编辑会拿到比前一次更小的 updatedAt——他机
 * 升序回放判旧版本胜、本机也在后续快照到达时被回滚，较新的编辑被静默撤销。单调下限使
 * now() 永不下穿上一次返回，该前提得以维持。
 *
 * **钟被回拨且未校正时的行为**：时间戳以每次 1ms 的步幅停在最后已知的好时间上，不倒退；
 * 下次成功会话重新采样偏移后，系统钟 + 偏移追上下限时自然恢复真实时间。下限跨重启闭环：
 * [setOffset] 里随偏移一并落盘、应用退到后台（[persistFloor]）再落一次、[restore] 读回。
 *
 * 未注入 [settingDao] 时偏移与下限只驻内存（测试直构造默认实例即此形态，偏移恒 0）；
 * 注入后持久化于 settings（[KEY_CLOCK_OFFSET_MS] / [KEY_NOW_FLOOR_MS]）。
 *
 * 构造参数可空导致 Dagger 无法决定注入语义，故类上不加 `@Inject`——装配走
 * SyncModule 的 `@Provides @Singleton`，生产环境恒注入带 dao 的单例。
 */
@Singleton
class NowProvider(
    private val settingDao: SettingDao? = null,
    private val systemClock: () -> Long = System::currentTimeMillis,
) {

    /** 时钟偏移毫秒数（server − 本机采样时刻）：会话线程写、各仓库线程读，@Volatile 保可见性。 */
    @Volatile
    private var offsetMs = 0L

    /**
     * 单调下限 = 上次 now() 的返回值；[Long.MIN_VALUE] 表示尚未取过（无从保护，也不落盘）。
     * AtomicLong + CAS 循环：多线程并发取时间时返回值仍严格递增（后到者重算至少再 +1）。
     */
    private val floor = AtomicLong(Long.MIN_VALUE)

    /** 当前时间：max(系统时间 + 偏移, 上次返回值 + 1)，严格大于上一次返回。 */
    fun now(): Long {
        while (true) {
            val last = floor.get()
            val next = maxOf(systemClock() + offsetMs, last + 1)
            if (floor.compareAndSet(last, next)) return next
        }
    }

    /** 当前偏移毫秒数（测试断言用）。 */
    fun offset(): Long = offsetMs

    /**
     * 采样写入偏移：`offset = serverTimeMs − sampledAtMs`。`serverTimeMs` 为响应 `Date`
     * 头换算的 epoch 毫秒（秒精度），`sampledAtMs` 为收到响应那一刻的本机时间——两者同一
     * 时刻相减即本机钟相对服务器钟的偏差；同时落 settings 供重启后读回。
     *
     * 落盘顺序：**先下限、再偏移**——两步之间被杀时下限仍在保护（重启 restore 后 now()
     * 不会穿透旧写入的时间戳）；反过来先落偏移则新偏移已生效而下限缺失，偏移向下跳变
     * 立即造成逆序。内存下限不动：偏移跳低后由它兜住后续取值。
     */
    suspend fun setOffset(serverTimeMs: Long, sampledAtMs: Long) {
        val offset = serverTimeMs - sampledAtMs
        persistFloor()
        offsetMs = offset
        settingDao?.put(SettingEntity(KEY_CLOCK_OFFSET_MS, offset.toString()))
    }

    /**
     * 把当前内存下限落盘（应用退到后台时调用）：系统钟在应用未运行期间被回拨（NITZ/NTP/
     * 手动校正），重启后 [restore] 读回下限，时间戳同样不会穿透退后台前的最后写入。
     */
    suspend fun persistFloor() {
        val last = floor.get()
        if (last == Long.MIN_VALUE) return // 尚未取过时间：无下限可落
        settingDao?.put(SettingEntity(KEY_NOW_FLOOR_MS, last.toString()))
    }

    /**
     * 启动时从 settings 读回：先取单调下限（与 [setOffset] 落盘顺序对应，偏移记录缺失时
     * 下限仍生效），且与内存下限取较大者——restore 不得调低已有保护（本进程已发出更高的
     * 时间戳时）。偏移语义不变：无记录保持 0（下次同步会重新采样校正）。
     */
    suspend fun restore() {
        settingDao?.get(KEY_NOW_FLOOR_MS)?.toLongOrNull()?.let { saved ->
            floor.getAndUpdate { cur -> maxOf(cur, saved) }
        }
        val saved = settingDao?.get(KEY_CLOCK_OFFSET_MS)?.toLongOrNull() ?: return
        offsetMs = saved
    }
}
