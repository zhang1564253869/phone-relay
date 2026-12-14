package com.zhangkai.phonerelay

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var server: EditText
    private lateinit var token: EditText
    private lateinit var status: TextView
    private lateinit var dot: View
    private val dotDrawable = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var overlay: Button
    private lateinit var permission: Button
    private var awaitingPermission: Boolean
        get() = Ball.requesting
        set(value) { Ball.requesting = value }

    private val refresh = object : Runnable {
        override fun run() {
            update()
            main.postDelayed(this, 500)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        awaitingPermission = state?.getBoolean("start") == true

        val preferences = RelaySettings.preferences(this)
        val inkColor = Color.parseColor("#12314F")
        val mutedColor = Color.parseColor("#5B6B7C")
        val primaryColor = Color.parseColor("#0B4EA2")
        val secondaryColor = Color.parseColor("#EAF1F8")
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }

        content.addView(createHeader(inkColor, mutedColor), fullWidthLayout(0))
        content.addView(createStatusCard(inkColor), fullWidthLayout(16))

        fun addLabel(labelText: String) {
            val label = TextView(this).apply {
                text = labelText
                textSize = 13f
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(mutedColor)
            }
            content.addView(label, fullWidthLayout(16))
        }

        fun addField(hintText: String, inputVariation: Int, preferenceKey: String) =
            EditText(this).apply {
                hint = hintText
                inputType = InputType.TYPE_CLASS_TEXT or inputVariation
                setSingleLine(true)
                setText(preferences.getString(preferenceKey, ""))
                textSize = 15f
                setTextColor(inkColor)
                setHintTextColor(mutedColor)
                backgroundTintList = null
                background = rounded(Color.WHITE, 12, Color.parseColor("#D3DEE9"))
                setPadding(dp(14), dp(12), dp(14), dp(12))
                content.addView(this, fullWidthLayout(6))
            }

        fun addButton(
            label: String,
            fill: Int = secondaryColor,
            foregroundColor: Int = primaryColor,
            stroke: Int? = null,
            topMarginDp: Int = 8,
            click: () -> Unit
        ) = Button(this).apply {
            text = label
            textSize = 15f
            setAllCaps(false)
            setTextColor(foregroundColor)
            backgroundTintList = null
            background = rounded(fill, 12, stroke)
            setOnClickListener { click() }
            content.addView(this, fullWidthLayout(topMarginDp, dp(52)))
        }

        addLabel("中继服务器地址")
        server = addField("HTTPS 服务器地址", InputType.TYPE_TEXT_VARIATION_URI, "server")
        addLabel("手机端令牌")
        token = addField("手机 token", InputType.TYPE_TEXT_VARIATION_PASSWORD, "token")
        token.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO

        start = addButton(
            "启动服务",
            primaryColor,
            Color.WHITE,
            topMarginDp = 16,
            click = ::saveSettingsAndStart
        )
        stop = addButton(
            "停止服务",
            Color.WHITE,
            Color.parseColor("#B3261E"),
            Color.parseColor("#E3B7B3")
        ) {
            awaitingPermission = false
            RelayService.stop(this)
            update()
        }
        permission = addButton("悬浮窗权限") {
            settings(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.fromParts("package", packageName, null)))
        }
        overlay = addButton("显示悬浮球") {
            Ball.enable(!Ball.enabled)
        }
        addButton("打开无障碍设置", topMarginDp = 16) {
            settings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        addButton("打开本应用详情") {
            val appUri = Uri.fromParts("package", packageName, null)
            settings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appUri))
        }

        val deviceLabel = TextView(this).apply {
            text = "本机设备 ID：" + RelaySettings.device(this@MainActivity)
            textSize = 12f
            setTextColor(Color.parseColor("#8494A7"))
            setTextIsSelectable(true)
        }
        content.addView(deviceLabel, fullWidthLayout(16))

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F7FAFC"))
            addView(content)
        })
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putBoolean("start", awaitingPermission)
        super.onSaveInstanceState(out)
    }

    override fun onResume() {
        super.onResume()
        Ball.refresh = ::update
        Ball.reconcile()
        refresh.run()
    }

    override fun onPause() {
        Ball.refresh = null
        main.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code != 1 || !awaitingPermission) return

        awaitingPermission = false
        if (grants.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
            message("通知权限未授予")
        }
        launch()
    }

    private fun saveSettingsAndStart() {
        try {
            RelaySettings.parse(server.text.toString(), token.text.toString()).save(this)
            if (
                Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
            ) {
                awaitingPermission = true
                update()
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            } else {
                launch()
            }
        } catch (error: RuntimeException) {
            awaitingPermission = false
            message(error.message ?: "配置无效")
            update()
        }
    }

    private fun launch() {
        RelayService.start(this)
        update()
    }

    private fun update() {
        val running = RelayService.running
        val granted = Ball.allowed
        permission.text = if (granted) "悬浮窗权限 · 已授权" else "悬浮窗权限 · 未授权（可选）"
        overlay.text = if (Ball.enabled) "隐藏悬浮球" else "显示悬浮球"
        overlay.isEnabled = granted
        val editable = !running && !awaitingPermission && !RelayService.starting
        start.isEnabled = editable
        stop.isEnabled = running || awaitingPermission
        server.isEnabled = editable
        token.isEnabled = editable
        status.text = RelayService.connectionStatus + if (PhoneAccessibilityService.instance == null) {
            "\n无障碍未连接"
        } else {
            "\n无障碍已连接"
        }
        dotDrawable.setColor(
            when {
                running -> Color.rgb(22, 163, 74)
                awaitingPermission -> Color.rgb(217, 119, 6)
                else -> Color.rgb(156, 163, 175)
            }
        )
    }

    private fun createHeader(inkColor: Int, mutedColor: Int): LinearLayout {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logo = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(Color.WHITE, 14)
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
        }
        header.addView(logo, LinearLayout.LayoutParams(dp(60), dp(60)))

        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(this).apply {
            text = "Muse Phone Relay"
            textSize = 21f
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(inkColor)
        }
        titles.addView(title)

        val subtitle = TextView(this).apply {
            text = "手机远程执行器 · Phone Relay"
            textSize = 13f
            setTextColor(mutedColor)
        }
        titles.addView(subtitle, fullWidthLayout(2))
        header.addView(titles, weightedLayout(14))
        return header
    }

    private fun createStatusCard(inkColor: Int): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.WHITE, 16, Color.parseColor("#DCE6F2"))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        dot = View(this).apply {
            background = dotDrawable
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        card.addView(dot, LinearLayout.LayoutParams(dp(12), dp(12)))

        status = TextView(this).apply {
            textSize = 15f
            setTextColor(inkColor)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        card.addView(status, weightedLayout(12))
        return card
    }

    private fun fullWidthLayout(topMarginDp: Int, height: Int = WRAP_CONTENT) =
        LinearLayout.LayoutParams(MATCH_PARENT, height).apply {
            topMargin = dp(topMarginDp)
        }

    private fun weightedLayout(startMarginDp: Int) =
        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginStart = dp(startMarginDp)
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun rounded(fill: Int, radius: Int, stroke: Int? = null) =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radius).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun settings(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: RuntimeException) {
            message("系统设置不可用")
        }
    }

    private fun message(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}