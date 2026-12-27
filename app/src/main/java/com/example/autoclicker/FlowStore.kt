package com.example.autoclicker

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class FlowAction { CLICK, SWIPE, WAIT, IMAGE_CLICK, IMAGE_IF, LOOP_START, LOOP_END, END }

data class FlowNode(
    val id: String = UUID.randomUUID().toString(),
    val action: FlowAction,
    val x: Float = 0f,
    val y: Float = 0f,
    val x2: Float = 0f,
    val y2: Float = 0f,
    val durationMs: Long = 500L,
    val targetId: String = "",
    val offsetX: Int = 0,
    val offsetY: Int = 0,
    val threshold: Float = 0.88f,
    val trueStep: Int = 0,
    val falseStep: Int = 0,
    val repeatCount: Int = 2,
    val loopId: String = "",
    val targetIds: List<String> = if (targetId.isBlank()) emptyList() else listOf(targetId),
    val noMatchUpSwipe: Boolean = false
) {
    fun toJson() = JSONObject().apply {
        put("id", id); put("action", action.name)
        put("x", x.toDouble()); put("y", y.toDouble())
        put("x2", x2.toDouble()); put("y2", y2.toDouble())
        put("durationMs", durationMs); put("targetId", targetId)
        put("offsetX", offsetX); put("offsetY", offsetY)
        put("threshold", threshold.toDouble()); put("trueStep", trueStep)
        put("falseStep", falseStep); put("repeatCount", repeatCount); put("loopId", loopId)
        put("targetIds", JSONArray(targetIds.distinct())); put("noMatchUpSwipe", noMatchUpSwipe)
    }

    fun label(index: Int, targetName: String = targetId): String {
        val prefix = "%02d".format(index + 1)
        return when (action) {
            FlowAction.CLICK -> "$prefix  点击  (" + x.toInt() + ", " + y.toInt() + ")"
            FlowAction.SWIPE -> "$prefix  滑动  (" + x.toInt() + ", " + y.toInt() + ") → (" + x2.toInt() + ", " + y2.toInt() + ")"
            FlowAction.WAIT -> "$prefix  等待  " + durationMs + "ms"
            FlowAction.IMAGE_CLICK -> "$prefix  图片识别点击  " + (targetIds.size.takeIf { it > 0 }?.let { "多图×$it" } ?: targetName)
            FlowAction.IMAGE_IF -> "$prefix  IF 图片识别  " + targetName + " (是→" + trueStep + " / 否→" + falseStep + ")"
            FlowAction.LOOP_START -> "$prefix  循环开始  " + repeatCount + " 次"
            FlowAction.LOOP_END -> "$prefix  循环结束" + if (targetIds.isNotEmpty()) "（识别到任一图像时退出）" else ""
            FlowAction.END -> "$prefix  结束流程"
        }
    }
}

object FlowStore {
    private const val PREFS = "pop_flow_tasks"
    private const val CURRENT = "current_flow"
    private const val PROFILES = "flow_profiles"
    private const val ACTIVE_PROFILE = "active_flow_profile"

    fun activeProfileName(context: Context): String =
        prefs(context).getString(ACTIVE_PROFILE, "")?.trim().orEmpty()

    fun setActiveProfileName(context: Context, name: String): Boolean =
        prefs(context).edit().putString(ACTIVE_PROFILE, name.trim()).commit()
    // Kept for the standalone IMAGE mode; FLOW mode now stores this setting per node.
    private const val KEY_IMAGE_NO_MATCH_UP_SWIPE = "flow_image_no_match_up_swipe"

    fun imageNoMatchUpSwipeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_IMAGE_NO_MATCH_UP_SWIPE, false)

    fun saveImageNoMatchUpSwipeEnabled(context: Context, enabled: Boolean): Boolean =
        prefs(context).edit().putBoolean(KEY_IMAGE_NO_MATCH_UP_SWIPE, enabled).commit()
    fun loadCurrent(context: Context): List<FlowNode> =
        parse(prefs(context).getString(CURRENT, "[]") ?: "[]")

    fun saveCurrent(context: Context, nodes: List<FlowNode>): Boolean =
        prefs(context).edit().putString(CURRENT, encode(nodes)).commit()

    fun profiles(context: Context): List<Pair<String, List<FlowNode>>> {
        val array = runCatching {
            JSONArray(prefs(context).getString(PROFILES, "[]") ?: "[]")
        }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val name = item.optString("name").trim()
                if (name.isNotEmpty()) add(name to parse(item.optJSONArray("nodes")?.toString() ?: "[]"))
            }
        }
    }

    fun saveProfile(context: Context, name: String, nodes: List<FlowNode>): Boolean {
        if (name.isBlank() || nodes.isEmpty()) return false
        val old = runCatching {
            JSONArray(prefs(context).getString(PROFILES, "[]") ?: "[]")
        }.getOrDefault(JSONArray())
        val updated = JSONArray()
        for (i in 0 until old.length()) {
            val item = old.optJSONObject(i) ?: continue
            if (!item.optString("name").equals(name, true)) updated.put(item)
        }
        updated.put(JSONObject().apply {
            put("name", name.trim())
            put("nodes", JSONArray(encode(nodes)))
        })
        val saved = prefs(context).edit().putString(PROFILES, updated.toString()).commit()
        if (saved) setActiveProfileName(context, name)
        return saved
    }

    fun applyProfile(context: Context, name: String): Boolean {
        val nodes = profiles(context).firstOrNull { it.first.equals(name, true) }?.second ?: return false
        val saved = saveCurrent(context, nodes)
        if (saved) setActiveProfileName(context, name)
        return saved
    }

    fun deleteProfile(context: Context, name: String): Boolean {
        val old = runCatching {
            JSONArray(prefs(context).getString(PROFILES, "[]") ?: "[]")
        }.getOrNull() ?: return false
        val updated = JSONArray()
        var found = false
        for (i in 0 until old.length()) {
            val item = old.optJSONObject(i) ?: continue
            if (item.optString("name").equals(name, true)) found = true else updated.put(item)
        }
        val deleted = found && prefs(context).edit().putString(PROFILES, updated.toString()).commit()
        if (deleted && activeProfileName(context).equals(name, true)) setActiveProfileName(context, "")
        return deleted
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun encode(nodes: List<FlowNode>): String =
        JSONArray().apply { nodes.forEach { put(it.toJson()) } }.toString()

    private fun parse(raw: String): List<FlowNode> = runCatching {
        val array = JSONArray(raw)
        buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val action = runCatching { FlowAction.valueOf(item.optString("action")) }.getOrNull() ?: continue
                add(FlowNode(
                    id = item.optString("id").ifBlank { UUID.randomUUID().toString() },
                    action = action,
                    x = item.optDouble("x", 0.0).toFloat(),
                    y = item.optDouble("y", 0.0).toFloat(),
                    x2 = item.optDouble("x2", 0.0).toFloat(),
                    y2 = item.optDouble("y2", 0.0).toFloat(),
                    durationMs = item.optLong("durationMs", 500L).coerceIn(40L, 600_000L),
                    targetId = item.optString("targetId"),
                    offsetX = item.optInt("offsetX", 0),
                    offsetY = item.optInt("offsetY", 0),
                    threshold = item.optDouble("threshold", 0.88).toFloat().coerceIn(0.5f, 0.99f),
                    trueStep = item.optInt("trueStep", 0).coerceAtLeast(0),
                    falseStep = item.optInt("falseStep", 0).coerceAtLeast(0),
                    repeatCount = item.optInt("repeatCount", 2).coerceIn(1, 10_000),
                    loopId = item.optString("loopId"),
                    targetIds = if (item.has("targetIds")) {
                        item.optJSONArray("targetIds")?.let { ids ->
                            buildList { for (j in 0 until ids.length()) ids.optString(j).takeIf { it.isNotBlank() }?.let { add(it) } }
                        } ?: emptyList()
                    } else {
                        item.optString("targetId").takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
                    },
                    noMatchUpSwipe = item.optBoolean("noMatchUpSwipe", false)
                ))
            }
        }
    }.getOrDefault(emptyList())
}
