package com.example.autoclicker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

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

data class ImageTarget(
    val id: String,
    val name: String,
    val fileName: String,
    val clickOffsetX: Int = 0,
    val clickOffsetY: Int = 0
)

object AutomationStore {
    private const val PREFS = "pop_autoclicker"
    private const val KEY_STEPS = "steps"
    private const val KEY_INTERVAL = "interval_ms"
    private const val KEY_REPEATS = "repeat_count"
    private const val KEY_MODE = "automation_mode"
    private const val KEY_SINGLE_X = "single_x"
    private const val KEY_SINGLE_Y = "single_y"
    private const val KEY_RANDOM_DELAY = "random_delay_ms"
    private const val KEY_SHOW_POINT_MARKER = "show_point_marker"
    private const val KEY_IMAGE_TARGETS = "image_targets"
    private const val KEY_IMAGE_NO_MATCH_SWIPE = "image_no_match_swipe"
    private const val LEGACY_TEMPLATE_FILE = "pop_target_template.png"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun saveSteps(context: Context, steps: List<ClickStep>) {
        val array = JSONArray()
        steps.forEach { array.put(it.toJson()) }
        prefs(context).edit().putString(KEY_STEPS, array.toString()).commit()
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
            .putLong(KEY_INTERVAL, intervalMs.coerceIn(60L, 60_000L))
            .putInt(KEY_REPEATS, repeatCount.coerceAtLeast(0))
            .commit()
    }

    fun intervalMs(context: Context): Long =
        prefs(context).getLong(KEY_INTERVAL, 500L).coerceIn(60L, 60_000L)

    fun repeatCount(context: Context): Int =
        prefs(context).getInt(KEY_REPEATS, 0).coerceAtLeast(0)

    /**
     * Synchronous commit prevents the next start action from racing an asynchronous
     * preference write. Count means clicks in SINGLE/IMAGE mode, or completed
     * action-sequence rounds in SEQUENCE mode. Zero means unlimited.
     */
    fun saveClickSettings(
        context: Context,
        intervalMs: Long,
        randomDelayMs: Long,
        repeatCount: Int
    ): Boolean = prefs(context).edit()
        .putLong(KEY_INTERVAL, intervalMs.coerceIn(60L, 60_000L))
        .putLong(KEY_RANDOM_DELAY, randomDelayMs.coerceIn(0L, 30_000L))
        .putInt(KEY_REPEATS, repeatCount.coerceAtLeast(0))
        .commit()

    fun randomDelayMs(context: Context): Long =
        prefs(context).getLong(KEY_RANDOM_DELAY, 0L).coerceIn(0L, 30_000L)

    fun mode(context: Context): AutomationMode = runCatching {
        AutomationMode.valueOf(prefs(context).getString(KEY_MODE, AutomationMode.SINGLE.name)!!)
    }.getOrDefault(AutomationMode.SINGLE)

    fun saveMode(context: Context, mode: AutomationMode) {
        prefs(context).edit().putString(KEY_MODE, mode.name).commit()
    }

    fun ensureSinglePoint(context: Context, centerX: Float, centerY: Float): Pair<Float, Float> {
        val p = prefs(context)
        val x = p.getFloat(KEY_SINGLE_X, -1f)
        val y = p.getFloat(KEY_SINGLE_Y, -1f)
        return if (x < 0f || y < 0f) {
            saveSinglePoint(context, centerX, centerY)
            Pair(centerX, centerY)
        } else Pair(x, y)
    }

    fun saveSinglePoint(context: Context, x: Float, y: Float) {
        prefs(context).edit().putFloat(KEY_SINGLE_X, x).putFloat(KEY_SINGLE_Y, y).commit()
    }

    fun singlePoint(context: Context): Pair<Float, Float> {
        val p = prefs(context)
        return Pair(p.getFloat(KEY_SINGLE_X, -1f), p.getFloat(KEY_SINGLE_Y, -1f))
    }

    fun showPointMarker(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SHOW_POINT_MARKER, true)

    fun saveShowPointMarker(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHOW_POINT_MARKER, show).commit()
    }

    fun addImageTarget(context: Context, bitmap: Bitmap, requestedName: String? = null): ImageTarget? {
        val id = UUID.randomUUID().toString()
        val fileName = "pop_target_" + id + ".png"
        return try {
            val targetFile = File(context.filesDir, fileName)
            val wrote = FileOutputStream(targetFile).use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            if (!wrote || targetFile.length() == 0L) {
                targetFile.delete()
                return null
            }

            val existing = loadImageTargets(context).toMutableList()
            val targetName = requestedName?.takeIf { it.isNotBlank() }
                ?: "识别目标 " + (existing.size + 1)
            val target = ImageTarget(id, targetName, fileName)
            existing.add(target)
            if (!saveImageTargets(context, existing)) {
                targetFile.delete()
                return null
            }
            target
        } catch (_: Exception) {
            null
        }
    }

    fun loadImageTargets(context: Context): List<ImageTarget> {
        val raw = prefs(context).getString(KEY_IMAGE_TARGETS, "[]") ?: "[]"
        val result = try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    val name = item.optString("name")
                    val fileName = item.optString("fileName")
                    if (id.isNotBlank() && fileName.isNotBlank() &&
                        File(context.filesDir, fileName).let { it.exists() && it.length() > 0L }) {
                        add(
                            ImageTarget(
                                id,
                                name.ifBlank { "识别目标" },
                                fileName,
                                item.optInt("clickOffsetX", 0),
                                item.optInt("clickOffsetY", 0)
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }

        if (result.isNotEmpty()) return result

        // Migrate the single-template file created by older Pop versions.
        val legacy = File(context.filesDir, LEGACY_TEMPLATE_FILE)
        if (legacy.exists() && legacy.length() > 0L) {
            val migrated = listOf(ImageTarget("legacy", "识别目标 1", LEGACY_TEMPLATE_FILE))
            saveImageTargets(context, migrated)
            return migrated
        }
        return emptyList()
    }

    private fun saveImageTargets(context: Context, targets: List<ImageTarget>): Boolean {
        val array = JSONArray()
        targets.forEach { target ->
            array.put(JSONObject().apply {
                put("id", target.id)
                put("name", target.name)
                put("fileName", target.fileName)
                put("clickOffsetX", target.clickOffsetX)
                put("clickOffsetY", target.clickOffsetY)
            })
        }
        return prefs(context).edit().putString(KEY_IMAGE_TARGETS, array.toString()).commit()
    }

    fun loadImageTarget(context: Context, target: ImageTarget): Bitmap? =
        runCatching {
            BitmapFactory.decodeFile(File(context.filesDir, target.fileName).absolutePath)
        }.getOrNull()

    fun saveImageTargetClickOffset(
        context: Context,
        targetId: String,
        offsetX: Int,
        offsetY: Int
    ): Boolean {
        val targets = loadImageTargets(context)
        if (targets.none { it.id == targetId }) return false
        val updated = targets.map { target ->
            if (target.id == targetId) {
                target.copy(
                    clickOffsetX = offsetX.coerceIn(-10000, 10000),
                    clickOffsetY = offsetY.coerceIn(-10000, 10000)
                )
            } else {
                target
            }
        }
        return saveImageTargets(context, updated)
    }

    fun deleteImageTarget(context: Context, targetId: String): Boolean {
        val targets = loadImageTargets(context)
        val target = targets.firstOrNull { it.id == targetId } ?: return false
        val saved = saveImageTargets(context, targets.filterNot { it.id == targetId })
        if (saved) File(context.filesDir, target.fileName).delete()
        return saved
    }

    fun imageNoMatchUpSwipeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_IMAGE_NO_MATCH_SWIPE, false)

    fun saveImageNoMatchUpSwipeEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_IMAGE_NO_MATCH_SWIPE, enabled).commit()
    }
}
