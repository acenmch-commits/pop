package com.example.autoclicker

import android.content.Context
import android.content.ComponentName
import android.app.AlertDialog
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
    private val REQUEST_EXPORT = 4101
    private val REQUEST_IMPORT = 4102
    private var exportTasks: Set<String>? = null
    private var exportFlows: Set<String>? = null
    private data class ExportItem(val name: String, val isFlow: Boolean)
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
            if (!isAccessibilityEnabled()) {
                Toast.makeText(this, "请先开启 Pop 无障碍服务", Toast.LENGTH_SHORT).show()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } else if (service == null) {
                Toast.makeText(
                    this,
                    "无障碍权限已开启，但服务当前未连接。请在系统设置中关闭后重新开启 Pop 无障碍服务。",
                    Toast.LENGTH_LONG
                ).show()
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

        val backupCard = card()
        backupCard.addView(text("数据迁移与备份", 18f, Color.rgb(31, 41, 64), true))
        backupCard.addView(text(
            "将任务、流程和识别图片打包为一个备份文件。导入时会与本机数据合并，不会覆盖已有任务。",
            14f, Color.rgb(93, 104, 126)
        ).apply { setPadding(0, dp(8), 0, dp(8)) })
        backupCard.addView(button("导出数据") { showExportOptions() })
        backupCard.addView(button("导入备份文件") { openImportPicker() })
        content.addView(backupCard, marginBottom(16))

        content.addView(text(
            "图片识别需要 Android 11（API 30）或更高版本。截图与识别模板仅在本机处理和保存，不会上传。录制模式记录屏幕点击坐标，录制期间的点按仅记录位置，不会同时操作底层页面。",
            12f, Color.rgb(128, 137, 154)
        ).apply { setPadding(dp(2), dp(4), dp(2), 0) })
        return scroll
    }

    private fun showExportOptions() {
        val tasks = AutomationStore.taskProfiles(this)
        val flows = FlowStore.profiles(this)
        AlertDialog.Builder(this).setTitle("选择导出方式")
            .setItems(arrayOf(
                "全量导出（全部 ${tasks.size} 个任务、${flows.size} 个流程及图库）",
                "选定导出（从全部任务和流程中勾选）"
            )) { _, which ->
                if (which == 0) {
                    exportTasks = null
                    exportFlows = null
                    createExportFile()
                } else showExportSelection(tasks.map { ExportItem(it.name, false) } +
                    flows.map { ExportItem(it.first, true) })
            }.show()
    }

    private fun showExportSelection(items: List<ExportItem>) {
        if (items.isEmpty()) {
            Toast.makeText(this, "当前没有已保存的任务或流程可供选择导出", Toast.LENGTH_LONG).show()
            return
        }
        val labels = items.map {
            (if (it.isFlow) "【流程】" else "【普通任务】") + it.name
        }.toTypedArray()
        val checked = BooleanArray(items.size)
        AlertDialog.Builder(this)
            .setTitle("选择要导出的任务和流程（共 ${items.size} 项）")
            .setMultiChoiceItems(labels, checked) { _, index, value -> checked[index] = value }
            .setPositiveButton("导出所选") { _, _ ->
                exportTasks = items.filterIndexed { i, item -> checked[i] && !item.isFlow }
                    .map { it.name }.toSet()
                exportFlows = items.filterIndexed { i, item -> checked[i] && item.isFlow }
                    .map { it.name }.toSet()
                if (exportTasks!!.isEmpty() && exportFlows!!.isEmpty()) {
                    Toast.makeText(this, "请至少选择一个任务或流程", Toast.LENGTH_SHORT).show()
                } else {
                    createExportFile()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun createExportFile() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "Pop备份-${System.currentTimeMillis()}.popbackup")
        }
        startActivityForResult(intent, REQUEST_EXPORT)
    }

    private fun openImportPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQUEST_IMPORT)
    }

    @Deprecated("Deprecated in Android API; retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            if (requestCode == REQUEST_EXPORT) {
                val count = BackupManager.export(this, uri, exportTasks, exportFlows)
                Toast.makeText(this, "导出成功，已打包 $count 张识别图片", Toast.LENGTH_LONG).show()
            } else if (requestCode == REQUEST_IMPORT) {
                val result = BackupManager.import(this, uri)
                Toast.makeText(this, result, Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "操作失败：${e.message ?: "文件无效"}", Toast.LENGTH_LONG).show()
        }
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
        val connected = AutoClickService.instance != null
        permissionStatus.text =
            (if (accessibility) "✓ 无障碍授权：已开启" else "○ 无障碍授权：未开启") +
            "\\n" + (if (accessibility && connected) "✓ 服务连接：正常"
                else if (accessibility) "⚠ 服务连接：未连接（请重新开关无障碍服务）"
                else "— 服务连接：等待授权") +
            "\\n" + (if (overlay) "✓ 悬浮窗权限：已开启" else "○ 悬浮窗权限：未开启")
    }

    private fun isAccessibilityEnabled(): Boolean {
        // Some OEM AccessibilityManager implementations omit services from the
        // feedback-filtered list. Read the system's enabled component setting first.
        val enabledSetting = Settings.Secure.getInt(
            contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0
        ) == 1
        val enabledComponents = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty().split(':')
        val target = ComponentName(this, AutoClickService::class.java)
        val settingMatch = enabledComponents.any { entry ->
            val component = ComponentName.unflattenFromString(entry.trim())
            component == target || entry.trim() == target.flattenToString() ||
                entry.trim() == target.flattenToShortString()
        }
        if (enabledSetting && settingMatch) return true

        // Fallback for devices where the secure settings provider is restricted.
        val manager = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        return manager.getEnabledAccessibilityServiceList(
            android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        ).any {
            it.resolveInfo.serviceInfo.packageName == packageName &&
                it.resolveInfo.serviceInfo.name == AutoClickService::class.java.name
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
