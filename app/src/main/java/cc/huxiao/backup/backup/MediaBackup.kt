package cc.huxiao.backup.backup

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import cc.huxiao.backup.core.HashUtil
import cc.huxiao.backup.core.ItemManifest
import org.json.JSONObject
import java.io.File

object MediaBackup {

    fun hasMediaPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
            ctx.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** MediaStore 中的照片与视频 + SAF 选中的目录（如 Download） */
    fun export(ctx: Context, outDir: File, treeUris: List<Uri>): ItemManifest {
        val item = ItemManifest("media", true, "", 0)
        var skipped = 0
        return try {
            if (hasMediaPermission(ctx)) {
                for (pair in listOf(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "photos",
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "videos")) {
                    val (uri, sub) = pair
                    ctx.contentResolver.query(uri,
                        arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.SIZE,
                            MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED),
                        null, null, null)?.use { c ->
                        while (c.moveToNext()) {
                            val id = c.getLong(0)
                            val name = c.getString(1) ?: continue
                            val rel = (c.getString(2) ?: "Media/").trimEnd('/')
                            val contentUri = ContentUris.withAppendedId(uri, id)
                            val dest = File(outDir, "$sub/$rel/$name")
                            try {
                                dest.parentFile?.mkdirs()
                                val sha = ctx.contentResolver.openInputStream(contentUri)?.use {
                                    HashUtil.copyAndHash(it, dest)
                                } ?: continue
                                val entry = JSONObject().put("path", "$sub/$rel/$name")
                                    .put("origin", "MediaStore:$rel/$name")
                                    .put("size", dest.length()).put("sha256", sha)
                                val taken = c.getLong(4); val modified = c.getLong(5)
                                if (taken > 0) entry.put("dateTaken", taken)
                                if (modified > 0) entry.put("dateModified", modified)
                                item.add(entry)
                            } catch (e: Exception) { skipped++ }
                        }
                    }
                }
            } else skipped++

            // 默认路径 DCIM/Camera 直接读文件（有权限时），与 MediaStore 去重靠 manifest 路径
            val dcim = File("/storage/emulated/0/DCIM/Camera")
            if (dcim.isDirectory) {
                dcim.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = f.relativeTo(dcim).path
                    val dest = File(outDir, "photos/DCIM/Camera/$rel")
                    if (!dest.exists()) {
                        try {
                            dest.parentFile?.mkdirs()
                            val sha = f.inputStream().use { HashUtil.copyAndHash(it, dest) }
                            item.add(JSONObject().put("path", "photos/DCIM/Camera/$rel")
                                .put("origin", "MediaStore:DCIM/Camera/$rel")
                                .put("size", dest.length()).put("sha256", sha))
                        } catch (e: Exception) { skipped++ }
                    }
                }
            }

            for (t in treeUris) {
                val root = DocumentFile.fromTreeUri(ctx, t)
                if (root != null) {
                    walkDocs(ctx, root, "${root.name ?: "folder"}/", outDir, item) { skipped++ }
                }
            }
            item.detail = "共 ${item.count} 个文件${if (skipped > 0) "，跳过 $skipped 个（无权限或读取失败）" else ""}"
            item
        } catch (e: Exception) {
            item.fail("媒体备份失败: ${e.message}")
        }
    }

    private fun walkDocs(ctx: Context, dir: DocumentFile, rel: String, outDir: File,
                         item: ItemManifest, onErr: () -> Unit) {
        for (f in dir.listFiles()) {
            if (f.isDirectory) {
                walkDocs(ctx, f, "$rel${f.name}/", outDir, item, onErr)
            } else {
                try {
                    val dest = File(outDir, "download/$rel${f.name}")
                    dest.parentFile?.mkdirs()
                    val sha = ctx.contentResolver.openInputStream(f.uri)?.use {
                        HashUtil.copyAndHash(it, dest)
                    } ?: continue
                    val entry = JSONObject().put("path", "download/$rel${f.name}")
                        .put("origin", "Download:$rel${f.name}")
                        .put("size", dest.length()).put("sha256", sha)
                    val lm = f.lastModified()
                    if (lm > 0) entry.put("dateModified", lm / 1000)
                    item.add(entry)
                } catch (e: Exception) { onErr() }
            }
        }
    }
}
