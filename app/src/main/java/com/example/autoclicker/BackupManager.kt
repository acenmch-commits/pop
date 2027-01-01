package com.example.autoclicker

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object BackupManager {
    private const val FORMAT = "pop-backup"
    private const val VERSION = 1
    private const val AUTO_PREFS = "pop_autoclicker"
    private const val FLOW_PREFS = "pop_flow_tasks"

    fun export(context: Context, uri: Uri, selectedTasks: Set<String>? = null, selectedFlows: Set<String>? = null): Int {
        val auto = context.getSharedPreferences(AUTO_PREFS, Context.MODE_PRIVATE).all
        val flow = context.getSharedPreferences(FLOW_PREFS, Context.MODE_PRIVATE).all
        val selected = selectedTasks != null || selectedFlows != null
        val a = JSONObject()
        val f = JSONObject()
        if (!selected) {
            auto.forEach { (k,v) -> a.put(k, JSONObject.wrap(v)) }
            flow.forEach { (k,v) -> f.put(k, JSONObject.wrap(v)) }
        }
        if (selected) {
            a.put("task_profiles", filterArray(auto["task_profiles"] as? String, selectedTasks.orEmpty()))
            f.put("flow_profiles", filterArray(flow["flow_profiles"] as? String, selectedFlows.orEmpty()))
        }
        val targets = LinkedHashMap<String, JSONObject>()
        fun collect(raw: String?) {
            val arr = runCatching { JSONArray(raw ?: "[]") }.getOrNull() ?: return
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val id = item.optString("id")
                if (id.isNotBlank()) targets[id] = JSONObject(item.toString())
            }
        }
        if (selected) {
            val taskArray = runCatching { JSONArray(a.optString("task_profiles","[]")) }.getOrNull() ?: JSONArray()
            for (i in 0 until taskArray.length()) collect(taskArray.optJSONObject(i)?.optJSONArray("imageTargets")?.toString())
            val flowArray = runCatching { JSONArray(f.optString("flow_profiles","[]")) }.getOrNull() ?: JSONArray()
            for (i in 0 until flowArray.length()) collect(flowArray.optJSONObject(i)?.optJSONArray("imageTargets")?.toString())
        } else {
            collect(auto["image_targets"] as? String)
            collect(flow["current_flow_targets"] as? String)
            val taskArray = runCatching { JSONArray(auto["task_profiles"] as? String ?: "[]") }.getOrNull() ?: JSONArray()
            for (i in 0 until taskArray.length()) collect(taskArray.optJSONObject(i)?.optJSONArray("imageTargets")?.toString())
            val flowArray = runCatching { JSONArray(flow["flow_profiles"] as? String ?: "[]") }.getOrNull() ?: JSONArray()
            for (i in 0 until flowArray.length()) collect(flowArray.optJSONObject(i)?.optJSONArray("imageTargets")?.toString())
        }
        val images = JSONArray()
        targets.values.forEach { target ->
            val name = target.optString("fileName")
            val file = File(context.filesDir, name)
            require(name.isNotBlank() && file.isFile && file.length() > 0L) { "识别图片文件缺失：$name" }
            val entryName = "images/$name"
            // Store the archive entry on the target itself as well as in the
            // images index. Older backups only have it in the images index.
            target.put("entry", entryName)
            images.put(JSONObject().put("id", target.optString("id")).put("fileName", name).put("entry", entryName))
        }
        val data = JSONObject().put("format", FORMAT).put("version", VERSION)
            .put("selected", selected).put("automation", a).put("flows", f).put("targets", JSONArray(targets.values))
            .put("images", images)
        context.contentResolver.openOutputStream(uri, "w")!!.use { raw ->
            ZipOutputStream(BufferedOutputStream(raw)).use { zip ->
                zip.putNextEntry(ZipEntry("backup.json")); zip.write(data.toString().toByteArray(Charsets.UTF_8)); zip.closeEntry()
                for (i in 0 until images.length()) {
                    val item = images.getJSONObject(i)
                    zip.putNextEntry(ZipEntry(item.getString("entry")))
                    File(context.filesDir, item.getString("fileName")).inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
        return targets.size
    }

    private fun filterArray(raw: String?, names: Set<String>): String {
        val source = runCatching { JSONArray(raw ?: "[]") }.getOrNull() ?: JSONArray()
        return JSONArray().apply {
            for (i in 0 until source.length()) {
                val item = source.optJSONObject(i) ?: continue
                if (names.any { it.equals(item.optString("name"), true) }) put(item)
            }
        }.toString()
    }

    fun import(context: Context, uri: Uri): String {
        val entries = LinkedHashMap<String, ByteArray>()
        context.contentResolver.openInputStream(uri)!!.use { input ->
            ZipInputStream(BufferedInputStream(input)).use { zip ->
                var total = 0L
                while (true) {
                    val e = zip.nextEntry ?: break
                    require(!e.isDirectory && !e.name.startsWith("/") && !e.name.contains("..") && !e.name.contains("\\")) { "备份文件路径异常" }
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = zip.read(buf); if (n < 0) break
                        total += n; require(total <= 100L * 1024 * 1024) { "备份文件过大" }
                        out.write(buf,0,n)
                    }
                    entries[e.name] = out.toByteArray()
                }
            }
        }
        val manifest = JSONObject(String(entries["backup.json"] ?: error("不是有效的 Pop 备份文件"), Charsets.UTF_8))
        require(manifest.optString("format") == FORMAT && manifest.optInt("version") <= VERSION) { "不支持的备份格式或版本" }
        val auto = manifest.getJSONObject("automation")
        val flows = manifest.getJSONObject("flows")
        val existingAuto = context.getSharedPreferences(AUTO_PREFS, Context.MODE_PRIVATE)
        val existingFlow = context.getSharedPreferences(FLOW_PREFS, Context.MODE_PRIVATE)
        val existingNames = HashSet<String>()
        fun addNames(raw: String?) { val ar=runCatching { JSONArray(raw ?: "[]") }.getOrNull() ?: return
            for(i in 0 until ar.length()) existingNames.add(ar.optJSONObject(i)?.optString("name","")?.lowercase().orEmpty()) }
        addNames(existingAuto.getString("task_profiles","[]")); addNames(existingFlow.getString("flow_profiles","[]"))
        fun unique(old: String): String {
            var candidate=old; var i=1
            while (!existingNames.add(candidate.lowercase())) { candidate="$old ($i)"; i++ }
            return candidate
        }
        val oldGallery = runCatching { JSONArray(existingAuto.getString("image_targets","[]")) }.getOrDefault(JSONArray())
        val idMap = HashMap<String,String>()
        val fileMap = HashMap<String,String>()
        val importedTargets = JSONArray()
        // Backward compatibility: previous exporter wrote entry paths into
        // manifest.images but omitted them from manifest.targets.
        val imageEntriesByFileName = HashMap<String, String>()
        val imageManifest = manifest.optJSONArray("images") ?: JSONArray()
        for (i in 0 until imageManifest.length()) {
            val image = imageManifest.optJSONObject(i) ?: continue
            val fileName = image.optString("fileName")
            val entryName = image.optString("entry")
            if (fileName.isNotBlank() && entryName.isNotBlank()) {
                imageEntriesByFileName[fileName] = entryName
            }
        }
        val targets = manifest.optJSONArray("targets") ?: JSONArray()
        for(i in 0 until targets.length()) {
            val t=targets.getJSONObject(i); val oldId=t.optString("id"); val oldFile=t.optString("fileName")
            val newId=UUID.randomUUID().toString()
            idMap[oldId]=newId
            val base="pop_target_$newId.png"; fileMap[oldFile]=base
            val entryName = t.optString("entry").ifBlank { imageEntriesByFileName[oldFile].orEmpty() }
            val bytes = entries[entryName] ?: error("备份缺少图片：$oldFile（压缩包条目：" + entryName.ifBlank { "未记录" } + "）")
            require(bytes.isNotEmpty() && bytes.size <= 20*1024*1024) { "识别图片无效或过大" }
            FileOutputStream(File(context.filesDir,base)).use { it.write(bytes) }
            val newName=unique(t.optString("name","识别目标"))
            t.put("id",newId).put("fileName",base).put("name",newName)
            importedTargets.put(t)
        }
        fun remap(value: Any?): Any? = when(value) {
            is JSONObject -> JSONObject().also { out ->
                val keys=value.keys()
                while(keys.hasNext()) { val k=keys.next(); val nk=idMap[k] ?: k; out.put(nk,remap(value.get(k))) }
            }
            is JSONArray -> JSONArray().also { out -> for(i in 0 until value.length()) out.put(remap(value.get(i))) }
            is String -> idMap[value] ?: fileMap[value] ?: value
            else -> value
        }
        fun mergeProfiles(incoming: JSONArray, currentRaw: String?): String {
            val out=runCatching { JSONArray(currentRaw ?: "[]") }.getOrDefault(JSONArray())
            for(i in 0 until incoming.length()) {
                val item=remap(incoming.getJSONObject(i)) as JSONObject
                item.put("name",unique(item.optString("name")))
                out.put(item)
            }
            return out.toString()
        }
        val taskIncoming=runCatching { JSONArray(auto.optString("task_profiles","[]")) }.getOrDefault(JSONArray())
        val flowIncoming=runCatching { JSONArray(flows.optString("flow_profiles","[]")) }.getOrDefault(JSONArray())
        val tasks=mergeProfiles(taskIncoming,existingAuto.getString("task_profiles","[]"))
        val flowProfiles=mergeProfiles(flowIncoming,existingFlow.getString("flow_profiles","[]"))
        val gallery=JSONArray(existingAuto.getString("image_targets","[]"))
        for(i in 0 until importedTargets.length()) gallery.put(importedTargets.getJSONObject(i))
        val ae=existingAuto.edit().putString("task_profiles",tasks).putString("image_targets",gallery.toString())
        val fe=existingFlow.edit().putString("flow_profiles",flowProfiles)
        if (!manifest.optBoolean("selected")) {
            val keys=auto.keys()
            while(keys.hasNext()) {
                val k=keys.next()
                if(k=="task_profiles" || k=="image_targets" || existingAuto.contains(k)) continue
                when(val v=auto.get(k)) {
                    is Boolean -> ae.putBoolean(k,v)
                    is Int -> ae.putInt(k,v)
                    is Long -> ae.putLong(k,v)
                    is Float -> ae.putFloat(k,v)
                    is Number -> ae.putLong(k,v.toLong())
                    else -> ae.putString(k,v.toString())
                }
            }
            val fkeys=flows.keys()
            while(fkeys.hasNext()) {
                val k=fkeys.next()
                if(k=="flow_profiles" || existingFlow.contains(k)) continue
                when(val v=flows.get(k)) {
                    is Boolean -> fe.putBoolean(k,v)
                    is Int -> fe.putInt(k,v)
                    is Long -> fe.putLong(k,v)
                    is Float -> fe.putFloat(k,v)
                    is Number -> fe.putLong(k,v.toLong())
                    else -> fe.putString(k,v.toString())
                }
            }
        }
        check(ae.commit() && fe.commit()) { "保存导入数据失败" }
        return "导入完成：新增 ${taskIncoming.length()} 个任务、${flowIncoming.length()} 个流程、${importedTargets.length()} 张识别图片。原有数据已保留。"
    }
}
