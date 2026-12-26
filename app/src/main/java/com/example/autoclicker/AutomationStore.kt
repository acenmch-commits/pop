package com.example.autoclicker

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

enum class StepAction { CLICK, SWIPE }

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

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun saveSteps(context: Context, steps: List<ClickStep>) {
        val array = JSONArray()
        steps.forEach { array.put(it.toJson()) }
        prefs(context).edit().putString(KEY_STEPS, array.toString()).apply()
    }

    fun loadSteps(context: Context): MutableList<ClickStep> {
        val result = mutableListOf<ClickStep>()
        val raw = prefs(context).getString(KEY_STEPS, "[]") ?: "[]"
        return try {
            val array = JSONArray(raw)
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

    // 0 means repeat forever.
    fun repeatCount(context: Context): Int =
        prefs(context).getInt(KEY_REPEATS, 0).coerceAtLeast(0)
}
