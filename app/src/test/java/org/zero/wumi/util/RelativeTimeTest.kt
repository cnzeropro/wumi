package org.zero.wumi.util

import org.junit.Assert.assertEquals
import org.junit.Test

class RelativeTimeTest {
    private val t = 1_700_000_000_000L
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour

    @Test
    fun under_one_minute_is_just_now() {
        assertEquals("刚刚", relativeTimeCn(t, t))
        assertEquals("刚刚", relativeTimeCn(t, t + minute - 1))
    }

    @Test
    fun minutes_and_hours() {
        assertEquals("1 分钟前", relativeTimeCn(t, t + minute))
        assertEquals("59 分钟前", relativeTimeCn(t, t + 59 * minute))
        assertEquals("1 小时前", relativeTimeCn(t, t + hour))
        assertEquals("23 小时前", relativeTimeCn(t, t + 23 * hour))
    }

    @Test
    fun days() {
        assertEquals("1 天前", relativeTimeCn(t, t + day))
        assertEquals("3 天前", relativeTimeCn(t, t + 3 * day + 5 * hour))
    }

    @Test
    fun clock_skew_into_future_falls_back_to_just_now() {
        assertEquals("刚刚", relativeTimeCn(t, t - 5_000))
    }
}
