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
    private var awaitingPermission = false

    private val refresh = object : Runnable {
        override fun run() {
            update()
            main.postDelayed(this, 500)
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun rounded(fill: Int, radius: Int, stroke: Int? = null) =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radius).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        awaitingPermission = state?.getBoolean("start") == true
        val prefs = RelaySettings.preferences(this)
        val ink = Color.parseColor("#12314F")
        val gray = Color.parseColor("#5B6B7C")
        val primary = Color.parseColor("#0B4EA2")
        val secondary = Color.parseColor("#EAF1F8")
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }

        fun block(top: Int, height: Int = WRAP_CONTENT) =
            LinearLayout.LayoutParams(MATCH_PARENT, height).apply { topMargin = dp(top) }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(Color.WHITE, 14)
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
        }, LinearLayout.LayoutParams(dp(60), dp(60)))

        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(TextView(this).apply {
            text = "Muse Phone Relay"
            textSize = 21f
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(ink)
        })
        titles.addView(TextView(this).apply {
            text = "手机远程执行器 · Phone Relay"
            textSize = 13f
            setTextColor(gray)
        }, block(2))
        header.addView(titles, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginStart = dp(14)
        })
        content.addView(header, block(0))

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
            setTextColor(ink)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        card.addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginStart = dp(12)
        })
        content.addView(card, block(16))

        fun label(textValue: String) {
            content.addView(TextView(this).apply {
                text = textValue
                textSize = 13f
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(gray)
            }, block(16))
        }

        fun field(label: String, type: Int, key: String) = EditText(this).apply {
            hint = label
            inputType = InputType.TYPE_CLASS_TEXT or type
            setSingleLine(true)
            setText(prefs.getString(key, ""))
            textSize = 15f
            setTextColor(ink)
            setHintTextColor(gray)
            backgroundTintList = null
            background = rounded(Color.WHITE, 12, Color.parseColor("#D3DEE9"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            content.addView(this, block(6))
        }

        fun button(
            label: String,
            fill: Int = secondary,
            foreground: Int = primary,
            stroke: Int? = null,
            top: Int = 8,
            click: () -> Unit
        ) = Button(this).apply {
            text = label
            textSize = 15f
            setAllCaps(false)
            setTextColor(foreground)
            backgroundTintList = null
            background = rounded(fill, 12, stroke)
            setOnClickListener { click() }
            content.addView(this, block(top, dp(52)))
        }

        label("中继服务器地址")
        server = field("HTTPS 服务器地址", InputType.TYPE_TEXT_VARIATION_URI, "server")
        label("手机端令牌")
        token = field("手机 token", InputType.TYPE_TEXT_VARIATION_PASSWORD, "token")
        token.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO

        start = button("启动服务", primary, Color.WHITE, top = 16) {
            try {
                RelaySettings.parse(server.text.toString(), token.text.toString()).save(this)
                if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    awaitingPermission = true
                    update()
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
                } else launch()
            } catch (e: RuntimeException) {
                awaitingPermission = false
                message(e.message ?: "配置无效")
                update()
            }
        }
        stop = button(
            "停止服务", Color.WHITE, Color.parseColor("#B3261E"), Color.parseColor("#E3B7B3")
        ) {
            awaitingPermission = false
            stopService(Intent(this, RelayService::class.java))
            update()
        }
        button("打开无障碍设置", top = 16) {
            settings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        button("打开本应用详情") {
            settings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null)))
        }
        content.addView(TextView(this).apply {
            text = "本机设备 ID：" + RelaySettings.device(this@MainActivity)
            textSize = 12f
            setTextColor(Color.parseColor("#8494A7"))
            setTextIsSelectable(true)
        }, block(16))
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F7FAFC"))
            addView(content)
        })
    }

    private fun settings(i: Intent) {
        try { startActivity(i) }
        catch (_: RuntimeException) { message("系统设置不可用") }
    }

    private fun message(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    override fun onSaveInstanceState(out: Bundle) {
        out.putBoolean("start", awaitingPermission)
        super.onSaveInstanceState(out)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code != 1 || !awaitingPermission) return
        awaitingPermission = false
        if (grants.firstOrNull() != PackageManager.PERMISSION_GRANTED) message("通知权限未授予")
        launch()
    }

    private fun launch() {
        try { startForegroundService(Intent(this, RelayService::class.java)) }
        catch (_: RuntimeException) { message("系统拒绝启动前台服务") }
        update()
    }

    private fun update() {
        val running = RelayService.running
        val editable = !running && !awaitingPermission
        start.isEnabled = editable
        stop.isEnabled = running || awaitingPermission
        server.isEnabled = editable
        token.isEnabled = editable
        status.text = RelayService.connectionStatus + if (PhoneAccessibilityService.instance == null)
            "\n无障碍未连接" else "\n无障碍已连接"
        dotDrawable.setColor(when {
            running -> Color.rgb(22, 163, 74)
            awaitingPermission -> Color.rgb(217, 119, 6)
            else -> Color.rgb(156, 163, 175)
        })
    }

    override fun onResume() { super.onResume(); refresh.run() }
    override fun onPause() { main.removeCallbacks(refresh); super.onPause() }
}
