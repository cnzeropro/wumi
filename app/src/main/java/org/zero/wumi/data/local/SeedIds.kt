package org.zero.wumi.data.local

import java.security.MessageDigest

/**
 * 种子确定性 id（v0.4 spec §2）：跨设备对同一种子定义派生出相同 id，同步合并天然幂等。
 *
 * 此前各设备用 [org.zero.wumi.util.uuid7] 生成的种子 id 不同，后接入同步的设备会出现
 * 两套同 (name, type) 不同 id 的默认分类——LWW 按 id 分组视为两条记录无法合并。
 * 派生函数 `sha256("wumi-seed-v1:" + <身份>)` 对所有设备确定，身份只取定义本身
 * （分类 = (type, name)，币种 = ISO code），与设备/时间无关。
 *
 * 形态为 `seed-` + 32 hex（37 字符）：Room TEXT 主键无形态约束，不取 UUID 形态；
 * `seed-` 前缀同时充当「确定性种子 id」的判定标记（[isSeedId]）。
 */
object SeedIds {
    private const val PREFIX = "seed-"

    /** 分类种子确定性 id：kind = 0（支出）/ 1（收入），与 [org.zero.wumi.data.local.entity.CategoryType] 对应。 */
    fun category(type: Int, name: String): String = derive("cat:$type:$name")

    /** 币种种子确定性 id：以 ISO code 为身份。 */
    fun currency(code: String): String = derive("cur:$code")

    /** 是否确定性种子 id（前缀判定）：存量重映射据此排除已修复的行。 */
    fun isSeedId(id: String): Boolean = id.startsWith(PREFIX)

    /** SHA-256 派生：`wumi-seed-v1:<seed>` 摘要的 hex 前 32 字符，拼 `seed-` 前缀。 */
    private fun derive(seed: String): String {
        val d = MessageDigest.getInstance("SHA-256")
            .digest("wumi-seed-v1:$seed".toByteArray(Charsets.UTF_8))
        val hex = d.joinToString("") { "%02x".format(it) }.take(32)
        return PREFIX + hex
    }
}
