package com.miniworld.system

import com.miniworld.model.Bounds
import com.miniworld.pocket.PocketClient

/**
 * 任务列表的取数通道。
 *
 * 两条路：
 *  1. **隐藏 API**（[Channel.HIDDEN]）：经 Shizuku 的 UserService（shell 身份）一次 Binder 调用，
 *     实测 0.7 ms。真机探针与同刻 `dumpsys` 在 `taskId` / `userId` / `mBounds` / `mode` 上逐字段一致。
 *  2. **`dumpsys activity activities`**（[Channel.DUMPSYS]）：20 ms、77~103 KB 文本，还要解析。
 *
 * 为什么不是"能用隐藏 API 就全用它"：隐藏通道拿不到 `topResumedActivity`
 * （`RunningTaskInfo` 只有 `isFocused`，没有"用户此刻真正在看哪个任务"）。
 * 而"交还焦点"的判据恰恰需要后者，否则 `shouldHandBackFocus` 里
 * `target != focusedTaskId` 会恒不成立、功能直接失效。
 *
 * 所以分工是：
 *  - **任务列表（几何 / 可见性 / 用户号 / 是否自由窗口）** 走隐藏通道；
 *  - **焦点归属** 仍由 `dumpsys` 解析，但**只在"受管应用抢了焦点"时才跑**。
 *
 * 结果：正常挂机（焦点在桌面或别的应用上）一拍只花 0.7 ms、不起 `sh` 进程；
 * 只有异常态才退回去跑那 20 ms。
 */
internal object TaskSource {

    private const val TAG = "TaskSource"

    enum class Channel(val label: String) {
        HIDDEN("隐藏 API"),
        DUMPSYS("dumpsys"),
        NONE("未取数")
    }

    data class Snapshot(
        val tasks: List<TaskInfo>,
        val channel: Channel,
        /** 只有 [Channel.DUMPSYS] 有原文；隐藏通道为 null。 */
        val dump: String?,
        /** 隐藏通道直接给出的「谁拿着焦点」；dumpsys 通道为 null（需要时再从原文解析）。 */
        val focusedTaskId: Int? = null,
        val focusedPackage: String? = null
    )

    @Volatile
    var lastChannel: Channel = Channel.NONE
        private set

    @Volatile
    var lastError: String? = null
        private set

    /**
     * 隐藏通道是否已经被判死。
     *
     * 一旦失败就**本进程内不再重试**（照搬 March7thAssistant 的 `hiddenBroken` 做法）：
     * 每拍重试一次失败的命令，等于把一拍变成两拍，而且日志会被同一行刷满。
     * 用户重新开工或进程重启会自然重试（[reset]）。
     */
    @Volatile
    var hiddenBroken: Boolean = false
        private set

    fun reset() {
        hiddenBroken = false
        lastError = null
        lastChannel = Channel.NONE
    }

    /**
     * 取一拍的任务列表。返回 null 表示**两条通道都没取到**（这一拍该整拍跳过）。
     *
     * 注意"取到空列表"与"没取到"是两件事：前者是确实没有任务，后者是查询失败。
     * 混在一起会让"这台手机不支持"和"任务真的都没了"看起来一样。
     */
    fun load(): Snapshot? {
        if (!hiddenBroken && PocketClient.isConnected()) {
            val raw = PocketClient.queryTasksBlocking()
            if (raw != null) {
                if (raw.startsWith("!")) {
                    hiddenBroken = true
                    lastError = raw.removePrefix("!")
                    Diag.log(TAG, "隐藏通道不可用，后续改走 dumpsys：$lastError")
                } else {
                    val parsed = parseHiddenTasks(raw)
                    if (parsed.tasks.isNotEmpty()) {
                        // 防御：几何是这套看门狗的核心输入。如果所有任务都读不到 bounds，
                        // 说明这条通道的字段有问题（1.43 首版踩过：`getTasks` 的 RunningTaskInfo
                        // 不填 bounds → 每拍判成"尺寸不对" → 每拍发两条 resize 空转）。
                        // 这种情况宁可退回 dumpsys，也不能让看门狗凭空几何做决定。
                        if (parsed.tasks.all { it.bounds == null }) {
                            hiddenBroken = true
                            lastError = "隐藏通道未返回几何"
                            Diag.log(TAG, "隐藏通道所有任务都读不到 bounds，后续改走 dumpsys")
                        } else {
                            lastChannel = Channel.HIDDEN
                            lastError = null
                            return Snapshot(
                                tasks = parsed.tasks,
                                channel = Channel.HIDDEN,
                                dump = null,
                                focusedTaskId = parsed.focusedTaskId,
                                focusedPackage = parsed.focusedPackage
                            )
                        }
                    }
                    // 空结果不当作"没有任务"直接采信：退回 dumpsys 交叉确认一次，
                    // 免得隐藏通道偶发返回空串时把整拍判成"全部掉线"。
                }
            }
        }

        val dump = TaskInspector.dumpOrNull() ?: return null
        lastChannel = Channel.DUMPSYS
        return Snapshot(
            tasks = TaskInspector.parse(dump),
            channel = Channel.DUMPSYS,
            dump = dump
        )
    }
}

/** 隐藏通道一次查询的解析结果。 */
internal data class HiddenParse(
    val tasks: List<TaskInfo>,
    val focusedTaskId: Int?,
    val focusedPackage: String?
)

/**
 * 解析 `IPocketService.queryTasks()` 返回的文本：每行一个任务，`\t` 分隔 11 个字段。
 *
 * ```
 * taskId  packageName  userId  left  top  right  bottom  visible  windowingMode  isFocused  topActivity
 * ```
 *
 * 纯函数，便于单测 —— 这段一旦解析错，窗口几何、分身识别、掉线判定会同时错，
 * 而且现象都是"看起来像 ROM 不支持"，很难靠真机回溯。
 */
internal fun parseHiddenTasks(raw: String): HiddenParse {
    if (raw.isBlank()) return HiddenParse(emptyList(), null, null)
    val tasks = ArrayList<TaskInfo>()
    var focusedId: Int? = null
    var focusedPkg: String? = null

    for (line in raw.lineSequence()) {
        if (line.isBlank()) continue
        val f = line.split('\t')
        if (f.size < 11) continue
        val taskId = f[0].toIntOrNull() ?: continue
        val pkg = f[1]
        if (pkg.isEmpty()) continue
        val userId = f[2].toIntOrNull() ?: 0
        val left = f[3].toIntOrNull() ?: 0
        val top = f[4].toIntOrNull() ?: 0
        val right = f[5].toIntOrNull() ?: 0
        val bottom = f[6].toIntOrNull() ?: 0
        val visible = f[7] == "1"
        val mode = f[8].toIntOrNull() ?: -1
        val focused = f[9] == "1"
        val activity = f[10]

        // 四个数字全 0 视为"读不到几何"，与 dumpsys 通道的 bounds=null 对齐
        val bounds = if (left == 0 && top == 0 && right == 0 && bottom == 0) {
            null
        } else {
            Bounds(left, top, right, bottom)
        }

        tasks += TaskInfo(
            taskId = taskId,
            packageName = pkg,
            activity = activity,
            // 与 dumpsys 通道保持同一套表示：字符串模式下 isFreeform 判断认 "freeform" 或数值 5
            windowingModeRaw = if (mode < 0) "unknown" else mode.toString(),
            isFreeform = mode == 5,
            visible = visible,
            bounds = bounds,
            header = "#$taskId $pkg（hidden）",
            userIdHint = userId
        )
        if (focused) {
            focusedId = taskId
            focusedPkg = pkg
        }
    }
    return HiddenParse(tasks, focusedId, focusedPkg)
}