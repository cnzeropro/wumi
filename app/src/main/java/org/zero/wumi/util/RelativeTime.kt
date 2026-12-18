package org.zero.wumi.util

private const val MINUTE = 60_000L
private const val HOUR = 3_600_000L
private const val DAY = 86_400_000L

/**
 * 中文相对时间：「刚刚 / N 分钟前 / N 小时前 / N 天前」。
 *
 * 不用系统 [android.text.format.DateUtils]：它跟随系统语言输出（英文系统下是 "0 minutes ago"），
 * 而本应用约定界面全中文、与系统语言无关。纯函数，便于单测。
 *
 * @param timeMillis 目标时刻（epoch 毫秒）
 * @param nowMillis 当前时刻（epoch 毫秒），默认取系统时间；目标时刻晚于它（时钟偏移）时按「刚刚」处理
 */
fun relativeTimeCn(timeMillis: Long, nowMillis: Long = System.currentTimeMillis()): String {
    val diff = nowMillis - timeMillis
    return when {
        diff < MINUTE -> "刚刚"
        diff < HOUR -> "${diff / MINUTE} 分钟前"
        diff < DAY -> "${diff / HOUR} 小时前"
        else -> "${diff / DAY} 天前"
    }
}
