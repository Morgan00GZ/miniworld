package com.miniworld.window

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 掉线记账的状态机。
 *
 * 这些规则以前直接摊在 `WorkbenchController` 里，只能靠真机"把游戏杀掉看它自己起不起来"来验证。
 * 现在每条都能在这里钉死 —— 尤其是两个踩过坑的数字：三拍才算掉线、两次重开之间至少隔 10 秒。
 */
class DropTrackerTest {

    private val key = "com.example.game#0"

    /** 连续 [n] 拍找不到任务；返回最后一拍的决定。 */
    private fun DropTracker.missTimes(
        n: Int,
        startNow: Long = 0L,
        canRelaunch: Boolean = true,
        busy: Boolean = false
    ): DropTracker.Missing {
        var last = DropTracker.Missing()
        repeat(n) { i ->
            last = onMissing(key, "示例应用", startNow + i * 1_000L, canRelaunch) { busy }
        }
        return last
    }

    @Test
    fun lost_needs_three_consecutive_misses() {
        val t = DropTracker()
        assertFalse(t.missTimes(1).justLost)
        assertFalse(t.missTimes(1).justLost)          // 第 2 拍：累计 2，仍不算
        val third = t.missTimes(1)                    // 第 3 拍
        assertTrue(third.justLost)
        assertEquals(3, third.lostTicks)
    }

    @Test
    fun lost_is_reported_only_once() {
        val t = DropTracker()
        assertFalse(t.missTimes(2).justLost)
        assertTrue(t.missTimes(1).justLost)
        // 第 4、5 拍：已经记过掉线，不该再"刚掉线"一次（否则界面会反复闪）
        assertFalse(t.missTimes(1).justLost)
        assertFalse(t.missTimes(1).justLost)
    }

    @Test
    fun present_clears_everything_and_reports_recovery() {
        val t = DropTracker()
        t.missTimes(3)
        assertTrue(t.hasLost())
        assertEquals(listOf("示例应用"), t.lostLabels())

        assertTrue(t.onPresent(key))                  // 从掉线回来，要通知界面
        assertFalse(t.hasLost())
        assertFalse(t.onPresent(key))                 // 本来就没掉线，不重复通知
    }

    @Test
    fun present_resets_miss_counter() {
        val t = DropTracker()
        t.missTimes(2)                                // 差一拍就掉线
        t.onPresent(key)
        // 计数必须清零，否则下一次两拍就会误判
        assertFalse(t.missTimes(1).justLost)
        assertFalse(t.missTimes(1).justLost)
        assertTrue(t.missTimes(1).justLost)
    }

    @Test
    fun relaunch_fires_once_lost_and_idle() {
        val t = DropTracker()
        assertEquals(null, t.missTimes(2).relaunchTry)   // 还没掉线
        assertEquals(1, t.missTimes(1).relaunchTry)      // 第 3 拍：掉线 + 第一次重开
    }

    @Test
    fun busy_elsewhere_suppresses_relaunch_and_warns_only_once() {
        val t = DropTracker()
        // 前两拍还没掉线，什么决定都不该有
        t.missTimes(2, busy = true)
        // 第 3 拍：判掉线，但用户正在用别的应用 —— 不抢前台，且首次提醒
        val lost = t.missTimes(1, busy = true)
        assertTrue(lost.justLost)
        assertEquals(null, lost.relaunchTry)
        assertTrue(lost.suppressFirstTime)
        // 后续拍不重复刷日志，也始终不重开
        assertFalse(t.missTimes(1, busy = true).suppressFirstTime)
        assertEquals(null, t.missTimes(1, busy = true).relaunchTry)
    }

    @Test
    fun busy_elsewhere_is_evaluated_only_after_lost() {
        // busyElsewhere 要解析一份 dump，前两拍还没判掉线时不该白算
        var calls = 0
        val t = DropTracker()
        t.onMissing(key, "示例应用", 0L, true) { calls++; false }
        t.onMissing(key, "示例应用", 1L, true) { calls++; false }
        assertEquals(0, calls)
        t.onMissing(key, "示例应用", 2L, true) { calls++; false }
        assertEquals(1, calls)
    }

    @Test
    fun relaunch_waits_for_the_grace_period() {
        val t = DropTracker()
        t.missTimes(3)                                   // 第一次重开，记下 now=2_000
        // 冷却内（now=5_000，距上次 3 s）不许第二次
        assertEquals(null, t.missTimes(1, startNow = 5_000L).relaunchTry)
        // 到 10 s 才行（now=12_000，距上次 10 s）
        assertEquals(2, t.missTimes(1, startNow = 12_000L).relaunchTry)
    }

    @Test
    fun relaunch_stops_at_the_cap() {
        val t = DropTracker()
        t.missTimes(3)                                   // 第 1 次
        t.missTimes(1, startNow = 20_000L)               // 第 2 次
        // 两次用完，之后不管等多久都不再动
        assertEquals(null, t.missTimes(1, startNow = 120_000L).relaunchTry)
        assertEquals(null, t.missTimes(5, startNow = 240_000L).relaunchTry)
        assertTrue(t.hasLost())                          // 界面仍然挂着"已掉线"，交给用户
    }

    @Test
    fun missing_component_does_not_consume_retries() {
        val t = DropTracker()
        // 没有可用于重开的组件串时，只记账、不消耗次数
        t.missTimes(3, canRelaunch = false)
        assertEquals(null, t.missTimes(1, canRelaunch = false).relaunchTry)
        // 组件补上之后，仍然从"第一次"开始
        assertEquals(1, t.missTimes(1, canRelaunch = true).relaunchTry)
    }

    @Test
    fun two_windows_are_tracked_independently() {
        val t = DropTracker()
        val other = "com.example.two#999"
        repeat(3) { i -> t.onMissing(key, "第一个", i * 1_000L, true) { false } }
        assertTrue(t.hasLost())
        assertEquals(listOf("第一个"), t.lostLabels())

        repeat(3) { i -> t.onMissing(other, "第二个", i * 1_000L, true) { false } }
        // 按发现顺序排列，两个都在
        assertEquals(listOf("第一个", "第二个"), t.lostLabels())

        t.onPresent(key)
        assertEquals(listOf("第二个"), t.lostLabels())
    }

    @Test
    fun clear_resets_everything() {
        val t = DropTracker()
        t.missTimes(3)
        t.clear()
        assertFalse(t.hasLost())
        assertTrue(t.lostLabels().isEmpty())
        // 清空后重新从第一拍算，不会因为历史计数直接判掉线
        assertFalse(t.missTimes(1).justLost)
    }
}