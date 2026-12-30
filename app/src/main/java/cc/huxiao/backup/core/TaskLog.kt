package cc.huxiao.backup.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 任务日志（v1.5.0，Gemini 规划 Phase 3 的 Room 任务日志降级实现）：
 * 备份/恢复历史存 filesDir/task_log.json（最新在前，上限 50 条），
 * 不引入 Room 依赖。设置页「任务记录」查看。
 */
object TaskLog {
    data class Entry(val timeMillis: Long, val kind: String, val name: String,
                     val sizeBytes: Long, val ok: Boolean, val detail: String)

    private const val MAX = 50

    private fun file(ctx: Context) = File(ctx.filesDir, "task_log.json")

    fun record(ctx: Context, kind: String, name: String, sizeBytes: Long,
               ok: Boolean, detail: String) {
        runCatching {
            val arr = JSONArray()
            arr.put(JSONObject()
                .put("time", System.currentTimeMillis())
                .put("kind", kind).put("name", name)
                .put("size", sizeBytes).put("ok", ok).put("detail", detail))
            for (e in list(ctx).take(MAX - 1)) arr.put(JSONObject()
                .put("time", e.timeMillis).put("kind", e.kind).put("name", e.name)
                .put("size", e.sizeBytes).put("ok", e.ok).put("detail", e.detail))
            file(ctx).writeText(arr.toString())
        }
    }

    fun list(ctx: Context): List<Entry> = runCatching {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        val arr = JSONArray(f.readText())
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Entry(o.optLong("time"), o.optString("kind"), o.optString("name"),
                o.optLong("size"), o.optBoolean("ok"), o.optString("detail"))
        }
    }.getOrDefault(emptyList())

    fun clear(ctx: Context) { runCatching { file(ctx).delete() } }
}
