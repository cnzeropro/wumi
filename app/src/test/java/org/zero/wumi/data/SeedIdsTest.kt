package org.zero.wumi.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.zero.wumi.data.local.SeedIds
import org.zero.wumi.data.local.entity.CategoryType
import org.zero.wumi.util.uuid7

/**
 * 种子确定性 id（v0.4 spec §2）：跨设备对同一 (type, name)/(code) 派生出相同 id，
 * 同步合并天然幂等——根除「后接入设备出现两套默认分类」的根因。
 */
class SeedIdsTest {

    @Test
    fun deterministic_and_format_valid() {
        val a = SeedIds.category(CategoryType.EXPENSE, "餐饮")
        val b = SeedIds.category(CategoryType.EXPENSE, "餐饮")
        assertEquals(a, b)
        // 格式：seed- 前缀 + 32 个 hex（总长 37；Room TEXT 主键无形态约束，不取 UUID 形态）
        assertTrue(a.startsWith("seed-"))
        assertEquals(37, a.length)
        assertTrue(a.drop(5).all { it in "0123456789abcdef" })
        // 区分度：同名不同向、同向不同名均不同 id
        assertNotEquals(SeedIds.category(CategoryType.EXPENSE, "交通"), a)
        assertNotEquals(SeedIds.category(CategoryType.INCOME, "餐饮"), a)
        assertTrue(SeedIds.isSeedId(a))
        assertFalse(SeedIds.isSeedId(uuid7()))
    }

    @Test
    fun currency_ids_deterministic() {
        assertEquals(SeedIds.currency("USD"), SeedIds.currency("USD"))
        assertNotEquals(SeedIds.currency("USD"), SeedIds.currency("EUR"))
        assertTrue(SeedIds.isSeedId(SeedIds.currency("USD")))
    }
}
