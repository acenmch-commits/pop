package com.example.autoclicker

import android.app.AlertDialog
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.text.InputType
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.random.Random
import java.util.UUID

class AutoClickService : AccessibilityService() {
    // Guard platform/OEM exceptions when accepting a gesture. Callers already retry
    // when dispatchGesture returns false, so this prevents a transient API exception
    // from terminating the AccessibilityService process.
    private fun dispatchGestureSafely(
        gesture: GestureDescription,
        callback: GestureResultCallback,
        callbackHandler: Handler? = null
    ): Boolean {
        return try {
            dispatchGesture(gesture, callback, callbackHandler)
        } catch (error: Exception) {
            Log.e(SERVICE_TAG, "dispatchGesture failed; the action will be retried", error)
            false
        }
    }

    companion object {
        const val SERVICE_TAG = "PopAccessibility"

        @Volatile
        var instance: AutoClickService? = null
            private set

        @Volatile
        var running: Boolean = false
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private val matcherExecutor = Executors.newSingleThreadExecutor()
    private var steps: List<ClickStep> = emptyList()
    private var intervalMs: Long = 500L
    private var randomDelayMs: Long = 0L
    private var repeatLimit: Int = 0
    private var completedLoops: Int = 0
    private var currentStep: Int = 0
    private var activeMode = AutomationMode.SINGLE
    private var imageCheckInFlight = false
    private var imageCheckGeneration = -1
    private var activeImageTargets = mutableListOf<Pair<ImageTarget, Bitmap>>()
    private var imageNoMatchUpSwipe = false
    private var consecutiveGestureCancellations = 0
    private var consecutiveCaptureFailures = 0
    private var runGeneration = 0
    private val flowEditorNodes = mutableListOf<FlowNode>()
    private var flowNodes: List<FlowNode> = emptyList()
    private var flowIndex = 0
    private var flowClickRemaining = 0
    private data class FlowLoopFrame(val startIndex: Int, val endIndex: Int, var remaining: Int)
    private val flowLoopStack = ArrayDeque<FlowLoopFrame>()

    private var windowManager: WindowManager? = null
    private var floatingRoot: LinearLayout? = null
    private var floatingButton: TextView? = null
    private var floatingControlTop = 0
    private var floatingControlLeft = 0
    private var pointMarkerView: TextView? = null
    private var pointMarkerParams: WindowManager.LayoutParams? = null
    private var clickIndicatorView: TextView? = null
    private var singlePointCoordinatesLabel: TextView? = null
    private var pointMarkerVisibilityBeforeCapture = View.VISIBLE
    private var settingsPanel: View? = null
    private var settingsPanelContent: LinearLayout? = null
    private var settingsPanelParams: WindowManager.LayoutParams? = null
    private var floatingUiHiddenForCapture = false
    private var floatingVisibilityBeforeCapture = View.VISIBLE
    private var panelVisibilityBeforeCapture = View.VISIBLE
    private var captureOverlay: View? = null
    private val recordingPoints = mutableListOf<ClickStep>()
    private var recordingStatus: TextView? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(SERVICE_TAG, "Accessibility service connected")
        instance = this
        runCatching {
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            refreshFloatingControl()
            ensureDefaultSinglePoint()
            updatePointMarker()
        }.onFailure {
            Log.e(SERVICE_TAG, "Failed to initialize floating controls after service connection", it)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // The service does not inspect accessibility-node text or window content.
    }

    override fun onInterrupt() {
        // OEMs may issue transient interrupts without disabling the service.
        // Keep the overlay alive and re-check it after the interruption settles.
        Log.w(SERVICE_TAG, "Accessibility service interrupted")
        handler.postDelayed({
            if (instance === this) {
                runCatching {
                    windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    refreshFloatingControl()
                    updatePointMarker()
                }.onFailure {
                    Log.e(SERVICE_TAG, "Failed to restore floating controls after interruption", it)
                }
            }
        }, 500L)
    }

    override fun onDestroy() {
        Log.w(SERVICE_TAG, "Accessibility service is being destroyed")
        stopAutomation()
        removeSettingsPanel()
        removeCaptureOverlay()
        removeFloatingControl()
        removePointMarker()
        matcherExecutor.shutdownNow()
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun refreshFloatingControl() {
        if (!Settings.canDrawOverlays(this)) {
            removeFloatingControl()
            return
        }
        if (floatingRoot != null) {
            updateFloatingControl()
            updatePointMarker()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = rounded(Color.rgb(35, 43, 62), 28)
            elevation = dp(8).toFloat()
        }
        val main = TextView(this).apply {
            text = "▶"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(9), dp(14), dp(9))
            setOnClickListener { toggleAutomation() }
            contentDescription = "开始或停止自动点击"
        }
        val settings = TextView(this).apply {
            text = "⚙"
            textSize = 17f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(9), dp(12), dp(9))
            setOnClickListener { toggleControlPanel() }
            contentDescription = "打开或关闭悬浮设置"
        }
        root.addView(main)
        root.addView(settings)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(18)
            y = dp(180)
        }
        floatingControlTop = params.y
        floatingControlLeft = params.x

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        val dragTouch = View.OnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) + abs(dy) > dp(5)) moved = true
                    if (moved) {
                        params.x = startX + dx
                        params.y = startY + dy
                        floatingControlTop = params.y
                        floatingControlLeft = params.x
                        runCatching { windowManager?.updateViewLayout(root, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) view.performClick()
                    true
                }
                else -> true
            }
        }
        main.setOnTouchListener(dragTouch)
        settings.setOnTouchListener(dragTouch)

        floatingRoot = root
        floatingButton = main
        runCatching { windowManager?.addView(root, params) }
            .onFailure {
                floatingRoot = null
                floatingButton = null
            }
        updateFloatingControl()
        updatePointMarker()
    }

    fun showControlPanel() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先开启悬浮窗权限", Toast.LENGTH_SHORT).show()
            return
        }
        if (settingsPanel != null) return

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val outer = ScrollView(this).apply {
            isFillViewport = false
            clipToPadding = true
            background = rounded(Color.rgb(250, 251, 254), 16)
            elevation = dp(12).toFloat()
            addView(content)
        }
        settingsPanel = outer
        settingsPanelContent = content
        showModeSelectionPanel()

        val bubbleHeight = floatingRoot?.height?.takeIf { it > 0 } ?: dp(58)
        val bubbleBottom = floatingControlTop + bubbleHeight + dp(8)
        val screenHeight = resources.displayMetrics.heightPixels
        val desiredHeight = measurePanelContent(content)
        val spaceBelow = (screenHeight - bubbleBottom - dp(12)).coerceAtLeast(dp(120))
        val spaceAbove = (floatingControlTop - dp(12)).coerceAtLeast(dp(120))
        val panelTop: Int
        val panelHeight: Int
        if (spaceBelow >= desiredHeight || spaceBelow >= spaceAbove) {
            panelTop = bubbleBottom.coerceAtMost(screenHeight - dp(120))
            panelHeight = minOf(desiredHeight, screenHeight - panelTop - dp(8)).coerceAtLeast(dp(120))
        } else {
            panelHeight = minOf(desiredHeight, spaceAbove).coerceAtLeast(dp(120))
            panelTop = (floatingControlTop - panelHeight - dp(8)).coerceAtLeast(dp(8))
        }

        val params = WindowManager.LayoutParams(
            dp(304),
            panelHeight,
            overlayType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = panelTop
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        settingsPanelParams = params
        runCatching { windowManager?.addView(outer, params) }
            .onFailure {
                settingsPanel = null
                settingsPanelContent = null
                settingsPanelParams = null
                Toast.makeText(this, "无法显示悬浮设置面板", Toast.LENGTH_SHORT).show()
            }
    }

    private fun measurePanelContent(content: LinearLayout): Int {
        content.measure(
            View.MeasureSpec.makeMeasureSpec(dp(304), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        return (content.measuredHeight + dp(8)).coerceAtLeast(dp(100))
    }

    private fun resizeSettingsPanel() {
        val panel = settingsPanel ?: return
        val content = settingsPanelContent ?: return
        val params = settingsPanelParams ?: return
        val desired = measurePanelContent(content)
        val screenHeight = resources.displayMetrics.heightPixels
        val bubbleHeight = floatingRoot?.height?.takeIf { it > 0 } ?: dp(58)
        val bubbleBottom = floatingControlTop + bubbleHeight + dp(8)
        val below = (screenHeight - bubbleBottom - dp(12)).coerceAtLeast(dp(120))
        val above = (floatingControlTop - dp(12)).coerceAtLeast(dp(120))
        if (below >= desired || below >= above) {
            params.y = bubbleBottom.coerceAtMost(screenHeight - dp(120))
            params.height = minOf(desired, screenHeight - params.y - dp(8)).coerceAtLeast(dp(120))
        } else {
            params.height = minOf(desired, above).coerceAtLeast(dp(120))
            params.y = (floatingControlTop - params.height - dp(8)).coerceAtLeast(dp(8))
        }
        runCatching { windowManager?.updateViewLayout(panel, params) }
    }

    fun toggleControlPanel() {
        if (settingsPanel != null) removeSettingsPanel() else showControlPanel()
    }

    private fun showModeSelectionPanel() {
        val content = settingsPanelContent ?: return
        content.removeAllViews()
        content.addView(panelText("Pop 控制面板", 18f, true))
        content.addView(panelText("先选择运行模式", 12f, false))
        content.addView(panelButton("识别目标管理（${AutomationStore.loadImageTargets(this).size} 张）") { showImageTargetManager() })
        content.addView(panelButton("单点连续点击" + modeMark(AutomationMode.SINGLE)) {
            showModeSettingsPanel(AutomationMode.SINGLE)
        })
        content.addView(panelButton("固定点位顺序点击" + modeMark(AutomationMode.SEQUENCE)) {
            showModeSettingsPanel(AutomationMode.SEQUENCE)
        })
        content.addView(panelButton("图片区域识别点击" + modeMark(AutomationMode.IMAGE)) {
            showModeSettingsPanel(AutomationMode.IMAGE)
        })
        content.addView(panelButton("流程自动化（IF / 循环）" + modeMark(AutomationMode.FLOW)) {
            showModeSettingsPanel(AutomationMode.FLOW)
        })
        content.addView(panelButton("关闭面板") { removeSettingsPanel() })
        resizeSettingsPanel()
    }

    private fun showModeSettingsPanel(mode: AutomationMode) {
        if (mode == AutomationMode.FLOW) {
            AutomationStore.saveMode(this, mode)
            updatePointMarker()
            showFlowEditorPanel()
            return
        }
        AutomationStore.saveMode(this, mode)
        updatePointMarker()
        val content = settingsPanelContent ?: return
        content.removeAllViews()
        singlePointCoordinatesLabel = null
        val title = when (mode) {
            AutomationMode.SINGLE -> "单点连续点击设置"
            AutomationMode.SEQUENCE -> "固定点位顺序点击设置"
            AutomationMode.IMAGE -> "图片识别点击设置"
            AutomationMode.FLOW -> "流程自动化设置"
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(panelBackArrow { showModeSelectionPanel() })
        header.addView(panelText(title, 15f, true))
        content.addView(header)
        val activeTaskLabel = AutomationStore.activeTaskName(this).ifBlank { "未命名 / 临时任务" }
        content.addView(panelText("当前任务：$activeTaskLabel", 12f, true))

        when (mode) {
            AutomationMode.SINGLE -> {
                val point = ensureDefaultSinglePoint()
                val coordinateLabel = panelText(
                    "默认位置为屏幕中心；当前坐标：" + point.first.toInt() + ", " + point.second.toInt(),
                    11f, false
                )
                singlePointCoordinatesLabel = coordinateLabel
                content.addView(coordinateLabel)
                content.addView(panelButton("重新选取单点位置") { beginPointSelection() })
                val markerText = if (AutomationStore.showPointMarker(this)) {
                    "位置提示：显示中（点击关闭）"
                } else {
                    "位置提示：已关闭（点击显示）"
                }
                content.addView(panelButton(markerText) {
                    val show = !AutomationStore.showPointMarker(this)
                    AutomationStore.saveShowPointMarker(this, show)
                    updatePointMarker()
                    showModeSettingsPanel(AutomationMode.SINGLE)
                })
            }
            AutomationMode.SEQUENCE -> {
                val count = AutomationStore.loadSteps(this).size
                content.addView(panelText("已保存 " + count + " 个固定点位 / 动作", 11f, false))
                content.addView(panelButton("录制或重新录制固定点位") { beginRecording() })
            }
            AutomationMode.IMAGE -> {
                if (Build.VERSION.SDK_INT < 30) {
                    content.addView(panelText("图片识别需要 Android 11 或更高版本。", 11f, false))
                } else {
                    val activeTaskTargets = AutomationStore.loadImageTargetsForActiveTask(this)
                    val galleryTargets = AutomationStore.loadImageTargets(this)
                    val assignedIds = activeTaskTargets?.map { it.id }?.toSet().orEmpty()
                    content.addView(panelButton("识别目标管理（${galleryTargets.size} 张）") { showImageTargetManager() })
                    if (activeTaskTargets == null) {
                        content.addView(panelText("请先新建或载入识别任务，再选择要使用的识别目标。", 10f, false))
                    } else {
                        content.addView(panelText("当前任务已关联 ${assignedIds.size} 张图片。通过选择器按分组或标签筛选并勾选目标。", 10f, false))
                        content.addView(panelButton("选择识别目标（${assignedIds.size} 张已选）") {
                            showImageTargetPicker("为当前识别任务选择目标", galleryTargets, assignedIds) { chosen ->
                                val chosenSet = chosen.toSet()
                                var ok = true
                                (assignedIds - chosenSet).forEach { if (!AutomationStore.removeImageTargetFromActiveTask(this, it)) ok = false }
                                (chosenSet - assignedIds).forEach { id ->
                                    val target = galleryTargets.firstOrNull { it.id == id } ?: return@forEach
                                    if (!AutomationStore.addImageTargetToActiveTask(this, target)) ok = false
                                }
                                Toast.makeText(this, if (ok) "识别目标已保存" else "部分识别目标关联保存失败", Toast.LENGTH_SHORT).show()
                                showModeSettingsPanel(AutomationMode.IMAGE)
                            }
                        })
                        content.addView(panelText("已关联目标：${activeTaskTargets.size} 张（目标详情不在主面板逐项展开）", 10f, false))
                        content.addView(panelButton("设置某个识别目标的点击位置") {
                            val names = activeTaskTargets.map { it.name }.toTypedArray()
                            AlertDialog.Builder(this).setTitle("选择要设置点击位置的目标").setItems(names) { _, which ->
                                val target = activeTaskTargets.getOrNull(which) ?: return@setItems
                                showImageClickPositionEditor(target, target.clickOffsetX, target.clickOffsetY) { ox, oy ->
                                    if (AutomationStore.saveActiveTaskImageTargetClickOffset(this, target.id, ox, oy)) {
                                        Toast.makeText(this, "点击位置已保存", Toast.LENGTH_SHORT).show()
                                        showModeSettingsPanel(AutomationMode.IMAGE)
                                    } else Toast.makeText(this, "点击位置保存失败", Toast.LENGTH_SHORT).show()
                                }
                            }.create().also { showOverlayDialog(it) }
                        })
                    }
                    val swipeEnabled = AutomationStore.imageNoMatchUpSwipeEnabled(this)
                    content.addView(panelButton(
                        if (swipeEnabled) "未找到任何目标时上滑：开启 ✓" else "未找到任何目标时上滑：关闭"
                    ) {
                        AutomationStore.saveImageNoMatchUpSwipeEnabled(this, !swipeEnabled)
                        showModeSettingsPanel(AutomationMode.IMAGE)
                    })
                    content.addView(panelText(
                        "开启后，每轮截图都找不到任何一个目标时，会从屏幕中下部向上滑动一次，再重新识别。",
                        10f, false
                    ))
                }
            }
            AutomationMode.FLOW -> Unit
        }

        content.addView(panelText("基础点击间隔（毫秒，最小 60）", 11f, false))
        val intervalInput = panelInput(AutomationStore.intervalMs(this, mode).toString())
        content.addView(intervalInput)
        content.addView(panelText("随机额外延迟上限（毫秒，0 = 关闭）", 11f, false))
        val jitterInput = panelInput(AutomationStore.randomDelayMs(this, mode).toString())
        content.addView(jitterInput)
        content.addView(panelText("执行次数（0 = 无限；顺序模式按完整动作序列计次）", 11f, false))
        val countInput = panelInput(AutomationStore.repeatCount(this, mode).toString())
        content.addView(countInput)
        content.addView(panelText(
            "保存后立即应用到后续动作。随机延迟只改变等待时间，不代表或保证绕过平台检测。",
            10f, false
        ))
        content.addView(panelText("已保存任务（包含模式设置、点位、动作序列和识别目标点击偏移）", 10f, false))
        if (mode == AutomationMode.IMAGE) {
            content.addView(panelButton("＋ 新增空白识别任务") {
                val input = panelInput("").apply {
                    hint = "输入新识别任务名称"
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                }
                val dialog = AlertDialog.Builder(this)
                    .setTitle("新建空白识别任务")
                    .setMessage("将创建一个不包含任何识别图片的独立任务。之后可在图片识别区域添加目标。")
                    .setView(input)
                    .setPositiveButton("创建", null)
                    .setNegativeButton("取消", null)
                    .create()
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val name = input.text.toString().trim()
                        if (name.isBlank()) {
                            input.error = "请输入任务名称"
                            return@setOnClickListener
                        }
                        val blank = RunTaskProfile(
                            name, AutomationMode.IMAGE,
                            AutomationStore.intervalMs(this, AutomationMode.IMAGE),
                            AutomationStore.randomDelayMs(this, AutomationMode.IMAGE),
                            AutomationStore.repeatCount(this, AutomationMode.IMAGE),
                            AutomationStore.imageNoMatchUpSwipeEnabled(this),
                            imageTargets = emptyList()
                        )
                        if (AutomationStore.saveTaskProfile(this, blank)) {
                            dialog.dismiss()
                            showModeSettingsPanel(AutomationMode.IMAGE)
                            Toast.makeText(this, "已创建空白识别任务：$name", Toast.LENGTH_LONG).show()
                        } else {
                            input.error = "创建失败，请重试"
                        }
                    }
                }
                showOverlayDialog(dialog)
            })
        }
        val taskNameInput = panelInput("").apply {
            hint = "输入任务名称"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        content.addView(taskNameInput)
        content.addView(panelButton("保存当前任务") {
            val taskName = taskNameInput.text.toString().trim()
            if (taskName.isBlank()) {
                Toast.makeText(this, "请先输入任务名称", Toast.LENGTH_SHORT).show()
            } else if (savePanelSettings(mode, intervalInput, jitterInput, countInput)) {
                val saved = AutomationStore.saveTaskProfile(
                    this,
                    RunTaskProfile(
                        taskName, mode, intervalMs, randomDelayMs, repeatLimit,
                        AutomationStore.imageNoMatchUpSwipeEnabled(this),
                        AutomationStore.singlePoint(this).first,
                        AutomationStore.singlePoint(this).second,
                        AutomationStore.loadSteps(this),
                        AutomationStore.loadImageTargetsForActiveTask(this) ?: emptyList()
                    )
                )
                Toast.makeText(this, if (saved) "任务已保存" else "任务保存失败", Toast.LENGTH_SHORT).show()
                showModeSettingsPanel(mode)
            }
        })
        AutomationStore.taskProfiles(this).forEach { profile ->
            val taskRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            taskRow.addView(panelButton((if (AutomationStore.activeTaskName(this).equals(profile.name, true)) "✓ 当前：" else "载入：") + profile.name + "（" + modeLabel(profile.mode) + "）") {
                if (running) {
                    Toast.makeText(this, "请先停止当前任务再切换", Toast.LENGTH_SHORT).show()
                } else if (AutomationStore.applyTaskProfile(this, profile)) {
                    showModeSettingsPanel(profile.mode)
                    Toast.makeText(this, "✓ 当前任务：" + profile.name, Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "任务切换失败", Toast.LENGTH_SHORT).show()
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            taskRow.addView(panelButton("删除") {
                if (running) Toast.makeText(this, "请先停止当前任务再删除", Toast.LENGTH_SHORT).show()
                else confirmDestructiveAction("删除任务", "确定永久删除任务“${profile.name}”吗？此操作无法撤销。") {
                    if (AutomationStore.deleteTaskProfile(this, profile.name)) {
                        Toast.makeText(this, "已删除任务：" + profile.name, Toast.LENGTH_SHORT).show()
                        showModeSettingsPanel(mode)
                    } else Toast.makeText(this, "删除失败", Toast.LENGTH_SHORT).show()
                }
            })
            content.addView(taskRow)
        }

        content.addView(panelButton(if (running) "■ 停止任务" else "▶ 保存并开始") {
            if (savePanelSettings(mode, intervalInput, jitterInput, countInput)) {
                if (running) stopAutomation() else startAutomation()
                removeSettingsPanel()
            }
        })
        content.addView(panelButton("关闭面板") { removeSettingsPanel() })
        resizeSettingsPanel()
    }

    private fun showFlowEditorPanel() {
        flowEditorNodes.clear()
        flowEditorNodes.addAll(FlowStore.loadCurrent(this))
        FlowStore.saveCurrent(this, flowEditorNodes)
        renderFlowEditor()
    }

    private fun renderFlowEditor() {
        val content = settingsPanelContent ?: return
        content.removeAllViews()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(panelBackArrow { persistFlowNodes(); showModeSelectionPanel() })
        header.addView(panelText("流程自动化", 17f, true))
        content.addView(header)
        content.addView(panelText("当前流程任务：" + FlowStore.activeProfileName(this).ifBlank { "未命名 / 临时流程" }, 12f, true))
        content.addView(panelText("按顺序添加动作；IF 的跳转目标填写步骤编号，0 表示紧接下一步。循环开始与循环结束需成对放置。", 10f, false))
        content.addView(panelText("循环结束可选设置图像条件：识别到任一指定图像时退出循环；未识别到则继续下一轮。图片识别步骤可同时选择多个目标。", 10f, false))
        content.addView(panelText("流程步骤（" + flowEditorNodes.size + "）", 13f, true))
        flowEditorNodes.forEachIndexed { index, node ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(5), dp(8), dp(5))
                background = rounded(Color.WHITE, 8)
            }
            val targetName = AutomationStore.loadAvailableImageTargets(this).firstOrNull { it.id == node.targetId }?.name ?: node.targetId
            card.addView(panelText(
                (if (node.enabled) "" else "【已禁用】") +
                    node.label(index, targetName) + node.note.takeIf { it.isNotBlank() }?.let { "  ·  $it" }.orEmpty(),
                12f, true
            ))
            val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            controls.addView(panelButton(if (node.enabled) "禁用" else "启用") {
                if (index in flowEditorNodes.indices) {
                    flowEditorNodes[index] = flowEditorNodes[index].copy(enabled = !flowEditorNodes[index].enabled)
                    if (persistFlowNodes()) renderFlowEditor()
                    else Toast.makeText(this, "步骤状态保存失败", Toast.LENGTH_SHORT).show()
                }
            }, LinearLayout.LayoutParams(0, -2, 0.9f))
            controls.addView(panelButton("设置") {
                card.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).withEndAction {
                    card.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                    editFlowNode(index)
                }.start()
            }, LinearLayout.LayoutParams(0, -2, 1f))
            controls.addView(panelButton("↑") {
                moveFlowNodeAnimated(index, -1, card)
            }, LinearLayout.LayoutParams(0, -2, 0.55f))
            controls.addView(panelButton("↓") {
                moveFlowNodeAnimated(index, 1, card)
            }, LinearLayout.LayoutParams(0, -2, 0.55f))
            controls.addView(panelButton("删除") {
                confirmDestructiveAction("删除流程步骤", "确定删除第 ${index + 1} 步吗？") {
                    if (index in flowEditorNodes.indices) {
                        flowEditorNodes.removeAt(index)
                        persistFlowNodes()
                        renderFlowEditor()
                    }
                }
            }, LinearLayout.LayoutParams(0, -2, 0.8f))
            card.addView(controls)
            content.addView(card)
        }
        content.addView(panelButton("＋ 添加流程步骤") { chooseFlowAction() })
        content.addView(panelButton("＋ 新增任务") { confirmCreateNewFlowTask() })
        val nameInput = panelInput("")
        nameInput.hint = "输入流程任务名称"
        nameInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        content.addView(nameInput)
        content.addView(panelButton("保存为命名任务") {
            val name = nameInput.text.toString().trim()
            if (name.isBlank()) Toast.makeText(this, "请先输入流程名称", Toast.LENGTH_SHORT).show()
            else if (FlowStore.saveCurrent(this, flowEditorNodes) && FlowStore.saveProfile(this, name, flowEditorNodes, AutomationStore.loadAvailableImageTargets(this))) {
                FlowStore.setActiveProfileName(this, name)
                Toast.makeText(this, "流程任务已保存：" + name, Toast.LENGTH_SHORT).show()
                renderFlowEditor()
            } else Toast.makeText(this, "流程保存失败，请检查步骤", Toast.LENGTH_SHORT).show()
        })
        content.addView(panelText("已保存的流程任务", 12f, true))
        FlowStore.profiles(this).forEach { (name, nodes) ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(panelButton((if (FlowStore.activeProfileName(this).equals(name, true)) "✓ 当前：" else "载入：") + name + "（" + nodes.size + "步）") {
                // Save the task being left before replacing the editor contents.
                // This keeps all accepted edits in task 1 when switching to task 2.
                if (!persistFlowNodes()) {
                    Toast.makeText(this, "当前流程自动保存失败，未切换任务", Toast.LENGTH_LONG).show()
                    return@panelButton
                }
                if (!FlowStore.applyProfile(this, name)) {
                    Toast.makeText(this, "目标流程载入失败，当前任务未切换", Toast.LENGTH_LONG).show()
                    return@panelButton
                }
                flowEditorNodes.clear()
                flowEditorNodes.addAll(FlowStore.loadCurrent(this))
                renderFlowEditor()
                Toast.makeText(this, "已载入流程：" + name, Toast.LENGTH_SHORT).show()
            }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(panelButton("删除") {
                confirmDestructiveAction("删除流程任务", "确定永久删除流程任务“$name”吗？此操作无法撤销。") {
                    if (FlowStore.deleteProfile(this, name)) {
                        Toast.makeText(this, "已删除：" + name, Toast.LENGTH_SHORT).show()
                        renderFlowEditor()
                    }
                }
            })
            content.addView(row)
        }
        content.addView(panelButton(if (running) "■ 停止流程" else "▶ 保存并运行流程") {
            if (running) {
                stopAutomation()
                Toast.makeText(this, "流程已停止", Toast.LENGTH_SHORT).show()
            } else if (flowEditorNodes.isNotEmpty() && persistFlowNodes()) {
                AutomationStore.saveMode(this, AutomationMode.FLOW)
                startAutomation()
                if (running) removeSettingsPanel()
            } else Toast.makeText(this, "请先添加流程步骤", Toast.LENGTH_SHORT).show()
        })
        content.addView(panelButton("关闭面板") { persistFlowNodes(); removeSettingsPanel() })
        resizeSettingsPanel()
    }


    private fun moveFlowNodeAnimated(index: Int, direction: Int, card: View) {
        val destination = index + direction
        if (index !in flowEditorNodes.indices || destination !in flowEditorNodes.indices) return
        card.animate().cancel()
        card.animate()
            .translationY((direction * dp(52)).toFloat())
            .alpha(0.35f)
            .setDuration(190L)
            .withEndAction {
                val item = flowEditorNodes.removeAt(index)
                flowEditorNodes.add(destination, item)
                persistFlowNodes()
                renderFlowEditor()
            }
            .start()
    }

    private fun confirmCreateNewFlowTask() {
        if (flowEditorNodes.isEmpty()) {
            FlowStore.saveCurrent(this, emptyList())
            FlowStore.setActiveProfileName(this, "")
            renderFlowEditor()
            return
        }
        val activeName = FlowStore.activeProfileName(this)
        val title = if (activeName.isBlank()) "当前流程尚未命名保存" else "当前任务可能有未保存的修改"
        val message = if (activeName.isBlank()) {
            "是否先保存当前流程，再新增任务？"
        } else {
            "是否先将当前修改保存到“$activeName”，再新增任务？"
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("保存后新增") { _, _ ->
                val input = panelInput(activeName).apply {
                    hint = "输入流程任务名称"
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                }
                val nameBox = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(20), dp(8), dp(20), dp(4))
                    addView(panelText("任务名称", 12f, false))
                    addView(input)
                }
                val saveDialog = AlertDialog.Builder(this)
                    .setTitle("保存当前流程")
                    .setView(nameBox)
                    .setNegativeButton("取消", null)
                    .setPositiveButton("保存并新增") { _, _ ->
                        val name = input.text.toString().trim()
                        if (name.isBlank()) {
                            Toast.makeText(this, "任务名称不能为空", Toast.LENGTH_SHORT).show()
                        } else if (FlowStore.saveCurrent(this, flowEditorNodes) &&
                            FlowStore.saveProfile(this, name, flowEditorNodes, AutomationStore.loadAvailableImageTargets(this))) {
                            flowEditorNodes.clear()
                            FlowStore.saveCurrent(this, emptyList())
                            FlowStore.setActiveProfileName(this, "")
                            renderFlowEditor()
                            Toast.makeText(this, "已保存“$name”，并创建新任务", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this, "保存失败，请重试", Toast.LENGTH_SHORT).show()
                        }
                    }.create()
                showOverlayDialog(saveDialog)
            }
            .setNegativeButton("不保存，直接新增") { _, _ ->
                flowEditorNodes.clear()
                FlowStore.saveCurrent(this, emptyList())
                FlowStore.setActiveProfileName(this, "")
                renderFlowEditor()
                Toast.makeText(this, "已创建新任务", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("取消", null)
            .create()
        showOverlayDialog(dialog)
    }

    private fun persistFlowNodes(): Boolean {
        val targets = AutomationStore.loadAvailableImageTargets(this)
        if (!FlowStore.saveCurrent(this, flowEditorNodes, targets)) return false

        // A named task is the durable working copy: every accepted editor change
        // updates both the current draft and its active named profile immediately.
        val activeName = FlowStore.activeProfileName(this)
        if (activeName.isNotBlank()) {
            if (!FlowStore.saveProfile(this, activeName, flowEditorNodes, targets)) return false
        }
        return true
    }

    private fun panelBackArrow(action: () -> Unit) = TextView(this).apply {
        text = "‹"
        textSize = 28f
        gravity = Gravity.CENTER
        setTextColor(Color.rgb(43, 53, 74))
        setPadding(dp(2), 0, dp(12), 0)
        setOnClickListener { action() }
        contentDescription = "返回"
    }

    private fun chooseFlowAction() {
        val labels = arrayOf("固定位置点击", "滑动", "等待", "图片识别后点击", "循环开始", "循环结束", "结束流程")
        val dialog = AlertDialog.Builder(this).setTitle("添加流程步骤").setItems(labels) { _, which ->
            val action = when (which) {
                0 -> FlowAction.CLICK
                1 -> FlowAction.SWIPE
                2 -> FlowAction.WAIT
                3 -> FlowAction.IMAGE_CLICK
                4 -> FlowAction.LOOP_START
                5 -> FlowAction.LOOP_END
                else -> FlowAction.END
            }
            val node = when (action) {
                FlowAction.CLICK -> {
                    val (w, h) = realScreenSize()
                    FlowNode(action = action, x = w / 2f, y = h / 2f, repeatCount = 1)
                }
                FlowAction.SWIPE -> {
                    val (w, h) = realScreenSize()
                    FlowNode(action = action, x = w / 2f, y = h * 0.72f, x2 = w / 2f, y2 = h * 0.32f)
                }
                FlowAction.WAIT -> FlowNode(action = action, durationMs = 1000L)
                FlowAction.IMAGE_CLICK, FlowAction.IMAGE_IF -> FlowNode(
                    action = action,
                    targetId = AutomationStore.loadAvailableImageTargets(this).firstOrNull()?.id ?: ""
                )
                FlowAction.LOOP_START -> FlowNode(action = action, loopId = UUID.randomUUID().toString())
                FlowAction.LOOP_END -> {
                    val open = flowEditorNodes.lastOrNull { start ->
                        start.action == FlowAction.LOOP_START &&
                            flowEditorNodes.none { n -> n.action == FlowAction.LOOP_END && n.loopId == start.loopId }
                    }
                    if (open == null) {
                        Toast.makeText(this, "请先添加循环开始", Toast.LENGTH_SHORT).show()
                        return@setItems
                    }
                    FlowNode(action = action, loopId = open.loopId)
                }
                else -> FlowNode(action = action)
            }
            editFlowNode(-1, node)
        }.create()
        showOverlayDialog(dialog)
    }

    private fun editFlowNode(index: Int, draft: FlowNode? = null) {
        val old = draft ?: flowEditorNodes.getOrNull(index) ?: return
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(4)) }
        fun field(label: String, value: String, signed: Boolean = false): EditText {
            form.addView(panelText(label, 11f, false))
            val input = panelInput(value)
            if (signed) input.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or InputType.TYPE_NUMBER_FLAG_DECIMAL
            form.addView(input)
            return input
        }
        var x: EditText? = null; var y: EditText? = null; var x2: EditText? = null; var y2: EditText? = null
        var duration: EditText? = null; var repeats: EditText? = null; var threshold: EditText? = null
        var stepDelay: EditText? = null
        var preClickDelay: EditText? = null
        var noteInput: EditText? = null
        var offsetX: EditText? = null; var offsetY: EditText? = null; var trueStep: EditText? = null; var falseStep: EditText? = null
        var selectedOffsetX = old.offsetX
        var selectedOffsetY = old.offsetY
        val selectedTargetOffsets = old.targetOffsets.toMutableMap()
        var refreshPerTargetOffsets: () -> Unit = {}
        var selectedClickX = old.x
        var selectedClickY = old.y
        var selectedTargetIds = old.targetIds.ifEmpty { listOf(old.targetId).filter(String::isNotBlank) }.toMutableList()
        var noMatchUpSwipe = old.noMatchUpSwipe
        var waitForClickCompletion = old.waitForClickCompletion
        var editDialog: AlertDialog? = null
        stepDelay = field("本步骤完成后的延迟（毫秒，0 = 不延迟）", old.delayMs.toString())
        form.addView(panelText("步骤备注（说明此步骤的用途，显示在步骤名称旁）", 11f, false))
        noteInput = panelInput(old.note).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine(false)
            minLines = 2
        }
        form.addView(noteInput)
        when (old.action) {
            FlowAction.CLICK -> {
                form.addView(panelText("当前点击位置：${old.x.toInt()}, ${old.y.toInt()}", 11f, false))
                form.addView(panelButton("显示悬浮定位按钮，拖动到点击位置") {
                    editDialog?.dismiss()
                    beginFlowClickPointSelection(index, old.copy(
                        note = noteInput?.text?.toString()?.trim().orEmpty(),
                        delayMs = stepDelay?.text?.toString()?.toLongOrNull()?.coerceIn(0L, 600_000L) ?: old.delayMs
                    ))
                })
                repeats = field("连续点击次数", old.repeatCount.toString())
                duration = field("单次按压时长（毫秒）", old.durationMs.toString())
            }
            FlowAction.SWIPE -> {
                x = field("起点 X", old.x.toInt().toString(), true); y = field("起点 Y", old.y.toInt().toString(), true)
                x2 = field("终点 X", old.x2.toInt().toString(), true); y2 = field("终点 Y", old.y2.toInt().toString(), true)
                duration = field("滑动时长（毫秒）", old.durationMs.toString())
            }
            FlowAction.WAIT -> duration = field("等待时长（毫秒）", old.durationMs.toString())
            FlowAction.IMAGE_CLICK, FlowAction.IMAGE_IF, FlowAction.LOOP_END -> {
                val targets = AutomationStore.loadAvailableImageTargets(this)
                val targetSummary = panelText("", 11f, false)
                val targetPreviews = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                fun refreshTargetSummary() {
                    val selectedTargets = targets.filter { it.id in selectedTargetIds }
                    targetSummary.text = if (selectedTargets.isEmpty()) "未选择识别图片" else "已选 " + selectedTargets.size + " 张图片"
                    targetPreviews.removeAllViews()
                    selectedTargets.forEach { target ->
                        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                        val image = ImageView(this).apply {
                            layoutParams = LinearLayout.LayoutParams(dp(58), dp(58)).apply { marginEnd = dp(8) }
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            AutomationStore.loadImageTarget(this@AutoClickService, target)?.let { setImageBitmap(it) }
                            setOnClickListener { showImageTargetPreview(target) }
                        }
                        row.addView(image)
                        row.addView(panelText(target.name + "（点击图片看大图）", 11f, false))
                        targetPreviews.addView(row)
                    }
                }
                form.addView(panelText(if (old.action == FlowAction.LOOP_END) "循环退出条件（可不选）" else "选择识别图片（可多选）", 11f, false))
                refreshTargetSummary()
                form.addView(targetSummary)
                form.addView(targetPreviews)
                form.addView(panelButton("选择识别图片（多选，可按分组/标签筛选）") {
                    showImageTargetPicker("选择识别目标", targets, selectedTargetIds.toSet()) { chosen ->
                        selectedTargetIds.clear()
                        selectedTargetIds.addAll(chosen)
                        refreshTargetSummary()
                        refreshPerTargetOffsets()
                    }
                })
                form.addView(panelButton("＋ 新增识别图片（截图框选）") {
                    editDialog?.dismiss()
                    captureAndSelectTemplate(AutomationMode.FLOW) { saved ->
                        if (saved != null) editFlowNode(index, old.copy(
                            targetId = saved.id,
                            targetIds = (old.targetIds + saved.id).distinct()
                        ))
                    }
                })
                threshold = field("识别阈值（0.50～0.99，越高越严格）", old.threshold.toString())
                if (old.action == FlowAction.IMAGE_CLICK) {
                    preClickDelay = field("识别到图片后、点击前的延时（毫秒，0 = 立即点击）", old.preClickDelayMs.toString())
                    selectedOffsetX = old.offsetX
                    selectedOffsetY = old.offsetY
                    form.addView(panelText("每张识别图片可单独设置点击位置；未单独设置的图片沿用旧版通用偏移。", 11f, false))
                    val perTargetOffsets = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    fun renderPerTargetOffsets() {
                        perTargetOffsets.removeAllViews()
                        selectedTargetIds.toList().forEach { targetKey ->
                            val target = targets.firstOrNull { it.id == targetKey } ?: return@forEach
                            val offset = selectedTargetOffsets[targetKey] ?: (old.offsetX to old.offsetY)
                            val row = LinearLayout(this).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(6), dp(6), dp(6), dp(6))
                                background = rounded(Color.rgb(42, 52, 70), 8)
                            }
                            row.addView(panelText(target.name + "：X ${offset.first}, Y ${offset.second} px", 11f, true))
                            row.addView(panelButton("为这张图片单独选择点击位置") {
                                showImageClickPositionEditor(target, offset.first, offset.second) { ox, oy ->
                                    selectedTargetOffsets[targetKey] = ox to oy
                                    renderPerTargetOffsets()
                                    Toast.makeText(this, "${target.name} 点击位置已更新", Toast.LENGTH_SHORT).show()
                                }
                            })
                            perTargetOffsets.addView(row)
                        }
                    }
                    refreshPerTargetOffsets = { renderPerTargetOffsets() }
                    renderPerTargetOffsets()
                    form.addView(perTargetOffsets)
                    lateinit var waitButton: Button
                    waitButton = panelButton(if (waitForClickCompletion) "等待图像出现并点击后再执行下一步：开启 ✓" else "等待图像出现并点击后再执行下一步：关闭") {
                        waitForClickCompletion = !waitForClickCompletion
                        waitButton.text = if (waitForClickCompletion) "等待图像出现并点击后再执行下一步：开启 ✓" else "等待图像出现并点击后再执行下一步：关闭"
                    }
                    form.addView(waitButton)
                } else if (old.action == FlowAction.IMAGE_IF) {
                    trueStep = field("识别到时跳转步骤（0 = 下一步）", old.trueStep.toString())
                    falseStep = field("未识别到时跳转步骤（0 = 下一步）", old.falseStep.toString())
                }
                run {
                    lateinit var swipeButton: Button
                    swipeButton = panelButton(if (noMatchUpSwipe) "未识别到时自动上滑：开启 ✓" else "未识别到时自动上滑：关闭") {
                        noMatchUpSwipe = !noMatchUpSwipe
                        swipeButton.text = if (noMatchUpSwipe) "未识别到时自动上滑：开启 ✓" else "未识别到时自动上滑：关闭"
                    }
                    form.addView(swipeButton)
                }
            }
            FlowAction.LOOP_START -> repeats = field("循环次数（1～10000）", old.repeatCount.toString())
            FlowAction.END -> form.addView(panelText("此步骤无需额外参数。", 12f, false))
        }
        val scroll = ScrollView(this).apply { addView(form) }
        val dialog = AlertDialog.Builder(this).setTitle(old.action.name).setView(scroll).setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                fun fv(input: EditText?, fallback: Float) = input?.text?.toString()?.toFloatOrNull() ?: fallback
                fun iv(input: EditText?, fallback: Int) = input?.text?.toString()?.toIntOrNull() ?: fallback
                fun lv(input: EditText?, fallback: Long) = input?.text?.toString()?.toLongOrNull() ?: fallback
                val targets = AutomationStore.loadImageTargets(this)
                val updated = old.copy(
                    x = if (old.action == FlowAction.CLICK) selectedClickX else fv(x, old.x),
                    y = if (old.action == FlowAction.CLICK) selectedClickY else fv(y, old.y),
                    x2 = fv(x2, old.x2), y2 = fv(y2, old.y2),
                    durationMs = lv(duration, old.durationMs).coerceIn(40L, 600_000L),
                    repeatCount = iv(repeats, old.repeatCount).coerceIn(1, 10_000),
                    threshold = fv(threshold, old.threshold).coerceIn(0.5f, 0.99f),
                    targetId = selectedTargetIds.firstOrNull().orEmpty(),
                    targetIds = selectedTargetIds.distinct(),
                    noMatchUpSwipe = noMatchUpSwipe,
                    waitForClickCompletion = waitForClickCompletion,
                    delayMs = lv(stepDelay, old.delayMs).coerceIn(0L, 600_000L),
                    preClickDelayMs = lv(preClickDelay, old.preClickDelayMs).coerceIn(0L, 600_000L),
                    note = noteInput?.text?.toString()?.trim().orEmpty(),
                    offsetX = selectedOffsetX.coerceIn(-10000, 10000),
                    offsetY = selectedOffsetY.coerceIn(-10000, 10000),
                    targetOffsets = selectedTargetOffsets.filterKeys { it in selectedTargetIds }
                        .mapValues { (_, offset) -> offset.first.coerceIn(-10000, 10000) to offset.second.coerceIn(-10000, 10000) },
                    trueStep = iv(trueStep, old.trueStep).coerceAtLeast(0),
                    falseStep = iv(falseStep, old.falseStep).coerceAtLeast(0)
                )
                if (index < 0) flowEditorNodes.add(updated)
                else if (index < flowEditorNodes.size) flowEditorNodes[index] = updated
                persistFlowNodes()
                renderFlowEditor()
            }.create()
        editDialog = dialog
        showOverlayDialog(dialog)
    }

    // AccessibilityService is not an Activity. Dialogs created from its context must
    // use the same overlay window type as the floating control, otherwise Android/OEM
    // window-token handling can tear down the service and remove every floating view.
    private fun imageTargetAdapter(targets: List<ImageTarget>): ArrayAdapter<ImageTarget> =
        object : ArrayAdapter<ImageTarget>(this, android.R.layout.simple_spinner_item, targets) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                imageTargetChoiceView(getItem(position)!!, parent, false)

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                imageTargetChoiceView(getItem(position)!!, parent, true)
        }

    private fun imageTargetChoiceView(target: ImageTarget, parent: ViewGroup, dropdown: Boolean): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }
        val preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            val size = if (dropdown) dp(52) else dp(40)
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(9) }
            AutomationStore.loadImageTarget(this@AutoClickService, target)?.let { setImageBitmap(it) }
        }
        row.addView(preview)
        row.addView(TextView(this).apply {
            text = target.name
            textSize = 13f
            setTextColor(Color.rgb(43, 53, 74))
        })
        preview.setOnClickListener { showImageTargetPreview(target) }
        return row
    }

    private fun showImageTargetManager() {
        val targets = AutomationStore.loadImageTargets(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8)) }
        root.addView(panelText("集中管理公共识别图库。删除会同步解除任务和流程中的引用。", 11f, false))
        root.addView(panelButton("＋ 新增识别目标（截图框选）") {
            captureAndSelectTemplate(AutomationMode.IMAGE) {
                handler.postDelayed({ showImageTargetManager() }, 350L)
            }
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        targets.forEach { target ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val preview = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginEnd = dp(8) }
                scaleType = ImageView.ScaleType.CENTER_CROP
                AutomationStore.loadImageTarget(this@AutoClickService, target)?.let { setImageBitmap(it) }
                setOnClickListener { showImageTargetPreview(target) }
            }
            row.addView(preview)
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(panelText(target.name, 12f, true))
            info.addView(panelText("分组：${target.groups.joinToString().ifBlank { "未分组" }}", 10f, false))
            info.addView(panelText("标签：${target.tags.joinToString().ifBlank { "无标签" }}", 10f, false))
            row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(panelButton("编辑") { editImageTargetMetadata(target) })
            row.addView(panelButton("删除") {
                confirmDestructiveAction("删除识别目标", "确定永久删除“${target.name}”吗？图片文件将被删除，所有识别任务和流程中的引用也会解除。") {
                    if (AutomationStore.deleteImageTarget(this, target.id)) {
                        Toast.makeText(this, "已删除识别目标", Toast.LENGTH_SHORT).show()
                        showImageTargetManager()
                    } else Toast.makeText(this, "删除失败", Toast.LENGTH_SHORT).show()
                }
            })
            list.addView(row)
        }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(-1, dp(390)))
        val dialog = AlertDialog.Builder(this).setTitle("识别目标管理")
            .setView(root).setPositiveButton("关闭", null).create()
        showOverlayDialog(dialog)
    }

    private fun editImageTargetMetadata(target: ImageTarget) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), dp(4)) }
        fun input(label: String, value: String, hint: String): EditText {
            box.addView(panelText(label, 11f, false))
            return panelInput(value).apply {
                this.hint = hint
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                box.addView(this)
            }
        }
        val name = input("识别目标名称", target.name, "名称")
        val groups = input("分组（多个用逗号分隔）", target.groups.joinToString(","), "例如：登录页,首页")
        val tags = input("标签（多个用逗号分隔）", target.tags.joinToString(","), "例如：按钮,确认,弹窗")
        val dialog = AlertDialog.Builder(this).setTitle("编辑识别目标")
            .setView(box).setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                fun parse(value: String) = value.split(",", "，", "、").map(String::trim).filter(String::isNotBlank).distinct()
                if (AutomationStore.updateImageTargetMetadata(this, target.id, name.text.toString(), parse(groups.text.toString()), parse(tags.text.toString()))) {
                    Toast.makeText(this, "识别目标信息已保存", Toast.LENGTH_SHORT).show()
                    showImageTargetManager()
                } else Toast.makeText(this, "保存失败", Toast.LENGTH_SHORT).show()
            }.create()
        showOverlayDialog(dialog)
    }

    private fun showImageTargetPicker(
        title: String,
        targets: List<ImageTarget>,
        initiallySelected: Set<String>,
        onDone: (List<String>) -> Unit
    ) {
        val selected = initiallySelected.toMutableSet()
        val selectedGroups = mutableSetOf<String>()
        val selectedTags = mutableSetOf<String>()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), dp(6), dp(10), dp(4)) }
        val groupBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tagBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val targetBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var renderTargets: () -> Unit = { }
        fun makeFilters(container: LinearLayout, values: List<String>, chosen: MutableSet<String>) {
            container.removeAllViews()
            if (values.isEmpty()) return
            container.addView(panelText(if (container === groupBox) "按分组筛选" else "按标签筛选（可多选）", 11f, true))
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            values.forEach { value ->
                row.addView(CheckBox(this).apply {
                    text = value
                    textSize = 11f
                    isChecked = value in chosen
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) chosen.add(value) else chosen.remove(value)
                        renderTargets()
                    }
                })
            }
            container.addView(android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(row)
            })
        }
        renderTargets = {
            targetBox.removeAllViews()
            val filtered = targets.filter { target ->
                (selectedGroups.isEmpty() || target.groups.any { it in selectedGroups }) &&
                    (selectedTags.isEmpty() || target.tags.any { it in selectedTags })
            }
            targetBox.addView(panelText("显示 ${filtered.size} / ${targets.size} 张；已选 ${selected.size} 张", 11f, true))
            filtered.forEach { target ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                val image = ImageView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(54), dp(54)).apply { marginEnd = dp(8) }
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    AutomationStore.loadImageTarget(this@AutoClickService, target)?.let { setImageBitmap(it) }
                    setOnClickListener { showImageTargetPreview(target) }
                }
                row.addView(image)
                row.addView(CheckBox(this).apply {
                    text = target.name + "  " + target.tags.joinToString(prefix = "[", postfix = "]")
                    isChecked = target.id in selected
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) selected.add(target.id) else selected.remove(target.id)
                        renderTargets()
                    }
                }, LinearLayout.LayoutParams(-1, -2))
                targetBox.addView(row)
            }
        }
        makeFilters(groupBox, targets.flatMap { it.groups }.distinct().sorted(), selectedGroups)
        makeFilters(tagBox, targets.flatMap { it.tags }.distinct().sorted(), selectedTags)
        root.addView(ScrollView(this).apply {
            addView(LinearLayout(this@AutoClickService).apply {
                orientation = LinearLayout.VERTICAL
                addView(groupBox); addView(tagBox); addView(targetBox)
            })
        }, LinearLayout.LayoutParams(-1, dp(420)))
        renderTargets()
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(root)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存选择") { _, _ -> onDone(selected.toList()) }
            .create()
        showOverlayDialog(dialog)
    }

    private fun showImageTargetPreview(target: ImageTarget) {
        val bitmap = AutomationStore.loadImageTarget(this, target) ?: run {
            Toast.makeText(this, "图片读取失败", Toast.LENGTH_SHORT).show()
            return
        }
        val image = ImageView(this).apply {
            setImageBitmap(bitmap)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val maxWidth = (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(180))
        val maxHeight = (resources.displayMetrics.heightPixels - dp(180)).coerceAtLeast(dp(220))
        val dialog = AlertDialog.Builder(this).setTitle(target.name)
            .setView(ScrollView(this).apply { addView(image, ViewGroup.LayoutParams(maxWidth, maxHeight)) })
            .setPositiveButton("关闭", null).create()
        dialog.setOnDismissListener { bitmap.recycle() }
        showOverlayDialog(dialog)
    }

    private fun confirmDestructiveAction(title: String, message: String, onConfirm: () -> Unit) {
        val dialog = AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setNegativeButton("取消", null).setPositiveButton("确认", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dialog.dismiss()
                onConfirm()
            }
        }
        showOverlayDialog(dialog)
    }

    private fun beginFlowClickPointSelection(index: Int, old: FlowNode) {
        removeCaptureOverlay()
        val root = FrameLayout(this).apply { setBackgroundColor(Color.TRANSPARENT) }
        lateinit var marker: TextView
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = rounded(Color.rgb(29, 39, 60), 10)
        }
        toolbar.addView(panelText("拖动定位按钮到要点击的位置", 12f, true), LinearLayout.LayoutParams(0, -2, 1f))
        toolbar.addView(panelButton("取消") { removeCaptureOverlay(); editFlowNode(index, old) })
        marker = TextView(this).apply {
            text = "✥ 拖动定位"
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = rounded(Color.rgb(30, 130, 230), 24)
            elevation = dp(8).toFloat()
        }
        toolbar.addView(panelButton("确定") {
            val lp = marker.layoutParams as FrameLayout.LayoutParams
            val px = (lp.leftMargin + dp(48)).toFloat()
            val py = (lp.topMargin + dp(25)).toFloat()
            removeCaptureOverlay()
            editFlowNode(index, old.copy(x = px, y = py))
            Toast.makeText(this, "点击位置已设置：${px.toInt()}, ${py.toInt()}", Toast.LENGTH_SHORT).show()
        })
        root.addView(toolbar, FrameLayout.LayoutParams(-1, dp(52), Gravity.TOP))
        val (screenW, screenH) = realScreenSize()
        val markerLp = FrameLayout.LayoutParams(dp(96), dp(50)).apply {
            leftMargin = ((old.x.takeIf { it > 0f } ?: screenW / 2f).toInt() - dp(48)).coerceIn(0, (screenW - dp(96)).coerceAtLeast(0))
            topMargin = ((old.y.takeIf { it > 0f } ?: screenH / 2f).toInt() - dp(25)).coerceIn(dp(58), (screenH - dp(50)).coerceAtLeast(dp(58)))
        }
        marker.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> true
                MotionEvent.ACTION_MOVE -> {
                    val lp = view.layoutParams as FrameLayout.LayoutParams
                    lp.leftMargin = (event.rawX.toInt() - dp(48)).coerceIn(0, (screenW - dp(96)).coerceAtLeast(0))
                    lp.topMargin = (event.rawY.toInt() - dp(25)).coerceIn(dp(58), (screenH - dp(50)).coerceAtLeast(dp(58)))
                    view.layoutParams = lp
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                else -> true
            }
        }
        root.addView(marker, markerLp)
        captureOverlay = root
        runCatching { windowManager?.addView(root, fullScreenOverlayParams()) }
            .onFailure {
                captureOverlay = null
                Toast.makeText(this, "无法启动悬浮定位", Toast.LENGTH_SHORT).show()
                editFlowNode(index, old)
            }
    }

    private fun showImageClickPositionEditor(
        target: ImageTarget,
        initialX: Int,
        initialY: Int,
        onSave: (Int, Int) -> Unit
    ) {
        val bitmap = AutomationStore.loadImageTarget(this, target) ?: run {
            Toast.makeText(this, "识别图片读取失败", Toast.LENGTH_SHORT).show()
            return
        }
        var offsetX = initialX
        var offsetY = initialY
        var step = 10
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(4)) }
        val preview = ImageClickPositionView(this, bitmap, offsetX, offsetY) { x, y -> offsetX = x; offsetY = y }
        val previewHeight = (resources.displayMetrics.heightPixels * 0.34f).toInt().coerceIn(dp(180), dp(320))
        root.addView(preview, LinearLayout.LayoutParams(-1, previewHeight))
        val offsetLabel = panelText("", 12f, true)
        fun refresh() { offsetLabel.text = "相对图片中心：X ${offsetX}px，Y ${offsetY}px"; preview.setOffset(offsetX, offsetY) }
        refresh()
        root.addView(offsetLabel)
        root.addView(panelText("图片内：点击放大图片直接选点。图片外：使用方向按钮微调，不必输入坐标。", 10f, false))
        val stepRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        stepRow.addView(panelText("微调步长", 11f, false), LinearLayout.LayoutParams(0, -2, 1f))
        lateinit var stepButton: Button
        stepButton = panelButton("步长：10px") {
            step = when (step) { 1 -> 10; 10 -> 50; 50 -> 100; else -> 1 }
            stepButton.text = "步长：${step}px"
        }
        stepRow.addView(stepButton)
        root.addView(stepRow)
        fun adjust(dx: Int, dy: Int) {
            offsetX = (offsetX + dx * step).coerceIn(-10000, 10000)
            offsetY = (offsetY + dy * step).coerceIn(-10000, 10000)
            refresh()
        }
        val arrows = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        arrows.addView(panelButton("←") { adjust(-1, 0) })
        arrows.addView(panelButton("↑") { adjust(0, -1) })
        arrows.addView(panelButton("↓") { adjust(0, 1) })
        arrows.addView(panelButton("→") { adjust(1, 0) })
        root.addView(arrows)
        val dialog = AlertDialog.Builder(this).setTitle("设置“${target.name}”的点击位置")
            .setView(ScrollView(this).apply { addView(root) })
            .setNegativeButton("取消", null).setPositiveButton("保存", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dialog.dismiss()
                onSave(offsetX, offsetY)
            }
        }
        dialog.setOnDismissListener { bitmap.recycle() }
        showOverlayDialog(dialog)
    }

    private fun showOverlayDialog(dialog: AlertDialog) {
        dialog.window?.setType(overlayType())
        dialog.show()
    }

    private fun reopenSettingsForMode(mode: AutomationMode) {
        if (settingsPanel == null) showControlPanel()
        showModeSettingsPanel(mode)
    }

    private fun modeLabel(mode: AutomationMode): String = when (mode) {
        AutomationMode.SINGLE -> "单点"
        AutomationMode.SEQUENCE -> "顺序"
        AutomationMode.IMAGE -> "识别"
        AutomationMode.FLOW -> "流程"
    }

    private fun modeMark(mode: AutomationMode): String =
        if (AutomationStore.mode(this) == mode) "  ✓" else ""

    private fun savePanelSettings(
        mode: AutomationMode,
        intervalInput: EditText,
        jitterInput: EditText,
        countInput: EditText
    ): Boolean {
        val interval = intervalInput.text.toString().toLongOrNull()
        val jitter = jitterInput.text.toString().toLongOrNull()
        val count = countInput.text.toString().toIntOrNull()
        if (interval == null || interval < 60L || jitter == null || jitter < 0L ||
            count == null || count < 0) {
            Toast.makeText(this, "间隔至少 60 毫秒；随机延迟和次数不能为负数", Toast.LENGTH_LONG).show()
            return false
        }
        if (!AutomationStore.saveClickSettings(this, mode, interval, jitter, count)) {
            Toast.makeText(this, "设置保存失败，请重试", Toast.LENGTH_LONG).show()
            return false
        }
        intervalMs = interval.coerceIn(60L, 60_000L)
        randomDelayMs = jitter.coerceIn(0L, 30_000L)
        repeatLimit = count
        Toast.makeText(this, "间隔、随机延迟和执行次数已保存", Toast.LENGTH_SHORT).show()
        return true
    }

    private fun ensureDefaultSinglePoint(): Pair<Float, Float> {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        val width = if (metrics.widthPixels > 0) metrics.widthPixels else resources.displayMetrics.widthPixels
        val height = if (metrics.heightPixels > 0) metrics.heightPixels else resources.displayMetrics.heightPixels
        return AutomationStore.ensureSinglePoint(this, width / 2f, height / 2f)
    }

    private fun updatePointMarker() {
        if (!Settings.canDrawOverlays(this) || AutomationStore.mode(this) != AutomationMode.SINGLE || !AutomationStore.showPointMarker(this)) {
            removePointMarker()
            return
        }
        val point = ensureDefaultSinglePoint()
        val marker = pointMarkerView
        if (marker == null) {
            val view = TextView(this).apply {
                text = "▼ 点击位置"
                textSize = 11f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = rounded(Color.rgb(38, 105, 190), 14)
                elevation = dp(4).toFloat()
                isClickable = true
                isFocusable = false
                contentDescription = "拖动以调整单点点击位置"
                setOnClickListener {
                    Toast.makeText(
                        this@AutoClickService,
                        "拖动此位置标记即可调整单点点击位置",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (point.first - dp(42)).toInt().coerceAtLeast(0)
                y = (point.second - dp(46)).toInt().coerceAtLeast(0)
            }
            pointMarkerView = view
            pointMarkerParams = params
            configurePointMarkerDrag(view, params)
            runCatching { windowManager?.addView(view, params) }
                .onFailure {
                    pointMarkerView = null
                    pointMarkerParams = null
                }
        } else {
            val params = pointMarkerParams ?: return
            params.x = (point.first - dp(42)).toInt().coerceAtLeast(0)
            params.y = (point.second - dp(46)).toInt().coerceAtLeast(0)
            runCatching { windowManager?.updateViewLayout(marker, params) }
            marker.visibility = View.VISIBLE
        }
    }

    private fun configurePointMarkerDrag(
        marker: TextView,
        params: WindowManager.LayoutParams
    ) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        marker.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) + abs(dy) > dp(3)) moved = true
                    if (moved) {
                        val (screenWidth, screenHeight) = realScreenSize()
                        params.x = (startX + dx).coerceIn(0, (screenWidth - dp(84)).coerceAtLeast(0))
                        params.y = (startY + dy).coerceIn(0, (screenHeight - dp(28)).coerceAtLeast(0))
                        runCatching { windowManager?.updateViewLayout(marker, params) }
                        val clickX = (params.x + dp(42)).toFloat()
                            .coerceIn(0f, (screenWidth - 1).coerceAtLeast(0).toFloat())
                        val clickY = (params.y + dp(46)).toFloat()
                            .coerceIn(0f, (screenHeight - 1).coerceAtLeast(0).toFloat())
                        saveSinglePointFromMarker(clickX, clickY)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) view.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> true
                else -> true
            }
        }
    }

    private fun realScreenSize(): Pair<Int, Int> {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        val width = if (metrics.widthPixels > 0) metrics.widthPixels else resources.displayMetrics.widthPixels
        val height = if (metrics.heightPixels > 0) metrics.heightPixels else resources.displayMetrics.heightPixels
        return Pair(width, height)
    }

    private fun saveSinglePointFromMarker(x: Float, y: Float) {
        AutomationStore.saveSinglePoint(this, x, y)
        singlePointCoordinatesLabel?.text =
            "默认位置为屏幕中心；当前坐标：" + x.toInt() + ", " + y.toInt()

        // Keep an active single-point run in sync with the marker's latest position.
        if (running && activeMode == AutomationMode.SINGLE) {
            steps = listOf(ClickStep(StepAction.CLICK, x, y, x, y, 60L))
            currentStep = 0
        }
    }

    private fun removePointMarker() {
        val marker = pointMarkerView ?: return
        runCatching { windowManager?.removeViewImmediate(marker) }
        pointMarkerView = null
        pointMarkerParams = null
    }

    private fun startAutomation() {
        if (running) return
        runGeneration += 1
        val generation = runGeneration
        activeMode = AutomationStore.mode(this)
        intervalMs = AutomationStore.intervalMs(this, activeMode)
        randomDelayMs = AutomationStore.randomDelayMs(this, activeMode)
        repeatLimit = AutomationStore.repeatCount(this, activeMode)
        imageNoMatchUpSwipe = AutomationStore.imageNoMatchUpSwipeEnabled(this)
        completedLoops = 0
        currentStep = 0
        imageCheckInFlight = false
        imageCheckGeneration = generation
        consecutiveGestureCancellations = 0
        consecutiveCaptureFailures = 0

        when (activeMode) {
            AutomationMode.SINGLE -> {
                val point = ensureDefaultSinglePoint()
                steps = listOf(
                    ClickStep(StepAction.CLICK, point.first, point.second, point.first, point.second, 60L)
                )
                updatePointMarker()
            }
            AutomationMode.SEQUENCE -> {
                steps = AutomationStore.loadSteps(this)
                if (steps.isEmpty()) {
                    Toast.makeText(this, "请先录制至少一个固定点位", Toast.LENGTH_LONG).show()
                    return
                }
            }
            AutomationMode.IMAGE -> {
                if (Build.VERSION.SDK_INT < 30) {
                    Toast.makeText(this, "图片识别需要 Android 11 或更高版本", Toast.LENGTH_LONG).show()
                    return
                }
                val targets = AutomationStore.loadImageTargetsForActiveTask(this)
                    ?: AutomationStore.loadImageTargets(this)
                if (targets.isEmpty()) {
                    Toast.makeText(this, "请先添加至少一个识别目标", Toast.LENGTH_LONG).show()
                    return
                }
                val loaded = targets.mapNotNull { target ->
                    AutomationStore.loadImageTarget(this, target)?.let { target to it }
                }
                if (loaded.isEmpty()) {
                    Toast.makeText(this, "识别目标文件无法读取，请重新添加", Toast.LENGTH_LONG).show()
                    return
                }
                activeImageTargets = loaded.toMutableList()
            }
            AutomationMode.FLOW -> {
                if (Build.VERSION.SDK_INT < 30) {
                    Toast.makeText(this, "流程图片识别需要 Android 11 或更高版本", Toast.LENGTH_LONG).show()
                    return
                }
                flowNodes = FlowStore.loadCurrent(this)
                if (flowNodes.isEmpty()) {
                    Toast.makeText(this, "请先添加并保存流程步骤", Toast.LENGTH_LONG).show()
                    return
                }
                val targets = AutomationStore.loadAvailableImageTargets(this)
                activeImageTargets = targets.mapNotNull { target ->
                    AutomationStore.loadImageTarget(this, target)?.let { target to it }
                }.toMutableList()
                val missing = flowNodes.firstOrNull { node ->
                    val referencedIds = node.targetIds.ifEmpty { listOf(node.targetId).filter(String::isNotBlank) }
                    (node.action == FlowAction.IMAGE_IF || node.action == FlowAction.IMAGE_CLICK || node.action == FlowAction.LOOP_END) &&
                        referencedIds.isNotEmpty() && referencedIds.none { id -> activeImageTargets.any { it.first.id == id } }
                }
                if (missing != null) {
                    Toast.makeText(this, "流程引用的识别目标不存在，请重新编辑该步骤", Toast.LENGTH_LONG).show()
                    return
                }
                flowIndex = 0
                flowClickRemaining = 0
                flowLoopStack.clear()
            }
        }

        running = true
        updateFloatingControl()
        when (activeMode) {
            AutomationMode.IMAGE -> {
                removePointMarker()
                scheduleImageCheck(0L, generation)
            }
            AutomationMode.FLOW -> {
                removePointMarker()
                executeFlowNode(generation)
            }
            else -> executeCurrentStep(generation)
        }
    }

    private fun scheduleFlowNext(node: FlowNode, generation: Int) {
        if (!isRunActive(generation)) return
        val delay = node.delayMs.coerceIn(0L, 600_000L) + nextDelay()
        handler.postDelayed({ executeFlowNode(generation) }, delay)
    }

    private fun executeFlowNode(generation: Int) {
        if (!isRunActive(generation)) return
        if (flowIndex !in flowNodes.indices) {
            stopAutomation()
            Toast.makeText(this, "流程执行完成", Toast.LENGTH_SHORT).show()
            return
        }
        val node = flowNodes[flowIndex]
        if (!node.enabled) {
            // A disabled loop-start must bypass its entire matching block; otherwise
            // the still-enabled loop-end would execute without a loop frame.
            if (node.action == FlowAction.LOOP_START) {
                val endIndex = (flowIndex + 1 until flowNodes.size).firstOrNull {
                    flowNodes[it].action == FlowAction.LOOP_END && flowNodes[it].loopId == node.loopId
                }
                flowIndex = if (endIndex != null) endIndex + 1 else flowIndex + 1
            } else if (node.action == FlowAction.LOOP_END) {
                val frame = flowLoopStack.lastOrNull()
                if (frame != null && frame.endIndex == flowIndex) flowLoopStack.removeLast()
                flowIndex++
            } else {
                flowIndex++
            }
            flowClickRemaining = 0
            scheduleFlowNext(node, generation)
            return
        }
        when (node.action) {
            FlowAction.CLICK -> {
                if (flowClickRemaining <= 0) flowClickRemaining = node.repeatCount.coerceAtLeast(1)
                showClickPositionIndicator(node.x, node.y)
                dispatchFlowGesture(node.x, node.y, node.x, node.y, node.durationMs.coerceIn(40L, 500L), generation) {
                    flowClickRemaining--
                    if (flowClickRemaining > 0) {
                        handler.postDelayed({ executeFlowNode(generation) }, nextDelay())
                    } else {
                        flowIndex++
                        scheduleFlowNext(node, generation)
                    }
                }
            }
            FlowAction.SWIPE -> dispatchFlowGesture(
                node.x, node.y, node.x2, node.y2, node.durationMs.coerceIn(80L, 10_000L), generation
            ) {
                flowIndex++
                scheduleFlowNext(node, generation)
            }
            FlowAction.WAIT -> {
                handler.postDelayed({
                    if (isRunActive(generation)) {
                        flowIndex++
                        scheduleFlowNext(node, generation)
                    }
                }, node.durationMs.coerceIn(40L, 600_000L))
            }
            FlowAction.IMAGE_IF, FlowAction.IMAGE_CLICK -> evaluateFlowImageNode(node, generation)
            FlowAction.LOOP_START -> {
                val endIndex = (flowIndex + 1 until flowNodes.size).firstOrNull {
                    flowNodes[it].action == FlowAction.LOOP_END && flowNodes[it].loopId == node.loopId
                }
                if (endIndex == null) {
                    stopAutomation()
                    Toast.makeText(this, "流程循环缺少对应的循环结束步骤", Toast.LENGTH_LONG).show()
                    return
                }
                flowLoopStack.addLast(FlowLoopFrame(flowIndex, endIndex, node.repeatCount.coerceAtLeast(1)))
                flowIndex++
                scheduleFlowNext(node, generation)
            }
            FlowAction.LOOP_END -> {
                val frame = flowLoopStack.lastOrNull()
                if (frame == null || frame.endIndex != flowIndex) {
                    stopAutomation()
                    Toast.makeText(this, "流程循环结构不完整，请检查循环开始/结束", Toast.LENGTH_LONG).show()
                    return
                }
                // Older saved flows may have targetId but an empty targetIds array.
                // Treat either representation as an enabled image-based loop exit condition.
                if (node.targetIds.isNotEmpty() || node.targetId.isNotBlank()) {
                    evaluateFlowImageNode(node, generation)
                    return
                }
                advanceFlowLoop(frame, generation, node)
            }
            FlowAction.END -> {
                stopAutomation()
                Toast.makeText(this, "流程主动结束", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun advanceFlowLoop(frame: FlowLoopFrame, generation: Int, node: FlowNode) {
        if (frame.remaining > 1) {
            frame.remaining--
            flowIndex = frame.startIndex + 1
        } else {
            flowLoopStack.removeLast()
            flowIndex++
        }
        scheduleFlowNext(node, generation)
    }

    private fun dispatchFlowGesture(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
        generation: Int,
        onDispatched: (() -> Unit)? = null,
        onGestureCompleted: () -> Unit
    ) {
        if (!isRunActive(generation)) return
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        var dispatchAdvanced = false
        val advanceOnDispatch: () -> Unit = {
            if (!dispatchAdvanced) {
                dispatchAdvanced = true
                onDispatched?.invoke()
            }
        }
        val accepted = dispatchGestureSafely(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (!isRunActive(generation)) return
                consecutiveGestureCancellations = 0
                if (onDispatched == null) onGestureCompleted.invoke()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (onDispatched != null) advanceOnDispatch() else retryFlowNode(generation)
            }
        }, null)
        if (onDispatched != null) {
            if (accepted) advanceOnDispatch() else advanceOnDispatch()
        } else if (!accepted) retryFlowNode(generation)
    }

    private fun retryFlowNode(generation: Int) {
        if (!isRunActive(generation)) return
        consecutiveGestureCancellations++
        if (consecutiveGestureCancellations > 40) {
            stopAutomation()
            Toast.makeText(this, "流程动作连续被触摸打断，已暂停", Toast.LENGTH_LONG).show()
            return
        }
        val delay = (250L + consecutiveGestureCancellations * 100L).coerceAtMost(2_000L)
        handler.postDelayed({ executeFlowNode(generation) }, delay)
    }

    /**
     * Apply an IF jump and discard loop frames that the destination leaves.
     * Without this, jumping past a LOOP_END leaves a stale frame on the stack;
     * later loops can then be mistaken for malformed loop structures.
     */
    private fun jumpFlowTo(destinationIndex: Int) {
        while (flowLoopStack.isNotEmpty()) {
            val frame = flowLoopStack.last()
            if (destinationIndex in frame.startIndex..frame.endIndex) break
            flowLoopStack.removeLast()
        }
        flowClickRemaining = 0
        flowIndex = destinationIndex
    }

    private fun dispatchFlowNoMatchUpSwipe(generation: Int, onCompleted: () -> Unit) {
        if (!isRunActive(generation)) return
        val (screenWidth, screenHeight) = realScreenSize()
        val x = screenWidth / 2f
        val startY = (screenHeight * 0.72f).coerceIn(0f, (screenHeight - 1).coerceAtLeast(0).toFloat())
        val endY = (screenHeight * 0.32f).coerceIn(0f, (screenHeight - 1).coerceAtLeast(0).toFloat())
        // Wait for the swipe animation to settle before taking the next screenshot.
        dispatchFlowGesture(x, startY, x, endY, 420L, generation) {
            handler.postDelayed({
                if (isRunActive(generation)) onCompleted()
            }, 300L)
        }
    }

    private fun evaluateFlowImageNode(node: FlowNode, generation: Int) {
        if (!isRunActive(generation)) return
        val ids = node.targetIds.ifEmpty { listOf(node.targetId).filter { it.isNotBlank() } }
        val targets = activeImageTargets.filter { it.first.id in ids }
        if (targets.isEmpty()) {
            stopAutomation()
            Toast.makeText(this, "流程引用的图片目标不可用", Toast.LENGTH_LONG).show()
            return
        }
        captureScreenshotWithoutFloatingUi(restoreAfterCapture = true, generation = generation) { frame ->
            if (!isRunActive(generation)) {
                frame?.recycle()
                return@captureScreenshotWithoutFloatingUi
            }
            if (frame == null) {
                consecutiveCaptureFailures++
                if (consecutiveCaptureFailures <= 8) {
                    handler.postDelayed({ evaluateFlowImageNode(node, generation) }, 500L * consecutiveCaptureFailures)
                } else {
                    stopAutomation()
                    Toast.makeText(this, "流程截图连续失败，已暂停", Toast.LENGTH_LONG).show()
                }
                return@captureScreenshotWithoutFloatingUi
            }
            consecutiveCaptureFailures = 0
            matcherExecutor.execute {
                var best: Pair<ImageTarget, ImageMatch>? = null
                targets.forEach { (target, template) ->
                    val candidate = runCatching { ImageMatcher.findMatch(frame, template, node.threshold) }.getOrNull()
                    if (candidate != null && (best == null || candidate.score > best!!.second.score)) {
                        best = target to candidate
                    }
                }
                val result = best
                frame.recycle()
                handler.post {
                    if (!isRunActive(generation)) return@post
                    val matched = result != null
                    val continueNext: () -> Unit = {
                        when (node.action) {
                            FlowAction.IMAGE_IF -> {
                                val destination = if (matched) node.trueStep else node.falseStep
                                val nextIndex = if (destination <= 0) flowIndex + 1 else destination - 1
                                jumpFlowTo(nextIndex)
                                scheduleFlowNext(node, generation)
                            }
                            FlowAction.LOOP_END -> {
                                val frame = flowLoopStack.lastOrNull()
                                if (frame == null || frame.endIndex != flowIndex) {
                                    stopAutomation()
                                    Toast.makeText(this, "循环状态异常，流程已停止", Toast.LENGTH_LONG).show()
                                } else if (matched) {
                                    // A matching image at LOOP_END exits this loop immediately,
                                    // regardless of the configured repeat count.
                                    flowLoopStack.removeLast()
                                    flowIndex++
                                    scheduleFlowNext(node, generation)
                                } else {
                                    advanceFlowLoop(frame, generation, node)
                                }
                            }
                            FlowAction.IMAGE_CLICK -> {
                                if (matched && result != null) {
                                    val (screenWidth, screenHeight) = realScreenSize()
                                    val targetOffset = node.targetOffsets[result.first.id] ?: (node.offsetX to node.offsetY)
                                    val clickX = (result.second.x + targetOffset.first).coerceIn(0f, (screenWidth - 1).coerceAtLeast(0).toFloat())
                                    val clickY = (result.second.y + targetOffset.second).coerceIn(0f, (screenHeight - 1).coerceAtLeast(0).toFloat())
                                    val nodeIndex = flowIndex
                                    val performClick: () -> Unit = {
                                        if (isRunActive(generation) &&
                                            flowIndex == nodeIndex &&
                                            flowNodes.getOrNull(nodeIndex)?.id == node.id
                                        ) {
                                            showClickPositionIndicator(clickX, clickY)
                                            val advance: () -> Unit = {
                                                if (isRunActive(generation) && flowIndex == nodeIndex) {
                                                    flowIndex++
                                                    scheduleFlowNext(node, generation)
                                                }
                                            }
                                            if (node.waitForClickCompletion) {
                                                dispatchFlowGesture(clickX, clickY, clickX, clickY, 60L, generation, onGestureCompleted = advance)
                                            } else {
                                                dispatchFlowGesture(
                                                    clickX, clickY, clickX, clickY, 60L, generation,
                                                    onGestureCompleted = { },
                                                    onDispatched = advance
                                                )
                                            }
                                        }
                                    }
                                    val preClickDelay = node.preClickDelayMs.coerceIn(0L, 600_000L)
                                    if (preClickDelay > 0L) {
                                        handler.postDelayed(performClick, preClickDelay)
                                    } else {
                                        performClick()
                                    }
                                } else if (node.waitForClickCompletion) {
                                    // The outer no-match handler below retries this same node.
                                } else {
                                    flowIndex++
                                    scheduleFlowNext(node, generation)
                                }
                            }
                            else -> Unit
                        }
                    }
                    if (node.action == FlowAction.IMAGE_CLICK && node.waitForClickCompletion && !matched) {
                        // Waiting image-click is a blocking step: optional swipe, then poll again.
                        val retry: () -> Unit = {
                            if (isRunActive(generation)) {
                                handler.postDelayed({ evaluateFlowImageNode(node, generation) }, 500L)
                            }
                        }
                        if (node.noMatchUpSwipe) dispatchFlowNoMatchUpSwipe(generation, retry)
                        else retry()
                    } else if (!matched && node.noMatchUpSwipe) {
                        dispatchFlowNoMatchUpSwipe(generation, continueNext)
                    } else {
                        continueNext()
                    }
                }
            }
        }
    }

    private fun isRunActive(generation: Int): Boolean =
        running && generation == runGeneration

    fun stopAutomation() {
        if (!running) {
            restoreFloatingUiAfterCapture()
            updateFloatingControl()
            return
        }
        running = false
        flowLoopStack.clear()
        flowClickRemaining = 0
        runGeneration += 1
        imageCheckInFlight = false
        imageCheckGeneration = -1
        handler.removeCallbacksAndMessages(null)
        restoreFloatingUiAfterCapture()
        hideClickPositionIndicator()
        updatePointMarker()
        updateFloatingControl()
    }

    private fun executeCurrentStep(generation: Int = runGeneration) {
        if (!isRunActive(generation) || steps.isEmpty()) return
        val step = steps[currentStep]
        val path = Path().apply {
            moveTo(step.x1, step.y1)
            if (step.action == StepAction.SWIPE) lineTo(step.x2, step.y2)
            else lineTo(step.x1, step.y1)
        }
        val duration = if (step.action == StepAction.CLICK) {
            step.durationMs.coerceIn(40L, 500L)
        } else {
            step.durationMs.coerceIn(80L, 10_000L)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
            .build()

        val accepted = dispatchGestureSafely(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (!isRunActive(generation)) return
                consecutiveGestureCancellations = 0
                currentStep += 1
                if (currentStep >= steps.size) {
                    currentStep = 0
                    completedLoops += 1
                    if (repeatLimit > 0 && completedLoops >= repeatLimit) {
                        stopAutomation()
                        Toast.makeText(
                            this@AutoClickService,
                            "已完成 " + completedLoops + " 次执行",
                            Toast.LENGTH_SHORT
                        ).show()
                        return
                    }
                }
                handler.postDelayed({ executeCurrentStep(generation) }, nextDelay())
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                retryCurrentStep(generation)
            }
        }, null)

        if (!accepted) retryCurrentStep(generation)
    }

    /**
     * A user touch or another gesture can cancel an accessibility gesture.
     * Retry the same action with backoff instead of stopping after a single cancel.
     */
    private fun retryCurrentStep(generation: Int) {
        if (!isRunActive(generation)) return
        consecutiveGestureCancellations += 1
        if (consecutiveGestureCancellations > 40) {
            stopAutomation()
            Toast.makeText(
                this,
                "连续多次被其他触摸打断，任务已暂停；点击 ▶ 可重新开始",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val delay = (250L + consecutiveGestureCancellations * 100L).coerceAtMost(2_000L)
        handler.postDelayed({ executeCurrentStep(generation) }, delay)
    }

    private fun scheduleImageCheck(delay: Long, generation: Int = runGeneration) {
        if (!isRunActive(generation) || (imageCheckInFlight && imageCheckGeneration == generation)) return
        handler.postDelayed({
            if (!isRunActive(generation) || (imageCheckInFlight && imageCheckGeneration == generation)) return@postDelayed
            hideClickPositionIndicator()
            imageCheckInFlight = true
            imageCheckGeneration = generation
            val targetsSnapshot = activeImageTargets.toList()
            captureScreenshotWithoutFloatingUi(restoreAfterCapture = true, generation = generation) { frame ->
                if (!isRunActive(generation)) {
                    frame?.recycle()
                    if (imageCheckGeneration == generation) imageCheckInFlight = false
                    return@captureScreenshotWithoutFloatingUi
                }
                if (frame == null) {
                    if (imageCheckGeneration == generation) imageCheckInFlight = false
                    consecutiveCaptureFailures += 1
                    if (consecutiveCaptureFailures <= 8) {
                        val retryDelay = (350L * consecutiveCaptureFailures).coerceAtMost(2_500L)
                        scheduleImageCheck(retryDelay, generation)
                    } else {
                        stopAutomation()
                        Toast.makeText(this, "连续截图失败，图片识别已暂停", Toast.LENGTH_LONG).show()
                    }
                    return@captureScreenshotWithoutFloatingUi
                }
                consecutiveCaptureFailures = 0
                if (targetsSnapshot.isEmpty()) {
                    frame.recycle()
                    if (imageCheckGeneration == generation) imageCheckInFlight = false
                    stopAutomation()
                    Toast.makeText(this, "没有可用的识别目标", Toast.LENGTH_LONG).show()
                    return@captureScreenshotWithoutFloatingUi
                }

                matcherExecutor.execute {
                    var bestTargetMatch: Pair<ImageTarget, ImageMatch>? = null
                    targetsSnapshot.forEach { (target, template) ->
                        val candidate = runCatching { ImageMatcher.findMatch(frame, template) }.getOrNull()
                        val currentBest = bestTargetMatch
                        if (candidate != null && (currentBest == null || candidate.score > currentBest.second.score)) {
                            bestTargetMatch = target to candidate
                        }
                    }
                    val selectedMatch = bestTargetMatch
                    frame.recycle()
                    handler.post {
                        if (!isRunActive(generation)) return@post
                        if (imageCheckGeneration == generation) imageCheckInFlight = false
                        if (selectedMatch != null) {
                            val currentTarget = activeImageTargets
                                .firstOrNull { it.first.id == selectedMatch.first.id }?.first
                                ?: selectedMatch.first
                            dispatchImageTap(currentTarget, selectedMatch.second, generation)
                        } else if (imageNoMatchUpSwipe) {
                            dispatchNoMatchUpSwipe(generation)
                        } else {
                            scheduleImageCheck(nextDelay(), generation)
                        }
                    }
                }
            }
        }, delay)
    }

    private fun dispatchImageTap(
        target: ImageTarget,
        match: ImageMatch,
        generation: Int
    ) {
        if (!isRunActive(generation)) return
        val (screenWidth, screenHeight) = realScreenSize()
        val clickX = (match.x + target.clickOffsetX)
            .coerceIn(0f, (screenWidth - 1).coerceAtLeast(0).toFloat())
        val clickY = (match.y + target.clickOffsetY)
            .coerceIn(0f, (screenHeight - 1).coerceAtLeast(0).toFloat())
        val path = Path().apply {
            moveTo(clickX, clickY)
            lineTo(clickX, clickY)
        }
        showClickPositionIndicator(clickX, clickY)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        val accepted = dispatchGestureSafely(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (!isRunActive(generation)) return
                consecutiveGestureCancellations = 0
                completedLoops += 1
                if (repeatLimit > 0 && completedLoops >= repeatLimit) {
                    stopAutomation()
                    Toast.makeText(
                        this@AutoClickService,
                        "已完成 " + completedLoops + " 次识别点击",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    scheduleImageCheck(nextDelay(), generation)
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                consecutiveGestureCancellations += 1
                if (consecutiveGestureCancellations > 40) {
                    stopAutomation()
                    Toast.makeText(this@AutoClickService, "识别点击连续被打断，任务已暂停", Toast.LENGTH_LONG).show()
                } else {
                    scheduleImageCheck(
                        (300L + consecutiveGestureCancellations * 100L).coerceAtMost(2_000L),
                        generation
                    )
                }
            }
        }, null)
        if (!accepted) {
            consecutiveGestureCancellations += 1
            scheduleImageCheck(
                (300L + consecutiveGestureCancellations * 100L).coerceAtMost(2_000L),
                generation
            )
        }
    }

    private fun showClickPositionIndicator(x: Float, y: Float) {
        if (!Settings.canDrawOverlays(this)) return
        hideClickPositionIndicator()
        val view = TextView(this).apply {
            text = "＋"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(210, 20, 150, 90))
                setStroke(dp(2), Color.WHITE)
            }
            elevation = dp(8).toFloat()
            isClickable = false
            isFocusable = false
        }
        val params = WindowManager.LayoutParams(
            dp(34), dp(34), overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        // Qualify the layout params to avoid shadowing the Float x/y function arguments.
        params.x = (x - dp(17)).toInt().coerceAtLeast(0)
        params.y = (y - dp(17)).toInt().coerceAtLeast(0)
        clickIndicatorView = view
        runCatching { windowManager?.addView(view, params) }.onFailure {
            clickIndicatorView = null
        }
        view.animate().alpha(0.15f).setDuration(180L).withEndAction {
            if (clickIndicatorView === view) view.animate().alpha(1f).setDuration(180L).withEndAction {
                if (clickIndicatorView === view) view.animate().alpha(0.15f).setDuration(180L).withEndAction {
                    if (clickIndicatorView === view) view.animate().alpha(1f).setDuration(180L)
                }
            }
        }
        handler.postDelayed({ hideClickPositionIndicator() }, 1_200L)
    }

    private fun hideClickPositionIndicator() {
        val view = clickIndicatorView ?: return
        clickIndicatorView = null
        view.animate().cancel()
        runCatching { windowManager?.removeViewImmediate(view) }
    }

    private fun dispatchNoMatchUpSwipe(generation: Int) {
        if (!isRunActive(generation)) return
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        val width = if (metrics.widthPixels > 0) metrics.widthPixels else resources.displayMetrics.widthPixels
        val height = if (metrics.heightPixels > 0) metrics.heightPixels else resources.displayMetrics.heightPixels
        val x = width / 2f
        val path = Path().apply {
            moveTo(x, height * 0.74f)
            lineTo(x, height * 0.32f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 420L))
            .build()
        val accepted = dispatchGestureSafely(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (!isRunActive(generation)) return
                consecutiveGestureCancellations = 0
                // Allow the refreshed screen/scroll animation to settle before matching again.
                scheduleImageCheck(nextDelay() + 300L, generation)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                consecutiveGestureCancellations += 1
                if (consecutiveGestureCancellations > 40) {
                    stopAutomation()
                    Toast.makeText(this@AutoClickService, "下滑操作连续被打断，任务已暂停", Toast.LENGTH_LONG).show()
                } else {
                    scheduleImageCheck(
                        (350L + consecutiveGestureCancellations * 100L).coerceAtMost(2_000L),
                        generation
                    )
                }
            }
        }, null)
        if (!accepted) scheduleImageCheck(700L, generation)
    }

    private fun nextDelay(): Long =
        intervalMs + if (randomDelayMs > 0L) Random.nextLong(randomDelayMs + 1L) else 0L

    private fun captureAndSelectTemplate(
        returnMode: AutomationMode = AutomationMode.IMAGE,
        onTargetSaved: ((ImageTarget?) -> Unit)? = null
    ) {
        if (Build.VERSION.SDK_INT < 30) {
            Toast.makeText(this, "图片识别需要 Android 11 或更高版本", Toast.LENGTH_LONG).show()
            return
        }
        captureScreenshotWithoutFloatingUi(restoreAfterCapture = false) { bitmap ->
            if (bitmap == null) {
                restoreFloatingUiAfterCapture()
                onTargetSaved?.invoke(null)
                Toast.makeText(this, "截屏失败，请确认无障碍服务已开启", Toast.LENGTH_LONG).show()
                reopenSettingsForMode(returnMode)
            } else {
                showCropOverlay(bitmap, returnMode, onTargetSaved)
            }
        }
    }

    private fun captureScreenshotWithoutFloatingUi(
        restoreAfterCapture: Boolean,
        generation: Int? = null,
        onCaptured: (Bitmap?) -> Unit
    ) {
        // During image runs, keep the floating stop/control bubble mounted and visible
        // on every scan cycle. Repeated visibility changes cause perceived flicker.
        val keepFloatingControlVisible = running && activeMode == AutomationMode.IMAGE
        if (!keepFloatingControlVisible) hideFloatingUiForCapture()
        handler.postDelayed({
            captureScreenshot { bitmap ->
                val keepHiddenForImageRun = running && activeMode == AutomationMode.IMAGE
                if (restoreAfterCapture && !keepHiddenForImageRun &&
                    (generation == null || isRunActive(generation))) {
                    restoreFloatingUiAfterCapture()
                }
                onCaptured(bitmap)
            }
        }, 320L)
    }

    private fun hideFloatingUiForCapture() {
        if (!floatingUiHiddenForCapture) {
            floatingVisibilityBeforeCapture = floatingRoot?.visibility ?: View.VISIBLE
            panelVisibilityBeforeCapture = settingsPanel?.visibility ?: View.VISIBLE
            pointMarkerVisibilityBeforeCapture = pointMarkerView?.visibility ?: View.VISIBLE
            floatingUiHiddenForCapture = true
        }
        floatingRoot?.visibility = View.GONE
        settingsPanel?.visibility = View.GONE
        pointMarkerView?.visibility = View.GONE
    }

    private fun restoreFloatingUiAfterCapture() {
        if (!floatingUiHiddenForCapture) return
        floatingRoot?.visibility = floatingVisibilityBeforeCapture
        settingsPanel?.visibility = panelVisibilityBeforeCapture
        pointMarkerView?.visibility = pointMarkerVisibilityBeforeCapture
        floatingUiHiddenForCapture = false
    }

    private fun captureScreenshot(onCaptured: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) {
            onCaptured(null)
            return
        }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    var copy: Bitmap? = null
                    try {
                        val hardwareBitmap = Bitmap.wrapHardwareBuffer(
                            result.hardwareBuffer,
                            result.colorSpace
                        )
                        copy = hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                        hardwareBitmap?.recycle()
                        result.hardwareBuffer.close()
                    } catch (_: Exception) {
                        copy = null
                    }
                    onCaptured(copy)
                }

                override fun onFailure(errorCode: Int) {
                    onCaptured(null)
                }
            })
        } catch (_: Exception) {
            onCaptured(null)
        }
    }

    private fun showCropOverlay(
        bitmap: Bitmap,
        returnMode: AutomationMode = AutomationMode.IMAGE,
        onTargetSaved: ((ImageTarget?) -> Unit)? = null
    ) {
        removeCaptureOverlay()
        val root = FrameLayout(this)
        val cropView = CropSelectionView(this, bitmap) { left, top, width, height ->
            val selected = runCatching { Bitmap.createBitmap(bitmap, left, top, width, height) }.getOrNull()
            removeCaptureOverlay()
            if (selected != null && selected.width >= 8 && selected.height >= 8) {
                // A screenshot crop always creates one permanent gallery item.
                val saved = AutomationStore.addImageTarget(this, selected)
                selected.recycle()
                val activeName = AutomationStore.activeTaskName(this)
                val activeImageTask = AutomationStore.taskProfiles(this).any {
                    it.name.equals(activeName, true) && it.mode == AutomationMode.IMAGE
                }
                if (saved != null && returnMode == AutomationMode.IMAGE && activeImageTask) {
                    AutomationStore.addImageTargetToActiveTask(this, saved)
                }
                onTargetSaved?.invoke(saved)
                Toast.makeText(
                    this,
                    if (saved != null) "已添加识别目标：" + saved.name else "模板保存失败",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                selected?.recycle()
                Toast.makeText(this, "选取区域太小，请重新框选", Toast.LENGTH_SHORT).show()
            }
            bitmap.recycle()
            restoreFloatingUiAfterCapture()
            reopenSettingsForMode(returnMode)
        }
        root.addView(cropView, FrameLayout.LayoutParams(-1, -1))
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rounded(Color.rgb(29, 39, 60), 8)
        }
        header.addView(panelText("拖动框选目标，松开保存", 12f, true), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(panelButton("取消") {
            removeCaptureOverlay()
            bitmap.recycle()
            restoreFloatingUiAfterCapture()
            reopenSettingsForMode(returnMode)
        })
        root.addView(header, FrameLayout.LayoutParams(-1, dp(48), Gravity.TOP))
        captureOverlay = root
        runCatching { windowManager?.addView(root, fullScreenOverlayParams()) }
            .onFailure {
                captureOverlay = null
                bitmap.recycle()
                restoreFloatingUiAfterCapture()
                Toast.makeText(this, "无法显示截图选区", Toast.LENGTH_SHORT).show()
                reopenSettingsForMode(returnMode)
            }
    }

    private fun saveImageTargetOffset(targetId: String, offsetX: Int, offsetY: Int) {
        if (!AutomationStore.saveImageTargetClickOffset(this, targetId, offsetX, offsetY)) {
            Toast.makeText(this, "点击位置保存失败，请重试", Toast.LENGTH_SHORT).show()
            return
        }
        activeImageTargets = activeImageTargets.map { (target, bitmap) ->
            if (target.id == targetId) {
                target.copy(
                    clickOffsetX = offsetX.coerceIn(-10000, 10000),
                    clickOffsetY = offsetY.coerceIn(-10000, 10000)
                ) to bitmap
            } else {
                target to bitmap
            }
        }.toMutableList()
        Toast.makeText(this, "识别目标点击位置已保存", Toast.LENGTH_SHORT).show()
    }

    private fun beginPointSelection() {
        removeSettingsPanel()
        showTouchCaptureOverlay(
            title = "点一下屏幕，记录单点位置",
            onTap = { x, y ->
                AutomationStore.saveSinglePoint(this, x, y)
                removeCaptureOverlay()
                updatePointMarker()
                Toast.makeText(this, "单点已设置：" + x.toInt() + ", " + y.toInt(), Toast.LENGTH_SHORT).show()
                reopenSettingsForMode(AutomationMode.SINGLE)
            },
            onCancel = {
                removeCaptureOverlay()
                reopenSettingsForMode(AutomationMode.SINGLE)
            }
        )
    }

    private fun beginRecording() {
        removeSettingsPanel()
        recordingPoints.clear()
        val root = FrameLayout(this)
        val touchLayer = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_UP) {
                    val x = event.rawX
                    val y = event.rawY
                    recordingPoints.add(ClickStep(StepAction.CLICK, x, y, x, y, 60L))
                    recordingStatus?.text = "已记录 " + recordingPoints.size + " 个点位"
                }
                true
            }
        }
        root.addView(touchLayer, FrameLayout.LayoutParams(-1, -1))
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = rounded(Color.rgb(29, 39, 60), 10)
        }
        recordingStatus = panelText("依次点按要记录的位置；底层页面不会同时接收点按", 12f, true)
        toolbar.addView(recordingStatus)
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        controls.addView(panelButton("撤销") {
            if (recordingPoints.isNotEmpty()) confirmDestructiveAction("撤销最后一个点位", "确定移除刚刚记录的最后一个点位吗？") {
                if (recordingPoints.isNotEmpty()) recordingPoints.removeAt(recordingPoints.lastIndex)
                recordingStatus?.text = "已记录 " + recordingPoints.size + " 个点位"
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(panelButton("清空") {
            if (recordingPoints.isNotEmpty()) confirmDestructiveAction("清空已录制点位", "确定清空当前录制的 ${recordingPoints.size} 个点位吗？") {
                recordingPoints.clear()
                recordingStatus?.text = "已记录 0 个点位"
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(panelButton("完成") {
            AutomationStore.saveSteps(this, recordingPoints)
            AutomationStore.saveMode(this, AutomationMode.SEQUENCE)
            val count = recordingPoints.size
            removeCaptureOverlay()
            Toast.makeText(this, "已保存 " + count + " 个点位", Toast.LENGTH_SHORT).show()
            reopenSettingsForMode(AutomationMode.SEQUENCE)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(panelButton("取消") {
            val cancelRecording = {
                recordingPoints.clear()
                removeCaptureOverlay()
                reopenSettingsForMode(AutomationMode.SEQUENCE)
            }
            if (recordingPoints.isNotEmpty()) {
                confirmDestructiveAction("放弃本次录制", "当前有 ${recordingPoints.size} 个未保存点位，确定全部放弃吗？", cancelRecording)
            } else cancelRecording()
        }, LinearLayout.LayoutParams(0, -2, 1f))
        toolbar.addView(controls)
        root.addView(toolbar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        captureOverlay = root
        runCatching { windowManager?.addView(root, fullScreenOverlayParams()) }
            .onFailure {
                captureOverlay = null
                Toast.makeText(this, "无法启动点位录制", Toast.LENGTH_SHORT).show()
            }
    }

    private fun showTouchCaptureOverlay(
        title: String,
        onTap: (Float, Float) -> Unit,
        onCancel: () -> Unit
    ) {
        removeCaptureOverlay()
        val root = FrameLayout(this)
        val touchLayer = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_UP) onTap(event.rawX, event.rawY)
                true
            }
        }
        root.addView(touchLayer, FrameLayout.LayoutParams(-1, -1))
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = rounded(Color.rgb(29, 39, 60), 10)
        }
        header.addView(panelText(title, 12f, true), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(panelButton("取消") { onCancel() })
        root.addView(header, FrameLayout.LayoutParams(-1, dp(52), Gravity.TOP))
        captureOverlay = root
        runCatching { windowManager?.addView(root, fullScreenOverlayParams()) }
            .onFailure {
                captureOverlay = null
                Toast.makeText(this, "无法显示点位选择层", Toast.LENGTH_SHORT).show()
            }
    }

    private fun toggleAutomation() {
        if (running) {
            stopAutomation()
            Toast.makeText(this, "已停止", Toast.LENGTH_SHORT).show()
        } else {
            startAutomation()
        }
    }

    private fun updateFloatingControl() {
        floatingButton?.text = if (running) "■" else "▶"
    }

    private fun removeSettingsPanel() {
        if (AutomationStore.mode(this) == AutomationMode.FLOW && flowEditorNodes.isNotEmpty()) {
            FlowStore.saveCurrent(this, flowEditorNodes)
        }
        val panel = settingsPanel
        if (panel != null) runCatching { windowManager?.removeViewImmediate(panel) }
        settingsPanel = null
        settingsPanelContent = null
        settingsPanelParams = null
    }

    private fun removeCaptureOverlay() {
        val overlay = captureOverlay ?: return
        runCatching { windowManager?.removeViewImmediate(overlay) }
        captureOverlay = null
        recordingStatus = null
    }

    private fun removeFloatingControl() {
        val root = floatingRoot
        if (root != null) runCatching { windowManager?.removeViewImmediate(root) }
        floatingRoot = null
        floatingButton = null
    }

    private fun panelText(value: String, size: Float, bold: Boolean) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(Color.rgb(43, 53, 74))
        if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
        setPadding(dp(3), dp(5), dp(3), dp(5))
    }

    private fun panelButton(value: String, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        textSize = 12f
        minHeight = dp(38)
        setPadding(dp(5), dp(2), dp(5), dp(2))
        setOnClickListener { action() }
    }

    private fun panelSignedInput(value: String) = panelInput(value).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
    }

    private fun panelInput(value: String) = EditText(this).apply {
        setText(value)
        inputType = InputType.TYPE_CLASS_NUMBER
        textSize = 14f
        setSingleLine(true)
        setPadding(dp(10), dp(5), dp(10), dp(5))
        background = rounded(Color.WHITE, 8)
    }

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(1), Color.rgb(220, 225, 234))
    }

    private fun overlayType(): Int {
        return if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun fullScreenOverlayParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        overlayType(),
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private class ImageClickPositionView(
        context: Context,
        private val bitmap: Bitmap,
        initialX: Int,
        initialY: Int,
        private val onPositionChanged: (Int, Int) -> Unit
    ) : View(context) {
        private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 70, 70)
            strokeWidth = 4f
            style = Paint.Style.STROKE
        }
        private var offsetX = initialX
        private var offsetY = initialY
        private val imageRect = RectF()
        fun setOffset(x: Int, y: Int) { offsetX = x; offsetY = y; invalidate() }
        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Color.rgb(245, 247, 250))
            val scale = minOf(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
            val w = bitmap.width * scale
            val h = bitmap.height * scale
            val left = (width - w) / 2f
            val top = (height - h) / 2f
            imageRect.set(left, top, left + w, top + h)
            canvas.drawBitmap(bitmap, null, imageRect, imagePaint)
            val cx = imageRect.centerX() + offsetX * scale
            val cy = imageRect.centerY() + offsetY * scale
            canvas.drawCircle(cx, cy, dp(9).toFloat(), markerPaint)
            canvas.drawLine(cx - dp(15), cy, cx + dp(15), cy, markerPaint)
            canvas.drawLine(cx, cy - dp(15), cx, cy + dp(15), markerPaint)
        }
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_UP && imageRect.contains(event.x, event.y)) {
                val scale = imageRect.width() / bitmap.width
                if (scale > 0f) {
                    offsetX = ((event.x - imageRect.centerX()) / scale).toInt()
                    offsetY = ((event.y - imageRect.centerY()) / scale).toInt()
                    onPositionChanged(offsetX, offsetY)
                    invalidate()
                }
            }
            return true
        }
        private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    }

    private class CropSelectionView(
        context: Context,
        private val bitmap: Bitmap,
        private val onSelected: (Int, Int, Int, Int) -> Unit
    ) : View(context) {
        private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(30, 220, 130)
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        private var startX = 0f
        private var startY = 0f
        private var endX = 0f
        private var endY = 0f
        private var selecting = false

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            canvas.drawBitmap(bitmap, null, Rect(0, 0, width, height), imagePaint)
            if (selecting) {
                canvas.drawRect(
                    RectF(
                        minOf(startX, endX),
                        minOf(startY, endY),
                        maxOf(startX, endX),
                        maxOf(startY, endY)
                    ),
                    borderPaint
                )
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x.coerceIn(0f, width.toFloat())
                    startY = event.y.coerceIn(0f, height.toFloat())
                    endX = startX
                    endY = startY
                    selecting = true
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    endX = event.x.coerceIn(0f, width.toFloat())
                    endY = event.y.coerceIn(0f, height.toFloat())
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    endX = event.x.coerceIn(0f, width.toFloat())
                    endY = event.y.coerceIn(0f, height.toFloat())
                    val leftPx = minOf(startX, endX) / width.toFloat() * bitmap.width
                    val topPx = minOf(startY, endY) / height.toFloat() * bitmap.height
                    val rightPx = maxOf(startX, endX) / width.toFloat() * bitmap.width
                    val bottomPx = maxOf(startY, endY) / height.toFloat() * bitmap.height
                    val left = leftPx.toInt().coerceIn(0, bitmap.width - 1)
                    val top = topPx.toInt().coerceIn(0, bitmap.height - 1)
                    val right = rightPx.toInt().coerceIn(left + 1, bitmap.width)
                    val bottom = bottomPx.toInt().coerceIn(top + 1, bitmap.height)
                    selecting = false
                    onSelected(left, top, right - left, bottom - top)
                    return true
                }
            }
            return true
        }
    }
}
