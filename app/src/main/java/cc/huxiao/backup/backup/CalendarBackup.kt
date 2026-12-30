package cc.huxiao.backup.backup

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CalendarContract
import cc.huxiao.backup.core.HashUtil
import cc.huxiao.backup.core.ItemManifest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 日历备份/恢复（JSON，可靠写回；不用 iCal 解析）。
 * 导出全部日历的事件（标题/起止/全天/时区/地点/描述/重复规则/所属日历名），
 * 恢复按「标题+开始时间」去重，写入第一个可写日历；无可写日历时建本地日历。
 */
object CalendarBackup {

    fun export(ctx: Context, outDir: File): ItemManifest {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED)
            return ItemManifest("calendar", false, "未授予日历读取权限", 0)
        val item = ItemManifest("calendar", true, "", 0)
        return try {
            val calNames = mutableMapOf<Long, String>()
            ctx.contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME),
                null, null, null)?.use { c ->
                while (c.moveToNext()) calNames[c.getLong(0)] = c.getString(1) ?: ""
            }
            val arr = JSONArray()
            val proj = arrayOf(
                CalendarContract.Events.CALENDAR_ID, CalendarContract.Events.TITLE,
                CalendarContract.Events.DESCRIPTION, CalendarContract.Events.EVENT_LOCATION,
                CalendarContract.Events.DTSTART, CalendarContract.Events.DTEND,
                CalendarContract.Events.ALL_DAY, CalendarContract.Events.EVENT_TIMEZONE,
                CalendarContract.Events.RRULE, CalendarContract.Events.DURATION)
            ctx.contentResolver.query(CalendarContract.Events.CONTENT_URI, proj,
                null, null, CalendarContract.Events.DTSTART + " ASC")?.use { c ->
                while (c.moveToNext()) {
                    val title = c.getString(1) ?: ""
                    val start = c.getLong(4)
                    if (start <= 0L) continue
                    arr.put(JSONObject()
                        .put("calendar", calNames[c.getLong(0)] ?: "")
                        .put("title", title)
                        .put("description", c.getString(2) ?: "")
                        .put("location", c.getString(3) ?: "")
                        .put("dtstart", start)
                        .put("dtend", c.getLong(5))
                        .put("allDay", c.getInt(6) != 0)
                        .put("timezone", c.getString(7) ?: "")
                        .put("rrule", c.getString(8) ?: "")
                        .put("duration", c.getString(9) ?: ""))
                }
            }
            val dest = File(outDir, "calendar.json")
            dest.writeText(arr.toString(2))
            item.add(JSONObject().put("path", "calendar.json").put("format", "json")
                .put("size", dest.length()).put("sha256", HashUtil.sha256(dest)))
            item.detail = "共 ${arr.length()} 个日历事件"
            item.count = arr.length()
            item
        } catch (e: Exception) {
            item.fail("日历导出失败: ${e.message}")
        }
    }

    /** 第一个可写日历 id；没有则建本地日历（同步适配器方式），失败返回 -1 */
    private fun writableCalendarId(ctx: Context): Long {
        runCatching {
            ctx.contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL),
                null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    if (c.getInt(1) >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR)
                        return c.getLong(0)
                }
            }
        }
        return runCatching {
            val uri = CalendarContract.Calendars.CONTENT_URI.buildUpon()
                .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, "虎啸备份")
                .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE,
                    CalendarContract.ACCOUNT_TYPE_LOCAL).build()
            val values = ContentValues().apply {
                put(CalendarContract.Calendars.ACCOUNT_NAME, "虎啸备份")
                put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
                put(CalendarContract.Calendars.NAME, "huxiao-backup")
                put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, "虎啸备份")
                put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
                    CalendarContract.Calendars.CAL_ACCESS_OWNER)
                put(CalendarContract.Calendars.OWNER_ACCOUNT, "虎啸备份")
                put(CalendarContract.Calendars.VISIBLE, 1)
                put(CalendarContract.Calendars.SYNC_EVENTS, 1)
            }
            val inserted: Uri? = ctx.contentResolver.insert(uri, values)
            inserted?.let { ContentUris.parseId(it) } ?: -1L
        }.getOrDefault(-1L)
    }

    /** 返回 (导入, 跳过重复, 失败)；无权限/无文件抛异常由调用方转 RestoreResult */
    fun restore(ctx: Context, pkgDir: File): Triple<Int, Int, Int> {
        if (ctx.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) != PackageManager.PERMISSION_GRANTED)
            throw IllegalStateException("未授予日历写入权限")
        val f = File(pkgDir, "calendar.json")
        if (!f.exists()) throw IllegalStateException("备份包中没有 calendar.json")
        val calId = writableCalendarId(ctx)
        if (calId < 0) throw IllegalStateException("没有可写日历，创建本地日历也失败")
        // 已有事件判重：标题|开始时间
        val existing = mutableSetOf<String>()
        runCatching {
            ctx.contentResolver.query(CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART),
                null, null, null)?.use { c ->
                while (c.moveToNext()) existing += "${c.getString(0) ?: ""}|${c.getLong(1)}"
            }
        }
        val arr = JSONArray(f.readText())
        var added = 0; var skipped = 0; var failed = 0
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val title = o.optString("title")
            val start = o.optLong("dtstart")
            if (start <= 0L) { failed++; continue }
            val key = "$title|$start"
            if (key in existing) { skipped++; continue }
            val allDay = o.optBoolean("allDay")
            val values = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calId)
                put(CalendarContract.Events.TITLE, title)
                put(CalendarContract.Events.DESCRIPTION, o.optString("description"))
                put(CalendarContract.Events.EVENT_LOCATION, o.optString("location"))
                put(CalendarContract.Events.DTSTART, start)
                put(CalendarContract.Events.ALL_DAY, if (allDay) 1 else 0)
                put(CalendarContract.Events.EVENT_TIMEZONE,
                    o.optString("timezone").ifEmpty { if (allDay) "UTC" else java.util.TimeZone.getDefault().id })
                val rrule = o.optString("rrule")
                val duration = o.optString("duration")
                if (rrule.isNotEmpty()) {
                    put(CalendarContract.Events.RRULE, rrule)
                    // 重复事件必须用 DURATION，不能同时给 DTEND
                    put(CalendarContract.Events.DURATION, duration.ifEmpty { "PT1H" })
                } else {
                    val end = o.optLong("dtend")
                    put(CalendarContract.Events.DTEND, if (end > start) end else start + 3600_000L)
                }
            }
            try {
                val uri = ctx.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
                if (uri != null) { added++; existing += key } else failed++
            } catch (e: Exception) { failed++ }
        }
        return Triple(added, skipped, failed)
    }
}
