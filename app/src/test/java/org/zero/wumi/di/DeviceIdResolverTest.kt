package org.zero.wumi.di

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设备身份迁移决策的纯函数单测（Task 5 Minor 2）：SP 优先 → 数据库旧值（升级不丢身份）→
 * 新生成。纯 JVM，不涉 Android 类；generate 以布尔标记断言是否被调用（无内建 verify）。
 */
class DeviceIdResolverTest {
    @Test
    fun resolve_prefs_hit_returns_prefs_and_skips_generate() {
        var generated = false
        val id = DatabaseModule.resolveDeviceId("from-prefs", "legacy") { generated = true; "new-id" }
        assertEquals("from-prefs", id)
        assertFalse("SP 已有值时不得生成新身份", generated)
    }

    @Test
    fun resolve_legacy_migrates_without_generating() {
        var generated = false
        val id = DatabaseModule.resolveDeviceId(null, "legacy") { generated = true; "new-id" }
        assertEquals("legacy", id)
        // 核心语义：升级迁移读到旧身份必须沿用，不得生成新身份（否则云端身份断裂）
        assertFalse("旧值存在时不得生成新身份", generated)
    }

    @Test
    fun resolve_both_empty_generates_new_id() {
        var generated = false
        val id = DatabaseModule.resolveDeviceId(null, null) { generated = true; "new-id" }
        assertEquals("new-id", id)
        assertTrue("两源皆空时必须生成新身份", generated)
    }
}
