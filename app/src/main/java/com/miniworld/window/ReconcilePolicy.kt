package com.miniworld.window

import com.miniworld.model.Bounds

/**
 * 看门狗「这一拍到底该做什么」的三条判据（纯函数，可单测）。
 *
 * 为什么要把它们搬出来：这三条原本埋在 `WorkbenchController.reconcileBounds()`（1,100 余行）里，
 * 由一串 `return@forEachIndexed` / `return@let` 串联，改一个条件要把整个方法读完才敢确认影响面，
 * 而且**一行测试都写不了**。真机反馈的「应用被拉成全屏后上滑回桌面，全屏窗口每隔几秒又自己弹出来」
 * 就出在第 2 条上——这类问题以前只能靠真机试错。
 *
 * 搬运原则：**条件与顺序一字不改**，只把它们从控制器里挪出来。
 * 想让行为不同，必须另开一次改动并配真机验证，不许夹在搬运里做（本项目已被"顺手改一点"坑过）。
 */
internal object ReconcilePolicy {

    /** 交还焦点的最小间隔：系统反复把窗口顶上来时，不至于和它来回抢（沿用 3 s）。 */
    const val FOCUS_HAND_BACK_COOLDOWN_MS = 3_000L

    /**
     * 几何要不要校正：**只掰还在自由窗口里的任务**。
     *
     * 全屏任务刻意不掰 —— 真机结论：强掰会"每几秒闪一次全屏"（见 `WorkbenchController` 里
     * `reconcileBounds` 上方的注释）。这条恰恰是"应用自己变全屏后看门狗撒手不管"的原因，
     * 写进测试就是为了别让人顺手把它改掉。
     *
     * @param current 任务当前的矩形；读不到时为 null（照样算"不对劲"，与原来 `bounds != target` 一致）
     */
    fun shouldResize(isFreeform: Boolean, current: Bounds?, target: Bounds): Boolean =
        isFreeform && current != target

    /**
     * 兜底置顶要不要发：**只有确实看不见时才补一次 `am task focus`**。
     *
     * 单应用（隐形小点）模式下窗口在系统眼里仍然可见 → 一拍都不许抢前台，
     * 否则手势导航的侧滑返回会被那颗 2×2 小点吃掉（真机 m02023 / m02040）。
     *
     * 已知缺陷（保留原样，见《项目文档》§6 #1）：这条判据分不清「用户在桌面、任务其实还活着」
     * 与「窗口真被系统藏了」。全屏态下它会每拍把窗口顶上来，就是"回桌面又弹回全屏"的来源；
     * `logFallbackFocus()` 记录的现场就是留给判定这一点的证据。
     */
    fun shouldFallbackFocus(singleDot: Boolean, visible: Boolean): Boolean =
        !(singleDot && visible)

    /**
     * 焦点被抢时要不要交还 —— 六条前置条件，顺序与控制器原实现完全一致。
     *
     * @param manualOverlay 正在手动浮出哪个包（浮出态它本来就该拿着焦点，不碰）
     * @param landscape 是否横屏（横屏交给系统重排 + 旋转后校正，不介入）
     * @param managed 受管包名集合（当前场景里的应用）
     * @param focusedPackage 此刻拿着焦点的包
     * @param focusedTaskId 此刻拿着焦点的任务
     * @param resumedTaskId 用户真正在看的任务（`topResumedActivity` 的 `t<id>`）
     * @param msSinceLastHandBack 距上次交还过了多久
     */
    fun shouldHandBackFocus(
        manualOverlay: String?,
        landscape: Boolean,
        managed: Set<String>,
        focusedPackage: String?,
        focusedTaskId: Int?,
        resumedTaskId: Int?,
        msSinceLastHandBack: Long,
        cooldownMs: Long = FOCUS_HAND_BACK_COOLDOWN_MS
    ): Boolean {
        if (manualOverlay != null) return false
        if (landscape) return false
        if (managed.isEmpty()) return false
        val pkg = focusedPackage ?: return false
        if (pkg !in managed) return false
        val target = resumedTaskId ?: return false
        if (target == focusedTaskId) return false
        if (msSinceLastHandBack < cooldownMs) return false
        return true
    }
}
