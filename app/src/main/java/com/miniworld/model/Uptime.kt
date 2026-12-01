package com.miniworld.model

/**
 * 把挂机时长翻成一句人话。
 *
 * 挂机统计里最常看的就是“这一趟挂了多久”，而毫秒数对人没意义。
 * 规则刻意简单，不追求精确到秒：
 *
 * - 不足 1 分钟 → 秒（刚开工时能看到数字在跳，说明真的在挂）
 * - 不足 1 小时 → 分钟
 * - 1 小时以上 → “X 小时 Y 分”（整点省略 Y）
 */
object Uptime {

    fun format(ms: Long): String {
        if (ms <= 0L) return "—"
        return when {
            ms < 60_000L -> "${ms / 1_000} 秒"
            ms < 3_600_000L -> "${ms / 60_000} 分钟"
            else -> {
                val hours = ms / 3_600_000L
                val minutes = (ms % 3_600_000L) / 60_000L
                if (minutes == 0L) "$hours 小时" else "$hours 小时 $minutes 分"
            }
        }
    }
}