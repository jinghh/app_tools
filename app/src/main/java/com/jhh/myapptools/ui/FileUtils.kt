package com.jhh.myapptools.ui

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.jhh.myapptools.download.DownloadDirStore
import java.io.File
import java.util.Locale

/** SAF 导入导出、MediaStore 保存与版本号等界面通用工具（体积格式化见 util/Format.kt） */

/** 读取应用版本名（如 0.1.1）；失败时返回"未知"，不抛异常 */
internal fun appVersionName(context: Context): String = runCatching {
    val ifo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.packageManager.getPackageInfo(
            context.packageName,
            android.content.pm.PackageManager.PackageInfoFlags.of(0),
        )
    } else {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0)
    }
    ifo.versionName
}.getOrNull() ?: "未知"

internal fun copyUriToCache(context: Context, uri: Uri, subDir: String, fallbackExt: String): File? {
    val dir = File(context.cacheDir, subDir).apply { mkdirs() }
    // DISPLAY_NAME 可能含路径分隔符等非法字符，必须消毒后再构造 File
    val safeName = sanitizeFileName(
        queryDisplayName(context, uri) ?: "input_${System.currentTimeMillis()}.$fallbackExt"
    )
    // 必须去重：批量导入不同目录下的同名文件（如两张 IMG_0001.jpg）时，
    // 直接覆盖会让后一次处理把前一张的内容当成自己的输入，结果对不上号
    val out = uniqueFile(dir, safeName)
    return runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            out.outputStream().use { output -> input.copyTo(output) }
        } ?: return null
        out
    }.onFailure {
        // 失败时清理半成品，不在缓存目录堆积
        runCatching { if (out.exists()) out.delete() }
    }.getOrNull()
}

/** 在 [dir] 下取一个不冲突的文件：name.ext → name_1.ext → name_2.ext ... */
internal fun uniqueFile(dir: File, name: String): File {
    val candidate = File(dir, name)
    if (!candidate.exists()) return candidate
    val ext = name.substringAfterLast('.', "")
    val base = if (ext.isEmpty()) name else name.substringBeforeLast('.')
    val suffix = if (ext.isEmpty()) "" else ".$ext"
    var index = 1
    while (true) {
        val next = File(dir, "${base}_$index$suffix")
        if (!next.exists()) return next
        index++
    }
}

/** 过滤文件系统非法字符，防止 DISPLAY_NAME 携带路径穿越字符 */
internal fun sanitizeFileName(name: String): String {
    val cleaned = name.replace(Regex("""[\\/:*?"<>|\x00-\x1f]"""), "_").trim()
    return cleaned.ifEmpty { "input_${System.currentTimeMillis()}" }
}

internal fun queryDisplayName(context: Context, uri: Uri): String? {
    val projection = arrayOf(OpenableColumns.DISPLAY_NAME)
    context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (index >= 0 && cursor.moveToFirst()) {
            return cursor.getString(index)
        }
    }
    return null
}

/**
 * 一键保存到系统「下载」目录（MediaStore.Downloads）。
 * API 29+ 起 App 自己创建的媒体**无需任何存储权限**；自定义位置统一在「设置」里配置。
 * 成功返回写入的 Uri；失败（存储不可用/重名冲突等）返回 null，由调用方回退提示。
 * 阻塞 IO，调用方须在 Dispatchers.IO 上执行。
 */
internal fun saveToPublicDownloads(context: Context, file: File, mime: String): Uri? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
    return runCatching {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore 插入失败")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            } ?: error("openOutputStream 返回 null")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (e: Exception) {
            // 写入失败：清掉 pending 记录，不在 Downloads 里留 0 字节占位
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }.getOrNull()
}

/**
 * 一键保存到系统相册（`Pictures/MyAppTools`）。
 *
 * 与 [saveToPublicDownloads] 同样的版本前提：MediaStore 免权限写入从 API 29 开始，
 * 更低版本返回 null，由调用方提示在「设置」中选择保存目录。
 * 阻塞 IO，调用方须在 Dispatchers.IO 上执行。
 */
internal fun saveToPublicPictures(context: Context, file: File, mime: String): Uri? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
    return runCatching {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_PICTURES + "/MyAppTools",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore 插入失败")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            } ?: error("openOutputStream 返回 null")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (e: Exception) {
            // 写入失败：清掉 pending 记录，不在相册里留 0 字节占位
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }.getOrNull()
}

/** MediaStore 需要的 MIME 类型；未知扩展名按通用二进制处理（仅影响系统归类，不影响内容） */
internal fun mimeForFile(file: File): String = when (file.extension.lowercase(Locale.US)) {
    "mp4", "mov", "m4v" -> "video/mp4"
    "webm" -> "video/webm"
    "mkv" -> "video/x-matroska"
    "gif" -> "image/gif"
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "webp" -> "image/webp"
    "heic", "heif" -> "image/heic"
    else -> "application/octet-stream"
}

/** 统一保存结果：供各工具页直接显示 Toast 与日志 */
internal data class SaveResult(
    val saved: Int,
    val total: Int,
    val toast: String,
    val log: String,
)

/**
 * 所有工具页共用的产物保存入口（阻塞 IO，调用方须在 Dispatchers.IO 上执行）。
 *
 * - 若在「设置」里指定了保存目录 → 写入该目录（同名自动加序号）；
 * - 否则走 MediaStore：默认系统下载目录 / 相册；Android 9 及以下无免权限写入，
 *   提示用户在「设置」中选择保存目录，不再提供逐条「另存为」。
 */
internal fun saveOutputs(
    context: Context,
    files: List<File>,
    toPictures: Boolean,
    mimeOf: (File) -> String = ::mimeForFile,
): SaveResult {
    if (files.isEmpty()) return SaveResult(0, 0, "没有可保存的文件", "")
    val target = DownloadDirStore.current(context)
    if (target != null) {
        val lines = DownloadDirStore.exportFiles(context, files)
        val saved = lines.count { it.startsWith("已保存到所选目录：") }
        return SaveResult(
            saved = saved,
            total = files.size,
            toast = when {
                saved == files.size -> "已保存到：${target.displayName}"
                saved > 0 -> "已保存 $saved/${files.size} 个到：${target.displayName}"
                else -> lines.firstOrNull() ?: "保存失败，请检查目录授权"
            },
            log = lines.joinToString("\n"),
        )
    }
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        return SaveResult(
            saved = 0,
            total = files.size,
            toast = "请在「设置」中选择保存目录",
            log = "Android 9 及以下未设置保存目录",
        )
    }
    val dest = if (toPictures) "相册（Pictures/MyAppTools）" else "系统下载目录"
    var saved = 0
    val logs = buildList {
        files.forEach { file ->
            val uri = if (toPictures) {
                saveToPublicPictures(context, file, mimeOf(file))
            } else {
                saveToPublicDownloads(context, file, mimeOf(file))
            }
            if (uri != null) {
                saved++
                add("已保存到$dest：${file.name}")
            } else {
                add("保存到$dest 失败：${file.name}")
            }
        }
    }
    return SaveResult(
        saved = saved,
        total = files.size,
        toast = when {
            saved == files.size -> "已保存到$dest"
            saved > 0 -> "已保存 $saved/${files.size} 个"
            else -> "保存失败，请检查存储空间或在「设置」中选择保存目录"
        },
        log = logs.joinToString("\n"),
    )
}
