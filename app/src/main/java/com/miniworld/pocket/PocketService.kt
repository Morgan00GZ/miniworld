package com.miniworld.pocket

import android.content.ComponentName
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.util.Log
import android.os.WorkSource
import java.lang.reflect.Method

/**
 * 「倒置熄屏」的提权侧实现：**跑在 Shizuku 的 UserService 进程里（shell, uid=2000）**，
 * 不是应用自己的进程 —— 这一点是本功能的全部前提，别改成普通 Service。
 *
 * 为什么必须走 shell：接近传感器关屏锁（PROXIMITY_SCREEN_OFF_WAKE_LOCK）由系统
 * 在 PowerManagerService 里按「应用身份 + 是否后台」双重把关。真机实测（2026-11-26，
 * Redmi 25098PN5AC / Android 17）：
 *  - 应用自己 acquire（即使常驻通知的前台服务在跑、isForeground=true）→ 锁被标 DISABLED，
 *    屏幕不灭；退到后台以后更是直接被禁用；
 *  - 以 uid=2000 调同一个 acquireWakeLock → 锁正常 ACQ，遮住传感器后屏幕真灭、
 *    设备不睡（wakefulness 仍是 Awake）、前台游戏 CPU 持续增长、声音不断。
 * 所以这里直接拿 Hidden API，经由 ServiceManager 反射，不依赖任何第三方 native 库。
 *
 * 生命周期：由 PocketClient 通过 Shizuku.bindUserService 绑定；用户关闭或
 * 进程被回收时 releaseWakeLock。daemon=false，进程随解绑退出，不会常驻。
 */
class PocketService : IPocketService.Stub() {

    /** 锁的凭据。同一个 token 才能释放；一个服务进程只需要一把锁。 */
    private val token = Binder()

    private var power: Any? = null
    private var holding = false
    private var deathRecipient: IBinder.DeathRecipient? = null

    /** 最近一次调用的细节，只用于诊断（写进应用的 diag.log，本机 logcat 读不到）。 */
    private var diagnose = "未调用"

    override fun acquire(): Boolean {
        if (holding) return true
        val manager = try {
            power ?: loadPowerManager().also { power = it }
        } catch (t: Throwable) {
            diagnose = "拿不到 power 服务：${t.javaClass.simpleName}: ${t.message}"
            return false
        }
        val method = pickAcquireMethod(manager)
        if (method == null) {
            diagnose = "没有 acquireWakeLock(IBinder,int,String,String,...) 签名"
            return false
        }
        val args = buildAcquireArgs(method)
        return try {
            method.invoke(manager, *args)
            holding = true
            diagnose = "ok · ${signatureOf(method)}"
            true
        } catch (t: Throwable) {
            // InvocationTargetException 会把真正的原因包在 cause 里，必须拆开看。
            val cause = t.cause ?: t
            holding = false
            diagnose = "调用失败 · ${signatureOf(method)} · ${cause.javaClass.simpleName}: ${cause.message}"
            false
        }
    }

    override fun release(): Boolean = releaseLock()

    override fun shutdown() {
        releaseLock()
        diagnose = "shutdown"
        // 先让这次 binder 调用回完再退场，否则客户端会收到 DeadObjectException
        Thread {
            Thread.sleep(200)
            System.exit(0)
        }.apply { isDaemon = false }.start()
    }

    /** 放锁的实际动作；正常关闭和「宿主已死」两条路都走这里。 */
    private fun releaseLock(): Boolean {
        if (!holding) return true
        val manager = power ?: return true
        return try {
            val method = manager.javaClass.methods.firstOrNull {
                it.name == "releaseWakeLock" && it.parameterTypes.size == 2
            } ?: return false
            method.invoke(manager, token, FLAGS)
            holding = false
            diagnose = "released"
            true
        } catch (t: Throwable) {
            diagnose = "释放失败：${t.javaClass.simpleName}: ${t.message}"
            false
        }
    }

    /**
     * 宿主进程的死亡通知。
     *
     * 为什么需要它：UserService 跑在 shell 进程里，和应用进程是两条命。应用被强停或崩掉时
     * binder 会断，但锁不会自己松开 —— 那把 PROXIMITY 锁留在 shell 里，手机一进兜就变成
     * 「屏幕灭 + 整机全速跑」，用户毫无感知。真机验过：强停应用后锁还 ACQ 着。
     */
    override fun watchDeath(client: IBinder) {
        if (deathRecipient != null) return
        val recipient = IBinder.DeathRecipient {
            Log.i(LOG_TAG, "宿主进程已结束，主动放锁并退出")
            runCatching { releaseLock() }
            // 放锁之后自己退场：Shizuku 不一定会来收这个进程（真机测过，应用强停后
            // 它会一直挂在 ps 里），留着就是一个空转的 shell 进程。
            System.exit(0)
        }
        // 必须自己攥着引用：Binder 内部对 recipient 只持弱引用，本地变量被回收后就收不到回调
        deathRecipient = recipient
        runCatching { client.linkToDeath(recipient, 0) }
            .onFailure {
                diagnose = "监听宿主死亡失败：${it.message}"
                Log.w(LOG_TAG, diagnose)
            }
    }

    override fun isHolding(): Boolean = holding

    // ---------------------------------------------------------------- 任务列表（R5）

    /**
     * 任务列表查询：一次 Binder 调用拿到结构化数据。
     *
     * 为什么放在这里：本服务跑在 shell（uid=2000），`IActivityTaskManager` 的 `getTasks` /
     * `getAllRootTaskInfos` 需要 `MANAGE_ACTIVITY_TASKS`，shell 正好有；而应用自己
     * （untrusted_app）既没权限，也拿不到这个 binder。
     *
     * 与 dumpsys 的关系：真机探针实测两者在 `taskId` / `userId` / `mBounds` / `mode` 上
     * 逐字段一致（含分身 999 与屏幕外 2×2 小点）。但这里**不提供 `topResumedActivity`**
     * ——`RunningTaskInfo` 没有等价字段，只有 `isFocused`。所以「用户此刻在看哪个任务」
     * 仍由应用侧用 dumpsys 取，且只在需要时取。
     */
    override fun queryTasks(): String = runCatching { queryTasksInner() }
        .getOrElse { "!${it.javaClass.simpleName}: ${it.message}" }

    private fun queryTasksInner(): String {
        val service = activityTaskManager()
        val api = Class.forName("android.app.IActivityTaskManager")

        // **必须优先 getAllRootTaskInfos**：`getTasks` 返回的 `RunningTaskInfo` 在真机上
        // **不填 `bounds`**（只有 `lastNonFullscreenBounds`），拿它当几何会让每一拍都判成
        // "尺寸不对"，进而每拍发两条 resize —— 1.43 首版实测踩到过（日志里 `校正：… null ->`）。
        // `RootTaskInfo` 带 `mBounds`，代价是会多出几个不带 topActivity 的系统容器壳，
        // 下面按"没有 topActivity 就跳过"过滤掉。
        val tasks = runCatching {
            api.getMethod("getAllRootTaskInfos").invoke(service) as? List<*>
        }.getOrNull() ?: runCatching {
            api.getMethod(
                "getTasks",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            ).invoke(service, 64, false, false, 0) as? List<*>
        }.getOrNull() ?: return "!getAllRootTaskInfos 与 getTasks 都不可用"

        val sb = StringBuilder()
        var count = 0
        for (task in tasks) {
            if (task == null) continue
            val id = intField(task, "taskId") ?: continue
            val top = (field(task, "topActivity") as? ComponentName)
                ?.let { "${it.packageName}/${it.className}" }.orEmpty()
            // 没有 topActivity 的项是系统的小窗容器壳，不承载应用，直接跳过
            if (top.isEmpty()) continue
            val visible = boolField(task, "isVisible") ?: boolField(task, "visible") ?: false
            val focused = boolField(task, "isFocused") ?: false
            val b = boundsOf(task)
            sb.append(id).append('\t')
                .append(top.substringBefore('/')).append('\t')
                .append(intField(task, "userId") ?: 0).append('\t')
                .append(b[0]).append('\t').append(b[1]).append('\t')
                .append(b[2]).append('\t').append(b[3]).append('\t')
                .append(if (visible) 1 else 0).append('\t')
                .append(windowingModeOf(task)).append('\t')
                .append(if (focused) 1 else 0).append('\t')
                .append(top).append('\n')
            count++
        }
        if (count == 0) diagnose = "queryTasks 返回 0 项（服务在，但没拿到任务）"
        return sb.toString()
    }

    /** `ServiceManager.getService("activity_task")` —— **不是 "activity"**，见探针记录。 */
    private fun activityTaskManager(): Any {
        cachedAtm?.let { return it }
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java)
            .invoke(null, "activity_task") as? IBinder
            ?: throw IllegalStateException("activity_task service 不存在")
        val stub = Class.forName("android.app.IActivityTaskManager\$Stub")
        val iface = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        cachedAtm = iface
        return iface
    }

    @Volatile
    private var cachedAtm: Any? = null

    /** 沿父类链找字段：`RootTaskInfo` / `RunningTaskInfo` 的字段分散在自己和 `TaskInfo` 上。 */
    private fun field(target: Any, name: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null && c != Any::class.java) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(target)
            } catch (_: Throwable) {
                // 继续往上找
            }
            c = c.superclass
        }
        return null
    }

    private fun intField(target: Any, name: String): Int? = field(target, name) as? Int

    private fun boolField(target: Any, name: String): Boolean? = field(target, name) as? Boolean

    private fun boundsOf(task: Any): IntArray {
        val r = field(task, "bounds") ?: return intArrayOf(0, 0, 0, 0)
        return intArrayOf(
            (field(r, "left") as? Int) ?: 0,
            (field(r, "top") as? Int) ?: 0,
            (field(r, "right") as? Int) ?: 0,
            (field(r, "bottom") as? Int) ?: 0
        )
    }

    /** `Configuration.windowConfiguration.getWindowingMode()`：标准 FREEFORM = 5、fullscreen = 1。 */
    private fun windowingModeOf(task: Any): Int {
        val cfg = field(task, "configuration") ?: return -1
        val wc = field(cfg, "windowConfiguration") ?: return -1
        return runCatching {
            wc.javaClass.getMethod("getWindowingMode").invoke(wc) as Int
        }.getOrDefault(-1)
    }

    override fun peerUid(): Int = Process.myUid()

    override fun diagnose(): String = "$diagnose · holding=$holding · uid=${Process.myUid()}"

    /**
     * 反射 ServiceManager → android.os.IPowerManager$Stub → asInterface(power)。
     * 不走 getSystemService：UserService 进程里没有应用 Context 系的那套管理器缓存。
     */
    private fun loadPowerManager(): Any {
        val serviceManager = Class.forName("android.os.ServiceManager")
        val getService = serviceManager.getMethod("getService", String::class.java)
        val binder = getService.invoke(null, "power") as IBinder
        val stub = Class.forName("android.os.IPowerManager\$Stub")
        val asInterface = stub.getMethod("asInterface", IBinder::class.java)
        return asInterface.invoke(null, binder)
    }

    /**
     * 挑签名：首参必须是 IBinder，且前四个是 (IBinder, int, String, String)；
     * 多个重载时取参数最多的那个（新版多出来的都是 WorkSource / historyTag / uid / 回调）。
     */
    private fun pickAcquireMethod(manager: Any): Method? =
        manager.javaClass.methods
            .filter { method ->
                method.name == "acquireWakeLock" &&
                    method.parameterTypes.size >= 4 &&
                    method.parameterTypes[0] == IBinder::class.java &&
                    method.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    method.parameterTypes[2] == String::class.java &&
                    method.parameterTypes[3] == String::class.java
            }
            .maxByOrNull { it.parameterTypes.size }

    /**
     * 按形参类型填实参。
     *
     * 末尾的 uid 一律传 0（"未知，按调用方算"）—— 真机对照过：传 2000 时调用不报错，
     * 但锁在 dumpsys power 里根本不出现（PowerManagerService 的 app-op 归属判定会静默丢弃），
     * 传 0 才会被系统记账（这条是 shell 侧逐参数试出来的）。
     */
    private fun buildAcquireArgs(method: Method): Array<Any?> {
        val types = method.parameterTypes
        val args = arrayOfNulls<Any?>(types.size)
        var ints = 0
        var strings = 0
        for (i in types.indices) {
            when {
                types[i] == IBinder::class.java -> args[i] = token
                types[i] == Int::class.javaPrimitiveType -> {
                    args[i] = if (ints == 0) FLAGS else 0
                    ints++
                }
                types[i] == String::class.java -> {
                    args[i] = if (strings == 0) TAG else SHELL_PACKAGE
                    strings++
                }
                types[i] == WorkSource::class.java -> args[i] = null
                types[i] == Boolean::class.javaPrimitiveType -> args[i] = false
                types[i] == Long::class.javaPrimitiveType -> args[i] = 0L
                else -> args[i] = null
            }
        }
        return args
    }

    private fun signatureOf(method: Method): String =
        method.name + "(" + method.parameterTypes.joinToString(",") { it.simpleName } + ")"

    private companion object {
        /** PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK */
        const val FLAGS = 0x00000020
        const val TAG = "miniworld:pocket"
        const val LOG_TAG = "PocketService"
        const val SHELL_PACKAGE = "com.android.shell"
    }
}
