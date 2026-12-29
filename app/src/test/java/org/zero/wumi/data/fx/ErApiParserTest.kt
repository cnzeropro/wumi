package org.zero.wumi.data.fx

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ErApiParser 单测。
 *
 * 夹具取自 open.er-api.com `v6/latest/CNY` 的真实响应形态（2026-12-29 实取节选）：基准是 CNY，
 * `rates` 的含义是「1 CNY = ? 外币」——与 `CurrencyEntity.rateToBase`（1 外币 = ? CNY）互为倒数。
 * v0.2 的旧夹具按字段语义编造了数值（USD: 7.12），让「原样入库」的错误一直测不出来；真机上
 * 每次自动 / 手动拉取之后全部外币汇率都变成倒数（美元显示 0.149 而不是 6.69）。
 */
class ErApiParserTest {

    /** 真实响应形态的节选：含恒为 1 的 CNY、数值非法的条目，以及白名单里可能没有的币种。 */
    private val sample =
        """{"result":"success","base_code":"CNY","rates":{"CNY":1,"USD":0.149441,"JPY":24.299097,"EUR":0.140007,"AUD":0.229985,"BAD":-1,"XXX":0}}"""

    @Test fun parse_inverts_cny_base_quotes_into_foreign_to_cny() {
        // 1 / 0.149441 = 6.69160…；1 / 24.299097 = 0.0411538…；1 / 0.140007 = 7.14250…；1 / 0.229985 = 4.34811…
        val m = ErApiParser.parse(sample, setOf("USD", "JPY", "EUR", "AUD", "BAD", "XXX", "GBP"))
        assertEquals(mapOf("USD" to "6.6916", "JPY" to "0.0411538", "EUR" to "7.1425", "AUD" to "4.34811"), m)
    }

    @Test fun parse_excludes_non_whitelisted_and_invalid_codes() {
        // CNY（恒为 1，不是外币）不在白名单、GBP 响应里没有、BAD / XXX 数值非法 → 均不出现
        val m = ErApiParser.parse(sample, setOf("USD", "GBP", "BAD", "XXX"))
        assertEquals(mapOf("USD" to "6.6916"), m)
    }

    @Test fun parse_rejects_response_whose_base_is_not_cny() {
        // 基准不是 CNY 时「取倒数」的方向不成立：宁可一张不更新（保留旧汇率），也不能把方向错误的
        // 汇率写库并经同步扩散到其他设备
        val usdBase = """{"result":"success","base_code":"USD","rates":{"CNY":6.6916,"USD":1}}"""
        assertEquals(emptyMap<String, String>(), ErApiParser.parse(usdBase, setOf("USD")))
    }

    @Test fun parse_failure_returns_empty() {
        assertEquals(emptyMap<String, String>(), ErApiParser.parse("""{"result":"error"}""", setOf("USD")))
    }

    @Test fun parse_garbage_returns_empty() {
        assertEquals(emptyMap<String, String>(), ErApiParser.parse("not json", setOf("USD")))
    }
}
