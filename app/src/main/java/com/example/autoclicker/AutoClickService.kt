package com.example.autoclicker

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
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.text.InputType
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.random.Random

class AutoClickService : AccessibilityService() {
    companion object {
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
    private var templateBitmap: Bitmap? = null

    private var windowManager: WindowManager? = null
    private var floatingRoot: LinearLayout? = null
    private var floatingButton: TextView? = null
    private var floatingControlTop = 0
    private var settingsPanel: View? = null
    private var settingsPanelContent: LinearLayout? = null
    private var floatingUiHiddenForCapture = false
    private var floatingVisibilityBeforeCapture = View.VISIBLE
    private var panelVisibilityBeforeCapture = View.VISIBLE
    private var captureOverlay: View? = null
    private val recordingPoints = mutableListOf<ClickStep>()
    private var recordingStatus: TextView? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        refreshFloatingControl()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // The service does not inspect accessibility-node text or window content.
    }

    override fun onInterrupt() {
        stopAutomation()
    }

    override fun onDestroy() {
        stopAutomation()
        removeSettingsPanel()
        removeCaptureOverlay()
        removeFloatingControl()
        templateBitmap?.recycle()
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
    }

    fun showControlPanel() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先开启悬浮窗权限", Toast.LENGTH_SHORT).show()
            return
        }
        if (settingsPanel != null) return

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val outer = ScrollView(this).apply {
            isFillViewport = true
            background = rounded(Color.rgb(250, 251, 254), 18)
            elevation = dp(12).toFloat()
            addView(content)
        }
        settingsPanel = outer
        settingsPanelContent = content
        showModeSelectionPanel()

        val bubbleHeight = floatingRoot?.height?.takeIf { it > 0 } ?: dp(58)
        val bubbleBottom = floatingControlTop + bubbleHeight + dp(12)
        val spaceBelow = resources.displayMetrics.heightPixels - bubbleBottom - dp(16)
        val spaceAbove = floatingControlTop - dp(16)
        val panelTop: Int
        val panelHeight: Int
        if (spaceBelow >= dp(280)) {
            panelTop = bubbleBottom
            panelHeight = spaceBelow
        } else {
            panelTop = dp(16)
            panelHeight = spaceAbove.coerceAtLeast(dp(240))
        }

        val params = WindowManager.LayoutParams(
            dp(320),
            panelHeight,
            overlayType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = panelTop
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        runCatching { windowManager?.addView(outer, params) }
            .onFailure {
                settingsPanel = null
                settingsPanelContent = null
                Toast.makeText(this, "无法显示悬浮设置面板", Toast.LENGTH_SHORT).show()
            }
    }

    fun toggleControlPanel() {
        if (settingsPanel != null) {
            removeSettingsPanel()
        } else {
            showControlPanel()
        }
    }

    private fun showModeSelectionPanel() {
        val content = settingsPanelContent ?: return
        content.removeAllViews()
        content.addView(panelText("Pop 控制面板", 19f, true))
        content.addView(panelText("先选择运行模式", 13f, false))
        content.addView(panelButton("单点连续点击" + modeMark(AutomationMode.SINGLE)) {
            showModeSettingsPanel(AutomationMode.SINGLE)
        })
        content.addView(panelButton("固定点位顺序点击" + modeMark(AutomationMode.SEQUENCE)) {
            showModeSettingsPanel(AutomationMode.SEQUENCE)
        })
        content.addView(panelButton("图片区域识别点击" + modeMark(AutomationMode.IMAGE)) {
            showModeSettingsPanel(AutomationMode.IMAGE)
        })
        content.addView(panelButton("关闭面板") { removeSettingsPanel() })
    }

    private fun showModeSettingsPanel(mode: AutomationMode) {
        AutomationStore.saveMode(this, mode)
        val content = settingsPanelContent ?: return
        content.removeAllViews()
        val modeTitle = when (mode) {
            AutomationMode.SINGLE -> "单点连续点击设置"
            AutomationMode.SEQUENCE -> "固定点位顺序点击设置"
            AutomationMode.IMAGE -> "图片识别点击设置"
        }
        content.addView(panelText("Pop 控制面板", 19f, true))
        content.addView(panelText(modeTitle, 14f, true))
        content.addView(panelButton("← 返回选择模式") { showModeSelectionPanel() })

        when (mode) {
            AutomationMode.SINGLE -> {
                val point = AutomationStore.singlePoint(this)
                val pointLabel = if (point.first >= 0f && point.second >= 0f) {
                    point.first.toInt().toString() + ", " + point.second.toInt()
                } else "尚未设置"
                content.addView(panelText("当前点击位置：" + pointLabel, 12f, false))
                content.addView(panelButton("选取单点位置") { beginPointSelection() })
            }
            AutomationMode.SEQUENCE -> {
                val count = AutomationStore.loadSteps(this).size
                content.addView(panelText("已保存 " + count + " 个固定点位 / 动作", 12f, false))
                content.addView(panelButton("录制或重新录制固定点位") { beginRecording() })
            }
            AutomationMode.IMAGE -> {
                val templateStatus = if (AutomationStore.hasTemplate(this)) "已保存识别模板" else "尚未选择目标"
                content.addView(panelText("识别目标：" + templateStatus, 12f, false))
                content.addView(panelButton("截屏并框选识别目标") { captureAndSelectTemplate() })
                content.addView(panelText(
                    "图片识别需要 Android 11 或更高版本。截图后拖动框选要识别的图像区域。",
                    11f, false
                ))
            }
        }

        content.addView(panelText("点击间隔（毫秒，数值越小越快）", 12f, false))
        val intervalInput = panelInput(AutomationStore.intervalMs(this).toString())
        content.addView(intervalInput)
        content.addView(panelText("随机额外延迟上限（毫秒，0 = 关闭）", 12f, false))
        val jitterInput = panelInput(AutomationStore.randomDelayMs(this).toString())
        content.addView(jitterInput)
        content.addView(panelText(
            "随机延迟只改变等待时间，不代表或保证绕过任何平台检测。",
            11f, false
        ))
        content.addView(panelButton("保存速度设置") {
            savePanelSettings(intervalInput, jitterInput)
        })
        content.addView(panelButton(if (running) "■ 停止任务" else "▶ 保存并开始") {
            if (savePanelSettings(intervalInput, jitterInput)) {
                if (running) stopAutomation() else startAutomation()
                removeSettingsPanel()
            }
        })
        content.addView(panelButton("关闭面板") { removeSettingsPanel() })
    }

    private fun reopenSettingsForMode(mode: AutomationMode) {
        if (settingsPanel == null) showControlPanel()
        showModeSettingsPanel(mode)
    }

    private fun modeMark(mode: AutomationMode): String =
        if (AutomationStore.mode(this) == mode) "  ✓" else ""

    private fun savePanelSettings(intervalInput: EditText, jitterInput: EditText): Boolean {
        val interval = intervalInput.text.toString().toLongOrNull()
        val jitter = jitterInput.text.toString().toLongOrNull()
        if (interval == null || interval < 60L || jitter == null || jitter < 0L) {
            Toast.makeText(this, "间隔至少 60 毫秒，随机延迟不能为负数", Toast.LENGTH_LONG).show()
            return false
        }
        AutomationStore.saveClickSettings(this, interval, jitter)
        Toast.makeText(this, "速度设置已保存", Toast.LENGTH_SHORT).show()
        return true
    }

    private fun startAutomation() {
        if (running) return
        activeMode = AutomationStore.mode(this)
        intervalMs = AutomationStore.intervalMs(this)
        randomDelayMs = AutomationStore.randomDelayMs(this)
        repeatLimit = AutomationStore.repeatCount(this)
        completedLoops = 0
        currentStep = 0
        imageCheckInFlight = false

        when (activeMode) {
            AutomationMode.SINGLE -> {
                val point = AutomationStore.singlePoint(this)
                if (point.first < 0f || point.second < 0f) {
                    Toast.makeText(this, "请先在悬浮设置中选取单点位置", Toast.LENGTH_LONG).show()
                    return
                }
                steps = listOf(
                    ClickStep(StepAction.CLICK, point.first, point.second, point.first, point.second, 60L)
                )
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
                templateBitmap?.recycle()
                templateBitmap = AutomationStore.loadTemplate(this)
                if (templateBitmap == null) {
                    Toast.makeText(this, "请先截屏并框选一个识别目标", Toast.LENGTH_LONG).show()
                    return
                }
            }
        }

        running = true
        updateFloatingControl()
        if (activeMode == AutomationMode.IMAGE) {
            scheduleImageCheck(0L)
        } else {
            executeCurrentStep()
        }
    }

    fun stopAutomation() {
        if (!running) {
            updateFloatingControl()
            return
        }
        running = false
        imageCheckInFlight = false
        handler.removeCallbacksAndMessages(null)
        restoreFloatingUiAfterCapture()
        updateFloatingControl()
    }

    private fun executeCurrentStep() {
        if (!running || steps.isEmpty()) return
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

        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (!running) return
                currentStep += 1
                if (currentStep >= steps.size) {
                    currentStep = 0
                    completedLoops += 1
                    if (repeatLimit > 0 && completedLoops >= repeatLimit) {
                        running = false
                        updateFloatingControl()
                        Toast.makeText(this@AutoClickService, "动作序列已完成", Toast.LENGTH_SHORT).show()
                        return
                    }
                }
                handler.postDelayed({ executeCurrentStep() }, nextDelay())
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                stopAutomation()
                Toast.makeText(this@AutoClickService, "手势被系统取消，任务已停止", Toast.LENGTH_SHORT).show()
            }
        }, null)

        if (!accepted) {
            stopAutomation()
            Toast.makeText(this, "系统未接受手势，请检查无障碍服务", Toast.LENGTH_LONG).show()
        }
    }

    private fun scheduleImageCheck(delay: Long) {
        if (!running || imageCheckInFlight) return
        handler.postDelayed({
            if (!running || imageCheckInFlight) return@postDelayed
            imageCheckInFlight = true
            captureScreenshotWithoutFloatingUi(restoreAfterCapture = true) { frame ->
                if (!running) {
                    frame?.recycle()
                    imageCheckInFlight = false
                    return@captureScreenshotWithoutFloatingUi
                }
                if (frame == null) {
                    imageCheckInFlight = false
                    stopAutomation()
                    Toast.makeText(this, "截屏失败，图片识别已停止", Toast.LENGTH_LONG).show()
                    return@captureScreenshotWithoutFloatingUi
                }
                val template = templateBitmap
                if (template == null) {
                    frame.recycle()
                    imageCheckInFlight = false
                    stopAutomation()
                    return@captureScreenshotWithoutFloatingUi
                }
                matcherExecutor.execute {
                    val match = runCatching { ImageMatcher.findMatch(frame, template) }.getOrNull()
                    frame.recycle()
                    handler.post {
                        imageCheckInFlight = false
                        if (!running) return@post
                        if (match == null) {
                            scheduleImageCheck(nextDelay())
                        } else {
                            dispatchTap(match.x, match.y) {
                                if (running) scheduleImageCheck(nextDelay())
                            }
                        }
                    }
                }
            }
        }, delay)
    }

    private fun dispatchTap(x: Float, y: Float, onDone: () -> Unit) {
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x, y)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                onDone()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                stopAutomation()
            }
        }, null)
        if (!accepted) stopAutomation()
    }

    private fun nextDelay(): Long =
        intervalMs + if (randomDelayMs > 0L) Random.nextLong(randomDelayMs + 1L) else 0L

    private fun captureAndSelectTemplate() {
        if (Build.VERSION.SDK_INT < 30) {
            Toast.makeText(this, "图片识别需要 Android 11 或更高版本", Toast.LENGTH_LONG).show()
            return
        }
        captureScreenshotWithoutFloatingUi(restoreAfterCapture = false) { bitmap ->
            if (bitmap == null) {
                restoreFloatingUiAfterCapture()
                Toast.makeText(this, "截屏失败，请确认无障碍服务已开启", Toast.LENGTH_LONG).show()
                reopenSettingsForMode(AutomationMode.IMAGE)
            } else {
                showCropOverlay(bitmap)
            }
        }
    }

    /**
     * WindowManager removal/visibility changes are committed asynchronously by the
     * compositor. Wait a frame window before requesting the screenshot so Pop's
     * panel and floating controls cannot be captured in the target image.
     */
    private fun captureScreenshotWithoutFloatingUi(
        restoreAfterCapture: Boolean,
        onCaptured: (Bitmap?) -> Unit
    ) {
        hideFloatingUiForCapture()
        handler.postDelayed({
            captureScreenshot { bitmap ->
                if (restoreAfterCapture) restoreFloatingUiAfterCapture()
                onCaptured(bitmap)
            }
        }, 280L)
    }

    private fun hideFloatingUiForCapture() {
        if (!floatingUiHiddenForCapture) {
            floatingVisibilityBeforeCapture = floatingRoot?.visibility ?: View.VISIBLE
            panelVisibilityBeforeCapture = settingsPanel?.visibility ?: View.VISIBLE
            floatingUiHiddenForCapture = true
        }
        floatingRoot?.visibility = View.GONE
        settingsPanel?.visibility = View.GONE
    }

    private fun restoreFloatingUiAfterCapture() {
        if (!floatingUiHiddenForCapture) return
        floatingRoot?.visibility = floatingVisibilityBeforeCapture
        settingsPanel?.visibility = panelVisibilityBeforeCapture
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

    private fun showCropOverlay(bitmap: Bitmap) {
        removeCaptureOverlay()
        val root = FrameLayout(this)
        val cropView = CropSelectionView(this, bitmap) { left, top, width, height ->
            val selected = runCatching { Bitmap.createBitmap(bitmap, left, top, width, height) }.getOrNull()
            removeCaptureOverlay()
            if (selected != null && selected.width >= 8 && selected.height >= 8) {
                val saved = AutomationStore.saveTemplate(this, selected)
                selected.recycle()
                Toast.makeText(
                    this,
                    if (saved) "识别目标已保存，可开始图片识别" else "模板保存失败",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                selected?.recycle()
                Toast.makeText(this, "选取区域太小，请重新框选", Toast.LENGTH_SHORT).show()
            }
            bitmap.recycle()
            restoreFloatingUiAfterCapture()
            reopenSettingsForMode(AutomationMode.IMAGE)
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
            reopenSettingsForMode(AutomationMode.IMAGE)
        })
        root.addView(header, FrameLayout.LayoutParams(-1, dp(48), Gravity.TOP))
        captureOverlay = root
        runCatching { windowManager?.addView(root, fullScreenOverlayParams()) }
            .onFailure {
                captureOverlay = null
                bitmap.recycle()
                restoreFloatingUiAfterCapture()
                Toast.makeText(this, "无法显示截图选区", Toast.LENGTH_SHORT).show()
                reopenSettingsForMode(AutomationMode.IMAGE)
            }
    }

    private fun beginPointSelection() {
        removeSettingsPanel()
        showTouchCaptureOverlay(
            title = "点一下屏幕，记录单点位置",
            onTap = { x, y ->
                AutomationStore.saveSinglePoint(this, x, y)
                removeCaptureOverlay()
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
            if (recordingPoints.isNotEmpty()) recordingPoints.removeAt(recordingPoints.lastIndex)
            recordingStatus?.text = "已记录 " + recordingPoints.size + " 个点位"
        }, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(panelButton("清空") {
            recordingPoints.clear()
            recordingStatus?.text = "已记录 0 个点位"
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
            recordingPoints.clear()
            removeCaptureOverlay()
            reopenSettingsForMode(AutomationMode.SEQUENCE)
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
        val panel = settingsPanel
        if (panel != null) runCatching { windowManager?.removeViewImmediate(panel) }
        settingsPanel = null
        settingsPanelContent = null
    }

    private fun removeCaptureOverlay() {
        val overlay = captureOverlay ?: return
        runCatching { windowManager?.removeViewImmediate(overlay) }
        captureOverlay = null
        recordingStatus = null
    }

    private fun removeFloatingControl() {
        val root = floatingRoot ?: return
        runCatching { windowManager?.removeView(root) }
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
