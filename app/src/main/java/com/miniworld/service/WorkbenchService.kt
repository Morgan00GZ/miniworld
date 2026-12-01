package com.miniworld.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.miniworld.MainActivity
import com.miniworld.R
import com.miniworld.apps.AppCatalog
import com.miniworld.data.SceneStore
import com.miniworld.model.WorkbenchMode
import com.miniworld.pocket.PocketClient
import com.miniworld.system.Diag
import com.miniworld.system.KeepAlive
import com.miniworld.window.WorkbenchController

/**
 * 工作台前台服务：持有编排器 + 悬浮 Dock 的生命周期。
 *
 * 用 `specialUse` 类型的前台服务：Android 14+ 对这种"没有更贴切分类"的常驻服务是允许的，
 * 但必须在清单里声明子类型说明用途（已写在工作台的 manifest 里）。
 */
class WorkbenchService : Service(), DockView.Listener {

    companion object {
        const val ACTION_START_SCENE = "com.miniworld.START_SCENE"
        const val ACTION_STOP = "com.miniworld.STOP"

        /** 闹钟兜底专用：系统闹钟到点后由 AlarmManager 投递进来（见 WorkbenchController.pingFromAlarm）。 */
        const val ACTION_PING = "com.miniworld.WATCHDOG_PING"
        const val EXTRA_SCENE_ID = "scene_id"
        const val EXTRA_KILL = "kill"

        private const val TAG = "WorkbenchService"
        private const val CHANNEL_ID = "workbench"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var instance: WorkbenchService? = null
            private set

        /** 给 UI 用的入口：拿到当前正在运行的服务里的编排器。 */
        fun controllerOrNull(): WorkbenchController? = instance?.controller

        fun send(
            context: Context,
            action: String,
            sceneId: String? = null,
            kill: Boolean = false
        ) {
            val intent = Intent(context, WorkbenchService::class.java).apply {
                this.action = action
                sceneId?.let { putExtra(EXTRA_SCENE_ID, it) }
                putExtra(EXTRA_KILL, kill)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }

    lateinit var controller: WorkbenchController
        private set

    private lateinit var store: SceneStore
    private lateinit var windowManager: WindowManager
    private val catalog by lazy { AppCatalog.get(this) }
    private val main = Handler(Looper.getMainLooper())

    private var dockView: DockView? = null
    private var dockParams: WindowManager.LayoutParams? = null

    /** 倒置熄屏状态回调。PocketClient 是单例，onDestroy 必须摘掉，否则反复开工会一直累积。 */
    private var pocketListener: ((PocketClient.State) -> Unit)? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = SceneStore(this)
        windowManager = getSystemService(WindowManager::class.java)
        controller = WorkbenchController(this)
        controller.addListener { state ->
            renderDock(state)
            updateNotification(state)
        }
        // 倒置熄屏的真状态也来自外部（Shizuku 可能掉线），统一在这里回灌给编排器。
        PocketClient.init(this)
        val pocketListener: (PocketClient.State) -> Unit = { pocket ->
            controller.setPocketArmed(pocket.armed)
            val state = controller.currentState()
            renderDock(state)
            updateNotification(state)
        }
        this.pocketListener = pocketListener
        PocketClient.addListener(pocketListener)

        // 后台预热应用列表：Dock 一出现就要有图标，不能等它慢慢查
        Thread { runCatching { catalog.loadApps() } }.start()

        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 临时诊断：到底是谁在启动服务、带了什么参数
        com.miniworld.system.Diag.log(TAG, "onStartCommand action=" + intent?.action + " extras=" + intent?.extras)
        startForegroundCompat()

        if (intent == null) {
            Log.i(TAG, "服务被系统重建，等待新指令")
            return START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_START_SCENE -> {
                val sceneId = intent.getStringExtra(EXTRA_SCENE_ID)
                val scene = store.loadScenes().firstOrNull { it.id == sceneId } ?: store.activeScene()
                if (scene == null) {
                    toast("没有可用场景，请先在 App 里建一个")
                    stopSelf()
                    return START_NOT_STICKY
                }
                store.setActiveScene(scene.id)
                // 只有一条路：自由窗口 + 隐形保活小点。以前这里会读"自检推荐的档位"和
                // "用户手动覆盖的档位"，那两个键是自检页时代的产物；老设备上残留一个
                // mode_override=QUICK_SWITCH 就会让 App 走"不缩成小点、不隐形"那条死路。
                controller.startScene(scene, WorkbenchMode.FREEFORM_TILING)
                // 「倒置熄屏」是记住的状态：上次开着，这次开工就自动把锁拿回来。
                // 锁只在开工期间有意义，所以收工时放掉、不跟着 App 常驻。
                if (store.invertScreenOff()) {
                    PocketClient.setArmed(true) { ok, message ->
                        if (!ok) {
                            Diag.log(TAG, "倒置熄屏自动开启失败：$message")
                            toast(message)
                        }
                    }
                }
            }

            ACTION_STOP -> {
                // 收工顺手放掉熄屏锁：留着它屏幕会一直不亮，用户会以为手机坏了。
                PocketClient.releaseQuietly()
                // Dock 立刻消失（用户看到的反馈不变），但服务等收工**跑完**再停：
                // 以前这里立刻 stopSelf()，onDestroy 里的 shutdownNow() 会打断工作线程，
                // 收工第一条 dumpsys 直接 InterruptedException，后台卡片摘不掉（真机事故 2026-10-13）。
                teardownDock()
                controller.stop(intent.getBooleanExtra(EXTRA_KILL, false)) { stopSelf() }
            }

            ACTION_PING -> {
                // 系统闹钟把我们从"整进程被冻住"里叫醒：先报一句"距上一拍多久"，真漏拍就补一拍，
                // 并把下一个闹钟排上。工作台已经不在运行时控制器返回 false，服务顺手收掉自己，
                // 免得留一个常驻通知。
                if (!controller.pingFromAlarm()) stopSelf()
            }

            else -> Log.i(TAG, "未知指令：${intent.action}")
        }

        return START_NOT_STICKY
    }

    /**
     * 转屏/尺寸变化会把这台 ROM 上的自由窗口"还原"成上一次的大小（真机 m02042：
     * 收起状态下转一次屏，浮窗会自己弹出来）。收到配置变化就立刻校正一次，
     * 这样最多闪一下，不会停留两三秒。
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // 转屏 / 分屏 / 折叠态切换：屏幕指标与系统栏都可能变，缓存的先作废。
        com.miniworld.system.ScreenMetrics.invalidate()
        controller.forceReconcile()
    }

    override fun onHome() {
        // 收起浮窗，再把主界面叫回前台
        controller.collapseFloat()
        startActivity(
            android.content.Intent(this, com.miniworld.MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    override fun onDestroy() {
        teardownDock()
        pocketListener?.let { PocketClient.removeListener(it) }
        pocketListener = null
        PocketClient.releaseQuietly()
        runCatching { controller.shutdown() }
        instance = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ Dock

    private fun renderDock(state: WorkbenchController.State) {
        // 只要工作台在运行，Dock 就必须在 —— 切不了 App 的"工作台"等于没有。
        // 真机反馈（2026-10-09）：nrc 正常启动了，但看不到 Dock、没法切换。
        // 原因就是旧代码要求 state.windows 非空，而重游戏的任务号在 2 秒超时内读不到，
        // windows 为空 → 直接把 Dock 拆了。现在没有窗口记录时改用场景槽位渲染。
        if (!state.running) {
            teardownDock()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "缺少「显示在其他应用上层」权限，Dock 不显示")
            return
        }

        val live = state.windows.sortedBy { it.slotIndex }
        val source: List<Int> = if (live.isNotEmpty()) {
            live.map { it.slotIndex }
        } else {
            state.scene?.slots?.sortedBy { it.index }?.map { it.index } ?: emptyList()
        }
        if (source.isEmpty()) {
            teardownDock()
            return
        }

        val view = dockView ?: createDock() ?: return
        val entries = source.map { slotIndex ->
            val pkg = live.firstOrNull { it.slotIndex == slotIndex }?.packageName
                ?: state.scene?.slots?.firstOrNull { it.index == slotIndex }?.packageName
                ?: "?"
            val app = catalog.find(pkg)
            DockView.Entry(
                slotIndex = slotIndex,
                packageName = pkg,
                label = app?.label ?: pkg,
                icon = app?.icon
            )
        }
        val primary = live.firstOrNull()?.slotIndex ?: source.first()
        view.update(entries, primary)
    }

    private fun createDock(): DockView? = runCatching {
        dockView?.let { return it }

        val view = DockView(this).apply { listener = this@WorkbenchService }
        val density = resources.displayMetrics.density
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // FLAG_NOT_FOCUSABLE 是硬要求：Dock 一旦可获焦，点一下就会把焦点从游戏抢走
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 0
            y = (220 * density).toInt()
        }

        windowManager.addView(view, params)
        dockView = view
        dockParams = params
        view
    }.onFailure { Log.e(TAG, "Dock 创建失败", it) }.getOrNull()

    private fun teardownDock() {
        val view = dockView ?: return
        runCatching { windowManager.removeView(view) }
        dockView = null
        dockParams = null
    }

    // ------------------------------------------------------------------ Dock 回调

    override fun onSlotTap(slotIndex: Int) {
        controller.onDockTap(slotIndex)
    }

    /**
     * 长按图标 = **重新施加**一次保活（幂等，只加不减）。
     *
     * 旧写法是「不在白名单里就加、已经在就撤」——但开工时已经自动加过了，
     * 于是实际效果变成「手一抖按住半秒，反而把保活关掉了」，和
     * 「保活是必需的，不提供开关」自相矛盾（真机反馈确认这一点）。
     *
     * 现在只补不减：系统把设置弄丢了可以补回来，但**没有任何操作能把保活弄没**，
     * 只有「关闭」会撤销。
     */
    override fun onSlotLongPress(slotIndex: Int) {
        val window = controller.currentState().windows.firstOrNull { it.slotIndex == slotIndex } ?: return
        val who = "${window.packageName}${if (window.userId == 0) "" else "（分身）"}"
        // 交给编排器的 worker：所有碰 shell 的动作串行，不另起裸线程（原来这里会和看门狗抢 sh）
        controller.reapplyKeepAlive(window) { batch ->
            toast(
                if (batch.ok) "$who 已重新保活"
                else "$who 保活有 ${batch.failed.size} 项没成功，去主页「自检」里看"
            )
        }
    }


    override fun onDragBy(dy: Int) {
        val params = dockParams ?: return
        val view = dockView ?: return
        params.y = (params.y + dy).coerceAtLeast(0)
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    override fun onDragFinished() {
        Log.i(TAG, "Dock 位置：y=${dockParams?.y}")
    }

    // ------------------------------------------------------------------ 通知

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /**
     * 常驻通知跟着运行状态走：掉线时把正文改成提醒。
     *
     * 用同一个通知 id 覆盖更新、不新建第二个通知 —— 用户拉开通知栏就能看到
     * 「已掉线：洛克王国：世界（分身）（点启动重开）」，也不用额外维护生命周期。
     */
    private fun updateNotification(state: WorkbenchController.State) {
        if (!state.running) return
        val status = when {
            state.dropped.isNotEmpty() -> "已掉线：${state.dropped.joinToString("、")}（点启动重开）"
            state.pocketArmed -> "倒置熄屏中：屏幕朝下熄屏也不停，拿起自动亮屏"
            else -> null
        }
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification(status)) }
    }

    private fun buildNotification(status: String? = null): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .apply { status?.let { setContentText(it) } }
            .build()
    }

    private fun toast(message: String) {
        main.post { Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show() }
    }
}
