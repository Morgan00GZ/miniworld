package com.miniworld.window

import com.miniworld.model.Bounds
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 看门狗三条判据的单测。
 *
 * 存在的理由：这三条原本写在 `WorkbenchController.reconcileBounds()` 里，一行测试都没有；
 * 一旦有人"顺手"改了条件，只有真机跑一天才能发现。真机反馈的
 * 「应用变全屏后上滑回桌面、窗口每隔几秒又弹出来」就出在这里。
 *
 * 注意：这些用例钉的是**现有行为**（含刻意保留的缺陷），不是"理想行为"。
 * 要改行为，先把这里的用例改掉并在注释里写清原因，再去动实现。
 */
class ReconcilePolicyTest {

    private val dot = Bounds(1236, 2690, 1238, 2692)
    private val fullscreen = Bounds(0, 0, 1220, 2656)

    // ---------------------------------------------------------------- 几何校正

    @Test
    fun fullscreen_task_is_never_resized() {
        // 刻意不掰：真机结论是强掰会"每几秒闪一次全屏"（应用自己拉全屏时更明显）。
        // 这条同时也是"全屏后看门狗撒手不管"的原因，别顺手改。
        assertFalse(ReconcilePolicy.shouldResize(isFreeform = false, current = fullscreen, target = dot))
        // 即使矩形已经完全不对，全屏也不掰
        assertFalse(ReconcilePolicy.shouldResize(isFreeform = false, current = null, target = dot))
    }

    @Test
    fun freeform_task_already_in_place_is_left_alone() {
        assertFalse(ReconcilePolicy.shouldResize(isFreeform = true, current = dot, target = dot))
    }

    @Test
    fun freeform_task_that_drifted_is_resized() {
        assertTrue(
            ReconcilePolicy.shouldResize(
                isFreeform = true,
                current = Bounds(609, 1220, 1213, 1832), // 系统给自由窗口的默认级联位置
                target = dot
            )
        )
        // 差一个像素也算：原来就是精确比较（`bounds != target`），没有容差
        assertTrue(
            ReconcilePolicy.shouldResize(
                isFreeform = true,
                current = Bounds(dot.left + 1, dot.top, dot.right + 1, dot.bottom),
                target = dot
            )
        )
    }

    @Test
    fun missing_bounds_counts_as_drift() {
        // 读不到矩形（ROM 排版差异 / 块被截断）时按"不对劲"处理，与原来 `null != target` 一致
        assertTrue(ReconcilePolicy.shouldResize(isFreeform = true, current = null, target = dot))
    }

    // ---------------------------------------------------------------- 兜底置顶

    @Test
    fun dot_still_visible_never_steals_focus() {
        // 小点态窗口仍然可见 → 一拍都不许抢前台，否则侧滑返回会被 2×2 小点吃掉
        assertFalse(ReconcilePolicy.shouldFallbackFocus(singleDot = true, visible = true))
    }

    @Test
    fun dot_gone_gets_one_fallback_raise() {
        // 看不见了 → 补一次，否则保活会掉
        assertTrue(ReconcilePolicy.shouldFallbackFocus(singleDot = true, visible = false))
    }

    @Test
    fun multi_window_always_raises() {
        // 多窗口平铺档位维持原行为：可见与否都置顶（这条以后若要改，属于行为改动）
        assertTrue(ReconcilePolicy.shouldFallbackFocus(singleDot = false, visible = true))
        assertTrue(ReconcilePolicy.shouldFallbackFocus(singleDot = false, visible = false))
    }

    // ---------------------------------------------------------------- 焦点交还

    private fun handBack(
        manualOverlay: String? = null,
        landscape: Boolean = false,
        managed: Set<String> = setOf("com.tencent.nrc"),
        focusedPackage: String? = "com.tencent.nrc",
        focusedTaskId: Int? = 88,
        resumedTaskId: Int? = 2,
        msSinceLastHandBack: Long = 60_000L
    ): Boolean = ReconcilePolicy.shouldHandBackFocus(
        manualOverlay = manualOverlay,
        landscape = landscape,
        managed = managed,
        focusedPackage = focusedPackage,
        focusedTaskId = focusedTaskId,
        resumedTaskId = resumedTaskId,
        msSinceLastHandBack = msSinceLastHandBack
    )

    @Test
    fun steals_back_when_all_conditions_hold() {
        // 受管应用拿着焦点，用户在看桌面（任务 2）→ 交还
        assertTrue(handBack())
    }

    @Test
    fun manual_overlay_is_never_interrupted() {
        // 手动浮出的小窗本来就该拿着焦点，这时去交还只会把它顶掉
        assertFalse(handBack(manualOverlay = "com.tencent.nrc"))
    }

    @Test
    fun landscape_is_left_to_the_system() {
        // 横屏交给系统重排 + 旋转后校正；这里介入过会把用户踢回桌面（废弃的 3.5 就栽在这）
        assertFalse(handBack(landscape = true))
    }

    @Test
    fun nothing_managed_means_nothing_to_do() {
        assertFalse(handBack(managed = emptySet(), focusedPackage = "com.miui.home"))
    }

    @Test
    fun focus_on_someone_else_is_not_ours_to_hand_back() {
        // 别人（微信、桌面）拿着焦点，本来就是我们想要的状态
        assertFalse(handBack(focusedPackage = "com.tencent.mm"))
    }

    @Test
    fun unknown_focus_is_not_enough_evidence() {
        assertFalse(handBack(focusedPackage = null))
    }

    @Test
    fun unknown_user_task_is_not_enough_evidence() {
        // 读不到「用户在看的任务」时不动手：没有目标宁可不动
        assertFalse(handBack(resumedTaskId = null))
    }

    @Test
    fun already_on_the_users_task_nothing_to_do() {
        // 焦点任务 = 用户在看的任务 → 没有被抢
        assertFalse(handBack(focusedTaskId = 2, resumedTaskId = 2))
        // 焦点任务号读不出来时，与上面不是同一种情况：仍然会交还（保留原行为）
        assertTrue(handBack(focusedTaskId = null, resumedTaskId = 2))
    }

    @Test
    fun respects_the_cooldown() {
        assertFalse(handBack(msSinceLastHandBack = 0L))
        assertFalse(handBack(msSinceLastHandBack = ReconcilePolicy.FOCUS_HAND_BACK_COOLDOWN_MS - 1))
        assertTrue(handBack(msSinceLastHandBack = ReconcilePolicy.FOCUS_HAND_BACK_COOLDOWN_MS))
    }

    @Test
    fun cooldown_default_stays_at_three_seconds() {
        // 这个值是真机上试出来的：太短会和系统来回抢（日志刷屏），太长救不回来
        assertTrue(ReconcilePolicy.FOCUS_HAND_BACK_COOLDOWN_MS == 3_000L)
    }
}
