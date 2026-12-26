package com.example.autoclicker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

enum class StepAction { CLICK, SWIPE }
enum class AutomationMode { SINGLE, SEQUENCE, IMAGE }

data class ClickStep(
    val action: StepAction,
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val durationMs: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("action", action.name)
        put("x1", x1.toDouble())
        put("y1", y1.toDouble())
        put("x2", x2.toDouble())
        put("y2", y2.toDouble())
        put("durationMs", durationMs)
    }

    fun displayText(index: Int): String = when (action) {
        StepAction.CLICK -> "第 " + index + " 步  点击  (" + x1.toInt() + ", " + y1.toInt() + ")"
        StepAction.SWIPE -> "第 " + index + " 步  滑动  (" + x1.toInt() + ", " + y1.toInt() +
            ") → (" + x2.toInt() + ", " + y2.toInt() + ")"
    }
}

object AutomationStore {
    private const val PREFS = "pop_autoclicker"
    private const val KEY_STEPS = "steps"
    private const val KEY_INTERVAL = "interval_ms"
    private const val KEY_REPEATS = "repeat_count"
    private const val KEY_MODE = "automation_mode"
    private const val KEY_SINGLE_X = "single_x"
    private const val KEY_SINGLE_Y = "single_y"
    private const val KEY_RANDOM_DELAY = "random_delay_ms"
    private const val TEMPLATE_FILE = "pop_target_template.png"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun saveSteps(context: Context, steps: List<ClickStep>) {
        val array = JSONArray()
        steps.forEach { array.put(it.toJson()) }
        prefs(context).edit().putString(KEY_STEPS, array.toString()).apply()
    }

    fun loadSteps(context: Context): MutableList<ClickStep> {
        val raw = prefs(context).getString(KEY_STEPS, "[]") ?: "[]"
        return try {
            val array = JSONArray(raw)
            val result = mutableListOf<ClickStep>()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val action = runCatching {
                    StepAction.valueOf(item.optString("action", "CLICK"))
                }.getOrDefault(StepAction.CLICK)
                result.add(
                    ClickStep(
                        action = action,
                        x1 = item.optDouble("x1", 0.0).toFloat(),
                        y1 = item.optDouble("y1", 0.0).toFloat(),
                        x2 = item.optDouble("x2", 0.0).toFloat(),
                        y2 = item.optDouble("y2", 0.0).toFloat(),
                        durationMs = item.optLong("durationMs", 60L).coerceAtLeast(40L)
                    )
                )
            }
            result
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun saveRunConfig(context: Context, intervalMs: Long, repeatCount: Int) {
        prefs(context).edit()
            .putLong(KEY_INTERVAL, intervalMs.coerceAtLeast(60L))
            .putInt(KEY_REPEATS, repeatCount.coerceAtLeast(0))
            .apply()
    }

    fun intervalMs(context: Context): Long =
        prefs(context).getLong(KEY_INTERVAL, 500L).coerceAtLeast(60L)

    fun repeatCount(context: Context): Int =
        prefs(context).getInt(KEY_REPEATS, 0).coerceAtLeast(0)

    fun saveClickSettings(context: Context, intervalMs: Long, randomDelayMs: Long) {
        prefs(context).edit()
            .putLong(KEY_INTERVAL, intervalMs.coerceIn(60L, 60_000L))
            .putLong(KEY_RANDOM_DELAY, randomDelayMs.coerceIn(0L, 30_000L))
            .apply()
    }

    fun randomDelayMs(context: Context): Long =
        prefs(context).getLong(KEY_RANDOM_DELAY, 0L).coerceIn(0L, 30_000L)

    fun mode(context: Context): AutomationMode = runCatching {
        AutomationMode.valueOf(prefs(context).getString(KEY_MODE, AutomationMode.SINGLE.name)!!)
    }.getOrDefault(AutomationMode.SINGLE)

    fun saveMode(context: Context, mode: AutomationMode) {
        prefs(context).edit().putString(KEY_MODE, mode.name).apply()
    }

    fun saveSinglePoint(context: Context, x: Float, y: Float) {
        prefs(context).edit().putFloat(KEY_SINGLE_X, x).putFloat(KEY_SINGLE_Y, y).apply()
    }

    fun singlePoint(context: Context): Pair<Float, Float> {
        val p = prefs(context)
        return Pair(p.getFloat(KEY_SINGLE_X, -1f), p.getFloat(KEY_SINGLE_Y, -1f))
    }

    fun saveTemplate(context: Context, bitmap: Bitmap): Boolean {
        return try {
            FileOutputStream(File(context.filesDir, TEMPLATE_FILE)).use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun loadTemplate(context: Context): Bitmap? =
        runCatching { BitmapFactory.decodeFile(File(context.filesDir, TEMPLATE_FILE).absolutePath) }
            .getOrNull()

    fun hasTemplate(context: Context): Boolean =
        File(context.filesDir, TEMPLATE_FILE).let { it.exists() && it.length() > 0L }
}
