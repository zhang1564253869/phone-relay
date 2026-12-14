package com.zhangkai.phonerelay

import android.app.AlertDialog
import android.app.Application
import android.content.*
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.*
import android.view.WindowManager.LayoutParams
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.FutureTask
import kotlin.math.roundToInt

class RelayApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Ball.initApp(this)
    }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        Ball.relayout()
    }
}

class StopRelay : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        RelayService.stop(context)
    }
}

internal object Ball {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Application
    private val prefs get() = app.getSharedPreferences("ball", Context.MODE_PRIVATE)
    private val context: Context by lazy {
        val display = app.getSystemService(android.hardware.display.DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY)
        app.createDisplayContext(requireNotNull(display)).createWindowContext(LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    }
    private val wm get() = context.getSystemService(WindowManager::class.java)
    private var view: TextView? = null
    private var menu: AlertDialog? = null
    private var touching = false
    var refresh: (() -> Unit)? = null
    var requesting = false
        set(value) { field = value; stateChanged() }
    val enabled get() = prefs.getBoolean("show", false)
    val allowed get() = runCatching { Settings.canDrawOverlays(app) }.getOrDefault(false)

    fun initApp(context: Application) {
        app = context
        reconcile()
    }

    fun enable(value: Boolean) {
        prefs.edit().putBoolean("show", value).apply()
        reconcile()
        refresh?.invoke()
    }

    private fun detach() {
        runCatching { menu?.dismiss() }
        menu = null
        view?.let { runCatching { wm.removeViewImmediate(it) } }
        touching = false
        view = null
        main.removeCallbacks(checkPermission)
    }

    private val checkPermission = Runnable { reconcile() }

    fun relayout() {
        detach()
        reconcile()
    }

    fun reconcile() {
        if (!enabled) {
            detach()
            return
        }
        if (!allowed) {
            enable(false)
            return
        }
        try {
            if (view == null) attach()
            main.removeCallbacks(checkPermission)
            main.postDelayed(checkPermission, 2000)
        } catch (_: RuntimeException) {
            enable(false)
            toast("悬浮球不可用，请检查系统悬浮窗权限")
        }
    }

    fun stateChanged() {
        view?.apply {
            val on = RelayService.running
            text = when {
                on -> "开"
                RelayService.starting || requesting -> "…"
                else -> "关"
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (on) Color.rgb(10, 125, 82) else Color.rgb(72, 83, 104))
                setStroke(dp(2), Color.WHITE)
            }
        }
        refresh?.invoke()
    }

    private fun toast(s: String) = Toast.makeText(app, s, Toast.LENGTH_LONG).show()
    private fun dp(n: Int) = (n * app.resources.displayMetrics.density).roundToInt()

    private fun toggle() {
        when {
            RelayService.running -> RelayService.stop(app)
            RelayService.starting || requesting -> toast("正在启动，请稍候")
            RelaySettings.load(app) == null -> toast("请长按打开主界面，填写地址和令牌并启动一次")
            else -> RelayService.start(app)
        }
    }

    private fun options() {
        try {
            val dialog = AlertDialog.Builder(context, android.R.style.Theme_Material_Light_Dialog_Alert)
                .setItems(arrayOf("打开主界面", "隐藏悬浮球", "取消")) { _, which ->
                    when (which) {
                        0 -> runCatching {
                            app.startActivity(Intent(app, MainActivity::class.java).addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            ))
                        }.onFailure { toast("请从桌面打开应用") }
                        1 -> enable(false)
                    }
                }.create()
            dialog.window?.setType(LayoutParams.TYPE_APPLICATION_OVERLAY)
            dialog.setOnDismissListener { if (menu === dialog) menu = null }
            menu = dialog
            dialog.show()
        } catch (_: RuntimeException) {
            menu = null
            toast("请从主界面管理悬浮球")
        }
    }

    private fun attach() {
        val size = dp(44)
        val metrics = wm.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        )
        val w = maxOf(0, metrics.bounds.width() - insets.left - insets.right - size)
        val h = maxOf(0, metrics.bounds.height() - insets.top - insets.bottom - size)
        val p = LayoutParams(size, size, LayoutParams.TYPE_APPLICATION_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = (prefs.getFloat("x", 0.98f) * w).roundToInt().coerceIn(0, w)
            y = (prefs.getFloat("y", 0.35f) * h).roundToInt().coerceIn(0, h)
            setTitle("Muse Phone Relay")
        }
        val ball = TextView(context).apply {
            gravity = Gravity.CENTER
            textSize = 17f
            setTextColor(Color.WHITE)
            setOnClickListener { toggle() }
            setOnLongClickListener { options(); true }
        }
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var left = 0
        var top = 0
        var dragging = false
        var consumed = false
        val hold = Runnable {
            consumed = true
            if (view === ball) ball.performLongClick()
        }
        ball.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) { main.removeCallbacks(hold) }
        })
        ball.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touching = true
                    downX = e.rawX
                    downY = e.rawY
                    left = p.x
                    top = p.y
                    dragging = false
                    consumed = false
                    main.postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> if (!consumed) {
                    val dx = (e.rawX - downX).roundToInt()
                    val dy = (e.rawY - downY).roundToInt()
                    if (dragging || dx * dx + dy * dy > slop * slop) {
                        dragging = true
                        main.removeCallbacks(hold)
                        p.x = (left + dx).coerceIn(0, w)
                        p.y = (top + dy).coerceIn(0, h)
                        runCatching { wm.updateViewLayout(ball, p) }.onFailure { enable(false) }
                    }
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    main.removeCallbacks(hold)
                    consumed = true
                    if (e.actionMasked == MotionEvent.ACTION_CANCEL) touching = false
                }
                MotionEvent.ACTION_UP -> {
                    touching = false
                    main.removeCallbacks(hold)
                    if (!consumed && dragging) {
                        prefs.edit().putFloat("x", p.x.toFloat() / maxOf(w, 1))
                            .putFloat("y", p.y.toFloat() / maxOf(h, 1)).apply()
                    } else if (!consumed) ball.performClick()
                }
            }
            true
        }
        wm.addView(ball, p)
        view = ball
        stateChanged()
    }

    // Read the live View on its own thread, including for tree and image workers.
    @Suppress("DEPRECATION")
    fun windowId(): Int? {
        if (Looper.myLooper() != main.looper) {
            val task = FutureTask<Int?> { windowId() }
            check(main.post(task))
            return task.get(2, java.util.concurrent.TimeUnit.SECONDS)
        }
        val ball = view ?: return null
        check(ball.isAttachedToWindow && ball.windowToken != null &&
            (ball.layoutParams as LayoutParams).type == LayoutParams.TYPE_APPLICATION_OVERLAY)
        val node = android.view.accessibility.AccessibilityNodeInfo.obtain(ball)
        return try {
            node.windowId.also { check(it in 0 until Int.MAX_VALUE) { "悬浮球窗口未就绪" } }
        } finally {
            node.recycle()
        }
    }

    fun guardGesture(area: android.graphics.Rect, ids: List<Int>) {
        check(!touching && menu == null) { "正在操作悬浮球" }
        val ball = view ?: return
        check(ids.contains(requireNotNull(windowId())) && ball.isLaidOut && !ball.isLayoutRequested) { "悬浮球位置未确认" }
        val xy = IntArray(2)
        ball.getLocationOnScreen(xy)
        val box = android.graphics.Rect(xy[0], xy[1], xy[0] + ball.width, xy[1] + ball.height)
        box.inset(-dp(6), -dp(6))
        check(!android.graphics.Rect.intersects(box, area)) { "请先移开悬浮球" }
    }
}
