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
    val targetOffsets: Map<String, Pair<Int, Int>> = emptyMap(),
    val noMatchUpSwipe: Boolean = false,
    val waitForClickCompletion: Boolean = true,
    val delayMs: Long = 0L,
    val preClickDelayMs: Long = 0L,
    val note: String = "",
    val enabled: Boolean = true
) {
    fun toJson() = JSONObject().apply {
        put("id", id); put("action", action.name)
        put("x", x.toDouble()); put("y", y.toDouble())
        put("x2", x2.toDouble()); put("y2", y2.toDouble())
        put("durationMs", durationMs); put("targetId", targetId)
        put("offsetX", offsetX); put("offsetY", offsetY)
        put("threshold", threshold.toDouble()); put("trueStep", trueStep)
        put("falseStep", falseStep); put("repeatCount", repeatCount); put("loopId", loopId)
        put("targetIds", JSONArray(targetIds.distinct()))
        put("targetOffsets", JSONObject().apply {
            targetOffsets.forEach { (targetKey, offset) ->
                put(targetKey, JSONObject().apply { put("x", offset.first); put("y", offset.second) })
            }
        })
        put("noMatchUpSwipe", noMatchUpSwipe)
        put("waitForClickCompletion", waitForClickCompletion); put("delayMs", delayMs)
        put("preClickDelayMs", preClickDelayMs)
        put("note", note); put("enabled", enabled)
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
            FlowAction.LOOP_END -> "$prefix  循环结束" + if (targetIds.isNotEmpty() || targetId.isNotBlank()) "（识别到任一图像时退出）" else ""
            FlowAction.END -> "$prefix  结束流程"
        }
    }
}

object FlowStore {
    private const val PREFS = "pop_flow_tasks"
    private const val CURRENT = "current_flow"
    private const val PROFILES = "flow_profiles"
    private const val ACTIVE_PROFILE = "active_flow_profile"
    private const val CURRENT_TARGETS = "current_flow_targets"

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
        saveCurrent(context, nodes, null)

    fun saveCurrent(context: Context, nodes: List<FlowNode>, targets: List<ImageTarget>?): Boolean {
        val ids = nodes.flatMap { it.targetIds.ifEmpty { listOf(it.targetId).filter(String::isNotBlank) } }.toSet()
        val available = (targets ?: (currentImageTargets(context) + activeProfileImageTargets(context) +
            profileImageTargets(context) + AutomationStore.loadImageTargets(context))).distinctBy { it.id }
        val snapshot = available.filter { it.id in ids }
        val editor = prefs(context).edit().putString(CURRENT, encode(nodes))
            .putString(CURRENT_TARGETS, encodeTargets(snapshot))
        return editor.commit()
    }

    fun currentImageTargets(context: Context): List<ImageTarget> =
        decodeTargets(prefs(context).getString(CURRENT_TARGETS, "[]") ?: "[]")

    fun profileImageTargets(context: Context): List<ImageTarget> {
        val array = runCatching { JSONArray(prefs(context).getString(PROFILES, "[]") ?: "[]") }.getOrNull()
            ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                addAll(decodeTargets(item.optJSONArray("imageTargets")?.toString() ?: "[]"))
            }
        }.distinctBy { it.id }
    }

    fun activeProfileImageTargets(context: Context): List<ImageTarget> {
        val name = activeProfileName(context)
        if (name.isBlank()) return currentImageTargets(context)
        val array = runCatching { JSONArray(prefs(context).getString(PROFILES, "[]") ?: "[]") }.getOrNull()
            ?: return currentImageTargets(context)
        val item = (0 until array.length()).mapNotNull { array.optJSONObject(it) }
            .firstOrNull { it.optString("name").equals(name, true) }
        return decodeTargets(item?.optJSONArray("imageTargets")?.toString() ?: "[]")
    }

    fun referencedImageTargets(context: Context): List<ImageTarget> =
        (currentImageTargets(context) + profileImageTargets(context)).distinctBy { it.id }

    private fun encodeTargets(targets: List<ImageTarget>): String = JSONArray().apply {
        targets.forEach { target ->
            put(JSONObject().apply {
                put("id", target.id); put("name", target.name); put("fileName", target.fileName)
                put("clickOffsetX", target.clickOffsetX); put("clickOffsetY", target.clickOffsetY)
                put("groups", JSONArray(target.groups.distinct())); put("tags", JSONArray(target.tags.distinct()))
            })
        }
    }.toString()

    private fun decodeTargets(raw: String): List<ImageTarget> = runCatching {
        val array = JSONArray(raw)
        buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("id"); val fileName = item.optString("fileName")
                if (id.isNotBlank() && fileName.isNotBlank()) add(ImageTarget(
                    id, item.optString("name", "识别目标"), fileName,
                    item.optInt("clickOffsetX", 0), item.optInt("clickOffsetY", 0),
                    item.optJSONArray("groups")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter(String::isNotBlank) } ?: emptyList(),
                    item.optJSONArray("tags")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter(String::isNotBlank) } ?: emptyList()
                ))
            }
        }
    }.getOrDefault(emptyList())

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

    fun saveProfile(context: Context, name: String, nodes: List<FlowNode>): Boolean =
        saveProfile(context, name, nodes, null)

    fun saveProfile(context: Context, name: String, nodes: List<FlowNode>, targets: List<ImageTarget>?): Boolean {
        if (name.isBlank()) return false
        val old = runCatching {
            JSONArray(prefs(context).getString(PROFILES, "[]") ?: "[]")
        }.getOrDefault(JSONArray())
        val updated = JSONArray()
        for (i in 0 until old.length()) {
            val item = old.optJSONObject(i) ?: continue
            if (!item.optString("name").equals(name, true)) updated.put(item)
        }
        val ids = nodes.flatMap { it.targetIds.ifEmpty { listOf(it.targetId).filter(String::isNotBlank) } }.toSet()
        val available = (targets ?: (currentImageTargets(context) + activeProfileImageTargets(context) +
            profileImageTargets(context) + AutomationStore.loadImageTargets(context))).distinctBy { it.id }
        val snapshots = available.filter { it.id in ids }
        updated.put(JSONObject().apply {
            put("name", name.trim())
            put("nodes", JSONArray(encode(nodes)))
            put("imageTargets", JSONArray(encodeTargets(snapshots)))
        })
        val saved = prefs(context).edit().putString(PROFILES, updated.toString()).commit()
        if (saved) setActiveProfileName(context, name)
        return saved
    }

    fun applyProfile(context: Context, name: String): Boolean {
        val array = runCatching { JSONArray(prefs(context).getString(PROFILES, "[]") ?: "[]") }.getOrNull()
            ?: return false
        val item = (0 until array.length()).mapNotNull { array.optJSONObject(it) }
            .firstOrNull { it.optString("name").equals(name, true) } ?: return false
        val nodes = parse(item.optJSONArray("nodes")?.toString() ?: "[]")
        val targets = decodeTargets(item.optJSONArray("imageTargets")?.toString() ?: "[]")
        val saved = saveCurrent(context, nodes, targets)
        if (saved) setActiveProfileName(context, name)
        return saved
    }

    fun removeImageTargetReferences(context: Context, targetId: String): Boolean {
        fun clean(nodes: List<FlowNode>) = nodes.map { node ->
            val ids = node.targetIds.filterNot { it == targetId }
            node.copy(targetId = if (node.targetId == targetId) ids.firstOrNull().orEmpty() else node.targetId,
                targetIds = ids, targetOffsets = node.targetOffsets - targetId)
        }
        val old = runCatching { JSONArray(prefs(context).getString(PROFILES, "[]") ?: "[]") }.getOrNull() ?: JSONArray()
        val updated = JSONArray()
        for (i in 0 until old.length()) {
            val item = old.optJSONObject(i) ?: continue
            item.put("nodes", JSONArray(encode(clean(parse(item.optJSONArray("nodes")?.toString() ?: "[]")))))
            item.put("imageTargets", JSONArray(encodeTargets(decodeTargets(item.optJSONArray("imageTargets")?.toString() ?: "[]").filterNot { it.id == targetId })))
            updated.put(item)
        }
        return prefs(context).edit()
            .putString(CURRENT, encode(clean(loadCurrent(context))))
            .putString(CURRENT_TARGETS, encodeTargets(currentImageTargets(context).filterNot { it.id == targetId }))
            .putString(PROFILES, updated.toString()).commit()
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
                    targetOffsets = item.optJSONObject("targetOffsets")?.let { offsets ->
                         buildMap {
                             val keys = offsets.keys()
                             while (keys.hasNext()) {
                                 val key = keys.next()
                                 val value = offsets.optJSONObject(key) ?: continue
                                 put(key, value.optInt("x", 0).coerceIn(-10000, 10000) to value.optInt("y", 0).coerceIn(-10000, 10000))
                             }
                         }
                     } ?: emptyMap(),
                     targetIds = if (item.has("targetIds")) {
                        item.optJSONArray("targetIds")?.let { ids ->
                            buildList { for (j in 0 until ids.length()) ids.optString(j).takeIf { it.isNotBlank() }?.let { add(it) } }
                        } ?: emptyList()
                    } else {
                        item.optString("targetId").takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
                    },
                    noMatchUpSwipe = item.optBoolean("noMatchUpSwipe", false),
                    waitForClickCompletion = item.optBoolean("waitForClickCompletion", true),
                    delayMs = item.optLong("delayMs", 0L).coerceIn(0L, 600_000L),
                    preClickDelayMs = item.optLong("preClickDelayMs", 0L).coerceIn(0L, 600_000L),
                    note = item.optString("note", ""),
                    enabled = item.optBoolean("enabled", true)
                ))
            }
        }
    }.getOrDefault(emptyList())
}
