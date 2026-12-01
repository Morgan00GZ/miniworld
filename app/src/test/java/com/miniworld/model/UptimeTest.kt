package com.miniworld.model

import org.junit.Assert.assertEquals
import org.junit.Test

/** 挂机时长的显示规则（边界都在整分/整小时附近，最容易写错的就是这里）。 */
class UptimeTest {

    @Test
    fun zero_or_negative_is_dash() {
        assertEquals("—", Uptime.format(0))
        assertEquals("—", Uptime.format(-1))
    }

    @Test
    fun under_one_minute_shows_seconds() {
        assertEquals("5 秒", Uptime.format(5_000))
        assertEquals("59 秒", Uptime.format(59_999))
    }

    @Test
    fun under_one_hour_shows_minutes() {
        assertEquals("1 分钟", Uptime.format(60_000))
        assertEquals("59 分钟", Uptime.format(59 * 60_000L + 59_000L))
    }

    @Test
    fun exact_hour_omits_minutes() {
        assertEquals("1 小时", Uptime.format(3_600_000))
        assertEquals("12 小时", Uptime.format(12 * 3_600_000L))
    }

    @Test
    fun hours_and_minutes_are_both_shown() {
        assertEquals("1 小时 1 分", Uptime.format(3_660_000))
        assertEquals("6 小时 23 分", Uptime.format(6 * 3_600_000L + 23 * 60_000L))
    }

    @Test
    fun multi_day_still_uses_hours() {
        // 挂两天也写 48 小时，不引入"天"这一级：挂机很少超过一天，多一级反而要判断
        assertEquals("48 小时", Uptime.format(48 * 3_600_000L))
    }
}