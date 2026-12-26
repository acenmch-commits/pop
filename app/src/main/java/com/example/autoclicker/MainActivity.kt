package com.example.autoclicker

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    private lateinit var permissionStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildPage())
        refreshPermissionStatus()
    }

    override fun onResume() {
        super.onResume()
        if (::permissionStatus.isInitialized) refreshPermissionStatus()
        if (Settings.canDrawOverlays(this)) AutoClickService.instance?.refreshFloatingControl()
    }

    private fun buildPage(): android.view.View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(246, 247, 251))
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }
        scroll.addView(content)

        content.addView(text("Pop 连点器", 28f, Color.rgb(25, 33, 52), true))
        content.addView(text(
            "单点连续点击 · 固定点位录制 · 图片区域识别",
            14f, Color.rgb(100, 111, 132)
        ).apply { setPadding(0, dp(6), 0, dp(22)) })

        val permissionCard = card()
        permissionCard.addView(text("运行权限", 18f, Color.rgb(31, 41, 64), true))
        permissionStatus = text("", 13f, Color.rgb(69, 82, 106))
        permissionCard.addView(permissionStatus.apply { setPadding(0, dp(8), 0, dp(12)) })
        permissionCard.addView(button("开启无障碍服务") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        permissionCard.addView(button("开启悬浮窗权限") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName))
            )
        })
        content.addView(permissionCard, marginBottom(16))

        val controlCard = card()
        controlCard.addView(text("所有操作都在悬浮窗中设置", 18f, Color.rgb(31, 41, 64), true))
        controlCard.addView(text(
            "切换到其他应用后，屏幕边缘会显示 Pop 控制按钮。点击 ▶ 开始或停止；点击 ⚙ 设置速度、随机间隔、单点位置、录制点位和图片识别目标。",
            14f, Color.rgb(93, 104, 126)
        ).apply { setPadding(0, dp(8), 0, dp(12)) })
        controlCard.addView(button("打开悬浮控制面板") {
            val service = AutoClickService.instance
            if (service == null) {
                Toast.makeText(this, "请先开启无障碍服务", Toast.LENGTH_SHORT).show()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } else if (!Settings.canDrawOverlays(this)) {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName))
                )
            } else {
                service.showControlPanel()
            }
        })
        controlCard.addView(button("立即停止") {
            AutoClickService.instance?.stopAutomation()
        })
        content.addView(controlCard, marginBottom(16))

        content.addView(text(
            "图片识别需要 Android 11（API 30）或更高版本。截图与识别模板仅在本机处理和保存，不会上传。录制模式记录屏幕点击坐标，录制期间的点按仅记录位置，不会同时操作底层页面。",
            12f, Color.rgb(128, 137, 154)
        ).apply { setPadding(dp(2), dp(4), dp(2), 0) })
        return scroll
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(18).toFloat()
        }
        elevation = dp(2).toFloat()
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun button(value: String, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun marginBottom(value: Int) =
        LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = value
        }

    private fun refreshPermissionStatus() {
        if (!::permissionStatus.isInitialized) return
        val accessibility = isAccessibilityEnabled()
        val overlay = Settings.canDrawOverlays(this)
        permissionStatus.text = (if (accessibility) "✓ 无障碍服务：已开启" else "○ 无障碍服务：未开启") +
            "\n" + (if (overlay) "✓ 悬浮窗权限：已开启" else "○ 悬浮窗权限：未开启")
    }

    private fun isAccessibilityEnabled(): Boolean {
        val manager = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices = manager.getEnabledAccessibilityServiceList(
            android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        )
        return enabledServices.any {
            it.resolveInfo.serviceInfo.packageName == packageName &&
                it.resolveInfo.serviceInfo.name.endsWith("AutoClickService")
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
