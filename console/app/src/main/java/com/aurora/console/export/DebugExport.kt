package com.aurora.console.export

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/**
 * 仅 debug 构建启用的直写路径:把加密包写到系统 Download(MediaStore),供 GHA 冒烟直接
 * 导出 → pm clear → 导入,不依赖 SAF 文件选择器 UI。
 *
 * 固定口令只用于 debug 自动化;SettingsScreen 只在 `FLAG_DEBUGGABLE` 时展示入口,
 * release 构建不可达。正式用户路径仍走 SAF + 用户自设口令。
 */
object DebugExport {
    const val PASSWORD: String = "aurora-debug-only-passphrase-v1"
    const val FILE_NAME: String = "aurora-export-debug.aurin"

    /** 写入 Download/aurora-export-debug.aurin;失败时回退到 App 外部下载目录。返回落盘路径描述。 */
    fun write(context: Context, bytes: ByteArray): String {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        // 清掉上一次调试导出的同名条目(只动本 App 自己插入的;失败忽略)。
        runCatching {
            resolver.query(
                collection,
                arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME}=?",
                arrayOf(FILE_NAME),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val uri = ContentUris.withAppendedId(collection, c.getLong(0))
                    runCatching { resolver.delete(uri, null, null) }
                }
            }
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, FILE_NAME)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri: Uri = try {
            resolver.insert(collection, values)
        } catch (e: Exception) {
            null
        } ?: return writeFallback(context, bytes)
        try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw IOException("无法打开 Download 输出流")
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                null,
                null,
            )
            return "/sdcard/Download/$FILE_NAME"
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw IOException("写入 Download 失败: ${e.message}", e)
        }
    }

    /** 读取调试导出文件(先查 MediaStore Download,再回退外部目录)。 */
    fun read(context: Context): ByteArray {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val uri = runCatching {
            resolver.query(
                collection,
                arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME}=?",
                arrayOf(FILE_NAME),
                "${MediaStore.Downloads._ID} DESC",
            )?.use { c -> if (c.moveToFirst()) ContentUris.withAppendedId(collection, c.getLong(0)) else null }
        }.getOrNull()
        if (uri != null) {
            val bytes = runCatching {
                resolver.openInputStream(uri)?.use { PackageIo.readCapped(it) }
            }.getOrNull()
            if (bytes != null) return bytes
        }
        val fallback = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            FILE_NAME,
        )
        if (!fallback.isFile) throw ExportException("未找到调试导出文件 $FILE_NAME")
        return fallback.inputStream().use { PackageIo.readCapped(it) }
    }

    private fun writeFallback(context: Context, bytes: ByteArray): String {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建调试导出目录")
        val out = File(dir, FILE_NAME)
        out.writeBytes(bytes)
        return out.absolutePath
    }
}
