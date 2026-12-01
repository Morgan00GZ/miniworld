package com.miniworld.window

/**
 * 掉线记账。
 *
 * 为什么要把这堆 haspMap 搬出来：判断「算不算掉线、该不该重开」需要跨拍记住
 * 连续几拍没找到、重开过几次、上次重开是什么时候、哪些已经提醒过。这套状态以前
 * 直接摊在 `WorkbenchController` 里，和 shell 命令、日志、界面回调搅在一起，
 * 一行测试都写不了 —— 而这恰恰是"挂机掉了没人知道"这类问题的核心逻辑。
 *
 * 现在它只做纯记账：**不碰 Android、不碰 shell、不看时钟**（时间由调用方传入），
 * 所以每条规则都能在 JVM 单测里钉死。真正发命令的地方仍然在控制器里。
 *
 * 线程：只在编排器的单线程 worker 上使用，不做同步。
 */
internal class DropTracker {

    /**
     * 这一拍"没找到任务"之后的决定。字段全部默认 false/null，调用方只按需处理。
     *
     * @param justLost 这一拍刚被判定掉线（**只在此刻为 true**，之后不会重复）
     * @param lostTicks 已经连续几拍找不到
     * @param suppressFirstTime 首次因为"用户正在用别的应用"而暂不重开（只提醒一次）
     * @param relaunchTry 该重开了，值是第几次（从 1 开始）；null 表示这次不动手
     */
    data class Missing(
        val justLost: Boolean = false,
        val lostTicks: Int = 0,
        val suppressFirstTime: Boolean = false,
        val relaunchTry: Int? = null
    )

    /** 每个窗口连续几拍没找到任务。 */
    private val missTicks = HashMap<String, Int>()

    /** 每个窗口已经自动重开过几次。 */
    private val relaunchTries = HashMap<String, Int>()

    /** 每个窗口上次自动重开的时间点，用来做重开冷却（[DropPolicy.RELAUNCH_GRACE_MS]）。 */
    private val lastRelaunchAt = HashMap<String, Long>()

    /** 已经记过一次「因为前景是别的应用而暂不重开」的窗口，避免每拍刷同一行日志。 */
    private val suppressNoted = HashSet<String>()

    /** 当前「已掉线」的窗口：key -> 给人看的名字。用 LinkedHashMap 保持发现顺序。 */
    private val lost = LinkedHashMap<String, String>()

    /**
     * 这一拍没找到任务。
     *
     * @param key 窗口唯一键（包名#用户号）
     * @param label 给人看的名字（进日志与界面）
     * @param now 当前时间戳；由调用方传入，测试里可以随便拨
     * @param canRelaunch 这个窗口有没有可用于重开的组件串。**没有时不消耗重开次数**
     * @param busyElsewhere 用户此刻是否正在用别的全屏应用。用 lambda 而不是布尔值，
     *   因为它的求值要解析一份 dump —— 前两拍还没判定掉线时不该白算
     */
    fun onMissing(
        key: String,
        label: String,
        now: Long,
        canRelaunch: Boolean,
        busyElsewhere: () -> Boolean
    ): Missing {
        val misses = (missTicks[key] ?: 0) + 1
        missTicks[key] = misses
        if (!DropPolicy.isLost(misses)) return Missing(lostTicks = misses)

        val justLost = !lost.containsKey(key)
        if (justLost) lost[key] = label

        if (busyElsewhere()) {
            // 挂机掉线可以等，把用户正在看的画面顶掉是更烦人的打扰。同一次掉线只记一次。
            val first = suppressNoted.add(key)
            return Missing(justLost = justLost, lostTicks = misses, suppressFirstTime = first)
        }

        if (!canRelaunch) return Missing(justLost = justLost, lostTicks = misses)

        val tries = relaunchTries[key] ?: 0
        // 从没重开过 = 冷却视为已过。**不能写成 `?: 0L`**：那等于假设"当前时间戳远大于冷却"，
        // 真机上成立纯粹是因为 epoch 毫秒是个天文数字，换个时间基准（比如测试从 0 开始）就会
        // 把第一次重开也挡掉。语义要显式：没有上次 = 不需要等。
        val sinceLast = lastRelaunchAt[key]?.let { now - it } ?: Long.MAX_VALUE
        if (!DropPolicy.mayRelaunchNow(misses, tries, sinceLast)) {
            return Missing(justLost = justLost, lostTicks = misses)
        }
        relaunchTries[key] = tries + 1
        lastRelaunchAt[key] = now
        return Missing(justLost = justLost, lostTicks = misses, relaunchTry = tries + 1)
    }

    /** 这一拍找到了。返回 true 表示它是从「已掉线」状态回来的（调用方要通知界面）。 */
    fun onPresent(key: String): Boolean {
        missTicks.remove(key)
        relaunchTries.remove(key)
        lastRelaunchAt.remove(key)
        suppressNoted.remove(key)
        return lost.remove(key) != null
    }

    /** 当前掉线的窗口名字（按发现顺序）。 */
    fun lostLabels(): List<String> = lost.values.toList()

    fun hasLost(): Boolean = lost.isNotEmpty()

    /** 收工/服务销毁时清空，下次开工从零算。 */
    fun clear() {
        missTicks.clear()
        relaunchTries.clear()
        lastRelaunchAt.clear()
        suppressNoted.clear()
        lost.clear()
    }
}