package com.k80.chargefloat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlin.math.abs

/**
 * 悬浮窗前台服务。
 *
 * 刷新模型（重构后）：
 *  - 采样循环无论发生什么异常都会用 finally 续上，链永不断；
 *  - 只有一个绘制入口 [requestDraw]，任何来源都走它，避免多路径状态不一致；
 *  - 看门狗周期性检查「亮屏 + 服务在跑 + 太久没成功绘制」，命中即自愈重启采样，
 *    这正是「竖屏转横屏后功率定格」的根治手段；
 *  - 拖动只跳过窗口重排，不再冻结文字刷新；
 *  - 旋转手势被系统打断时，在配置回调里第一时间复位拖动标志。
 *
 * 耗电控制：
 *  - 看门狗只在亮屏且服务运行时计时，间隔 3 秒、只做时间戳比较，不读节点不碰窗口；
 *  - 内容没变化不调用 updateViewLayout；
 *  - 息屏采样放宽到 20 秒（可在设置里关），不持有 wakelock。
 */
class FloatService : Service() {

    companion object {
        const val CHANNEL_ID = "float_window"
        const val NOTIFICATION_ID = 4101
        private const val TAG = "ChargeFloat"

        /** 息屏后的采样间隔 */
        private const val IDLE_SAMPLE_MS = 20_000L

        /** 看门狗检查间隔：3 秒一次纯内存比较，开销可忽略 */
        private const val WATCHDOG_INTERVAL_MS = 3_000L

        /**
         * 判定「卡住」的阈值下限：正常亮屏按用户设定的间隔（0.3~10 秒）刷新，
         * 这里 5 秒是下限；实际阈值 = max(本值, 当前采样间隔×2.5+1秒)，见看门狗。
         */
        private const val STALE_DRAW_MS = 5_000L

        /** 窗口钻进状态栏时至少露出的高度 */
        private const val MIN_VISIBLE_DP = 12

        @Volatile
        var running = false
            private set
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs
    private lateinit var reader: PowerReader
    private lateinit var renderer: OverlayRenderer
    private var spec: LayoutSpec? = null

    private var root: View? = null
    private var lp: WindowManager.LayoutParams? = null

    private lateinit var worker: HandlerThread
    private lateinit var bg: Handler
    private val ui = Handler(Looper.getMainLooper())

    /** 服务是否处于工作状态。所有循环都以它为总开关。 */
    @Volatile
    private var active = false

    /** 屏幕是否点亮（替代旧的 interactive，语义更清楚） */
    @Volatile
    private var screenOn = true

    private var lastSnapshot: Snapshot? = null

    /** 拖动中：只暂停窗口重排，文字照常刷新 */
    @Volatile
    private var dragging = false

    /** 当前窗口所在方向，决定位置存到哪一套 */
    @Volatile
    private var landscape = false

    // ---- 健康状态：供看门狗判断 + 主界面诊断 ----
    /** 采样链心跳：每次成功执行一轮采样就更新（不论数据是否有效），看门狗据此判断链是否存活 */
    @Volatile
    private var lastSampleAt = 0L

    /** 上次成功绘制的时间戳 */
    @Volatile
    private var lastDrawAt = 0L

    /** 上次记录「读数失败」日志的时间，用于限流避免刷屏 */
    private var lastReadFailLogAt = 0L

    /**
     * 是否需要等待首次成功绘制。启动时时间戳为 0，若看门狗抢在采样前跑会误判卡住，
     * 因此在第一次成功 draw 之前跳过看门狗判定，避免「假自愈」污染诊断。
     */
    @Volatile
    private var primed = false

    /** 自愈次数，诊断时可见 */
    @Volatile
    private var recoveries = 0

    /**
     * 采样代次。每次重启采样链 +1，旧链醒来发现代次不对就自行退出，
     * 保证任何时刻只有一条有效采样链，杜绝看门狗重启后重复叠加。
     */
    @Volatile
    private var samplerGeneration = 0

    /** Service 不声明 configChanges，onConfigurationChanged 不会回调，需要自己注册 */
    private val configCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            val now = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
            if (now == landscape) return
            // 旋转一定会打断正在进行的拖动手势，这里第一时间复位，
            // 绝不把复位藏在 relocate 的多层 return 之后（那是旧版卡死的根源之一）。
            dragging = false
            lp?.let { prefs.savePosition(it.x, it.y, landscape) }
            landscape = now
            publishHealth()
            ui.post { relocateForOrientation() }
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun onLowMemory() = Unit
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    // 息屏期采样间隔可能长达 20 秒，时间戳会停留在很久以前。
                    // 亮屏时给心跳一个干净起点，避免看门狗拿老时间戳误判成卡住。
                    val now = SystemClock.uptimeMillis()
                    lastSampleAt = now
                    lastDrawAt = now
                    publishHealth()
                    if (active) kickSampler()
                }

                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    publishHealth()
                }
            }
        }
    }

    private val prefsWatcher = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        // 位置落盘会触发回调，这些不影响排版
        if (key == "pos_x_p" || key == "pos_y_p" || key == "pos_x_l" || key == "pos_y_l" ||
            key == "coord_v2" || key == "coord_v3"
        ) {
            return@OnSharedPreferenceChangeListener
        }
        spec = LayoutSpec.load(prefs)
        ui.post {
            if (!active) return@post
            val cfg = spec
            val snap = lastSnapshot
            if (cfg != null && snap != null) {
                renderer.invalidate()
                requestDraw()
            }
            applyBackground()
        }
    }

    /**
     * 采样循环：try 里干活，finally 里无条件续链。
     * 即使 reader.read() 或 stats() 抛出意外异常，也不会让循环永久停摆。
     */
    private val sampler = object : Runnable {
        override fun run() {
            val gen = samplerGeneration
            if (!active || gen != samplerGeneration) return
            var gotValidData = false
            try {
                val snap = reader.read()
                val st = reader.stats()
                PowerBus.publish(snap, st)
                lastSnapshot = snap
                gotValidData = snap.valid
                // 链心跳：只要成功跑完一轮采样就更新，和"数据是否有效"无关
                lastSampleAt = SystemClock.uptimeMillis()
                // 亮屏才画界面；息屏只维持统计，省电
                if (screenOn) requestDraw()
                publishHealth()
            } catch (t: Throwable) {
                logw("采样异常（本次跳过，循环继续）", t)
            } finally {
                // 持续读不到有效数据（电池节点不可用）时限流记一次，避免每秒刷屏
                val nowLog = SystemClock.uptimeMillis()
                if (!gotValidData && nowLog - lastReadFailLogAt > 30_000L) {
                    logw("连续读不到电池数据，请到主界面跑「诊断电池节点」")
                    lastReadFailLogAt = nowLog
                }
                // 关键：无论上面发生什么，都把下一次采样排上，链永不断。
                if (active && gen == samplerGeneration) {
                    bg.removeCallbacks(this)
                    bg.postDelayed(this, currentSampleDelay())
                }
            }
        }
    }

    /**
     * 看门狗：低频检查「该画却没画」。正常情况每帧刷新，判定永远不命中，
     * 因此不产生额外绘制、不额外耗电；只有真正卡住时才触发自愈。
     */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!active) return
            try {
                // 首次成功绘制前不判定：否则启动瞬间时间戳为 0 会被误判为卡住
                if (screenOn && prefs.watchdog && primed) {
                    val now = SystemClock.uptimeMillis()
                    // 阈值随采样间隔自适应：用户可把间隔调到 10 秒，固定 5 秒会误判卡住、
                    // 导致看门狗反复自愈反而耗电。取「固定下限」与「间隔×2.5+1秒余量」的较大者。
                    val threshold = maxOf(STALE_DRAW_MS, currentSampleDelay() * 5 / 2 + 1_000L)
                    val staleDraw = now - lastDrawAt > threshold
                    val staleSample = now - lastSampleAt > threshold
                    if (staleDraw || staleSample) {
                        recoveries++
                        logw(
                            "看门狗自愈 #$recoveries：staleDraw=$staleDraw staleSample=$staleSample " +
                                "sinceDraw=${now - lastDrawAt} sinceSample=${now - lastSampleAt}"
                        )
                        // 1) 立刻用现有快照补画一次，界面先恢复
                        lastSnapshot?.let { draw(it, PowerBus.stats) }
                        // 2) 重启采样链：即使旧链卡死或无响应，新代次也能顶上
                        //    同步刷新心跳，避免 bg 线程还没执行新链时下一 tick 重复自愈
                        lastSampleAt = SystemClock.uptimeMillis()
                        kickSampler()
                        publishHealth()
                    }
                }
            } catch (t: Throwable) {
                logw("看门狗检查异常", t)
            } finally {
                if (active) ui.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }
    }

    /** 当前采样间隔：息屏且开启降频时放宽 */
    private fun currentSampleDelay(): Long {
        val normal = prefs.sampleMs.toLong().coerceIn(300L, 10_000L)
        return if (!screenOn && prefs.idleThrottle) IDLE_SAMPLE_MS else normal
    }

    /** 启动一条全新的采样链（代次 +1，旧链自动失效） */
    private fun kickSampler() {
        samplerGeneration++
        bg.removeCallbacks(sampler)
        bg.post(sampler)
    }

    /**
     * 唯一绘制入口。所有刷新（采样、设置变化、拖动结束、看门狗）都汇聚到这里。
     * 拖动期间只更新文字，不提交窗口重排，避免和拖动抢主线程——
     * 但文字照常刷新，所以再也不会出现「拖动/旋转把界面冻住」。
     */
    private fun requestDraw() {
        ui.post {
            if (!active) return@post
            val s = lastSnapshot ?: return@post
            draw(s, PowerBus.stats)
        }
    }

    private fun draw(s: Snapshot, st: SessionStats) {
        if (!active) return
        val cfg = spec ?: return
        try {
            val changed = renderer.render(s, st, prefs, cfg, !prefs.showDetail)
            lastDrawAt = SystemClock.uptimeMillis()
            primed = true
            // 拖动中跳过窗口重排；否则内容变了才重排（省电）
            if (changed && !dragging) relayout()
        } catch (t: Throwable) {
            logw("绘制异常", t)
        }
    }

    /** 统一日志出口：受诊断日志开关控制，关闭时不写 logcat。默认关闭。 */
    private fun logw(msg: String, t: Throwable? = null) {
        if (!prefs.logEnabled) return
        if (t != null) Log.w(TAG, msg, t) else Log.w(TAG, msg)
    }

    private fun relayout() {
        root?.let { v -> lp?.let { p -> runCatching { wm.updateViewLayout(v, p) } } }
    }

    /** 把健康状态发布到总线，供主界面「运行状态」诊断显示 */
    private fun publishHealth() {
        val now = SystemClock.uptimeMillis()
        PowerBus.publishHealth(
            ServiceHealth(
                running = active,
                screenOn = screenOn,
                landscape = landscape,
                dragging = dragging,
                lastSampleAgoMs = if (lastSampleAt == 0L) -1L else now - lastSampleAt,
                lastDrawAgoMs = if (lastDrawAt == 0L) -1L else now - lastDrawAt,
                recoveries = recoveries
            )
        )
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = Prefs(this)
        reader = PowerReader(this)
        spec = LayoutSpec.load(prefs)
        renderer = OverlayRenderer(this)
        worker = HandlerThread("power-sampler").also { it.start() }
        bg = Handler(worker.looper)
        screenOn = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
        landscape = isLandscape()
        createChannel()
        prefs.raw().registerOnSharedPreferenceChangeListener(prefsWatcher)
        registerComponentCallbacks(configCallbacks)
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!active) {
            active = true
            running = true
            recoveries = 0
            lastSampleAt = 0L
            lastDrawAt = 0L
            primed = false
            showOverlay()
            kickSampler()
            ui.removeCallbacks(watchdog)
            ui.post(watchdog)
            publishHealth()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        active = false
        running = false
        bg.removeCallbacksAndMessages(null)
        ui.removeCallbacks(watchdog)
        prefs.raw().unregisterOnSharedPreferenceChangeListener(prefsWatcher)
        unregisterComponentCallbacks(configCallbacks)
        runCatching { unregisterReceiver(screenReceiver) }
        root?.let { v ->
            // 停止服务前再存一次，防止最后一次拖动没收到 ACTION_UP
            lp?.let { prefs.savePosition(it.x, it.y, landscape) }
            runCatching { wm.removeView(v) }
        }
        root = null
        lp = null
        PowerBus.clear()
        worker.quitSafely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------------------------------------------------------------- 悬浮窗

    private fun showOverlay() {
        if (root != null) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            setPadding(dp(10), dp(2), dp(10), dp(4))
        }
        container.addView(
            renderer.view,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val screen = screenSize()
        val bar = visibleStatusBarHeight()

        // 一次性迁移旧版坐标到 v3（物理顶端原点 + 横竖屏分库），之后不再动。
        if (!prefs.coordV3) {
            val legacy = prefs.legacyPosition
            if (legacy != null && !prefs.hasPosition(false)) {
                val physY = if (prefs.coordV2) legacy[1] + bar else legacy[1]
                prefs.savePosition(legacy[0], physY, landscape = false)
            }
            prefs.coordV3 = true
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START

            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    if (Build.VERSION.SDK_INT >= 30) {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    } else {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
            }
            if (Build.VERSION.SDK_INT >= 30) {
                setFitInsetsTypes(0)
            }

            val saved = prefs.loadPosition(landscape)
            if (saved != null) {
                x = saved[0].coerceIn(-screen.x / 2, (screen.x - dp(24)).coerceAtLeast(0))
                y = saved[1].coerceIn(0, (screen.y - dp(24)).coerceAtLeast(0))
            } else {
                x = (screen.x - dp(150)).coerceAtLeast(0)
                y = if (landscape) dp(36) else bar + dp(120)
                prefs.savePosition(x, y, landscape)
            }
        }

        applyBackground(container)
        attachDrag(container, params)

        root = container
        lp = params
        runCatching { wm.addView(container, params) }

        lastSnapshot?.let { draw(it, PowerBus.stats) }
    }

    private fun applyBackground(target: View? = root) {
        val v = target ?: return
        v.background = panelBackground(prefs.bgAlpha)
    }

    private fun attachDrag(view: View, params: WindowManager.LayoutParams) {
        view.setOnTouchListener(object : View.OnTouchListener {
            private var downRawX = 0f
            private var downRawY = 0f
            private var lastRawX = 0f
            private var lastRawY = 0f
            private var accX = 0f
            private var accY = 0f
            private var moved = false
            private var minX = 0
            private var maxX = 0
            private var minY = 0
            private var maxY = 0
            private var lastApply = 0L

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = e.rawX
                        downRawY = e.rawY
                        lastRawX = e.rawX
                        lastRawY = e.rawY
                        accX = 0f
                        accY = 0f
                        moved = false
                        lastApply = 0L
                        val b = dragBounds(v)
                        minX = b[0]
                        maxX = b[1]
                        minY = b[2]
                        maxY = b[3]
                        return true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        if (!moved) {
                            if (abs(e.rawX - downRawX) <= dp(5) && abs(e.rawY - downRawY) <= dp(5)) {
                                return true
                            }
                            moved = true
                            dragging = true
                            lastRawX = e.rawX
                            lastRawY = e.rawY
                            accX = 0f
                            accY = 0f
                            return true
                        }
                        if (prefs.locked) return true

                        val now = SystemClock.uptimeMillis()
                        if (lastApply != 0L && now - lastApply < 8L) return true
                        lastApply = now

                        accX += e.rawX - lastRawX
                        accY += e.rawY - lastRawY
                        lastRawX = e.rawX
                        lastRawY = e.rawY
                        val stepX = accX.toInt()
                        val stepY = accY.toInt()
                        accX -= stepX
                        accY -= stepY

                        val nx = (params.x + stepX).coerceIn(minX, maxX)
                        val ny = (params.y + stepY).coerceIn(minY, maxY)
                        if (nx != params.x || ny != params.y) {
                            params.x = nx
                            params.y = ny
                            runCatching { wm.updateViewLayout(v, params) }
                        }
                        return true
                    }

                    MotionEvent.ACTION_UP -> {
                        endDrag(params, moved, fromCancel = false)
                        return true
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        endDrag(params, moved, fromCancel = true)
                        return true
                    }
                }
                return false
            }

            /**
             * 手势收尾：复位拖动标志、保存位置、补一次完整绘制（含窗口重排）。
             * 只有正常抬手（ACTION_UP）的单击才切换折叠；系统打断（ACTION_CANCEL，
             * 常见于旋转）只复位和存档，绝不能误触发折叠——这是老版就有的行为约定。
             */
            private fun endDrag(
                params: WindowManager.LayoutParams,
                wasMoved: Boolean,
                fromCancel: Boolean
            ) {
                dragging = false
                if (!wasMoved) {
                    if (!fromCancel) prefs.showDetail = !prefs.showDetail
                } else if (!prefs.locked) {
                    prefs.savePosition(params.x, params.y, landscape)
                }
                publishHealth()
                // 拖动期间跳过了重排，这里补一次；文字也用最新快照刷新
                lastSnapshot?.let { draw(it, PowerBus.stats) }
                relayout()
            }
        })
    }

    private fun panelBackground(alphaPercent: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            setColor(Color.argb((alphaPercent * 255 / 100).coerceIn(0, 255), 8, 8, 12))
        }
    }

    /** 状态栏此刻实际占用的高度（隐藏时返回 0，横屏游戏才能贴顶） */
    private fun visibleStatusBarHeight(): Int {
        val h = runCatching {
            if (Build.VERSION.SDK_INT >= 30) {
                wm.currentWindowMetrics.windowInsets
                    .getInsets(WindowInsets.Type.statusBars()).top
            } else {
                -1
            }
        }.getOrDefault(-1)
        if (h >= 0) return h
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    private fun dragBounds(v: View): IntArray {
        val screen = screenSize()
        val bar = visibleStatusBarHeight()
        val w = v.width.takeIf { it > 0 } ?: v.measuredWidth
        val h = v.height.takeIf { it > 0 } ?: v.measuredHeight
        val minX = -w / 3
        val maxX = (screen.x - w / 3).coerceAtLeast(minX)
        val lift = minOf(bar, (h - dp(MIN_VISIBLE_DP)).coerceAtLeast(0))
        val minY = (bar - lift).coerceAtLeast(0)
        val maxY = (screen.y - h / 3).coerceAtLeast(minY)
        return intArrayOf(minX, maxX, minY, maxY)
    }

    private fun isLandscape(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    /**
     * 旋转后把窗口挪到目标方向自己的坐标。
     * 用最多 3 次、间隔 120ms 的重试等待系统更新画布尺寸；
     * 拖动复位已在配置回调里第一时间完成，不依赖这里。
     */
    private fun relocateForOrientation(retry: Int = 3) {
        if (!active) return
        val v = root ?: return
        val p = lp ?: return
        val screen = screenSize()
        if (screen.x != screen.y && (screen.x > screen.y) != landscape && retry > 0) {
            ui.postDelayed({ relocateForOrientation(retry - 1) }, 120)
            return
        }
        val bar = visibleStatusBarHeight()
        val w = v.width.takeIf { it > 0 } ?: v.measuredWidth
        val h = v.height.takeIf { it > 0 } ?: v.measuredHeight
        val saved = prefs.loadPosition(landscape)
        val defX = (screen.x - dp(150)).coerceAtLeast(0)
        val defY = if (landscape) dp(36) else bar + dp(120)
        p.x = (saved?.get(0) ?: defX).coerceIn(
            -w / 3, (screen.x - w / 3).coerceAtLeast(-w / 3)
        )
        p.y = (saved?.get(1) ?: defY).coerceIn(0, (screen.y - h / 3).coerceAtLeast(0))
        runCatching { wm.updateViewLayout(v, p) }
        if (saved == null) prefs.savePosition(p.x, p.y, landscape)
        // 旋转后立刻补一次绘制，让界面确定性地恢复
        lastSnapshot?.let { draw(it, PowerBus.stats) }
        publishHealth()
    }

    /** 包含状态栏、导航栏和挖孔区域的真实屏幕尺寸 */
    private fun screenSize(): Point {
        val p = Point()
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            p.set(b.width(), b.height())
        } else {
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(p)
        }
        return p
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    // ---------------------------------------------------------------- 通知

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "悬浮窗运行状态",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "保持充电功率悬浮窗运行"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bolt)
            .setContentTitle("充电功率悬浮窗")
            .setContentText("正在显示实时功率")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(contentIntent)
            .build()
    }
}
