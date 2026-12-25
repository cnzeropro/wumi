package org.zero.wumi.sync.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 503 退避纯函数（v0.4 Task 1）：递增防抖窗口 + 当日冷却门禁。 */
class BusyBackoffTest {
    @Test fun debounce_windows_escalate() {
        assertEquals(30_000L, SyncEngine.busyDebounceMs(0))
        assertEquals(60_000L, SyncEngine.busyDebounceMs(1))
        assertEquals(300_000L, SyncEngine.busyDebounceMs(2))
        assertEquals(300_000L, SyncEngine.busyDebounceMs(3))
    }
    @Test fun cooldown_after_three_within_24h() {
        val since = 1_000_000L
        assertTrue(SyncEngine.busyCooldownActive(3, since, since + 23 * 3_600_000L))
        assertFalse(SyncEngine.busyCooldownActive(2, since, since + 1000L))
        assertFalse(SyncEngine.busyCooldownActive(3, since, since + 24 * 3_600_000L + 1))
    }
}
