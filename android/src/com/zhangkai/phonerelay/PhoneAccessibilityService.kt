package com.zhangkai.phonerelay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

@Suppress("DEPRECATION")
class PhoneAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile
        var instance: PhoneAccessibilityService? = null
            private set

        private val images = Executors.newSingleThreadExecutor()
        private val denied = setOf(
            "com.eg.android.AlipayGphone",
            "com.unionpay",
            "com.icbc",
            "cmb.pb",
            "com.chinamworld.main",
            "com.chinamworld.bocmbci",
            "com.android.bankabc",
            "com.onepassword.android",
            "com.x8bit.bitwarden",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.miui.packageinstaller",
            "com.miui.securitycenter",
            "com.coloros.safecenter",
            "com.oplus.safecenter",
            "com.huawei.systemmanager",
            "com.hihonor.systemmanager",
            "com.vivo.permissionmanager",
            "com.iqoo.secure",
            "com.samsung.android.packageinstaller",
            "com.android.settings"
        )
    }

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var epoch = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        epoch++
    }

    override fun onUnbind(i: Intent?): Boolean {
        if (instance === this) instance = null
        epoch++
        return super.onUnbind(i)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        epoch++
        super.onDestroy()
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        epoch++
    }

    override fun onInterrupt() {
        epoch++
    }

    private fun allowed(pkg: String?) {
        require(!pkg.isNullOrBlank() && pkg != packageName && pkg !in denied) {
            "目标应用受保护或归属未知"
        }
    }

    private data class Window(val id: Int, val pkg: String, val layer: Int, val box: Rect)
    private data class Screen(val target: Window, val windows: List<Window>, val version: Long)

    private fun screen(strict: Boolean = true): Screen {
        check(
            instance === this &&
                !getSystemService(KeyguardManager::class.java).isDeviceLocked &&
                getSystemService(PowerManager::class.java).isInteractive
        ) { "设备未解锁或服务已断开" }

        val version = epoch
        val root = rootInActiveWindow ?: error("活动窗口不可读")
        val rootId: Int
        val rootPackage: String?
        try {
            rootId = root.windowId
            rootPackage = root.packageName?.toString()
            allowed(rootPackage)
        } finally {
            root.recycle()
        }

        val ballId = Ball.windowId()
        val windowList = windows
        val visibleWindows = try {
            windowList.map { window ->
                val node = window.root ?: error("可见窗口归属未知")
                try {
                    val windowPackage = node.packageName?.toString()
                    check(node.windowId == window.id) { "窗口归属不匹配" }
                    if (window.id == ballId) {
                        check(windowPackage == packageName && window.id != rootId &&
                            window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM
                        ) { "悬浮球身份不匹配" }
                        // Keep its bounds in the occlusion check.
                    } else {
                        allowed(windowPackage)
                    }
                    Window(
                        window.id,
                        windowPackage!!,
                        window.layer,
                        Rect().also { window.getBoundsInScreen(it) }
                    )
                } finally {
                    node.recycle()
                }
            }
        } finally {
            windowList.forEach { it.recycle() }
        }

        val target = visibleWindows.singleOrNull { it.id == rootId && it.pkg == rootPackage }
            ?: error("无法确认目标窗口")

        if (strict) check(version == epoch) { "窗口正在切换" }
        return Screen(target, visibleWindows, version)
    }

    private fun verify(node: AccessibilityNodeInfo, s: Screen) {
        check(node.windowId == s.target.id && node.packageName?.toString() == s.target.pkg) {
            "节点已切换到其他窗口"
        }
    }

    fun execute(cmd: JSONObject, expires: Long, active: () -> Boolean): JSONObject {
        check(Looper.myLooper() != Looper.getMainLooper())

        fun available() = active() && instance === this && SystemClock.elapsedRealtime() < expires

        fun ready() {
            check(available()) { "命令已过期或服务已断开" }
        }

        if (cmd.optString("action") != "batch") return runSingle(cmd, ::ready)

        val params = cmd.optJSONObject("params")
        val steps = params?.optJSONArray("steps") ?: return commandFailure("缺少有效 steps 数组")
        if (steps.length() > 20) return commandFailure("批量命令最多允许 20 步")

        val stepDelayMs = params.optLong("stepDelayMs", 600L).coerceIn(0L, 5000L)
        val results = JSONArray()

        fun expired() = commandFailure("命令已过期或服务已断开，已完成 ${results.length()} 步")

        if (!available()) return expired()
        for (index in 0 until steps.length()) {
            if (index > 0 && stepDelayMs > 0) Thread.sleep(stepDelayMs)
            if (!available()) return expired()

            val failurePrefix = "第${index + 1}步失败: "
            val step = steps.optJSONObject(index)
                ?: return commandFailure(failurePrefix + "步骤必须是命令对象")
            if (step.optString("action") == "batch") {
                return commandFailure(failurePrefix + "不允许嵌套 batch")
            }

            val result = try {
                runSingle(step, ::ready)
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                return commandFailure(failurePrefix + (e.message ?: "执行失败"))
            }

            val data = result.optJSONObject("data")
            if (!result.optBoolean("ok")) {
                val reason = data?.optString("reason", "执行失败") ?: "执行失败"
                return commandFailure(failurePrefix + reason)
            }
            results.put(data ?: JSONObject())
        }
        return commandSuccess(JSONObject().put("steps", results))
    }

    private fun runSingle(cmd: JSONObject, ready: () -> Unit): JSONObject {
        val action = cmd.getString("action")
        val params = cmd.optJSONObject("params") ?: JSONObject()
        if (action == "ui_tree") {
            return try {
                ready()
                tree(screen(strict = false), ready, strict = false)
            } catch (e: Exception) {
                commandFailure(e.message ?: "界面不可读")
            }
        }

        val reply = CompletableFuture<JSONObject>()
        val task = Runnable {
            if (reply.isDone) return@Runnable
            try {
                ready()
                val initialScreen = if (action in setOf("tap", "swipe", "input_text", "key", "open_app", "screenshot")) {
                    screen()
                } else {
                    null
                }
                ready()

                when (action) {
                    "ping" -> reply.complete(commandSuccess(JSONObject().put("pong", true)))
                    "screen_size" -> {
                        val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
                        val dimensions = JSONObject()
                            .put("width", bounds.width())
                            .put("height", bounds.height())
                        reply.complete(commandSuccess(dimensions))
                    }
                    "key" -> {
                        val globalAction = when (params.opt("name")) {
                            "back" -> GLOBAL_ACTION_BACK
                            "home" -> GLOBAL_ACTION_HOME
                            "recents" -> GLOBAL_ACTION_RECENTS
                            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                            else -> error("未知系统按键")
                        }
                        check(performGlobalAction(globalAction)) { "系统拒绝按键" }
                        reply.complete(commandSuccess())
                    }
                    "open_app" -> {
                        val targetPackage = params.opt("package") as? String
                        allowed(targetPackage)
                        val intent = packageManager.getLaunchIntentForPackage(targetPackage!!)
                            ?: error("应用没有启动入口")
                        check(intent.component?.packageName == targetPackage) { "启动目标不匹配" }
                        ready()
                        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        reply.complete(commandSuccess())
                    }
                    "input_text" -> {
                        val text = params.opt("text") as? String ?: error("缺少有效 text")
                        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: error("没有输入焦点")
                        try {
                            verify(node, initialScreen!!)
                            check(node.isEditable && !node.isPassword) { "目标字段不允许远程输入" }
                            val arguments = Bundle().apply {
                                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                            }
                            ready()
                            check(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
                                "节点拒绝设置文本"
                            }
                            reply.complete(commandSuccess())
                        } finally {
                            node.recycle()
                        }
                    }
                    "tap", "swipe" -> gesture(action, params, initialScreen!!, reply, ready)
                    "screenshot" -> picture(initialScreen!!, reply, ready)
                    else -> reply.complete(commandFailure("未知 action"))
                }
            } catch (e: Throwable) {
                reply.complete(commandFailure(e.message ?: "执行失败"))
            }
        }

        if (!main.post(task)) return commandFailure("无法调度命令")
        return try {
            reply.get(GestureDescription.getMaxGestureDuration() + 5000L, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            commandFailure("等待系统回调超时，执行状态未知")
        } finally {
            reply.cancel(false)
            main.removeCallbacks(task)
        }
    }

    private fun gesture(
        action: String,
        p: JSONObject,
        s: Screen,
        reply: CompletableFuture<JSONObject>,
        ready: () -> Unit
    ) {
        fun point(x: String, y: String): PointF {
            val pointX = p.getDouble(x).toFloat()
            val pointY = p.getDouble(y).toFloat()
            check(
                pointX.isFinite() && pointY.isFinite() &&
                    pointX >= 0 && pointY >= 0 &&
                    s.target.box.contains(pointX.toInt(), pointY.toInt())
            ) { "坐标不在已核实的窗口内" }
            return PointF(pointX, pointY)
        }

        val isTap = action == "tap"
        val start = if (isTap) point("x", "y") else point("x1", "y1")
        val end = if (isTap) start else point("x2", "y2")
        val gestureBounds = Rect(
            minOf(start.x, end.x).toInt(),
            minOf(start.y, end.y).toInt(),
            maxOf(start.x, end.x).toInt() + 1,
            maxOf(start.y, end.y).toInt() + 1
        )
        check(
            s.windows.none { window ->
                window.id != s.target.id && window.layer >= s.target.layer &&
                    Rect.intersects(window.box, gestureBounds)
            }
        ) { "手势区域有其他窗口" }

        val path = Path().apply {
            moveTo(start.x, start.y)
            if (!isTap) lineTo(end.x, end.y)
        }
        val durationMs = when {
            isTap -> 50L
            p.isNull("durationMs") -> 300L
            else -> p.getLong("durationMs")
        }
        require(durationMs in 1..GestureDescription.getMaxGestureDuration()) { "手势时长无效" }
        val description = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()

        check(screen() == s) { "手势目标已改变" }
        ready()
        val callback = object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription) {
                reply.complete(commandSuccess())
            }

            override fun onCancelled(g: GestureDescription) {
                reply.complete(commandFailure("系统取消手势"))
            }
        }
        Ball.guardGesture(gestureBounds, s.windows.map { it.id })
        check(dispatchGesture(description, callback, main)) { "系统拒绝手势" }
    }

    private fun tree(s: Screen, ready: () -> Unit, strict: Boolean = true): JSONObject {
        val deadline = SystemClock.elapsedRealtime() + 8000
        var remainingNodes = 2000
        var remainingEdges = 5000
        var totalTextLength = 0

        fun field(v: CharSequence?): Any {
            if (v == null) return JSONObject.NULL
            check(v.length <= 65536 && totalTextLength <= 524288 - v.length) { "节点文本过大" }
            totalTextLength += v.length
            return v.toString()
        }

        fun checkTime() {
            ready()
            check(
                !Thread.currentThread().isInterrupted &&
                    SystemClock.elapsedRealtime() < deadline &&
                    (!strict || epoch == s.version)
            ) {
                if (strict) "界面读取中断、超时或窗口已切换" else "界面读取中断或超时"
            }
        }

        fun visit(n: AccessibilityNodeInfo, d: Int): JSONObject {
            checkTime()
            verify(n, s)
            remainingNodes--

            val bounds = Rect().also { n.getBoundsInScreen(it) }
            val children = JSONArray()
            val hidden = n.isPassword
            if (!hidden && d < 30) {
                for (index in 0 until n.childCount) {
                    if (remainingNodes <= 0 || remainingEdges-- <= 0) break
                    checkTime()
                    val child = n.getChild(index) ?: continue
                    try {
                        children.put(visit(child, d + 1))
                    } finally {
                        child.recycle()
                    }
                }
            }

            return JSONObject()
                .put("className", field(n.className))
                .put("text", if (hidden) JSONObject.NULL else field(n.text))
                .put("contentDescription", if (hidden) JSONObject.NULL else field(n.contentDescription))
                .put(
                    "bounds",
                    JSONObject()
                        .put("left", bounds.left)
                        .put("top", bounds.top)
                        .put("right", bounds.right)
                        .put("bottom", bounds.bottom)
                )
                .put("clickable", n.isClickable)
                .put("editable", n.isEditable)
                .put("children", children)
        }

        val root = rootInActiveWindow ?: error("活动窗口不可读")
        return try {
            commandSuccess(visit(root, 1))
        } finally {
            root.recycle()
        }
    }

    private fun picture(s: Screen, reply: CompletableFuture<JSONObject>, ready: () -> Unit) {
        fun verifyTarget(message: String = "截图目标已改变") {
            ready()
            check(screen() == s) { message }
        }

        fun attempt(window: Boolean) {
            if (reply.isDone) return

            val waiting = AtomicBoolean(true)
            val timeout = Runnable {
                if (waiting.compareAndSet(true, false)) {
                    reply.complete(commandFailure("截图超时"))
                }
            }

            fun received(): Boolean {
                if (!waiting.compareAndSet(true, false)) return false
                main.removeCallbacks(timeout)
                return !reply.isDone
            }

            val callback = object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val buffer = result.hardwareBuffer
                    var hardwareBitmap: Bitmap? = null
                    var softwareBitmap: Bitmap? = null
                    var outputBitmap: Bitmap? = null
                    try {
                        if (!received()) return
                        verifyTarget("截图时窗口已改变")
                        check(buffer.width.toLong() * buffer.height <= 10000000L) { "截图像素数过大" }

                        val wrappedBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                            ?: error("截图缓冲区不可读")
                        hardwareBitmap = wrappedBitmap
                        val copiedBitmap = wrappedBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            ?: error("截图复制失败")
                        softwareBitmap = copiedBitmap

                        val maxWidth = 1080
                        val bitmap = if (copiedBitmap.width <= maxWidth) {
                            copiedBitmap
                        } else {
                            Bitmap.createScaledBitmap(
                                copiedBitmap,
                                maxWidth,
                                maxOf(1, (copiedBitmap.height.toLong() * maxWidth / copiedBitmap.width).toInt()),
                                true
                            )
                        }
                        outputBitmap = bitmap

                        val bytes = ByteArrayOutputStream()
                        check(
                            bitmap.compress(Bitmap.CompressFormat.JPEG, 60, bytes) && bytes.size() <= 5800000
                        ) { "截图编码失败或结果过大" }

                        verifyTarget()
                        val data = JSONObject()
                            .put("width", bitmap.width)
                            .put("height", bitmap.height)
                            .put("image_base64", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP))
                        reply.complete(commandSuccess(data))
                    } catch (e: Throwable) {
                        reply.complete(commandFailure(e.message ?: "截图失败"))
                    } finally {
                        if (outputBitmap !== softwareBitmap) outputBitmap?.recycle()
                        softwareBitmap?.recycle()
                        hardwareBitmap?.recycle()
                        buffer.close()
                    }
                }

                override fun onFailure(code: Int) {
                    if (!received()) return
                    if (window) {
                        try {
                            verifyTarget()
                            attempt(false)
                        } catch (e: Throwable) {
                            reply.complete(commandFailure(e.message ?: "截图失败"))
                        }
                    } else {
                        reply.complete(commandFailure("截图失败，错误码 $code"))
                    }
                }
            }

            check(main.postDelayed(timeout, 10000L)) { "无法调度截图超时检查" }
            reply.whenComplete { _, _ -> main.removeCallbacks(timeout) }
            if (reply.isDone) return
            if (Build.VERSION.SDK_INT >= 34 && window) {
                takeScreenshotOfWindow(s.target.id, images, callback)
            } else {
                takeScreenshot(Display.DEFAULT_DISPLAY, images, callback)
            }
        }

        attempt(Build.VERSION.SDK_INT >= 34)
    }
}