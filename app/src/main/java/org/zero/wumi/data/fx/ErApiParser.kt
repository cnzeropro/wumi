package org.zero.wumi.data.fx

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * open.er-api.com `v6/latest/CNY` 响应解析：只取白名单币种，非法值跳过。
 *
 * **报价方向**：接口以 CNY 为基准，`rates` 的含义是「1 CNY = ? 外币」；而本应用存的
 * `CurrencyEntity.rateToBase` 是「1 外币 = ? CNY」（换算 = 外币金额 × rateToBase）——两者
 * 互为倒数，这里必须取倒数。v0.2 的实现原样入库，真机上每次拉取（每周自动 / 手动）之后全部
 * 外币汇率都变成倒数：美元显示 0.149 而不是 6.69，外币金额折算本位币全错，并经同步扩散到
 * 其他设备（2026-12-29 真机实测发现）。
 *
 * 基准校验：`base_code` 不是 CNY 时直接放弃本次响应——此时「取倒数」的方向不再成立，
 * 宁可一张不更新（保留旧汇率），也不能把方向错误的汇率写库。
 */
object ErApiParser {

    /** 取倒数后的报价精度：6 位有效数字（HALF_UP）。够换算用，又不至于把界面上的汇率拉成一长串。 */
    private val QUOTE_PRECISION = MathContext(6, RoundingMode.HALF_UP)

    fun parse(json: String, allowed: Set<String>): Map<String, String> = runCatching {
        val root = Json.parseToJsonElement(json).jsonObject
        if (root["result"]?.jsonPrimitive?.contentOrNull != "success") return emptyMap()
        if (root["base_code"]?.jsonPrimitive?.contentOrNull != "CNY") return emptyMap()
        val rates = root["rates"]?.jsonObject ?: return emptyMap()
        rates.mapNotNull { (code, v) ->
            if (code !in allowed) return@mapNotNull null
            val s = runCatching { v.jsonPrimitive.content }.getOrNull() ?: return@mapNotNull null
            val d = runCatching { BigDecimal(s) }.getOrNull() ?: return@mapNotNull null
            if (d <= BigDecimal.ZERO) return@mapNotNull null
            code to BigDecimal.ONE.divide(d, QUOTE_PRECISION).stripTrailingZeros().toPlainString()
        }.toMap()
    }.getOrDefault(emptyMap())
}
