package com.example.autoclicker

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import android.widget.Toast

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
    private var steps: List<ClickStep> = emptyList()
    private var intervalMs: Long = 500L
    private var repeatLimit: Int = 0
    private var completedLoops: Int = 0
    private var currentStep: Int = 0

    private var windowManager: WindowManager? = null
    private var floatingView: TextView? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        refreshFloatingControl()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Events are intentionally ignored. This service only dispatches user-configured gestures.
    }

    override fun onInterrupt() {
        stopAutomation()
    }

    override fun onDestroy() {
        stopAutomation()
        removeFloatingControl()
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun startAutomation() {
        if (running) {
            Toast.makeText(this, "连点任务已经在运行", Toast.LENGTH_SHORT).show()
            return
        }
        steps = AutomationStore.loadSteps(this)
        if (steps.isEmpty()) {
            Toast.makeText(this, "没有可执行的动作步骤", Toast.LENGTH_SHORT).show()
            return
        }
        intervalMs = AutomationStore.intervalMs(this)
        repeatLimit = AutomationStore.repeatCount(this)
        currentStep = 0
        completedLoops = 0
        running = true
        updateFloatingControl()
        executeCurrentStep()
    }

    fun stopAutomation() {
        if (!running) {
            updateFloatingControl()
            return
        }
        running = false
        handler.removeCallbacksAndMessages(null)
        updateFloatingControl()
    }

    private fun executeCurrentStep() {
        if (!running) return
        if (steps.isEmpty()) {
            stopAutomation()
            return
        }

        val step = steps[currentStep]
        val path = Path().apply {
            moveTo(step.x1, step.y1)
            if (step.action == StepAction.SWIPE) {
                lineTo(step.x2, step.y2)
            } else {
                lineTo(step.x1, step.y1)
            }
        }
        val duration = if (step.action == StepAction.CLICK) {
            step.durationMs.coerceIn(40L, 500L)
        } else {
            step.durationMs.coerceIn(80L, 10_000L)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
            .build()

        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (!running) return
                    currentStep += 1
                    if (currentStep >= steps.size) {
                        currentStep = 0
                        completedLoops += 1
                        if (repeatLimit > 0 && completedLoops >= repeatLimit) {
                            running = false
                            updateFloatingControl()
                            Toast.makeText(
                                this@AutoClickService,
                                "动作序列已完成",
                                Toast.LENGTH_SHORT
                            ).show()
                            return
                        }
                    }
                    handler.postDelayed({ executeCurrentStep() }, intervalMs)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    stopAutomation()
                    Toast.makeText(
                        this@AutoClickService,
                        "手势被系统取消，任务已停止",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            },
            null
        )

        if (!accepted) {
            stopAutomation()
            Toast.makeText(this, "系统未接受手势，请确认无障碍服务已开启", Toast.LENGTH_LONG).show()
        }
    }

    fun refreshFloatingControl() {
        if (!Settings.canDrawOverlays(this)) {
            removeFloatingControl()
            return
        }
        if (floatingView != null) {
            updateFloatingControl()
            return
        }

        val wm = windowManager ?: return
        val view = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(44, 53, 75))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.rgb(116, 129, 160))
            }
            elevation = dp(8).toFloat()
        }

        val overlayType = if (android.os.Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(18)
            y = dp(180)
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        view.setOnTouchListener { _, event ->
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
                    if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(5)) moved = true
                    params.x = startX + dx
                    params.y = startY + dy
                    runCatching { wm.updateViewLayout(view, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) toggleAutomation()
                    true
                }
                else -> true
            }
        }

        floatingView = view
        runCatching { wm.addView(view, params) }
            .onFailure { floatingView = null }
        updateFloatingControl()
    }

    private fun toggleAutomation() {
        if (running) {
            stopAutomation()
            Toast.makeText(this, "已暂停", Toast.LENGTH_SHORT).show()
        } else {
            startAutomation()
        }
    }

    private fun updateFloatingControl() {
        floatingView?.text = if (running) "■  停止连点" else "▶  Pop 连点器"
    }

    private fun removeFloatingControl() {
        val view = floatingView ?: return
        runCatching { windowManager?.removeView(view) }
        floatingView = null
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
