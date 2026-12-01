package com.miniworld.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.miniworld.apps.AppCatalog
import com.miniworld.data.SceneStore
import com.miniworld.model.Slot
import com.miniworld.model.Uptime
import com.miniworld.pocket.PocketClient
import com.miniworld.service.WorkbenchService
import com.miniworld.shizuku.ShizukuGateway
import com.miniworld.shizuku.ShellRunner
import com.miniworld.system.SelfCheck
import com.miniworld.system.SelfCheckReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 列表里的一项：主系统应用的 userId = 0；小米手机分身（XSpace）里的应用是 999。 */
private data class PickOption(
    val packageName: String,
    val label: String,
    val userId: Int
)

/**
 * 须弥芥子 · 唯一的界面（3.2）。
 *
 * 「启动」= 把选定的 App 挂到后台并缩成隐形小点；「关闭」= 收工并撤销保活；
 * 「更换」= 换应用（含手机分身的应用，标「（分身）」）。
 * 页面下方显示三项权限/连接状态，缺哪项点哪项即可去开。
 */
@Composable
fun WorkbenchRoot(activity: Activity, store: SceneStore, catalog: AppCatalog) {

    var scene by remember { mutableStateOf(store.activeScene()) }
    var options by remember { mutableStateOf<List<PickOption>>(emptyList()) }
    var pickerOpen by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var dropped by remember { mutableStateOf<List<String>>(emptyList()) }
    // 本次挂机统计：起点 + 掉线/重开次数。开工时由编排器重置，收工后不显示。
    var sessionStartedAt by remember { mutableStateOf(0L) }
    var dropCount by remember { mutableStateOf(0) }
    var relaunchCount by remember { mutableStateOf(0) }
    var overlayOk by remember { mutableStateOf(Settings.canDrawOverlays(activity)) }
    var notifyOk by remember { mutableStateOf(NotificationManagerCompat.from(activity).areNotificationsEnabled()) }
    // 自检面板：默认收起，点开才跑命令（里面有几条 shell 查询，不该每次进主页都跑）
    var selfCheckOpen by remember { mutableStateOf(false) }
    var selfCheckBusy by remember { mutableStateOf(false) }
    var selfCheck by remember { mutableStateOf<SelfCheckReport?>(null) }
    // 上次采集的时刻。必须显示出来：面板展开后不会自己变，不标时间就会被当成"现在"，
    // 实际踩过这个坑——点完启动再回来看，白名单还显示"✗ 不在"，其实设备上早就是 ✓ 了。
    var selfCheckAt by remember { mutableStateOf("") }
    // 倒置熄屏：invertWanted 是「用户想要」（落盘），pocket.armed 是「锁真的在手里」。
    // 两个必须分开显示——Shizuku 掉线或 UserService 被杀时锁会没，但用户的意愿还在。
    var invertWanted by remember { mutableStateOf(store.invertScreenOff()) }
    // 掉线后是否自动拉起应用（落盘）。默认开；关掉后仍会在状态与通知里提示「已掉线」。
    var autoRelaunchWanted by remember { mutableStateOf(store.autoRelaunch()) }
    val pocket by PocketClient.state.collectAsState()
    val scope = rememberCoroutineScope()
    val shizuku by ShizukuGateway.state.collectAsState()

    LaunchedEffect(Unit) {
        ShizukuGateway.refresh(activity.application)
        // 幂等：WorkbenchService 也会 init，谁先到谁生效
        PocketClient.init(activity.application)
        options = loadOptions(catalog)
    }

    // 轮询：运行状态与两项系统权限（从设置页回来后能自动刷新）。
    //
    // 必须绑生命周期：点「启动」后本页会 `moveTaskToBack`，Activity 只是 stop 而不是销毁，
    // 协程如果一直转到 Composition 被回收，就会在挂机全程每 2 秒醒一次做无用功。
    // `repeatOnLifecycle(RESUMED)` 在页面不可见时直接挂起循环，回来再继续 —— 判据和刷新内容都不变。
    val lifecycleOwner = activity as? LifecycleOwner
    LaunchedEffect(lifecycleOwner) {
        val owner = lifecycleOwner ?: return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                // 只有主界面在前台时才刷新，避免无谓的功耗；2 秒一次足够
                if (activity.hasWindowFocus()) {
                    val snapshot = WorkbenchService.controllerOrNull()?.currentState()
                    running = snapshot?.running == true
                    dropped = snapshot?.dropped ?: emptyList()
                    sessionStartedAt = snapshot?.sessionStartedAt ?: 0L
                    dropCount = snapshot?.dropCount ?: 0
                    relaunchCount = snapshot?.relaunchCount ?: 0
                    overlayOk = Settings.canDrawOverlays(activity)
                    notifyOk = NotificationManagerCompat.from(activity).areNotificationsEnabled()
                }
                delay(2000)
            }
        }
    }

    val current = scene?.slots?.firstOrNull()
    val currentLabel = options.firstOrNull {
        it.packageName == current?.packageName && it.userId == current.userId
    }?.label
        ?: current?.label
        ?: "未选择"

    // 自检要跑 4~8 条 shell 查询，所以只在用户点的时候跑一次，放在 IO 线程上。
    val runSelfCheck: () -> Unit = {
        if (!selfCheckBusy) {
            selfCheckBusy = true
            val pkg = current?.packageName
            val uid = current?.userId ?: 0
            val shizukuLabel = if (shizuku.ready) "已授权（${shizuku.uidLabel}）" else "未授权"
            scope.launch {
                val report = withContext(Dispatchers.IO) { SelfCheck.collect(shizukuLabel, pkg, uid) }
                selfCheck = report
                selfCheckAt = java.time.LocalTime.now().withNano(0).toString()
                selfCheckBusy = false
            }
        }
    }

    // 面板展开着的时候，运行状态一变（启动 / 关闭）就自动重采一次。
    // 否则面板会一直停在打开那一刻的数字，看起来像"保活没生效"。
    LaunchedEffect(running, selfCheckOpen) {
        if (selfCheckOpen) runSelfCheck()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            // 展开自检后内容会超过一屏，必须能滚，否则最后几行会被直接裁掉（真机上出现过）
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
    ) {
        Text("须弥芥子", fontSize = 24.sp, fontWeight = FontWeight.Bold)

        Spacer(Modifier.height(24.dp))
        Text("当前挂机应用", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(currentLabel, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        // 掉线必须写出来：挂机的用法是"放着不管"，界面还写「运行中」等于骗人。
        Text(
            when {
                !running -> "状态：未运行"
                dropped.isNotEmpty() -> "状态：已掉线 · ${dropped.joinToString("、")}"
                else -> "状态：运行中"
            },
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = when {
                !running -> MaterialTheme.colorScheme.onSurfaceVariant
                dropped.isNotEmpty() -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.primary
            }
        )

        // 挂机统计：这一趟挂了多久、掉过几次、自己救回来几次。
        // 只有时长没有次数时也能回答"它是不是一直稳着"；次数为零就干脆不写，避免满屏都是 0。
        if (running && sessionStartedAt > 0L) {
            val stats = buildString {
                append("已挂 ").append(Uptime.format(System.currentTimeMillis() - sessionStartedAt))
                if (dropCount > 0) append(" · 掉线 ").append(dropCount).append(" 次")
                if (relaunchCount > 0) append(" · 重开 ").append(relaunchCount).append(" 次")
            }
            Spacer(Modifier.height(2.dp))
            Text(stats, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Spacer(Modifier.height(24.dp))
        ActionButton(
            text = "启动",
            active = running,
            caption = if (running) "正在挂机 · 再点是重新拉起"
            else "挂到后台，缩成看不见的小点",
            onClick = {
                val target = scene
                if (target == null || target.slots.isEmpty()) {
                    pickerOpen = true
                } else {
                    WorkbenchService.send(activity, WorkbenchService.ACTION_START_SCENE, target.id)
                    activity.moveTaskToBack(true)
                }
            }
        )

        Spacer(Modifier.height(10.dp))
        ActionButton(
            text = "关闭",
            active = false,
            caption = "撤掉保活并彻底关掉挂机应用",
            onClick = {
                WorkbenchService.send(activity, WorkbenchService.ACTION_STOP, kill = true)
            }
        )

        Spacer(Modifier.height(10.dp))
        ActionButton(
            text = "倒置熄屏",
            active = invertWanted,
            caption = when {
                !invertWanted -> "开启后扣下手机即熄屏，挂机不停"
                // 没开工时锁不举着，所以这里只能承诺"记住"，不能写"已开启"
                !running -> "已记住：下次开工自动开启"
                pocket.armed -> "已开启：扣下即熄屏，拿起亮屏"
                else -> pocket.message
            },
            onClick = {
                val next = !invertWanted
                invertWanted = next
                store.setInvertScreenOff(next)
                // 没开工时只记意愿：锁只在挂机期间有意义，空举着会让扣下屏幕变成
                // 「屏灭了但没事在跑」，白耗电。
                if (running) {
                    PocketClient.setArmed(next) { ok, message ->
                        if (!ok) Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )

        Spacer(Modifier.height(10.dp))
        ActionButton(
            text = "自动重开",
            active = autoRelaunchWanted,
            caption = if (autoRelaunchWanted) {
                "掉线后自动拉起；要重新登录的游戏可以关掉"
            } else {
                "掉线只提示，不自动拉起"
            },
            onClick = {
                val next = !autoRelaunchWanted
                autoRelaunchWanted = next
                store.setAutoRelaunch(next)
            }
        )

        Spacer(Modifier.height(10.dp))
        ActionButton(
            text = "更换",
            active = false,
            caption = "换一个挂机应用（含手机分身）",
            onClick = { pickerOpen = true }
        )

        Spacer(Modifier.height(20.dp))
        Text("权限 / 连接", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        StatusLine(
            ok = shizuku.ready,
            text = if (shizuku.ready) "Shizuku：${shizuku.uidLabel}" else "Shizuku：未授权",
            hint = "点这里授权",
            onClick = { if (!shizuku.ready) ShizukuGateway.requestPermission() }
        )
        StatusLine(
            ok = overlayOk,
            text = if (overlayOk) "悬浮窗权限：已允许" else "悬浮窗权限：未允许",
            hint = "点这里去开启",
            onClick = {
                if (!overlayOk) {
                    activity.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${activity.packageName}")
                        )
                    )
                }
            }
        )
        StatusLine(
            ok = notifyOk,
            text = if (notifyOk) "通知权限：已允许" else "通知权限：未允许",
            hint = "点这里去开启",
            onClick = {
                if (!notifyOk) {
                    activity.startActivity(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
                    )
                }
            }
        )

        Spacer(Modifier.height(20.dp))
        SelfCheckBlock(
            open = selfCheckOpen,
            busy = selfCheckBusy,
            report = selfCheck,
            at = selfCheckAt,
            // 采集交给上面那个 LaunchedEffect(selfCheckOpen) 统一触发，这里只翻开关
            onToggle = { selfCheckOpen = !selfCheckOpen },
            onRefresh = runSelfCheck
        )

        if (pickerOpen) {
            AlertDialog(
                onDismissRequest = { pickerOpen = false },
                confirmButton = {
                    TextButton(onClick = { pickerOpen = false }) { Text("关闭") }
                },
                title = { Text("换成哪个应用？") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        options.forEach { option ->
                            Text(
                                option.label,
                                fontSize = 15.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val base = scene ?: store.newScene("挂机")
                                        val updated = base.copy(
                                            slots = listOf(
                                                Slot(
                                                    index = 0,
                                                    packageName = option.packageName,
                                                    component = null,
                                                    label = option.label,
                                                    userId = option.userId
                                                )
                                            )
                                        )
                                        store.upsert(updated)
                                        store.setActiveScene(updated.id)
                                        scene = updated
                                        pickerOpen = false
                                    }
                                    .padding(vertical = 10.dp)
                            )
                        }
                    }
                }
            )
        }
    }
}

/** 四个动作键统一的高度与标题字号：用户要求「全部和启动一样大」。 */
private val ACTION_BUTTON_HEIGHT = 64.dp
private const val ACTION_TITLE_SIZE = 20
private const val ACTION_CAPTION_SIZE = 11

/**
 * 主页上的一个动作键：主标题 + 说明小字，两行都排在按钮**里面**、水平居中。
 *
 * 颜色规则是用户定的：没生效时是描边键，生效后才变成主题色实心键 —— 一眼就能看出
 * 哪两项现在是"开着"的（开始挂机、倒置熄屏已开启）。
 * 说明文字常驻，因为"按下去会发生什么"靠按钮名字看不出来，尤其是倒置熄屏：
 * 它不改变前台应用，只是让屏幕在被扣住时真的断电，用户第一次见会以为手机坏了。
 *
 * 说明只占一行：放不下就在调用处精简字数，超出会被省略号截断（maxLines = 1），
 * 换行会把按钮撑高、四个键就不再一样大了。
 */
@Composable
private fun ActionButton(
    text: String,
    active: Boolean,
    caption: String,
    onClick: () -> Unit
) {
    val captionColor =
        if (active) MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.85f)
        else MaterialTheme.colorScheme.onSurfaceVariant
    // 标题在按钮里垂直居中，说明贴在最下端、紧挨框线 —— 用户定的排版。
    // 说明用 BottomCenter 叠在标题下方而不是排成一列，否则标题会被挤到偏上。
    val content: @Composable () -> Unit = {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(text, fontSize = ACTION_TITLE_SIZE.sp, lineHeight = 24.sp)
            Text(
                caption,
                fontSize = ACTION_CAPTION_SIZE.sp,
                lineHeight = 14.sp,
                color = captionColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
            )
        }
    }
    val modifier = Modifier
        .fillMaxWidth()
        .height(ACTION_BUTTON_HEIGHT)
    // 竖直方向不留内边距，小字才能贴到框线边上
    val padding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
    if (active) {
        Button(onClick = onClick, modifier = modifier, contentPadding = padding) { content() }
    } else {
        OutlinedButton(onClick = onClick, modifier = modifier, contentPadding = padding) { content() }
    }
}

@Composable
private fun StatusLine(
    ok: Boolean,
    text: String,
    hint: String,
    onClick: () -> Unit
) {
    Text(
        (if (ok) "✓ " else "✗ ") + text + if (ok) "" else " —— $hint",
        fontSize = 12.sp,
        color = if (ok) MaterialTheme.colorScheme.onSurfaceVariant
        else MaterialTheme.colorScheme.error,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = 6.dp)
    )
}

/**
 * 「自检」折叠区。
 *
 * 存在的理由很实际：以前任何问题都得「连电脑 → adb → 翻 512 KB 的 diag.log」，
 * 而这些信息（Shizuku 的 uid、当前用户号、系统冻结器开没开、保活四项到底落没落地、
 * 每拍 dump 多大多久）本来就都能在手机上查到。收起来时一个字符都不显示，不占地方。
 */
@Composable
private fun SelfCheckBlock(
    open: Boolean,
    busy: Boolean,
    report: SelfCheckReport?,
    at: String,
    onToggle: () -> Unit,
    onRefresh: () -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            // 把采集时刻挂在标题上，一眼能看出这屏数字是什么时候的
            when {
                !open -> "自检 ▸"
                at.isEmpty() -> "自检 ▾ · 正在读…"
                else -> "自检 ▾ · $at"
            },
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggle() }
                .padding(vertical = 6.dp)
        )
        if (open) {
            if (report == null) {
                Text(
                    if (busy) "正在自检…" else "正在准备…",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                CheckLine("Shizuku", report.shizuku)
                CheckLine("shell 用户", if (report.shellUser < 0) "读不到" else "${report.shellUser}")
                CheckLine(
                    "挂机用户",
                    "${report.appUser}" + if (report.appUser == 999) "（小米手机分身）" else ""
                )
                CheckLine("保活白名单", if (report.whitelisted) "✓ 在" else "✗ 不在")
                CheckLine("后台运行", report.runAny)
                CheckLine("待机桶", report.bucket)
                // 冻结器 / 自由窗口都是系统开关，合成一行才塞得进一屏
                CheckLine("设置", "冻结器 ${report.freezer} · 自由窗口 ${report.freeformEnabled}")
                CheckLine(
                    "dump",
                    if (report.dumpCount == 0) "还没跑过（点启动后回来看）"
                    else "${report.dumpBytesP50 / 1024} KB · ${report.dumpMillisP50} ms" +
                        " · 解析 ${SelfCheck.durationWord(report.parseMicrosP50)}" +
                        "（${report.dumpCount} 次）"
                )
                // 取数通道：走隐藏 API 时不会再有 dump，这一行就是"到底走的哪条路"的唯一凭据
                CheckLine("任务通道", report.taskChannel)
                CheckLine("校正次数", "${report.corrections} 次")
            }
            Text(
                if (busy) "……" else "重新自检",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onRefresh() }
                    .padding(vertical = 6.dp)
            )
        }
    }
}

@Composable
private fun CheckLine(label: String, value: String) {
    Text(
        "$label：$value",
        fontSize = 12.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
    )
}

/** 主系统的可启动应用 + 所有其它用户（手机分身）里的可启动应用。 */
private suspend fun loadOptions(catalog: AppCatalog): List<PickOption> = withContext(Dispatchers.IO) {
    val mine = catalog.selectable().map {
        PickOption(it.packageName, it.label, 0)
    }

    val otherUsers = Regex("""UserInfo\{(\d+):""")
        .findAll(ShellRunner.exec("pm list users").stdout)
        .map { it.groupValues[1].toIntOrNull() ?: 0 }
        .filter { it != 0 }
        .toList()

    val clones = ArrayList<PickOption>()
    for (userId in otherUsers) {
        val listing = ShellRunner.exec(
            "cmd package query-activities --brief --user $userId " +
                "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER"
        ).stdout
        listing.lineSequence().forEach { line ->
            val match = Regex("""^\s*([A-Za-z0-9_.]+)/(\S+)\s*$""").find(line) ?: return@forEach
            val pkg = match.groupValues[1]
            val known = mine.firstOrNull { it.packageName == pkg }?.label
            clones += PickOption(pkg, (known ?: pkg) + "（分身）", userId)
        }
    }

    (mine + clones).sortedBy { it.label }
}
