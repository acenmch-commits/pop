package com.example.autoclicker

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    private val steps = mutableListOf<ClickStep>()

    private lateinit var permissionStatus: TextView
    private lateinit var stepList: LinearLayout
    private lateinit var actionSpinner: Spinner
    private lateinit var x1Input: EditText
    private lateinit var y1Input: EditText
    private lateinit var x2Input: EditText
    private lateinit var y2Input: EditText
    private lateinit var durationInput: EditText
    private lateinit var intervalInput: EditText
    private lateinit var repeatInput: EditText

    private var screenWidth = 0
    private var screenHeight = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readScreenSize()
        steps.clear()
        steps.addAll(AutomationStore.loadSteps(this))
        setContentView(buildPage())
        renderSteps()
        refreshPermissionStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
        if (::stepList.isInitialized) renderSteps()
        if (Settings.canDrawOverlays(this)) {
            AutoClickService.instance?.refreshFloatingControl()
        }
    }

    private fun readScreenSize() {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
    }

    private fun buildPage(): android.view.View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(246, 247, 251))
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(28))
        }
        scroll.addView(content)

        val title = TextView(this).apply {
            text = "Pop 连点器"
            textSize = 27f
            setTextColor(Color.rgb(25, 33, 52))
            typeface = Typeface.DEFAULT_BOLD
        }
        content.addView(title)
        content.addView(textView("连续点击 · 顺序点击 · 滑动手势", 14f, Color.rgb(100, 111, 132)).apply {
            setPadding(0, dp(5), 0, dp(18))
        })

        val permissionCard = card()
        permissionStatus = textView("", 13f, Color.rgb(69, 82, 106))
        permissionCard.addView(textView("运行权限", 17f, Color.rgb(31, 41, 64), true))
        permissionCard.addView(permissionStatus.apply { setPadding(0, dp(8), 0, dp(10)) })
        permissionCard.addView(button("开启无障碍服务") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        permissionCard.addView(button("开启悬浮窗权限") {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + packageName)
            )
            startActivity(intent)
        })
        content.addView(permissionCard, marginBottom(14))

        val configCard = card()
        configCard.addView(textView("运行设置", 17f, Color.rgb(31, 41, 64), true))
        configCard.addView(textView("每一步之间的间隔（毫秒）", 13f, Color.rgb(100, 111, 132)).apply {
            setPadding(0, dp(12), 0, dp(4))
        })
        intervalInput = editText("500", android.text.InputType.TYPE_CLASS_NUMBER)
        configCard.addView(intervalInput)
        configCard.addView(textView("循环次数（0 = 无限循环）", 13f, Color.rgb(100, 111, 132)).apply {
            setPadding(0, dp(10), 0, dp(4))
        })
        repeatInput = editText("0", android.text.InputType.TYPE_CLASS_NUMBER)
        configCard.addView(repeatInput)
        content.addView(configCard, marginBottom(14))

        val editorCard = card()
        editorCard.addView(textView("动作序列", 17f, Color.rgb(31, 41, 64), true))
        editorCard.addView(textView(
            "屏幕尺寸：" + screenWidth + " × " + screenHeight + " px。坐标以屏幕左上角为原点。",
            12f, Color.rgb(100, 111, 132)
        ).apply { setPadding(0, dp(6), 0, dp(12)) })

        actionSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("点击", "滑动")
            )
        }
        editorCard.addView(label("动作类型"))
        editorCard.addView(actionSpinner)

        val row1 = horizontalRow()
        x1Input = editText("540", android.text.InputType.TYPE_CLASS_NUMBER)
        y1Input = editText("960", android.text.InputType.TYPE_CLASS_NUMBER)
        row1.addView(fieldColumn("起点 X", x1Input), weighted())
        row1.addView(fieldColumn("起点 Y", y1Input), weighted())
        editorCard.addView(row1)

        val row2 = horizontalRow()
        x2Input = editText("800", android.text.InputType.TYPE_CLASS_NUMBER)
        y2Input = editText("1200", android.text.InputType.TYPE_CLASS_NUMBER)
        row2.addView(fieldColumn("终点 X（滑动）", x2Input), weighted())
        row2.addView(fieldColumn("终点 Y（滑动）", y2Input), weighted())
        editorCard.addView(row2)

        editorCard.addView(label("点击按压 / 滑动时长（毫秒）"))
        durationInput = editText("60", android.text.InputType.TYPE_CLASS_NUMBER)
        editorCard.addView(durationInput)

        val addRow = horizontalRow()
        addRow.addView(button("添加当前动作") { addCurrentStep() }, weighted())
        addRow.addView(button("添加屏幕中心点击") { addCenterClick() }, weighted())
        editorCard.addView(addRow)
        content.addView(editorCard, marginBottom(14))

        val listCard = card()
        listCard.addView(textView("已添加步骤", 17f, Color.rgb(31, 41, 64), true))
        stepList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        listCard.addView(stepList)
        listCard.addView(button("清空全部步骤") {
            steps.clear()
            persistSteps()
            renderSteps()
        })
        content.addView(listCard, marginBottom(14))

        val runCard = card()
        runCard.addView(textView("开始运行", 17f, Color.rgb(31, 41, 64), true))
        runCard.addView(textView(
            "启动后可切换到其他应用。悬浮控制球可随时暂停或继续；再次点击控制球即可停止。",
            13f, Color.rgb(100, 111, 132)
        ).apply { setPadding(0, dp(7), 0, dp(12)) })
        runCard.addView(button("▶  开始连点") { startAutomation() })
        runCard.addView(button("■  立即停止") {
            AutoClickService.instance?.stopAutomation()
            Toast.makeText(this, "已发送停止指令", Toast.LENGTH_SHORT).show()
        })
        content.addView(runCard)

        content.addView(textView(
            "提示：请只在你有权操作的应用和页面中使用。无障碍权限仅用于执行你配置的手势，不读取屏幕内容。",
            11f, Color.rgb(128, 137, 154)
        ).apply { setPadding(dp(2), dp(16), dp(2), 0) })

        return scroll
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = rounded(Color.WHITE, 18)
        elevation = dp(2).toFloat()
    }

    private fun horizontalRow() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun fieldColumn(caption: String, input: EditText) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(6), dp(8), dp(4))
        addView(textView(caption, 12f, Color.rgb(100, 111, 132)))
        addView(input)
    }

    private fun weighted() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
        setMargins(dp(3), dp(5), dp(3), dp(5))
    }

    private fun marginBottom(bottom: Int) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = bottom }

    private fun textView(
        textValue: String,
        size: Float,
        color: Int,
        bold: Boolean = false
    ) = TextView(this).apply {
        text = textValue
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun label(value: String) = textView(value, 12f, Color.rgb(100, 111, 132)).apply {
        setPadding(0, dp(10), 0, dp(2))
    }

    private fun editText(value: String, inputType: Int) = EditText(this).apply {
        setText(value)
        this.inputType = inputType
        textSize = 15f
        setSingleLine(true)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = rounded(Color.rgb(245, 247, 251), 10)
    }

    private fun button(caption: String, action: () -> Unit) = Button(this).apply {
        text = caption
        isAllCaps = false
        textSize = 13f
        setOnClickListener { action() }
    }

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun addCurrentStep() {
        val x1 = x1Input.text.toString().toFloatOrNull()
        val y1 = y1Input.text.toString().toFloatOrNull()
        val x2 = x2Input.text.toString().toFloatOrNull()
        val y2 = y2Input.text.toString().toFloatOrNull()
        val duration = durationInput.text.toString().toLongOrNull() ?: 60L

        if (x1 == null || y1 == null || x2 == null || y2 == null ||
            x1 < 0 || y1 < 0 || x1 >= screenWidth || y1 >= screenHeight ||
            x2 < 0 || y2 < 0 || x2 >= screenWidth || y2 >= screenHeight
        ) {
            Toast.makeText(this, "坐标超出屏幕范围，请检查输入", Toast.LENGTH_SHORT).show()
            return
        }
        if (steps.size >= 50) {
            Toast.makeText(this, "最多添加 50 个动作步骤", Toast.LENGTH_SHORT).show()
            return
        }

        val action = if (actionSpinner.selectedItemPosition == 1) StepAction.SWIPE else StepAction.CLICK
        steps.add(
            ClickStep(
                action = action,
                x1 = x1,
                y1 = y1,
                x2 = x2,
                y2 = y2,
                durationMs = duration.coerceIn(40L, 10_000L)
            )
        )
        persistSteps()
        renderSteps()
        Toast.makeText(this, "已添加第 " + steps.size + " 步", Toast.LENGTH_SHORT).show()
    }

    private fun addCenterClick() {
        if (steps.size >= 50) {
            Toast.makeText(this, "最多添加 50 个动作步骤", Toast.LENGTH_SHORT).show()
            return
        }
        val x = screenWidth / 2f
        val y = screenHeight / 2f
        steps.add(ClickStep(StepAction.CLICK, x, y, x, y, 60L))
        persistSteps()
        renderSteps()
    }

    private fun persistSteps() = AutomationStore.saveSteps(this, steps)

    private fun renderSteps() {
        stepList.removeAllViews()
        if (steps.isEmpty()) {
            stepList.addView(textView("还没有步骤。添加一个点击点即可开始连续点击。", 13f, Color.GRAY))
            return
        }
        steps.forEachIndexed { index, step ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(7), dp(4), dp(7))
                background = rounded(Color.rgb(246, 247, 251), 10)
            }
            val name = textView(step.displayText(index + 1), 12f, Color.rgb(47, 57, 78))
            row.addView(name, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val delete = Button(this).apply {
                text = "删除"
                isAllCaps = false
                textSize = 11f
                minWidth = 0
                setPadding(dp(5), 0, dp(5), 0)
                setOnClickListener {
                    steps.removeAt(index)
                    persistSteps()
                    renderSteps()
                }
            }
            row.addView(delete)
            stepList.addView(row, marginBottom(6))
        }
    }

    private fun startAutomation() {
        if (steps.isEmpty()) {
            Toast.makeText(this, "请先添加至少一个动作步骤", Toast.LENGTH_SHORT).show()
            return
        }
        val interval = intervalInput.text.toString().toLongOrNull()
        val repeats = repeatInput.text.toString().toIntOrNull()
        if (interval == null || interval < 60L || repeats == null || repeats < 0) {
            Toast.makeText(this, "间隔至少为 60 毫秒；循环次数需为 0 或正整数", Toast.LENGTH_LONG).show()
            return
        }
        AutomationStore.saveRunConfig(this, interval, repeats)
        val service = AutoClickService.instance
        if (service == null) {
            Toast.makeText(this, "请先在系统无障碍设置中开启 Pop 连点器服务", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        service.startAutomation()
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "已开始。开启悬浮窗权限后可在其他应用上显示控制球。", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "已开始执行动作序列", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshPermissionStatus() {
        if (!::permissionStatus.isInitialized) return
        val enabled = isAccessibilityEnabled()
        val overlay = Settings.canDrawOverlays(this)
        permissionStatus.text = buildString {
            append(if (enabled) "✓ 无障碍服务：已开启" else "○ 无障碍服务：未开启")
            append("\n")
            append(if (overlay) "✓ 悬浮窗权限：已开启" else "○ 悬浮窗权限：未开启")
        }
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
}
