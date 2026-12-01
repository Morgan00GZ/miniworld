# 须弥芥子 · miniworld

**把一个 Android 应用藏到屏幕外继续跑，随时一键唤出成浮窗，用完再收回。**

<sub>Android 11+（minSdk 30）· 实测机型 Xiaomi HyperOS 4 / Android 17（1220×2656）· 依赖 [Shizuku](https://shizuku.rikka.app/) · 无需 root · 未声明任何联网权限</sub>

> *Hide an Android app off-screen so it keeps running in the background, then pop it back as a floating window with one tap.*

> 自用工具，仅供学习与个人使用。它不是游戏外挂：**不注入、不修改目标应用、不 hook 系统**，只使用系统公开的窗口 / 任务 / shell 命令。挂机行为可能违反某些游戏的用户协议，风险请自行判断。

---

## 1. 它解决什么问题

手游挂机（或任何需要长时间在线的应用）有两个麻烦：

1. 它得一直占着屏幕，人就没办法用手机；
2. 一退到后台，就可能被系统省电策略**冻结或杀掉**，掉线。

须弥芥子的做法是借用 Android 的**自由窗口（freeform）**：把目标应用用自由窗口拉起来，再把它缩成 **2×2 像素**、整块挪到**真实屏幕之外**。

- 屏幕上一点都看不见（连系统给自由窗口画的那圈装饰也一起在屏幕外）；
- 但系统判定窗口「可见」→ 进程保持 TOP、不被冻结，画面继续渲染。
  （Android 的可见性看窗口状态，不看坐标——这是整个方案成立的前提。）

桌面常驻一条 48dp 宽的半透明悬浮图标条（Dock）：

- 点应用图标 → 目标应用从屏幕外**弹成浮窗**（约可用宽的 3/4、16:9），可以直接看和操作；
- 再点一下 → 收回屏幕外的小点；
- 「关闭」→ 结束该应用，并把它在「最近任务」里的卡片**一起摘掉**。

## 2. 功能

| 位置 | 行为 |
|---|---|
| 首页 | 「启动 / 关闭 / 倒置熄屏 / 更换」四个按钮；状态（运行中 / 未运行）；三行权限体检（Shizuku / 悬浮窗 / 通知），点哪行跳哪行系统设置 |
| 倒置熄屏 | 屏幕朝下扣下 → 屏幕**物理熄灭**（不是黑遮罩/亮度 0）但设备不睡、挂机应用继续跑；拿起自动亮屏。用 Shizuku 的 shell 身份持接近传感器关屏锁，零注入、零 hook；熄屏期间看门狗不误判掉线 |
| Dock | 目标应用图标（点一下浮出、再点收回）、「主页」按钮、长按 = 保活复查 |
| 后台看门狗 | 亮屏每 2 s、熄屏每 20 s 校正窗口位置；转屏后自动重排；焦点被别的全屏任务抢走时把它还给用户真正在看的任务；漏拍自检 + 10 分钟闹钟兜底 |
| 保活 | 一键下发 5 条 shell 保活命令（见 §5.3），「关闭」时逐条撤销 |
| 场景 | 记录目标应用与启动组件；**支持小米手机分身（XSpace，userId 999）**里的那一份——同包名靠用户号区分 |

**明确不做**：应用多开、虚拟屏、游戏加速器、多窗口平铺。整个应用只有一个界面。

### 2.1 倒置熄屏（1.4 新增，重点说清楚）

**效果**：把手机**屏幕朝下扣在桌上**（或塞进口袋），屏幕**真的物理熄灭**（`dumpsys display` 里 `Display State=OFF`，不是黑遮罩、不是把亮度调到 0），但**设备不进睡眠**（`mWakefulness` 保持 `Awake`）、挂机应用继续以 resumed 状态跑、声音不断。**拿起来自动亮屏**，游戏还在原处，不需要任何手势去「退出熄屏」。

**怎么用**（三步，都在首页）：

1. 点「启动」把目标应用挂到屏幕外（和以前一样）；
2. 点「倒置熄屏」让它变成淡紫色实心 = 已开启。这个开关会**记住上次状态**，下次点「启动」时自动重新开启；
3. 把手机屏幕朝下扣下（正面贴桌面、或扣在纸上；口袋里贴着大腿也行）——屏幕灭、挂机继续。拿起来就亮。

开关**只在挂机期间**才真的举锁：没开工时它只记意愿（会显示「已记住：下次开工自动开启」），不会让手机一进兜就白白「屏灭但整机全速跑」。

**它是怎么做到的**（关键只有一句话：请 shell 帮你举一把接近传感器关屏锁）：

| 步骤 | 实际发生的事 |
|---|---|
| 1 | App 通过 **Shizuku** 拉起一个跑在 **shell（uid=2000）** 身份的 UserService 进程（AIDL 接口 `com.miniworld.pocket.IPocketService`） |
| 2 | 这个进程反射 `ServiceManager.getService("power")` → `IPowerManager` → 调 `acquireWakeLock(..., flags = 0x20)`，即 `PROXIMITY_SCREEN_OFF_WAKE_LOCK`，tag = `miniworld:pocket` |
| 3 | 你把手机扣下 / 塞进口袋 → 接近传感器报「被遮挡」→ 系统按这把锁把**屏幕关掉**，但因为这是「传感器关屏」而不是「电源键熄屏」，设备**不进入 doze**，前台应用不会被 pause |
| 4 | 拿起来 → 传感器报「不再遮挡」→ 锁自动放屏、显示器点亮。App 全程没插手 |

**为什么必须借 shell 的手**：同样一把锁，用 App 自己的 uid 去申请，`dumpsys power` 里会被标成 `DISABLED`（即使前台服务正在跑、`isForeground=true` 也一样），拿不到任何效果；换成 shell（uid=2000）身份申请就是 `ACQ`。这是这台 HyperOS 上实测出来的硬差别——不是文档里写的、也不是可以靠权限声明绕过的。另外末尾的 `uid` 参数必须传 `0`：传 2000 时调用不报错、`acquire` 也返回 true，但锁**根本不会注册**（PowerManagerService 按传入的 uid+包名做 app-op 归属，归属不上就静默丢弃）。

**和「抖音息屏播放」不是一回事**：抖音那是媒体应用**自己**的 `mediaPlayback` 前台服务 + `MediaSession` + 独立音频轨，切到后台后只保留音频通道、把渲染管线拆掉。游戏没有这条通道，第三方也无法替它注入——所以「让任意应用像抖音一样黑屏继续播」在游戏上不成立。须弥芥子走的是另一条：**屏幕关掉，但前台 Activity 仍然是 resumed**，跑的是应用原本的前台逻辑（画面照渲染、只是没人看）。

**代价与边界**（务必看清再开）：

- **省面板不省 CPU**：真机实测熄屏期间目标游戏稳定吃 0.3~0.5 个核（100 秒内 CPU 时间单调上涨、无衰减），整机功耗从「亮屏挂机约 1.4~2.2 W」降到「约 0.5~1.0 W」；但如果拿「电源键熄屏待机 0.05~0.15 W」当基准，它是那个的 5~10 倍。**长时间扣着跑会明显发热**，所以文案里从不写「省电挂机」。
- **做不到 Doze**：设备不睡是这套方案的前提，想「熄屏后进入深度省电还继续跑」是不可能的。
- **做不到输入注入**：没有无障碍、没有 root，熄屏后不能替游戏点屏；挂机靠目标应用自己的自动战斗 / 采集逻辑。
- **依赖真实遮挡**：Android 没有给接近传感器注入数值的接口（数据从 HAL 直进 `SensorService`），软件伪造不了「被盖住」。扣在纸上、桌面、口袋里都行；腾空举着不行。
- **锁的寿命**：只在挂机期间举着；点「关闭」、收工、或者**须弥芥子进程被系统杀掉**时都会放掉——UserService 里挂了 `linkToDeath`，宿主一死就自己 `releaseWakeLock` 并退出进程，不会留下「屏幕一进兜就灭、整机全速跑」却没人管的幽灵锁。
- **机型差异**：能不能用取决于该 ROM 允不允许 shell 身份持 `PROXIMITY_SCREEN_OFF`。HyperOS 4 / Android 17 实测可用；别的 ROM 请先按 §10 的探针脚本验证（失败时降级为「开关能点、屏幕不灭」，不会崩）。

**顺带修正的两处看门狗行为**（不开倒置熄屏时完全不受影响）：

- 判「屏幕是否亮着」从 `PowerManager.isInteractive` 改成 `DisplayManager` 的 `Display.STATE_ON`。原因：接近锁下屏幕已经关了，`isInteractive` 仍然是 `true`，用它判会一直走 2 s 快档、白白多跑 10 倍 `dumpsys`。改完熄屏期间自动降到 20 s 一拍。
- 熄屏期间**暂停掉线判定**：真熄屏会让 `visibleRequested` 变 `false`、任务行在 `dumpsys` 里整段消失，照旧逻辑会「连续 3 拍不可见 → force-stop 重开」，等于每十几秒把正在挂的游戏掐死一次。现在只要「已开启倒置熄屏 + 屏幕是关的」，就只记一行日志、不记账、不重开。


## 3. 依赖了手机 OS 的哪些能力

| 能力 | 实际用的东西 | 为什么必须有 |
|---|---|---|
| 自由窗口 | `am start --windowingMode 5`、`am task resize <id> l t r b` | 唯一能在本机跑通的「小窗保活」路径（本机 `am start --bounds` 不支持） |
| 任务 / 窗口状态 | **1.43 起优先走隐藏 API**（`IActivityTaskManager`，一次 Binder 约 0.7 ms）；不可用时解析 `dumpsys activity activities` 的 `* Task{...}` 行 | 取窗口矩形、`visible`、`visibleRequested`、`mode=freeform`、`U=0/999`；判断窗口是否被系统搬走 |
| shell 执行通道 | **Shizuku**：`Shizuku.newProcess("sh","-c",cmd)`（uid 2000） | 上面这些 `am` / `cmd` / `dumpsys` 都要 shell 权限；Shizuku 提供「一次授权、无需 root」的通道 |
| 悬浮 Dock | `SYSTEM_ALERT_WINDOW` + 前台服务（`specialUse`） | 常驻一条可点的悬浮图标条；同时让编排服务不被回收 |
| 屏幕开关 | `ACTION_SCREEN_ON` / `ACTION_SCREEN_OFF` + `DisplayManager` 的 `Display.STATE_ON`（**动态注册 + `registerDisplayListener`，都不需要权限**） | 熄屏降频、亮屏恢复 2 s 节拍。1.4 起改看 `Display` 状态：倒置熄屏下屏幕已关，但 `PowerManager.isInteractive` 仍是 `true` |
| 传感器关屏（1.4） | Shizuku UserService 里反射 `IPowerManager.acquireWakeLock`，`PROXIMITY_SCREEN_OFF_WAKE_LOCK`（flags `0x20`），tag `miniworld:pocket` | 第三方 App 身份持这把锁会被系统标 `DISABLED`，只有 shell（uid 2000）身份是 `ACQ`；用来让屏幕真灭而设备不睡（见 §2.1） |
| 兜底唤醒 | `AlarmManager.setAndAllowWhileIdle`（**不需要权限**） | ROM 把整个进程挂起时，唯一还能从进程外把自己叫醒的通道 |
| 开机自启 | `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` | 重启后恢复 Dock（挂机场景仍需手动「启动」） |

**不依赖**：root、无障碍服务、Xposed/LSPosed、虚拟屏、任何系统 hook。

## 4. 需要赋予的权限

| 权限 | 类型 | 为什么需要 |
|---|---|---|
| `moe.shizuku.manager.permission.API_V23` | Shizuku | 以 shell(uid=2000) 执行 `am` / `cmd` / `dumpsys` |
| `SYSTEM_ALERT_WINDOW` | 特殊（需手动开） | 画常驻悬浮 Dock。**硬门槛**：没它就是一块什么都点不动的界面 |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_SPECIAL_USE` | 普通 | 承载 Dock 与窗口编排的前台服务（`PROPERTY_SPECIAL_USE_FGS_SUBTYPE` = 「保持多窗口工作台的悬浮 Dock 与窗口编排常驻」） |
| `POST_NOTIFICATIONS` | 运行时（13+） | 前台服务通知可见，用户能确认「正在挂机」 |
| `QUERY_ALL_PACKAGES` | 普通（敏感） | 「更换」里列出可挂机的应用；只在本地读包名与图标 |
| `RECEIVE_BOOT_COMPLETED` | 普通 | 开机后恢复 Dock |
| `VIBRATE` | 普通 | Dock 长按触感反馈 |

> **没有 `INTERNET` 权限**：应用不联网、不上传任何数据。

> 1.4 的「倒置熄屏」**没有新增任何权限**：`WAKE_LOCK` 是拿在 shell 身份的 UserService 里的，App 自己既不申请也不持有。

## 5. 针对本机调过的参数与对应代码

下列参数都是在一台 **Xiaomi HyperOS 4 / Android 17、1220×2656、375dp 宽** 的真机上试出来的；换机型时大概率要重调（见 §7）。

### 5.1 参数表

| 参数 | 当前值 | 位置 | 为什么是这个值 |
|---|---|---|---|
| 隐形小点位置 | 真实屏幕右下再外移 `+16 / +34` px | `app/.../window/WorkbenchController.kt:775`（`DOT_OUT_X/Y` 在 `:896-897`） | 让**小点 + 系统给自由窗口画的装饰**一起落到屏幕外；留 16/34 px 余量，装饰才不外露 |
| 小点尺寸 | 2×2 px | 同上 | 只要窗口「可见」即可保活，占用越小越好 |
| 看门狗节拍 | 亮屏快档 2 s / 空闲 5 s / 熄屏 20 s | `app/.../window/TickPolicy.kt:16,19` | 取一拍状态的开销取决于通道：**隐藏 API 约 0.7 ms**（1.43 起，`PocketService` 已连接时）；否则要起一个 `sh` 跑一条 `dumpsys`（实测约 70 ms、108 KB）。熄屏时用户不看屏幕，降到 20 s；熄屏兜底最长也就晚 20 s。**空闲 5 s**（1.2 起）：动过窗口后 10 秒内仍用 2 s 快档（窗口要「先小后大」两步才落位，确认必须跟得上），之后没动静就降到 5 s——只多晚 3 秒发现跑偏，文本量少 60% |
| 动过窗口后的快档保持 | 10 s | `TickPolicy.kt:26` | `resize` 在本机要「先小后大」两步才落位，确认必须跟得上 |
| 开工首拍延迟 | 2 s（1.2 起；更早是 6 s） | `TickPolicy.kt:29` | 启动后的收拾工作交给补课循环，看门狗不必再干等；真机开工 5.34 → 3.31 s |
| 心跳日志间隔 | 5 min（按时间算，不按拍数） | `TickPolicy.kt:32` | 两种节拍下都是 5 分钟一条，日志好读 |
| 漏拍判据 | `两拍 + 5 s` | `TickPolicy.kt:58` | 真机复现过**整进程被挂起 13.5 分钟**，需要一条能自证的判据 |
| 闹钟兜底 | 10 min（实测投递 8–15 min） | `TickPolicy.kt:41` | 进程内巡检线程会跟进程一起被冻住，只能靠系统闹钟从外部唤醒。`setAndAllowWhileIdle` 不是精确闹钟，`dumpsys alarm` 里 `window` 可达 7.5 分钟、doze 下还会往后推，所以真实兜底延迟是「≥10 分钟、最坏约 15 分钟」 |
| 两步摆位 | 缩到 3/5 → 200 ms（校正）/ 350 ms（浮出）→ 目标 | `WorkbenchController.kt:409-410,710-711` | 单次 `resize` 在转屏后经常不生效 |
| 浮窗尺寸 | 可用宽的 3/4，16:9，居中 | `WorkbenchController.kt:788`（`overlayBounds`） | 横屏游戏是 16:9，窗口同比例画面才铺满、触控映射才对 |
| Dock 宽度 / 图标 | 48dp / 40dp，空闲 4 s 淡化到 `alpha=0.35`，200 ms 动画 | `app/.../service/DockView.kt:52-61,263` | 这台机器只有 375dp 宽，早先 70dp 的 Dock 会吃掉右边 1/5 |
| 系统栏内缩兜底 | 状态栏 26dp / 导航栏 16dp | `app/.../system/ScreenMetrics.kt:61-62` | 服务在后台取不到窗口上下文，只能用系统资源 + 兜底值 |
| 开工补课 | 每轮间隔 800 ms、最多 12 轮；**漂移清零后再确认一轮**就收工 | `app/.../window/SettlePolicy.kt` | 窗口刚起来时会乱跳，固定空等 3 轮纯属浪费；真机开工 5.34 → 3.31 s |
| 掉线判定 | 连续 **3 拍**（快档约 6 s、空闲档约 15 s）找不到任务才算 | `SettlePolicy.kt` 的 `DropPolicy.MISS_TICKS_TO_LOST` | 单拍读不到只当抖动——一次 `dumpsys` 失败不能当成"挂机没了"去动窗口 |
| 自动重开 | 最多 2 次，两次间隔 ≥10 s，先 `force-stop` 再等 1.5 s | `DropPolicy.MAX_RELAUNCH` / `RELAUNCH_GRACE_MS` | UE4 游戏起得慢，3 秒就重开会被自己顶掉；任务没了但进程还挂着时 `am start` 起不来 |
| 自检采样窗口 | 最近 20 次（只存内存） | `app/.../system/Metrics.kt` | 只为了给 P50/P95 一个样本量，不落盘、不上报 |

### 5.2 关键代码段

**节拍策略**（`window/TickPolicy.kt`，纯函数、可单测）：

```kotlin
const val TICK_MS = 2_000L            // 亮屏
const val TICK_MS_SCREEN_OFF = 20_000L // 熄屏
const val FAST_HOLD_MS = 10_000L       // 刚动过窗口 → 保持快档
const val ALARM_INTERVAL_MS = 10 * 60 * 1000L

fun intervalMs(screenOn: Boolean, fastUntil: Long, now: Long): Long =
    if (!screenOn && now >= fastUntil) TICK_MS_SCREEN_OFF else TICK_MS

fun stallThresholdMs(intervalMs: Long): Long = intervalMs * 2 + 5_000L
fun isStalled(now: Long, lastTickAt: Long, intervalMs: Long): Boolean =
    now - lastTickAt > stallThresholdMs(intervalMs)
```

**屏幕外小点**（`window/WorkbenchController.kt:775`）：

```kotlin
private fun dotBounds(): Bounds {
    val s = ScreenMetrics.read(appContext)          // 真实屏幕，不是挖掉系统栏的可用区
    val left = s.width + DOT_OUT_X                  // DOT_OUT_X = 16
    val top = s.height + DOT_OUT_Y                  // DOT_OUT_Y = 34
    return Bounds(left, top, left + 2, top + 2)     // 2×2，整块在屏幕外
}
```

**保活命令**（`system/KeepAlive.kt:31-48`，全部按用户号下发，可逐条撤销）：

```kotlin
"cmd deviceidle whitelist +$pkg"                                            // 电池优化白名单（全机，无 --user）
"am set-inactive --user $userId $pkg false"                                 // 标记为活跃
"am set-standby-bucket --user $userId $pkg active"                          // 待机桶 → active
"cmd appops set --user $userId $pkg RUN_ANY_IN_BACKGROUND allow"
"cmd appops set --user $userId $pkg RUN_IN_BACKGROUND allow"
```

> 只做这 5 条。唤醒锁、关闭整机省电、改 MIUI 自启动这类影响面大的开关**故意不做**：用户要的是「这个应用掉线」，不是「整机省电策略关掉」。

**启动策略链**（`system/FreeformController.kt:137`）：从零特权到高特权逐级尝试，第一个成功即停，并记下成功的那条：

1. App 内 `startActivity` + `ActivityOptions.setLaunchBounds()`（+ 反射 `setLaunchWindowingMode`，被 hidden-API 拦下就降级）
2. `am start --user <U> -n <组件> --windowingMode 5 [--bounds l t r b]`
3. 全屏 `am start` → `am task resize <id> l t r b`
4. 厂商小窗广播（可选，装了对应模块才有）

**命令能力探测**（`FreeformController.kt:70`）：不猜「这个 ROM 支不支持 `--bounds`」，而是读一次 `am help` 的输出再决定走哪条策略（`TaskInspector` 与 `focus` 的可用性另由实测决定，因为 Android 17 的 `am help` 根本不列 `focus`）。

**关闭一个应用**（`FreeformController.kt:350`）：只发 `force-stop` 不够——最近任务里的卡片还在，点它能冷启动回来。所以：

```kotlin
ShellRunner.exec("am force-stop --user $userId $packageName")  // 用户号必写：否则主系统与分身两份一起被杀
ShellRunner.exec("am stack remove $id")                        // 摘掉后台卡片（`am task remove` 不存在）
```

**用户号必须一路带着**（`FreeformController.kt:119-135`）：不写 `--user` 时，装了手机分身的应用会弹出「选哪一个」的系统选择框，表现为启动失败。所有命令一律显式 `--user 0` 或 `--user 999`。

### 5.3 其他被真机逼出来的实现细节

- **落盘日志 `diag.log`**（`system/Diag.kt`）：这台机器把 logcat 的 main 缓冲区抽干了，读不到任何应用日志，所以关键事件自己写到 `Android/data/com.miniworld/files/diag.log`；1.12 起只记「失败 + 每 5 分钟一条心跳」。
- **`resize` 按需复查**（`FreeformController.kt:275`，`verify` 参数）：只看退出码会被 ROM 骗过去，所以要回读 `dumpsys` 的矩形比对（容差 24 px）。但这次回读本身又是一份约 108 KB 的 `dumpsys`，所以只有「结论要参与决策」的调用方才复查；纯摆位的调用方传 `verify = false`，交给下一拍统一判定。
- **主页「自检 ▸」**（`system/SelfCheck.kt` + `system/Metrics.kt`）：默认收起，点开在后台线程跑几条只读命令，出一屏 9 行短句——Shizuku / shell 用户 / 挂机用户（分身时标「小米手机分身」）/ 保活白名单 / 后台运行 / 待机桶 / 冻结器 · 自由窗口 / 每拍 `dumpsys` 的大小、命令耗时与**解析耗时** / 校正次数；标题带采集时刻，点启动或关闭后自动重采（否则会显示启动前的旧值，看着像"没生效"）。排障不必再连电脑读 `diag.log`。`dumpsys` 那条原始输出带 `time=+77d15h47m41s188ms ago` 这类超长尾巴，会折行把后面几行顶出屏幕，所以先翻译成短值再显示。
- **分身场景下组件串要连用户号一起存**（`WorkbenchController.ensureUser`）：`FreeformController` 是按组件串尾部的 `@999` 推 `--user` 的，推不出来**默认 0**。凡是从任务列表重建出来的启动目标都要补齐后缀，否则会安静地去操作主系统那一份，日志还写「重开成功」。
- **「任务不见了」要连续多拍才成立**（`window/SettlePolicy.kt`）：单拍读不到只当抖动、整拍跳过；连续 3 拍才判掉线，然后界面、通知、日志三处提示，并自动重开（最多 2 次、间隔 ≥10 秒、先 `force-stop` 再等 1.5 秒冷启动）。前景既不是桌面也不是自己时**不抢画面**——用户正在看别的 App，抢回来只会打断他。
- **保活命令合并成一条**（`system/KeepAlive.kt` 的 `applyBatch`）：5 条命令用 `;` 拼成一条 `sh` 脚本，每条挂 `|| echo __FAIL__:key`，靠标记还原每一步的成败——语义不变，但从 5 个 `sh` 进程变成 1 个。
- **地址串不能带逗号**：`am task resize` 要 4 个空格分隔的数字，逗号串必抛 `NumberFormatException`。
- **焦点交还只发一条命令**（`WorkbenchController.kt:129`）：窗口被系统顶成 `topDisplayFocusedRootTask` 时，只对「用户此刻真正在看的那个任务」发一条 `am task focus`，**不动任何几何**；单应用小点模式下如果窗口在系统眼里仍可见，一拍都不抢前台——否则手势导航的侧滑返回会被 2×2 小点吃掉。

## 6. 构建与运行

```bash
# 需要：JDK 17、Android SDK（compileSdk 35）、Gradle 8.9+
./gradlew assembleDebug testDebugUnitTest        # APK → app/build/outputs/apk/debug/
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Windows 上本机 `tools/` 里有 `build-apk.bat` 与 `setup-build-env.ps1` 可一键跑完上面两步 —— 但 **`tools/` 不在仓库里**（见 §11），clone 下来需要自己写或按上面的命令手敲。单测共 **125 个用例 / 14 个纯 JVM 测试文件**（按 `model` / `window` / `system` 三组分布，含真机 `dumpsys` 夹具 `TaskInspectorFixtureTest`），不需要设备。

跑起来需要三步：

1. 装 [Shizuku](https://shizuku.rikka.app/) 并用 adb / 无线调试启动它的服务；
2. 打开须弥芥子，首页三行权限全绿（Shizuku / 悬浮窗 / 通知）；
3. 「更换」选一个应用 → 「启动」。图标条出现后点图标即浮出、再点收回；「关闭」结束它并摘卡片。

## 7. fork 之后怎么适配自己的手机

代码里**没有硬编码任何目标应用**，没有 root / 无障碍依赖；要改的基本只有「设备相关常量」。推荐流程：

**第 0 步：先测命令面，别先改代码**

```bash
adb shell 'am help' | grep -E 'windowingMode|--bounds|resize <TASK_ID>|focus'
adb shell 'am task resize <id> 0 0 100 100'    # 真跑一次，看是成功还是 Unknown command
adb shell dumpsys activity activities | head -40   # 确认能读到 * Task{...} 与 bounds
```

`tools/archive/probe-hyperos.ps1`（Windows）/ `tools/archive/probe-hyperos.sh` 会把这一圈探测跑完。

**第 1 步：只改这些常量**（一次改一个，改完跑 `./gradlew testDebugUnitTest`）

| 想改什么 | 改哪里 | 什么时候需要改 |
|---|---|---|
| 小点外移量 | `WorkbenchController.kt` 的 `DOT_OUT_X/Y`（16/34） | 屏幕上还能看到一条边/一圈装饰 → 加大；完全看不见后可以减小 |
| 节拍 | `TickPolicy.kt` 的 `TICK_MS` / `TICK_MS_SCREEN_OFF` | 想更省电（熄屏 30 s）或更跟手（熄屏 10 s） |
| 浮窗比例 | `WorkbenchController.kt` 的 `overlayBounds()`（3/4 与 9/16） | 你的目标应用不是 16:9 横屏；或想要更大的浮窗 |
| Dock 宽度 / 图标 / 淡化 | `DockView.kt` 的 `WIDTH_DP = 48f`、`iconSize = 40f`、`idleAlpha = 0.35f` | Dock 挡屏幕或太小点不着 |
| 系统栏兜底 | `ScreenMetrics.kt` 的 26dp / 16dp | 你的 ROM 读不到 `status_bar_height`，导致窗口被状态栏压住 |
| 包名 | `app/build.gradle.kts` 的 `applicationId` | 想和别人的安装包共存 |

**第 2 步：三个「可选开关」**

- **你的 ROM 不给自由窗口画装饰** → 小点可以放回屏幕内右下角（把 `dotBounds()` 改成 `Bounds(w-2, h-2, w, h)`），可读性更好；
- **你的机器 logcat 正常** → 可以把 `Diag.log` 换成普通 `Log`，不必落盘；
- **你没有小米手机分身** → `userId` 恒为 0，999 相关分支可以完全忽略（不用删）。

**第 3 步：验收（在真机上一项项过）**

1. 小点在屏幕上真的看不见（含转屏）；
2. 挂机 10 分钟后目标进程仍是 `curProcState=2`（TOP）、`isFrozen=false`；
3. 侧滑返回（手势导航）正常落在你正在用的应用上，不会被小点吃掉；
4. 上滑回桌面 / 打开别的竖屏应用后，窗口最多 2 s 内被扔回屏幕外；
5. 点 Dock 图标能浮出、再点能收回；「关闭」后最近任务里没有卡片。

**第 4 步：vibecoding 的推荐姿势**

把本 README 的 §5.1 参数表 + §7 的两张表原样丢给 AI，然后要求：

> 「只改设备相关常量，不改架构；每改一处跑一次 `./gradlew testDebugUnitTest`；改完告诉我该在真机上验证哪几条。」

架构稳定、常量集中、纯函数有单测——这正是为了让 AI 改得动而刻意保持的形状。

## 8. 已知限制与注意事项

- **ROM 省电策略可能把整个进程挂起**（本机实测过 13.5 分钟零执行）。应用侧有三层自愈：单拍异常仍旧续拍、60 s 巡检补拍、10 分钟闹钟兜底；但**请务必在系统设置里把本应用设为「无限制」省电并允许自启动**，否则兜底也可能一起被冻住。
- **服务未导出**（`exported=false`，安全考虑）：只能通过界面启停，不能从 adb 直接拉起；自动化测试请用 `input tap`，并确保屏幕亮、且本应用窗口在最前。
- **悬浮窗权限与 Shizuku 是硬门槛**，两者缺一应用基本不可用。
- **本机实测（1.12）**：后台亮屏连续 26 分钟零漏拍，心跳 5 分钟一条（抖动 <200 ms）。
- `diag.log` 上限 512 KB，超了整个文件重来（只记关键事件，正常不会到）。
- 「关闭」走 `force-stop` + `am stack remove`；摘卡片依赖 ROM 把任务 id 当 root task id（现代 Android 成立）。
- 非本机机型 / 非小米 ROM 可以跑，但 §5.1 的参数都需要按 §7 重调。

## 9. 目录结构

```
app/src/main/java/com/miniworld/
├── MainActivity.kt / App.kt        # 唯一界面与入口
├── apps/AppCatalog.kt              # 可挂机应用清单
├── data/SceneStore.kt              # 场景持久化（含 userId）
├── model/                          # Bounds / Slot / LiveWindow / AppTargets
├── service/
│   ├── WorkbenchService.kt         # 前台服务（唯一入口：START / STOP 动作）
│   ├── DockView.kt                 # 悬浮图标条（自绘 View）
│   └── BootReceiver.kt             # 开机恢复
├── shizuku/                        # ShellRunner / ShizukuGateway（shell 通道）
├── system/
│   ├── FreeformController.kt       # 自由窗口：启动策略链 / resize / focus / 关闭
│   ├── TaskInspector.kt            # 解析 dumpsys，拿任务与窗口状态
│   ├── KeepAlive.kt                # 5 条保活命令 + 只读审计
│   ├── ScreenMetrics.kt            # 屏幕尺寸与系统栏内缩
│   └── Diag.kt                     # 落盘日志
├── ui/WorkbenchRoot.kt             # Compose 首页
└── window/
    ├── WorkbenchController.kt      # 编排器 + 看门狗（本项目的心脏）
    ├── LayoutEngine.kt             # 纯函数布局
    ├── TickPolicy.kt               # 纯函数节拍策略
    └── ReconcilePolicy.kt          # 纯函数：该不该校正 / 该不该抢前台（看门狗三条判据）

app/src/test/…                      # 98 个 JVM 单测（含真机 dump 夹具）
docs/                               # 项目文档 / 开发文档 / 版本记录 / 真机验证清单
snapshots/                          # 本地快照（含 APK）——**gitignore，不随仓库发布**
tools/                              # 构建、探测、验证、发布脚本——**gitignore，不随仓库发布**
```

## 10. 开发 / 验证工具

| 文件 | 用途 |
|---|---|
| `tools/archive/probe-hyperos.ps1` / `.sh` | 一次性探测本机 `am` 命令面与窗口能力（已归档，见 `tools/archive/`） |
| `tools/archive/verify-layout.py` / `verify-taskinspector.py` / `verify-probe-sh.py` | 离线核对纯函数输出与 `dumpsys` 解析（已归档） |
| `tools/build-apk.bat` / `setup-build-env.ps1` | Windows 上开箱构建 |
| `tools/release.ps1` / `.cmd` | 一把跑完：版本号 → 编译+单测 → 装机核对 → 快照 → commit → tag |
| `tools/release-gh.ps1` | 发 GitHub Release：说明自动取 `docs/版本记录.md` 对应小节，附件取快照里的 APK（`-DryRun` 只看不发，`-Force` 覆盖已发的） |
| `tools/Push-To-GitHub.cmd` | 双击推送：先显示改了什么、要上传哪些提交，**等你按一下回车**，然后才执行 `git add -A` → `git commit` → `git push origin main`，**再单独推你指定的那个 tag**（不指定就只推分支，`--tags` 永远不用；只推一次，失败就停下说明原因，不重试） |
| `tools/Release-To-GitHub.cmd` | 双击发版：问你要发哪个版本（空 = 最新 tag），**等你确认**，然后创建一个 Release 并上传该版本的 APK（同样只做一次，不重试；已发过的版本会停下提示，加 `-Force` 才会覆盖） |
| `tools/doc-sync.ps1` / `.cmd` | 按锚点表批量改文档（`路径 \|\|\| 原文 \|\|\| 新文`，支持 `-Check` 只报不改） |

这些 `.cmd` 都放在本仓库自己的 `tools/` 里，靠脚本位置认仓库根（上一级目录），所以换一台机器或另一个项目只要把 `tools/` 一起带走即可。`Push-To-GitHub.cmd` 会先找 `..\..\PortableGit\cmd\git.exe`，找不到再退回 PATH 上的 `git`。

发完版本记得把 tag 一起推上去：`git push origin main --tags`。

## 11. 版本与快照

每个可用的版本都在本地 `snapshots/<版本>-<一句话>/` 下留了一份完整快照（源码 + `须弥芥子-<版本>.apk`），并打了同名 git tag。详细改动见 [docs/版本记录.md](docs/版本记录.md)。

> **仓库里不含 `snapshots/` 和 `tools/`**：快照每个版本 20 MB 上下、纯冗余，脚本属于作者的个人工作流，两者都在 `.gitignore` 里，只留在作者本机。想要某个版本的源码，`git checkout <tag>` 即可；想要装 APK，去 Releases 页面下。

| 版本 | 一句话 | 快照目录（本地） |
|---|---|---|
| 1.0 | 首个可用正式版 | `snapshots/1.0-正式版` |
| 1.01 | 项目改名为 miniworld | `snapshots/1.01-改名版` |
| 1.02 | 修复手机分身误伤与收工遗留 | `snapshots/1.02-分身与收工修复` |
| 1.1 | 小点移到屏幕外 + 修复侧滑返回失效 | `snapshots/1.1-屏幕外小点与侧滑修复` |
| 1.11 | 看门狗降耗 + 日志降噪 | `snapshots/1.11-看门狗降耗与日志降噪` |
| 1.12 | 熄屏降压 + 看门狗自检与闹钟兜底 | `snapshots/1.12-熄屏降压与看门狗自检` |
| 1.2 | 提效（少跑命令、少读文本）+ 掉线自愈 | `snapshots/1.2-提效与掉线自愈` |
| 1.3 | 空闲档降到 5 秒 + 真机解析夹具 | `snapshots/1.3-空闲降频与解析夹具` |
| 1.4 | 倒置熄屏：扣下手机即熄屏，挂机不停 | `snapshots/1.4-倒置熄屏` |

### 安装与签名（换机器时容易踩）

发出去的 APK 是 **debug 签名**的（`release` 构建类型没有配 `signingConfig`）。debug 密钥在 `%USERPROFILE%\.android\debug.keystore`，**每台电脑各自生成、互不相同**，由此产生两种完全不同的结果：

| 情况 | 结果 |
|---|---|
| 同一台电脑重新编译后装 | 签名一致，`adb install -r` 直接覆盖 —— 权限、场景存档、`diag.log` 全部保留 |
| 换一台电脑（或删过 `.android` 目录）编译后装 | 签名不同，覆盖安装被系统拒绝（`INSTALL_FAILED_UPDATE_INCOMPATIBLE`）。必须先卸载再装：场景、倒置熄屏开关、Shizuku 授权、悬浮窗、通知权限都要重设一遍 |

所以换机后要装包，先确认是不是同一台机器构建的；不是就按「卸载重装 + 重设」来安排，别指望覆盖。

## 12. 免责声明

本项目按「现状」提供，仅供学习、研究与个人使用；作者不对任何数据丢失、账号风险或违反第三方应用服务条款的后果负责。请遵守你所在地区的法律法规与相关应用的用户协议。

## 13. License

[MIT](LICENSE) © 2026 Morgan00GZ —— 随便用、随便改，出事别找我（详见 [LICENSE](LICENSE)）。
