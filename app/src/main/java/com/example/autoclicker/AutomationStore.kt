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
enum class AutomationMode { SINGLE, SEQUENCE, IMAGE, FLOW }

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

data class RunTaskProfile(
    val name: String,
    val mode: AutomationMode,
    val intervalMs: Long,
    val randomDelayMs: Long,
    val repeatCount: Int,
    val imageNoMatchUpSwipe: Boolean = false,
    val singleX: Float = -1f,
    val singleY: Float = -1f,
    val steps: List<ClickStep> = emptyList(),
    val imageTargets: List<ImageTarget> = emptyList()
)

data class ImageTarget(
    val id: String,
    val name: String,
    val fileName: String,
    val clickOffsetX: Int = 0,
    val clickOffsetY: Int = 0,
    val groups: List<String> = emptyList(),
    val tags: List<String> = emptyList()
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
    private const val KEY_TASK_PROFILES = "task_profiles"
    private const val KEY_ACTIVE_TASK_NAME = "active_task_name"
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

    /**
     * Synchronous commit prevents the next start action from racing an asynchronous
     * preference write. Count means clicks in SINGLE/IMAGE mode, or completed
     * action-sequence rounds in SEQUENCE mode. Zero means unlimited.
     */
    private fun modeKey(base: String, mode: AutomationMode) = base + "_" + mode.name.lowercase()

    fun saveClickSettings(
        context: Context,
        mode: AutomationMode,
        intervalMs: Long,
        randomDelayMs: Long,
        repeatCount: Int
    ): Boolean = prefs(context).edit()
        .putLong(modeKey(KEY_INTERVAL, mode), intervalMs.coerceIn(60L, 60_000L))
        .putLong(modeKey(KEY_RANDOM_DELAY, mode), randomDelayMs.coerceIn(0L, 30_000L))
        .putInt(modeKey(KEY_REPEATS, mode), repeatCount.coerceAtLeast(0))
        .commit()

    fun intervalMs(context: Context, mode: AutomationMode = AutomationMode.SINGLE): Long =
        prefs(context).getLong(modeKey(KEY_INTERVAL, mode), prefs(context).getLong(KEY_INTERVAL, 500L))
            .coerceIn(60L, 60_000L)

    fun repeatCount(context: Context, mode: AutomationMode = AutomationMode.SINGLE): Int =
        prefs(context).getInt(modeKey(KEY_REPEATS, mode), prefs(context).getInt(KEY_REPEATS, 0))
            .coerceAtLeast(0)

    fun randomDelayMs(context: Context, mode: AutomationMode = AutomationMode.SINGLE): Long =
        prefs(context).getLong(modeKey(KEY_RANDOM_DELAY, mode), prefs(context).getLong(KEY_RANDOM_DELAY, 0L))
            .coerceIn(0L, 30_000L)

    fun activeTaskName(context: Context): String =
        prefs(context).getString(KEY_ACTIVE_TASK_NAME, "")?.trim().orEmpty()

    fun setActiveTaskName(context: Context, name: String): Boolean =
        prefs(context).edit().putString(KEY_ACTIVE_TASK_NAME, name.trim()).commit()

    fun saveTaskProfile(context: Context, profile: RunTaskProfile): Boolean {
        // Tasks store references to shared gallery images; never clone the image file.
        val galleryById = loadImageTargets(context).associateBy { it.id }
        val savedProfile = profile.copy(imageTargets = profile.imageTargets.mapNotNull { reference ->
            val galleryTarget = galleryById[reference.id] ?: return@mapNotNull null
            galleryTarget.copy(
                clickOffsetX = reference.clickOffsetX,
                clickOffsetY = reference.clickOffsetY
            )
        }.distinctBy { it.id })
        val array = JSONArray(prefs(context).getString(KEY_TASK_PROFILES, "[]") ?: "[]")
        val kept = JSONArray()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (!item.optString("name").equals(profile.name, ignoreCase = true)) kept.put(item)
        }
        kept.put(JSONObject().apply {
            put("name", savedProfile.name)
            put("mode", profile.mode.name)
            put("intervalMs", profile.intervalMs.coerceIn(60L, 60_000L))
            put("randomDelayMs", profile.randomDelayMs.coerceIn(0L, 30_000L))
            put("repeatCount", profile.repeatCount.coerceAtLeast(0))
            put("imageNoMatchUpSwipe", profile.imageNoMatchUpSwipe)
            put("singleX", profile.singleX.toDouble())
            put("singleY", profile.singleY.toDouble())
            put("steps", JSONArray().apply { profile.steps.forEach { put(it.toJson()) } })
            put("imageTargets", JSONArray().apply {
                savedProfile.imageTargets.forEach { target ->
                    put(JSONObject().apply {
                        put("id", target.id); put("name", target.name); put("fileName", target.fileName)
                        put("clickOffsetX", target.clickOffsetX); put("clickOffsetY", target.clickOffsetY)
                    put("groups", JSONArray(target.groups.distinct())); put("tags", JSONArray(target.tags.distinct()))
                    })
                }
            })
        })
        val saved = prefs(context).edit().putString(KEY_TASK_PROFILES, kept.toString()).commit()
        if (saved) setActiveTaskName(context, savedProfile.name)
        return saved
    }

    fun taskProfiles(context: Context): List<RunTaskProfile> {
        val array = runCatching {
            JSONArray(prefs(context).getString(KEY_TASK_PROFILES, "[]") ?: "[]")
        }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val name = item.optString("name").trim()
                val mode = runCatching { AutomationMode.valueOf(item.optString("mode")) }.getOrNull()
                if (name.isNotEmpty() && mode != null) add(
                    RunTaskProfile(
                        name, mode,
                        item.optLong("intervalMs", 500L).coerceIn(60L, 60_000L),
                        item.optLong("randomDelayMs", 0L).coerceIn(0L, 30_000L),
                        item.optInt("repeatCount", 0).coerceAtLeast(0),
                        item.optBoolean("imageNoMatchUpSwipe", false),
                        item.optDouble("singleX", -1.0).toFloat(),
                        item.optDouble("singleY", -1.0).toFloat(),
                        parseSteps(item.optJSONArray("steps")),
                        parseImageTargets(item.optJSONArray("imageTargets"))
                    )
                )
            }
        }
    }

    fun applyTaskProfile(context: Context, profile: RunTaskProfile): Boolean {
        saveMode(context, profile.mode)
        val settingsSaved = saveClickSettings(
            context, profile.mode, profile.intervalMs, profile.randomDelayMs, profile.repeatCount
        )
        saveImageNoMatchUpSwipeEnabled(context, profile.imageNoMatchUpSwipe)
        if (profile.singleX >= 0f && profile.singleY >= 0f) saveSinglePoint(context, profile.singleX, profile.singleY)
        saveSteps(context, profile.steps)
        // Keep each task's image-target metadata snapshot separate from the editable gallery.
        // The referenced PNG is retained even if the gallery entry is later removed.
        setActiveTaskName(context, profile.name)
        return settingsSaved
    }

    fun deleteTaskProfile(context: Context, name: String): Boolean {
        val array = runCatching { JSONArray(prefs(context).getString(KEY_TASK_PROFILES, "[]") ?: "[]") }
            .getOrNull() ?: return false
        val kept = JSONArray()
        var found = false
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (item.optString("name").equals(name, ignoreCase = true)) found = true else kept.put(item)
        }
        val deleted = found && prefs(context).edit().putString(KEY_TASK_PROFILES, kept.toString()).commit()
        if (deleted && activeTaskName(context).equals(name, true)) setActiveTaskName(context, "")
        return deleted
    }

    private fun parseSteps(array: JSONArray?): List<ClickStep> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val action = runCatching { StepAction.valueOf(item.optString("action", "CLICK")) }
                    .getOrDefault(StepAction.CLICK)
                add(ClickStep(action, item.optDouble("x1", 0.0).toFloat(),
                    item.optDouble("y1", 0.0).toFloat(), item.optDouble("x2", 0.0).toFloat(),
                    item.optDouble("y2", 0.0).toFloat(), item.optLong("durationMs", 60L).coerceAtLeast(40L)))
            }
        }
    }

    private fun parseImageTargets(array: JSONArray?): List<ImageTarget> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("id"); val fileName = item.optString("fileName")
                if (id.isNotBlank() && fileName.isNotBlank()) add(ImageTarget(id,
                    item.optString("name", "识别目标"), fileName,
                    item.optInt("clickOffsetX", 0), item.optInt("clickOffsetY", 0),
                    parseStringList(item.optJSONArray("groups")), parseStringList(item.optJSONArray("tags"))))
            }
        }
    }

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
        // Load/recover the existing gallery BEFORE writing the new PNG.
        // Otherwise loadImageTargets() sees the just-written file as an orphan
        // and creates a duplicate entry named "恢复的识别目标".
        val existing = loadImageTargets(context).toMutableList()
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
                                item.optInt("clickOffsetY", 0),
                                parseStringList(item.optJSONArray("groups")),
                                parseStringList(item.optJSONArray("tags"))
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }

        // Recover only orphaned screenshots. Files referenced by saved tasks/flows
        // remain private snapshots and must not reappear in the editable gallery.
        val recovered = recoverImageTargetsFromDisk(context, result).distinctBy { it.id }
        if (recovered.isNotEmpty()) {
            if (recovered != result) saveImageTargets(context, recovered)
            return recovered
        }

        // Migrate the single-template file created by older Pop versions.
        val legacy = File(context.filesDir, LEGACY_TEMPLATE_FILE)
        if (legacy.exists() && legacy.length() > 0L) {
            val migrated = listOf(ImageTarget("legacy", "识别目标 1", LEGACY_TEMPLATE_FILE))
            saveImageTargets(context, migrated)
            return migrated
        }
        return emptyList()
    }

    private fun recoverImageTargetsFromDisk(
        context: Context,
        currentTargets: List<ImageTarget>
    ): List<ImageTarget> {
        val metadataById = LinkedHashMap<String, ImageTarget>()
        currentTargets.forEach { metadataById[it.id] = it }

        // Saved tasks and flows reference gallery images. Promote any legacy
        // per-task snapshots into the shared gallery without copying or deleting files.
        val profiles = runCatching {
            JSONArray(prefs(context).getString(KEY_TASK_PROFILES, "[]") ?: "[]")
        }.getOrNull() ?: JSONArray()
        for (i in 0 until profiles.length()) {
            val targets = profiles.optJSONObject(i)?.optJSONArray("imageTargets") ?: continue
            for (j in 0 until targets.length()) {
                val item = targets.optJSONObject(j) ?: continue
                val id = item.optString("id")
                val fileName = item.optString("fileName")
                if (id.isNotBlank() && fileName.isNotBlank() && !metadataById.containsKey(id)) {
                    metadataById[id] = ImageTarget(
                        id, item.optString("name", "识别目标").ifBlank { "识别目标" },
                        fileName, item.optInt("clickOffsetX", 0), item.optInt("clickOffsetY", 0),
                        parseStringList(item.optJSONArray("groups")), parseStringList(item.optJSONArray("tags"))
                    )
                }
            }
        }
        FlowStore.referencedImageTargets(context).forEach { target ->
            if (!metadataById.containsKey(target.id)) metadataById[target.id] = target
        }

        val recovered = currentTargets.toMutableList()
        val knownIds = recovered.mapTo(HashSet()) { it.id }
        // Every existing referenced image is also a permanent gallery option.
        metadataById.values.forEach { target ->
            val file = File(context.filesDir, target.fileName)
            if (file.exists() && file.length() > 0L && knownIds.add(target.id)) recovered.add(target)
        }
        val directoryFiles = context.filesDir.listFiles() ?: return recovered
        for (file in directoryFiles) {
            if (!file.isFile || !(file.name.startsWith("pop_target_") || file.name.startsWith("pop_task_")) ||
                !file.name.endsWith(".png") || file.length() <= 0L) continue
            val idFromName = file.name.substringAfter("pop_").removeSuffix(".png")
                .removePrefix("target_").removePrefix("task_")
            val metadata = metadataById.values.firstOrNull { it.fileName == file.name }
            val id = metadata?.id ?: idFromName
            if (id.isBlank() || !knownIds.add(id)) continue
            recovered.add(metadata ?: ImageTarget(
                id = id,
                name = "恢复的识别目标 " + (recovered.size + 1),
                fileName = file.name
            ))
        }
        return recovered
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
                put("groups", JSONArray(target.groups.distinct()))
                put("tags", JSONArray(target.tags.distinct()))
            })
        }
        return prefs(context).edit().putString(KEY_IMAGE_TARGETS, array.toString()).commit()
    }

    private fun updateActiveTaskTargets(context: Context, targets: List<ImageTarget>): Boolean {
        val activeName = activeTaskName(context)
        if (activeName.isBlank()) return false
        val array = runCatching { JSONArray(prefs(context).getString(KEY_TASK_PROFILES, "[]") ?: "[]") }.getOrNull() ?: return false
        var found = false
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (!item.optString("name").equals(activeName, true)) continue
            item.put("imageTargets", JSONArray().apply {
                targets.forEach { target -> put(JSONObject().apply {
                    put("id", target.id); put("name", target.name); put("fileName", target.fileName)
                    put("clickOffsetX", target.clickOffsetX); put("clickOffsetY", target.clickOffsetY)
                    put("groups", JSONArray(target.groups.distinct())); put("tags", JSONArray(target.tags.distinct()))
                }) }
            })
            found = true
            break
        }
        return found && prefs(context).edit().putString(KEY_TASK_PROFILES, array.toString()).commit()
    }

    // Remove only the task's association. The gallery entry and PNG are permanent.
    fun removeImageTargetFromActiveTask(context: Context, targetId: String): Boolean {
        val current = loadImageTargetsForActiveTask(context) ?: return false
        if (current.none { it.id == targetId }) return false
        return updateActiveTaskTargets(context, current.filterNot { it.id == targetId })
    }

    fun addImageTargetToActiveTask(context: Context, target: ImageTarget): Boolean {
        val galleryTarget = loadImageTargets(context).firstOrNull { it.id == target.id } ?: return false
        val current = loadImageTargetsForActiveTask(context) ?: return false
        if (current.any { it.id == target.id }) return true
        return updateActiveTaskTargets(context, current + galleryTarget)
    }

    fun saveActiveTaskImageTargetClickOffset(context: Context, targetId: String, offsetX: Int, offsetY: Int): Boolean {
        val current = loadImageTargetsForActiveTask(context) ?: return false
        if (current.none { it.id == targetId }) return false
        return updateActiveTaskTargets(context, current.map { target ->
            if (target.id == targetId) target.copy(clickOffsetX = offsetX.coerceIn(-10000, 10000), clickOffsetY = offsetY.coerceIn(-10000, 10000)) else target
        })
    }

    fun loadImageTargetsForActiveTask(context: Context): List<ImageTarget>? {
        val name = activeTaskName(context)
        if (name.isBlank()) return null
        val profile = taskProfiles(context).firstOrNull { it.name.equals(name, true) } ?: return null
        val galleryById = loadImageTargets(context).associateBy { it.id }
        return profile.imageTargets.distinctBy { it.id }.map { reference ->
            val currentMetadata = galleryById[reference.id] ?: reference
            currentMetadata.copy(
                clickOffsetX = reference.clickOffsetX,
                clickOffsetY = reference.clickOffsetY
            )
        }.filter { target ->
            File(context.filesDir, target.fileName).let { it.exists() && it.length() > 0L }
        }
    }

    fun loadAvailableImageTargets(context: Context): List<ImageTarget> {
        // The shared gallery is authoritative for current names, groups and tags.
        // Profile snapshots remain fallback metadata for legacy/missing gallery entries.
        val candidates = loadImageTargets(context) + FlowStore.activeProfileImageTargets(context) +
            FlowStore.currentImageTargets(context) + taskProfiles(context).flatMap { it.imageTargets } +
            FlowStore.referencedImageTargets(context)
        return candidates.distinctBy { it.id }.filter { target ->
            File(context.filesDir, target.fileName).let { it.exists() && it.length() > 0L }
        }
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

    private fun parseStringList(array: JSONArray?): List<String> =
        if (array == null) emptyList() else buildList {
            for (i in 0 until array.length()) array.optString(i).trim()
                .takeIf { it.isNotBlank() }?.let { add(it) }
        }.distinct()

    fun updateImageTargetMetadata(context: Context, targetId: String, name: String, groups: List<String>, tags: List<String>): Boolean {
        val current = loadImageTargets(context)
        if (current.none { it.id == targetId }) return false
        return saveImageTargets(context, current.map { target ->
            if (target.id == targetId) target.copy(
                name = name.trim().ifBlank { target.name },
                groups = groups.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
                tags = tags.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            ) else target
        })
    }

    fun deleteImageTarget(context: Context, targetId: String): Boolean {
        val targets = loadImageTargets(context)
        val target = targets.firstOrNull { it.id == targetId } ?: return false
        if (!saveImageTargets(context, targets.filterNot { it.id == targetId })) return false
        val profiles = runCatching { JSONArray(prefs(context).getString(KEY_TASK_PROFILES, "[]") ?: "[]") }
            .getOrNull() ?: JSONArray()
        for (i in 0 until profiles.length()) {
            val item = profiles.optJSONObject(i) ?: continue
            val refs = item.optJSONArray("imageTargets") ?: continue
            item.put("imageTargets", JSONArray().apply {
                for (j in 0 until refs.length()) {
                    val ref = refs.optJSONObject(j) ?: continue
                    if (ref.optString("id") != targetId) put(ref)
                }
            })
        }
        prefs(context).edit().putString(KEY_TASK_PROFILES, profiles.toString()).commit()
        FlowStore.removeImageTargetReferences(context, targetId)
        File(context.filesDir, target.fileName).delete()
        return true
    }

    fun imageNoMatchUpSwipeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_IMAGE_NO_MATCH_SWIPE, false)

    fun saveImageNoMatchUpSwipeEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_IMAGE_NO_MATCH_SWIPE, enabled).commit()
    }
}
