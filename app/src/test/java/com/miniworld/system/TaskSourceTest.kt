package com.miniworld.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 隐藏通道返回文本的解析。
 *
 * 为什么值得单独测：这段一旦解析错，窗口几何、分身识别（userId）、掉线判定会**同时**错，
 * 而且现象都长成"看起来像 ROM 不支持"，靠真机回溯极难。
 *
 * 样本文本取自 2026-11-30 真机探针的实际输出（Android 17 / HyperOS 4，nrc 分身小点态）。
 */
class TaskSourceTest {

    private val pointLine =
        "118\tcom.tencent.nrc\t999\t1236\t2690\t1238\t2692\t1\t5\t0\t" +
            "com.tencent.nrc/com.epicgames.ue4.GameActivity"
    private val launcherLine =
        "2\tcom.miui.home\t0\t0\t0\t1220\t2656\t1\t1\t1\t" +
            "com.miui.home/.launcher.Launcher"

    @Test
    fun parses_a_point_sized_task() {
        val r = parseHiddenTasks(pointLine)
        assertEquals(1, r.tasks.size)
        val t = r.tasks.single()
        assertEquals(118, t.taskId)
        assertEquals("com.tencent.nrc", t.packageName)
        assertEquals(999, t.userId)                       // 分身必须认出来
        assertEquals(1236, t.bounds?.left)
        assertEquals(2690, t.bounds?.top)
        assertEquals(1238, t.bounds?.right)
        assertEquals(2692, t.bounds?.bottom)
        assertTrue(t.visible)
        assertTrue(t.isFreeform)                          // mode=5
        assertEquals("com.tencent.nrc/com.epicgames.ue4.GameActivity", t.activity)
    }

    @Test
    fun fullscreen_is_not_freeform() {
        val r = parseHiddenTasks(launcherLine)
        val t = r.tasks.single()
        assertFalse(t.isFreeform)                         // mode=1
        assertEquals(0, t.userId)
    }

    @Test
    fun focused_flag_picks_the_focused_task() {
        val r = parseHiddenTasks("$pointLine\n$launcherLine")
        assertEquals(2, r.tasks.size)
        // launcher 那行 isFocused=1
        assertEquals(2, r.focusedTaskId)
        assertEquals("com.miui.home", r.focusedPackage)
    }

    @Test
    fun invisible_is_parsed() {
        val line = pointLine.replace("\t1\t5\t0\t", "\t0\t5\t0\t")
        val t = parseHiddenTasks(line).tasks.single()
        assertFalse(t.visible)
    }

    @Test
    fun zero_bounds_become_null() {
        // 读不到几何时服务端给全 0，要和 dumpsys 通道的 bounds=null 对齐
        val line = "5\tcom.example\t0\t0\t0\t0\t0\t1\t5\t0\tcom.example/.Main"
        assertNull(parseHiddenTasks(line).tasks.single().bounds)
    }

    @Test
    fun blank_input_yields_nothing() {
        val r = parseHiddenTasks("")
        assertTrue(r.tasks.isEmpty())
        assertNull(r.focusedTaskId)
        assertNull(r.focusedPackage)
    }

    @Test
    fun short_or_malformed_lines_are_skipped() {
        val raw = buildString {
            appendLine("118\tcom.tencent.nrc\t999")            // 字段不足
            appendLine("")                                      // 空行
            appendLine("abc\tpkg\t0\t0\t0\t1\t1\t1\t5\t0\ta/b")  // taskId 不是数字
            appendLine("120\t\t0\t0\t0\t1\t1\t1\t5\t0\ta/b")     // 包名为空
            appendLine(pointLine)                               // 唯一合法的一行
        }
        val r = parseHiddenTasks(raw)
        assertEquals(1, r.tasks.size)
        assertEquals(118, r.tasks.single().taskId)
    }

    @Test
    fun unknown_windowing_mode_is_neither_freeform_nor_crash() {
        val line = "9\tcom.example\t0\t0\t0\t10\t10\t1\t-1\t0\tcom.example/.Main"
        val t = parseHiddenTasks(line).tasks.single()
        assertFalse(t.isFreeform)
        assertEquals("unknown", t.windowingModeRaw)
    }

    @Test
    fun keep_alive_tasks_are_distinguishable_by_user_id() {
        // 同名包在主机与分身上各一份：只按包名会认错，必须靠 userId 区分
        val host = "130\tcom.tencent.nrc\t0\t0\t0\t100\t100\t1\t1\t0\tcom.tencent.nrc/.Game"
        val clone = "131\tcom.tencent.nrc\t999\t0\t0\t100\t100\t1\t1\t0\tcom.tencent.nrc/.Game"
        val tasks = parseHiddenTasks("$host\n$clone").tasks
        assertEquals(2, tasks.size)
        assertEquals(0, tasks[0].userId)
        assertEquals(999, tasks[1].userId)
    }
}